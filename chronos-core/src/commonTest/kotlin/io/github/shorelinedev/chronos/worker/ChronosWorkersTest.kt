package io.github.shorelinedev.chronos.worker

import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ChronosWorkersTest {
    private class SampleWorker(
        data: TaskData,
    ) : TaskWorker(inputData = data) {
        override suspend fun doWork(): TaskResult = TaskResult.Success()
    }

    @BeforeTest
    fun setUp() {
        ChronosWorkers.reset()
    }

    @AfterTest
    fun tearDown() {
        ChronosWorkers.reset()
    }

    @Test
    fun testRegisterAndIsRegistered() {
        val workerName = "com.example.SampleWorker"
        assertFalse(actual = ChronosWorkers.isRegistered(className = workerName))

        ChronosWorkers.register(className = workerName) { SampleWorker(data = it) }

        assertTrue(actual = ChronosWorkers.isRegistered(className = workerName))
        val worker =
            ChronosWorkers.registry.createWorker(
                className = workerName,
                inputData = taskDataOf(),
            )
        assertNotNull(actual = worker)
    }

    @Test
    fun testResetClearsRegistrations() {
        val workerName = "com.example.SampleWorker"
        ChronosWorkers.register(className = workerName) { SampleWorker(data = it) }
        assertTrue(actual = ChronosWorkers.isRegistered(className = workerName))

        ChronosWorkers.reset()

        assertFalse(actual = ChronosWorkers.isRegistered(className = workerName))
    }

    @Test
    fun testUnregisteredWorkerErrorMessageMentionsRegistration() {
        val registry = WorkerRegistry()
        val exception =
            assertFailsWith<IllegalArgumentException> {
                registry.createWorker(
                    className = "com.example.UnregisteredWorker",
                    inputData = taskDataOf(),
                )
            }
        assertTrue(
            actual =
                exception.message?.contains("ChronosWorkers.register") == true ||
                    exception.message?.contains("@RegisterWorker") == true,
        )
    }

    @Test
    fun testWorkerRegistryIsolatedInstance() {
        val registry = WorkerRegistry()
        val workerName = "com.example.IsolatedWorker"
        assertFalse(actual = registry.isRegistered(className = workerName))

        registry.register(className = workerName) { SampleWorker(data = it) }

        assertTrue(actual = registry.isRegistered(className = workerName))
        assertFalse(actual = ChronosWorkers.isRegistered(className = workerName))
    }
}
