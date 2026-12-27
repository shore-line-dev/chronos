package io.github.shorelinedev.chronos

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.shorelinedev.chronos.engine.ChronosEngine
import io.github.shorelinedev.chronos.engine.Daemon
import io.github.shorelinedev.chronos.engine.DueTimeLoop
import io.github.shorelinedev.chronos.engine.TaskCoordinator
import io.github.shorelinedev.chronos.executor.InProcessTaskExecutor
import io.github.shorelinedev.chronos.port.ConstraintVerifier
import io.github.shorelinedev.chronos.scheduler.ChronosTaskCanceller
import io.github.shorelinedev.chronos.scheduler.ChronosTaskEnqueuer
import io.github.shorelinedev.chronos.scheduler.IosWakeScheduler
import io.github.shorelinedev.chronos.scheduler.WakeScheduler
import io.github.shorelinedev.chronos.scheduler.effectiveWakeAtMs
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.RoomTaskStore
import io.github.shorelinedev.chronos.storage.TaskDependencyEntity
import io.github.shorelinedev.chronos.storage.mapper.toEntity
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.constraints.EnvironmentConstraints
import io.github.shorelinedev.chronos.task.constraints.TimeWindow
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.testing.FakeClock
import io.github.shorelinedev.chronos.worker.StopReason
import io.github.shorelinedev.chronos.worker.TaskWorker
import io.github.shorelinedev.chronos.worker.WorkerRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private class BlockingGateWorker(
    inputData: TaskData,
    private val started: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult {
        started.complete(Unit)
        release.await()
        return TaskResult.Success()
    }
}

private class FastRoomWorker(
    inputData: TaskData,
    private val onRan: () -> Unit,
) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult {
        onRan()
        return TaskResult.Success(taskDataOf("fast" to true))
    }
}

private class RetryingRoomWorker(
    inputData: TaskData,
) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult = TaskResult.Retry
}

private class FakeWakeScheduler(
    private val db: ChronosDatabase,
) : WakeScheduler {
    val scheduledSnapshots = MutableStateFlow<List<List<Pair<String, Long>>>>(emptyList())

    override suspend fun scheduleNextWake() {
        val candidates =
            db
                .taskDao()
                .getWakeCandidates(listOf(TaskState.ENQUEUED, TaskState.RETRYING))
                .map { it.id to it.scheduledAt }
        scheduledSnapshots.value += listOf(candidates)
    }

    override fun cancelWake() {}
}

class RealEngineRoomTest {
    private fun createInMemoryDb(): ChronosDatabase =
        Room
            .inMemoryDatabaseBuilder<ChronosDatabase>()
            .setDriver(BundledSQLiteDriver())
            .setQueryCoroutineContext(Dispatchers.IO)
            .build()

    @Test
    fun testIssue1NewDueTaskRunsOnFreeSlotWhileLongTaskIsRunning() =
        runBlocking {
            val db = createInMemoryDb()
            val slowStarted = CompletableDeferred<Unit>()
            val slowRelease = CompletableDeferred<Unit>()
            val fastDone = CompletableDeferred<Unit>()
            var slowPass: Deferred<Int>? = null
            var fastPass: Deferred<Int>? = null
            try {
                var fastRanWhileSlowBlocked = false

                val registry =
                    WorkerRegistry().apply {
                        register(BlockingGateWorker::class.qualifiedName!!) {
                            BlockingGateWorker(it, slowStarted, slowRelease)
                        }
                        register(FastRoomWorker::class.qualifiedName!!) {
                            FastRoomWorker(it) {
                                fastRanWhileSlowBlocked = !slowRelease.isCompleted
                                fastDone.complete(Unit)
                            }
                        }
                    }

                val clock = FakeClock(1_000L)
                val coordinator =
                    TaskCoordinator(
                        db = db,
                        taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                        constraintProvider = ConstraintVerifier { true },
                        clock = clock,
                        maxConcurrentTasks = 2,
                    )

                val slowReq = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                db.taskDao().insertTask(slowReq.toEntity(scheduledAt = 1_000L))

                slowPass =
                    async(Dispatchers.Default) {
                        coordinator.runPendingTasks()
                    }

                withTimeout(timeout = 5_000.milliseconds) { slowStarted.await() }

                val fastReq = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                db.taskDao().insertTask(fastReq.toEntity(scheduledAt = 1_000L))

                fastPass =
                    async(Dispatchers.Default) {
                        coordinator.runPendingTasks()
                    }

                withTimeout(timeout = 2_000.milliseconds) { fastDone.await() }
                assertTrue(fastRanWhileSlowBlocked)

                slowRelease.complete(Unit)
                assertTrue(fastPass.await() > 0)
                slowPass.await()
                assertEquals(TaskState.SUCCEEDED, db.taskDao().getTask(fastReq.id)?.state)
                assertEquals(TaskState.SUCCEEDED, db.taskDao().getTask(slowReq.id)?.state)
            } finally {
                slowRelease.complete(Unit)
                runCatching { fastPass?.await() }
                runCatching { slowPass?.await() }
                db.close()
            }
        }

    @Test
    fun testIssue1FreedSlotClaimsNextTaskImmediatelyWithoutWaitingForLongTask() =
        runBlocking {
            val db = createInMemoryDb()
            val slowStarted = CompletableDeferred<Unit>()
            val slowRelease = CompletableDeferred<Unit>()
            val shortDone = CompletableDeferred<Unit>()
            val thirdDone = CompletableDeferred<Unit>()
            var passJob: Deferred<Int>? = null
            try {
                val registry =
                    WorkerRegistry().apply {
                        register(BlockingGateWorker::class.qualifiedName!!) {
                            BlockingGateWorker(it, slowStarted, slowRelease)
                        }
                        register(FastRoomWorker::class.qualifiedName!!) { input ->
                            FastRoomWorker(input) {
                                when (input.getString("tag")) {
                                    "short" -> shortDone.complete(Unit)
                                    "third" -> thirdDone.complete(Unit)
                                }
                            }
                        }
                    }

                val coordinator =
                    TaskCoordinator(
                        db = db,
                        taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                        constraintProvider = { true },
                        clock = FakeClock(1_000L),
                        maxConcurrentTasks = 2,
                    )

                val slowReq = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                val shortReq =
                    OneTimeTaskRequest
                        .Builder(FastRoomWorker::class)
                        .setInputData(taskDataOf("tag" to "short"))
                        .build()
                val thirdReq =
                    OneTimeTaskRequest
                        .Builder(FastRoomWorker::class)
                        .setInputData(taskDataOf("tag" to "third"))
                        .build()

                db.taskDao().insertTasks(
                    listOf(
                        slowReq.toEntity(scheduledAt = 1_000L),
                        shortReq.toEntity(scheduledAt = 1_000L),
                        thirdReq.toEntity(scheduledAt = 1_000L),
                    ),
                )

                passJob =
                    async(Dispatchers.Default) {
                        coordinator.runPendingTasks()
                    }

                withTimeout(timeout = 2_000.milliseconds) { slowStarted.await() }
                withTimeout(timeout = 2_000.milliseconds) { shortDone.await() }
                withTimeout(timeout = 2_000.milliseconds) { thirdDone.await() }

                assertFalse(slowRelease.isCompleted)
                slowRelease.complete(Unit)
                assertEquals(3, passJob.await())
            } finally {
                slowRelease.complete(Unit)
                runCatching { passJob?.await() }
                db.close()
            }
        }

    @Test
    fun testIssue2DueTimeLoopWakesForFutureTaskWhenOverdueTaskIsBlocked() =
        runBlocking {
            val db = createInMemoryDb()
            val loopScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val loop =
                DueTimeLoop(
                    db = db,
                    coordinator =
                        TaskCoordinator(
                            db = db,
                            taskExecutor =
                                InProcessTaskExecutor(
                                    db = db,
                                    registry =
                                        WorkerRegistry().apply {
                                            register(FastRoomWorker::class.qualifiedName!!) {
                                                FastRoomWorker(it) {}
                                            }
                                        },
                                ),
                            constraintProvider = ConstraintVerifier { entity -> !entity.requiresCharging },
                            clock = Clock.System,
                            workerScope = loopScope,
                        ),
                    clock = Clock.System,
                    blockedRecheckInterval = 5.minutes,
                )
            try {
                val nowMs = Clock.System.now().toEpochMilliseconds()
                val blockedReq =
                    OneTimeTaskRequest
                        .Builder(FastRoomWorker::class)
                        .setConstraints(EnvironmentConstraints(requiresCharging = true))
                        .build()
                db.taskDao().insertTask(blockedReq.toEntity(scheduledAt = nowMs - 10_000L))

                loop.start(coroutineScope = loopScope)
                delay(duration = 200.milliseconds)

                val delayedReq = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                db.taskDao().insertTask(
                    delayedReq.toEntity(
                        scheduledAt = Clock.System.now().toEpochMilliseconds() + 250L,
                    ),
                )

                withTimeout(timeout = 2_000.milliseconds) {
                    while (db.taskDao().getTask(delayedReq.id)?.state != TaskState.SUCCEEDED) {
                        delay(duration = 50.milliseconds)
                    }
                }
                assertEquals(TaskState.ENQUEUED, db.taskDao().getTask(blockedReq.id)?.state)
            } finally {
                loop.stopAndJoin()
                loopScope.cancel()
                db.close()
            }
        }

    @Test
    fun testIssue3WakeCandidatesExcludeDependencyBlockedChildren() =
        runBlocking {
            val db = createInMemoryDb()
            try {
                val parent = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                val child = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()

                db.taskDao().insertChain(
                    tasks =
                        listOf(
                            parent.toEntity(scheduledAt = 5_000L),
                            child.toEntity(scheduledAt = 1_000L),
                        ),
                    tags = emptyList(),
                    dependencies =
                        listOf(
                            TaskDependencyEntity(
                                parentTaskId = parent.id,
                                childTaskId = child.id,
                            ),
                        ),
                )

                val candidates =
                    db.taskDao().getWakeCandidates(listOf(TaskState.ENQUEUED, TaskState.RETRYING))
                assertEquals(listOf(parent.id), candidates.map { it.id })
            } finally {
                db.close()
            }
        }

    @Test
    fun testIssue3TimeWindowDelaysUntilWindowOpens() =
        runBlocking {
            val db = createInMemoryDb()
            try {
                val now = Instant.parse("2026-01-01T00:30:00Z")
                val expectedOpen = Instant.parse("2026-01-01T02:00:00Z").toEpochMilliseconds()
                val req =
                    OneTimeTaskRequest
                        .Builder(FastRoomWorker::class)
                        .setConstraints(
                            EnvironmentConstraints(
                                allowedTimeWindow =
                                    TimeWindow(
                                        startHour = 2,
                                        endHour = 6,
                                        timeZone = "UTC",
                                    ),
                            ),
                        ).build()
                db
                    .taskDao()
                    .insertTask(req.toEntity(scheduledAt = now.toEpochMilliseconds() - 5_000L))

                val candidate = db.taskDao().getWakeCandidates(listOf(TaskState.ENQUEUED)).single()
                assertEquals(expectedOpen, candidate.effectiveWakeAtMs(now))
            } finally {
                db.close()
            }
        }

    @Test
    fun testIssue4AwaitTaskWaitsForAsyncEnqueue() =
        runBlocking {
            val db = createInMemoryDb()
            val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val registry =
                WorkerRegistry().apply {
                    register(FastRoomWorker::class.qualifiedName!!) { FastRoomWorker(it) {} }
                }
            val coordinator =
                TaskCoordinator(
                    db = db,
                    taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                    constraintProvider = ConstraintVerifier { true },
                    workerScope = engineScope,
                )
            val wakeScheduler =
                IosWakeScheduler(
                    db = db,
                    coroutineScope = engineScope,
                    onWake = { coordinator.runPendingTasks() },
                )
            val enqueuer =
                ChronosTaskEnqueuer(
                    db = db,
                    coroutineScope = engineScope,
                    coordinator = coordinator,
                    wakeScheduler = wakeScheduler,
                )
            val engine =
                ChronosEngine(
                    registry = registry,
                    coroutineScope = engineScope,
                    coordinator = coordinator,
                    daemon =
                        Daemon(
                            coroutineScope = engineScope,
                            coordinator = coordinator,
                            db = db,
                            scheduler = wakeScheduler,
                        ),
                    enqueuer = enqueuer,
                    canceller =
                        ChronosTaskCanceller(
                            db = db,
                            coroutineScope = engineScope,
                            coordinator = coordinator,
                        ),
                    taskStore = RoomTaskStore(dao = db.taskDao()),
                    onClose = { db.close() },
                    wakeScheduler = wakeScheduler,
                )
            try {
                val req = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                engine.enqueueTask("immediate", ExistingTaskPolicy.REPLACE, req)
                val info = withTimeout(timeout = 5_000.milliseconds) { engine.awaitTask(req.id) }
                assertEquals(TaskState.SUCCEEDED, info?.state)
            } finally {
                engine.closeAndAwait()
            }
        }

    @Test
    fun testIssue6CancelledTaskIsNotOverwrittenOrRevived() =
        runBlocking {
            val db = createInMemoryDb()
            try {
                val dao = db.taskDao()
                val periodic =
                    PeriodicTaskRequest
                        .Builder(FastRoomWorker::class, repeatInterval = 15.minutes)
                        .build()
                dao.insertTask(
                    periodic.toEntity(scheduledAt = 1_000L).copy(state = TaskState.RUNNING),
                )
                dao.cancelTaskIfActive(id = periodic.id, finishedAt = 2_000L)

                dao.rescheduleTask(
                    id = periodic.id,
                    state = TaskState.ENQUEUED,
                    scheduledAt = 900_000L,
                    runAttemptCount = 0,
                    outputJson = "{}",
                )
                assertEquals(TaskState.CANCELLED, dao.getTask(periodic.id)?.state)

                val oneTime = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                dao.insertTask(
                    oneTime.toEntity(scheduledAt = 1_000L).copy(state = TaskState.RUNNING),
                )
                dao.cancelTaskIfActive(id = oneTime.id, finishedAt = 2_000L)

                dao.updateTaskStateAndOutput(
                    id = oneTime.id,
                    state = TaskState.SUCCEEDED,
                    outputJson = "{}",
                    finishedAt = 3_000L,
                )
                assertEquals(TaskState.CANCELLED, dao.getTask(oneTime.id)?.state)
            } finally {
                db.close()
            }
        }

    @Test
    fun testIssue2IosExpiryDoesNotResetUnrelatedRunningTasks() =
        runBlocking {
            val db = createInMemoryDb()
            val wakeStarted = CompletableDeferred<Unit>()
            val wakeRelease = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val registry =
                    WorkerRegistry().apply {
                        register(BlockingGateWorker::class.qualifiedName!!) {
                            BlockingGateWorker(it, wakeStarted, wakeRelease)
                        }
                    }
                val coordinator =
                    TaskCoordinator(
                        db = db,
                        taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                        constraintProvider = ConstraintVerifier { true },
                        clock = FakeClock(1_000L),
                        workerScope = scope,
                    )

                coordinator.performStartupRecovery()

                val unrelatedRunning = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                db.taskDao().insertTask(
                    unrelatedRunning.toEntity(scheduledAt = 1_000L).copy(state = TaskState.RUNNING),
                )

                val wakeTask = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                db.taskDao().insertTask(wakeTask.toEntity(scheduledAt = 1_000L))

                val wakeScheduler =
                    IosWakeScheduler(
                        db = db,
                        coroutineScope = scope,
                        onWake = { coordinator.runPendingTasks() },
                    )
                val wakeJob = scope.launch { coordinator.runPendingTasks() }
                withTimeout(timeout = 2_000.milliseconds) { wakeStarted.await() }
                wakeJob.cancel()
                wakeJob.join()
                wakeScheduler.cancelWake()

                assertEquals(TaskState.ENQUEUED, db.taskDao().getTask(wakeTask.id)?.state)
                assertEquals(TaskState.RUNNING, db.taskDao().getTask(unrelatedRunning.id)?.state)
            } finally {
                wakeRelease.complete(Unit)
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun testIssue1DispatchedPeriodicAndRetryingTasksScheduleNextWakeAfterCompletion() =
        runBlocking {
            val db = createInMemoryDb()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val fakeWake = FakeWakeScheduler(db = db)
                val registry =
                    WorkerRegistry().apply {
                        register(FastRoomWorker::class.qualifiedName!!) { FastRoomWorker(it) {} }
                        register(RetryingRoomWorker::class.qualifiedName!!) { RetryingRoomWorker(it) }
                    }
                val clock = FakeClock(1_000L)
                val coordinator =
                    TaskCoordinator(
                        db = db,
                        taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                        constraintProvider = ConstraintVerifier { true },
                        clock = clock,
                        wakeScheduler = fakeWake,
                        workerScope = scope,
                    )

                val periodic =
                    PeriodicTaskRequest
                        .Builder(FastRoomWorker::class, repeatInterval = 15.minutes)
                        .build()
                db.taskDao().insertTask(periodic.toEntity(scheduledAt = 1_000L))

                coordinator.dispatchPendingTasks()

                withTimeout(timeout = 2_000.milliseconds) {
                    fakeWake.scheduledSnapshots.first { snapshots ->
                        snapshots.any { entries ->
                            entries.any { (id, scheduledAt) -> id == periodic.id && scheduledAt > 1_000L }
                        }
                    }
                }

                db.taskDao().deleteAllTasks()

                val retrying =
                    OneTimeTaskRequest
                        .Builder(RetryingRoomWorker::class)
                        .setBackoffCriteria(
                            BackoffPolicy.LINEAR,
                            initialDelay = 10.seconds,
                            maxRetries = 2,
                        ).build()
                db.taskDao().insertTask(retrying.toEntity(scheduledAt = 1_000L))

                coordinator.dispatchPendingTasks()

                withTimeout(timeout = 2_000.milliseconds) {
                    fakeWake.scheduledSnapshots.first { snapshots ->
                        snapshots.any { entries ->
                            entries.any { (id, scheduledAt) -> id == retrying.id && scheduledAt > 1_000L }
                        }
                    }
                }
                assertEquals(TaskState.RETRYING, db.taskDao().getTask(retrying.id)?.state)
            } finally {
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun testIssue2RunPendingTasksAwaitsAlreadyRunningTasksEvenWhenBatchExecuted() =
        runBlocking {
            val db = createInMemoryDb()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val slowStarted = CompletableDeferred<Unit>()
            val slowRelease = CompletableDeferred<Unit>()
            val fastDone = CompletableDeferred<Unit>()
            var passJob: Deferred<Int>? = null
            try {
                val registry =
                    WorkerRegistry().apply {
                        register(BlockingGateWorker::class.qualifiedName!!) {
                            BlockingGateWorker(it, slowStarted, slowRelease)
                        }
                        register(FastRoomWorker::class.qualifiedName!!) {
                            FastRoomWorker(it) { fastDone.complete(Unit) }
                        }
                    }
                val coordinator =
                    TaskCoordinator(
                        db = db,
                        taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                        constraintProvider = ConstraintVerifier { true },
                        clock = FakeClock(1_000L),
                        maxConcurrentTasks = 2,
                        workerScope = scope,
                    )

                val slowReq = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                db.taskDao().insertTask(slowReq.toEntity(scheduledAt = 1_000L))
                coordinator.dispatchPendingTasks()
                withTimeout(timeout = 2_000.milliseconds) { slowStarted.await() }

                val fastReq = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                db.taskDao().insertTask(fastReq.toEntity(scheduledAt = 1_000L))

                passJob =
                    async(Dispatchers.Default) {
                        coordinator.runPendingTasks()
                    }

                withTimeout(timeout = 2_000.milliseconds) { fastDone.await() }
                delay(duration = 50.milliseconds)
                assertFalse(passJob.isCompleted)

                slowRelease.complete(Unit)
                assertEquals(1, withTimeout(timeout = 2_000.milliseconds) { passJob.await() })
                assertEquals(TaskState.SUCCEEDED, db.taskDao().getTask(slowReq.id)?.state)
                assertEquals(TaskState.SUCCEEDED, db.taskDao().getTask(fastReq.id)?.state)
            } finally {
                slowRelease.complete(Unit)
                runCatching { passJob?.await() }
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun testCancellationDuringScheduleNextWakeKeepsSucceededState() =
        runBlocking {
            val db = createInMemoryDb()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val wakeEntered = CompletableDeferred<Unit>()
            val wakeRelease = CompletableDeferred<Unit>()
            val registry =
                WorkerRegistry().apply {
                    register(FastRoomWorker::class.qualifiedName!!) { FastRoomWorker(it) {} }
                }
            val req = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
            val suspendingWake =
                object : WakeScheduler {
                    private var blockedOnce = false

                    override suspend fun scheduleNextWake() {
                        if (!blockedOnce && db
                                .taskDao()
                                .getTask(req.id)
                                ?.state == TaskState.SUCCEEDED
                        ) {
                            blockedOnce = true
                            wakeEntered.complete(Unit)
                            wakeRelease.await()
                        }
                    }

                    override fun cancelWake() {}
                }
            val coordinator =
                TaskCoordinator(
                    db = db,
                    taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                    constraintProvider = ConstraintVerifier { true },
                    clock = FakeClock(1_000L),
                    wakeScheduler = suspendingWake,
                    workerScope = scope,
                )
            try {
                db.taskDao().insertTask(req.toEntity(scheduledAt = 1_000L))
                val job =
                    scope.launch {
                        coordinator.runPendingTasks()
                    }
                withTimeout(timeout = 2_000.milliseconds) { wakeEntered.await() }
                job.cancel()
                withTimeout(timeout = 2_000.milliseconds) { job.join() }

                assertEquals(TaskState.SUCCEEDED, db.taskDao().getTask(req.id)?.state)
            } finally {
                wakeRelease.complete(Unit)
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun updateTaskProgressOnlyUpdatesRunningTasks() =
        runBlocking {
            val db = createInMemoryDb()
            val dao = db.taskDao()
            try {
                val req = OneTimeTaskRequest.Builder(FastRoomWorker::class).build()
                dao.insertTask(req.toEntity(scheduledAt = 1_000L))

                // Task is ENQUEUED, so updateTaskProgress must not modify progressDataJson.
                dao.updateTaskProgress(id = req.id, progressJson = """{"step":1}""")
                assertEquals("{}", dao.getTask(req.id)?.progressDataJson)

                // Claim task to transition it to RUNNING, then updateTaskProgress succeeds.
                val claimed =
                    dao.tryClaimDueTask(
                        id = req.id,
                        running = TaskState.RUNNING,
                        claimable = listOf(TaskState.ENQUEUED),
                        nowMs = 1_000L,
                    )
                assertEquals(1, claimed)

                dao.updateTaskProgress(id = req.id, progressJson = """{"step":1}""")
                assertEquals("""{"step":1}""", dao.getTask(req.id)?.progressDataJson)
            } finally {
                db.close()
            }
        }

    @Test
    fun stopTaskExpiredRequeuesWithoutIncrementingAttemptAndSchedulesWake() =
        runBlocking {
            val db = createInMemoryDb()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val stoppedReason = CompletableDeferred<StopReason>()
            var wakeScheduledCount = 0

            val registry =
                WorkerRegistry().apply {
                    register(BlockingGateWorker::class.qualifiedName!!) { input ->
                        object : TaskWorker(input) {
                            override suspend fun doWork(): TaskResult {
                                started.complete(Unit)
                                release.await()
                                return TaskResult.Success()
                            }

                            override suspend fun onStopped(reason: StopReason) {
                                stoppedReason.complete(reason)
                            }
                        }
                    }
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val coordinator =
                TaskCoordinator(
                    db = db,
                    taskExecutor = InProcessTaskExecutor(db = db, registry = registry),
                    constraintProvider = ConstraintVerifier { true },
                    clock = FakeClock(1_000L),
                    wakeScheduler =
                        object : WakeScheduler {
                            override suspend fun scheduleNextWake() {
                                wakeScheduledCount++
                            }

                            override fun cancelWake() {}
                        },
                    workerScope = scope,
                )
            try {
                val req = OneTimeTaskRequest.Builder(BlockingGateWorker::class).build()
                db.taskDao().insertTask(req.toEntity(scheduledAt = 1_000L))

                val dispatched = coordinator.dispatchPendingTasks()
                assertEquals(1, dispatched)
                withTimeout(timeout = 2_000.milliseconds) { started.await() }

                val wakeBeforeExpire = wakeScheduledCount
                coordinator.stopTask(taskId = req.id, reason = StopReason.EXPIRED)

                assertEquals(StopReason.EXPIRED, withTimeout(timeout = 2_000.milliseconds) { stoppedReason.await() })

                withTimeout(timeout = 2_000.milliseconds) {
                    while (db.taskDao().getTask(req.id)?.state != TaskState.ENQUEUED) {
                        delay(10.milliseconds)
                    }
                }
                val task = db.taskDao().getTask(req.id)!!
                assertEquals(TaskState.ENQUEUED, task.state)
                assertEquals(0, task.runAttemptCount)
                assertTrue(wakeScheduledCount > wakeBeforeExpire)
            } finally {
                release.complete(Unit)
                scope.cancel()
                db.close()
            }
        }
}
