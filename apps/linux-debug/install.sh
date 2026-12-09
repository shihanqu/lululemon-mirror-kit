#!/bin/sh
# Install the plain Linux debug screen on LemonadeMirror. Run as root on the MIRROR.
#   sh install.sh            status service only
#   sh install.sh --kiosk    also replace the existing kiosk with the debug page
set -eu
[ "$(id -u)" = 0 ] || { echo 'Run as root on the MIRROR.' >&2; exit 1; }
here=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
kiosk=no
[ "${1:-}" = --kiosk ] && kiosk=yes

install -d -m 0755 /opt/mirror-debug /etc/mirror-debug
install -m 0755 "$here/mirror_debug.py" /opt/mirror-debug/mirror_debug.py
install -m 0644 "$here/ui.html" /opt/mirror-debug/ui.html
if [ ! -s /etc/mirror-debug/token ]; then
  head -c 24 /dev/urandom | base64 | tr -d '/+=\n' > /etc/mirror-debug/token
  chmod 600 /etc/mirror-debug/token
fi
install -m 0644 "$here/mirror-debug.service" /etc/systemd/system/mirror-debug.service
systemctl daemon-reload
systemctl enable mirror-debug.service
systemctl restart mirror-debug.service
sleep 1
python3 -c 'import urllib.request; urllib.request.urlopen("http://127.0.0.1:8687/health", timeout=5).read()' && echo 'mirror-debug.service: healthy'

if [ "$kiosk" = yes ]; then
  missing=
  for b in cage chromium wlr-randr chvt; do
    command -v "$b" >/dev/null 2>&1 || missing="$missing $b"
  done
  if [ -n "$missing" ]; then
    echo "Missing kiosk binaries:$missing" >&2
    echo 'Install with: apt-get install -y --no-install-recommends cage chromium wlr-randr kbd' >&2
    exit 1
  fi
  install -m 0644 "$here/kiosk-debug.service" /etc/systemd/system/kiosk-debug.service
  systemctl daemon-reload
  systemctl disable --now kiosk.service 2>/dev/null || true
  systemctl disable --now getty@tty2.service 2>/dev/null || true
  systemctl enable --now kiosk-debug.service
  echo 'kiosk-debug.service: enabled (kiosk.service disabled)'
else
  echo 'Status: http://127.0.0.1:8687/  (use --kiosk to replace the current kiosk)'
fi
