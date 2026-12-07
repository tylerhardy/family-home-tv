#!/usr/bin/env bash
# Puts the family setup on the TV: after a factory reset, after restore-stock.sh, or on a replacement 85QM7K.
# Each step is one upstream tool or one setting, in this order:
#   1. install the launcher (the build in launcher/app/build/outputs, or the APK given)
#   2. let it repair its own services (WRITE_SECURE_SETTINGS) and turn on the gatekeeper and key helper, and let
#      it install its own updates (Parent area, This TV; Android still asks on screen before each one)
#   3. debloat (family/lists/85qm7k-debloat.txt), then hand Home over (family/lists/85qm7k-home.txt)
#   4. family/tools/check.sh reads it all back
# The launcher applies its default theme by itself. The PIN is asked for the first time the Parent tile opens.
# Before step 3 on a fresh TV: re-join Wi-Fi in Settings, or setupwraith owns it and disable.sh stops (see
# family/README.md).
#
# Usage: TV_HOST=<tv ip> family/tools/setup.sh [app-release.apk]
#   SKIP_DEBLOAT=1 leaves out step 3, for a set without a tested list (guided-setup.sh sets it).
#   COMPANION_URL and COMPANION_TOKEN_FILE pair the TV with the companion app at the end (companion-pair.sh), while
#   ADB is still on; without them, pair later.
set -euo pipefail
cd "$(dirname "$0")/../.."
[ -n "${TV_HOST:-}" ] || { echo "TV_HOST is not set" >&2; exit 2; }
case "$TV_HOST" in *:*) ;; *) TV_HOST=$TV_HOST:5555 ;; esac
export TV_HOST
PY=tools/venv/bin/python
APP=com.gathin.tvhome
APK=${1:-launcher/app/build/outputs/apk/release/app-release.apk}
[ -f "$APK" ] || { echo "no APK at $APK; build it with family/tools/build.sh" >&2; exit 2; }

echo "== 1. launcher"
"$PY" -I tools/b64push.py "$APK" /data/local/tmp/family-launcher.apk
"$PY" -I tools/tv.py "pm install -r /data/local/tmp/family-launcher.apk; rm /data/local/tmp/family-launcher.apk"

echo "== 2. services"
"$PY" -I tools/tv.py "pm grant $APP android.permission.WRITE_SECURE_SETTINGS
s=\$(settings get secure enabled_accessibility_services); case \"\$s\" in null) s= ;; esac
for svc in $APP/.FamilyGuardService $APP/.HomeKeyService; do case \":\$s:\" in *\":\$svc:\"*) ;; *) s=\"\${s:+\$s:}\$svc\" ;; esac; done
settings put secure enabled_accessibility_services \"\$s\"; settings put secure accessibility_enabled 1
appops set $APP REQUEST_INSTALL_PACKAGES allow
settings get secure enabled_accessibility_services"

if [ -n "${SKIP_DEBLOAT:-}" ]; then
  echo "== 3. debloat skipped (SKIP_DEBLOAT): no tested list for this set"
else
  echo "== 3. debloat and Home"
  TV_HOST=${TV_HOST%:5555} tools/disable.sh family/lists/85qm7k-debloat.txt
  # On Ethernet with Wi-Fi off, disable.sh can't see who owns the saved networks and keeps setupwraith (and so
  # launcherx); its documented answer for an Ethernet TV is FORCE_SETUPWRAITH=1 (found in the 2026-12-04 round trip).
  if [ "$("$PY" -I tools/tv.py 'settings get global wifi_on' | tr -d '\r\n ')" = 0 ]; then
    echo "Wi-Fi is off (Ethernet): FORCE_SETUPWRAITH=1 for the Home list"
    FORCE_SETUPWRAITH=1 TV_HOST=${TV_HOST%:5555} tools/disable.sh family/lists/85qm7k-home.txt
  else
    TV_HOST=${TV_HOST%:5555} tools/disable.sh family/lists/85qm7k-home.txt
  fi

fi

echo "== 4. check"
family/tools/check.sh

if [ -n "${COMPANION_URL:-}" ]; then
  echo "== 5. companion app"
  family/tools/companion-pair.sh "$COMPANION_URL" "${COMPANION_TOKEN_FILE:?COMPANION_TOKEN_FILE is not set}"
fi
