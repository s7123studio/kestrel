use anyhow::Result;
use clap::{Parser, Subcommand};
use kestrel_runtime::{DoctorReport, HardwareProbeInput};

#[derive(Parser)]
#[command(
    name = "kestrel-hostd",
    version,
    about = "Kestrel Android host engine daemon (ADB / Root / IPC bridge)"
)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Print Kestrel hostd version and 16KB compliance metadata
    Version,
    /// Evaluate a HardwareProbeInput JSON from stdin or file and print DoctorReport JSON
    Doctor {
        #[arg(long)]
        probe_file: String,
    },
    /// Start hostd IPC supervisor listening on a local TCP endpoint (dev/ADB bridge)
    Serve {
        #[arg(long, default_value = "127.0.0.1:47290")]
        listen: String,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "kestrel_hostd=info".into()),
        )
        .init();

    let cli = Cli::parse();
    match cli.command {
        Commands::Version => {
            println!(
                "kestrel-hostd {} (page-align-target=16KB)",
                env!("CARGO_PKG_VERSION")
            );
        }
        Commands::Doctor { probe_file } => {
            let raw = std::fs::read_to_string(probe_file)?;
            let probe: HardwareProbeInput = serde_json::from_str(&raw)?;
            let report = DoctorReport::evaluate(&probe);
            println!("{}", serde_json::to_string_pretty(&report)?);
        }
        Commands::Serve { listen } => {
            tracing::info!("kestrel-hostd listening on {listen}");
            let listener = tokio::net::TcpListener::bind(&listen).await?;
            loop {
                let (socket, peer) = listener.accept().await?;
                tracing::info!("accepted hostd client from {peer}");
                drop(socket);
            }
        }
    }
    Ok(())
}
