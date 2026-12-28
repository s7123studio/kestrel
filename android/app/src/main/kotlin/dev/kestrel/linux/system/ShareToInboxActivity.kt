package dev.kestrel.linux.system

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import java.io.File

/**
 * Android Share Sheet Receiver:
 * Allows sharing any file/PDF/archive/image from WeChat, QQ, Chrome, or Files directly into
 * Kestrel Debian 13's `/home/Inbox/`.
 */
class ShareToInboxActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val inbox = File(filesDir, "instances/default/home/Inbox").apply { mkdirs() }
        val uris = mutableListOf<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (uris.isEmpty() && !sharedText.isNullOrBlank()) {
                    val out = File(inbox, "shared_${System.currentTimeMillis() / 1000}.txt")
                    out.writeText(sharedText)
                    Toast.makeText(this, "已保存文本至 Linux /home/Inbox/${out.name}", Toast.LENGTH_LONG).show()
                    finish()
                    return
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
        }

        var count = 0
        var lastName = ""
        uris.forEach { uri ->
            val name = queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}_${count}"
            val target = File(inbox, name)
            runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
                }
                count++
                lastName = name
            }
        }

        val msg = when {
            count == 1 -> "已传送至 Linux /home/Inbox/$lastName"
            count > 1 -> "已传送 $count 个文件至 Linux /home/Inbox/"
            else -> "未检测到可保存的分享文件"
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }
}
