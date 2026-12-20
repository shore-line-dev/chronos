package io.github.shorelinedev.chronos.storage.mapper

import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.TaskInfo
import io.github.shorelinedev.chronos.task.model.fromJson

/**
 * Converts an internal persistent [TaskEntity] record into an immutable public [TaskInfo] snapshot.
 *
 * Deserializes JSON payloads for [TaskEntity.outputDataJson] and [TaskEntity.progressDataJson]
 * into immutable [TaskData] structures, extracting the current lifecycle [TaskState] and attempt count.
 *
 * @return An immutable [TaskInfo] snapshot representing the current persistent status of this task.
 */
internal fun TaskEntity.toTaskInfo(tags: Set<String> = emptySet()): TaskInfo = TaskInfo(
    id = id,
    state = state,
    outputData = TaskData.fromJson(json = outputDataJson),
    progress = TaskData.fromJson(json = progressDataJson),
    runAttemptCount = runAttemptCount,
    tags = tags,
    workerClassName = workerClassName,
    uniqueName = uniqueTaskName,
    scheduledAt = scheduledAt,
)
