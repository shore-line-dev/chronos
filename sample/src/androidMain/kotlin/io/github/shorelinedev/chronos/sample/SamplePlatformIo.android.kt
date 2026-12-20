package io.github.shorelinedev.chronos.sample

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal actual suspend fun performHttpGet(url: String): HttpFetchResult =
    withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            HttpFetchResult(statusCode = code, body = body)
        } finally {
            connection.disconnect()
        }
    }

internal actual suspend fun writeWorkArtifact(
    fileName: String,
    content: String,
): FileWriteResult =
    withContext(Dispatchers.IO) {
        val dir = File(System.getProperty("java.io.tmpdir"), "chronos_sample")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        val bytes = content.encodeToByteArray()
        file.writeBytes(bytes)
        FileWriteResult(filePath = file.absolutePath, bytesWritten = bytes.size)
    }

internal actual suspend fun cleanupWorkArtifacts(prefix: String): CacheCleanupResult =
    withContext(Dispatchers.IO) {
        val dir = File(System.getProperty("java.io.tmpdir"), "chronos_sample")
        if (!dir.exists()) return@withContext CacheCleanupResult(deletedFiles = 0, freedBytes = 0L)
        var deleted = 0
        var freed = 0L
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix)) {
                val len = file.length()
                if (file.delete()) {
                    deleted++
                    freed += len
                }
            }
        }
        CacheCleanupResult(deletedFiles = deleted, freedBytes = freed)
    }

internal actual suspend fun downloadFileToDisk(
    url: String,
    fileName: String,
    onProgress: suspend (bytesRead: Long, totalBytes: Long) -> Unit,
): FileWriteResult =
    withContext(Dispatchers.IO) {
        val dir = File(System.getProperty("java.io.tmpdir"), "chronos_sample")
        if (!dir.exists()) dir.mkdirs()
        val partFile = File(dir, "$fileName.part")
        val targetFile = File(dir, fileName)

        val connection =
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
            }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                error("HTTP $code")
            }
            val totalBytes = connection.contentLengthLong
            val buffer = ByteArray(8192)
            var totalRead = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        totalRead += read
                        onProgress(totalRead, totalBytes)
                    }
                }
            }
            if (targetFile.exists()) targetFile.delete()
            partFile.renameTo(targetFile)
            FileWriteResult(filePath = targetFile.absolutePath, bytesWritten = totalRead.toInt())
        } finally {
            connection.disconnect()
        }
    }

internal actual suspend fun deleteWorkArtifact(fileName: String) {
    withContext(Dispatchers.IO) {
        val dir = File(System.getProperty("java.io.tmpdir"), "chronos_sample")
        File(dir, fileName).delete()
    }
}
