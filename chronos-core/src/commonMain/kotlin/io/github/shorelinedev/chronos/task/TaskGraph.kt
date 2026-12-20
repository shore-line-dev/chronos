package io.github.shorelinedev.chronos.task

import io.github.shorelinedev.chronos.task.policy.DependentTaskPolicy
import io.github.shorelinedev.chronos.task.request.TaskRequest

/**
 * Validated Directed Acyclic Graph (DAG) of [TaskRequest] nodes and [TaskDependencyEdge] dependencies.
 *
 * Enforces structural integrity and acyclicity on construction via [DagValidator.validate], supporting
 * sequential chains, parallel fan-out, fan-in, diamond, and disconnected multi-root topologies.
 *
 * ### Fluent Chaining & Branch Merging:
 * ```kotlin
 * val left = chronos.graph(fetchConfig).followedBy(fetchUser)
 * val right = chronos.graph(fetchConfig).followedBy(fetchFeed)
 * val graph = TaskGraph.merge(left, right).followedBy(renderHome)
 * chronos.enqueue(graph)
 * ```
 *
 * ### Declarative DSL:
 * ```kotlin
 * val graph = buildTaskGraph {
 *     add(fetchConfig)
 *     add(fetchUser, dependsOn = listOf(fetchConfig))
 *     add(fetchFeed, dependsOn = listOf(fetchConfig))
 *     addEdge(parent = fetchUser, child = renderHome)
 *     addEdge(parent = fetchFeed, child = renderHome)
 * }
 * chronos.enqueue(graph)
 * ```
 *
 * @property tasks All task nodes in this graph.
 * @property edges Directed parent-to-child dependency edges between tasks in [tasks].
 * @throws IllegalArgumentException if duplicate task IDs exist or edges reference unknown tasks.
 * @throws CyclicDependencyException if a cycle or self-loop is detected.
 * @see buildTaskGraph
 * @see io.github.shorelinedev.chronos.Chronos.graph
 */
public class TaskGraph internal constructor(
    tasks: List<TaskRequest>,
    edges: List<TaskDependencyEdge> = emptyList(),
    private val defaultFailurePolicy: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
) {
    public constructor(
        tasks: List<TaskRequest>,
        edges: List<TaskDependencyEdge> = emptyList(),
    ) : this(
        tasks = tasks,
        edges = edges,
        defaultFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
    )

    public val tasks: List<TaskRequest> = tasks.toList()
    public val edges: List<TaskDependencyEdge> = edges.toList()

    init {
        DagValidator.validate(tasks = this.tasks, edges = this.edges)
    }

    /**
     * Current terminal frontier of tasks that have no outgoing dependency edges.
     */
    public val leafTasks: List<TaskRequest>
        get() {
            if (edges.isEmpty()) return tasks
            val parentIds = edges.mapTo(HashSet(edges.size)) { it.parentTaskId }
            return tasks.filter { it.id !in parentIds }
        }

    /**
     * Returns `true` if this graph contains no tasks.
     */
    public fun isEmpty(): Boolean = tasks.isEmpty()

    /**
     * Returns all tasks ordered in a valid topological execution order respecting [edges].
     */
    public fun topologicalOrder(): List<TaskRequest> =
        DagValidator.topologicalSort(tasks = tasks, edges = edges)

    /**
     * Appends a single task depending on all current [leafTasks].
     *
     * @param request Downstream task request to execute once all current leaf tasks complete.
     * @param onFailure Failure propagation policy for the newly created dependency edges.
     * @return A new validated [TaskGraph] with [request] as the terminal leaf.
     * @throws CyclicDependencyException if appending [request] introduces a cycle.
     */
    public fun followedBy(
        request: TaskRequest,
        onFailure: DependentTaskPolicy = defaultFailurePolicy,
    ): TaskGraph = followedBy(requests = listOf(request), onFailure = onFailure)

    /**
     * Appends a parallel batch of tasks, each depending on all current [leafTasks] (fan-out / barrier).
     *
     * @param requests Downstream task requests to execute in parallel after current leaf tasks complete.
     * @param onFailure Failure propagation policy for the newly created dependency edges.
     * @return A new validated [TaskGraph] whose [leafTasks] are [requests].
     * @throws CyclicDependencyException if appending [requests] introduces a cycle.
     */
    public fun followedBy(
        requests: List<TaskRequest>,
        onFailure: DependentTaskPolicy = defaultFailurePolicy,
    ): TaskGraph {
        if (requests.isEmpty()) return this
        val currentLeaves = leafTasks
        val mergedTasks = mergeTasks(tasks, requests)
        val newEdges = ArrayList<TaskDependencyEdge>(currentLeaves.size * requests.size)
        for (parent in currentLeaves) {
            for (child in requests) {
                newEdges.add(
                    TaskDependencyEdge(
                        parentTaskId = parent.id,
                        childTaskId = child.id,
                        failurePolicy = onFailure,
                    ),
                )
            }
        }
        return TaskGraph(
            tasks = mergedTasks,
            edges = mergeEdges(edges, newEdges),
            defaultFailurePolicy = DependentTaskPolicy.STOP_ON_FAILURE,
        )
    }

    public companion object {
        /**
         * Creates a new [TaskGraph] with a single root task.
         */
        public fun of(request: TaskRequest): TaskGraph = of(requests = listOf(request))

        /**
         * Creates a new [TaskGraph] with multiple parallel root tasks.
         */
        public fun of(requests: List<TaskRequest>): TaskGraph {
            val distinct = mergeTasks(emptyList(), requests)
            return TaskGraph(tasks = distinct, edges = emptyList())
        }

        /**
         * Merges multiple [TaskGraph] branches into a single graph whose [leafTasks] is the union
         * of all branches' terminal leaves, ready for fan-in via [followedBy].
         *
         * Shared ancestor tasks and identical edges across branches are deduplicated by task ID.
         *
         * @param graphs Branches to merge.
         * @param onFailure Default failure propagation policy applied to the next [followedBy] step
         *   unless explicitly overridden on that [followedBy] call.
         * @return Merged validated [TaskGraph].
         */
        public fun merge(
            vararg graphs: TaskGraph,
            onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
        ): TaskGraph = merge(graphs = graphs.toList(), onFailure = onFailure)

        /**
         * Merges multiple [TaskGraph] branches into a single graph whose [leafTasks] is the union
         * of all branches' terminal leaves, ready for fan-in via [followedBy].
         *
         * Shared ancestor tasks and identical edges across branches are deduplicated by task ID.
         *
         * @param graphs Branches to merge.
         * @param onFailure Default failure propagation policy applied to the next [followedBy] step
         *   unless explicitly overridden on that [followedBy] call.
         * @return Merged validated [TaskGraph].
         */
        public fun merge(
            graphs: List<TaskGraph>,
            onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
        ): TaskGraph {
            var allTasks = emptyList<TaskRequest>()
            var allEdges = emptyList<TaskDependencyEdge>()

            for (graph in graphs) {
                allTasks = mergeTasks(allTasks, graph.tasks)
                allEdges = mergeEdges(allEdges, graph.edges)
            }

            return TaskGraph(
                tasks = allTasks,
                edges = allEdges,
                defaultFailurePolicy = onFailure,
            )
        }

        private fun mergeTasks(
            existing: List<TaskRequest>,
            incoming: List<TaskRequest>,
        ): List<TaskRequest> {
            val byId = LinkedHashMap<String, TaskRequest>(existing.size + incoming.size)
            for (task in existing) {
                byId[task.id] = task
            }
            for (task in incoming) {
                val prev = byId[task.id]
                if (prev != null) {
                    require(value = prev === task) {
                        "Conflicting TaskRequest instances with duplicate id '${task.id}'."
                    }
                } else {
                    byId[task.id] = task
                }
            }
            return byId.values.toList()
        }

        private fun mergeEdges(
            existing: List<TaskDependencyEdge>,
            incoming: List<TaskDependencyEdge>,
        ): List<TaskDependencyEdge> {
            val byPair = LinkedHashMap<Pair<String, String>, TaskDependencyEdge>(existing.size + incoming.size)
            for (edge in existing) {
                byPair[edge.parentTaskId to edge.childTaskId] = edge
            }
            for (edge in incoming) {
                val key = edge.parentTaskId to edge.childTaskId
                val prev = byPair[key]
                if (prev != null) {
                    require(value = prev.failurePolicy == edge.failurePolicy) {
                        "Conflicting failure policies for edge '${edge.parentTaskId}' -> '${edge.childTaskId}': ${prev.failurePolicy} vs ${edge.failurePolicy}."
                    }
                } else {
                    byPair[key] = edge
                }
            }
            return byPair.values.toList()
        }
    }
}

/**
 * Mutable DSL builder for constructing a validated [TaskGraph].
 *
 * @see buildTaskGraph
 */
public class TaskGraphBuilder {
    private val tasks: LinkedHashMap<String, TaskRequest> = LinkedHashMap()
    private val edges: MutableList<TaskDependencyEdge> = mutableListOf()
    private val edgePolicies: MutableMap<Pair<String, String>, DependentTaskPolicy> = HashMap()

    /**
     * Adds [request] and wires dependency edges from each parent in [dependsOn] (auto-registering parents).
     *
     * @throws IllegalArgumentException if a conflicting [TaskRequest] shares an ID or edge policy conflicts.
     */
    public fun add(
        request: TaskRequest,
        dependsOn: List<TaskRequest> = emptyList(),
        onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
    ): TaskRequest {
        registerNode(request)
        for (parent in dependsOn) {
            addEdge(parent = parent, child = request, onFailure = onFailure)
        }
        return request
    }

    /**
     * Adds a directed dependency edge from [parent] to [child], auto-registering missing nodes.
     *
     * @throws IllegalArgumentException if a conflicting [TaskRequest] shares an ID or edge policy conflicts.
     */
    public fun addEdge(
        parent: TaskRequest,
        child: TaskRequest,
        onFailure: DependentTaskPolicy = DependentTaskPolicy.STOP_ON_FAILURE,
    ) {
        registerNode(parent)
        registerNode(child)
        val key = parent.id to child.id
        val existingPolicy = edgePolicies[key]
        if (existingPolicy != null) {
            require(value = existingPolicy == onFailure) {
                "Conflicting failure policies for edge '${parent.id}' -> '${child.id}': $existingPolicy vs $onFailure."
            }
            return
        }
        edgePolicies[key] = onFailure
        edges.add(
            TaskDependencyEdge(
                parentTaskId = parent.id,
                childTaskId = child.id,
                failurePolicy = onFailure,
            ),
        )
    }

    private fun registerNode(request: TaskRequest) {
        val existing = tasks[request.id]
        if (existing != null) {
            require(value = existing === request) {
                "Conflicting TaskRequest instances with duplicate id '${request.id}'."
            }
            return
        }
        tasks[request.id] = request
    }

    /** @throws CyclicDependencyException if the configured edges introduce a cycle or self-loop. */
    public fun build(): TaskGraph = TaskGraph(
        tasks = tasks.values.toList(),
        edges = edges.toList(),
    )
}

/**
 * Constructs a validated [TaskGraph] using the [TaskGraphBuilder] DSL.
 *
 * @throws CyclicDependencyException if a cycle or self-loop is present.
 */
public fun buildTaskGraph(block: TaskGraphBuilder.() -> Unit): TaskGraph =
    TaskGraphBuilder().apply(block).build()
