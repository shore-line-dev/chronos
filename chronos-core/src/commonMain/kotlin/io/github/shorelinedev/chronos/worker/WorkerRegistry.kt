package io.github.shorelinedev.chronos.worker

import io.github.shorelinedev.chronos.task.model.TaskData
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
public class WorkerRegistry {
    private val factories = AtomicReference<Map<String, (TaskData) -> TaskWorker>>(emptyMap())

    /**
     * Registers a factory lambda for the given worker class name.
     *
     * @param className Fully-qualified name of the worker class.
     * @param factory Lambda constructing a [TaskWorker] given input [TaskData].
     */
    public fun register(
        className: String,
        factory: (TaskData) -> TaskWorker,
    ) {
        while (true) {
            val current = factories.load()
            val updated = current + (className to factory)
            if (factories.compareAndSet(current, updated)) return
        }
    }

    /**
     * Registers multiple worker factories atomically in a single update.
     */
    public fun registerAll(entries: Map<String, (TaskData) -> TaskWorker>) {
        if (entries.isEmpty()) return
        while (true) {
            val current = factories.load()
            val updated = current + entries
            if (factories.compareAndSet(current, updated)) return
        }
    }

    /**
     * Returns whether a factory has been registered for the specified worker class name.
     *
     * @param className Fully-qualified name of the worker class to check.
     * @return `true` if registered, `false` otherwise.
     */
    public fun isRegistered(className: String): Boolean = factories.load().containsKey(key = className)

    /**
     * Creates a worker instance for the registered class name with the provided input data.
     *
     * @param className Fully-qualified name of the worker class.
     * @param inputData Input parameters delivered to the constructed worker.
     * @return The newly instantiated [TaskWorker].
     * @throws IllegalArgumentException If no factory is registered for [className].
     */
    public fun createWorker(
        className: String,
        inputData: TaskData,
    ): TaskWorker {
        val factory =
            factories.load()[className] ?: throw IllegalArgumentException(
                "Worker class $className is not registered. Ensure it is registered (e.g. via ChronosWorkers.register " +
                    "or @RegisterWorker) before tasks execute.",
            )
        return factory(inputData)
    }
}
