package io.github.shorelinedev.chronos.scheduler

import io.github.shorelinedev.chronos.engine.TaskCoordinator
import io.github.shorelinedev.chronos.port.TaskEnqueuer
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.task.TaskGraph
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.task.request.PeriodicTaskRequest
import io.github.shorelinedev.chronos.task.request.TaskRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Default [TaskEnqueuer] implementation managing task insertions and wake triggers.
 */
internal class ChronosTaskEnqueuer(
    private val db: ChronosDatabase,
    coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator,
    private val clock: Clock = Clock.System,
    private val wakeScheduler: WakeScheduler? = null,
    private val mutationMutex: Mutex = Mutex(),
    onError: ((Throwable) -> Unit)? = null,
) : TaskEnqueuer {
    private val pending = PendingMutations(coroutineScope = coroutineScope, onError = onError)
    private val inserter = TaskInserter(db = db, clock = clock)

    override suspend fun awaitPendingMutations() {
        pending.await()
    }

    override fun enqueueTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: OneTimeTaskRequest,
    ) {
        enqueueNamed(
            name = name,
            policy = policy,
            requests = listOf(request)
        ) { parentIds ->
            inserter.insert(request = request, uniqueName = name, parentIds = parentIds)
        }
    }

    override fun enqueuePeriodicTask(
        name: String,
        policy: ExistingTaskPolicy,
        request: PeriodicTaskRequest,
    ) {
        require(value = policy != ExistingTaskPolicy.APPEND && policy != ExistingTaskPolicy.APPEND_OR_REPLACE) {
            "$policy policy is not supported for periodic work."
        }

        enqueueNamed(
            name = name,
            policy = policy,
            requests = listOf(request)
        ) { parentIds ->
            inserter.insert(request = request, uniqueName = name, parentIds = parentIds)
        }
    }

    override fun enqueue(graph: TaskGraph) {

        if (graph.isEmpty()) return

        pending.launch { onPersisted ->
            mutationMutex.withLock {
                inserter.requireNewIds(requests = graph.topologicalOrder())
                inserter.insert(graph = graph, uniqueName = null)
                wakeScheduler?.scheduleNextWake()
            }
            onPersisted()
            coordinator.runPendingTasks()
        }
    }

    override fun enqueue(
        name: String,
        policy: ExistingTaskPolicy,
        graph: TaskGraph,
    ) {
        if (graph.isEmpty()) return
        enqueueNamed(
            name = name,
            policy = policy,
            requests = graph.topologicalOrder()
        ) { parentIds ->
            inserter.insert(graph = graph, uniqueName = name, parentIds = parentIds)
        }
    }

    private fun enqueueNamed(
        name: String,
        policy: ExistingTaskPolicy,
        requests: List<TaskRequest>,
        insert: suspend (parentIds: List<String>) -> Unit,
    ) {
        pending.launch { onPersisted ->
            val inserted =
                mutationMutex.withLock {
                    val dao = db.taskDao()
                    val placement = ExistingPolicyResolver.resolve(
                        dao = dao,
                        name = name,
                        policy = policy
                    )
                    if (placement == Placement.Keep) return@withLock false

                    // Checked before anything is canceled, so a rejected request leaves old work alone.
                    inserter.requireNewIds(requests)

                    when (placement) {
                        is Placement.Append -> {
                            insert(placement.parentIds)
                            coordinator.sweepChainRecovery()
                        }

                        is Placement.Fresh -> {
                            cancel(ids = placement.cancelIds)
                            dao.detachName(name = name)
                            insert(emptyList())
                        }

                        Placement.Keep -> Unit
                    }
                    wakeScheduler?.scheduleNextWake()
                    true
                }
            onPersisted()
            if (inserted) coordinator.runPendingTasks()
        }
    }

    private suspend fun cancel(ids: List<String>) {
        val nowMs = clock.now().toEpochMilliseconds()
        ids.forEach {
            db.taskDao().cancelTaskIfActive(id = it, finishedAt = nowMs)
            coordinator.cancelRunningTask(id = it)
        }
    }
}