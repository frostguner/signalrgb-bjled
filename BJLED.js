// =============================================================================
// BJ_LED / BJ_LED_M — SignalRGB network add-on
// Talks HTTP to the local BJ_LED BLE bridge (bridge/bjled_bridge.py), which
// talks Bluetooth LE to the strip. SignalRGB plugins have no Bluetooth
// module, so the bridge does the BLE part; this file does discovery via the
// bridge and the render loop, following SignalRGB's network-device model
// (same pattern as the Tapo/Govee network add-ons).
// =============================================================================

var LightingMode    = "Canvas";
var forcedColor     = "0099ff";
var brightnessScale = "100";
var outputMode      = "Absolute";
var frameSkip       = "1";

const DEFAULT_HOST = "127.0.0.1";
const DEFAULT_PORT = 8765;

// ~5fps at SignalRGB's default 30fps tick. The strip is a single-colour
// (non-addressable) strip, so faster updates buy nothing.
let FRAME_SKIP = 6;

// LEDs registered on the strip channel. Absolute output mode divides by
// this fixed total, so uncovered/black LEDs lower the output proportionally.
const LED_COUNT = 30;

let frameCounter  = 0;
let requestPending = false;
let lastRGB = null;

// -- Device identity ----------------------------------------------------------

export function Name()      { return "BJ_LED (BLE Bridge)"; }
export function Publisher() { return "Community"; }
export function Version()   { return "0.1.0"; }
export function Type()      { return "network"; }

export function SubdeviceController() { return true; }

export function DefaultPosition() { return [0, 0]; }
export function DefaultScale()    { return 1.0; }

export function Size() { return [1, 1]; }

// -- Discovery service (talks to the bridge) ----------------------------------

export function DiscoveryService() {
    const disc = this;
    let host = DEFAULT_HOST;
    let port = DEFAULT_PORT;

    this.IconUrl = "";
    disc.host = host;
    disc.port = port;

    this.Initialize = function() {
        const savedHost = service.getSetting("bjledBridge", "host");
        const savedPort = service.getSetting("bjledBridge", "port");
        if (savedHost) host = savedHost;
        if (savedPort) port = parseInt(savedPort) || port;
        disc.host = host;
        disc.port = port;
        service.log("[BJ_LED] Bridge @ " + host + ":" + port);
        fetchDevices();
    };

    // Called periodically by SignalRGB — announce any pending controllers.
    this.Update = function() {
        for (const cont of service.controllers) {
            const bridge = cont.obj;
            if (!bridge.announced) {
                bridge.announced = true;
                service.log("[BJ_LED] Announcing: " + bridge.name);
                service.announceController(bridge);
            }
        }
    };

    this.Discovered = function(value) {
        if (service.getController(value.id) === undefined) {
            service.addController(new BJLEDController(value));
        }
    };

    // Called from QML (Apply button) to update/persist bridge settings.
    this.setServerConfig = function(newHost, newPort) {
        host = newHost || host;
        port = parseInt(newPort) || port;
        service.saveSetting("bjledBridge", "host", String(host));
        service.saveSetting("bjledBridge", "port", String(port));
        disc.host = host;
        disc.port = port;
        for (const cont of service.controllers) {
            service.removeController(cont);
        }
        fetchDevices();
    };

    // Called from QML (Rescan button).
    this.rescan = function() {
        service.log("[BJ_LED] Rescanning via bridge " + host + ":" + port);
        fetchDevices();
    };

    function fetchDevices() {
        const xhr = new XMLHttpRequest();
        // 20s: BJ_LED_M advertises very infrequently at range (the bridge
        // also returns recently-seen strips from its cache).
        xhr.open("GET", "http://" + host + ":" + port + "/devices?timeout=20", true);
        xhr.onreadystatechange = function() {
            if (xhr.readyState !== 4) return;
            if (xhr.status === 200) {
                const devices = JSON.parse(xhr.responseText);
                service.log("[BJ_LED] Found " + devices.length + " BJ_LED device(s)");
                for (const dev of devices) {
                    service.log("[BJ_LED] Device: " + dev.name + " @ " + dev.address);
                    disc.Discovered({
                        id:         dev.address,
                        name:       (dev.name || "BJ_LED_M") + " – " + dev.address,
                        address:    dev.address,
                        deviceName: dev.name,
                        ip:         host,
                        port:       port,
                    });
                }
            } else {
                service.log("[BJ_LED] /devices → HTTP " + xhr.status +
                            " — is bjled_bridge.py running? Body: " + xhr.responseText);
            }
        };
        xhr.send();
    }
}

// Holds per-device state. Passed to each device instance as `controller`.
class BJLEDController {
    constructor(value) {
        this.id         = value.id;
        this.name       = value.name;
        this.address    = value.address;
        this.deviceName = value.deviceName;
        this.ip         = value.ip;
        this.port       = value.port;
        this.announced  = false;
        service.log("[BJ_LED] Controller ready: " + this.name);
    }
}

export function ControllableParameters() {
    return [
        {
            property: "LightingMode",
            group:    "lighting",
            label:    "Lighting Mode",
            type:     "combobox",
            values:   ["Canvas", "Forced"],
            default:  "Canvas"
        },
        {
            property: "forcedColor",
            group:    "lighting",
            label:    "Forced Color",
            type:     "color",
            default:  "0099ff"
        },
        {
            property: "brightnessScale",
            group:    "lighting",
            label:    "Brightness (%)",
            type:     "number",
            min:      "1",
            max:      "100",
            step:     "1",
            default:  "100"
        },
        {
            property: "outputMode",
            group:    "lighting",
            label:    "Output Mode",
            type:     "combobox",
            values:   ["Absolute", "Normalized"],
            default:  "Absolute"
        },
        {
            property: "frameSkip",
            group:    "lighting",
            label:    "Frame Skip (lower = faster updates)",
            type:     "number",
            min:      "1",
            max:      "6",
            step:     "1",
            default:  "1"
        }
    ];
}

// -- Lifecycle ----------------------------------------------------------------

export function Initialize() {
    device.setName(controller.name);
    // Single-colour strip: register 30 LEDs so it gets a sensible canvas
    // footprint for colour sampling. The hardware only shows one colour.
    device.addChannel("Strip", LED_COUNT);
    device.log("[BJ_LED] Initialised: " + controller.address);
}

export function Render() {
    frameCounter++;
    const skip = Math.max(1, parseInt(frameSkip) || FRAME_SKIP);
    if (frameCounter < skip) return;
    frameCounter = 0;
    if (requestPending) return;

    let r, g, b;
    if (LightingMode === "Forced") {
        [r, g, b] = hexToRgb(forcedColor);
    } else {
        [r, g, b] = averageCanvas();
    }

    // Absolute (default): output is coverage-proportional — half the
    // strip covered by full red gives 50% red, not full red.
    // Normalized: rescale so the strongest channel hits 255 (hue at
    // full brightness regardless of coverage).
    if (outputMode === "Normalized") {
        const peak = Math.max(r, g, b);
        if (peak > 0) {
            const boost = 255 / peak;
            r *= boost; g *= boost; b *= boost;
        }
    }

    // The strip has no brightness command — brightness is baked into RGB.
    const scale = parseInt(brightnessScale) / 100;
    r = Math.round(r * scale); g = Math.round(g * scale); b = Math.round(b * scale);

    const key = r + "," + g + "," + b;
    if (key === lastRGB) return;
    lastRGB = key;

    // Only exact black is no-signal/off. Level 1 is the dimmest lit
    // step (bridge sends it as minimum brightness), so the lowest
    // intensities stay faintly lit and never seem off. (0,0,3)
    // nightlight is unaffected.
    if (r === 0 && g === 0 && b === 0) {
        sendPower(false);
        return;
    }
    sendColor(r, g, b);
}

export function Shutdown() {
    lastRGB = null;
    sendPower(false);
}

// -- Bridge calls -------------------------------------------------------------

function bridgePost(path, bodyObj, callback) {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "http://" + controller.ip + ":" + controller.port + path, true);
    xhr.setRequestHeader("Content-Type", "application/json");
    xhr.onreadystatechange = function() {
        if (xhr.readyState === 4 && callback) callback(xhr.status, xhr.responseText);
    };
    xhr.send(JSON.stringify(bodyObj));
}

function sendColor(r, g, b) {
    requestPending = true;
    bridgePost("/color", { address: controller.address, r: r, g: g, b: b }, (status) => {
        requestPending = false;
        if (status !== 200) {
            device.log("[BJ_LED] /color → HTTP " + status + " (bridge down? strip off?)");
            lastRGB = null; // retry next frame
        }
    });
}

function sendPower(on) {
    requestPending = true;
    bridgePost("/power", { address: controller.address, on: on }, () => {
        requestPending = false;
    });
}

// -- Canvas / colour helpers --------------------------------------------------

function averageCanvas() {
    const colors = device.channel("Strip").getColors("Inline"); // [R,G,B, R,G,B, ...]
    if (!colors || colors.length === 0) return [0, 0, 0];
    // Absolute coverage: divide by the full registered LED count, so
    // black/uncovered LEDs (or any short return) count as zero output.
    const count = LED_COUNT;
    let rSum = 0, gSum = 0, bSum = 0;
    for (let i = 0; i + 2 < colors.length; i += 3) {
        rSum += colors[i]; gSum += colors[i + 1]; bSum += colors[i + 2];
    }
    return [Math.round(rSum / count), Math.round(gSum / count), Math.round(bSum / count)];
}

function hexToRgb(hex) {
    const n = parseInt(String(hex).replace("#", ""), 16);
    return [(n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff];
}
