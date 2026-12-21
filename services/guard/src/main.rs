use ezcall_guard::{build_app_with_state, server, unix_now, RuntimeConfig};
use std::net::SocketAddr;
use std::time::Duration;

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
    let report_auth_enabled = config.app.report_token_sha256.is_some();
    let snapshot_enabled = config.app.signing_key.is_some();
    let report_retention_days = config.app.report_retention_secs / 86_400;
    let retain_secs = config.app.report_retention_secs;
    let prune_interval = Duration::from_secs(config.app.report_prune_interval_secs);
    let header_timeout = config.header_timeout;
    let shutdown_timeout = config.shutdown_timeout;
    let max_connections = config.max_connections;
    let (app, state) = build_app_with_state(&config, unix_now())?;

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
        "{{\"event\":\"startup\",\"listen\":\"{}\",\"db\":\"{}\",\"pool_size\":{},\"max_connections\":{},\"admin_enabled\":{},\"report_auth_enabled\":{},\"snapshot_enabled\":{},\"report_retention_days\":{},\"report_prune_interval_secs\":{}}}",
        addr,
        db_path.display(),
        pool_size,
        max_connections,
        admin_enabled,
        report_auth_enabled,
        snapshot_enabled,
        report_retention_days,
        prune_interval.as_secs()
    );
    if !report_auth_enabled {
        eprintln!(
            "{{\"event\":\"warning\",\"message\":\"report authentication disabled; set EZCALL_GUARD_REPORT_TOKEN to require a bearer token on /v1/report\"}}"
        );
    }

    // Periodic retention pruning. Startup pruning runs while opening the app.
    let prune_db = state.db.clone();
    let prune_task = tokio::spawn(async move {
        let mut interval = tokio::time::interval(prune_interval);
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        // Consume tokio's immediate first tick: startup already pruned.
        interval.tick().await;
        loop {
            interval.tick().await;
            let db = prune_db.clone();
            let result = tokio::task::spawn_blocking(move || {
                db.prune_reports_for_retention(unix_now(), retain_secs)
            })
            .await;
            match result {
                Ok(Ok(0)) => {}
                Ok(Ok(removed)) => {
                    eprintln!("{{\"event\":\"retention_prune\",\"removed\":{removed}}}");
                }
                _ => eprintln!("{{\"event\":\"retention_prune_failed\"}}"),
            }
        }
    });

    let served = server::serve(
        listener,
        app,
        header_timeout,
        shutdown_timeout,
        max_connections,
        shutdown_signal(),
    )
    .await;
    prune_task.abort();
    served?;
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
