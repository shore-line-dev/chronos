package io.github.shorelinedev.chronos.port

import io.github.shorelinedev.chronos.task.model.TaskInfo
import kotlinx.coroutines.flow.Flow

/**
 * Internal architecture port defining reactive persistence storage operations for task states.
 *
 * Exposes observable reactive queries from the persistent database to the engine layer,
 * mapping lower-level entity models into presentation-ready [TaskInfo] snapshots.
 */
internal interface TaskStore {

    /**
     * Emits state snapshots for the task matching [id].
     */
    fun observeTask(id: String): Flow<TaskInfo?>

    /**
     * Emits updated lists of state snapshots for all tasks carrying [tag].
     */
    fun observeTasksByTag(tag: String): Flow<List<TaskInfo>>

    /**
     * Emits updated lists of state snapshots for all tasks holding unique [name].
     */
    fun observeTasksByName(name: String): Flow<List<TaskInfo>>

    /**
     * Returns the current [TaskInfo] snapshot for [id], or `null` if not found.
     */
    suspend fun getTask(id: String): TaskInfo?

    /**
     * Returns current [TaskInfo] snapshots for all tasks carrying [tag].
     */
    suspend fun getTasksByTag(tag: String): List<TaskInfo>

    /**
     * Returns current [TaskInfo] snapshots for all tasks holding unique [name].
     */
    suspend fun getTasksByName(name: String): List<TaskInfo>

    /**
     * Deletes all tasks in terminal states (`SUCCEEDED`, `FAILED`, `CANCELLED`).
     *
     * @return Number of deleted task records.
     */
    suspend fun pruneFinishedTasks(): Int
}
