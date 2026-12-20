"""Simulate the Android app against the bridge live-control channel.

Exercises: state heartbeat -> command queue -> next-command poll ->
result report -> state reflects result. Run while the bridge is up:
  python fake_app_test.py
"""

import json
import urllib.request

BASE = "http://127.0.0.1:8765"


def call(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(
        BASE + path, data=data, method=method,
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode())


def main():
    print("1) app heartbeat state...")
    print("  ", call("POST", "/app/state", {
        "connected": True, "name": "BJ_LED_M", "power": True,
        "color": {"r": 255, "g": 0, "b": 0}, "brightness": 100,
        "devices": [{"name": "BJ_LED_M", "address": "02:24:05:15:CF:B5"}],
    }))
    snap = call("GET", "/app/state")
    print("2) bridge snapshot online/state:", snap.get("online"), snap.get("state", {}).get("name"))
    assert snap["online"] and snap["state"]["color"]["r"] == 255

    print("3) PC queues a blue command...")
    queued = call("POST", "/app/command", {"action": "color", "r": 0, "g": 0, "b": 255})
    print("  ", queued)
    cmd_id = queued["id"]

    print("4) app polls next-command...")
    nxt = call("GET", "/app/next-command")
    print("  ", nxt)
    assert nxt["command"] and nxt["command"]["id"] == cmd_id
    assert nxt["command"]["action"] == "color" and nxt["command"]["b"] == 255

    print("5) app reports result (executed blue)...")
    print("  ", call("POST", "/app/command-result", {
        "id": cmd_id, "ok": True, "error": "",
        "state": {"connected": True, "power": True, "color": {"r": 0, "g": 0, "b": 255}},
    }))

    snap = call("GET", "/app/state")
    print("6) final snapshot results:", snap.get("results"))
    assert any(r["id"] == cmd_id and r["ok"] for r in snap["results"])
    assert snap["state"]["color"]["b"] == 255

    for label, command in [
        ("smooth 30fps", {"action": "smooth", "on": True, "fps": 30}),
        ("music band", {"action": "music", "on": True, "mode": "Band RGB", "sensitivity": 120}),
    ]:
        print(f"7) PC queues {label} command...")
        queued = call("POST", "/app/command", command)
        nxt = call("GET", "/app/next-command")
        print("   next-command:", nxt)
        assert nxt["command"] and nxt["command"]["id"] == queued["id"]
        print("   ", call("POST", "/app/command-result", {
            "id": queued["id"], "ok": True, "error": "",
            "state": {"connected": True, "power": True},
        }))

    print("PASS: PC -> bridge -> app command channel works end to end (simulated app)")


if __name__ == "__main__":
    main()
