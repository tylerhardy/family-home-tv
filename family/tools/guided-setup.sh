#!/usr/bin/env bash
# A guided first install for someone new to ADB: asks for what it needs, checks each step before the next, then
# runs setup.sh (and companion-pair.sh if you run the companion app). Everything it does can be undone with
# family/tools/restore-stock.sh.
#
# Usage: family/tools/guided-setup.sh          (TV_HOST=<tv ip> skips the first question)
set -euo pipefail
cd "$(dirname "$0")/../.."
REPO=tylerhardy/family-home-tv

say() { printf '\n== %s\n' "$*"; }
ask() { local a; read -r -p "$1${2:+ [$2]}: " a; echo "${a:-${2:-}}"; }
yes() { local a; read -r -p "$1 [y/N]: " a; [[ $a =~ ^[Yy] ]]; }

say "1. Tools on this computer"
command -v python3 >/dev/null || { echo "Install Python 3.10 or later, then run this again." >&2; exit 2; }
if [ ! -x tools/venv/bin/python ]; then
  echo "Setting up tools/venv (once)..."
  python3 -m venv tools/venv && tools/venv/bin/pip install -q -r tools/requirements.txt
fi
echo "ok"

say "2. The TV"
cat <<'TXT'
On the TV: Settings > System > About, select "Android TV OS build" seven times to unlock Developer options.
Then Settings > System > Developer options: turn on "USB debugging" and "Network debugging" (names vary).
The TV's address is under Settings > Network & Internet.
TXT
TV_HOST=${TV_HOST:-$(ask "The TV's IP address")}
case "$TV_HOST" in *:*) ;; *) TV_HOST=$TV_HOST:5555 ;; esac
export TV_HOST
echo "Connecting. If the TV asks to allow USB debugging from this computer, choose Always allow."
tools/venv/bin/python -I tools/tv.py --probe || {
  echo "Couldn't reach the TV at $TV_HOST. Check Network debugging is on and the address is right." >&2; exit 1; }
DEVICE=$(tools/venv/bin/python -I tools/tv.py "getprop ro.product.device" 2>/dev/null | tr -d '\r\n ')

say "3. The launcher"
APK=launcher/app/build/outputs/apk/release/app-release.apk
if [ ! -f "$APK" ]; then
  yes "No local build here. Download the latest signed release from GitHub?" || {
    echo "Build it with family/tools/build.sh, or download it from https://github.com/$REPO/releases, and run this again."; exit 2; }
  DL=$(mktemp -d); trap 'rm -rf "$DL"' EXIT
  tag=$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" | python3 -c 'import json,sys; print(json.load(sys.stdin)["tag_name"])')
  curl -fsSL -o "$DL/family-home-tv-$tag.apk" "https://github.com/$REPO/releases/download/$tag/family-home-tv-$tag.apk"
  curl -fsSL -o "$DL/SHA256SUMS" "https://github.com/$REPO/releases/download/$tag/SHA256SUMS"
  (cd "$DL" && grep " family-home-tv-$tag.apk\$" SHA256SUMS | sha256sum -c -) || { echo "The download didn't match its checksum." >&2; exit 1; }
  APK=$DL/family-home-tv-$tag.apk
fi
echo "Installing $(basename "$APK")"

say "4. Debloat"
if [ "$DEVICE" = G08 ]; then
  echo "A TCL G08 set (the QM7K family): the tested debloat list applies. setup.sh turns off the preloads and hands Home over."
else
  echo "This TV ($DEVICE) has no tested debloat list here, so setup.sh only installs the launcher and turns on its services."
  echo "Upstream's examples/ folder has lists for many sets; tools/disable.sh runs one."
  export SKIP_DEBLOAT=1
fi
yes "Go ahead?" || { echo "Stopped; nothing changed on the TV."; exit 0; }
family/tools/setup.sh "$APK"

say "5. The companion app (optional)"
if yes "Do you run the companion app (companion/) and want to pair the TV with it now?"; then
  url=$(ask "The page's address" "https://tv.example.com")
  tok=$(ask "The token file the server reads" "./companion/tv_token")
  family/tools/companion-pair.sh "$url" "$tok"
fi

say "Done"
echo "Open the Parent tile on the TV's Home and choose a PIN. family/GUIDE.md walks through the rest."
