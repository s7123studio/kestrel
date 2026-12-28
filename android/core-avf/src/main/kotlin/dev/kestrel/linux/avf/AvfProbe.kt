package dev.kestrel.linux.avf

import android.content.Context
import android.content.pm.PackageManager
import java.io.File

data class AvfCapabilityStatus(
    val hwSupported: Boolean,
    val managePermissionGranted: Boolean,
    val customVmPermissionGranted: Boolean,
    val virtioGpuLikelyAvailable: Boolean,
    val detail: String,
)

/**
 * Probes Android 15/16 Android Virtualization Framework (AVF / pKVM / crosvm) readiness.
 * Verifies actual hypervisor properties & /dev/kvm rather than merely checking the APEX stub,
 * because many Android 15/16 OEM builds ship `/apex/com.android.virt` with EL2/pKVM locked off.
 */
object AvfProbe {
    private const val PERM_MANAGE_VM = "android.permission.MANAGE_VIRTUAL_MACHINE"
    private const val PERM_CUSTOM_VM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"

    private fun readSystemProp(key: String): String {
        return runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, "") as? String).orEmpty().trim()
        }.getOrDefault("")
    }

    fun probe(context: Context): AvfCapabilityStatus {
        val kvmExists = File("/dev/kvm").exists()
        val crosvmExists = File("/apex/com.android.virt/bin/crosvm").exists()
        val hypervisorVer = readSystemProp("ro.boot.hypervisor.version")
        val vmSupported = readSystemProp("ro.boot.hypervisor.vm.supported") == "1" ||
            readSystemProp("ro.boot.hypervisor.vm.supported").equals("true", ignoreCase = true)
        val protectedVmSupported = readSystemProp("ro.boot.hypervisor.protected_vm.supported") == "1" ||
            readSystemProp("ro.boot.hypervisor.protected_vm.supported").equals("true", ignoreCase = true)

        val hwSupported = kvmExists || vmSupported || protectedVmSupported || hypervisorVer.isNotEmpty()
        val manageGranted = context.checkSelfPermission(PERM_MANAGE_VM) == PackageManager.PERMISSION_GRANTED
        val customGranted = context.checkSelfPermission(PERM_CUSTOM_VM) == PackageManager.PERMISSION_GRANTED
        val virtioGpu = hwSupported && crosvmExists

        val detail = when {
            hwSupported && manageGranted && customGranted -> "AVF/pKVM ($hypervisorVer) full permissions granted"
            hwSupported -> "AVF/pKVM hardware detected ($hypervisorVer); awaiting ADB/Shizuku VM permission grant"
            else -> "OEM kernel locks EL2/pKVM (no /dev/kvm or hypervisor); Tier 2 GPU-accelerated fallback active"
        }

        return AvfCapabilityStatus(
            hwSupported = hwSupported,
            managePermissionGranted = manageGranted,
            customVmPermissionGranted = customGranted,
            virtioGpuLikelyAvailable = virtioGpu,
            detail = detail,
        )
    }
}
