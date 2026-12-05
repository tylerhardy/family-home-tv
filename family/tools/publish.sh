#!/usr/bin/env bash
# Copies this repo's committed files into the public Family Home TV checkout, leaving out the household's own:
# family/docs, family/household, the agent notes, and the two files the public repo keeps its own copy of
# (README.md, with its pointer to family/README.md, and family/.gitignore). Then lays family/public/ over the top:
# the public repo's own landing page (.github/README.md), SECURITY.md and issue templates, kept here so this repo's
# copies of upstream's files stay upstream's and merge cleanly. family/public/DROP lists upstream files the public
# repo leaves out. Shows what changed; commits nothing.
#
# Usage: family/tools/publish.sh <public checkout>   e.g. family/tools/publish.sh ../family-home-tv
set -euo pipefail
cd "$(dirname "$0")/../.."
[ $# -eq 1 ] && [ -d "$1/.git" ] || { echo "usage: family/tools/publish.sh <public checkout>" >&2; exit 2; }
DEST=$(cd "$1" && pwd)
[ -z "$(git -C "$DEST" status --porcelain)" ] || { echo "$DEST has uncommitted changes; commit or clear them first" >&2; exit 1; }
EXCLUDE=(--exclude=/.git --exclude=/family/docs/ --exclude=/family/household/ --exclude=/family/PRIMER.md
         --exclude=/family/CLAUDE.md --exclude=/CLAUDE.md --exclude=/README.md --exclude=/family/.gitignore
         --exclude=/family/public/)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
git archive HEAD | tar -x -C "$TMP"
rsync -a --delete "${EXCLUDE[@]}" "$TMP/" "$DEST/"
rsync -a --exclude=/DROP "$TMP/family/public/" "$DEST/"
grep -v '^#' "$TMP/family/public/DROP" | while read -r f; do [ -n "$f" ] && rm -f -- "$DEST/${f:?}"; done
echo "from $(git rev-parse --short=8 HEAD):"
git -C "$DEST" status --short
