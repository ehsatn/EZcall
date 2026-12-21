use ezcall_guard::{build_app, server, unix_now, RuntimeConfig};
use std::net::SocketAddr;

#[tokio::main]
async fn main() {
    if let Err(err) = run().await {
        eprintln!("ezcall-guard failed to start: {err}");
        std::process::exit(1);
    }
}

async fn run() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let config = RuntimeConfig::from_env()
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidInput, e))?;
    let listen_host = config.host.clone();
    let port = config.port;
    let db_path = config.db_path.clone();
    let pool_size = config.pool_size;
    let admin_enabled = config.app.admin_token_sha256.is_some();
    let snapshot_enabled = config.app.signing_key.is_some();
    let header_timeout = config.header_timeout;
    let shutdown_timeout = config.shutdown_timeout;
    let max_connections = config.max_connections;
    let app = build_app(&config, unix_now())?;

    let host: std::net::IpAddr = listen_host.parse().map_err(|_| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "HOST must be an IP address",
        )
    })?;
    let addr = SocketAddr::new(host, port);
    let listener = tokio::net::TcpListener::bind(addr).await?;
    // Startup log contains configuration summary only, never secrets.
    eprintln!(
        "{{\"event\":\"startup\",\"listen\":\"{}\",\"db\":\"{}\",\"pool_size\":{},\"max_connections\":{},\"admin_enabled\":{},\"snapshot_enabled\":{}}}",
        addr,
        db_path.display(),
        pool_size,
        max_connections,
        admin_enabled,
        snapshot_enabled
    );

    server::serve(
        listener,
        app,
        header_timeout,
        shutdown_timeout,
        max_connections,
        shutdown_signal(),
    )
    .await?;
    eprintln!("{{\"event\":\"shutdown\"}}");
    Ok(())
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut signal) => {
                signal.recv().await;
            }
            Err(_) => std::future::pending::<()>().await,
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }
}
