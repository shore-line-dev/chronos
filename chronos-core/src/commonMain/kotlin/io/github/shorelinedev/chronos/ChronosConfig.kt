package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * Configuration for [Chronos] engine initialization.
 */
public class ChronosConfig(
    public val maxConcurrentTasks: Int = 4,
    public val executorDispatcher: CoroutineDispatcher = Dispatchers.Default,
    public val autoPruneFinishedAfter: Duration? = 7.days,
    public val workerRegistry: WorkerRegistry? = null,
) {
    init {
        require(maxConcurrentTasks > 0) { "maxConcurrentTasks must be > 0, was $maxConcurrentTasks" }
    }
}

/**
 * Implemented by Android `Application` classes to supply a [ChronosConfig] for cold-start OS wakes.
 */
public interface ChronosConfigProvider {
    public val chronosConfig: ChronosConfig
        get() = ChronosConfig()
}
