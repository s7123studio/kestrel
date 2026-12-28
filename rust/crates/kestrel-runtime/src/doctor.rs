use kestrel_proto::BackendTier;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CheckSeverity {
    Pass,
    Warning,
    Fail,
    Info,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ReadinessGrade {
    /// Full AVF (pKVM + VirtIO-GPU) or Root Native Container + 16KB compliant + no PPK
    S,
    /// Full Userspace + Turnip/Vulkan + PPK bypassed + ADB/Shizuku active
    A,
    /// Functional Userspace fallback with warnings (e.g. PPK enabled or software GL)
    B,
    /// Blocked until onboarding step is completed (e.g. insufficient storage or ABI mismatch)
    Blocked,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagnosticCheck {
    pub id: String,
    pub title: String,
    pub severity: CheckSeverity,
    pub detail: String,
    pub auto_fix_action: Option<String>,
}

/// Raw hardware and Android environment telemetry gathered by Kotlin / JNI / hostd.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HardwareProbeInput {
    pub device_model: String,
    pub android_sdk: u32,
    pub abi: String,
    pub kernel_release: String,
    pub page_size_bytes: u32,
    pub total_ram_mb: u64,
    pub free_storage_mb: u64,
    pub has_adb_wireless: bool,
    pub has_shizuku: bool,
    pub has_root: bool,
    pub avf_supported_hw: bool,
    pub avf_custom_vm_permitted: bool,
    pub virtio_gpu_available: bool,
    pub gpu_renderer: String,
    pub vulkan_version: String,
    pub phantom_process_killer_disabled: bool,
    pub battery_optimization_ignored: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DoctorReport {
    pub grade: ReadinessGrade,
    pub recommended_tier: BackendTier,
    pub available_tiers: Vec<BackendTier>,
    pub checks: Vec<DiagnosticCheck>,
    pub summary: String,
}

impl DoctorReport {
    pub fn evaluate(input: &HardwareProbeInput) -> Self {
        let mut checks = Vec::new();
        let mut available_tiers = Vec::new();

        // 1. ABI & Android API check
        let abi_ok = input.abi == "arm64-v8a" || input.abi == "aarch64";
        checks.push(DiagnosticCheck {
            id: "abi_api".into(),
            title: "ARM64 & Android 15/16 Platform".into(),
            severity: if abi_ok && input.android_sdk >= 35 {
                CheckSeverity::Pass
            } else if abi_ok && input.android_sdk >= 34 {
                CheckSeverity::Warning
            } else {
                CheckSeverity::Fail
            },
            detail: format!(
                "{} · Android API {} · Kernel {}",
                input.abi, input.android_sdk, input.kernel_release
            ),
            auto_fix_action: None,
        });

        // 2. 16KB Page Size detection
        let page_kb = input.page_size_bytes / 1024;
        checks.push(DiagnosticCheck {
            id: "page_size".into(),
            title: "Memory Page Size Alignment".into(),
            severity: if input.page_size_bytes == 16384 || input.page_size_bytes == 4096 {
                CheckSeverity::Pass
            } else {
                CheckSeverity::Warning
            },
            detail: format!(
                "{}KB kernel pages (Kestrel binaries natively 16KB-aligned)",
                page_kb
            ),
            auto_fix_action: None,
        });

        // 3. AVF / pKVM check
        let avf_ready = input.avf_supported_hw && input.avf_custom_vm_permitted;
        if avf_ready {
            available_tiers.push(BackendTier::AvfFull);
            checks.push(DiagnosticCheck {
                id: "avf_pkvm".into(),
                title: "AVF / pKVM Hardware Virtualization".into(),
                severity: CheckSeverity::Pass,
                detail: if input.virtio_gpu_available {
                    "pKVM + crosvm + VirtIO-GPU/gfxstream ready (Tier 1 Full Throttle)".into()
                } else {
                    "pKVM + crosvm ready (display via shared-memory bridge)".into()
                },
                auto_fix_action: None,
            });
        } else if input.avf_supported_hw {
            checks.push(DiagnosticCheck {
                id: "avf_pkvm".into(),
                title: "AVF / pKVM Hardware Virtualization".into(),
                severity: CheckSeverity::Warning,
                detail: "Hardware supports AVF, but VM permission not yet granted via ADB/Shizuku."
                    .into(),
                auto_fix_action: Some("grant_avf_via_adb".into()),
            });
        } else {
            checks.push(DiagnosticCheck {
                id: "avf_pkvm".into(),
                title: "AVF / pKVM Hardware Virtualization".into(),
                severity: CheckSeverity::Info,
                detail: "OEM kernel does not expose EL2/pKVM; auto-fallback active.".into(),
                auto_fix_action: None,
            });
        }

        // 4. Root Native Container check
        if input.has_root {
            available_tiers.push(BackendTier::RootNativeContainer);
            checks.push(DiagnosticCheck {
                id: "root_ns".into(),
                title: "Root Native Container & Hardware Tuning".into(),
                severity: CheckSeverity::Pass,
                detail: "Root granted: unlocks Tier 3 Namespaces/OverlayFS, big.LITTLE pinning, ZRAM & Charge Guard."
                    .into(),
                auto_fix_action: None,
            });
        } else {
            checks.push(DiagnosticCheck {
                id: "root_ns".into(),
                title: "Root Advanced Capabilities (Optional)".into(),
                severity: CheckSeverity::Info,
                detail: "Not rooted — ADB-first mode active; core workstation fully functional."
                    .into(),
                auto_fix_action: None,
            });
        }

        // Tier 2 userspace fallback is always available on ARM64
        if abi_ok {
            available_tiers.push(BackendTier::UserspaceFallback);
        }

        // 5. ADB / Shizuku onboarding check
        let priv_ready = input.has_adb_wireless || input.has_shizuku || input.has_root;
        checks.push(DiagnosticCheck {
            id: "adb_shizuku".into(),
            title: "Wireless ADB / Shizuku Bridge".into(),
            severity: if priv_ready {
                CheckSeverity::Pass
            } else {
                CheckSeverity::Warning
            },
            detail: if input.has_shizuku {
                "Connected via Shizuku Binder API".into()
            } else if input.has_adb_wireless {
                "Connected via built-in Wireless Debugging TLS".into()
            } else if input.has_root {
                "Elevated via Root".into()
            } else {
                "Not activated yet — pair Wireless Debugging (6-digit code) or start Shizuku."
                    .into()
            },
            auto_fix_action: if priv_ready {
                None
            } else {
                Some("open_wireless_adb_wizard".into())
            },
        });

        // 6. Phantom Process Killer check
        checks.push(DiagnosticCheck {
            id: "phantom_process_killer".into(),
            title: "Phantom Process Killer (PPK) Guard".into(),
            severity: if input.phantom_process_killer_disabled || avf_ready {
                CheckSeverity::Pass
            } else {
                CheckSeverity::Warning
            },
            detail: if input.phantom_process_killer_disabled {
                "Disabled (max_phantom_processes unlimited)".into()
            } else if avf_ready {
                "Bypassed inherently by AVF VM isolation".into()
            } else {
                "Android PPK active — may kill KDE Plasma 6 background processes.".into()
            },
            auto_fix_action: if input.phantom_process_killer_disabled || avf_ready {
                None
            } else {
                Some("disable_phantom_process_killer".into())
            },
        });

        // 7. GPU / Turnip / Vulkan capability
        let is_adreno = input.gpu_renderer.to_ascii_lowercase().contains("adreno");
        checks.push(DiagnosticCheck {
            id: "gpu_vulkan".into(),
            title: "GPU & Hardware Acceleration".into(),
            severity: if !input.vulkan_version.is_empty() {
                CheckSeverity::Pass
            } else {
                CheckSeverity::Warning
            },
            detail: format!(
                "{} · Vulkan {} ({})",
                input.gpu_renderer,
                if input.vulkan_version.is_empty() {
                    "unavailable"
                } else {
                    &input.vulkan_version
                },
                if avf_ready && input.virtio_gpu_available {
                    "VirtIO-GPU / gfxstream"
                } else if is_adreno {
                    "Mesa Turnip + Zink"
                } else {
                    "VirGL / Zink"
                }
            ),
            auto_fix_action: None,
        });

        // 8. RAM & Storage check (KDE Plasma 6 needs ~5GB free storage, 8GB+ RAM recommended)
        let storage_ok = input.free_storage_mb >= 6144;
        checks.push(DiagnosticCheck {
            id: "ram_storage".into(),
            title: "Memory & Storage Headroom".into(),
            severity: if storage_ok && input.total_ram_mb >= 8192 {
                CheckSeverity::Pass
            } else if storage_ok {
                CheckSeverity::Warning
            } else {
                CheckSeverity::Fail
            },
            detail: format!(
                "{:.1} GB RAM · {:.1} GB free storage (KDE Plasma 6 recommends >= 8GB RAM, >= 6GB free)",
                input.total_ram_mb as f64 / 1024.0,
                input.free_storage_mb as f64 / 1024.0
            ),
            auto_fix_action: None,
        });

        // 9. Battery optimization check
        checks.push(DiagnosticCheck {
            id: "battery_opt".into(),
            title: "Foreground Service & Doze Exemption".into(),
            severity: if input.battery_optimization_ignored {
                CheckSeverity::Pass
            } else {
                CheckSeverity::Warning
            },
            detail: if input.battery_optimization_ignored {
                "Exempted from aggressive Doze kills (Smart Freeze controls battery cleanly)".into()
            } else {
                "Battery optimization enabled — Headless Pocket Server may drop SSH.".into()
            },
            auto_fix_action: if input.battery_optimization_ignored {
                None
            } else {
                Some("request_ignore_battery_opt".into())
            },
        });

        // Determine recommended tier
        let recommended_tier = if avf_ready {
            BackendTier::AvfFull
        } else if input.has_root {
            BackendTier::RootNativeContainer
        } else if abi_ok {
            BackendTier::UserspaceFallback
        } else {
            BackendTier::Unknown
        };

        let grade = if !abi_ok || !storage_ok {
            ReadinessGrade::Blocked
        } else if avf_ready || input.has_root {
            ReadinessGrade::S
        } else if priv_ready && input.phantom_process_killer_disabled {
            ReadinessGrade::A
        } else {
            ReadinessGrade::B
        };

        let summary = match (grade, recommended_tier) {
            (ReadinessGrade::Blocked, _) => {
                "Device blocked by ABI or insufficient storage (< 6GB free).".into()
            }
            (ReadinessGrade::S, BackendTier::AvfFull) => {
                "Tier 1 Full-Throttle AVF (pKVM) ready — native kernel, systemd, Docker & KDE Plasma 6 unlocked.".into()
            }
            (ReadinessGrade::S, BackendTier::RootNativeContainer) => {
                "Tier 3 Root Native Container ready — near-100% host performance, OverlayFS snapshots & hardware tuning unlocked.".into()
            }
            (ReadinessGrade::A, _) => {
                "Tier 2 ADB-Tuned Userspace ready — PPK bypassed, GPU acceleration & KDE Plasma 6 Wayland ready.".into()
            }
            _ => {
                "Tier 2 Userspace available — complete Wireless ADB/Shizuku onboarding to bypass Phantom Process Killer.".into()
            }
        };

        Self {
            grade,
            recommended_tier,
            available_tiers,
            checks,
            summary,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn grades_pixel_avf_device_as_s_tier() {
        let report = DoctorReport::evaluate(&HardwareProbeInput {
            device_model: "Pixel 10 Pro".into(),
            android_sdk: 36,
            abi: "arm64-v8a".into(),
            kernel_release: "6.12.23-android16".into(),
            page_size_bytes: 16384,
            total_ram_mb: 16384,
            free_storage_mb: 48000,
            has_adb_wireless: true,
            has_shizuku: false,
            has_root: false,
            avf_supported_hw: true,
            avf_custom_vm_permitted: true,
            virtio_gpu_available: true,
            gpu_renderer: "Immortalis-G925".into(),
            vulkan_version: "1.4.300".into(),
            phantom_process_killer_disabled: false,
            battery_optimization_ignored: true,
        });
        assert_eq!(report.grade, ReadinessGrade::S);
        assert_eq!(report.recommended_tier, BackendTier::AvfFull);
    }

    #[test]
    fn falls_back_gracefully_on_oem_without_avf() {
        let report = DoctorReport::evaluate(&HardwareProbeInput {
            device_model: "Xiaomi 16 Ultra".into(),
            android_sdk: 35,
            abi: "arm64-v8a".into(),
            kernel_release: "6.6.50-android15".into(),
            page_size_bytes: 16384,
            total_ram_mb: 16384,
            free_storage_mb: 32000,
            has_adb_wireless: true,
            has_shizuku: true,
            has_root: false,
            avf_supported_hw: false,
            avf_custom_vm_permitted: false,
            virtio_gpu_available: false,
            gpu_renderer: "Adreno (TM) 830".into(),
            vulkan_version: "1.3.290".into(),
            phantom_process_killer_disabled: true,
            battery_optimization_ignored: true,
        });
        assert_eq!(report.grade, ReadinessGrade::A);
        assert_eq!(report.recommended_tier, BackendTier::UserspaceFallback);
    }
}
