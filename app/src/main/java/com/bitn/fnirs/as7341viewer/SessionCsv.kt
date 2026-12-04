package com.bitn.fnirs.as7341viewer

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 세션 CSV 저장 — 측정 결과 CSV(YYYYMMDD_이름_환자번호.csv) 형식.
 *
 * - 기록 중에는 앱 내부 저장소(filesDir/sessions/<id>/)의 data.partial / events.partial 에 바로 쓴다.
 *   앱이 죽어도 partial 이 남고, 다음 실행 때 recoverOrphans()가 마저 저장한다.
 * - 메타데이터는 "Values shown are the final settings" 라서 종료 시점 설정으로 finalize()에서 맨 앞에 붙인다.
 * - 최종 파일: Documents/fnirs_rawdata/<환자번호>/<YYYYMMDD>_<이름>_<환자번호>.csv (+ _events.txt)
 *   같은 날 다시 기록하면 _2, _3 … 을 붙인다. 줄바꿈 LF, UTF-8(BOM 없음).
 *
 * 열 의미 (pc_app csv_writer.py 와 동일):
 *   - lit 행: d*_red630/680/nir, dark 행: d*_dark_*, is_dark_frame = 0/1
 *   - time_s   : 첫 데이터 행 dev_time 기준 경과 초 (소수 3자리)
 *   - event    : 데이터 행 0, 이벤트 행 1 (센서 열 0, real_time 이후 열 비움). 내용은 _events.txt
 *   - real_time: tick0 + dev_time, 로컬 시각 'yyyy-MM-dd HH:mm:ss.SSS'
 */
class SessionCsv private constructor(
    private val dir: File,
    val meta: Meta,
    private val tick: AppTick,
) {
    data class Meta(
        val baseName: String,     // 확장자 없는 파일명 (중복 번호 포함)
        val patientNo: String,
        var deviceId: String,
        var cfg: Protocol.MeasureConfig,
        var fwVersion: String = "",   // 측정 디바이스 FW 버전 (VERSION 특성 되읽기, 예: 1.0.8)
        var notes: String = "",       // 특이사항 (부착 위치·자세·수면 시작 시각 등, 기록 중 수정 가능)
    ) {
        fun toJson(): String = JSONObject().apply {
            put("baseName", baseName); put("patientNo", patientNo); put("deviceId", deviceId)
            put("integrationMs", cfg.integrationMs); put("led1", cfg.led1); put("led2", cfg.led2); put("led3", cfg.led3)
            put("cycleMs", cfg.cyclePeriodMs); put("activeMs", cfg.activeWindowMs)
            put("fwVersion", fwVersion); put("notes", notes)
        }.toString()

        companion object {
            fun fromJson(s: String): Meta = JSONObject(s).let {
                Meta(
                    it.getString("baseName"), it.getString("patientNo"), it.optString("deviceId", ""),
                    Protocol.MeasureConfig(
                        it.getInt("integrationMs"), it.getInt("led1"), it.getInt("led2"), it.getInt("led3"),
                        it.getInt("cycleMs"), it.getInt("activeMs"),
                    ),
                    it.optString("fwVersion", ""), it.optString("notes", ""),
                )
            }
        }
    }

    private val dataFos = FileOutputStream(File(dir, DATA), true)
    private val eventsFos = FileOutputStream(File(dir, EVENTS), true)
    private val data = BufferedWriter(OutputStreamWriter(dataFos, Charsets.UTF_8))
    private val events = BufferedWriter(OutputStreamWriter(eventsFos, Charsets.UTF_8))
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var dev0: Long? = null
    var rows = 0L
        private set
    var eventCount = 0L
        private set
    val displayPath: String get() = "$RELATIVE_ROOT/${meta.patientNo}/${meta.baseName}.csv"

    private fun timeS(tickMs: Long): String = dev0?.let { "%.3f".format(Locale.US, (tickMs - it) / 1000.0) } ?: ""
    private fun local(tickMs: Long): String = timeFmt.format(Date(tick.toWallMs(tickMs)))

    fun writeRows(list: List<MergedRow>) {
        val sb = StringBuilder()
        for (r in list) {
            if (dev0 == null) dev0 = r.devTime
            val cells = arrayOfNulls<Any>(COLUMNS.size)
            cells[0] = timeS(r.devTime)
            val base = if (r.dark) 8 else 1          // d1 lit 열 시작 1, d1 dark 열 시작 8
            r.sensors.forEachIndexed { s, rec ->
                if (rec != null) {
                    val i = base + 3 * s
                    cells[i] = rec.red630; cells[i + 1] = rec.red680; cells[i + 2] = rec.nir
                }
            }
            cells[7] = if (r.dark) 1 else 0
            cells[14] = 0
            cells[15] = local(r.devTime)
            cells[16] = r.devTime
            cells[17] = r.appTick
            cells[18] = r.appTickEst
            cells[19] = r.tickDiff
            cells.joinTo(sb, ",") { it?.toString() ?: "" }
            sb.append(LF)
            rows++
        }
        data.write(sb.toString())
    }

    fun writeEvent(text: String) {
        val now = tick.now()
        val ts = timeS(now)                         // 첫 데이터 행 전 이벤트는 기준이 없어 비움
        val cells = Array(COLUMNS.size) { "" }
        cells[0] = ts
        for (i in 1 until EVENT_COL) cells[i] = "0"  // 센서·is_dark_frame 열 0
        cells[EVENT_COL] = "1"
        data.write(cells.joinToString(",") + LF)
        events.write("${local(now)}\t$ts\t$text$LF")
        eventCount++
    }

    /** 설정이 바뀔 때마다 호출 — 앱이 죽어도 마지막 설정으로 메타데이터를 쓸 수 있게 저장해 둔다. */
    fun updateMeta(deviceId: String, cfg: Protocol.MeasureConfig) {
        if (deviceId.isNotEmpty()) meta.deviceId = deviceId
        meta.cfg = cfg
        File(dir, META).writeText(meta.toJson())
    }

    /** FW 버전·특이사항이 바뀌면 호출 — null 인 항목은 그대로 둔다. 종료(finalize) 때 CSV 헤더에 들어간다. */
    fun updateInfo(fwVersion: String? = null, notes: String? = null) {
        if (!fwVersion.isNullOrEmpty()) meta.fwVersion = fwVersion
        if (notes != null) meta.notes = notes
        File(dir, META).writeText(meta.toJson())
    }

    fun flush() { data.flush(); events.flush() }

    /** flush 는 OS 캐시까지만 보낸다 — 갑자기 전원이 꺼져도 남도록 주기적으로(30초) 디스크에 동기화 */
    fun sync() {
        flush()
        dataFos.fd.sync()
        eventsFos.fd.sync()
    }

    fun close() {
        try { data.close() } catch (_: IOException) {}
        try { events.close() } catch (_: IOException) {}
    }

    companion object {
        val COLUMNS = listOf(
            "time_s",
            "d1_red630", "d1_red680", "d1_nir",
            "d2_red630", "d2_red680", "d2_nir",
            "is_dark_frame",
            "d1_dark_red630", "d1_dark_red680", "d1_dark_nir",
            "d2_dark_red630", "d2_dark_red680", "d2_dark_nir",
            "event", "real_time", "dev_time", "app_tick", "app_tick_est", "tick_diff",
        )
        private val EVENT_COL = COLUMNS.indexOf("event")
        private const val LF = "\n"
        private const val DATA = "data.partial"
        private const val EVENTS = "events.partial"
        private const val META = "meta.json"
        val RELATIVE_ROOT = "${Environment.DIRECTORY_DOCUMENTS}/fnirs_rawdata"

        private fun sessionsRoot(ctx: Context) = File(ctx.filesDir, "sessions")

        fun safe(name: String): String = name.trim().replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").ifEmpty { "unknown" }

        /** 특이사항 한 칸: 줄바꿈은 " / "로 바꾸고, 쉼표·따옴표가 있으면 CSV 규칙대로 큰따옴표로 감싼다(헤더 줄 수 유지). */
        private fun csvField(s: String): String {
            val one = s.trim().replace(Regex("\\s*[\\r\\n]+\\s*"), " / ")
            return if (one.any { it == ',' || it == '"' }) "\"" + one.replace("\"", "\"\"") + "\"" else one
        }

        fun start(
            ctx: Context, tick: AppTick, name: String, patientNo: String, start: Date,
            deviceId: String, cfg: Protocol.MeasureConfig, fwVersion: String = "", notes: String = "",
        ): SessionCsv {
            val pno = safe(patientNo)
            val base = "${SimpleDateFormat("yyyyMMdd", Locale.US).format(start)}_${safe(name)}_$pno"
            val dir = File(sessionsRoot(ctx), start.time.toString()).apply { mkdirs() }
            val pendingNames = sessionsRoot(ctx).listFiles()?.mapNotNull { d ->
                runCatching { Meta.fromJson(File(d, META).readText()).baseName }.getOrNull()
            }?.toSet() ?: emptySet()
            var n = 1
            var baseName: String
            while (true) {
                baseName = if (n == 1) base else "${base}_$n"
                if (baseName !in pendingNames && !exists(ctx, pno, "$baseName.csv")) break
                n++
            }
            val meta = Meta(baseName, pno, deviceId, cfg, fwVersion, notes)
            File(dir, META).writeText(meta.toJson())
            return SessionCsv(dir, meta, tick)
        }

        /** partial → Documents 로 최종 저장. 오래 걸릴 수 있어 백그라운드 스레드에서 부른다. 반환: 표시용 경로 */
        fun finalize(ctx: Context, s: SessionCsv): String {
            s.close()
            return finalizeDir(ctx, s.dir, s.meta)
        }

        /** 이전 실행에서 남은 세션 폴더 — 새 기록을 시작하기 전에(onCreate) 메인 스레드에서 목록만 잡아 둔다. */
        fun orphanDirs(ctx: Context): List<File> = sessionsRoot(ctx).listFiles()?.filter { it.isDirectory } ?: emptyList()

        /** 이전 실행에서 저장을 못 끝낸 세션을 마저 저장한다. 반환: 저장한 파일 경로 목록 */
        fun recoverOrphans(ctx: Context, dirs: List<File>): List<String> {
            return dirs.mapNotNull { d ->
                val meta = runCatching { Meta.fromJson(File(d, META).readText()) }.getOrNull()
                if (meta == null) { d.deleteRecursively(); null } else runCatching { finalizeDir(ctx, d, meta) }.getOrNull()
            }
        }

        private fun finalizeDir(ctx: Context, dir: File, meta: Meta): String {
            val cfg = meta.cfg
            // 헤더 10줄(열 이름 줄 제외): 12/04 FW 버전·특이사항 2줄 추가. 분석 스크립트는 'time_s'로 시작하는 줄을 찾아 읽는다.
            val header = buildString {
                append("device id,${meta.deviceId}$LF")
                append("firmware version,${meta.fwVersion.ifEmpty { "unknown" }}$LF")
                append("Settings basis,Values shown are the final settings$LF")
                append("640nm LED,${cfg.led1}%$LF")
                append("680nm LED,${cfg.led2}%$LF")
                append("980nm LED,${cfg.led3}%$LF")
                // FW v1.0.7 의미로 라벨을 바꿨다. 값은 기기 되읽기 기준.
                // 적분 = Active (LED는 이 동안만 켜짐), Cycle = 640/680/980(+dark) 전체 주기.
                append("Light Integration time (per LED),${cfg.activeWindowMs} ms$LF")
                append("Measurement cycle period (all 3 LEDs + dark),${cfg.cyclePeriodMs} ms$LF")
                append("Active window (= integration per LED),${cfg.activeWindowMs} ms$LF")
                append("notes,${csvField(meta.notes)}$LF")
                append(COLUMNS.joinToString(",") + LF)
            }
            var baseName = meta.baseName
            var n = 2
            while (exists(ctx, meta.patientNo, "$baseName.csv")) baseName = "${meta.baseName}_${n++}"

            // CSV·이벤트 파일 둘 다 다 쓴 다음에만 공개(commit)한다. 중간에 실패하면 만든 파일을 지우고
            // 내부 partial 은 그대로 남겨 다음 실행 때 다시 시도한다 — 잘린 파일이나 중복 파일이 남지 않게.
            val outs = mutableListOf<OutTarget>()
            try {
                outs += openOut(ctx, meta.patientNo, "$baseName.csv", "text/csv").also { t ->
                    t.stream.use { out ->
                        out.write(header.toByteArray(Charsets.UTF_8))
                        File(dir, DATA).takeIf { it.exists() }?.inputStream()?.use { it.copyTo(out, 1 shl 16) }
                    }
                }
                outs += openOut(ctx, meta.patientNo, "${baseName}_events.txt", "text/plain").also { t ->
                    t.stream.use { out ->
                        out.write("real_time\ttime_s\tevent$LF".toByteArray(Charsets.UTF_8))
                        File(dir, EVENTS).takeIf { it.exists() }?.inputStream()?.use { it.copyTo(out) }
                    }
                }
                outs.forEach { it.commit() }
            } catch (e: Exception) {
                outs.forEach { runCatching { it.abort() } }
                throw e
            }
            dir.deleteRecursively()
            return "$RELATIVE_ROOT/${meta.patientNo}/$baseName.csv"
        }

        /** 최종 파일 하나. commit() 전까지는 다른 앱·PC(USB)에 보이지 않는다 (API29+ IS_PENDING). */
        private class OutTarget(val stream: OutputStream, val commit: () -> Unit, val abort: () -> Unit)

        private fun exists(ctx: Context, pno: String, fileName: String): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rel = "$RELATIVE_ROOT/$pno/"
                ctx.contentResolver.query(
                    MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(rel, fileName), null,
                )?.use { return it.count > 0 }
                return false
            }
            @Suppress("DEPRECATION")
            return File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "fnirs_rawdata/$pno/$fileName").exists()
        }

        // Android 10+(API29) scoped storage 에서는 공용 Documents 에 File API로 못 쓰므로 MediaStore 를 쓴다
        // (권한 불필요, 파일 관리자에서 바로 보임). API29 미만은 File API 직접 접근.
        private fun openOut(ctx: Context, pno: String, fileName: String, mime: String): OutTarget {
            val cr = ctx.contentResolver
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$RELATIVE_ROOT/$pno")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = cr.insert(MediaStore.Files.getContentUri("external"), values)
                    ?: throw IOException("MediaStore insert failed")
                val stream = (try { cr.openOutputStream(uri, "w") } catch (_: Exception) { null })
                    ?: run { cr.delete(uri, null, null); throw IOException("openOutputStream failed") }
                return OutTarget(
                    stream,
                    commit = {
                        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                        if (cr.update(uri, done, null, null) < 1) throw IOException("MediaStore commit failed")
                    },
                    abort = { cr.delete(uri, null, null) },
                )
            }
            @Suppress("DEPRECATION")
            val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "fnirs_rawdata/$pno")
            if (!d.exists() && !d.mkdirs()) throw IOException("폴더를 만들 수 없습니다 (저장 권한 확인): ${d.absolutePath}")
            val f = File(d, fileName)
            return OutTarget(
                FileOutputStream(f),
                // File API 로 쓴 파일은 미디어 스캔을 해야 PC(USB 연결)에서 바로 보인다
                commit = { MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null) },
                abort = { f.delete() },
            )
        }
    }
}
