use std::collections::HashMap;

use serde::{Deserialize, Serialize};

/// Lightweight D-Bus / XDG_RUNTIME_DIR / kwin_wayland session supervisor used in Tier 2
/// (non-systemd Userspace fallback) so KDE Plasma 6 Wayland launches cleanly without PID 1 systemd.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PlasmaSessionConfig {
    pub username: String,
    pub uid: u32,
    pub xdg_runtime_dir: String,
    pub wayland_display: String,
    pub width: u32,
    pub height: u32,
    pub scale_factor: f32,
    pub use_turnip_zink: bool,
}

impl Default for PlasmaSessionConfig {
    fn default() -> Self {
        Self {
            username: "kestrel".into(),
            uid: 1000,
            xdg_runtime_dir: "/run/user/1000".into(),
            wayland_display: "wayland-0".into(),
            width: 1920,
            height: 1080,
            scale_factor: 1.5,
            use_turnip_zink: true,
        }
    }
}

pub struct PlasmaSessionSupervisor {
    config: PlasmaSessionConfig,
    running: bool,
}

impl PlasmaSessionSupervisor {
    pub fn new(config: PlasmaSessionConfig) -> Self {
        Self {
            config,
            running: false,
        }
    }

    pub fn is_running(&self) -> bool {
        self.running
    }

    pub fn build_environment(&self) -> HashMap<String, String> {
        let mut env = HashMap::new();
        env.insert(
            "XDG_RUNTIME_DIR".into(),
            self.config.xdg_runtime_dir.clone(),
        );
        env.insert("XDG_SESSION_TYPE".into(), "wayland".into());
        env.insert("XDG_CURRENT_DESKTOP".into(), "KDE".into());
        env.insert("KDE_SESSION_VERSION".into(), "6".into());
        env.insert("QT_QPA_PLATFORM".into(), "wayland".into());
        env.insert(
            "WAYLAND_DISPLAY".into(),
            self.config.wayland_display.clone(),
        );
        env.insert("KWIN_COMPOSE".into(), "O2ES".into());
        env.insert("KWIN_DRM_DEVICES".into(), "/dev/dri/card0".into());
        env.insert(
            "PULSE_SERVER".into(),
            "unix:/run/kestrel/pipewire-pulse.sock".into(),
        );
        if self.config.use_turnip_zink {
            env.insert("MESA_LOADER_DRIVER_OVERRIDE".into(), "zink".into());
            env.insert("GALLIUM_DRIVER".into(), "zink".into());
            env.insert("TU_DEBUG".into(), "noconform".into());
        }
        env
    }

    pub fn build_launch_steps(&self) -> Vec<Vec<String>> {
        vec![
            vec![
                "dbus-daemon".into(),
                "--session".into(),
                format!("--address=unix:path={}/bus", self.config.xdg_runtime_dir),
                "--nofork".into(),
            ],
            vec![
                "kwin_wayland".into(),
                "--xwayland".into(),
                "--virtual".into(),
                format!("--width={}", self.config.width),
                format!("--height={}", self.config.height),
                format!("--scale={:.2}", self.config.scale_factor),
                "--exit-with-session=/usr/bin/startplasma-wayland".into(),
            ],
        ]
    }

    pub fn mark_started(&mut self) {
        self.running = true;
    }

    pub fn mark_stopped(&mut self) {
        self.running = false;
    }
}
