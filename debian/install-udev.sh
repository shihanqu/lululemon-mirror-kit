#!/bin/bash
# NOTE: Debian/Linux-specific helper. Do not use on macOS.
#
# Installs a udev rule so `fastboot` (and `adb`) can access the Qualcomm board's
# fastboot device (vendor 18d1:d00d) without sudo. The script is safe to re-run.
#
# It needs sudo once (to write the rule). The installed rule grants access to the
# plugdev group, so the user running it must be a member of that group.
set -euo pipefail

RULE_FILE="/etc/udev/rules.d/50-android-fastboot.rules"
RULE_LINE='SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", ATTR{idProduct}=="d00d", MODE="0660", GROUP="plugdev"'

if [ "$(id -Gn | tr ' ' '\n' | grep -xc plugdev)" != "1" ]; then
  echo "error: user $(id -un) is not in the plugdev group." >&2
  echo "  Run: sudo usermod -aG plugdev $(id -un)" >&2
  echo "  (then log out/in, or start a fresh session) and re-run this script." >&2
  exit 1
fi

if [ -f "$RULE_FILE" ] && grep -q 'ATTR{idVendor}=="18d1"' "$RULE_FILE" 2>/dev/null; then
  echo "rule already present in $RULE_FILE"
  read -r -p "Replace it with the 18d1:d00d fastboot rule? [y/N] " ans
  if [ "$ans" != "y" ] && [ "$ans" != "Y" ]; then
    echo "kept existing rule; skipping write"
    exit 0
  fi
fi

echo "installing udev rule: $RULE_FILE"
printf '%s\n' "$RULE_LINE" | sudo tee "$RULE_FILE" >/dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --subsystem-match=usb
echo "udev rule installed and triggered"

echo "verifying: fastboot devices"
fastboot devices
