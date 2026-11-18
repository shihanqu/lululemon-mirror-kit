#!/usr/bin/env python3
"""Measure delivered camera fps for every preview size the HAL offers, over Wi-Fi.

For each size: set it (fit, no crop), wait until the camera is live, let it settle, then
average the app's own fps readings. Saves a JPEG screenshot per size for field-of-view checks.
Usage: python3 -I apps/camsweep.py [WxH ...]
"""
import json
import os
import pathlib
import re
import sys
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
HOST = os.environ.get("MIRROR_HOST") or sys.exit("set MIRROR_HOST=<mirror ip>")
TOKEN = (ROOT / "signing" / "token.txt").read_text().strip()
SHOTS = ROOT / "build" / "shots" / "sweep"
SHOTS.mkdir(parents=True, exist_ok=True)


def req(path, data=None, timeout=20):
    r = urllib.request.Request(f"http://{HOST}:8687{path}", data=data, headers={"X-Token": TOKEN})
    with urllib.request.urlopen(r, timeout=timeout) as resp:
        return resp.read()


def stats():
    s = json.loads(req("/stats"))["stats"]
    att = {l["k"]: l["v"] for l in s["attached"]}
    perf = {l["k"]: l["v"] for l in s["performance"]}
    return att, perf


def wait_live(size, limit=40):
    t0 = time.time()
    while time.time() - t0 < limit:
        time.sleep(2)
        try:
            att, perf = stats()
        except Exception:
            continue
        if att.get("preview", "").startswith(size) and "live" in att.get("camera", ""):
            frames = int(re.search(r"(\d+) frames", perf["camera"]).group(1))
            if frames > 0:
                return True
    return False


def measure(seconds):
    vals = []
    t0 = time.time()
    while time.time() - t0 < seconds:
        time.sleep(1.5)
        _, perf = stats()
        vals.append(float(perf["camera"].split()[0]))
    return vals


params = req("/camera").decode()
sizes = re.search(r"preview-size-values=(.*)", params).group(1).split(",")
if len(sys.argv) > 1:
    sizes = sys.argv[1:]
req("/config", json.dumps({"benchOnStart": False, "camScale": "fit"}).encode())
time.sleep(6)
print(f"{'size':>10}  {'fps avg':>7}  {'min':>5}  {'max':>5}  note", flush=True)
for size in sizes:
    w, h = map(int, size.split("x"))
    req("/config", json.dumps({"previewW": w, "previewH": h}).encode())
    time.sleep(3)
    live = wait_live(size, 60 if size == "1920x1080" else 40)
    if not live:
        att, perf = stats()
        print(f"{size:>10}  {'-':>7}  {'-':>5}  {'-':>5}  not live: {att.get('camera')} | {perf.get('camera')}", flush=True)
        continue
    vals = measure(20 if size == "1920x1080" else 8)
    (SHOTS / f"{size}.jpg").write_bytes(req("/screenshot?format=jpg", timeout=30))
    print(f"{size:>10}  {sum(vals)/len(vals):7.1f}  {min(vals):5.1f}  {max(vals):5.1f}", flush=True)

req("/config", json.dumps({"previewW": 1280, "previewH": 720, "benchOnStart": True}).encode())
print("restored 1280x720", flush=True)
