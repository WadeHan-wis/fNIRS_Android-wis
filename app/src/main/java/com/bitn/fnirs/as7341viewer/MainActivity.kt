package com.bitn.fnirs.as7341viewer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.*
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.bitn.fnirs.as7341viewer.Protocol.MeasureConfig
import com.bitn.fnirs.as7341viewer.Protocol.hex
import java.text.SimpleDateFormat
import java.util.*
import kotlin.collections.ArrayDeque
import kotlin.math.max

/**
 * TedNeuro fNIRS (AS7341) 기록 앱 — 프로토콜 v5 (FW v1.0.1).
 *
 * 연결 순서 (pc_app ble_worker 와 동일): VERSION 확인 → DATA0/1 notify 구독 → Config write(sync tick) →
 * Config 되읽기 확인 → DROPPED_COUNT 기준값.
 * sync tick: 기록 중이 아니면 연결 때마다 app tick 을 0으로 리셋하고 sync=0 을 쓴다.
 * 기록 중 재연결/설정 변경/재싱크는 sync=현재 app tick 으로 써서 tick 이 되돌아가지 않게 한다.
 */
class MainActivity : Activity() {
    companion object {
        private const val TAG = "fNIRS"
        private const val REQ_PERMS = 42
        private const val MAX_DISCOVERY_ATTEMPTS = 4
        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val MAX_LOG_LINES = 200
        private const val PREFS = "fnirs_prefs"
        // 기록 중 연결이 (사용자 조작 없이) 이 시간 이상 끊겨 있으면 자동 저장한다.
        // 디바이스가 간헐적으로 끊겼다 붙는 경우는 기록을 이어가도록 여유를 둔다.
        private const val AUTO_SAVE_AFTER_MS = 10 * 60_000L

        // LED PWM 프리셋 (2026-09-23): 미리 정한 3개 조합을 바로 적용한다. Cycle/Active는 유지.
        private val PRESETS = listOf(
            Triple("A", "순도 70%", intArrayOf(9, 22, 100)),
            Triple("B", "순도 50%", intArrayOf(9, 15, 83)),
            Triple("C", "매뉴얼 기본", intArrayOf(50, 50, 75)),
        )
        private val LED_NAMES = arrayOf("640 nm", "680 nm", "980 nm (NIR)")
        // 자주 쓰는 Cycle (ms) — 각 값의 최대 Active: 250→42, 300→54, 400→79, 500→104
        private val CYCLE_PRESETS = listOf(250, 300, 400, 500)
    }

    private enum class Conn { DISCONNECTED, CONNECTING, SETTING_UP, READY, RECONNECTING }
    private enum class Check { WAIT, OK, FAIL }

    private lateinit var ui: Ui
    private lateinit var bluetoothAdapter: BluetoothAdapter
    private var scanner: BluetoothLeScanner? = null
    private val handler = Handler(Looper.getMainLooper())

    // ---- BLE
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var conn = Conn.DISCONNECTED
    private var configChar: BluetoothGattCharacteristic? = null
    private var data0Char: BluetoothGattCharacteristic? = null
    private var data1Char: BluetoothGattCharacteristic? = null
    private var versionChar: BluetoothGattCharacteristic? = null
    private var droppedChar: BluetoothGattCharacteristic? = null
    private data class GattOp(val name: String, val run: () -> Boolean)
    private val gattQueue = ArrayDeque<GattOp>()
    private var gattOpInProgress = false
    private var discoveryAttempts = 0
    private var userInitiatedDisconnect = false
    private var reconnectTarget: BluetoothDevice? = null
    private var reconnectScanActive = false
    private var reconnectAttempts = 0
    private var wasReadyBefore = false

    // ---- 프로토콜 상태
    private val tick = AppTick()
    private val merger = Merger()
    private var version: Protocol.Version? = null
    private var protoCheck = Check.WAIT
    private var notifyCheck = Check.WAIT
    private var configCheck = Check.WAIT
    private var uiConfig = MeasureConfig()
    private var appliedConfig: MeasureConfig? = null
    // 마지막으로 저장한(=FW 조건을 통과한) 설정 — 화면에 보내지 않은 잘못된 값이 있어도 연결 시에는 이 값을 쓴다
    private var savedConfig = MeasureConfig()
    // 되읽기 값이 보낸 값과 다르다 = 기기가 설정을 거부하고 이전 값(appliedConfig)으로 측정 중
    private var configRejected = false
    private var prefsMigrationMsg: String? = null
    private var appliedAt: Long = 0
    private var lastWritten: ByteArray? = null
    private var lastWrittenCfg: MeasureConfig? = null
    private var lastWriteReason = ""
    private var droppedBase: Long? = null
    private var droppedLast: Long? = null
    private var droppedCheckPending = false
    private var lastRxElapsed = arrayOf(0L, 0L)
    private var bytesThisSecond = 0
    private var bytesPerSec = 0

    // ---- 기록
    private var csv: SessionCsv? = null
    private var recordStartElapsed = 0L
    private var gap0 = longArrayOf(0, 0)
    private var reconnects = 0
    private var resyncs = 0
    private var finalizing = false
    private var writeErrors = 0L
    private var lastWriteError = ""
    private var syncCountdown = 30
    private var keepAliveText = ""
    private var keepAliveCountdown = 0
    private var batteryAsked = false
    private var disconnectedSince: Long? = null      // 기록 중 의도치 않게 끊긴 시점 (elapsedRealtime)
    private lateinit var disconnectText: TextView
    private lateinit var totalCycleText: TextView

    // ---- 표시용 최신값 (lit 은 dark 차감 보정값으로 표시)
    private val darkHold = arrayOfNulls<Protocol.Record>(2)
    private val latestLit = arrayOfNulls<Protocol.Record>(2)
    private val logLines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    // ---- 화면 요소
    private lateinit var connPill: TextView
    private lateinit var rateText: TextView
    private lateinit var statusText: TextView
    private lateinit var scanButton: Button
    private lateinit var deviceList: LinearLayout
    private lateinit var deviceEmpty: TextView
    private lateinit var scanPane: LinearLayout
    private lateinit var connectedPane: LinearLayout
    private lateinit var deviceTitle: TextView
    private lateinit var checkViews: List<TextView>
    private lateinit var disconnectButton: Button
    private lateinit var configState: TextView
    private lateinit var presetChips: List<Button>
    private lateinit var ledBars: List<SeekBar>
    private lateinit var ledValues: List<TextView>
    private lateinit var cycleEdit: EditText
    private lateinit var cycleChips: List<Button>
    private lateinit var activeBar: SeekBar
    private lateinit var activeMinus: Button
    private lateinit var activePlus: Button
    private lateinit var activeValueText: TextView
    private lateinit var activeRangeText: TextView
    // 사용자가 고른 Active. 실제 보내는 값은 min(이 값, 지금 Cycle 의 최대 Active) — currentActive()
    private var activeWantedMs = MeasureConfig().activeWindowMs
    private lateinit var applyButton: Button
    private lateinit var resyncButton: Button
    private lateinit var syncText: TextView
    private lateinit var appliedText: TextView
    private lateinit var nameEdit: EditText
    private lateinit var pnoEdit: EditText
    private lateinit var notesEdit: EditText      // 특이사항 — CSV 헤더 notes 줄 (기록 중 수정 가능)
    private lateinit var recordButton: Button
    private lateinit var recordPanel: LinearLayout
    private lateinit var elapsedText: TextView
    private lateinit var recordStats: TextView
    private lateinit var fileText: TextView
    private lateinit var savedText: TextView
    private lateinit var writeErrorText: TextView
    private lateinit var valueTexts: List<TextView>
    private lateinit var graphPane: LinearLayout
    private lateinit var plots: List<LinePlotView>
    private lateinit var derivedPlot: LinePlotView
    private lateinit var diagPane: LinearLayout
    private lateinit var diagStats: TextView
    private lateinit var logText: TextView
    private val deviceRows = LinkedHashMap<String, Pair<BluetoothDevice, TextView>>()
    private var suppressDirtyCheck = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = manager.adapter
        scanner = bluetoothAdapter.bluetoothLeScanner
        // 장시간 무인 측정 중 화면이 꺼져 Doze로 들어가면 BLE 재연결이 늦어진다 — 앱이 떠 있는 동안 화면 유지.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        loadPrefs()
        buildUi()
        requestNeededPermissions()
        registerBluetoothStateReceiver()
        handler.postDelayed(secondTick, 1000)
        recoverOrphanSessions()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(bluetoothStateReceiver) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        userInitiatedDisconnect = true
        stopReconnectScan()
        stopScan()
        // 기록 중에 앱이 내려가면 partial 만 닫아 둔다 — 다음 실행 때 recoverOrphanSessions()가 마저 저장한다.
        csv?.let { s ->
            try { s.writeRows(merger.flushAll()); s.writeEvent("APP_CLOSED") } catch (_: Exception) {}
            s.close()
        }
        csv = null
        closeGatt()
        KeepAliveService.stop(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (csv == null) { @Suppress("DEPRECATION") super.onBackPressed(); return }
        dialog("기록 저장", "기록 중입니다. 앱을 닫으면 측정을 종료하고 지금까지의 기록을 CSV로 저장합니다.", "저장 후 종료") {
            stopRecording(then = { finish() })
        }
    }

    // ================================================================ 화면 구성
    private fun appVersionName(): String =
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    private fun buildUi() {
        val root = ui.column().apply { setBackgroundColor(Palette.BG) }

        // 상단 바 (가로 row 안의 요소는 폭을 WRAP_CONTENT 로 명시 — MATCH_PARENT 면 제목 폭이 0이 돼
        // 글자가 한 자씩 줄바꿈되면서 상단 바가 화면 대부분을 차지하던 문제가 있었다)
        val bar = ui.row().apply { setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(6)) }
        val titleCol = ui.column()
        titleCol.addView(ui.text("fNIRS Visualizer", 18f, Palette.TEXT, bold = true).apply { setSingleLine(true) })
        titleCol.addView(ui.text("v${appVersionName()} · 프로토콜 v${Protocol.VERSION}", 11f, Palette.TEXT_DIM).apply { setSingleLine(true) })
        bar.addView(titleCol, ui.lp(0, -2, 1f))
        rateText = ui.text("", 11f, Palette.TEXT_DIM).apply { setSingleLine(true) }
        bar.addView(rateText, ui.lp(-2, -2, end = 10))
        connPill = ui.pill().apply { setSingleLine(true) }
        bar.addView(connPill, ui.lp(-2, -2))
        root.addView(bar, ui.lp(-1, -2))

        statusText = ui.text("", 12f, Palette.TEXT_DIM).apply {
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(6))
        }
        root.addView(statusText, ui.lp(-1, -2))

        // 탭: 측정(자주 씀) / 실시간 값 / 로그 — 좌우 스와이프 또는 탭 이름을 눌러 이동
        val tabTitles = listOf("측정", "실시간 값", "로그")
        val tabRow = ui.row()
        val pager = SwipePager(this)
        val tabViews = tabTitles.mapIndexed { i, t ->
            val col = ui.column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { pager.show(i) }
            }
            val label = ui.text(t, 14f, Palette.TEXT_DIM, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(10), 0, ui.dp(8))
            }
            val underline = View(this).apply { setBackgroundColor(Palette.PRIMARY) }
            col.addView(label, ui.lp(-1, -2))
            col.addView(underline, ui.lp(ui.dp(48), ui.dp(3)))
            tabRow.addView(col, ui.lp(0, -2, 1f))
            label to underline
        }
        fun selectTab(i: Int) = tabViews.forEachIndexed { k, (label, line) ->
            label.setTextColor(if (k == i) Palette.TEXT else Palette.TEXT_DIM)
            line.visibility = if (k == i) View.VISIBLE else View.INVISIBLE
        }
        selectTab(0)
        pager.onPageChanged = { selectTab(it) }
        root.addView(tabRow, ui.lp(-1, -2))
        root.addView(ui.divider(), ui.lp(h = 1))
        root.addView(pager, ui.lp(h = 0, weight = 1f))

        fun page(vararg views: View): ScrollView {
            val content = ui.column().apply { setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(24)) }
            views.forEachIndexed { i, v -> content.addView(v, ui.lp(-1, -2, top = if (i == 0) 0 else 12)) }
            return ScrollView(this).apply { isFillViewport = true; addView(content) }
        }

        val connectCard = connectCard()
        val configCard = configCard()
        val recordCard = recordCard()
        val wide = resources.configuration.screenWidthDp >= 960
        if (wide) {
            val cols = ui.row(Gravity.TOP)
            cols.addView(connectCard, ui.lp(0, -2, 1f, end = 6))
            cols.addView(configCard, ui.lp(0, -2, 1.15f, start = 6, end = 6))
            cols.addView(recordCard, ui.lp(0, -2, 1f, start = 6))
            pager.addPage(page(cols))
        } else {
            pager.addPage(page(connectCard, configCard, recordCard))
        }
        pager.addPage(page(monitorCard()))
        pager.addPage(page(diagCard()))

        setContentView(root)
        syncConfigToUi(uiConfig)
        prefsMigrationMsg?.let { setStatus(it); prefsMigrationMsg = null }
        refreshAll()
    }

    // ---- 1. 기기 연결
    private fun connectCard(): LinearLayout {
        val card = ui.card()
        card.addView(ui.cardHeader("1", "기기 연결"))

        scanPane = ui.column()
        scanButton = ui.button("기기 검색") { if (scanning) stopScan() else startScan() }
        scanPane.addView(scanButton, ui.lp(top = 14))
        deviceEmpty = ui.text("검색을 누르면 주변 fNIRS 기기가 여기에 나타납니다. 기기를 탭하면 연결합니다.", 13f, Palette.TEXT_DIM)
        scanPane.addView(deviceEmpty, ui.lp(top = 12))
        deviceList = ui.column()
        scanPane.addView(deviceList, ui.lp(top = 8))
        card.addView(scanPane)

        connectedPane = ui.column().apply { visibility = View.GONE }
        deviceTitle = ui.text("", 15f, Palette.TEXT, bold = true)
        connectedPane.addView(deviceTitle, ui.lp(top = 14))
        val checks = mutableListOf<TextView>()
        repeat(4) {
            val t = ui.text("", 14f, Palette.TEXT_DIM)
            connectedPane.addView(t, ui.lp(top = 8))
            checks.add(t)
        }
        checkViews = checks
        disconnectButton = ui.button("연결 해제", Ui.Kind.SECONDARY) { confirmDisconnect() }
        connectedPane.addView(disconnectButton, ui.lp(top = 16))
        card.addView(connectedPane)
        return card
    }

    // ---- 2. 측정 설정
    private fun configCard(): LinearLayout {
        val card = ui.card()
        configState = ui.text("", 12f, Palette.TEXT_DIM, bold = true)
        card.addView(ui.cardHeader("2", "측정 설정", configState))

        card.addView(ui.label("LED 프리셋"), ui.lp(top = 16))
        val chipRow = ui.row()
        presetChips = PRESETS.map { (name, desc, leds) ->
            ui.chip("$name · ${leds.joinToString("/")}\n$desc") { applyPreset(leds) }.also {
                chipRow.addView(it, ui.lp(0, -2, 1f, end = 6))
            }
        }
        card.addView(chipRow, ui.lp(top = 8))

        card.addView(ui.label("LED 출력 (%)"), ui.lp(top = 18))
        val bars = mutableListOf<SeekBar>()
        val vals = mutableListOf<TextView>()
        for (i in 0..2) {
            // 폰 폭에서도 슬라이더가 넉넉하도록: 1줄 = 이름 + 값, 2줄 = [−] 슬라이더 [+]
            val head = ui.row()
            head.addView(ui.text(LED_NAMES[i], 14f, Palette.TEXT), ui.lp(0, -2, 1f))
            val v = ui.text("0%", 15f, Palette.ACCENT, bold = true)
            head.addView(v, ui.lp(-2, -2))
            card.addView(head, ui.lp(-1, -2, top = 10))
            val row = ui.row()
            val minus = ui.button("−", Ui.Kind.SECONDARY).apply { minWidth = ui.dp(40); minimumWidth = ui.dp(40); setPadding(0, 0, 0, 0) }
            val bar = SeekBar(this).apply { max = 100 }
            val plus = ui.button("+", Ui.Kind.SECONDARY).apply { minWidth = ui.dp(40); minimumWidth = ui.dp(40); setPadding(0, 0, 0, 0) }
            minus.setOnClickListener { bar.progress = (bar.progress - 1).coerceAtLeast(0) }
            plus.setOnClickListener { bar.progress = (bar.progress + 1).coerceAtMost(100) }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { v.text = "$p%"; onConfigEdited() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            row.addView(minus, ui.lp(ui.dp(40), ui.dp(40)))
            row.addView(bar, ui.lp(0, -2, 1f))
            row.addView(plus, ui.lp(ui.dp(40), ui.dp(40)))
            card.addView(row, ui.lp(-1, -2, top = 4))
            bars.add(bar); vals.add(v)
        }
        ledBars = bars; ledValues = vals

        // FW v1.0.7: Cycle = 640 → 680 → 980(+dark) 전체 주기, Active = LED 1개의 적분 시간(이 동안만 LED 켜짐).
        // Integration(offset 0)은 FW가 쓰지 않아 입력에서 뺐다(Active 와 같은 값으로 보낸다).
        // Active 는 슬라이더로만 고르고, 범위를 지금 Cycle 에서 쓸 수 있는 최대값까지로 묶는다 → 최대값을 넘는 값은 고를 수 없다.
        // Cycle 을 줄여 최대값이 내려가면 적용값을 최대값으로 낮춰 보여주고(설정한 값은 기억), Cycle 을 다시 늘리면 돌아간다.
        card.addView(ui.label("타이밍 (ms) · Cycle > 4 × (Active + 20)"), ui.lp(top = 18))

        val cycleHead = ui.row()
        cycleHead.addView(ui.text("Cycle period · 3파장 전체 주기", 13f, Palette.TEXT), ui.lp(0, -2, 1f))
        card.addView(cycleHead, ui.lp(top = 10))
        val cycleRow = ui.row()
        cycleEdit = ui.input("300", numeric = true)
        cycleRow.addView(cycleEdit, ui.lp(ui.dp(96), -2, end = 8))
        cycleChips = CYCLE_PRESETS.map { ms ->
            ui.chip("$ms") { setCycleFromChip(ms) }.also { cycleRow.addView(it, ui.lp(0, -2, 1f, end = 4)) }
        }
        card.addView(cycleRow, ui.lp(-1, -2, top = 6))
        cycleEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = onConfigEdited()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        val activeHead = ui.row()
        activeHead.addView(ui.text("Active · LED 1개 적분 시간", 13f, Palette.TEXT), ui.lp(0, -2, 1f))
        activeValueText = ui.text("", 15f, Palette.ACCENT, bold = true)
        activeHead.addView(activeValueText, ui.lp(-2, -2))
        card.addView(activeHead, ui.lp(-1, -2, top = 14))
        val activeRow = ui.row()
        activeMinus = ui.button("−", Ui.Kind.SECONDARY).apply { minWidth = ui.dp(40); minimumWidth = ui.dp(40); setPadding(0, 0, 0, 0) }
        activeBar = SeekBar(this)
        activePlus = ui.button("+", Ui.Kind.SECONDARY).apply { minWidth = ui.dp(40); minimumWidth = ui.dp(40); setPadding(0, 0, 0, 0) }
        activeMinus.setOnClickListener { setActiveWanted(currentActive() - 1) }
        activePlus.setOnClickListener { setActiveWanted(currentActive() + 1) }
        activeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) setActiveWanted(Protocol.ACTIVE_MIN_MS + p)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        activeRow.addView(activeMinus, ui.lp(ui.dp(40), ui.dp(40)))
        activeRow.addView(activeBar, ui.lp(0, -2, 1f))
        activeRow.addView(activePlus, ui.lp(ui.dp(40), ui.dp(40)))
        card.addView(activeRow, ui.lp(-1, -2, top = 4))
        activeRangeText = ui.text("", 11f, Palette.TEXT_DIM)
        card.addView(activeRangeText, ui.lp(top = 2))

        totalCycleText = ui.text("", 12f, Palette.ACCENT)
        card.addView(totalCycleText, ui.lp(top = 8))

        applyButton = ui.button("기기에 설정 보내기") { sendConfigFromUi() }
        card.addView(applyButton, ui.lp(top = 18, h = ui.dp(52)))
        appliedText = ui.text("", 12f, Palette.TEXT_DIM)
        card.addView(appliedText, ui.lp(top = 8))

        val syncRow = ui.row()
        syncText = ui.text("싱크 감시: -", 12f, Palette.TEXT_DIM)
        syncRow.addView(syncText, ui.lp(0, -2, 1f))
        resyncButton = ui.button("재싱크", Ui.Kind.GHOST) { resync() }.apply { textSize = 13f; minHeight = ui.dp(36) }
        syncRow.addView(resyncButton, ui.lp(-2, ui.dp(36)))
        card.addView(syncRow, ui.lp(top = 10))
        return card
    }

    // ---- 3. 기록
    private fun recordCard(): LinearLayout {
        val card = ui.card()
        card.addView(ui.cardHeader("3", "기록"))

        card.addView(ui.label("피험자"), ui.lp(top = 16))
        val idRow = ui.row()
        nameEdit = ui.input("이름").apply { setText(prefs().getString("name", "")) }
        pnoEdit = ui.input("환자번호").apply { setText(prefs().getString("pno", "")) }
        idRow.addView(nameEdit, ui.lp(0, -2, 1f, end = 8))
        idRow.addView(pnoEdit, ui.lp(0, -2, 1f))
        card.addView(idRow, ui.lp(top = 8))
        card.addView(ui.text("파일명: YYYYMMDD_이름_환자번호.csv (Documents/fnirs_rawdata/환자번호/)", 11f, Palette.TEXT_DIM), ui.lp(top = 6))

        card.addView(ui.label("특이사항"), ui.lp(top = 14))
        notesEdit = ui.input("부착 위치, 자세, 수면 시작 시각 등").apply {
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(prefs().getString("notes", ""))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val t = s?.toString() ?: ""
                    prefs().edit().putString("notes", t).apply()
                    csv?.updateInfo(notes = t)      // 기록 중 수정도 종료 시 CSV 헤더에 반영
                }
            })
        }
        card.addView(notesEdit, ui.lp(top = 8))
        card.addView(ui.text("CSV 헤더(notes)에 함께 저장됩니다. 기록 중에도 고칠 수 있고, 마지막 내용이 남습니다.", 11f, Palette.TEXT_DIM), ui.lp(top = 6))

        recordButton = ui.button("●  기록 시작") { if (csv == null) startRecording() else confirmStop() }
        card.addView(recordButton, ui.lp(top = 16, h = ui.dp(56)))

        recordPanel = ui.column().apply {
            visibility = View.GONE
            background = ui.rounded(Palette.SURFACE_2, 12, Palette.BORDER)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        }
        elapsedText = ui.text("00:00:00", 30f, Palette.TEXT, bold = true).apply { typeface = Typeface.MONOSPACE }
        recordPanel.addView(elapsedText)
        recordStats = ui.text("", 12f, Palette.TEXT_DIM)
        recordPanel.addView(recordStats, ui.lp(top = 4))
        fileText = ui.text("", 12f, Palette.ACCENT)
        recordPanel.addView(fileText, ui.lp(top = 6))
        recordPanel.addView(ui.text(
            "기록 중 데이터는 앱 내부에 1초마다 저장되고, '기록 중지'를 누르면 위 경로에 CSV가 만들어집니다. " +
                "화면을 꺼도 기록은 계속됩니다 (알림창에 '기록 중' 표시).", 11f, Palette.TEXT_DIM), ui.lp(top = 6))
        writeErrorText = ui.text("", 13f, Palette.ERR, bold = true).apply {
            visibility = View.GONE
            background = ui.rounded(Palette.BG, 8, Palette.ERR)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        recordPanel.addView(writeErrorText, ui.lp(top = 8))
        disconnectText = ui.text("", 13f, Palette.WARN, bold = true).apply {
            visibility = View.GONE
            background = ui.rounded(Palette.BG, 8, Palette.WARN)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        recordPanel.addView(disconnectText, ui.lp(top = 8))
        card.addView(recordPanel, ui.lp(top = 12))

        savedText = ui.text("", 12f, Palette.OK).apply { visibility = View.GONE }
        card.addView(savedText, ui.lp(top = 10))
        return card
    }

    // ---- 실시간 값 / 그래프 (기본은 숫자만, 그래프는 접어 둠)
    private fun monitorCard(): LinearLayout {
        val card = ui.card()
        card.addView(ui.cardHeader(null, "실시간 값 (dark 차감)"))
        val row = ui.row(Gravity.TOP)
        val texts = mutableListOf<TextView>()
        for (s in 0..1) {
            val col = ui.column().apply {
                background = ui.rounded(Palette.SURFACE_2, 12)
                setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            }
            col.addView(ui.label("센서 ${s + 1} (${if (s == 0) "1526" else "1527"})"))
            val t = ui.text("-", 14f, Palette.TEXT).apply { typeface = Typeface.MONOSPACE }
            col.addView(t, ui.lp(top = 6))
            texts.add(t)
            row.addView(col, ui.lp(0, -2, 1f, end = if (s == 0) 8 else 0))
        }
        valueTexts = texts
        card.addView(row, ui.lp(top = 12))

        graphPane = ui.column()
        val p0 = LinePlotView(this).apply { setSeriesNames(listOf("Red640", "Red680", "NIR")) }
        val p1 = LinePlotView(this).apply { setSeriesNames(listOf("Red640", "Red680", "NIR")) }
        if (resources.configuration.screenWidthDp >= 600) {     // 태블릿: 센서 1/2 나란히
            val pr = ui.row()
            pr.addView(p0, ui.lp(0, ui.dp(240), 1f, end = 4))
            pr.addView(p1, ui.lp(0, ui.dp(240), 1f, start = 4))
            graphPane.addView(pr, ui.lp(-1, -2, top = 12))
        } else {                                                 // 폰: 위아래로
            graphPane.addView(ui.label("센서 1"), ui.lp(-1, -2, top = 14))
            graphPane.addView(p0, ui.lp(-1, ui.dp(200), top = 4))
            graphPane.addView(ui.label("센서 2"), ui.lp(-1, -2, top = 10))
            graphPane.addView(p1, ui.lp(-1, ui.dp(200), top = 4))
        }
        derivedPlot = LinePlotView(this).apply { setSeriesNames(listOf("S1 NIR/640", "S1 NDI680", "S2 NIR/640", "S2 NDI680")) }
        graphPane.addView(derivedPlot, ui.lp(h = ui.dp(220), top = 8))
        plots = listOf(p0, p1)
        card.addView(graphPane)
        return card
    }

    // ---- 진단 (접어 둠)
    private fun diagCard(): LinearLayout {
        val card = ui.card()
        card.addView(ui.cardHeader(null, "진단 · 이벤트 로그"))
        diagPane = ui.column()
        diagStats = ui.text("", 12f, Palette.TEXT_DIM).apply { typeface = Typeface.MONOSPACE }
        diagPane.addView(diagStats, ui.lp(top = 10))
        logText = ui.text("", 11f, Palette.TEXT_DIM).apply {
            typeface = Typeface.MONOSPACE
            background = ui.rounded(Palette.BG, 10, Palette.BORDER)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
            setTextIsSelectable(true)
        }
        diagPane.addView(logText, ui.lp(top = 8))
        diagPane.addView(ui.button("그래프 · 로그 화면 초기화", Ui.Kind.SECONDARY) { resetView() }, ui.lp(top = 10))
        card.addView(diagPane)
        return card
    }

    private fun resetView() {
        plots.forEach { it.clear() }
        derivedPlot.clear()
        logLines.clear()
        logText.text = ""
        setStatus("화면을 초기화했습니다 (기록 파일에는 영향 없음)")
    }

    // ================================================================ 화면 갱신
    private fun refreshAll() {
        refreshConnection()
        refreshConfigState()
        refreshRecord()
    }

    private fun refreshConnection() {
        if (!::connPill.isInitialized) return
        val (txt, color) = when (conn) {
            Conn.READY -> "연결됨" to Palette.OK
            Conn.CONNECTING, Conn.SETTING_UP -> "연결 중" to Palette.WARN
            Conn.RECONNECTING -> "재연결 중" to Palette.WARN
            Conn.DISCONNECTED -> (if (scanning) "검색 중" else "연결 안 됨") to (if (scanning) Palette.ACCENT else Palette.TEXT_DIM)
        }
        ui.setPill(connPill, txt, color)

        val showConnected = conn != Conn.DISCONNECTED
        scanPane.visibility = if (showConnected) View.GONE else View.VISIBLE
        connectedPane.visibility = if (showConnected) View.VISIBLE else View.GONE
        scanButton.text = if (scanning) "검색 중…  (탭하여 중지)" else "기기 검색"
        ui.style(scanButton, if (scanning) Ui.Kind.SECONDARY else Ui.Kind.PRIMARY)
        deviceEmpty.visibility = if (deviceRows.isEmpty()) View.VISIBLE else View.GONE

        val d = device
        deviceTitle.text = if (d == null) "" else "${deviceName(d)}   ${d.address}"
        val v = version
        val now = SystemClock.elapsedRealtime()
        val rx = lastRxElapsed.map { it > 0 && now - it < 3000 }
        val dataCheck = when {
            rx.all { it } -> Check.OK
            notifyCheck == Check.FAIL -> Check.FAIL
            else -> Check.WAIT
        }
        val bleCheck = when (conn) {
            Conn.SETTING_UP, Conn.READY -> Check.OK
            else -> Check.WAIT
        }
        setCheck(checkViews[0], bleCheck, when (conn) {
            Conn.RECONNECTING -> "BLE 재연결 중 (#$reconnectAttempts)"
            Conn.CONNECTING -> "BLE 연결 중"
            else -> "BLE 연결"
        })
        setCheck(checkViews[1], protoCheck, if (v == null) "프로토콜 확인" else "프로토콜 v${v.protocol} · FW ${v.fwText}" +
            if (protoCheck == Check.FAIL) " — v${Protocol.VERSION} 아님" else "")
        setCheck(checkViews[2], configCheck, when {
            configCheck == Check.OK -> "측정 설정 적용 확인"
            configRejected -> "기기가 설정 거부 — 이전 설정으로 측정 중"
            configCheck == Check.FAIL -> "측정 설정 되읽기 불일치"
            else -> "측정 설정 적용"
        })
        setCheck(checkViews[3], dataCheck, "데이터 수신  센서1 ${if (rx[0]) "✓" else "-"} · 센서2 ${if (rx[1]) "✓" else "-"}")
        disconnectButton.text = if (conn == Conn.RECONNECTING) "재연결 중지" else "연결 해제"
    }

    private fun setCheck(t: TextView, c: Check, text: String) {
        val (icon, color) = when (c) {
            Check.OK -> "✓" to Palette.OK
            Check.FAIL -> "✕" to Palette.ERR
            Check.WAIT -> "○" to Palette.TEXT_DIM
        }
        t.setTextColor(if (c == Check.WAIT) Palette.TEXT_DIM else Palette.TEXT)
        // 아이콘 색만 바꾸기 위해 Spannable 사용
        val sp = android.text.SpannableString("$icon   $text")
        sp.setSpan(android.text.style.ForegroundColorSpan(color), 0, 1, 0)
        t.text = sp
    }

    private fun refreshConfigState() {
        if (!::configState.isInitialized) return
        val dirty = appliedConfig != uiConfig
        val connected = gatt != null && configChar != null
        when {
            uiConfig.timingError() != null -> { configState.text = "✕ 보낼 수 없는 값"; configState.setTextColor(Palette.ERR) }
            !connected -> { configState.text = "연결 시 자동 적용"; configState.setTextColor(Palette.TEXT_DIM) }
            configRejected -> { configState.text = "✕ 기기가 거부"; configState.setTextColor(Palette.ERR) }
            dirty -> { configState.text = "● 보내지 않은 변경"; configState.setTextColor(Palette.WARN) }
            configCheck == Check.OK -> { configState.text = "✓ 기기 적용됨"; configState.setTextColor(Palette.OK) }
            else -> { configState.text = "확인 중"; configState.setTextColor(Palette.TEXT_DIM) }
        }
        applyButton.text = if (connected) "기기에 설정 보내기" else "설정 저장 (연결되면 자동 적용)"
        ui.style(applyButton, if (!connected || dirty) Ui.Kind.PRIMARY else Ui.Kind.SECONDARY)
        resyncButton.isEnabled = connected
        val a = appliedConfig
        appliedText.text = if (a == null) "아직 기기에 보낸 설정이 없습니다." else
            "기기 적용값 (${clock.format(Date(appliedAt))}): ${a.summary()}"
        presetChips.forEachIndexed { i, b ->
            val l = PRESETS[i].third
            ui.setChip(b, uiConfig.led1 == l[0] && uiConfig.led2 == l[1] && uiConfig.led3 == l[2])
        }
    }

    private fun refreshRecord() {
        if (!::recordButton.isInitialized) return
        val rec = csv != null
        recordButton.text = when {
            finalizing -> "저장 중…"
            rec -> "■  기록 중지 · 저장"
            else -> "●  기록 시작"
        }
        ui.style(recordButton, if (rec) Ui.Kind.DANGER else Ui.Kind.PRIMARY)
        recordButton.isEnabled = !finalizing && (rec || gatt != null)
        nameEdit.isEnabled = !rec && !finalizing
        pnoEdit.isEnabled = !rec && !finalizing
        recordPanel.visibility = if (rec) View.VISIBLE else View.GONE
        val s = csv ?: return
        val el = (SystemClock.elapsedRealtime() - recordStartElapsed) / 1000
        elapsedText.text = "%02d:%02d:%02d".format(el / 3600, (el / 60) % 60, el % 60)
        val gaps = (0..1).map { merger.stats[it].litGaps - gap0[it] }
        recordStats.text = "데이터 행 ${"%,d".format(s.rows)} · 이벤트 ${s.eventCount} · lit 누락 s1 ${gaps[0]} / s2 ${gaps[1]}" +
            " · 재연결 $reconnects · 재싱크 $resyncs"
        fileText.text = s.displayPath
        writeErrorText.visibility = if (writeErrors > 0) View.VISIBLE else View.GONE
        if (writeErrors > 0) writeErrorText.text = "⚠ 저장 오류 ${writeErrors}회 — 데이터가 저장되지 않고 있을 수 있습니다\n   최근: $lastWriteError"
        val since = disconnectedSince
        disconnectText.visibility = if (since != null) View.VISIBLE else View.GONE
        if (since != null) {
            val off = SystemClock.elapsedRealtime() - since
            disconnectText.text = "⚠ 기기 연결 끊김 ${mmss(off)} 경과 — 다시 연결되면 기록이 이어집니다.\n" +
                "   ${mmss((AUTO_SAVE_AFTER_MS - off).coerceAtLeast(0))} 안에 연결되지 않으면 자동으로 저장합니다."
        }
    }

    private fun mmss(ms: Long): String { val s = ms / 1000; return "%02d:%02d".format(s / 60, s % 60) }

    /** 기록 중 사용자 조작 없이 연결이 끊긴 시점을 기억한다 (이미 끊겨 있으면 처음 시점 유지) */
    private fun markDisconnected() {
        if (csv != null && disconnectedSince == null) disconnectedSince = SystemClock.elapsedRealtime()
    }

    /** 1초마다: 끊긴 지 AUTO_SAVE_AFTER_MS 가 지나면 기록을 마치고 자동 저장 */
    private fun checkAutoSave() {
        val since = disconnectedSince ?: return
        if (csv == null || finalizing) { disconnectedSince = null; return }
        if (SystemClock.elapsedRealtime() - since < AUTO_SAVE_AFTER_MS) return
        logEvent("AUTO_SAVE (disconnected ${mmss(SystemClock.elapsedRealtime() - since)})")
        stopRecording(null, auto = true)
    }

    /** 기록 중 쓰기 오류 — 상태줄 한 줄로 묻히지 않게 기록 패널에 계속 표시한다 */
    private fun onWriteError(e: Exception) {
        writeErrors++
        lastWriteError = "${clock.format(Date())} ${e.javaClass.simpleName}: ${e.message}"
        if (writeErrors == 1L) toast("CSV 저장 오류: ${e.message}")
        setStatus("CSV 쓰기 오류: ${e.message}")
        refreshRecord()
    }

    /** 연결·기록 중에만 KeepAliveService 를 띄운다 (알림 문구는 5초마다 갱신) */
    private fun updateKeepAlive(force: Boolean = false) {
        val active = csv != null || finalizing || gatt != null || conn == Conn.RECONNECTING
        if (!active) {
            keepAliveText = ""
            KeepAliveService.stop(this)
            return
        }
        val text = when {
            finalizing -> "CSV 저장 중"
            csv != null -> {
                val el = (SystemClock.elapsedRealtime() - recordStartElapsed) / 1000
                "● 기록 중 %02d:%02d:%02d · %s · 행 %,d".format(el / 3600, (el / 60) % 60, el % 60,
                    if (conn == Conn.READY) "연결됨" else "연결 끊김/재연결 중", csv!!.rows)
            }
            conn == Conn.RECONNECTING -> "재연결 중"
            else -> "기기 연결됨"
        } + (disconnectedSince?.let {
            " · ${mmss((AUTO_SAVE_AFTER_MS - (SystemClock.elapsedRealtime() - it)).coerceAtLeast(0))} 후 자동 저장"
        } ?: "")
        keepAliveCountdown--
        if (!force && KeepAliveService.running && keepAliveCountdown > 0 && text.take(4) == keepAliveText.take(4)) return
        keepAliveCountdown = 5
        keepAliveText = text
        try {
            KeepAliveService.update(this, text)
        } catch (e: Exception) {
            // Android 12+ 는 백그라운드에서 포그라운드 서비스 시작을 막는다 — 사용자 조작 시점(연결/기록 시작)에 다시 시도된다
            Log.w(TAG, "keep-alive start failed: ${e.message}")
        }
    }

    /** 배터리 최적화 예외 요청 — 장시간 기록 중 제조사 절전 정책으로 앱이 정리되는 것을 줄인다 (실행 중 1회) */
    @SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        if (batteryAsked || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        batteryAsked = true
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        dialog("배터리 최적화 예외", "장시간 기록 중 시스템 절전 정책으로 앱이 정리되지 않도록 배터리 최적화에서 제외하는 것을 권장합니다.", "설정") {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                toast("설정 화면을 열 수 없습니다 — 설정 > 배터리에서 직접 제외해 주세요")
            }
        }
    }

    private fun refreshValues() {
        if (!::valueTexts.isInitialized) return
        for (s in 0..1) {
            val r = latestLit[s]
            val d = darkHold[s]
            valueTexts[s].text = if (r == null) "-" else buildString {
                val c = corrected(s, r)
                append("640  %6d\n680  %6d\nNIR  %6d".format(c[0], c[1], c[2]))
                append("\nseq ${r.seq}  ${if (d == null) "(dark 대기)" else "dark 차감"}")
            }
        }
    }

    private fun refreshDiag() {
        if (!::diagStats.isInitialized || !diagPane.isShown) return     // 로그 탭이 보일 때만 갱신
        val st = merger.stats
        diagStats.text = buildString {
            append("레코드  s1 ${st[0].records} (dark ${st[0].darks})  s2 ${st[1].records} (dark ${st[1].darks})\n")
            append("lit 누락  s1 ${st[0].litGaps}  s2 ${st[1].litGaps} · 패킷 오류 ${merger.packetErrors}\n")
            append("DROPPED_COUNT 기준 ${droppedBase ?: "-"} / 최근 ${droppedLast ?: "-"} · tick ${tick.now()} ms")
        }
        logText.text = logLines.joinToString("\n")
    }

    // ================================================================ 설정
    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun loadPrefs() {
        val p = prefs()
        val d = MeasureConfig()
        val active = p.getInt("activeMs", d.activeWindowMs)
        var c = MeasureConfig(
            active, p.getInt("led1", d.led1), p.getInt("led2", d.led2),
            p.getInt("led3", d.led3), p.getInt("cycleMs", d.cyclePeriodMs), active,
        )
        // 예전 앱이 저장한 값(예: Cycle 300 / Active 100)은 FW v1.0.7 조건에 맞지 않아 기기가 거부한다 —
        // LED 값은 두고 타이밍만 기본값으로 되돌린다. 화면이 만들어진 뒤 상태줄에 알린다.
        if (c.timingError() != null) {
            prefsMigrationMsg = "저장된 타이밍(Cycle ${c.cyclePeriodMs} / Active ${c.activeWindowMs})이 FW v1.0.7 조건에 맞지 않아 " +
                "기본값(Cycle ${d.cyclePeriodMs} / Active ${d.activeWindowMs})으로 바꿨습니다."
            c = c.copy(integrationMs = d.activeWindowMs, cyclePeriodMs = d.cyclePeriodMs, activeWindowMs = d.activeWindowMs)
            saveConfigPrefs(c)
        }
        uiConfig = c
        savedConfig = c
    }

    private fun saveConfigPrefs(c: MeasureConfig) {
        prefs().edit().putInt("integrationMs", c.integrationMs).putInt("led1", c.led1).putInt("led2", c.led2)
            .putInt("led3", c.led3).putInt("cycleMs", c.cyclePeriodMs).putInt("activeMs", c.activeWindowMs).apply()
    }

    private fun syncConfigToUi(c: MeasureConfig) {
        suppressDirtyCheck = true
        ledBars[0].progress = c.led1; ledBars[1].progress = c.led2; ledBars[2].progress = c.led3
        for (i in 0..2) ledValues[i].text = "${ledBars[i].progress}%"
        cycleEdit.setText(c.cyclePeriodMs.toString())
        activeWantedMs = c.activeWindowMs
        suppressDirtyCheck = false
        onConfigEdited()
    }

    private fun cycleFromUi(): Int = cycleEdit.text.toString().toIntOrNull() ?: 0

    /** 이 Cycle 에서 Active 슬라이더를 쓸 수 있나 (Cycle ≥ 100 이고 최대 Active ≥ 10). */
    private fun cycleUsable(cycle: Int): Boolean =
        cycle in Protocol.CYCLE_MIN_MS..0xFFFF && Protocol.maxActiveFor(cycle) >= Protocol.ACTIVE_MIN_MS

    /** 실제로 보낼 Active = min(고른 값, 지금 Cycle 의 최대 Active). Cycle 을 쓸 수 없으면 고른 값 그대로(보내기는 막힘). */
    private fun currentActive(): Int {
        val cycle = cycleFromUi()
        val want = activeWantedMs.coerceIn(Protocol.ACTIVE_MIN_MS, Protocol.ACTIVE_MAX_MS)
        return if (cycleUsable(cycle)) minOf(want, Protocol.maxActiveFor(cycle)) else want
    }

    /** 슬라이더·−/+ 로 고른 값. 최대값 위로는 올라가지 않는다. */
    private fun setActiveWanted(v: Int) {
        val cycle = cycleFromUi()
        if (!cycleUsable(cycle)) return
        activeWantedMs = v.coerceIn(Protocol.ACTIVE_MIN_MS, Protocol.maxActiveFor(cycle))
        onConfigEdited()
    }

    private fun setCycleFromChip(ms: Int) {
        cycleEdit.setText(ms.toString())     // TextWatcher → onConfigEdited()
        cycleEdit.setSelection(cycleEdit.text.length)
    }

    /** Active 슬라이더 범위·값·안내문을 지금 Cycle 에 맞춘다. */
    private fun refreshActiveControl() {
        val cycle = cycleFromUi()
        val usable = cycleUsable(cycle)
        activeBar.isEnabled = usable; activeMinus.isEnabled = usable; activePlus.isEnabled = usable
        cycleChips.forEachIndexed { i, b -> ui.setChip(b, cycle == CYCLE_PRESETS[i]) }
        if (!usable) {
            activeValueText.text = "-"
            activeRangeText.setTextColor(Palette.ERR)
            activeRangeText.text = "Cycle 을 ${Protocol.minCycleFor(Protocol.ACTIVE_MIN_MS)} ms 이상으로 입력하세요 (Active 최소 ${Protocol.ACTIVE_MIN_MS} ms 기준)"
            return
        }
        val max = Protocol.maxActiveFor(cycle)
        val act = currentActive()
        activeBar.max = max - Protocol.ACTIVE_MIN_MS
        activeBar.progress = act - Protocol.ACTIVE_MIN_MS
        activePlus.isEnabled = act < max
        activeMinus.isEnabled = act > Protocol.ACTIVE_MIN_MS
        activeValueText.text = "$act ms"
        if (activeWantedMs > max) {
            activeRangeText.setTextColor(Palette.WARN)
            activeRangeText.text = "Cycle $cycle ms 의 최대값 $max ms 로 낮춰 적용합니다 (고른 값 $activeWantedMs ms — Cycle 을 늘리면 돌아갑니다)"
        } else {
            activeRangeText.setTextColor(Palette.TEXT_DIM)
            activeRangeText.text = "범위 ${Protocol.ACTIVE_MIN_MS} ~ $max ms (Cycle $cycle ms 기준)"
        }
    }

    /** 화면 값을 읽는다 — Active 는 이미 지금 Cycle 의 최대값 이하로 묶인 값. Cycle 은 그대로(검사는 timingError()). */
    private fun readConfigFromUi(): MeasureConfig {
        val active = currentActive()
        return MeasureConfig(active, ledBars[0].progress, ledBars[1].progress, ledBars[2].progress, cycleFromUi(), active)
    }

    private fun onConfigEdited() {
        if (suppressDirtyCheck || !::activeBar.isInitialized || !::totalCycleText.isInitialized) return
        refreshActiveControl()
        uiConfig = readConfigFromUi()
        val c = uiConfig
        val err = c.timingError()
        if (err != null) {
            totalCycleText.setTextColor(Palette.ERR)
            totalCycleText.text = "✕ $err — 이 값은 보낼 수 없습니다"
        } else {
            val busy = Protocol.SLOTS_PER_CYCLE * (c.activeWindowMs + Protocol.SLOT_MARGIN_MS)
            totalCycleText.setTextColor(Palette.ACCENT)
            totalCycleText.text = "파장당 %.2f Hz · 측정 최대 ≈ %d ms(4슬롯) · 대기 ≥ %d ms · 이 Cycle 의 최대 Active %d ms".format(
                Locale.US, 1000.0 / c.cyclePeriodMs, busy, c.cyclePeriodMs - busy, Protocol.maxActiveFor(c.cyclePeriodMs))
        }
        refreshConfigState()
    }

    private fun applyPreset(leds: IntArray) {
        suppressDirtyCheck = true
        for (i in 0..2) ledBars[i].progress = leds[i]
        suppressDirtyCheck = false
        onConfigEdited()
        sendConfigFromUi()
    }

    /** 연결 전에 눌러도 설정을 들고 있다가 연결되면 그 값을 쓴다. FW 조건에 맞지 않으면 저장도 전송도 하지 않는다. */
    private fun sendConfigFromUi() {
        uiConfig = readConfigFromUi()
        val err = uiConfig.timingError()
        if (err != null) {
            setStatus("설정을 보내지 않았습니다: $err")
            dialog("설정을 보낼 수 없습니다", "$err\n\n기기(FW v1.0.7)는 이 값을 적용하지 않습니다. 값을 고친 뒤 다시 보내세요.", null) {}
            refreshConfigState()
            return
        }
        syncConfigToUi(uiConfig)
        saveConfigPrefs(uiConfig)
        savedConfig = uiConfig
        val g = gatt
        if (g == null || configChar == null) {
            setStatus("설정을 저장했습니다 — 기기에 연결되면 자동으로 적용합니다.")
            refreshConfigState()
            return
        }
        enqueueConfigWrite(g, uiConfig, "APPLY") { tick.now() }
        enqueueConfigVerify(g)
        processNextGattOp()
    }

    private fun resync() {
        val g = gatt ?: return
        val c = appliedConfig ?: uiConfig
        resyncs++
        enqueueConfigWrite(g, c, "RESYNC") { tick.now() }
        enqueueConfigVerify(g)
        processNextGattOp()
        logEvent("RESYNC #$resyncs")
    }

    // ================================================================ 기록
    private fun startRecording() {
        val name = nameEdit.text.toString().trim()
        val pno = pnoEdit.text.toString().trim()
        if (name.isEmpty() || pno.isEmpty()) {
            toast("이름과 환자번호를 입력하세요")
            (if (name.isEmpty()) nameEdit else pnoEdit).requestFocus()
            return
        }
        if (gatt == null) { toast("먼저 기기를 연결하세요"); return }
        if (appliedConfig != null && appliedConfig != uiConfig) {
            dialog("보내지 않은 설정 변경", "화면의 설정이 기기 적용값과 다릅니다. 기기 적용값으로 기록을 시작할까요?", "그대로 시작") { beginRecording(name, pno) }
            return
        }
        beginRecording(name, pno)
    }

    private fun beginRecording(name: String, pno: String) {
        prefs().edit().putString("name", name).putString("pno", pno).apply()
        merger.flushAll()            // 기록 시작 전에 걸려 있던 행은 버림 (CSV는 시작 이후 데이터만)
        try {
            csv = SessionCsv.start(this, tick, name, pno, Date(), device?.address ?: "", appliedConfig ?: uiConfig,
                fwVersion = version?.fwText ?: "", notes = notesEdit.text.toString())
        } catch (e: Exception) {
            setStatus("기록 시작 실패: ${e.message}")
            return
        }
        recordStartElapsed = SystemClock.elapsedRealtime()
        gap0 = longArrayOf(merger.stats[0].litGaps, merger.stats[1].litGaps)
        reconnects = 0; resyncs = 0
        writeErrors = 0; lastWriteError = ""
        syncCountdown = 30
        disconnectedSince = null
        savedText.visibility = View.GONE
        setStatus("기록 시작: ${csv?.displayPath}")
        refreshRecord()
        updateKeepAlive(force = true)
        askBatteryExemption()
    }

    private fun confirmStop() {
        dialog("기록 저장", "측정을 종료하고 지금까지의 기록을 CSV로 저장할까요?", "저장") { stopRecording(null) }
    }

    private fun stopRecording(then: (() -> Unit)?, auto: Boolean = false) {
        val s = csv ?: run { then?.invoke(); return }
        try { s.writeRows(merger.flushAll()) } catch (_: Exception) {}
        csv = null
        disconnectedSince = null
        finalizing = true
        refreshRecord()
        updateKeepAlive(force = true)
        val rows = s.rows
        val el = (SystemClock.elapsedRealtime() - recordStartElapsed) / 1000
        Thread {
            val result = runCatching { SessionCsv.finalize(this, s) }
            runOnUiThread {
                finalizing = false
                result.onSuccess { path ->
                    savedText.text = (if (auto) "✓ 기기 연결이 10분 이상 끊겨 자동 저장했습니다 — " else "✓ 저장 완료 — ") +
                        "$path\n   ${"%,d".format(rows)}행 · %02d:%02d:%02d".format(el / 3600, (el / 60) % 60, el % 60)
                    savedText.setTextColor(Palette.OK)
                    setStatus("CSV 저장 완료: $path")
                }.onFailure { e ->
                    savedText.text = "✕ 저장 실패: ${e.message}\n   데이터는 앱 내부에 남아 있어 다음 실행 때 다시 저장을 시도합니다."
                    savedText.setTextColor(Palette.ERR)
                    setStatus("CSV 저장 실패: ${e.message}")
                }
                savedText.visibility = View.VISIBLE
                refreshRecord()
                updateKeepAlive(force = true)
                then?.invoke()
            }
        }.start()
    }

    private fun recoverOrphanSessions() {
        val dirs = SessionCsv.orphanDirs(this)
        if (dirs.isEmpty()) return
        Thread {
            val saved = runCatching { SessionCsv.recoverOrphans(this, dirs) }.getOrDefault(emptyList())
            if (saved.isNotEmpty()) runOnUiThread {
                savedText.text = "✓ 이전에 저장을 못 끝낸 기록 ${saved.size}개를 저장했습니다\n   " + saved.joinToString("\n   ")
                savedText.setTextColor(Palette.OK)
                savedText.visibility = View.VISIBLE
                setStatus("이전 기록 ${saved.size}개 복구 저장")
            }
        }.start()
    }

    /** 상태 로그 + (기록 중이면) CSV 이벤트 행 */
    private fun logEvent(text: String) {
        csv?.writeEvent(text)
        setStatus(text)
    }

    // ================================================================ 주기 작업 (1초)
    private val secondTick = object : Runnable {
        override fun run() {
            bytesPerSec = bytesThisSecond
            bytesThisSecond = 0
            rateText.text = if (gatt != null) "${bytesPerSec} B/s" else ""
            val rows = merger.poll(tick.now())
            csv?.let { s ->
                try {
                    if (rows.isNotEmpty()) s.writeRows(rows)
                    if (--syncCountdown <= 0) { s.sync(); syncCountdown = 30 } else s.flush()
                } catch (e: Exception) { onWriteError(e) }
            }
            checkAutoSave()
            updateKeepAlive()
            if (conn == Conn.SETTING_UP && (configCheck == Check.OK || configRejected) && lastRxElapsed.all { it > 0 }) setReady()
            val sm = merger.syncMin
            syncText.text = "싱크 감시: tick_diff 최근 최소 ${sm ?: "-"} ms"
            refreshConnection()
            refreshRecord()
            refreshValues()
            refreshDiag()
            handler.postDelayed(this, 1000)
        }
    }

    private fun setReady() {
        conn = Conn.READY
        disconnectedSince = null          // 10분 안에 다시 붙어 데이터가 들어오면 자동 저장 타이머 해제
        if (wasReadyBefore && csv != null) {
            reconnects++
            logEvent("RECONNECT #$reconnects")
        }
        wasReadyBefore = true
        refreshAll()
    }

    // ================================================================ BLE: 권한 / 스캔
    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        // Android 13+: 알림 권한이 없으면 '기록 중' 알림이 안 보인다 (서비스 자체는 동작)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) perms += Manifest.permission.POST_NOTIFICATIONS
        // Android 9 이하: 공용 Documents 에 CSV 를 쓰려면 저장 권한이 필요
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) perms += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> {
                    setStatus("블루투스가 꺼졌습니다")
                    markDisconnected()
                    scanning = false
                    stopReconnectScan()
                    refreshConnection()
                }
                BluetoothAdapter.STATE_ON -> {
                    setStatus("블루투스가 다시 켜졌습니다")
                    if (!userInitiatedDisconnect && reconnectTarget != null && gatt == null) startReconnectScan()
                }
            }
        }
    }

    private fun registerBluetoothStateReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(bluetoothStateReceiver, filter)
    }

    private val scanTimeout = Runnable { stopScan() }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        requestNeededPermissions()
        if (!bluetoothAdapter.isEnabled) { toast("블루투스를 켜 주세요"); return }
        stopReconnectScan()
        if (scanning) return
        deviceRows.clear()
        deviceList.removeAllViews()
        scanning = true
        setStatus("${Protocol.DEVICE_NAME} / 서비스 1523 기기 검색 중…")
        val filters = listOf(
            ScanFilter.Builder().setDeviceName(Protocol.DEVICE_NAME).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build(),
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try { scanner?.startScan(filters, settings, scanCallback) } catch (e: Exception) { scanning = false; setStatus("검색 실패: ${e.message}") }
        handler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS)
        refreshConnection()
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        if (!scanning) return
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        scanning = false
        setStatus("검색 종료 — 기기 ${deviceRows.size}대")
        refreshConnection()
    }

    @SuppressLint("MissingPermission")
    private fun deviceName(d: BluetoothDevice): String = (try { d.name } catch (_: Exception) { null }) ?: "fNIRS (1523)"

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device ?: return
            val name = d.name ?: result.scanRecord?.deviceName ?: ""
            val advertised = result.scanRecord?.serviceUuids?.any { it.uuid == Protocol.SERVICE } == true
            if (name != Protocol.DEVICE_NAME && !advertised) return
            val label = "${name.ifBlank { "fNIRS (1523)" }}\n${d.address}"
            val rssi = "${result.rssi} dBm"
            val existing = deviceRows[d.address]
            if (existing != null) {
                existing.second.text = rssi
                return
            }
            val row = ui.row().apply {
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(Palette.PRIMARY_SOFT), ui.rounded(Palette.SURFACE_2, 12, Palette.BORDER), null)
                setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
                isClickable = true
                setOnClickListener { connect(d) }
            }
            row.addView(ui.text(label, 14f, Palette.TEXT), ui.lp(0, -2, 1f))
            val rssiText = ui.text(rssi, 12f, Palette.TEXT_DIM)
            row.addView(rssiText, ui.lp(-2, -2, end = 10))
            row.addView(ui.text("연결 ›", 14f, Palette.PRIMARY, bold = true))
            deviceList.addView(row, ui.lp(top = 6))
            deviceRows[d.address] = d to rssiText
            refreshConnection()
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            setStatus("검색 실패: $errorCode")
            refreshConnection()
        }
    }

    // ================================================================ BLE: 연결
    @SuppressLint("MissingPermission")
    private fun connect(d: BluetoothDevice) {
        stopScan()
        stopReconnectScan()
        closeGatt()
        userInitiatedDisconnect = false
        reconnectTarget = d
        reconnectAttempts = 0
        wasReadyBefore = csv != null && wasReadyBefore
        device = d
        conn = Conn.CONNECTING
        setStatus("${d.address} 연결 중…")
        refreshAll()
        gatt = d.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        updateKeepAlive(force = true)      // 사용자 조작 시점(포그라운드)에 서비스를 띄워 둔다
    }

    /** 사용자가 연결 해제(또는 재연결 중지)를 누른 경우 — 기록 중이면 저장 팝업을 띄우고, 자동 저장 타이머는 쓰지 않는다 */
    private fun confirmDisconnect() {
        if (csv == null) { userDisconnect(); return }
        dialog("기록 저장", "기록 중입니다. 연결을 해제하면 측정을 종료하고 지금까지의 기록을 CSV로 저장합니다.", "저장 후 연결 해제") {
            stopRecording(null)      // csv 를 먼저 닫아 두므로 이후 연결 해제는 기록에 영향 없음
            userDisconnect()
        }
    }

    private fun userDisconnect() {
        userInitiatedDisconnect = true
        reconnectTarget = null
        reconnectAttempts = 0
        stopReconnectScan()
        closeGatt()
        logEvent("DISCONNECT (manual)")
        refreshAll()
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        configChar = null; data0Char = null; data1Char = null; versionChar = null; droppedChar = null
        gattQueue.clear()
        gattOpInProgress = false
        discoveryAttempts = 0
        protoCheck = Check.WAIT; notifyCheck = Check.WAIT; configCheck = Check.WAIT; configRejected = false
        lastRxElapsed = arrayOf(0L, 0L)
        droppedCheckPending = false
        if (conn != Conn.RECONNECTING) conn = Conn.DISCONNECTED
    }

    // 끊긴 뒤 30초 grace period 동안 FW는 advertising 을 유지한다 — 그 안에 다시 붙이면 측정이 이어진다.
    @SuppressLint("MissingPermission")
    private fun startReconnectScan() {
        if (reconnectScanActive) return
        if (!bluetoothAdapter.isEnabled) { setStatus("블루투스 꺼짐 — 자동 재연결 불가"); return }
        reconnectScanActive = true
        reconnectAttempts++
        conn = Conn.RECONNECTING
        setStatus("연결 끊김 — 자동 재연결 검색 #$reconnectAttempts")
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try { scanner?.startScan(filters, settings, reconnectScanCallback) } catch (e: Exception) { setStatus("재연결 검색 실패: ${e.message}") }
        refreshAll()
    }

    @SuppressLint("MissingPermission")
    private fun stopReconnectScan() {
        if (!reconnectScanActive) return
        try { scanner?.stopScan(reconnectScanCallback) } catch (_: Exception) {}
        reconnectScanActive = false
        if (conn == Conn.RECONNECTING && gatt == null) conn = Conn.DISCONNECTED
    }

    private val reconnectScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val d = result.device ?: return
            val target = reconnectTarget
            val matches = if (target != null) d.address == target.address else {
                val name = d.name ?: result.scanRecord?.deviceName ?: ""
                name == Protocol.DEVICE_NAME || result.scanRecord?.serviceUuids?.any { it.uuid == Protocol.SERVICE } == true
            }
            if (!matches) return
            try { scanner?.stopScan(this) } catch (_: Exception) {}
            reconnectScanActive = false
            device = d
            reconnectTarget = d
            setStatus("기기를 다시 찾았습니다 (${d.address}) — 재연결 중")
            closeGatt()
            conn = Conn.RECONNECTING
            gatt = d.connectGatt(this@MainActivity, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            reconnectScanActive = false
            setStatus("재연결 검색 실패: $errorCode — 다시 시도")
            handler.postDelayed({ if (!userInitiatedDisconnect) startReconnectScan() }, 1500)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            runOnUiThread {
                if (g != gatt) return@runOnUiThread
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    reconnectAttempts = 0
                    conn = Conn.SETTING_UP
                    setStatus("연결됨 — 서비스 확인 중")
                    discoveryAttempts = 0
                    handler.postDelayed({ discoverServicesWithRetry(g, "connected") }, 700)
                    refreshAll()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val manual = userInitiatedDisconnect
                    if (!manual) conn = Conn.RECONNECTING
                    closeGatt()
                    if (manual || reconnectTarget == null) {
                        userInitiatedDisconnect = false
                        conn = Conn.DISCONNECTED
                        setStatus("연결 해제됨")
                    } else {
                        logEvent("DISCONNECT (status=$status)")
                        markDisconnected()
                        startReconnectScan()
                    }
                    refreshAll()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            runOnUiThread { onServicesReady(g, status) }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") val v = ch.value ?: ByteArray(0)
            runOnUiThread { onRead(ch.uuid, v, status) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            runOnUiThread { onRead(ch.uuid, value, status) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            runOnUiThread {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    configCheck = Check.FAIL
                    logEvent("CONFIG_WRITE_FAIL status=$status")
                }
                completeGattOp()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            runOnUiThread {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    notifyCheck = Check.FAIL
                    setStatus("notify 구독 실패 ${shortUuid(d.characteristic.uuid)}: $status")
                } else if (d.characteristic.uuid == Protocol.DATA1) notifyCheck = Check.OK
                completeGattOp()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") onNotify(ch.uuid, ch.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            onNotify(ch.uuid, value)
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            runOnUiThread {
                setStatus("Service Changed — 서비스 다시 확인")
                discoveryAttempts = 0
                clearGattQueue()
                handler.postDelayed({ discoverServicesWithRetry(g, "service changed") }, 400)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverServicesWithRetry(g: BluetoothGatt, reason: String) {
        if (g != gatt) return
        discoveryAttempts++
        val ok = g.discoverServices()
        Log.d(TAG, "discoverServices #$discoveryAttempts ($reason): $ok")
        if (!ok && discoveryAttempts < MAX_DISCOVERY_ATTEMPTS) handler.postDelayed({ discoverServicesWithRetry(g, "returned false") }, 900)
    }

    private fun cacheCharacteristics(g: BluetoothGatt): Boolean {
        configChar = null; data0Char = null; data1Char = null; versionChar = null; droppedChar = null
        for (service in g.services) for (ch in service.characteristics) when (ch.uuid) {
            Protocol.CONFIG -> configChar = ch
            Protocol.DATA0 -> data0Char = ch
            Protocol.DATA1 -> data1Char = ch
            Protocol.VERSION_CHAR -> versionChar = ch
            Protocol.DROPPED_COUNT -> droppedChar = ch
        }
        return configChar != null && data0Char != null && data1Char != null && versionChar != null
    }

    private fun onServicesReady(g: BluetoothGatt, status: Int) {
        if (g != gatt) return
        if (status != BluetoothGatt.GATT_SUCCESS || !cacheCharacteristics(g)) {
            if (discoveryAttempts < MAX_DISCOVERY_ATTEMPTS) {
                setStatus("GATT 확인 미완료 (status=$status) — 재시도")
                handler.postDelayed({ discoverServicesWithRetry(g, "incomplete") }, 900)
            } else {
                setStatus("필요한 특성(1525/1526/1527/1528)을 찾지 못했습니다")
            }
            return
        }
        clearGattQueue()
        protoCheck = Check.WAIT; notifyCheck = Check.WAIT; configCheck = Check.WAIT; configRejected = false
        version = null
        // 1) VERSION 확인 — v5 가 아니면 onRead 에서 큐를 비우고 연결을 끊는다
        versionChar?.let { ch -> gattQueue.add(GattOp("read version") { readChar(g, ch) }) }
        // 2) 첫 notify 를 놓치지 않도록 Config 보다 구독을 먼저
        enqueueEnableNotify(g, data0Char)
        enqueueEnableNotify(g, data1Char)
        // 3) Config write — 기록 중이 아니면 tick 리셋 + sync 0, 기록 중(재연결)이면 sync = 현재 tick
        // 화면 값이 FW 조건에 맞지 않으면(보내기 전 편집 중) 마지막으로 저장한 유효값을 쓴다
        val cfg = if (uiConfig.timingError() == null) uiConfig else savedConfig
        configRejected = false
        saveConfigPrefs(cfg)
        savedConfig = cfg
        enqueueConfigWrite(g, cfg, "CONNECT") {
            if (csv == null) { tick.reset(); merger.resetAll(); 0L } else tick.now()
        }
        enqueueConfigVerify(g)
        // 4) DROPPED_COUNT 기준값
        droppedChar?.let { ch -> gattQueue.add(GattOp("read dropped") { readChar(g, ch) }) }
        processNextGattOp()
        refreshAll()
    }

    @SuppressLint("MissingPermission")
    private fun readChar(g: BluetoothGatt, ch: BluetoothGattCharacteristic): Boolean = g.readCharacteristic(ch)

    @SuppressLint("MissingPermission")
    private fun enqueueEnableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic?) {
        ch ?: return
        gattQueue.add(GattOp("notify ${shortUuid(ch.uuid)}") {
            val local = g.setCharacteristicNotification(ch, true)
            val desc = ch.getDescriptor(Protocol.CCCD)
            if (!local || desc == null) {
                notifyCheck = Check.FAIL
                false
            } else {
                @Suppress("DEPRECATION")
                desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(desc)
            }
        })
    }

    /** sync 값은 큐에서 실제로 쓰는 순간에 정한다 (tick 리셋 직후 바로 써야 하므로) */
    @SuppressLint("MissingPermission")
    private fun enqueueConfigWrite(g: BluetoothGatt, cfg: MeasureConfig, reason: String, sync: () -> Long) {
        gattQueue.add(GattOp("write config ($reason)") {
            val ch = configChar ?: return@GattOp false
            val payload = cfg.encode(sync())
            lastWritten = payload
            lastWrittenCfg = cfg
            lastWriteReason = reason
            configCheck = Check.WAIT
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            ch.value = payload
            Log.d(TAG, "config write ($reason): ${payload.hex()}")
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        })
    }

    private fun enqueueConfigVerify(g: BluetoothGatt) {
        gattQueue.add(GattOp("verify config") { configChar?.let { readChar(g, it) } ?: false })
    }

    private fun onRead(uuid: UUID, v: ByteArray, status: Int) {
        val ok = status == BluetoothGatt.GATT_SUCCESS
        when (uuid) {
            Protocol.VERSION_CHAR -> {
                val ver = if (ok) Protocol.decodeVersion(v) else null
                version = ver
                if (ver != null && ver.protocol == Protocol.VERSION) {
                    protoCheck = Check.OK
                    csv?.updateInfo(fwVersion = ver.fwText)   // 기록 중 재연결 등으로 다시 읽은 경우
                    setStatus("프로토콜 v${ver.protocol} · FW ${ver.fwText} (raw ${ver.fw})")
                } else {
                    protoCheck = Check.FAIL
                    val msg = if (ver == null) "VERSION 읽기 실패 (status=$status, ${v.size}B)" else "프로토콜 v${ver.protocol} — 이 앱은 v${Protocol.VERSION} 전용입니다"
                    setStatus(msg)
                    clearGattQueue()
                    refreshAll()
                    dialog("연결할 수 없는 펌웨어", "$msg\n펌웨어 버전을 확인하세요.", null) {}
                    userInitiatedDisconnect = true
                    reconnectTarget = null
                    closeGatt()
                    conn = Conn.DISCONNECTED
                    refreshAll()
                    return
                }
            }
            Protocol.CONFIG -> {
                val w = lastWritten
                val same = ok && w != null && v.size == Protocol.CONFIG_LEN && v.copyOf(8).contentEquals(w.copyOf(8))
                val dev = if (ok) Protocol.decodeConfig(v) else null
                if (same) {
                    configCheck = Check.OK
                    configRejected = false
                    val c = lastWrittenCfg!!
                    val changed = appliedConfig != c
                    appliedConfig = c
                    appliedAt = System.currentTimeMillis()
                    csv?.updateMeta(device?.address ?: "", c)
                    if (lastWriteReason == "APPLY" || (changed && lastWriteReason == "CONNECT" && csv != null)) logEvent("CONFIG_APPLY ${c.summary()}")
                    else setStatus("측정 설정 적용 확인 (${lastWriteReason})")
                } else if (dev != null && dev.timingError() == null) {
                    // FW v1.0.7: 조건에 맞지 않는 설정은 적용하지 않고 이전 값을 유지한다 — 되읽기 값이 기기의 실제 측정 설정.
                    // 기록·CSV 헤더는 기기 값으로 남기고, 측정은 그 값으로 계속한다(준비 완료 허용).
                    configCheck = Check.FAIL
                    configRejected = true
                    val changed = appliedConfig != dev
                    appliedConfig = dev
                    appliedAt = System.currentTimeMillis()
                    csv?.updateMeta(device?.address ?: "", dev)
                    logEvent("CONFIG_REJECTED 보낸 값 ${lastWrittenCfg?.summary()} → 기기 유지값 ${dev.summary()}")
                    if (changed || lastWriteReason == "APPLY") dialog("기기가 설정을 거부했습니다",
                        "보낸 값: ${lastWrittenCfg?.summary()}\n기기 측정값: ${dev.summary()}\n\n" +
                            "기기는 이전 설정으로 계속 측정합니다. 펌웨어 버전과 설정 조건을 확인하세요.", null) {}
                } else {
                    configCheck = Check.FAIL
                    logEvent("CONFIG_VERIFY_FAIL 되읽기 ${v.hex()}")
                }
            }
            Protocol.DROPPED_COUNT -> if (ok && v.size == 4) {
                val n = Protocol.u32(v, 0)
                if (droppedBase == null) droppedBase = n
                if (droppedCheckPending) {
                    val prev = droppedLast ?: n
                    logEvent(if (n > prev) "DROP_OVERFLOW +${n - prev}" else "DROP_NOTIFY")
                    droppedCheckPending = false
                }
                droppedLast = n
            }
        }
        refreshAll()
        completeGattOp()
    }

    // notify 는 바인더 스레드에서 온다 — 수신 tick 은 여기서 바로 찍고 처리는 메인 스레드에서.
    private fun onNotify(uuid: UUID, data: ByteArray) {
        val rx = tick.now()
        val sensor = when (uuid) { Protocol.DATA0 -> 0; Protocol.DATA1 -> 1; else -> return }
        val parsed = try { Protocol.parseNotify(data) } catch (e: Protocol.PacketError) { e }
        runOnUiThread { handleRecords(sensor, data.size, parsed, rx) }
    }

    private fun handleRecords(sensor: Int, size: Int, parsed: Any, rx: Long) {
        bytesThisSecond += size
        lastRxElapsed[sensor] = SystemClock.elapsedRealtime()
        if (parsed is Protocol.PacketError) {
            merger.packetErrors++
            logEvent("PACKET_ERROR s${sensor + 1} ${parsed.message}")
            return
        }
        @Suppress("UNCHECKED_CAST")
        val recs = parsed as List<Protocol.Record>
        val (rows, events) = merger.feed(sensor, recs, rx)
        events.forEach { logEvent(it) }
        if (events.any { it.startsWith("LIT_GAP") }) checkDropped()
        csv?.let { s -> try { if (rows.isNotEmpty()) s.writeRows(rows) } catch (e: Exception) { onWriteError(e) } }
        for (r in recs) {
            if (r.dark) { darkHold[sensor] = r; continue }
            latestLit[sensor] = r
            plotSample(sensor, r)     // 다른 탭에 있어도 쌓아 두어 탭을 넘기면 바로 최근 파형이 보이게
        }
        if (conn == Conn.SETTING_UP && (configCheck == Check.OK || configRejected) && lastRxElapsed.all { it > 0 }) setReady()
    }

    /** lit 순번이 비면 DROPPED_COUNT 를 다시 읽어 늘었으면 기기 버퍼 오버플로, 그대로면 notify 누락으로 기록 */
    private fun checkDropped() {
        val g = gatt ?: return
        val ch = droppedChar ?: return
        if (droppedCheckPending) return
        droppedCheckPending = true
        gattQueue.add(GattOp("read dropped (gap)") { readChar(g, ch) })
        processNextGattOp()
    }

    private fun corrected(sensor: Int, r: Protocol.Record): IntArray {
        val d = darkHold[sensor] ?: return intArrayOf(r.red630, r.red680, r.nir)
        return intArrayOf(r.red630 - d.red630, r.red680 - d.red680, r.nir - d.nir)
    }

    private fun plotSample(sensor: Int, r: Protocol.Record) {
        val c = corrected(sensor, r)
        plots[sensor].addSample(mapOf("Red640" to c[0].toFloat(), "Red680" to c[1].toFloat(), "NIR" to c[2].toFloat()))
        val nir630 = c[2].toFloat() / max(1f, c[0].toFloat())
        val denom = c[2].toFloat() + c[1].toFloat()
        val ndi680 = if (denom <= 0f) 0f else (c[2] - c[1]) / denom
        val p = "S${sensor + 1}"
        derivedPlot.addSample(mapOf("$p NIR/640" to nir630, "$p NDI680" to ndi680))
    }

    // ================================================================ GATT 큐
    private fun clearGattQueue() {
        gattQueue.clear()
        gattOpInProgress = false
    }

    private fun processNextGattOp() {
        if (gatt == null || gattOpInProgress) return
        val op = gattQueue.removeFirstOrNull() ?: return
        gattOpInProgress = true
        val ok = try { op.run() } catch (e: Exception) {
            setStatus("GATT 동작 실패 ${op.name}: ${e.message}")
            false
        }
        if (!ok) {
            Log.w(TAG, "GATT op not started: ${op.name}")
            gattOpInProgress = false
            handler.postDelayed({ processNextGattOp() }, 150)
        }
    }

    private fun completeGattOp() {
        gattOpInProgress = false
        handler.postDelayed({ processNextGattOp() }, 60)
    }

    // ================================================================ 공통
    private fun shortUuid(uuid: UUID): String = uuid.toString().substring(4, 8)

    private fun setStatus(msg: String) {
        Log.d(TAG, msg)
        if (::statusText.isInitialized) statusText.text = msg
        logLines.addLast("${clock.format(Date())}  $msg")
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dialog(title: String, msg: String, positive: String?, onOk: () -> Unit) {
        val b = AlertDialog.Builder(this, R.style.AppDialog).setTitle(title).setMessage(msg)
        if (positive != null) b.setPositiveButton(positive) { _, _ -> onOk() }.setNegativeButton("취소", null)
        else b.setPositiveButton("확인", null)
        b.show()
    }
}
