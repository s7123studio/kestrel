use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use anyhow::Result;
use kestrel_proto::{
    control_envelope, Channel, ControlEnvelope, Frame, FrameFlags, OperatingMode, PingResponse,
    SafRequest,
};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::Mutex;

use crate::metrics::collect_system_metrics;
use crate::plasma_supervisor::{PlasmaSessionConfig, PlasmaSessionSupervisor};
use crate::saf_handler::handle_saf_request;

pub struct GuestState {
    pub started_at: Instant,
    pub mode: OperatingMode,
    pub wakelocks: HashMap<String, String>,
    pub plasma: PlasmaSessionSupervisor,
    pub saf_root: PathBuf,
}

pub struct GuestDaemon {
    pub state: Arc<Mutex<GuestState>>,
}

impl GuestDaemon {
    pub fn new(saf_root: PathBuf) -> Self {
        Self {
            state: Arc::new(Mutex::new(GuestState {
                started_at: Instant::now(),
                mode: OperatingMode::Desktop,
                wakelocks: HashMap::new(),
                plasma: PlasmaSessionSupervisor::new(PlasmaSessionConfig::default()),
                saf_root,
            })),
        }
    }

    pub async fn serve_connection<IO>(&self, mut io: IO) -> Result<()>
    where
        IO: AsyncRead + AsyncWrite + Unpin,
    {
        loop {
            let frame = match Frame::read_from(&mut io).await {
                Ok(f) => f,
                Err(kestrel_proto::ProtocolError::Closed) => break,
                Err(e) => return Err(e.into()),
            };

            match frame.header.channel {
                Channel::Control => {
                    let req: ControlEnvelope = frame.decode_prost()?;
                    let reply = self.handle_control(req).await;
                    Frame::from_prost(
                        Channel::Control,
                        frame.header.stream_id,
                        FrameFlags::ACK,
                        &reply,
                    )
                    .write_to(&mut io)
                    .await?;
                }
                Channel::FilesystemSaf => {
                    let saf_req: SafRequest = frame.decode_prost()?;
                    let root = self.state.lock().await.saf_root.clone();
                    let saf_resp = handle_saf_request(&root, &saf_req);
                    Frame::from_prost(
                        Channel::FilesystemSaf,
                        frame.header.stream_id,
                        FrameFlags::ACK,
                        &saf_resp,
                    )
                    .write_to(&mut io)
                    .await?;
                }
                _ => {}
            }
        }
        Ok(())
    }

    async fn handle_control(&self, env: ControlEnvelope) -> ControlEnvelope {
        let mut st = self.state.lock().await;
        let payload = match env.payload {
            Some(control_envelope::Payload::Ping(ping)) => {
                let now_ms = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_millis() as u64;
                Some(control_envelope::Payload::Pong(PingResponse {
                    client_timestamp_ms: ping.client_timestamp_ms,
                    guest_timestamp_ms: now_ms,
                    uptime_ms: st.started_at.elapsed().as_millis() as u64,
                    guest_version: env!("CARGO_PKG_VERSION").to_string(),
                    nonce: ping.nonce,
                }))
            }
            Some(control_envelope::Payload::GetMetrics(_)) => {
                let metrics = collect_system_metrics(st.mode, st.wakelocks.len() as u32);
                Some(control_envelope::Payload::Metrics(metrics))
            }
            Some(control_envelope::Payload::SetMode(req)) => {
                let mode = OperatingMode::try_from(req.mode).unwrap_or(OperatingMode::Desktop);
                st.mode = mode;
                if mode == OperatingMode::Headless {
                    st.plasma.mark_stopped();
                    Some(control_envelope::Payload::StatusOk(
                        "Switched to Pocket Server (Headless) mode; Plasma 6 stopped".into(),
                    ))
                } else {
                    st.plasma.mark_started();
                    Some(control_envelope::Payload::StatusOk(
                        "Switched to Desktop mode; KDE Plasma 6 Wayland active".into(),
                    ))
                }
            }
            Some(control_envelope::Payload::Wakelock(req)) => {
                if req.acquire {
                    st.wakelocks.insert(req.token.clone(), req.reason.clone());
                    Some(control_envelope::Payload::StatusOk(format!(
                        "Wakelock '{}' acquired ({})",
                        req.token, req.reason
                    )))
                } else {
                    st.wakelocks.remove(&req.token);
                    Some(control_envelope::Payload::StatusOk(format!(
                        "Wakelock '{}' released",
                        req.token
                    )))
                }
            }
            _ => Some(control_envelope::Payload::StatusError(
                "Unsupported control command".into(),
            )),
        };

        ControlEnvelope {
            request_id: env.request_id,
            payload,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use kestrel_proto::SafResponse;

    #[tokio::test]
    async fn end_to_end_guestd_control_and_saf_roundtrip() {
        let tmp = std::env::temp_dir().join("kestrel_guestd_saf_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let daemon = Arc::new(GuestDaemon::new(tmp.clone()));
        let (mut host_io, guest_io) = tokio::io::duplex(32 * 1024);

        let d = daemon.clone();
        let server_task = tokio::spawn(async move {
            let _ = d.serve_connection(guest_io).await;
        });

        // 1. Ping
        let ping_env = ControlEnvelope {
            request_id: 1,
            payload: Some(control_envelope::Payload::Ping(
                kestrel_proto::PingRequest {
                    client_timestamp_ms: 1000,
                    nonce: "e2e-check".into(),
                },
            )),
        };
        Frame::from_prost(Channel::Control, 1, FrameFlags::PRIORITY, &ping_env)
            .write_to(&mut host_io)
            .await
            .unwrap();
        let pong_frame = Frame::read_from(&mut host_io).await.unwrap();
        let pong_env: ControlEnvelope = pong_frame.decode_prost().unwrap();
        match pong_env.payload {
            Some(control_envelope::Payload::Pong(p)) => assert_eq!(p.nonce, "e2e-check"),
            other => panic!("expected pong, got {other:?}"),
        }

        // 2. SAF write + read roundtrip
        let write_req = SafRequest {
            req_id: 9,
            op: "write".into(),
            path: "/hello.txt".into(),
            target_path: String::new(),
            offset: 0,
            length: 0,
            data: b"Kestrel SAF Bridge OK!".to_vec(),
        };
        Frame::from_prost(Channel::FilesystemSaf, 2, FrameFlags::NONE, &write_req)
            .write_to(&mut host_io)
            .await
            .unwrap();
        let w_resp: SafResponse = Frame::read_from(&mut host_io)
            .await
            .unwrap()
            .decode_prost()
            .unwrap();
        assert!(w_resp.ok);

        let read_req = SafRequest {
            req_id: 10,
            op: "read".into(),
            path: "/hello.txt".into(),
            target_path: String::new(),
            offset: 0,
            length: 128,
            data: Vec::new(),
        };
        Frame::from_prost(Channel::FilesystemSaf, 2, FrameFlags::NONE, &read_req)
            .write_to(&mut host_io)
            .await
            .unwrap();
        let r_resp: SafResponse = Frame::read_from(&mut host_io)
            .await
            .unwrap()
            .decode_prost()
            .unwrap();
        assert!(r_resp.ok);
        assert_eq!(&r_resp.data, b"Kestrel SAF Bridge OK!");

        drop(host_io);
        let _ = server_task.await;
        let _ = std::fs::remove_dir_all(&tmp);
    }
}
