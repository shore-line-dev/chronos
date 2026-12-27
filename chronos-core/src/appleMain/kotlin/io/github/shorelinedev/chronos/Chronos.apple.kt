package io.github.shorelinedev.chronos

import io.github.shorelinedev.chronos.constraints.IosConstraintVerifier
import io.github.shorelinedev.chronos.engine.ChronosEngine
import io.github.shorelinedev.chronos.engine.Daemon
import io.github.shorelinedev.chronos.engine.TaskCoordinator
import io.github.shorelinedev.chronos.executor.InProcessTaskExecutor
import io.github.shorelinedev.chronos.foreground.PlatformForegroundDispatcher
import io.github.shorelinedev.chronos.scheduler.ChronosTaskCanceller
import io.github.shorelinedev.chronos.scheduler.ChronosTaskEnqueuer
import io.github.shorelinedev.chronos.scheduler.IosWakeScheduler
import io.github.shorelinedev.chronos.storage.RoomTaskStore
import io.github.shorelinedev.chronos.storage.createRoomDatabase
import io.github.shorelinedev.chronos.worker.ChronosWorkers
import io.github.shorelinedev.chronos.worker.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Initializes the Apple/iOS [Chronos] singleton with default [ChronosConfig].
 */
public actual fun Chronos.Companion.initialize(
    support: PlatformSupport,
): Chronos = initialize(support = support, config = ChronosConfig())

/**
 * Initializes the Apple/iOS [Chronos] singleton with the given [config].
 */
public actual fun Chronos.Companion.initialize(
    support: PlatformSupport,
    config: ChronosConfig,
): Chronos {
    val impl = buildIosChronos(support = support, config = config)
    ChronosRegistry.set(instance = impl)
    return impl
}

internal fun buildIosChronos(
    support: PlatformSupport,
    config: ChronosConfig = ChronosConfig(),
): ChronosEngine {

    val registry = config.workerRegistry ?: ChronosWorkers.registry

    val coroutineScope = CoroutineScope(context = SupervisorJob() + config.executorDispatcher)
    val db = createRoomDatabase(support = support)
    val mutationMutex = Mutex()

    val onError: (Throwable) -> Unit = { error ->
        println("Chronos: background scheduling error: ${error.message}")
    }
    lateinit var daemon: Daemon
    val networkChecker =
        IosNetworkChecker(
            onConnectivityChanged = { daemon.triggerWake() },
        )

    val taskExecutor = InProcessTaskExecutor(
        db = db,
        registry = registry,
        foregroundDispatcher = PlatformForegroundDispatcher(
            support = support,
            onExpired = { expiredTaskIds ->
                coroutineScope.launch {
                    expiredTaskIds.forEach { taskId ->
                        daemon.stopTask(taskId = taskId, reason = StopReason.EXPIRED)
                    }
                }
            },
        )
    )
    val constraintVerifier = IosConstraintVerifier(networkChecker = networkChecker)

    lateinit var coordinator: TaskCoordinator
    val wakeScheduler =
        IosWakeScheduler(
            db = db,
            coroutineScope = coroutineScope,
            onWake = { coordinator.runPendingTasks() },
        )

    val wakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)

    coordinator =
        TaskCoordinator(
            db = db,
            taskExecutor = taskExecutor,
            constraintProvider = constraintVerifier,
            maxConcurrentTasks = config.maxConcurrentTasks,
            wakeScheduler = wakeScheduler,
            autoPruneFinishedAfterMs = config.autoPruneFinishedAfter?.inWholeMilliseconds,
            workerScope = coroutineScope,
            wakeChannel = wakeChannel,
        )

    daemon =
        Daemon(
            coroutineScope = coroutineScope,
            coordinator = coordinator,
            db = db,
            scheduler = wakeScheduler,
            onStop = { networkChecker.stop() },
            onError = onError,
            wakeChannel = wakeChannel,
        )

    val enqueuer =
        ChronosTaskEnqueuer(
            db = db,
            coroutineScope = coroutineScope,
            coordinator = coordinator,
            wakeScheduler = wakeScheduler,
            mutationMutex = mutationMutex,
            onError = onError,
        )

    val canceller =
        ChronosTaskCanceller(
            db = db,
            coroutineScope = coroutineScope,
            coordinator = coordinator,
            wakeScheduler = wakeScheduler,
            mutationMutex = mutationMutex,
            onError = onError,
        )

    val taskStore = RoomTaskStore(dao = db.taskDao())

    return ChronosEngine(
        registry = registry,
        coroutineScope = coroutineScope,
        coordinator = coordinator,
        daemon = daemon,
        enqueuer = enqueuer,
        canceller = canceller,
        taskStore = taskStore,
        onClose = { db.close() },
        wakeScheduler = wakeScheduler,
    )
}
