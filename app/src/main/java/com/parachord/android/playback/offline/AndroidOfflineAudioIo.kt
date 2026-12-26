package com.parachord.android.playback.offline

import android.content.Context
import android.net.Uri
import com.parachord.android.playback.storage.AndroidStorageVolumeProvider
import com.parachord.shared.offline.OfflineAudioIo
import com.parachord.shared.offline.OfflineDownloadResult
import com.parachord.shared.offline.OfflineRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Android implementation of [OfflineAudioIo].
 *
 * Stores downloaded audio files in persistent app-specific storage
 * (`filesDir/offline_audio` on Internal storage, or `Android/data/<pkg>/files/offline_audio`
 * on a removable SD card when selected) — NEVER `cacheDir` — with a `.nomedia`
 * marker so MediaStore does not scan offline downloads into Local Files.
 * Writes through a temp `.part` file + atomic rename so partial downloads are
 * never visible to playback. Derives its HTTP client from the shared
 * [OkHttpClient] so the global Parachord User-Agent header is inherited while
 * applying generous download timeouts for full lossless audio files.
 */
class AndroidOfflineAudioIo(
    baseHttpClient: OkHttpClient,
    private val directoryProvider: () -> File?,
    private val awaitReady: suspend () -> Unit = {},
) : OfflineAudioIo {

    constructor(
        context: Context,
        baseHttpClient: OkHttpClient,
        directory: File = File(context.filesDir, DIRECTORY_NAME),
    ) : this(
        baseHttpClient = baseHttpClient,
        directoryProvider = { directory },
    )

    companion object {
        const val DIRECTORY_NAME = "offline_audio"
        private const val BUFFER_SIZE = 32 * 1024
    }

    private val downloadClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    private fun currentDirectoryOrNull(): File? = directoryProvider()

    private fun ensureDir(): File {
        val dir = currentDirectoryOrNull()
            ?: throw IOException("Selected offline storage is unavailable")
        return AndroidStorageVolumeProvider.ensureDirWithNoMedia(dir)
    }

    private fun validateFileName(fileName: String) {
        require(!fileName.contains('/') && !fileName.contains('\\') && !fileName.contains("..")) {
            "Invalid offline file name"
        }
    }

    private fun resolveExistingSafeFile(fileName: String): File? {
        validateFileName(fileName)
        val dir = currentDirectoryOrNull() ?: return null
        return File(dir, fileName)
    }

    override suspend fun isStorageAvailable(): Boolean {
        awaitReady()
        return withContext(Dispatchers.IO) {
            currentDirectoryOrNull() != null
        }
    }

    override suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult {
        awaitReady()
        return withContext(Dispatchers.IO) {
            require(!fileNameBase.contains('/') && !fileNameBase.contains('\\') && !fileNameBase.contains("..")) {
                "Invalid offline file base name"
            }
            val dir = ensureDir()
            val tempFile = File(dir, "$fileNameBase.part")
            if (tempFile.exists()) tempFile.delete()

            val request = Request.Builder()
                .url(url)
                .get()
                .build()

            val call = downloadClient.newCall(request)
            val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}")
                    }
                    val contentType = response.header("Content-Type")
                    if (!OfflineRules.isAudioContentType(contentType)) {
                        throw IOException("Unexpected non-audio content type")
                    }
                    val body = response.body ?: throw IOException("Empty response body")
                    val ext = OfflineRules.extensionForResponse(
                        mimeType = contentType,
                        contentDisposition = response.header("Content-Disposition"),
                    )
                    val finalName = "$fileNameBase.$ext"
                    val finalFile = File(dir, finalName)

                    var written = 0L
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            val buf = ByteArray(BUFFER_SIZE)
                            while (true) {
                                if (!isActive) throw kotlinx.coroutines.CancellationException("Download cancelled")
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                written += read
                            }
                            output.flush()
                        }
                    }

                    if (written <= 0L) {
                        tempFile.delete()
                        throw IOException("Downloaded file was empty")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!tempFile.renameTo(finalFile)) {
                        // Fallback copy if rename fails across filesystems
                        tempFile.copyTo(finalFile, overwrite = true)
                        tempFile.delete()
                    }

                    OfflineDownloadResult(
                        fileName = finalName,
                        sizeBytes = written,
                        mimeType = contentType?.substringBefore(';')?.trim(),
                    )
                }
            } catch (e: Throwable) {
                call.cancel()
                runCatching { if (tempFile.exists()) tempFile.delete() }
                if (!isActive) throw kotlinx.coroutines.CancellationException("Download cancelled")
                throw e
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    override suspend fun exists(fileName: String): Boolean {
        awaitReady()
        return withContext(Dispatchers.IO) {
            val f = runCatching { resolveExistingSafeFile(fileName) }.getOrNull()
                ?: return@withContext false
            f.isFile && f.length() > 0L
        }
    }

    override suspend fun fileSize(fileName: String): Long {
        awaitReady()
        return withContext(Dispatchers.IO) {
            val f = runCatching { resolveExistingSafeFile(fileName) }.getOrNull()
                ?: return@withContext 0L
            if (f.isFile) f.length() else 0L
        }
    }

    override fun fileUri(fileName: String): String {
        validateFileName(fileName)
        val dir = currentDirectoryOrNull()
            ?: throw IllegalStateException("Selected offline storage is unavailable")
        return Uri.fromFile(File(dir, fileName)).toString()
    }

    override suspend fun deleteFile(fileName: String) {
        awaitReady()
        withContext(Dispatchers.IO) {
            runCatching { resolveExistingSafeFile(fileName)?.delete() }
        }
    }

    override suspend fun listFiles(): List<String> {
        awaitReady()
        return withContext(Dispatchers.IO) {
            val dir = currentDirectoryOrNull() ?: return@withContext emptyList()
            if (!dir.isDirectory) return@withContext emptyList()
            dir.listFiles()
                ?.filter { it.isFile && it.name != AndroidStorageVolumeProvider.NO_MEDIA_FILE }
                ?.map { it.name }
                ?: emptyList()
        }
    }

    override suspend fun clearAll() {
        awaitReady()
        withContext(Dispatchers.IO) {
            val dir = currentDirectoryOrNull() ?: return@withContext
            if (!dir.isDirectory) return@withContext
            dir.listFiles()?.forEach { file ->
                if (file.name != AndroidStorageVolumeProvider.NO_MEDIA_FILE) {
                    runCatching { file.delete() }
                }
            }
        }
    }
}
