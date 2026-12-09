# NXP MIRROR (Mirror v1.1): Linux in one pass

Validated 2026-12-08 on one **Gen 2 NXP i.MX8M Mini** MIRROR with a BOE 43" panel.
This is a field report, not a universal installer. It records the exact path that
worked, the dead ends, and the checks that prevented a wrong-disk write.

Read the safety notes in the upstream
[`jmurzy/mirror1.1`](https://github.com/jmurzy/mirror1.1) journal first. The
board carries mains voltage; cut mains before touching PROG1 or USB.

## Result

- LemonadeMirror `v1.0-kernel-6.18.60` on the stock NXP board.
- Debian 13, hostname `<hostname>`, kernel `6.18.60-dirty`, Wi-Fi via the extracted
  BCM43455 firmware.
- Cage + Chromium kiosk showing `apps/linux-debug/` on tty2, rotated 90°, at
  1920×1080, backlight 50/100.
- The Android `boot_a`, `super`, partition table, boot0/boot1 and RPMB were not
  written. `boot_b` and `userdata` were replaced.
- A verified 15,678,308,352-byte image of the original user area exists on the
  Mac that performed the work. Restoration was **not** tested end to end.

Do not use the Qualcomm `apps/debug` path or the Qualcomm flash steps for this
board. It enumerates as `18d1:4ee7` in Android and exposes no readable Android
storage before the RAM boot.

## Fast path (once the reference files and a local build exist)

1. Mains off; bridge PROG1; power on; release after ~3 s; confirm `1fc9:0134`.
2. Fresh SDP: `mise run uboot-direct-ums-m2`, then
   `MIRROR_UMS_VARIANT=direct sh scripts/boot-ums-research.sh`; confirm the new
   whole disk by size/GPT, not by `diskN`.
3. Unmount; copy the user area; replace bad blocks; verify the full SHA-256.
4. Flash `boot_b` + `userdata` with `flash-mirror.py`; verify read-back.
5. While still in UMS, run `set-lemonade-boot.py disk12` and type the
   confirmation. Do not reboot before this step.
6. Power-cycle normally. If the panel stays dark and `<hostname>` never appears,
   read `/mirror-firstboot.log`; the amp-hash failure in section 6 is the known
   cause. Patch the rootfs and rewrite only `userdata`.
7. Once Debian answers, install `cage chromium wlr-randr kbd` and deploy
   `apps/linux-debug/`; verify `chvt 2`, rotation, backlight and a screenshot.
8. Cold-reboot once; confirm the kiosk returns without help.

## 0. Non-negotiable rules

1. **One device per SDP session.** SDP stays until mains is cut. A new RAM boot
   starts from a fresh PROG1 power-on; do not try to recycle the USB session.
2. **Never select a disk by `diskN` from an example.** Confirm the whole-disk
   size, GPT, partition count and the `userdata` LBA on the machine in front of
   you. The flasher and backup script check this MIRROR's identity; do not
   bypass a mismatch.
3. **No write before a verified backup.** The UMS disk is writable; a bad block
   in the copy is not permission to continue.
4. **USB presence is not boot progress.** Linux exposes no gadget. U-Boot at a
   normal prompt exposes no USB. "Nothing on USB" can mean Linux booted fine or
   that boot stopped before networking.
5. **Do not copy build directories or hashes from the journal.** `jmurzy`'s
   scripts use his machine's `build/uboot-nxp-task.*` paths and disk GUIDs.
   Build locally and adapt the checks.

## 1. Identify the hardware

Expected, and observed here:

| Item | Value |
|---|---|
| Sticker | `Contains: FCC ID VPYLBEE5HY1MW`; enclosure `Mirror v1.1` |
| SoC | NXP i.MX8M Mini, 4× A53 |
| Panel | BOE DV430FHM-NN5 43" (landscape native, portrait mount) |
| Stock OS | Android 10; USB `18d1:4ee7`, product `mirror_v1_1`, adb unauthorized |
| eMMC | 15,678,308,352 bytes (30,621,696 × 512), 12 GPT partitions |
| Android layout | `boot_a` LBA `0x8000`, `boot_b` `0x28000`, `super` `0x4c000`, `userdata` `0xe4c000` |
| Access | PROG1 pads; SDP `1fc9:0134`; U-Boot fastboot/UMS `0525:a4a5` |

The `userdata` partition is 12,255,232 sectors (~5.84 GiB). The LemonadeMirror
rootfs occupies 3,500 MiB (875 × 4 MiB) at `0xe4c000`.

## 2. Host tools

On Apple Silicon macOS:

```sh
# in a clone of jmurzy/mirror1.1, not this repository
mise trust
mise install          # Python 3.15.2, UUU, platform-tools, GCC, pixi
mise run setup        # project-local libraries for UUU
mise run usb          # read-only device listing
```

Use `mise run uuu -- <args>` (or `mise run usb`), never a bare `uuu` from
Homebrew. The NXP macOS binary has hard-coded Homebrew library paths; the mise
task points `DYLD_LIBRARY_PATH` at the locked `.pixi/envs/default/lib`.

Reference files, downloaded manually from the links in
`docs/downloads.md` of the journal:

| File | Size | SHA-256 |
|---|---|---|
| `reference-images/mmcblk2boot0.img` | 4 MiB compared | `5d02ce60d2ea095fafb87bcb0b893cc81785bff738ef147220350de0deaae83e` |
| `reference-images/spl_0-60k.img` | 384 KiB, not 60 KiB | `2b46eb4059d59bfd60df1d8f159a27de84fbe6ca91c140b26ffe6dad7368daad` |

They are reference dumps from another unit, not a backup. `mise run extract`
produces the RAM-boot components. Verify hashes before use.

Reference disk identity used by the upstream scripts (ours matched): boot_a
GUID `6c567fe8-e957-4150-a9f5-d434dc2ddfdd`, boot_b
`d92dba51-78f5-447b-8ac9-a1ed67a00269`, super
`6b6aa24c-9186-40de-bbf8-acd977c1b776`. A GUID match is not a backup and does
not prove the image is safe for another unit.

## 3. Enter SDP

1. Cut mains.
2. Bridge the **PROG1** pads.
3. Restore mains. Release PROG1 after about 3 seconds.
4. Check:

```sh
mise run usb
# expect: MX8MM  SDP: 0x1FC9 0x0134
```

The RAM boot writes only RAM. SDP does not persist; cutting mains returns the
unit to its normal boot.

## 4. RAM-boot direct UMS and back up

The fastboot-to-UMS handoff and `FB: ucmd ums` attempts did **not** produce a
disk on this unit:

- `fastboot continue` returned `OKAY`, but no disk appeared.
- `FB: ucmd ums 0 mmc 2` ended in `LIBUSB_ERROR_IO`; the fastboot session died.
- A UUU acknowledgment is not evidence that UMS is running.

The working path is the patched **direct-UMS** U-Boot, built locally with
`patches/uboot-direct-ums-usb-boot.patch`, which avoids NXP's USB-boot command
override:

```sh
mise run uboot-direct-ums-m2    # builds and installs build/uboot-direct-ums-m2/
```

`scripts/test-ums-uboot.sh` refuses an image whose SHA-256 is not the pinned
reference build. If a locally rebuilt image differs, review the change before
updating that hash; do not skip the check. From a **fresh SDP** boot:

```sh
export MIRROR_UMS_VARIANT=direct
MIRROR_UMS_VARIANT=direct sh scripts/boot-ums-research.sh
```

The copy command used here (run as root via `sudo -A` under a pseudo-tty):

```sh
diskutil unmountDisk /dev/disk12
export SUDO_ASKPASS=/path/to/askpass
PY=$(mise which python)          # 3.15.2; system Python 3.9 lacks file_digest
( sleep 4; printf 'BACK UP disk12\n' ) | \
  /usr/bin/script -q /dev/null sudo -A "$PY" scripts/backup-mirror-user.py disk12
```

If macOS offers to initialize the new disk, choose **Ignore**, never
Initialize. The exposed disk is writable.

Then independently confirm the disk:

```sh
diskutil list
# example only: /dev/disk12 (external, physical), 15.7 GB
diskutil info /dev/disk12 | grep -E 'Disk Size|Whole'
sudo gpt -r show /dev/disk12
```

Expected: 12 partitions; `userdata` starts at sector `14991360` (`0xe4c000`).
The flasher's own `check_board()` also verifies boot_a/boot_b/super offsets and
the `ANDROID!` and `0PLA` magic.

### Backup pitfalls on macOS

- `/dev/rdisk12` under a root process launched via `osascript` can fail with
  `Operation not permitted`. Run the copy from a Terminal with an interactive
  `sudo -A` and a pseudo-tty; TCC attributes raw-disk access to that app.
- The upstream `backup-mirror-user.py` uses `hashlib.file_digest`, which is
  missing from macOS system Python 3.9. The copy can complete, then abort while
  hashing. Use the mise Python 3.15.2 or patch that line; verify the finished
  file independently:

```sh
shasum -a 256 ~/Downloads/mirror-backup/mirror-user-area.img
```

- On this unit the first UMS pass produced **3 bad blocks in the first half and
  43 in the second**. Do not accept a single pass: reread bad blocks from a
  stable source read, rebuild the block map, and hash the whole image.
- The final image was 15,678,308,352 bytes and SHA-256
  `540ce226eefece74f7cb49a9928f00608490b8a6f32e8f6504db40babfa444c5`.
- This is the **user area only**. boot0, boot1 and RPMB are not in it.

Do not run the flasher if the GPT or size checks disagree, even if the UI says
the disk looks right.

## 5. Flash LemonadeMirror

The installer writes only `boot_b` and `userdata`; it leaves the bootloader,
partition table, Android `boot_a` and `super` alone. Run it only against the
confirmed whole disk, with all volumes unmounted:

```sh
cd /path/to/repos/jmurzy_mirror1.1
sudo -A /usr/bin/python3 -I \
  build/lemonademirror-v1.0-kernel-6.18.60/flash-mirror.py \
  /dev/rdisk12 \
  --settings /tmp/mirror5-flash.settings \
  --yes-i-have-a-backup
```

The settings file is `KEY=value`, including `WIFI_SSID`, `WIFI_PASSWORD`,
`PASSWORD`, `HOSTNAME`, `TIMEZONE`, `SSH_KEY`. Do not paste real credentials into
this repository. The installer patches the config slot and the Linux boot
script into the 64 MiB boot image, then verifies the 3,500 MiB rootfs and the
boot image by read-back.

Observed timings: ~9 minutes total; rootfs write dominates.

### Switch the persistent boot command

While the disk is still exposed as UMS, and only after the flash has verified:

```sh
export SUDO_ASKPASS=/path/to/askpass          # or run from an interactive Terminal
( sleep 5; printf 'SET LINUX BOOT disk12\n' ) | \
  /usr/bin/script -q /dev/null \
  sudo -A /usr/bin/python3 scripts/set-lemonade-boot.py disk12
```

This reads the tested environment at offset `0x400000`, replaces
`bootcmd=ums 0 mmc 2` with:

```
bootcmd=mmc dev 2; fatload mmc 2:4 0x40800000 /boot.scr; source 0x40800000
```

and reads the 4096-byte block back. Observed environment SHA-256:
`9b5ec774a15dc62effd7f5623c7f093bc7ac47f94cf8f64b2ee135f27c1c5368`.

The service refuses a live environment that does not match the tested one, so
do not hand-write this block unless you have reproduced the CRC and read-back.

Then cut mains, remove PROG1, power on normally. First boot is dark and reboots
once; allow several minutes.

## 6. The first-boot failure that blocks Wi-Fi

Symptom on this unit:

- UMS disappeared, so `boot.scr` ran.
- No USB gadget, no `<hostname>.local`, no SSH, panel dark.
- `boot.scr`, `/Image` (49,744,384 bytes) and `/imx8mm-mirror.dtb` all loaded
  from `mmc 2:4`; `bootargs` contained the correct
  `root=PARTUUID=57d2ab06-acdb-4f33-a26d-898475e696d6`.

The boot files were fine. The cause was in `mirror-firstboot`: it extracts
vendor firmware, then **aborts before networking** if it cannot identify both
TAS5805M DSP tables in `boot_a`. Its log lives on the boot partition:

```sh
fatload mmc 2:4 0x40800000 /mirror-firstboot.log
md.b 0x40800000 0xb8
```

Observed text:

```
FAILED: amp tables not found in boot_a: tas5805m_dsp_tweeters.bin, ...
```

The reference hashes are `6a01cc299b284006` and `510a1456d13e13d9`. This unit's
two tables hash to `1f4aa992c6654af0` and `b0f65f0cda361a89`; offsets in `boot_a`
were `0x1dec098` and `0x1decd56`, magic `00007f0003020111`, size 3264. The
tables existed; only the exact reference hashes differed. Because firstboot
creates the Wi-Fi connection after extraction, the unit booted with no network.

### Patch the rootfs offline

Extract the release rootfs, patch `/usr/local/sbin/mirror-firstboot`, and write
the patched file back with `debugfs`:

```sh
brew install e2fsprogs
xz -dkc mirror-rootfs.img.xz > /tmp/mirror-rootfs.img
D=/opt/homebrew/opt/e2fsprogs/sbin/debugfs
$D -R "dump /usr/local/sbin/mirror-firstboot /tmp/mf" /tmp/mirror-rootfs.img
# edit /tmp/mf (see below)
$D -w -R "rm /usr/local/sbin/mirror-firstboot" /tmp/mirror-rootfs.img
$D -w -R "write /tmp/mf /usr/local/sbin/mirror-firstboot" /tmp/mirror-rootfs.img
$D -w -R "set_inode_field /usr/local/sbin/mirror-firstboot mode 0100755" /tmp/mirror-rootfs.img
$D -w -R "set_inode_field /usr/local/sbin/mirror-firstboot uid 0" /tmp/mirror-rootfs.img
$D -w -R "set_inode_field /usr/local/sbin/mirror-firstboot gid 0" /tmp/mirror-rootfs.img
```

Do not use `debugfs write` over an existing inode: remove it first and restore
mode/owner. Run `e2fsck -fy` if you want a consistency check, then verify by
dumping the file back and comparing hashes.

The minimal code change is to keep the exact hash mapping, but accept unknown
tables in the fixed tweeters/woofers order:

```python
AMP_ORDER = ("tas5805m_dsp_tweeters.bin",
             "tas5805m_dsp_woofers.bin")

# inside extract_amps(), replacing the hash-only lookup:
digest = hashlib.sha256(table).hexdigest()[:16]
name = AMP_TABLES.get(digest)
if name is None:
    remaining = [n for n in AMP_ORDER if n not in found]
    if remaining:
        name = remaining[0]
        log("unknown amp table %s; using %s by position" % (digest, name))
if name and name not in found:
    found[name] = table
```

This is a position-based fallback, not a proof that the tables are
interchangeable. It assumes the same two-table layout as the reference unit. If
the offsets or count differ, stop and inspect the tables instead of forcing the
names.

### Rewrite only `userdata`

`boot_b` contains the boot script and the settings slot; keep it. Write the
patched 3,500 MiB image at the verified `userdata` offset:

```sh
diskutil unmountDisk /dev/disk12
sudo dd if=/tmp/mirror-rootfs.img of=/dev/rdisk12 \
  bs=4m seek=1830 count=875 conv=notrunc
sudo dd if=/dev/rdisk12 bs=4m skip=1830 count=875 2>/dev/null | shasum -a 256
# expected b180a47ff95ffe5624485d51d6dfa8e159deed3a2af8345ec1eb8a4164772abb
```

Seek `1830` and count `875` are 4 MiB units derived from sector `0xe4c000`;
recompute them, do not reuse blindly on another layout.

Then power-cycle normally. First boot should log `firmware ... OK` (vendor hash
mismatches are warnings, not fatal), configure Wi-Fi, and reboot.

## 7. Find it and install the debug screen

mDNS may not resolve. Scan the LAN for the Debian 13 SSH banner
(`SSH-2.0-OpenSSH_10.0p2 Debian-7+deb13u4`) rather than trusting a hostname:

```sh
SUBNET=192.168.1   # set to your LAN
for i in $(seq 1 254); do
  (timeout 1 bash -c "exec 3<>/dev/tcp/${SUBNET}.$i/22; head -1 <&3" 2>/dev/null \
    | sed "s/^/${SUBNET}.$i /") &
done; wait
```

On the device, install the packages the base image lacks:

```sh
sudo apt-get update
sudo apt-get install -y --no-install-recommends cage chromium wlr-randr kbd
```

Deploy `apps/linux-debug/` from this kit:

```sh
scp -O -r apps/linux-debug mirror@<ip>:~/
ssh -t mirror@<ip> 'sudo sh ~/linux-debug/install.sh --kiosk'
```

### Kiosk pitfalls

- **Cage needs the VT activated, and tty2 must be free.** Without `chvt 2`,
  Cage stays alive but never starts Chromium. `getty@tty2.service` can own
  tty2, show a login prompt and leave the kiosk stuck in `start-pre`; disable
  that getty and declare `Conflicts=getty@tty2.service` in the kiosk unit.
  Make the VT switch idempotent, because `chvt 2` can block when tty2 is
  already active:
  `ExecStartPre=+/bin/sh -c 'test "$(cat /sys/class/tty/tty0/active)" = tty2 || /usr/bin/chvt 2; ...'`.
  `kbd` supplies `chvt`.

#### Symptom: a login field on the panel, kiosk stuck in `start-pre`

This is the `getty@tty2` conflict, not a Chromium or WiFi failure. Confirm and
clear it:

```sh
systemctl show kiosk-debug -p ActiveState -p SubState   # activating / start-pre
systemctl is-active getty@tty2                           # active
sudo systemctl disable --now getty@tty2.service
sudo systemctl kill -s KILL --kill-whom=all kiosk-debug
sudo systemctl start kiosk-debug
systemctl is-active kiosk-debug; pgrep -c chromium      # active; >1
```

A plain `systemctl restart` can hang because Cage ignores SIGTERM. Disabling
`getty@tty2` permanently removes the tty2 console login, which is intended for
an appliance. The unit also declares `Conflicts=getty@tty2.service`, and
`install.sh --kiosk` disables the getty, so a reinstall does not reintroduce it.
- **`screen-off.service` writes brightness 0 at boot.** Order the kiosk after
  it (`After=... screen-off.service`) or the panel ends at 0/100. The working
  unit writes 50 in `ExecStartPre` after the ordering point.
- **Do not `systemctl restart kiosk-debug` blindly.** Cage can ignore SIGTERM
  and the stop times out after 90 seconds. Use
  `systemctl kill -s KILL --kill-whom=all kiosk-debug` then
  `systemctl start kiosk-debug` when iterating.
- **`systemctl enable --now` does not restart an already-running service.**
  After copying a changed unit or Python file, explicitly restart the status
  service; otherwise you will inspect the old process.
- **`curl` is absent** from the base image. `install.sh` uses Python's
  `urllib` for `/health`, not `curl`.
- **Boot-time clock jump.** The service can start before NTP, when `time.time()`
  is near 1970. Use `time.monotonic()` for the "app" duration; subtracting epoch
  timestamps reports ~20,000 days.
- **Long values need `flex: 1; min-width: 0` and wrapping.** The original
  ellipsis CSS hides camera compatibles, storage and RAM.

### Verify on the glass, not just systemd

```sh
ssh mirror@<ip> 'systemctl is-active mirror-debug kiosk-debug'
ssh mirror@<ip> 'pgrep -c chromium'          # expect >1
ssh mirror@<ip> 'cat /sys/class/tty/tty0/active'   # tty2
ssh mirror@<ip> 'XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0 \
  wlr-randr | grep -E "Enabled|Transform|Modes"'
# Transform: 90, 1920x1080
ssh mirror@<ip> 'XDG_RUNTIME_DIR=/run/user/1000 WAYLAND_DISPLAY=wayland-0 \
  grim /tmp/kiosk.png'
```

Install `grim` if needed (`apt-get install -y --no-install-recommends grim`).
Copy the screenshot back and look at it. A live screenshot does not prove the
backlight is on; also check
`/sys/class/backlight/backlight/brightness` (50 here).

Finally, cold-reboot once and confirm `kiosk-debug` returns without SSH help. On
this unit it did, with 11 Chromium processes and the debug page rendered.

## 8. Pitfall index

| Symptom | Cause | Fix |
|---|---|---|
| `mmcblk2boot0.img` hash matches but boot fails | Reference files are not your backup | Enter SDP, verify your own GPT/size, keep the backup |
| `uuu` cannot load libraries | Bare Homebrew UUU | Always `mise run uuu -- ...` |
| `FB: ucmd ums` gives `LIBUSB_ERROR_IO` | UMS started inside fastboot's callback | Use the patched direct-UMS build from a fresh SDP |
| `fastboot continue` OKAY, no disk | Handoff not proven; UMS not running | Confirm `diskutil list`; do not accept the acknowledgment |
| Backup script aborts after a full copy | macOS Python 3.9 lacks `hashlib.file_digest` | Use mise Python 3.15 or hash independently |
| `Operation not permitted` on `/dev/rdisk` | Root process lacks TCC raw-disk access | `sudo -A` from Terminal with a pseudo-tty |
| First boot dark, no Wi-Fi, no USB | Amp-table hash mismatch aborts firstboot | Patch the position fallback; rewrite `userdata` |
| Cage active, no Chromium | Kiosk VT not active | `chvt 2` before Cage; install `kbd` |
| Brightness 0 after reboot | `screen-off.service` ran after kiosk | `After=screen-off.service`; set brightness after it |
| `systemctl restart` hangs 90 s | Cage ignores SIGTERM | Kill the cgroup, then start |
| Health check says `curl: not found` | Minimal Debian image | Use Python `urllib` |
| App uptime ~20,795 days | Epoch clock jumped after start | Use `time.monotonic()` |
| No `<hostname>.local` | mDNS not resolving | Scan port 22 and match the Debian 13 banner |
| `MHz`/`GPU` show `?` | Kernel has no `cpufreq`/`devfreq` sysfs | Expected on this image; not a collector crash |
| Debug values truncated | Nowrap/ellipsis CSS | `flex: 1; min-width: 0; white-space: normal` |

## 9. Recovery notes

- `boot_b` was backed up automatically by the flasher before the write. Keep
  that file.
- The original user-area image includes the original environment at `0x400000`,
  the GPT, `boot_a`, `boot_b`, `super` and `userdata`. A raw whole-disk restore
  would put all of it back, but has **not** been tested.
- A userdata-only restore must also restore the original 4096-byte environment
  block from the image at offset `0x400000`; otherwise the persisted Linux
  `bootcmd` remains.
- boot0, boot1 and RPMB are not in the image. Do not claim a full eMMC backup.
- If you get the board back in SDP, the RAM boot remains available even when
  Linux will not boot.

## 10. Still open

- Camera capture and audio playback were not exercised; only the device nodes
  and `tas5806audio` were observed by the debug screen.
- `cpufreq`/`devfreq` are absent from this kernel build, so CPU MHz and GPU
  frequency show `?`.
- Restoration of the verified backup is unverified.
- All findings are from one unit. Treat the amp-table position fallback, the
  display timing and the Wi-Fi firmware extraction as unit-dependent until a
  second Gen 2 confirms them.
