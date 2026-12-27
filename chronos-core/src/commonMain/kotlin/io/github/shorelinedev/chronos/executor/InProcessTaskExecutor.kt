package io.github.shorelinedev.chronos.executor

import io.github.shorelinedev.chronos.port.TaskExecutor
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.model.toJson
import io.github.shorelinedev.chronos.worker.ForegroundDispatcher
import io.github.shorelinedev.chronos.worker.InternalChronosApi
import io.github.shorelinedev.chronos.worker.StopReason
import io.github.shorelinedev.chronos.worker.TaskStoppedException
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * In-process [TaskExecutor] that instantiates and runs [io.github.shorelinedev.chronos.worker.TaskWorker]s.
 */
internal class InProcessTaskExecutor(
    private val updateTaskProgress: suspend (taskId: String, progressJson: String) -> Unit,
    private val registry: WorkerRegistry,
    private val foregroundDispatcher: ForegroundDispatcher = ForegroundDispatcher.NoOp,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : TaskExecutor {

    constructor(
        db: ChronosDatabase,
        registry: WorkerRegistry,
        foregroundDispatcher: ForegroundDispatcher = ForegroundDispatcher.NoOp,
    ) : this(
        updateTaskProgress = { taskId, progressJson ->
            db.taskDao().updateTaskProgress(id = taskId, progressJson = progressJson)
        },
        registry = registry,
        foregroundDispatcher = foregroundDispatcher,
    )

    override suspend fun execute(
        entity: TaskEntity,
        inputData: TaskData,
    ): TaskResult {
        val worker =
            try {
                registry.createWorker(className = entity.workerClassName, inputData = inputData)
            } catch (e: Exception) {
                return TaskResult.Failure(
                    outputData =
                        taskDataOf(
                            "error" to
                                    "Worker not registered: ${entity.workerClassName}. Ensure workers are registered before task execution " +
                                    "(e.g. in Application.onCreate on Android or at application launch on iOS).",
                        ),
                )
            }

        val progressState = ProgressState(taskId = entity.id)

        val trailingScope =
            CoroutineScope(context = currentCoroutineContext() + SupervisorJob(parent = currentCoroutineContext()[Job]))

        @OptIn(InternalChronosApi::class)
        worker.setProgressListener { progress ->
            val json = progress.toJson()
            progressState.mutex.withLock {
                if (json == progressState.lastWrittenJson) {
                    progressState.pendingJson = null
                    return@withLock
                }

                val elapsed = progressState.lastWriteMark?.elapsedNow()

                if (elapsed == null || elapsed >= PROGRESS_THROTTLE_INTERVAL) {
                    progressState.trailingFlushJob?.cancel()
                    progressState.trailingFlushJob = null
                    progressState.pendingJson = null
                    writeProgressLocked(state = progressState, json = json)
                } else {
                    progressState.pendingJson = json

                    if (progressState.trailingFlushJob?.isActive != true) {

                        val remaining =
                            (PROGRESS_THROTTLE_INTERVAL - elapsed).coerceAtLeast(minimumValue = Duration.ZERO)

                        progressState.trailingFlushJob =
                            trailingScope.launch {
                                delay(duration = remaining)
                                flushProgress(state = progressState)
                            }
                    }
                }
            }
        }

        @OptIn(InternalChronosApi::class)
        worker.setForegroundListener { info ->
            foregroundDispatcher.startForeground(taskId = entity.id, info = info)
        }

        return try {
            val timeout = entity.timeoutMs
            val result =
                if (timeout != null && timeout > 0) {
                    withTimeout(timeout = timeout.milliseconds) { worker.doWork() }
                } else {
                    worker.doWork()
                }

            trailingScope.cancel()
            flushProgress(state = progressState)
            result
        } catch (e: TimeoutCancellationException) {
            trailingScope.cancel()
            withContext(NonCancellable) {
                flushProgress(state = progressState)
                runCatching { worker.onStopped(reason = StopReason.TIMEOUT) }
            }
            TaskResult.Failure(
                outputData =
                    taskDataOf(
                        "error" to "Task timed out after ${entity.timeoutMs}ms",
                    ),
            )
        } catch (e: CancellationException) {

            trailingScope.cancel()
            val reason = (e as? TaskStoppedException)?.reason ?: StopReason.CANCELLED
            withContext(NonCancellable) {
                flushProgress(state = progressState)
                runCatching { worker.onStopped(reason = reason) }
            }
            throw e
        } catch (e: Exception) {
            trailingScope.cancel()
            withContext(NonCancellable) {
                flushProgress(state = progressState)
            }
            TaskResult.Failure(
                outputData =
                    taskDataOf(
                        "error" to (e.message ?: "Execution failed"),
                    ),
            )
        } finally {
            trailingScope.cancel()
            withContext(NonCancellable) {
                runCatching { foregroundDispatcher.stopForeground(taskId = entity.id) }
            }
        }
    }

    private suspend fun writeProgressLocked(
        state: ProgressState,
        json: String,
    ) {
        try {
            updateTaskProgress(state.taskId, json)
            state.lastWrittenJson = json
            state.lastWriteMark = timeSource.markNow()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Failed progress writes must never throw into doWork() or alter task outcome.
        }
    }

    private suspend fun flushProgress(state: ProgressState) {
        state.mutex.withLock {
            val pending = state.pendingJson ?: return@withLock
            if (pending != state.lastWrittenJson) {
                writeProgressLocked(state = state, json = pending)
            }
            // Cleared after the write, so a cancelled write is retried by the final flush.
            state.pendingJson = null
            state.trailingFlushJob = null
        }
    }

    private class ProgressState(
        val taskId: String,
    ) {
        val mutex = Mutex()
        var lastWrittenJson: String? = null
        var pendingJson: String? = null
        var lastWriteMark: TimeMark? = null
        var trailingFlushJob: Job? = null
    }

    private companion object {
        val PROGRESS_THROTTLE_INTERVAL = 250.milliseconds
    }
}