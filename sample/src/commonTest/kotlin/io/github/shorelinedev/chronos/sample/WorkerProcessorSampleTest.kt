package io.github.shorelinedev.chronos.sample

import io.github.shorelinedev.chronos.registerGeneratedWorkers
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.worker.ChronosWorkers
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkerProcessorSampleTest {
    @Test
    fun testGeneratedWorkersContainsAllAnnotatedWorkersAcrossFiles() {
        registerSampleWorkers()
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.shorelinedev.chronos.sample.SampleSuccessWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.shorelinedev.chronos.sample.SampleFailureWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.shorelinedev.chronos.sample.SampleRetryWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.shorelinedev.chronos.sample.SampleAdditionalWorker"))
        assertTrue(actual = ChronosWorkers.isRegistered(className = "io.github.shorelinedev.chronos.sample.SampleZeroArgWorker"))

        val registry =
            WorkerRegistry().apply {
                registerGeneratedWorkers()
            }
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.shorelinedev.chronos.sample.SampleZeroArgWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.shorelinedev.chronos.sample.SampleSuccessWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.shorelinedev.chronos.sample.SampleFailureWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.shorelinedev.chronos.sample.SampleRetryWorker",
                    inputData = taskDataOf(),
                ),
        )
        assertNotNull(
            actual =
                registry.createWorker(
                    className = "io.github.shorelinedev.chronos.sample.SampleAdditionalWorker",
                    inputData = taskDataOf(),
                ),
        )
    }
}
