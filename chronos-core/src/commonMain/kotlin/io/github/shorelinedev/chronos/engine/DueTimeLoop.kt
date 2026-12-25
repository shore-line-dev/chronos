package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.task.TaskState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

internal class DueTimeLoop(
    private val db: ChronosDatabase,
    private val coordinator: TaskCoordinator,
    private val clock: Clock = Clock.System,
    private val blockedRecheckInterval: Duration = 5.minutes,
    private val onError: (Throwable) -> Unit = {},
    private val wakeChannel: Channel<Unit> = Channel(capacity = Channel.CONFLATED),
) {
    private var loopJob: Job? = null

    fun triggerWake() {
        wakeChannel.trySend(Unit)
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun start(coroutineScope: CoroutineScope) {
        check(loopJob == null)
        check(!wakeChannel.isClosedForSend) { "DueTimeLoop cannot be restarted after stop()" }

        loopJob =
            coroutineScope.launch {
                val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)

                launch {
                    for (signal in wakeChannel) {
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
                                    wakeChannel.trySend(Unit)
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
        wakeChannel.close()
        val job = loopJob
        loopJob = null
        return job
    }
}