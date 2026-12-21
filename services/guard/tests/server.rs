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
        64,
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
        64,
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

#[tokio::test]
async fn connection_limit_closes_excess_connections_and_recovers() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let app = Router::new().route("/health", get(|| async { "ok" }));
    let (shutdown_tx, shutdown_rx) = tokio::sync::oneshot::channel::<()>();
    let server_task = tokio::spawn(server::serve(
        listener,
        app,
        Duration::from_secs(5),
        Duration::from_secs(1),
        1,
        async move {
            let _ = shutdown_rx.await;
        },
    ));

    // First connection stays open (idle) and holds the single permit.
    let mut first = TcpStream::connect(addr).await.unwrap();
    tokio::time::sleep(Duration::from_millis(60)).await;

    // Second connection is accepted then closed immediately without a response.
    let mut second = TcpStream::connect(addr).await.unwrap();
    let _ = second
        .write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n")
        .await;
    let mut buf = [0u8; 128];
    let closed = tokio::time::timeout(Duration::from_secs(1), second.read(&mut buf)).await;
    match closed {
        Ok(Ok(0)) | Ok(Err(_)) => {}
        other => panic!("excess connection was not closed: {other:?}"),
    }

    // The first connection still receives a normal response.
    first
        .write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
        .await
        .unwrap();
    let mut response = Vec::new();
    tokio::time::timeout(Duration::from_secs(1), first.read_to_end(&mut response))
        .await
        .expect("first connection response timed out")
        .unwrap();
    let text = String::from_utf8_lossy(&response);
    assert!(text.contains("200 OK"), "unexpected response: {text}");

    // After the first connection closes, the permit is released and a new
    // connection succeeds.
    drop(first);
    tokio::time::sleep(Duration::from_millis(100)).await;
    let mut third = TcpStream::connect(addr).await.unwrap();
    third
        .write_all(b"GET /health HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
        .await
        .unwrap();
    let mut response = Vec::new();
    tokio::time::timeout(Duration::from_secs(1), third.read_to_end(&mut response))
        .await
        .expect("third connection response timed out")
        .unwrap();
    let text = String::from_utf8_lossy(&response);
    assert!(text.contains("200 OK"), "unexpected response: {text}");

    let _ = shutdown_tx.send(());
    let result = tokio::time::timeout(Duration::from_secs(2), server_task).await;
    assert!(result.is_ok(), "server did not shut down");
}
