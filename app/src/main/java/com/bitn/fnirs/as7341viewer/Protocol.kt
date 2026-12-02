package com.bitn.fnirs.as7341viewer

import java.util.UUID

/**
 * TedNeuro fNIRS 프로토콜 v5 (FW v1.0.1~) — pc_app/tedneuro_pc/protocol.py 와 같은 규칙.
 * 2026-12-02: FW v1.0.7 CONFIG 규칙(Cycle > 4 x (Active + 20), 조건 밖이면 기기가 통째로 거부) 반영.
 * 모든 멀티바이트 필드는 little-endian.
 */
object Protocol {
    const val VERSION = 5
    const val DEVICE_NAME = "nRF_fNIRS_Sys_v2"

    private fun uuid(short: Int): UUID = UUID.fromString("%08x-1212-efde-1523-785feabcd123".format(short))

    val SERVICE: UUID = uuid(0x1523)        // 광고에 실림 → 스캔 필터
    val CONFIG: UUID = uuid(0x1525)         // R/W 12B
    val DATA0: UUID = uuid(0x1526)          // Notify, 센서 1 (CSV d1)
    val DATA1: UUID = uuid(0x1527)          // Notify, 센서 2 (CSV d2)
    val VERSION_CHAR: UUID = uuid(0x1528)   // R 4B: fw_version u16 + protocol_version u16
    val DROPPED_COUNT: UUID = uuid(0x152A)  // R 4B: 링버퍼 오버플로 누적 카운트 u32
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val CONFIG_LEN = 12
    const val RECORD_SIZE = 14
    const val DARK_FLAG = 0x8000_0000L
    const val SEQ_MASK = 0x7FFF_FFFFL

    fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    fun u32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or ((b[i + 3].toLong() and 0xFF) shl 24)

    private fun put16(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v ushr 8).toByte() }
    private fun put32(b: ByteArray, i: Int, v: Long) { for (k in 0..3) b[i + k] = (v ushr (8 * k)).toByte() }

    // ---- FW v1.0.7 측정 타이밍 규칙 (FW config_app.h MEAS_TIMING_IS_VALID 와 같게 유지)
    // Cycle = 640 → 680 → 980 (+3번에 1번 dark) 슬롯을 시작하는 주기, Active = LED 1개의 적분 시간.
    // Cycle 이 슬롯 4개 x (Active + 마진)보다 반드시 커야 하고, 아니면 FW가 설정을 통째로 적용하지 않는다.
    const val SLOTS_PER_CYCLE = 4
    const val SLOT_MARGIN_MS = 20
    const val ACTIVE_MIN_MS = 10
    const val ACTIVE_MAX_MS = 250
    const val CYCLE_MIN_MS = 100

    /** 이 Cycle 에서 쓸 수 있는 최대 Active (없으면 ACTIVE_MIN_MS 미만 값). */
    fun maxActiveFor(cycleMs: Int): Int =
        minOf(ACTIVE_MAX_MS, (cycleMs - 1) / SLOTS_PER_CYCLE - SLOT_MARGIN_MS)

    /** 이 Active 에 필요한 최소 Cycle. */
    fun minCycleFor(activeMs: Int): Int =
        maxOf(CYCLE_MIN_MS, SLOTS_PER_CYCLE * (activeMs + SLOT_MARGIN_MS) + 1)

    /** UI 단위(ms, %)로 들고 있다가 encode() 때 프로토콜 값으로 바꾼다. */
    data class MeasureConfig(
        val integrationMs: Int = 50,     // FW v1.0.5+ 는 offset 0 을 쓰지 않는다 — 항상 activeWindowMs 와 같게 둔다(CSV 표기용)
        val led1: Int = 25,          // 640 nm
        val led2: Int = 50,          // 680 nm
        val led3: Int = 75,          // 980 nm
        val cyclePeriodMs: Int = 300,    // 3파장(+dark) 전체 주기 — FW 기본값과 같음
        val activeWindowMs: Int = 50,    // LED 1개의 적분 시간
    ) {
        /** offset 0 (FW 미사용) — 예전 FW 호환용으로 round(active / 20)을 넣는다. */
        val integrationValue: Int get() = Math.round(activeWindowMs / 20f).coerceIn(1, 255)

        /** FW v1.0.7 규칙에 맞지 않으면 이유, 맞으면 null. */
        fun timingError(): String? = when {
            listOf(led1, led2, led3).any { it !in 0..100 } -> "LED 출력은 0~100% 입니다"
            activeWindowMs < ACTIVE_MIN_MS || activeWindowMs > ACTIVE_MAX_MS ->
                "Active 는 $ACTIVE_MIN_MS~$ACTIVE_MAX_MS ms 입니다"
            cyclePeriodMs < CYCLE_MIN_MS || cyclePeriodMs > 0xFFFF -> "Cycle 은 $CYCLE_MIN_MS~65535 ms 입니다"
            cyclePeriodMs <= SLOTS_PER_CYCLE * (activeWindowMs + SLOT_MARGIN_MS) ->
                "Cycle 이 ${SLOTS_PER_CYCLE} × (Active + $SLOT_MARGIN_MS) = ${SLOTS_PER_CYCLE * (activeWindowMs + SLOT_MARGIN_MS)} ms 보다 커야 합니다 " +
                    "(Cycle ${cyclePeriodMs} 이면 Active ≤ ${maxActiveFor(cyclePeriodMs)}, Active ${activeWindowMs} 이면 Cycle ≥ ${minCycleFor(activeWindowMs)})"
            else -> null
        }

        fun encode(syncTickMs: Long): ByteArray {
            val b = ByteArray(CONFIG_LEN)
            b[0] = integrationValue.toByte()
            b[1] = led1.coerceIn(0, 100).toByte()
            b[2] = led2.coerceIn(0, 100).toByte()
            b[3] = led3.coerceIn(0, 100).toByte()
            put16(b, 4, cyclePeriodMs.coerceIn(1, 0xFFFF))
            put16(b, 6, activeWindowMs.coerceIn(1, 0xFFFF))   // 잘라서 맞추지 않는다 — 검사는 timingError()
            put32(b, 8, syncTickMs and 0xFFFF_FFFFL)
            return b
        }

        fun summary(): String = "LED $led1/$led2/$led3% · Cycle ${cyclePeriodMs}ms(3파장 전체) · Active ${activeWindowMs}ms/LED(적분)"
    }

    /** CONFIG 되읽기 값(기기가 실제로 쓰는 값)을 UI 단위로. 길이가 다르면 null. */
    fun decodeConfig(b: ByteArray): MeasureConfig? {
        if (b.size != CONFIG_LEN) return null
        val active = u16(b, 6)
        return MeasureConfig(active, b[1].toInt() and 0xFF, b[2].toInt() and 0xFF, b[3].toInt() and 0xFF, u16(b, 4), active)
    }

    data class Version(val fw: Int, val protocol: Int) {
        // FW config_app.h FW_VERSION_PACKED = MAJOR(4bit) | MINOR(4bit) | PATCH(8bit) — 예: 0x1007 = 1.0.7
        val fwText: String get() = "${(fw shr 12) and 0xF}.${(fw shr 8) and 0xF}.${fw and 0xFF}"
    }

    fun decodeVersion(b: ByteArray): Version? = if (b.size == 4) Version(u16(b, 0), u16(b, 2)) else null

    data class Record(
        val timestampMs: Long,   // 공유 tick, 센서 읽기 완료 시점
        val seq: Long,           // bit0~30
        val dark: Boolean,       // bit31
        val red630: Int,
        val red680: Int,
        val nir: Int,
    )

    class PacketError(msg: String) : Exception(msg)

    /** 헤더 1B(sample_count) + 14B x N. 길이와 sample_count가 안 맞으면 PacketError. */
    fun parseNotify(b: ByteArray): List<Record> {
        if (b.size < 1 + RECORD_SIZE) throw PacketError("notify 길이 ${b.size}B — 최소 15B")
        val n = b[0].toInt() and 0xFF
        if (n == 0 || b.size != 1 + RECORD_SIZE * n) throw PacketError("notify 길이 ${b.size}B, sample_count $n 불일치")
        return List(n) { i ->
            val o = 1 + RECORD_SIZE * i
            val sf = u32(b, o + 4)
            Record(u32(b, o), sf and SEQ_MASK, (sf and DARK_FLAG) != 0L, u16(b, o + 8), u16(b, o + 10), u16(b, o + 12))
        }
    }

    fun ByteArray.hex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
