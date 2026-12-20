package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.port.ConstraintVerifier
import io.github.shorelinedev.chronos.port.TaskExecutor
import io.github.shorelinedev.chronos.scheduler.WakeScheduler
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.TaskDependencyEntity
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.storage.getTasksByIdsChunked
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Central execution engine responsible for task claiming, dependency resolution, execution dispatch, and result handling.
 */
internal class TaskCoordinator(
    private val db: ChronosDatabase,
    private val taskExecutor: TaskExecutor,
    private val constraintProvider: ConstraintVerifier,
    private val clock: Clock = Clock.System,
    private val maxConcurrentTasks: Int = 4,
    private val wakeScheduler: WakeScheduler? = null,
    private val autoPruneFinishedAfterMs: Long? = DEFAULT_AUTO_PRUNE_MS,
    private val workerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val semaphore = Semaphore(maxConcurrentTasks)
    private val activeTasks = ActiveTaskRegistry()
    private val claimMutex = Mutex()
    private val startupMutex = Mutex()
    private var startupRecovered = false
    private val slotFreedCounter = MutableStateFlow(0L)
    internal var onSlotFreed: (() -> Unit)? = null

    suspend fun performStartupRecovery() {
        startupMutex.withLock {
            if (startupRecovered) return
            val dao = db.taskDao()
            dao.resetRunningTasksToEnqueued()
            context(dao, clock) {
                sweepChainRecovery()
            }
            if (autoPruneFinishedAfterMs != null) {
                val cutoffMs = clock.now().toEpochMilliseconds() - autoPruneFinishedAfterMs
                dao.deleteFinishedTasksOlderThan(cutoffMs = cutoffMs)
            }
            startupRecovered = true
        }
    }

    suspend fun sweepChainRecovery() {
        val dao = db.taskDao()
        context(dao, clock) {
            io.github.shorelinedev.chronos.engine.sweepChainRecovery()
        }
    }

    suspend fun cancelRunningTask(id: String) {
        activeTasks.cancel(taskId = id)
    }

    suspend fun cancelAllRunningTasks() {
        activeTasks.cancelAll()
    }

    suspend fun dispatchPendingTasks(): Int {
        performStartupRecovery()
        val batchJobs = claimAndLaunchBatch()
        if (batchJobs.isNotEmpty()) {
            wakeScheduler?.scheduleNextWake()
        }
        return batchJobs.size
    }

    suspend fun runPendingTasks(): Int {
        performStartupRecovery()
        var totalExecuted = 0
        val trackedJobs = mutableListOf<Job>()
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val seenCounter = slotFreedCounter.value
                val batchJobs = claimAndLaunchBatch()
                if (batchJobs.isNotEmpty()) {
                    totalExecuted += batchJobs.size
                    trackedJobs.addAll(batchJobs)
                }
                trackedJobs.removeAll { it.isCompleted }
                if (trackedJobs.isEmpty()) break
                if (trackedJobs.none { it.isCompleted }) {
                    slotFreedCounter.first { it != seenCounter }
                }
                trackedJobs.removeAll { it.isCompleted }
            }
            activeTasks.awaitAll()
        } catch (e: CancellationException) {
            trackedJobs.forEach { it.cancel() }
            withContext(NonCancellable) {
                trackedJobs.forEach { runCatching { it.join() } }
            }
            throw e
        }
        if (totalExecuted > 0) {
            wakeScheduler?.scheduleNextWake()
        }
        return totalExecuted
    }

    private suspend fun claimAndLaunchBatch(): List<Job> =
        claimMutex.withLock {
            val dao = db.taskDao()
            val nowMs = clock.now().toEpochMilliseconds()
            val dueTasks = dao.getDueTasks(states = DUE_STATES, nowMs = nowMs)
            if (dueTasks.isEmpty()) return emptyList()

            val activeDeps = dao.getActiveChildDependencies(activeStates = DUE_STATES)
            val depsByChild = activeDeps.groupBy { it.childTaskId }
            val parentIds =
                dueTasks
                    .flatMap { entity -> depsByChild[entity.id].orEmpty().map { it.parentTaskId } }
                    .distinct()
            val parentsById =
                if (parentIds.isEmpty()) {
                    emptyMap()
                } else {
                    dao.getTasksByIdsChunked(ids = parentIds).associateBy { it.id }
                }

            val passVerifier = constraintProvider.newPassVerifier()
            val eligible =
                dueTasks.filter { entity ->
                    resolveDependencies(
                        entity = entity,
                        deps = depsByChild[entity.id].orEmpty(),
                        parentsById = parentsById,
                    ) &&
                        passVerifier.isSatisfied(entity = entity)
                }

            if (eligible.isEmpty()) return emptyList()

            val batchJobs = mutableListOf<Job>()
            for (entity in eligible) {
                if (!semaphore.tryAcquire()) break
                val claimed =
                    dao.tryClaimDueTask(
                        id = entity.id,
                        running = TaskState.RUNNING,
                        claimable = DUE_STATES,
                        nowMs = nowMs,
                    )
                if (claimed == 0) {
                    semaphore.release()
                    continue
                }

                val runningEntity =
                    entity.copy(
                        state = TaskState.RUNNING,
                        runAttemptCount = entity.runAttemptCount + 1,
                    )

                var bodyEntered = false
                val job =
                    workerScope.launch(start = CoroutineStart.LAZY) {
                        bodyEntered = true
                        try {
                            val inputData =
                                context(dao) {
                                    resolveInputData(entity = runningEntity)
                                }
                            val result =
                                taskExecutor.execute(
                                    entity = runningEntity,
                                    inputData = inputData,
                                )
                            context(dao, clock) {
                                handleTaskResult(entity = runningEntity, result = result)
                            }
                            wakeScheduler?.scheduleNextWake()
                        } catch (e: CancellationException) {
                            withContext(NonCancellable) {
                                val current = dao.getTask(id = runningEntity.id)
                                if (current != null && current.state != TaskState.CANCELLED) {
                                    dao.resetInterruptedTask(id = runningEntity.id)
                                } else {
                                    context(dao, clock) {
                                        propagateCompletion(completedTaskId = runningEntity.id)
                                    }
                                }
                                runCatching { wakeScheduler?.scheduleNextWake() }
                            }
                            throw e
                        } catch (e: Exception) {
                            val failureResult =
                                TaskResult.Failure(
                                    outputData =
                                        taskDataOf(
                                            "error" to (e.message ?: "Task execution failed"),
                                        ),
                                )
                            context(dao, clock) {
                                handleTaskResult(entity = runningEntity, result = failureResult)
                            }
                            wakeScheduler?.scheduleNextWake()
                        }
                    }

                activeTasks.register(taskId = runningEntity.id, job = job)
                job.invokeOnCompletion { cause ->
                    if (cause != null && !bodyEntered) {
                        workerScope.launch {
                            withContext(NonCancellable) {
                                val current = dao.getTask(id = runningEntity.id)
                                if (current != null && current.state != TaskState.CANCELLED) {
                                    dao.resetInterruptedTask(id = runningEntity.id)
                                } else {
                                    context(dao, clock) {
                                        propagateCompletion(completedTaskId = runningEntity.id)
                                    }
                                }
                            }
                        }
                    }
                    activeTasks.unregisterAsync(taskId = runningEntity.id, job = job, scope = workerScope)
                    semaphore.release()
                    slotFreedCounter.update { it + 1 }
                    onSlotFreed?.invoke()
                }
                job.start()
                batchJobs.add(job)
            }
            batchJobs
        }

    private suspend fun resolveDependencies(
        entity: TaskEntity,
        deps: List<TaskDependencyEntity>,
        parentsById: Map<String, TaskEntity>,
    ): Boolean {
        if (deps.isEmpty()) return true
        val dao = db.taskDao()
        val nowMs = clock.now().toEpochMilliseconds()
        for ((parentTaskId, _, chainFailurePolicy) in deps) {
            val parent = parentsById[parentTaskId] ?: return false
            when (parent.state) {
                TaskState.SUCCEEDED -> continue

                TaskState.FAILED -> {
                    if (chainFailurePolicy == DependentTaskPolicy.STOP_ON_FAILURE) {
                        dao.updateTaskState(id = entity.id, state = TaskState.FAILED, finishedAt = nowMs)
                        return false
                    } else {
                        continue
                    }
                }

                TaskState.CANCELLED -> {
                    dao.updateTaskState(id = entity.id, state = TaskState.CANCELLED, finishedAt = nowMs)
                    return false
                }

                else -> return false
            }
        }
        return true
    }

    internal fun computeBackoffDelay(
        entity: TaskEntity,
        attempt: Int,
    ): Long =
        entity.backoffPolicy.calculateDelay(
            initialDelayMs = entity.backoffDelayMs,
            attempt = attempt,
        )

    private companion object {
        val DUE_STATES = listOf(TaskState.ENQUEUED, TaskState.RETRYING)
        const val DEFAULT_AUTO_PRUNE_MS = 7L * 24L * 60L * 60L * 1000L
    }
}
