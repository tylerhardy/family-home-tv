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
tools/docker-build.sh launcher ${HOUSEHOLD[@]+"${HOUSEHOLD[@]}"} testReleaseUnitTest lintRelease assembleRelease
