package dev.kestrel.linux.ui

import dev.kestrel.linux.bridge.BackendTier
import dev.kestrel.linux.bridge.DiagnosticCheck
import dev.kestrel.linux.bridge.DoctorReport
import dev.kestrel.linux.bridge.ReadinessGrade
import java.util.Locale

/**
 * Localizes Hardware Doctor diagnostics returned from Rust core into Simplified Chinese
 * when the device locale is Chinese, while keeping English verbatim for non-zh locales.
 */
object DoctorLocalizer {
    fun isChinese(): Boolean = Locale.getDefault().language.startsWith("zh", ignoreCase = true)

    fun tierLabel(tier: BackendTier): String = if (isChinese()) {
        when (tier) {
            BackendTier.AvfFull -> "AVF 硬件虚拟化"
            BackendTier.RootNativeContainer -> "Root 原生容器"
            BackendTier.UserspaceFallback -> "用户态容器"
            BackendTier.Unknown -> "未知模式"
        }
    } else {
        tier.name
    }

    fun localizeReport(report: DoctorReport): DoctorReport {
        if (!isChinese()) return report
        val localizedChecks = report.checks.map { localizeCheck(it) }
        val localizedSummary = when (report.grade) {
            ReadinessGrade.Blocked -> "设备架构不兼容或剩余存储不足（建议至少预留 6GB 空间）。"
            ReadinessGrade.S -> when (report.recommendedTier) {
                BackendTier.AvfFull -> "AVF (pKVM) 虚拟化已就绪，支持独立 Linux 内核、systemd 与 Docker。"
                else -> "Root 原生容器已就绪，支持 OverlayFS 快照与底层性能调度。"
            }
            ReadinessGrade.A -> "用户态环境已就绪，后台进程限制已解除，支持 GPU 加速与 KDE Plasma 6。"
            ReadinessGrade.B -> "用户态环境可用（Adreno Turnip 硬件加速已就绪），建议完成无线调试或 Shizuku 配对以解除后台进程限制。"
        }
        return report.copy(checks = localizedChecks, summary = localizedSummary)
    }

    private fun localizeCheck(check: DiagnosticCheck): DiagnosticCheck {
        val (title, detail) = when (check.id) {
            "abi_api" -> "ARM64 与系统版本" to check.detail
                .replace("Kernel", "内核")
            "page_size" -> "16KB 内存页兼容" to check.detail
                .replace("kernel pages (Kestrel binaries natively 16KB-aligned)", "内存页（原生组件已完成 16KB 对齐）")
            "avf_pkvm" -> "AVF / pKVM 硬件虚拟化" to when {
                check.detail.contains("does not expose") -> "当前系统未开放 EL2/pKVM，将使用用户态容器运行。"
                check.detail.contains("not yet granted") -> "硬件支持 AVF，通过无线 ADB 或 Shizuku 授权后即可启用。"
                else -> "pKVM + crosvm 硬件虚拟化已就绪。"
            }
            "root_ns" -> "Root 权限（可选）" to if (check.detail.contains("Not rooted")) {
                "当前未 Root，默认以 ADB 免刷机模式运行，核心功能均可用。"
            } else {
                "已获取 Root，可使用原生容器、绑核调度与充电保护。"
            }
            "adb_shizuku" -> "无线调试 / Shizuku" to when {
                check.detail.contains("Not activated") -> "尚未配对，通过无线调试或 Shizuku 授权后可免电脑解除系统限制。"
                check.detail.contains("Shizuku") && check.detail.contains("Connected") -> "已通过 Shizuku 连接。"
                check.detail.contains("Wireless Debugging") -> "已通过无线调试连接。"
                else -> check.detail
            }
            "phantom_process_killer" -> "后台子进程限制（PPK）" to when {
                check.detail.contains("Disabled") -> "已解除限制（max_phantom_processes 无上限）。"
                check.detail.contains("Bypassed") -> "AVF 虚拟机模式下不受 PPK 限制。"
                else -> "系统 PPK 处于开启状态，建议修复以防止桌面进程被意外终止。"
            }
            "gpu_vulkan" -> "GPU 硬件加速" to check.detail
                .replace("Mesa Turnip + Zink", "Mesa Turnip Vulkan + Zink")
                .replace("VirtIO-GPU / gfxstream", "VirtIO-GPU / gfxstream")
            "ram_storage" -> "内存与存储空间" to check.detail
                .replace("free storage", "可用存储")
                .replace("KDE Plasma 6 recommends >= 8GB RAM, >= 6GB free", "KDE Plasma 6 建议至少 8GB 内存与 6GB 可用空间")
            "battery_opt" -> "电池优化白名单" to if (check.detail.contains("Exempted")) {
                "已加入电池优化白名单。"
            } else {
                "未关闭电池优化，长时间后台运行时建议加入白名单以防断连。"
            }
            else -> check.title to check.detail
        }
        return check.copy(title = title, detail = detail)
    }
}
