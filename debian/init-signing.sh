#!/bin/bash
# NOTE: Debian/Linux-specific variant of the upstream kit script.
# Do not use this on macOS; the upstream script in apps/ or scripts/ is for macOS.

# Creates YOUR signing key and API token in signing/ (never commit that folder).
# The agent becomes Android "device owner" and only accepts updates signed with this key:
# back up signing/ — losing it means USB + factory reset to change the agent.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JH="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
KEYTOOL="$JH/bin/keytool"
[ -x "$KEYTOOL" ] || KEYTOOL="$(command -v keytool || true)"
[ -n "$KEYTOOL" ] || { echo "keytool not found: install a JDK (e.g. brew install openjdk@21) or set JAVA_HOME"; exit 1; }

S="$ROOT/signing"
mkdir -p "$S"; chmod 700 "$S"
if [ ! -f "$S/keystore.pass" ]; then python3 -c 'import secrets;print(secrets.token_urlsafe(24))' > "$S/keystore.pass"; fi
if [ ! -f "$S/token.txt" ]; then python3 -c 'import secrets;print(secrets.token_hex(20))' > "$S/token.txt"; fi
chmod 600 "$S/keystore.pass" "$S/token.txt"
if [ ! -f "$S/mirror-release.jks" ]; then
  "$KEYTOOL" -genkeypair -keystore "$S/mirror-release.jks" -storetype PKCS12 -alias mirror \
    -keyalg RSA -keysize 3072 -validity 18250 -dname "CN=Mirror Apps (local)" \
    -storepass "$(cat "$S/keystore.pass")" -keypass "$(cat "$S/keystore.pass")" >/dev/null
  chmod 600 "$S/mirror-release.jks"
  echo "created signing/mirror-release.jks"
else
  echo "signing/mirror-release.jks already exists (kept)"
fi
echo "signing/ is ready. Back it up somewhere safe; never commit it."
