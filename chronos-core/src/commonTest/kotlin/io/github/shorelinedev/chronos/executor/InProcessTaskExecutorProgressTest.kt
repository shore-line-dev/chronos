package io.github.shorelinedev.chronos.executor

import io.github.shorelinedev.chronos.storage.mapper.toEntity
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.model.toJson
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class InProcessTaskExecutorProgressTest {
    private class ScriptedWorker(
        inputData: TaskData,
        private val block: suspend TaskWorker.() -> TaskResult,
    ) : TaskWorker(inputData) {
        override suspend fun doWork(): TaskResult = block()
    }

    private fun createExecutor(
        registry: WorkerRegistry,
        timeSource: TimeSource,
        updateTaskProgress: suspend (String, String) -> Unit,
    ): InProcessTaskExecutor =
        InProcessTaskExecutor(
            updateTaskProgress = updateTaskProgress,
            registry = registry,
            timeSource = timeSource,
        )

    private fun createEntity() =
        OneTimeTaskRequest.Builder(ScriptedWorker::class).build().toEntity(scheduledAt = 0L)

    @Test
    fun throttledUpdateFlushesAfterIntervalEvenIfWorkerNeverReportsAgain() =
        runTest {
            val writes = mutableListOf<String>()
            val release = CompletableDeferred<Unit>()
            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            setProgress(taskDataOf("step" to 1))
                            delay(10.milliseconds)
                            setProgress(taskDataOf("step" to 2))
                            release.await()
                            TaskResult.Success()
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, json ->
                    writes.add(json)
                }

            val job = async { executor.execute(createEntity(), taskDataOf()) }
            runCurrent()
            assertEquals(listOf(taskDataOf("step" to 1).toJson()), writes)

            advanceTimeBy(10.milliseconds)
            runCurrent()
            // Still within 250ms throttle window, so step 2 is held back.
            assertEquals(listOf(taskDataOf("step" to 1).toJson()), writes)

            // Advance past the remaining 240ms; trailing flush must write step 2.
            advanceTimeBy(240.milliseconds)
            runCurrent()
            assertEquals(
                listOf(
                    taskDataOf("step" to 1).toJson(),
                    taskDataOf("step" to 2).toJson(),
                ),
                writes,
            )

            release.complete(Unit)
            assertEquals(TaskResult.Success(), job.await())
        }

    @Test
    fun throttledTrailingFlushIsCancelledOnFinishAndDoesNotDelayExecute() =
        runTest {
            val writes = mutableListOf<String>()
            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            setProgress(taskDataOf("step" to 1))
                            delay(10.milliseconds)
                            setProgress(taskDataOf("step" to 2))
                            TaskResult.Success()
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, json ->
                    writes.add(json)
                }

            val result = executor.execute(createEntity(), taskDataOf())
            assertEquals(TaskResult.Success(), result)
            // Must return at virtual time 10ms without waiting for the 250ms trailing timer.
            assertEquals(10L, currentTime)
            assertEquals(
                listOf(
                    taskDataOf("step" to 1).toJson(),
                    taskDataOf("step" to 2).toJson(),
                ),
                writes,
            )

            advanceTimeBy(500.milliseconds)
            runCurrent()
            assertEquals(2, writes.size)
        }

    @Test
    fun failedProgressWriteDoesNotThrowIntoDoWorkOrChangeTaskResult() =
        runTest {
            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            setProgress(taskDataOf("step" to 1))
                            TaskResult.Success(taskDataOf("done" to true))
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, _ ->
                    throw IllegalStateException("database write failed")
                }

            val result = executor.execute(createEntity(), taskDataOf())
            assertEquals(TaskResult.Success(taskDataOf("done" to true)), result)
        }

    @Test
    fun cancellationExceptionInProgressWriteIsRethrown() =
        runTest {
            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            setProgress(taskDataOf("step" to 1))
                            TaskResult.Success()
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, _ ->
                    throw CancellationException("cancelled during write")
                }

            assertFailsWith<CancellationException> {
                executor.execute(createEntity(), taskDataOf())
            }
        }

    @Test
    fun progressWritesAreNotReorderedUnderConcurrency() =
        runTest {
            val completedWrites = mutableListOf<String>()
            val firstWriteStarted = CompletableDeferred<Unit>()
            val releaseFirstWrite = CompletableDeferred<Unit>()
            val step1Json = taskDataOf("step" to 1).toJson()
            val step2Json = taskDataOf("step" to 2).toJson()

            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            coroutineScope {
                                val first = launch { setProgress(taskDataOf("step" to 1)) }
                                firstWriteStarted.await()
                                delay(260.milliseconds)
                                val second = launch { setProgress(taskDataOf("step" to 2)) }
                                yield()
                                releaseFirstWrite.complete(Unit)
                                first.join()
                                second.join()
                            }
                            TaskResult.Success()
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, json ->
                    if (json == step1Json) {
                        firstWriteStarted.complete(Unit)
                        releaseFirstWrite.await()
                    }
                    completedWrites.add(json)
                }

            val result = executor.execute(createEntity(), taskDataOf())
            assertEquals(TaskResult.Success(), result)
            assertEquals(listOf(step1Json, step2Json), completedWrites)
        }

    @Test
    fun failedProgressWriteAllowsRetryWithSamePayload() =
        runTest {
            val writes = mutableListOf<String>()
            var shouldFail = true
            val registry =
                WorkerRegistry().apply {
                    register(createEntity().workerClassName) { input ->
                        ScriptedWorker(input) {
                            setProgress(taskDataOf("step" to 1))
                            shouldFail = false
                            delay(260.milliseconds)
                            setProgress(taskDataOf("step" to 1))
                            TaskResult.Success()
                        }
                    }
                }
            val executor =
                createExecutor(registry = registry, timeSource = testScheduler.timeSource) { _, json ->
                    if (shouldFail) {
                        throw IllegalStateException("transient error")
                    }
                    writes.add(json)
                }

            val result = executor.execute(createEntity(), taskDataOf())
            assertEquals(TaskResult.Success(), result)
            assertEquals(listOf(taskDataOf("step" to 1).toJson()), writes)
        }
}
