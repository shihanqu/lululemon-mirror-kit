# Hardware notes

These are community findings plus what was measured on three Qualcomm units. Most procedures upstream were verified on one unit each, so treat claims accordingly.

## Two controller generations

| | Qualcomm (this kit) | NXP (not covered) |
|---|---|---|
| Back sticker | FCC ID `2AOSD-RLSYM1R0` | "Contains: FCC ID `VPYLBEE5HY1MW`" |
| Main board | `MIR63A0-00-P1` / `PCA#500240` RevPxx | "Mirror v1.1" |
| SoC | MSM8916 / APQ8016, 4× A53, up to 1.21 GHz | i.MX8M Mini, 4× A53 |
| RAM / storage | ~1 GB / 8 GB eMMC | 2 GB / 16 GB eMMC |
| Stock OS | Android 6.0.1 | Android 10 (firmware 5.x) |
| Boot security | Locked LK. Fastboot writes `system` and `userdata` only and refuses reads; EDL is blocked (no signed programmer) | Signed chain. Opened via JTAG + SPL exploit ([Making Lululemonade](https://failedattempts.neocities.org/)), then mainline Debian ([lemonademirror](https://github.com/ikiiftekhar2/lemonademirror)) |

**Shared hardware:**
- OV5640 5 MP wide-angle (fisheye) camera
- I²S microphone
- stereo class-D amplifiers
- Wi-Fi + Bluetooth
- one bottom button
- no touchscreen

**Panel:** landscape-native, mounted in portrait (1080×1920 logical). There are three panel variants: BOE DV430FHM-NN5 43", Samsung-cell LM40SAMFHD700AG25WV 40", and Samsung LTI400HN01 40".
- **Keeping the board:** the panel doesn't matter.
- **Board-swap route** ([olm3ca/mirror](https://github.com/olm3ca/mirror)): it does matter.

## Stock firmware → kernel

The replacement image keeps the original boot image, so the kernel after flashing identifies the stock firmware it came from. The Wi-Fi module in the community image has loaded on every kernel below.

| Kernel `3.10.49-perf-…` | Built | Stock firmware |
|---|---|---|
| `gcc18d327301` | Oct 2020 | 1.16.0 |
| `g6ef738a5ced` | – | 1.19.1 |
| `g89b8e0391c4` | – | 1.20.0 |
| `ga517f00fb8b` | 27 Jan 2022 | 1.21.0 (read directly) |
| `g87fe01fd365` | 16 Jun 2022 | likely 1.22–1.24 (by date) |
| `g4869d64961b` | 31 Oct 2022 | likely 1.25–1.27 (by date) |
| `g091d872add1` | – | 1.25.0 |
| `gf46dad5260f` | – | 1.27.0 |

**Firmware-gated alternatives** that keep the stock system (community reports):
- **Build 329:** stock ADB prompt.
- **≤1.16:** userdata-only key plant.
- **Later firmware:** only the full flash used here.

## Camera (measured, replacement image)

- **Modes:** the stock kernel exposes two sensor modes, 1920×1080 and 1280×720. Every other preview size is an image-processor crop or scale of those two.
- **Field of view:** 16:9 sizes (1920×1080, 1280×720, 864×480, 768×432) show the full fisheye circle; 4:3 sizes crop it.
- **Frame rate:** about 11–14 fps at every working size. Exposure compensation and ISO settings had no effect. There are no high-frame-rate modes, and the cap is 30 fps.
- **No frames:** 800×480, 480×360 and 160×120.
- **Orientation:** the sensor sits at 0° on the landscape-native panel. With the display at rotation 270°, a front-camera display orientation of 90° is upright.

## Misc observations

- **Power:** Android reports AC power while the stock USB is attached early in boot, USB while a cable is connected, and no source otherwise. Keep the screen on from the app; don't rely on "stay awake while plugged in".
- **USB host:** with the micro-USB cable out, a USB host device `0424:7500` (LAN7500 USB Ethernet) appears, probably the wired Ethernet port.
- **Network adb:** it can't be made persistent. `service.adb.tcp.port=-1` is set from the locked boot image, and `ro.debuggable=0` means no root. That's why this kit uses a device-owner agent over HTTP instead.
- **Screen off:** `lockNow()` (device owner) makes the panel fully dark on the replacement image, while Wi-Fi and the agent stay reachable.
- **`svc wifi enable`:** refused for the shell user (no CHANGE_WIFI_STATE).
