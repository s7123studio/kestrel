package dev.kestrel.linux.system

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.kestrel.linux.desktop.DesktopActivity
import java.io.File

data class LinuxDesktopApp(
    val id: String,
    val name: String,
    val execCmd: String,
    val iconName: String,
    val iconFilePath: String?,
    val category: String,
    val priority: Int,
)

/**
 * Lightweight ChromeOS Crostini Garcon equivalent:
 * Dynamically scans Debian `/usr/share/applications/` and `/home/.local/share/applications/` `.desktop` entries,
 * extracts `Name[zh_CN]`, cleaned `Exec`, resolves real Linux PNG app icons, and allows 1-tap pinning
 * with native icon penetration straight onto the Android Home Screen.
 */
object LinuxAppRegistry {
    private val preferredOrder = mapOf(
        "chromium" to 1,
        "org.kde.konsole" to 2,
        "org.kde.dolphin" to 3,
        "org.kde.kate" to 4,
        "systemsettings" to 5,
        "org.kde.plasma-systemmonitor" to 6,
        "org.kde.gwenview" to 7,
        "org.kde.kcalc" to 8,
        "org.kde.ark" to 9,
        "org.kde.okular" to 10,
        "org.kde.spectacle" to 11,
        "code" to 12,
        "gimp" to 13,
        "blender" to 14,
    )

    fun scanInstalledApps(rootfsDir: File, homeDir: File): List<LinuxDesktopApp> {
        val dirs = listOf(
            File(homeDir, ".local/share/applications"),
            File(rootfsDir, "usr/local/share/applications"),
            File(rootfsDir, "usr/share/applications"),
        )
        val seen = LinkedHashMap<String, LinuxDesktopApp>()
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".desktop") } ?: continue
            for (f in files) {
                val app = parseDesktopFile(f, rootfsDir) ?: continue
                if (!seen.containsKey(app.id)) {
                    seen[app.id] = app
                }
            }
        }
        return seen.values.sortedWith(compareBy<LinuxDesktopApp> { it.priority }.thenBy { it.name })
    }

    private fun resolveIconPng(rootfsDir: File, iconName: String): String? {
        if (iconName.isBlank()) return null
        if (iconName.startsWith("/")) {
            val f = File(rootfsDir, iconName.removePrefix("/"))
            if (f.exists() && f.isFile && (f.name.endsWith(".png") || f.name.endsWith(".webp"))) {
                return f.absolutePath
            }
        }
        val cleanName = iconName.removeSuffix(".png").removeSuffix(".svg")
        val candidates = mutableListOf<File>()
        val sizes = listOf("256x256", "512x512", "128x128", "96x96", "64x64", "48x48")
        for (sz in sizes) {
            candidates.add(File(rootfsDir, "usr/share/icons/hicolor/$sz/apps/$cleanName.png"))
        }
        for (sz in listOf("64", "48", "32")) {
            candidates.add(File(rootfsDir, "usr/share/icons/breeze-dark/apps/$sz/$cleanName.png"))
            candidates.add(File(rootfsDir, "usr/share/icons/breeze/apps/$sz/$cleanName.png"))
        }
        candidates.add(File(rootfsDir, "usr/share/pixmaps/$cleanName.png"))
        return candidates.firstOrNull { it.exists() && it.isFile }?.absolutePath
    }

    private fun parseDesktopFile(file: File, rootfsDir: File): LinuxDesktopApp? {
        var inEntry = false
        var type = ""
        var nameEn = ""
        var nameZh = ""
        var execRaw = ""
        var icon = ""
        var categories = ""
        var noDisplay = false
        var hidden = false

        runCatching {
            file.forEachLine { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                if (line.startsWith("[")) {
                    inEntry = line == "[Desktop Entry]"
                    return@forEachLine
                }
                if (!inEntry) return@forEachLine
                val eq = line.indexOf('=')
                if (eq <= 0) return@forEachLine
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "Type" -> type = value
                    "Name" -> if (nameEn.isEmpty()) nameEn = value
                    "Name[zh_CN]" -> nameZh = value
                    "Exec" -> if (execRaw.isEmpty()) execRaw = value
                    "Icon" -> if (icon.isEmpty()) icon = value
                    "Categories" -> categories = value
                    "NoDisplay" -> noDisplay = value.equals("true", ignoreCase = true)
                    "Hidden" -> hidden = value.equals("true", ignoreCase = true)
                }
            }
        }

        if (type != "Application" || noDisplay || hidden || execRaw.isBlank()) return null
        val displayName = nameZh.ifBlank { nameEn }.ifBlank { file.nameWithoutExtension }
        val cleanExec = execRaw
            .replace(Regex("%[fFuUdDnNickvm]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleanExec.isBlank()) return null

        val id = file.nameWithoutExtension
        val prio = preferredOrder[id] ?: if (categories.contains("Development") || categories.contains("Network")) 30 else 50
        val cat = when {
            categories.contains("Network") || categories.contains("WebBrowser") -> "网络"
            categories.contains("Development") -> "开发"
            categories.contains("Graphics") || categories.contains("AudioVideo") -> "创作"
            categories.contains("System") || categories.contains("Settings") -> "系统"
            else -> "工具"
        }
        return LinuxDesktopApp(
            id = id,
            name = displayName,
            execCmd = cleanExec,
            iconName = icon,
            iconFilePath = resolveIconPng(rootfsDir, icon),
            category = cat,
            priority = prio,
        )
    }

    /**
     * Builds an Android 15/16 Adaptive Icon bitmap (256x256 with safe-zone inset) directly from
     * the real Linux app PNG icon, or a machined Kestrel obsidian monogram fallback for SVG-only apps.
     */
    private fun buildAdaptiveShortcutBitmap(app: LinuxDesktopApp): Bitmap {
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.parseColor("#0B0D12"))

        val srcBmp = app.iconFilePath?.let { path ->
            runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
        }
        if (srcBmp != null) {
            // Place real Linux app icon cleanly inside Android Adaptive Icon 54% safe zone
            val iconSize = (size * 0.54f).toInt()
            val pad = (size - iconSize) / 2
            val dst = Rect(pad, pad, pad + iconSize, pad + iconSize)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(srcBmp, null, dst, paint)
            srcBmp.recycle()
        } else {
            // Crisp Swiss-industrial monogram fallback
            val glyph = app.name.firstOrNull()?.uppercaseChar()?.toString() ?: "L"
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F4F6FA")
                textSize = 96f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val fm = textPaint.fontMetrics
            val cy = size * 0.5f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(glyph, size * 0.5f, cy, textPaint)
        }

        // Subtle signature Kestrel vermilion status dot at bottom-right of safe zone (identifies Linux app)
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF4E2A")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size * 0.72f, size * 0.72f, 11f, dotPaint)
        return bmp
    }

    fun pinAppToAndroidHomeScreen(context: Context, app: LinuxDesktopApp): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
        val launchIntent = Intent(context, DesktopActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(DesktopActivity.EXTRA_LAUNCH_CMD, app.execCmd)
            putExtra(DesktopActivity.EXTRA_LAUNCH_LABEL, app.name)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val adaptiveIcon = IconCompat.createWithAdaptiveBitmap(buildAdaptiveShortcutBitmap(app))
        val shortcut = ShortcutInfoCompat.Builder(context, "kestrel_app_${app.id}")
            .setShortLabel(app.name.take(18))
            .setLongLabel("${app.name} · Kestrel Linux")
            .setIcon(adaptiveIcon)
            .setIntent(launchIntent)
            .build()
        return ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
    }
}
