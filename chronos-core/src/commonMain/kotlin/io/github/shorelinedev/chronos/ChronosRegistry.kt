package io.github.shorelinedev.chronos

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Process-wide singleton registry holding the active [Chronos] instance.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object ChronosRegistry {
    private val current = AtomicReference<Chronos?>(null)

    val instance: Chronos
        get() = current.load() ?: error("Chronos has not been initialized. Call Chronos.initialize(...) first.")

    fun set(instance: Chronos) {
        val previous = current.exchange(instance)
        if (previous != null && previous !== instance) {
            previous.close()
        }
    }

    fun clear() {
        current.exchange(null)?.close()
    }
}
