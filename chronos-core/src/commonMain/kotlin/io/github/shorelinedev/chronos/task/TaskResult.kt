package io.github.shorelinedev.chronos.task

import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf

/**
 * Terminal or retry outcome returned by a [io.github.shorelinedev.chronos.worker.TaskWorker] upon completing [io.github.shorelinedev.chronos.worker.TaskWorker.doWork].
 *
 * The coordinator inspects the returned [TaskResult] to orchestrate state transitions, retry scheduling,
 * chain advancement, and periodic rescheduling.
 *
 * @see Success
 * @see Failure
 * @see Retry
 */
public sealed class TaskResult {

    /**
     * Indicates that the worker completed its execution successfully.
     *
     * Transitions the task to [TaskState.SUCCEEDED], stores [outputData] in the database,
     * triggers any downstream dependent tasks waiting in a [TaskGraph], and reschedules recurring
     * runs if the task is periodic.
     *
     * @property outputData Optional key-value payload containing results or telemetry produced by the worker.
     */
    public data class Success(public val outputData: TaskData = taskDataOf()) : TaskResult()

    /**
     * Indicates that the worker encountered an unrecoverable failure.
     *
     * Transitions the task to [TaskState.FAILED] and persists [outputData] for diagnostic inspection.
     * If the task is part of a [TaskGraph], downstream tasks are halted or continued depending on
     * [io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy].
     *
     * If the task is a [io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest], the task is
     * automatically rescheduled for its next period interval in the `ENQUEUED` state after recording the failure.
     *
     * @property outputData Optional diagnostic payload containing error messages, stack details, or failure context.
     */
    public data class Failure(public val outputData: TaskData = taskDataOf()) : TaskResult()

    /**
     * Indicates that the worker encountered a transient failure and requests a retry.
     *
     * If the task has remaining retries (`runAttemptCount <= maxRetries`), Chronos calculates
     * a retry delay using the configured [io.github.shorelinedev.chronos.task.policy.BackoffPolicy],
     * transitions the task to [TaskState.RETRYING], and updates the scheduled wake time.
     *
     * If all retries are exhausted, the task is marked as permanently [TaskState.FAILED].
     */
    public data object Retry : TaskResult()
}
