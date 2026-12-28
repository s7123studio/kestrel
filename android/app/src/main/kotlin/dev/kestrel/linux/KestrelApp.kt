package dev.kestrel.linux

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import dev.kestrel.linux.runtime.KestrelContainerRuntime
import dev.kestrel.linux.runtime.PerformanceProfile
import dev.kestrel.linux.system.KestrelHostEventBridge
import dev.kestrel.linux.system.KestrelPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.TimeZone

/**
 * Application-scoped singleton hosting the persistent Linux runtime, guest↔host bridges,
 * and real-time Android hardware -> Linux sysfs (`/sys/class/power_supply/BAT0`) + D-Bus status sync.
 */
class KestrelApp : Application() {
    companion object {
        @Volatile
        lateinit var instance: KestrelApp
            private set
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var prefs: KestrelPreferences
        private set
    lateinit var containerRuntime: KestrelContainerRuntime
        private set
    lateinit var hostEventBridge: KestrelHostEventBridge
        private set

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            appScope.launch(Dispatchers.IO) { runCatching { writeHostStatusAndSysfs(intent) } }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = KestrelPreferences(this)
        containerRuntime = KestrelContainerRuntime(this, appScope)
        hostEventBridge = KestrelHostEventBridge(this, appScope)
        hostEventBridge.start()
        registerHardwareMonitors()
    }

    private fun registerHardwareMonitors() {
        runCatching {
            registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appScope.launch(Dispatchers.IO) { runCatching { writeHostStatusAndSysfs(null) } }
                }
                override fun onLost(network: Network) {
                    appScope.launch(Dispatchers.IO) { runCatching { writeHostStatusAndSysfs(null) } }
                }
            })
        }
        appScope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { writeHostStatusAndSysfs(null) }
                delay(20_000L)
            }
        }
    }

    fun writeHostStatusJson() {
        writeHostStatusAndSysfs(null)
    }

    private fun writeHostStatusAndSysfs(batteryIntent: Intent?) {
        val status = batteryIntent ?: registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val pct = if (level >= 0) (level * 100 / scale).coerceIn(0, 100) else 85
        val plugged = (status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val battState = status?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isFull = battState == BatteryManager.BATTERY_STATUS_FULL || (plugged && pct >= 100)
        val tempTenths = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
        val voltageMv = status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 4000) ?: 4000
        val tempC = tempTenths / 10.0

        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val netType = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "online"
        }
        val lanIp = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")

        val tz = TimeZone.getDefault().id
        val powerProfile = when (if (::containerRuntime.isInitialized) containerRuntime.performanceProfile.value else PerformanceProfile.BALANCED) {
            PerformanceProfile.ECO -> "power-saver"
            PerformanceProfile.BOOST -> "performance"
            PerformanceProfile.BALANCED -> "balanced"
        }
        val brightPct = ((KestrelHostEventBridge.requestedScreenBrightness.value ?: 0.78f) * 100f).toInt().coerceIn(5, 100)
        val runDir = File(filesDir, "kestrel-runtime/run").apply { mkdirs() }
        val json = """{"battery_pct":$pct,"charging":$plugged,"full":$isFull,"battery_temp_c":$tempC,"voltage_mv":$voltageMv,"net_type":"$netType","lan_ip":"$lanIp","timezone":"$tz","power_profile":"$powerProfile","brightness_pct":$brightPct,"updated_ms":${System.currentTimeMillis()}}"""
        File(runDir, "host_status.json").writeText(json)

        // Populate virtual Linux sysfs directory bound into `/sys/class/power_supply/BAT0`
        val batDir = File(runDir, "sys_battery").apply { mkdirs() }
        val sysStatus = when {
            isFull -> "Full"
            plugged -> "Charging"
            else -> "Discharging"
        }
        File(batDir, "capacity").writeText("$pct\n")
        File(batDir, "status").writeText("$sysStatus\n")
        File(batDir, "present").writeText("1\n")
        File(batDir, "type").writeText("Battery\n")
        File(batDir, "temp").writeText("$tempTenths\n")
        File(batDir, "voltage_now").writeText("${voltageMv * 1000}\n")
        File(batDir, "technology").writeText("Li-poly\n")
        File(batDir, "model_name").writeText("Kestrel Host Battery\n")
        File(batDir, "uevent").writeText(
            "POWER_SUPPLY_NAME=BAT0\nPOWER_SUPPLY_TYPE=Battery\nPOWER_SUPPLY_STATUS=$sysStatus\nPOWER_SUPPLY_PRESENT=1\nPOWER_SUPPLY_CAPACITY=$pct\nPOWER_SUPPLY_TEMP=$tempTenths\n",
        )
    }
}
