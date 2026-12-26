package io.github.shorelinedev.chronos.scheduler

import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.TaskDependencyEntity
import io.github.shorelinedev.chronos.storage.TaskTagEntity
import io.github.shorelinedev.chronos.storage.mapper.toEntity
import io.github.shorelinedev.chronos.task.CyclicDependencyException
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.request.TaskRequest
import kotlin.time.Clock

/**
 * Turns task requests into rows and writes them.
 */
internal class TaskInserter(
    private val db: ChronosDatabase,
    private val clock: Clock,
) {
    /** Throws if any of [requests] reuses a stored ID. */
    suspend fun requireNewIds(requests: List<TaskRequest>) {
        requests.forEach {
            if (db.taskDao().taskExists(id = it.id)) {
                throw CyclicDependencyException("Task '${it.id}' already exists in graph.")
            }
        }
    }

    suspend fun insert(
        request: TaskRequest,
        uniqueName: String,
        parentIds: List<String> = emptyList(),
    ) {
        insertAll(
            requests = listOf(request),
            uniqueName = uniqueName,
            edges = bridge(parentIds = parentIds, childIds = listOf(request.id)),
        )
    }

    suspend fun insert(
        graph: TaskGraph,
        uniqueName: String?,
        parentIds: List<String> = emptyList(),
    ) {
        val graphEdges =
            graph.edges.map {
                TaskDependencyEntity(
                    parentTaskId = it.parentTaskId,
                    childTaskId = it.childTaskId,
                    chainFailurePolicy = it.failurePolicy,
                )
            }
        val childIds = graph.edges.mapTo(HashSet()) { it.childTaskId }
        val requests = graph.topologicalOrder()
        val rootIds = requests.map { it.id }.filter { it !in childIds }
        insertAll(
            requests = requests,
            uniqueName = uniqueName,
            edges = graphEdges + bridge(parentIds = parentIds, childIds = rootIds),
        )
    }

    private fun bridge(
        parentIds: List<String>,
        childIds: List<String>,
    ): List<TaskDependencyEntity> =
        parentIds.flatMap { parentId ->
            childIds.map { childId ->
                TaskDependencyEntity(
                    parentTaskId = parentId,
                    childTaskId = childId,
                    chainFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                )
            }
        }

    private suspend fun insertAll(
        requests: List<TaskRequest>,
        uniqueName: String?,
        edges: List<TaskDependencyEntity>,
    ) {
        val nowMs = clock.now().toEpochMilliseconds()
        db.taskDao().insertChain(
            tasks =
                requests.map {
                    it.toEntity(
                        scheduledAt = nowMs + it.initialDelay.inWholeMilliseconds,
                        uniqueName = uniqueName,
                    )
                },
            tags = requests.flatMap { request -> request.tags.map { TaskTagEntity(taskId = request.id, tag = it) } },
            dependencies = edges,
        )
    }
}