package dev.kestrel.linux.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AdbServiceEndpoint(
    val host: String,
    val port: Int,
    val serviceType: String,
)

enum class PrivilegeChannel {
    None,
    Shizuku,
    WirelessAdb,
    Root,
}

/**
 * Discovers Android 11–16 Wireless Debugging mDNS services (`_adb-tls-pairing._tcp` &
 * `_adb-tls-connect._tcp`) and prepares the exact shell commands required for zero-PC onboarding:
 * 1. Disable Phantom Process Killer
 * 2. Grant AVF permissions where permitted by OEM policy
 * 3. Bootstrap `kestrel-hostd` helper daemon
 */
class WirelessAdbManager(private val context: Context) {
    companion object {
        const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_CONNECT = "_adb-tls-connect._tcp."

        val PPK_DISABLE_COMMANDS = listOf(
            "device_config set_sync_disabled_for_tests persistent",
            "device_config put activity_manager max_phantom_processes 2147483647",
            "settings put global settings_enable_monitor_phantom_procs false",
        )

        fun avfGrantCommands(packageName: String): List<String> = listOf(
            "pm grant $packageName android.permission.MANAGE_VIRTUAL_MACHINE",
            "pm grant $packageName android.permission.USE_CUSTOM_VIRTUAL_MACHINE",
        )
    }

    private val _pairingEndpoint = MutableStateFlow<AdbServiceEndpoint?>(null)
    val pairingEndpoint: StateFlow<AdbServiceEndpoint?> = _pairingEndpoint.asStateFlow()

    private val _connectEndpoint = MutableStateFlow<AdbServiceEndpoint?>(null)
    val connectEndpoint: StateFlow<AdbServiceEndpoint?> = _connectEndpoint.asStateFlow()

    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        stopDiscovery()

        pairingListener = createListener(nsd, SERVICE_PAIRING) { _pairingEndpoint.value = it }
        connectListener = createListener(nsd, SERVICE_CONNECT) { _connectEndpoint.value = it }

        runCatching { nsd.discoverServices(SERVICE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingListener) }
        runCatching { nsd.discoverServices(SERVICE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectListener) }
    }

    fun stopDiscovery() {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        pairingListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        connectListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        pairingListener = null
        connectListener = null
    }

    fun detectShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
    }

    private fun createListener(
        nsd: NsdManager,
        serviceType: String,
        onResolved: (AdbServiceEndpoint) -> Unit,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String?) {}
        override fun onDiscoveryStopped(serviceType: String?) {}
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
        override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host?.hostAddress ?: "127.0.0.1"
                    onResolved(AdbServiceEndpoint(host, info.port, serviceType))
                }
            })
        }
    }
}
