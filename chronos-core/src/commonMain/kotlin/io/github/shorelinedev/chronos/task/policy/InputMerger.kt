package io.github.shorelinedev.chronos.task.policy

import io.github.shorelinedev.chronos.task.model.TaskData

/**
 * Strategy for combining multiple [TaskData] payloads into a single [TaskData] input
 * for a downstream task in a DAG or execution chain.
 *
 * When a task executes with upstream dependencies, Chronos uses its configured [InputMerger]
 * to merge parent outputs (and its own configured input data) into the final payload passed
 * to the [io.github.shorelinedev.chronos.worker.TaskWorker].
 *
 * @see Overwriting
 * @see ArrayCreating
 */
public sealed class InputMerger {
    /**
     * Stable identifier used to persist and restore this [InputMerger] strategy across process death.
     */
    public abstract val id: String

    /**
     * Combines an ordered list of [TaskData] payloads into a single merged [TaskData].
     *
     * @param inputs Ordered [TaskData] payloads to merge.
     * @return Merged [TaskData] payload.
     */
    public abstract fun merge(inputs: List<TaskData>): TaskData

    /**
     * Merges [TaskData] payloads sequentially, overwriting earlier values with later values
     * when keys collide.
     *
     * This is the default [InputMerger] for all [io.github.shorelinedev.chronos.task.request.TaskRequest] instances.
     */
    public data object Overwriting : InputMerger() {
        public override val id: String = "OVERWRITING"

        public override fun merge(inputs: List<TaskData>): TaskData {
            if (inputs.isEmpty()) return TaskData()
            val merged = LinkedHashMap<String, Any>()
            for (input in inputs) {
                merged.putAll(input.values)
            }
            return TaskData(values = merged)
        }
    }

    /**
     * Merges [TaskData] payloads while preserving all values for colliding keys in a [List].
     *
     * - If a key appears in only a single [TaskData] payload, its value is kept as-is.
     * - If a key appears in multiple [TaskData] payloads, values across those payloads are collected
     *   in order into a `List<Any>` (flattening any existing [List] or [Array] values so the resulting
     *   collection remains serializable by [TaskData]).
     */
    public data object ArrayCreating : InputMerger() {
        public override val id: String = "ARRAY_CREATING"

        public override fun merge(inputs: List<TaskData>): TaskData {
            if (inputs.isEmpty()) return TaskData()
            val merged = LinkedHashMap<String, Any>()
            val collidedKeys = HashSet<String>()

            for (input in inputs) {
                for ((key, value) in input.values) {
                    if (!merged.containsKey(key)) {
                        merged[key] = value
                    } else {
                        val existing = merged[key]
                        val list = if (key in collidedKeys && existing is MutableList<*>) {
                            @Suppress("UNCHECKED_CAST")
                            existing as MutableList<Any>
                        } else {
                            mutableListOf<Any>().apply {
                                appendFlattened(existing)
                            }.also {
                                collidedKeys.add(key)
                                merged[key] = it
                            }
                        }
                        list.appendFlattened(value)
                    }
                }
            }

            // Freeze mutable lists into immutable lists
            for (key in collidedKeys) {
                val list = merged[key] as? List<*>
                if (list != null) {
                    merged[key] = list.filterNotNull()
                }
            }

            return TaskData(values = merged)
        }

        private fun MutableList<Any>.appendFlattened(value: Any?) {
            when (value) {
                null -> Unit
                is List<*> -> value.filterNotNullTo(this)
                is Array<*> -> value.filterNotNullTo(this)
                is IntArray -> value.forEach { add(it) }
                is LongArray -> value.forEach { add(it) }
                is DoubleArray -> value.forEach { add(it) }
                is FloatArray -> value.forEach { add(it) }
                is BooleanArray -> value.forEach { add(it) }
                else -> add(value)
            }
        }
    }

    public companion object {
        /**
         * Resolves an [InputMerger] from its persisted [id].
         *
         * Falls back to [Overwriting] if [id] is unrecognized.
         */
        public fun fromId(id: String): InputMerger = when (id) {
            ArrayCreating.id -> ArrayCreating
            Overwriting.id -> Overwriting
            else -> Overwriting
        }
    }
}
