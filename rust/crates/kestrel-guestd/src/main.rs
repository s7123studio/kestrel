use std::path::PathBuf;
use std::sync::Arc;

use anyhow::Result;
use clap::Parser;
use kestrel_guestd::GuestDaemon;
use tokio::net::TcpListener;

#[derive(Parser)]
#[command(
    name = "kestrel-guestd",
    version,
    about = "Kestrel Debian 13 Guest Daemon"
)]
struct Args {
    /// TCP bind address for dev/bridge testing (production Linux also binds /run/kestrel/host.sock or AF_VSOCK)
    #[arg(long, default_value = "127.0.0.1:47291")]
    listen: String,

    /// Root path exposed to Android SAF DocumentsProvider
    #[arg(long, default_value = "/home")]
    saf_root: PathBuf,

    /// Enable built-in non-systemd KDE Plasma 6 Wayland session supervisor (Tier 2)
    #[arg(long)]
    supervise_plasma: bool,
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "kestrel_guestd=info".into()),
        )
        .init();

    let args = Args::parse();
    let daemon = Arc::new(GuestDaemon::new(args.saf_root));
    if args.supervise_plasma {
        let mut st = daemon.state.lock().await;
        st.plasma.mark_started();
        tracing::info!(
            "Non-systemd Plasma 6 Wayland supervisor armed ({} launch steps)",
            st.plasma.build_launch_steps().len()
        );
    }

    let listener = TcpListener::bind(&args.listen).await?;
    tracing::info!("kestrel-guestd listening on {}", args.listen);
    loop {
        let (stream, peer) = listener.accept().await?;
        tracing::info!("connected host/kctl peer: {peer}");
        let d = daemon.clone();
        tokio::spawn(async move {
            if let Err(e) = d.serve_connection(stream).await {
                tracing::warn!("connection {peer} ended: {e}");
            }
        });
    }
}
