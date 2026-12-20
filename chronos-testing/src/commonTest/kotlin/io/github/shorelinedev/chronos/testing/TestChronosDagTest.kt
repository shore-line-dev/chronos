package io.github.shorelinedev.chronos.testing

import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.buildTaskGraph
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.policy.InputMerger
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TestChronosDagTest {
    private class WorkerA(
        data: TaskData,
        private val action: (TaskData) -> TaskResult,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = action(inputData)
    }

    private class WorkerB(
        data: TaskData,
        private val action: (TaskData) -> TaskResult,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = action(inputData)
    }

    private class WorkerC(
        data: TaskData,
        private val action: (TaskData) -> TaskResult,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = action(inputData)
    }

    private class WorkerD(
        data: TaskData,
        private val action: (TaskData) -> TaskResult,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = action(inputData)
    }

    private class WorkerE(
        data: TaskData,
        private val action: (TaskData) -> TaskResult,
    ) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = action(inputData)
    }

    private fun createRegistry(
        onA: (TaskData) -> TaskResult = { TaskResult.Success() },
        onB: (TaskData) -> TaskResult = { TaskResult.Success() },
        onC: (TaskData) -> TaskResult = { TaskResult.Success() },
        onD: (TaskData) -> TaskResult = { TaskResult.Success() },
        onE: (TaskData) -> TaskResult = { TaskResult.Success() },
    ): WorkerRegistry =
        WorkerRegistry().apply {
            register(requireNotNull(WorkerA::class.qualifiedName)) { WorkerA(it, onA) }
            register(requireNotNull(WorkerB::class.qualifiedName)) { WorkerB(it, onB) }
            register(requireNotNull(WorkerC::class.qualifiedName)) { WorkerC(it, onC) }
            register(requireNotNull(WorkerD::class.qualifiedName)) { WorkerD(it, onD) }
            register(requireNotNull(WorkerE::class.qualifiedName)) { WorkerE(it, onE) }
        }

    @Test
    fun diamondGraphExecutesInOrderAndMergesWithOverwriting() =
        runTest {
            val executionOrder = mutableListOf<String>()
            var bInput: TaskData? = null
            var cInput: TaskData? = null
            var dInput: TaskData? = null

            val registry =
                createRegistry(
                    onA = { input ->
                        executionOrder.add("A")
                        TaskResult.Success(
                            outputData = taskDataOf("seed" to input.getString("init")!!, "fromA" to "valA"),
                        )
                    },
                    onB = { input ->
                        executionOrder.add("B")
                        bInput = input
                        TaskResult.Success(
                            outputData = taskDataOf("shared" to "fromB", "bKey" to 1, "bOnly" to "yes"),
                        )
                    },
                    onC = { input ->
                        executionOrder.add("C")
                        cInput = input
                        TaskResult.Success(
                            outputData = taskDataOf("shared" to "fromC", "cKey" to 2),
                        )
                    },
                    onD = { input ->
                        executionOrder.add("D")
                        dInput = input
                        TaskResult.Success(outputData = taskDataOf("done" to true))
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).setInputData(taskDataOf("init" to "hello")).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD =
                OneTimeTaskRequest
                    .Builder(WorkerD::class)
                    .setInputMerger(InputMerger.Overwriting)
                    .setInputData(taskDataOf("bKey" to 99, "dStatic" to true))
                    .build()

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    add(taskD, dependsOn = listOf(taskB, taskC))
                }

            chronos.enqueue(graph)
            assertEquals(4, chronos.enqueuedRequests.size)

            chronos.runPendingTasksNow()

            assertEquals(0, chronos.enqueuedRequests.size)
            assertEquals("A", executionOrder.first())
            assertEquals("D", executionOrder.last())
            assertTrue(executionOrder.subList(1, 3).toSet() == setOf("B", "C"))

            assertEquals("hello", bInput?.getString("seed"))
            assertEquals("valA", bInput?.getString("fromA"))
            assertEquals("hello", cInput?.getString("seed"))
            assertEquals("valA", cInput?.getString("fromA"))

            assertNotNull(dInput)
            // C follows B in dependsOn order so C overwrites B on "shared"
            assertEquals("fromC", dInput.getString("shared"))
            assertEquals("yes", dInput.getString("bOnly"))
            assertEquals(2, dInput.getInt("cKey", -1))
            // taskD's own taskData takes precedence over parent output for "bKey"
            assertEquals(99, dInput.getInt("bKey", -1))
            assertTrue(dInput.getBoolean("dStatic", false))

            listOf(taskA, taskB, taskC, taskD).forEach { req ->
                assertEquals(TaskState.SUCCEEDED, chronos.observeTask(req.id).first()?.state)
            }
            assertEquals(true, chronos.getTask(taskD.id)?.outputData?.getBoolean("done", false))
        }

    @Test
    fun diamondGraphMergesParentOutputsWithArrayCreating() =
        runTest {
            var dInput: TaskData? = null
            val registry =
                createRegistry(
                    onA = { TaskResult.Success(taskDataOf("root" to "R")) },
                    onB = { TaskResult.Success(taskDataOf("item" to "alpha", "bOnly" to 10)) },
                    onC = { TaskResult.Success(taskDataOf("item" to "beta", "cOnly" to 20)) },
                    onD = { input ->
                        dInput = input
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD =
                OneTimeTaskRequest
                    .Builder(WorkerD::class)
                    .setInputMerger(InputMerger.ArrayCreating)
                    .setInputData(taskDataOf("staticKey" to "final"))
                    .build()

            val graph =
                TaskGraph
                    .of(taskA)
                    .followedBy(listOf(taskB, taskC))
                    .followedBy(taskD)

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertNotNull(dInput)
            assertEquals(listOf("alpha", "beta"), dInput.getStringList("item"))
            assertEquals(10, dInput.getInt("bOnly", -1))
            assertEquals(20, dInput.getInt("cOnly", -1))
            assertEquals("final", dInput.getString("staticKey"))
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskD.id)?.state)
        }

    @Test
    fun fanInStopOnFailureMarksDownstreamFailedWithoutRunning() =
        runTest {
            var dExecuted = false
            var eExecuted = false
            val registry =
                createRegistry(
                    onA = { TaskResult.Success() },
                    onB = { TaskResult.Failure(taskDataOf("error" to "B failed")) },
                    onC = { TaskResult.Success() },
                    onD = {
                        dExecuted = true
                        TaskResult.Success()
                    },
                    onE = {
                        eExecuted = true
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD = OneTimeTaskRequest.Builder(WorkerD::class).build()
            val taskE = OneTimeTaskRequest.Builder(WorkerE::class).build()

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    add(taskD, dependsOn = listOf(taskB, taskC), onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                    add(taskE, dependsOn = listOf(taskD), onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                }

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertFalse(dExecuted)
            assertFalse(eExecuted)
            assertEquals(0, chronos.enqueuedRequests.size)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.FAILED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskC.id)?.state)
            assertEquals(TaskState.FAILED, chronos.getTask(taskD.id)?.state)
            assertEquals(TaskState.FAILED, chronos.getTask(taskE.id)?.state)
        }

    @Test
    fun fanInContinueOnFailureUnblocksChildAndMergesOnlySucceededParents() =
        runTest {
            var dInput: TaskData? = null
            var dExecuted = false
            val registry =
                createRegistry(
                    onA = { TaskResult.Success(taskDataOf("fromA" to "ok")) },
                    onB = { TaskResult.Failure(taskDataOf("error" to "b-err", "k" to "fromFailedB")) },
                    onC = { TaskResult.Success(taskDataOf("k" to "fromSucceededC", "cVal" to 7)) },
                    onD = { input ->
                        dExecuted = true
                        dInput = input
                        TaskResult.Success(taskDataOf("recovered" to true))
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD =
                OneTimeTaskRequest
                    .Builder(WorkerD::class)
                    .setInputData(taskDataOf("dOwn" to "yes"))
                    .build()

            val branchB = TaskGraph.of(taskA).followedBy(taskB)
            val branchC = TaskGraph.of(taskA).followedBy(taskC)
            val graph =
                TaskGraph
                    .merge(branchB, branchC, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
                    .followedBy(taskD)

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertTrue(dExecuted)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.FAILED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskC.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskD.id)?.state)

            assertNotNull(dInput)
            // Failed parent B's output must not be merged; only succeeded parent C's output + D's input
            assertNull(dInput.getString("error"))
            assertEquals("fromSucceededC", dInput.getString("k"))
            assertEquals(7, dInput.getInt("cVal", -1))
            assertEquals("yes", dInput.getString("dOwn"))
        }

    @Test
    fun fanInMixedPoliciesStopsWhenStopOnFailureParentFails() =
        runTest {
            var dExecuted = false
            val registry =
                createRegistry(
                    onA = { TaskResult.Success() },
                    onB = { TaskResult.Failure() },
                    onC = { TaskResult.Success() },
                    onD = {
                        dExecuted = true
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD = OneTimeTaskRequest.Builder(WorkerD::class).build()

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    addEdge(parent = taskB, child = taskD, onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                    addEdge(parent = taskC, child = taskD, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
                }

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertFalse(dExecuted)
            assertEquals(TaskState.FAILED, chronos.getTask(taskD.id)?.state)
        }

    @Test
    fun cancelRootCascadesThroughEntireDiamond() =
        runTest {
            val executed = mutableListOf<String>()
            val registry =
                createRegistry(
                    onA = {
                        executed.add("A")
                        TaskResult.Success()
                    },
                    onB = {
                        executed.add("B")
                        TaskResult.Success()
                    },
                    onC = {
                        executed.add("C")
                        TaskResult.Success()
                    },
                    onD = {
                        executed.add("D")
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD = OneTimeTaskRequest.Builder(WorkerD::class).build()

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    add(taskD, dependsOn = listOf(taskB, taskC))
                }

            chronos.enqueue(graph)
            chronos.cancelTaskById(taskA.id)

            assertEquals(TaskState.CANCELLED, chronos.observeTask(taskA.id).first()?.state)
            assertEquals(TaskState.CANCELLED, chronos.observeTask(taskB.id).first()?.state)
            assertEquals(TaskState.CANCELLED, chronos.observeTask(taskC.id).first()?.state)
            assertEquals(TaskState.CANCELLED, chronos.observeTask(taskD.id).first()?.state)

            chronos.runPendingTasksNow()

            assertTrue(executed.isEmpty())
            assertEquals(0, chronos.enqueuedRequests.size)
        }

    @Test
    fun cancelSingleBranchCascadesToJoinWithoutBlockingSiblingBranch() =
        runTest {
            val executed = mutableListOf<String>()
            val registry =
                createRegistry(
                    onA = {
                        executed.add("A")
                        TaskResult.Success()
                    },
                    onB = {
                        executed.add("B")
                        TaskResult.Success()
                    },
                    onC = {
                        executed.add("C")
                        TaskResult.Success()
                    },
                    onD = {
                        executed.add("D")
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).addTag("cancel-branch").build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD = OneTimeTaskRequest.Builder(WorkerD::class).build()

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    add(taskD, dependsOn = listOf(taskB, taskC))
                }

            chronos.enqueue(graph)
            chronos.cancelTaskByTag("cancel-branch")

            // B and downstream D are cancelled immediately; A and sibling C remain ENQUEUED
            assertEquals(TaskState.ENQUEUED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.ENQUEUED, chronos.getTask(taskC.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskD.id)?.state)

            chronos.runPendingTasksNow()

            assertEquals(listOf("A", "C"), executed)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskC.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskD.id)?.state)

            // Cancelling an already finished task leaves its terminal state untouched
            chronos.cancelTaskById(taskA.id)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
        }

    @Test
    fun midExecutionBranchCancellationStopsDownstreamTasks() =
        runTest {
            lateinit var chronos: TestChronos
            val executed = mutableListOf<String>()
            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC = OneTimeTaskRequest.Builder(WorkerC::class).build()
            val taskD = OneTimeTaskRequest.Builder(WorkerD::class).build()

            val registry =
                createRegistry(
                    onA = {
                        executed.add("A")
                        chronos.cancelTaskById(taskB.id)
                        TaskResult.Success()
                    },
                    onB = {
                        executed.add("B")
                        TaskResult.Success()
                    },
                    onC = {
                        executed.add("C")
                        TaskResult.Success()
                    },
                    onD = {
                        executed.add("D")
                        TaskResult.Success()
                    },
                )
            chronos = TestChronos(registry)

            val graph =
                buildTaskGraph {
                    add(taskA)
                    add(taskB, dependsOn = listOf(taskA))
                    add(taskC, dependsOn = listOf(taskA))
                    add(taskD, dependsOn = listOf(taskB, taskC))
                }

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertEquals(listOf("A", "C"), executed)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskC.id)?.state)
            assertEquals(TaskState.CANCELLED, chronos.getTask(taskD.id)?.state)
        }

    @Test
    fun linearTaskChainRespectsOrderAndRetryBlocking() =
        runTest {
            val executed = mutableListOf<String>()
            var aAttempts = 0
            val registry =
                createRegistry(
                    onA = {
                        executed.add("A")
                        aAttempts++
                        if (aAttempts == 1) TaskResult.Retry else TaskResult.Success(taskDataOf("fromA" to "ok"))
                    },
                    onB = { input ->
                        executed.add("B")
                        assertEquals("ok", input.getString("fromA"))
                        TaskResult.Success()
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val graph = TaskGraph.of(taskA).followedBy(taskB)

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertEquals(listOf("A"), executed)
            assertEquals(TaskState.RETRYING, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.ENQUEUED, chronos.getTask(taskB.id)?.state)
            assertEquals(listOf(taskB), chronos.enqueuedRequests.toList())

            chronos.advanceTimeByAndRun(30.seconds)

            assertEquals(listOf("A", "A", "B"), executed)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskB.id)?.state)
            assertEquals(0, chronos.enqueuedRequests.size)
        }

    @Test
    fun linearTaskChainPassesOutputsAndHandlesContinueOnFailure() =
        runTest {
            var cInput: TaskData? = null
            val registry =
                createRegistry(
                    onA = { TaskResult.Success(taskDataOf("stepA" to 1)) },
                    onB = { input ->
                        assertEquals(1, input.getInt("stepA", -1))
                        TaskResult.Failure(taskDataOf("error" to "b-boom"))
                    },
                    onC = { input ->
                        cInput = input
                        TaskResult.Success(taskDataOf("recovered" to true))
                    },
                )
            val chronos = TestChronos(registry)

            val taskA = OneTimeTaskRequest.Builder(WorkerA::class).build()
            val taskB = OneTimeTaskRequest.Builder(WorkerB::class).build()
            val taskC =
                OneTimeTaskRequest
                    .Builder(WorkerC::class)
                    .setInputData(taskDataOf("fallback" to "yes"))
                    .build()

            val graph =
                TaskGraph
                    .of(taskA)
                    .followedBy(taskB, onFailure = DependentTaskPolicy.STOP_ON_FAILURE)
                    .followedBy(taskC, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)

            chronos.enqueue(graph)
            chronos.runPendingTasksNow()

            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskA.id)?.state)
            assertEquals(TaskState.FAILED, chronos.getTask(taskB.id)?.state)
            assertEquals(TaskState.SUCCEEDED, chronos.getTask(taskC.id)?.state)
            assertEquals("yes", cInput?.getString("fallback"))
            assertNull(cInput?.getString("error"))
        }
}
