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
