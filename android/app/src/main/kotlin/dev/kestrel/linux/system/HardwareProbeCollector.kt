package dev.kestrel.linux.system

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import dev.kestrel.linux.MainActivity
import dev.kestrel.linux.adb.WirelessAdbManager
import dev.kestrel.linux.avf.AvfProbe
import dev.kestrel.linux.bridge.HardwareProbeInput
import java.io.File

object HardwareProbeCollector {
    fun collect(context: Context): HardwareProbeInput {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val statFs = StatFs(context.filesDir.absolutePath)
        val freeStorageMb = (statFs.availableBlocksLong * statFs.blockSizeLong) / (1024L * 1024L)
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE).toInt() }.getOrDefault(16384)

        val avf = AvfProbe.probe(context)
        val adbMgr = WirelessAdbManager(context)
        val hasRoot = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/ksu/bin/su")
            .any { File(it).exists() }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryIgnored = pm.isIgnoringBatteryOptimizations(context.packageName)

        val hasKgslAdreno = File("/dev/kgsl-3d0").let { it.exists() && it.canRead() }
        val hasMaliGpu = File("/dev/mali0").exists()
        val gpuRenderer = when {
            hasKgslAdreno -> "Qualcomm Adreno (KGSL / Turnip-ready)"
            hasMaliGpu -> "ARM Mali / Immortalis (PanVK)"
            else -> Build.HARDWARE
        }
        val ppkMonitorDisabled = runCatching {
            Settings.Global.getInt(context.contentResolver, "settings_enable_monitor_phantom_procs", 1) == 0
        }.getOrDefault(false)
        val adbPaired = runCatching {
            dev.kestrel.linux.KestrelApp.instance.prefs.wirelessAdbPaired ||
                File(context.filesDir, "instances/default/home/.android/adbkey").exists()
        }.getOrDefault(false)

        return HardwareProbeInput(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidSdk = Build.VERSION.SDK_INT,
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
            kernelRelease = System.getProperty("os.version") ?: "6.12-android",
            pageSizeBytes = pageSize,
            totalRamMb = memInfo.totalMem / (1024L * 1024L),
            freeStorageMb = freeStorageMb,
            hasAdbWireless = adbPaired || ppkMonitorDisabled,
            hasShizuku = adbMgr.detectShizukuInstalled(),
            hasRoot = hasRoot,
            avfSupportedHw = avf.hwSupported,
            avfCustomVmPermitted = avf.managePermissionGranted && avf.customVmPermissionGranted,
            virtioGpuAvailable = avf.virtioGpuLikelyAvailable,
            gpuRenderer = gpuRenderer,
            vulkanVersion = "1.3+",
            phantomProcessKillerDisabled = ppkMonitorDisabled,
            batteryOptimizationIgnored = batteryIgnored,
        )
    }

    /**
     * Pins a Linux desktop application or shell command directly onto the Android Home Screen.
     */
    fun pinLinuxCommandShortcut(context: Context, id: String, label: String, command: String): Boolean {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return false
        if (!sm.isRequestPinShortcutSupported) return false
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra("kestrel_exec_command", command)
        }
        val shortcut = ShortcutInfo.Builder(context, "kestrel_$id")
            .setShortLabel(label)
            .setLongLabel("Kestrel: $label")
            .setIcon(Icon.createWithResource(context, android.R.drawable.ic_media_play))
            .setIntent(intent)
            .build()
        return sm.requestPinShortcut(shortcut, null)
    }
}
