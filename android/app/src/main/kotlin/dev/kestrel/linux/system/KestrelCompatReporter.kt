package dev.kestrel.linux.system

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.bridge.BackendTier
import dev.kestrel.linux.bridge.DoctorReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class CompatReportPreview(
    val deviceModel: String,
    val socGpu: String,
    val androidSdk: Int,
    val pageSize: Int,
    val engineTier: String,
    val doctorGrade: String,
    val avfSupported: Boolean,
    val turnipActive: Boolean,
    val appVersion: String,
)

/**
 * Anonymous, opt-in device compatibility reporter:
 * - Zero PII: never collects IMEI, serial, plaintext IP, files, or location.
 * - Signs requests with HMAC-SHA256 + timestamp + random nonce for anti-spoof / anti-replay.
 */
object KestrelCompatReporter {
    private const val CLIENT_HMAC_KEY = "kestrel-v1-public-client-key"

    fun buildPreview(context: Context, report: DoctorReport): CompatReportPreview {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}"
            .replace(Regex("[^A-Za-z0-9 _.-]"), "")
            .trim()
            .take(48)
            .ifBlank { "Android ARM64" }
        val hasKgsl = File("/dev/kgsl-3d0").let { it.exists() && it.canRead() }
        val socGpu = (if (hasKgsl) "Qualcomm Adreno (Turnip)" else Build.HARDWARE)
            .replace(Regex("[^A-Za-z0-9 _./()+-]"), "")
            .trim()
            .take(64)
            .ifBlank { "ARM64 GPU" }
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(16384)
        val tier = when (report.recommendedTier) {
            BackendTier.AvfFull -> "AVF"
            BackendTier.RootNativeContainer -> "RootNS"
            BackendTier.UserspaceFallback -> if (hasKgsl) "UserspaceHW" else "Userspace"
            BackendTier.Unknown -> "Userspace"
        }
        val avfSupported = report.checks.any { it.id == "avf_pkvm" && !it.detail.contains("does not expose", ignoreCase = true) }
        return CompatReportPreview(
            deviceModel = model,
            socGpu = socGpu,
            androidSdk = Build.VERSION.SDK_INT,
            pageSize = pageSize,
            engineTier = tier,
            doctorGrade = report.grade.name,
            avfSupported = avfSupported,
            turnipActive = hasKgsl,
            appVersion = KestrelUpdater.CURRENT_VERSION,
        )
    }

    suspend fun submit(preview: CompatReportPreview): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val endpoint = KestrelApp.instance.prefs.compatApiEndpoint.trim()
        if (endpoint.isBlank() || endpoint.contains("REPLACE_WITH")) {
            return@withContext false to "上报服务地址尚未配置"
        }
        val timestamp = System.currentTimeMillis() / 1000L
        val nonce = randomHex(16)
        val installHash = KestrelApp.instance.prefs.installAnonToken
        val canonical = "${preview.deviceModel}|${preview.androidSdk}|${preview.engineTier}|${preview.appVersion}|$timestamp|$nonce"
        val signature = hmacSha256Hex(CLIENT_HMAC_KEY, canonical)

        val body = buildString {
            append("{")
            append("\"device_model\":\"${escapeJson(preview.deviceModel)}\",")
            append("\"soc_gpu\":\"${escapeJson(preview.socGpu)}\",")
            append("\"android_sdk\":${preview.androidSdk},")
            append("\"page_size\":${preview.pageSize},")
            append("\"engine_tier\":\"${preview.engineTier}\",")
            append("\"doctor_grade\":\"${preview.doctorGrade}\",")
            append("\"avf_supported\":${preview.avfSupported},")
            append("\"turnip_active\":${preview.turnipActive},")
            append("\"app_version\":\"${preview.appVersion}\",")
            append("\"install_hash\":\"$installHash\",")
            append("\"timestamp\":$timestamp,")
            append("\"nonce\":\"$nonce\"")
            append("}")
        }

        val primary = endpoint.trimEnd('/')
        val endpoints = listOf(
            primary,
            "https://kestrel.s7123.xyz/api/compat",
            "https://kestrel-compat-api.kestrel-compat-worker.workers.dev",
        ).distinct()

        var lastError = "网络不可达"
        for (base in endpoints) {
            val result = runCatching {
                val conn = (URL("$base/v1/report").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 7000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("X-Kestrel-Signature", signature)
                }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                code
            }
            if (result.isSuccess) {
                val code = result.getOrThrow()
                return@withContext when (code) {
                    200 -> true to "感谢反馈！已匿名上报本机兼容状态"
                    429 -> false to "请求过于频繁，请稍后再试"
                    else -> false to "上报未成功 (HTTP $code)"
                }
            } else {
                lastError = result.exceptionOrNull()?.javaClass?.simpleName ?: "NetworkError"
            }
        }
        false to "网络不可达，稍后可在关于页重试 ($lastError)"
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    private fun hmacSha256Hex(secret: String, msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(msg.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun escapeJson(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
