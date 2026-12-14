package com.example.data.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

class PackageDownloader(
    private val okHttpClient: OkHttpClient,
    private val cacheDownloadsDir: File
) {
    companion object {
        private const val BUFFER_SIZE = 32 * 1024
    }

    private val activeCall = AtomicReference<Call?>(null)

    fun cancelActiveDownload() {
        activeCall.getAndSet(null)?.cancel()
    }

    fun getFinalPackageFile(packageId: String, version: String): File {
        val safeVer = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(cacheDownloadsDir, "${packageId}_${safeVer}.zip")
    }

    fun getPartialPackageFile(packageId: String, version: String): File {
        val safeVer = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(cacheDownloadsDir, "${packageId}_${safeVer}.zip.part")
    }

    /**
     * Streams the ZIP package to disk without loading it into memory.
     * Supports HTTP Range resume if a partial file exists, preventing unnecessary restarts.
     */
    suspend fun downloadPackage(
        signedUrl: String,
        packageId: String,
        version: String,
        expectedSize: Long,
        expectedSha256: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        if (!cacheDownloadsDir.exists()) {
            cacheDownloadsDir.mkdirs()
        }

        val finalFile = getFinalPackageFile(packageId, version)
        if (finalFile.exists() && finalFile.length() > 0L) {
            if (ChecksumVerifier.verifySha256(finalFile, expectedSha256)) {
                onProgress(finalFile.length(), finalFile.length())
                return@withContext finalFile
            } else {
                finalFile.delete()
            }
        }

        val partFile = getPartialPackageFile(packageId, version)
        val existingBytes = if (partFile.exists()) partFile.length() else 0L

        // If partial file already equals expected size, verify directly without re-downloading
        if (expectedSize > 0L && existingBytes == expectedSize) {
            if (ChecksumVerifier.verifySha256(partFile, expectedSha256)) {
                if (partFile.renameTo(finalFile)) {
                    onProgress(expectedSize, expectedSize)
                    return@withContext finalFile
                }
            } else {
                partFile.delete()
            }
        }

        val resumeFrom = if (partFile.exists() && partFile.length() > 0L &&
            (expectedSize <= 0L || partFile.length() < expectedSize)
        ) {
            partFile.length()
        } else {
            partFile.delete()
            0L
        }

        val requestBuilder = Request.Builder().url(signedUrl).get()
        if (resumeFrom > 0L) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
        }

        val call = okHttpClient.newCall(requestBuilder.build())
        activeCall.set(call)

        try {
            call.execute().use { response ->
                if (!response.isSuccessful && response.code != 206) {
                    if (response.code == 416) {
                        partFile.delete()
                    }
                    throw IOException("Package download failed (HTTP ${response.code})")
                }

                val isResuming = response.code == 206 && resumeFrom > 0L
                val contentLength = response.body?.contentLength() ?: -1L
                val totalBytes = when {
                    isResuming && contentLength > 0L -> resumeFrom + contentLength
                    expectedSize > 0L -> expectedSize
                    contentLength > 0L -> contentLength
                    else -> -1L
                }

                val body = response.body ?: throw IOException("Empty download response body.")
                var downloaded = if (isResuming) resumeFrom else 0L
                onProgress(downloaded, totalBytes)

                body.byteStream().use { input ->
                    FileOutputStream(partFile, isResuming).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var lastEmitBytes = downloaded
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastEmitBytes >= 64 * 1024 || downloaded == totalBytes) {
                                lastEmitBytes = downloaded
                                onProgress(downloaded, totalBytes)
                            }
                        }
                        output.fd.sync()
                    }
                }
                onProgress(downloaded, totalBytes)
            }
        } catch (t: Throwable) {
            if (call.isCanceled() || t is CancellationException) {
                throw CancellationException("Download cancelled")
            }
            throw t
        } finally {
            activeCall.compareAndSet(call, null)
        }

        if (!partFile.exists() || partFile.length() == 0L) {
            throw IOException("Downloaded file is empty.")
        }

        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }

        finalFile
    }

    fun calculateCacheSizeBytes(): Long {
        if (!cacheDownloadsDir.exists()) return 0L
        return cacheDownloadsDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clearDownloadsCache(): Long {
        val freed = calculateCacheSizeBytes()
        if (cacheDownloadsDir.exists()) {
            cacheDownloadsDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        return freed
    }
}
