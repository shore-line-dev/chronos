package io.github.shorelinedev.chronos.storage

private const val SQLITE_IN_CHUNK_SIZE = 500

internal suspend fun TaskDao.getTasksByIdsChunked(ids: List<String>): List<TaskEntity> {
    if (ids.isEmpty()) return emptyList()
    if (ids.size <= SQLITE_IN_CHUNK_SIZE) return getTasksByIds(ids = ids)
    return ids.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk -> getTasksByIds(ids = chunk) }
}

internal suspend fun TaskDao.getTagsForTasksChunked(taskIds: List<String>): List<TaskTagEntity> {
    if (taskIds.isEmpty()) return emptyList()
    if (taskIds.size <= SQLITE_IN_CHUNK_SIZE) return getTagsForTasks(taskIds = taskIds)
    return taskIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk -> getTagsForTasks(taskIds = chunk) }
}

internal suspend fun TaskDao.getDependenciesForChildrenChunked(childIds: List<String>): List<TaskDependencyEntity> {
    if (childIds.isEmpty()) return emptyList()
    if (childIds.size <= SQLITE_IN_CHUNK_SIZE) return getDependenciesForChildren(childIds = childIds)
    return childIds.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk -> getDependenciesForChildren(childIds = chunk) }
}
