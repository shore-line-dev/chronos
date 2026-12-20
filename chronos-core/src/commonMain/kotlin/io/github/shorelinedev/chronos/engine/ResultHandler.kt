package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.TaskDao
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.model.toJson
import kotlin.time.Clock

/**
 * Persists task execution outcomes, schedules retries or periodic next runs, and propagates
 * terminal state transitions to downstream dependents.
 */
context(dao: TaskDao, clock: Clock)
internal suspend fun handleTaskResult(
    entity: TaskEntity,
    result: TaskResult,
) {
    val current = dao.getTask(id = entity.id)
    if (current?.state == TaskState.CANCELLED) {
        propagateCompletion(completedTaskId = entity.id)
        return
    }

    val nowMs = clock.now().toEpochMilliseconds()
    when (result) {
        is TaskResult.Success -> {
            if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                dao.rescheduleTask(
                    id = entity.id,
                    state = TaskState.ENQUEUED,
                    scheduledAt = nowMs + entity.repeatIntervalMs,
                    runAttemptCount = 0,
                    outputJson = result.outputData.toJson(),
                )
            } else {
                dao.updateTaskStateAndOutput(
                    id = entity.id,
                    state = TaskState.SUCCEEDED,
                    outputJson = result.outputData.toJson(),
                    finishedAt = nowMs,
                )
            }
            propagateCompletion(completedTaskId = entity.id)
        }

        is TaskResult.Failure -> {
            if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                dao.rescheduleTask(
                    id = entity.id,
                    state = TaskState.ENQUEUED,
                    scheduledAt = nowMs + entity.repeatIntervalMs,
                    runAttemptCount = 0,
                    outputJson = result.outputData.toJson(),
                )
            } else {
                dao.updateTaskStateAndOutput(
                    id = entity.id,
                    state = TaskState.FAILED,
                    outputJson = result.outputData.toJson(),
                    finishedAt = nowMs,
                )
            }
            propagateCompletion(completedTaskId = entity.id)
        }

        TaskResult.Retry -> {
            val attempt = entity.runAttemptCount
            if (attempt > entity.maxRetries) {
                if (entity.repeatIntervalMs != null && entity.repeatIntervalMs > 0) {
                    dao.rescheduleTask(
                        id = entity.id,
                        state = TaskState.ENQUEUED,
                        scheduledAt = nowMs + entity.repeatIntervalMs,
                        runAttemptCount = 0,
                        outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted for interval").toJson(),
                    )
                } else {
                    dao.updateTaskStateAndOutput(
                        id = entity.id,
                        state = TaskState.FAILED,
                        outputJson = taskDataOf("error" to "Max retries (${entity.maxRetries}) exhausted").toJson(),
                        finishedAt = nowMs,
                    )
                }
                propagateCompletion(completedTaskId = entity.id)
            } else {
                val delayMs =
                    entity.backoffPolicy.calculateDelay(
                        initialDelayMs = entity.backoffDelayMs,
                        attempt = attempt,
                    )
                dao.scheduleRetry(
                    id = entity.id,
                    state = TaskState.RETRYING,
                    scheduledAt = nowMs + delayMs,
                )
            }
        }
    }
}
