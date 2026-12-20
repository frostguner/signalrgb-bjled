"""Passive BLE capture: log EVERY advertisement heard, named or not.

Usage: python scan_all.py [seconds]
Prints new devices as they appear and a summary at the end. Read-only:
connects to nothing, writes nothing to any device.
"""

import asyncio
import sys
import time

from bleak import BleakScanner


async def main():
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 60.0
    seen = {}  # address -> [count, best_rssi, name, services, manufacturer_keys]
    start = time.monotonic()

    def callback(device, adv):
        entry = seen.setdefault(
            device.address, [0, -999, None, [], []]
        )
        entry[0] += 1
        entry[1] = max(entry[1], adv.rssi or -999)
        if adv.local_name:
            entry[2] = adv.local_name
        if adv.service_uuids:
            entry[3] = sorted(set(entry[3]) | set(adv.service_uuids))
        if adv.manufacturer_data:
            entry[4] = sorted(
                set(entry[4]) | {hex(k) for k in adv.manufacturer_data}
            )
        if entry[0] == 1:
            print(
                f"[{time.monotonic()-start:5.1f}s] NEW {device.address} "
                f"name={adv.local_name!r} rssi={adv.rssi} "
                f"services={adv.service_uuids} "
                f"mfg={ {hex(k): v.hex() for k, v in adv.manufacturer_data.items()} }",
                flush=True,
            )

    print(f"Scanning all BLE advertisements for {seconds:.0f}s "
          "(power-cycle the strip and keep phone Bluetooth off now)...", flush=True)
    scanner = BleakScanner(callback)
    async with scanner:
        await asyncio.sleep(seconds)

    print("\n=== SUMMARY (unique devices heard) ===")
    for addr, (count, best_rssi, name, services, mfg) in sorted(
        seen.items(), key=lambda kv: -kv[1][1]
    ):
        print(f"{addr}  best_rssi={best_rssi}  advertisements={count}  "
              f"name={name!r}  services={services}  mfg_keys={mfg}")
    print(f"Total unique: {len(seen)}")


if __name__ == "__main__":
    asyncio.run(main())
