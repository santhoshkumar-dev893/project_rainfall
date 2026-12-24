#!/usr/bin/env bash
# Usage: ./prepare-widget.sh <APPSAIL_URL> <OUTPUT_DIR>
# Copies widget/app into <OUTPUT_DIR>/app and writes your AppSail URL into the copy, so the real
# URL never lands in the repository. Then, from <OUTPUT_DIR>, you run zet validate and zet pack.
set -euo pipefail

URL=${1:?AppSail URL, for example https://customer-360-api-123456789.development.catalystappsail.com}
OUT=${2:?output folder (must be outside this repository, and must not exist or must be empty)}
HERE="$(cd "$(dirname "$0")" && pwd -P)"   # -P: real paths, so a symlink cannot hide the repository

case "$URL" in
  https://*) ;;
  *) echo "The AppSail URL must start with https://" >&2; exit 1 ;;
esac
case "$URL" in
  *[[:space:]\"\'\\\|\&]*) echo "The URL has a character that is not allowed" >&2; exit 1 ;;
esac
URL=${URL%/}   # no trailing slash: the widget adds /api/v1/... itself

REPO_ROOT="$(cd "$HERE/.." && pwd -P)"
# Work out the absolute path first, so nothing is created inside the repository before the check.
PARENT="$(cd "$(dirname "$OUT")" 2>/dev/null && pwd -P)" || { echo "The parent of $OUT does not exist" >&2; exit 1; }
BASE="$(basename "$OUT")"
case "$BASE" in
  .|..|"") echo "Give a folder name, not . or .." >&2; exit 1 ;;
esac
OUT="$PARENT/$BASE"
case "$OUT" in
  "$REPO_ROOT"|"$REPO_ROOT"/*) echo "Choose an output folder outside the repository" >&2; exit 1 ;;
esac
# A symlink as the last part of the path could point into the repository: refuse it, create the folder, then
# check the real location again before writing anything.
if [ -L "$OUT" ]; then echo "$OUT is a symlink; give a real folder" >&2; exit 1; fi
mkdir -p "$OUT"
REAL="$(cd "$OUT" && pwd -P)"
case "$REAL" in
  "$REPO_ROOT"|"$REPO_ROOT"/*) echo "Choose an output folder outside the repository" >&2; exit 1 ;;
esac
OUT="$REAL"
if [ -n "$(ls -A "$OUT" 2>/dev/null)" ]; then echo "$OUT is not empty" >&2; exit 1; fi

mkdir -p "$OUT/app"
# Only the files a widget needs. preview.html is for local testing and stays behind.
for f in widget.html setup.html customer-360.js customer-360.css; do
  sed "s|https://YOUR-APPSAIL-URL|$URL|g" "$HERE/app/$f" > "$OUT/app/$f"
done

if grep -q 'YOUR-APPSAIL-URL' "$OUT/app/widget.html" "$OUT/app/setup.html"; then
  echo "The placeholder is still in the copy" >&2; exit 1
fi
echo "Widget files written to $OUT/app (AppSail URL set)."
echo "Next: copy them into the project that 'zet init' created, then zet validate and zet pack."
