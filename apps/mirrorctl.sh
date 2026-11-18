#!/bin/bash
# Control a mirror over Wi-Fi (no USB): build + deploy apps, status, screenshots, config.
#   apps/mirrorctl.sh deploy debug|agent     build, install silently via the agent (debug: also setup + launch)
#   apps/mirrorctl.sh status                 agent status JSON
#   apps/mirrorctl.sh stats                  debug-screen stats JSON
#   apps/mirrorctl.sh shot [name]            screenshot -> build/shots/<name>.png
#   apps/mirrorctl.sh config                 show debug-screen config
#   apps/mirrorctl.sh config '{"k":v}'       change config (screen restarts)
#   apps/mirrorctl.sh config reset           back to defaults
#   apps/mirrorctl.sh bluetooth [on|off]     show or switch Bluetooth (persists across reboots)
#   apps/mirrorctl.sh wifi [on|off]          Wi-Fi radio (off cuts the agent off; use over an adb forward only)
#   apps/mirrorctl.sh usb-adb [off]          plugging in USB: switch the Mac's adb to the mirrors' trusted key (or back)
#   apps/mirrorctl.sh adb-restart            restart the mirror's adb service (clears a stuck "offline" network adb)
#   apps/mirrorctl.sh usb-allow [serial]     plugging in USB with your OWN adb key: auto-approves the on-glass prompt (per session)
#   apps/mirrorctl.sh sleep | wake          screen off (lockNow) / on, via the agent
#   apps/mirrorctl.sh presence               camera presence JSON (present, motion %, seconds since motion)
#   apps/mirrorctl.sh bench | launch | setup | log [agent|debug] | ping | hosts
# Which mirror: MIRROR_HOST=<ip>, or MIRROR=<name> looked up in mirrors.conf (local file, not committed;
# one "<name> <ip>" per line; see mirrors.conf.example). A line named "default" is used when neither is set.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
lookup() { [ -f "$ROOT/mirrors.conf" ] && awk -v m="$1" '$1==m {print $2; exit}' "$ROOT/mirrors.conf"; }
HOST="${MIRROR_HOST:-}"
[ -z "$HOST" ] && [ -n "${MIRROR:-}" ] && HOST="$(lookup "$MIRROR")"
[ -z "$HOST" ] && HOST="$(lookup default || true)"
need_host() {
  [ -n "$HOST" ] || { echo "Set MIRROR_HOST=<ip> or MIRROR=<name> (from mirrors.conf)." >&2; exit 2; }
  [ -f "$ROOT/signing/token.txt" ] || { echo "No signing/token.txt: run scripts/init-signing.sh first." >&2; exit 2; }
}
A="http://$HOST:8686"; D="http://$HOST:8687"
c() { need_host; curl -sS -m "${TIMEOUT:-30}" -H "X-Token: $(cat "$ROOT/signing/token.txt")" "$@"; echo; }

cmd="${1:-status}"; shift || true
case "$cmd" in
  deploy)
    app="${1:?deploy debug|agent}"
    "$ROOT/apps/build.sh" "$app" | tail -1
    TIMEOUT=240 c --data-binary @"$ROOT/build/$app/$app.apk" "$A/install"
    if [ "$app" = agent ]; then
      echo "waiting for the agent to restart…"
      for i in $(seq 1 30); do sleep 2; curl -s -m 2 "$A/ping" && { echo; break; }; done
    else
      c -X POST "$A/setup" >/dev/null && c -X POST "$A/launch"
    fi ;;
  status) c "$A/status" ;;
  setup) c -X POST "$A/setup" ;;
  launch) c -X POST "$A/launch" ;;
  ping) need_host; curl -s -m 5 "$A/ping"; echo; curl -s -m 5 "$D/ping"; echo ;;
  hosts) [ -f "$ROOT/mirrors.conf" ] && grep -v '^#' "$ROOT/mirrors.conf" || echo "no mirrors.conf (see mirrors.conf.example)" ;;
  usb-adb)
    # The mirrors only trust the Glass Panes project key over USB (its approval is built in; "Always allow"
    # for other keys doesn't stick). 'usb-adb' restarts the Mac's adb with that key; 'usb-adb off' goes back.
    # If you've moved a mirror to your own key, keep it at signing/adb-home/.android/adbkey (local, never
    # committed). Key ORDER matters: when a mirror can't verify any signature (stock-image mirrors keep no
    # adb_keys), adb shows it the HOME key, and those mirrors auto-approve only the project key. So the
    # project key is HOME and your own key rides along in ADB_VENDOR_KEYS; mirrors that persist your key
    # still verify its signature. (Own key as HOME made every stock-image mirror prompt.)
    adb kill-server >/dev/null 2>&1
    PROJECT_HOME="$ROOT/images/glass-panes-adb-home"; OWN_HOME="$ROOT/signing/adb-home"
    if [ "${1:-on}" = off ]; then adb start-server
    elif [ -f "$OWN_HOME/.android/adbkey" ]; then HOME="$PROJECT_HOME" ADB_VENDOR_KEYS="$OWN_HOME/.android/adbkey" adb start-server
    else HOME="$PROJECT_HOME" adb start-server; fi
    sleep 2; adb devices -l ;;
  usb-allow)
    # Lets the Mac's OWN adb key in for this USB session: connect with the project key, start an on-device
    # job that ticks "Always allow" + OK on the next prompt, then reconnect with the own key.
    # (This image forgets approved keys on reconnect; rerun after every replug or adb restart.)
    SERIAL="${1:-}"; S_ARGS=(); [ -n "$SERIAL" ] && S_ARGS=(-s "$SERIAL")
    adb kill-server >/dev/null 2>&1; HOME="$ROOT/images/glass-panes-adb-home" adb start-server >/dev/null 2>&1; sleep 2
    adb "${S_ARGS[@]}" shell input keyevent 4 >/dev/null 2>&1
    adb "${S_ARGS[@]}" push "$ROOT/apps/tools/allow-usb-debugging.sh" /data/local/tmp/allow.sh >/dev/null
    adb "${S_ARGS[@]}" shell "setsid nohup sh /data/local/tmp/allow.sh > /dev/null 2>&1 < /dev/null & sleep 1"
    adb kill-server >/dev/null 2>&1; adb start-server >/dev/null 2>&1
    for i in $(seq 1 45); do adb devices | grep -q "\sdevice$" && break; sleep 1; done
    adb devices -l
    adb "${S_ARGS[@]}" shell rm -f /data/local/tmp/allow.sh /data/local/tmp/allow.log /data/local/tmp/a1.xml /data/local/tmp/a2.xml >/dev/null 2>&1 ;;
  sleep) c -X POST "$A/sleep" ;;
  wake) c -X POST "$A/wake" ;;
  wifi) case "${1:-}" in on) c -X POST "$A/wifi?on=1";; off) c -X POST "$A/wifi?on=0";; *) c "$A/wifi";; esac ;;
  bluetooth) case "${1:-}" in on) c -X POST "$A/bluetooth?on=1";; off) c -X POST "$A/bluetooth?on=0";; *) c "$A/bluetooth";; esac ;;
  adb-restart) c -X POST "$A/adb?action=restart" ;;
  stats) c "$D/stats" ;;
  camera) c "$D/camera" ;;
  presence) c "$D/presence" ;;
  bench) c -X POST "$D/bench" ;;
  log) if [ "${1:-debug}" = agent ]; then c "$A/log"; else c "$D/log"; fi ;;
  shot)
    mkdir -p "$ROOT/build/shots"; out="$ROOT/build/shots/${1:-shot-$(date +%H%M%S)}.png"
    need_host; curl -sS -m 30 -H "X-Token: $(cat "$ROOT/signing/token.txt")" -o "$out" "$D/screenshot" && echo "$out" ;;
  config)
    if [ $# -eq 0 ]; then c "$D/config"
    elif [ "$1" = reset ]; then c -X POST "$D/config?action=reset"
    else c -X POST --data "$1" "$D/config"; fi ;;
  *) sed -n '2,19p' "$0"; exit 2 ;;
esac
