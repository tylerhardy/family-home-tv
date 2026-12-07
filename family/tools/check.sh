#!/usr/bin/env bash
# Is the family setup still in place? Upstream's check.py for both lists (firmware updates re-enable packages and
# hand Home back), plus the family pieces it doesn't know: the launcher, Home, the gatekeeper and key helper, and
# the permission that lets the launcher repair them.
#
# Usage: TV_HOST=<tv ip> family/tools/check.sh [--fix]
# Exit: 0 all in place (or fixed), 1 drift (or a fix that didn't take), 2 the TV couldn't be read.
# Cron example (from the server, Mondays 04:17): 17 4 * * 1 cd <repo> && TV_HOST=<tv ip> family/tools/check.sh
set -uo pipefail
cd "$(dirname "$0")/../.."
FIX=
[ "${1:-}" = --fix ] && FIX=--fix
[ $# -le 1 ] && { [ -z "${1:-}" ] || [ -n "$FIX" ]; } || { echo "usage: family/tools/check.sh [--fix]" >&2; exit 2; }
[ -n "${TV_HOST:-}" ] || { echo "TV_HOST is not set" >&2; exit 2; }
case "$TV_HOST" in *:*) ;; *) TV_HOST=$TV_HOST:5555 ;; esac
export TV_HOST
PY=tools/venv/bin/python
APP=com.gathin.tvhome
SERVICES="$APP/.FamilyGuardService:$APP/.HomeKeyService"
status=0

for list in family/lists/85qm7k-debloat.txt family/lists/85qm7k-home.txt; do
  echo "== $list"
  "$PY" -I tools/check.py $FIX "$list" $APP
  rc=$?
  [ $rc -eq 2 ] && exit 2
  [ $rc -ne 0 ] && status=1
done

echo "== family launcher"
state=$("$PY" -I tools/tv.py "pm path $APP >/dev/null 2>&1 && echo installed=yes || echo installed=no
cmd package resolve-activity -a android.intent.action.MAIN -c android.intent.category.HOME | grep -m1 packageName | sed 's/.*packageName=/home=/'
echo services=\$(settings get secure enabled_accessibility_services)
echo a11y=\$(settings get secure accessibility_enabled)
dumpsys package $APP | grep -q 'WRITE_SECURE_SETTINGS: granted=true' && echo secure=yes || echo secure=no
appops get $APP REQUEST_INSTALL_PACKAGES | grep -q ': allow' && echo updates=yes || echo updates=no") || exit 2
get() { printf '%s\n' "$state" | sed -n "s/^$1=//p" | head -1; }
problems=()
[ "$(get installed)" = yes ] || problems+=("the launcher is not installed")
[ "$(get home)" = $APP ] || problems+=("Home is $(get home), not the family launcher")
case ":$(get services):" in *":$APP/.FamilyGuardService:"*) ;; *) problems+=("the gatekeeper is off");; esac
case ":$(get services):" in *":$APP/.HomeKeyService:"*) ;; *) problems+=("the key helper is off");; esac
[ "$(get a11y)" = 1 ] || problems+=("accessibility is off")
[ "$(get secure)" = yes ] || problems+=("the launcher can't repair its services (WRITE_SECURE_SETTINGS)")

# Not drift: updates from the Parent area are optional (setup.sh allows them; appops set ... allow, by hand).
[ "$(get updates)" = yes ] || echo "note: the launcher can't install its own updates (appops REQUEST_INSTALL_PACKAGES)"

if [ ${#problems[@]} -eq 0 ]; then
  echo "in place: launcher, Home, gatekeeper, key helper"
elif [ -z "$FIX" ]; then
  printf 'drift: %s\n' "${problems[@]}"
  status=1
elif [ "$(get installed)" != yes ]; then
  printf 'drift: %s\n' "${problems[@]}"
  echo "can't fix: install the launcher first (family/tools/setup.sh)"
  status=1
else
  printf 'fixing: %s\n' "${problems[@]}"
  "$PY" -I tools/tv.py "pm grant $APP android.permission.WRITE_SECURE_SETTINGS
s=\$(settings get secure enabled_accessibility_services); case \"\$s\" in null|'') s=$SERVICES ;; esac
for svc in $APP/.FamilyGuardService $APP/.HomeKeyService; do case \":\$s:\" in *\":\$svc:\"*) ;; *) s=\"\$s:\$svc\" ;; esac; done
settings put secure enabled_accessibility_services \"\$s\"; settings put secure accessibility_enabled 1
cmd package set-home-activity $APP/.MainActivity >/dev/null 2>&1; true" >/dev/null || exit 2
  exec "$0"   # read it all back
fi
exit $status
