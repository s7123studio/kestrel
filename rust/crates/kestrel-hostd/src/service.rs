use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::Result;
use kestrel_proto::{
    control_envelope, Channel, ControlEnvelope, Frame, FrameFlags, OperatingMode, PingRequest,
    PingResponse, SetModeRequest, SystemMetrics,
};
use kestrel_runtime::{
    AdaptiveRuntimeEngine, ChargeGuardConfig, ChargingController, FreezeConfig,
    SmartFreezeController,
};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::Mutex;

#[derive(Debug, Clone)]
pub struct HostDaemonConfig {
    pub instance_dir: String,
    pub bind_addr: String,
}

pub struct HostDaemon {
    pub runtime: AdaptiveRuntimeEngine,
    pub freeze: Arc<Mutex<SmartFreezeController>>,
    pub charging: Arc<Mutex<ChargingController>>,
}

impl HostDaemon {
    pub fn new() -> Self {
        let profile = ChargingController::known_oem_profiles().into_iter().next();
        Self {
            runtime: AdaptiveRuntimeEngine::new(),
            freeze: Arc::new(Mutex::new(SmartFreezeController::new(
                FreezeConfig::default(),
            ))),
            charging: Arc::new(Mutex::new(ChargingController::new(
                ChargeGuardConfig::default(),
                profile,
            ))),
        }
    }

    pub async fn ping_guest<IO>(&self, io: &mut IO, nonce: &str) -> Result<PingResponse>
    where
        IO: AsyncRead + AsyncWrite + Unpin,
    {
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        let env = ControlEnvelope {
            request_id: 1,
            payload: Some(control_envelope::Payload::Ping(PingRequest {
                client_timestamp_ms: now_ms,
                nonce: nonce.to_string(),
            })),
        };
        Frame::from_prost(Channel::Control, 1, FrameFlags::PRIORITY, &env)
            .write_to(io)
            .await?;

        let reply = Frame::read_from(io).await?;
        let resp_env: ControlEnvelope = reply.decode_prost()?;
        match resp_env.payload {
            Some(control_envelope::Payload::Pong(pong)) => Ok(pong),
            other => anyhow::bail!("unexpected ping reply: {other:?}"),
        }
    }

    pub async fn fetch_guest_metrics<IO>(&self, io: &mut IO) -> Result<SystemMetrics>
    where
        IO: AsyncRead + AsyncWrite + Unpin,
    {
        let env = ControlEnvelope {
            request_id: 2,
            payload: Some(control_envelope::Payload::GetMetrics(true)),
        };
        Frame::from_prost(Channel::Control, 1, FrameFlags::NONE, &env)
            .write_to(io)
            .await?;

        let reply = Frame::read_from(io).await?;
        let resp_env: ControlEnvelope = reply.decode_prost()?;
        match resp_env.payload {
            Some(control_envelope::Payload::Metrics(m)) => Ok(m),
            other => anyhow::bail!("unexpected metrics reply: {other:?}"),
        }
    }

    pub async fn switch_guest_mode<IO>(&self, io: &mut IO, mode: OperatingMode) -> Result<String>
    where
        IO: AsyncRead + AsyncWrite + Unpin,
    {
        let env = ControlEnvelope {
            request_id: 3,
            payload: Some(control_envelope::Payload::SetMode(SetModeRequest {
                mode: mode as i32,
            })),
        };
        Frame::from_prost(Channel::Control, 1, FrameFlags::PRIORITY, &env)
            .write_to(io)
            .await?;
        self.runtime.set_mode(mode).await;
        self.freeze
            .lock()
            .await
            .set_headless(mode == OperatingMode::Headless);

        let reply = Frame::read_from(io).await?;
        let resp_env: ControlEnvelope = reply.decode_prost()?;
        match resp_env.payload {
            Some(control_envelope::Payload::StatusOk(msg)) => Ok(msg),
            Some(control_envelope::Payload::StatusError(err)) => anyhow::bail!(err),
            other => anyhow::bail!("unexpected mode reply: {other:?}"),
        }
    }
}

impl Default for HostDaemon {
    fn default() -> Self {
        Self::new()
    }
}
