#!/bin/sh
# Command-line control for the Linux debug screen.
# On the MIRROR: uses 127.0.0.1 and /etc/mirror-debug/token.
# From the Mac: MIRROR_HOST=<ip> MIRROR_DEBUG_TOKEN_FILE=<local copy of token>
set -eu
HOST=${MIRROR_HOST:-127.0.0.1}
PORT=${MIRROR_DEBUG_PORT:-8687}
TOKEN_FILE=${MIRROR_DEBUG_TOKEN_FILE:-/etc/mirror-debug/token}
TOKEN=
[ -r "$TOKEN_FILE" ] && TOKEN=$(cat "$TOKEN_FILE")
req() {
  method=$1; path=$2; body=${3:-}
  if [ -n "$body" ]; then
    curl -sS -m 30 -X "$method" -H "X-Token: $TOKEN" -H 'Content-Type: application/json' \
      --data-binary "$body" "http://$HOST:$PORT$path"
  else
    curl -sS -m 30 -X "$method" -H "X-Token: $TOKEN" "http://$HOST:$PORT$path"
  fi
  echo
}
cmd=${1:-status}; shift || true
case "$cmd" in
  status|stats) req GET /stats ;;
  wifi) req GET /wifi ;;
  scan) req POST /wifi/scan '{}' ;;
  connect) req POST /wifi/connect "{\"ssid\":\"${1:?ssid}\",\"password\":\"${2:-}\"}" ;;
  radio) case "${1:-}" in on|off) req POST /wifi/radio "{\"on\":$([ "$1" = on ] && echo true || echo false)}" ;; *) echo 'radio on|off' >&2; exit 2 ;; esac ;;
  bluetooth) case "${1:-}" in on|off) req POST /bluetooth "{\"on\":$([ "$1" = on ] && echo true || echo false)}" ;; *) req GET /bluetooth ;; esac ;;
  brightness) req POST /brightness "{\"value\":${1:?0-100}}" ;;
  sleep) req POST /sleep '{}' ;;
  wake) req POST /wake '{}' ;;
  health) req GET /health ;;
  *) echo 'usage: debugctl.sh status|wifi|scan|connect <ssid> [password]|radio on|off|brightness <n>|sleep|wake|health' >&2; exit 2 ;;
esac
