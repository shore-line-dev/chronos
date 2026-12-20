package io.github.shorelinedev.chronos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import io.github.shorelinedev.chronos.worker.ForegroundDispatcher
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
                Notification.Builder(this, info.channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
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

internal class AndroidForegroundDispatcher(
    private val context: Context,
) : ForegroundDispatcher {
    private val mutex = Mutex()

    override suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    ) {
        mutex.withLock {
            ChronosForegroundService.activeInfos[taskId] = info
            ChronosForegroundService.lastInfo = info
            val service = ChronosForegroundService.runningInstance
            if (service != null && ChronosForegroundService.hasStartedForeground) {
                service.promote(info = info)
                return@withLock
            }
            if (!ChronosForegroundService.pendingStart) {
                ChronosForegroundService.pendingStart = true
                val intent = Intent(context, ChronosForegroundService::class.java)
                val started =
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            context.startForegroundService(intent)
                        } else {
                            context.startService(intent)
                        }
                    }
                if (started.isFailure) {
                    ChronosForegroundService.pendingStart = false
                }
            }
        }
    }

    override suspend fun stopForeground(taskId: String) {
        mutex.withLock {
            ChronosForegroundService.activeInfos.remove(taskId)
            if (ChronosForegroundService.activeInfos.isEmpty()) {
                val service = ChronosForegroundService.runningInstance
                if (service != null && ChronosForegroundService.hasStartedForeground) {
                    service.stopForegroundCompat()
                    ChronosForegroundService.hasStartedForeground = false
                    service.stopSelf()
                }
            }
        }
    }
}
