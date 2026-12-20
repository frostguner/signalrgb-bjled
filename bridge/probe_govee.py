"""Scan for Govee (ihoment_/Govee_) devices and probe GATT read-only.

Usage: python probe_govee.py [timeout_seconds]
Writes nothing to any device.
"""

import asyncio
import sys

from bleak import BleakClient, BleakScanner


async def main():
    timeout = float(sys.argv[1]) if len(sys.argv) > 1 else 15.0
    print(f"Scanning {timeout:.0f}s for ihoment_/Govee_ devices...", flush=True)
    found = await BleakScanner.discover(timeout=timeout, return_adv=True)
    targets = []
    for addr, (dev, adv) in found.items():
        name = adv.local_name or dev.name or ""
        if name:
            print(f"  heard {name!r} {addr} rssi={adv.rssi}", flush=True)
        if name.upper().startswith(("IHOMENT_", "GOVEE_")):
            targets.append((dev, adv))
    if not targets:
        print("No Govee device heard. Bring its controller near the rear "
              "antennas, power it on, phone Bluetooth off, and retry.")
        return
    for dev, adv in targets:
        print(f"\nProbing {dev.name} @ {dev.address} (rssi {adv.rssi})...", flush=True)
        try:
            async with BleakClient(dev, timeout=20.0) as client:
                print(f"  connected: {client.is_connected}")
                for svc in client.services:
                    print(f"  service {svc.uuid}")
                    for ch in svc.characteristics:
                        print(f"    char {ch.uuid} {ch.properties}")
        except Exception as exc:
            print(f"  probe failed: {type(exc).__name__}: {exc}")


if __name__ == "__main__":
    asyncio.run(main())
