# Debian/Linux-specific kit scripts

These five scripts are **Debian/Linux-specific** (Ubuntu/Pop!_OS) variants of the
kit's macOS-targeted scripts. Use them on Debian hosts; they are not required on macOS.

| Script | Purpose | What it differs from the upstream version |
|---|---|---|
| `build.sh` | Build signed APKs (aapt2 → javac → d8 → zipalign → apksigner) | Defaults `JAVA_HOME` from the host JDK (reads `/usr/bin/java`) instead of the Homebrew path; uses GNU `stat -c%s` instead of BSD `stat -f%z`. |
| `get-sdk.sh` | Download Android SDK packages for the build | Selects the Linux build-tools zip (`build-tools_r35_linux.zip`) instead of the macOS zip; unwraps and places the packages correctly. |
| `get-images.sh` | Download + verify the replacement images and project ADB key | Uses `md5sum` (Linux) instead of BSD `md5` for the fingerprint check. |
| `init-signing.sh` | Create local signing key + token | Generates secrets via `python3 secrets` instead of `tr | head` (SIGPIPE under `set -o pipefail`). |
| `install-udev.sh` | Install a udev rule so `fastboot` can access the 18d1:d00d device | Writes `/etc/udev/rules.d/50-android-fastboot.rules` (needs sudo) covering 18d1:d00d (fastboot), 05c6:9091 (post-flash composite) and 05c6:9039 (stock booted), reloads/triggers udev, then verifies with `fastboot devices`. Requires the user to be in the `plugdev` group. Note: if the script is run via `sudo`, the check and the final `fastboot devices` run as root — granting root access does not grant the regular user access. Run `sudo bash debian/install-udev.sh` only if you understand this, or run it as the regular user after `sudo usermod -aG plugdev <you>` + logout/in. |

## Linux quickstart

The main kit docs (`README.md`, `docs/RUNBOOK.md`) reference the upstream
macOS-targeted scripts. **On a Debian host, use these `debian/` variants instead** —
the upstream `apps/build.sh` will not build on Linux (Homebrew JDK path, BSD `stat`).

```bash
# Host deps (Debian/Ubuntu/Pop!_OS)
sudo apt-get install -y --no-install-recommends openjdk-21-jdk adb fastboot scrcpy python3
sudo usermod -aG plugdev <you>   # then logout/in (or newgrp plugdev)

# From the kit root:
sudo bash debian/install-udev.sh   # one-time; grant plugdev access to the board
bash debian/init-signing.sh        # creates signing/ (local only)
bash debian/get-sdk.sh --accept-license
bash debian/get-images.sh          # downloads + verifies images (~1 GB)
bash debian/build.sh agent debug  # builds build/agent/agent.apk + build/debug/debug.apk
```

Then the usual provisioning flow applies (`scripts/provision.sh` — the
`linux-debian-scripts` branch carries the two small `provision.sh` fixes).

## Host dependencies (Debian)

Beyond the scripts in this folder, the kit also needs on the host:

- `adb` / `fastboot` (Android platform tools)
- `scrcpy` — opens the mirror's screen during `firstboot` so you can join your Wi-Fi by hand (`apt-get install scrcpy`). Without it the firstboot script exits cleanly but the mirror's Wi-Fi can't be joined from the screen; you'd have to enter the Wi-Fi by hand on the glass.
- A JDK (e.g. `openjdk-21-jdk`) and the SDK pieces from `get-sdk.sh`

Usage (from the kit root): copy these into place or run this folder directly;
`build.sh` and `init-signing.sh` use `ROOT` relative to the script location, so
placing them in the kit tree (or invoking with matching layout) is required.

Note: `get-images.sh` and `init-signing.sh` also work on macOS; they were changed
to be portable, not Debian-exclusive. The `get-sdk.sh` Linux-build-tools selection
and `build.sh` GNU/BSD stat/JAVA_HOME fallbacks are the Linux-specific parts.
