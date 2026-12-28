use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;

use kestrel_proto::{BackendTier, InstancePowerState, OperatingMode};
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::sync::RwLock;

use crate::doctor::{DoctorReport, HardwareProbeInput};

#[derive(Debug, Error)]
pub enum RuntimeError {
    #[error("backend unavailable: {0}")]
    Unavailable(String),
    #[error("invalid state transition from {from:?} to {to:?}")]
    InvalidTransition {
        from: InstancePowerState,
        to: InstancePowerState,
    },
    #[error("execution error: {0}")]
    Exec(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackendConfig {
    pub instance_dir: PathBuf,
    pub rootfs_path: PathBuf,
    pub home_path: PathBuf,
    pub ipc_endpoint: String,
    pub vcpu_count: u32,
    pub memory_mb: u32,
    pub enable_virtio_gpu: bool,
    pub enable_turnip_zink: bool,
    pub initial_mode: OperatingMode,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackendSelection {
    pub selected_tier: BackendTier,
    pub reason: String,
    pub launch_command: Vec<String>,
    pub environment: HashMap<String, String>,
}

/// Unified runtime contract implemented by all 3 Kestrel tiers.
pub trait RuntimeBackend: Send + Sync {
    fn tier(&self) -> BackendTier;
    fn name(&self) -> &'static str;
    fn build_launch_plan(&self, cfg: &BackendConfig) -> Result<BackendSelection, RuntimeError>;
    fn supports_systemd(&self) -> bool;
    fn supports_native_docker(&self) -> bool;
}

/// Tier 1: Android Virtualization Framework (pKVM + crosvm + virtio-gpu/fs/net + vsock)
pub struct AvfBackend {
    pub kernel_path: PathBuf,
    pub initrd_path: PathBuf,
    pub vsock_cid: u32,
}

impl RuntimeBackend for AvfBackend {
    fn tier(&self) -> BackendTier {
        BackendTier::AvfFull
    }

    fn name(&self) -> &'static str {
        "AVF Full Virtualization (pKVM + crosvm)"
    }

    fn supports_systemd(&self) -> bool {
        true
    }

    fn supports_native_docker(&self) -> bool {
        true
    }

    fn build_launch_plan(&self, cfg: &BackendConfig) -> Result<BackendSelection, RuntimeError> {
        let mut env = HashMap::new();
        env.insert("KESTREL_TIER".into(), "avf".into());
        env.insert("KESTREL_VSOCK_CID".into(), self.vsock_cid.to_string());
        if cfg.enable_virtio_gpu {
            env.insert("KESTREL_GPU_BACKEND".into(), "virtio-gpu-gfxstream".into());
        }

        let cmd = vec![
            "/apex/com.android.virt/bin/vm".into(),
            "run".into(),
            "--kernel".into(),
            self.kernel_path.to_string_lossy().into_owned(),
            "--initrd".into(),
            self.initrd_path.to_string_lossy().into_owned(),
            "--memory-mib".into(),
            cfg.memory_mb.to_string(),
            "--cpus".into(),
            cfg.vcpu_count.to_string(),
            "--disk".into(),
            cfg.rootfs_path.to_string_lossy().into_owned(),
            "--disk".into(),
            cfg.home_path.to_string_lossy().into_owned(),
        ];

        Ok(BackendSelection {
            selected_tier: self.tier(),
            reason: "pKVM + AVF available; running full ARM64 Linux kernel with systemd & Docker"
                .into(),
            launch_command: cmd,
            environment: env,
        })
    }
}

/// Tier 2: ADB-tuned Userspace Fallback (16KB-aligned PRoot + Turnip/Zink + guestd session supervisor)
pub struct UserspaceBackend {
    pub proot_binary: PathBuf,
}

impl RuntimeBackend for UserspaceBackend {
    fn tier(&self) -> BackendTier {
        BackendTier::UserspaceFallback
    }

    fn name(&self) -> &'static str {
        "ADB-Tuned Userspace Container (16KB PRoot + Turnip/Zink)"
    }

    fn supports_systemd(&self) -> bool {
        false
    }

    fn supports_native_docker(&self) -> bool {
        false
    }

    fn build_launch_plan(&self, cfg: &BackendConfig) -> Result<BackendSelection, RuntimeError> {
        let mut env = HashMap::new();
        env.insert("KESTREL_TIER".into(), "userspace".into());
        env.insert("KESTREL_IPC_SOCKET".into(), "/run/kestrel/host.sock".into());
        env.insert("XDG_RUNTIME_DIR".into(), "/run/user/1000".into());
        env.insert("PROOT_NO_SECCOMP".into(), "0".into());
        if cfg.enable_turnip_zink {
            env.insert("MESA_LOADER_DRIVER_OVERRIDE".into(), "zink".into());
            env.insert("TU_DEBUG".into(), "noconform".into());
            env.insert("GALLIUM_DRIVER".into(), "zink".into());
        }

        let cmd = vec![
            self.proot_binary.to_string_lossy().into_owned(),
            "--link2symlink".into(),
            "-0".into(),
            "-r".into(),
            cfg.rootfs_path.to_string_lossy().into_owned(),
            "-b".into(),
            format!("{}:/home", cfg.home_path.to_string_lossy()),
            "-b".into(),
            "/dev".into(),
            "-b".into(),
            "/proc".into(),
            "-b".into(),
            "/sys".into(),
            "-w".into(),
            "/home/kestrel".into(),
            "/usr/bin/kestrel-guestd".into(),
            "--supervise-plasma".into(),
        ];

        Ok(BackendSelection {
            selected_tier: self.tier(),
            reason: "Auto-fallback to 16KB-aligned Userspace engine with built-in Plasma 6 session supervisor".into(),
            launch_command: cmd,
            environment: env,
        })
    }
}

/// Tier 3: Root Native Container (Linux Namespaces + cgroups v2 + OverlayFS + big.LITTLE pinning)
pub struct RootNsBackend {
    pub cgroup_root: PathBuf,
    pub pinned_cores: Option<Vec<u32>>,
}

impl RuntimeBackend for RootNsBackend {
    fn tier(&self) -> BackendTier {
        BackendTier::RootNativeContainer
    }

    fn name(&self) -> &'static str {
        "Root Native Container (Namespaces + cgroups v2 + OverlayFS)"
    }

    fn supports_systemd(&self) -> bool {
        true
    }

    fn supports_native_docker(&self) -> bool {
        true
    }

    fn build_launch_plan(&self, cfg: &BackendConfig) -> Result<BackendSelection, RuntimeError> {
        let mut env = HashMap::new();
        env.insert("KESTREL_TIER".into(), "root-ns".into());
        env.insert(
            "KESTREL_CGROUP_PATH".into(),
            self.cgroup_root.to_string_lossy().into_owned(),
        );
        if let Some(cores) = &self.pinned_cores {
            let list = cores
                .iter()
                .map(|c| c.to_string())
                .collect::<Vec<_>>()
                .join(",");
            env.insert("KESTREL_CPU_AFFINITY".into(), list);
        }

        let cmd = vec![
            "kestrel-hostd".into(),
            "root-exec".into(),
            "--rootfs".into(),
            cfg.rootfs_path.to_string_lossy().into_owned(),
            "--home".into(),
            cfg.home_path.to_string_lossy().into_owned(),
            "--cgroup".into(),
            self.cgroup_root.to_string_lossy().into_owned(),
            "--".into(),
            "/usr/bin/kestrel-guestd".into(),
        ];

        Ok(BackendSelection {
            selected_tier: self.tier(),
            reason:
                "Root privileges detected; running native Linux Namespaces + OverlayFS + cgroups v2"
                    .into(),
            launch_command: cmd,
            environment: env,
        })
    }
}

/// Top-level orchestrator that selects the optimal tier and tracks runtime power/mode state.
pub struct AdaptiveRuntimeEngine {
    state: Arc<RwLock<InstancePowerState>>,
    mode: Arc<RwLock<OperatingMode>>,
    active_tier: Arc<RwLock<BackendTier>>,
}

impl AdaptiveRuntimeEngine {
    pub fn new() -> Self {
        Self {
            state: Arc::new(RwLock::new(InstancePowerState::Stopped)),
            mode: Arc::new(RwLock::new(OperatingMode::Desktop)),
            active_tier: Arc::new(RwLock::new(BackendTier::Unknown)),
        }
    }

    pub async fn select_backend(
        &self,
        probe: &HardwareProbeInput,
        cfg: &BackendConfig,
        preferred_override: Option<BackendTier>,
    ) -> Result<BackendSelection, RuntimeError> {
        let report = DoctorReport::evaluate(probe);
        let tier = preferred_override
            .filter(|t| report.available_tiers.contains(t))
            .unwrap_or(report.recommended_tier);

        let backend: Box<dyn RuntimeBackend> = match tier {
            BackendTier::AvfFull => Box::new(AvfBackend {
                kernel_path: cfg.instance_dir.join("kernel/Image.gz"),
                initrd_path: cfg.instance_dir.join("kernel/initrd.img"),
                vsock_cid: 3,
            }),
            BackendTier::RootNativeContainer => Box::new(RootNsBackend {
                cgroup_root: PathBuf::from("/sys/fs/cgroup/kestrel"),
                pinned_cores: None,
            }),
            BackendTier::UserspaceFallback => Box::new(UserspaceBackend {
                proot_binary: cfg.instance_dir.join("bin/libproot.so"),
            }),
            BackendTier::Unknown => {
                return Err(RuntimeError::Unavailable(report.summary));
            }
        };

        let plan = backend.build_launch_plan(cfg)?;
        *self.active_tier.write().await = tier;
        *self.mode.write().await = cfg.initial_mode;
        Ok(plan)
    }

    pub async fn transition(&self, next: InstancePowerState) -> Result<(), RuntimeError> {
        let mut cur = self.state.write().await;
        *cur = next;
        Ok(())
    }

    pub async fn current_state(&self) -> InstancePowerState {
        *self.state.read().await
    }

    pub async fn current_mode(&self) -> OperatingMode {
        *self.mode.read().await
    }

    pub async fn set_mode(&self, mode: OperatingMode) {
        *self.mode.write().await = mode;
    }

    pub async fn active_tier(&self) -> BackendTier {
        *self.active_tier.read().await
    }
}

impl Default for AdaptiveRuntimeEngine {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn adaptive_engine_picks_highest_tier_or_respects_override() {
        let engine = AdaptiveRuntimeEngine::new();
        let probe = HardwareProbeInput {
            device_model: "OnePlus 13".into(),
            android_sdk: 35,
            abi: "arm64-v8a".into(),
            kernel_release: "6.6.30-android15".into(),
            page_size_bytes: 16384,
            total_ram_mb: 16384,
            free_storage_mb: 50000,
            has_adb_wireless: true,
            has_shizuku: true,
            has_root: true,
            avf_supported_hw: false,
            avf_custom_vm_permitted: false,
            virtio_gpu_available: false,
            gpu_renderer: "Adreno 830".into(),
            vulkan_version: "1.3.290".into(),
            phantom_process_killer_disabled: true,
            battery_optimization_ignored: true,
        };
        let cfg = BackendConfig {
            instance_dir: PathBuf::from("/data/user/0/dev.kestrel.linux/files/instances/default"),
            rootfs_path: PathBuf::from(
                "/data/user/0/dev.kestrel.linux/files/instances/default/rootfs",
            ),
            home_path: PathBuf::from("/data/user/0/dev.kestrel.linux/files/instances/default/home"),
            ipc_endpoint: "/run/kestrel/host.sock".into(),
            vcpu_count: 6,
            memory_mb: 6144,
            enable_virtio_gpu: true,
            enable_turnip_zink: true,
            initial_mode: OperatingMode::Desktop,
        };

        let auto = engine.select_backend(&probe, &cfg, None).await.unwrap();
        assert_eq!(auto.selected_tier, BackendTier::RootNativeContainer);

        let forced = engine
            .select_backend(&probe, &cfg, Some(BackendTier::UserspaceFallback))
            .await
            .unwrap();
        assert_eq!(forced.selected_tier, BackendTier::UserspaceFallback);
        assert_eq!(
            forced.environment.get("GALLIUM_DRIVER").map(String::as_str),
            Some("zink")
        );
    }
}
