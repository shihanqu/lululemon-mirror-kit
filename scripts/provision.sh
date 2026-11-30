#!/bin/bash
# The fast path for a Qualcomm-board mirror (MSM8916, FCC 2AOSD-RLSYM1R0), as refined over three units.
#
#   scripts/provision.sh check <unit>               read-only: wait for fastboot, compare with known-good values
#   scripts/provision.sh flash <serial>             IRREVERSIBLE: write system + userdata, reboot
#   scripts/provision.sh firstboot <serial>         over USB: wait for boot, agent as device owner, Wi-Fi radio on,
#                                                   open scrcpy so YOU join your Wi-Fi (the password is yours to type)
#   scripts/provision.sh apps <ip> "<name>" [tz]    over Wi-Fi: debug screen as Home, name/timezone, Bluetooth on
#
# Fastboot: cut mains ~10 s, hold SW3 (right-hand button under the "FW AD" sticker on the main board), switch
# mains on, keep holding 5-10 s; the glass stays black. After a long power-off the first try often boots
# normally — just repeat. On macOS click "Allow" for the new accessory, or fastboot sees nothing.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
IMG="$ROOT/images/glass-panes-mirror-android-2"
GP_HOME="$ROOT/images/glass-panes-adb-home"
TOKEN_FILE="$ROOT/signing/token.txt"
say() { printf '\n== %s\n' "$*"; }
die() { echo "error: $*" >&2; exit 1; }

phase="${1:-}"; shift || true
case "$phase" in
check)
  unit="${1:?usage: check <unit-name, e.g. mirror-2>}"
  python3 "$ROOT/tools/mirror_check.py" usb || true
  say "waiting for fastboot (hold SW3 at cold power-on; click Allow on macOS)…"
  until [ -n "$(fastboot devices 2>/dev/null)" ]; do sleep 1; done
  python3 "$ROOT/tools/mirror_check.py" fastboot "$unit"
  echo; echo "Record the board label next to the micro-USB port:"
  echo "  python3 tools/mirror_check.py note $unit --board-rev RevPxx"
  echo "RevP18-RevP21 are proven. Then: scripts/provision.sh flash <serial shown above>"
  ;;

flash)
  S="${1:?usage: flash <fastboot serial>}"
  fastboot devices | grep -q "^$S" || die "$S is not in fastboot"
  [ "$(fastboot -s "$S" getvar product 2>&1 | awk -F': ' '/^product:/{print $2}')" = MSM8916 ] || die "not an MSM8916 board"
  for v in "partition-size:system 0x4cccd000" "partition-size:userdata 0x14cccd000"; do
    set -- $v; got="$(fastboot -s "$S" getvar "$1" 2>&1 | awk -F': ' -v k="$1" '$1==k{gsub(/^[[:space:]]+|[[:space:]]+$/, "", $2); print $2}')"
    [ "$got" = "$2" ] || die "$1 is '$got', expected $2: stop, this board differs"
  done
  "$ROOT/scripts/get-images.sh" >/dev/null || die "images missing or unverified: run scripts/get-images.sh"
  echo "This PERMANENTLY replaces the stock software on $S (no backup is possible)."
  read -r -p "Type the serial to flash: " typed
  [ "$typed" = "$S" ] || die "not confirmed"
  say "flashing system (~75 s)"; fastboot -s "$S" flash system "$IMG/system.img"
  say "flashing userdata (~12 s)"; fastboot -s "$S" -S 0 flash userdata "$IMG/userdata.sparse"
  fastboot -s "$S" reboot
  adb kill-server >/dev/null 2>&1 || true
  HOME="$GP_HOME" adb start-server >/dev/null 2>&1
  echo "Rebooting. adb now uses the project key. Next: scripts/provision.sh firstboot $S"
  ;;

firstboot)
  S="${1:?usage: firstboot <serial>}"
  [ -f "$TOKEN_FILE" ] || die "no signing/token.txt: run scripts/init-signing.sh"
  A() { adb -s "$S" shell "$@" 2>&1 | tr -d '\r'; }
  "$ROOT/apps/build.sh" agent | tail -1
  say "waiting for first boot (3-5 min; click Allow on macOS if asked)"
  t0=$(date +%s)
  until [ "$(adb devices | awk -v s="$S" '$1==s{print $2}')" = device ]; do
    [ $(( $(date +%s) - t0 )) -gt 600 ] && die "no authorized adb after 10 min (is adb using the project key? apps/mirrorctl.sh usb-adb)"
    sleep 3
  done
  until [ "$(A getprop sys.boot_completed)" = 1 ]; do sleep 2; done
  echo "booted after $(( $(date +%s) - t0 )) s"
  echo "kernel: $(A cat /proc/version | sed -E 's/^Linux version ([^ ]+).*(#1 .*)$/\1  \2/')"
  A 'settings put global stay_on_while_plugged_in 7; settings put system screen_off_timeout 2147483647; input keyevent 82; settings put system accelerometer_rotation 0; settings put system user_rotation 3'
  say "agent: install, device owner, start"
  adb -s "$S" install -r "$ROOT/build/agent/agent.apk" | tail -1
  A dpm set-device-owner dev.mirror.agent/.AdminReceiver | head -1
  A am startservice -n dev.mirror.agent/.AgentService >/dev/null
  sleep 3
  adb -s "$S" forward tcp:18686 tcp:8686 >/dev/null
  T="$(cat "$TOKEN_FILE")"
  curl -sS -m 20 -X POST -H "X-Token: $T" http://127.0.0.1:18686/setup | python3 -c 'import json,sys; print("setup:", json.load(sys.stdin)["steps"])'
  say "Wi-Fi radio on (through the agent; tapping the switch is unreliable)"
  curl -sS -m 70 -X POST -H "X-Token: $T" "http://127.0.0.1:18686/wifi?on=1" | tr -d '\n' | sed 's/  */ /g'; echo
  sleep 12
  echo "driver=$(A getprop wlan.driver.status)  MAC=$(A cat /sys/class/net/wlan0/address)"
  A am start -a android.settings.WIFI_SETTINGS >/dev/null
  say "Join your Wi-Fi in the scrcpy window (it shows the mirror's screen), then close it."
  if command -v scrcpy >/dev/null; then scrcpy -s "$S" --max-size 1280 --window-title "$S" --no-audio >/dev/null 2>&1 || true; fi
  ip="$(A ip -4 addr show wlan0 | grep -o 'inet [0-9.]*' | cut -d' ' -f2)"
  if [ -n "$ip" ]; then echo "mirror IP: $ip   Next: scripts/provision.sh apps $ip \"<name>\""; else echo "not on Wi-Fi yet: join it, then read the IP with: adb -s $S shell ip -4 addr show wlan0"; fi
  ;;

apps)
  ip="${1:?usage: apps <ip> \"<name>\" [timezone]}"; name="${2:?name, e.g. \"Mirror #2\"}"
  tz="${3:-$(readlink /etc/localtime 2>/dev/null | sed 's|.*/zoneinfo/||')}"
  export MIRROR_HOST="$ip"
  curl -s -m 5 "http://$ip:8686/ping" >/dev/null || die "agent not reachable at $ip:8686"
  say "debug screen: build, install over Wi-Fi, make it Home"
  "$ROOT/apps/mirrorctl.sh" deploy debug | grep -E '"status"|"message"' || true
  sleep 6
  cfg="$(python3 -c 'import json,sys; print(json.dumps({"name": sys.argv[1], "timezone": sys.argv[2]}))' "$name" "$tz")"
  "$ROOT/apps/mirrorctl.sh" config "$cfg" | grep -E '"name"|"timezone"' || true
  TIMEOUT=40 "$ROOT/apps/mirrorctl.sh" bluetooth on | grep -E '"state"' || true
  sleep 8
  "$ROOT/apps/mirrorctl.sh" stats | python3 -c '
import json, sys
s = json.load(sys.stdin)["stats"]
a = {l["k"]: l["v"] for l in s["attached"]}
print("camera:", a.get("camera"), "|", a.get("preview")); print("mic:", a.get("mic"), "| presence:", a.get("presence"))'
  echo "Done. Unplug USB, cut mains ~10 s, power on, then check: MIRROR_HOST=$ip apps/mirrorctl.sh status"
  ;;

*) sed -n '2,13p' "$0"; exit 2 ;;
esac
