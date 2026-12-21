//! Minimal hyper/axum server wrapper adding HTTP/1 header-read timeout,
//! a bounded concurrent-connection limit, and a bounded graceful-shutdown
//! drain. Uses the same auto HTTP builder as `axum::serve` but exposes the
//! header timeout and connection cap that `axum::serve` does not.

use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::Router;
use hyper::body::Incoming;
use hyper_util::rt::{TokioExecutor, TokioIo, TokioTimer};
use hyper_util::server::conn::auto::Builder;
use hyper_util::service::TowerToHyperService;
use std::future::Future;
use std::io;
use std::net::SocketAddr;
use std::pin::pin;
use std::sync::Arc;
use std::time::Duration;
use tokio::net::TcpListener;
use tokio::sync::{watch, Semaphore};
use tokio::task::JoinSet;
use tower::ServiceExt as _;

pub async fn serve<F>(
    listener: TcpListener,
    app: Router,
    header_timeout: Duration,
    shutdown_timeout: Duration,
    max_connections: usize,
    shutdown: F,
) -> io::Result<()>
where
    F: Future<Output = ()> + Send,
{
    let (signal_tx, signal_rx) = watch::channel(false);
    let mut tasks: JoinSet<()> = JoinSet::new();
    let connection_limit = Arc::new(Semaphore::new(max_connections.max(1)));
    let mut accept_backoff = Duration::from_millis(50);
    tokio::pin!(shutdown);

    loop {
        tokio::select! {
            _ = &mut shutdown => break,
            Some(_) = tasks.join_next(), if !tasks.is_empty() => {}
            accepted = listener.accept() => {
                let (stream, peer) = match accepted {
                    Ok(connection) => {
                        accept_backoff = Duration::from_millis(50);
                        connection
                    }
                    Err(error) => {
                        // Resource exhaustion and per-connection accept failures are transient.
                        // Keep serving existing connections and back off instead of exiting.
                        eprintln!(
                            "{{\"event\":\"accept_error\",\"kind\":\"{:?}\"}}",
                            error.kind()
                        );
                        tokio::time::sleep(accept_backoff).await;
                        accept_backoff = (accept_backoff * 2).min(Duration::from_secs(1));
                        continue;
                    }
                };
                let Ok(permit) = connection_limit.clone().try_acquire_owned() else {
                    // Over the concurrent-connection limit: close immediately
                    // without spawning a task or reading any bytes.
                    drop(stream);
                    continue;
                };
                let _ = stream.set_nodelay(true);
                let app = app.clone();
                let close_rx = signal_rx.clone();
                tasks.spawn(async move {
                    let _permit = permit;
                    let io = TokioIo::new(stream);
                    let service = app.map_request(move |mut req: hyper::Request<Incoming>| {
                        req.extensions_mut().insert(ConnectInfo::<SocketAddr>(peer));
                        req.map(Body::new)
                    });
                    let hyper_service = TowerToHyperService::new(service);
                    let mut builder = Builder::new(TokioExecutor::new());
                    builder
                        .http1()
                        .timer(TokioTimer::new())
                        .header_read_timeout(header_timeout);
                    let mut conn = pin!(builder.serve_connection_with_upgrades(io, hyper_service));
                    let mut close_rx = close_rx;
                    loop {
                        tokio::select! {
                            result = conn.as_mut() => {
                                // Connection errors are intentionally not logged with details.
                                let _ = result;
                                break;
                            }
                            changed = close_rx.changed() => {
                                if changed.is_err() || *close_rx.borrow() {
                                    conn.as_mut().graceful_shutdown();
                                }
                            }
                        }
                    }
                });
            }
        }
    }

    let _ = signal_tx.send(true);
    let drain = async { while tasks.join_next().await.is_some() {} };
    if tokio::time::timeout(shutdown_timeout, drain).await.is_err() {
        tasks.abort_all();
        while tasks.join_next().await.is_some() {}
        eprintln!("{{\"event\":\"shutdown_timeout\"}}");
    }
    Ok(())
}
