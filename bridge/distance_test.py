"""Distance test: poll bridge /health every second for `seconds`, and send
a rotating test colour every 10s. Prints a timeline correlating link state
and write success with elapsed time, so steps away from the PC can be
mapped to the moment the link drops.

Usage: python distance_test.py [seconds] [address]
"""

import json
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8765"
SECONDS = float(sys.argv[1]) if len(sys.argv) > 1 else 90
ADDRESS = sys.argv[2] if len(sys.argv) > 2 else "02:24:05:15:CF:B5"
COLORS = [
    ("red", 255, 0, 0),
    ("green", 0, 255, 0),
    ("blue", 0, 0, 255),
    ("yellow", 255, 255, 0),
    ("magenta", 255, 0, 255),
    ("cyan", 0, 255, 255),
    ("orange", 255, 128, 0),
    ("purple", 128, 0, 255),
    ("lime", 128, 255, 0),
    ("pink", 255, 128, 255),
]


def health():
    with urllib.request.urlopen(BASE + "/health", timeout=5) as resp:
        return json.loads(resp.read().decode())


def send_color(name, r, g, b):
    body = json.dumps({"address": ADDRESS, "r": r, "g": g, "b": b}).encode()
    req = urllib.request.Request(
        BASE + "/color", data=body, headers={"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode())


def main():
    start = time.monotonic()
    color_idx = 0
    next_color_at = 5.0
    last_connected = None
    print(f"Distance test {SECONDS:.0f}s for {ADDRESS}", flush=True)
    while time.monotonic() - start < SECONDS:
        elapsed = time.monotonic() - start
        try:
            connected = ADDRESS in health().get("connected", [])
        except Exception as exc:
            connected = f"health error: {exc}"
        if connected != last_connected:
            print(f"{elapsed:5.0f}s  connected={connected}", flush=True)
            last_connected = connected
        if elapsed >= next_color_at:
            name, r, g, b = COLORS[color_idx % len(COLORS)]
            color_idx += 1
            next_color_at += 10.0
            try:
                result = send_color(name, r, g, b)
                print(f"{elapsed:5.0f}s  SEND {name}: OK {result}", flush=True)
            except Exception as exc:
                print(f"{elapsed:5.0f}s  SEND {name}: FAIL {exc}", flush=True)
        time.sleep(0.5)
    print("Distance test done.", flush=True)


if __name__ == "__main__":
    main()
