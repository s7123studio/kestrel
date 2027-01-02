package dev.kestrel.linux.system

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.R
import dev.kestrel.linux.desktop.DesktopActivity
import dev.kestrel.linux.runtime.PerformanceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Bidirectional Guest -> Host Event Bridge (UDP 127.0.0.1:47294):
 * - `CLIP <base64>`: Wayland `wl-paste --watch` / `kctl clip` -> Android ClipboardManager
 * - `NOTIFY <b64_title> <b64_body>`: `kctl notify` & Freedesktop D-Bus Notifications -> Android Status Bar
 * - `OPEN_URL <b64_url>`: `kctl open https://...` -> Android Browser / App
 * - `OPEN_FILE <b64_path>`: `kctl open /home/...` -> Android ACTION_VIEW via FileProvider
 * - `SHARE_FILE <b64_path>`: `kctl share /home/...` -> Android Share Sheet via FileProvider
 * - `WAKE <on|off>`: `kctl wake` -> Partial WakeLock for long compilations
 */
class KestrelHostEventBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val port: Int = 47294,
) {
    companion object {
        const val NOTIFY_CHANNEL_ID = "kestrel_linux_alerts"
        private const val FILE_PROVIDER_AUTHORITY = "dev.kestrel.linux.fileprovider"

        @Volatile
        var lastFromLinuxClip: String? = null

        private val _requestedScreenBrightness = MutableStateFlow<Float?>(null)
        val requestedScreenBrightness: StateFlow<Float?> = _requestedScreenBrightness.asStateFlow()

        fun setScreenBrightnessPercent(pct: Int) {
            _requestedScreenBrightness.value = (pct.coerceIn(5, 100) / 100f)
            runCatching { KestrelApp.instance.writeHostStatusJson() }
        }

        /** Export Android clipboard image (if present) to `/run/kestrel/fb/clip.png` for Wayland `wl-copy`. */
        fun exportAndroidClipboardImageToGuest(context: Context, fbDir: File): Boolean {
            return runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
                val clip = cm.primaryClip ?: return false
                if (clip.itemCount == 0) return false
                val uri = clip.getItemAt(0).uri ?: return false
                val mime = context.contentResolver.getType(uri) ?: ""
                if (!mime.startsWith("image/")) return false
                fbDir.mkdirs()
                val outFile = File(fbDir, "clip.png")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { out -> input.copyTo(out) }
                } ?: return false
                outFile.exists() && outFile.length() > 0
            }.getOrDefault(false)
        }
    }

    private var listenJob: Job? = null
    private var socket: DatagramSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notifySeq = 3000
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var lastWifiActionAtMs: Long = 0L
    @Volatile
    private var lastWifiScanAtMs: Long = 0L

    fun start() {
        if (listenJob?.isActive == true) return
        ensureNotificationChannel()
        listenJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val sock = DatagramSocket(port, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                socket = sock
                val buf = ByteArray(16384)
                while (isActive) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                    handleMessage(msg)
                }
            }
        }
    }

    private fun decodeB64(raw: String): String? =
        runCatching { String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()

    private fun resolveGuestPathToHostFile(guestPath: String): File? {
        val instanceDir = File(context.filesDir, "instances/default")
        val homeDir = File(instanceDir, "home")
        val rootfsDir = File(instanceDir, "rootfs")
        val clean = guestPath.trim()
        return when {
            clean == "/home" -> homeDir
            clean.startsWith("/home/") -> File(homeDir, clean.removePrefix("/home/"))
            clean.startsWith("/mnt/android/") -> File(Environment.getExternalStorageDirectory(), clean.removePrefix("/mnt/android/"))
            clean.startsWith("/") -> File(rootfsDir, clean.removePrefix("/"))
            else -> File(homeDir, clean)
        }.takeIf { it.exists() && it.isFile }
    }

    private fun handleMessage(msg: String) {
        val parts = msg.split(" ", limit = 3)
        if (parts.isEmpty()) return
        when (parts[0]) {
            "CLIP" -> if (parts.size >= 2) {
                val text = decodeB64(parts[1]) ?: return
                if (text.isNotEmpty() && text != lastFromLinuxClip) {
                    lastFromLinuxClip = text
                    mainHandler.post {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Kestrel Linux", text))
                        }
                    }
                }
            }
            "NOTIFY" -> if (parts.size >= 2) {
                val title = decodeB64(parts[1]) ?: "Kestrel Linux"
                val body = if (parts.size >= 3) decodeB64(parts[2]).orEmpty() else ""
                postLinuxNotification(title, body)
            }
            "OPEN_URL" -> if (parts.size >= 2) {
                val url = decodeB64(parts[1])?.trim() ?: return
                mainHandler.post {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        context.startActivity(intent)
                    }
                }
            }
            "OPEN_FILE", "SHARE_FILE" -> if (parts.size >= 2) {
                val guestPath = decodeB64(parts[1]) ?: return
                val hostFile = resolveGuestPathToHostFile(guestPath)
                if (hostFile == null) {
                    mainHandler.post {
                        Toast.makeText(context, "未找到文件：$guestPath", Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                val isShare = parts[0] == "SHARE_FILE"
                mainHandler.post {
                    openOrShareHostFile(hostFile, isShare)
                }
            }
            "WAKE" -> if (parts.size >= 2) {
                val enable = parts[1].equals("on", ignoreCase = true) || parts[1] == "1"
                toggleWakeLock(enable)
            }
            "BRIGHTNESS" -> if (parts.size >= 2) {
                val pct = parts[1].trim().toFloatOrNull()
                if (pct != null) {
                    _requestedScreenBrightness.value = (pct / 100f).coerceIn(0.05f, 1.0f)
                    runCatching { KestrelApp.instance.writeHostStatusJson() }
                }
            }
            "POWER_PROFILE" -> if (parts.size >= 2) {
                val target = when (parts[1].trim().lowercase()) {
                    "power-saver", "eco" -> PerformanceProfile.ECO
                    "performance", "boost" -> PerformanceProfile.BOOST
                    else -> PerformanceProfile.BALANCED
                }
                runCatching { KestrelApp.instance.containerRuntime.setPerformanceProfile(target) }
            }
            "WIFI_ENABLE" -> if (parts.size >= 2) {
                val enable = parts[1].trim() == "1" || parts[1].trim().equals("true", ignoreCase = true)
                handleWifiToggleRateLimited(enable)
            }
            "WIFI_PANEL" -> {
                openNativeInternetPanelRateLimited()
            }
        }
    }

    /**
     * Rate-limited True Wi-Fi control from KDE NetworkManager (min 5s cooldown):
     * 1. Root (`su -c cmd wifi ...`) if available
     * 2. Paired Wireless ADB (`cmd wifi set-wifi-enabled ...`) if paired
     * 3. Native Android floating Internet Connectivity Panel (zero exit from full-screen desktop)
     */
    private fun handleWifiToggleRateLimited(enable: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastWifiActionAtMs < 5_000L) return
        lastWifiActionAtMs = now
        val stateArg = if (enable) "enabled" else "disabled"

        scope.launch(Dispatchers.IO) {
            // Tier 1: Root direct cmd wifi
            val hasSu = File("/system/xbin/su").exists() || File("/system/bin/su").exists()
            if (hasSu) {
                val ok = runCatching {
                    val p = ProcessBuilder("su", "-c", "cmd wifi set-wifi-enabled $stateArg").start()
                    p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
                }.getOrDefault(false)
                if (ok) {
                    runCatching { KestrelApp.instance.writeHostStatusJson() }
                    return@launch
                }
            }

            // Tier 2: Paired Wireless ADB (`cmd wifi set-wifi-enabled ...`)
            if (KestrelApp.instance.prefs.wirelessAdbPaired) {
                val adbOk = runCatching {
                    val adbMgr = dev.kestrel.linux.adb.WirelessAdbManager(context)
                    val svc = try {
                        adbMgr.startDiscovery()
                        kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                            while (adbMgr.connectEndpoint.value == null) {
                                kotlinx.coroutines.delay(150L)
                            }
                            adbMgr.connectEndpoint.value
                        }
                    } finally {
                        adbMgr.stopDiscovery()
                    } ?: return@runCatching false
                    val adbBin = File(context.applicationInfo.nativeLibraryDir, "libadb.so")
                    if (!adbBin.exists()) return@runCatching false
                    val adbHome = File(context.filesDir, "adb_home").apply { mkdirs() }
                    val env = mapOf("HOME" to adbHome.absolutePath, "ANDROID_ADB_SERVER_PORT" to "5038")
                    val target = "${svc.host}:${svc.port}"
                    ProcessBuilder(adbBin.absolutePath, "connect", target).apply {
                        environment().putAll(env)
                    }.start().waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
                    val p = ProcessBuilder(
                        adbBin.absolutePath, "-s", target, "shell", "cmd", "wifi", "set-wifi-enabled", stateArg,
                    ).apply { environment().putAll(env) }.start()
                    p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
                }.getOrDefault(false)
                if (adbOk) {
                    runCatching { KestrelApp.instance.writeHostStatusJson() }
                    return@launch
                }
            }

            // Tier 3: Non-root fallback — open Android's native floating Internet Panel over KDE
            openNativeInternetPanelNow()
        }
    }

    private fun openNativeInternetPanelRateLimited() {
        val now = System.currentTimeMillis()
        if (now - lastWifiActionAtMs < 5_000L) return
        lastWifiActionAtMs = now
        openNativeInternetPanelNow()
    }

    private fun openNativeInternetPanelNow() {
        mainHandler.post {
            runCatching {
                val intent = Intent(android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.onFailure {
                runCatching {
                    val fallback = Intent(android.provider.Settings.ACTION_WIFI_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(fallback)
                }
            }
        }
    }

    private fun openOrShareHostFile(file: File, share: Boolean) {
        runCatching {
            // If file is outside our FileProvider roots (e.g. /mnt/android), copy to cache for safe sharing
            val uri = runCatching {
                FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, file)
            }.getOrElse {
                val staged = File(context.cacheDir, file.name)
                file.copyTo(staged, overwrite = true)
                FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, staged)
            }
            val ext = file.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = if (share) {
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val chooser = Intent.createChooser(intent, if (share) "分享 ${file.name}" else "打开 ${file.name}").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        }.onFailure {
            Toast.makeText(context, "无法调用宿主机打开：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleWakeLock(enable: Boolean) {
        runCatching {
            if (enable) {
                if (wakeLock == null) {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kestrel:BuildWakeLock")
                }
                if (wakeLock?.isHeld == false) {
                    wakeLock?.acquire(2 * 60 * 60 * 1000L) // up to 2 hours max safety cap
                }
            } else {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(NOTIFY_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    NOTIFY_CHANNEL_ID,
                    "Linux 任务与系统通知",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }
    }

    private fun postLinuxNotification(title: String, body: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = Intent(context, DesktopActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, NOTIFY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_kestrel_mark)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify(++notifySeq, notif)
    }

    fun stop() {
        listenJob?.cancel()
        listenJob = null
        runCatching { socket?.close() }
        socket = null
        toggleWakeLock(false)
    }
}
