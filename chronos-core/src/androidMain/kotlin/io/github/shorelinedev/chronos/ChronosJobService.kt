package io.github.shorelinedev.chronos

import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Android [JobService] that wakes the application process to dispatch due Chronos tasks.
 */
public class ChronosJobService : JobService() {
    private val serviceScope: CoroutineScope = CoroutineScope(context = SupervisorJob() + Dispatchers.Default)
    private val instanceTokens: ConcurrentHashMap<Int, Any> = ConcurrentHashMap()
    private val instanceJobs: ConcurrentHashMap<Int, Job> = ConcurrentHashMap()

    public override fun onStartJob(params: JobParameters?): Boolean {
        val jobId = params?.jobId
        val token = Any()
        if (jobId != null) {
            instanceTokens[jobId] = token
            activeJobs[jobId] = token
        }

        val launchedJob =
            serviceScope.launch {
                val needsReschedule =
                    try {
                        val chronos =
                            runCatching { Chronos.instance }.getOrElse {
                                val provider = applicationContext as? ChronosConfigProvider
                                if (provider != null) {
                                    Chronos.initialize(
                                        support = PlatformSupport(context = applicationContext),
                                        config = provider.chronosConfig,
                                    )
                                } else {
                                    null
                                }
                            }
                        if (chronos != null) {
                            chronos.runPendingTasksNow()
                        }
                        false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        true
                    } finally {
                        if (jobId != null) {
                            activeJobs.remove(jobId, token)
                            instanceTokens.remove(jobId, token)
                            instanceJobs.remove(jobId)
                        }
                    }

                if (params != null) {
                    jobFinished(params, needsReschedule)
                }
            }

        if (jobId != null) {
            instanceJobs[jobId] = launchedJob
        }

        return true
    }

    public override fun onStopJob(params: JobParameters?): Boolean {
        val jobId = params?.jobId
        if (jobId != null) {
            instanceJobs.remove(jobId)?.cancel()
            val token = instanceTokens.remove(jobId)
            if (token != null) {
                activeJobs.remove(jobId, token)
            }
        } else {
            instanceJobs.values.forEach { it.cancel() }
            instanceJobs.clear()
            instanceTokens.forEach { (id, token) -> activeJobs.remove(id, token) }
            instanceTokens.clear()
        }
        return true
    }

    public override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        instanceJobs.clear()
        instanceTokens.forEach { (id, token) -> activeJobs.remove(id, token) }
        instanceTokens.clear()
    }

    internal companion object {
        private val activeJobs: ConcurrentHashMap<Int, Any> = ConcurrentHashMap()

        fun activeJobIdsSnapshot(): Set<Int> = activeJobs.keys.toSet()
    }
}
