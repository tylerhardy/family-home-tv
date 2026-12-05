#!/usr/bin/env bash
# Pairs the TV with the companion server: hands the TV the server's address and its token as companion.json,
# which the launcher reads once and deletes.
#
# Usage: TV_HOST=<tv ip> family/tools/companion-pair.sh <server url> <token file>
#   e.g. family/tools/companion-pair.sh https://tv.example.com ./tv_token
# The server is companion/; it reads the same token file. A new token
# needs the server recreated (it's a Docker secret) and the TV paired again.
set -euo pipefail
cd "$(dirname "$0")/../.."
[ $# -eq 2 ] || { echo "usage: family/tools/companion-pair.sh <server url> <token file>" >&2; exit 2; }
[ -n "${TV_HOST:-}" ] || { echo "TV_HOST is not set" >&2; exit 2; }
case "$TV_HOST" in *:*) ;; *) TV_HOST=$TV_HOST:5555 ;; esac
export TV_HOST
URL=$1 TOKEN_FILE=$2
[ -s "$TOKEN_FILE" ] || { echo "no token in $TOKEN_FILE (docs/services/tv-companion.md says how to make one)" >&2; exit 2; }
TMP=$(mktemp)
trap 'rm -f "$TMP"' EXIT
python3 - "$URL" "$TOKEN_FILE" > "$TMP" <<'PY'
import json, sys
print(json.dumps({"url": sys.argv[1], "token": open(sys.argv[2]).read().strip()}))
PY
tools/venv/bin/python -I tools/tv.py --push "$TMP" /sdcard/Android/data/com.gathin.tvhome/files/companion.json >/dev/null
echo "paired: the launcher picks it up on its next sync (within a minute)"
