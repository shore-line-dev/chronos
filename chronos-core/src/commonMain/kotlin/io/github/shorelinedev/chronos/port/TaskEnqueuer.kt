package io.github.shorelinedev.chronos.port

import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest

/**
 * Internal port for persisting and scheduling task requests.
 */
internal interface TaskEnqueuer {
    fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    )

    fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    )

    fun enqueue(graph: TaskGraph)

    fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    )

    suspend fun awaitPendingMutations() {}
}
