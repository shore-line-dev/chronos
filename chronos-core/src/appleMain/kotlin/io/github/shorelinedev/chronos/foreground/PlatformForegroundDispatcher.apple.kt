package io.github.shorelinedev.chronos.foreground

import io.github.shorelinedev.chronos.PlatformSupport
import io.github.shorelinedev.chronos.worker.ForegroundDispatcher
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.BackgroundTasks.BGContinuedProcessingTask
import platform.BackgroundTasks.BGContinuedProcessingTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSBundle
import platform.Foundation.NSUUID
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

@OptIn(ExperimentalForeignApi::class)
internal actual class PlatformForegroundDispatcher actual constructor(
    @Suppress("UNUSED_PARAMETER") support: PlatformSupport,
    private val onExpired: (Set<String>) -> Unit,
) : ForegroundDispatcher {
    private val activeInfos = LinkedHashMap<String, ForegroundInfo>()
    private var identifier: String? = null
    private var runningTask: BGContinuedProcessingTask? = null

    actual override suspend fun startForeground(
        taskId: String,
        info: ForegroundInfo,
    ) {
        withContext(Dispatchers.Main) {
            activeInfos[taskId] = info
            val task = runningTask
            if (task != null) {
                task.updateTitle(info.title, subtitle = info.message.orEmpty())
            } else if (identifier == null) {
                submit(info)
            }
        }
    }

    actual override suspend fun stopForeground(taskId: String) {
        withContext(Dispatchers.Main) {
            activeInfos.remove(taskId)
            if (activeInfos.isEmpty()) finish(success = true)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun submit(info: ForegroundInfo) {
        val id = "${NSBundle.mainBundle.bundleIdentifier}.chronos.${NSUUID().UUIDString}"
        val scheduler = BGTaskScheduler.sharedScheduler
        val registered =
            scheduler.registerForTaskWithIdentifier(
                identifier = id,
                usingQueue = dispatch_get_main_queue(),
            ) { task ->
                val continued = task as BGContinuedProcessingTask
                if (identifier != id) {
                    continued.setTaskCompletedWithSuccess(true)
                } else {
                    runningTask = continued
                    continued.progress.totalUnitCount = 100
                    continued.expirationHandler = {
                        dispatch_async(queue = dispatch_get_main_queue()) {
                            val expired = activeInfos.keys.toSet()
                            activeInfos.clear()
                            finish(success = false)
                            onExpired(expired)
                        }
                    }
                }
            }
        if (!registered) return

        identifier = id
        val request =
            BGContinuedProcessingTaskRequest(
                identifier = id,
                title = info.title,
                subtitle = info.message.orEmpty(),
            )
        if (!scheduler.submitTaskRequest(request, error = null)) identifier = null
    }

    private fun finish(success: Boolean) {
        val task = runningTask
        if (task != null) {
            task.setTaskCompletedWithSuccess(success)
        } else {
            identifier?.let { BGTaskScheduler.sharedScheduler.cancelTaskRequestWithIdentifier(it) }
        }
        runningTask = null
        identifier = null
    }
}
