package io.github.shorelinedev.chronos.task.policy

/**
 * Conflict resolution policy applied when enqueuing a task with a unique name identifier.
 *
 * Unique tasks prevent duplicate tasks from running or queuing concurrently (e.g. background syncs
 * or database cleanups).
 *
 * @see io.github.shorelinedev.chronos.Chronos.enqueueTask
 * @see io.github.shorelinedev.chronos.Chronos.enqueuePeriodicTask
 */
public enum class ExistingTaskPolicy {
    /**
     * Preserves the existing active task and drops the newly submitted task request.
     *
     * If an active task with the same unique name exists (in `ENQUEUED`, `RUNNING`, or `RETRYING` states),
     * the new request is ignored. If no active task with the name exists, the new request is enqueued.
     */
    KEEP,

    /**
     * Cancels and deletes the existing active task and replaces it with the new task request.
     *
     * The existing task is cancelled, any pending execution passes are aborted, and the new request
     * is enqueued with the unique name.
     */
    REPLACE,

    /**
     * Appends the new task to the end of the existing chain under the unique name.
     */
    APPEND,

    /**
     * Appends to an active or succeeded chain, or replaces the chain if any leaf failed or was cancelled.
     */
    APPEND_OR_REPLACE,
}
