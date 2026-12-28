package dev.kestrel.linux.system

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One-tap sanitized diagnostics bundle exporter (.zip) for flagship issue reporting & debugging.
 */
object DiagnosticsExporter {
    fun exportAndShare(context: Context, rootfsDir: File): Boolean {
        return runCatching {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val zipFile = File(context.cacheDir, "kestrel_diagnostics_$ts.zip")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                // 1. Device & hardware probe summary
                val probeJson = HardwareProbeCollector.collect(context)
                val meta = buildString {
                    appendLine("Kestrel Diagnostics Bundle")
                    appendLine("Timestamp: $ts")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
                    appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}")
                    appendLine("Probe JSON: $probeJson")
                }
                zos.putNextEntry(ZipEntry("device_summary.txt"))
                zos.write(meta.toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                // 2. Host status JSON
                val hostStatus = File(context.filesDir, "kestrel-runtime/run/host_status.json")
                if (hostStatus.exists()) {
                    zos.putNextEntry(ZipEntry("host_status.json"))
                    zos.write(hostStatus.readBytes())
                    zos.closeEntry()
                }

                // 3. Linux desktop / Wayland / Xvfb / PulseAudio logs (capped at 128KB each)
                val tmpDir = File(rootfsDir, "tmp")
                listOf("xvfb.log", "kwin_wayland.log", "plasmashell.log", "xinputd.log", "pulseaudio.log", "kded6.log", "kamd.log").forEach { name ->
                    val f = File(tmpDir, name)
                    if (f.exists() && f.isFile) {
                        val bytes = f.readBytes()
                        val slice = if (bytes.size > 131_072) bytes.copyOfRange(bytes.size - 131_072, bytes.size) else bytes
                        zos.putNextEntry(ZipEntry("logs/$name"))
                        zos.write(slice)
                        zos.closeEntry()
                    }
                }
            }
            val uri = FileProvider.getUriForFile(context, "dev.kestrel.linux.fileprovider", zipFile)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Kestrel Diagnostics ($ts)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(share, "导出 Kestrel 诊断日志包").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            true
        }.getOrDefault(false)
    }
}
