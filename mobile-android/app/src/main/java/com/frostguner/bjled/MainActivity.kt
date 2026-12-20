package com.frostguner.bjled

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    companion object {
        // BJ_LED_M write characteristic (service 0000ee00-...)
        private val CHAR_UUID: UUID = UUID.fromString("0000ee01-0000-1000-8000-00805f9b34fb")
        private const val PERMISSION_REQUEST = 42
        private const val SCAN_TIMEOUT_MS = 15_000L
    }

    private val handler = Handler(Looper.getMainLooper())

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var controlChar: BluetoothGattCharacteristic? = null
    private var connectedAddress: String? = null
    private var powerOn = false
    private var strobeOn = false
    private var lastSendMs = 0L
    private var connectedDeviceName: String? = null
    private val foundDevices = mutableListOf<Pair<String, String>>()
    private val foundDeviceMap = mutableMapOf<String, BluetoothDevice>()
    @Volatile private var bridgeRunning = false

    private lateinit var statusText: TextView
    private lateinit var deviceList: LinearLayout
    private lateinit var scanButton: Button
    private lateinit var powerButton: Button
    private lateinit var strobeButton: Button
    private lateinit var preview: View
    private lateinit var hexLabel: TextView
    private lateinit var redSeek: SeekBar
    private lateinit var greenSeek: SeekBar
    private lateinit var blueSeek: SeekBar
    private lateinit var brightnessSeek: SeekBar
    private lateinit var bridgeUrlEdit: EditText
    private lateinit var bridgeStatus: TextView

    private val foundAddresses = mutableSetOf<String>()

    private val stopScanRunnable = Runnable { stopScan() }

    private val strobeRunnable = object : Runnable {
        override fun run() {
            if (!strobeOn) return
            sendColorRaw(Random.nextInt(256), Random.nextInt(256), Random.nextInt(256))
            handler.postDelayed(this, 120)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: result.scanRecord?.deviceName ?: return
            if (!name.uppercase().startsWith("BJ_LED")) return
            if (!foundAddresses.add(device.address)) return
            synchronized(foundDevices) {
                foundDevices.add(name to device.address)
                foundDeviceMap[device.address] = device
            }
            runOnUiThread {
                val btn = Button(this@MainActivity)
                btn.text = "$name\n${device.address}"
                btn.setOnClickListener { connectTo(device) }
                deviceList.addView(btn)
                setStatus("Found $name — tap to connect")
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(0, it) }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                scanning = false
                scanButton.text = "Scan for BJ_LED_M"
                setStatus("Scan failed (error $errorCode)")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    runOnUiThread { setStatus("Connected — discovering services…") }
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    controlChar = null
                    connectedAddress = null
                    connectedDeviceName = null
                    powerOn = false
                    stopStrobe()
                    runOnUiThread {
                        setStatus("Disconnected")
                        updatePowerButton()
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread { setStatus("Service discovery failed ($status)") }
                return
            }
            val char = g.services.flatMap { it.characteristics }
                .firstOrNull { it.uuid == CHAR_UUID }
            if (char == null) {
                runOnUiThread { setStatus("BJ control characteristic not found on this device") }
                return
            }
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            controlChar = char
            connectedAddress = g.device.address
            connectedDeviceName = g.device.name
            runOnUiThread {
                setStatus("Connected to ${g.device.name ?: g.device.address} — ready")
                sendPower(true)
                sendColorRaw(redSeek.progress, greenSeek.progress, blueSeek.progress)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = manager?.adapter
        scanner = bluetoothAdapter?.bluetoothLeScanner
        buildUi()
        startBridgeSync()
        if (bluetoothAdapter == null) {
            setStatus("Bluetooth is not available on this phone")
            scanButton.isEnabled = false
        }
    }

    override fun onDestroy() {
        bridgeRunning = false
        stopStrobe()
        stopScan()
        disconnect()
        super.onDestroy()
    }

    // ---------- UI ----------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        val title = TextView(this).apply {
            text = "BJ LED Control"
            textSize = 24f
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            text = "Not connected — scan for your strip"
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(8), 0, dp(12))
        }
        root.addView(statusText)

        scanButton = Button(this).apply {
            text = "Scan for BJ_LED_M"
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        root.addView(scanButton)

        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)

        powerButton = Button(this).apply {
            text = "Power"
            setOnClickListener { sendPower(!powerOn) }
        }
        root.addView(powerButton)
        updatePowerButton()

        preview = View(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(preview, LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(12) })

        hexLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(hexLabel)

        redSeek = addSlider(root, "Red", 255) { updatePreviewAndSend() }
        greenSeek = addSlider(root, "Green", 0) { updatePreviewAndSend() }
        blueSeek = addSlider(root, "Blue", 0) { updatePreviewAndSend() }
        brightnessSeek = addSlider(root, "Brightness %", 100) { updatePreviewAndSend() }
        (brightnessSeek.max as Int).let { brightnessSeek.max = 100 }

        val presetsLabel = TextView(this).apply {
            text = "Presets"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(presetsLabel)

        val presets = listOf(
            "Red" to Color.RED, "Orange" to Color.rgb(255, 128, 0),
            "Yellow" to Color.YELLOW, "Green" to Color.GREEN,
            "Cyan" to Color.CYAN, "Blue" to Color.BLUE,
            "Purple" to Color.rgb(128, 0, 255), "Pink" to Color.rgb(255, 128, 255),
            "White" to Color.WHITE, "Warm" to Color.rgb(255, 180, 100)
        )
        var row: LinearLayout? = null
        presets.forEachIndexed { index, (name, color) ->
            if (index % 4 == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                root.addView(row)
            }
            val btn = Button(this).apply {
                text = name
                setBackgroundColor(color)
                setTextColor(if (name == "White" || name == "Yellow" || name == "Warm") Color.BLACK else Color.WHITE)
                textSize = 12f
                setOnClickListener {
                    redSeek.progress = Color.red(color)
                    greenSeek.progress = Color.green(color)
                    blueSeek.progress = Color.blue(color)
                    updatePreviewAndSend(force = true)
                }
            }
            row?.addView(btn, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }

        strobeButton = Button(this).apply {
            text = "Strobe: Off"
            setOnClickListener { toggleStrobe() }
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(strobeButton)

        val bridgeLabel = TextView(this).apply {
            text = "PC Bridge (live control from PC)"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(6))
        }
        root.addView(bridgeLabel)

        bridgeUrlEdit = EditText(this).apply {
            setText(
                getSharedPreferences("bjled", MODE_PRIVATE)
                    .getString("bridge_url", "http://10.0.0.67:8765") ?: "http://10.0.0.67:8765"
            )
            setSingleLine(true)
            textSize = 14f
        }
        root.addView(bridgeUrlEdit)

        val saveBridge = Button(this).apply {
            text = "Save Bridge URL"
            setOnClickListener {
                getSharedPreferences("bjled", MODE_PRIVATE).edit()
                    .putString("bridge_url", bridgeUrlEdit.text.toString().trim())
                    .apply()
                Toast.makeText(this@MainActivity, "Bridge URL saved", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(saveBridge)

        bridgeStatus = TextView(this).apply {
            text = "Bridge: starting…"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(bridgeStatus)

        val hint = TextView(this).apply {
            text = "Phone must be within Bluetooth range of the strip. Keep this app in the foreground while using strobe."
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(hint)

        updatePreviewAndSend(force = false)

        val scroll = ScrollView(this)
        scroll.addView(root)
        scroll.setBackgroundColor(Color.rgb(24, 24, 28))
        setContentView(scroll)
    }

    private fun addSlider(
        parent: LinearLayout,
        label: String,
        initial: Int,
        onChanged: () -> Unit
    ): SeekBar {
        val labelView = TextView(this).apply {
            text = "$label: $initial"
            setTextColor(Color.LTGRAY)
            textSize = 14f
        }
        parent.addView(labelView)
        val seek = SeekBar(this).apply {
            max = if (label == "Brightness %") 100 else 255
            progress = initial
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    labelView.text = "$label: $value"
                    if (fromUser) onChanged()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        parent.addView(seek)
        return seek
    }

    private fun setStatus(text: String) {
        statusText.text = text
    }

    private fun updatePowerButton() {
        powerButton.text = if (powerOn) "Power: ON — tap to turn off" else "Power: OFF — tap to turn on"
    }

    private fun updatePreviewAndSend(force: Boolean = false) {
        val r = redSeek.progress
        val g = greenSeek.progress
        val b = blueSeek.progress
        val scale = brightnessSeek.progress / 100f
        val sr = (r * scale).roundToInt()
        val sg = (g * scale).roundToInt()
        val sb = (b * scale).roundToInt()
        preview.setBackgroundColor(Color.rgb(sr, sg, sb))
        hexLabel.text = "RGB($r, $g, $b) @ ${brightnessSeek.progress}%  →  sent ($sr, $sg, $sb)"
        if (!force) {
            val now = System.currentTimeMillis()
            if (now - lastSendMs < 45) return
            lastSendMs = now
        }
        sendColorRaw(r, g, b)
    }

    // ---------- BLE ----------

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasPermissions(): Boolean =
        requiredPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startScan() {
        if (!hasPermissions()) {
            requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            setStatus("Grant Bluetooth/nearby-devices permission, then tap Scan again")
            return
        }
        val leScanner = scanner ?: run {
            setStatus("Bluetooth scanner unavailable")
            return
        }
        foundAddresses.clear()
        deviceList.removeAllViews()
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            leScanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            setStatus("Permission denied for scanning: ${e.message}")
            return
        }
        scanning = true
        scanButton.text = "Stop scan"
        setStatus("Scanning for BJ_LED_M… (keep the strip powered and nearby)")
        handler.postDelayed(stopScanRunnable, SCAN_TIMEOUT_MS)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacks(stopScanRunnable)
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            // permission revoked mid-scan; nothing to do
        }
        scanButton.text = "Scan for BJ_LED_M"
        if (foundAddresses.isEmpty()) setStatus("No BJ_LED_M found — make sure the strip is on and nearby, then scan again")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                setStatus("Permission granted — tap Scan")
            } else {
                setStatus("Bluetooth permission denied — feature unavailable")
            }
        }
    }

    private fun connectTo(device: BluetoothDevice) {
        stopScan()
        disconnect()
        if (!hasPermissions()) {
            requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            return
        }
        setStatus("Connecting to ${device.name ?: device.address}…")
        try {
            @Suppress("DEPRECATION")
            gatt = device.connectGatt(this, false, gattCallback)
        } catch (e: SecurityException) {
            setStatus("Permission denied: ${e.message}")
        }
    }

    private fun disconnect() {
        stopStrobe()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            // already gone
        }
        gatt = null
        controlChar = null
        connectedAddress = null
        powerOn = false
    }

    private fun writeBytes(bytes: ByteArray): Boolean {
        val g = gatt ?: return false
        val char = controlChar ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                val result = g.writeCharacteristic(char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                result == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = bytes
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                g.writeCharacteristic(char)
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun sendPower(on: Boolean) {
        if (controlChar == null) {
            Toast.makeText(this, "Not connected", Toast.LENGTH_SHORT).show()
            return
        }
        if (writeBytes(byteArrayOf(0x69.toByte(), 0x96.toByte(), 0x02, 0x01, if (on) 0x01 else 0x00))) {
            powerOn = on
            updatePowerButton()
            setStatus(if (on) "Power ON sent" else "Power OFF sent")
        }
    }

    private fun sendColorRaw(r: Int, g: Int, b: Int) {
        if (controlChar == null || !powerOn) return
        val scale = brightnessSeek.progress / 100f
        val sr = (r * scale).roundToInt().coerceIn(0, 255)
        val sg = (g * scale).roundToInt().coerceIn(0, 255)
        val sb = (b * scale).roundToInt().coerceIn(0, 255)
        writeBytes(byteArrayOf(0x69.toByte(), 0x96.toByte(), 0x05, 0x02, sr.toByte(), sg.toByte(), sb.toByte()))
    }

    private fun toggleStrobe() {
        if (strobeOn) {
            stopStrobe()
        } else {
            if (controlChar == null) {
                Toast.makeText(this, "Connect to the strip first", Toast.LENGTH_SHORT).show()
                return
            }
            strobeOn = true
            strobeButton.text = "Strobe: On — tap to stop"
            handler.post(strobeRunnable)
        }
    }

    private fun stopStrobe() {
        strobeOn = false
        handler.removeCallbacks(strobeRunnable)
        if (::strobeButton.isInitialized) strobeButton.text = "Strobe: Off"
    }

    // ---------- PC bridge live control ----------

    private fun bridgeBaseUrl(): String {
        val saved = getSharedPreferences("bjled", MODE_PRIVATE)
            .getString("bridge_url", "http://10.0.0.67:8765") ?: "http://10.0.0.67:8765"
        return saved.trim().trimEnd('/')
    }

    private fun httpJson(method: String, urlStr: String, body: JSONObject?): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 5000
                requestMethod = method
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
            }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            try {
                JSONObject(text)
            } catch (e: Exception) {
                null
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun currentStateJson(): JSONObject {
        val o = JSONObject()
        o.put("connected", controlChar != null && gatt != null)
        connectedAddress?.let { o.put("address", it) }
        connectedDeviceName?.let { o.put("name", it) }
        o.put("power", powerOn)
        o.put(
            "color",
            JSONObject()
                .put("r", redSeek.progress)
                .put("g", greenSeek.progress)
                .put("b", blueSeek.progress)
        )
        o.put("brightness", brightnessSeek.progress)
        o.put("strobe", strobeOn)
        o.put("scanning", scanning)
        val devs = JSONArray()
        synchronized(foundDevices) {
            for ((name, addr) in foundDevices) {
                devs.put(JSONObject().put("name", name).put("address", addr))
            }
        }
        o.put("devices", devs)
        o.put("appVersion", "1.1")
        return o
    }

    private fun startBridgeSync() {
        if (bridgeRunning) return
        bridgeRunning = true
        Thread {
            while (bridgeRunning) {
                val base = bridgeBaseUrl()
                val stateResp = httpJson("POST", "$base/app/state", currentStateJson())
                if (stateResp == null) {
                    runOnUiThread {
                        bridgeStatus.text =
                            "Bridge unreachable: $base (is the PC bridge running? same Wi-Fi?)"
                    }
                } else {
                    runOnUiThread { bridgeStatus.text = "Bridge connected: $base" }
                    val resp = httpJson("GET", "$base/app/next-command", null)
                    val cmd = resp?.optJSONObject("command")
                    if (cmd != null) executeCommand(cmd)
                }
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "bridge-sync"
        }.start()
    }

    private fun executeCommand(cmd: JSONObject) {
        val id = cmd.optInt("id", -1)
        val action = cmd.optString("action")
        var ok = false
        var err = ""
        val latch = CountDownLatch(1)
        runOnUiThread {
            try {
                when (action) {
                    "scan" -> startScan()
                    "connect" -> {
                        val addr = cmd.optString("address")
                        val dev = foundDeviceMap[addr] ?: try {
                            bluetoothAdapter?.getRemoteDevice(addr)
                        } catch (e: Exception) {
                            null
                        }
                        if (dev == null) err = "device not found: $addr" else connectTo(dev)
                    }
                    "disconnect" -> disconnect()
                    "power" -> {
                        if (controlChar == null) err = "not connected" else sendPower(cmd.optBoolean("on", true))
                    }
                    "color" -> {
                        redSeek.progress = cmd.optInt("r", 0)
                        greenSeek.progress = cmd.optInt("g", 0)
                        blueSeek.progress = cmd.optInt("b", 0)
                        updatePreviewAndSend(force = true)
                        if (controlChar == null) err = "not connected"
                    }
                    "brightness" -> {
                        brightnessSeek.progress = cmd.optInt("percent", cmd.optInt("value", 100))
                        updatePreviewAndSend(force = true)
                    }
                    "strobe" -> {
                        val on = cmd.optBoolean("on", true)
                        if (on && !strobeOn) toggleStrobe()
                        if (!on && strobeOn) stopStrobe()
                        if (on && controlChar == null) err = "not connected"
                    }
                    else -> err = "unknown action: $action"
                }
                ok = err.isEmpty()
            } catch (e: Exception) {
                err = e.message ?: e.toString()
            } finally {
                latch.countDown()
            }
        }
        latch.await(8, TimeUnit.SECONDS)
        val result = JSONObject()
        result.put("id", id)
        result.put("ok", ok)
        result.put("error", err)
        result.put("state", currentStateJson())
        httpJson("POST", "${bridgeBaseUrl()}/app/command-result", result)
        runOnUiThread {
            bridgeStatus.text = "Last PC command: $action -> ${if (ok) "ok" else err}"
        }
    }
}
