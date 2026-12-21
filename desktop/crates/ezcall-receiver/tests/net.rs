use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use ezcall_protocol::wire::{self, sms_lan_session, FrameReader};
use ezcall_receiver::net::{
    fetch_recording_blocking, fetch_recording_blocking_cancellable, RecordingLanOffer,
};
use ezcall_receiver::store::RecordingStore;
use serde_json::json;
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener};
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;

fn test_dir(name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("ezcall-net-{name}-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

fn read_frame(stream: &mut std::net::TcpStream) -> Option<Vec<u8>> {
    let mut header = [0u8; 4];
    if stream.read_exact(&mut header).is_err() {
        return None;
    }
    let len = u32::from_be_bytes(header) as usize;
    let mut body = vec![0u8; len];
    stream.read_exact(&mut body).ok()?;
    Some(body)
}

#[test]
fn recording_offer_validates_private_endpoints_and_key() {
    let key = STANDARD.encode([7u8; 32]);
    let valid = json!({
        "recording": "55555555-5555-4555-8555-555555555555",
        "bytes": 1234,
        "key": key,
        "endpoints": [{"host": "192.168.1.5", "port": 50000}]
    });
    let offer = RecordingLanOffer::parse(&valid, false).unwrap();
    assert_eq!(offer.bytes, 1234);
    assert_eq!(offer.key, [7u8; 32]);
    assert_eq!(offer.endpoints.len(), 1);

    let loopback = json!({
        "recording": "55555555-5555-4555-8555-555555555555",
        "bytes": 10,
        "key": STANDARD.encode([1u8; 32]),
        "endpoints": [{"host": "127.0.0.1", "port": 50000}]
    });
    assert!(RecordingLanOffer::parse(&loopback, false).is_none());
    assert!(RecordingLanOffer::parse(&loopback, true).is_some());

    let mut public = valid.clone();
    public["endpoints"] = json!([{"host": "8.8.8.8", "port": 50000}]);
    assert!(RecordingLanOffer::parse(&public, false).is_none());

    let mut link_local = valid.clone();
    link_local["endpoints"] = json!([{"host": "169.254.10.2", "port": 65535}]);
    assert!(RecordingLanOffer::parse(&link_local, true).is_some());

    for mutate in [
        json!({"port": 1023}),
        json!({"port": 70000}),
        json!({"host": "example.com"}),
        json!({"host": "::1"}),
    ] {
        let mut bad = valid.clone();
        bad["endpoints"] = json!([{"host": "192.168.1.5", "port": 50000}]);
        for (key, value) in mutate.as_object().unwrap() {
            bad["endpoints"][0][key] = value.clone();
        }
        assert!(RecordingLanOffer::parse(&bad, false).is_none(), "{mutate}");
    }
    let mut bad_key = valid.clone();
    bad_key["key"] = json!(STANDARD.encode([1u8; 31]));
    assert!(RecordingLanOffer::parse(&bad_key, false).is_none());
    let mut bad_bytes = valid.clone();
    bad_bytes["bytes"] = json!(0);
    assert!(RecordingLanOffer::parse(&bad_bytes, false).is_none());
    let mut too_big = valid.clone();
    too_big["bytes"] = json!(500_000_001);
    assert!(RecordingLanOffer::parse(&too_big, false).is_none());
    let mut bad_id = valid.clone();
    bad_id["recording"] = json!("not-a-recording");
    assert!(RecordingLanOffer::parse(&bad_id, false).is_none());
    let mut too_many = valid.clone();
    too_many["endpoints"] = json!([
        {"host": "192.168.1.1", "port": 50000},
        {"host": "192.168.1.2", "port": 50000},
        {"host": "192.168.1.3", "port": 50000},
        {"host": "192.168.1.4", "port": 50000},
        {"host": "192.168.1.5", "port": 50000}
    ]);
    assert!(RecordingLanOffer::parse(&too_many, false).is_none());
}

#[test]
fn recording_lan_client_streams_and_verifies_exact_size() {
    let key = [0x5Au8; 32];
    let recording_id = "55555555-5555-4555-8555-555555555555";
    let plaintext = b"OggS-fake-recording-payload".to_vec();
    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let port = listener.local_addr().unwrap().port();
    let offer = RecordingLanOffer::parse(
        &json!({
            "recording": recording_id,
            "bytes": plaintext.len(),
            "key": STANDARD.encode(key),
            "endpoints": [{"host": "127.0.0.1", "port": port}]
        }),
        true,
    )
    .unwrap();
    let server_plain = plaintext.clone();
    let server = thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let proof_body = read_frame(&mut stream).unwrap();
        let mut server_session = sms_lan_session(&key, false);
        assert!(server_session.open(&proof_body).unwrap().is_empty());
        for chunk in server_plain.chunks(7) {
            let sealed = server_session.seal(chunk).unwrap();
            stream.write_all(&wire::frame(&sealed).unwrap()).unwrap();
        }
    });

    let dir = test_dir("stream");
    let store = RecordingStore::new(dir.clone(), key);
    let mut writer = store.begin(recording_id).unwrap();
    let total = fetch_recording_blocking(&offer, &mut writer, true).unwrap();
    assert_eq!(total, plaintext.len() as u64);
    writer.finish().unwrap();
    server.join().unwrap();
    assert_eq!(store.read(recording_id).unwrap(), plaintext);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn recording_lan_client_rejects_empty_oversized_and_short_streams() {
    let key = [0x33u8; 32];
    let recording_id = "55555555-5555-4555-8555-555555555555";
    let dir = test_dir("reject");
    let store = RecordingStore::new(dir.clone(), key);

    let run_case = |chunks: Vec<&'static [u8]>, offered: usize| {
        let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
        let port = listener.local_addr().unwrap().port();
        let offer = RecordingLanOffer::parse(
            &json!({
                "recording": recording_id,
                "bytes": offered,
                "key": STANDARD.encode(key),
                "endpoints": [{"host": "127.0.0.1", "port": port}]
            }),
            true,
        )
        .unwrap();
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let proof_body = read_frame(&mut stream).unwrap();
            let mut server_session = sms_lan_session(&key, false);
            assert!(server_session.open(&proof_body).unwrap().is_empty());
            for chunk in chunks {
                let sealed = server_session.seal(chunk).unwrap();
                if stream.write_all(&wire::frame(&sealed).unwrap()).is_err() {
                    return;
                }
            }
            // Drop stream, either early or after sending all chunks.
        });
        let mut writer = store.begin(recording_id).unwrap();
        let result = fetch_recording_blocking(&offer, &mut writer, true);
        if result.is_ok() {
            writer.abort();
            panic!("expected transfer failure");
        }
        writer.abort();
        server.join().unwrap();
    };

    // Empty chunk.
    run_case(vec![b""], 4);
    // Chunk overruns offered plaintext size.
    run_case(vec![b"12345"], 4);
    // Stream ends before offered size.
    run_case(vec![b"123"], 4);
    // Truncated frame (server closes mid-frame).
    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let port = listener.local_addr().unwrap().port();
    let offer = RecordingLanOffer::parse(
        &json!({
            "recording": recording_id,
            "bytes": 4,
            "key": STANDARD.encode(key),
            "endpoints": [{"host": "127.0.0.1", "port": port}]
        }),
        true,
    )
    .unwrap();
    let server = thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let _ = read_frame(&mut stream);
        let _ = stream.write_all(&[0, 0, 0, 30, 1, 2, 3]);
    });
    let mut writer = store.begin(recording_id).unwrap();
    assert!(fetch_recording_blocking(&offer, &mut writer, true).is_err());
    writer.abort();
    server.join().unwrap();

    // Unreachable endpoint.
    let closed = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let closed_port = closed.local_addr().unwrap().port();
    drop(closed);
    let offer = RecordingLanOffer::parse(
        &json!({
            "recording": recording_id,
            "bytes": 4,
            "key": STANDARD.encode(key),
            "endpoints": [{"host": "127.0.0.1", "port": closed_port}]
        }),
        true,
    )
    .unwrap();
    let mut writer = store.begin(recording_id).unwrap();
    assert!(fetch_recording_blocking(&offer, &mut writer, true).is_err());
    writer.abort();

    // Framed stream with multiple frames arriving in a single read still works.
    let plaintext = b"abcdef";
    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let port = listener.local_addr().unwrap().port();
    let offer = RecordingLanOffer::parse(
        &json!({
            "recording": recording_id,
            "bytes": plaintext.len(),
            "key": STANDARD.encode(key),
            "endpoints": [{"host": "127.0.0.1", "port": port}]
        }),
        true,
    )
    .unwrap();
    let server = thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let proof = read_frame(&mut stream).unwrap();
        let mut session = sms_lan_session(&key, false);
        assert!(session.open(&proof).unwrap().is_empty());
        let mut payload = Vec::new();
        for chunk in [&b"abc"[..], &b"def"[..]] {
            payload.extend_from_slice(&wire::frame(&session.seal(chunk).unwrap()).unwrap());
        }
        stream.write_all(&payload).unwrap();
    });
    let mut writer = store.begin(recording_id).unwrap();
    assert_eq!(
        fetch_recording_blocking(&offer, &mut writer, true).unwrap(),
        6
    );
    writer.finish().unwrap();
    server.join().unwrap();
    assert_eq!(store.read(recording_id).unwrap(), plaintext);

    // Verify FrameReader reassembly helper accepts split headers/bodies.
    let mut reader = FrameReader::new();
    let mut frames = Vec::new();
    let framed = wire::frame(b"x").unwrap();
    reader
        .feed(&framed[..2], |body| frames.push(body.to_vec()))
        .unwrap();
    assert!(frames.is_empty());
    reader
        .feed(&framed[2..], |body| frames.push(body.to_vec()))
        .unwrap();
    assert_eq!(frames, vec![b"x".to_vec()]);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn recording_transfer_stops_when_cancelled() {
    let dir = test_dir("cancel");
    let store = RecordingStore::new(dir.clone(), [3u8; 32]);
    let recording_id = "88888888-8888-4888-8888-888888888888";
    let offer = RecordingLanOffer {
        recording: recording_id.to_owned(),
        bytes: 10,
        key: [4u8; 32],
        endpoints: vec!["127.0.0.1:9".parse().unwrap()],
    };
    let mut writer = store.begin(recording_id).unwrap();
    let cancel = AtomicBool::new(true);
    assert!(fetch_recording_blocking_cancellable(&offer, &mut writer, true, &cancel).is_err());
    cancel.store(false, Ordering::Relaxed);
    // No listener on port 9: once uncancelled it fails as unreachable rather
    // than returning the pre-cancelled error.
    assert!(fetch_recording_blocking_cancellable(&offer, &mut writer, true, &cancel).is_err());
    writer.abort();
    let _ = std::fs::remove_dir_all(&dir);
}
