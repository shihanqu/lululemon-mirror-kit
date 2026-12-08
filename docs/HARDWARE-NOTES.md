# Hardware notes

These are community findings plus what was measured on three Qualcomm units. Most procedures upstream were verified on one unit each, so treat claims accordingly.

**NXP Gen 2:** the Linux path, backup checks and kiosk fixes are in
[NXP-MIRROR-V1.1-LINUX.md](NXP-MIRROR-V1.1-LINUX.md).

## Two controller generations

| | Qualcomm (this kit) | NXP (separate guide) |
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
- **Frame rate:** the sensor delivers about 30 fps to the image processor in both modes (`ispif` interrupts run at 30.5/s). Exposure compensation, ISO and a fixed 30 fps range change nothing. There are no high-frame-rate modes, and the cap is 30 fps.
- **Preview on a `TextureView`:** it shows only the frames the app manages to draw. A slow UI therefore shows fewer; an early debug app showed 11–14 fps for this reason.
- **Preview straight to the display (`SurfaceView` + `setPreviewDisplay`):** composed by the display hardware with no rotation needed (the panel is landscape-native, so the layer only needs a flip), but it runs at 21–23 fps. The camera HAL waits for each buffer's release from the display (about 47 ms from queue to glass) before it queues the next.
- **Preview through a GL texture into its own `GLSurfaceView`:** 30 fps. This is what the debug app does.
- **GPU cost of the camera path:** about 21% of the GPU at 400 MHz, at every preview size from 864×480 to 1280×720 (36% at 1920×1080 or 1280×960). Most of it is the camera daemon's own colour conversion (C2D, which runs on the GPU). `preview-format` and `recording-hint` don't change it.
- **No frames:** 800×480, 480×360 and 160×120.
- **Orientation:** the sensor sits at 0° on the landscape-native panel. With the display at rotation 270°, a front-camera display orientation of 90° is upright.

## Misc observations

- **Power:** Android reports AC power while the stock USB is attached early in boot, USB while a cable is connected, and no source otherwise. Keep the screen on from the app; don't rely on "stay awake while plugged in".
- **USB host:** with the micro-USB cable out, a USB host device `0424:7500` (LAN7500 USB Ethernet) appears, probably the wired Ethernet port.
- **GPU budget:** the Adreno 306 is the scarce resource at 1080×1920. Any hardware-accelerated window update costs about 6.5 ms of GPU time, even when only a small area changed. The app's window goes straight to the display hardware (no GPU composition), and `wm size 1280x720` renders at 720p with the display hardware upscaling.
- **Display layers:** the display hardware (MDP) composed three layers at once here (window, camera, waveform) with no GPU composition. GL surfaces are pre-rotated by the driver, so the 270° display rotation costs nothing. Put anything that animates on its own small surface.
- **GPU clock governor:** `msm-adreno-tz` picks 200, 310 or 400 MHz by load. At light load it sits at 200 MHz, where each job takes twice as long and a 60 fps layer misses a few refreshes a second. A floor (`/sys/class/kgsl/kgsl-3d0/devfreq/min_freq`, root only) fixes that. The stock `/system/etc/init.qcom.post_boot.sh` runs as root once per boot, so a line added at its end makes the floor permanent.
- **Hexagon DSP:** the only DSP is the modem's, which also runs audio (SMD channel `apr_audio_svc`). There is no FastRPC channel (`fastrpcsmd-apps-dsp`) and the kernel has no FastRPC driver, so custom DSP code isn't an option.
- **Screen off:** `lockNow()` (device owner) makes the panel fully dark on the replacement image, while Wi-Fi and the agent stay reachable.
- **`svc wifi enable`:** refused for the shell user (no CHANGE_WIFI_STATE).
