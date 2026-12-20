package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.engine.ChronosEngine
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.model.TaskInfo
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.task.request.TaskRequest
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Persistent, constraint-aware background task scheduler for Kotlin Multiplatform (Android & iOS).
 *
 * Tasks are persisted in Room SQLite and dispatched via platform wake triggers (`JobScheduler` on Android,
 * `BGTaskScheduler` on iOS). Initialize once at app startup via [Chronos.Companion.initialize] and access
 * the singleton via [Chronos.Companion.instance].
 */
public interface Chronos : AutoCloseable {
    /**
     * Enqueues a unique one-time task identified by [name], resolving conflicts with [policy].
     */
    public fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    )

    /**
     * Enqueues a unique periodic task identified by [name], resolving conflicts with [policy].
     *
     * @throws IllegalArgumentException if [policy] is [ExistingTaskPolicy.APPEND] or [ExistingTaskPolicy.APPEND_OR_REPLACE].
     */
    public fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    )

    /**
     * Enqueues a validated [TaskGraph] DAG in a single atomic database transaction.
     */
    public fun enqueue(graph: TaskGraph)

    /**
     * Enqueues a [TaskGraph] under a unique [name], resolving conflicts with [policy].
     */
    public fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    )

    /**
     * Cancels an active task by [id] and cascades cancellation to its downstream dependents.
     */
    public fun cancelTaskById(id: String)

    /**
     * Cancels all active tasks carrying [tag] and cascades cancellation to their downstream dependents.
     */
    public fun cancelTaskByTag(tag: String)

    /**
     * Cancels all active tasks associated with [name] and cascades cancellation to their downstream dependents.
     */
    public fun cancelTaskByName(name: String)

    /**
     * Cancels all active tasks and clears any pending OS wake triggers.
     */
    public fun cancelAllTasks()

    /**
     * Observes real-time [TaskInfo] updates for [id], emitting `null` if not found or deleted.
     */
    public fun observeTask(id: String): Flow<TaskInfo?>

    /**
     * Observes real-time [TaskInfo] snapshots for all tasks carrying [tag].
     */
    public fun observeTasksByTag(tag: String): Flow<List<TaskInfo>>

    /**
     * Observes real-time [TaskInfo] snapshots for all tasks holding [name].
     */
    public fun observeTasksByName(name: String): Flow<List<TaskInfo>>

    /**
     * Returns the current [TaskInfo] snapshot for [id], or `null` if not found.
     */
    public suspend fun getTask(id: String): TaskInfo?

    /**
     * Returns the current [TaskInfo] snapshots for all tasks carrying [tag].
     */
    public suspend fun getTasksByTag(tag: String): List<TaskInfo>

    /**
     * Returns the current [TaskInfo] snapshots for all tasks holding [name].
     */
    public suspend fun getTasksByName(name: String): List<TaskInfo>

    /**
     * Deletes terminal tasks (`SUCCEEDED`, `FAILED`, `CANCELLED`) from persistence and returns the deleted count.
     */
    public suspend fun pruneFinishedTasks(): Int

    /**
     * Runs an immediate execution pass for all due, constraint-satisfied pending tasks.
     */
    public suspend fun runPendingTasksNow()

    /**
     * Registry of [io.github.shorelinedev.chronos.worker.TaskWorker] factories used by this engine.
     */
    public val registry: WorkerRegistry

    public companion object
}

/**
 * Initializes the process-wide [Chronos] singleton with default configuration.
 */
public expect fun Chronos.Companion.initialize(support: PlatformSupport): Chronos

/**
 * Initializes the process-wide [Chronos] singleton with an explicit [ChronosConfig].
 */
public expect fun Chronos.Companion.initialize(
    support: PlatformSupport,
    config: ChronosConfig,
): Chronos

/**
 * Returns the initialized [Chronos] singleton, or throws [IllegalStateException] if not initialized.
 */
public val Chronos.Companion.instance: Chronos
    get() = ChronosRegistry.instance

/**
 * Shuts down and clears the active [Chronos] singleton.
 */
public fun Chronos.Companion.shutdown(): Unit = ChronosRegistry.clear()

/**
 * Replaces the active [Chronos] singleton with [instance] for testing.
 */
public fun Chronos.Companion.setForTesting(instance: Chronos): Unit = ChronosRegistry.set(instance = instance)

/**
 * Creates a single-root [TaskGraph] starting with [request].
 */
public fun Chronos.graph(request: TaskRequest): TaskGraph = TaskGraph.of(request = request)

/**
 * Suspends until the task with [id] reaches a terminal state, returning its [TaskInfo] or `null`.
 */
public suspend fun Chronos.awaitTask(id: String): TaskInfo? {
    if (this is ChronosEngine) {
        awaitPendingMutations()
    }
    return observeTask(id = id).first { info -> info == null || info.isFinished }
}

/**
 * Creates a parallel-root [TaskGraph] starting with [requests].
 */
public fun Chronos.graph(requests: List<TaskRequest>): TaskGraph = TaskGraph.of(requests = requests)
