package io.github.shorelinedev.chronos.sample

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLSession
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataUsingEncoding
import platform.Foundation.writeToFile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@OptIn(BetaInteropApi::class)
internal actual suspend fun performHttpGet(url: String): HttpFetchResult =
    suspendCancellableCoroutine { cont ->
        val nsUrl =
            NSURL.URLWithString(URLString = url)
                ?: run {
                    cont.resumeWithException(IllegalArgumentException("Invalid URL: $url"))
                    return@suspendCancellableCoroutine
                }
        val request = NSURLRequest.requestWithURL(URL = nsUrl)
        val task =
            NSURLSession.sharedSession.dataTaskWithRequest(request = request) { data, response, error ->
                if (error != null) {
                    cont.resumeWithException(RuntimeException(error.localizedDescription))
                    return@dataTaskWithRequest
                }
                val httpResponse = response as? NSHTTPURLResponse
                val statusCode = httpResponse?.statusCode?.toInt() ?: 0
                val body =
                    if (data != null) {
                        NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString() ?: ""
                    } else {
                        ""
                    }
                cont.resume(HttpFetchResult(statusCode = statusCode, body = body))
            }
        cont.invokeOnCancellation { task.cancel() }
        task.resume()
    }

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal actual suspend fun writeWorkArtifact(
    fileName: String,
    content: String,
): FileWriteResult =
    withContext(Dispatchers.IO) {
        val dir = "${NSTemporaryDirectory()}chronos_sample"
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = dir,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        val path = "$dir/$fileName"
        val nsString = NSString.create(string = content)
        val data: NSData? = nsString.dataUsingEncoding(NSUTF8StringEncoding)
        data?.writeToFile(path = path, atomically = true)
        val size = (data?.length ?: 0u).toInt()
        FileWriteResult(filePath = path, bytesWritten = size)
    }

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun cleanupWorkArtifacts(prefix: String): CacheCleanupResult =
    withContext(Dispatchers.IO) {
        val dir = "${NSTemporaryDirectory()}chronos_sample"
        val fm = NSFileManager.defaultManager
        val files = fm.contentsOfDirectoryAtPath(path = dir, error = null) ?: return@withContext CacheCleanupResult(0, 0L)
        var deleted = 0
        var freed = 0L
        for (entry in files) {
            val name = entry as? String ?: continue
            if (name.startsWith(prefix)) {
                val fullPath = "$dir/$name"
                val attrs = fm.attributesOfItemAtPath(path = fullPath, error = null)
                val size = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
                if (fm.removeItemAtPath(path = fullPath, error = null)) {
                    deleted++
                    freed += size
                }
            }
        }
        CacheCleanupResult(deletedFiles = deleted, freedBytes = freed)
    }

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun downloadFileToDisk(
    url: String,
    fileName: String,
    onProgress: suspend (bytesRead: Long, totalBytes: Long) -> Unit,
): FileWriteResult {
    val result = performHttpGet(url = url)
    if (result.statusCode !in 200..299) {
        error("HTTP ${result.statusCode}")
    }
    val total = result.body.encodeToByteArray().size.toLong()
    onProgress(total, total)
    return writeWorkArtifact(fileName = fileName, content = result.body)
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun deleteWorkArtifact(fileName: String) {
    withContext(Dispatchers.IO) {
        val path = "${NSTemporaryDirectory()}chronos_sample/$fileName"
        NSFileManager.defaultManager.removeItemAtPath(path = path, error = null)
    }
}
