package io.github.shorelinedev.chronos.foreground

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import java.util.concurrent.ConcurrentHashMap

/**
 * Android [Service] hosting foreground notifications for long-running [io.github.shorelinedev.chronos.worker.TaskWorker]s.
 */
public class ChronosForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val current = activeInfos.values.firstOrNull()
        val infoToShow = current ?: lastInfo ?: DEFAULT_FOREGROUND_INFO
        promote(info = infoToShow)
        hasStartedForeground = true
        pendingStart = false

        if (activeInfos.isEmpty()) {
            stopForegroundCompat()
            hasStartedForeground = false
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    internal fun promote(info: ForegroundInfo) {

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel =
                NotificationChannel(
                    info.channelId,
                    info.channelName,
                    NotificationManager.IMPORTANCE_LOW,
                )
            nm.createNotificationChannel(channel)
        }

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this@ChronosForegroundService, info.channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this@ChronosForegroundService)
            }

        val notification =
            builder
                .setContentTitle(info.title)
                .setContentText(info.message)
                .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                info.notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(info.notificationId, notification)
        }
    }

    internal fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        val expired = activeInfos.keys.toSet()
        activeInfos.clear()
        stopForegroundCompat()
        hasStartedForeground = false
        pendingStart = false
        stopSelf(startId)
        if (expired.isNotEmpty()) {
            onExpiredCallback?.invoke(expired)
        }
    }

    internal companion object {
        private val DEFAULT_FOREGROUND_INFO =
            ForegroundInfo(
                notificationId = 0x4348524F,
                title = "Background task",
            )

        val activeInfos: ConcurrentHashMap<String, ForegroundInfo> = ConcurrentHashMap()

        @Volatile
        var lastInfo: ForegroundInfo? = null

        @Volatile
        var runningInstance: ChronosForegroundService? = null

        @Volatile
        var hasStartedForeground: Boolean = false

        @Volatile
        var pendingStart: Boolean = false

        @Volatile
        var onExpiredCallback: ((Set<String>) -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
    }

    override fun onDestroy() {
        if (runningInstance === this) {
            runningInstance = null
            hasStartedForeground = false
            pendingStart = false
        }
        super.onDestroy()
    }
}
