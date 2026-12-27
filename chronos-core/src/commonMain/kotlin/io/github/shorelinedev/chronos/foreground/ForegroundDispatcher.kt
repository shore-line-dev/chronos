package io.github.shorelinedev.chronos.foreground

import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.worker.ForegroundInfo

internal expect class ForegroundDispatcher(
    support: PlatformSupport,
    onExpired: (Set<String>) -> Unit = {},
) {
    suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    )

    suspend fun stopForeground(taskId: String)
}
