package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.task.CyclicDependencyException
import io.github.shorelinedev.chronos.task.DagValidator
import io.github.shorelinedev.chronos.task.TaskDependencyEdge
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.buildTaskGraph
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.fromJson
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.model.toJson
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.policy.InputMerger
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.testing.TestChronos
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class DagApiAndValidatorTest {

    private class NoOpWorker(data: TaskData) : TaskWorker(data) {
        override suspend fun doWork(): TaskResult = TaskResult.Success()
    }

    private fun newTask(
        tag: String = "t",
        merger: InputMerger = InputMerger.Overwriting,
    ): OneTimeTaskRequest = OneTimeTaskRequest.Builder(NoOpWorker::class)
        .addTag(tag)
        .setInputMerger(merger)
        .build()

    @Test
    fun `buildTaskGraph supports linear topology`() {
        val a = newTask("a")
        val b = newTask("b")
        val c = newTask("c")

        val graph = buildTaskGraph {
            add(a)
            add(b, dependsOn = listOf(a))
            add(c, dependsOn = listOf(b), onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
        }

        assertEquals(listOf(a, b, c), graph.tasks)
        assertEquals(
            listOf(
                TaskDependencyEdge(a.id, b.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(b.id, c.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
            ),
            graph.edges,
        )
        assertEquals(listOf(a, b, c), graph.topologicalOrder())
    }

    @Test
    fun `buildTaskGraph supports fan-out topology`() {
        val root = newTask("root")
        val child1 = newTask("child1")
        val child2 = newTask("child2")
        val child3 = newTask("child3")

        val graph = buildTaskGraph {
            add(root)
            add(child1, dependsOn = listOf(root))
            add(child2, dependsOn = listOf(root))
            add(child3, dependsOn = listOf(root))
        }

        assertEquals(4, graph.tasks.size)
        assertEquals(3, graph.edges.size)
        val order = graph.topologicalOrder().map { it.id }
        assertEquals(root.id, order.first())
        assertEquals(setOf(root.id, child1.id, child2.id, child3.id), order.toSet())
    }

    @Test
    fun `buildTaskGraph supports fan-in topology`() {
        val p1 = newTask("p1")
        val p2 = newTask("p2")
        val sink = newTask("sink")

        val graph = buildTaskGraph {
            add(p1)
            add(p2)
            add(sink, dependsOn = listOf(p1, p2))
        }

        assertEquals(3, graph.tasks.size)
        assertEquals(
            setOf(
                TaskDependencyEdge(p1.id, sink.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(p2.id, sink.id, DependentTaskPolicy.STOP_ON_FAILURE),
            ),
            graph.edges.toSet(),
        )
        val order = graph.topologicalOrder().map { it.id }
        assertEquals(sink.id, order.last())
    }

    @Test
    fun `buildTaskGraph supports diamond topology via addEdge`() {
        val root = newTask("root")
        val left = newTask("left")
        val right = newTask("right")
        val join = newTask("join")

        val graph = buildTaskGraph {
            addEdge(parent = root, child = left)
            addEdge(parent = root, child = right)
            addEdge(parent = left, child = join)
            addEdge(parent = right, child = join)
        }

        assertEquals(4, graph.tasks.size)
        assertEquals(4, graph.edges.size)
        val order = graph.topologicalOrder().map { it.id }
        assertEquals(root.id, order.first())
        assertEquals(join.id, order.last())
        assertTrue(order.indexOf(left.id) > order.indexOf(root.id))
        assertTrue(order.indexOf(right.id) > order.indexOf(root.id))
        assertTrue(order.indexOf(join.id) > order.indexOf(left.id))
        assertTrue(order.indexOf(join.id) > order.indexOf(right.id))
    }

    @Test
    fun `TaskGraph graph list and followedBy list builds fan-out and fan-in`() = runTest {
        val chronos = TestChronos(
            registry = WorkerRegistry().apply {
                register(NoOpWorker::class.qualifiedName!!) { NoOpWorker(it) }
            },
        )
        val r1 = newTask("r1")
        val r2 = newTask("r2")
        val mid1 = newTask("mid1")
        val mid2 = newTask("mid2")
        val finalTask = newTask("final")

        val graph = chronos.graph(listOf(r1, r2))
            .followedBy(listOf(mid1, mid2))
            .followedBy(finalTask, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)

        assertEquals(5, graph.tasks.size)
        assertEquals(
            setOf(
                TaskDependencyEdge(r1.id, mid1.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(r1.id, mid2.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(r2.id, mid1.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(r2.id, mid2.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(mid1.id, finalTask.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
                TaskDependencyEdge(mid2.id, finalTask.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
            ),
            graph.edges.toSet(),
        )

        chronos.enqueue(graph)
        assertEquals(5, chronos.enqueuedRequests.size)
        chronos.runPendingTasksNow()
        assertEquals(TaskState.SUCCEEDED, chronos.observeTask(finalTask.id).first()?.state)
    }

    @Test
    fun `TaskGraph merge supports shared diamond ancestors and failure policy`() {
        val root = newTask("root")
        val left = newTask("left")
        val right = newTask("right")
        val join = newTask("join")

        val g1 = TaskGraph.of(root).followedBy(left)
        val g2 = TaskGraph.of(root).followedBy(right)

        val graph = TaskGraph.merge(
            g1,
            g2,
            onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE,
        ).followedBy(join)

        assertEquals(4, graph.tasks.size)
        assertEquals(
            setOf(
                TaskDependencyEdge(root.id, left.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(root.id, right.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(left.id, join.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
                TaskDependencyEdge(right.id, join.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
            ),
            graph.edges.toSet(),
        )
    }

    @Test
    fun `TaskGraph supports sequential chaining and branching via followedBy list`() {
        val a = newTask("a")
        val b = newTask("b")
        val c = newTask("c")
        val d = newTask("d")

        val linearGraph = TaskGraph.of(a)
            .followedBy(b, onFailure = DependentTaskPolicy.CONTINUE_ON_FAILURE)
        assertEquals(listOf(a, b), linearGraph.tasks)
        assertEquals(
            listOf(TaskDependencyEdge(a.id, b.id, DependentTaskPolicy.CONTINUE_ON_FAILURE)),
            linearGraph.edges,
        )

        val branchedGraph = linearGraph.followedBy(listOf(c, d))
        assertEquals(4, branchedGraph.tasks.size)
        assertEquals(
            setOf(
                TaskDependencyEdge(a.id, b.id, DependentTaskPolicy.CONTINUE_ON_FAILURE),
                TaskDependencyEdge(b.id, c.id, DependentTaskPolicy.STOP_ON_FAILURE),
                TaskDependencyEdge(b.id, d.id, DependentTaskPolicy.STOP_ON_FAILURE),
            ),
            branchedGraph.edges.toSet(),
        )
    }

    @Test
    fun `DagValidator rejects self-loop with CyclicDependencyException`() {
        val a = newTask("a")
        assertFailsWith<CyclicDependencyException> {
            TaskGraph(
                tasks = listOf(a),
                edges = listOf(TaskDependencyEdge(a.id, a.id)),
            )
        }
    }

    @Test
    fun `DagValidator rejects 2-node cycle with CyclicDependencyException`() {
        val a = newTask("a")
        val b = newTask("b")
        assertFailsWith<CyclicDependencyException> {
            TaskGraph(
                tasks = listOf(a, b),
                edges = listOf(
                    TaskDependencyEdge(a.id, b.id),
                    TaskDependencyEdge(b.id, a.id),
                ),
            )
        }
    }

    @Test
    fun `DagValidator rejects 3-node cycle with CyclicDependencyException`() {
        val a = newTask("a")
        val b = newTask("b")
        val c = newTask("c")
        assertFailsWith<CyclicDependencyException> {
            buildTaskGraph {
                addEdge(a, b)
                addEdge(b, c)
                addEdge(c, a)
            }
        }
    }

    @Test
    fun `DagValidator rejects disconnected cycle alongside valid acyclic subgraph`() {
        val x = newTask("x")
        val y = newTask("y")
        val a = newTask("a")
        val b = newTask("b")
        val c = newTask("c")

        assertFailsWith<CyclicDependencyException> {
            buildTaskGraph {
                addEdge(x, y)
                addEdge(a, b)
                addEdge(b, c)
                addEdge(c, a)
            }
        }
    }

    @Test
    fun `DagValidator rejects unknown task IDs and duplicate task IDs`() {
        val a = newTask("a")
        val b = newTask("b")

        assertFailsWith<IllegalArgumentException> {
            TaskGraph(
                tasks = listOf(a),
                edges = listOf(TaskDependencyEdge(a.id, b.id)),
            )
        }

        assertFailsWith<IllegalArgumentException> {
            TaskGraph(
                tasks = listOf(a, a),
                edges = emptyList(),
            )
        }
    }

    @Test
    fun `DagValidator validateAcyclic detects cycles across existing and appended edges`() {
        DagValidator.validateAcyclic(
            nodes = setOf("a", "b", "c"),
            edges = listOf("a" to "b", "b" to "c"),
        )

        assertFailsWith<CyclicDependencyException> {
            DagValidator.validateAcyclic(
                nodes = setOf("a", "b", "c"),
                edges = listOf("a" to "b", "b" to "c", "c" to "a"),
            )
        }
    }

    @Test
    fun `InputMerger Overwriting merges in order with later entries winning`() {
        val first = taskDataOf("shared" to "old", "firstOnly" to 1)
        val second = taskDataOf("shared" to "new", "secondOnly" to true)

        val merged = InputMerger.Overwriting.merge(listOf(first, second))

        assertEquals("new", merged.getString("shared"))
        assertEquals(1, merged.getInt("firstOnly", 0))
        assertEquals(true, merged.getBoolean("secondOnly", false))
        assertTrue(InputMerger.Overwriting.merge(emptyList()).isEmpty())
    }

    @Test
    fun `InputMerger ArrayCreating collects colliding keys into lists and round-trips JSON`() {
        val p1 = taskDataOf("item" to "alpha", "count" to 10, "unique1" to "u1")
        val p2 = taskDataOf("item" to "beta", "count" to 20, "unique2" to 99L)
        val p3 = taskDataOf("item" to listOf("gamma", "delta"))

        val merged = InputMerger.ArrayCreating.merge(listOf(p1, p2, p3))

        assertEquals(listOf("alpha", "beta", "gamma", "delta"), merged.getStringList("item"))
        assertEquals(listOf(10, 20), merged.getIntList("count"))
        assertEquals("u1", merged.getString("unique1"))
        assertEquals(99L, merged.getLong("unique2", 0L))
        assertNull(merged.getList("unique1"))

        val roundTripped = TaskData.fromJson(merged.toJson())
        assertEquals(listOf("alpha", "beta", "gamma", "delta"), roundTripped.getStringList("item"))
        assertEquals(listOf(10, 20), roundTripped.getIntList("count"))
        assertEquals("u1", roundTripped.getString("unique1"))
        assertEquals(99L, roundTripped.getLong("unique2", 0L))
    }

    @Test
    fun `TaskRequestBuilder defaults to Overwriting and supports setInputMerger`() {
        val defaultOneTime = OneTimeTaskRequest.Builder(NoOpWorker::class).build()
        assertEquals(InputMerger.Overwriting, defaultOneTime.inputMerger)

        val arrayOneTime = OneTimeTaskRequest.Builder(NoOpWorker::class)
            .setInputMerger(InputMerger.ArrayCreating)
            .build()
        assertEquals(InputMerger.ArrayCreating, arrayOneTime.inputMerger)

        val defaultPeriodic = PeriodicTaskRequest.Builder(NoOpWorker::class, repeatInterval = 15.minutes).build()
        assertEquals(InputMerger.Overwriting, defaultPeriodic.inputMerger)

        val arrayPeriodic = PeriodicTaskRequest.Builder(NoOpWorker::class, repeatInterval = 15.minutes)
            .setInputMerger(InputMerger.ArrayCreating)
            .build()
        assertEquals(InputMerger.ArrayCreating, arrayPeriodic.inputMerger)

        assertEquals(InputMerger.Overwriting, InputMerger.fromId("OVERWRITING"))
        assertEquals(InputMerger.ArrayCreating, InputMerger.fromId("ARRAY_CREATING"))
        assertEquals(InputMerger.Overwriting, InputMerger.fromId("UNKNOWN"))
    }
}
