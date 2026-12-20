package io.github.shorelinedev.chronos.scheduler

import io.github.shorelinedev.chronos.engine.TaskCoordinator
import io.github.shorelinedev.chronos.port.TaskCanceller
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Default [TaskCanceller] implementation cancelling persisted state, in-flight workers, and wake triggers.
 */
internal class ChronosTaskCanceller(
    private val db: ChronosDatabase,
    private val coroutineScope: CoroutineScope,
    private val coordinator: TaskCoordinator? = null,
    private val clock: Clock = Clock.System,
    private val onCancelById: ((String) -> Unit)? = null,
    private val onCancelByTag: ((String) -> Unit)? = null,
    private val onCancelAll: (() -> Unit)? = null,
    private val wakeScheduler: WakeScheduler? = null,
    private val mutationMutex: Mutex = Mutex(),
    private val onError: ((Throwable) -> Unit)? = null,
) : TaskCanceller {
    private fun launchSafely(block: suspend () -> Unit) {
        coroutineScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError?.invoke(t)
            }
        }
    }

    override fun cancelTaskById(id: String) {
        onCancelById?.invoke(id)
        launchSafely {
            mutationMutex.withLock {
                val nowMs = clock.now().toEpochMilliseconds()
                val updated = db.taskDao().cancelTaskIfActive(id = id, finishedAt = nowMs)
                if (updated > 0) {
                    coordinator?.cancelRunningTask(id = id)
                    cancelDownstream(parentId = id, finishedAt = nowMs)
                }
                wakeScheduler?.scheduleNextWake()
            }
        }
    }

    override fun cancelTaskByTag(tag: String) {
        onCancelByTag?.invoke(tag)
        launchSafely {
            mutationMutex.withLock {
                val nowMs = clock.now().toEpochMilliseconds()
                val visited = mutableSetOf<String>()
                db.taskDao().getTaskIdsByTag(tag = tag).forEach { id ->
                    val updated = db.taskDao().cancelTaskIfActive(id = id, finishedAt = nowMs)
                    if (updated > 0) {
                        coordinator?.cancelRunningTask(id = id)
                        cancelDownstream(parentId = id, finishedAt = nowMs, visited = visited)
                    }
                }
                wakeScheduler?.scheduleNextWake()
            }
        }
    }

    override fun cancelTaskByName(name: String) {
        launchSafely {
            mutationMutex.withLock {
                val nowMs = clock.now().toEpochMilliseconds()
                val visited = mutableSetOf<String>()
                db.taskDao().getTasksByName(name = name).forEach { task ->
                    val updated = db.taskDao().cancelTaskIfActive(id = task.id, finishedAt = nowMs)
                    if (updated > 0) {
                        coordinator?.cancelRunningTask(id = task.id)
                        cancelDownstream(parentId = task.id, finishedAt = nowMs, visited = visited)
                    }
                }
                wakeScheduler?.scheduleNextWake()
            }
        }
    }

    override fun cancelAllTasks() {
        onCancelAll?.invoke()
        launchSafely {
            mutationMutex.withLock {
                val nowMs = clock.now().toEpochMilliseconds()
                db.taskDao().cancelAllActiveTasks(finishedAt = nowMs)
                coordinator?.cancelAllRunningTasks()
                wakeScheduler?.scheduleNextWake()
            }
        }
    }

    private suspend fun cancelDownstream(
        parentId: String,
        finishedAt: Long,
        visited: MutableSet<String> = mutableSetOf(),
    ) {
        if (!visited.add(parentId)) return
        db.taskDao().getDependenciesForParent(parentTaskId = parentId).forEach { dep ->
            if (dep.childTaskId !in visited) {
                val updated = db.taskDao().cancelTaskIfActive(id = dep.childTaskId, finishedAt = finishedAt)
                if (updated > 0) {
                    coordinator?.cancelRunningTask(id = dep.childTaskId)
                    cancelDownstream(parentId = dep.childTaskId, finishedAt = finishedAt, visited = visited)
                }
            }
        }
    }
}
