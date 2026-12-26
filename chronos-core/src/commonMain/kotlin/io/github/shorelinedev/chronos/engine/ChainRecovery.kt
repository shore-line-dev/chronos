package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.TaskDao
import io.github.shorelinedev.chronos.storage.TaskDependencyEntity
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.storage.getDependenciesForChildrenChunked
import io.github.shorelinedev.chronos.storage.getTasksByIdsChunked
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import kotlin.time.Clock

private val TERMINAL_STATES = setOf(TaskState.SUCCEEDED, TaskState.FAILED, TaskState.CANCELLED)

/**
 * Startup-only full-DAG recovery pass propagating terminal failures/cancellations and unblocking ready children.
 */
context(dao: TaskDao, clock: Clock)
internal suspend fun sweepChainRecovery() {
    val allDeps = dao.getAllDependencies()
    if (allDeps.isEmpty()) return

    val depsByChild = allDeps.groupBy { it.childTaskId }
    val allNodeIds = allDeps.flatMap { listOf(it.parentTaskId, it.childTaskId) }.distinct()
    val tasksById = dao.getTasksByIdsChunked(ids = allNodeIds).associateByTo(HashMap()) { it.id }
    val nowMs = clock.now().toEpochMilliseconds()

    do {
        var changed = false
        for ((childId, deps) in depsByChild) {
            val child = tasksById[childId] ?: continue
            if (child.state in TERMINAL_STATES) continue

            val parents = deps.mapNotNull { dep -> tasksById[dep.parentTaskId]?.let { dep to it } }
            if (parents.size < deps.size) continue

            if (evaluateAndUpdateChild(
                    child = child,
                    parents = parents,
                    nowMs = nowMs,
                    tasksById = tasksById
                )
            ) {
                changed = true
            }
        }
    } while (changed)
}

/**
 * Incremental BFS propagation starting from [completedTaskId] after a task reaches a terminal state.
 */
context(dao: TaskDao, clock: Clock)
internal suspend fun propagateCompletion(completedTaskId: String) {
    val nowMs = clock.now().toEpochMilliseconds()
    val queue = ArrayDeque<String>()
    val visited = HashSet<String>()
    queue.addLast(completedTaskId)

    while (queue.isNotEmpty()) {
        val currentParentId = queue.removeFirst()
        val outgoing = dao.getDependenciesForParent(parentTaskId = currentParentId)
        if (outgoing.isEmpty()) continue

        val childIds = outgoing.map { it.childTaskId }.distinct().filter { it !in visited }
        if (childIds.isEmpty()) continue

        val childrenById =
            dao.getTasksByIdsChunked(ids = childIds).associateByTo(HashMap()) { it.id }
        val allChildDeps =
            dao.getDependenciesForChildrenChunked(childIds = childIds).groupBy { it.childTaskId }
        val parentIds = allChildDeps.values.flatten().map { it.parentTaskId }.distinct()
        val parentsById = dao.getTasksByIdsChunked(ids = parentIds).associateBy { it.id }

        for (childId in childIds) {
            val child = childrenById[childId] ?: continue
            if (child.state in TERMINAL_STATES) continue

            val deps = allChildDeps[childId].orEmpty()
            val parents =
                deps.mapNotNull { dep -> parentsById[dep.parentTaskId]?.let { dep to it } }
            if (parents.size < deps.size) continue

            val changed = evaluateAndUpdateChild(
                child = child,
                parents = parents,
                nowMs = nowMs,
                tasksById = childrenById
            )
            if (changed && childrenById[childId]?.state in TERMINAL_STATES) {
                visited.add(childId)
                queue.addLast(childId)
            }
        }
    }
}

context(dao: TaskDao)
private suspend fun evaluateAndUpdateChild(
    child: TaskEntity,
    parents: List<Pair<TaskDependencyEntity, TaskEntity>>,
    nowMs: Long,
    tasksById: MutableMap<String, TaskEntity>,
): Boolean {
    val hasCancelledParent = parents.any { (_, parent) -> parent.state == TaskState.CANCELLED }

    if (hasCancelledParent) {
        if (child.state == TaskState.ENQUEUED || child.state == TaskState.RETRYING) {
            dao.updateTaskState(id = child.id, state = TaskState.CANCELLED, finishedAt = nowMs)
            tasksById[child.id] = child.copy(state = TaskState.CANCELLED, finishedAt = nowMs)
            return true
        }
        return false
    }

    val hasBlockingFailure =
        parents.any { (dep, parent) ->
            parent.state == TaskState.FAILED &&
                    dep.chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE
        }

    if (hasBlockingFailure) {
        if (child.state == TaskState.ENQUEUED) {
            dao.updateTaskState(id = child.id, state = TaskState.FAILED, finishedAt = nowMs)
            tasksById[child.id] = child.copy(state = TaskState.FAILED, finishedAt = nowMs)
            return true
        }
        return false
    }

    val allParentsDone = parents.all { (dep, parent) ->
            parent.state == TaskState.SUCCEEDED ||
                    (parent.state == TaskState.FAILED && dep.chainFailurePolicy == DependentTaskPolicy.CONTINUE_ON_FAILURE)
        }

    if (allParentsDone && child.state == TaskState.ENQUEUED) {

        val readyAt = parents.maxOf { (_, parent) -> parent.finishedAt ?: nowMs }
        val targetScheduledAt = readyAt + child.initialDelayMs

        if (child.initialDelayMs == 0L && child.scheduledAt > nowMs) {
            dao.updateScheduledAt(id = child.id, scheduledAt = nowMs)
            tasksById[child.id] = child.copy(scheduledAt = nowMs)
            return true
        } else if (child.initialDelayMs > 0L && child.scheduledAt < targetScheduledAt) {
            dao.updateScheduledAt(id = child.id, scheduledAt = targetScheduledAt)
            tasksById[child.id] = child.copy(scheduledAt = targetScheduledAt)
            return true
        }
    }

    return false
}
