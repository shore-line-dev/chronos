package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.worker.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlin.time.Clock

/**
 * Platform background daemon managing the active task dispatch loop and scheduled execution timing.
 *
 * Implemented across Android and Apple targets using target-optimized background scheduling.
 */
internal expect class Daemon(
    coroutineScope: CoroutineScope,
    coordinator: TaskCoordinator,
    db: ChronosDatabase,
    clock: Clock = Clock.System,
    wakeChannel: Channel<Unit> = Channel(capacity = Channel.CONFLATED),
) {
    /**
     * Starts the daemon event loop and registers background wake triggers.
     */
    fun start()

    /**
     * Stops the daemon event loop and unregisters any active background listeners.
     */
    fun stop()

    /**
     * Wakes the daemon loop immediately to re-evaluate pending tasks.
     */
    fun triggerWake()

    /**
     * Stops a running task with the given [reason], either cancelling it permanently
     * or returning it to pending state when expired by the OS.
     */
    suspend fun stopTask(
        taskId: String,
        reason: StopReason,
    )
}
