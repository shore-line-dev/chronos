package io.github.shorelinedev.chronos.worker

import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf

/**
 * Marks internal Chronos APIs intended for sibling modules such as `chronos-testing`.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
public annotation class InternalChronosApi

/**
 * Reason a running [TaskWorker] was stopped via [TaskWorker.onStopped].
 */
public enum class StopReason {
    CANCELLED,
    TIMEOUT,
    EXPIRED,
}

internal class TaskStoppedException(
    val reason: StopReason,
) : kotlinx.coroutines.CancellationException("Task stopped: $reason")

/**
 * Base class for background work executed by Chronos.
 *
 * @property inputData Immutable input parameters delivered to this worker instance.
 */
public abstract class TaskWorker(public val inputData: TaskData = taskDataOf()) {

    /**
     * Executes the background work on a background coroutine dispatcher.
     *
     * Uncaught [Exception]s are caught by the executor and treated as [TaskResult.Failure].
     */
    public abstract suspend fun doWork(): TaskResult

    /**
     * Cleanup hook invoked inside a `NonCancellable` context when stopped due to
     * [StopReason.CANCELLED], [StopReason.TIMEOUT], or [StopReason.EXPIRED].
     */
    public open suspend fun onStopped(reason: StopReason) {}

    private var progressListener: (suspend (TaskData) -> Unit)? = null
    private var foregroundListener: (suspend (ForegroundInfo) -> Unit)? = null

    @InternalChronosApi
    public fun setProgressListener(listener: suspend (TaskData) -> Unit) {
        progressListener = listener
    }

    @InternalChronosApi
    public fun setForegroundListener(listener: suspend (ForegroundInfo) -> Unit) {
        foregroundListener = listener
    }

    /**
     * Publishes intermediate progress [data] to observers of this task.
     */
    public suspend fun setProgress(data: TaskData) {
        progressListener?.invoke(data)
    }

    /**
     * Promotes this worker to a foreground service with a persistent notification on Android.
     */
    public suspend fun setForeground(foregroundInfo: ForegroundInfo) {
        foregroundListener?.invoke(foregroundInfo)
    }
}
