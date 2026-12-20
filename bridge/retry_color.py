"""Retry a colour send whenever the strip is actually connected.

Usage: python retry_color.py [address] [r] [g] [b] [seconds]
Polls /health; on connected, sends the colour. Success = HTTP ok and
not superseded-by-newer-request. Retries until success or timeout.
"""

import json
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8765"
ADDRESS = sys.argv[1] if len(sys.argv) > 1 else "02:24:05:15:CF:B5"
R = int(sys.argv[2]) if len(sys.argv) > 2 else 0
G = int(sys.argv[3]) if len(sys.argv) > 3 else 0
B = int(sys.argv[4]) if len(sys.argv) > 4 else 255
SECONDS = float(sys.argv[5]) if len(sys.argv) > 5 else 60


def get(path):
    with urllib.request.urlopen(BASE + path, timeout=10) as resp:
        return json.loads(resp.read().decode())


def send():
    body = json.dumps({"address": ADDRESS, "r": R, "g": G, "b": B}).encode()
    req = urllib.request.Request(
        BASE + "/color", data=body, headers={"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode())


def main():
    start = time.monotonic()
    print(f"Retrying blue RGB({R},{G},{B}) to {ADDRESS} for {SECONDS:.0f}s...", flush=True)
    was_connected = False
    while time.monotonic() - start < SECONDS:
        elapsed = time.monotonic() - start
        try:
            health = get("/health")
            connected = ADDRESS in health.get("connected", [])
        except Exception as exc:
            print(f"{elapsed:5.0f}s health error: {exc}", flush=True)
            time.sleep(2)
            continue
        if connected and not was_connected:
            print(f"{elapsed:5.0f}s CONNECTED - sending colour...", flush=True)
        was_connected = connected
        if connected:
            try:
                result = send()
                print(f"{elapsed:5.0f}s send -> {result}", flush=True)
                if result.get("ok") and not result.get("superseded"):
                    print("SUCCESS: colour written to strip.", flush=True)
                    return
                print("  superseded by a newer request (SignalRGB stream) - retrying...", flush=True)
            except Exception as exc:
                print(f"{elapsed:5.0f}s send FAILED {exc} - will retry when reconnected", flush=True)
                was_connected = False
            time.sleep(3)
        else:
            time.sleep(2)
    print("Timed out: strip never held a usable connection during window.", flush=True)


if __name__ == "__main__":
    main()
