"""Watch /health once per second until a target strip connects, then test red.

Usage: python watch_connect.py [seconds] [address]
"""

import json
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8765"
SECONDS = float(sys.argv[1]) if len(sys.argv) > 1 else 40
ADDRESS = sys.argv[2] if len(sys.argv) > 2 else "02:24:05:15:CF:B5"


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=10) as resp:
        return json.loads(resp.read().decode())


def post_color():
    body = json.dumps({"address": ADDRESS, "r": 255, "g": 0, "b": 0}).encode()
    req = urllib.request.Request(
        BASE + "/color", data=body, headers={"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode())


def main():
    start = time.monotonic()
    print(f"Watching {ADDRESS} for {SECONDS:.0f}s (replug at 5s)...", flush=True)
    while time.monotonic() - start < SECONDS:
        elapsed = time.monotonic() - start
        try:
            health = get("/health")
            connected = health.get("connected", [])
        except Exception as exc:
            connected = f"health error: {exc}"
        print(f"{elapsed:5.0f}s  connected={connected}", flush=True)
        if isinstance(connected, list) and ADDRESS in connected:
            print("Grabbed! Sending red test...", flush=True)
            try:
                print("color result:", post_color(), flush=True)
            except Exception as exc:
                print("color failed:", exc, flush=True)
            return
        time.sleep(1)
    print("Timed out: strip not held by bridge during watch window.", flush=True)


if __name__ == "__main__":
    main()
