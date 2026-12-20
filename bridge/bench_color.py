"""Measure sustained colour-update rate through the bridge.

Usage: python bench_color.py [address] [count]
Sends alternating colours sequentially (like SignalRGB does) and reports
per-request latency, which caps the achievable update rate.
"""

import json
import sys
import time
import urllib.request

BASE = "http://127.0.0.1:8765"
ADDRESS = sys.argv[1] if len(sys.argv) > 1 else "02:24:05:15:CF:B5"
COUNT = int(sys.argv[2]) if len(sys.argv) > 2 else 20
COLORS = [(255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 255, 0)]


def main():
    times = []
    for i in range(COUNT):
        r, g, b = COLORS[i % len(COLORS)]
        # vary slightly each cycle so identical-colour dedupe never applies
        r = (r + (i // len(COLORS)) * 10) % 256
        body = json.dumps({"address": ADDRESS, "r": r, "g": g, "b": b}).encode()
        req = urllib.request.Request(
            BASE + "/color", data=body, headers={"Content-Type": "application/json"}
        )
        start = time.monotonic()
        try:
            with urllib.request.urlopen(req, timeout=20) as resp:
                result = json.loads(resp.read().decode())
            elapsed = (time.monotonic() - start) * 1000
            times.append(elapsed)
            print(f"{i+1:2d} RGB({r},{g},{b}) {elapsed:6.0f} ms  {result}", flush=True)
        except Exception as exc:
            print(f"{i+1:2d} RGB({r},{g},{b}) FAILED {exc}", flush=True)
    if times:
        avg = sum(times) / len(times)
        print(f"\navg {avg:.0f} ms/request -> ~{1000/avg:.1f} updates/sec max")
        print(f"max {max(times):.0f} ms")


if __name__ == "__main__":
    main()
