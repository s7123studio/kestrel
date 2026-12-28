package dev.kestrel.linux.bridge

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class BackendTier {
    Unknown,
    AvfFull,
    UserspaceFallback,
    RootNativeContainer,
}

@Serializable
enum class CheckSeverity {
    Pass,
    Warning,
    Fail,
    Info,
}

@Serializable
enum class ReadinessGrade {
    S,
    A,
    B,
    Blocked,
}

@Serializable
data class DiagnosticCheck(
    val id: String,
    val title: String,
    val severity: CheckSeverity,
    val detail: String,
    @SerialName("auto_fix_action") val autoFixAction: String? = null,
)

@Serializable
data class HardwareProbeInput(
    @SerialName("device_model") val deviceModel: String,
    @SerialName("android_sdk") val androidSdk: Int,
    val abi: String,
    @SerialName("kernel_release") val kernelRelease: String,
    @SerialName("page_size_bytes") val pageSizeBytes: Int,
    @SerialName("total_ram_mb") val totalRamMb: Long,
    @SerialName("free_storage_mb") val freeStorageMb: Long,
    @SerialName("has_adb_wireless") val hasAdbWireless: Boolean,
    @SerialName("has_shizuku") val hasShizuku: Boolean,
    @SerialName("has_root") val hasRoot: Boolean,
    @SerialName("avf_supported_hw") val avfSupportedHw: Boolean,
    @SerialName("avf_custom_vm_permitted") val avfCustomVmPermitted: Boolean,
    @SerialName("virtio_gpu_available") val virtioGpuAvailable: Boolean,
    @SerialName("gpu_renderer") val gpuRenderer: String,
    @SerialName("vulkan_version") val vulkanVersion: String,
    @SerialName("phantom_process_killer_disabled") val phantomProcessKillerDisabled: Boolean,
    @SerialName("battery_optimization_ignored") val batteryOptimizationIgnored: Boolean,
)

@Serializable
data class DoctorReport(
    val grade: ReadinessGrade,
    @SerialName("recommended_tier") val recommendedTier: BackendTier,
    @SerialName("available_tiers") val availableTiers: List<BackendTier>,
    val checks: List<DiagnosticCheck>,
    val summary: String,
)

@Serializable
data class TerminalSnapshot(
    val cols: Int,
    val rows: Int,
    @SerialName("cursor_col") val cursorCol: Int,
    @SerialName("cursor_row") val cursorRow: Int,
    @SerialName("alt_screen") val altScreen: Boolean,
    val title: String,
    @SerialName("dirty_rows") val dirtyRows: List<Int>,
    val lines: List<String>,
)

@Serializable
data class SnapshotItem(
    val id: String,
    val name: String,
    val createdAt: String,
    val sizeMb: Long,
    val note: String,
)

@Serializable
data class UsbAttachedDevice(
    val busId: String,
    val vendorId: Int,
    val productId: Int,
    val name: String,
    val transportMode: String,
    val attached: Boolean,
)

@Serializable
data class CpuCoreMetric(
    @SerialName("core_id") val coreId: Int = 0,
    @SerialName("utilization_pct") val utilizationPct: Float = 0f,
    @SerialName("current_khz") val currentKhz: Int = 0,
    @SerialName("max_khz") val maxKhz: Int = 0,
    val cluster: String = "little",
)

@Serializable
data class ThermalZoneMetric(
    val name: String = "",
    @SerialName("temp_celsius") val tempCelsius: Float = 0f,
)

@Serializable
data class LiveSystemMetrics(
    @SerialName("cpu_cores") val cpuCores: List<CpuCoreMetric> = emptyList(),
    @SerialName("gpu_utilization_pct") val gpuUtilizationPct: Float = 0f,
    @SerialName("mem_total_bytes") val memTotalBytes: Long = 0L,
    @SerialName("mem_used_bytes") val memUsedBytes: Long = 0L,
    @SerialName("swap_total_bytes") val swapTotalBytes: Long = 0L,
    @SerialName("swap_used_bytes") val swapUsedBytes: Long = 0L,
    val thermals: List<ThermalZoneMetric> = emptyList(),
)
