# Mirror apps

There are two small Android 6 apps for a Qualcomm-board mirror running the community replacement image. They're built without Gradle (`apps/build.sh`) and managed over Wi-Fi (`apps/mirrorctl.sh`). Nothing here needs USB after the first agent install.

| App | Package | Port | What it does |
|---|---|---|---|
| **agent** | `dev.mirror.agent` | 8686 | Android **device owner**. It installs or uninstalls APKs silently, switches Bluetooth (`/bluetooth`) and keeps the debug app as Home. It also turns off the lock screen, grants the debug app camera and mic, keeps the screen on with Wi-Fi awake, and reports status. It starts on boot and after updating itself. |
| **debug** | `dev.mirror.debug` | 8687 | The Home screen, described below. It also serves `/screenshot`, `/stats`, `/config`, `/presence`, `/camera`, `/sound`, `/bench` and `/log`. |

**The debug screen, top to bottom:**
1. Camera preview: Camera1 on a TextureView, 1280×720 cropped to a 4:3 portrait box (720×960); `camAspect` / `camScale` change it.
2. Mic waveform: the last 3 s, with RMS and peak and a level meter. The meter turns yellow above the trigger level.
3. CONNECTED: Wi-Fi, gateway/internet/DNS latency, USB, Bluetooth, inputs, power.
4. ATTACHED: camera, mic, demo sound, audio devices, display, sensors, storage, RAM.
5. PERFORMANCE: CPU load and clocks, temperatures, GPU, UI/camera fps, mic rate, memory, uptime.
6. BENCHMARK: SHA-256 on 1 core and on all cores, memory copy, disk write/read. It runs at start and via `/bench`.

**Demo sounds:** when the mic RMS goes above `triggerDb` (default −6 dBFS; −20 fired on normal speech and −10 was still too sensitive), the app plays one of five synthesized sounds on the speakers, at random. The five are laser zap, chime arpeggio, 8-bit power-up, sonar ping and UFO warble. It plays at most one every `soundCooldownSec` (10 s), and the mic is ignored while a sound plays.

**Presence:** camera motion, kept as light as possible (about 27 KB, no extra camera stream).
- **How:** twice a second the on-screen TextureView is GPU-scaled into one reused 48×64 bitmap and averaged in 4×4 blocks into a 12×16 brightness grid. It covers the full frame, not the on-screen crop.
- **Motion:** after removing whole-room brightness shifts, ≥3% of cells change by more than 10 levels, on 2 looks in a row.
- **Present:** motion within the last 30 s.
- **Where it shows:** the header (● PRESENT / ○ nobody), a stats line, and `GET :8687/presence`.
- **Tuning keys:** `presenceEnabled`, `presenceHz`, `presenceThr`, `presenceMinPct`, `presenceConfirm`, `presenceHoldSec`.
- **Lesson learned:** scaling straight to 12×16 point-samples the frame, and dark-room noise then triggered "present" every few seconds.

**Auto screen-off (opt-in per mirror, `sleepAfterSec`; default 0 = off):**
- **Sleep:** after `sleepAfterSec` without camera motion, the debug app asks the agent to `lockNow()`. That turns the screen fully dark (backlight off) while Android, Wi-Fi and the agent keep running.
- **While dark:** `SleepWatchService`, a foreground service, opens the camera at 176×144 with an off-screen SurfaceTexture and one 38 KB buffer. It checks a 16×12 grid at 2 Hz and wakes the screen on motion, releasing its camera first.
- **Safeguards:**
  - no auto-sleep within `sleepBootGraceSec` (300 s) of app start;
  - each wake/resume counts as "just seen";
  - the watcher reopens a dead camera up to 3 times, then fails open (wakes);
  - every sleep/wake is logged, with counts in `/presence` → `autoSleep`.
  - **never sleeps while a computer is on the USB port** (`sleepPauseOnUsb`, default on). The watcher also wakes the screen if a cable is plugged in while dark. Each wake resets the USB connection, and on this image that re-prompts "Allow USB debugging?" for any key except the project key.
- **Manual control:** `apps/mirrorctl.sh sleep` / `wake`. Agent endpoints `/sleep`, `/wake`, `/wifi`; `/status` shows `screenOn` and `deviceIdle`.

## Security

- Every endpoint except `/ping` needs the token in `signing/token.txt` (`X-Token` header). The token is compiled into the APKs at build time.
- The agent installs only APKs signed with `signing/mirror-release.jks`, unless you add `allowForeign=1`.
- **Back up `signing/`** (created by `scripts/init-signing.sh`). Without that key, the agent (a device owner) can't be updated or removed without USB and a factory reset.
- Device owner can be dropped over Wi-Fi with `POST :8686/clear-owner?confirm=yes`. After that, installs prompt on screen again.

## Everyday commands

```bash
apps/mirrorctl.sh deploy debug
```
```bash
apps/mirrorctl.sh shot
```
```bash
apps/mirrorctl.sh config '{"camScale":"fit","camFraction":0.5}'
```
```bash
apps/mirrorctl.sh status
```
```bash
apps/mirrorctl.sh bluetooth on
```

Run `apps/mirrorctl.sh` with no arguments for the full list. Config keys and their defaults are in `apps/debug/src/dev/mirror/debug/Config.java`. Unknown keys are rejected, and `config reset` restores the defaults.

## Build requirements

- `tools/android-sdk/`: platform-23 and build-tools 35.0.0, under Google's Android SDK License.
- Homebrew `openjdk@21`.
- Version codes are minutes since 2026-01-01, so every build can replace the previous one.

## Measured (Qualcomm RevP20 unit)

- **Camera:** about 11–14 fps at every working preview size, including 1920×1080. The 16:9 sizes show the full fisheye view and the 4:3 sizes crop it. 800×480, 480×360 and 160×120 stall. Exposure and ISO settings don't change the frame rate. There are no HFR modes, and the cap is 30 fps.
- **UI:** about 43–46 fps once the waveform redraw is capped at 20 per second.
- **Benchmarks:** SHA-256 70 MB/s on 1 core and 196 MB/s on 4; memory copy about 1.1 GB/s; disk write 18 MB/s with fsync.
- **Silent install** of a 45 KB APK over Wi-Fi takes about 1 s. The agent's self-update restarts it in about 4 s.

