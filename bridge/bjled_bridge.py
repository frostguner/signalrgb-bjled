"""BJ_LED_M -> SignalRGB bridge.

SignalRGB add-ons cannot do Bluetooth LE themselves (no Bluetooth module
is exposed to plugins), so they talk HTTP to this local bridge and this
bridge talks BLE to the strip, using the protocol documented by the
Home Assistant BJ_LED integration:

  write characteristic: 0000ee01-0000-1000-8000-00805f9b34fb
  power on:             69 96 02 01 01
  power off:            69 96 02 01 00
  colour:               69 96 05 02 RR GG BB

Endpoints (JSON, http://127.0.0.1:8765):
  GET  /health     -> {"ok": true, "bleak": true, ...}
  GET  /devices    -> [{"name": "BJ_LED_M", "address": "AA:BB:..", "rssi": -60}]
  POST /power      -> {"address": "...", "on": true}
  POST /color      -> {"address": "...", "r": 255, "g": 0, "b": 0}
                      (also accepts {"rgb": [r, g, b]})
  POST /disconnect -> {"address": "..."}   (omit address = disconnect all)
"""

import argparse
import asyncio
import hashlib
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    import bleak
    from bleak import BleakClient, BleakScanner

    BLEAK_ERROR = None
except Exception as exc:  # bleak not installed yet
    bleak = None
    BLEAK_ERROR = str(exc)

CHAR_UUID = "0000ee01-0000-1000-8000-00805f9b34fb"
CMD_ON = bytes.fromhex("69 96 02 01 01")
CMD_OFF = bytes.fromhex("69 96 02 01 00")
# Govee legacy BLE (e.g. H6139): control characteristic, 20-byte packets
# 0x33 prefix + action + params, zero-padded, XOR checksum in byte 19.
GOVEE_CHAR_UUID = "00010203-0405-0607-0809-0a0b0c0d2b11"
# Per-Govee colour/intensity calibration (bridge-side, BJ_LED unaffected):
# blue renders hot vs BJ_LED teal, and Govee brightness runs high.
GOVEE_BLUE_SCALE = 0.85
GOVEE_BRIGHTNESS_SCALE = 0.50  # user-tuned cap (50%): 0.75 still too bright vs BJ_LED
IDLE_DISCONNECT_SECONDS = 120
# Devices observed in scans before first stored with a kind, by address.
FALLBACK_KINDS = {
    "02:24:05:15:CF:B5": "bjled",
    "A4:C1:38:58:3E:FC": "govee",
}
KNOWN_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "bjled_known.json")
# Optional local list of addresses to ignore entirely (e.g. a neighbour's
# Govee heard in scans): ignored devices are never targeted/connected.
IGNORED_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ignored_devices.json")
KNOWN_MAX_AGE = 7 * 24 * 3600  # remember a strip for a week without re-hearing it


class BLEManager:
    """Owns one asyncio loop (in its own thread) and all BLE clients."""

    def __init__(self):
        self.loop = asyncio.new_event_loop()
        # Per-device locks (created lazily in the loop thread): one
        # strip's slow reconnect/write must not block writes to others.
        self._locks = {}
        self.clients = {}  # address -> BleakClient
        self.last_used = {}  # address -> monotonic time
        self.last_color = {}  # address -> (r, g, b)
        self._color_gen = {}  # address -> latest colour request generation
        self.last_write_ok = {}  # address -> monotonic time of last successful write
        self.powered = set()  # addresses already sent power-on on this connection
        self._govee_dimmed = set()  # legacy, unused (kept for state symmetry)
        self._govee_bright = {}  # address -> last brightness byte sent
        self._govee_bright_at = {}  # address -> monotonic time brightness last sent
        self._dither_tasks = {}  # address -> asyncio.Task (sub-minimum intensity dithering)
        self.known = {}  # address -> device dict, persisted across restarts
        self._load_known()
        self.ignored = self._load_ignored()
        self.scan_lock = asyncio.Lock()  # one BLE scan at a time, process-wide
        self.ble_devices = {}  # address -> latest BLEDevice object seen
        self.targets = {
            addr
            for addr, entry in self.known.items()
            if str(entry.get("name", "")).upper().startswith(("BJ_LED", "IHOMENT_", "GOVEE_"))
            and addr.upper() not in self.ignored
        } | {a for a in FALLBACK_KINDS if a.upper() not in self.ignored}
        self.hold = False
        self._supervisor_started = False
        self._tune_tasks = set()
        self.thread = threading.Thread(
            target=self._run_loop, name="bjled-ble-loop", daemon=True
        )
        self.thread.start()

    def _run_loop(self):
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

    def _load_known(self):
        try:
            with open(KNOWN_FILE) as fh:
                self.known = json.load(fh)
        except Exception:
            self.known = {}

    @staticmethod
    def _load_ignored():
        try:
            with open(IGNORED_FILE) as fh:
                return {str(a).upper() for a in json.load(fh)}
        except Exception:
            return set()

    def _save_known(self):
        try:
            with open(KNOWN_FILE, "w") as fh:
                json.dump(self.known, fh, indent=2)
        except Exception:
            pass

    def known_devices(self):
        now = time.time()
        result = []
        for entry in list(self.known.values()):
            if str(entry.get("address", "")).upper() in self.ignored:
                continue
            if now - entry.get("last_seen", 0) < KNOWN_MAX_AGE:
                result.append({**entry, "cached": True})
        return result

    def _submit(self, coro, timeout=35):
        future = asyncio.run_coroutine_threadsafe(coro, self.loop)
        return future.result(timeout=timeout)

    def _kind(self, address):
        entry = self.known.get(address) or self.known.get(address.upper()) or {}
        if entry.get("kind"):
            return entry["kind"]
        name = str(entry.get("name", "")).upper()
        if name.startswith("BJ_LED"):
            return "bjled"
        if name.startswith(("IHOMENT_", "GOVEE_")):
            return "govee"
        return FALLBACK_KINDS.get(address.upper(), "bjled")

    @staticmethod
    def _govee_packet(action, params):
        buf = bytearray(20)
        buf[0] = 0x33
        buf[1] = action
        buf[2 : 2 + len(params)] = params
        chk = 0
        for byte in buf[:19]:
            chk ^= byte
        buf[19] = chk
        return bytes(buf)

    def _lock_for(self, address):
        lock = self._locks.get(address)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[address] = lock
        return lock

    def _cancel_dither(self, address):
        task = self._dither_tasks.pop(address, None)
        if task is not None:
            task.cancel()
        return task

    async def _dither_loop(self, address, client, nr, ng, nb):
        """Sub-minimum intensity: run brightness byte 1 at 50% duty
        (20 Hz on/off) so perceived intensity is ~0.5 of the minimum
        continuous level. Cancelled by any newer colour/power command."""
        color_pkt = self._govee_packet(0x05, [0x02, nr, ng, nb, 0x00])
        bright1 = self._govee_packet(0x04, [0x01])
        on_pkt = self._govee_packet(0x01, [0x01])
        off_pkt = self._govee_packet(0x01, [0x00])
        try:
            while True:
                async with self._lock_for(address):
                    await self._write_char(client, GOVEE_CHAR_UUID, color_pkt)
                    await self._write_char(client, GOVEE_CHAR_UUID, on_pkt)
                    self.powered.add(address)
                    await self._write_char(client, GOVEE_CHAR_UUID, bright1)
                    await self._write_char(client, GOVEE_CHAR_UUID, color_pkt)
                await asyncio.sleep(0.025)
                async with self._lock_for(address):
                    await self._write_char(client, GOVEE_CHAR_UUID, off_pkt)
                    self.powered.discard(address)
                await asyncio.sleep(0.025)
        except asyncio.CancelledError:
            raise
        except Exception:
            pass
        finally:
            if self._dither_tasks.get(address) is asyncio.current_task():
                self._dither_tasks.pop(address, None)

    @staticmethod
    async def _write_char(client, uuid, data):
        # A write to a dead-but-not-yet-dropped link can hang indefinitely;
        # bound it so the caller can drop the stale client and retry fresh.
        await asyncio.wait_for(
            client.write_gatt_char(uuid, data, response=False), timeout=3
        )

    async def _send_packets(self, address, packets):
        async with self._lock_for(address):
            # These controllers silently stop responding on very long-lived
            # connections, so reconnect after a long idle gap.
            idle = time.monotonic() - self.last_used.get(address, 0)
            if address in self.clients and idle > IDLE_DISCONNECT_SECONDS:
                await self._drop(address)
            client = await self._ensure_connected(address)
            try:
                for uuid, data in packets:
                    await self._write_char(client, uuid, data)
            except Exception:
                await self._drop(address)
                raise
            self.last_used[address] = time.monotonic()
            self.last_write_ok[address] = time.monotonic()

    # --- operations (run via _submit, i.e. in the loop thread) ---

    async def scan(self, timeout=8.0):
        async with self.scan_lock:
            found = await BleakScanner.discover(timeout=timeout)
        devices = []
        for dev in found:
            if dev.address.upper() in self.ignored:
                continue
            name = dev.name or ""
            upper = name.upper()
            if upper.startswith(("BJ_LED", "IHOMENT_", "GOVEE_")):
                entry = {
                    "name": name,
                    "address": dev.address,
                    "kind": "bjled" if upper.startswith("BJ_LED") else "govee",
                    "rssi": getattr(dev, "rssi", None),
                    "last_seen": time.time(),
                    "cached": False,
                }
                devices.append(entry)
                self.known[dev.address] = entry
                self.targets.add(dev.address)
                self.ble_devices[dev.address] = dev
        if devices:
            self._save_known()
        return devices

    def start_supervisor(self):
        """Hold mode: watch for target strips, connect on sight, keep the
        connection, reconnect on drop. Runs as a task in the BLE loop."""
        if self._supervisor_started:
            return
        self._supervisor_started = True
        self.hold = True
        asyncio.run_coroutine_threadsafe(self._supervisor(), self.loop)
        print(f"[bridge] hold mode ON, watching {sorted(self.targets) or '(any BJ_LED)'}")

    async def _supervisor(self):
        # Continuous, event-driven scanning: the callback fires the instant
        # an advertisement arrives, so detection is not poll-bound and
        # there are no gaps between scan bursts.
        queue = asyncio.Queue()

        def on_advertisement(device, adv):
            if device.address.upper() in self.ignored:
                return
            name = adv.local_name or device.name or ""
            if device.address in self.targets or name.upper().startswith(
                ("BJ_LED", "IHOMENT_", "GOVEE_")
            ):
                self.targets.add(device.address)
                self.ble_devices[device.address] = device
                queue.put_nowait(device.address)

        while True:
            try:
                # Passive scanning: active scan requests compete with
                # connected Govee links and correlate with dropouts.
                async with BleakScanner(on_advertisement, scanning_mode="passive"):
                    while True:
                        # Prune dead sessions immediately so status never
                        # lists a link that is already gone.
                        for addr, client in list(self.clients.items()):
                            if not client.is_connected:
                                print(f"[bridge] supervisor pruned disconnected {addr}", flush=True)
                                self.clients.pop(addr, None)
                                self.powered.discard(addr)
                                self.last_color.pop(addr, None)
                                self.last_used.pop(addr, None)
                                self.last_write_ok.pop(addr, None)
                        # Rest a connection idle too long: this controller
                        # goes deaf if a connection is held idle for hours.
                        for addr, client in list(self.clients.items()):
                            if (
                                client.is_connected
                                and time.monotonic() - self.last_used.get(addr, 0)
                                > IDLE_DISCONNECT_SECONDS
                            ):
                                await self._drop(addr)
                        # Keepalive for idle Govee links: resend the last
                        # brightness byte every ~5s. Must stay inside the
                        # link supervision timeout (~9.6s for this device)
                        # or the idle link times out before we ever fire.
                        for addr, client in list(self.clients.items()):
                            if (
                                client.is_connected
                                and self._kind(addr) == "govee"
                                and addr in self._govee_bright
                                and time.monotonic() - self.last_used.get(addr, 0) > 5
                            ):
                                try:
                                    await self._send_packets(
                                        addr,
                                        [(GOVEE_CHAR_UUID, self._govee_packet(0x04, [self._govee_bright[addr]]))],
                                    )
                                except Exception:
                                    pass
                        try:
                            # Wakes instantly when an advertisement arrives;
                            # the short timeout only drives the idle checks.
                            addr = await asyncio.wait_for(queue.get(), timeout=0.25)
                        except asyncio.TimeoutError:
                            continue
                        while not queue.empty():
                            queue.get_nowait()
                        if addr in self.clients and self.clients[addr].is_connected:
                            continue
                        try:
                            await self._ensure_connected(addr, attempts=1, timeout=10)
                            self.last_used[addr] = time.monotonic()
                            print(f"[bridge] holding connection to {addr}", flush=True)
                        except Exception as exc:
                            print(
                                f"[bridge] autoconnect {addr} failed: {exc}",
                                flush=True,
                            )
            except Exception as exc:
                print(f"[bridge] supervisor error: {exc}", flush=True)
                await asyncio.sleep(1)

    async def _ensure_connected(self, address, attempts=1, timeout=4.0):
        client = self.clients.get(address)
        if client is not None and client.is_connected:
            return client
        if client is not None:
            self.clients.pop(address, None)
        # Prefer the BLEDevice object from the advertisement that just
        # arrived: connecting by bare address re-triggers a lookup that
        # races at weak signal ("device not found").
        target = self.ble_devices.get(address, address)
        # Bounded attempts: callers (HTTP colour/power) must not wait
        # tens of seconds on a dead link; the supervisor retries on the
        # next advertisement instead.
        last_exc = None
        client = None
        for attempt in range(attempts):
            client = BleakClient(target, timeout=timeout)
            try:
                await client.connect()
                break
            except Exception as exc:
                last_exc = exc
                try:
                    await asyncio.wait_for(client.disconnect(), timeout=2)
                except Exception:
                    pass
                if attempt < attempts - 1:
                    await asyncio.sleep(2)
        else:
            raise last_exc
        self.clients[address] = client
        # Tuning only logs negotiated parameters (no functional update is
        # made), so never block the caller -- colour writes hold the
        # shared BLE lock while connecting, and awaiting this stalls
        # every device for up to 3s on each reconnect.
        async def _tune_bg():
            try:
                await asyncio.wait_for(self._tune_connection(client, address), timeout=3)
            except Exception as exc:
                print(f"[bridge] {address} connection tuning unavailable: {exc}", flush=True)

        tune_task = asyncio.create_task(_tune_bg())
        self._tune_tasks.add(tune_task)
        tune_task.add_done_callback(self._tune_tasks.discard)
        self.powered.discard(address)
        self.last_color.pop(address, None)
        self.last_write_ok.pop(address, None)
        return client

    async def _tune_connection(self, client, address):
        """Log the negotiated BLE connection interval and ask the
        peripheral for its preferred parameters (often faster, which
        raises the ceiling on visible colour-update rate). Best effort."""
        backend = getattr(client, "_backend", client)
        requester = getattr(backend, "_requester", None) or getattr(
            client, "_requester", None
        )
        if requester is None:
            print(
                f"[bridge] {address} connection tuning unavailable: no WinRT requester",
                flush=True,
            )
            return
        try:
            import inspect

            def read_params():
                params = requester.get_connection_parameters()
                return params

            params = read_params()
            if inspect.isawaitable(params):
                params = await params
            print(
                f"[bridge] {address} connection interval "
                f"{params.connection_interval * 1.25:.1f}ms "
                f"latency={params.connection_latency} "
                f"timeout={params.link_timeout * 10}ms",
                flush=True,
            )
            # Windows already negotiates a 15ms interval / 0 latency for
            # this device (measured), which is faster than any rate
            # SignalRGB will request, so no parameter update is needed.
        except Exception as exc:
            print(f"[bridge] {address} connection tuning unavailable: {exc}", flush=True)

    async def _drop(self, address):
        self._cancel_dither(address)
        client = self.clients.pop(address, None)
        self.powered.discard(address)
        self._govee_dimmed.discard(address)
        self._govee_bright.pop(address, None)
        self._govee_bright_at.pop(address, None)
        self.last_color.pop(address, None)
        self.last_used.pop(address, None)
        self.last_write_ok.pop(address, None)
        if client is not None and client.is_connected:
            try:
                await asyncio.wait_for(client.disconnect(), timeout=3)
            except Exception:
                pass

    async def power(self, address, on):
        old_dither = self._cancel_dither(address)
        if old_dither is not None:
            await asyncio.gather(old_dither, return_exceptions=True)
        if self._kind(address) == "govee":
            data = self._govee_packet(0x01, [0x01 if on else 0x00])
            # No ACK on write-without-response: repeat power packets.
            packets = [(GOVEE_CHAR_UUID, data)] * 3
        else:
            packets = [(CHAR_UUID, CMD_ON if on else CMD_OFF)]
        await self._send_packets(address, packets)
        self._govee_dimmed.discard(address)
        if not on:
            self._govee_bright.pop(address, None)
            self._govee_bright_at.pop(address, None)
        if on:
            self.powered.add(address)
        else:
            self.powered.discard(address)
            self.last_color.pop(address, None)

    async def color(self, address, r, g, b):
        key = (r, g, b)
        if self.last_color.get(address) == key and address in self.powered:
            return {"deduped": True}
        # Rate-limit Govee colour writes to ~20 Hz: this firmware drops
        # its BLE link under sustained high write rates, and the
        # reconnect stall then freezes the strip for seconds. Excess
        # frames are dropped latest-wins style; SignalRGB retries on
        # its next frame. (10 Hz stable but choppy; 17 Hz still dropped
        # on idle links; 25 Hz hit the breaking point.)
        if self._kind(address) == "govee":
            last_write = self.last_write_ok.get(address, 0)
            if time.monotonic() - last_write < 0.05:
                return {"superseded": True, "rateLimited": True}
        # Latest-wins: if a newer colour for this strip arrives while we
        # wait for the BLE lock, this (now stale) request skips its write.
        gen = self._color_gen.get(address, 0) + 1
        self._color_gen[address] = gen
        govee_power_off = False
        govee_dither = False
        old_dither = self._cancel_dither(address)
        if old_dither is not None:
            await asyncio.gather(old_dither, return_exceptions=True)
        async with self._lock_for(address):
            if gen != self._color_gen.get(address, 0):
                return {"superseded": True}
            idle = time.monotonic() - self.last_used.get(address, 0)
            if address in self.clients and idle > IDLE_DISCONNECT_SECONDS:
                await self._drop(address)
            write_started = time.monotonic()
            # Fail fast on reconnect (supervisor reconnects in the
            # background on advertisement): a 4s connect attempt here
            # freezes this strip for the whole stall.
            client = await self._ensure_connected(address, timeout=2.0)
            try:
                if self._kind(address) == "govee" and max(key) == 0:
                    # Black/no-signal on Govee BLE: near-zero RGB is
                    # mishandled by this firmware (falls back to a stored
                    # white reference; brightness 0 is ignored), so the
                    # only true black is Power OFF. Repeat: writes are
                    # unacknowledged. (Level 1+ is continuous
                    # brightness byte = level; no temporal dithering --
                    # visible flicker was unacceptable.)
                    off = self._govee_packet(0x01, [0x00])
                    for _ in range(3):
                        await self._write_char(client, GOVEE_CHAR_UUID, off)
                    self.powered.discard(address)
                    self._govee_dimmed.discard(address)
                    self._govee_bright.pop(address, None)
                    self._govee_bright_at.pop(address, None)
                    govee_power_off = True
                elif self._kind(address) == "govee":
                    # H6139 legacy format: 33 05 02 R G B 00 <white RGB=0> + pad + XOR.
                    # The white triplet must stay zeroed: with a non-zero
                    # tail (e.g. FF AE 54 from app captures) an all-zero
                    # RGB ("black"/no signal) falls back to that white
                    # reference and only dims instead of going black.
                    #
                    # Intensity: this firmware mostly ignores RGB
                    # magnitude (hue at stored brightness), so split the
                    # level out: send the colour normalised to max=255
                    # plus a brightness packet (33 04 <level>, valid
                    # range ~0x14..0xFE; 0 is ignored). Low intensities
                    # then dim via brightness instead of washed-out RGB.
                    corrected = (key[0], key[1], round(key[2] * GOVEE_BLUE_SCALE))
                    level = max(corrected)
                    nr, ng, nb = (round(v * 255 / level) for v in corrected)
                    packet = self._govee_packet(
                        0x05, [0x02, nr, ng, nb, 0x00]
                    )
                    # Brightness byte = level itself (1..254): finer
                    # low-end steps than compressing into 20..254. Only
                    # re-send when the level changed (halves write load
                    # during hue-only animation, keeping sync tighter).
                    bright_byte = max(1, min(254, round(level * GOVEE_BRIGHTNESS_SCALE)))
                    bright = self._govee_packet(0x04, [bright_byte])
                    if address not in self.powered:
                        # Wake without the white flash: stage the colour
                        # first (firmware stores it while off), power on,
                        # disable gradient fade (firmware interpolation
                        # makes it lag BJ_LED), then re-apply in case it
                        # was ignored while off.
                        await self._write_char(client, GOVEE_CHAR_UUID, packet)
                        await self._write_char(
                            client,
                            GOVEE_CHAR_UUID,
                            self._govee_packet(0x01, [0x01]),
                        )
                        self.powered.add(address)
                        await self._write_char(
                            client,
                            GOVEE_CHAR_UUID,
                            self._govee_packet(0x14, [0x00]),
                        )
                        self._govee_bright.pop(address, None)
                        self._govee_bright_at.pop(address, None)
                    # Throttle brightness packets to ~10 Hz: sending one
                    # on every level change roughly doubles BLE write
                    # load and correlates with Govee link drops; 4 Hz
                    # stepped visibly during intensity animation.
                    if self._govee_bright.get(address) != bright_byte and (
                        time.monotonic() - self._govee_bright_at.get(address, 0) >= 0.1
                    ):
                        await self._write_char(client, GOVEE_CHAR_UUID, bright)
                        self._govee_bright[address] = bright_byte
                        self._govee_bright_at[address] = time.monotonic()
                    await self._write_char(client, GOVEE_CHAR_UUID, packet)
                else:
                    if address not in self.powered:
                        await self._write_char(client, CHAR_UUID, CMD_ON)
                        self.powered.add(address)
                    packet = bytes([0x69, 0x96, 0x05, 0x02, r, g, b])
                    await self._write_char(client, CHAR_UUID, packet)
            except Exception:
                await self._drop(address)
                raise
            write_ms = (time.monotonic() - write_started) * 1000
            if write_ms > 500:
                print(f"[bridge] slow colour write {address} rgb={key} took {write_ms:.0f}ms", flush=True)
            self.last_used[address] = time.monotonic()
            self.last_write_ok[address] = time.monotonic()
            self.last_color[address] = key
        return {"deduped": False, **({"powerOff": True} if govee_power_off else {}), **({"dither": 0.5} if govee_dither else {})}

    async def disconnect(self, address=None):
        if address:
            async with self._lock_for(address):
                await self._drop(address)
        else:
            for addr in list(self.clients):
                async with self._lock_for(addr):
                    await self._drop(addr)

    def connected_addresses(self):
        return [
            addr
            for addr, client in list(self.clients.items())
            if client.is_connected
        ]

    # --- synchronous wrappers for the HTTP thread ---

    def scan_sync(self, timeout=8.0):
        return self._submit(self.scan(timeout), timeout=timeout + 20)

    def power_sync(self, address, on):
        self._submit(self.power(address, on), timeout=10)

    def color_sync(self, address, r, g, b):
        # Short timeout: a hung write on a dead link should free the
        # caller (SignalRGB) quickly; stale requests are superseded anyway.
        return self._submit(self.color(address, r, g, b), timeout=5)

    def disconnect_sync(self, address=None):
        self._submit(self.disconnect(address), timeout=10)


MANAGER = BLEManager() if bleak is not None else None

# --- Phone app live-control channel (PC -> phone app -> strip) ---
# The Android app polls GET /app/next-command, executes the command over
# BLE, POSTs the result, and heartbeats its state to POST /app/state.
APP_LOCK = threading.Lock()
APP_STATE = {
    "state": None,
    "last_seen_monotonic": 0.0,
    "pending": [],
    "results": [],
    "next_id": 1,
}


def app_snapshot():
    with APP_LOCK:
        age = (
            time.monotonic() - APP_STATE["last_seen_monotonic"]
            if APP_STATE["last_seen_monotonic"]
            else None
        )
        return {
            "online": age is not None and age < 10,
            "age_s": round(age, 1) if age is not None else None,
            "state": APP_STATE["state"],
            "pending": list(APP_STATE["pending"]),
            "results": list(APP_STATE["results"][-20:]),
        }


def clamp255(value):
    return max(0, min(255, int(value)))


DASHBOARD_HTML = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>BJ_LED Bridge Dashboard</title>
<style>
  body { font-family: system-ui, sans-serif; background: #14161a; color: #e8eaed;
         margin: 0; display: flex; justify-content: center; }
  main { width: 460px; max-width: 94vw; padding: 24px 0 40px; }
  h1 { font-size: 20px; margin: 0 0 4px; }
  .sub { color: #9aa0a6; font-size: 13px; margin-bottom: 16px; }
  #swatch { height: 180px; border-radius: 12px; border: 1px solid #333842;
            background: #22252b; display: flex; align-items: flex-end;
            padding: 12px; box-sizing: border-box; transition: background .2s; }
  #swatch span { background: rgba(0,0,0,.55); padding: 4px 10px; border-radius: 6px;
                 font-family: ui-monospace, monospace; font-size: 14px; }
  .row { display: flex; align-items: center; gap: 10px; margin-top: 14px; }
  .dot { width: 14px; height: 14px; border-radius: 50%; background: #5f6368; flex: none; }
  .dot.on { background: #34a853; box-shadow: 0 0 10px #34a853; }
  .dot.stale { background: #f9ab00; box-shadow: 0 0 10px #f9ab00; }
  #status { font-size: 16px; font-weight: 600; }
  #addr { flex: 1; background: #1e2126; color: #e8eaed; border: 1px solid #333842;
          border-radius: 6px; padding: 7px 9px; font-family: ui-monospace, monospace; }
  .grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 8px; margin-top: 14px; }
  .grid button, .wide button { border: 0; border-radius: 8px; padding: 12px 0;
          color: #fff; font-weight: 700; cursor: pointer; font-size: 13px; }
  .grid button:active, .wide button:active { transform: scale(.96); }
  .wide { display: flex; gap: 8px; margin-top: 8px; }
  .wide button { flex: 1; background: #2f6f4e; }
  .wide button.off { background: #7a2e2e; }
  input[type=color] { width: 64px; height: 44px; border: 0; background: none; cursor: pointer; }
  #log { margin-top: 18px; font-family: ui-monospace, monospace; font-size: 12px;
         color: #9aa0a6; white-space: pre-wrap; height: 150px; overflow-y: auto;
         background: #1b1e24; border-radius: 8px; padding: 10px; }
</style>
</head>
<body>
<main>
  <h1>BJ_LED Bridge</h1>
  <div class="sub">Live status of the Bluetooth strip via the local bridge. Keep this tab open while testing distance.</div>
  <div id="swatch"><span id="hex">no colour sent yet</span></div>
  <div class="row"><div class="dot" id="dot"></div><div id="status">checking bridge...</div></div>
  <div class="row"><label for="addr">Address</label><input id="addr" value="02:24:05:15:CF:B5"></div>
  <div class="row"><input type="color" id="picker" value="#ff0000">
    <button id="send" style="flex:1;background:#3c4043;border:0;border-radius:8px;padding:12px 0;color:#fff;font-weight:700;cursor:pointer;">Send picked colour</button></div>
  <div class="grid" id="presets"></div>
  <div class="wide"><button id="on">Power ON</button><button id="off" class="off">Power OFF</button><button id="nightlight" style="background:#1a56db;">Nightlight Blue 1%</button></div>
  <h2 style="font-size:16px;margin:22px 0 4px;">Phone App — Live Control (via app)</h2>
  <div class="row"><div class="dot" id="appDot"></div><div id="appStatus">phone app not seen yet</div></div>
  <div class="grid" style="grid-template-columns:repeat(2,1fr);">
    <button id="appScan" style="background:#3c4043;">App: Scan</button>
    <button id="appPowerOn" style="background:#2f6f4e;">App: Power ON</button>
    <button id="appPowerOff" style="background:#7a2e2e;">App: Power OFF</button>
    <button id="appBlue" style="background:#1a56db;">App: Blue</button>
    <button id="appSmooth" style="background:#5f35c9;">App: Smooth 30fps</button>
    <button id="appMusic" style="background:#8a5a00;">App: Music On</button>
    <button id="appStopFx" style="background:#3c4043;">App: Stop FX</button>
  </div>
  <div id="log"></div>
</main>
<script>
const $ = id => document.getElementById(id);
const PRESETS = [["Red",255,0,0],["Green",0,255,0],["Blue",0,0,255],["Yellow",255,255,0],
  ["Magenta",255,0,255],["Cyan",0,255,255],["Orange",255,128,0],["White",255,255,255],
  ["Purple",128,0,255],["Pink",255,128,255]];
function log(msg){ const el=$("log"); el.textContent += new Date().toLocaleTimeString()+"  "+msg+"\\n"; el.scrollTop=el.scrollHeight; }
function hex(r,g,b){ return "#"+[r,g,b].map(v=>v.toString(16).padStart(2,"0")).join("").toUpperCase(); }
async function post(path, body){
  try{
    const r = await fetch(path,{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(body)});
    const j = await r.json().catch(()=>({}));
    log(path+" -> HTTP "+r.status+" "+JSON.stringify(j));
    if(!r.ok) log("  (failed: strip out of range or not connected)");
  }catch(e){ log(path+" -> ERROR "+e); }
}
async function poll(){
  try{
    const r = await fetch("/health"); const h = await r.json();
    const addr = $("addr").value.trim().toUpperCase();
    const on = (h.connected||[]).includes(addr);
    const age = (h.write_age_s||{})[addr];
    const stale = on && age !== null && age !== undefined && age > 20;
    $("dot").className = "dot" + (on ? (stale ? " stale" : " on") : "");
    $("status").textContent = on
      ? (stale ? "link listed connected but NO successful write for " + age + "s (stale?)" : "CONNECTED - holding link")
      : "not connected (supervisor searching...)";
    const last = (h.last_color||{})[addr] || (h.last_color||{})[addr.toLowerCase()];
    if(last){ $("swatch").style.background = "rgb("+last.join(",")+")"; $("hex").textContent = hex(last[0],last[1],last[2]); }
    const targets = h.targets || [];
    if(targets.length && !targets.includes($("addr").value.trim().toUpperCase())) { /* keep user value */ }
    const pa = h.phone_app || {};
    const paOn = !!pa.online;
    $("appDot").className = "dot" + (paOn ? " on" : "");
    if(paOn && pa.state){
      const s = pa.state;
      const cn = s.connected ? ("strip " + (s.name || s.address || "") ) : "strip not connected";
      let extra = "";
      if(s.smooth) extra += " smooth=" + (s.smooth.on ? ("on@" + s.smooth.fps + "fps") : "off");
      if(s.music) extra += " music=" + (s.music.on ? ("on(" + s.music.mode + ")") : "off");
      $("appStatus").textContent = "app online (" + (pa.age_s ?? "?") + "s ago) - " + cn + extra;
    } else {
      $("appStatus").textContent = "phone app not seen yet - open BJ LED Control on the phone (same Wi-Fi)";
    }
  }catch(e){ $("status").textContent = "bridge not reachable ("+e+")"; }
}
PRESETS.forEach(([name,r,g,b])=>{
  const btn=document.createElement("button"); btn.textContent=name;
  btn.style.background="rgb("+r+","+g+","+b+")";
  if(name==="White"||name==="Yellow") btn.style.color="#111";
  btn.onclick=()=>post("/color",{address:$("addr").value.trim(),r,g,b});
  $("presets").appendChild(btn);
});
$("send").onclick=()=>{
  const v=$("picker").value;
  post("/color",{address:$("addr").value.trim(),r:parseInt(v.slice(1,3),16),g:parseInt(v.slice(3,5),16),b:parseInt(v.slice(5,7),16)});
};
$("on").onclick=()=>post("/power",{address:$("addr").value.trim(),on:true});
$("off").onclick=()=>post("/power",{address:$("addr").value.trim(),on:false});
$("nightlight").onclick=()=>post("/nightlight",{address:$("addr").value.trim(),on:true});
function appCommand(body){ post("/app/command", body); }
$("appScan").onclick=()=>appCommand({action:"scan"});
$("appPowerOn").onclick=()=>appCommand({action:"power",on:true});
$("appPowerOff").onclick=()=>appCommand({action:"power",on:false});
$("appBlue").onclick=()=>appCommand({action:"color",r:0,g:0,b:255});
$("appSmooth").onclick=()=>appCommand({action:"smooth",on:true,fps:30});
$("appMusic").onclick=()=>appCommand({action:"music",on:true,mode:"Band RGB"});
$("appStopFx").onclick=()=>{ appCommand({action:"smooth",on:false}); appCommand({action:"music",on:false}); appCommand({action:"strobe",on:false}); };
setInterval(poll,500); poll();
</script>
</body>
</html>
"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print(f"[bridge] {self.address_string()} {fmt % args}")

    def _send_json(self, status, obj):
        body = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.end_headers()
        self.wfile.write(body)

    def _send_html(self, html):
        body = html.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_OPTIONS(self):
        self._send_json(204, {})

    def _read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return {}
        return json.loads(self.rfile.read(length).decode() or "{}")

    def _require_bleak(self):
        if MANAGER is None:
            self._send_json(
                503,
                {
                    "error": "bleak is not installed. Run: pip install bleak",
                    "detail": BLEAK_ERROR,
                },
            )
            return False
        return True

    def _find_apk(self):
        here = os.path.dirname(os.path.abspath(__file__))
        candidates = [
            os.path.join(os.path.dirname(here), "BJLED-Control.apk"),
            os.path.join(os.path.expanduser("~"), "Downloads", "BJLED-Control.apk"),
            os.path.join(
                os.path.dirname(here),
                "mobile-android", "app", "build", "outputs", "apk", "debug", "app-debug.apk",
            ),
        ]
        for candidate in candidates:
            if os.path.isfile(candidate):
                return candidate
        return None

    def _send_apk(self):
        candidate = self._find_apk()
        if candidate:
                with open(candidate, "rb") as fh:
                    data = fh.read()
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Length", str(len(data)))
                self.send_header(
                    "Content-Disposition", 'attachment; filename="BJLED-Control.apk"'
                )
                self.end_headers()
                self.wfile.write(data)
                return
        self._send_json(404, {"error": "BJLED-Control.apk not found on PC"})

    def do_GET(self):
        path = urlparse(self.path).path
        if path == "/app/version":
            here = os.path.dirname(os.path.abspath(__file__))
            version = {"versionCode": 1, "versionName": "1.0"}
            version_path = os.path.join(os.path.dirname(here), "app_version.json")
            try:
                with open(version_path) as fh:
                    loaded = json.load(fh)
                if isinstance(loaded, dict) and "versionCode" in loaded:
                    version = loaded
            except Exception:
                pass
            apk_path = self._find_apk()
            sha256 = ""
            size = 0
            if apk_path:
                digest = hashlib.sha256()
                with open(apk_path, "rb") as fh:
                    for chunk in iter(lambda: fh.read(65536), b""):
                        digest.update(chunk)
                sha256 = digest.hexdigest()
                size = os.path.getsize(apk_path)
            self._send_json(
                200,
                {
                    "versionCode": int(version.get("versionCode", 1)),
                    "versionName": str(version.get("versionName", "1.0")),
                    "size": size,
                    "sha256": sha256,
                    "apkUrl": "/app.apk",
                },
            )
        elif path == "/app/state":
            self._send_json(200, app_snapshot())
        elif path == "/app/next-command":
            with APP_LOCK:
                cmd = APP_STATE["pending"].pop(0) if APP_STATE["pending"] else None
            self._send_json(200, {"command": cmd})
        elif path in ("/app.apk", "/BJLED-Control.apk"):
            self._send_apk()
        elif path in ("/", "/dashboard", "/dashboard.html"):
            self._send_html(DASHBOARD_HTML)
        elif path == "/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "bleak": bleak is not None,
                    "connected": MANAGER.connected_addresses() if MANAGER else [],
                    "last_color": (
                        {a: list(v) for a, v in MANAGER.last_color.items()}
                        if MANAGER
                        else {}
                    ),
                    "targets": sorted(MANAGER.targets) if MANAGER else [],
                    "write_age_s": (
                        {
                            a: round(time.monotonic() - t, 1)
                            for a, t in MANAGER.last_write_ok.items()
                        }
                        if MANAGER
                        else {}
                    ),
                    "phone_app": {
                        "online": app_snapshot()["online"],
                        "age_s": app_snapshot()["age_s"],
                        "state": app_snapshot()["state"],
                    },
                },
            )
        elif path == "/devices":
            if not self._require_bleak():
                return
            qs = parse_qs(urlparse(self.path).query)
            try:
                timeout = float(qs.get("timeout", ["8"])[0])
            except ValueError:
                timeout = 8.0
            try:
                fresh = MANAGER.scan_sync(timeout)
                # Merge in strips heard recently but not in this scan
                # (these controllers advertise very infrequently at range).
                fresh_addrs = {d["address"] for d in fresh}
                merged = fresh + [
                    d for d in MANAGER.known_devices() if d["address"] not in fresh_addrs
                ]
                self._send_json(200, merged)
            except Exception as exc:
                self._send_json(500, {"error": str(exc)})
        else:
            self._send_json(404, {"error": f"unknown path: {path}"})

    def do_POST(self):
        path = urlparse(self.path).path
        try:
            body = self._read_json()
        except Exception as exc:
            self._send_json(400, {"error": f"bad JSON: {exc}"})
            return
        # Phone-app channel (does not require BLE locally)
        if path == "/app/state":
            with APP_LOCK:
                APP_STATE["state"] = body
                APP_STATE["last_seen_monotonic"] = time.monotonic()
            self._send_json(200, {"ok": True})
            return
        if path == "/app/command":
            if "action" not in body:
                self._send_json(400, {"error": "missing field: 'action'"})
                return
            with APP_LOCK:
                cmd_id = APP_STATE["next_id"]
                APP_STATE["next_id"] += 1
                cmd = dict(body)
                cmd["id"] = cmd_id
                cmd["queued_at"] = time.time()
                APP_STATE["pending"].append(cmd)
            self._send_json(200, {"ok": True, "id": cmd_id})
            return
        if path == "/app/command-result":
            entry = {
                "id": body.get("id"),
                "ok": bool(body.get("ok")),
                "error": body.get("error", ""),
                "at": time.time(),
            }
            with APP_LOCK:
                APP_STATE["results"].append(entry)
                APP_STATE["results"] = APP_STATE["results"][-50:]
                if isinstance(body.get("state"), dict):
                    APP_STATE["state"] = body["state"]
                    APP_STATE["last_seen_monotonic"] = time.monotonic()
            self._send_json(200, {"ok": True})
            return
        if not self._require_bleak():
            return
        try:
            if path == "/power":
                MANAGER.power_sync(body["address"], bool(body.get("on", True)))
                self._send_json(200, {"ok": True})
            elif path == "/color":
                if "rgb" in body:
                    r, g, b = (clamp255(v) for v in body["rgb"][:3])
                else:
                    r, g, b = clamp255(body["r"]), clamp255(body["g"]), clamp255(body["b"])
                result = MANAGER.color_sync(body["address"], r, g, b)
                self._send_json(200, {"ok": True, **result})
            elif path == "/disconnect":
                MANAGER.disconnect_sync(body.get("address"))
                self._send_json(200, {"ok": True})
            elif path == "/nightlight":
                if bool(body.get("on", True)):
                    # Blue at ~1%: raw channel values are absolute (3/255)
                    result = MANAGER.color_sync(body["address"], 0, 0, 3)
                    self._send_json(
                        200, {"ok": True, "nightlight": True, "rgb": [0, 0, 3], **result}
                    )
                else:
                    MANAGER.power_sync(body["address"], False)
                    self._send_json(200, {"ok": True, "nightlight": False})
            else:
                self._send_json(404, {"error": f"unknown path: {path}"})
        except KeyError as exc:
            self._send_json(400, {"error": f"missing field: {exc}"})
        except Exception as exc:
            self._send_json(500, {"error": str(exc)})


def main():
    parser = argparse.ArgumentParser(description="BJ_LED_M BLE bridge for SignalRGB")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument(
        "--hold",
        action="store_true",
        help="continuously watch for known BJ_LED strips, connect on sight and hold the connection",
    )
    args = parser.parse_args()

    if args.hold and MANAGER is not None:
        MANAGER.start_supervisor()

    if MANAGER is None:
        print(f"[bridge] WARNING: bleak unavailable ({BLEAK_ERROR})")
        print("[bridge] Install it with: pip install bleak")

    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"[bridge] BJ_LED bridge listening on http://{args.host}:{args.port}")
    print("[bridge] Keep this window open. Press Ctrl+C to stop.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[bridge] Stopped.")


if __name__ == "__main__":
    main()
