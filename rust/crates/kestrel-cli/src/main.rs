use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::Result;
use clap::{Parser, Subcommand, ValueEnum};
use kestrel_proto::{
    control_envelope, Channel, ControlEnvelope, Frame, FrameFlags, OpenHostUriRequest,
    OperatingMode, PerfProfile, PerfProfileRequest, PingRequest, PortForwardRule, SetModeRequest,
    WakelockRequest,
};
use tokio::net::TcpStream;

#[derive(Parser)]
#[command(
    name = "kctl",
    version,
    about = "Kestrel Guest-to-Host CLI — control Android host features directly from Debian"
)]
struct Cli {
    /// Guest daemon endpoint (TCP for dev/bridge; defaults to $KESTREL_GUESTD_ADDR or 127.0.0.1:47291)
    #[arg(long)]
    endpoint: Option<String>,

    #[command(subcommand)]
    command: Commands,
}

#[derive(Clone, ValueEnum)]
enum ModeArg {
    Desktop,
    Headless,
}

#[derive(Clone, ValueEnum)]
enum PerfArg {
    Eco,
    Balanced,
    Max,
}

#[derive(Subcommand)]
enum Commands {
    /// Measure round-trip latency to kestrel-guestd / Android host
    Ping,
    /// Show real-time CPU, GPU, memory, thermal, and power state metrics
    Status {
        #[arg(long)]
        json: bool,
    },
    /// Open a Linux file or URL directly in an Android host app
    Open { target: String },
    /// Switch between Desktop (KDE Plasma 6) and Pocket Server (Headless) mode
    Mode { mode: ModeArg },
    /// Request host performance profile (eco / balanced / max)
    Perf { profile: PerfArg },
    /// Acquire or release a Smart Freeze wakelock for long builds
    Wakelock {
        #[arg(long, default_value = "manual")]
        token: String,
        #[arg(long, default_value = "Long-running task")]
        reason: String,
        #[arg(long)]
        release: bool,
    },
    /// Expose a Linux port to Android localhost or LAN with QR code support
    Port {
        guest_port: u32,
        #[arg(long)]
        host_port: Option<u32>,
        #[arg(long)]
        lan: bool,
    },
}

async fn send_control(
    endpoint: &str,
    payload: control_envelope::Payload,
) -> Result<ControlEnvelope> {
    let mut stream = TcpStream::connect(endpoint).await?;
    let env = ControlEnvelope {
        request_id: 1,
        payload: Some(payload),
    };
    Frame::from_prost(Channel::Control, 1, FrameFlags::PRIORITY, &env)
        .write_to(&mut stream)
        .await?;
    let reply = Frame::read_from(&mut stream).await?;
    Ok(reply.decode_prost()?)
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();
    let endpoint = cli
        .endpoint
        .or_else(|| std::env::var("KESTREL_GUESTD_ADDR").ok())
        .unwrap_or_else(|| "127.0.0.1:47291".to_string());
    match cli.command {
        Commands::Ping => {
            let now_ms = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_millis() as u64;
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::Ping(PingRequest {
                    client_timestamp_ms: now_ms,
                    nonce: "kctl-ping".into(),
                }),
            )
            .await?;
            match resp.payload {
                Some(control_envelope::Payload::Pong(p)) => {
                    println!(
                        "PONG kestrel-guestd {} | uptime={}ms | rtt~={}ms",
                        p.guest_version,
                        p.uptime_ms,
                        p.guest_timestamp_ms.saturating_sub(p.client_timestamp_ms)
                    );
                }
                other => anyhow::bail!("unexpected response: {other:?}"),
            }
        }
        Commands::Status { json } => {
            let resp = send_control(&endpoint, control_envelope::Payload::GetMetrics(true)).await?;
            match resp.payload {
                Some(control_envelope::Payload::Metrics(m)) => {
                    if json {
                        println!("{}", serde_json::to_string_pretty(&m)?);
                    } else {
                        println!("Kestrel Status:");
                        println!(
                            "  Mode: {:?}",
                            OperatingMode::try_from(m.mode).unwrap_or(OperatingMode::Desktop)
                        );
                        println!(
                            "  Memory: {:.2} / {:.2} GiB (Swap: {:.2} / {:.2} GiB)",
                            m.mem_used_bytes as f64 / (1024.0 * 1024.0 * 1024.0),
                            m.mem_total_bytes as f64 / (1024.0 * 1024.0 * 1024.0),
                            m.swap_used_bytes as f64 / (1024.0 * 1024.0 * 1024.0),
                            m.swap_total_bytes as f64 / (1024.0 * 1024.0 * 1024.0)
                        );
                        println!("  CPU Cores: {}", m.cpu_cores.len());
                        for c in &m.cpu_cores {
                            println!(
                                "    cpu{} [{}]: {} MHz / {} MHz ({:.0}%)",
                                c.core_id,
                                c.cluster,
                                c.current_khz / 1000,
                                c.max_khz / 1000,
                                c.utilization_pct
                            );
                        }
                        if !m.thermals.is_empty() {
                            let t_summary = m
                                .thermals
                                .iter()
                                .map(|t| format!("{}={:.1}C", t.name, t.temp_celsius))
                                .collect::<Vec<_>>()
                                .join(", ");
                            println!("  Thermals: {t_summary}");
                        }
                        println!(
                            "  GPU Load: {:.1}% | Active Wakelocks: {}",
                            m.gpu_utilization_pct, m.active_wakelocks
                        );
                    }
                }
                other => anyhow::bail!("unexpected response: {other:?}"),
            }
        }
        Commands::Open { target } => {
            let is_guest_path = !target.starts_with("http://") && !target.starts_with("https://");
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::OpenUri(OpenHostUriRequest {
                    target,
                    is_guest_path,
                    mime_hint: String::new(),
                }),
            )
            .await?;
            println!("{resp:?}");
        }
        Commands::Mode { mode } => {
            let m = match mode {
                ModeArg::Desktop => OperatingMode::Desktop,
                ModeArg::Headless => OperatingMode::Headless,
            };
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::SetMode(SetModeRequest { mode: m as i32 }),
            )
            .await?;
            if let Some(control_envelope::Payload::StatusOk(msg)) = resp.payload {
                println!("{msg}");
            }
        }
        Commands::Perf { profile } => {
            let p = match profile {
                PerfArg::Eco => PerfProfile::Eco,
                PerfArg::Balanced => PerfProfile::Balanced,
                PerfArg::Max => PerfProfile::Max,
            };
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::PerfProfile(PerfProfileRequest { profile: p as i32 }),
            )
            .await?;
            println!("{resp:?}");
        }
        Commands::Wakelock {
            token,
            reason,
            release,
        } => {
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::Wakelock(WakelockRequest {
                    acquire: !release,
                    token,
                    reason,
                    holder_pid: std::process::id(),
                }),
            )
            .await?;
            if let Some(control_envelope::Payload::StatusOk(msg)) = resp.payload {
                println!("{msg}");
            }
        }
        Commands::Port {
            guest_port,
            host_port,
            lan,
        } => {
            let resp = send_control(
                &endpoint,
                control_envelope::Payload::PortRule(PortForwardRule {
                    protocol: "tcp".into(),
                    guest_port,
                    host_port: host_port.unwrap_or(guest_port),
                    expose_lan: lan,
                    label: format!("port-{guest_port}"),
                }),
            )
            .await?;
            println!("{resp:?}");
        }
    }
    Ok(())
}
