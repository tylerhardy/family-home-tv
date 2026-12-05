#!/usr/bin/env bash
# Copies the themes named in family/looks.txt, and the family base config (household or neutral), into the launcher's assets
# (launcher/app/src/main/assets/family_looks, gitignored). Run before a build; family/tools/build.sh does.
set -euo pipefail
cd "$(dirname "$0")/../.."
OUT=launcher/app/src/main/assets/family_looks
find "$OUT" -mindepth 1 ! -name .gitignore -exec rm -rf {} +
# The household's own base (family/household, private) or the neutral one: what every look is merged over.
BASE=family/theme/base.json
[ -f family/household/theme/config.json ] && BASE=family/household/theme/config.json
cp "$BASE" "$OUT/base.json"
: > "$OUT/index.txt"
grep -vE '^\s*(#|$)' family/looks.txt | while read -r name; do
  src=themes/$name
  [ -f "$src/config.json" ] || { echo "no theme at $src" >&2; exit 1; }
  mkdir -p "$OUT/$name"
  cp "$src/config.json" "$OUT/$name/"
  [ -f "$src/wallpaper.jpg" ] && cp "$src/wallpaper.jpg" "$OUT/$name/"
  if [ -d "$src/wallpapers" ]; then
    mkdir -p "$OUT/$name/wallpapers"
    find "$src/wallpapers" -maxdepth 1 -type f \( -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.png' -o -iname '*.webp' -o -name captions.txt \) \
      -exec cp {} "$OUT/$name/wallpapers/" \;
  fi
  echo "$name" >> "$OUT/index.txt"
done
echo "$(wc -l < "$OUT/index.txt") looks, $(du -sh "$OUT" | cut -f1) in $OUT"
