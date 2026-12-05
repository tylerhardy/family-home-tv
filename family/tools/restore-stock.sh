#!/usr/bin/env bash
# Puts the TV back to how TCL shipped it, from the recovery records disable.sh wrote: the family services off,
# Google TV back as Home with setupwraith, every debloated package back as it was, and the family launcher
# uninstalled (its PIN, free time, app locks and theme go with it). family/tools/setup.sh puts it all back.
#
# Usage: TV_HOST=<tv ip> family/tools/restore-stock.sh [--keep-launcher]
set -euo pipefail
cd "$(dirname "$0")/../.."
KEEP=
[ "${1:-}" = --keep-launcher ] && KEEP=1
[ -n "${TV_HOST:-}" ] || { echo "TV_HOST is not set" >&2; exit 2; }
HOST=${TV_HOST%:5555}
PY=tools/venv/bin/python
APP=com.gathin.tvhome

echo "== 1. family services off"
TV_HOST=$HOST:5555 "$PY" -I tools/tv.py "s=\$(settings get secure enabled_accessibility_services)
s=\$(printf '%s' \"\$s\" | tr ':' '\n' | grep -v '^$APP/' | paste -sd: -)
settings put secure enabled_accessibility_services \"\$s\"; [ -n \"\$s\" ] || settings put secure accessibility_enabled 0
settings get secure enabled_accessibility_services"

echo "== 2. Google TV back as Home"
TV_HOST=$HOST tools/restore.sh family/lists/85qm7k-home.txt com.google.android.apps.tv.launcherx

echo "== 3. debloated packages back"
TV_HOST=$HOST tools/restore.sh family/lists/85qm7k-debloat.txt

if [ -z "$KEEP" ]; then
  echo "== 4. family launcher uninstalled"
  TV_HOST=$HOST:5555 "$PY" -I tools/tv.py "pm uninstall $APP"
fi
echo "done: stock. family/tools/setup.sh puts the family setup back."
