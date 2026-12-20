package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.engine.ActiveTaskRegistry
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.testing.TestChronos
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import io.github.shorelinedev.chronos.worker.InternalChronosApi
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ChronosRevampTest {
    private class SimpleWorker(
        inputData: TaskData,
    ) : TaskWorker(inputData) {
        override suspend fun doWork(): TaskResult {
            val shouldFail = inputData.getBoolean("fail", false)
            return if (shouldFail) {
                TaskResult.Failure(taskDataOf("error" to "failed"))
            } else {
                TaskResult.Success(taskDataOf("ok" to true))
            }
        }
    }

    private class ForegroundTestWorker(
        inputData: TaskData,
    ) : TaskWorker(inputData) {
        override suspend fun doWork(): TaskResult {
            setForeground(ForegroundInfo(notificationId = 42, title = "Syncing"))
            return TaskResult.Success()
        }
    }

    @Test
    fun testActiveTaskRegistryCancelsAndAwaitsJobs() =
        runTest {
            val registry = ActiveTaskRegistry()
            val started = CompletableDeferred<Unit>()
            var cancelled = false

            val job =
                launch {
                    try {
                        started.complete(Unit)
                        delay(duration = 60.seconds)
                    } finally {
                        cancelled = true
                    }
                }
            started.await()
            registry.register(taskId = "task-1", job = job)
            registry.cancel(taskId = "task-1")
            registry.awaitAll()

            assertTrue(cancelled)
            assertFalse(job.isActive)
        }

    @Test
    fun testExpeditedBuilderFlag() {
        val normal = OneTimeTaskRequest.Builder(SimpleWorker::class).build()
        val expedited = OneTimeTaskRequest.Builder(SimpleWorker::class).setExpedited().build()

        assertFalse(normal.isExpedited)
        assertTrue(expedited.isExpedited)
    }

    @OptIn(InternalChronosApi::class)
    @Test
    fun testWorkerSetForegroundInvokesListener() =
        runTest {
            var captured: ForegroundInfo? = null
            val worker = ForegroundTestWorker(taskDataOf())
            worker.setForegroundListener { info -> captured = info }

            val result = worker.doWork()
            assertTrue(result is TaskResult.Success)
            assertEquals(42, captured?.notificationId)
            assertEquals("Syncing", captured?.title)
        }

    @Test
    fun testAppendOrReplaceReplacesFailedChain() =
        runTest {
            val registry =
                WorkerRegistry().apply {
                    register(SimpleWorker::class.qualifiedName!!) { SimpleWorker(it) }
                }
            val chronos = TestChronos(registry)

            val failing =
                OneTimeTaskRequest
                    .Builder(SimpleWorker::class)
                    .setInputData(taskDataOf("fail" to true))
                    .build()
            chronos.enqueueTask("pipeline", ExistingTaskPolicy.REPLACE, failing)
            chronos.runPendingTasksNow()
            assertEquals(TaskState.FAILED, chronos.observeTask(failing.id).first()?.state)

            val recovery = OneTimeTaskRequest.Builder(SimpleWorker::class).build()
            chronos.enqueueTask("pipeline", ExistingTaskPolicy.APPEND_OR_REPLACE, recovery)
            chronos.runPendingTasksNow()

            val info = chronos.observeTask(recovery.id).first()
            assertNotNull(info)
            assertEquals(TaskState.SUCCEEDED, info.state)
        }

    @Test
    fun testUniqueGraphKeepAndReplace() =
        runTest {
            val registry =
                WorkerRegistry().apply {
                    register(SimpleWorker::class.qualifiedName!!) { SimpleWorker(it) }
                }
            val chronos = TestChronos(registry)

            val a1 = OneTimeTaskRequest.Builder(SimpleWorker::class).build()
            val b1 = OneTimeTaskRequest.Builder(SimpleWorker::class).build()
            chronos.enqueue("graph-job", ExistingTaskPolicy.KEEP, chronos.graph(a1).followedBy(b1))

            val a2 = OneTimeTaskRequest.Builder(SimpleWorker::class).build()
            chronos.enqueue("graph-job", ExistingTaskPolicy.KEEP, chronos.graph(a2))

            assertEquals(null, chronos.getTask(a2.id))

            chronos.runPendingTasksNow()
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(a1.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(b1.id)?.state)
        }
}
