package io.github.shorelinedev.chronos.scheduler

import io.github.shorelinedev.chronos.storage.TaskDao
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy

internal sealed interface Placement {
    data object Keep : Placement

    data class Fresh(val cancelIds: List<String> = emptyList()) : Placement

    data class Append(val parentIds: List<String>) : Placement
}

/**
 * Applies [ExistingTaskPolicy] to the work already stored under a name. Reads only; changes nothing.
 */
internal object ExistingPolicyResolver {

    suspend fun resolve(
        dao: TaskDao,
        name: String,
        policy: ExistingTaskPolicy,
    ): Placement =
        when (policy) {
            ExistingTaskPolicy.KEEP ->
                if (activeIds(dao, name).isEmpty()) Placement.Fresh() else Placement.Keep

            ExistingTaskPolicy.REPLACE -> Placement.Fresh(cancelIds = activeIds(dao, name))

            ExistingTaskPolicy.APPEND, ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                val leaves = dao.getLeavesByName(name = name)
                val broken =
                    policy == ExistingTaskPolicy.APPEND_OR_REPLACE &&
                            leaves.any { it.state == TaskState.FAILED || it.state == TaskState.CANCELLED }
                when {
                    broken -> Placement.Fresh(cancelIds = activeIds(dao, name))
                    leaves.isEmpty() -> Placement.Fresh()
                    else -> Placement.Append(parentIds = leaves.map { it.id })
                }
            }
        }

    private suspend fun activeIds(
        dao: TaskDao,
        name: String,
    ): List<String> = dao.getActiveTasksByName(
        name = name,
        states = listOf(TaskState.ENQUEUED, TaskState.RUNNING, TaskState.RETRYING)
    ).map { it.id }

}