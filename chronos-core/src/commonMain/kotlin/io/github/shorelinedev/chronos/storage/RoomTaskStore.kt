package io.github.shorelinedev.chronos.storage

import io.github.shorelinedev.chronos.port.TaskStore
import io.github.shorelinedev.chronos.storage.mapper.toTaskInfo
import io.github.shorelinedev.chronos.task.model.TaskInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * [TaskStore] implementation backed by Room [TaskDao].
 */
internal class RoomTaskStore(
    private val dao: TaskDao,
) : TaskStore {
    override fun observeTask(id: String): Flow<TaskInfo?> =
        dao.observeTaskWithTags(id = id).map { result ->
            result?.let { withTags ->
                withTags.task.toTaskInfo(tags = withTags.tags.mapTo(HashSet()) { it.tag })
            }
        }

    override fun observeTasksByTag(tag: String): Flow<List<TaskInfo>> = dao.observeTasksByTag(tag = tag).map { list -> mapWithTags(list) }

    override fun observeTasksByName(name: String): Flow<List<TaskInfo>> =
        dao.observeTasksByName(name = name).map { list -> mapWithTags(list) }

    override suspend fun getTask(id: String): TaskInfo? {
        val entity = dao.getTask(id = id) ?: return null
        val tags = dao.getTagsForTask(taskId = entity.id).toSet()
        return entity.toTaskInfo(tags = tags)
    }

    override suspend fun getTasksByTag(tag: String): List<TaskInfo> = mapWithTags(dao.getTasksByTag(tag = tag))

    override suspend fun getTasksByName(name: String): List<TaskInfo> = mapWithTags(dao.getTasksByName(name = name))

    override suspend fun pruneFinishedTasks(): Int = dao.deleteFinishedTasks()

    private suspend fun mapWithTags(entities: List<TaskEntity>): List<TaskInfo> {
        if (entities.isEmpty()) return emptyList()
        val tagsByTaskId =
            dao
                .getTagsForTasksChunked(taskIds = entities.map { it.id })
                .groupBy(keySelector = { it.taskId }, valueTransform = { it.tag })
        return entities.map { entity ->
            entity.toTaskInfo(tags = tagsByTaskId[entity.id]?.toSet() ?: emptySet())
        }
    }
}
