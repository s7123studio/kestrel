package dev.kestrel.linux.system

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.kestrel.linux.KestrelApp
import dev.kestrel.linux.R
import dev.kestrel.linux.adb.AdbServiceEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Zero-Leave Android 11–16 Wireless Debugging Notification Direct-Reply Pairing (Shizuku pattern):
 * Never forces the user to leave the Settings pairing dialog (which would invalidate the 6-digit code),
 * and executes a real SPAKE2 + TLSv1.3 `adb pair <host>:<port> <code>` handshake in the background.
 */
class WirelessPairingReceiver : BroadcastReceiver() {
    companion object {
        const val CHANNEL_ID = "kestrel_wireless_adb_pairing"
        const val NOTIFICATION_ID = 4091
        const val ACTION_SUBMIT_CODE = "dev.kestrel.linux.action.SUBMIT_PAIRING_CODE"
        const val KEY_PAIRING_CODE = "key_pairing_code"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"

        fun showPairingInputNotification(context: Context, ep: AdbServiceEndpoint) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(nm)
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel("输入 6 位配对码")
                .build()
            val replyIntent = Intent(context, WirelessPairingReceiver::class.java).apply {
                action = ACTION_SUBMIT_CODE
                putExtra(EXTRA_HOST, ep.host)
                putExtra(EXTRA_PORT, ep.port)
            }
            val replyPi = PendingIntent.getBroadcast(
                context,
                4091,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val action = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "输入 6 位配对码",
                replyPi,
            ).addRemoteInput(remoteInput).build()

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_kestrel_mark)
                .setContentTitle("已发现无线调试配对端口 :${ep.port}")
                .setContentText("请勿离开设置弹窗，直接在此通知栏输入 6 位配对码")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .addAction(action)
                .build()
            nm.notify(NOTIFICATION_ID, notif)
        }

        fun showSearchingNotification(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            ensureChannel(nm)
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_kestrel_mark)
                .setContentTitle("正在监听无线调试配对服务...")
                .setContentText("请在设置中点击「使用配对码配对设备」，捕获端口后通知将自动弹出输入框")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(NOTIFICATION_ID, notif)
        }

        private fun ensureChannel(nm: NotificationManager) {
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "无线调试配对",
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SUBMIT_CODE) return
        val results = RemoteInput.getResultsFromIntent(intent) ?: return
        val code = results.getCharSequence(KEY_PAIRING_CODE)?.toString()?.trim().orEmpty()
        val host = intent.getStringExtra(EXTRA_HOST) ?: "127.0.0.1"
        val port = intent.getIntExtra(EXTRA_PORT, 0)

        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        if (code.length != 6 || port <= 0) {
            nm.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_kestrel_mark)
                    .setContentTitle("配对码格式无效")
                    .setContentText("请输入完整的 6 位数字配对码")
                    .setAutoCancel(true)
                    .build(),
            )
            return
        }

        nm.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_kestrel_mark)
                .setContentTitle("正在配对无线调试 ($host:$port)...")
                .setContentText("正在执行 TLSv1.3 + SPAKE2 握手，请稍候 2 秒")
                .setOngoing(true)
                .build(),
        )

        val pendingResult = goAsync()
        KestrelApp.instance.appScope.launch(Dispatchers.IO) {
            var ok = false
            var detail = "配对超时或配对码已失效，请重新获取 6 位配对码"
            try {
                val res = runRealAdbPair(context, host, port, code)
                ok = res.first
                detail = res.second
            } catch (e: Throwable) {
                ok = false
                detail = "配对异常: ${e.message}"
            } finally {
                nm.notify(
                    NOTIFICATION_ID,
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_kestrel_mark)
                        .setContentTitle(if (ok) "✓ 无线调试配对成功" else "无线调试配对失败")
                        .setContentText(detail)
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .build(),
                )
                pendingResult.finish()
            }
        }
    }

    private fun runRealAdbPair(context: Context, host: String, port: Int, code: String): Pair<Boolean, String> {
        val rt = KestrelApp.instance.containerRuntime
        val adbInGuest = File(rt.rootfsDir, "usr/bin/adb")
        if (!adbInGuest.exists()) {
            return false to "容器内尚未安装 adb 工具（请先在终端执行 apt install -y adb）"
        }
        val prootBin = File(context.applicationInfo.nativeLibraryDir, "libproot.so")
        val loaderPath = File(context.applicationInfo.nativeLibraryDir, "libproot_loader.so")
        val tmpDir = File(context.filesDir, "instances/default/tmp").apply { mkdirs() }
        val args = mutableListOf(
            prootBin.absolutePath,
            "--link2symlink",
            "-0",
            "-r", rt.rootfsDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/system",
            "-b", "/apex",
            "-b", "${rt.homeDir.absolutePath}:/home",
            "-w", "/home",
            "/usr/bin/adb",
            "pair",
            "$host:$port",
            code,
        )
        return runCatching {
            val proc = ProcessBuilder(args).apply {
                environment().apply {
                    put("HOME", "/home")
                    put("USER", "root")
                    put("PATH", "/usr/local/bin:/usr/bin:/bin")
                    put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
                    put("PROOT_TMP_DIR", tmpDir.absolutePath)
                    put("PROOT_NO_SECCOMP", "1")
                    put("ANDROID_ADB_SERVER_PORT", "5038")
                    if (loaderPath.exists()) put("PROOT_LOADER", loaderPath.absolutePath)
                }
                redirectErrorStream(true)
            }.start()
            runCatching { proc.outputStream.close() }
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                return false to "握手超时（配对码可能已刷新，请留在配对弹窗内重试）"
            }
            val output = runCatching { proc.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
            val rc = proc.exitValue()
            val paired = rc == 0 && output.contains("Successfully paired", ignoreCase = true)
            if (paired) {
                runCatching { KestrelApp.instance.prefs.wirelessAdbPaired = true }
                true to "已配对 $host:$port · 后续无需重复配对"
            } else {
                false to (output.lineSequence().lastOrNull { it.isNotBlank() }?.take(80) ?: "握手失败或配对码已失效 (rc=$rc)")
            }
        }.getOrElse { e ->
            false to "配对异常: ${e.message}"
        }
    }
}
