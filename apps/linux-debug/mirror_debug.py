#!/usr/bin/env python3
"""Plain Linux debug screen for the i.MX8M MIRROR.

Stdlib-only HTTP service: serves a portrait status page and JSON at /stats,
plus Wi-Fi, brightness and screen control for LemonadeMirror (Debian + Cage).
Every probe tolerates missing Linux interfaces so the page still renders.

No authentication is required on loopback; if a token file exists
(/etc/mirror-debug/token or $MIRROR_DEBUG_TOKEN_FILE), non-loopback callers
must send X-Token.
"""
import argparse
import glob
import json
import os
import re
import shutil
import socket
import struct
import subprocess
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent
TOKEN_FILE = Path(os.environ.get("MIRROR_DEBUG_TOKEN_FILE", "/etc/mirror-debug/token"))
BACKLIGHT = None
_override = os.environ.get("MIRROR_DEBUG_BACKLIGHT")
if _override:
    BACKLIGHT = Path(_override)
else:
    for candidate in sorted(glob.glob("/sys/class/backlight/*/brightness")):
        BACKLIGHT = Path(candidate)
        break
BACKLIGHT_MAX = Path(str(BACKLIGHT).replace("brightness", "max_brightness")) if BACKLIGHT else None
SAVED_BRIGHTNESS = None


def read(path, default=None):
    try:
        return Path(path).read_text().strip()
    except OSError:
        return default


def read_int(path, default=None):
    value = read(path)
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def run(*args, timeout=3):
    if not shutil.which(args[0]):
        return None
    try:
        out = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
        return out.stdout.strip() if out.returncode == 0 else None
    except (OSError, subprocess.SubprocessError):
        return None


def human_bytes(value):
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if abs(value) < 1024 or unit == "TiB":
            return f"{value:.1f} {unit}" if unit != "B" else f"{value:.0f} B"
        value /= 1024


def human_duration(seconds):
    seconds = int(seconds)
    days, rest = divmod(seconds, 86400)
    hours, rest = divmod(rest, 3600)
    minutes, secs = divmod(rest, 60)
    if days:
        return f"{days}d {hours}h"
    if hours:
        return f"{hours}h {minutes}m"
    return f"{minutes}m {secs}s"


def nmcli(*args, timeout=10):
    return run("nmcli", "-t", "-f", "GENERAL.DEVICE,GENERAL.STATE,GENERAL.CONNECTION,IP4.ADDRESS,IP4.GATEWAY", *args, timeout=timeout)


# --------------------------------------------------------------------- probes
class Probes:
    def __init__(self):
        self.lock = threading.Lock()
        self.inet = ("…", 4)
        self.gw = ("…", 4)
        self.dns = ("…", 4)
        self.cpu_prev = None
        self.started = time.monotonic()

    def tcp_latency(self, host, port, timeout=2.5):
        start = time.monotonic()
        try:
            with socket.create_connection((host, port), timeout):
                return int((time.monotonic() - start) * 1000)
        except OSError:
            return None

    def gateway(self):
        try:
            for line in Path("/proc/net/route").read_text().splitlines()[1:]:
                fields = line.split()
                if fields[1] != "00000000":
                    continue
                address = int(fields[2], 16)
                return socket.inet_ntoa(struct.pack("<L", address))
        except OSError:
            return None
        return None

    def loop(self):
        while True:
            gw = self.gateway() or "192.168.1.1"
            ms = self.tcp_latency("1.1.1.1", 443)
            self.inet = (f"{ms} ms" if ms is not None else "unreachable", 1 if ms is not None else 3)
            ms = self.tcp_latency(gw, 80) or self.tcp_latency(gw, 443)
            self.gw = (f"{ms} ms" if ms is not None else "unreachable", 1 if ms is not None else 3)
            start = time.monotonic()
            try:
                socket.getaddrinfo("example.com", 80)
                self.dns = (f"{int((time.monotonic() - start) * 1000)} ms", 1)
            except OSError:
                self.dns = ("failed", 3)
            time.sleep(10)

    def cpu(self):
        def sample():
            try:
                fields = Path("/proc/stat").read_text().splitlines()[0].split()[1:]
                values = [int(v) for v in fields]
                return sum(values), values[3] + values[4]
            except (OSError, IndexError, ValueError):
                return None
        now = sample()
        if not now:
            return None
        prev, self.cpu_prev = self.cpu_prev, now
        if not prev:
            return None
        total = now[0] - prev[0]
        idle = now[1] - prev[1]
        return 0.0 if total <= 0 else max(0.0, min(100.0, 100.0 * (total - idle) / total))


PROBES = Probes()


def line(key, value, level=0):
    return {"k": key, "v": value, "level": level}


def section(title):
    return {"title": title, "lines": []}


def wifi_state():
    raw = nmcli("device", "wifi")
    devices = []
    if raw:
        for row in raw.splitlines():
            parts = row.split(":")
            if len(parts) >= 2:
                devices.append(parts)
    ssid = None
    state = "unknown"
    shown = run("nmcli", "-t", "-f", "ACTIVE,SSID,SIGNAL,SECURITY", "device", "wifi", "list", "--rescan", "no")
    if shown:
        for row in shown.splitlines():
            parts = row.split(":")
            if parts and parts[0] == "yes" and len(parts) >= 4:
                ssid, signal, security = parts[1], parts[2], parts[3]
                state = "connected"
                break
    if state == "unknown":
        for row in devices:
            if len(row) >= 2 and row[1].startswith("connected"):
                state = "connected"
    return {"state": state, "ssid": ssid,
            "radio": (run("nmcli", "radio", "wifi") or "unknown").strip()}


def stats():
    now = time.time()
    sections = []

    connected = section("CONNECTED")
    wifi = wifi_state()
    ip = None
    addresses = run("ip", "-4", "-o", "addr", "show")
    if addresses:
        for row in addresses.splitlines():
            parts = row.split()
            if len(parts) >= 4 and parts[1] != "lo":
                ip = parts[3].split("/")[0]
                break
    if wifi["radio"] != "enabled":
        connected["lines"].append(line("Wi-Fi", "off", 3))
    elif wifi["state"] != "connected":
        connected["lines"].append(line("Wi-Fi", "on, not connected", 2))
    else:
        connected["lines"].append(line("Wi-Fi", wifi["ssid"] or "connected", 1))
        if ip:
            connected["lines"].append(line("  IP", ip, 4))
    connected["lines"].append(line("  gateway", PROBES.gw[0], PROBES.gw[1]))
    connected["lines"].append(line("  internet", PROBES.inet[0], PROBES.inet[1]))
    connected["lines"].append(line("  DNS", PROBES.dns[0], PROBES.dns[1]))

    udc = glob.glob("/sys/class/udc/*/state")
    usb_state = read(udc[0]) if udc else None
    connected["lines"].append(line("USB port", usb_state or "?", 1 if usb_state == "configured" else 4))
    usb_host = []
    for path in glob.glob("/sys/bus/usb/devices/*/product"):
        product = read(path)
        vendor = read(path.replace("product", "manufacturer"))
        if product and product not in usb_host:
            usb_host.append(f"{vendor} {product}".strip() if vendor else product)
    connected["lines"].append(line("USB host", ", ".join(usb_host) if usb_host else "none", 1 if usb_host else 4))

    bt = glob.glob("/sys/class/bluetooth/hci*")
    connected["lines"].append(line("Bluetooth", f"{len(bt)} adapter(s)" if bt else "no adapter", 1 if bt else 4))

    inputs = []
    try:
        for block in Path("/proc/bus/input/devices").read_text().split("\n\n"):
            match = re.search(r'^N: Name="(.+)"', block, re.M)
            if match and "snd" not in match.group(1):
                inputs.append(match.group(1))
    except OSError:
        pass
    connected["lines"].append(line("inputs", f"{len(inputs)}: " + (", ".join(inputs) if inputs else "none")))

    power = []
    for supply in glob.glob("/sys/class/power_supply/*"):
        name = os.path.basename(supply)
        online = read(os.path.join(supply, "online"))
        if online is not None:
            power.append(f"{name} {'AC' if online == '1' else 'offline'}")
    connected["lines"].append(line("power", ", ".join(power) if power else "AC", 4 if not power else 1))
    sections.append(connected)

    attached = section("ATTACHED")
    cameras = []
    for name_path in glob.glob("/sys/class/video4linux/video*/name"):
        cameras.append(read(name_path, "?"))
    attached["lines"].append(line("camera", (", ".join(sorted(set(cameras))) if cameras else "none"),
                                  1 if cameras else 3))
    attached["lines"].append(line("  nodes", f"{len(glob.glob('/dev/video*'))} /dev/video*"))
    cards = []
    for card in glob.glob("/proc/asound/card*"):
        idx = read(os.path.join(card, "id"))
        if idx:
            cards.append(idx)
    attached["lines"].append(line("audio", ", ".join(cards) if cards else "none", 1 if cards else 4))

    drm = []
    for status in glob.glob("/sys/class/drm/card*-*/status"):
        state = read(status)
        if state == "connected":
            name = os.path.basename(os.path.dirname(status))
            mode = (read(os.path.join(os.path.dirname(status), "modes"), "") or "").splitlines()
            drm.append(f"{name} {mode[0] if mode else ''}".strip())
    attached["lines"].append(line("display", ", ".join(drm) if drm else "not connected", 1 if drm else 3))
    if BACKLIGHT:
        attached["lines"].append(line("backlight", f"{read(BACKLIGHT)}/{read(BACKLIGHT_MAX)}"))

    sensors = []
    for zone in sorted(glob.glob("/sys/class/thermal/thermal_zone*")):
        label = read(os.path.join(zone, "type"), "?")
        temp = read_int(os.path.join(zone, "temp"))
        if temp is not None:
            sensors.append(f"{label} {temp / 1000:.0f}C")
    attached["lines"].append(line("sensors", ", ".join(sensors) if sensors else "none"))

    usage = shutil.disk_usage("/")
    attached["lines"].append(line("storage", f"{human_bytes(usage.free)} free of {human_bytes(usage.total)}",
                                  2 if usage.free < 500 * 1024 * 1024 else 0))
    mem = {}
    try:
        for row in Path("/proc/meminfo").read_text().splitlines():
            key, _, rest = row.partition(":")
            mem[key] = int(rest.split()[0]) * 1024
    except (OSError, ValueError, IndexError):
        pass
    if "MemTotal" in mem:
        free = mem.get("MemAvailable", mem.get("MemFree", 0))
        attached["lines"].append(line("RAM", f"{human_bytes(free)} free of {human_bytes(mem['MemTotal'])}",
                                      2 if free < 150 * 1024 * 1024 else 0))
    sections.append(attached)

    perf = section("PERFORMANCE")
    cpu = PROBES.cpu()
    load = read("/proc/loadavg", "")
    perf["lines"].append(line("CPU", (f"{cpu:.0f}%" if cpu is not None else "?") + (f"  load {load.rsplit(' ', 2)[0]}" if load else ""),
                              2 if (cpu or 0) > 85 else 0))
    freq = []
    for path in sorted(glob.glob("/sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq")):
        value = read_int(path)
        if value:
            freq.append(str(value // 1000))
    perf["lines"].append(line("  MHz", " ".join(freq) if freq else "?"))
    perf["lines"].append(line("temps", ", ".join(sensors) if sensors else "?", 0))
    gpu = []
    for path in glob.glob("/sys/class/devfreq/*/cur_freq"):
        name = read(os.path.join(os.path.dirname(path), "name"), os.path.basename(os.path.dirname(path)))
        value = read_int(path)
        if value and name and "gpu" in name.lower():
            gpu.append(f"{name} {value // 1_000_000} MHz")
    perf["lines"].append(line("GPU", ", ".join(gpu) if gpu else "?", 0 if gpu else 4))
    if "MemTotal" in mem:
        used = mem["MemTotal"] - mem.get("MemAvailable", mem.get("MemFree", 0))
        perf["lines"].append(line("memory", f"{human_bytes(used)} used of {human_bytes(mem['MemTotal'])}"))
    perf["lines"].append(line("processes", str(len(glob.glob("/proc/[0-9]*"))), 4))
    uptime_raw = read("/proc/uptime")
    uptime = human_duration(float(uptime_raw.split()[0])) if uptime_raw else "?"
    perf["lines"].append(line("uptime", uptime, 4))
    perf["lines"].append(line("app", human_duration(time.monotonic() - PROBES.started), 4))
    sections.append(perf)

    return {"ts": int(now), "host": socket.gethostname(), "sections": sections,
            "brightness": bright_state()}


def bright_state():
    if not BACKLIGHT:
        return None
    return {"value": read_int(BACKLIGHT), "max": read_int(BACKLIGHT_MAX, 100)}


def set_brightness(value):
    global SAVED_BRIGHTNESS
    if not BACKLIGHT:
        raise RuntimeError("no backlight")
    maximum = read_int(BACKLIGHT_MAX, 100) or 100
    value = max(0, min(int(value), maximum))
    current = read_int(BACKLIGHT) or 0
    if value == 0 and current > 0:
        SAVED_BRIGHTNESS = current
    BACKLIGHT.write_text(str(value))
    return bright_state()


def wifi_scan():
    raw = run("nmcli", "-t", "-f", "SSID,SIGNAL,SECURITY,IN-USE", "device", "wifi", "list", "--rescan", "yes", timeout=20)
    networks, seen = [], set()
    if raw:
        for row in raw.splitlines():
            parts = row.rsplit(":", 3)
            if len(parts) != 4 or not parts[0]:
                continue
            ssid, signal, security, in_use = parts
            if ssid in seen:
                continue
            seen.add(ssid)
            networks.append({"ssid": ssid, "signal": int(signal) if signal.isdigit() else 0,
                             "security": security or "open", "active": in_use.strip() == "*"})
    networks.sort(key=lambda item: item["signal"], reverse=True)
    return networks


def wifi_connect(ssid, password):
    if not ssid:
        raise RuntimeError("ssid required")
    args = ["nmcli", "device", "wifi", "connect", ssid]
    if password:
        args += ["password", password]
    result = run(*args, timeout=30)
    if result is None:
        raise RuntimeError("nmcli connect failed")
    return {"ok": True, "output": result}


def wifi_radio(on):
    result = run("nmcli", "radio", "wifi", "on" if on else "off", timeout=15)
    if result is None:
        raise RuntimeError("nmcli radio failed")
    return {"ok": True}


def bluetooth_state():
    show = run("bluetoothctl", "show", timeout=5)
    if show is None:
        return {"available": False, "powered": None}
    powered = None
    for row in show.splitlines():
        if row.strip().lower().startswith("powered:"):
            powered = row.split(":", 1)[1].strip().lower() == "yes"
    return {"available": True, "powered": powered}


def bluetooth_power(on):
    if run("bluetoothctl", "power", "on" if on else "off", timeout=10) is None:
        raise RuntimeError("bluetoothctl failed")
    return bluetooth_state()


# ---------------------------------------------------------------------- HTTP
def token_ok(handler):
    if handler.client_address[0] in ("127.0.0.1", "::1"):
        return True
    if not TOKEN_FILE.exists():
        return False
    token = handler.headers.get("X-Token", "")
    return token == TOKEN_FILE.read_text().strip()


class Handler(BaseHTTPRequestHandler):
    server_version = "mirror-debug/1"

    def log_message(self, fmt, *args):
        if os.environ.get("MIRROR_DEBUG_VERBOSE"):
            super().log_message(fmt, *args)

    def send_json(self, payload, status=200):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_file(self, path, content_type):
        body = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def body(self):
        length = int(self.headers.get("Content-Length", "0"))
        if not length:
            return {}
        return json.loads(self.rfile.read(length) or b"{}")

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path in ("/", "/index.html"):
            return self.send_file(ROOT / "ui.html", "text/html; charset=utf-8")
        if parsed.path == "/health":
            return self.send_json({"ok": True})
        if not token_ok(self):
            return self.send_json({"error": "unauthorized"}, 401)
        if parsed.path == "/stats":
            return self.send_json(stats())
        if parsed.path == "/wifi":
            return self.send_json({**wifi_state(), "networks": wifi_scan()})
        if parsed.path == "/bluetooth":
            return self.send_json(bluetooth_state())
        self.send_json({"error": "not found"}, 404)

    def do_POST(self):
        if not token_ok(self):
            return self.send_json({"error": "unauthorized"}, 401)
        parsed = urllib.parse.urlparse(self.path)
        try:
            if parsed.path == "/wifi/connect":
                data = self.body()
                return self.send_json(wifi_connect(data.get("ssid"), data.get("password")))
            if parsed.path == "/wifi/radio":
                return self.send_json(wifi_radio(bool(self.body().get("on"))))
            if parsed.path == "/bluetooth":
                return self.send_json(bluetooth_power(bool(self.body().get("on"))))
            if parsed.path == "/wifi/scan":
                return self.send_json({"networks": wifi_scan()})
            if parsed.path == "/brightness":
                return self.send_json(set_brightness(self.body().get("value", 0)) or {})
            if parsed.path == "/sleep":
                return self.send_json(set_brightness(0) or {})
            if parsed.path == "/wake":
                value = SAVED_BRIGHTNESS or 50
                return self.send_json(set_brightness(value) or {})
        except (RuntimeError, ValueError, OSError) as exc:
            return self.send_json({"error": str(exc)}, 400)
        self.send_json({"error": "not found"}, 404)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8687)
    args = parser.parse_args()

    thread = threading.Thread(target=PROBES.loop, daemon=True)
    thread.start()
    PROBES.cpu()  # prime the CPU delta
    server = ThreadingHTTPServer((args.bind, args.port), Handler)
    print(f"mirror-debug on http://{args.bind}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
