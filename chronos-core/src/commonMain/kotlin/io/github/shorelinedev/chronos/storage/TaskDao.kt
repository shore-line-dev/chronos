package io.github.shorelinedev.chronos.storage

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import io.github.shorelinedev.chronos.task.TaskState
import kotlinx.coroutines.flow.Flow

/**
 * Room Data Access Object (DAO) providing persistent database operations for tasks, tags, and execution chains.
 *
 * Implements atomic task claiming, reactive status observation flows, batch chain insertions,
 * and constraint evaluation queries.
 */
@Dao
internal interface TaskDao {
    /**
     * Inserts or replaces an individual task record in the `tasks` table.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTask(task: TaskEntity)

    /**
     * Inserts or replaces a batch of task records.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTasks(tasks: List<TaskEntity>)

    /**
     * Inserts or replaces a batch of task tags.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTags(tags: List<TaskTagEntity>)

    /**
     * Inserts or replaces a batch of inter-task dependency edges.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDependencies(dependencies: List<TaskDependencyEntity>)

    /**
     * Atomically inserts a single task and its associated tags in one transaction.
     */
    @Transaction
    suspend fun insertTaskWithTags(
        task: TaskEntity,
        tags: List<TaskTagEntity>,
    ) {
        insertTask(task)
        if (tags.isNotEmpty()) {
            insertTags(tags)
        }
    }

    /**
     * Atomically inserts an entire task chain (tasks, tags, and dependencies) within a single transaction.
     */
    @Transaction
    suspend fun insertChain(
        tasks: List<TaskEntity>,
        tags: List<TaskTagEntity>,
        dependencies: List<TaskDependencyEntity>,
    ) {
        insertTasks(tasks)
        insertTags(tags)
        insertDependencies(dependencies)
    }

    /**
     * Retrieves a task record by its unique identifier, or null if not found.
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE id = :id
        """,
    )
    suspend fun getTask(id: String): TaskEntity?

    /**
     * Retrieves an active or stored task matching the specified unique name.
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE uniqueTaskName = :name
        """,
    )
    suspend fun getTaskByName(name: String): TaskEntity?

    /**
     * Retrieves all tasks currently in any of [states] whose scheduledAt is at or before [nowMs].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE state IN (:states)
          AND scheduledAt <= :nowMs
        ORDER BY scheduledAt ASC
        """,
    )
    suspend fun getDueTasks(
        states: List<TaskState>,
        nowMs: Long,
    ): List<TaskEntity>

    /**
     * Resets all stranded RUNNING tasks back to ENQUEUED in a single bulk update.
     */
    @Query(
        """
        UPDATE tasks
        SET state = 'ENQUEUED'
        WHERE state = 'RUNNING'
        """,
    )
    suspend fun resetRunningTasksToEnqueued(): Int

    /**
     * Retrieves tasks matching any of the provided [ids].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE id IN (:ids)
        """,
    )
    suspend fun getTasksByIds(ids: List<String>): List<TaskEntity>

    /**
     * Retrieves all tasks currently in the given [TaskState].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE state = :state
        """,
    )
    suspend fun getTasksByState(state: TaskState): List<TaskEntity>

    /**
     * Retrieves all task records stored in the database.
     */
    @Query("""SELECT * FROM tasks""")
    suspend fun getAllTasks(): List<TaskEntity>

    /**
     * Resets an interrupted RUNNING task back to ENQUEUED and reverts its attempt increment.
     */
    @Query(
        """
        UPDATE tasks
        SET state = 'ENQUEUED',
            runAttemptCount = CASE WHEN runAttemptCount > 0 THEN runAttemptCount - 1 ELSE 0 END
        WHERE id = :id
          AND state = 'RUNNING'
        """,
    )
    suspend fun resetInterruptedTask(id: String): Int

    /**
     * Updates the lifecycle state of a task.
     */
    @Query(
        """
        UPDATE tasks
        SET state = :state,
            finishedAt = :finishedAt
        WHERE id = :id
        """,
    )
    suspend fun updateTaskState(
        id: String,
        state: TaskState,
        finishedAt: Long? = null,
    )

    /**
     * Atomically claims an eligible task by transitioning it from [claimable] states to [running].
     *
     * @return Number of rows updated (1 if claimed successfully, 0 if already claimed or state changed).
     */
    @Query(
        """
        UPDATE tasks
        SET state = :running,
            runAttemptCount = runAttemptCount + 1
        WHERE id = :id
          AND state IN (:claimable)
          AND scheduledAt <= :nowMs
        """,
    )
    suspend fun tryClaimDueTask(
        id: String,
        running: TaskState,
        claimable: List<TaskState>,
        nowMs: Long,
    ): Int

    /**
     * Transitions an active task to CANCELLED only if it is not already in a terminal state.
     *
     * @return Number of rows updated (1 if cancelled, 0 if already terminal).
     */
    @Query(
        """
        UPDATE tasks
        SET state = 'CANCELLED',
            finishedAt = :finishedAt
        WHERE id = :id
          AND state NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
        """,
    )
    suspend fun cancelTaskIfActive(
        id: String,
        finishedAt: Long = 0L,
    ): Int

    /**
     * Transitions all non-terminal tasks to CANCELLED in a single query.
     *
     * @return Number of tasks cancelled.
     */
    @Query(
        """
        UPDATE tasks
        SET state = 'CANCELLED',
            finishedAt = :finishedAt
        WHERE state NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
        """,
    )
    suspend fun cancelAllActiveTasks(finishedAt: Long = 0L): Int

    /**
     * Updates a task's state and stores its terminal or failure output payload JSON.
     */
    @Query(
        """
        UPDATE tasks
        SET state = :state,
            outputDataJson = :outputJson,
            finishedAt = :finishedAt
        WHERE id = :id
          AND state = 'RUNNING'
        """,
    )
    suspend fun updateTaskStateAndOutput(
        id: String,
        state: TaskState,
        outputJson: String,
        finishedAt: Long? = null,
    )

    /**
     * Updates the live progress payload JSON for a running task.
     */
    @Query(
        """
        UPDATE tasks
        SET progressDataJson = :progressJson
        WHERE id = :id
          AND state = 'RUNNING'
        """,
    )
    suspend fun updateTaskProgress(
        id: String,
        progressJson: String,
    )

    /**
     * Updates the completed run attempt counter for a task.
     */
    @Query(
        """
        UPDATE tasks
        SET runAttemptCount = :count
        WHERE id = :id
        """,
    )
    suspend fun updateRunAttemptCount(
        id: String,
        count: Int,
    )

    /**
     * Updates the scheduled execution epoch millisecond timestamp for a task.
     */
    @Query(
        """
        UPDATE tasks
        SET scheduledAt = :scheduledAt
        WHERE id = :id
        """,
    )
    suspend fun updateScheduledAt(
        id: String,
        scheduledAt: Long,
    )

    /**
     * Atomically updates state, run attempt count, next scheduled time, output payload, and clears progress.
     */
    @Query(
        """
        UPDATE tasks
        SET state = :state,
            runAttemptCount = :runAttemptCount,
            scheduledAt = :scheduledAt,
            outputDataJson = :outputJson,
            progressDataJson = :progressJson
        WHERE id = :id
          AND state = 'RUNNING'
        """,
    )
    suspend fun rescheduleTask(
        id: String,
        state: TaskState,
        scheduledAt: Long,
        runAttemptCount: Int,
        outputJson: String,
        progressJson: String = "{}",
    )

    /**
     * Atomically updates state and scheduled retry timestamp while clearing transient progress.
     */
    @Query(
        """
        UPDATE tasks
        SET state = :state,
            scheduledAt = :scheduledAt,
            progressDataJson = :progressJson
        WHERE id = :id
          AND state = 'RUNNING'
        """,
    )
    suspend fun scheduleRetry(
        id: String,
        state: TaskState,
        scheduledAt: Long,
        progressJson: String = "{}",
    )

    /**
     * Updates a task's input payload and scheduled execution timestamp atomically.
     */
    @Query(
        """
        UPDATE tasks
        SET inputDataJson = :inputJson,
            scheduledAt = :scheduledAt
        WHERE id = :id
        """,
    )
    suspend fun updateTaskInputAndScheduledAt(
        id: String,
        inputJson: String,
        scheduledAt: Long,
    )

    /**
     * Deletes terminal tasks (SUCCEEDED, FAILED, CANCELLED) that have no active downstream dependents.
     */
    @Query(
        """
        DELETE FROM tasks
        WHERE state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
          AND NOT EXISTS (
              SELECT 1 FROM task_dependencies d
              INNER JOIN tasks c ON c.id = d.childTaskId
              WHERE d.parentTaskId = tasks.id
                AND c.state IN ('ENQUEUED', 'RUNNING', 'RETRYING')
          )
        """,
    )
    suspend fun deleteFinishedTasks(): Int

    @Query(
        """
        DELETE FROM tasks
        WHERE state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
          AND finishedAt IS NOT NULL
          AND finishedAt < :cutoffMs
          AND NOT EXISTS (
              SELECT 1 FROM task_dependencies d
              INNER JOIN tasks c ON c.id = d.childTaskId
              WHERE d.parentTaskId = tasks.id
                AND c.state IN ('ENQUEUED', 'RUNNING', 'RETRYING')
          )
        """,
    )
    suspend fun deleteFinishedTasksOlderThan(cutoffMs: Long): Int

    /**
     * Deletes a task record from the database.
     */
    @Query(
        """
        DELETE FROM tasks
        WHERE id = :id
        """,
    )
    suspend fun deleteTask(id: String)

    /**
     * Deletes all task records from the database.
     */
    @Query("""DELETE FROM tasks""")
    suspend fun deleteAllTasks()

    /**
     * Retrieves all tag strings associated with the given task ID.
     */
    @Query(
        """
        SELECT tag FROM task_tags
        WHERE taskId = :taskId
        """,
    )
    suspend fun getTagsForTask(taskId: String): List<String>

    /**
     * Retrieves all task IDs tagged with the given tag string.
     */
    @Query(
        """
        SELECT taskId FROM task_tags
        WHERE tag = :tag
        """,
    )
    suspend fun getTaskIdsByTag(tag: String): List<String>

    /**
     * Retrieves all dependency records where the specified task acts as the parent.
     */
    @Query(
        """
        SELECT * FROM task_dependencies
        WHERE parentTaskId = :parentTaskId
        """,
    )
    suspend fun getDependenciesForParent(parentTaskId: String): List<TaskDependencyEntity>

    /**
     * Retrieves all dependency records where the specified task acts as the child.
     */
    @Query(
        """
        SELECT * FROM task_dependencies
        WHERE childTaskId = :childTaskId
        """,
    )
    suspend fun getDependenciesForChild(childTaskId: String): List<TaskDependencyEntity>

    /**
     * Retrieves all tag entries for a batch of [taskIds].
     */
    @Query(
        """
        SELECT * FROM task_tags
        WHERE taskId IN (:taskIds)
        """,
    )
    suspend fun getTagsForTasks(taskIds: List<String>): List<TaskTagEntity>

    /**
     * Retrieves all dependency records where the child task is still in an active pending state.
     */
    @Query(
        """
        SELECT d.* FROM task_dependencies d
        INNER JOIN tasks c ON c.id = d.childTaskId
        WHERE c.state IN (:activeStates)
        """,
    )
    suspend fun getActiveChildDependencies(activeStates: List<TaskState>): List<TaskDependencyEntity>

    /**
     * Retrieves all tasks tagged with [tag].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE id IN (
            SELECT taskId FROM task_tags
            WHERE tag = :tag
        )
        """,
    )
    suspend fun getTasksByTag(tag: String): List<TaskEntity>

    /**
     * Retrieves all tasks with the given unique [name].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE uniqueTaskName = :name
        """,
    )
    suspend fun getTasksByName(name: String): List<TaskEntity>

    /**
     * Observes real-time updates for all tasks with the given unique [name].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE uniqueTaskName = :name
        """,
    )
    fun observeTasksByName(name: String): Flow<List<TaskEntity>>

    /**
     * Retrieves all dependency records across all chains.
     */
    @Query("""SELECT * FROM task_dependencies""")
    suspend fun getAllDependencies(): List<TaskDependencyEntity>

    /**
     * Observes real-time updates for a single task record by ID.
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE id = :id
        """,
    )
    fun observeTask(id: String): Flow<TaskEntity?>

    @Transaction
    @Query(
        """
        SELECT * FROM tasks
        WHERE id = :id
        """,
    )
    fun observeTaskWithTags(id: String): Flow<TaskWithTags?>

    @Query(
        """
        SELECT id, scheduledAt, networkType, requiresCharging, requiresBatteryNotLow, requiresStorageNotLow, requiresDeviceIdle, isExpedited,
               windowStartHour, windowEndHour, windowTimeZone
        FROM tasks
        WHERE state IN (:states)
          AND NOT EXISTS (
              SELECT 1 FROM task_dependencies d
              INNER JOIN tasks p ON p.id = d.parentTaskId
              WHERE d.childTaskId = tasks.id
                AND NOT (
                    p.state = 'SUCCEEDED'
                    OR (p.state = 'FAILED' AND d.chainFailurePolicy = 'CONTINUE_ON_FAILURE')
                )
          )
        ORDER BY scheduledAt ASC
        """,
    )
    suspend fun getWakeCandidates(states: List<TaskState>): List<WakeTaskCandidate>

    @Query(
        """
        SELECT * FROM task_dependencies
        WHERE childTaskId IN (:childIds)
        """,
    )
    suspend fun getDependenciesForChildren(childIds: List<String>): List<TaskDependencyEntity>

    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM tasks WHERE id = :id)
        """,
    )
    suspend fun taskExists(id: String): Boolean

    /**
     * Observes the earliest scheduledAt timestamp among tasks in [states].
     */
    @Query(
        """
        SELECT MIN(scheduledAt) FROM tasks
        WHERE state IN (:states)
        """,
    )
    fun observeNextDueAt(states: List<TaskState>): Flow<Long?>

    @Query(
        """
        SELECT DISTINCT scheduledAt FROM tasks
        WHERE state IN (:states)
        ORDER BY scheduledAt ASC
        """,
    )
    fun observePendingScheduledTimes(states: List<TaskState>): Flow<List<Long>>

    /**
     * Retrieves the single earliest due task in any of [states].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE state IN (:states)
        ORDER BY scheduledAt ASC
        LIMIT 1
        """,
    )
    suspend fun getNextDueTask(states: List<TaskState>): TaskEntity?

    /**
     * Observes real-time updates for all tasks tagged with [tag].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE id IN (
            SELECT taskId FROM task_tags
            WHERE tag = :tag
        )
        """,
    )
    fun observeTasksByTag(tag: String): Flow<List<TaskEntity>>

    /**
     * Retrieves all tasks with the given unique [name] that have no dependency edges
     * pointing to them as a parent (i.e. sink leaf nodes in the named DAG).
     */
    @Query(
        """
        SELECT * FROM tasks t
        WHERE t.uniqueTaskName = :name
          AND NOT EXISTS (
              SELECT 1 FROM task_dependencies d
              WHERE d.parentTaskId = t.id
          )
        """,
    )
    suspend fun getLeavesByName(name: String): List<TaskEntity>

    /**
     * Retrieves all tasks with the given unique [name] that are currently in any of [states].
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE uniqueTaskName = :name
          AND state IN (:states)
        """,
    )
    suspend fun getActiveTasksByName(
        name: String,
        states: List<TaskState>,
    ): List<TaskEntity>

    /**
     * Clears the unique name from any task holding [name], freeing it for reuse.
     */
    @Query(
        """
        UPDATE tasks
        SET uniqueTaskName = NULL
        WHERE uniqueTaskName = :name
        """,
    )
    suspend fun detachName(name: String)
}
