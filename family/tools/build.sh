#!/usr/bin/env bash
# The family build: sync the theme looks into the assets, then upstream's build with its tests and lint.
set -euo pipefail
cd "$(dirname "$0")/../.."
family/tools/sync-looks.sh
# This household's values (family/household, kept out of the public repo); without the folder, the neutral defaults.
HOUSEHOLD=()
[ -f family/household/res/values/family.xml ] && HOUSEHOLD=(-PfamilyHousehold=family/household/res)
# The signing key in work/signing (gitignored) when there is one, so each build installs over the last;
# otherwise the build image's own debug key.
[ -z "${HOST_KEY_DIR:-}" ] && [ -d work/signing ] && export HOST_KEY_DIR=$PWD/work/signing
# FAMILY_VERSION=1.3.0 names the build and numbers it as release.yml does, so an update offered by the companion app
# (family/tools/offer-update.sh) is newer than what the TV runs.
VERSION=()
if [ -n "${FAMILY_VERSION:-}" ]; then
  [[ $FAMILY_VERSION =~ ^([0-9]+)\.([0-9]{1,2})\.([0-9]{1,2})$ ]] || { echo "FAMILY_VERSION must be MAJOR.MINOR.PATCH" >&2; exit 2; }
  VERSION=(-PfamilyVersionName="$FAMILY_VERSION"
           -PfamilyVersionCode=$((100000 + 10#${BASH_REMATCH[1]} * 10000 + 10#${BASH_REMATCH[2]} * 100 + 10#${BASH_REMATCH[3]})))
fi
tools/docker-build.sh launcher ${HOUSEHOLD[@]+"${HOUSEHOLD[@]}"} ${VERSION[@]+"${VERSION[@]}"} testReleaseUnitTest lintRelease assembleRelease
