#!/usr/bin/env python3
"""Companion server for the family TV: one settings document, shared by the phone page and the TV.

    server.py [--port 8765] [--data DIR]
    server.py --data DIR --set-password      set the parent password (asks for it; or reads it from stdin)

Two kinds of caller, told apart by path:

  /, /api/...   the phone page, for a parent. It asks for the parent password (/login) and keeps a session cookie
                for SESSION_DAYS days; the password is stored as a scrypt hash in DIR/parent_password, the sessions
                as SHA-256 hashes in DIR/sessions.json. Until a password is set the page refuses everyone. Wrong
                passwords lock the login for a while, growing to LOCK_MAX_S. With TRUST_PROXY_AUTH=1 the server
                does no login of its own and trusts the proxy in front (Authelia or similar forward auth) for
                every page request, taking the user's name from Remote-User: only ever behind such a proxy.
  /tv/...       the TV. Authenticated by a bearer token (the file TV_TOKEN_FILE names, TV_TOKEN, or DIR/tv_token);
                only its SHA-256 is compared.

PIN requests: while a PIN screen is open the TV registers it (PUT /tv/ask) and polls GET /tv/ask?id=... every 2 s,
so a parent can Allow it from the page (PUT /api/ask) without typing the PIN in front of the children. "Ask a parent"
on that screen sends the same id with asked=true, which also sends a phone alert through Discord or ntfy when
either is set up (at most once per PING_GAP seconds; see Notifier). Leaving the screen cancels it (DELETE /tv/ask?id=...); a request the TV
stops polling for ASK_STALE seconds lapses. One request at a time, the newest wins; an Allow is good for that one
request. An Allow may carry minutes (ALLOW_MINUTES): the TV then ends the unlock after that long, even mid-visit;
without them it lasts the visit, as a PIN does. In memory only: a restart drops them, and the PIN still works.

The document has a revision. Whoever writes bumps it; last write wins. The TV holds GET /tv/wait open (up to WAIT_S
seconds); it answers the moment the page changes something (settings, a message, a snapshot request), and the TV then
pulls with the revision it last applied and gets the document only when the server's is newer. The gatekeeper also
syncs once a minute, in case a wait was lost. When the parent changes something on the TV,
the TV pushes its document up and the server takes it as the new revision. The TV also reports what it has
(installed apps, built-in themes) so the page can list them by name.

Status and activity: the TV reports what is on screen (PUT /tv/status: the app in front, the screen, and the title
from Android's media session where the app publishes one) and what happened on it (PUT /tv/event: a PIN unlock, a
lockout). The server keeps the current status in memory and an activity log of the last ACTIVITY_DAYS days in
DIR/activity.json, which the page reads from /api/activity.

Snapshots: PUT /api/snapshot asks; the TV hears it through /tv/wait, takes a screenshot (its accessibility service
can) and uploads a JPEG to PUT /tv/snapshot?id=...; the page fetches /api/snapshot and /api/snapshot.jpg. Kept in
memory only, for SNAP_KEEP seconds. Protected video (Netflix, Disney+, live TV, HDMI) comes out black; the TV says so.

Remote: the Remote tab sends key presses and text through the TV's own remote service (atvremote.py, the protocol
the Google TV phone app uses), not through the launcher. PUT /api/remote/pair starts pairing (the TV shows a code)
and PUT /api/remote/pair {code} finishes it; the client certificate and a 'paired' marker live in DIR/remote/.
PUT /api/remote {key} or {text}; GET /api/remote is the connection state.

Alerts: PUT /api/alert-test sends a test alert to each channel set up (Notifier) and answers which took it; at
most one every 10 s. /api/state lists the channels under "alerts".

PIN: PUT /api/pin {pin} sets a new parent PIN on the TV, for a forgotten one. The server hashes it the way the
launcher does (pin_hash) and sends only the hash, as a "pin" command; the TV stores it, clears any lockout and
says so on screen. The activity log and the alert channels record that it changed, never the PIN or its hash.

Backgrounds: PUT /api/backgrounds with a JPEG adds a picture for Home (the page sizes it to the screen first) and
DELETE /api/backgrounds?id=... removes one; both change the settings' "backgrounds" list, so the TV hears it like any
change and fetches the files from /tv/backgrounds/<id>.jpg. The page shows them from /api/backgrounds/<id>.jpg.
"background_source" picks the look's wallpapers or these, without removing either. Kept in DIR/backgrounds/.

Standard library only (plus the openssl CLI the image has), so the container is just python:3-slim.
"""
import argparse
import datetime as dt
import getpass
import secrets
import hashlib
import hmac
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import atvremote

HERE = Path(__file__).resolve().parent
VERSION_NAME = re.compile(r"^[0-9][0-9A-Za-z.+-]{0,39}$")
# This page's own version, shown on its TV tab. A release bumps it with the add-on's (tests check they match).
PAGE_VERSION = "1.5.0"
FIRST_REMOTE_UPDATE = 110302   # the first launcher that knows the update command
PKG = re.compile(r"^[A-Za-z0-9_.]{1,200}(/[A-Za-z0-9_.$]{1,200})?$")
HHMM = re.compile(r"^([01]\d|2[0-3]):[0-5]\d$")
ACCESS = ("pin", "free", "open")
ICONS = {"/tv/icons/icon.svg": "image/svg+xml", "/tv/icons/icon-192.png": "image/png",
         "/tv/icons/icon-512.png": "image/png", "/tv/icons/apple-touch-icon.png": "image/png",
         "/tv/icons/manifest.webmanifest": "application/manifest+json"}
LOCK = threading.Lock()
ASK_STALE, PING_GAP = 20, 60
ASK_ID = re.compile(r"^[A-Za-z0-9-]{8,64}$")
INPUT_TILES = ("xbox", "switch", "steamlink", "pc")   # the launcher's four input tile slots
INPUT_ID = re.compile(r"^[A-Za-z0-9_.-]{1,60}$")      # the last part of a TV input id, such as HW15

DEFAULTS = {
    "window_on": True,
    "window_skip": None,          # YYYY-MM-DD, the start date of the one free time skipped
    "window_start": "00:00",       # start equal to end: no hours set yet
    "window_end": "00:00",
    "relock_minutes": 30,
    "access": {},                 # package -> pin | free | open; a package not listed keeps the TV's own value
    "look": None,                 # a built-in theme name
    "bonus_until": None,          # Free time now: an ISO instant it ends at, or null
    "locked": False,              # Lock now: everything asks for the PIN
    "volume_max": None,           # 1..100: the TV pulls the volume back to this; null for no limit
    "volume_steps": [],           # [{"from": HH:MM, "max": 1..100, "set": true?}]: the limit by time of day, each until the next
                                  # (round past midnight); empty for volume_max all day
    "sleep_at": None,             # sleep timer: an ISO instant the TV turns itself off at, or null
    "inputs": None,               # input tiles: {tile: {"input": the TV's input id suffix or null, "pin": bool}};
                                  # null until the TV sends them
    "limits": None,               # daily limits: {package: minutes a day}; null until the TV sends them
    "bed_on": True,               # bedtime: every night from bed_start to bed_end everything asks for the PIN
    "bed_dim": True,              # the screen dims over the five minutes before bedtime
    "restart_weekly": False,      # the TV restarts early on Sunday while in standby (its audio service wedges)
    "restart_nightly": False,     # with restart_weekly: every night at 3, not only Sunday (launcher 1.5.0)
    "bed_off": 0,                 # minutes after bedtime starts that the TV turns off (sleep timer); 0 for never
    "bed_start": "00:00",         # start equal to end: no bedtime set
    "bed_end": "00:00",
    "bed_skip": None,             # YYYY-MM-DD, the night (by its start date) bedtime is skipped
    "window_weekend": None,       # {"start", "end"}: Saturday and Sunday's free time; null for the same every day
    "bed_weekend": None,          # {"start", "end"}: Friday and Saturday nights' bedtime; null for the same
    "limit_extra": None,          # {"day": YYYY-MM-DD, "minutes": {package: n}}: extra minutes on that day's limits
    "backgrounds": [],            # the household's own pictures for Home, as ids of DIR/backgrounds/<id>.jpg (BG_MAX)
    "background_source": "look",  # "look": the look's own wallpapers; "mine": the pictures above, kept either way
    "background_minutes": 15,     # how often Home moves to the next of the pictures (BG_MINUTES)
    "profiles": [],               # children: [{"id", "name", "access", "limits", "bed_start", "bed_end",
                                  # "bed_weekend", "limit_extra", "pins": {tile: bool}}]; the rules above are the
                                  # household's, used when nobody picked a name on the TV
}
PROFILE_ID = re.compile(r"^[a-z0-9]{1,12}$")
MAX_PROFILES, PROFILE_NAME = 6, 24
# A child's picture; null means the one avatar_for() picks from the id, the same on the TV and the page.
AVATARS = ("🦊", "🐼", "🦁", "🐸", "🐙", "🦄", "🐯", "🐧")
WEEKEND_DAYS, WEEKEND_NIGHTS = (5, 6), (4, 5)   # date.weekday(): free time Sat and Sun, bedtime Fri and Sat nights
BED_OFF_CHOICES = (0, 15, 30, 60)  # the launcher's FamilyPolicy.BED_OFF_CHOICES
ALLOW_MINUTES = (15, 30, 60)      # an Allow for this long; none for the visit
BG_ID = re.compile(r"^[0-9a-f]{12}$")
BG_MAX, BG_BYTES = 40, 3 * 1024 * 1024   # pictures kept, and the size of each: the page sends 1920x1080 JPEGs
BG_MINUTES = (1, 5, 15, 60, 240, 1440)
PIN_ITERATIONS = 20_000          # the launcher's FamilyPin.ITERATIONS
PIN_FORMAT = re.compile(r"^[0-9]{4,8}$")
COMMANDS = ("home", "off", "on", "volume", "mute", "unmute", "input", "menu", "sources", "profile", "restart")
# Remote keys the TV's remote service drops (its key map lacks them) or never sends: the launcher opens their
# panel instead, as a command.
VIA_LAUNCHER = {"menu": "menu", "input": "sources"}
MSG_MAX, MSG_TTL = 140, 300
WAIT_S = 45                       # under Cloudflare's 100 s and Traefik's timeouts
ACTIVITY_DAYS, ACTIVITY_MAX = 8, 5000
SNAP_MAX, SNAP_KEEP, SNAP_ASK_S = 4 * 1024 * 1024, 600, 60
EVENT_KINDS = ("unlock", "lockout", "parent", "who", "restart")
# TV health: what the launcher reports as off (FamilyHealth.java), and how the alert and the log name it.
HEALTH = {"gate": "the PIN gatekeeper", "homekey": "the Home button", "media": "show titles",
          "perm": "the self-repair permission", "home": "the home screen", "pin": "the parent PIN"}
STALE_S = 180                     # a TV that hasn't reported for this long is treated as off
SILENT_S = 600                    # screen on this long with no report from the launcher: alert
SESSION_DAYS, SESSIONS_MAX = 30, 20
COOKIE = "fht_session"
LOCK_AFTER, LOCK_MAX_S = 5, 900   # wrong passwords before the login locks; the longest lock


def pin_hash(pin, salt=None):
    """The launcher's FamilyPin.hash: "iterations:salt:hash", PBKDF2-HMAC-SHA256, 16-byte salt, base64."""
    import base64
    salt = salt or secrets.token_bytes(16)
    key = hashlib.pbkdf2_hmac("sha256", pin.encode(), salt, PIN_ITERATIONS, 32)
    return f"{PIN_ITERATIONS}:{base64.b64encode(salt).decode()}:{base64.b64encode(key).decode()}"


class Auth:
    """The parent login: one password, sessions as cookies. trust_proxy turns it off (forward auth in front)."""

    def __init__(self, data, trust_proxy=False):
        self.trust_proxy = trust_proxy
        self.pw_path, self.sess_path = data / "parent_password", data / "sessions.json"
        self.lock = threading.Lock()
        self.fails, self.locked_until = 0, 0.0
        try:
            self.sessions = json.loads(self.sess_path.read_text()) if self.sess_path.exists() else {}
        except (OSError, ValueError):
            self.sessions = {}

    def has_password(self):
        return self.pw_path.exists() and self.pw_path.read_text().strip() != ""

    @staticmethod
    def _hash(pw, salt, n=2 ** 14, r=8, p=1):
        return hashlib.scrypt(pw.encode(), salt=salt, n=n, r=r, p=p, maxmem=64 * 1024 * 1024, dklen=32)

    def set_password(self, pw):
        if len(pw) < 8:
            raise ValueError("at least 8 characters")
        salt = os.urandom(16)
        line = f"scrypt$16384$8$1${salt.hex()}${self._hash(pw, salt).hex()}"
        tmp = self.pw_path.with_suffix(".tmp")
        tmp.write_text(line)
        os.chmod(tmp, 0o600)
        tmp.replace(self.pw_path)
        with self.lock:                           # a new password ends every session
            self.sessions = {}
            self._save()

    def _check(self, pw):
        try:
            _, n, r, p, salt, want = self.pw_path.read_text().strip().split("$")
            got = self._hash(pw, bytes.fromhex(salt), int(n), int(r), int(p))
            return hmac.compare_digest(got, bytes.fromhex(want))
        except (OSError, ValueError):
            return False

    def login(self, pw):
        """A new session token, or raises ValueError with what to tell the parent."""
        with self.lock:
            wait = self.locked_until - time.time()
            if wait > 0:
                raise ValueError(f"Too many tries. Try again in {int(wait // 60) + 1} min.")
        ok = self._check(pw or "")
        with self.lock:
            if not ok:
                self.fails += 1
                if self.fails >= LOCK_AFTER:
                    self.locked_until = time.time() + min(60 * 2 ** (self.fails - LOCK_AFTER), LOCK_MAX_S)
                raise ValueError("Wrong password.")
            self.fails = 0
            token = secrets.token_urlsafe(32)
            now = time.time()
            self.sessions = {k: v for k, v in self.sessions.items() if v > now}
            while len(self.sessions) >= SESSIONS_MAX:
                self.sessions.pop(min(self.sessions, key=self.sessions.get))
            self.sessions[hashlib.sha256(token.encode()).hexdigest()] = now + SESSION_DAYS * 86400
            self._save()
            return token

    def valid(self, token):
        if not token:
            return False
        exp = self.sessions.get(hashlib.sha256(token.encode()).hexdigest())
        return bool(exp and exp > time.time())

    def logout(self, token):
        with self.lock:
            if token and self.sessions.pop(hashlib.sha256(token.encode()).hexdigest(), None):
                self._save()

    def _save(self):
        tmp = self.sess_path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.sessions))
        os.chmod(tmp, 0o600)
        tmp.replace(self.sess_path)


LOGIN_HTML = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Family Home TV</title>
<link rel="icon" href="tv/icons/icon.svg"><link rel="apple-touch-icon" href="tv/icons/apple-touch-icon.png">
<link rel="manifest" href="tv/icons/manifest.webmanifest">
<style>:root{color-scheme:light dark;--bg:#f6f6f8;--fg:#1c1c22;--card:#fff;--line:#d8d8e0;--accent:#5b5bd6;--bad:#c62828}
@media (prefers-color-scheme:dark){:root{--bg:#121216;--fg:#ececf1;--card:#1d1d24;--line:#33333d;--accent:#8b8bf0;--bad:#ef6b6b}}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.4 system-ui,sans-serif;display:grid;place-items:center;min-height:100vh}
form{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:24px;width:min(340px,calc(100vw - 32px));box-sizing:border-box}
h1{font-size:20px;margin:0 0 16px}input,button{font:inherit;width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid var(--line);background:var(--bg);color:var(--fg)}
button{margin-top:12px;background:var(--accent);color:#fff;border:0}p{margin:12px 0 0}.bad{color:var(--bad)}</style></head>
<body><form method="post" action="login"><h1>Family Home TV</h1>{body}</form></body></html>"""


class Hub:
    """A change counter the TV waits on. It starts at the boot time in ms, so a restart never repeats a value."""

    def __init__(self):
        self.v = int(time.time() * 1000)
        self.cond = threading.Condition()

    def bump(self):
        with self.cond:
            self.v += 1
            self.cond.notify_all()

    def wait(self, have, timeout):
        with self.cond:
            self.cond.wait_for(lambda: self.v != have, timeout)
            return self.v


class Activity:
    """What happened on the TV, newest last, as small dicts: {"t": epoch s, "k": kind, ...}."""

    def __init__(self, path):
        self.path = path
        try:
            self.events = json.loads(path.read_text()) if path.exists() else []
        except ValueError:
            self.events = []

    def add(self, kind, at=None, **fields):
        t = time.time()
        self.events.append(dict(fields, t=round(at or t), k=kind))
        cut = t - ACTIVITY_DAYS * 86400
        self.events = [e for e in self.events if e["t"] >= cut][-ACTIVITY_MAX:]
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.events))
        os.replace(tmp, self.path)


# Screen time and the weekly summary ------------------------------------------------------------------------------
IDLE = {"Clock (idle)"}                                  # not screen time; the page leaves it out too
# The launcher's own screens and the TV's system screens: not screen time either, since what a parent wants to know
# is the time in apps and inputs (a TV left on Home counted 2 hours a day, 2026-12-07). Kept in the log, not counted.
OWN_SCREENS = {"Home", "PIN screen", "Parent area", "Settings", "Package installer"}
NOT_COUNTED = IDLE | OWN_SCREENS
WEEKDAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")


ANYONE = object()


def screen_minutes(events, now_s, last_seen=None, who=ANYONE):
    """{local date: {label: minutes}}, the page's rule: each app runs from its "app" line to the next "app" or "off",
    the last one until the TV's last report (or now); a stretch over midnight is split between the two days. who
    keeps only the time of one child (their name), or of nobody picked (None)."""
    segs, cur = [], None
    for e in events:
        if e.get("k") not in ("app", "off"):
            continue
        if cur:
            segs.append((cur[0], cur[1], e["t"], cur[2]))
            cur = None
        if e["k"] == "app":
            cur = (e.get("label") or e.get("pkg") or "Something", e["t"], e.get("who"))
    if cur:
        segs.append((cur[0], cur[1], last_seen or now_s, cur[2]))
    days = {}
    for label, a, end, by in segs:
        if who is not ANYONE and by != who:
            continue
        while a < end:
            d = dt.datetime.fromtimestamp(a).date()
            midnight = dt.datetime.combine(d + dt.timedelta(days=1), dt.time()).timestamp()
            b = min(end, midnight)
            day = days.setdefault(d, {})
            day[label] = day.get(label, 0) + (b - a) / 60
            a = b
    return days


def in_window(start, end, on, skip, now_local, alt=None, alt_days=()):
    """The launcher's daily-window rule: end exclusive, past midnight when end < start, one occurrence skipped by the
    date it starts on. alt ({"start", "end"}) gives other hours to occurrences starting on alt_days (weekday numbers);
    equal hours mean none then."""
    if not on:
        return False
    t, d = now_local.strftime("%H:%M"), now_local.date()

    def hours(day):
        return (alt["start"], alt["end"]) if alt and day.weekday() in alt_days else (start, end)

    occ = None
    a, b = hours(d)
    if a != b and (a <= t < b if a < b else t >= a):
        occ = d
    y = d - dt.timedelta(days=1)
    a, b = hours(y)
    if occ is None and a != b and a > b and t < b:
        occ = y
    return occ is not None and occ.isoformat() != skip


HA_ACTIONS = ("lock", "unlock", "free_time", "end_free_time", "message")


def hm(m):
    m = round(m)
    return f"{m} min" if m < 60 else f"{m // 60} h {m % 60:02d} min"


def weekly_summary(events, now_s, last_seen=None):
    """(title, text) for the seven days up to now."""
    today = dt.datetime.fromtimestamp(now_s).date()
    week = [today - dt.timedelta(days=i) for i in range(6, -1, -1)]
    days = screen_minutes(events, now_s, last_seen)
    per_day, apps = {}, {}
    for d in week:
        for label, m in days.get(d, {}).items():
            if label in NOT_COUNTED:
                continue
            per_day[d] = per_day.get(d, 0) + m
            apps[label] = apps.get(label, 0) + m
    total = sum(per_day.values())
    cut = dt.datetime.combine(week[0], dt.time()).timestamp()
    recent = [e for e in events if e["t"] >= cut]
    asked = sum(1 for e in recent if e.get("k") == "asked")
    lockouts = sum(1 for e in recent if e.get("k") == "lockout")
    lines = [f"Screen time: {hm(total)}, {hm(total / 7)} a day on average."]
    top = sorted(((m, l) for l, m in apps.items() if m >= 1), reverse=True)[:5]
    if top:
        lines.append("Most: " + ", ".join(f"{l} {hm(m)}" for m, l in top) + ".")
    if per_day:
        d, m = max(per_day.items(), key=lambda x: x[1])
        lines.append(f"Busiest day: {d.strftime('%A')}, {hm(m)}.")
    names = sorted({e["who"] for e in events if e.get("k") == "app" and e.get("who") and e["t"] >= cut})
    if names:
        each = []
        for n in names + [None]:
            d = screen_minutes(events, now_s, last_seen, who=n)
            m = sum(v for day in week for l, v in d.get(day, {}).items() if l not in NOT_COUNTED)
            if m >= 1:
                each.append(f"{n or 'Everyone'} {hm(m)}")
        lines.append("By child: " + ", ".join(each) + ".")
    lines.append(f"Asked a parent {asked} time{'s' if asked != 1 else ''}"
                 + (f"; wrong-PIN lockouts: {lockouts}." if lockouts else "."))
    title = f"TV this week ({week[0].strftime('%b %-d')} to {today.strftime('%b %-d')})"
    return title, " ".join(lines)


def parse_when(spec):
    """'sun 19:00' -> (6, 19, 0); None for 'off' or an empty value."""
    if not spec or spec.strip().lower() == "off":
        return None
    m = re.match(r"^\s*([a-z]{3})[a-z]*\s+(\d{1,2}):(\d{2})\s*$", spec.lower())
    if not m or m.group(1) not in WEEKDAYS or int(m.group(2)) > 23 or int(m.group(3)) > 59:
        raise ValueError("WEEKLY_SUMMARY must look like 'sun 19:00', or 'off'")
    return WEEKDAYS.index(m.group(1)), int(m.group(2)), int(m.group(3))


def summary_due(when, now_local, last_sent):
    """True from the set time on its weekday until the end of that day, once per date."""
    if when is None:
        return False
    wd, h, mi = when
    return (now_local.weekday() == wd and (now_local.hour, now_local.minute) >= (h, mi)
            and last_sent != now_local.date().isoformat())


def short(v, n):
    return None if v is None else " ".join(str(v).split())[:n] or None


def settings_events(old, new, by, activity):
    """Activity lines for the changes a parent cares to see: the lock and free time now."""
    if bool(old.get("locked")) != bool(new.get("locked")):
        activity.add("lock", on=bool(new.get("locked")), by=by)
    if old.get("bonus_until") != new.get("bonus_until"):
        activity.add("free", until=new.get("bonus_until"), by=by)
    if old.get("sleep_at") != new.get("sleep_at") and by != "tv":   # the TV clears it when it fires
        activity.add("sleep", at=None, until=new.get("sleep_at"), by=by)
    if old.get("volume_max") != new.get("volume_max"):
        activity.add("volmax", v=new.get("volume_max"), by=by)
    if bool(old.get("restart_weekly")) != bool(new.get("restart_weekly")):
        activity.add("restartweekly", on=bool(new.get("restart_weekly")), by=by)
    if bool(old.get("restart_nightly")) != bool(new.get("restart_nightly")):
        activity.add("restartnightly", on=bool(new.get("restart_nightly")), by=by)
    if (old.get("volume_steps") or []) != (new.get("volume_steps") or []):
        activity.add("volsteps", steps=new.get("volume_steps") or [], by=by)
    if old.get("background_source", "look") != new.get("background_source", "look"):
        activity.add("bgsource", mine=new.get("background_source") == "mine", by=by)


def now():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="seconds")


class Asks:
    """The one open PIN request from the TV, kept in memory."""

    def __init__(self):
        self.cur = None           # {"id", "pkg", "label", "at", "seen", "asked", "state"}
        self.pinged_at = 0.0      # state: pending | allowed | denied | used | expired

    def expire(self, t):
        if self.cur and self.cur["state"] in ("pending", "allowed") and t - self.cur["seen"] > ASK_STALE:
            self.cur["state"] = "expired"

    def register(self, rid, pkg, label, asked, t, reason=None, who=None):
        """The TV's PIN screen is open (asked=False) or the child pressed Ask a parent (asked=True), with the reason
        they picked. True when Discord should hear about it."""
        self.expire(t)
        if not self.cur or self.cur["id"] != rid:
            self.cur = {"id": rid, "pkg": pkg, "label": label, "at": t, "seen": t, "asked": False, "state": "pending",
                        "reason": None, "who": who}
        c = self.cur
        c["seen"] = t
        if asked and reason:
            c["reason"] = reason
        if not asked or c["asked"] or c["state"] != "pending":
            return False
        c["asked"] = True
        if t - self.pinged_at < PING_GAP:
            return False
        self.pinged_at = t
        return True

    def poll(self, rid, t):
        """The TV's view of its request: (state, minutes). An Allow is handed over once, then the request is used
        up; its minutes are None for an Allow that lasts the visit."""
        self.expire(t)
        if not self.cur or self.cur["id"] != rid:
            return "expired", None
        self.cur["seen"] = t
        state = self.cur["state"]
        if state == "allowed":
            self.cur["state"] = "used"
            return state, self.cur.get("minutes")
        return state, None

    def cancel(self, rid):
        if self.cur and self.cur["id"] == rid:
            self.cur = None

    def answer(self, rid, allow, t, minutes=None):
        self.expire(t)
        if not self.cur or self.cur["id"] != rid or self.cur["state"] != "pending":
            return False
        self.cur["state"] = "allowed" if allow else "denied"
        self.cur["minutes"] = minutes if allow else None
        return True

    def public(self, t):
        self.expire(t)
        if not self.cur or self.cur["state"] != "pending":
            return None
        c = self.cur
        return {"id": c["id"], "pkg": c["pkg"], "label": c["label"], "asked": c["asked"], "reason": c.get("reason"),
                "who": c.get("who"),
                "at": dt.datetime.fromtimestamp(c["at"], dt.timezone.utc).isoformat(timespec="seconds")}


def wake_on_lan(mac, ip=None):
    """Best effort: a magic packet to the LAN broadcast and to the TV's address. Many TVs ignore it in deep
    standby; harmless either way."""
    try:
        raw = bytes.fromhex(mac.replace(":", "").replace("-", ""))
        if len(raw) != 6:
            return
        pkt = b"\xff" * 6 + raw * 16
        import socket
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as so:
            so.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            for target in filter(None, ("255.255.255.255", ip)):
                for port in (9, 7):
                    try:
                        so.sendto(pkt, (target, port))
                    except OSError:
                        pass
    except ValueError:
        pass


def update_offer(folder):
    """The launcher build offered to the TV: DATA/update/update.apk with update.json beside it ({"name", "code",
    "sha256"}, written by family/tools/offer-update.sh). None when there is none or it doesn't add up."""
    if folder is None:
        return None
    try:
        meta = json.loads((folder / "update.json").read_text())
        apk = folder / "update.apk"
        name, code, sha = meta["name"], meta["code"], meta["sha256"]
        if not (isinstance(code, int) and not isinstance(code, bool) and 0 < code < 2**31 and isinstance(sha, str)
                and re.fullmatch(r"[0-9a-f]{64}", sha) and isinstance(name, str) and VERSION_NAME.match(name)
                and apk.is_file()):
            return None
        return {"name": name, "code": code, "sha256": sha, "size": apk.stat().st_size}
    except (OSError, ValueError, KeyError, TypeError):
        return None


def health_from_log(events):
    """The TV health ids off as the log last recorded them, so a restart neither logs nor alerts them again; None
    when the log has no TV health yet."""
    off = None
    for e in events:
        if e.get("k") == "health":
            off = (set(off or ()) | set(e.get("off") or ())) - set(e.get("on") or ())
    return None if off is None else sorted(off)


class Notifier:
    """Phone alerts, best effort and off the request thread: a failed post never blocks the TV.

    Discord: DISCORD_WEBHOOK_FILE names a file holding a channel webhook URL. ntfy (ntfy.sh or your own server):
    NTFY_URL is the topic URL, such as https://ntfy.sh/a-long-random-topic, and NTFY_TOKEN_FILE optionally names a
    file holding an access token. NOTIFY_EVENTS picks what is sent: ask (a child pressed Ask a parent), lockout
    (too many wrong PINs), weekly (the summary WEEKLY_SUMMARY schedules) and silent (the remote sees the screen on
    but the launcher has stopped reporting, so the PIN may be off), pin (a new PIN was set from the companion app),
    health (the TV reports a protection newly off) and update (the TV reports a new launcher version); all seven
    by default.
    """
    EVENTS = ("ask", "lockout", "weekly", "silent", "pin", "health", "update")

    def __init__(self, discord=None, ntfy=None, ntfy_token=None, page=None, events=EVENTS):
        self.discord, self.ntfy, self.ntfy_token, self.page = discord, ntfy, ntfy_token, page
        self.events = set(events)

    def channels(self):
        return [n for n, on in (("Discord", self.discord), ("ntfy", self.ntfy)) if on]

    def send(self, event, title, text, priority=3, tags=()):
        if event not in self.events or not self.channels():
            return
        threading.Thread(target=self._post, args=(title, text, priority, tags), daemon=True).start()

    def test(self):
        """A test alert from the page, whatever NOTIFY_EVENTS says, sent now: {channel: None, or what went wrong}."""
        return self._post("Test alert", "Alerts from the TV's companion app reach this channel.", 3, ("white_check_mark",))

    def _post(self, title, text, priority, tags):
        page = self.page if self.page and self.page.startswith("http") else None
        out = {}
        if self.discord:
            body = {"content": f"📺 **{title}** {text}" + (f" {page}" if page else ""), "allowed_mentions": {"parse": []}}
            out["Discord"] = self._call("discord", self.discord, body, {})
        if self.ntfy:
            base, _, topic = self.ntfy.rstrip("/").rpartition("/")
            body = {"topic": topic, "title": title, "message": text, "priority": priority, "tags": list(tags)}
            if page:
                body["click"] = page
            headers = {"Authorization": "Bearer " + self.ntfy_token} if self.ntfy_token else {}
            out["ntfy"] = self._call("ntfy", base, body, headers)
        return out

    @staticmethod
    def _call(name, url, body, headers):
        """None when the channel took it, else a short reason (never the URL, which holds the webhook's secret)."""
        req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                     headers={"Content-Type": "application/json", "User-Agent": "tv-companion"} | headers)
        try:
            urllib.request.urlopen(req, timeout=10).close()
            return None
        except urllib.error.HTTPError as e:
            sys.stderr.write("%s alert failed: HTTP %s\n" % (name, e.code))
            return f"the channel answered {e.code}"
        except Exception as e:
            sys.stderr.write("%s alert failed: %s\n" % (name, type(e).__name__))
            return "could not reach it (" + type(e).__name__ + ")"


def _access(acc, where="access"):
    if not isinstance(acc, dict) or len(acc) > 500:
        raise ValueError(f"{where} must be an object")
    for pkg, a in acc.items():
        if not PKG.match(pkg) or a not in ACCESS:
            raise ValueError(f"{where}[{pkg!r}] must be one of {ACCESS}")
    return dict(acc)


def _limits(limits, where="limits"):
    if limits is None:
        return None
    if not isinstance(limits, dict) or len(limits) > 500:
        raise ValueError(f"{where} must be an object")
    for pkg, m in limits.items():
        if not PKG.match(pkg) or not isinstance(m, int) or isinstance(m, bool) or not 1 <= m <= 1440:
            raise ValueError(f"{where}[{pkg!r}] must be 1 to 1440 minutes")
    return dict(limits)


def _hhmm(v, where):
    if not isinstance(v, str) or not HHMM.match(v):
        raise ValueError(f"{where} must be HH:MM")
    return v


def _pair(h, where):
    if h is None:
        return None
    if not isinstance(h, dict) or not all(isinstance(h.get(x), str) and HHMM.match(h[x]) for x in ("start", "end")):
        raise ValueError(f"{where} must be {{\"start\": HH:MM, \"end\": HH:MM}} or null")
    return {"start": h["start"], "end": h["end"]}


VOLUME_STEPS_MAX = 6


def _volume_steps(steps):
    """The volume limit by time of day: at most six steps, each from a distinct HH:MM, sorted by time. A step with
    "set": true also turns the volume to its limit when it starts (or when the TV next wakes during it)."""
    if steps is None:
        return []
    if not isinstance(steps, list) or len(steps) > VOLUME_STEPS_MAX:
        raise ValueError(f"volume_steps must be a list of at most {VOLUME_STEPS_MAX}")
    out = {}
    for i, st in enumerate(steps):
        if not isinstance(st, dict):
            raise ValueError(f"volume_steps[{i}] must be {{\"from\": HH:MM, \"max\": 1 to 100}}")
        frm, mx = _hhmm(st.get("from"), f"volume_steps[{i}].from"), st.get("max")
        if not isinstance(mx, int) or isinstance(mx, bool) or not 1 <= mx <= 100:
            raise ValueError(f"volume_steps[{i}].max must be 1 to 100")
        if frm in out:
            raise ValueError(f"volume_steps has {frm} twice")
        if not isinstance(st.get("set", False), bool):
            raise ValueError(f"volume_steps[{i}].set must be true or false")
        out[frm] = {"from": frm, "max": mx} | ({"set": True} if st.get("set") else {})
    return [out[k] for k in sorted(out)]


def _extra(x, where="limit_extra"):
    if x is None:
        return None
    if not isinstance(x, dict) or not isinstance(x.get("minutes"), dict) or len(x["minutes"]) > 500:
        raise ValueError(f"{where} must be {{\"day\": YYYY-MM-DD, \"minutes\": {{package: n}}}} or null")
    try:
        dt.date.fromisoformat(x.get("day"))
    except (TypeError, ValueError):
        raise ValueError(f"{where}.day must be YYYY-MM-DD")
    for pkg, m in x["minutes"].items():
        if not PKG.match(pkg) or not isinstance(m, int) or isinstance(m, bool) or not 1 <= m <= 720:
            raise ValueError(f"{where}.minutes[{pkg!r}] must be 1 to 720")
    return {"day": x["day"], "minutes": dict(x["minutes"])}


def _profiles(ps):
    """The children's profiles: each a name and its own copy of the rules a child can have apart."""
    if ps is None:
        return []
    if not isinstance(ps, list) or len(ps) > MAX_PROFILES:
        raise ValueError(f"profiles must be a list of at most {MAX_PROFILES}")
    out, ids, names = [], set(), set()
    for i, p in enumerate(ps):
        w = f"profiles[{i}]"
        if not isinstance(p, dict) or not isinstance(p.get("id"), str) or not PROFILE_ID.match(p["id"]):
            raise ValueError(f"{w}.id must be 1 to 12 lowercase letters or digits")
        name = short(p.get("name"), PROFILE_NAME) if isinstance(p.get("name"), str) else None
        if not name:
            raise ValueError(f"{w}.name is required")
        if p["id"] in ids or name.lower() in names:
            raise ValueError(f"{w}: two children with the same id or name")
        ids.add(p["id"]); names.add(name.lower())
        pins = p.get("pins") or {}
        if not isinstance(pins, dict) or set(pins) - set(INPUT_TILES):
            raise ValueError(f"{w}.pins names the tiles " + ", ".join(INPUT_TILES))
        av = p.get("avatar")
        if av is not None and av not in AVATARS:
            raise ValueError(f"{w}.avatar must be one of the pictures, or null")
        out.append({"id": p["id"], "name": name, "avatar": av, "access": _access(p.get("access", {}), w + ".access"),
                    "limits": _limits(p.get("limits") or {}, w + ".limits"),
                    "bed_start": _hhmm(p.get("bed_start", DEFAULTS["bed_start"]), w + ".bed_start"),
                    "bed_end": _hhmm(p.get("bed_end", DEFAULTS["bed_end"]), w + ".bed_end"),
                    "bed_weekend": _pair(p.get("bed_weekend"), w + ".bed_weekend"),
                    "limit_extra": _extra(p.get("limit_extra"), w + ".limit_extra"),
                    "pins": {k: bool(v) for k, v in pins.items()}})
    return out


def validate(s):
    """A clean copy of a settings document, or ValueError naming the first bad field."""
    if not isinstance(s, dict):
        raise ValueError("settings must be an object")
    out = {}
    out["window_on"] = bool(s.get("window_on", True))
    skip = s.get("window_skip")
    if skip is not None:
        try:
            dt.date.fromisoformat(skip)
        except (TypeError, ValueError):
            raise ValueError("window_skip must be YYYY-MM-DD or null")
    out["window_skip"] = skip
    for k in ("window_start", "window_end"):
        v = s.get(k, DEFAULTS[k])
        if not isinstance(v, str) or not HHMM.match(v):
            raise ValueError(f"{k} must be HH:MM")
        out[k] = v
    r = s.get("relock_minutes", 30)
    if not isinstance(r, int) or not 1 <= r <= 1440:
        raise ValueError("relock_minutes must be 1 to 1440")
    out["relock_minutes"] = r
    out["access"] = _access(s.get("access", {}))
    look = s.get("look")
    if look is not None and (not isinstance(look, str) or not re.match(r"^[a-z0-9_-]{1,40}$", look)):
        raise ValueError("look must be a theme name")
    out["look"] = look
    bonus = s.get("bonus_until")
    if bonus is not None:
        try:
            end = dt.datetime.fromisoformat(str(bonus).replace("Z", "+00:00"))
            if end.tzinfo is None:
                raise ValueError
        except ValueError:
            raise ValueError("bonus_until must be an ISO time with a zone, or null")
        if end > dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=12):
            raise ValueError("bonus_until is at most 12 hours away")
        bonus = end.astimezone(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")
    out["bonus_until"] = bonus
    out["locked"] = bool(s.get("locked", False))
    vm = s.get("volume_max")
    if vm is not None and (not isinstance(vm, int) or not 1 <= vm <= 100):
        raise ValueError("volume_max must be 1 to 100, or null")
    out["volume_max"] = vm
    out["volume_steps"] = _volume_steps(s.get("volume_steps"))
    sleep = s.get("sleep_at")
    if sleep is not None:
        try:
            end = dt.datetime.fromisoformat(str(sleep).replace("Z", "+00:00"))
            if end.tzinfo is None:
                raise ValueError
        except ValueError:
            raise ValueError("sleep_at must be an ISO time with a zone, or null")
        if end > dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=24):
            raise ValueError("sleep_at is at most 24 hours away")
        sleep = end.astimezone(dt.timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")
    out["sleep_at"] = sleep
    tiles = s.get("inputs")
    if tiles is not None:
        if not isinstance(tiles, dict) or set(tiles) - set(INPUT_TILES):
            raise ValueError("inputs names the tiles " + ", ".join(INPUT_TILES))
        clean = {}
        for key, t in tiles.items():
            if not isinstance(t, dict):
                raise ValueError(f"inputs.{key} must be an object")
            src = t.get("input")
            if src is not None and (not isinstance(src, str) or not INPUT_ID.match(src)):
                raise ValueError(f"inputs.{key}.input must be an input id or null")
            clean[key] = {"input": src, "pin": bool(t.get("pin", False))}
        tiles = clean
    out["inputs"] = tiles
    out["limits"] = _limits(s.get("limits"))
    out["bed_on"] = bool(s.get("bed_on", True))
    out["bed_dim"] = bool(s.get("bed_dim", True))
    out["restart_weekly"] = bool(s.get("restart_weekly", False))
    out["restart_nightly"] = bool(s.get("restart_nightly", False))
    off = s.get("bed_off", 0)
    if off is None:
        off = 0
    if isinstance(off, bool) or not isinstance(off, int) or off not in BED_OFF_CHOICES:
        raise ValueError(f"bed_off must be one of {BED_OFF_CHOICES}")
    out["bed_off"] = off
    for k in ("bed_start", "bed_end"):
        out[k] = _hhmm(s.get(k, DEFAULTS[k]), k)
    bskip = s.get("bed_skip")
    if bskip is not None:
        try:
            dt.date.fromisoformat(bskip)
        except (TypeError, ValueError):
            raise ValueError("bed_skip must be YYYY-MM-DD or null")
    out["bed_skip"] = bskip
    for k in ("window_weekend", "bed_weekend"):
        out[k] = _pair(s.get(k), k)
    out["limit_extra"] = _extra(s.get("limit_extra"))
    out["profiles"] = _profiles(s.get("profiles"))
    bgs = s.get("backgrounds") or []
    if not isinstance(bgs, list) or len(bgs) > BG_MAX or not all(isinstance(b, str) and BG_ID.match(b) for b in bgs) \
            or len(set(bgs)) != len(bgs):
        raise ValueError(f"backgrounds must be at most {BG_MAX} distinct picture ids")
    out["backgrounds"] = bgs
    src = s.get("background_source", "look")
    if src not in ("look", "mine"):
        raise ValueError("background_source must be look or mine")
    out["background_source"] = src
    bm = s.get("background_minutes", DEFAULTS["background_minutes"])
    if isinstance(bm, bool) or bm not in BG_MINUTES:
        raise ValueError(f"background_minutes must be one of {BG_MINUTES}")
    out["background_minutes"] = bm
    return out


class Store:
    def __init__(self, path):
        self.path = path
        if path.exists():
            self.doc = json.loads(path.read_text())
            # A field added since this file was written reads as its default, not as missing.
            self.doc["settings"] = {**DEFAULTS, **self.doc.get("settings", {})}
        else:
            self.doc = {"rev": 0, "updated": None, "by": None, "settings": dict(DEFAULTS),
                        "tv": {"apps": [], "looks": [], "seen": None, "rev": None}}

    def save(self):
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.doc, indent=2))
        os.replace(tmp, self.path)

    def put_settings(self, settings, by, activity=None):
        new = validate(settings)
        if activity is not None:
            settings_events(self.doc["settings"], new, by, activity)
        self.doc["settings"] = new
        self.doc["rev"] += 1
        self.doc["updated"] = now()
        self.doc["by"] = by
        self.save()
        return self.doc["rev"]


class Handler(BaseHTTPRequestHandler):
    server_version = "family-companion"
    store = None
    token_sha = None
    asks = None
    message = None                # {"id": epoch ms, "text", "at": epoch s}; ids survive a restart's reset
    ha_sha = None                 # SHA-256 of the Home Assistant token; /ha/ refuses everything without it
    notifier = Notifier()         # no channels until main() reads the settings: silent
    alert_tested = 0.0            # when the page last sent a test alert
    pin_set = 0.0                 # when the page last sent a new PIN
    hub = None
    wol_mac = None
    wol_ip = None
    activity = None
    status = None                 # the TV's last report, plus "seen" (epoch s) and "since" (when the app came up)
    health_off = None             # the TV health ids last reported off; an alert goes out for each newly off
    tv_code = None                # the launcher version code last reported; a change is logged and alerted
    update_asked = 0.0            # when the app last asked the TV to update
    bg_dir = None                 # DATA/backgrounds: the household's pictures for Home
    update_dir = None             # DATA/update: a launcher build offered to the TV (update_offer)
    seen_saved = 0.0              # when tv.seen was last written to disk
    command = None                # {"id", "action", "value", "at", "state": waiting|done|failed, "error"}
    remote = None                 # atvremote.Remote once paired
    pairing = None                # atvremote.Pairing while a code is on the TV
    remote_dir = None
    auth = None
    snap = None                   # {"id", "state": waiting|ready|failed, "at", "jpeg", "protected", "label", "error"}

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.command, self.path.split("?")[0]))

    def send(self, code, body=b"", ctype="application/json"):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if body:
            self.wfile.write(body)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n > 256 * 1024:
            raise ValueError("body too large")
        return json.loads(self.rfile.read(n) or b"null")

    def cookie(self):
        for part in (self.headers.get("Cookie") or "").split(";"):
            k, _, v = part.strip().partition("=")
            if k == COOKIE:
                return v
        return None

    def who(self):
        """The parent's name for the activity log, or None when the page request isn't logged in."""
        if self.auth.trust_proxy:
            return self.headers.get("Remote-User") or "phone"
        return "parent" if self.auth.valid(self.cookie()) else None

    def same_origin(self):
        """A browser names the page that sent a request; one from another site is refused."""
        origin = self.headers.get("Origin")
        return not origin or urllib.parse.urlsplit(origin).netloc == self.headers.get("Host")

    def gate(self, path):
        """For the page and /api/: answer and return True when the caller may not go on."""
        if not (path in ("/", "/index.html") or path.startswith("/api/")):
            return False
        if self.command != "GET" and not self.same_origin():
            self.send(403, {"error": "cross-site request"})
            return True
        if self.who() is not None:
            return False
        if path.startswith("/api/"):
            self.send(401, {"error": "log in", "login": "login"})
        else:
            self.redirect("login")
        return True

    def redirect(self, where, cookie=None):
        self.send_response(303)
        self.send_header("Location", where)
        if cookie is not None:
            self.send_header("Set-Cookie", cookie)
        self.send_header("Content-Length", "0")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()

    def set_cookie(self, value, max_age):
        secure = "; Secure" if self.headers.get("X-Forwarded-Proto") == "https" or os.environ.get("COOKIE_SECURE") == "1" else ""
        return f"{COOKIE}={value}; Path=/; Max-Age={max_age}; HttpOnly; SameSite=Lax{secure}"

    def login_page(self, msg=None, code=200):
        if self.auth.trust_proxy:
            return self.redirect("./")
        if not self.auth.has_password():
            body = ("<p>No parent password is set yet. On the server, run:</p>"
                    "<p><code>python3 server.py --data DIR --set-password</code></p>")
        else:
            body = ('<input type="password" name="password" autocomplete="current-password" aria-label="Parent password" '
                    'placeholder="Parent password" required autofocus><button>Log in</button>')
            if msg:
                body += f'<p class="bad" role="alert">{msg}</p>'
        return self.send(code, LOGIN_HTML.replace("{body}", body).encode(), "text/html; charset=utf-8")

    def do_POST(self):
        path = self.path.split("?")[0]
        if path == "/ha/command":
            # Bearer token, no cookie and no browser: the same-origin check doesn't apply.
            if not self.ha_ok():
                return self.send(401, {"error": "token"})
            try:
                return self.ha_command(self.body())
            except ValueError as e:
                return self.send(400, {"error": str(e)})
        if path not in ("/login", "/logout"):
            return self.send(404, {"error": "not found"})
        if not self.same_origin():
            return self.send(403, {"error": "cross-site request"})
        if path == "/logout":
            self.auth.logout(self.cookie())
            return self.redirect("login", self.set_cookie("", 0))
        if self.auth.trust_proxy or not self.auth.has_password():
            return self.login_page()
        n = int(self.headers.get("Content-Length") or 0)
        form = urllib.parse.parse_qs(self.rfile.read(min(n, 4096)).decode(errors="replace"))
        try:
            token = self.auth.login((form.get("password") or [""])[0])
        except ValueError as e:
            sys.stderr.write("login refused\n")
            return self.login_page(str(e), 401)
        sys.stderr.write("login\n")
        return self.redirect("./", self.set_cookie(token, SESSION_DAYS * 86400))

    def ha_ok(self):
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer ") or not self.ha_sha:
            return False
        got = hashlib.sha256(auth[7:].strip().encode()).hexdigest()
        return hmac.compare_digest(got, self.ha_sha)

    def ha_state(self):
        """What Home Assistant reads: one flat object, so each value is one template."""
        t = time.time()
        with LOCK:
            st, s = Handler.status, dict(self.store.doc["settings"])
            events = list(self.activity.events)
            ask = self.asks.public(t)
        now_local = dt.datetime.now()
        online = bool(st) and t - st["seen"] <= STALE_S
        bonus = s.get("bonus_until")
        bonus_on = bool(bonus) and dt.datetime.fromisoformat(bonus.replace("Z", "+00:00")).timestamp() > t
        seen = st["seen"] if st and not online else None
        today = screen_minutes(events, t, seen).get(now_local.date(), {})
        # Bedtime follows whoever is watching: their own hours, else the household's.
        kid = next((p for p in s.get("profiles") or [] if st and p["id"] == st.get("profile")), None)
        bed = kid or s
        return {
            "online": online,
            "screen": bool(online and st.get("screen")),
            "app": st.get("label") if online and st.get("screen") else None,
            "title": st.get("title") if online and st.get("screen") else None,
            "playing": bool(online and st.get("playing")),
            "volume": st.get("volume") if online else None,
            "locked": bool(s.get("locked")),
            "bedtime": in_window(bed.get("bed_start", "00:00"), bed.get("bed_end", "00:00"), s.get("bed_on", True),
                                 s.get("bed_skip"), now_local, bed.get("bed_weekend"), WEEKEND_NIGHTS),
            "watching": kid["name"] if kid and online else None,
            "free_time": bonus_on or in_window(s.get("window_start", "00:00"), s.get("window_end", "00:00"),
                                               s.get("window_on", True), s.get("window_skip"), now_local,
                                               s.get("window_weekend"), WEEKEND_DAYS),
            "free_time_until": bonus if bonus_on else None,
            "screen_time_today": round(sum(m for l, m in today.items() if l not in NOT_COUNTED)),
            "asking": (ask or {}).get("label") if ask and ask.get("asked") else None,
            "last_seen": dt.datetime.fromtimestamp(st["seen"], dt.timezone.utc).isoformat(timespec="seconds")
            if st else None,
        }

    def ha_command(self, data):
        """Lock, unlock, free time for N minutes, end it, or a message: what an automation would do."""
        action = data.get("action") if isinstance(data, dict) else None
        if action not in HA_ACTIONS:
            raise ValueError(f"action must be one of {HA_ACTIONS}")
        if action == "message":
            text = " ".join(str(data.get("text", "")).split())
            if not text or len(text) > MSG_MAX:
                raise ValueError(f"a message is 1 to {MSG_MAX} characters")
            now_s = time.time()
            with LOCK:
                Handler.message = {"id": int(now_s * 1000), "text": text, "at": now_s}
                self.activity.add("msg", text=text)
        else:
            with LOCK:
                s = dict(self.store.doc["settings"])
                if action in ("lock", "unlock"):
                    s["locked"] = action == "lock"
                elif action == "end_free_time":
                    s["bonus_until"] = None
                else:
                    m = data.get("minutes")
                    if not isinstance(m, int) or isinstance(m, bool) or not 1 <= m <= 720:
                        raise ValueError("minutes is 1 to 720")
                    s["bonus_until"] = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(minutes=m)).isoformat(
                        timespec="seconds").replace("+00:00", "Z")
                self.store.put_settings(s, "Home Assistant", self.activity)
        self.hub.bump()
        sys.stderr.write("home assistant: %s\n" % action)
        return self.send(200, {"ok": True})

    def tv_ok(self):
        auth = self.headers.get("Authorization", "")
        if not auth.startswith("Bearer ") or not self.token_sha:
            return False
        got = hashlib.sha256(auth[7:].strip().encode()).hexdigest()
        return hmac.compare_digest(got, self.token_sha)

    def snap_live(self):
        sn = Handler.snap
        if sn and time.time() - sn["at"] > SNAP_KEEP:
            Handler.snap = sn = None
        return sn

    def public_snap(self):
        sn = self.snap_live()
        if not sn:
            return None
        return {k: sn.get(k) for k in ("id", "state", "protected", "label", "error")} | {
            "at": dt.datetime.fromtimestamp(sn["at"], dt.timezone.utc).isoformat(timespec="seconds")}

    @staticmethod
    def versions():
        """This page's version and the launcher build it offers the TV, if any (name and code only)."""
        offer = update_offer(Handler.update_dir)
        return {"page": PAGE_VERSION, "offer": {"name": offer["name"], "code": offer["code"]} if offer else None}

    def public_status(self):
        st = Handler.status
        if not st:
            return None
        out = {k: st.get(k) for k in ("screen", "pkg", "label", "title", "sub", "playing", "volume", "muted", "used",
                                      "used_by", "profile", "who", "health", "version", "code")}
        iso = lambda t: dt.datetime.fromtimestamp(t, dt.timezone.utc).isoformat(timespec="seconds")
        out["seen"], out["since"] = iso(st["seen"]), iso(st["since"])
        out["stale"] = time.time() - st["seen"] > STALE_S
        return out

    def queue_command(self, action, value=None, log=True):
        with LOCK:
            cid = int(time.time() * 1000)
            Handler.command = {"id": cid, "action": action, "value": value, "at": time.time(),
                               "state": "waiting", "error": None}
            if log:
                self.activity.add("cmd", action=action, value=value, by=self.who())
        self.hub.bump()
        if action == "on" and self.wol_mac:
            wake_on_lan(self.wol_mac, self.wol_ip)
        return cid

    def remote_state(self):
        r, p = Handler.remote, Handler.pairing
        out = {"paired": r is not None, "pairing": bool(p and p.sock and time.time() - p.started < 600),
               "available": bool(Handler.wol_ip)}
        return out | (r.state() if r else {"connected": False})

    def put_remote(self, path, data):
        by = self.who()
        if path == "/api/remote/pair":
            if not Handler.wol_ip:
                raise ValueError("TV_IP is not set")
            cert, key = atvremote.ensure_cert(Handler.remote_dir)
            try:
                if not data or not data.get("code"):
                    Handler.pairing = atvremote.Pairing(Handler.wol_ip, cert, key)
                    Handler.pairing.start()
                    return self.send(200, self.remote_state())
                if not Handler.pairing:
                    raise atvremote.PairingError("start pairing first")
                Handler.pairing.finish(data["code"])
            except atvremote.PairingError as e:
                if Handler.pairing and not Handler.pairing.sock:
                    Handler.pairing = None            # the TV ended it; a local mismatch leaves the code open to retry
                return self.send(400, {"error": str(e)})
            except OSError as e:
                Handler.pairing = None
                return self.send(502, {"error": f"couldn't reach the TV: {e}"})
            Handler.pairing = None
            (Handler.remote_dir / "paired").write_text(now() + "\n")
            with LOCK:
                self.activity.add("remote", text="paired", by=by)
            start_remote()
            return self.send(200, self.remote_state())
        r = Handler.remote
        if not r:
            return self.send(409, {"error": "pair the remote first"})
        try:
            if "text" in data:
                text = str(data["text"])
                if not 0 < len(text) <= 500:
                    raise ValueError("text is 1 to 500 characters")
                r.text(text)
            else:
                name, hold = data.get("key"), data.get("hold")
                # A TV whose launcher reported no such panel (not a TCL) gets the plain key; a launcher too old to
                # report panels keeps the panel.
                panels = self.store.doc["tv"].get("panels")
                if name in VIA_LAUNCHER and not hold and (panels is None or VIA_LAUNCHER[name] in panels):
                    self.queue_command(VIA_LAUNCHER[name], log=False)
                    return self.send(200, self.remote_state() | {"via": "launcher"})
                if name not in atvremote.KEYS:
                    raise ValueError("unknown key")
                direction = {None: atvremote.SHORT, "start": atvremote.START_LONG, "end": atvremote.END_LONG}.get(hold)
                if direction is None:
                    raise ValueError("hold is start or end")
                r.key(name, direction)
                if name == "power":
                    with LOCK:
                        self.activity.add("remote", text="power", by=by)
        except OSError as e:
            return self.send(503, self.remote_state() | {"error": str(e)})
        return self.send(200, self.remote_state())

    # Phone page ----------------------------------------------------------------------------------------------

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/login":
            return self.login_page()
        if self.gate(path):
            return
        if path in ("/", "/index.html"):
            return self.send(200, (HERE / "index.html").read_bytes(), "text/html; charset=utf-8")
        if path in ICONS:
            # Under /tv/ so they skip Authelia: a browser fetches the manifest and home-screen icons without the
            # login cookie. Static images, nothing about the household.
            return self.send(200, (HERE / "icons" / path.rsplit("/", 1)[1]).read_bytes(), ICONS[path])
        if path in ("/healthz", "/tv/healthz"):
            return self.send(200, {"ok": True})
        if path == "/ha/state":
            if not self.ha_ok():
                return self.send(401, {"error": "token"})
            return self.send(200, self.ha_state())
        if path == "/api/state":
            with LOCK:
                m = Handler.message
                last = {"text": m["text"], "at": dt.datetime.fromtimestamp(m["at"], dt.timezone.utc).isoformat(
                    timespec="seconds")} if m and time.time() - m["at"] < MSG_TTL else None
                c = Handler.command
                cmd = {k: c.get(k) for k in ("id", "action", "value", "state", "error")} if c \
                    and time.time() - c["at"] < 120 else None
                if cmd and cmd["action"] == "pin":
                    cmd["value"] = None     # the PIN's hash goes to the TV only
                return self.send(200, dict(self.store.doc, own_login=not self.auth.trust_proxy,
                                          ask=self.asks.public(time.time()), message=last,
                                           status=self.public_status(), snap=self.public_snap(), command=cmd,
                                           remote=self.remote_state(), alerts=self.notifier.channels(),
                                           versions=self.versions()))
        if path == "/api/remote":
            return self.send(200, self.remote_state())
        if path == "/api/activity":
            with LOCK:
                return self.send(200, {"events": self.activity.events, "now": round(time.time())})
        bg = re.match(r"^/(api|tv)/backgrounds/([0-9a-f]{12})\.jpg$", path)
        if bg:
            if bg.group(1) == "tv" and not self.tv_ok():
                return self.send(401, {"error": "token"})
            f = Handler.bg_dir / (bg.group(2) + ".jpg")
            if not f.is_file():
                return self.send(404, {"error": "no such picture"})
            return self.send(200, f.read_bytes(), "image/jpeg")
        if path == "/api/snapshot.jpg":
            with LOCK:
                sn = self.snap_live()
                if not sn or sn["state"] != "ready":
                    return self.send(404, {"error": "no snapshot"})
                return self.send(200, sn["jpeg"], "image/jpeg")
        if path == "/tv/wait":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            have = re.search(r"[?&]v=(-?\d+)", self.path)
            v = self.hub.wait(int(have.group(1)) if have else -1, WAIT_S)
            with LOCK:
                sn = self.snap_live()
                ask = sn["id"] if sn and sn["state"] == "waiting" and time.time() - sn["at"] < SNAP_ASK_S else 0
                c = Handler.command
                cmd = {k: c[k] for k in ("id", "action", "value")} if c and c["state"] == "waiting" \
                    and time.time() - c["at"] < SNAP_ASK_S else None
            return self.send(200, {"v": v, "snap": ask, "cmd": cmd})
        if path == "/tv/update":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            offer = update_offer(Handler.update_dir)
            return self.send(200, offer) if offer else self.send(204)
        if path == "/tv/update.apk":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            if not update_offer(Handler.update_dir):
                return self.send(404, {"error": "no update"})
            apk = Handler.update_dir / "update.apk"
            with open(apk, "rb") as f:
                size = os.fstat(f.fileno()).st_size
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Length", str(size))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                while chunk := f.read(256 * 1024):
                    self.wfile.write(chunk)
            return None
        if path == "/tv/message":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            after = re.search(r"[?&]after=(\d+)", self.path)
            m = Handler.message
            if not m or (after and int(after.group(1)) >= m["id"]):
                return self.send(204)
            return self.send(200, {"id": m["id"], "text": m["text"], "age": int(time.time() - m["at"])})
        if path == "/tv/ask":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            rid = re.search(r"[?&]id=([A-Za-z0-9-]{8,64})(&|$)", self.path)
            if not rid:
                return self.send(400, {"error": "id"})
            with LOCK:
                state, minutes = self.asks.poll(rid.group(1), time.time())
                return self.send(200, {"state": state} | ({"minutes": minutes} if minutes else {}))
        if path == "/tv/settings":
            if not self.tv_ok():
                return self.send(401, {"error": "token"})
            have = re.search(r"[?&]rev=(\d+)", self.path)
            with LOCK:
                doc = self.store.doc
                doc["tv"]["seen"] = now()
                # The TV checks in every minute; write "seen" to disk every 10 minutes, not every time.
                if time.time() - Handler.seen_saved > 600:
                    self.store.save()
                    Handler.seen_saved = time.time()
                if have and int(have.group(1)) >= doc["rev"]:
                    return self.send(204)
                return self.send(200, {"rev": doc["rev"], "settings": doc["settings"]})
        return self.send(404, {"error": "not found"})

    def do_DELETE(self):
        if self.gate(self.path.split("?")[0]):
            return
        if self.path.split("?")[0] == "/api/backgrounds":
            return self.delete_background()
        if self.path.split("?")[0] != "/tv/ask":
            return self.send(404, {"error": "not found"})
        if not self.tv_ok():
            return self.send(401, {"error": "token"})
        rid = re.search(r"[?&]id=([A-Za-z0-9-]{8,64})(&|$)", self.path)
        if rid:
            with LOCK:
                self.asks.cancel(rid.group(1))
        return self.send(204)

    def put_background(self):
        """A picture for Home from the page: a JPEG the page already sized to the screen. Added to the list."""
        n = int(self.headers.get("Content-Length") or 0)
        if not 0 < n <= BG_BYTES:
            return self.send(400, {"error": "a JPEG of at most 3 MB"})
        body = self.rfile.read(n)
        if body[:3] != b"\xff\xd8\xff":
            return self.send(400, {"error": "not a JPEG"})
        with LOCK:
            have = list(self.store.doc["settings"].get("backgrounds") or [])
            if len(have) >= BG_MAX:
                return self.send(409, {"error": f"at most {BG_MAX} pictures"})
            bid = secrets.token_hex(6)
            Handler.bg_dir.mkdir(parents=True, exist_ok=True)
            tmp = Handler.bg_dir / (bid + ".tmp")
            tmp.write_bytes(body)
            tmp.replace(Handler.bg_dir / (bid + ".jpg"))
            rev = self.store.put_settings(dict(self.store.doc["settings"], backgrounds=have + [bid]), self.who(),
                                          self.activity)
            self.activity.add("bg", added=1, n=len(have) + 1, by=self.who())
        self.hub.bump()
        return self.send(200, {"id": bid, "rev": rev})

    def delete_background(self):
        bid = re.search(r"[?&]id=([0-9a-f]{12})(&|$)", self.path)
        if not bid:
            return self.send(400, {"error": "id"})
        bid = bid.group(1)
        with LOCK:
            have = list(self.store.doc["settings"].get("backgrounds") or [])
            if bid in have:
                have.remove(bid)
                rev = self.store.put_settings(dict(self.store.doc["settings"], backgrounds=have), self.who(),
                                              self.activity)
                self.activity.add("bg", added=-1, n=len(have), by=self.who())
            else:
                rev = self.store.doc["rev"]
            (Handler.bg_dir / (bid + ".jpg")).unlink(missing_ok=True)
        self.hub.bump()
        return self.send(200, {"rev": rev})

    def put_snapshot(self):
        if not self.tv_ok():
            return self.send(401, {"error": "token"})
        sid = re.search(r"[?&]id=(\d+)", self.path)
        n = int(self.headers.get("Content-Length") or 0)
        if not sid or n > SNAP_MAX:
            return self.send(400, {"error": "id, and at most 4 MB"})
        body = self.rfile.read(n) if n else b""
        err = re.search(r"[?&]error=([A-Za-z0-9_ .%+-]{1,240})", self.path)   # form-encoded: + is a space
        with LOCK:
            sn = self.snap_live()
            if not sn or sn["id"] != int(sid.group(1)):
                return self.send(409, {"error": "not asked for"})
            if body[:2] == b"\xff\xd8":
                sn.update(state="ready", jpeg=body, at=time.time(),
                          protected=self.headers.get("X-Protected") == "1",
                          label=short(urllib.parse.unquote(self.headers.get("X-Label", "")), 80))
            else:
                sn.update(state="failed", error=short(urllib.parse.unquote_plus(err.group(1)), 80) if err else "no image")
            self.activity.add("snap", ok=sn["state"] == "ready")
        return self.send(200, {"ok": True})

    def do_PUT(self):
        path = self.path.split("?")[0]
        if self.gate(path):
            return
        if path == "/tv/snapshot":
            return self.put_snapshot()
        if path == "/api/backgrounds":
            return self.put_background()
        try:
            data = self.body()
            if path in ("/api/remote", "/api/remote/pair"):
                return self.put_remote(path, data or {})
            if path == "/api/settings":
                with LOCK:
                    base = data.get("rev")
                    if base is not None and base != self.store.doc["rev"]:
                        return self.send(409, {"error": "changed elsewhere", "doc": self.store.doc})
                    rev = self.store.put_settings(data.get("settings"), self.who(),
                                                  self.activity)
                self.hub.bump()
                return self.send(200, {"rev": rev})
            if path == "/api/command":
                action, value = data.get("action"), data.get("value")
                if action not in COMMANDS:
                    raise ValueError(f"action must be one of {COMMANDS}")
                if action == "volume" and (not isinstance(value, int) or not 0 <= value <= 100):
                    raise ValueError("volume is 0 to 100")
                if action == "input" and (not isinstance(value, str) or not re.match(r"^[a-z0-9_]{1,40}$", value)):
                    raise ValueError("input is an input key")
                if action == "profile" and (not isinstance(value, str) or value and not PROFILE_ID.match(value)):
                    raise ValueError("profile is a child's id, or \"\" for everyone")
                return self.send(200, {"id": self.queue_command(action, value)})
            if path == "/tv/command":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                cid = re.search(r"[?&]id=(\d+)", self.path)
                with LOCK:
                    c = Handler.command
                    if not cid or not c or c["id"] != int(cid.group(1)):
                        return self.send(409, {"error": "not asked for"})
                    c["state"] = "done" if data.get("ok") else "failed"
                    c["error"] = short(data.get("error"), 160)
                return self.send(200, {"ok": True})
            if path == "/api/pin":
                pin = data.get("pin")
                if not isinstance(pin, str) or not PIN_FORMAT.match(pin):
                    raise ValueError("the PIN is 4 to 8 digits")
                now_s = time.time()
                with LOCK:
                    if now_s - Handler.pin_set < 10:
                        raise ValueError("one PIN change every 10 seconds")
                    Handler.pin_set = now_s
                cid = self.queue_command("pin", f"{len(pin)}:{pin_hash(pin)}", log=False)
                by = self.who()
                with LOCK:
                    self.activity.add("pin", by=by)
                self.notifier.send("pin", "The TV's PIN was changed",
                                   "A new parent PIN was set from the companion app" + (f" by {by}." if by else "."),
                                   priority=4, tags=("key",))
                return self.send(200, {"id": cid})
            if path == "/api/update-tv":
                offer = update_offer(Handler.update_dir)
                if not offer:
                    raise ValueError("no update is offered")
                st = Handler.status
                if st and st.get("code") and st["code"] >= offer["code"]:
                    raise ValueError("the TV already runs " + (st.get("version") or "it"))
                if not (st and st.get("code") and st["code"] >= FIRST_REMOTE_UPDATE):
                    # An older launcher doesn't know the command; its first update goes through the TV.
                    raise ValueError("the TV's launcher is too old to update from here: on the TV, Parent area, This TV")
                now_s = time.time()
                with LOCK:
                    if now_s - Handler.update_asked < 10:
                        raise ValueError("one update request every 10 seconds")
                    Handler.update_asked = now_s
                cid = self.queue_command("update", offer["name"], log=False)
                by = self.who()
                with LOCK:
                    self.activity.add("update", asked=offer["name"], by=by)
                return self.send(200, {"id": cid})
            if path == "/api/alert-test":
                now_s = time.time()
                with LOCK:
                    if now_s - Handler.alert_tested < 10:
                        raise ValueError("one test alert every 10 seconds")
                    Handler.alert_tested = now_s
                if not self.notifier.channels():
                    return self.send(200, {"sent": {}, "note": "No alert channel is set up: see NTFY_URL and DISCORD_WEBHOOK_FILE."})
                return self.send(200, {"sent": self.notifier.test()})
            if path == "/api/snapshot":
                with LOCK:
                    sid = int(time.time() * 1000)
                    Handler.snap = {"id": sid, "state": "waiting", "at": time.time()}
                self.hub.bump()
                return self.send(200, {"id": sid})
            if path == "/api/message":
                text = " ".join(str(data.get("text", "")).split())
                if not text or len(text) > MSG_MAX:
                    raise ValueError(f"a message is 1 to {MSG_MAX} characters")
                now_s = time.time()
                with LOCK:
                    Handler.message = {"id": int(now_s * 1000), "text": text, "at": now_s}
                    self.activity.add("msg", text=text)
                self.hub.bump()
                sys.stderr.write("message sent by %s\n" % (self.who()))
                return self.send(200, {"ok": True})
            if path == "/api/ask":
                rid, answer, minutes = data.get("id"), data.get("answer"), data.get("minutes")
                if not isinstance(rid, str) or answer not in ("allow", "deny"):
                    raise ValueError("id and answer (allow or deny) are required")
                if minutes is not None and (answer != "allow" or minutes not in ALLOW_MINUTES
                                            or isinstance(minutes, bool)):
                    raise ValueError(f"minutes go with allow and are one of {ALLOW_MINUTES}")
                with LOCK:
                    label = self.asks.cur["label"] if self.asks.cur and self.asks.cur["id"] == rid else None
                    ok = self.asks.answer(rid, answer == "allow", time.time(), minutes)
                    if ok:
                        self.activity.add(answer, label=label, **({"minutes": minutes} if minutes else {}))
                if not ok:
                    sys.stderr.write("ask %s refused: no longer waiting\n" % answer)
                    return self.send(409, {"error": "that request is no longer waiting"})
                sys.stderr.write("ask %s by %s\n" % (answer, self.who()))
                return self.send(200, {"ok": True})
            if path == "/tv/ask":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                rid, pkg = data.get("id"), str(data.get("pkg", ""))
                if not isinstance(rid, str) or not ASK_ID.match(rid) or not PKG.match(pkg):
                    raise ValueError("id and pkg are required")
                label = str(data.get("label") or pkg)[:80]
                reason = short(data.get("reason"), 60) if isinstance(data.get("reason"), str) else None
                who = short(data.get("who"), PROFILE_NAME) if isinstance(data.get("who"), str) else None
                with LOCK:
                    was = self.asks.cur and self.asks.cur["id"] == rid and self.asks.cur["asked"]
                    ping = self.asks.register(rid, pkg, label, bool(data.get("asked")), time.time(), reason, who)
                    if data.get("asked") and not was:
                        self.activity.add("asked", label=label, **({"reason": reason} if reason else {}),
                                          **({"who": who} if who else {}))
                if ping:
                    why = f" ({reason})" if reason else ""
                    self.notifier.send("ask", f"{who} is asking for a parent" if who else "The TV is asking for a parent",
                                       f"{label}{why}: allow it or not in the companion app.", priority=4, tags=("tv",))
                return self.send(200, {"ok": True})
            if path == "/tv/settings":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                with LOCK:
                    sent = data.get("settings")
                    if isinstance(sent, dict) and "volume_steps" not in sent:
                        # A launcher before 1.3.5 doesn't know the schedule; its push mustn't wipe it.
                        sent = dict(sent, volume_steps=self.store.doc["settings"].get("volume_steps") or [])
                    if isinstance(sent, dict):
                        # Nor do launchers before 1.5.0 know the household's own pictures.
                        for k in ("backgrounds", "background_source", "background_minutes", "restart_nightly"):
                            if k not in sent:
                                sent = dict(sent, **{k: self.store.doc["settings"].get(k, DEFAULTS[k])})
                    if isinstance(sent, dict) and "restart_weekly" not in sent:
                        # Nor does a launcher before 1.4.0 know the weekly restart.
                        sent = dict(sent, restart_weekly=bool(self.store.doc["settings"].get("restart_weekly")))
                    rev = self.store.put_settings(sent, "tv", self.activity)
                    self.store.doc["tv"]["rev"] = rev
                    self.store.save()
                return self.send(200, {"rev": rev})
            if path == "/tv/status":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                pkg = data.get("pkg")
                if pkg is not None and not PKG.match(str(pkg)):
                    raise ValueError("pkg")
                playing = data.get("playing")
                st = {"screen": bool(data.get("screen", True)), "pkg": pkg, "label": short(data.get("label"), 80),
                      "title": short(data.get("title"), 160), "sub": short(data.get("sub"), 160),
                      "playing": None if playing is None else bool(playing),
                      "volume": data.get("volume") if isinstance(data.get("volume"), int) else None,
                      "muted": None if data.get("muted") is None else bool(data.get("muted"))}
                def minutes(used):
                    return ({k: v for k, v in list(used.items())[:200] if PKG.match(str(k)) and isinstance(v, int)
                             and 0 <= v <= 1440} if isinstance(used, dict) else {})
                st["used"] = minutes(data.get("used"))
                by = data.get("used_by")
                st["used_by"] = ({k: minutes(v) for k, v in list(by.items())[:MAX_PROFILES + 1]
                                  if k == "_" or PROFILE_ID.match(str(k))} if isinstance(by, dict) else {})
                prof = data.get("profile")
                st["profile"] = prof if isinstance(prof, str) and PROFILE_ID.match(prof) else None
                h = data.get("health")   # absent from a launcher older than TV health
                st["health"] = sorted({x for x in h if x in HEALTH}) if isinstance(h, list) else None
                v, code = data.get("version"), data.get("code")   # absent from a launcher older than 1.3.1
                st["version"] = v if isinstance(v, str) and VERSION_NAME.match(v) else None
                st["code"] = code if isinstance(code, int) and not isinstance(code, bool) and 0 < code < 2**31 else None
                updated = st["code"] and Handler.tv_code and st["code"] != Handler.tv_code
                if st["code"]:
                    Handler.tv_code = st["code"]
                if updated:
                    with LOCK:
                        self.activity.add("update", done=st["version"])
                    self.notifier.send("update", "The TV's launcher updated",
                                       f"The TV now runs {st['version'] or 'a new version'}.", 3, ("arrow_up",))
                t = time.time()
                with LOCK:
                    names = {p["id"]: p["name"] for p in self.store.doc["settings"].get("profiles") or []}
                    st["who"] = names.get(st["profile"])
                    old = Handler.status
                    gone = not old or t - old["seen"] > STALE_S
                    # The label too: Live TV, AirPlay and every input are one package (com.tcl.tv), told apart only by it.
                    moved = gone or ((old["screen"], old["pkg"], old.get("label"), old.get("profile"))
                                     != (st["screen"], st["pkg"], st["label"], st["profile"]))
                    st["since"] = t if moved else old["since"]
                    st["seen"] = t
                    if old and gone and old["screen"]:
                        self.activity.add("off", at=old["seen"], quiet=True)   # it stopped reporting back then
                    if moved:
                        if st["screen"]:
                            self.activity.add("app", pkg=pkg, label=st["label"], **({"who": st["who"]} if st["who"] else {}))
                        else:
                            self.activity.add("off")
                    if st["screen"] and st["title"] and (moved or st["title"] != old.get("title")):
                        self.activity.add("title", label=st["label"], title=st["title"], sub=st["sub"])
                    newly = []
                    if st["health"] is not None:
                        newly = [x for x in st["health"] if x not in (Handler.health_off or [])]
                        if set(st["health"]) != set(Handler.health_off or []):
                            back = [x for x in (Handler.health_off or []) if x not in st["health"]]
                            if newly:
                                self.activity.add("health", off=newly)
                            if back:
                                self.activity.add("health", on=back)
                        Handler.health_off = st["health"]
                    Handler.status = st
                if newly:
                    names = ", ".join(HEALTH[x] for x in newly)
                    self.notifier.send("health", "Something on the TV was turned off",
                                       f"Off now: {names}. Fix it in the TV's Parent area, TV health.", 4, ("warning",))
                return self.send(200, {"ok": True})
            if path == "/tv/event":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                kind = data.get("kind")
                if kind not in EVENT_KINDS:
                    raise ValueError(f"kind must be one of {EVENT_KINDS}")
                minutes = data.get("minutes") if isinstance(data.get("minutes"), int) else None
                with LOCK:
                    self.activity.add(kind, label=short(data.get("label"), 80), minutes=minutes)
                if kind == "lockout":
                    self.notifier.send("lockout", "Wrong PIN too often on the TV",
                                       f"The PIN pad is locked for {minutes or 'a few'} min"
                                       + (f" ({short(data.get('label'), 80)})." if data.get("label") else "."),
                                       priority=4, tags=("lock",))
                return self.send(200, {"ok": True})
            if path == "/tv/report":
                if not self.tv_ok():
                    return self.send(401, {"error": "token"})
                apps = [a for a in data.get("apps", []) if isinstance(a, dict) and PKG.match(str(a.get("pkg", "")))]
                looks = [l for l in data.get("looks", []) if isinstance(l, str) and re.match(r"^[a-z0-9_-]{1,40}$", l)]
                with LOCK:
                    tv = self.store.doc["tv"]
                    tv["apps"] = [{"pkg": a["pkg"], "label": str(a.get("label", a["pkg"]))[:80],
                                   "always": bool(a.get("always"))} for a in apps[:300]]
                    tv["looks"] = looks[:50]
                    tv["inputs"] = [{"key": str(i.get("key"))[:40], "label": str(i.get("label", i.get("key")))[:60]}
                                    for i in data.get("inputs", []) if isinstance(i, dict)
                                    and re.match(r"^[a-z0-9_]{1,40}$", str(i.get("key", "")))][:20]
                    if isinstance(data.get("tiles"), list):      # the four input tile slots and their names
                        tv["tiles"] = [{"key": t["key"], "label": short(t.get("label") or t["key"], 60)}
                                       for t in data["tiles"] if isinstance(t, dict) and t.get("key") in INPUT_TILES]
                    if isinstance(data.get("tv_inputs"), list):  # the TV's own inputs, for pointing a tile at one
                        tv["tv_inputs"] = [{"id": i["id"], "label": short(i.get("label") or i["id"], 60)}
                                           for i in data["tv_inputs"] if isinstance(i, dict)
                                           and INPUT_ID.match(str(i.get("id", "")))][:30]
                    if isinstance(data.get("panels"), list):     # the TV's own panels the launcher can open
                        tv["panels"] = [p for p in data["panels"] if p in VIA_LAUNCHER.values()]
                    tv["seen"] = now()
                    self.store.save()
                return self.send(200, {"ok": True})
        except (ValueError, json.JSONDecodeError, AttributeError) as e:
            return self.send(400, {"error": str(e)})
        return self.send(404, {"error": "not found"})


def start_remote():
    cert, key = atvremote.ensure_cert(Handler.remote_dir)
    Handler.remote = atvremote.Remote(Handler.wol_ip, cert, key, log=lambda s: print(s, file=sys.stderr))
    Handler.remote.start()


def weekly_loop(when, sent_file):
    """Checks once a minute; the date it last sent is kept on disk, so a restart doesn't send twice."""
    while True:
        try:
            last = sent_file.read_text().strip() if sent_file.exists() else None
            now_local = dt.datetime.now()
            if summary_due(when, now_local, last):
                with LOCK:
                    events = list(Handler.activity.events)
                    st = Handler.status
                # A TV that went quiet without an "off" line stopped counting when it last reported.
                seen = st["seen"] if st and time.time() - st["seen"] > STALE_S else None
                title, text = weekly_summary(events, time.time(), seen)
                Handler.notifier.send("weekly", title, text, priority=2, tags=("bar_chart",))
                sent_file.write_text(now_local.date().isoformat() + "\n")
        except Exception as e:  # noqa: BLE001 - the loop must survive anything
            sys.stderr.write("weekly summary: %s\n" % e)
        time.sleep(60)


def silent_due(remote, seen, now, alerted):
    """Whether to alert that the launcher went quiet: the remote is connected and says the screen is on, the last
    report is over SILENT_S old (or there never was one), and this quiet spell hasn't been alerted yet."""
    if not remote or not remote.get("connected") or remote.get("on") is not True or alerted:
        return False
    return seen is None or now - seen > SILENT_S


def silent_loop():
    """Once a minute. A firmware update can turn the launcher's services off, and then nothing asks for the PIN
    while every screen looks normal; the remote's own screen-on report is the independent witness."""
    alerted = False
    while True:
        try:
            with LOCK:
                st = Handler.status
            seen = st["seen"] if st else None
            remote = Handler.remote.state() if Handler.remote else None
            now = time.time()
            if seen is not None and now - seen <= STALE_S:
                alerted = False
            elif silent_due(remote, seen, now, alerted):
                mins = "a while" if seen is None else f"{round((now - seen) / 60)} minutes"
                Handler.notifier.send("silent", "The TV's launcher went quiet",
                                      f"The screen is on, but the launcher hasn't reported for {mins}. The PIN may "
                                      "not be asked: open Home on the TV, or run family/tools/check.sh --fix.",
                                      priority=4, tags=("warning",))
                alerted = True
        except Exception as e:  # noqa: BLE001 - the loop must survive anything
            sys.stderr.write("silent check: %s\n" % e)
        time.sleep(60)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--port", type=int, default=int(os.environ.get("PORT", 8765)))
    ap.add_argument("--bind", default=os.environ.get("BIND", "0.0.0.0"))
    ap.add_argument("--data", default=os.environ.get("DATA_DIR", str(HERE / "data")))
    ap.add_argument("--set-password", action="store_true", help="set the parent password and exit")
    ap.add_argument("--summary", action="store_true", help="print the weekly summary from the data folder and exit")
    a = ap.parse_args(argv)
    data = Path(a.data)
    data.mkdir(parents=True, exist_ok=True)
    trust = os.environ.get("TRUST_PROXY_AUTH") == "1"
    if a.set_password:
        pw = getpass.getpass("Parent password: ") if sys.stdin.isatty() else sys.stdin.readline().rstrip("\n")
        if sys.stdin.isatty() and getpass.getpass("Again: ") != pw:
            sys.exit("The two didn't match; nothing changed.")
        try:
            Auth(data).set_password(pw)
        except ValueError as e:
            sys.exit(f"Not set: {e}")
        print("Parent password set; every session was logged out.")
        return
    if a.summary:
        events = Activity(data / "activity.json").events
        title, text = weekly_summary(events, time.time())
        print(title + "\n" + text)
        return
    Handler.auth = Auth(data, trust)
    if trust:
        print("TRUST_PROXY_AUTH=1: no login of its own; the proxy in front must authenticate every page request",
              file=sys.stderr)
    elif not Handler.auth.has_password():
        print("no parent password: the page refuses everyone until --set-password", file=sys.stderr)
    token = None
    if os.environ.get("TV_TOKEN_FILE") and Path(os.environ["TV_TOKEN_FILE"]).exists():
        token = Path(os.environ["TV_TOKEN_FILE"]).read_text().strip()
    token = token or os.environ.get("TV_TOKEN")
    if not token and (data / "tv_token").exists():
        token = (data / "tv_token").read_text().strip()
    Handler.store = Store(data / "state.json")
    Handler.update_dir = data / "update"
    Handler.bg_dir = data / "backgrounds"
    Handler.asks = Asks()
    Handler.hub = Hub()
    Handler.wol_mac = os.environ.get("TV_MAC") or None
    Handler.wol_ip = os.environ.get("TV_IP") or None
    Handler.activity = Activity(data / "activity.json")
    Handler.health_off = health_from_log(Handler.activity.events)
    Handler.remote_dir = data / "remote"
    if Handler.wol_ip and (Handler.remote_dir / "paired").exists():
        start_remote()
    def secret(var):
        f = os.environ.get(var)
        return Path(f).read_text().strip() or None if f and Path(f).exists() else None
    events = [e.strip() for e in os.environ.get("NOTIFY_EVENTS", ",".join(Notifier.EVENTS)).split(",") if e.strip()]
    Handler.notifier = Notifier(secret("DISCORD_WEBHOOK_FILE"), os.environ.get("NTFY_URL") or None,
                                secret("NTFY_TOKEN_FILE"), os.environ.get("PAGE_URL"), events)
    ch = Handler.notifier.channels()
    print("alerts: " + (", ".join(ch) + " for " + ", ".join(events) if ch else "off"), file=sys.stderr)
    when = parse_when(os.environ.get("WEEKLY_SUMMARY", "sun 19:00"))
    if when and ch and "weekly" in events:
        threading.Thread(target=weekly_loop, args=(when, data / "weekly_sent"), daemon=True).start()
        print("weekly summary: " + os.environ.get("WEEKLY_SUMMARY", "sun 19:00"), file=sys.stderr)
    if ch and "silent" in events and Handler.wol_ip:
        threading.Thread(target=silent_loop, daemon=True).start()
    Handler.token_sha = hashlib.sha256(token.encode()).hexdigest() if token else None
    ha = secret("HA_TOKEN_FILE")
    Handler.ha_sha = hashlib.sha256(ha.encode()).hexdigest() if ha else None
    if ha and ha == token:
        sys.exit("HA_TOKEN_FILE must not hold the TV's token: give Home Assistant its own")
    print("Home Assistant: " + ("on (/ha/)" if ha else "off"), file=sys.stderr)
    if not token:
        print("no TV token: /tv/ refuses every call", file=sys.stderr)
    print(f"listening on {a.bind}:{a.port}, data in {data}", file=sys.stderr)
    ThreadingHTTPServer((a.bind, a.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
