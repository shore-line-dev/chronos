package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.task.TaskState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Reactive event loop that observes scheduled execution times and triggers dispatch passes.
 */
internal class DueTimeLoop(
    private val db: ChronosDatabase,
    private val coordinator: TaskCoordinator,
    private val clock: Clock = Clock.System,
    private val blockedRecheckInterval: Duration = 5.minutes,
    private val onError: (Throwable) -> Unit = {},
) {
    private var loopJob: Job? = null

    @Volatile
    private var wakeChannel: Channel<Unit>? = null

    fun triggerWake() {
        wakeChannel?.trySend(Unit)
    }

    fun start(coroutineScope: CoroutineScope) {
        check(loopJob == null)

        val channel = Channel<Unit>(capacity = Channel.CONFLATED)
        wakeChannel = channel
        coordinator.onSlotFreed = { triggerWake() }

        loopJob =
            coroutineScope.launch {
                val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)

                launch {
                    channel.consumeEach {
                        try {
                            coordinator.dispatchPendingTasks()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            onError(e)
                        }
                    }
                }

                try {
                    db
                        .taskDao()
                        .observePendingScheduledTimes(states = states)
                        .distinctUntilChanged()
                        .collectLatest { scheduledTimes ->
                            if (scheduledTimes.isEmpty()) return@collectLatest

                            while (this@launch.isActive) {
                                val nowMs = clock.now().toEpochMilliseconds()
                                if (scheduledTimes.any { it <= nowMs }) {
                                    channel.trySend(Unit)
                                }
                                val nextFuture = scheduledTimes.firstOrNull { it > nowMs }
                                val untilNext = nextFuture?.minus(nowMs) ?: Long.MAX_VALUE
                                delay(
                                    duration =
                                        minOf(
                                            a = untilNext,
                                            b = blockedRecheckInterval.inWholeMilliseconds,
                                        ).milliseconds,
                                )
                            }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    onError(e)
                }
            }
    }

    fun stop() {
        detach()?.cancel()
    }

    suspend fun stopAndJoin() {
        detach()?.cancelAndJoin()
    }

    private fun detach(): Job? {
        coordinator.onSlotFreed = null
        val job = loopJob
        loopJob = null
        wakeChannel?.close()
        wakeChannel = null
        return job
    }
}
