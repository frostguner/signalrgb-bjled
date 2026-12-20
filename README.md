# BJ_LED_M (Bluetooth) → SignalRGB

SignalRGB add-ons are `.js` + `.qml` pairs (Devices → Addons → Add a repo),
but SignalRGB exposes plugins no Bluetooth module — only USB/HID, serial,
TCP/UDP and HTTP. So this is two parts, the same bridge pattern other
network add-ons use (Tapo, Govee BLE relays):

```
SignalRGB canvas
  └─ BJLED.js  (network add-on: discovery + render loop)
       └─ HTTP http://127.0.0.1:8765/color
            └─ bridge/bjled_bridge.py  (bleak, Windows Bluetooth)
                 └─ BLE write 0000ee01-…  →  BJ_LED_M strip
```

Protocol (from the Home Assistant BJ_LED integration, which reverse
engineered it): power on `69 96 02 01 01`, off `69 96 02 01 00`,
colour `69 96 05 02 RR GG BB` on `0000ee01-0000-1000-8000-00805f9b34fb`.

## Install

1. **Bridge** (once, ~1 min): double-click `bridge\run_bridge.bat`.
   It installs `bleak` if needed and starts the bridge. **Keep this
   window open** while using SignalRGB. Turn the strips on first, and
   close the phone app — these controllers accept one BLE connection.
2. **Add-on**: in SignalRGB → Devices → Addons → Add, add this folder's
   GitHub repo URL once it's pushed. For local testing, copy
   `BJLED.js` + `BJLED.qml` into
   `%USERPROFILE%\Documents\WhirlwindFX\Plugins\BJLED\` and restart
   SignalRGB.
3. Enable **BJ_LED (BLE Bridge)** under Devices (network/third-party
   services). Open its panel, check host `127.0.0.1` / port `8765`,
   hit **Apply & Scan**, then Rescan if needed. Your `BJ_LED_M` should
   appear, then as a device on the canvas.

## Using it

- Per-device settings: Lighting Mode `Canvas` (syncs to canvas average)
  or `Forced` colour, plus Brightness %.
- The strip is **single-colour, not addressable** — the whole strip shows
  one colour (~5 fps updates). Brightness is baked into RGB because the
  controller has no brightness command.
- Quick test without SignalRGB:
  `GET http://127.0.0.1:8765/devices`, or
  `POST /color {"address":"AA:BB:..","r":255,"g":0,"b":0}`.

## Troubleshooting

| Symptom | Fix |
|---|---|
| Add-on panel shows no strips | Bridge window running? Strips powered? Phone app closed? Hit Rescan. Check bridge /devices in a browser. |
| HTTP 503 from bridge | Run `pip install bleak`, restart bridge. |
| Strip ignores commands after hours | Known controller quirk; the bridge reconnects after 120 s idle. Toggle the strip's power. |
| Strip visible in phone app but not the scan | It may be connected to the phone. Close the app / forget it, power-cycle the strip. |

## Limitations

No per-LED addressing, no state feedback from the strip (optimistic,
like the Home Assistant integration), bridge must stay running.
