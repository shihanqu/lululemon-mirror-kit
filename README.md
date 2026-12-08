# lululemon-mirror-kit

Turn a retired lululemon Studio Mirror (Qualcomm board) into a Wi-Fi-managed Android device running your own apps. The stock software is replaced by a community Android 6 image, and a tiny "agent" app becomes device owner so everything afterwards happens over Wi-Fi. A debug/benchmark screen shows camera, microphone, presence and hardware status.

<p align="center">
  <img src="docs/debug-screen.png" width="360" alt="The debug Home screen: live camera preview, microphone waveform, and columns of connection, hardware and performance readings">
</p>
<p align="center"><em>The debug Home screen, as captured from a mirror over Wi-Fi (network details hidden with <code>hideNetwork</code>).</em></p>

**About 10 minutes per mirror:** fastboot → flash → first boot → apps. No soldering and no board swap.

> **Irreversible:** flashing permanently removes the lululemon software, and the locked bootloader refuses reads, so no backup is possible. Do this only on hardware you own and no longer want to use as a lululemon Mirror. Opening the case exposes mains voltage.

Independent project, not affiliated with lululemon, Mirror/Curiouser Products or Qualcomm. Names are used only to identify the hardware.

## What you get

- **Debug Home screen** (`apps/debug`), top to bottom:
  - camera preview (upright, full-width 4:3 crop of the sensor's widest mode)
  - live microphone waveform and level
  - the camera (30 fps) and the waveform (up to 60 fps) each run on their own display layer, so the weak GPU isn't redrawing the whole screen for them
  - what's connected (Wi-Fi, latency, USB, Bluetooth, inputs)
  - what's attached (camera, audio devices, display, storage, RAM)
  - performance (CPU, temperatures, GPU, frame rates)
  - one-shot benchmarks
- **Presence sensing:** camera motion at about 40 KB of memory, shown in the header.
- **Optional auto screen-off:** fully dark after N seconds without motion, woken again by motion. It pauses while USB is plugged in.
- **Demo sounds:** five synthesized sounds, played when the mic hears something loud (rate-limited).
- **Agent** (`apps/agent`), the device owner. It handles:
  - silent app install/uninstall over Wi-Fi
  - keeping the debug app as Home and granting its camera/mic permissions
  - lock screen off, screen kept on
  - Wi-Fi/Bluetooth switches and screen sleep/wake
- **Remote control:** `apps/mirrorctl.sh` for deploy, status, screenshots, config, presence, sleep/wake and more. Everything except the first agent install runs over Wi-Fi.

## Requirements

- **Board:** Qualcomm MSM8916 (the back sticker reads FCC ID `2AOSD-RLSYM1R0`; the main-board label reads `MIR63A0-00-P1`).
  - Proven on RevP20 and RevP21; community reports also cover RevP18 and RevP19.
  - The later NXP board ("Contains FCC ID `VPYLBEE5HY1MW`") uses a separate Linux path; see [docs/NXP-MIRROR-V1.1-LINUX.md](docs/NXP-MIRROR-V1.1-LINUX.md).
- **Computer:** a Mac (Linux likely works with small changes) with Homebrew `android-platform-tools`, `openjdk@21` and `scrcpy`, plus Python 3.
- **Cable:** a micro-USB **data** cable. Many cables only charge.

## One-time setup

```bash
brew install android-platform-tools openjdk@21 scrcpy
```
```bash
scripts/init-signing.sh
```
```bash
scripts/get-sdk.sh --accept-license
```
```bash
scripts/get-images.sh
```

- **`init-signing.sh`:** creates your signing key and API token in `signing/`. **Back it up**, because the agent only accepts updates signed with that key.
- **`get-sdk.sh`:** downloads Google's Android SDK pieces (about 147 MB) under the Android SDK License.
- **`get-images.sh`:** downloads and verifies the community Android images and their project ADB key. These are not redistributed here.

## Per mirror (the fast path)

1. **Fastboot:** cut mains about 10 s, hold **SW3** (the right-hand button under the "FW AD" sticker on the main board), switch mains on, and keep holding 5–10 s. The glass stays black.
   - After a long power-off the first try often boots normally; just repeat it.
   - On macOS, click **Allow** for the new USB accessory.
2. **Check, then flash:**
   ```bash
   scripts/provision.sh check mirror-2
   ```
   ```bash
   scripts/provision.sh flash <serial>
   ```
   The `flash` step asks you to type the serial before writing anything.
3. **First boot over USB:**
   ```bash
   scripts/provision.sh firstboot <serial>
   ```
   This makes the agent device owner and turns Wi-Fi on. Then join your Wi-Fi in the scrcpy window that opens.
4. **Apps over Wi-Fi:**
   ```bash
   scripts/provision.sh apps <ip> "Mirror 2"
   ```
5. **Unplug USB, cut mains, power on,** then check it came back:
   ```bash
   MIRROR_HOST=<ip> apps/mirrorctl.sh status
   ```

See [docs/RUNBOOK.md](docs/RUNBOOK.md) for each step's expected output, quirks and fixes.

## Day to day

```bash
cp mirrors.conf.example mirrors.conf
```
```bash
MIRROR=hall apps/mirrorctl.sh shot
```
```bash
MIRROR=hall apps/mirrorctl.sh config '{"sleepAfterSec":30}'
```
```bash
MIRROR=hall apps/mirrorctl.sh deploy debug
```

`shot` saves a screenshot to `build/shots/`; `config` changes settings such as auto screen-off; `deploy debug` rebuilds and installs over Wi-Fi. See [apps/README.md](apps/README.md) for every endpoint and setting.

## Layout

| Path | What |
|---|---|
| `apps/agent`, `apps/debug`, `apps/common` | the two Android 6 apps (Java, no Gradle) |
| `apps/build.sh` | aapt2 → javac → d8 → zipalign → apksigner (v1 + v2) |
| `apps/mirrorctl.sh` | Wi-Fi control; `usb-adb` / `usb-allow` for USB sessions |
| `scripts/` | setup, image download/verify, the provisioning phases |
| `tools/mirror_check.py` | read-only identity checks (USB, fastboot, stock status page) |
| `docs/` | runbook and hardware notes |

Not in the repo, all git-ignored: `signing/`, `images/`, `tools/android-sdk/`, `build/`, `units/` (your check reports), `mirrors.conf`.

## Credits

This stands on the mirror-repurposing community's work:
- [Glass Panes](https://github.com/git-nimrod/glass-panes): the replacement images and the flashing route
- [lulu-mirror-software-only](https://github.com/Onemoremichael/lulu-mirror-software-only): the Android 6 revival and camera fixes
- [lululemon-mirror-repurpose](https://github.com/TimStewartJ/lululemon-mirror-repurpose): research, plus the presence and OTA ideas
- [lululemon-mirror-network-adb](https://github.com/jstriblet/lululemon-mirror-network-adb): USB and board notes
- [olm3ca/mirror](https://github.com/olm3ca/mirror): the board-swap route
- [lemonademirror](https://github.com/ikiiftekhar2/lemonademirror) and [Making Lululemonade](https://failedattempts.neocities.org/): the NXP board
