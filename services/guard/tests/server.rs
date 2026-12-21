use axum::routing::get;
use axum::Router;
use ezcall_guard::server;
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

#[tokio::test]
async fn header_read_timeout_closes_stalled_connection() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = Router::new().route("/health", get(|| async { "ok" }));
    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    let server_task = tokio::spawn(server::serve(
        listener,
        app,
        Duration::from_millis(120),
        Duration::from_secs(1),
        async move {
            let _ = shutdown_rx.await;
        },
    ));

    let mut stream = TcpStream::connect(addr).await.unwrap();
    // Send incomplete headers and never finish the header block.
    stream
        .write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\n")
        .await
        .unwrap();
    let started = Instant::now();
    let mut buf = [0u8; 64];
    loop {
        match tokio::time::timeout(Duration::from_secs(2), stream.read(&mut buf)).await {
            Ok(Ok(0)) => break,
            Ok(Ok(_)) => {
                // A 408 response is acceptable; keep reading until close.
                if started.elapsed() > Duration::from_secs(2) {
                    panic!("connection did not close after header timeout");
                }
            }
            Ok(Err(_)) => break,
            Err(_) => panic!("header read timeout did not close stalled connection"),
        }
    }
    assert!(started.elapsed() < Duration::from_secs(2));

    let _ = shutdown_tx.send(());
    let result = tokio::time::timeout(Duration::from_secs(2), server_task).await;
    assert!(result.is_ok(), "server did not shut down");
}

#[tokio::test]
async fn graceful_shutdown_timeout_aborts_stuck_connections() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = Router::new().route(
        "/slow",
        get(|| async {
            tokio::time::sleep(Duration::from_secs(5)).await;
            "slow"
        }),
    );
    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    let server_task = tokio::spawn(server::serve(
        listener,
        app,
        Duration::from_secs(5),
        Duration::from_millis(80),
        async move {
            let _ = shutdown_rx.await;
        },
    ));

    let mut stream = TcpStream::connect(addr).await.unwrap();
    stream
        .write_all(b"GET /slow HTTP/1.1\r\nHost: localhost\r\n\r\n")
        .await
        .unwrap();
    // Let the handler start sleeping, then request shutdown.
    tokio::time::sleep(Duration::from_millis(50)).await;
    let started = Instant::now();
    let _ = shutdown_tx.send(());
    let result = tokio::time::timeout(Duration::from_secs(1), server_task).await;
    assert!(result.is_ok(), "server did not respect shutdown timeout");
    assert!(started.elapsed() < Duration::from_secs(1));
}
