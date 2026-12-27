package io.github.shorelinedev.chronos.executor

import io.github.shorelinedev.chronos.storage.mapper.toEntity
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.worker.StopReason
import io.github.shorelinedev.chronos.worker.TaskStoppedException
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class InProcessTaskExecutorStopReasonTest {
    private class StopReasonWorker(
        inputData: TaskData,
        private val started: CompletableDeferred<Unit>,
        private val gate: CompletableDeferred<Unit>,
        private val onStop: (StopReason) -> Unit,
    ) : TaskWorker(inputData) {
        override suspend fun doWork(): TaskResult {
            started.complete(Unit)
            gate.await()
            return TaskResult.Success()
        }

        override suspend fun onStopped(reason: StopReason) {
            onStop(reason)
        }
    }

    @Test
    fun taskStoppedExceptionPropagatesReasonToOnStopped() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val observedReasons = mutableListOf<StopReason>()
            val entity = OneTimeTaskRequest.Builder(StopReasonWorker::class).build().toEntity(scheduledAt = 0L)
            val registry =
                WorkerRegistry().apply {
                    register(entity.workerClassName) { input ->
                        StopReasonWorker(input, started, gate) { observedReasons.add(it) }
                    }
                }
            val executor =
                InProcessTaskExecutor(
                    updateTaskProgress = { _, _ -> },
                    registry = registry,
                    timeSource = testScheduler.timeSource,
                )

            val job = async { executor.execute(entity, taskDataOf()) }
            runCurrent()
            started.await()

            job.cancel(TaskStoppedException(StopReason.EXPIRED))
            runCurrent()

            assertEquals(listOf(StopReason.EXPIRED), observedReasons)
        }

    @Test
    fun plainCancellationDefaultsToCancelledStopReason() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val observedReasons = mutableListOf<StopReason>()
            val entity = OneTimeTaskRequest.Builder(StopReasonWorker::class).build().toEntity(scheduledAt = 0L)
            val registry =
                WorkerRegistry().apply {
                    register(entity.workerClassName) { input ->
                        StopReasonWorker(input, started, gate) { observedReasons.add(it) }
                    }
                }
            val executor =
                InProcessTaskExecutor(
                    updateTaskProgress = { _, _ -> },
                    registry = registry,
                    timeSource = testScheduler.timeSource,
                )

            val job = async { executor.execute(entity, taskDataOf()) }
            runCurrent()
            started.await()

            job.cancel(CancellationException("plain cancel"))
            runCurrent()

            assertEquals(listOf(StopReason.CANCELLED), observedReasons)
        }
}
