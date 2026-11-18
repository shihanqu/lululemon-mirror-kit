# Runbook: Qualcomm-board mirror → Wi-Fi-managed debug device

Refined over three units: about 10 minutes from fastboot to the debug screen. Each phase below says what to expect and what to do when it isn't what you see.

## 0. Identify the board (no tools)

| Back sticker by the power input | Board | This runbook |
|---|---|---|
| FCC ID `2AOSD-RLSYM1R0` | Qualcomm MSM8916 (`MIR63A0-00-P1`) | ✅ |
| "Contains FCC ID `VPYLBEE5HY1MW`" | NXP i.MX8M Mini ("Mirror v1.1") | ❌ see HARDWARE-NOTES |

- **Over USB in normal boot,** a Qualcomm board enumerates as `05c6:9039`.
- **Board revision:** the white label next to the micro-USB port reads `MIR63A0-00-P1 / PCA#500240 RevPxx`.
  - RevP18–P21 are proven.
  - Older revisions (P9, P17) are uncharted for this route.
  - The "FW AD V1.x" sticker is not the board ID.

**Optional, before fastboot:** read the exact stock version. Fastboot can't read it, and flashing erases it. Join the mirror's open `mirror-<serial>` hotspot from the computer, then:

```bash
python3 tools/mirror_check.py status mirror-2 http://192.168.43.1:8080/
```

## 1. Fastboot + check (read-only)

```bash
scripts/provision.sh check mirror-2
```

1. Cut mains about 10 s, hold **SW3**, switch mains on, and keep holding 5–10 s. The glass stays black.
   - **SW3** is the right-hand of two small buttons under the "FW AD" sticker; SW1 is VOL+.
   - Never hold both: that's Qualcomm EDL, a dead end.
2. **First try booted normally** (`05c6:9039`)? That's common after a long power-off. Just repeat.
3. **macOS:** a new-accessory prompt appears; click **Allow**. Until then `usb` shows `18d1:d00d` but `fastboot devices` is empty. `mirror_check` says so.
4. **Expected:** `MATCHES REPORTED SUCCESSES`.
   - MSM8916, `secure: yes`
   - system `0x4cccd000`, userdata `0x14cccd000`, max-download `0x10000000`
   - `unlock_ability 0`

   Any mismatch: stop.

## 2. Flash (irreversible)

```bash
scripts/provision.sh flash <serial>
```

- **Expected:** system 4/4 chunks in about 75 s, userdata about 12 s, then a reboot. The locked bootloader accepts writes to `system` and `userdata` only.
- **After a bad flash:** fastboot still works (bootloader and boot image are untouched), so reflash.

## 3. First boot, over USB

```bash
scripts/provision.sh firstboot <serial>
```

1. **adb:** `unauthorized` at about +40 s, `device` at about +160 s. On macOS, click Allow again: the running image enumerates as `05c6:9091`.
2. **Kernel string:** printed by the script. The original boot image is kept, so the kernel identifies the old stock firmware (table in HARDWARE-NOTES).
3. **Agent:**
   - installed, `dpm set-device-owner` (works because a fresh image has no accounts)
   - `/setup` turns off the lock screen and status bar, stays on, and sets Wi-Fi sleep to never
4. **Wi-Fi radio on** through the agent's `/wifi` (over `adb forward`).
   - `svc wifi enable` is refused for the shell user, and tapping the Settings switch was unreliable.
   - **Expected:** `wlan.driver.status=ok`, networks visible. The driver has loaded on every kernel tried so far.
5. **Join Wi-Fi** in the scrcpy window (the mirror has no touch). The password is yours to type. Then close scrcpy; the script prints the IP.

## 4. Apps, over Wi-Fi

```bash
scripts/provision.sh apps <ip> "Mirror 2"
```

- Deploys the debug screen through the agent (silent install), makes it Home, sets name and timezone, and turns Bluetooth on.
- **Expected:** camera `live` (`1280x720 crop, own layer`), mic `live`, presence running.

## 5. Final check (no USB)

Unplug USB, cut mains about 10 s, power on, then:

```bash
MIRROR_HOST=<ip> apps/mirrorctl.sh status
```

```bash
MIRROR_HOST=<ip> apps/mirrorctl.sh deploy debug
```

- **Expected:** back on Wi-Fi in about 1–2.5 min; `deviceOwner: true`, Home = debug, camera/mic granted.
- **The deploy** should return `INSTALL_SUCCEEDED`. After this, USB is never needed.

## Quirks and fixes

| Symptom | Cause | Fix |
|---|---|---|
| "Allow USB debugging?" on the glass (no touch to answer it) | The image auto-approves only the community project key; any other key is asked again on every reconnect ("Always allow" doesn't persist) | `apps/mirrorctl.sh usb-adb` (use the project key; `usb-adb off` to switch back). Or `apps/mirrorctl.sh usb-allow` to let your own key in for this session. |
| USB/adb drops about 30 s after Wi-Fi first comes up, and stays down | Seen once on a RevP20 | Mains power cycle; stable afterwards |
| Camera "Fail to connect to camera service" / error 100 right after a restart or wake | Camera service restarting | Auto-retries; live again within about 10 s |
| Sideways camera after a cold boot | App started while the display was still landscape | Fixed: the activity is recreated on rotation |
| Prompt returns after every auto-sleep wake while USB is plugged in | A wake resets USB, so adb re-authenticates | Auto-sleep pauses while USB is connected (`sleepPauseOnUsb`) |
| Camera shows well under 28 fps | The app's own drawing is starving the preview; the sensor itself runs at 30 fps | Fixed in the debug app. In your own app, keep per-frame drawing cheap (batch draw calls) |
| Some preview sizes show nothing | 800×480, 480×360 and 160×120 deliver no frames | Use 1280×720 (widest field of view) or 1920×1080; 4:3 sizes crop |
| Network adb shows `offline` or `failed to connect` | The mirror's adb service serves one connection at a time, and a dead one (computer slept, adb killed) blocks new ones | `apps/mirrorctl.sh adb-restart` (the agent switches debugging off and on), then `adb connect` again |
| On-device helper job never runs | It's killed when the adb shell exits before `setsid` detaches | Launch with `setsid nohup … & sleep 1` (already done in `usb-allow`) |
| Clock shows UTC | Stock image | The debug app's `timezone` setting; `provision.sh apps` uses your computer's |

## Notes

- **Long dark periods:** Android reports no power source once USB is out. Auto screen-off for 11+ minutes was verified to stay reachable, but much longer sleeps could still meet Android's power saving. `apps/mirrorctl.sh wake` is the backstop.
- **Version codes** are minutes since 2026-01-01, so any newer build replaces an older one. Two builds in the same minute share a code.
