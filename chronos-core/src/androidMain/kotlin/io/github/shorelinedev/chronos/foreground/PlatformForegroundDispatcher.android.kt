package io.github.shorelinedev.chronos.foreground

import android.content.Intent
import android.os.Build
import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.worker.ForegroundDispatcher
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal actual class PlatformForegroundDispatcher actual constructor(
    support: PlatformSupport,
    onExpired: (Set<String>) -> Unit,
) : ForegroundDispatcher {
    private val context = support.context.applicationContext
    private val mutex = Mutex()

    init {
        ChronosForegroundService.onExpiredCallback = onExpired
    }

    actual override suspend fun startForeground(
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

    actual override suspend fun stopForeground(taskId: String) {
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
