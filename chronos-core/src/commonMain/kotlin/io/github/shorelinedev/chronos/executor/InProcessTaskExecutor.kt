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
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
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
    private val db: ChronosDatabase,
    private val registry: WorkerRegistry,
    private val progressThrottleInterval: Duration = 250.milliseconds,
    private val foregroundDispatcher: ForegroundDispatcher = ForegroundDispatcher.NoOp,
) : TaskExecutor {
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

        val progressMutex = Mutex()
        var lastWrittenJson: String? = null
        var pendingJson: String? = null
        var lastWriteMark: TimeMark? = null

        suspend fun flushProgress() {
            val toWrite =
                progressMutex.withLock {
                    val pending = pendingJson
                    if (pending != null && pending != lastWrittenJson) {
                        pendingJson = null
                        lastWrittenJson = pending
                        lastWriteMark = TimeSource.Monotonic.markNow()
                        pending
                    } else {
                        pendingJson = null
                        null
                    }
                }
            if (toWrite != null) {
                db.taskDao().updateTaskProgress(id = entity.id, progressJson = toWrite)
            }
        }

        @OptIn(InternalChronosApi::class)
        worker.setProgressListener { progress ->
            val json = progress.toJson()
            val shouldWriteNow =
                progressMutex.withLock {
                    if (json == lastWrittenJson) {
                        pendingJson = null
                        return@withLock false
                    }
                    val mark = lastWriteMark
                    if (mark == null || mark.elapsedNow() >= progressThrottleInterval) {
                        pendingJson = null
                        lastWrittenJson = json
                        lastWriteMark = TimeSource.Monotonic.markNow()
                        true
                    } else {
                        pendingJson = json
                        false
                    }
                }
            if (shouldWriteNow) {
                db.taskDao().updateTaskProgress(id = entity.id, progressJson = json)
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
            flushProgress()
            result
        } catch (e: TimeoutCancellationException) {
            withContext(NonCancellable) {
                flushProgress()
                runCatching { worker.onStopped(StopReason.TIMEOUT) }
            }
            TaskResult.Failure(
                outputData =
                    taskDataOf(
                        "error" to "Task timed out after ${entity.timeoutMs}ms",
                    ),
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                runCatching { worker.onStopped(StopReason.CANCELLED) }
            }
            throw e
        } catch (e: Exception) {
            withContext(NonCancellable) {
                flushProgress()
            }
            TaskResult.Failure(
                outputData =
                    taskDataOf(
                        "error" to (e.message ?: "Execution failed"),
                    ),
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { foregroundDispatcher.stopForeground(taskId = entity.id) }
            }
        }
    }
}
