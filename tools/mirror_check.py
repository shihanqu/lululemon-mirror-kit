#!/usr/bin/env python3
"""Read-only pre-flight checks for Qualcomm-board lululemon Studio Mirrors.

Purpose: before flashing anything, record each unit's identity and compare it with
the community reports of units the replacement Android image has worked on
(see lululemon-mirror-research.md, section 8).

READ-ONLY BY CONSTRUCTION. The only device commands this script can send are:
  fastboot devices | getvar <name> | oem device-info | flashing get_unlock_ability
  adb devices -l   | get-state     | shell getprop <prop>
Anything else is refused before a process is started. Nothing is flashed, erased,
rebooted, unlocked or booted. To leave fastboot afterwards, cut mains power.

Reports are written to units/<unit>.json in the project folder. They contain the
bootloader serial number, so redact it before posting a report publicly.

Usage (python3, standard library only; needs adb/fastboot from platform-tools):
  python3 tools/mirror_check.py usb                      # what is plugged in, and in which mode
  python3 tools/mirror_check.py note mirror-1 --fcc 2AOSD-RLSYM1R0 --board-rev RevP20 \\
          --fw 1.25.0 --panel LM40SAMFHD700AG25WV        # facts read off stickers / the phone app
  python3 tools/mirror_check.py fastboot mirror-1          # unit in fastboot (VOL- held at cold power-on)
  python3 tools/mirror_check.py adb mirror-1               # unit booted normally, USB connected
  python3 tools/mirror_check.py status mirror-1 http://192.168.43.1:8080/   # stock status page
  python3 tools/mirror_check.py summary                  # all units side by side
"""

from __future__ import annotations

import argparse
import datetime as _dt
import ipaddress
import json
import platform
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_REPORTS = PROJECT_DIR / "units"

# --- Reference data (community reports as of 2026-11-16) ----------------------------

QUALCOMM_FCC = "2AOSD-RLSYM1R0"
NXP_FCC = "VPYLBEE5HY1MW"

# Values every successful replacement-image report has shown.
EXPECTED_FASTBOOT = {
    "product": "MSM8916",
    "max-download-size": 0x10000000,
    "partition-size:system": 0x4CCCD000,
    "partition-size:userdata": 0x14CCCD000,
}

FASTBOOT_VARS = [
    "product",
    "secure",
    "unlocked",
    "version",
    "version-bootloader",
    "kernel",
    "variant",
    "max-download-size",
    "partition-size:system",
    "partition-type:system",
    "partition-size:userdata",
    "partition-type:userdata",
    "partition-size:cache",
    "serialno",
]

ADB_PROPS = [
    "ro.build.fingerprint",
    "ro.build.display.id",
    "ro.build.version.release",
    "ro.product.device",
    "ro.board.platform",
    "ro.secure",
    "ro.adb.secure",
]

BOARD_REPORTS = {
    18: ("ok", "RevP18: replacement Android reported working with local adaptations (OMM #10); "
               "key-only userdata was ignored (OMM #16)"),
    19: ("ok", "RevP19: ready-made images worked on stock 1.27.0 (glass-panes #3)"),
    20: ("ok", "RevP20: worked on stock 1.16.0 (glass-panes #6) and 1.20.0 (owner-built image)"),
    21: ("ok", "RevP21: the reference board; worked on stock 1.25.0 and 1.27.0"),
    17: ("warn", "RevP17: only the userdata-only network-ADB route is reported (jstriblet, stock 1.16.0)"),
    9: ("warn", "RevP9: no working route reported yet; that unit showed `secure: no` (OMM #17)"),
}

USB_MODES = {
    ("05c6", "9039"): "Qualcomm board, stock Android booted normally (ADB+MTP)",
    ("18d1", "d00d"): "fastboot / bootloader -> run the `fastboot` check now",
    ("05c6", "9091"): "Qualcomm composite device (seen on the replacement Android image)",
    ("05c6", "9008"): "Qualcomm EDL emergency download mode -> do NOT use; cut mains power",
    ("1fc9", "0134"): "NXP i.MX8M Mini ROM serial-download mode -> this is the NXP board",
}
MIRROR_VENDORS = {"05c6", "18d1", "1fc9"}

# --- Command guard -------------------------------------------------------------------

_FASTBOOT_FIXED = {("devices",), ("oem", "device-info"), ("flashing", "get_unlock_ability")}
_ADB_FIXED = {("devices", "-l"), ("get-state",)}


def _allowed(tool: str, args: tuple[str, ...]) -> bool:
    if tool == "fastboot":
        return args in _FASTBOOT_FIXED or (len(args) == 2 and args[0] == "getvar")
    if tool == "adb":
        return args in _ADB_FIXED or (len(args) == 3 and args[:2] == ("shell", "getprop"))
    return False


def run_query(tool: str, args: list[str], serial: str | None = None, timeout: int = 15) -> tuple[int, str]:
    """Run a whitelisted query command. Returns (exit code, combined output)."""
    targs = tuple(args)
    if not _allowed(tool, targs):
        raise SystemExit(f"refusing to run non-query command: {tool} {' '.join(args)}")
    exe = shutil.which(tool)
    if not exe:
        raise SystemExit(f"{tool} not found. On macOS: brew install android-platform-tools")
    cmd = [exe] + (["-s", serial] if serial else []) + list(args)
    try:
        p = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return 124, f"(timed out after {timeout}s)"
    return p.returncode, (p.stdout or "") + (p.stderr or "")


# --- Report storage ------------------------------------------------------------------

def _now() -> str:
    return _dt.datetime.now().astimezone().isoformat(timespec="seconds")


def _unit_path(reports: Path, unit: str) -> Path:
    if not re.fullmatch(r"[A-Za-z0-9._-]+", unit):
        raise SystemExit("unit name: letters, digits, dot, dash, underscore only (e.g. mirror-1)")
    return reports / f"{unit}.json"


def load_report(reports: Path, unit: str) -> dict:
    path = _unit_path(reports, unit)
    if path.exists():
        return json.loads(path.read_text())
    return {"unit": unit, "created": _now()}


def save_report(reports: Path, report: dict) -> Path:
    reports.mkdir(parents=True, exist_ok=True)
    report["updated"] = _now()
    path = _unit_path(reports, report["unit"])
    path.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    return path


# --- Parsing helpers -----------------------------------------------------------------

def parse_getvar(name: str, output: str) -> str | None:
    """Value of `fastboot getvar name`; '' if reported empty, None if not reported."""
    for line in output.splitlines():
        line = line.strip()
        if line.startswith("(bootloader)"):
            line = line[len("(bootloader)"):].strip()
        if line.startswith(name + ":"):
            return line[len(name) + 1:].strip()
    return None


def parse_bootloader_kv(output: str) -> dict[str, str]:
    out = {}
    for line in output.splitlines():
        line = line.strip()
        if line.startswith("(bootloader)"):
            line = line[len("(bootloader)"):].strip()
        if ":" in line and not line.lower().startswith(("okay", "finished", "failed")):
            k, v = line.split(":", 1)
            out[k.strip()] = v.strip()
    return out


def to_int(value: str | None) -> int | None:
    if value is None or value == "":
        return None
    try:
        return int(value.split()[0], 0)
    except ValueError:
        return None


def version_tuple(v: str | None) -> tuple[int, ...] | None:
    nums = re.findall(r"\d+", v or "")
    return tuple(int(n) for n in nums[:3]) if nums else None


def board_number(rev: str | None) -> int | None:
    m = re.search(r"(\d+)", rev or "")
    return int(m.group(1)) if m else None


# --- Verdict -------------------------------------------------------------------------

def verdict(r: dict) -> tuple[str, list[tuple[str, str]]]:
    """Return (overall, [(level, message)]). Levels: ok, info, todo, warn, stop."""
    items: list[tuple[str, str]] = []
    m = r.get("manual", {})
    fb = r.get("fastboot", {}).get("vars", {})

    fcc = (m.get("fcc") or "").upper()
    if not fcc:
        items.append(("todo", "Record the FCC ID from the back sticker (`note --fcc`)"))
    elif NXP_FCC in fcc:
        items.append(("stop", "NXP board (FCC VPYLBEE5HY1MW): the Qualcomm images do not apply"))
    elif QUALCOMM_FCC in fcc:
        items.append(("ok", "FCC ID matches the Qualcomm generation"))
    else:
        items.append(("warn", f"Unrecognised FCC ID {fcc}"))

    n = board_number(m.get("board_rev"))
    if n is None:
        items.append(("todo", "Record the main-board revision, e.g. RevP20 (`note --board-rev`)"))
    elif n in BOARD_REPORTS:
        items.append(BOARD_REPORTS[n])
    else:
        items.append(("warn", f"RevP{n}: no community report yet; post a board report before flashing"))

    fw = m.get("fw") or r.get("status", {}).get("os_version")
    fv = version_tuple(fw)
    if fv is None:
        items.append(("todo", "Record the stock software version (phone app or `status`)"))
    elif fv[0] >= 5:
        items.append(("stop", f"Stock software {fw}: 5.x is reported on NXP units, not Qualcomm"))
    elif fv <= (1, 5, 1):
        items.append(("info", f"Stock {fw}: the stock ADB prompt appeared on 1.5.1, so a no-flash "
                              "app install (TimStewartJ) may be possible; keep it offline"))
    elif fv < (1, 17):
        items.append(("info", f"Stock {fw}: the userdata-only key plant is reported up to 1.16 (keeps the "
                              "stock system, wipes app data); the full flash also works"))
    else:
        items.append(("info", f"Stock {fw}: only the full system+userdata flash is reported to work; "
                              "it permanently removes the lululemon software"))

    if not fb:
        items.append(("todo", "Run the `fastboot` check (VOL- held at cold power-on)"))
    else:
        product = fb.get("product")
        if product != EXPECTED_FASTBOOT["product"]:
            items.append(("stop", f"fastboot product is {product!r}, expected MSM8916"))
        else:
            items.append(("ok", "fastboot product MSM8916"))
        for key in ("partition-size:system", "partition-size:userdata", "max-download-size"):
            got = to_int(fb.get(key))
            want = EXPECTED_FASTBOOT[key]
            if got == want:
                items.append(("ok", f"{key} = {hex(got)} matches"))
            elif got is None:
                items.append(("warn", f"{key} not reported; cannot compare with {hex(want)}"))
            else:
                items.append(("stop", f"{key} = {hex(got)}, reports show {hex(want)}; do not use "
                                      "ready-made images, open an issue first"))
        if (fb.get("secure") or "").lower() == "no":
            items.append(("info", "secure: no is unusual (only seen on a RevP9); worth reporting"))
        dev = r.get("fastboot", {}).get("device_info", {})
        if dev.get("Device unlocked", "").lower() == "true":
            items.append(("info", "Bootloader reports unlocked: unusual, worth reporting"))

    levels = {lvl for lvl, _ in items}
    if "stop" in levels:
        overall = "STOP"
    elif "todo" in levels:
        overall = "INCOMPLETE"
    elif "warn" in levels:
        overall = "UNCHARTED"
    else:
        overall = "MATCHES REPORTED SUCCESSES"
    return overall, items


def print_verdict(r: dict) -> None:
    overall, items = verdict(r)
    marks = {"ok": "  ok ", "info": "  -- ", "todo": "  ?? ", "warn": "  !! ", "stop": " STOP"}
    print(f"\n[{r['unit']}] {overall}")
    for lvl, msg in items:
        print(f"{marks[lvl]} {msg}")


# --- USB listing ---------------------------------------------------------------------

def _hex4(v: str | None) -> str:
    m = re.search(r"0x([0-9a-fA-F]{1,4})", v or "")
    return m.group(1).lower().zfill(4) if m else ""


def list_usb() -> list[dict]:
    devices: list[dict] = []
    if platform.system() == "Darwin":
        for dtype in ("SPUSBHostDataType", "SPUSBDataType"):
            try:
                out = subprocess.run(["system_profiler", dtype, "-json"], capture_output=True,
                                     text=True, timeout=30).stdout
                data = json.loads(out or "{}")
            except (subprocess.SubprocessError, json.JSONDecodeError):
                continue

            def walk(node):
                if isinstance(node, dict):
                    vid = node.get("USBDeviceKeyVendorID") or node.get("vendor_id")
                    pid = node.get("USBDeviceKeyProductID") or node.get("product_id")
                    if vid and pid:
                        devices.append({"vid": _hex4(vid), "pid": _hex4(pid),
                                        "name": node.get("_name", "")})
                    for v in node.values():
                        walk(v)
                elif isinstance(node, list):
                    for v in node:
                        walk(v)

            walk(data)
            if devices:
                break
    elif shutil.which("lsusb"):
        out = subprocess.run(["lsusb"], capture_output=True, text=True).stdout
        for line in out.splitlines():
            m = re.search(r"ID ([0-9a-f]{4}):([0-9a-f]{4})\s*(.*)", line)
            if m:
                devices.append({"vid": m.group(1), "pid": m.group(2), "name": m.group(3)})
    return devices


# --- Commands ------------------------------------------------------------------------

def cmd_usb(a) -> None:
    found = False
    for d in list_usb():
        mode = USB_MODES.get((d["vid"], d["pid"]))
        if mode or d["vid"] in MIRROR_VENDORS:
            found = True
            print(f"{d['vid']}:{d['pid']}  {d['name'] or '(no name)'}\n    -> {mode or 'unrecognised Qualcomm/Google/NXP device'}")
    if not found:
        print("No Mirror-like USB device found. Use a micro-USB DATA cable (many only charge),\n"
              "and avoid unpowered hubs. Fastboot: hold VOL- (SW3) while switching mains on,\n"
              "keep holding ~5 s; the glass stays black.")


def cmd_note(a) -> None:
    r = load_report(a.reports_dir, a.unit)
    manual = r.setdefault("manual", {})
    for field in ("fcc", "board_rev", "fw", "panel", "notes"):
        val = getattr(a, field)
        if val is not None:
            manual[field] = val
    manual["updated"] = _now()
    path = save_report(a.reports_dir, r)
    print(f"saved {path}")
    print_verdict(r)


def _pick_serial(tool: str, listing: str, wanted: str | None, state_filter=None) -> str:
    rows = []
    for line in listing.splitlines():
        parts = line.split()
        if len(parts) >= 2 and not line.startswith(("List of", "*")):
            if state_filter is None or parts[1] in state_filter:
                rows.append((parts[0], parts[1]))
    if wanted:
        if any(s == wanted for s, _ in rows):
            return wanted
        raise SystemExit(f"{tool}: device {wanted} not listed")
    if not rows:
        raise SystemExit(f"{tool}: no device listed. Run `usb` to see what is connected.")
    if len(rows) > 1:
        raise SystemExit(f"{tool}: several devices listed; pick one with -s: "
                         + ", ".join(s for s, _ in rows))
    return rows[0][0]


def cmd_fastboot(a) -> None:
    code, listing = run_query("fastboot", ["devices"])
    if not listing.strip() and any((d["vid"], d["pid"]) == ("18d1", "d00d") for d in list_usb()):
        raise SystemExit("USB shows a fastboot device (18d1:d00d) but fastboot can't open it yet.\n"
                         "On macOS, look for an 'Allow accessory to connect?' prompt and click Allow,\n"
                         "then run this again.")
    serial = _pick_serial("fastboot", listing, a.serial)
    vars_, raw = {}, {}
    for name in FASTBOOT_VARS:
        code, out = run_query("fastboot", ["getvar", name], serial)
        raw[name] = out.strip()
        vars_[name] = parse_getvar(name, out)
    _, devinfo_out = run_query("fastboot", ["oem", "device-info"], serial)
    _, unlock_out = run_query("fastboot", ["flashing", "get_unlock_ability"], serial)
    r = load_report(a.reports_dir, a.unit)
    r["fastboot"] = {
        "checked": _now(),
        "serial": serial,
        "vars": vars_,
        "device_info": parse_bootloader_kv(devinfo_out),
        "unlock_ability": parse_getvar("get_unlock_ability", unlock_out),
        "raw": raw,
    }
    path = save_report(a.reports_dir, r)
    for name in FASTBOOT_VARS:
        if name == "serialno":
            continue
        v = vars_[name]
        print(f"  {name:26} {('(empty)' if v == '' else v) if v is not None else '(not reported)'}")
    print(f"saved {path}")
    print_verdict(r)
    print("\nNothing was written. To leave fastboot, cut mains power.")


def cmd_adb(a) -> None:
    code, listing = run_query("adb", ["devices", "-l"])
    serial = _pick_serial("adb", listing, a.serial)
    state = next((p[1] for p in (l.split() for l in listing.splitlines())
                  if len(p) > 1 and p[0] == serial), "?")
    entry = {"checked": _now(), "serial": serial, "state": state, "props": {}}
    if state == "device":
        for prop in ADB_PROPS:
            _, out = run_query("adb", ["shell", "getprop", prop], serial)
            entry["props"][prop] = out.strip()
    r = load_report(a.reports_dir, a.unit)
    r["adb"] = entry
    path = save_report(a.reports_dir, r)
    print(f"  adb state: {state}")
    if state == "unauthorized":
        print("  Expected on stock 1.14+: the approval prompt never shows on the glass.")
    for k, v in entry["props"].items():
        print(f"  {k:26} {v}")
    print(f"saved {path}")
    print_verdict(r)


def cmd_status(a) -> None:
    url = a.url if "://" in a.url else f"http://{a.url}"
    host = urllib.parse.urlparse(url).hostname or ""
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        raise SystemExit("give the Mirror's IP address, e.g. http://192.168.43.1:8080/")
    if not (ip.is_private or ip.is_link_local):
        raise SystemExit(f"{host} is not a local address; refusing (this check is LAN-only)")
    try:
        with urllib.request.urlopen(url, timeout=8) as resp:
            body = resp.read(65536).decode("utf-8", "replace")
    except (urllib.error.URLError, OSError) as e:
        raise SystemExit(f"could not read {url}: {e}")
    entry = {"checked": _now(), "url": url}
    try:
        data = json.loads(body)
        entry["data"] = data
        if isinstance(data, dict):
            for key in ("os_version", "proto_version", "is_in_oobe"):
                if key in data:
                    entry[key] = data[key]
    except json.JSONDecodeError:
        entry["text"] = body[:4000]
        m = re.search(r"os_version\W+([\d.]+)", body)
        if m:
            entry["os_version"] = m.group(1)
    r = load_report(a.reports_dir, a.unit)
    r["status"] = entry
    path = save_report(a.reports_dir, r)
    print(f"  os_version: {entry.get('os_version', '(not found)')}  proto_version: {entry.get('proto_version', '?')}")
    print(f"saved {path}")
    print_verdict(r)


def cmd_summary(a) -> None:
    paths = sorted(a.reports_dir.glob("*.json"))
    if not paths:
        print(f"no reports in {a.reports_dir}")
        return
    rows = [("unit", "FCC", "board", "stock fw", "panel", "product", "system", "userdata", "verdict")]
    for p in paths:
        r = json.loads(p.read_text())
        m = r.get("manual", {})
        fb = r.get("fastboot", {}).get("vars", {})

        def size(key):
            got = to_int(fb.get(key))
            return "-" if got is None else ("match" if got == EXPECTED_FASTBOOT[key] else hex(got))

        fcc = (m.get("fcc") or "").upper()
        fcc = ("Qualcomm" if QUALCOMM_FCC in fcc else "NXP" if NXP_FCC in fcc
               else fcc[:16] or "-")
        rows.append((
            r.get("unit", p.stem),
            fcc,
            m.get("board_rev") or "-",
            m.get("fw") or r.get("status", {}).get("os_version") or "-",
            (m.get("panel") or "-")[:12],
            fb.get("product") or "-",
            size("partition-size:system"),
            size("partition-size:userdata"),
            verdict(r)[0],
        ))
    widths = [max(len(str(row[i])) for row in rows) for i in range(len(rows[0]))]
    for row in rows:
        print("  ".join(str(c).ljust(w) for c, w in zip(row, widths)))
    if a.verbose:
        for p in paths:
            print_verdict(json.loads(p.read_text()))


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description="Read-only pre-flight checks for Qualcomm-board lululemon Mirrors.")
    ap.add_argument("--reports-dir", type=Path, default=DEFAULT_REPORTS, help=argparse.SUPPRESS)
    sub = ap.add_subparsers(dest="cmd", required=True)

    sub.add_parser("usb", help="list Mirror-like USB devices and their mode").set_defaults(fn=cmd_usb)

    p = sub.add_parser("note", help="record facts read off stickers or the phone app")
    p.add_argument("unit")
    p.add_argument("--fcc", help="FCC ID on the back sticker")
    p.add_argument("--board-rev", dest="board_rev", help="main-board label revision, e.g. RevP20")
    p.add_argument("--fw", help="stock software version, e.g. 1.25.0")
    p.add_argument("--panel", help="panel model, e.g. LM40SAMFHD700AG25WV")
    p.add_argument("--notes", help="free text")
    p.set_defaults(fn=cmd_note)

    p = sub.add_parser("fastboot", help="query bootloader variables (unit in fastboot)")
    p.add_argument("unit")
    p.add_argument("-s", dest="serial", help="device serial if several are connected")
    p.set_defaults(fn=cmd_fastboot)

    p = sub.add_parser("adb", help="record adb state and, if authorized, build properties")
    p.add_argument("unit")
    p.add_argument("-s", dest="serial", help="device serial if several are connected")
    p.set_defaults(fn=cmd_adb)

    p = sub.add_parser("status", help="read the stock status page (LAN/hotspot only)")
    p.add_argument("unit")
    p.add_argument("url", help="e.g. http://192.168.43.1:8080/ on the Mirror's hotspot")
    p.set_defaults(fn=cmd_status)

    p = sub.add_parser("summary", help="table of all recorded units")
    p.add_argument("-v", "--verbose", action="store_true", help="also print each unit's checklist")
    p.set_defaults(fn=cmd_summary)

    a = ap.parse_args(argv)
    a.fn(a)


if __name__ == "__main__":
    main()
