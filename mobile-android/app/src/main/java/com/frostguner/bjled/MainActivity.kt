package com.frostguner.bjled

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirm != null) context.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS ->
                Toast.makeText(context, "BJ LED Control updated", Toast.LENGTH_LONG).show()
            else ->
                Toast.makeText(
                    context,
                    "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
                    Toast.LENGTH_LONG
                ).show()
        }
    }
}

class MainActivity : Activity() {

    companion object {
        // BJ_LED_M write characteristic (service 0000ee00-...)
        private val CHAR_UUID: UUID = UUID.fromString("0000ee01-0000-1000-8000-00805f9b34fb")
        private const val PERMISSION_REQUEST = 42
        private const val AUDIO_PERMISSION_REQUEST = 43
        private const val PHONE_AUDIO_CAPTURE_REQUEST = 9900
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
    private var nightlightOn = false
    private var applyingNightlight = false
    private var nightlightPrevR = 255
    private var nightlightPrevG = 0
    private var nightlightPrevB = 0
    private var nightlightPrevBrightness = 100
    private var connectedDeviceName: String? = null
    private val foundDevices = mutableListOf<Pair<String, String>>()
    private val foundDeviceMap = mutableMapOf<String, BluetoothDevice>()
    @Volatile private var bridgeRunning = false

    // Smoothness test state
    private var smoothOn = false
    private var smoothFps = 30
    private var smoothSent = 0
    private var smoothDropped = 0
    private var smoothStartNs = 0L
    private var smoothNextNs = 0L
    private var smoothLastStatsMs = 0L

    // Music reactive state
    @Volatile private var musicOn = false
    private var musicMode = "Band RGB"
    private val musicModes = listOf("Band RGB", "Pulse", "Rainbow Beat")
    @Volatile private var musicBass = 0.0
    @Volatile private var musicMid = 0.0
    @Volatile private var musicTreble = 0.0
    private var musicHue = 0.0
    private var audioRecord: AudioRecord? = null
    private var musicThread: Thread? = null
    private var playbackConfig: AudioPlaybackCaptureConfiguration? = null
    private var mediaProjection: MediaProjection? = null
    private val modeTabButtons = mutableListOf<Button>()

    private lateinit var statusText: TextView
    private lateinit var connBadge: TextView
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
    private lateinit var smoothButton: Button
    private lateinit var smoothStats: TextView
    private lateinit var musicButton: Button
    private lateinit var musicStats: TextView
    private lateinit var sensitivitySeek: SeekBar
    private lateinit var updateButton: Button
    private lateinit var nightlightButton: Button
    private var autoPromptedForVersion = 0L

    private val foundAddresses = mutableSetOf<String>()

    private val stopScanRunnable = Runnable { stopScan() }

    private val strobeRunnable = object : Runnable {
        override fun run() {
            if (!strobeOn) return
            sendColorRaw(Random.nextInt(256), Random.nextInt(256), Random.nextInt(256))
            handler.postDelayed(this, 120)
        }
    }

    private val smoothRunnable = object : Runnable {
        override fun run() {
            if (!smoothOn) return
            val now = System.nanoTime()
            val elapsedSec = (now - smoothStartNs) / 1e9
            val hue = (elapsedSec / 6.0) % 1.0
            val colorInt = Color.HSVToColor(floatArrayOf((hue * 360).toFloat(), 1f, 1f))
            val r = Color.red(colorInt)
            val g = Color.green(colorInt)
            val b = Color.blue(colorInt)
            sendColorRaw(r, g, b)
            updatePreview(r, g, b)
            smoothSent++
            val intervalNs = (1e9 / smoothFps).toLong()
            smoothNextNs += intervalNs
            val delayNs = smoothNextNs - System.nanoTime()
            val nowMs = System.currentTimeMillis()
            if (nowMs - smoothLastStatsMs > 500) {
                smoothLastStatsMs = nowMs
                val achieved = if (elapsedSec > 0) smoothSent / elapsedSec else 0.0
                smoothStats.text =
                    "sent $smoothSent frames, dropped $smoothDropped, achieved ${"%.1f".format(achieved)} fps (target $smoothFps)"
            }
            if (delayNs < 0) {
                smoothDropped++
                smoothNextNs = System.nanoTime() + intervalNs
                handler.post(this)
            } else {
                handler.postDelayed(this, (delayNs / 1_000_000).coerceAtLeast(1))
            }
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
                    runOnUiThread {
                        setStatus("Connected — discovering services…")
                        updateConnBadge()
                    }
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
                        updateConnBadge()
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
                if (getSharedPreferences("bjled", MODE_PRIVATE).getBoolean("nightlight", false)) {
                    nightlightOn = false
                    setNightlight(true)
                } else {
                    sendColorRaw(redSeek.progress, greenSeek.progress, blueSeek.progress)
                }
                updateConnBadge()
            }
            saveLastDevice(g.device.address)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(BluetoothManager::class.java)
        bluetoothAdapter = manager?.adapter
        scanner = bluetoothAdapter?.bluetoothLeScanner
        buildUi()
        startBridgeSync()
        tryAutoConnect()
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

    private fun roundedBg(colorInt: Int, radiusDp: Int = 12, strokeColor: Int? = null): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(colorInt)
        if (strokeColor != null) d.setStroke(dp(1), strokeColor)
        return d
    }

    private fun cardBg(colorInt: Int, radiusDp: Int = 12, strokeColor: Int = Color.rgb(60, 66, 80)): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(colorInt)
        d.setStroke(dp(1), strokeColor)
        return d
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        val title = TextView(this).apply {
            text = "BJ LED Control"
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            text = "Not connected — scan for your strip"
            textSize = 15f
            setTextColor(Color.LTGRAY)
            background = cardBg(Color.rgb(28, 32, 42))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        root.addView(statusText)

        connBadge = TextView(this).apply {
            text = "Connection: ○ Disconnected"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            background = cardBg(Color.rgb(28, 32, 42))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        root.addView(connBadge)

        val hint = TextView(this).apply {
            text = "Phone must be within Bluetooth range of the strip. Keep this app in the foreground while using strobe."
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(0, dp(12), 0, 0)
        }
        root.addView(hint)

        // Tab containers: Control / Smoothness / Music / Bridge
        val tabControl = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabSmooth = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabMusic = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabBridge = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val content = FrameLayout(this)
        content.addView(tabControl)
        content.addView(tabSmooth)
        content.addView(tabMusic)
        content.addView(tabBridge)
        tabControl.visibility = View.VISIBLE
        tabSmooth.visibility = View.GONE
        tabMusic.visibility = View.GONE
        tabBridge.visibility = View.GONE
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { height = 0 })

        // Bottom tab bar
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabTitles = listOf("Control", "Smoothness", "Music", "Bridge")
        val tabButtons = mutableListOf<Button>()
        tabTitles.forEachIndexed { idx, t ->
            val b = Button(this).apply {
                text = t
                background = roundedBg(if (idx == 0) Color.rgb(15, 118, 110) else Color.rgb(51, 65, 85), 12)
                setTextColor(Color.WHITE)
                minHeight = dp(48)
                setOnClickListener {
                    tabButtons.forEachIndexed { i, bb ->
                        bb.background = roundedBg(
                            if (i == idx) Color.rgb(15, 118, 110) else Color.rgb(51, 65, 85),
                            12
                        )
                    }
                    tabControl.visibility = if (idx == 0) View.VISIBLE else View.GONE
                    tabSmooth.visibility = if (idx == 1) View.VISIBLE else View.GONE
                    tabMusic.visibility = if (idx == 2) View.VISIBLE else View.GONE
                    tabBridge.visibility = if (idx == 3) View.VISIBLE else View.GONE
                }
            }
            tabBar.addView(b)
            tabButtons.add(b)
        }
        root.addView(tabBar)

        // ---- Control tab ----
        scanButton = Button(this).apply {
            text = "Scan for BJ_LED_M"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        tabControl.addView(scanButton)

        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tabControl.addView(deviceList)

        powerButton = Button(this).apply {
            text = "Power"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { sendPower(!powerOn) }
        }
        tabControl.addView(powerButton)
        updatePowerButton()

        preview = View(this).apply {
            background = roundedBg(Color.rgb(15, 20, 28), 16, Color.rgb(60, 66, 80))
        }
        tabControl.addView(preview, LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(12) })

        hexLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(6), 0, dp(6))
        }
        tabControl.addView(hexLabel)

        redSeek = addSlider(tabControl, "Red", 255) { updatePreviewAndSend() }
        greenSeek = addSlider(tabControl, "Green", 0) { updatePreviewAndSend() }
        blueSeek = addSlider(tabControl, "Blue", 0) { updatePreviewAndSend() }
        brightnessSeek = addSlider(tabControl, "Brightness %", 100) { updatePreviewAndSend() }
        (brightnessSeek.max as Int).let { brightnessSeek.max = 100 }

        val presetsLabel = TextView(this).apply {
            text = "Presets"
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(6))
        }
        tabControl.addView(presetsLabel)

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
                tabControl.addView(row)
            }
            val btn = Button(this).apply {
                text = name
                background = roundedBg(color, 10)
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
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { toggleStrobe() }
            setPadding(0, dp(8), 0, 0)
        }
        tabControl.addView(strobeButton)

        nightlightButton = Button(this).apply {
            text = "Nightlight: Off (blue, 1%)"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { setNightlight(!nightlightOn) }
        }
        tabControl.addView(nightlightButton)
        nightlightOn = getSharedPreferences("bjled", MODE_PRIVATE).getBoolean("nightlight", false)
        updateNightlightButton()

        // ---- Smoothness tab ----
        val labLabel = TextView(this).apply {
            text = "Smoothness + Music Lab"
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(6))
        }
        tabSmooth.addView(labLabel)

        val fpsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabSmooth.addView(fpsRow)
        listOf(10, 20, 30, 60).forEach { fps ->
            val b = Button(this).apply {
                text = "$fps fps"
                textSize = 12f
                setOnClickListener {
                    smoothFps = fps
                    setStatus("Smooth test target: $fps fps")
                }
            }
            fpsRow.addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }

        smoothButton = Button(this).apply {
            text = "Smooth Rainbow: Off"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { toggleSmooth() }
        }
        tabSmooth.addView(smoothButton)

        smoothStats = TextView(this).apply {
            text = "Smooth test idle. Pick fps, tap Smooth Rainbow, watch the strip gradient."
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        tabSmooth.addView(smoothStats)

        // ---- Music tab ----
        sensitivitySeek = addSlider(tabMusic, "Music Sensitivity %", 100) {
            // value read live by the music thread via the seek bar itself
        }

        // Mode tabs (Band RGB / Pulse / Rainbow Beat)
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabMusic.addView(modeRow)
        modeTabButtons.clear()
        musicModes.forEachIndexed { idx, m ->
            val b = Button(this).apply {
                text = m
                val selected = (musicMode == m)
                background = roundedBg(if (selected) Color.rgb(15, 118, 110) else Color.rgb(51, 65, 85), 12)
                setTextColor(Color.WHITE)
                setOnClickListener { musicMode = m; updateModeTabs() }
            }
            modeRow.addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
            modeTabButtons.add(b)
        }
        updateModeTabs()

        musicButton = Button(this).apply {
            text = "Phone Audio: Off"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(52)
            setOnClickListener { toggleMusic() }
        }
        tabMusic.addView(musicButton)

        musicStats = TextView(this).apply {
            text = "Phone audio mode: play music on the phone (system audio), then tap Phone Audio to start"
            textSize = 13f
            setTextColor(Color.LTGRAY)
        }
        tabMusic.addView(musicStats)

        // ---- Bridge tab ----
        val bridgeLabel = TextView(this).apply {
            text = "PC Bridge (live control from PC)"
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(6))
        }
        tabBridge.addView(bridgeLabel)

        // Group the bridge controls in a card so they are not a flat stack.
        val bridgeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Color.rgb(28, 32, 42))
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        tabBridge.addView(bridgeCard)

        bridgeUrlEdit = EditText(this).apply {
            setText(
                getSharedPreferences("bjled", MODE_PRIVATE)
                    .getString("bridge_url", "http://10.0.0.67:8765") ?: "http://10.0.0.67:8765"
            )
            setSingleLine(true)
            textSize = 14f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = cardBg(Color.rgb(24, 28, 36), 12, Color.rgb(60, 66, 80))
        }
        bridgeCard.addView(bridgeUrlEdit)

        val saveBridge = Button(this).apply {
            text = "Save Bridge URL"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(48)
            setOnClickListener {
                getSharedPreferences("bjled", MODE_PRIVATE).edit()
                    .putString("bridge_url", bridgeUrlEdit.text.toString().trim())
                    .apply()
                Toast.makeText(this@MainActivity, "Bridge URL saved", Toast.LENGTH_SHORT).show()
            }
        }
        bridgeCard.addView(saveBridge)

        bridgeStatus = TextView(this).apply {
            text = "Bridge: starting…"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(6), 0, 0)
        }
        bridgeCard.addView(bridgeStatus)

        updateButton = Button(this).apply {
            text = "Check for app update"
            background = roundedBg(Color.rgb(56, 189, 248), 12)
            setTextColor(Color.WHITE)
            minHeight = dp(48)
            setOnClickListener { Thread { checkForUpdate(manual = true) }.start() }
        }
        bridgeCard.addView(updateButton)

        updatePreviewAndSend(force = false)

        setContentView(root)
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
            val accent = when (label) {
                "Red" -> Color.rgb(248, 113, 113)
                "Green" -> Color.rgb(74, 222, 128)
                "Blue" -> Color.rgb(96, 165, 250)
                "Brightness %" -> Color.rgb(250, 204, 21)
                else -> Color.rgb(192, 132, 252)
            }
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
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

    private fun updateConnBadge() {
        val text = when {
            connectedAddress != null ->
                "Connection: ● Connected to ${connectedDeviceName ?: connectedAddress}"
            gatt != null -> "Connection: ● Connecting…"
            else -> "Connection: ○ Disconnected"
        }
        if (::connBadge.isInitialized) connBadge.text = text
    }

    private fun updateModeTabs() {
        val idx = musicModes.indexOf(musicMode).coerceIn(0, musicModes.size - 1)
        modeTabButtons.forEachIndexed { i, b ->
            b.text = musicModes[i]
            b.background = roundedBg(
                if (i == idx) Color.rgb(15, 118, 110) else Color.rgb(51, 65, 85),
                12
            )
        }
    }

    private fun saveLastDevice(address: String) {
        getSharedPreferences("bjled", MODE_PRIVATE).edit()
            .putString("last_device_address", address)
            .apply()
    }

    // Auto-connect: if the last used device address is known, connect to it
    // without requiring a manual scan.
    private fun tryAutoConnect() {
        val saved = getSharedPreferences("bjled", MODE_PRIVATE)
            .getString("last_device_address", null) ?: return
        if (bluetoothAdapter == null) return
        try {
            val dev = bluetoothAdapter?.getRemoteDevice(saved)
            if (dev != null) connectTo(dev)
        } catch (e: Exception) {
            // invalid saved address; fall back to manual scan
        }
    }

    private fun updatePowerButton() {
        powerButton.text = if (powerOn) "Power: ON — tap to turn off" else "Power: OFF — tap to turn on"
    }

    private fun updatePreviewAndSend(force: Boolean = false) {
        if (nightlightOn && !applyingNightlight) {
            // Manual/preset/remote colour change overrides nightlight.
            nightlightOn = false
            persistNightlight()
            updateNightlightButton()
        }
        val r = redSeek.progress
        val g = greenSeek.progress
        val b = blueSeek.progress
        val scale = brightnessSeek.progress / 100f
        val sr = (r * scale).roundToInt()
        val sg = (g * scale).roundToInt()
        val sb = (b * scale).roundToInt()
        preview.background = roundedBg(Color.rgb(sr, sg, sb), 16, Color.rgb(46, 52, 68))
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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PHONE_AUDIO_CAPTURE_REQUEST) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                try {
                    val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                    if (pm == null) {
                        setStatus("MediaProjection manager unavailable")
                        return
                    }
                    val projection = pm.getMediaProjection(resultCode, data)
                    val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .build()
                    playbackConfig = config
                    mediaProjection = projection
                    startMusicInternal()
                } catch (e: Exception) {
                    setStatus("Audio capture setup failed: ${e.message}")
                }
            } else {
                setStatus("Audio capture cancelled")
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
        stopSmooth()
        stopMusic()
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
        runOnUiThread { updateConnBadge() }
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

    // ----- Smoothness test -----

    private fun updatePreview(r: Int, g: Int, b: Int) {
        val scale = brightnessSeek.progress / 100f
        val sr = (r * scale).roundToInt().coerceIn(0, 255)
        val sg = (g * scale).roundToInt().coerceIn(0, 255)
        val sb = (b * scale).roundToInt().coerceIn(0, 255)
        preview.background = roundedBg(Color.rgb(sr, sg, sb), 16, Color.rgb(46, 52, 68))
        hexLabel.text = "RGB($r, $g, $b) @ ${brightnessSeek.progress}%  →  sent ($sr, $sg, $sb)"
    }

    private fun persistNightlight() {
        getSharedPreferences("bjled", MODE_PRIVATE).edit()
            .putBoolean("nightlight", nightlightOn).apply()
    }

    private fun updateNightlightButton() {
        if (::nightlightButton.isInitialized) {
            nightlightButton.text = if (nightlightOn) {
                "Nightlight: On (blue 1%) — tap to restore"
            } else {
                "Nightlight: Off (blue, 1%)"
            }
        }
    }

    private fun setNightlight(on: Boolean) {
        applyingNightlight = true
        try {
            if (on) {
                if (!nightlightOn) {
                    nightlightPrevR = redSeek.progress
                    nightlightPrevG = greenSeek.progress
                    nightlightPrevB = blueSeek.progress
                    nightlightPrevBrightness = brightnessSeek.progress
                }
                nightlightOn = true
                redSeek.progress = 0
                greenSeek.progress = 0
                blueSeek.progress = 255
                brightnessSeek.progress = 1
                if (controlChar != null && !powerOn) sendPower(true)
                updatePreviewAndSend(force = true)
            } else {
                nightlightOn = false
                redSeek.progress = nightlightPrevR
                greenSeek.progress = nightlightPrevG
                blueSeek.progress = nightlightPrevB
                brightnessSeek.progress = nightlightPrevBrightness
                updatePreviewAndSend(force = true)
            }
        } finally {
            applyingNightlight = false
        }
        persistNightlight()
        updateNightlightButton()
    }

    private fun toggleSmooth() {
        if (smoothOn) stopSmooth() else startSmooth()
    }

    private fun startSmooth() {
        if (controlChar == null) {
            Toast.makeText(this, "Connect to the strip first", Toast.LENGTH_SHORT).show()
            return
        }
        smoothOn = true
        smoothSent = 0
        smoothDropped = 0
        smoothStartNs = System.nanoTime()
        smoothNextNs = smoothStartNs
        smoothLastStatsMs = System.currentTimeMillis()
        smoothButton.text = "Smooth Rainbow: On (tap to stop)"
        smoothStats.text = "Running… target $smoothFps fps"
        handler.post(smoothRunnable)
    }

    private fun stopSmooth() {
        if (!smoothOn) return
        smoothOn = false
        handler.removeCallbacks(smoothRunnable)
        smoothButton.text = "Smooth Rainbow: Off"
        val durSec = (System.nanoTime() - smoothStartNs) / 1e9
        val achieved = if (durSec > 0) smoothSent / durSec else 0.0
        smoothStats.text =
            "Done: $smoothSent frames in ${"%.1f".format(durSec)}s = ${"%.1f".format(achieved)} fps achieved (target $smoothFps), dropped $smoothDropped"
    }

    // ----- Music reactive (phone mic) -----

    private fun toggleMusic() {
        if (musicOn) stopMusic() else startMusic()
    }

    private fun startMusic() {
        if (musicOn) return
        if (controlChar == null) {
            Toast.makeText(this, "Connect to the strip first", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            setStatus("Phone audio capture requires Android 10 (API 29)+")
            return
        }
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (pm == null) {
            setStatus("MediaProjection manager unavailable")
            return
        }
        // Launch the system projection picker; on result we build an
        // AudioRecord with an AudioPlaybackCaptureConfiguration.
        val intent = pm.createScreenCaptureIntent()
        startActivityForResult(intent, PHONE_AUDIO_CAPTURE_REQUEST)
    }

    private fun startMusicInternal() {
        if (musicOn) return
        musicOn = true
        musicHue = 0.0
        musicButton.text = "Phone Audio: On (tap to stop)"
        musicStats.text = "Listening… play system audio (phone audio) — play music on the phone"
        musicThread = Thread {
            val bufSize = 1024
            val rec = try {
                val config = playbackConfig
                    ?: throw Exception("phone audio capture config not ready")
                // Different devices support different sample rates for
                // playback capture; try the common ones until one works.
                var built: AudioRecord? = null
                for (rate in intArrayOf(44100, 16000, 8000)) {
                    try {
                        val audioFormat = AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                        built = AudioRecord.Builder()
                            .setAudioPlaybackCaptureConfig(config)
                            .setAudioFormat(audioFormat)
                            .setBufferSizeInBytes(bufSize * 2)
                            .build()
                        break
                    } catch (e: Exception) {
                        // unsupported rate for this capture config; try next
                    }
                }
                built
            } catch (e: Exception) {
                null
            }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                musicOn = false
                runOnUiThread {
                    musicButton.text = "Phone Audio: Off"
                    musicStats.text = "Phone audio capture could not be opened on this phone"
                }
                return@Thread
            }
            audioRecord = rec
            rec.startRecording()
            val samples = ShortArray(bufSize)
            var frame = 0
            var smoothBass = 0.0
            var smoothMid = 0.0
            var smoothTreble = 0.0
            while (musicOn) {
                val read = rec.read(samples, 0, bufSize)
                if (read <= 0) continue
                val mags = fftMagnitudes(samples, read)
                // FFT bin width ~43Hz at 44100/1024: bass 1..6, mid 6..46, treble 47..185
                fun bandLevel(from: Int, to: Int): Double {
                    var peak = 0.0
                    for (i in from..to) {
                        if (i < mags.size && mags[i] > peak) peak = mags[i]
                    }
                    return peak
                }
                val sens = sensitivitySeek.progress / 100.0
                val rawBass = (bandLevel(1, 6) * 8.0 * sens).coerceIn(0.0, 1.0)
                val rawMid = (bandLevel(6, 46) * 8.0 * sens).coerceIn(0.0, 1.0)
                val rawTreble = (bandLevel(47, 185) * 8.0 * sens).coerceIn(0.0, 1.0)
                smoothBass += if (rawBass > smoothBass) (rawBass - smoothBass) * 0.6 else (rawBass - smoothBass) * 0.15
                smoothMid += if (rawMid > smoothMid) (rawMid - smoothMid) * 0.6 else (rawMid - smoothMid) * 0.15
                smoothTreble += if (rawTreble > smoothTreble) (rawTreble - smoothTreble) * 0.6 else (rawTreble - smoothTreble) * 0.15
                musicBass = smoothBass
                musicMid = smoothMid
                musicTreble = smoothTreble
                frame++
                if (frame % 2 != 0) continue // ~21 sends/sec (each read is ~23ms)
                val (r, g, b) = when (musicMode) {
                    "Pulse" -> {
                        val level = 0.15 + smoothBass * 0.85
                        Triple(
                            (redSeek.progress * level).roundToInt(),
                            (greenSeek.progress * level).roundToInt(),
                            (blueSeek.progress * level).roundToInt()
                        )
                    }
                    "Rainbow Beat" -> {
                        musicHue = (musicHue + 0.003 + smoothBass * 0.02) % 1.0
                        val c = Color.HSVToColor(
                            floatArrayOf((musicHue * 360).toFloat(), 1f, (0.25 + smoothMid * 0.75).toFloat())
                        )
                        Triple(Color.red(c), Color.green(c), Color.blue(c))
                    }
                    else -> Triple(
                        (smoothBass * 255).roundToInt(),
                        (smoothMid * 255).roundToInt(),
                        (smoothTreble * 255).roundToInt()
                    )
                }
                sendColorRaw(r, g, b)
                if (frame % 10 == 0) {
                    runOnUiThread {
                        updatePreview(r, g, b)
                        musicStats.text =
                            "bass ${"%.2f".format(smoothBass)}  mid ${"%.2f".format(smoothMid)}  treble ${"%.2f".format(smoothTreble)}  mode=$musicMode"
                    }
                }
            }
            try {
                rec.stop()
            } catch (e: Exception) {
                // already stopped
            }
            rec.release()
            audioRecord = null
            playbackConfig = null
        }.apply {
            isDaemon = true
            name = "music-capture"
        }.also { it.start() }
    }

    private fun stopMusic() {
        musicOn = false
        try {
            audioRecord?.stop()
        } catch (e: Exception) {
            // already stopped
        }
        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            // already stopped
        }
        mediaProjection = null
        playbackConfig = null
        if (::musicButton.isInitialized) musicButton.text = "Phone Audio: Off"
        if (::musicStats.isInitialized) {
            musicStats.text = "Phone audio off. Bass/mid/treble were ${"%.2f".format(musicBass)}/${"%.2f".format(musicMid)}/${"%.2f".format(musicTreble)}"
        }
    }

    private fun fftMagnitudes(samples: ShortArray, count: Int): DoubleArray {
        val n = 1024
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until minOf(count, n)) {
            val window = 0.5 - 0.5 * cos(2.0 * Math.PI * i / (n - 1))
            re[i] = samples[i] / 32768.0 * window
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * Math.PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cwr = 1.0
                var cwi = 0.0
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * cwr - im[i + k + len / 2] * cwi
                    val vi = re[i + k + len / 2] * cwi + im[i + k + len / 2] * cwr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val nwr = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = nwr
                }
                i += len
            }
            len = len shl 1
        }
        return DoubleArray(n / 2) { sqrt(re[it] * re[it] + im[it] * im[it]) }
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
        o.put("nightlight", nightlightOn)
        o.put("strobe", strobeOn)
        o.put("scanning", scanning)
        o.put(
            "smooth",
            JSONObject()
                .put("on", smoothOn)
                .put("fps", smoothFps)
                .put("sent", smoothSent)
                .put("dropped", smoothDropped)
        )
        o.put(
            "music",
            JSONObject()
                .put("on", musicOn)
                .put("mode", musicMode)
                .put("sensitivity", sensitivitySeek.progress)
                .put("bass", Math.round(musicBass * 100.0) / 100.0)
                .put("mid", Math.round(musicMid * 100.0) / 100.0)
                .put("treble", Math.round(musicTreble * 100.0) / 100.0)
        )
        val devs = JSONArray()
        synchronized(foundDevices) {
            for ((name, addr) in foundDevices) {
                devs.put(JSONObject().put("name", name).put("address", addr))
            }
        }
        o.put("devices", devs)
        o.put(
            "appVersion",
            try {
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            } catch (e: Exception) {
                "?"
            }
        )
        o.put("appVersionCode", myVersionCode())
        return o
    }

    private fun startBridgeSync() {
        if (bridgeRunning) return
        bridgeRunning = true
        Thread {
            var pollCount = 0
            while (bridgeRunning) {
                pollCount++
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
                if (pollCount % 30 == 0) checkForUpdate(manual = false)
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
                    "nightlight" -> {
                        val on = cmd.optBoolean("on", true)
                        setNightlight(on)
                        if (on && controlChar == null) err = "not connected"
                    }
                    "smooth" -> {
                        smoothFps = cmd.optInt("fps", 30).coerceIn(1, 60)
                        val on = cmd.optBoolean("on", true)
                        if (on && !smoothOn) startSmooth()
                        if (!on && smoothOn) stopSmooth()
                        if (on && controlChar == null) err = "not connected"
                    }
                    "music" -> {
                        val mode = cmd.optString("mode", "")
                        if (mode in musicModes) {
                            musicMode = mode
                            updateModeTabs()
                        }
                        if (cmd.has("sensitivity")) {
                            sensitivitySeek.progress = cmd.optInt("sensitivity", 100)
                        }
                        val on = cmd.optBoolean("on", true)
                        if (on && !musicOn) startMusic()
                        if (!on && musicOn) stopMusic()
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

    // ---------- In-app updater (from PC bridge) ----------

    private fun myVersionCode(): Long = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (e: Exception) {
        1L
    }

    private fun checkForUpdate(manual: Boolean) {
        val base = bridgeBaseUrl()
        val info = httpJson("GET", "$base/app/version", null)
        if (info == null) {
            if (manual) {
                runOnUiThread { bridgeStatus.text = "Update check failed: bridge unreachable ($base)" }
            }
            return
        }
        val vc = info.optLong("versionCode", 0)
        val cur = myVersionCode()
        if (vc <= cur) {
            if (manual) {
                runOnUiThread {
                    bridgeStatus.text = "App is up to date (build $cur)"
                    updateButton.text = "Check for app update"
                }
            }
            return
        }
        if (!manual && autoPromptedForVersion == vc) return
        autoPromptedForVersion = vc
        runOnUiThread {
            bridgeStatus.text = "Update available (build $vc) — downloading from bridge…"
            updateButton.text = "Downloading update build $vc…"
        }
        downloadAndInstall(base, info)
    }

    private fun downloadAndInstall(base: String, info: JSONObject) {
        try {
            val expectedSha = info.optString("sha256", "")
            val expectedSize = info.optLong("size", 0)
            var conn: HttpURLConnection? = null
            val bytes: ByteArray = try {
                conn = (URL("$base/app.apk").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 30000
                }
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn?.disconnect()
            }
            if (expectedSize > 0 && bytes.size.toLong() != expectedSize) {
                throw Exception("download size mismatch ${bytes.size} vs $expectedSize")
            }
            if (expectedSha.isNotEmpty()) {
                val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha, ignoreCase = true)) {
                    throw Exception("sha256 mismatch — refusing to install")
                }
            }
            val outFile = File(cacheDir, "update.apk")
            outFile.writeBytes(bytes)

            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                runOnUiThread {
                    bridgeStatus.text =
                        "Update downloaded — allow installs for this app, then tap Update again"
                    updateButton.text = "Allow installs, then tap to update"
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
                return
            }
            installWithPackageInstaller(outFile)
        } catch (e: Exception) {
            runOnUiThread { bridgeStatus.text = "Update failed: ${e.message}" }
        }
    }

    private fun installWithPackageInstaller(apk: File) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("update.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { input -> input.copyTo(out) }
            }
            val callbackIntent = Intent(this, InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, callbackIntent, flags)
            session.commit(pi.intentSender)
            runOnUiThread {
                bridgeStatus.text = "Installer launched — tap Update in the system prompt"
                updateButton.text = "Installing… check the system prompt"
            }
        } finally {
            session.close()
        }
    }
}
