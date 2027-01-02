package dev.kestrel.linux.system

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistent user preferences for Kestrel OS & Workstation UX.
 */
class KestrelPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("kestrel_prefs", Context.MODE_PRIVATE)

    val isTabletDevice: Boolean
        get() = appContext.resources.configuration.smallestScreenWidthDp >= 600

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean("onboarding_completed", false)
        set(value) = prefs.edit().putBoolean("onboarding_completed", value).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", true)
        set(value) = prefs.edit().putBoolean("keep_screen_on", value).apply()

    /** Holds PARTIAL_WAKE_LOCK + WiFiLock while container is running so screen-off/background tasks keep executing. */
    var backgroundKeepAlive: Boolean
        get() = prefs.getBoolean("background_keep_alive", false)
        set(value) = prefs.edit().putBoolean("background_keep_alive", value).apply()

    var naturalScroll: Boolean
        get() = prefs.getBoolean("natural_scroll", true)
        set(value) = prefs.edit().putBoolean("natural_scroll", value).apply()

    var touchpadSensitivity: Float
        get() = prefs.getFloat("touchpad_sensitivity", 1.25f).coerceIn(0.5f, 3.0f)
        set(value) = prefs.edit().putFloat("touchpad_sensitivity", value.coerceIn(0.5f, 3.0f)).apply()

    var avoidCutout: Boolean
        get() = prefs.getBoolean("avoid_cutout", false)
        set(value) = prefs.edit().putBoolean("avoid_cutout", value).apply()

    var desktopScale: Float
        get() = prefs.getFloat("desktop_scale", if (isTabletDevice) 1.0f else 1.25f).coerceIn(1.0f, 1.75f)
        set(value) = prefs.edit().putFloat("desktop_scale", value.coerceIn(1.0f, 1.75f)).apply()

    /** Container execution engine: "auto" (Root Chroot if verified else PRoot), "proot", or "chroot". */
    var runtimeBackend: String
        get() = prefs.getString("runtime_backend", "auto") ?: "auto"
        set(value) = prefs.edit().putString("runtime_backend", value).apply()

    /** GPU acceleration mode: "auto", "turnip", "panvk", or "software". */
    var gpuMode: String
        get() = prefs.getString("gpu_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("gpu_mode", value).apply()

    var desktopPortrait: Boolean
        get() = prefs.getBoolean("desktop_portrait", false)
        set(value) = prefs.edit().putBoolean("desktop_portrait", value).apply()

    var terminalFontSizeSp: Float
        get() = prefs.getFloat("terminal_font_size_sp", 12.5f).coerceIn(8.5f, 24f)
        set(value) = prefs.edit().putFloat("terminal_font_size_sp", value.coerceIn(8.5f, 24f)).apply()

    var aptMirror: String
        get() {
            val saved = prefs.getString("apt_mirror", null)
            if (!saved.isNullOrBlank()) return saved
            val tz = java.util.TimeZone.getDefault().id
            val isChina = tz in setOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "Asia/Urumqi", "PRC")
            return if (isChina) "auto" else "debian"
        }
        set(value) = prefs.edit().putString("apt_mirror", value).apply()

    var sshdEnabled: Boolean
        get() = prefs.getBoolean("sshd_enabled", false)
        set(value) = prefs.edit().putBoolean("sshd_enabled", value).apply()

    var wirelessAdbPaired: Boolean
        get() = prefs.getBoolean("wireless_adb_paired", false)
        set(value) = prefs.edit().putBoolean("wireless_adb_paired", value).apply()

    var compatReportPrompted: Boolean
        get() = prefs.getBoolean("compat_report_prompted", false)
        set(value) = prefs.edit().putBoolean("compat_report_prompted", value).apply()

    var compatApiEndpoint: String
        get() = prefs.getString("compat_api_endpoint", "https://kestrel.s7123.xyz/api/compat")
            ?: "https://kestrel.s7123.xyz/api/compat"
        set(value) = prefs.edit().putString("compat_api_endpoint", value).apply()

    /** Anonymous random token per app install (zero hardware ID) for per-version vote deduplication only. */
    val installAnonToken: String
        get() {
            val existing = prefs.getString("install_anon_token", null)
            if (!existing.isNullOrBlank()) return existing
            val created = java.util.UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString("install_anon_token", created).apply()
            return created
        }
}
