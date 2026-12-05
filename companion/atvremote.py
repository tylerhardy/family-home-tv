"""Android TV Remote protocol v2: the one the Google TV phone app uses. Standard library plus the openssl CLI.

Pairing (port 6467): TLS with our own self-signed client certificate; the TV shows a 6-digit hex code and the secret
is SHA-256 over both certificates' RSA modulus and exponent and the last 4 code digits. The first 2 digits check it.
Remote (port 6466): TLS with the same certificate; the TV sends configure, set-active and pings, which we answer, and
we send key presses (Android KeyEvent codes) and text for the focused field.

Messages on both ports are protobuf, framed by a varint length. Encoded by hand here: the messages are small and
fixed, and it keeps the container on the plain python image. Field numbers follow polo.proto and remotemessage.proto
as published by the androidtvremote2 project.
"""
import hashlib
import os
import re
import socket
import ssl
import subprocess
import threading
import time
from pathlib import Path

PAIR_PORT, REMOTE_PORT = 6467, 6466
FEATURES = 622                    # ping, key, IME, voice, power, volume, app link: what the phone app advertises
SHORT, START_LONG, END_LONG = 3, 1, 2

KEYS = {
    "up": 19, "down": 20, "left": 21, "right": 22, "ok": 23, "back": 4, "home": 3, "menu": 82,
    "vol_up": 24, "vol_down": 25, "mute": 164, "ch_up": 166, "ch_down": 167, "power": 26, "input": 178,
    "settings": 176, "captions": 175, "play_pause": 85, "rewind": 89, "forward": 90,
    "del": 67, "enter": 66, "search": 84, "assist": 219,
    **{str(d): 7 + d for d in range(10)},
}


# Protobuf, the little we need ------------------------------------------------------------------------------------

def varint(n):
    out = bytearray()
    while True:
        b, n = n & 0x7F, n >> 7
        out.append(b | 0x80 if n else b)
        if not n:
            return bytes(out)


def enc(fields):
    """[(field number, int | bool | str | bytes | nested list)] -> bytes."""
    out = bytearray()
    for num, v in fields:
        if isinstance(v, (bool, int)):
            out += varint(num << 3) + varint(int(v) & (2 ** 64 - 1))
            continue
        if isinstance(v, str):
            v = v.encode()
        elif isinstance(v, (list, tuple)):
            v = enc(v)
        out += varint(num << 3 | 2) + varint(len(v)) + v
    return bytes(out)


def _rd(buf, i):
    n = shift = 0
    while True:
        b = buf[i]
        i += 1
        n |= (b & 0x7F) << shift
        shift += 7
        if not b & 0x80:
            return n, i


def dec(buf):
    """bytes -> {field number: [int | bytes]}; nested messages stay bytes until decoded."""
    f, i = {}, 0
    while i < len(buf):
        key, i = _rd(buf, i)
        num, wt = key >> 3, key & 7
        if wt == 0:
            v, i = _rd(buf, i)
        elif wt == 2:
            n, i = _rd(buf, i)
            v, i = bytes(buf[i:i + n]), i + n
        elif wt == 5:
            v, i = bytes(buf[i:i + 4]), i + 4
        elif wt == 1:
            v, i = bytes(buf[i:i + 8]), i + 8
        else:
            raise ValueError(f"wire type {wt}")
        f.setdefault(num, []).append(v)
    return f


def first(f, num, default=None):
    return f.get(num, [default])[0]


def send_msg(sock, fields):
    m = enc(fields)
    sock.sendall(varint(len(m)) + m)


def _exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("the TV closed the connection")
        buf += chunk
    return buf


def recv_msg(sock):
    n = shift = 0
    while True:
        b = _exact(sock, 1)[0]
        n |= (b & 0x7F) << shift
        shift += 7
        if not b & 0x80:
            break
    if n > 1 << 20:
        raise ValueError("message too large")
    return dec(_exact(sock, n))


# Certificates --------------------------------------------------------------------------------------------------

def ensure_cert(d):
    d = Path(d)
    d.mkdir(parents=True, exist_ok=True)
    cert, key = d / "cert.pem", d / "key.pem"
    if not cert.exists() or not key.exists():
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(key),
                        "-out", str(cert), "-days", "7300", "-subj", "/CN=tv-companion"],
                       check=True, capture_output=True)
        os.chmod(key, 0o600)
    return cert, key


def rsa_numbers(data, der=False):
    """(modulus bytes, exponent bytes) of a certificate, through the openssl CLI."""
    form = ["-inform", "DER"] if der else []
    run = lambda *a: subprocess.run(["openssl", "x509", "-noout", *form, *a], input=data, capture_output=True,
                                    check=True).stdout.decode()
    mod = re.search(r"Modulus=([0-9A-Fa-f]+)", run("-modulus")).group(1)
    exp = int(re.search(r"Exponent:\s*(\d+)", run("-text")).group(1))
    if len(mod) % 2:
        mod = "0" + mod
    return bytes.fromhex(mod), exp.to_bytes((exp.bit_length() + 7) // 8, "big")


def tls(cert, key):
    c = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    c.check_hostname = False
    c.verify_mode = ssl.CERT_NONE        # the TV's certificate is self-signed; pairing is what binds the two
    c.load_cert_chain(cert, key)
    return c


# Pairing -------------------------------------------------------------------------------------------------------

class PairingError(Exception):
    pass


class Pairing:
    """start() makes the TV show a code; finish(code) completes it. One at a time."""

    def __init__(self, host, cert, key, name="Family TV page"):
        self.host, self.cert, self.key, self.name = host, cert, key, name
        self.sock = None
        self.started = 0.0

    def _ask(self, payload, want):
        send_msg(self.sock, [(1, 2), (2, 200)] + payload)
        m = recv_msg(self.sock)
        status = first(m, 2)
        if status != 200:
            raise PairingError({402: "wrong code", 401: "the TV refused the pairing"}.get(status, f"status {status}"))
        if want not in m:
            raise PairingError(f"unexpected reply {sorted(m)}")
        return m

    def start(self):
        self.close()
        raw = socket.create_connection((self.host, PAIR_PORT), timeout=10)
        self.sock = tls(self.cert, self.key).wrap_socket(raw)
        self.sock.settimeout(15)
        hexsix = [(1, 3), (2, 6)]                         # encoding: hexadecimal, 6 symbols
        self._ask([(10, [(1, "atvremote"), (2, self.name)])], 11)
        self._ask([(20, [(1, hexsix), (3, 1)])], 20)      # we take the input role: the code is typed here
        self._ask([(30, [(1, hexsix), (2, 1)])], 31)
        self.started = time.time()

    def finish(self, code):
        code = (code or "").strip().upper()
        if not re.fullmatch(r"[0-9A-F]{6}", code):
            raise PairingError("the code is 6 characters, 0-9 and A-F")
        if not self.sock:
            raise PairingError("start pairing first")
        cm, ce = rsa_numbers(Path(self.cert).read_bytes())
        sm, se = rsa_numbers(self.sock.getpeercert(binary_form=True), der=True)
        digest = hashlib.sha256(cm + ce + sm + se + bytes.fromhex(code[2:])).digest()
        if digest[0] != int(code[:2], 16):
            raise PairingError("wrong code")
        try:
            self._ask([(40, [(1, digest)])], 41)
        finally:
            self.close()

    def close(self):
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass
        self.sock = None


# The remote ----------------------------------------------------------------------------------------------------

class Remote:
    """Holds the connection on 6466 open in a thread, answering the TV's pings, and reconnects with backoff."""

    def __init__(self, host, cert, key, log=lambda s: None):
        self.host, self.certfile, self.keyfile, self.log = host, cert, key, log   # not self.key: that's the method
        self.sock = None
        self.wlock = threading.Lock()
        self.kick = threading.Event()
        self.ready = threading.Event()
        self.on = None
        self.volume = None            # {"level", "max", "muted"}
        self.error = None
        self.app = None
        self.ime = [0, 0]             # IME counter and field counter, from the TV's last IME message
        self.thread = None

    def start(self):
        if not self.thread:
            self.thread = threading.Thread(target=self._loop, daemon=True, name="atvremote")
            self.thread.start()

    def state(self):
        return {"connected": self.ready.is_set(), "on": self.on, "volume": self.volume, "error": self.error}

    def _loop(self):
        delay = 2
        while True:
            try:
                self._session()
                delay = 2
            except Exception as e:  # noqa: BLE001 - any failure means reconnect
                if self.ready.is_set() or self.error != str(e):
                    self.log(f"remote: {e}")
                self.error = str(e) or type(e).__name__
            self.ready.clear()
            self.sock = None
            self.kick.wait(delay)
            if self.kick.is_set():
                self.kick.clear()
                delay = 2
            else:
                delay = min(delay * 2, 60)

    def _session(self):
        raw = socket.create_connection((self.host, REMOTE_PORT), timeout=8)
        raw.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        for opt, v in (("TCP_KEEPIDLE", 30), ("TCP_KEEPINTVL", 10), ("TCP_KEEPCNT", 3)):
            if hasattr(socket, opt):
                raw.setsockopt(socket.IPPROTO_TCP, getattr(socket, opt), v)
        sock = tls(self.certfile, self.keyfile).wrap_socket(raw)
        sock.settimeout(None)
        self.sock = sock
        try:
            while True:
                self._handle(recv_msg(sock))
        finally:
            self.ready.clear()
            try:
                sock.close()
            except OSError:
                pass

    def _send(self, fields):
        sock = self.sock
        if not sock:
            raise ConnectionError("not connected to the TV")
        with self.wlock:
            send_msg(sock, fields)

    def _handle(self, m):
        if 1 in m:                                      # configure: tell it who we are
            info = [(1, "tv-companion"), (2, "family-home-tv"), (3, 1), (4, "1"), (5, "atvremote"), (6, "1.0.0")]
            self._send([(1, [(1, FEATURES), (2, info)])])
        if 2 in m:                                      # set active
            self._send([(2, [(1, FEATURES)])])
            self.error = None
            self.ready.set()
        if 3 in m:
            self.log(f"remote: the TV reported an error {dec(m[3][0])}")
        if 8 in m:                                      # ping
            self._send([(9, [(1, first(dec(m[8][0]), 1, 0))])])
        if 20 in m:                                     # IME key inject: the focused field
            tf = dec(first(dec(m[20][0]), 2, b""))
            self.ime[1] = first(tf, 1, self.ime[1])
        if 21 in m:                                     # IME batch edit
            b = dec(m[21][0])
            self.ime = [first(b, 1, self.ime[0]), first(b, 2, self.ime[1])]
        if 40 in m:                                     # start: the screen is on or off
            self.on = bool(first(dec(m[40][0]), 1, 0))
        if 50 in m:                                     # volume
            v = dec(m[50][0])
            self.volume = {"level": first(v, 7, 0), "max": first(v, 6, 0), "muted": bool(first(v, 8, 0))}

    def wait_ready(self, timeout=4):
        if not self.ready.is_set():
            self.kick.set()
        return self.ready.wait(timeout)

    def key(self, name, direction=SHORT):
        code = KEYS[name]
        if not self.wait_ready():
            raise ConnectionError(self.error or "not connected to the TV")
        self._send([(10, [(1, code), (2, direction)])])

    def text(self, value):
        if not self.wait_ready():
            raise ConnectionError(self.error or "not connected to the TV")
        n = len(value)
        edit = [(1, 1), (2, [(1, n - 1), (2, n - 1), (3, value)])]
        self._send([(21, [(1, self.ime[0]), (2, self.ime[1]), (3, edit)])])
