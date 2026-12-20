package io.github.shorelinedev.chronos.worker

/**
 * Notification metadata used to promote a running [TaskWorker] to a foreground service on Android.
 * No-op on iOS.
 */
public data class ForegroundInfo(
    public val notificationId: Int,
    public val title: String,
    public val message: String = "",
    public val channelId: String = "chronos_foreground_work",
    public val channelName: String = "Background Tasks",
)

/**
 * Internal port for promoting/demoting an active task's foreground execution state.
 */
internal interface ForegroundDispatcher {
    suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    )

    suspend fun stopForeground(taskId: String)

    object NoOp : ForegroundDispatcher {
        override suspend fun startForeground(
            taskId: String,
            info: ForegroundInfo,
        ) = Unit

        override suspend fun stopForeground(taskId: String) = Unit
    }
}
