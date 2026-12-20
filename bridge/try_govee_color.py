"""One-off: connect to a Govee strip by address/name and set a colour.

Usage: python try_govee_color.py [address] [r] [g] [b]
Defaults: ihoment_H6139 address found in scans, blue (0,0,255).
"""

import asyncio
import sys

from bleak import BleakClient, BleakScanner

ADDRESS = sys.argv[1] if len(sys.argv) > 1 else "A4:C1:38:58:3E:FC"
R = int(sys.argv[2]) if len(sys.argv) > 2 else 0
G = int(sys.argv[3]) if len(sys.argv) > 3 else 0
B = int(sys.argv[4]) if len(sys.argv) > 4 else 255
CONTROL_UUID = "00010203-0405-0607-0809-0a0b0c0d2b11"


def packet(action, params):
    buf = bytearray(20)
    buf[0] = 0x33
    buf[1] = action
    buf[2 : 2 + len(params)] = params
    chk = 0
    for byte in buf[:19]:
        chk ^= byte
    buf[19] = chk
    return bytes(buf)


async def main():
    print(f"Scanning briefly for {ADDRESS}...", flush=True)
    found = await BleakScanner.discover(timeout=12, return_adv=True)
    target = ADDRESS
    for addr, (dev, adv) in found.items():
        name = adv.local_name or dev.name or ""
        print(f"  heard {name!r} {addr} rssi={adv.rssi}", flush=True)
        if addr.upper() == ADDRESS.upper():
            target = dev
    print(f"Connecting to {ADDRESS}...", flush=True)
    try:
        async with BleakClient(target, timeout=25.0) as client:
            print(f"  connected: {client.is_connected}", flush=True)
            chars = {c.uuid.lower() for s in client.services for c in s.characteristics}
            print(f"  control char present: {CONTROL_UUID in chars}", flush=True)
            if CONTROL_UUID not in chars:
                print(f"  services: {sorted({s.uuid for s in client.services})}")
                return
            for _ in range(3):
                await client.write_gatt_char(
                    CONTROL_UUID, packet(0x01, [0x01]), response=False
                )
                await asyncio.sleep(0.05)
            print("  power-on packets sent", flush=True)
            await client.write_gatt_char(
                CONTROL_UUID,
                packet(0x05, [0x02, R, G, B, 0x00, 0xFF, 0xAE, 0x54]),
                response=False,
            )
            print(f"  colour packet sent: RGB({R},{G},{B})", flush=True)
    except Exception as exc:
        print(f"FAILED: {type(exc).__name__}: {exc}", flush=True)


if __name__ == "__main__":
    asyncio.run(main())
