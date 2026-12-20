package io.github.shorelinedev.chronos.worker

import io.github.shorelinedev.chronos.task.model.TaskData
import kotlin.concurrent.Volatile

/**
 * Process-wide registry entry point for [TaskWorker] factories.
 */
public object ChronosWorkers {
    @Volatile
    internal var registry: WorkerRegistry = WorkerRegistry()
        private set

    /**
     * Registers a factory lambda for the given worker class name into the process-wide worker registry.
     *
     * @param className Fully-qualified name of the worker class.
     * @param factory Lambda constructing a [TaskWorker] given input [TaskData].
     */
    public fun register(
        className: String,
        factory: (TaskData) -> TaskWorker,
    ) {
        registry.register(
            className = className,
            factory = factory,
        )
    }

    /**
     * Checks if a factory is registered for the given worker class name.
     *
     * @param className Fully-qualified name of the worker class to check.
     * @return `true` if a factory is registered, `false` otherwise.
     */
    public fun isRegistered(className: String): Boolean {
        return registry.isRegistered(className = className)
    }

    /**
     * Resets the process-wide worker registry to a fresh, empty instance.
     *
     * Intended for internal testing isolation only.
     */
    internal fun reset() {
        registry = WorkerRegistry()
    }
}
