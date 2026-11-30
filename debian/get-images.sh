#!/bin/bash
# NOTE: Debian/Linux-specific variant of the upstream kit script.
# Do not use this on macOS; the upstream script in apps/ or scripts/ is for macOS.

# Downloads and verifies the third-party pieces this kit uses but does not redistribute:
#  - the community replacement Android 6 images for the Qualcomm board (Glass Panes release
#    "mirror-android-2": system.img + userdata.sparse, ~1 GB)
#  - the Glass Panes project ADB key, the only key those images trust over USB (published on purpose
#    by that project), placed in a separate adb home so your own ~/.android key is never touched.
# Source: https://github.com/git-nimrod/glass-panes — check its licences and notes before use.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMG="$ROOT/images/glass-panes-mirror-android-2"
KEY="$ROOT/images/glass-panes-adb-home/.android"
REL="https://github.com/git-nimrod/glass-panes/releases/download/mirror-android-2"
RAW="https://raw.githubusercontent.com/git-nimrod/glass-panes/main/mirror-app/android/project-key"
SYS_SHA=bdb6b8445296666162256affa968d590075f56a8ad2229930f8502b9703e35c1
DATA_SHA=74b1f57ac20ce7c56065083a2bc3ddd283493be29d851fd04efc156ec96cf908
KEY_FP=d1136089b616007563925696f546424a   # md5 of the decoded public key, as Android logs it

mkdir -p "$IMG" "$KEY"
check() { [ -f "$1" ] && [ "$(shasum -a 256 "$1" | cut -d' ' -f1)" = "$2" ]; }
for pair in "system.img $SYS_SHA" "userdata.sparse $DATA_SHA"; do
  set -- $pair
  if check "$IMG/$1" "$2"; then echo "ok   $1 (already verified)"; continue; fi
  echo "get  $1"; curl -sSfL "$REL/$1" -o "$IMG/$1.part" && mv "$IMG/$1.part" "$IMG/$1"
  check "$IMG/$1" "$2" || { echo "FAIL $1: SHA-256 mismatch — delete it and retry"; exit 1; }
  echo "ok   $1"
done
if [ ! -f "$KEY/adbkey" ]; then
  curl -sSfL "$RAW/adbkey" -o "$KEY/adbkey"; curl -sSfL "$RAW/adbkey.pub" -o "$KEY/adbkey.pub"; chmod 600 "$KEY/adbkey"
fi
if command -v md5 >/dev/null; then fp="$(awk '{print $1}' "$KEY/adbkey.pub" | base64 -d | md5)"
elif command -v md5sum >/dev/null; then fp="$(awk '{print $1}' "$KEY/adbkey.pub" | base64 -d | md5sum | cut -d' ' -f1)"
else echo "md5/md5sum not found" >&2; exit 1; fi
[ "$fp" = "$KEY_FP" ] || { echo "FAIL project key fingerprint $fp (expected $KEY_FP)"; exit 1; }
echo "ok   project ADB key (fingerprint $KEY_FP)"
