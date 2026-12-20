package io.github.shorelinedev.chronos.scheduler

import io.github.shorelinedev.chronos.storage.ChronosDatabase
import io.github.shorelinedev.chronos.storage.WakeTaskCandidate
import io.github.shorelinedev.chronos.task.TaskState
import io.github.shorelinedev.chronos.task.constraints.NetworkType
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGProcessingTaskRequest
import platform.BackgroundTasks.BGTask
import platform.BackgroundTasks.BGTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSBundle
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.dateWithTimeIntervalSinceNow
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * Apple/iOS [WakeScheduler] implementation backed by `BGTaskScheduler`.
 */
internal class IosWakeScheduler(
    private val db: ChronosDatabase,
    private val coroutineScope: CoroutineScope,
    private val onWake: suspend () -> Unit,
    private val clock: Clock = Clock.System,
) : WakeScheduler {
    fun register() {
        if (!hasBundle()) return

        val refreshPermitted = isIdentifierPermitted(BG_TASK_ID)
        val processingPermitted = isIdentifierPermitted(BG_PROCESSING_TASK_ID)
        if (!refreshPermitted && !processingPermitted) {
            println(
                "Chronos: $BG_TASK_ID is not listed under BGTaskSchedulerPermittedIdentifiers in Info.plist; " +
                    "background wakes are disabled.",
            )
            return
        }

        active = this
        if (handlerRegistered) return
        handlerRegistered = true

        if (refreshPermitted) {
            registerHandler(identifier = BG_TASK_ID)
        }
        if (processingPermitted) {
            registerHandler(identifier = BG_PROCESSING_TASK_ID)
        }
    }

    private fun registerHandler(identifier: String) {
        BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(
            identifier = identifier,
            usingQueue = null,
        ) { task ->
            task?.let { bgTask ->
                val target = active
                if (target == null) {
                    bgTask.setTaskCompletedWithSuccess(false)
                } else {
                    target.handleWake(task = bgTask)
                }
            }
        }
    }

    override suspend fun scheduleNextWake() {
        if (!hasBundle()) return
        val candidates =
            db.taskDao().getWakeCandidates(
                states = listOf(TaskState.ENQUEUED, TaskState.RETRYING),
            )

        if (candidates.isEmpty()) {
            cancelWake()
            return
        }

        val now = clock.now()
        val nowMs = now.toEpochMilliseconds()
        val sorted = candidates.sortedBy { it.effectiveWakeAtMs(now) }
        val earliest = sorted.first()
        val fastCandidate =
            if (earliest.hasConstraints()) {
                sorted.firstOrNull { !it.hasConstraints() }
            } else {
                null
            }
        val target = fastCandidate ?: earliest

        val dueInMs = target.effectiveWakeAtMs(now) - nowMs
        val delaySec = if (dueInMs > 0) dueInMs / 1000.0 else RETRY_WAKE_SEC

        val useProcessing =
            isIdentifierPermitted(BG_PROCESSING_TASK_ID) &&
                (earliest.requiresCharging || earliest.networkType != NetworkType.NOT_REQUIRED)
        if (useProcessing) {
            submitProcessing(
                delaySec = delaySec,
                requiresExternalPower = earliest.requiresCharging,
                requiresNetwork = earliest.networkType != NetworkType.NOT_REQUIRED,
            )
        }
        if (isIdentifierPermitted(BG_TASK_ID)) {
            submitAppRefresh(delaySec = delaySec)
        }
    }

    override fun cancelWake() {
        if (!hasBundle()) return
        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(identifier = BG_TASK_ID)
        BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(identifier = BG_PROCESSING_TASK_ID)
    }

    private fun submitAppRefresh(delaySec: Double) {
        val request = BGAppRefreshTaskRequest(identifier = BG_TASK_ID)
        request.earliestBeginDate = NSDate.dateWithTimeIntervalSinceNow(secs = delaySec)
        submitRequest(identifier = BG_TASK_ID, request = request)
    }

    private fun submitProcessing(
        delaySec: Double,
        requiresExternalPower: Boolean,
        requiresNetwork: Boolean,
    ) {
        val request = BGProcessingTaskRequest(identifier = BG_PROCESSING_TASK_ID)
        request.earliestBeginDate = NSDate.dateWithTimeIntervalSinceNow(secs = delaySec)
        request.requiresExternalPower = requiresExternalPower
        request.requiresNetworkConnectivity = requiresNetwork
        submitRequest(identifier = BG_PROCESSING_TASK_ID, request = request)
    }

    @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
    private fun submitRequest(
        identifier: String,
        request: BGTaskRequest,
    ) {
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            val submitted =
                BGTaskScheduler.sharedScheduler.submitTaskRequest(
                    taskRequest = request,
                    error = error.ptr,
                )
            if (!submitted) {
                println(
                    "Chronos: failed to submit background wake for $identifier " +
                        "(code ${error.value?.code}): ${error.value?.localizedDescription}",
                )
            }
        }
    }

    private fun handleWake(task: BGTask) {
        var succeeded = false
        val job =
            coroutineScope.launch {
                try {
                    onWake()
                    succeeded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    println("Chronos: background wake pass failed: ${e.message}")
                } finally {
                    withContext(NonCancellable) {
                        try {
                            scheduleNextWake()
                        } catch (e: Throwable) {
                            println("Chronos: failed to reschedule background wake: ${e.message}")
                        }
                    }
                }
            }
        task.expirationHandler = { job.cancel() }
        job.invokeOnCompletion { cause ->
            task.setTaskCompletedWithSuccess(cause == null && succeeded)
        }
    }

    private fun WakeTaskCandidate.hasConstraints(): Boolean =
        networkType != NetworkType.NOT_REQUIRED ||
            requiresCharging ||
            requiresBatteryNotLow ||
            requiresStorageNotLow ||
            requiresDeviceIdle

    private fun hasBundle() = NSBundle.mainBundle.bundleIdentifier != null

    private fun isIdentifierPermitted(identifier: String): Boolean {
        val permitted =
            NSBundle.mainBundle.objectForInfoDictionaryKey(key = "BGTaskSchedulerPermittedIdentifiers") as? List<*>
        return permitted?.contains(identifier) == true
    }

    companion object {
        const val BG_TASK_ID = "io.github.shorelinedev.chronos.bg_task"
        const val BG_PROCESSING_TASK_ID = "io.github.shorelinedev.chronos.bg_processing"
        private const val RETRY_WAKE_SEC = 15 * 60.0

        @Volatile
        private var handlerRegistered = false

        @Volatile
        private var active: IosWakeScheduler? = null
    }
}
