"""Smoothness test: stream a rotating hue to a strip at a target fps.

Usage: python smooth_test.py [seconds] [fps] [address]
Paces sends to the target interval; reports achieved rate and failures.
Watch the strip: smooth gradient = updates landing every frame,
visible stepping = the BLE link/stick is updating at a lower rate.
"""

import colorsys
import json
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8765"
SECONDS = float(sys.argv[1]) if len(sys.argv) > 1 else 8
FPS = float(sys.argv[2]) if len(sys.argv) > 2 else 30
ADDRESS = sys.argv[3] if len(sys.argv) > 3 else "02:24:05:15:CF:B5"


def send(r, g, b):
    body = json.dumps({"address": ADDRESS, "r": r, "g": g, "b": b}).encode()
    req = urllib.request.Request(
        BASE + "/color", data=body, headers={"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode())


def main():
    interval = 1.0 / FPS
    start = time.monotonic()
    sent = 0
    failed = 0
    hue_cycle_seconds = 6.0  # full rainbow rotation period
    print(f"Streaming hue rotation at target {FPS:.0f} fps for {SECONDS:.0f}s to {ADDRESS}", flush=True)
    while time.monotonic() - start < SECONDS:
        frame_start = time.monotonic()
        elapsed = frame_start - start
        hue = (elapsed / hue_cycle_seconds) % 1.0
        r, g, b = (round(v * 255) for v in colorsys.hsv_to_rgb(hue, 1.0, 1.0))
        try:
            send(r, g, b)
            sent += 1
        except Exception as exc:
            failed += 1
            print(f"  send failed at {elapsed:.1f}s: {exc}", flush=True)
        delay = interval - (time.monotonic() - frame_start)
        if delay > 0:
            time.sleep(delay)
    total = time.monotonic() - start
    print(f"\nDone: {sent} frames sent, {failed} failed, in {total:.1f}s")
    if sent:
        print(f"Achieved send rate: {sent/total:.1f} fps (target {FPS:.0f})")


if __name__ == "__main__":
    main()
