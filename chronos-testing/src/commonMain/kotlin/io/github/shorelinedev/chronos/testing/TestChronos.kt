package io.github.shorelinedev.chronos.testing

import io.github.shorelinedev.chronos.Chronos
import io.github.shorelinedev.chronos.task.TaskDependencyEdge
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.TaskInfo
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.task.request.TaskRequest
import io.github.shorelinedev.chronos.worker.InternalChronosApi
import io.github.shorelinedev.chronos.worker.StopReason
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout
import kotlin.jvm.JvmOverloads
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fully in-memory, deterministic implementation of [Chronos] designed for unit and integration testing.
 *
 * `TestChronos` eliminates the need for filesystem SQLite databases, native background daemons,
 * or OS-level schedulers (WorkManager on Android or BGTaskScheduler on iOS). All enqueued task requests
 * are buffered in memory and will NOT execute automatically in the background; instead, test authors
 * exert deterministic control over task execution by calling [runPendingTasksNow].
 *
 * ### Integration with Global Instance
 * Install `TestChronos` into the global registry during test setup using [Chronos.Companion.setForTesting]:
 * ```kotlin
 * @BeforeTest
 * fun setUp() {
 *     val registry = WorkerRegistry().apply {
 *         register("UploadWorker") { UploadWorker(it) }
 *     }
 *     val testChronos = TestChronos(registry = registry)
 *     Chronos.setForTesting(testChronos)
 * }
 * ```
 *
 * ### Verifying Enqueued Tasks
 * Enqueued requests are recorded in [enqueuedRequests]:
 * ```kotlin
 * val request = OneTimeTaskRequest.Builder("UploadWorker")
 *     .addTag("sync")
 *     .build()
 * chronos.enqueueTask("upload", UniqueTaskPolicy.REPLACE, request)
 *
 * assertEquals(1, testChronos.enqueuedRequests.size)
 * assertEquals("UploadWorker", testChronos.enqueuedRequests.first().workerClassName)
 * ```
 *
 * ### Simulating Execution and Observing Results
 * Trigger pending tasks synchronously and observe reactive flow updates:
 * ```kotlin
 * val flow = testChronos.observeTask(request.id)
 * assertEquals(TaskState.ENQUEUED, flow.first()?.state)
 *
 * testChronos.runPendingTasksNow()
 *
 * assertEquals(TaskState.SUCCEEDED, flow.first()?.state)
 * ```
 *
 * @property registry Worker registry instance used to instantiate workers during [runPendingTasksNow].
 */
public class TestChronos @JvmOverloads constructor(
    public override val registry: WorkerRegistry = WorkerRegistry(),
    public val clock: FakeClock = FakeClock(),
    public var constraintEvaluator: (TaskRequest) -> Boolean = { true },
) : Chronos {
    /**
     * In-memory buffer of all currently pending, unexecuted [TaskRequest] instances.
     *
     * Requests are added upon calling [enqueue] and removed as they are executed during [runPendingTasksNow].
     */
    public val enqueuedRequests: MutableList<TaskRequest> = mutableListOf()

    private val requestsById = mutableMapOf<String, TaskRequest>()
    private val pendingQueue = mutableListOf<TaskRequest>()
    private val taskTags = mutableMapOf<String, Set<String>>()
    private val taskNames = mutableMapOf<String, String>()
    private val scheduledAtById = mutableMapOf<String, Long>()
    private val dependencyEdges = mutableListOf<TaskDependencyEdge>()
    private val incomingEdgesByChild = mutableMapOf<String, MutableList<TaskDependencyEdge>>()
    private val outgoingEdgesByParent = mutableMapOf<String, MutableList<TaskDependencyEdge>>()
    private val taskInfos = MutableStateFlow<Map<String, TaskInfo>>(emptyMap())

    private enum class DependencyResolution {
        READY,
        BLOCKED,
        FAIL_PROPAGATED,
        CANCEL_PROPAGATED,
    }

    private fun enqueueInternal(
        request: TaskRequest,
        uniqueName: String? = null,
    ) {
        enqueuedRequests.add(request)
        pendingQueue.add(request)
        requestsById[request.id] = request
        taskTags[request.id] = request.tags
        scheduledAtById[request.id] = clock.nowMs + request.initialDelay.inWholeMilliseconds
        if (uniqueName != null) {
            taskNames[request.id] = uniqueName
        }
        updateTaskInfo(id = request.id, state = TaskState.ENQUEUED)
    }

    private fun recordEdge(edge: TaskDependencyEdge) {
        val exists =
            dependencyEdges.any {
                it.parentTaskId == edge.parentTaskId && it.childTaskId == edge.childTaskId
            }
        if (!exists) {
            dependencyEdges.add(edge)
            incomingEdgesByChild.getOrPut(edge.childTaskId) { mutableListOf() }.add(edge)
            outgoingEdgesByParent.getOrPut(edge.parentTaskId) { mutableListOf() }.add(edge)
        }
    }

    /**
     * Enqueues a unique one-time task into the in-memory test queue.
     *
     * In this in-memory test double, adds [request] to pending tasks.
     *
     * @param name Unique task name.
     * @param policy Collision resolution policy.
     * @param request The one-time task request to enqueue.
     */
    public override fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    ) {
        val activeIds = activeTaskIdsByName(name)
        when (policy) {
            ExistingTaskPolicy.KEEP -> {
                if (activeIds.isNotEmpty()) return
            }

            ExistingTaskPolicy.REPLACE -> {
                activeIds.forEach { cancelTaskById(id = it) }
            }

            ExistingTaskPolicy.APPEND -> {
                val leaves = findLeavesByName(name)
                if (leaves.isNotEmpty()) {
                    leaves.forEach { leafId ->
                        recordEdge(
                            TaskDependencyEdge(
                                parentTaskId = leafId,
                                childTaskId = request.id,
                                failurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                            ),
                        )
                    }
                    enqueueInternal(request = request, uniqueName = name)
                    return
                }
            }

            ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                val leaves = findLeavesByName(name)
                val infos = taskInfos.value
                val hasBrokenLeaf =
                    leaves.any { id ->
                        val state = infos[id]?.state
                        state == TaskState.FAILED || state == TaskState.CANCELLED
                    }
                if (leaves.isNotEmpty() && !hasBrokenLeaf) {
                    leaves.forEach { leafId ->
                        recordEdge(
                            TaskDependencyEdge(
                                parentTaskId = leafId,
                                childTaskId = request.id,
                                failurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                            ),
                        )
                    }
                    enqueueInternal(request = request, uniqueName = name)
                    return
                } else if (hasBrokenLeaf) {
                    activeIds.forEach { cancelTaskById(id = it) }
                }
            }
        }
        detachName(name)
        enqueueInternal(request = request, uniqueName = name)
    }

    /**
     * Enqueues a unique periodic task into the in-memory test queue.
     *
     * Honors [ExistingTaskPolicy.KEEP] and [ExistingTaskPolicy.REPLACE]; rejects [ExistingTaskPolicy.APPEND]
     * and [ExistingTaskPolicy.APPEND_OR_REPLACE].
     */
    public override fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    ) {
        require(value = policy != ExistingTaskPolicy.APPEND && policy != ExistingTaskPolicy.APPEND_OR_REPLACE) {
            "$policy policy is not supported for periodic work."
        }
        val activeIds = activeTaskIdsByName(name)
        when (policy) {
            ExistingTaskPolicy.KEEP -> {
                if (activeIds.isNotEmpty()) return
            }

            ExistingTaskPolicy.REPLACE -> {
                activeIds.forEach { cancelTaskById(id = it) }
            }

            ExistingTaskPolicy.APPEND, ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                error("$policy is rejected by require() above")
            }
        }
        detachName(name)
        enqueueInternal(request = request, uniqueName = name)
    }

    private fun activeTaskIdsByName(name: String): List<String> {
        val infos = taskInfos.value
        return taskNames
            .filter { (id, uniqueName) -> uniqueName == name && infos[id]?.isFinished == false }
            .keys
            .toList()
    }

    private fun findLeavesByName(name: String): List<String> =
        taskNames
            .filter { (id, uniqueName) ->
                uniqueName == name && outgoingEdgesByParent[id].isNullOrEmpty()
            }.keys
            .toList()

    private fun detachName(name: String) {
        val toDetach = taskNames.filter { (_, uniqueName) -> uniqueName == name }.keys.toList()
        toDetach.forEach { taskNames.remove(it) }
    }

    /**
     * Enqueues all requests and dependency edges belonging to a [TaskGraph] in topological order.
     *
     * @param graph The validated DAG containing tasks and dependency edges.
     */
    public override fun enqueue(graph: TaskGraph) {
        graph.edges.forEach { edge -> recordEdge(edge = edge) }
        graph.topologicalOrder().forEach { enqueueInternal(request = it) }
    }

    public override fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    ) {
        if (graph.isEmpty()) return
        val activeIds = activeTaskIdsByName(name)
        when (policy) {
            ExistingTaskPolicy.KEEP -> {
                if (activeIds.isNotEmpty()) return
            }

            ExistingTaskPolicy.REPLACE -> {
                activeIds.forEach { cancelTaskById(id = it) }
            }

            ExistingTaskPolicy.APPEND -> {
                val leaves = findLeavesByName(name)
                if (leaves.isNotEmpty()) {
                    val ordered = graph.topologicalOrder()
                    val childIds = graph.edges.mapTo(HashSet()) { it.childTaskId }
                    val roots = ordered.filter { it.id !in childIds }
                    graph.edges.forEach { edge -> recordEdge(edge = edge) }
                    leaves.forEach { leafId ->
                        roots.forEach { root ->
                            recordEdge(
                                TaskDependencyEdge(
                                    parentTaskId = leafId,
                                    childTaskId = root.id,
                                    failurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                                ),
                            )
                        }
                    }
                    ordered.forEach { enqueueInternal(request = it, uniqueName = name) }
                    return
                }
            }

            ExistingTaskPolicy.APPEND_OR_REPLACE -> {
                val leaves = findLeavesByName(name)
                val infos = taskInfos.value
                val hasBrokenLeaf =
                    leaves.any { id ->
                        val state = infos[id]?.state
                        state == TaskState.FAILED || state == TaskState.CANCELLED
                    }
                if (leaves.isNotEmpty() && !hasBrokenLeaf) {
                    val ordered = graph.topologicalOrder()
                    val childIds = graph.edges.mapTo(HashSet()) { it.childTaskId }
                    val roots = ordered.filter { it.id !in childIds }
                    graph.edges.forEach { edge -> recordEdge(edge = edge) }
                    leaves.forEach { leafId ->
                        roots.forEach { root ->
                            recordEdge(
                                TaskDependencyEdge(
                                    parentTaskId = leafId,
                                    childTaskId = root.id,
                                    failurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
                                ),
                            )
                        }
                    }
                    ordered.forEach { enqueueInternal(request = it, uniqueName = name) }
                    return
                } else if (hasBrokenLeaf) {
                    activeIds.forEach { cancelTaskById(id = it) }
                }
            }
        }
        detachName(name)
        graph.edges.forEach { edge -> recordEdge(edge = edge) }
        graph.topologicalOrder().forEach { enqueueInternal(request = it, uniqueName = name) }
    }

    /**
     * Cancels an enqueued or running task identified by [id] and cascades cancellation to downstream dependents.
     *
     * Transitions the matching active task's in-memory status (and any active downstream dependents)
     * to [TaskState.CANCELLED] and emits the updated snapshots to all active observers.
     *
     * @param id The canonical UUID string of the task to cancel.
     */
    public override fun cancelTaskById(id: String) {
        val current = taskInfos.value[id] ?: return
        if (current.isFinished) return
        updateTaskInfo(id = id, state = TaskState.CANCELLED)
        cancelDownstream(parentId = id)
    }

    /**
     * Cancels all active tasks currently carrying the specified [tag] and cascades cancellation downstream.
     *
     * @param tag Tag grouping string.
     */
    public override fun cancelTaskByTag(tag: String) {
        val idsToCancel = taskTags.filter { (_, tags) -> tag in tags }.keys.toList()
        idsToCancel.forEach { cancelTaskById(id = it) }
    }

    /**
     * Cancels all active tasks associated with the unique [name] and cascades cancellation downstream.
     *
     * @param name Unique task name identifier.
     */
    public override fun cancelTaskByName(name: String) {
        val idsToCancel = taskNames.filter { (_, uniqueName) -> uniqueName == name }.keys.toList()
        idsToCancel.forEach { cancelTaskById(id = it) }
    }

    /**
     * Cancels all active tasks in the in-memory store.
     *
     * Transitions every active task to [TaskState.CANCELLED] while leaving terminal tasks unchanged.
     */
    public override fun cancelAllTasks() {
        taskInfos.value.keys.toList().forEach { cancelTaskById(id = it) }
    }

    /**
     * Returns a reactive [Flow] streaming state updates for a specific task.
     *
     * Emits the current [TaskInfo] snapshot immediately, followed by new snapshots whenever the task's
     * state, progress, or output data is modified. Emits `null` if the task does not exist.
     *
     * @param id The canonical UUID string of the task to observe.
     * @return A cold [Flow] emitting the task snapshot or `null`.
     */
    public override fun observeTask(id: String): Flow<TaskInfo?> = taskInfos.map { it[id] }

    /**
     * Returns a reactive [Flow] streaming a list of state updates for all tasks bearing [tag].
     *
     * Emits an updated list whenever any task with [tag] is enqueued, updated, or cancelled.
     *
     * @param tag Tag identifier for querying tasks.
     * @return A cold [Flow] emitting lists of matching [TaskInfo] snapshots.
     */
    public override fun observeTasksByTag(tag: String): Flow<List<TaskInfo>> =
        taskInfos.map { map ->
            val matchingIds = taskTags.filter { (_, tags) -> tag in tags }.keys
            matchingIds.mapNotNull { map[it] }
        }

    /**
     * Returns a reactive [Flow] streaming a list of state updates for all tasks holding [name].
     *
     * @param name Unique task name identifier.
     * @return A cold [Flow] emitting lists of matching [TaskInfo] snapshots.
     */
    public override fun observeTasksByName(name: String): Flow<List<TaskInfo>> =
        taskInfos.map { map ->
            val matchingIds = taskNames.filter { (_, uniqueName) -> uniqueName == name }.keys
            matchingIds.mapNotNull { map[it] }
        }

    /**
     * Returns the current [TaskInfo] snapshot for the task with [id], or `null` if not found.
     */
    public override suspend fun getTask(id: String): TaskInfo? = taskInfos.value[id]

    /**
     * Returns the current [TaskInfo] snapshots for all tasks carrying [tag].
     */
    public override suspend fun getTasksByTag(tag: String): List<TaskInfo> {
        val map = taskInfos.value
        val matchingIds = taskTags.filter { (_, tags) -> tag in tags }.keys
        return matchingIds.mapNotNull { map[it] }
    }

    /**
     * Returns the current [TaskInfo] snapshots for all tasks holding [name].
     */
    public override suspend fun getTasksByName(name: String): List<TaskInfo> {
        val map = taskInfos.value
        val matchingIds = taskNames.filter { (_, uniqueName) -> uniqueName == name }.keys
        return matchingIds.mapNotNull { map[it] }
    }

    /**
     * Removes all tasks currently in terminal states (`SUCCEEDED`, `FAILED`, `CANCELLED`) from memory.
     *
     * @return Number of removed task records.
     */
    public override suspend fun pruneFinishedTasks(): Int {
        val finishedIds = taskInfos.value.filterValues { it.isFinished }.keys
        if (finishedIds.isEmpty()) return 0
        enqueuedRequests.removeAll { it.id in finishedIds }
        pendingQueue.removeAll { it.id in finishedIds }
        finishedIds.forEach { id ->
            taskTags.remove(id)
            taskNames.remove(id)
            requestsById.remove(id)
            incomingEdgesByChild.remove(id)
            outgoingEdgesByParent.remove(id)
        }
        dependencyEdges.removeAll { it.parentTaskId in finishedIds || it.childTaskId in finishedIds }
        incomingEdgesByChild.values.forEach { edges -> edges.removeAll { it.parentTaskId in finishedIds } }
        outgoingEdgesByParent.values.forEach { edges -> edges.removeAll { it.childTaskId in finishedIds } }
        taskInfos.value = taskInfos.value - finishedIds
        return finishedIds.size
    }

    /**
     * Advances [clock] by [duration] and immediately executes all newly eligible pending tasks.
     */
    public suspend fun advanceTimeByAndRun(duration: Duration) {
        clock.advance(ms = duration.inWholeMilliseconds)
        runPendingTasksNow()
    }

    /**
     * Synchronously executes all eligible queued tasks in [enqueuedRequests] on the caller coroutine,
     * iterating until no eligible tasks remain.
     */
    public override suspend fun runPendingTasksNow() {
        while (true) {
            var progressed = false
            val nowMs = clock.nowMs
            val snapshot = pendingQueue.sortedBy { scheduledAtById[it.id] ?: 0L }
            for (req in snapshot) {
                val info = taskInfos.value[req.id]
                if (info == null || info.isFinished) {
                    enqueuedRequests.removeAll { it === req }
                    pendingQueue.removeAll { it === req }
                    continue
                }

                when (resolveDependencies(taskId = req.id)) {
                    DependencyResolution.BLOCKED -> continue
                    DependencyResolution.CANCEL_PROPAGATED -> {
                        updateTaskInfo(id = req.id, state = TaskState.CANCELLED)
                        enqueuedRequests.removeAll { it === req }
                        pendingQueue.removeAll { it === req }
                        progressed = true
                    }

                    DependencyResolution.FAIL_PROPAGATED -> {
                        updateTaskInfo(id = req.id, state = TaskState.FAILED)
                        enqueuedRequests.removeAll { it === req }
                        pendingQueue.removeAll { it === req }
                        progressed = true
                    }

                    DependencyResolution.READY -> {
                        val dueAt = scheduledAtById[req.id] ?: 0L
                        if (dueAt > nowMs || !constraintEvaluator(req)) {
                            continue
                        }
                        enqueuedRequests.removeAll { it === req }
                        pendingQueue.removeAll { it === req }
                        executeRequest(req = req)
                        progressed = true
                    }
                }
            }
            if (!progressed) {
                break
            }
        }
    }

    /**
     * Closes the test instance, clearing all buffered requests, dependency edges, tag maps, and in-memory task states.
     */
    public override fun close() {
        enqueuedRequests.clear()
        pendingQueue.clear()
        requestsById.clear()
        taskTags.clear()
        taskNames.clear()
        scheduledAtById.clear()
        dependencyEdges.clear()
        incomingEdgesByChild.clear()
        outgoingEdgesByParent.clear()
        taskInfos.value = emptyMap()
    }

    private fun cancelDownstream(parentId: String) {
        val queue = ArrayDeque<String>()
        outgoingEdgesByParent[parentId]?.forEach { edge -> queue.addLast(edge.childTaskId) }
        while (queue.isNotEmpty()) {
            val childId = queue.removeFirst()
            val childInfo = taskInfos.value[childId] ?: continue
            if (!childInfo.isFinished) {
                updateTaskInfo(id = childId, state = TaskState.CANCELLED)
                outgoingEdgesByParent[childId]?.forEach { edge -> queue.addLast(edge.childTaskId) }
            }
        }
    }

    private fun resolveDependencies(taskId: String): DependencyResolution {
        val incoming = incomingEdgesByChild[taskId]
        if (incoming.isNullOrEmpty()) return DependencyResolution.READY

        val snapshot = taskInfos.value
        var hasBlockingFailure = false
        var hasWaitingParent = false
        for (edge in incoming) {
            val parentState = snapshot[edge.parentTaskId]?.state
            if (parentState == null) {
                hasWaitingParent = true
                continue
            }
            when (parentState) {
                TaskState.SUCCEEDED -> Unit
                TaskState.FAILED -> {
                    if (edge.failurePolicy == DependentTaskPolicy.STOP_ON_FAILURE) {
                        hasBlockingFailure = true
                    }
                }

                TaskState.CANCELLED -> return DependencyResolution.CANCEL_PROPAGATED
                TaskState.ENQUEUED,
                TaskState.RUNNING,
                TaskState.RETRYING,
                -> hasWaitingParent = true
            }
        }
        return when {
            hasBlockingFailure -> DependencyResolution.FAIL_PROPAGATED
            hasWaitingParent -> DependencyResolution.BLOCKED
            else -> DependencyResolution.READY
        }
    }

    private fun buildMergedInput(request: TaskRequest): TaskData {
        val incoming = incomingEdgesByChild[request.id]
        if (incoming.isNullOrEmpty()) return request.taskData

        val snapshot = taskInfos.value
        val parentOutputs =
            incoming.mapNotNull { edge ->
                val parentInfo = snapshot[edge.parentTaskId]
                if (parentInfo?.state == TaskState.SUCCEEDED) parentInfo.outputData else null
            }
        if (parentOutputs.isEmpty()) return request.taskData
        return request.inputMerger.merge(inputs = parentOutputs).mergeWith(other = request.taskData)
    }

    private suspend fun executeRequest(req: TaskRequest) {
        val mergedInput = buildMergedInput(request = req)
        updateTaskInfo(id = req.id, state = TaskState.RUNNING)
        val worker =
            try {
                registry.createWorker(className = req.workerClassName, inputData = mergedInput)
            } catch (e: Exception) {
                if (taskInfos.value[req.id]?.state != TaskState.CANCELLED) {
                    handleExecutionResult(
                        req = req,
                        result = TaskResult.Failure(outputData = taskDataOf("error" to (e.message ?: "Worker not registered"))),
                    )
                }
                return
            }

        @OptIn(InternalChronosApi::class)
        worker.setProgressListener { progressData ->
            updateProgress(id = req.id, progress = progressData)
        }

        val res =
            try {
                val timeoutMs = req.timeout?.inWholeMilliseconds
                if (timeoutMs != null && timeoutMs > 0) {
                    withTimeout(timeout = timeoutMs.milliseconds) { worker.doWork() }
                } else {
                    worker.doWork()
                }
            } catch (_: TimeoutCancellationException) {
                runCatching { worker.onStopped(StopReason.TIMEOUT) }
                TaskResult.Failure(outputData = taskDataOf("error" to "Task timed out after ${req.timeout?.inWholeMilliseconds}ms"))
            } catch (e: CancellationException) {
                runCatching { worker.onStopped(StopReason.CANCELLED) }
                throw e
            } catch (e: Exception) {
                TaskResult.Failure(outputData = taskDataOf("error" to (e.message ?: "Task execution failed")))
            }

        if (taskInfos.value[req.id]?.state == TaskState.CANCELLED) {
            return
        }
        handleExecutionResult(req = req, result = res)
    }

    private fun handleExecutionResult(
        req: TaskRequest,
        result: TaskResult,
    ) {
        val repeatMs = req.repeatInterval?.inWholeMilliseconds
        when (result) {
            is TaskResult.Success -> {
                if (repeatMs != null && repeatMs > 0) {
                    scheduledAtById[req.id] = clock.nowMs + repeatMs
                    updateTaskInfo(
                        id = req.id,
                        state = TaskState.ENQUEUED,
                        output = result.outputData,
                        resetAttemptCount = true,
                        clearProgress = true,
                    )
                    pendingQueue.add(req)
                } else {
                    updateTaskInfo(
                        id = req.id,
                        state = TaskState.SUCCEEDED,
                        output = result.outputData,
                    )
                }
            }

            is TaskResult.Failure -> {
                if (repeatMs != null && repeatMs > 0) {
                    scheduledAtById[req.id] = clock.nowMs + repeatMs
                    updateTaskInfo(
                        id = req.id,
                        state = TaskState.ENQUEUED,
                        output = result.outputData,
                        resetAttemptCount = true,
                        clearProgress = true,
                    )
                    pendingQueue.add(req)
                } else {
                    updateTaskInfo(
                        id = req.id,
                        state = TaskState.FAILED,
                        output = result.outputData,
                    )
                }
            }

            TaskResult.Retry -> {
                val attempt = taskInfos.value[req.id]?.runAttemptCount ?: 1
                if (attempt > req.maxRetries) {
                    if (repeatMs != null && repeatMs > 0) {
                        scheduledAtById[req.id] = clock.nowMs + repeatMs
                        updateTaskInfo(
                            id = req.id,
                            state = TaskState.ENQUEUED,
                            output = taskDataOf("error" to "Max retries (${req.maxRetries}) exhausted for interval"),
                            resetAttemptCount = true,
                            clearProgress = true,
                        )
                        pendingQueue.add(req)
                    } else {
                        updateTaskInfo(
                            id = req.id,
                            state = TaskState.FAILED,
                            output = taskDataOf("error" to "Max retries (${req.maxRetries}) exhausted"),
                        )
                    }
                } else {
                    val delayMs =
                        req.backoffPolicy.calculateDelay(
                            initialDelayMs = req.backoffDelay.inWholeMilliseconds,
                            attempt = attempt,
                        )
                    scheduledAtById[req.id] = clock.nowMs + delayMs
                    updateTaskInfo(
                        id = req.id,
                        state = TaskState.RETRYING,
                        clearProgress = true,
                    )
                    pendingQueue.add(req)
                }
            }
        }
    }

    private fun updateProgress(
        id: String,
        progress: TaskData,
    ) {
        val current = taskInfos.value[id] ?: return
        taskInfos.value += (id to current.copy(progress = progress))
    }

    /**
     * Helper to update the in-memory [TaskInfo] snapshot for [id] and emit it through [taskInfos].
     */
    private fun updateTaskInfo(
        id: String,
        state: TaskState,
        output: TaskData = taskDataOf(),
        resetAttemptCount: Boolean = false,
        clearProgress: Boolean = false,
    ) {
        val current = taskInfos.value[id]
        val attempt =
            if (resetAttemptCount) {
                0
            } else {
                (current?.runAttemptCount ?: 0) + (if (state == TaskState.RUNNING) 1 else 0)
            }
        val newInfo =
            TaskInfo(
                id = id,
                state = state,
                outputData = output,
                progress = if (clearProgress) taskDataOf() else current?.progress ?: taskDataOf(),
                runAttemptCount = attempt,
                tags = taskTags[id] ?: current?.tags ?: emptySet(),
                workerClassName = requestsById[id]?.workerClassName ?: current?.workerClassName ?: "",
                uniqueName = taskNames[id] ?: current?.uniqueName,
                scheduledAt = scheduledAtById[id] ?: current?.scheduledAt ?: 0L,
            )
        taskInfos.value += (id to newInfo)
    }
}
