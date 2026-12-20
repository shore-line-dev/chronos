package io.github.shorelinedev.chronos

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.shorelinedev.chronos.scheduler.AndroidJobWakeScheduler
import io.github.shorelinedev.chronos.storage.TaskEntity
import io.github.shorelinedev.chronos.storage.createRoomDatabase
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.constraints.EnvironmentConstraints
import io.github.shorelinedev.chronos.task.constraints.NetworkType
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.policy.BackoffPolicy
import io.github.shorelinedev.chronos.task.policy.ExistingTaskPolicy
import io.github.shorelinedev.chronos.task.request.OneTimeTaskRequest
import io.github.shorelinedev.chronos.worker.ChronosWorkers
import io.github.shorelinedev.chronos.worker.TaskWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

public class AndroidTestWorker(
    inputData: TaskData,
) : TaskWorker(inputData) {
    override suspend fun doWork(): TaskResult = TaskResult.Success()
}

@RunWith(AndroidJUnit4::class)
public class AndroidJobWakeSchedulerTest {
    private lateinit var context: Context
    private lateinit var jobScheduler: JobScheduler

    @Before
    public fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        jobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        Chronos.shutdown()
        ChronosWorkers.reset()
        jobScheduler.cancelAll()
        context.deleteDatabase("chronos_work.db")
    }

    @After
    public fun tearDown() {
        Chronos.shutdown()
        ChronosWorkers.reset()
        jobScheduler.cancelAll()
        context.deleteDatabase("chronos_work.db")
    }

    @Test
    public fun testSchedulingDelayedTaskSchedulesAndCancelsJobInfo(): Unit =
        runBlocking {
            ChronosWorkers.register(AndroidTestWorker::class.qualifiedName!!) { AndroidTestWorker(it) }
            val chronos = Chronos.initialize(PlatformSupport(context))

            val constraints =
                EnvironmentConstraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresCharging(true)
                    .build()
            val request =
                OneTimeTaskRequest
                    .Builder(AndroidTestWorker::class)
                    .setInitialDelay(30.seconds)
                    .setConstraints(constraints)
                    .build()

            chronos.enqueueTask("job_wake_test", ExistingTaskPolicy.REPLACE, request)

            val initialInfo = chronos.observeTask(request.id).first { it != null }
            assertEquals(TaskState.ENQUEUED, initialInfo?.state)

            val pendingJob =
                withTimeout(timeout = 5.seconds) {
                    while (true) {
                        val found =
                            jobScheduler.allPendingJobs.firstOrNull {
                                it.id == AndroidJobWakeScheduler.CHRONOS_JOB_ID
                            }
                        if (found != null) return@withTimeout found
                        delay(duration = 50.milliseconds)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Unreachable")
                }

            assertEquals(ChronosJobService::class.java.name, pendingJob.service.className)
            assertTrue(pendingJob.minLatencyMillis > 0L)
            assertEquals(JobInfo.NETWORK_TYPE_ANY, pendingJob.networkType)
            assertTrue(pendingJob.isRequireCharging)

            chronos.cancelTaskById(request.id)
            chronos.observeTask(request.id).first { it?.state == TaskState.CANCELLED }

            withTimeout(timeout = 5.seconds) {
                while (
                    jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID) != null ||
                    jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID_ALT) != null
                ) {
                    delay(duration = 50.milliseconds)
                }
            }

            assertNull(jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID))
            assertNull(jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID_ALT))
        }

    @Test
    public fun testAlternatingJobIdUsedWhenPrimaryJobIsActive(): Unit =
        runBlocking {
            val db = createRoomDatabase(PlatformSupport(context))
            try {
                val now = System.currentTimeMillis()
                db.taskDao().insertTask(
                    TaskEntity(
                        id = "task-alt-job-1",
                        workerClassName = AndroidTestWorker::class.qualifiedName!!,
                        state = TaskState.ENQUEUED,
                        uniqueTaskName = "alt_job_test",
                        maxRetries = 0,
                        runAttemptCount = 0,
                        timeoutMs = null,
                        scheduledAt = now + 60_000L,
                        inputDataJson = "{}",
                        outputDataJson = "{}",
                        progressDataJson = "{}",
                        backoffPolicy = BackoffPolicy.EXPONENTIAL,
                        backoffDelayMs = 10_000L,
                        networkType = NetworkType.UNMETERED,
                        requiresCharging = false,
                        requiresBatteryNotLow = true,
                        requiresStorageNotLow = true,
                        requiresDeviceIdle = true,
                        windowStartHour = null,
                        windowEndHour = null,
                        windowTimeZone = null,
                    ),
                )

                val scheduler =
                    AndroidJobWakeScheduler(
                        context = context,
                        db = db,
                        activeJobIdsProvider = { setOf(AndroidJobWakeScheduler.CHRONOS_JOB_ID) },
                    )

                scheduler.scheduleNextWake()

                val altJob = jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID_ALT)
                assertNotNull(altJob)
                assertEquals(ChronosJobService::class.java.name, altJob.service.className)
                assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, altJob.networkType)
                assertTrue(altJob.isRequireDeviceIdle)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    assertTrue(altJob.isRequireBatteryNotLow)
                    assertTrue(altJob.isRequireStorageNotLow)
                }
                assertNull(jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID))

                scheduler.cancelWake()
                assertNull(jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID))
                assertNull(jobScheduler.getPendingJob(AndroidJobWakeScheduler.CHRONOS_JOB_ID_ALT))
            } finally {
                db.close()
            }
        }

    @Test
    public fun testChronosJobServiceLifecycleReturnsTrue(): Unit =
        runBlocking {
            val service = ChronosJobService()
            assertTrue(service.onStartJob(null))
            assertTrue(service.onStopJob(null))
        }
}
