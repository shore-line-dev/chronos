package io.github.shorelinedev.chronos.sample

internal data class HttpFetchResult(
    val statusCode: Int,
    val body: String,
)

internal data class FileWriteResult(
    val filePath: String,
    val bytesWritten: Int,
)

internal data class CacheCleanupResult(
    val deletedFiles: Int,
    val freedBytes: Long,
)

internal expect suspend fun performHttpGet(url: String): HttpFetchResult

internal expect suspend fun writeWorkArtifact(
    fileName: String,
    content: String,
): FileWriteResult

internal expect suspend fun cleanupWorkArtifacts(prefix: String): CacheCleanupResult

internal expect suspend fun downloadFileToDisk(
    url: String,
    fileName: String,
    onProgress: suspend (bytesRead: Long, totalBytes: Long) -> Unit,
): FileWriteResult

internal expect suspend fun deleteWorkArtifact(fileName: String)
