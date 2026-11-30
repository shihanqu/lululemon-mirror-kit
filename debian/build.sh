#!/bin/bash
# NOTE: Debian/Linux-specific variant of the upstream kit script.
# Do not use this on macOS; the upstream script in apps/ or scripts/ is for macOS.

# Build signed APKs without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Usage: apps/build.sh agent|debug [...]      Output: build/<app>/<app>.apk
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="$ROOT/tools/android-sdk"
BT="$SDK/build-tools/35.0.0"
AJ="$SDK/platforms/android-23/android.jar"
# Linux (and macOS-with-JAVA_HOME-set): prefer the host JDK; macOS keeps its default only if set.
if [ -z "${JAVA_HOME:-}" ]; then
  _JAVA="$(command -v java)"
  export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$_JAVA")")")"
fi
export PATH="$JAVA_HOME/bin:$PATH"
SIGN="$ROOT/signing"

[ $# -ge 1 ] || { echo "usage: $0 agent|debug ..."; exit 2; }
[ -f "$AJ" ] || { echo "missing $AJ"; exit 1; }
[ -f "$SIGN/token.txt" ] || { echo "missing $SIGN/token.txt"; exit 1; }

# Monotonic version code: minutes since 2026-01-01 UTC, so every build can replace the last.
VC=$(( ($(date -u +%s) - 1767225600) / 60 ))

for APP in "$@"; do
  SRC="$ROOT/apps/$APP"
  OUT="$ROOT/build/$APP"
  [ -d "$SRC" ] || { echo "no app $APP"; exit 2; }
  rm -rf "$OUT"; mkdir -p "$OUT/gen/dev/mirror/common" "$OUT/classes" "$OUT/dex"

  # Secrets compiled into the APK (token is local-only, never in the source tree).
  cat > "$OUT/gen/dev/mirror/common/Secrets.java" <<EOF
package dev.mirror.common;
public final class Secrets {
    public static final String TOKEN = "$(cat "$SIGN/token.txt")";
    public static final int VERSION_CODE = $VC;
    private Secrets() {}
}
EOF

  RES_ARGS=()
  if [ -d "$SRC/res" ]; then
    "$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/res.zip"
    RES_ARGS=("$OUT/res.zip")
  fi
  "$BT/aapt2" link -o "$OUT/base.apk" -I "$AJ" --manifest "$SRC/AndroidManifest.xml" \
    --java "$OUT/gen" --min-sdk-version 23 --target-sdk-version 23 \
    --version-code "$VC" --version-name "1.$VC" ${RES_ARGS[@]+"${RES_ARGS[@]}"}

  find "$SRC/src" "$ROOT/apps/common/src" "$OUT/gen" -name '*.java' | sed 's/.*/"&"/' > "$OUT/sources.txt"
  javac -source 8 -target 8 -Xlint:-options -encoding UTF-8 -bootclasspath "$AJ:$BT/core-lambda-stubs.jar" \
    -d "$OUT/classes" @"$OUT/sources.txt"

  jar cf "$OUT/classes.jar" -C "$OUT/classes" .
  "$BT/d8" --release --min-api 23 --lib "$AJ" --output "$OUT/dex" "$OUT/classes.jar"

  cp "$OUT/base.apk" "$OUT/unsigned.apk"
  (cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes.dex)
  "$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
  "$BT/apksigner" sign --ks "$SIGN/mirror-release.jks" --ks-pass "file:$SIGN/keystore.pass" \
    --ks-key-alias mirror \
    --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 23 \
    --out "$OUT/$APP.apk" "$OUT/aligned.apk"
  "$BT/apksigner" verify --min-sdk-version 23 --verbose "$OUT/$APP.apk" | grep -E "Verified using v1|Verified using v2|^DOES" || true
  rm -f "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT/base.apk"
  echo "built $OUT/$APP.apk  versionCode=$VC  $(stat -c%s "$OUT/$APP.apk" 2>/dev/null || stat -f%z "$OUT/$APP.apk") bytes"
done
