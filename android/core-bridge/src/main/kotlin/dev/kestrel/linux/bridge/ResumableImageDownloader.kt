package dev.kestrel.linux.bridge

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val mirrorName: String,
    val verified: Boolean = false,
)

/**
 * Resumable HTTP Range downloader with automatic multi-mirror failover and streaming SHA-256 verification
 * for Kestrel Debian 13 (Trixie, ARM64) + KDE Plasma 6 rootfs images.
 */
object ResumableImageDownloader {
    fun downloadWithFallback(
        mirrors: List<Pair<String, String>>,
        destFile: File,
        expectedSha256Hex: String,
    ): Flow<DownloadProgress> = flow {
        destFile.parentFile?.mkdirs()
        var lastError: Throwable? = null

        for ((mirrorName, urlString) in mirrors) {
            try {
                val existingBytes = if (destFile.exists()) destFile.length() else 0L
                val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                }

                val code = conn.responseCode
                val resuming = code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                if (code != HttpURLConnection.HTTP_OK && !resuming && code != 416) {
                    throw IllegalStateException("Mirror $mirrorName returned HTTP $code")
                }

                val startOffset = if (resuming) existingBytes else 0L
                val contentLen = conn.contentLengthLong
                val totalBytes = if (contentLen > 0) startOffset + contentLen else -1L

                if (code != 416) {
                    RandomAccessFile(destFile, "rw").use { raf ->
                        raf.seek(startOffset)
                        var downloaded = startOffset
                        val buf = ByteArray(64 * 1024)
                        conn.inputStream.use { input ->
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                raf.write(buf, 0, read)
                                downloaded += read
                                emit(DownloadProgress(downloaded, totalBytes, mirrorName, verified = false))
                            }
                        }
                    }
                }

                val actualSha = computeSha256(destFile)
                if (!actualSha.equals(expectedSha256Hex, ignoreCase = true)) {
                    destFile.delete()
                    throw SecurityException("SHA-256 mismatch on $mirrorName: expected $expectedSha256Hex, got $actualSha")
                }

                emit(DownloadProgress(destFile.length(), destFile.length(), mirrorName, verified = true))
                return@flow
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("No mirrors available")
    }.flowOn(Dispatchers.IO)

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
