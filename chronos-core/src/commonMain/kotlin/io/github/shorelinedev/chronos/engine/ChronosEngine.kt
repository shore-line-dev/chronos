package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.port.TaskCanceller
import io.github.shorelinedev.chronos.port.TaskEnqueuer
import io.github.shorelinedev.chronos.port.TaskStore
import io.github.shorelinedev.chronos.scheduler.WakeScheduler
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.model.TaskInfo
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * Production implementation of [Chronos] unifying scheduling, persistence, background observation, and lifecycle management.
 *
 * Coordinates internal subsystems:
 * - [TaskEnqueuer] for transactional task and chain insertions.
 * - [TaskCanceller] for active task state revocation and downstream dependency cancellation.
 * - [TaskStore] for Room database state observation flows.
 * - [TaskCoordinator] for concurrent task claiming and execution.
 * - [Daemon] for driving the background event dispatch loop.
 *
 * ### Lifecycle and Shutdown:
 * Implements [AutoCloseable]. When [close] is invoked, resources are shut down in strict order:
 * 1. The background [Daemon] loop is stopped.
 * 2. The internal [CoroutineScope] is cancelled, terminating active child jobs.
 * 3. The [onClose] callback is invoked to close the underlying Room database.
 */
internal class ChronosEngine(
    override val registry: WorkerRegistry,
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val daemon: Daemon,
    private val enqueuer: TaskEnqueuer,
    private val canceller: TaskCanceller,
    private val taskStore: TaskStore,
    private val onClose: () -> Unit = {},
    val wakeScheduler: WakeScheduler? = null,
) : Chronos {
    init {
        daemon.start()
    }

    override fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    ) = enqueuer.enqueueTask(name = name, policy = policy, request = request)

    override fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    ) = enqueuer.enqueuePeriodicTask(name = name, policy = policy, request = request)

    override fun enqueue(graph: TaskGraph) = enqueuer.enqueue(graph = graph)

    override fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    ) = enqueuer.enqueue(name = name, policy = policy, graph = graph)

    override fun cancelTaskById(id: String) = canceller.cancelTaskById(id = id)

    override fun cancelTaskByTag(tag: String) = canceller.cancelTaskByTag(tag = tag)

    override fun cancelTaskByName(name: String) = canceller.cancelTaskByName(name = name)

    override fun cancelAllTasks() = canceller.cancelAllTasks()

    override fun observeTask(id: String): Flow<TaskInfo?> = taskStore.observeTask(id = id)

    override fun observeTasksByTag(tag: String): Flow<List<TaskInfo>> =
        taskStore.observeTasksByTag(tag = tag)

    override fun observeTasksByName(name: String): Flow<List<TaskInfo>> =
        taskStore.observeTasksByName(name = name)

    override suspend fun getTask(id: String): TaskInfo? = taskStore.getTask(id = id)

    override suspend fun getTasksByTag(tag: String): List<TaskInfo> =
        taskStore.getTasksByTag(tag = tag)

    override suspend fun getTasksByName(name: String): List<TaskInfo> =
        taskStore.getTasksByName(name = name)

    override suspend fun pruneFinishedTasks(): Int = taskStore.pruneFinishedTasks()

    internal suspend fun awaitPendingMutations() = enqueuer.awaitPendingMutations()

    override suspend fun runPendingTasksNow() {
        val executed = coordinator.runPendingTasks()
        if (executed == 0) {
            wakeScheduler?.scheduleNextWake()
        }
    }

    /**
     * Shuts down the engine: stops daemon loop, joins pending coroutine jobs (bounded), and closes database.
     */
    override fun close() {
        daemon.stop()
        val job = coroutineScope.coroutineContext[Job]
        if (job != null) {
            job.invokeOnCompletion { onClose() }
            job.cancel()
        } else {
            onClose()
        }
    }

    suspend fun closeAndAwait() {
        daemon.stop()
        val job = coroutineScope.coroutineContext[Job]
        job?.cancel()
        withTimeoutOrNull(timeout = 5.seconds) {
            job?.children?.toList()?.joinAll()
        }
        onClose()
    }
}
