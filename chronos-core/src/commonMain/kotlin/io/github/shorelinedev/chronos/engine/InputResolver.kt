package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.TaskDao
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.storage.getTasksByIdsChunked
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.fromJson
import io.github.shorelinedev.chronos.task.policy.InputMerger

/**
 * Resolves effective [TaskData] by merging [TaskState.SUCCEEDED] parent outputs using [entity]'s
 * [InputMerger] and overlaying [entity]'s static input parameters on top.
 */
context(dao: TaskDao)
internal suspend fun resolveInputData(entity: TaskEntity): TaskData {
    val ownInput = TaskData.fromJson(json = entity.inputDataJson)
    val deps =
        dao
            .getDependenciesForChild(childTaskId = entity.id)
            .sortedBy { it.parentTaskId }
    if (deps.isEmpty()) return ownInput

    val parentsById =
        dao
            .getTasksByIdsChunked(ids = deps.map { it.parentTaskId })
            .associateBy { it.id }
    val parentOutputs =
        deps.mapNotNull { dep ->
            val parent = parentsById[dep.parentTaskId]
            if (parent != null && parent.state == TaskState.SUCCEEDED) {
                TaskData.fromJson(json = parent.outputDataJson)
            } else {
                null
            }
        }
    if (parentOutputs.isEmpty()) return ownInput

    val mergedParents = InputMerger.fromId(id = entity.inputMergerId).merge(inputs = parentOutputs)
    return mergedParents.mergeWith(other = ownInput)
}
