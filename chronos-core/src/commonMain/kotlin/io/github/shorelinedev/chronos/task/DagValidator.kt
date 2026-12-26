package io.github.shorelinedev.chronos.task

import io.github.shorelinedev.chronos.task.request.TaskRequest

/**
 * Validates Directed Acyclic Graph (DAG) invariants for [TaskGraph] definitions and incremental graph appends.
 *
 * Enforces:
 * - Unique task identifiers across all nodes in a graph.
 * - Referential integrity (every edge endpoint references a known task node).
 * - Acyclicity (rejects self-loops and multi-node cycles via Kahn's topological sort algorithm).
 */
internal object DagValidator {
    /**
     * Validates that [tasks] and [edges] form a well-formed Directed Acyclic Graph.
     *
     * @param tasks Nodes belonging to the graph.
     * @param edges Directed dependency edges connecting tasks in [tasks].
     * @throws IllegalArgumentException if duplicate task IDs exist or any edge references an unknown task ID.
     * @throws CyclicDependencyException if a self-loop or cycle is detected.
     */
    internal fun validate(
        tasks: List<TaskRequest>,
        edges: List<TaskDependencyEdge>,
    ) {
        val nodeIds = LinkedHashSet<String>(tasks.size)
        for (task in tasks) {
            require(value = nodeIds.add(task.id)) {
                "Duplicate task id '${task.id}' in TaskGraph."
            }
        }
        for (edge in edges) {
            require(value = edge.parentTaskId in nodeIds) {
                "Dependency edge references unknown parentTaskId '${edge.parentTaskId}'."
            }
            require(value = edge.childTaskId in nodeIds) {
                "Dependency edge references unknown childTaskId '${edge.childTaskId}'."
            }
        }
        validateAcyclic(
            nodes = nodeIds,
            edges = edges.map { it.parentTaskId to it.childTaskId },
        )
    }

    /**
     * Computes a deterministic topological ordering of [tasks] respecting [edges].
     *
     * Assumes [validate] holds (throws [CyclicDependencyException] if a cycle exists).
     */
    internal fun topologicalSort(
        tasks: List<TaskRequest>,
        edges: List<TaskDependencyEdge>,
    ): List<TaskRequest> {
        if (tasks.isEmpty()) return emptyList()
        val taskById = tasks.associateBy { it.id }
        val inDegree = LinkedHashMap<String, Int>(tasks.size)
        val adjacency = HashMap<String, MutableList<String>>(tasks.size)
        for (task in tasks) {
            inDegree[task.id] = 0
        }
        for (edge in edges) {
            if (edge.parentTaskId == edge.childTaskId) {
                throw CyclicDependencyException("Self-loop detected on task '${edge.parentTaskId}'.")
            }
            adjacency.getOrPut(edge.parentTaskId) { mutableListOf() }.add(edge.childTaskId)
            inDegree[edge.childTaskId] = (inDegree[edge.childTaskId] ?: 0) + 1
        }
        val queue = ArrayDeque<String>()
        for ((id, degree) in inDegree) {
            if (degree == 0) {
                queue.addLast(id)
            }
        }
        val ordered = ArrayList<TaskRequest>(tasks.size)
        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            taskById[currentId]?.let { ordered.add(it) }
            val children = adjacency[currentId] ?: continue
            for (childId in children) {
                val updated = (inDegree[childId] ?: 0) - 1
                inDegree[childId] = updated
                if (updated == 0) {
                    queue.addLast(childId)
                }
            }
        }
        if (ordered.size != tasks.size) {
            val remaining = inDegree.filterValues { it > 0 }.keys.sorted()
            throw CyclicDependencyException(
                "Cyclic dependency detected involving tasks: ${remaining.joinToString(", ")}",
            )
        }
        return ordered
    }

    /**
     * Validates that the directed graph defined by [nodes] and `(parentId, childId)` [edges]
     * contains no self-loops or cycles using Kahn's algorithm.
     *
     * @param nodes Known node identifiers. Any edge endpoint not already in [nodes] is included
     *   in the traversal set so incremental DB edge validation remains sound.
     * @param edges Directed `(parentTaskId, childTaskId)` pairs.
     * @throws CyclicDependencyException if any self-loop or cycle exists.
     */
    internal fun validateAcyclic(
        nodes: Set<String>,
        edges: List<Pair<String, String>>,
    ) {
        val allNodes = LinkedHashSet<String>(nodes.size + edges.size)
        allNodes.addAll(nodes)
        for ((parent, child) in edges) {
            if (parent == child) {
                throw CyclicDependencyException("Self-loop detected on task '$parent'.")
            }
            allNodes.add(parent)
            allNodes.add(child)
        }

        if (allNodes.isEmpty()) return

        val inDegree = HashMap<String, Int>(allNodes.size)
        val adjacency = HashMap<String, MutableList<String>>(allNodes.size)
        for (node in allNodes) {
            inDegree[node] = 0
        }
        for ((parent, child) in edges) {
            adjacency.getOrPut(parent) { mutableListOf() }.add(child)
            inDegree[child] = (inDegree[child] ?: 0) + 1
        }

        val queue = ArrayDeque<String>()
        for ((node, degree) in inDegree) {
            if (degree == 0) {
                queue.addLast(node)
            }
        }

        var visitedCount = 0
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            visitedCount++
            val children = adjacency[current] ?: continue
            for (child in children) {
                val updated = (inDegree[child] ?: 0) - 1
                inDegree[child] = updated
                if (updated == 0) {
                    queue.addLast(child)
                }
            }
        }

        if (visitedCount != allNodes.size) {
            val cycleNodes = inDegree.filterValues { it > 0 }.keys.sorted()
            throw CyclicDependencyException(
                "Cyclic dependency detected involving tasks: ${cycleNodes.joinToString(", ")}",
            )
        }
    }
}
