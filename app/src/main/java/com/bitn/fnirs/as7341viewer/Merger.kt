package com.bitn.fnirs.as7341viewer

import android.os.SystemClock
import com.bitn.fnirs.as7341viewer.Protocol.Record

/** 앱 공유 tick(ms). 기기에 Config(sync_tick_ms=0)를 쓰기 직전에 reset(). */
class AppTick {
    private var t0Ns = SystemClock.elapsedRealtimeNanos()
    /** tick 0 시점의 벽시계(epoch ms) — real_time 계산용 */
    var wallAtTick0Ms = System.currentTimeMillis()
        private set

    fun reset() {
        t0Ns = SystemClock.elapsedRealtimeNanos()
        wallAtTick0Ms = System.currentTimeMillis()
    }

    fun now(): Long = ((SystemClock.elapsedRealtimeNanos() - t0Ns) / 1_000_000L) and 0xFFFF_FFFFL

    fun toWallMs(tickMs: Long): Long = wallAtTick0Ms + tickMs
}

class MergedRow(
    val seq: Long,
    val dark: Boolean,
    val devTime: Long,       // 레코드 timestamp_ms (공유 tick)
    val appTick: Long,       // notify 수신 시점 app tick
    val appTickEst: Long,    // 레코드 시점 app tick 추정 (수신 시각에서 역산)
    val tickDiff: Long,      // app_tick − 패킷 마지막 레코드 ts (싱크 감시값)
) {
    val sensors = arrayOfNulls<Record>(2)
}

class SensorStats {
    var records = 0L
    var darks = 0L
    var litGaps = 0L
    var lastLitSeq: Long? = null
}

/**
 * (seq, dark) 키로 두 센서를 한 행으로 합친다 — pc_app/tedneuro_pc/merger.py 와 같은 동작.
 * 한쪽 센서가 pendingTimeoutMs 안에 안 오면 빈 칸으로 내보낸다. 출력은 dev_time 순서를 지킨다.
 */
class Merger(private val pendingTimeoutMs: Long = 5000, private val syncWindow: Int = 10) {
    val stats = arrayOf(SensorStats(), SensorStats())
    var packetErrors = 0L
    private val pending = LinkedHashMap<Pair<Long, Boolean>, Pair<MergedRow, Long>>()
    private var ready = mutableListOf<MergedRow>()
    private val sync = ArrayDeque<Long>()

    /** 최근 N 패킷 tick_diff의 최소값 (디바이스 대기 + BLE 지연 + 드리프트 중 하한) */
    val syncMin: Long? get() = sync.minOrNull()

    /** 반환: (완성된 행, 이벤트 문자열 목록) */
    fun feed(sensor: Int, records: List<Record>, appTickRx: Long): Pair<List<MergedRow>, List<String>> {
        val events = mutableListOf<String>()
        if (records.isEmpty()) return Pair(emptyList(), events)
        val lastTs = records.last().timestampMs
        val tickDiff = appTickRx - lastTs
        sync.addLast(tickDiff)
        while (sync.size > syncWindow) sync.removeFirst()

        val st = stats[sensor]
        val done = mutableListOf<MergedRow>()
        for (r in records) {
            st.records++
            if (r.dark) st.darks++ else checkLitSeq(sensor, st, r.seq)?.let { events.add(it) }
            val key = Pair(r.seq, r.dark)
            val hit = pending.remove(key)
            if (hit != null) {
                hit.first.sensors[sensor] = r
                done.add(hit.first)
            } else {
                val row = MergedRow(r.seq, r.dark, r.timestampMs, appTickRx, appTickRx - (lastTs - r.timestampMs), tickDiff)
                row.sensors[sensor] = r
                pending[key] = Pair(row, appTickRx)
            }
        }
        done.addAll(flushStale(appTickRx))
        return Pair(release(done), events)
    }

    /** 한쪽 센서가 아예 끊긴 경우에도 행이 나오도록 주기적으로 호출 */
    fun poll(nowTick: Long): List<MergedRow> {
        val stale = flushStale(nowTick)
        return if (stale.isEmpty() && ready.isEmpty()) emptyList() else release(stale)
    }

    private fun release(done: List<MergedRow>): List<MergedRow> {
        ready.addAll(done)
        ready.sortWith(compareBy<MergedRow>({ it.devTime }, { it.dark }))
        if (pending.isEmpty()) {
            val out = ready
            ready = mutableListOf()
            return out
        }
        val oldest = pending.values.minOf { it.first.devTime }
        val out = ready.takeWhile { it.devTime < oldest }
        ready = ready.drop(out.size).toMutableList()
        return out
    }

    private fun flushStale(nowTick: Long): List<MergedRow> {
        val stale = pending.filterValues { nowTick - it.second > pendingTimeoutMs }.keys.toList()
        return stale.mapNotNull { pending.remove(it)?.first }
    }

    fun flushAll(): List<MergedRow> {
        val rows = ready + pending.values.map { it.first }
        pending.clear()
        ready = mutableListOf()
        return rows.sortedWith(compareBy<MergedRow>({ it.devTime }, { it.dark }))
    }

    fun resetAll() {
        flushAll()
        sync.clear()
        packetErrors = 0
        for (i in 0..1) stats[i] = SensorStats()
    }

    private fun checkLitSeq(sensor: Int, st: SensorStats, seq: Long): String? {
        val prev = st.lastLitSeq
        st.lastLitSeq = seq
        if (prev == null || seq == prev + 1) return null
        if (seq > prev + 1) {
            val gap = seq - prev - 1
            st.litGaps += gap
            return "LIT_GAP s${sensor + 1} $prev->$seq ($gap)"
        }
        return "SEQ_RESET s${sensor + 1} $prev->$seq"
    }
}
