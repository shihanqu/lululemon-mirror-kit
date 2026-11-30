#!/bin/bash
# NOTE: Debian/Linux-specific helper. Do not use on macOS.
#
# Installs a udev rule so `fastboot` (and `adb`) can access the Qualcomm board's
# fastboot/adb devices without sudo:
#   18d1:d00d  fastboot / bootloader (after cut-mains + SW3 hold)
#   05c6:9091  composite device on the replacement image (post-flash)
#   05c6:9039  stock Android booted normally (pre-flash)
# The script is safe to re-run.
#
# Two ways to run it:
#   (a) normal user: you must be a member of plugdev (sudo usermod -aG plugdev <you>,
#       then log out/in). The script uses sudo only for the rule write + udevadm.
#   (b) root / sudo: run via sudo if you don't want the user in plugdev (e.g.
#       sudo usermod -aG plugdev root, newgrp plugdev, sudo bash debian/install-udev.sh).
#       Note this only affects the script's verification step — it does not grant
#       the regular user fastboot access; for that the regular user still needs
#       plugdev membership.
set -euo pipefail

RULE_FILE="/etc/udev/rules.d/50-android-fastboot.rules"
RULE_LINES=(
  'SUBSYSTEM=="usb", ATTR{idVendor}=="18d1", ATTR{idProduct}=="d00d", MODE="0660", GROUP="plugdev"'
  'SUBSYSTEM=="usb", ATTR{idVendor}=="05c6", ATTR{idProduct}=="9091", MODE="0660", GROUP="plugdev"'
  'SUBSYSTEM=="usb", ATTR{idVendor}=="05c6", ATTR{idProduct}=="9039", MODE="0660", GROUP="plugdev"'
)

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
printf '%s\n' "${RULE_LINES[@]}" | sudo tee "$RULE_FILE" >/dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --subsystem-match=usb
echo "udev rule installed and triggered"

echo "verifying: fastboot devices"
fastboot devices
