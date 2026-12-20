package io.github.shorelinedev.chronos.sample

import io.github.shorelinedev.chronos.RegisterWorker
import io.github.shorelinedev.chronos.registerGeneratedWorkers
import io.github.shorelinedev.chronos.task.TaskResult
import io.github.shorelinedev.chronos.task.model.TaskData
import io.github.shorelinedev.chronos.task.model.taskDataOf
import io.github.shorelinedev.chronos.worker.ChronosWorkers
import io.github.shorelinedev.chronos.worker.ForegroundInfo
import io.github.shorelinedev.chronos.worker.StopReason
import io.github.shorelinedev.chronos.worker.TaskWorker
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fetches real data over HTTP(S) and emits payload + HTTP status for downstream DAG tasks.
 */
@RegisterWorker
class NetworkFetchWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val url = inputData.getString("url") ?: "https://httpbin.org/json"
        setProgress(data = taskDataOf("status" to "Connecting to $url..."))

        return try {
            val response = performHttpGet(url = url)
            currentCoroutineContext().ensureActive()
            when {
                response.statusCode in 200..299 -> {
                    val snippet = response.body.take(180).replace("\n", " ")
                    setProgress(data = taskDataOf("status" to "Fetched ${response.body.length} chars (HTTP ${response.statusCode})"))
                    TaskResult.Success(
                        outputData =
                            taskDataOf(
                                "payload" to response.body.take(4096),
                                "statusCode" to response.statusCode,
                                "bytes" to response.body.length,
                                "message" to "HTTP ${response.statusCode}: $snippet",
                            ),
                    )
                }

                response.statusCode in 500..599 -> TaskResult.Retry

                else -> {
                    TaskResult.Failure(
                        outputData = taskDataOf("error" to "HTTP ${response.statusCode} from $url"),
                    )
                }
            }
        } catch (e: Exception) {
            setProgress(data = taskDataOf("status" to "Network error: ${e.message}; scheduling retry"))
            TaskResult.Retry
        }
    }
}

/**
 * Computes an FNV-1a 64-bit checksum over the input payload and writes a real artifact file to disk.
 */
@RegisterWorker
class FileComputeAndPersistWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val mergedPayloads = inputData.getStringList("payload")?.joinToString(separator = "\n---\n")
        val payload =
            mergedPayloads
                ?: inputData.getString("payload")
                ?: "Chronos default payload @ ${inputData.getString("tag") ?: "local"}"
        val fileName = inputData.getString("fileName") ?: "chronos_artifact_${payload.hashCode()}.txt"

        setProgress(data = taskDataOf("status" to "Hashing ${payload.length} chars..."))
        val checksum = fnv1a64(payload)
        currentCoroutineContext().ensureActive()

        setProgress(data = taskDataOf("status" to "Writing $fileName to disk..."))
        val content = "checksum=$checksum\nlength=${payload.length}\n\n$payload"
        val writeResult = writeWorkArtifact(fileName = fileName, content = content)

        return TaskResult.Success(
            outputData =
                taskDataOf(
                    "filePath" to writeResult.filePath,
                    "bytesWritten" to writeResult.bytesWritten,
                    "checksum" to checksum.toString(),
                    "message" to "Saved ${writeResult.bytesWritten}B (checksum=$checksum)",
                ),
        )
    }

    private fun fnv1a64(text: String): Long {
        var hash = -0x340d631b7bdddcdbL
        for (byte in text.encodeToByteArray()) {
            hash = hash xor (byte.toLong() and 0xffL)
            hash *= 0x100000001b3L
        }
        return hash
    }
}

/**
 * Streams a remote file to disk in chunks with foreground notification, percentage progress, and
 * partial-file cleanup on cancellation/timeout.
 */
@RegisterWorker
class FileDownloadWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    private val fileName = inputData.getString("fileName") ?: "chronos_download.bin"

    override suspend fun doWork(): TaskResult {
        val url = inputData.getString("url") ?: "https://httpbin.org/bytes/65536"
        setForeground(
            ForegroundInfo(
                notificationId = 1002,
                title = "Downloading $fileName",
                message = "Starting download...",
            ),
        )
        setProgress(data = taskDataOf("status" to "Connecting to $url..."))

        return try {
            val result =
                downloadFileToDisk(url = url, fileName = fileName) { read, total ->
                    val status =
                        if (total > 0) {
                            val pct = ((read * 100) / total).coerceIn(0L, 100L)
                            "Downloading $pct% ($read / $total B)"
                        } else {
                            "Downloaded $read B"
                        }
                    setProgress(data = taskDataOf("status" to status))
                }
            TaskResult.Success(
                outputData =
                    taskDataOf(
                        "filePath" to result.filePath,
                        "bytesWritten" to result.bytesWritten,
                        "message" to "Downloaded ${result.bytesWritten}B -> $fileName",
                    ),
            )
        } catch (e: Exception) {
            setProgress(data = taskDataOf("status" to "Download failed (${e.message}); retrying"))
            TaskResult.Retry
        }
    }

    override suspend fun onStopped(reason: StopReason) {
        deleteWorkArtifact(fileName = "$fileName.part")
    }
}

/**
 * Cleans up persisted sample cache artifacts from disk (ideal for periodic maintenance).
 */
@RegisterWorker
class CacheCleanupWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        val prefix = inputData.getString("prefix") ?: "chronos_artifact_"
        setProgress(data = taskDataOf("status" to "Scanning disk artifacts ($prefix*)..."))
        val result = cleanupWorkArtifacts(prefix = prefix)
        return TaskResult.Success(
            outputData =
                taskDataOf(
                    "deletedFiles" to result.deletedFiles,
                    "freedBytes" to result.freedBytes,
                    "message" to "Cleaned ${result.deletedFiles} file(s), freed ${result.freedBytes}B",
                ),
        )
    }
}

/**
 * Multi-step CPU + file-write worker demonstrating cooperative cancellation and [onStopped] cleanup.
 */
@RegisterWorker
class LongRunningSyncWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    private val totalSteps = inputData.getInt("steps", 8)

    override suspend fun doWork(): TaskResult {
        setForeground(
            ForegroundInfo(
                notificationId = 1001,
                title = "Chronos Sync",
                message = "Syncing $totalSteps batches in foreground...",
            ),
        )
        val report = StringBuilder()
        for (step in 1..totalSteps) {
            currentCoroutineContext().ensureActive()
            setProgress(data = taskDataOf("status" to "Syncing batch $step/$totalSteps..."))
            report.append("batch-$step:ok\n")
            writeWorkArtifact(fileName = "chronos_sync_partial.txt", content = report.toString())
            delay(duration = 750.milliseconds)
        }
        return TaskResult.Success(
            outputData = taskDataOf("message" to "Synced $totalSteps batches to disk"),
        )
    }

    override suspend fun onStopped(reason: StopReason) {
        writeWorkArtifact(
            fileName = "chronos_sync_stopped.txt",
            content = "Stopped due to $reason",
        )
    }
}

@RegisterWorker
class SampleSuccessWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Working: step 1/2"))
        delay(duration = 1000.milliseconds)
        setProgress(data = taskDataOf("status" to "Working: step 2/2"))
        delay(duration = 1000.milliseconds)
        return TaskResult.Success(outputData = taskDataOf("message" to "Completed successfully!"))
    }
}

@RegisterWorker
class SampleFailureWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Processing..."))
        delay(duration = 1500.milliseconds)
        return TaskResult.Failure(outputData = taskDataOf("error" to "Simulated task failure"))
    }
}

@RegisterWorker
class SampleRetryWorker(
    inputData: TaskData,
) : TaskWorker(inputData = inputData) {
    override suspend fun doWork(): TaskResult {
        setProgress(data = taskDataOf("status" to "Attempting run..."))
        delay(duration = 1000.milliseconds)
        return TaskResult.Retry
    }
}

fun registerSampleWorkers() {
    ChronosWorkers.registerGeneratedWorkers()
}
