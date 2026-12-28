use serde::{Deserialize, Serialize};

/// Safe multi-OEM sysfs battery charging control profile for Root Pocket Server mode.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChargeProfile {
    pub vendor: String,
    pub control_node: String,
    pub pause_value: String,
    pub resume_value: String,
    pub capacity_node: String,
    pub temp_node: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChargeGuardConfig {
    pub enabled: bool,
    pub stop_charge_pct: u8,
    pub resume_charge_pct: u8,
    pub max_battery_temp_c: f32,
}

impl Default for ChargeGuardConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            stop_charge_pct: 80,
            resume_charge_pct: 75,
            max_battery_temp_c: 42.0,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ChargingState {
    NormalCharging,
    BypassOrPaused,
    ThermalThrottledPause,
    RestoredFailsafe,
}

pub struct ChargingController {
    config: ChargeGuardConfig,
    state: ChargingState,
    active_profile: Option<ChargeProfile>,
}

impl ChargingController {
    pub fn known_oem_profiles() -> Vec<ChargeProfile> {
        vec![
            ChargeProfile {
                vendor: "Google Pixel / Tensor".into(),
                control_node: "/sys/class/power_supply/battery/charging_enabled".into(),
                pause_value: "0".into(),
                resume_value: "1".into(),
                capacity_node: "/sys/class/power_supply/battery/capacity".into(),
                temp_node: "/sys/class/power_supply/battery/temp".into(),
            },
            ChargeProfile {
                vendor: "Qualcomm / Xiaomi / OnePlus (input_suspend)".into(),
                control_node: "/sys/class/power_supply/battery/input_suspend".into(),
                pause_value: "1".into(),
                resume_value: "0".into(),
                capacity_node: "/sys/class/power_supply/battery/capacity".into(),
                temp_node: "/sys/class/power_supply/battery/temp".into(),
            },
            ChargeProfile {
                vendor: "Samsung (batt_slate_mode)".into(),
                control_node: "/sys/class/power_supply/battery/batt_slate_mode".into(),
                pause_value: "1".into(),
                resume_value: "0".into(),
                capacity_node: "/sys/class/power_supply/battery/capacity".into(),
                temp_node: "/sys/class/power_supply/battery/temp".into(),
            },
            ChargeProfile {
                vendor: "Generic Linux Power Supply (charge_control_limit)".into(),
                control_node: "/sys/class/power_supply/battery/charge_control_limit".into(),
                pause_value: "1".into(),
                resume_value: "0".into(),
                capacity_node: "/sys/class/power_supply/battery/capacity".into(),
                temp_node: "/sys/class/power_supply/battery/temp".into(),
            },
        ]
    }

    pub fn new(config: ChargeGuardConfig, active_profile: Option<ChargeProfile>) -> Self {
        Self {
            config,
            state: ChargingState::NormalCharging,
            active_profile,
        }
    }

    pub fn state(&self) -> ChargingState {
        self.state
    }

    pub fn profile(&self) -> Option<&ChargeProfile> {
        self.active_profile.as_ref()
    }

    /// Evaluates battery percentage & temperature, returning an optional (sysfs_path, value) write command.
    pub fn evaluate(&mut self, capacity_pct: u8, temp_celsius: f32) -> Option<(String, String)> {
        let profile = self.active_profile.as_ref()?;
        if !self.config.enabled {
            if self.state != ChargingState::NormalCharging {
                self.state = ChargingState::NormalCharging;
                return Some((profile.control_node.clone(), profile.resume_value.clone()));
            }
            return None;
        }

        if temp_celsius >= self.config.max_battery_temp_c {
            if self.state != ChargingState::ThermalThrottledPause {
                self.state = ChargingState::ThermalThrottledPause;
                return Some((profile.control_node.clone(), profile.pause_value.clone()));
            }
            return None;
        }

        if capacity_pct >= self.config.stop_charge_pct {
            if self.state != ChargingState::BypassOrPaused {
                self.state = ChargingState::BypassOrPaused;
                return Some((profile.control_node.clone(), profile.pause_value.clone()));
            }
        } else if capacity_pct <= self.config.resume_charge_pct
            && self.state != ChargingState::NormalCharging
        {
            self.state = ChargingState::NormalCharging;
            return Some((profile.control_node.clone(), profile.resume_value.clone()));
        }

        None
    }

    /// Mandatory watchdog failsafe executed on daemon exit or crash recovery.
    pub fn restore_failsafe(&mut self) -> Option<(String, String)> {
        let profile = self.active_profile.as_ref()?;
        self.state = ChargingState::RestoredFailsafe;
        Some((profile.control_node.clone(), profile.resume_value.clone()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enforces_hysteresis_and_thermal_pause() {
        let profile = ChargingController::known_oem_profiles().remove(1);
        let mut ctrl = ChargingController::new(
            ChargeGuardConfig {
                enabled: true,
                stop_charge_pct: 80,
                resume_charge_pct: 75,
                max_battery_temp_c: 42.0,
            },
            Some(profile),
        );

        assert_eq!(ctrl.evaluate(78, 34.0), None);
        let cmd = ctrl.evaluate(80, 35.0).unwrap();
        assert_eq!(cmd.1, "1"); // input_suspend = 1
        assert_eq!(ctrl.state(), ChargingState::BypassOrPaused);

        // Stays paused inside hysteresis band (76-79%)
        assert_eq!(ctrl.evaluate(77, 34.0), None);

        // Resumes at 75%
        let resume = ctrl.evaluate(75, 34.0).unwrap();
        assert_eq!(resume.1, "0");
        assert_eq!(ctrl.state(), ChargingState::NormalCharging);

        // Thermal spike forces pause even at 50%
        let thermal = ctrl.evaluate(50, 43.5).unwrap();
        assert_eq!(thermal.1, "1");
        assert_eq!(ctrl.state(), ChargingState::ThermalThrottledPause);

        // Failsafe restore always writes resume_value
        let safe = ctrl.restore_failsafe().unwrap();
        assert_eq!(safe.1, "0");
    }
}
