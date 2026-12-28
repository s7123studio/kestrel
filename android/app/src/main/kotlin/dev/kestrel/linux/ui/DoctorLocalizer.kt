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
            BackendTier.AvfFull -> "Tier 1 · AVF 满血虚拟化"
            BackendTier.RootNativeContainer -> "Tier 3 · Root 原生容器"
            BackendTier.UserspaceFallback -> "Tier 2 · ADB 用户态引擎"
            BackendTier.Unknown -> "未知引擎"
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
                BackendTier.AvfFull -> "Tier 1 满血 AVF (pKVM) 已就绪 — 原生 Linux 内核、systemd、Docker 与 KDE Plasma 6 全量解锁。"
                else -> "Tier 3 Root 原生容器已就绪 — 接近 100% 宿主机性能，解锁 OverlayFS 快照与硬件级调度。"
            }
            ReadinessGrade.A -> "Tier 2 ADB 调优用户态已就绪 — 已绕过幻影进程杀手，支持 GPU 硬件加速与 KDE Plasma 6。"
            ReadinessGrade.B -> "Tier 2 用户态可用（Adreno Turnip 硬件加速就绪）— 完成无线调试 / Shizuku 激活后即可解除后台进程限制。"
        }
        return report.copy(checks = localizedChecks, summary = localizedSummary)
    }

    private fun localizeCheck(check: DiagnosticCheck): DiagnosticCheck {
        val (title, detail) = when (check.id) {
            "abi_api" -> "ARM64 与 Android 15/16 平台" to check.detail
                .replace("Kernel", "内核")
            "page_size" -> "16KB 内存页对齐兼容" to check.detail
                .replace("kernel pages (Kestrel binaries natively 16KB-aligned)", "内核内存页（Kestrel 原生二进制已严格 16KB 对齐）")
            "avf_pkvm" -> "AVF / pKVM 硬件虚拟化" to when {
                check.detail.contains("does not expose") -> "厂商内核未开放 EL2/pKVM，已自动启用 Tier 2 高性能兜底引擎。"
                check.detail.contains("not yet granted") -> "硬件支持 AVF，请通过无线 ADB / Shizuku 授予虚拟机权限。"
                else -> "pKVM + crosvm 硬件虚拟化已就绪（Tier 1 满血模式）。"
            }
            "root_ns" -> "Root 进阶内核能力（可选）" to if (check.detail.contains("Not rooted")) {
                "当前未 Root — 保持 ADB 优先免刷机模式，核心工作站功能完整可用。"
            } else {
                "已获取 Root：解锁 Tier 3 原生容器、大小核绑核、ZRAM 与充电保护。"
            }
            "adb_shizuku" -> "无线调试 ADB / Shizuku 通道" to when {
                check.detail.contains("Not activated") -> "尚未激活 — 输入 6 位无线调试配对码或启动 Shizuku 即可免电脑激活。"
                check.detail.contains("Shizuku") && check.detail.contains("Connected") -> "已通过 Shizuku Binder API 高速接入。"
                check.detail.contains("Wireless Debugging") -> "已通过内置无线调试 TLS 通道激活。"
                else -> check.detail
            }
            "phantom_process_killer" -> "幻影进程杀手（PPK）防护" to when {
                check.detail.contains("Disabled") -> "已解除限制（max_phantom_processes 无上限）。"
                check.detail.contains("Bypassed") -> "AVF 虚拟机隔离模式下天然免受 PPK 影响。"
                else -> "检测到 Android PPK 监控处于开启状态，建议一键修复以防止桌面进程被杀。"
            }
            "gpu_vulkan" -> "GPU 与图形硬件加速" to check.detail
                .replace("Mesa Turnip + Zink", "Mesa Turnip Vulkan + Zink 硬件加速")
                .replace("VirtIO-GPU / gfxstream", "VirtIO-GPU / gfxstream 原生直通")
            "ram_storage" -> "内存与存储空间余量" to check.detail
                .replace("free storage", "可用存储")
                .replace("KDE Plasma 6 recommends >= 8GB RAM, >= 6GB free", "KDE Plasma 6 建议 >= 8GB 内存、>= 6GB 可用空间")
            "battery_opt" -> "前台保活与 Doze 休眠白名单" to if (check.detail.contains("Exempted")) {
                "已加入电池优化白名单（由 Smart Freeze 精准控制后台零耗电）。"
            } else {
                "未关闭电池优化 — 长时间挂机口袋服务器时建议加入白名单防断连。"
            }
            else -> check.title to check.detail
        }
        return check.copy(title = title, detail = detail)
    }
}
