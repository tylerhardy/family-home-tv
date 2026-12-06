"""Starts the companion from the add-on's options: a token for the TV made once, the parent password set when it
changes, and the rest as the server's own settings."""
import hashlib
import json
import os
import secrets
import subprocess
import sys
from pathlib import Path

DATA = Path("/data")                 # the add-on's private data: the page's state and activity
CONF = Path("/config")               # the add-on's config folder, /addon_configs/<slug> on the host, for the tokens
opts = json.loads((DATA / "options.json").read_text())


def token_file(name, what):
    f = CONF / name
    if not f.exists():
        f.write_text(secrets.token_urlsafe(32))
        f.chmod(0o600)
        print(f"Made {name} in the add-on's config folder: {what}", file=sys.stderr)
    return f


token = token_file("tv_token", "pair the TV with it")
ha_token = token_file("ha_token", "the bearer token for companion/home-assistant.yaml")

pw = opts.get("parent_password") or ""
mark, seen = DATA / "password_set", hashlib.sha256(pw.encode()).hexdigest()
if pw and (not mark.exists() or mark.read_text() != seen):
    subprocess.run([sys.executable, "/app/server.py", "--data", str(DATA / "page"), "--set-password"],
                   input=pw + "\n", text=True, check=True)
    mark.write_text(seen)
elif not pw:
    print("Set parent_password in the add-on's options: the page lets nobody in without one.", file=sys.stderr)

env = dict(os.environ, TV_TOKEN_FILE=str(token), HA_TOKEN_FILE=str(ha_token), WEEKLY_SUMMARY=opts.get("weekly_summary") or "sun 19:00")
for key, var in (("tv_ip", "TV_IP"), ("tv_mac", "TV_MAC"), ("ntfy_url", "NTFY_URL")):
    if opts.get(key):
        env[var] = opts[key]
os.execve(sys.executable, [sys.executable, "/app/server.py", "--data", str(DATA / "page"), "--port", "8765"], env)
