# Linux debug screen

Plain-Linux replacement for the Android debug screen: one portrait page served
locally, shown full-screen by Cage + Chromium on LemonadeMirror. No Android
agent, device owner, or adb.

## What it shows

- **CONNECTED** — Wi-Fi state/SSID/IP, gateway, internet and DNS latency, USB
  port/host, Bluetooth adapters, input devices, power.
- **ATTACHED** — camera nodes, ALSA cards, connected DRM output and mode,
  backlight, thermal zones, storage, RAM.
- **PERFORMANCE** — CPU load, per-core MHz, temperatures, GPU devfreq, memory,
  process count, uptime.
- **Controls** — Wi-Fi scan/connect/radio, brightness, screen off/on.

## Prerequisites (on the MIRROR)

Cage, Chromium, `wlr-randr`, and `chvt` (from `kbd`) must be installed; the
kiosk unit switches to tty2 before starting Cage and conflicts with any
`getty@tty2.service` (the installer disables it):

```sh
sudo apt-get update
sudo apt-get install -y --no-install-recommends cage chromium wlr-randr kbd
```

## Install (on the MIRROR, as root)

```sh
scp -O -r apps/linux-debug mirror@<mirror-ip>:~/
ssh mirror@<mirror-ip> 'sudo sh ~/linux-debug/install.sh --kiosk'
```

`install.sh` without `--kiosk` only starts the status service on
`http://127.0.0.1:8687/`; the existing kiosk is untouched. `--kiosk` disables
`kiosk.service` and enables `kiosk-debug.service` (Cage + Chromium, tty2,
rotation 90, brightness 50 at start).

Verify:

```sh
systemctl status mirror-debug.service kiosk-debug.service --no-pager
curl -s http://127.0.0.1:8687/health
curl -s -H "X-Token: $(sudo cat /etc/mirror-debug/token)" http://127.0.0.1:8687/stats
```

## Control from the device or over SSH

```sh
sudo sh apps/linux-debug/debugctl.sh status
sudo sh apps/linux-debug/debugctl.sh wifi
sudo sh apps/linux-debug/debugctl.sh scan
sudo sh apps/linux-debug/debugctl.sh connect "SSID" "password"
sudo sh apps/linux-debug/debugctl.sh radio off
sudo sh apps/linux-debug/debugctl.sh brightness 40
sudo sh apps/linux-debug/debugctl.sh sleep
```

The service binds loopback only and requires `X-Token` for non-loopback callers
when `/etc/mirror-debug/token` exists (install.sh creates it).

## Endpoints

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/` | the page |
| GET | `/stats` | sections JSON, refreshed every second |
| GET | `/wifi` | radio/connection plus a scan |
| POST | `/wifi/scan` | rescan |
| POST | `/wifi/connect` | `{"ssid":"…","password":"…"}` |
| POST | `/wifi/radio` | `{"on":true|false}` |
| GET | `/bluetooth` | adapter powered state |
| POST | `/bluetooth` | `{"on":true|false}` |
| POST | `/brightness` | `{"value":0..max}` |
| POST | `/sleep`, `/wake` | backlight 0 / restore |
| GET | `/health` | liveness |

## Why a web page

LemonadeMirror already runs Cage + Chromium, the i.MX8M has no usable Android
framework, and `nmcli`/sysfs already expose everything the screen needs. The
service is Python stdlib only, so deployment is a copy plus a unit restart.
Collectors tolerate missing interfaces (a Mac shows `?` for Linux-only data).
