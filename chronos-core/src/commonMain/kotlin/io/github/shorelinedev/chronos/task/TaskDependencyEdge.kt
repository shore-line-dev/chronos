package io.github.shorelinedev.chronos.task

import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy

/**
 * Directed dependency edge from an upstream parent task to a downstream child task in a [TaskGraph].
 *
 * The child task remains blocked until the parent reaches a terminal state, subject to [failurePolicy].
 *
 * @property parentTaskId Canonical ID of the upstream parent task.
 * @property childTaskId Canonical ID of the downstream child task.
 * @property failurePolicy Failure propagation policy applied if the parent task fails.
 */
public data class TaskDependencyEdge(
    public val parentTaskId: String,
    public val childTaskId: String,
    public val failurePolicy: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
)
