package com.parachord.android.playback.offline

import android.content.Context
import android.net.Uri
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

/**
 * Android implementation of [OfflineAudioIo].
 *
 * Stores downloaded audio files in persistent internal storage
 * (`filesDir/offline_audio`) — NEVER `cacheDir` — and writes through a temp
 * `.part` file + atomic rename so partial downloads are never visible to playback.
 * Derives its HTTP client from the shared [OkHttpClient] so the global
 * Parachord User-Agent header is inherited while applying generous download
 * timeouts for full lossless audio files.
 */
class AndroidOfflineAudioIo(
    context: Context,
    baseHttpClient: OkHttpClient,
    private val directory: File = File(context.filesDir, DIRECTORY_NAME),
) : OfflineAudioIo {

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

    private fun ensureDir(): File {
        if (!directory.exists()) directory.mkdirs()
        return directory
    }

    private fun resolveSafeFile(fileName: String): File {
        require(!fileName.contains('/') && !fileName.contains('\\') && !fileName.contains("..")) {
            "Invalid offline file name"
        }
        return File(ensureDir(), fileName)
    }

    override suspend fun downloadToFile(url: String, fileNameBase: String): OfflineDownloadResult =
        withContext(Dispatchers.IO) {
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

    override suspend fun exists(fileName: String): Boolean = withContext(Dispatchers.IO) {
        val f = runCatching { resolveSafeFile(fileName) }.getOrNull() ?: return@withContext false
        f.isFile && f.length() > 0L
    }

    override suspend fun fileSize(fileName: String): Long = withContext(Dispatchers.IO) {
        val f = runCatching { resolveSafeFile(fileName) }.getOrNull() ?: return@withContext 0L
        if (f.isFile) f.length() else 0L
    }

    override fun fileUri(fileName: String): String =
        Uri.fromFile(resolveSafeFile(fileName)).toString()

    override suspend fun deleteFile(fileName: String) {
        withContext(Dispatchers.IO) {
            runCatching { resolveSafeFile(fileName).delete() }
        }
    }

    override suspend fun listFiles(): List<String> = withContext(Dispatchers.IO) {
        if (!directory.isDirectory) return@withContext emptyList()
        directory.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
    }

    override suspend fun clearAll() {
        withContext(Dispatchers.IO) {
            if (!directory.isDirectory) return@withContext
            directory.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }
}
