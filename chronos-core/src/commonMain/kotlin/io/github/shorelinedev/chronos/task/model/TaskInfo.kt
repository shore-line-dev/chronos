package io.github.shorelinedev.chronos.task.model

import io.github.shorelinedev.chronos.task.TaskState

/**
 * Immutable snapshot of a task's current execution status, diagnostic metadata, and payloads.
 *
 * `TaskInfo` instances are emitted reactively by [io.github.shorelinedev.chronos.Chronos.observeTask]
 * and [io.github.shorelinedev.chronos.Chronos.observeTasksByTag] whenever a task transitions between states,
 * reports incremental progress, or completes.
 *
 * ### Lifecycle States
 * Inspect [state] to track task progress:
 * - [TaskState.ENQUEUED]: Waiting for scheduled time or prerequisite constraints.
 * - [TaskState.RUNNING]: Currently executing inside a [io.github.shorelinedev.chronos.worker.TaskWorker].
 * - [TaskState.SUCCEEDED]: Completed successfully; final output payload is available in [outputData].
 * - [TaskState.FAILED]: Terminated permanently after exhausting retry attempts.
 * - [TaskState.RETRYING]: Failed temporarily and waiting for backoff delay before running again.
 * - [TaskState.CANCELLED]: Cancelled explicitly by caller or transitively through a cancelled parent task.
 *
 * @property id The canonical UUID string identifying this task uniquely.
 * @property state The current lifecycle state of the task.
 * @property outputData The key-value payload produced upon completion or failure. Empty if running or enqueued.
 * @property progress The latest intermediate progress payload emitted by the running worker via [io.github.shorelinedev.chronos.worker.TaskWorker.setProgress].
 * @property runAttemptCount The number of times execution has been attempted for this task. Starts at `0` upon enqueue.
 */
public data class TaskInfo(
    public val id: String,
    public val state: TaskState,
    public val outputData: TaskData,
    public val progress: TaskData,
    public val runAttemptCount: Int,
    public val tags: Set<String> = emptySet(),
    public val workerClassName: String = "",
    public val uniqueName: String? = null,
    public val scheduledAt: Long = 0L,
) {
    /**
     * Convenience constructor preserving compatibility with callers supplying only core execution fields.
     */
    public constructor(
        id: String,
        state: TaskState,
        outputData: TaskData,
        progress: TaskData,
        runAttemptCount: Int,
    ) : this(
        id = id,
        state = state,
        outputData = outputData,
        progress = progress,
        runAttemptCount = runAttemptCount,
        tags = emptySet(),
        workerClassName = "",
        uniqueName = null,
        scheduledAt = 0L,
    )

    /**
     * Returns `true` if the task is in a terminal state ([TaskState.SUCCEEDED], [TaskState.FAILED], or [TaskState.CANCELLED]).
     */
    public val isFinished: Boolean
        get() = state.isFinished

    /**
     * Convenience accessor returning the `"error"` string from [outputData], if present.
     */
    public val errorMessage: String?
        get() = outputData.getString("error")
}
