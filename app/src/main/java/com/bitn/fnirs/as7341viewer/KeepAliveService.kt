package com.bitn.fnirs.as7341viewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 연결·기록 중에 앱 프로세스를 포그라운드 우선순위로 유지하는 서비스.
 *
 * BLE 연결과 CSV 기록은 MainActivity 안에서 돈다. 화면이 꺼지거나 다른 앱으로 넘어가면
 * 프로세스가 cached 상태가 되어 Android 11+ 에서는 얼려지거나(freezer) 종료될 수 있다.
 * 이 서비스가 떠 있는 동안은 프로세스가 포그라운드 서비스 우선순위라 얼려지지 않고,
 * PARTIAL_WAKE_LOCK 으로 화면이 꺼져도 CPU 가 BLE notify 를 계속 처리한다.
 */
class KeepAliveService : Service() {
    companion object {
        private const val CHANNEL_ID = "fnirs_recording"
        private const val NOTIFICATION_ID = 1523
        private const val EXTRA_TEXT = "text"
        var running = false
            private set

        /** 시작 또는 알림 문구 갱신 (이미 떠 있으면 문구만 바꾼다) */
        fun update(ctx: Context, text: String) {
            if (running) {
                ctx.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(ctx, text))
                return
            }
            val i = Intent(ctx, KeepAliveService::class.java).putExtra(EXTRA_TEXT, text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            if (running) ctx.stopService(Intent(ctx, KeepAliveService::class.java))
        }

        private fun build(ctx: Context, text: String): Notification {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = ctx.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "fNIRS 연결·기록", NotificationManager.IMPORTANCE_LOW).apply {
                            description = "기기 연결·기록 중임을 표시합니다 (화면이 꺼져도 기록 유지)"
                        }
                    )
                }
            }
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(ctx, CHANNEL_ID)
            else @Suppress("DEPRECATION") Notification.Builder(ctx)
            return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("fNIRS Visualizer")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build(this, intent?.getStringExtra(EXTRA_TEXT) ?: "연결 유지 중")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        running = true
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fnirs:recording")
                .apply { setReferenceCounted(false); acquire() }
        }
        // 프로세스가 죽으면 BLE/기록 상태도 같이 사라지므로 서비스만 다시 살리는 것은 의미가 없다
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }
}
