package io.github.shorelinedev.chronos.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Tracks currently executing worker [Job]s by task ID so cancellations and replacements
 * interrupt in-flight workers and OS wake services can await active work before finishing.
 */
internal class ActiveTaskRegistry {
    private val mutex = Mutex()
    private val activeJobs = HashMap<String, Job>()

    suspend fun register(
        taskId: String,
        job: Job,
    ) {
        mutex.withLock {
            activeJobs[taskId] = job
        }
    }

    suspend fun unregister(
        taskId: String,
        job: Job,
    ) {
        mutex.withLock {
            if (activeJobs[taskId] === job) {
                activeJobs.remove(taskId)
            }
        }
    }

    fun unregisterAsync(
        taskId: String,
        job: Job,
        scope: CoroutineScope,
    ) {
        if (mutex.tryLock()) {
            try {
                if (activeJobs[taskId] === job) {
                    activeJobs.remove(taskId)
                }
            } finally {
                mutex.unlock()
            }
        } else {
            scope.launch {
                withContext(NonCancellable) {
                    unregister(taskId = taskId, job = job)
                }
            }
        }
    }

    suspend fun cancel(
        taskId: String,
        cause: CancellationException? = null,
    ) {
        val job = mutex.withLock { activeJobs[taskId] }
        job?.cancel(cause)
    }

    suspend fun cancelAll() {
        val jobs = mutex.withLock { activeJobs.values.toList() }
        jobs.forEach { it.cancel() }
    }

    suspend fun awaitAll() {
        while (true) {
            val snapshot = mutex.withLock { activeJobs.values.filter { !it.isCompleted } }
            if (snapshot.isEmpty()) return
            snapshot.forEach { it.join() }
        }
    }
}
