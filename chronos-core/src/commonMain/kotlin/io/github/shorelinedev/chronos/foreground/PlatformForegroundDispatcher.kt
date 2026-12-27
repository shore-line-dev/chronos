package io.github.shorelinedev.chronos.foreground

import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.worker.ForegroundDispatcher
import io.github.shorelinedev.chronos.worker.ForegroundInfo

internal expect class PlatformForegroundDispatcher(
    support: PlatformSupport,
    onExpired: (Set<String>) -> Unit = {},
) : ForegroundDispatcher {
    override suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    )

    override suspend fun stopForeground(taskId: String)
}
