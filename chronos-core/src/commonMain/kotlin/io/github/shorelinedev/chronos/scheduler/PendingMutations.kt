package io.github.shorelinedev.chronos.scheduler

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Launches mutations and tracks them until they are persisted.
 */
internal class PendingMutations(
    private val coroutineScope: CoroutineScope,
    private val onError: ((Throwable) -> Unit)? = null,
) {
    private val pending = MutableStateFlow(emptySet<Job>())

    fun launch(block: suspend (onPersisted: () -> Unit) -> Unit) {

        val persisted = Job()

        pending.update { it + persisted }

        persisted.invokeOnCompletion {
            pending.update { it - persisted }
        }

        coroutineScope
            .launch {
                try {
                    block {
                        persisted.complete()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    onError?.invoke(t)
                }
            }
            // Also runs when the scope is already canceled and the body never starts.
            .invokeOnCompletion {
                persisted.complete()
            }
    }

    suspend fun await() {
        pending.first { it.isEmpty() }
    }
}