mod common;

use base64::Engine;
use common::*;
use ezcall_protocol::pair::encode_qr;
use ezcall_protocol::wire::{self, make_hello, Session};
use ezcall_receiver::core::{ReceiverConfig, ReceiverSnapshot};
use ezcall_receiver::engine::ReceiverEngine;
use ezcall_receiver::events::ReceiverEvent;
use ezcall_receiver::store::Vault;
use ezcall_receiver::transport::{mock_pair, MockConfig, MockPeer};
use serde_json::{json, Value};
use std::net::{Ipv4Addr, SocketAddr, TcpListener};
use std::sync::{Arc, Mutex};
use std::time::Duration;

async fn recv_frame(peer: &mut MockPeer) -> Vec<u8> {
    tokio::time::timeout(Duration::from_secs(3), peer.recv_frame())
        .await
        .expect("timed out waiting for receiver frame")
        .expect("frame read error")
        .expect("receiver link closed")
}

async fn wait_event(
    engine: &mut ReceiverEngine,
    mut predicate: impl FnMut(&ReceiverEvent) -> bool,
) -> ReceiverEvent {
    tokio::time::timeout(Duration::from_secs(3), async {
        loop {
            let event = engine
                .next_event()
                .await
                .expect("engine event stream closed");
            if predicate(&event) {
                return event;
            }
        }
    })
    .await
    .expect("timed out waiting for event")
}

fn drain_events(engine: &mut ReceiverEngine) {
    while engine.try_next_event().is_some() {}
}

fn send_sealed(peer: &mut MockPeer, session: &mut Session, value: &Value) {
    let sealed = session.seal(&serde_json::to_vec(value).unwrap()).unwrap();
    peer.send_frame(&sealed).unwrap();
}

struct Harness {
    engine: ReceiverEngine,
    peer: MockPeer,
    session: Session,
    snapshot: ReceiverSnapshot,
    pair_state: Arc<Mutex<Option<ezcall_receiver::pairing::PairRecord>>>,
}

async fn connected_harness(
    config: ReceiverConfig,
    caps: Value,
    receiver_keys_present: bool,
) -> Harness {
    let vault = Vault::open_in_memory(&KEY).unwrap();
    let (store, pair_state) = SharedPairStore::new();
    let mut engine = ReceiverEngine::spawn(config, vault, store.boxed()).unwrap();
    engine.pair_with_qr(&encode_qr(&SECRET)).await.unwrap();
    let (transport, mut peer) = mock_pair(MockConfig {
        max_write_len: 20,
        receiver_keys_present,
    });
    engine.connect(Box::new(transport)).await.unwrap();
    let hello = recv_frame(&mut peer).await;
    if receiver_keys_present {
        assert_eq!(hello.len(), 82);
        assert!(wire::matches_receiver_hello(&SECRET, &hello));
    } else {
        assert_eq!(hello.len(), 66);
    }
    let (reply, mut session) = make_hello(&SECRET, &hello).unwrap();
    peer.send_frame_fragmented(&reply, 7).unwrap();
    let ready_body = recv_frame(&mut peer).await;
    let ready: Value = serde_json::from_slice(&session.open(&ready_body).unwrap()).unwrap();
    assert_eq!(ready["type"], "ready");
    assert_eq!(ready["rekey"], "1");
    let sealed_ready = session.seal(br#"{"type":"ready"}"#).unwrap();
    peer.send_frame_fragmented(&sealed_ready, 11).unwrap();
    wait_event(&mut engine, |event| {
        matches!(event, ReceiverEvent::Connected { rotated: true })
    })
    .await;

    let caps_frame = sender_frame(&mut session, &caps);
    peer.send_bytes_fragmented(&caps_frame, 13).unwrap();
    wait_event(&mut engine, |event| {
        matches!(event, ReceiverEvent::Capabilities(_))
    })
    .await;
    let sync_body = recv_frame(&mut peer).await;
    let sync: Value = serde_json::from_slice(&session.open(&sync_body).unwrap()).unwrap();
    assert_eq!(sync["type"], "sync");
    // Complete the initial sync so SMS read flushing is unblocked.
    let sync_id = sync["id"].as_str().unwrap().to_owned();
    send_sealed(
        &mut peer,
        &mut session,
        &json!({"type": "sync_begin", "id": sync_id}),
    );
    send_sealed(
        &mut peer,
        &mut session,
        &json!({"type": "sync_end", "id": sync_id, "smsCursor": "0:0"}),
    );
    wait_event(&mut engine, |event| {
        matches!(event, ReceiverEvent::SyncCompleted { more: false, .. })
    })
    .await;
    drain_events(&mut engine);
    let snapshot = engine.snapshot().await.unwrap();
    Harness {
        engine,
        peer,
        session,
        snapshot,
        pair_state,
    }
}

#[tokio::test]
async fn engine_handshake_user_action_disconnect_and_reconnect() {
    let mut h = connected_harness(ReceiverConfig::default(), capabilities(json!({})), true).await;
    assert!(h.snapshot.paired);
    assert_eq!(
        h.snapshot.connection,
        ezcall_receiver::core::ConnectionState::Connected
    );
    let saved = h.pair_state.lock().unwrap().clone().unwrap();
    assert_eq!(saved.secret, SECRET);
    let next = *h.session.rotation_key();
    assert_eq!(saved.next, Some(next));

    // Send an SMS through the public handle; inspect the chunked frame.
    let id = h
        .engine
        .send_sms("+989121234567", "engine hello", None)
        .await
        .unwrap();
    let request_body = recv_frame(&mut h.peer).await;
    let request: Value = serde_json::from_slice(&h.session.open(&request_body).unwrap()).unwrap();
    assert_eq!(request["type"], "sms_send");
    assert_eq!(request["id"], id);
    assert_eq!(request["body"], "engine hello");
    send_sealed(
        &mut h.peer,
        &mut h.session,
        &json!({"type": "sms_result", "id": id, "sent": true}),
    );
    let event = wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::SmsResult { sent: true, .. })
    })
    .await;
    match event {
        ReceiverEvent::SmsResult { id: result_id, .. } => assert_eq!(result_id, id),
        _ => unreachable!(),
    }
    // A successful send triggers a sync request.
    let sync_body = recv_frame(&mut h.peer).await;
    let sync: Value = serde_json::from_slice(&h.session.open(&sync_body).unwrap()).unwrap();
    assert_eq!(sync["type"], "sync");

    // Invalid user action returns a typed error without closing the link.
    assert!(matches!(
        h.engine.send_sms("bad", "x", None).await,
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));

    // Remote drop -> Disconnected event.
    h.peer.disconnect();
    let event = wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::Disconnected { .. })
    })
    .await;
    match event {
        ReceiverEvent::Disconnected { reason } => {
            assert_eq!(reason, ezcall_receiver::events::DisconnectReason::Remote);
        }
        _ => unreachable!(),
    }

    // Reconnect with a fresh MockTransport; the receiver offers both keys and
    // accepts the rotated key.
    let (transport2, mut peer2) = mock_pair(MockConfig {
        max_write_len: 23,
        receiver_keys_present: true,
    });
    h.engine.connect(Box::new(transport2)).await.unwrap();
    let hello2 = recv_frame(&mut peer2).await;
    assert_eq!(hello2.len(), 98);
    assert!(wire::matches_receiver_hello(&SECRET, &hello2));
    assert!(wire::matches_receiver_hello(&next, &hello2));
    let (reply2, mut session2) = make_hello(&next, &hello2).unwrap();
    peer2.send_frame(&reply2).unwrap();
    let ready_body = recv_frame(&mut peer2).await;
    let ready: Value = serde_json::from_slice(&session2.open(&ready_body).unwrap()).unwrap();
    assert_eq!(ready["rekey"], "1");
    let sealed_ready = session2.seal(br#"{"type":"ready"}"#).unwrap();
    peer2.send_frame(&sealed_ready).unwrap();
    wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::Connected { rotated: true })
    })
    .await;
    let saved = h.pair_state.lock().unwrap().clone().unwrap();
    assert_eq!(saved.secret, next);
    assert_eq!(saved.next, Some(*session2.rotation_key()));

    h.engine.disconnect().await.unwrap();
    wait_event(&mut h.engine, |event| {
        matches!(
            event,
            ReceiverEvent::Disconnected {
                reason: ezcall_receiver::events::DisconnectReason::Local
            }
        )
    })
    .await;
}

#[tokio::test]
async fn engine_recording_fetch_job_writes_encrypted_store() {
    let mut h = connected_harness(
        ReceiverConfig {
            device_name: "Test Desktop".to_owned(),
            allow_loopback_lan: true,
        },
        capabilities(json!({})),
        false,
    )
    .await;
    let request_id = h.engine.request_recordings().await.unwrap();
    let request_body = recv_frame(&mut h.peer).await;
    let request: Value = serde_json::from_slice(&h.session.open(&request_body).unwrap()).unwrap();
    assert_eq!(request["type"], "recordings");
    assert_eq!(request["id"], request_id);
    let recording_id = "55555555-5555-4555-8555-555555555555";
    send_sealed(
        &mut h.peer,
        &mut h.session,
        &json!({
            "type": "recordings_batch",
            "id": request_id,
            "items": [{
                "recording": recording_id,
                "call_id": "c1",
                "number": "+989121234567",
                "started_at": 1000,
                "ended_at": 2000,
                "duration_ms": 1000,
                "bytes": 123
            }]
        }),
    );
    wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::Recordings { .. })
    })
    .await;

    let plaintext = b"OggS-engine-recording".to_vec();
    let transfer_key = [0x44u8; 32];
    let listener = TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))).unwrap();
    let port = listener.local_addr().unwrap().port();
    let server_plain = plaintext.clone();
    let server = std::thread::spawn(move || {
        use std::io::{Read, Write};
        let (mut stream, _) = listener.accept().unwrap();
        let mut header = [0u8; 4];
        stream.read_exact(&mut header).unwrap();
        let len = u32::from_be_bytes(header) as usize;
        let mut proof = vec![0u8; len];
        stream.read_exact(&mut proof).unwrap();
        let mut server_session = wire::sms_lan_session(&transfer_key, false);
        assert!(server_session.open(&proof).unwrap().is_empty());
        for chunk in server_plain.chunks(5) {
            let sealed = server_session.seal(chunk).unwrap();
            stream.write_all(&wire::frame(&sealed).unwrap()).unwrap();
        }
    });

    let fetch_id = h.engine.fetch_recording(recording_id).await.unwrap();
    let fetch_body = recv_frame(&mut h.peer).await;
    let fetch: Value = serde_json::from_slice(&h.session.open(&fetch_body).unwrap()).unwrap();
    assert_eq!(fetch["type"], "recording_fetch");
    assert_eq!(fetch["id"], fetch_id);
    assert_eq!(fetch["recording"], recording_id);
    send_sealed(
        &mut h.peer,
        &mut h.session,
        &json!({
            "type": "recording_lan",
            "id": fetch_id,
            "recording": recording_id,
            "bytes": plaintext.len(),
            "key": base64::engine::general_purpose::STANDARD.encode(transfer_key),
            "endpoints": [{"host": "127.0.0.1", "port": port}]
        }),
    );
    let event = wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::RecordingDownloaded { .. })
    })
    .await;
    match event {
        ReceiverEvent::RecordingDownloaded {
            recording_id: id,
            bytes,
        } => {
            assert_eq!(id, recording_id);
            assert_eq!(bytes, plaintext.len() as u64);
        }
        _ => unreachable!(),
    }
    server.join().unwrap();
    assert_eq!(
        h.engine.read_recording(recording_id).await.unwrap(),
        plaintext
    );
    let snap = h.engine.snapshot().await.unwrap();
    assert!(snap.recording_download_id.is_none());
    assert!(snap.recording_download_error.is_none());
    h.engine.disconnect().await.unwrap();
}

#[tokio::test]
async fn engine_unpair_and_forget_clear_pairing() {
    let mut h = connected_harness(ReceiverConfig::default(), capabilities(json!({})), false).await;
    // Seed a live SMS, then unpair.
    send_sealed(
        &mut h.peer,
        &mut h.session,
        &json!({
            "type": "sms",
            "id": "m1",
            "address": "+989121234567",
            "body": "hi",
            "date": 10,
            "direction": "in",
            "row": 1
        }),
    );
    wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::SmsReceived { .. })
    })
    .await;
    let unpair_id = uuid::Uuid::new_v4().to_string();
    send_sealed(
        &mut h.peer,
        &mut h.session,
        &json!({"type": "unpair", "id": unpair_id}),
    );
    let ack_body = recv_frame(&mut h.peer).await;
    let ack: Value = serde_json::from_slice(&h.session.open(&ack_body).unwrap()).unwrap();
    assert_eq!(ack["type"], "unpair_ack");
    assert_eq!(ack["id"], unpair_id);
    wait_event(&mut h.engine, |event| {
        matches!(event, ReceiverEvent::Unpaired { .. })
    })
    .await;
    assert!(h.pair_state.lock().unwrap().is_none());
    let snap = h.engine.snapshot().await.unwrap();
    assert!(!snap.paired);
    assert!(snap.data.messages.is_empty());

    // Re-pair via QR then forget locally.
    h.engine.pair_with_qr(&encode_qr(&SECRET)).await.unwrap();
    // No transport connect: pairing is pending, not yet paired.
    let snap = h.engine.snapshot().await.unwrap();
    assert!(snap.pairing_pending);
    assert!(!snap.paired);
    h.engine.forget_pairing().await.unwrap();
    let snap = h.engine.snapshot().await.unwrap();
    assert!(!snap.pairing_pending);
    assert!(!snap.paired);
    assert!(matches!(
        h.engine.pair_with_qr("xcall:v1:bad").await,
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));
}
