use std::collections::HashMap;
use std::time::{Duration, Instant};

use kestrel_proto::InstancePowerState;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FreezeConfig {
    pub enabled: bool,
    pub background_grace_secs: u64,
    pub screen_off_grace_secs: u64,
    pub balloon_reclaim_enabled: bool,
}

impl Default for FreezeConfig {
    fn default() -> Self {
        Self {
            enabled: true,
            background_grace_secs: 30,
            screen_off_grace_secs: 15,
            balloon_reclaim_enabled: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WakelockEntry {
    pub token: String,
    pub reason: String,
    pub holder_pid: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FreezeAction {
    NoOp,
    EnterGracePeriod { deadline_secs: u64 },
    ExecuteFreeze,
    ExecuteThaw,
}

/// Steam Deck-inspired Smart Freeze state machine.
pub struct SmartFreezeController {
    config: FreezeConfig,
    state: InstancePowerState,
    headless_mode: bool,
    wakelocks: HashMap<String, WakelockEntry>,
    grace_started_at: Option<Instant>,
    grace_duration: Duration,
    last_freeze_at: Option<Instant>,
    last_thaw_latency_ms: Option<u64>,
}

impl SmartFreezeController {
    pub fn new(config: FreezeConfig) -> Self {
        Self {
            config,
            state: InstancePowerState::Stopped,
            headless_mode: false,
            wakelocks: HashMap::new(),
            grace_started_at: None,
            grace_duration: Duration::from_secs(30),
            last_freeze_at: None,
            last_thaw_latency_ms: None,
        }
    }

    pub fn state(&self) -> InstancePowerState {
        self.state
    }

    pub fn active_wakelocks(&self) -> Vec<WakelockEntry> {
        self.wakelocks.values().cloned().collect()
    }

    pub fn last_thaw_latency_ms(&self) -> Option<u64> {
        self.last_thaw_latency_ms
    }

    pub fn set_running(&mut self) {
        self.state = InstancePowerState::Running;
        self.grace_started_at = None;
    }

    pub fn set_stopped(&mut self) {
        self.state = InstancePowerState::Stopped;
        self.grace_started_at = None;
        self.wakelocks.clear();
    }

    pub fn set_headless(&mut self, headless: bool) {
        self.headless_mode = headless;
        if headless && self.state == InstancePowerState::GracePeriod {
            self.state = InstancePowerState::Running;
            self.grace_started_at = None;
        }
    }

    pub fn acquire_wakelock(&mut self, entry: WakelockEntry) {
        self.wakelocks.insert(entry.token.clone(), entry);
        if self.state == InstancePowerState::GracePeriod {
            self.state = InstancePowerState::Running;
            self.grace_started_at = None;
        }
    }

    pub fn release_wakelock(&mut self, token: &str) -> bool {
        self.wakelocks.remove(token).is_some()
    }

    pub fn can_freeze(&self) -> bool {
        self.config.enabled && !self.headless_mode && self.wakelocks.is_empty()
    }

    pub fn on_app_backgrounded(&mut self, now: Instant) -> FreezeAction {
        if self.state != InstancePowerState::Running || !self.can_freeze() {
            return FreezeAction::NoOp;
        }
        self.state = InstancePowerState::GracePeriod;
        self.grace_started_at = Some(now);
        self.grace_duration = Duration::from_secs(self.config.background_grace_secs);
        FreezeAction::EnterGracePeriod {
            deadline_secs: self.config.background_grace_secs,
        }
    }

    pub fn on_screen_off(&mut self, now: Instant) -> FreezeAction {
        if self.state != InstancePowerState::Running || !self.can_freeze() {
            return FreezeAction::NoOp;
        }
        self.state = InstancePowerState::GracePeriod;
        self.grace_started_at = Some(now);
        self.grace_duration = Duration::from_secs(self.config.screen_off_grace_secs);
        FreezeAction::EnterGracePeriod {
            deadline_secs: self.config.screen_off_grace_secs,
        }
    }

    pub fn poll_tick(&mut self, now: Instant) -> FreezeAction {
        if self.state == InstancePowerState::GracePeriod {
            if !self.can_freeze() {
                self.state = InstancePowerState::Running;
                self.grace_started_at = None;
                return FreezeAction::NoOp;
            }
            if let Some(started) = self.grace_started_at {
                if now.saturating_duration_since(started) >= self.grace_duration {
                    self.state = InstancePowerState::Frozen;
                    self.grace_started_at = None;
                    self.last_freeze_at = Some(now);
                    return FreezeAction::ExecuteFreeze;
                }
            }
        }
        FreezeAction::NoOp
    }

    pub fn on_wake_trigger(&mut self) -> FreezeAction {
        match self.state {
            InstancePowerState::GracePeriod => {
                self.state = InstancePowerState::Running;
                self.grace_started_at = None;
                FreezeAction::NoOp
            }
            InstancePowerState::Frozen => {
                self.state = InstancePowerState::Resuming;
                FreezeAction::ExecuteThaw
            }
            _ => FreezeAction::NoOp,
        }
    }

    pub fn mark_thaw_complete(&mut self, latency_ms: u64) {
        self.state = InstancePowerState::Running;
        self.last_thaw_latency_ms = Some(latency_ms);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn freezes_after_grace_and_thaws_cleanly() {
        let mut ctrl = SmartFreezeController::new(FreezeConfig {
            enabled: true,
            background_grace_secs: 20,
            screen_off_grace_secs: 10,
            balloon_reclaim_enabled: true,
        });
        ctrl.set_running();
        let t0 = Instant::now();
        assert_eq!(
            ctrl.on_app_backgrounded(t0),
            FreezeAction::EnterGracePeriod { deadline_secs: 20 }
        );
        assert_eq!(
            ctrl.poll_tick(t0 + Duration::from_secs(10)),
            FreezeAction::NoOp
        );
        assert_eq!(
            ctrl.poll_tick(t0 + Duration::from_secs(21)),
            FreezeAction::ExecuteFreeze
        );
        assert_eq!(ctrl.state(), InstancePowerState::Frozen);

        assert_eq!(ctrl.on_wake_trigger(), FreezeAction::ExecuteThaw);
        ctrl.mark_thaw_complete(145);
        assert_eq!(ctrl.state(), InstancePowerState::Running);
        assert_eq!(ctrl.last_thaw_latency_ms(), Some(145));
    }

    #[test]
    fn wakelock_and_headless_block_freeze() {
        let mut ctrl = SmartFreezeController::new(FreezeConfig::default());
        ctrl.set_running();
        ctrl.acquire_wakelock(WakelockEntry {
            token: "cargo-build".into(),
            reason: "Compiling Rust workspace".into(),
            holder_pid: 4201,
        });
        assert_eq!(ctrl.on_app_backgrounded(Instant::now()), FreezeAction::NoOp);
        assert!(ctrl.release_wakelock("cargo-build"));

        ctrl.set_headless(true);
        assert_eq!(ctrl.on_screen_off(Instant::now()), FreezeAction::NoOp);
    }
}
