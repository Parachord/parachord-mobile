package com.parachord.shared.ios

import com.parachord.shared.offline.OfflineAudioIo
import com.parachord.shared.offline.OfflineDownloadResult
import com.parachord.shared.offline.OfflineRules
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import platform.Foundation.*

/**
 * iOS implementation of [OfflineAudioIo] over `Library/Application Support/OfflineAudio`.
 *
 * - Stored in persistent Application Support (never `Library/Caches`) with
 *   `NSURLIsExcludedFromBackupKey = true` so iCloud doesn't back up large audio files.
 * - Uses `NSFileProtectionCompleteUntilFirstUserAuthentication` so locked-screen
 *   and CarPlay background playback can read files.
 * - Streams HTTP chunks through Ktor (inheriting the global Parachord User-Agent)
 *   into a temp `.part` file and atomically moves into place on completion.
 * - Always resolves relative `fileName`s against the live directory path so iOS
 *   sandbox container UUID moves across updates never break stored rows.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosOfflineAudioIo(
    private val httpClient: HttpClient,
    private val directory: String = defaultDirectoryPath(),
) : OfflineAudioIo {

    companion object {
        private const val BUFFER_SIZE = 32 * 1024
        private const val DOWNLOAD_TIMEOUT_MS = 300_000L
        private const val SOCKET_TIMEOUT_MS = 60_000L

        fun defaultDirectoryPath(): String {
            val base = (NSSearchPathForDirectoriesInDomains(
                NSApplicationSupportDirectory,
                NSUserDomainMask,
                true,
            ).firstOrNull() as? String) ?: NSTemporaryDirectory()
            return "$base/OfflineAudio"
        }
    }

    fun filePath(fileName: String): String {
        validateName(fileName)
        return "$directory/$fileName"
    }

    private fun validateName(name: String) {
        require(!name.contains('/') && !name.contains('\\') && !name.contains("..")) {
            "Invalid offline file name"
        }
    }

    private fun ensureDirectory() {
        val fm = NSFileManager.defaultManager
        if (!fm.fileExistsAtPath(directory)) {
            fm.createDirectoryAtPath(
                directory,
                withIntermediateDirectories = true,
                attributes = mapOf<Any?, Any?>(
                    NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                ),
                error = null,
            )
            // Exclude large downloaded audio blobs from iCloud device backups.
            val dirUrl = NSURL.fileURLWithPath(directory)
            NSURLIsExcludedFromBackupKey?.let { key ->
                dirUrl.setResourceValue(NSNumber(bool = true), forKey = key, error = null)
            }
        }
    }

    override suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult =
        withContext(Dispatchers.IO) {
            validateName(fileNameBase)
            ensureDirectory()
            val fm = NSFileManager.defaultManager
            val tempPath = "$directory/$fileNameBase.part"
            if (fm.fileExistsAtPath(tempPath)) {
                fm.removeItemAtPath(tempPath, null)
            }

            try {
                var result: OfflineDownloadResult? = null
                httpClient.prepareGet(url) {
                    timeout {
                        requestTimeoutMillis = DOWNLOAD_TIMEOUT_MS
                        socketTimeoutMillis = SOCKET_TIMEOUT_MS
                    }
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        throw IllegalStateException("HTTP ${response.status.value}")
                    }
                    val contentType = response.headers[HttpHeaders.ContentType]
                    if (!OfflineRules.isAudioContentType(contentType)) {
                        throw IllegalStateException("Unexpected non-audio content type")
                    }
                    val contentDisposition = response.headers[HttpHeaders.ContentDisposition]
                    val ext = OfflineRules.extensionForResponse(contentType, contentDisposition)
                    val finalName = "$fileNameBase.$ext"
                    val finalPath = "$directory/$finalName"

                    val created = fm.createFileAtPath(
                        tempPath,
                        contents = null,
                        attributes = mapOf<Any?, Any?>(
                            NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication,
                        ),
                    )
                    if (!created) throw IllegalStateException("Could not create offline temp file")
                    val handle = NSFileHandle.fileHandleForWritingAtPath(tempPath)
                        ?: throw IllegalStateException("Could not open offline temp file")

                    var written = 0L
                    try {
                        val channel = response.bodyAsChannel()
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            if (!isActive) throw CancellationException("Download cancelled")
                            val read = channel.readAvailable(buf, 0, buf.size)
                            if (read == -1) break
                            if (read == 0) continue
                            val chunk = buf.usePinned { pinned ->
                                NSData.create(bytes = pinned.addressOf(0), length = read.toULong())
                            }
                            if (!handle.writeData(data = chunk, error = null)) {
                                throw IllegalStateException("Failed to write offline audio chunk")
                            }
                            written += read
                        }
                    } finally {
                        handle.closeAndReturnError(null)
                    }

                    if (written <= 0L) {
                        fm.removeItemAtPath(tempPath, null)
                        throw IllegalStateException("Downloaded file was empty")
                    }

                    if (fm.fileExistsAtPath(finalPath)) {
                        fm.removeItemAtPath(finalPath, null)
                    }
                    val moved = fm.moveItemAtPath(tempPath, toPath = finalPath, error = null)
                    if (!moved) {
                        fm.removeItemAtPath(tempPath, null)
                        throw IllegalStateException("Could not move downloaded file into place")
                    }
                    val fileUrl = NSURL.fileURLWithPath(finalPath)
                    NSURLIsExcludedFromBackupKey?.let { key ->
                        fileUrl.setResourceValue(NSNumber(bool = true), forKey = key, error = null)
                    }

                    result = OfflineDownloadResult(
                        fileName = finalName,
                        sizeBytes = written,
                        mimeType = contentType?.substringBefore(';')?.trim(),
                    )
                }
                result ?: throw IllegalStateException("Download completed without result")
            } catch (e: Throwable) {
                if (fm.fileExistsAtPath(tempPath)) {
                    fm.removeItemAtPath(tempPath, null)
                }
                throw e
            }
        }

    override suspend fun exists(fileName: String): Boolean = withContext(Dispatchers.IO) {
        val path = runCatching { filePath(fileName) }.getOrNull() ?: return@withContext false
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return@withContext false
        fileSizeSync(path) > 0L
    }

    override suspend fun fileSize(fileName: String): Long = withContext(Dispatchers.IO) {
        val path = runCatching { filePath(fileName) }.getOrNull() ?: return@withContext 0L
        fileSizeSync(path)
    }

    private fun fileSizeSync(path: String): Long {
        val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return 0L
        return (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
    }

    override fun fileUri(fileName: String): String =
        NSURL.fileURLWithPath(filePath(fileName)).absoluteString ?: "file://${filePath(fileName)}"

    override suspend fun deleteFile(fileName: String) {
        withContext(Dispatchers.IO) {
            val path = runCatching { filePath(fileName) }.getOrNull() ?: return@withContext
            NSFileManager.defaultManager.removeItemAtPath(path, null)
        }
    }

    override suspend fun listFiles(): List<String> = withContext(Dispatchers.IO) {
        NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, null)
            ?.mapNotNull { it as? String } ?: emptyList()
    }

    override suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            val fm = NSFileManager.defaultManager
            fm.removeItemAtPath(directory, null)
            ensureDirectory()
        }
    }
}
