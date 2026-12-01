#!/bin/bash
# NOTE: Debian/Linux-specific variant of the upstream kit script.
# Do not use this on macOS; the upstream script in apps/ or scripts/ is for macOS.

# Downloads the two Android SDK packages the build needs into tools/android-sdk/ (about 147 MB):
#   platforms;android-23  (platform-23_r03.zip)   and   build-tools;35.0.0 (macOS zip)
# Both come from dl.google.com and are covered by the Android SDK License Agreement:
#   https://developer.android.com/studio/terms
# Run with --accept-license to confirm you accept it. Checksums come from Google's repository index.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="$ROOT/tools/android-sdk"
[ "${1:-}" = "--accept-license" ] || { sed -n '2,6p' "$0"; exit 2; }
if [ -f "$SDK/platforms/android-23/android.jar" ] && [ -x "$SDK/build-tools/35.0.0/aapt2" ]; then
  echo "SDK already present in tools/android-sdk"; exit 0
fi
DL="$(mktemp -d)"; trap 'rm -rf "$DL"' EXIT
curl -sSf https://dl.google.com/android/repository/repository2-3.xml -o "$DL/repo.xml"
python3 -I - "$DL/repo.xml" > "$DL/sums.txt" <<'EOF'
import sys, xml.etree.ElementTree as ET
import platform
_os=platform.system().lower()
_bt={"linux": "build-tools_r35_linux.zip", "darwin": "build-tools_r35_macosx.zip"}.get(_os)
assert _bt, "unsupported OS " + _os
want = {"platforms;android-23": "platform-23_r03.zip", "build-tools;35.0.0": _bt}
for p in ET.parse(sys.argv[1]).getroot().iter():
    if p.tag.endswith("remotePackage") and p.get("path") in want:
        for c in p.iter():
            if c.tag.endswith("complete"):
                url = next(x.text for x in c if x.tag.endswith("url"))
                if url == want[p.get("path")]:
                    print(next(x.text for x in c if x.tag.endswith("checksum")), url)
EOF
[ "$(wc -l < "$DL/sums.txt")" -eq 2 ] || { echo "could not find both packages in Google's index"; exit 1; }
while read -r sum f; do curl -sSfL "https://dl.google.com/android/repository/$f" -o "$DL/$f"; echo "$sum  $DL/$f"; done < "$DL/sums.txt" > "$DL/check.txt"
shasum -a 1 -c "$DL/check.txt"
mkdir -p "$SDK/platforms" "$SDK/build-tools"
unzip -q -o "$DL/platform-23_r03.zip" -d "$DL/p" && rm -rf "$SDK/platforms/android-23" && mkdir -p "$SDK/platforms/android-23" && cp -r "$DL/p/android-6.0/"* "$SDK/platforms/android-23/"
grep -q 'build-tools_r35.*\.zip' "$DL/sums.txt" && BT_ZIP="$(awk '{print $2}' "$DL/sums.txt" | grep '^build-tools')"
unzip -q -o "$DL/$BT_ZIP" -d "$DL/b" && rm -rf "$SDK/build-tools/35.0.0" && mkdir -p "$SDK/build-tools/35.0.0" && cp -r "$DL/b/android-15/"* "$SDK/build-tools/35.0.0/" && chmod +x "$SDK/build-tools/35.0.0/"*
echo "SDK installed in tools/android-sdk"
