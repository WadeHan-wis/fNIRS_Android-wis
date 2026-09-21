package com.bitn.fnirs.as7341viewer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.*
import android.provider.MediaStore
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.*
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.*
import kotlin.collections.ArrayDeque
import kotlin.math.max

class MainActivity : Activity() {
    companion object {
        private const val DEVICE_NAME = "nRF_fNIRS_Sys_v2"
        private val AS7341_SERVICE_UUID: UUID = UUID.fromString("00001523-1212-efde-1523-785feabcd123")
        private val AS7341_CONFIG_UUID: UUID = UUID.fromString("00001525-1212-efde-1523-785feabcd123")
        private val AS7341_DATA0_UUID: UUID = UUID.fromString("00001526-1212-efde-1523-785feabcd123")
        private val AS7341_DATA1_UUID: UUID = UUID.fromString("00001527-1212-efde-1523-785feabcd123")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CONFIG_LEN = 10
        private const val DEFAULT_INTEGRATION_20MS = 1
        private const val DEFAULT_LOCATION_INTERVAL_S = 1
        private const val DEFAULT_LED_PERCENT = 20
        private const val DEFAULT_CYCLE_MS = 1000
        private const val DEFAULT_MEASUREMENT_MS = 200
        private const val REQ_PERMS = 42
        private const val MAX_DISCOVERY_ATTEMPTS = 4
        private const val MAX_RAW_LINES = 200
    }

    private lateinit var bluetoothAdapter: BluetoothAdapter
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private var selectedDevice: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null

    private var configChar: BluetoothGattCharacteristic? = null
    private var data0Char: BluetoothGattCharacteristic? = null
    private var data1Char: BluetoothGattCharacteristic? = null

    private val gattQueue = ArrayDeque<GattOp>()
    private var gattOpInProgress = false
    private var discoveryAttempts = 0
    private var pendingStartLive = false
    private var pendingConfigWrite = false
    private var lastStatusMessage = "idle"

    private lateinit var statusLabel: TextView
    private lateinit var throughputLabel: TextView
    private lateinit var connLabel: TextView
    private lateinit var deviceSpinner: Spinner
    private lateinit var scanButton: Button
    private lateinit var stopButton: Button
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var logButton: Button
    private lateinit var applyButton: Button
    private lateinit var startLiveButton: Button
    private lateinit var controlsContent: LinearLayout
    private lateinit var controlsToggleButton: Button
    private var notificationsStarted = false
    private lateinit var sensor0Plot: LinePlotView
    private lateinit var sensor1Plot: LinePlotView
    private lateinit var sensor0Values: TextView
    private lateinit var sensor1Values: TextView
    private lateinit var derivedPlot: LinePlotView
    private lateinit var ledSeekBars: List<SeekBar>
    private lateinit var ledLabels: List<TextView>
    private lateinit var integrationEdit: EditText
    private lateinit var locationIntervalEdit: EditText
    private lateinit var cycleEdit: EditText
    private lateinit var measurementEdit: EditText
    private lateinit var rawDataEdit: EditText
    private lateinit var rawTabButtons: List<Button>
    private var rawTabIndex = 0
    private val rawLines = arrayOf(ArrayDeque<String>(), ArrayDeque<String>())
    private var configSyncedFromDevice = false

    private val devices = mutableListOf<BluetoothDevice>()
    private val deviceLabels = mutableListOf<String>()
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private var config = defaultConfig()
    private var logging = false
    private var csvWriter: Writer? = null
    private var csvDisplayPath: String? = null
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var bytesThisSecond = 0
    private val handler = Handler(Looper.getMainLooper())

    private data class GattOp(val name: String, val run: () -> Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = manager.adapter
        scanner = bluetoothAdapter.bluetoothLeScanner
        buildUi()
        requestNeededPermissions()
        handler.postDelayed(::tickBandwidth, 1000)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScan()
        closeGatt()
        stopLogging()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        root.addView(TextView(this).apply {
            text = "BLE UUID Visualizer - fNIRS AS7341"
            gravity = Gravity.CENTER
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(17, 17, 17))
        }, LinearLayout.LayoutParams(-1, dp(36)))

        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        connLabel = TextView(this).apply {
            text = "BLE: Disconnected"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(155, 28, 28))
        }
        throughputLabel = TextView(this).apply {
            text = "0 B/s received"
            textSize = 14f
            gravity = Gravity.RIGHT
            setTextColor(Color.rgb(51, 51, 51))
        }
        topRow.addView(connLabel, LinearLayout.LayoutParams(0, -2, 1f))
        topRow.addView(throughputLabel, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(topRow)

        statusLabel = TextView(this).apply {
            text = "Status: idle"
            textSize = 14f
            setTextColor(Color.rgb(51, 51, 51))
        }
        root.addView(statusLabel, LinearLayout.LayoutParams(-1, -2))

        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, deviceLabels)
        deviceSpinner = Spinner(this).apply {
            adapter = deviceAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedDevice = devices.getOrNull(position)
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(deviceSpinner, LinearLayout.LayoutParams(-1, dp(44)))

        val buttonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        scanButton = makeButton("Scan").apply { setOnClickListener { startScan() } }
        stopButton = makeButton("Stop").apply { setOnClickListener { stopScan() }; isEnabled = false }
        connectButton = makeButton("Connect").apply { setOnClickListener { connectSelected() } }
        disconnectButton = makeButton("Disconnect").apply { setOnClickListener { closeGatt() } }
        logButton = makeButton("Start CSV").apply { setOnClickListener { toggleLogging() } }
        listOf(scanButton, stopButton, connectButton, disconnectButton, logButton).forEach {
            buttonRow.addView(it, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        root.addView(buttonRow)

        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        content.addView(controlCard())

        val plotRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val card0 = plotCard("AS7341 Spectral (1526)")
        sensor0Plot = card0.first
        sensor0Values = card0.second
        val card1 = plotCard("AS7341 Spectral (1527)")
        sensor1Plot = card1.first
        sensor1Values = card1.second
        plotRow1.addView(card0.third, LinearLayout.LayoutParams(0, dp(300), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        plotRow1.addView(card1.third, LinearLayout.LayoutParams(0, dp(300), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
        content.addView(plotRow1)

        val derivedCard = plotCard("Derived fNIRS Ratios")
        derivedPlot = derivedCard.first
        derivedPlot.setSeriesNames(listOf("S0 NIR/630", "S0 NDI680", "S1 NIR/630", "S1 NDI680"))
        content.addView(derivedCard.third, LinearLayout.LayoutParams(-1, dp(300)).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })

        content.addView(rawLogCard(), LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })

        sensor0Plot.setSeriesNames(listOf("Red630", "Red680", "NIR"))
        sensor1Plot.setSeriesNames(listOf("Red630", "Red680", "NIR"))
        setContentView(root)
    }

    private fun controlCard(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(245, 245, 245))
                setStroke(dp(1), Color.rgb(204, 204, 204))
                cornerRadius = dp(6).toFloat()
            }
        }

        controlsToggleButton = makeButton("Show AS7341 Controls ▾").apply {
            setOnClickListener {
                val show = controlsContent.visibility != View.VISIBLE
                controlsContent.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "Hide AS7341 Controls ▴" else "Show AS7341 Controls ▾"
            }
        }
        outer.addView(controlsToggleButton, LinearLayout.LayoutParams(-1, dp(42)))

        controlsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        outer.addView(controlsContent)

        val mainControlsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        controlsContent.addView(mainControlsRow)

        val ledColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, dp(8), 0) }
        val timingColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, 0, 0) }
        mainControlsRow.addView(ledColumn, LinearLayout.LayoutParams(0, -2, 1.35f))
        mainControlsRow.addView(timingColumn, LinearLayout.LayoutParams(0, -2, 1.0f))

        ledColumn.addView(TextView(this).apply {
            text = "LED PWM (%)"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(17, 17, 17))
        })

        val ledBars = mutableListOf<SeekBar>()
        val ledTexts = mutableListOf<TextView>()
        for (i in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val label = TextView(this).apply { text = "LED ${i + 1}: ${config[2 + i].toInt() and 0xFF}%"; textSize = 15f; typeface = Typeface.DEFAULT_BOLD }
            val seek = SeekBar(this).apply { max = 100; progress = config[2 + i].toInt() and 0xFF }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) { label.text = "LED ${i + 1}: $progress%" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            ledTexts.add(label); ledBars.add(seek)
            row.addView(label, LinearLayout.LayoutParams(dp(92), -2))
            row.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
            ledColumn.addView(row)
        }
        ledSeekBars = ledBars
        ledLabels = ledTexts

        timingColumn.addView(TextView(this).apply {
            text = "Timing / Sensor"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(17, 17, 17))
        })
        integrationEdit = numberEdit(DEFAULT_INTEGRATION_20MS)
        locationIntervalEdit = numberEdit(DEFAULT_LOCATION_INTERVAL_S)
        cycleEdit = numberEdit(DEFAULT_CYCLE_MS)
        measurementEdit = numberEdit(DEFAULT_MEASUREMENT_MS)
        timingColumn.addView(timingEditRow("Integration (20 ms units)", integrationEdit))
        timingColumn.addView(timingEditRow("Location interval (s)", locationIntervalEdit))
        timingColumn.addView(timingEditRow("Cycle period (ms)", cycleEdit))
        timingColumn.addView(timingEditRow("Active window (ms)", measurementEdit))

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        startLiveButton = makeButton("Start Live").apply { setOnClickListener { startLiveNotifications() } }
        applyButton = makeButton("Apply AS7341 Config").apply { setOnClickListener { writeConfigFromUi() } }
        actionRow.addView(startLiveButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(0, dp(8), dp(4), 0) })
        actionRow.addView(applyButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), dp(8), 0, 0) })
        controlsContent.addView(actionRow)

        controlsContent.addView(TextView(this).apply {
            text = "Payload: integration, location interval, LED1-4, cycle ms, active ms. Defaults: 01 01 14 14 14 14 e8 03 c8 00."
            textSize = 13f
            setTextColor(Color.rgb(85, 85, 85))
        })
        return outer
    }

    private fun timingEditRow(labelText: String, edit: EditText): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
            addView(TextView(this@MainActivity).apply {
                text = labelText
                textSize = 13f
                setTextColor(Color.rgb(30, 30, 30))
            }, LinearLayout.LayoutParams(0, dp(42), 1f))
            addView(edit, LinearLayout.LayoutParams(dp(96), dp(42)))
        }
    }

    private fun plotCard(title: String): Triple<LinePlotView, TextView, LinearLayout> {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(2), dp(2), dp(2), dp(2)); setBackgroundColor(Color.WHITE) }
        val t = TextView(this).apply { text = title; gravity = Gravity.CENTER; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.BLACK) }
        val plot = LinePlotView(this)
        val values = TextView(this).apply { text = "Red630: -- | Red680: -- | NIR: -- | LED idx: --"; gravity = Gravity.CENTER; textSize = 13f; setTextColor(Color.rgb(51, 51, 51)) }
        box.addView(t, LinearLayout.LayoutParams(-1, dp(28)))
        box.addView(plot, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(values, LinearLayout.LayoutParams(-1, dp(28)))
        return Triple(plot, values, box)
    }

    private fun rawLogCard(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(245, 245, 245))
                setStroke(dp(1), Color.rgb(204, 204, 204))
                cornerRadius = dp(6).toFloat()
            }
        }
        outer.addView(TextView(this).apply {
            text = "Raw Notify Log"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(17, 17, 17))
        })

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tab0 = makeButton("1526 (NIR1)").apply { setOnClickListener { selectRawTab(0) } }
        val tab1 = makeButton("1527 (NIR2)").apply { setOnClickListener { selectRawTab(1) } }
        tabRow.addView(tab0, LinearLayout.LayoutParams(0, dp(40), 1f).apply { setMargins(0, dp(4), dp(2), dp(4)) })
        tabRow.addView(tab1, LinearLayout.LayoutParams(0, dp(40), 1f).apply { setMargins(dp(2), dp(4), 0, dp(4)) })
        outer.addView(tabRow)
        rawTabButtons = listOf(tab0, tab1)

        rawDataEdit = EditText(this).apply {
            setText("")
            gravity = Gravity.TOP or Gravity.START
            typeface = Typeface.MONOSPACE
            textSize = 11f
            keyListener = null
            isFocusable = true
            isFocusableInTouchMode = true
            setBackgroundColor(Color.WHITE)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        outer.addView(rawDataEdit, LinearLayout.LayoutParams(-1, dp(160)))
        refreshRawTabHighlight()
        return outer
    }

    private fun selectRawTab(idx: Int) {
        rawTabIndex = idx
        refreshRawTabHighlight()
        rawDataEdit.setText(rawLines[idx].joinToString("\n"))
        rawDataEdit.setSelection(rawDataEdit.text?.length ?: 0)
    }

    private fun refreshRawTabHighlight() {
        if (!::rawTabButtons.isInitialized) return
        rawTabButtons.forEachIndexed { idx, btn ->
            btn.setBackgroundColor(if (idx == rawTabIndex) Color.rgb(0, 90, 160) else Color.rgb(0, 120, 215))
        }
    }

    private fun numberEdit(value: Int): EditText = EditText(this).apply {
        setText(value.toString())
        inputType = android.text.InputType.TYPE_CLASS_NUMBER
        gravity = Gravity.CENTER
        textSize = 14f
        setSingleLine(true)
    }

    private fun makeButton(textValue: String): Button = Button(this).apply {
        text = textValue
        textSize = 13f
        isAllCaps = false
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.rgb(0, 120, 215))
    }

    private fun defaultConfig(): ByteArray {
        val b = ByteArray(CONFIG_LEN)
        b[0] = DEFAULT_INTEGRATION_20MS.toByte()
        b[1] = DEFAULT_LOCATION_INTERVAL_S.toByte()
        for (i in 0 until 4) b[2 + i] = DEFAULT_LED_PERCENT.toByte()
        putU16Le(b, 6, DEFAULT_CYCLE_MS)
        putU16Le(b, 8, DEFAULT_MEASUREMENT_MS)
        return b
    }

    private fun putU16Le(buf: ByteArray, idx: Int, value: Int) {
        val v = value.coerceIn(0, 65535)
        buf[idx] = (v and 0xFF).toByte()
        buf[idx + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun u16Le(buf: ByteArray, idx: Int): Int =
        (buf[idx].toInt() and 0xFF) or ((buf[idx + 1].toInt() and 0xFF) shl 8)

    private fun syncConfigToUi() {
        integrationEdit.setText((config[0].toInt() and 0xFF).toString())
        locationIntervalEdit.setText((config[1].toInt() and 0xFF).toString())
        for (i in 0 until 4) {
            val p = config[2 + i].toInt() and 0xFF
            ledSeekBars[i].progress = p
            ledLabels[i].text = "LED ${i + 1}: $p%"
        }
        cycleEdit.setText(u16Le(config, 6).toString())
        measurementEdit.setText(u16Le(config, 8).toString())
    }

    private fun buildConfigFromUi(): ByteArray {
        val out = ByteArray(CONFIG_LEN)
        out[0] = integrationEdit.text.toString().toIntOrNull()?.coerceIn(1, 255)?.toByte()
            ?: DEFAULT_INTEGRATION_20MS.toByte()
        out[1] = locationIntervalEdit.text.toString().toIntOrNull()?.coerceIn(1, 255)?.toByte()
            ?: DEFAULT_LOCATION_INTERVAL_S.toByte()
        for (i in 0 until 4) out[2 + i] = ledSeekBars[i].progress.coerceIn(0, 100).toByte()
        val cycle = cycleEdit.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: DEFAULT_CYCLE_MS
        var meas = measurementEdit.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: DEFAULT_MEASUREMENT_MS
        if (meas > cycle) meas = cycle
        putU16Le(out, 6, cycle)
        putU16Le(out, 8, meas)
        return out
    }

    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val perms = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_PERMS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        requestNeededPermissions()
        if (!bluetoothAdapter.isEnabled) { setStatus("Bluetooth is disabled"); return }
        if (scanning) return
        devices.clear()
        deviceLabels.clear()
        deviceAdapter.notifyDataSetChanged()
        setStatus("Scanning for $DEVICE_NAME or AS7341 service 1523...")
        scanning = true
        scanButton.isEnabled = false
        stopButton.isEnabled = true

        val filters = listOf(
            ScanFilter.Builder().setDeviceName(DEVICE_NAME).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(AS7341_SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner?.startScan(filters, settings, scanCallback)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanner?.stopScan(scanCallback)
        scanning = false
        scanButton.isEnabled = true
        stopButton.isEnabled = false
        setStatus("Scan stopped. ${devices.size} matching device(s) found.")
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device ?: return
            val name = d.name ?: result.scanRecord?.deviceName ?: ""
            val advertisedAs7341 = result.scanRecord?.serviceUuids?.any { it.uuid == AS7341_SERVICE_UUID } == true
            if (name != DEVICE_NAME && !advertisedAs7341) return
            if (devices.none { it.address == d.address }) {
                devices.add(d)
                val displayName = if (name.isBlank()) "AS7341 service 1523" else name
                deviceLabels.add("$displayName  ${d.address}  RSSI ${result.rssi} dBm")
                deviceAdapter.notifyDataSetChanged()
                if (devices.size == 1) {
                    selectedDevice = d
                    deviceSpinner.setSelection(0)
                }
                setStatus("Found $displayName (${d.address})")
            }
        }
        override fun onScanFailed(errorCode: Int) { setStatus("Scan failed: $errorCode") }
    }

    @SuppressLint("MissingPermission")
    private fun connectSelected() {
        val d = selectedDevice ?: run { setStatus("Select a device first"); return }
        stopScan()
        closeGatt()
        setConnection("Connecting")
        setStatus("Connecting to ${d.address}...")
        gatt = d.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        configChar = null
        data0Char = null
        data1Char = null
        gattQueue.clear()
        gattOpInProgress = false
        discoveryAttempts = 0
        pendingStartLive = false
        pendingConfigWrite = false
        notificationsStarted = false
        setConnection("Disconnected")
        throughputLabel.text = "0 B/s received"
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            runOnUiThread {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    setConnection("Connected")
                    setStatus("Connected. Discovering services...")
                    discoveryAttempts = 0
                    // Do not request MTU before discovery. 1525/1526/1527 are small and Android
                    // GATT operations must be strictly sequenced. Discover first, then subscribe.
                    handler.postDelayed({ discoverServicesWithRetry(gatt, "connected") }, 700)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    setConnection("Disconnected")
                    setStatus("Disconnected")
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val found = cacheAs7341Characteristics(gatt)
            val charCount = gatt.services.sumOf { it.characteristics.size }

            if (status != BluetoothGatt.GATT_SUCCESS || !found) {
                if (discoveryAttempts < MAX_DISCOVERY_ATTEMPTS) {
                    runOnUiThread { setStatus("GATT discovery incomplete status=$status chars=$charCount found=${as7341FoundSummary()}; retrying...") }
                    handler.postDelayed({ discoverServicesWithRetry(gatt, "retry after incomplete discovery") }, 900)
                } else {
                    runOnUiThread { setStatus("AS7341 chars missing after retries. Found: ${availableGattShortSummary(gatt)}") }
                }
                return
            }

            runOnUiThread { setStatus("GATT ready chars=$charCount | ${as7341FoundSummary()}") }

            clearGattQueue()
            if (pendingConfigWrite) {
                enqueueConfigWrite(gatt, buildConfigFromUi())
            } else if (!configSyncedFromDevice) {
                // 앱 실행 후 첫 연결에서만 기기에 저장된 값을 읽어 UI에 반영한다.
                enqueueConfigRead(gatt)
                configSyncedFromDevice = true
            } else {
                // 재연결마다 기기값을 읽어와 UI를 덮어쓰면, 기기가 재부팅 등으로 기본값으로
                // 돌아가 있을 때 사용자가 맞춰둔 설정이 화면에서 사라진다 — 대신 앱이 마지막으로
                // 알고 있던 설정을 기기에 다시 써서 device 쪽을 맞춘다.
                enqueueConfigWrite(gatt, config)
            }
            // Match Python behavior: live streams start automatically after config read/write.
            pendingStartLive = false
            enqueueEnableNotify(gatt, data0Char)
            enqueueEnableNotify(gatt, data1Char)
            processNextGattOp()
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (shortUuid(characteristic.uuid).equals("1525", ignoreCase = true) && status == BluetoothGatt.GATT_SUCCESS) {
                val raw = characteristic.value
                if (raw != null && raw.size >= CONFIG_LEN) {
                    config = raw.copyOf(CONFIG_LEN)
                    runOnUiThread { syncConfigToUi(); setStatus("Read AS7341 config: ${config.hex()}") }
                }
            } else if (shortUuid(characteristic.uuid).equals("1525", ignoreCase = true)) {
                runOnUiThread { setStatus("AS7341 config read failed: $status; continuing") }
            }
            completeGattOp()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            runOnUiThread {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    setStatus("CCCD enabled for ${shortUuid(descriptor.characteristic.uuid)}")
                } else {
                    setStatus("CCCD write failed for ${shortUuid(descriptor.characteristic.uuid)}: $status")
                }
            }
            completeGattOp()
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            runOnUiThread {
                if (status == BluetoothGatt.GATT_SUCCESS) setStatus("AS7341 control applied: ${config.hex()}")
                else setStatus("AS7341 config write failed: $status")
            }
            completeGattOp()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleNotification(characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(characteristic.uuid, value)
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            runOnUiThread { setStatus("Service Changed received. Rediscovering services...") }
            discoveryAttempts = 0
            configChar = null
            data0Char = null
            data1Char = null
            clearGattQueue()
            handler.postDelayed({ discoverServicesWithRetry(gatt, "service changed") }, 400)
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverServicesWithRetry(gatt: BluetoothGatt, reason: String) {
        discoveryAttempts += 1
        val ok = gatt.discoverServices()
        setStatus("Discover services requested #$discoveryAttempts ($reason): $ok")
        if (!ok && discoveryAttempts < MAX_DISCOVERY_ATTEMPTS) {
            handler.postDelayed({ discoverServicesWithRetry(gatt, "discoverServices returned false") }, 900)
        }
    }

    private fun cacheAs7341Characteristics(gatt: BluetoothGatt): Boolean {
        configChar = null
        data0Char = null
        data1Char = null

        for (service in gatt.services) {
            for (ch in service.characteristics) {
                when (shortUuid(ch.uuid).lowercase(Locale.US)) {
                    "1525" -> configChar = ch
                    "1526" -> data0Char = ch
                    "1527" -> data1Char = ch
                }
            }
        }
        configChar?.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        return configChar != null && data0Char != null && data1Char != null
    }

    private fun as7341FoundSummary(): String =
        "config=${configChar != null}, 1526=${data0Char != null}, 1527=${data1Char != null}"

    private fun startLiveNotifications() {
        val gg = gatt ?: run { setStatus("Not connected"); return }
        cacheAs7341Characteristics(gg)
        if (data0Char == null || data1Char == null) {
            pendingStartLive = true
            setStatus("AS7341 streams not ready. Rediscovering before Start Live...")
            discoveryAttempts = 0
            discoverServicesWithRetry(gg, "manual Start Live")
            return
        }
        clearGattQueue()
        enqueueEnableNotify(gg, data0Char)
        enqueueEnableNotify(gg, data1Char)
        notificationsStarted = false
        setStatus("Starting AS7341 notifications for 1526/1527...")
        processNextGattOp()
    }

    private fun writeConfigFromUi() {
        val gg = gatt ?: run { setStatus("Not connected"); return }
        cacheAs7341Characteristics(gg)
        if (configChar == null) {
            pendingConfigWrite = true
            setStatus("AS7341 config 1525 not ready. Rediscovering before config write...")
            discoveryAttempts = 0
            discoverServicesWithRetry(gg, "manual config write")
            return
        }
        config = buildConfigFromUi()
        enqueueConfigWrite(gg, config)
        processNextGattOp()
    }

    private fun clearGattQueue() {
        gattQueue.clear()
        gattOpInProgress = false
    }

    private fun enqueueConfigRead(gatt: BluetoothGatt) {
        val ch = configChar ?: return
        gattQueue.add(GattOp("read config 1525") {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            gatt.readCharacteristic(ch)
        })
    }

    private fun enqueueConfigWrite(gatt: BluetoothGatt, payload: ByteArray) {
        val ch = configChar ?: return
        pendingConfigWrite = false
        gattQueue.add(GattOp("write config 1525") {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            config = payload.copyOf(CONFIG_LEN)
            ch.value = config
            val ok = gatt.writeCharacteristic(ch)
            runOnUiThread { if (ok) setStatus("Writing AS7341 config: ${config.hex()}") }
            ok
        })
    }

    private fun enqueueEnableNotify(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic?) {
        ch ?: return
        gattQueue.add(GattOp("enable notify ${shortUuid(ch.uuid)}") {
            val localOk = gatt.setCharacteristicNotification(ch, true)
            val descriptor = ch.getDescriptor(CCCD_UUID)
            if (!localOk || descriptor == null) {
                runOnUiThread { setStatus("Could not enable notify for ${shortUuid(ch.uuid)}; local=$localOk cccd=${descriptor != null}") }
                false
            } else {
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(descriptor)
            }
        })
    }

    private fun processNextGattOp() {
        val gg = gatt ?: return
        if (gattOpInProgress) return
        val op = if (gattQueue.isEmpty()) null else gattQueue.removeFirst()
        if (op == null) {
            if (data0Char != null && data1Char != null) {
                notificationsStarted = true
                setStatus("Notifications enabled or queued for AS7341 data streams")
            }
            return
        }
        gattOpInProgress = true
        val ok = try { op.run() } catch (e: Exception) {
            runOnUiThread { setStatus("GATT op failed ${op.name}: ${e.message}") }
            false
        }
        if (!ok) {
            gattOpInProgress = false
            handler.postDelayed({ processNextGattOp() }, 150)
        }
    }

    private fun completeGattOp() {
        gattOpInProgress = false
        handler.postDelayed({ processNextGattOp() }, 120)
    }

    private fun handleNotification(uuid: UUID, data: ByteArray) {
        bytesThisSecond += data.size
        val sensor = when (shortUuid(uuid).lowercase(Locale.US)) {
            "1526" -> 0
            "1527" -> 1
            else -> return
        }
        val samples = decodeSamples(data)
        if (samples.isEmpty()) return
        // TEMP(검증용, 2026-09-16): RTT의 AS7341 raw 로그(F7/F8/NIR)와 대조하기 위한 디버그 로그.
        // 검증 끝나면 제거.
        val rawLine = "hex=${data.joinToString(" ") { "%02X".format(it) }} " +
            "decoded=" + samples.joinToString(";") { "red630=${it.red630} red680=${it.red680} nir=${it.nir} led=${it.ledIdx}" }
        Log.d("fNIRS_RAW", "sensor$sensor(${shortUuid(uuid)}) $rawLine")
        runOnUiThread {
            appendRawLine(sensor, rawLine)
            samples.forEach { addSample(sensor, it) }
        }
    }

    private fun appendRawLine(sensor: Int, line: String) {
        val buf = rawLines[sensor]
        buf.addLast(line)
        while (buf.size > MAX_RAW_LINES) buf.removeFirst()
        if (sensor == rawTabIndex && ::rawDataEdit.isInitialized) {
            rawDataEdit.setText(buf.joinToString("\n"))
            rawDataEdit.setSelection(rawDataEdit.text?.length ?: 0)
        }
    }

    private fun availableGattShortSummary(gatt: BluetoothGatt): String {
        if (gatt.services.isEmpty()) return "no services"
        val chars = mutableListOf<String>()
        for (service in gatt.services) {
            for (ch in service.characteristics) {
                chars.add("${shortUuid(service.uuid)}:${shortUuid(ch.uuid)}")
            }
        }
        return chars.take(24).joinToString(" ") + if (chars.size > 24) " ..." else ""
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().lowercase(Locale.US)
        return if (s.length >= 8) s.substring(4, 8) else s
    }

    private data class AsSample(val red630: Int, val red680: Int, val nir: Int, val ledIdx: Int)

    private fun decodeSamples(data: ByteArray): List<AsSample> {
        val out = mutableListOf<AsSample>()
        val usable = data.size - (data.size % 8)
        var i = 0
        while (i < usable) {
            out.add(AsSample(u16Le(data, i), u16Le(data, i + 2), u16Le(data, i + 4), u16Le(data, i + 6)))
            i += 8
        }
        return out
    }

    private fun addSample(sensor: Int, s: AsSample) {
        val targetPlot = if (sensor == 0) sensor0Plot else sensor1Plot
        val targetText = if (sensor == 0) sensor0Values else sensor1Values
        targetPlot.addSample(mapOf("Red630" to s.red630.toFloat(), "Red680" to s.red680.toFloat(), "NIR" to s.nir.toFloat()))
        val nir630 = s.nir.toFloat() / max(1f, s.red630.toFloat())
        val denom = s.nir.toFloat() + s.red680.toFloat()
        val ndi680 = if (denom <= 0f) 0f else (s.nir.toFloat() - s.red680.toFloat()) / denom
        if (sensor == 0) derivedPlot.addSample(mapOf("S0 NIR/630" to nir630, "S0 NDI680" to ndi680))
        else derivedPlot.addSample(mapOf("S1 NIR/630" to nir630, "S1 NDI680" to ndi680))
        targetText.text = "Red630: ${s.red630} | Red680: ${s.red680} | NIR: ${s.nir} | LED idx: ${s.ledIdx}"
        if (logging) writeCsv(sensor, s, nir630, ndi680)
    }

    private fun toggleLogging() { if (logging) stopLogging() else startLogging() }

    // Documents/fnirs_rawdata/ 아래 공용 폴더에 저장한다. Android 10+(API29) scoped storage에서는
    // File API로 공용 Documents에 직접 쓰면 권한 없이 실패하므로 MediaStore를 통해 쓴다(권한 불필요,
    // 파일 관리자에서도 바로 보임). API29 미만은 예전처럼 File API 직접 접근으로 대체한다.
    private fun openCsvWriter(fileName: String): Pair<Writer, String> {
        val relativeDir = "${Environment.DIRECTORY_DOCUMENTS}/fnirs_rawdata"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            }
            val uri = contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                ?: throw IOException("MediaStore insert failed")
            val stream = contentResolver.openOutputStream(uri)
                ?: throw IOException("openOutputStream failed for $uri")
            return OutputStreamWriter(stream) to "$relativeDir/$fileName"
        }

        val baseDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "fnirs_rawdata")
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Could not create folder: ${baseDir.absolutePath}")
        }
        return FileWriter(File(baseDir, fileName)) to "$relativeDir/$fileName"
    }

    private fun startLogging() {
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val fileName = "${stamp}_fNIRS_RAW_DATA.csv"
            val (writer, displayPath) = openCsvWriter(fileName)
            writer.write("timestamp,sensor,red630,red680,nir,led_idx,nir_red630,nir_red680,ndi680\n")
            writer.flush()
            csvWriter = writer
            csvDisplayPath = displayPath
            logging = true
            logButton.text = "Stop CSV"
            setStatus("CSV logging to $displayPath")
        } catch (e: Exception) {
            logging = false
            csvWriter = null
            csvDisplayPath = null
            logButton.text = "Start CSV"
            setStatus("CSV start failed: ${e.message}")
        }
    }

    private fun stopLogging() {
        try { csvWriter?.flush(); csvWriter?.close() } catch (_: Exception) {}
        csvWriter = null
        if (logging) setStatus("CSV saved: $csvDisplayPath")
        logging = false
        if (::logButton.isInitialized) logButton.text = "Start CSV"
    }

    private fun writeCsv(sensor: Int, s: AsSample, nir630: Float, ndi680: Float) {
        val nir680 = s.nir.toFloat() / max(1f, s.red680.toFloat())
        csvWriter?.apply {
            write("${timeFormat.format(Date())},$sensor,${s.red630},${s.red680},${s.nir},${s.ledIdx},$nir630,$nir680,$ndi680\n")
            flush()
        }
    }

    private fun tickBandwidth() {
        if (::throughputLabel.isInitialized) {
            val live = if (notificationsStarted) "live" else if (gatt != null) "connected" else "idle"
            throughputLabel.text = "$live | ${bytesThisSecond} B/s received"
        }
        bytesThisSecond = 0
        handler.postDelayed(::tickBandwidth, 1000)
    }

    private fun setConnection(state: String) {
        if (!::connLabel.isInitialized) return
        connLabel.text = "BLE: $state"
        val color = when (state) {
            "Connected" -> Color.rgb(10, 95, 56)
            "Connecting" -> Color.rgb(160, 90, 0)
            else -> Color.rgb(155, 28, 28)
        }
        connLabel.setTextColor(color)
    }

    private fun setStatus(msg: String) {
        lastStatusMessage = msg
        if (::statusLabel.isInitialized) statusLabel.text = "Status: $msg"
    }

    private fun ByteArray.hex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
