use prost::{Enumeration, Message};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Enumeration, Serialize, Deserialize)]
#[repr(i32)]
pub enum BackendTier {
    Unknown = 0,
    AvfFull = 1,
    UserspaceFallback = 2,
    RootNativeContainer = 3,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Enumeration, Serialize, Deserialize)]
#[repr(i32)]
pub enum OperatingMode {
    Desktop = 0,
    Headless = 1,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Enumeration, Serialize, Deserialize)]
#[repr(i32)]
pub enum PerfProfile {
    Eco = 0,
    Balanced = 1,
    Max = 2,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Enumeration, Serialize, Deserialize)]
#[repr(i32)]
pub enum InstancePowerState {
    Stopped = 0,
    Starting = 1,
    Running = 2,
    GracePeriod = 3,
    Frozen = 4,
    Resuming = 5,
}

#[derive(Clone, PartialEq, Message)]
pub struct Handshake {
    #[prost(uint32, tag = "1")]
    pub protocol_version: u32,
    #[prost(string, tag = "2")]
    pub agent_version: String,
    #[prost(enumeration = "BackendTier", tag = "3")]
    pub backend_tier: i32,
    #[prost(uint32, tag = "4")]
    pub page_size_bytes: u32,
    #[prost(bool, tag = "5")]
    pub has_systemd: bool,
    #[prost(string, tag = "6")]
    pub kernel_release: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PingRequest {
    #[prost(uint64, tag = "1")]
    pub client_timestamp_ms: u64,
    #[prost(string, tag = "2")]
    pub nonce: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PingResponse {
    #[prost(uint64, tag = "1")]
    pub client_timestamp_ms: u64,
    #[prost(uint64, tag = "2")]
    pub guest_timestamp_ms: u64,
    #[prost(uint64, tag = "3")]
    pub uptime_ms: u64,
    #[prost(string, tag = "4")]
    pub guest_version: String,
    #[prost(string, tag = "5")]
    pub nonce: String,
}

#[derive(Clone, PartialEq, Message, Serialize, Deserialize)]
pub struct CpuCoreMetric {
    #[prost(uint32, tag = "1")]
    pub core_id: u32,
    #[prost(float, tag = "2")]
    pub utilization_pct: f32,
    #[prost(uint32, tag = "3")]
    pub current_khz: u32,
    #[prost(uint32, tag = "4")]
    pub max_khz: u32,
    #[prost(string, tag = "5")]
    pub cluster: String,
}

#[derive(Clone, PartialEq, Message, Serialize, Deserialize)]
pub struct ThermalZoneMetric {
    #[prost(string, tag = "1")]
    pub name: String,
    #[prost(float, tag = "2")]
    pub temp_celsius: f32,
}

#[derive(Clone, PartialEq, Message, Serialize, Deserialize)]
pub struct SystemMetrics {
    #[prost(message, repeated, tag = "1")]
    pub cpu_cores: Vec<CpuCoreMetric>,
    #[prost(float, tag = "2")]
    pub gpu_utilization_pct: f32,
    #[prost(uint64, tag = "3")]
    pub mem_total_bytes: u64,
    #[prost(uint64, tag = "4")]
    pub mem_used_bytes: u64,
    #[prost(uint64, tag = "5")]
    pub mem_balloon_reclaimed_bytes: u64,
    #[prost(uint64, tag = "6")]
    pub swap_total_bytes: u64,
    #[prost(uint64, tag = "7")]
    pub swap_used_bytes: u64,
    #[prost(message, repeated, tag = "8")]
    pub thermals: Vec<ThermalZoneMetric>,
    #[prost(enumeration = "OperatingMode", tag = "9")]
    pub mode: i32,
    #[prost(enumeration = "InstancePowerState", tag = "10")]
    pub power_state: i32,
    #[prost(uint32, tag = "11")]
    pub active_wakelocks: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct SetModeRequest {
    #[prost(enumeration = "OperatingMode", tag = "1")]
    pub mode: i32,
}

#[derive(Clone, PartialEq, Message)]
pub struct WakelockRequest {
    #[prost(bool, tag = "1")]
    pub acquire: bool,
    #[prost(string, tag = "2")]
    pub token: String,
    #[prost(string, tag = "3")]
    pub reason: String,
    #[prost(uint32, tag = "4")]
    pub holder_pid: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct OpenHostUriRequest {
    #[prost(string, tag = "1")]
    pub target: String,
    #[prost(bool, tag = "2")]
    pub is_guest_path: bool,
    #[prost(string, tag = "3")]
    pub mime_hint: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PerfProfileRequest {
    #[prost(enumeration = "PerfProfile", tag = "1")]
    pub profile: i32,
}

#[derive(Clone, PartialEq, Message)]
pub struct ClipboardPayload {
    #[prost(string, tag = "1")]
    pub mime_type: String,
    #[prost(bytes = "vec", tag = "2")]
    pub data: Vec<u8>,
    #[prost(uint64, tag = "3")]
    pub generation_id: u64,
    #[prost(string, tag = "4")]
    pub sha256_hex: String,
}

impl ClipboardPayload {
    pub fn from_text(text: &str, generation_id: u64) -> Self {
        let data = text.as_bytes().to_vec();
        let sha256_hex = hex::encode(Sha256::digest(&data));
        Self {
            mime_type: "text/plain;charset=utf-8".to_string(),
            data,
            generation_id,
            sha256_hex,
        }
    }

    pub fn verify_digest(&self) -> bool {
        hex::encode(Sha256::digest(&self.data)) == self.sha256_hex
    }
}

#[derive(Clone, PartialEq, Message)]
pub struct PortForwardRule {
    #[prost(string, tag = "1")]
    pub protocol: String, // "tcp" or "udp"
    #[prost(uint32, tag = "2")]
    pub guest_port: u32,
    #[prost(uint32, tag = "3")]
    pub host_port: u32,
    #[prost(bool, tag = "4")]
    pub expose_lan: bool,
    #[prost(string, tag = "5")]
    pub label: String,
}

#[derive(Clone, PartialEq, Message)]
pub struct PtyOpenRequest {
    #[prost(string, tag = "1")]
    pub command: String,
    #[prost(string, repeated, tag = "2")]
    pub args: Vec<String>,
    #[prost(string, tag = "3")]
    pub cwd: String,
    #[prost(uint32, tag = "4")]
    pub cols: u32,
    #[prost(uint32, tag = "5")]
    pub rows: u32,
    #[prost(string, repeated, tag = "6")]
    pub env: Vec<String>,
}

#[derive(Clone, PartialEq, Message)]
pub struct PtyResizeEvent {
    #[prost(uint32, tag = "1")]
    pub cols: u32,
    #[prost(uint32, tag = "2")]
    pub rows: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct DisplayGeometry {
    #[prost(uint32, tag = "1")]
    pub display_id: u32,
    #[prost(uint32, tag = "2")]
    pub width: u32,
    #[prost(uint32, tag = "3")]
    pub height: u32,
    #[prost(uint32, tag = "4")]
    pub refresh_hz: u32,
    #[prost(float, tag = "5")]
    pub scale_factor: f32,
    #[prost(bool, tag = "6")]
    pub is_external: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct AudioStreamConfig {
    #[prost(uint32, tag = "1")]
    pub sample_rate: u32,
    #[prost(uint32, tag = "2")]
    pub channels: u32,
    #[prost(uint32, tag = "3")]
    pub frame_samples: u32,
    #[prost(string, tag = "4")]
    pub encoding: String, // "pcm_s16le" or "pcm_f32le"
}

#[derive(Clone, PartialEq, Message)]
pub struct UsbDeviceDescriptor {
    #[prost(string, tag = "1")]
    pub bus_id: String,
    #[prost(uint32, tag = "2")]
    pub vendor_id: u32,
    #[prost(uint32, tag = "3")]
    pub product_id: u32,
    #[prost(string, tag = "4")]
    pub manufacturer: String,
    #[prost(string, tag = "5")]
    pub product_name: String,
    #[prost(string, tag = "6")]
    pub transport_mode: String, // "usbip" or "serial_pty"
    #[prost(bool, tag = "7")]
    pub attached: bool,
}

#[derive(Clone, PartialEq, Message)]
pub struct SafEntry {
    #[prost(string, tag = "1")]
    pub path: String,
    #[prost(string, tag = "2")]
    pub name: String,
    #[prost(bool, tag = "3")]
    pub is_dir: bool,
    #[prost(uint64, tag = "4")]
    pub size_bytes: u64,
    #[prost(int64, tag = "5")]
    pub modified_epoch_ms: i64,
    #[prost(uint32, tag = "6")]
    pub unix_mode: u32,
}

#[derive(Clone, PartialEq, Message)]
pub struct SafRequest {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(string, tag = "2")]
    pub op: String, // "stat", "list", "read", "write", "mkdir", "delete", "rename"
    #[prost(string, tag = "3")]
    pub path: String,
    #[prost(string, tag = "4")]
    pub target_path: String,
    #[prost(uint64, tag = "5")]
    pub offset: u64,
    #[prost(uint64, tag = "6")]
    pub length: u64,
    #[prost(bytes = "vec", tag = "7")]
    pub data: Vec<u8>,
}

#[derive(Clone, PartialEq, Message)]
pub struct SafResponse {
    #[prost(uint64, tag = "1")]
    pub req_id: u64,
    #[prost(bool, tag = "2")]
    pub ok: bool,
    #[prost(string, tag = "3")]
    pub error: String,
    #[prost(message, repeated, tag = "4")]
    pub entries: Vec<SafEntry>,
    #[prost(bytes = "vec", tag = "5")]
    pub data: Vec<u8>,
    #[prost(uint64, tag = "6")]
    pub bytes_written: u64,
}

#[derive(Clone, PartialEq, Message)]
pub struct ControlEnvelope {
    #[prost(uint64, tag = "1")]
    pub request_id: u64,
    #[prost(
        oneof = "control_envelope::Payload",
        tags = "10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23"
    )]
    pub payload: Option<control_envelope::Payload>,
}

pub mod control_envelope {
    use super::*;

    #[derive(Clone, PartialEq, prost::Oneof)]
    pub enum Payload {
        #[prost(message, tag = "10")]
        Handshake(Handshake),
        #[prost(message, tag = "11")]
        Ping(PingRequest),
        #[prost(message, tag = "12")]
        Pong(PingResponse),
        #[prost(bool, tag = "13")]
        GetMetrics(bool),
        #[prost(message, tag = "14")]
        Metrics(SystemMetrics),
        #[prost(message, tag = "15")]
        SetMode(SetModeRequest),
        #[prost(message, tag = "16")]
        Wakelock(WakelockRequest),
        #[prost(message, tag = "17")]
        OpenUri(OpenHostUriRequest),
        #[prost(message, tag = "18")]
        PerfProfile(PerfProfileRequest),
        #[prost(message, tag = "19")]
        PortRule(PortForwardRule),
        #[prost(message, tag = "20")]
        DisplayGeometry(DisplayGeometry),
        #[prost(message, tag = "21")]
        StatusOk(String),
        #[prost(message, tag = "22")]
        StatusError(String),
        #[prost(message, tag = "23")]
        UsbDescriptor(UsbDeviceDescriptor),
    }
}
