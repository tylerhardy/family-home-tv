#!/usr/bin/env bash
# Offers a launcher build to the TV through the companion app: builds it as VERSION, then puts it in the page's update
# folder (DATA/update: update.apk and update.json). The TV sees it within a day, or at once from Parent area, Check
# for updates, and installs it only when a parent presses Install there and on Android's prompt. The build must be
# signed with the key the TV's launcher was installed with (work/signing here), or the TV refuses it.
#
# Usage: family/tools/offer-update.sh <MAJOR.MINOR.PATCH> <page data folder>
#   e.g. family/tools/offer-update.sh 1.3.0 ~/docker/appdata/tv-companion
#   APK=<file> skips the build and offers that file (it must already carry that version).
set -euo pipefail
cd "$(dirname "$0")/../.."
[ $# -eq 2 ] || { echo "usage: family/tools/offer-update.sh <MAJOR.MINOR.PATCH> <page data folder>" >&2; exit 2; }
version=$1; dest=$2/update
[ -d "$2" ] || { echo "no folder $2" >&2; exit 2; }
[[ $version =~ ^([0-9]+)\.([0-9]{1,2})\.([0-9]{1,2})$ ]] || { echo "version must be MAJOR.MINOR.PATCH" >&2; exit 2; }
code=$((100000 + 10#${BASH_REMATCH[1]} * 10000 + 10#${BASH_REMATCH[2]} * 100 + 10#${BASH_REMATCH[3]}))
if [ -z "${APK:-}" ]; then
  FAMILY_VERSION=$version family/tools/build.sh
  APK=launcher/app/build/outputs/apk/release/app-release.apk
fi
mkdir -p "$dest"
sha=$(sha256sum "$APK" | cut -d' ' -f1)
# The apk first, then the metadata naming it, each by rename, so the page never offers a half-written file.
cp "$APK" "$dest/update.apk.tmp" && mv "$dest/update.apk.tmp" "$dest/update.apk"
printf '{"name": "%s", "code": %d, "sha256": "%s"}\n' "$version" "$code" "$sha" > "$dest/update.json.tmp"
mv "$dest/update.json.tmp" "$dest/update.json"
echo "offered $version (code $code, sha256 ${sha:0:16}…) in $dest"
