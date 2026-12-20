package io.github.shorelinedev.chronos.scheduler

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import io.github.shorelinedev.chronos.ChronosJobService
import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.WakeTaskCandidate
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.constraints.NetworkType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Android [WakeScheduler] implementation backed by native [JobScheduler].
 *
 * Schedules persisted [ChronosJobService] wakes using alternating job IDs so rescheduling
 * never cancels an actively running wake pass, plus a secondary unconstrained slot so a
 * constraint-blocked task cannot starve later unconstrained tasks.
 */
internal class AndroidJobWakeScheduler(
    private val context: Context,
    private val db: ChronosDatabase,
    private val clock: Clock = Clock.System,
    private val jobScheduler: JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler,
    private val activeJobIdsProvider: () -> Set<Int> = ChronosJobService::activeJobIdsSnapshot,
) : WakeScheduler {
    private val mutex = Mutex()

    override suspend fun scheduleNextWake() {
        mutex.withLock {
            val states = listOf(TaskState.ENQUEUED, TaskState.RETRYING)
            val candidates = db.taskDao().getWakeCandidates(states = states)
            val activeIds = activeJobIdsProvider()

            if (candidates.isEmpty()) {
                if (activeIds.isEmpty()) {
                    cancelWake()
                } else {
                    cancelIdleJobs(activeIds = activeIds)
                }
                return
            }

            val now = clock.now()
            val nowMs = now.toEpochMilliseconds()
            val sorted = candidates.sortedBy { it.effectiveWakeAtMs(now) }
            val earliest = sorted.first()

            val primaryJobId = PRIMARY_JOB_IDS.firstOrNull { it !in activeIds }
            if (primaryJobId != null) {
                scheduleCandidate(jobId = primaryJobId, candidate = earliest, wakeAtMs = earliest.effectiveWakeAtMs(now), nowMs = nowMs)
                PRIMARY_JOB_IDS
                    .filter { it != primaryJobId && it !in activeIds }
                    .forEach { jobScheduler.cancel(it) }
            }

            val fastCandidate =
                if (earliest.hasConstraints()) {
                    sorted.firstOrNull { !it.hasConstraints() }
                } else {
                    null
                }

            if (fastCandidate != null) {
                val fastJobId = FAST_JOB_IDS.firstOrNull { it !in activeIds }
                if (fastJobId != null) {
                    scheduleCandidate(jobId = fastJobId, candidate = fastCandidate, wakeAtMs = fastCandidate.effectiveWakeAtMs(now), nowMs = nowMs)
                    FAST_JOB_IDS
                        .filter { it != fastJobId && it !in activeIds }
                        .forEach { jobScheduler.cancel(it) }
                }
            } else {
                FAST_JOB_IDS
                    .filter { it !in activeIds }
                    .forEach { jobScheduler.cancel(it) }
            }
        }
    }

    private fun scheduleCandidate(
        jobId: Int,
        candidate: WakeTaskCandidate,
        wakeAtMs: Long,
        nowMs: Long,
    ) {
        val delayMs = maxOf(a = 0L, b = wakeAtMs - nowMs)
        val networkType =
            when (candidate.networkType) {
                NetworkType.CONNECTED -> JobInfo.NETWORK_TYPE_ANY
                NetworkType.UNMETERED -> JobInfo.NETWORK_TYPE_UNMETERED
                NetworkType.NOT_REQUIRED -> JobInfo.NETWORK_TYPE_NONE
            }

        val canUseExpedited =
            candidate.isExpedited &&
                delayMs == 0L &&
                !candidate.requiresDeviceIdle &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

        val builder =
            JobInfo
                .Builder(jobId, ComponentName(context, ChronosJobService::class.java))
                .setRequiredNetworkType(networkType)
                .apply {
                    if (canUseExpedited) {
                        setExpedited(true)
                    } else {
                        setMinimumLatency(delayMs)
                        setPersisted(true)
                    }
                }

        if (candidate.requiresCharging) {
            builder.setRequiresCharging(true)
        }
        if (candidate.requiresDeviceIdle) {
            builder.setRequiresDeviceIdle(true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (candidate.requiresBatteryNotLow) {
                builder.setRequiresBatteryNotLow(true)
            }
            if (candidate.requiresStorageNotLow) {
                builder.setRequiresStorageNotLow(true)
            }
        }

        val scheduled = runCatching { jobScheduler.schedule(builder.build()) }
        if (scheduled.isFailure && canUseExpedited) {
            val fallback =
                JobInfo
                    .Builder(jobId, ComponentName(context, ChronosJobService::class.java))
                    .setMinimumLatency(delayMs)
                    .setRequiredNetworkType(networkType)
                    .setPersisted(true)
            jobScheduler.schedule(fallback.build())
        }
    }

    override fun cancelWake() {
        ALL_JOB_IDS.forEach { jobScheduler.cancel(it) }
    }

    private fun cancelIdleJobs(activeIds: Set<Int>) {
        ALL_JOB_IDS
            .filter { it !in activeIds }
            .forEach { jobScheduler.cancel(it) }
    }

    private fun WakeTaskCandidate.hasConstraints(): Boolean =
        networkType != NetworkType.NOT_REQUIRED ||
            requiresCharging ||
            requiresBatteryNotLow ||
            requiresStorageNotLow ||
            requiresDeviceIdle

    companion object {
        const val CHRONOS_JOB_ID: Int = 0x4348524F
        const val CHRONOS_JOB_ID_ALT: Int = 0x43485250
        const val CHRONOS_JOB_ID_FAST: Int = 0x43485251
        const val CHRONOS_JOB_ID_FAST_ALT: Int = 0x43485252

        private val PRIMARY_JOB_IDS = listOf(CHRONOS_JOB_ID, CHRONOS_JOB_ID_ALT)
        private val FAST_JOB_IDS = listOf(CHRONOS_JOB_ID_FAST, CHRONOS_JOB_ID_FAST_ALT)
        private val ALL_JOB_IDS = PRIMARY_JOB_IDS + FAST_JOB_IDS
    }
}
