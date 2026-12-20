package com.lopro.video

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps conversions running when the app is in the background or the screen is off:
 * a notification with the progress and a "Отменить всё" button. Stops by itself when the queue is empty.
 */
class ConvertService : Service() {

    companion object {
        private const val CHANNEL = "convert"
        private const val CHANNEL_DONE = "convert_done"
        private const val NOTIFICATION_ID = 41
        private const val DONE_ID = 42
        private const val ACTION_CANCEL = "com.lopro.video.CANCEL_CONVERT"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ConvertService::class.java))
            } catch (_: Exception) {
                // not allowed right now (e.g. started from the background): jobs still run while the app is open
            }
        }

        /** "Готово" message when the queue finished while the converter screen was not shown. */
        fun notifyFinished(context: Context, title: String, text: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            createChannels(context)
            val n = NotificationCompat.Builder(context, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_convert)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
            try {
                context.getSystemService(NotificationManager::class.java).notify(DONE_ID, n)
            } catch (_: Exception) {
            }
        }

        private fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Конвертация", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Ход конвертации файлов"
                setShowBadge(false)
            })
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Конвертация завершена", NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, ConverterActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false

    private val tick = object : Runnable {
        override fun run() {
            if (!Converter.busy) {
                stopNow()
                return
            }
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build())
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) Converter.cancelAll()
        createChannels(this)
        val notification = build()
        try {
            when {
                Build.VERSION.SDK_INT >= 35 ->
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
                Build.VERSION.SDK_INT >= 29 ->
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else -> startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoProVideo:convert")
                .apply { acquire(6 * 60 * 60 * 1000L) }
            handler.postDelayed(tick, 1000)
        }
        return START_NOT_STICKY
    }

    /** Android 15+: long media processing is limited to 6 hours a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Converter.cancelAll()
        stopNow()
    }

    private fun build(): Notification {
        val job = Converter.active
        val waiting = Converter.waitingCount
        val title = if (job != null) "Конвертирую: ${job.title}" else "Конвертер"
        val text = buildString {
            if (job != null) append("${(job.progress * 100).toInt()}%")
            if (waiting > 0) append(if (isEmpty()) "В очереди: $waiting" else " · в очереди ещё $waiting")
        }.ifEmpty { "Подготовка…" }
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, ConvertService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_convert)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, ((job?.progress ?: 0f) * 100).toInt(), job == null)
            .setContentIntent(openApp(this))
            .addAction(0, "Отменить всё", cancel)
            .build()
    }

    private fun stopNow() {
        handler.removeCallbacks(tick)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        started = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
