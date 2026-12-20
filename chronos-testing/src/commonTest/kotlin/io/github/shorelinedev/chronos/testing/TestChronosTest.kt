package io.github.shorelinedev.chronos.testing

import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TestChronosTest {
    private class SampleWorker(
        data: TaskData,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = TaskResult.Success()
    }

    private class ParityWorker(
        data: TaskData,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult {
            val step = parityAttempts + 1
            parityAttempts = step
            setProgress(io.github.shorelinedev.chronos.task.model.taskDataOf("pct" to step * 50))
            parityProgress.add(step * 50)
            return if (step == 1) TaskResult.Retry else TaskResult.Success()
        }

        companion object {
            var parityAttempts = 0
            val parityProgress = mutableListOf<Int>()
        }
    }

    private val registry =
        WorkerRegistry().apply {
            register("io.github.shorelinedev.chronos.testing.TestChronosTest.SampleWorker") { SampleWorker(it) }
        }

    @Test
    fun testCancelTaskByIdSetsState() =
        runTest {
            val testChronos = TestChronos(registry)
            val req = OneTimeTaskRequest.Builder(SampleWorker::class).build()

            testChronos.enqueueTask("cancel_by_id", ExistingTaskPolicy.REPLACE, req)
            val initial = testChronos.observeTask(req.id).first()
            assertEquals(TaskState.ENQUEUED, initial?.state)

            testChronos.cancelTaskById(req.id)
            val afterCancel = testChronos.observeTask(req.id).first()
            assertEquals(TaskState.CANCELLED, afterCancel?.state)
        }

    @Test
    fun testTagCancellationWorks() =
        runTest {
            val testChronos = TestChronos(registry)
            val req1 = OneTimeTaskRequest.Builder(SampleWorker::class).addTag("tag-a").build()
            val req2 = OneTimeTaskRequest.Builder(SampleWorker::class).addTag("tag-b").build()

            testChronos.enqueueTask("tag_a", ExistingTaskPolicy.REPLACE, req1)
            testChronos.enqueueTask("tag_b", ExistingTaskPolicy.REPLACE, req2)

            testChronos.cancelTaskByTag("tag-a")

            val info1 = testChronos.observeTask(req1.id).first()
            val info2 = testChronos.observeTask(req2.id).first()

            assertEquals(TaskState.CANCELLED, info1?.state)
            assertEquals(TaskState.ENQUEUED, info2?.state)
        }

    @Test
    fun testObserveTasksByTagFiltersProperly() =
        runTest {
            val testChronos = TestChronos(registry)
            val req1 =
                OneTimeTaskRequest
                    .Builder(SampleWorker::class)
                    .addTag("shared")
                    .addTag("first")
                    .build()
            val req2 =
                OneTimeTaskRequest
                    .Builder(SampleWorker::class)
                    .addTag("shared")
                    .addTag("second")
                    .build()
            val req3 = OneTimeTaskRequest.Builder(SampleWorker::class).addTag("other").build()

            testChronos.enqueueTask("shared_1", ExistingTaskPolicy.REPLACE, req1)
            testChronos.enqueueTask("shared_2", ExistingTaskPolicy.REPLACE, req2)
            testChronos.enqueueTask("other", ExistingTaskPolicy.REPLACE, req3)

            val sharedTasks = testChronos.observeTasksByTag("shared").first()
            assertEquals(2, sharedTasks.size)
            assertEquals(setOf(req1.id, req2.id), sharedTasks.map { it.id }.toSet())

            val firstTasks = testChronos.observeTasksByTag("first").first()
            assertEquals(1, firstTasks.size)
            assertEquals(req1.id, firstTasks.first().id)
        }

    @Test
    fun testRunPendingTasksNowExecutesAndSucceeds() =
        runTest {
            val testChronos = TestChronos(registry)
            val req = OneTimeTaskRequest.Builder(SampleWorker::class).build()

            testChronos.enqueueTask("run_pending", ExistingTaskPolicy.REPLACE, req)
            testChronos.runPendingTasksNow()

            val info = testChronos.observeTask(req.id).first()
            assertNotNull(info)
            assertEquals(TaskState.SUCCEEDED, info.state)
        }

    @Test
    fun testProgressDelayRetryBackoffPeriodicAndExistingPolicyParity() =
        runTest {
            ParityWorker.parityAttempts = 0
            ParityWorker.parityProgress.clear()

            val parityRegistry =
                WorkerRegistry().apply {
                    register(ParityWorker::class.qualifiedName!!) { ParityWorker(it) }
                    register(SampleWorker::class.qualifiedName!!) { SampleWorker(it) }
                }
            val clock = FakeClock(nowMs = 10_000L)
            val testChronos = TestChronos(registry = parityRegistry, clock = clock)

            val delayed =
                OneTimeTaskRequest
                    .Builder(ParityWorker::class)
                    .setInitialDelay(10.seconds)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, initialDelay = 5.seconds, maxRetries = 2)
                    .build()

            testChronos.enqueueTask("sync", ExistingTaskPolicy.KEEP, delayed)
            testChronos.runPendingTasksNow()
            assertEquals(TaskState.ENQUEUED, testChronos.getTask(delayed.id)?.state)

            // KEEP drops duplicate while active
            val duplicate = OneTimeTaskRequest.Builder(SampleWorker::class).build()
            testChronos.enqueueTask("sync", ExistingTaskPolicy.KEEP, duplicate)
            assertNull(testChronos.getTask(duplicate.id))

            testChronos.advanceTimeByAndRun(10.seconds)
            assertEquals(TaskState.RETRYING, testChronos.getTask(delayed.id)?.state)
            assertEquals(listOf(50), ParityWorker.parityProgress)

            testChronos.advanceTimeByAndRun(5.seconds)
            assertEquals(TaskState.SUCCEEDED, testChronos.getTask(delayed.id)?.state)
            assertEquals(2, ParityWorker.parityAttempts)

            // Periodic rescheduling
            val periodic = PeriodicTaskRequest.Builder(SampleWorker::class, repeatInterval = 15.minutes).build()
            testChronos.enqueuePeriodicTask("heartbeat", ExistingTaskPolicy.REPLACE, periodic)
            testChronos.runPendingTasksNow()
            val afterRun = testChronos.getTask(periodic.id)
            assertEquals(TaskState.ENQUEUED, afterRun?.state)
            assertEquals(0, afterRun?.runAttemptCount)
            assertEquals(clock.nowMs + 15.minutes.inWholeMilliseconds, afterRun?.scheduledAt)
        }
}
