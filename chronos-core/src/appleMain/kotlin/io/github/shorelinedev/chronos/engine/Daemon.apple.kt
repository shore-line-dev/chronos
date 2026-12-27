package io.github.shorelinedev.chronos.engine

import io.github.shorelinedev.chronos.scheduler.IosWakeScheduler
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.worker.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIDeviceBatteryStateDidChangeNotification
import platform.darwin.NSObjectProtocol
import kotlin.time.Clock

/**
 * Apple/iOS background daemon managing startup recovery, reactive due-time loops, and `BGTaskScheduler`.
 */
internal actual class Daemon actual constructor(
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val db: ChronosDatabase,
    private val clock: Clock,
    private val wakeChannel: Channel<Unit>,
) {
    private lateinit var scheduler: IosWakeScheduler
    private var onStopCallback: (() -> Unit)? = null
    private var batteryObserver: NSObjectProtocol? = null
    private var onError: (Throwable) -> Unit = {}
    private val dueTimeLoop =
        DueTimeLoop(
            db = db,
            coordinator = coordinator,
            clock = clock,
            onError = { error -> onError(error) },
            wakeChannel = wakeChannel,
        )

    constructor(
        coroutineScope: CoroutineScope,
        coordinator: TaskCoordinator,
        db: ChronosDatabase,
        scheduler: IosWakeScheduler,
        clock: Clock = Clock.System,
        onStop: (() -> Unit)? = null,
        onError: (Throwable) -> Unit = {},
        wakeChannel: Channel<Unit> = Channel(capacity = Channel.CONFLATED),
    ) : this(
        coroutineScope = coroutineScope,
        coordinator = coordinator,
        db = db,
        clock = clock,
        wakeChannel = wakeChannel,
    ) {
        this.scheduler = scheduler
        this.onStopCallback = onStop
        this.onError = onError
    }

    private fun requireScheduler() =
        if (::scheduler.isInitialized) {
            scheduler
        } else {
            error("Daemon.start()/stop() called without constructing via the scheduler constructor")
        }

    actual fun start() {
        requireScheduler().register()
        coroutineScope.launch {
            coordinator.performStartupRecovery()
            requireScheduler().scheduleNextWake()
        }
        dueTimeLoop.start(coroutineScope = coroutineScope)
        batteryObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIDeviceBatteryStateDidChangeNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                dueTimeLoop.triggerWake()
            }
    }

    actual fun stop() {
        batteryObserver?.let { observer ->
            NSNotificationCenter.defaultCenter.removeObserver(observer)
            batteryObserver = null
        }
        dueTimeLoop.stop()
        requireScheduler().cancelWake()
        onStopCallback?.invoke()
    }

    actual fun triggerWake() {
        dueTimeLoop.triggerWake()
    }

    actual suspend fun stopTask(
        taskId: String,
        reason: StopReason,
    ) {
        coordinator.stopTask(taskId = taskId, reason = reason)
    }
}
