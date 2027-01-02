package dev.kestrel.linux.system

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

sealed class UpdateCheckResult {
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Available(
        val latestVersion: String,
        val releaseNotes: String,
        val downloadUrl: String,
        val sizeBytes: Long,
    ) : UpdateCheckResult()
    data class Failed(val reason: String) : UpdateCheckResult()
}

/**
 * Complete Open-Source GitHub Releases OTA Updater:
 * Checks `/releases/latest`, compares semantic versions, streams the APK to cache with progress,
 * verifies `REQUEST_INSTALL_PACKAGES` permission, and invokes Android's native PackageInstaller via FileProvider.
 */
object KestrelUpdater {
    const val CURRENT_VERSION = "1.1.0"
    const val REPO_OWNER = "s7123studio"
    const val REPO_NAME = "kestrel"
    private const val MIRROR_LATEST_API = "https://kestrel.s7123.xyz/releases/latest.json"
    private const val GITHUB_LATEST_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    private const val FILE_PROVIDER_AUTHORITY = "dev.kestrel.linux.fileprovider"

    suspend fun checkLatestRelease(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val candidates = listOf(MIRROR_LATEST_API, GITHUB_LATEST_API)
        var lastError = "网络不可达"
        for (apiUrl in candidates) {
            val fetched = runCatching {
                val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 7_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "Kestrel-Android/$CURRENT_VERSION")
                }
                val code = conn.responseCode
                if (code == 404) {
                    conn.disconnect()
                    return@runCatching Pair(404, "")
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException("HTTP $code")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                Pair(code, body)
            }
            if (fetched.isFailure) {
                lastError = fetched.exceptionOrNull()?.localizedMessage ?: "NetworkError"
                continue
            }
            val (code, body) = fetched.getOrThrow()
            if (code == 404) {
                return@withContext UpdateCheckResult.UpToDate(CURRENT_VERSION)
            }
            return@withContext runCatching {
                val json = JSONObject(body)
                val tag = json.optString("tag_name", CURRENT_VERSION).removePrefix("v").trim()
                val notes = json.optString("body", "包含性能与稳定性改进。").trim().ifBlank { "包含性能与稳定性改进。" }
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val item = assets.getJSONObject(i)
                        val name = item.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = item.optString("browser_download_url", "")
                            apkSize = item.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (isNewerVersion(tag, CURRENT_VERSION) && apkUrl.isNotBlank()) {
                    UpdateCheckResult.Available(
                        latestVersion = tag,
                        releaseNotes = notes,
                        downloadUrl = apkUrl,
                        sizeBytes = apkSize,
                    )
                } else {
                    UpdateCheckResult.UpToDate(CURRENT_VERSION)
                }
            }.getOrElse { e ->
                UpdateCheckResult.Failed("解析版本信息失败：${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
        UpdateCheckResult.Failed("网络连接失败：$lastError")
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Float) -> Unit,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(dir, "kestrel-latest.apk")
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Kestrel-Android/$CURRENT_VERSION")
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            conn.inputStream.use { input ->
                apkFile.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                    }
                }
            }
            withContext(Dispatchers.Main) {
                triggerApkInstall(context, apkFile)
            }
        }.getOrElse { e ->
            false to "下载失败：${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private fun triggerApkInstall(context: Context, apkFile: File): Pair<Boolean, String> {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(permIntent)
            return false to "请先授予「安装未知应用」权限，授权后再次点击安装"
        }
        val uri = FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(installIntent)
        return true to "已调起系统安装程序"
    }

    fun isNewerVersion(candidate: String, current: String): Boolean {
        val cParts = candidate.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
        val curParts = current.substringBefore("-").split(".").mapNotNull { it.toIntOrNull() }
        val len = maxOf(cParts.size, curParts.size)
        for (i in 0 until len) {
            val a = cParts.getOrElse(i) { 0 }
            val b = curParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}
