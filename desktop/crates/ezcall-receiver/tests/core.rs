mod common;

use common::*;
use ezcall_protocol::wire::{self, make_hello};
use ezcall_receiver::core::CallControlAction;
use ezcall_receiver::events::{DisconnectReason, ReceiverEvent, SmsSendState};
use ezcall_receiver::model::SmsCursor;
use serde_json::{json, Value};

const NOW: i64 = 1_700_000_000_000;

fn connected_with_capabilities(
    caps: Value,
) -> (
    ezcall_receiver::core::ReceiverCore,
    std::sync::Arc<std::sync::Mutex<Option<ezcall_receiver::pairing::PairRecord>>>,
    ezcall_protocol::wire::Session,
    Value,
) {
    let (mut core, state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    let (mut session, ready) = handshake(&mut core, &SECRET, false, NOW);
    assert_eq!(ready["type"], "ready");
    let _ = core.take_events();
    send_event(&mut core, &mut session, caps, NOW);
    let sync = open_outbound(&mut core, &mut session);
    assert_eq!(sync["type"], "sync");
    (core, state, session, sync)
}

#[test]
fn handshake_ready_flags_and_rekey_rotation() {
    let (mut core, state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    assert!(core.is_pairing_pending());
    assert!(!core.has_pairing());
    let (session, ready) = handshake(&mut core, &SECRET, false, NOW);
    assert_eq!(ready["type"], "ready");
    assert_eq!(ready["rekey"], "1");
    assert_eq!(ready["unpair"], "1");
    assert_eq!(ready["ping_reply"], "1");
    assert_eq!(ready["sms_tombstones"], "1");
    assert_eq!(ready["device_name"], "EZcall Desktop");
    assert!(core.has_pairing());
    let snap = core.snapshot();
    assert!(snap.paired);
    assert!(!snap.pairing_pending);
    assert_eq!(
        snap.connection,
        ezcall_receiver::core::ConnectionState::Connected
    );
    let saved = state.lock().unwrap().clone().unwrap();
    let next1 = *session.rotation_key();
    assert_eq!(saved.secret, SECRET);
    assert_eq!(saved.next, Some(next1));
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Connected { rotated: true })));

    core.on_link_closed(NOW + 1, DisconnectReason::Remote);
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Disconnected { .. })));

    // Tagged hello includes the current key and pending rotation candidate.
    core.on_transport_connected(true).unwrap();
    let hello = one_outbound(&mut core);
    assert_eq!(hello.len(), 98);
    assert!(wire::matches_receiver_hello(&SECRET, &hello));
    assert!(wire::matches_receiver_hello(&next1, &hello));
    let (session2, ready2) = handshake_from_hello(&mut core, &next1, &hello, NOW + 2);
    assert_eq!(ready2["rekey"], "1");
    let next2 = *session2.rotation_key();
    let saved = state.lock().unwrap().clone().unwrap();
    assert_eq!(saved.secret, next1);
    assert_eq!(saved.next, Some(next2));
    assert_ne!(next1, next2);

    // Missed-ready recovery: Sender kept using next1 (its previous secret).
    core.on_link_closed(NOW + 3, DisconnectReason::Remote);
    core.on_transport_connected(true).unwrap();
    let hello = one_outbound(&mut core);
    assert_eq!(hello.len(), 98);
    assert!(wire::matches_receiver_hello(&next1, &hello));
    assert!(wire::matches_receiver_hello(&next2, &hello));
    let (_session3, ready3) = handshake_from_hello(&mut core, &next1, &hello, NOW + 4);
    assert_eq!(ready3["rekey"], "1");
    let saved = state.lock().unwrap().clone().unwrap();
    assert_eq!(saved.secret, next1);
    assert_eq!(saved.next, Some(*_session3.rotation_key()));
}

#[test]
fn untagged_legacy_hello_and_bad_proof_rejection() {
    let (mut core, state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    core.on_transport_connected(false).unwrap();
    let hello = one_outbound(&mut core);
    assert_eq!(hello.len(), 66);
    let (reply, mut session) = make_hello(&SECRET, &hello).unwrap();
    core.on_bytes(&wire::frame(&reply).unwrap(), NOW);
    let ready_body = one_outbound(&mut core);
    let ready: Value = serde_json::from_slice(&session.open(&ready_body).unwrap()).unwrap();
    assert_eq!(ready["rekey"], "1");

    // Wrong key proof is rejected and requests disconnect without changing pairing.
    core.on_link_closed(NOW + 1, DisconnectReason::Remote);
    core.on_transport_connected(false).unwrap();
    let hello = one_outbound(&mut core);
    let wrong = [0x99u8; 32];
    let (reply, _) = make_hello(&wrong, &hello).unwrap();
    core.on_bytes(&wire::frame(&reply).unwrap(), NOW + 2);
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::HandshakeFailed { .. })));
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Disconnected { .. })));
    assert!(core.take_disconnect_requested());
    assert_eq!(state.lock().unwrap().as_ref().unwrap().secret, SECRET);
}

#[test]
fn frame_fragmentation_and_malformed_frames() {
    let (mut core, _) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    core.on_transport_connected(false).unwrap();
    let hello = one_outbound(&mut core);
    let (reply, mut session) = make_hello(&SECRET, &hello).unwrap();
    let framed = wire::frame(&reply).unwrap();
    // Partial header and partial body: nothing processed until complete.
    core.on_bytes(&framed[..2], NOW);
    core.on_bytes(&framed[2..5], NOW);
    core.on_bytes(&framed[5..], NOW);
    let ready_body = one_outbound(&mut core);
    let ready: Value = serde_json::from_slice(&session.open(&ready_body).unwrap()).unwrap();
    assert_eq!(ready["type"], "ready");

    // Session ready fragmented byte-by-byte.
    let sealed_ready = session.seal(br#"{"type":"ready"}"#).unwrap();
    let framed_ready = wire::frame(&sealed_ready).unwrap();
    for byte in framed_ready {
        core.on_bytes(&[byte], NOW + 1);
    }
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Connected { .. })));

    // Zero length frame is rejected and drops the link.
    core.on_bytes(&[0, 0, 0, 0], NOW + 2);
    assert!(core.take_disconnect_requested());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Disconnected { .. })));
}

// This test is kept separate to avoid exposing a session from a helper tuple
// through an unsafe shortcut.
#[test]
fn counter_and_tamper_rejected() {
    let (mut core, _state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    let (mut session, _ready) = handshake(&mut core, &SECRET, false, NOW);
    let first = session.seal(br#"{"type":"capabilities"}"#).unwrap();
    let replay = session.seal(br#"{"type":"capabilities"}"#).unwrap();
    // Deliver counter 1 (replay) before counter 0.
    core.on_bytes(&wire::frame(&replay).unwrap(), NOW + 1);
    assert!(core.take_disconnect_requested());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Disconnected { .. })));
    let _ = first;

    // Tampered tag.
    let (mut core, _state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    let (mut session, _ready) = handshake(&mut core, &SECRET, false, NOW);
    let mut sealed = session.seal(br#"{"type":"ready"}"#).unwrap();
    let last = sealed.len() - 1;
    sealed[last] ^= 0x01;
    core.on_bytes(&wire::frame(&sealed).unwrap(), NOW + 1);
    assert!(core.take_disconnect_requested());

    // Malformed JSON inside an authentic sealed frame drops the session.
    let (mut core, _state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    let (mut session, _ready) = handshake(&mut core, &SECRET, false, NOW);
    let sealed = session.seal(b"not json").unwrap();
    core.on_bytes(&wire::frame(&sealed).unwrap(), NOW + 1);
    assert!(core.take_disconnect_requested());
}

#[test]
fn sync_pagination_commit_and_live_merge() {
    let (mut core, _state, mut session, sync1) =
        connected_with_capabilities(capabilities(json!({})));
    let id1 = sync1["id"].as_str().unwrap().to_owned();
    assert_eq!(sync1["watch"], true);
    assert_eq!(sync1["contact_photo"], true);
    assert_eq!(sync1["smsCursor"], "0:0");
    assert_eq!(sync1["smsWorkflow"], 1);
    assert_eq!(sync1["callHistory"], true);
    assert_eq!(sync1["callHistoryLimit"], 500);
    assert!(core.snapshot().syncing);
    assert!(core.snapshot().data.messages.is_empty());

    let deletion_id = "a".repeat(64);
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id1, "country": "ir"}),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_batch",
            "id": id1,
            "items": [
                {"id": "sms1", "address": "+989121234567", "body": "hello", "date": 100, "direction": "in", "row": 10},
                {"id": "sms2", "address": "+989121234567", "body": "sent", "date": 150, "direction": "out", "row": 11},
                {"id": "bad", "direction": "sideways"}
            ]
        }),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_deleted_batch",
            "id": id1,
            "ids": [deletion_id],
            "rows": [{"id": deletion_id, "row": 7, "legacy": deletion_id}]
        }),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "contacts_batch",
            "id": id1,
            "items": [
                {"id": "c1", "name": "Zara", "numbers": ["+989121234567"], "contactKey": "b".repeat(64), "revision": "c".repeat(64), "photo": "abcd"},
                {"id": "device:x", "name": "Local", "numbers": ["1"]},
                {"id": "bad-contact"}
            ]
        }),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "calls_batch",
            "id": id1,
            "items": [
                {"id": "history:1", "address": "+989121234567", "date": 1200, "state": "ended", "duration": 20, "direction": "in", "missed": false},
                {"id": "history:2", "address": "", "date": 1300, "state": "ended", "duration": 3, "direction": "in", "disposition": "rejected"}
            ]
        }),
        NOW,
    );
    // Live SMS during the sync is staged and merged at commit.
    send_event(
        &mut core,
        &mut session,
        sms_json("live1", "+989121234567", "live", 180, 12, "in"),
        NOW,
    );
    // Uncommitted stage: no sync messages in the snapshot yet, but live sms is stored.
    let mid = core.snapshot().data;
    assert!(mid.messages.iter().any(|sms| sms.id == "live1"));
    assert!(!mid.messages.iter().any(|sms| sms.id == "sms1"));

    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sync_end",
            "id": id1,
            "smsCursor": "200:20",
            "moreSMS": true,
            "contactsVersion": "d".repeat(64),
            "callHistoryVersion": "e".repeat(64)
        }),
        NOW + 1,
    );
    let snap = core.snapshot();
    assert!(snap.syncing, "moreSMS starts the next sync automatically");
    assert_eq!(snap.data.country, "IR");
    assert_eq!(snap.data.messages.len(), 3);
    assert!(snap.data.messages.iter().all(|sms| sms.id != "bad"));
    assert!(snap.data.sms_local.deleted_rows[&deletion_id].contains(&7));
    assert_eq!(snap.data.contacts.len(), 1);
    assert_eq!(snap.data.contacts[0].name, "Zara");
    assert_eq!(snap.data.contacts[0].photo.as_deref(), Some("abcd"));
    assert_eq!(snap.data.imported_calls.len(), 2);
    assert_eq!(
        snap.data
            .imported_calls
            .iter()
            .find(|c| c.id == "history:2")
            .unwrap()
            .kind,
        Some(ezcall_receiver::model::CallKind::Rejected)
    );
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SyncCompleted { more: true, .. })));
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SyncStarted { .. })));

    let sync2 = open_outbound(&mut core, &mut session);
    assert_eq!(sync2["type"], "sync");
    assert_eq!(sync2["smsCursor"], "200:20");
    assert_eq!(sync2["contactsVersion"], "d".repeat(64));
    assert_eq!(sync2["callHistoryVersion"], "e".repeat(64));
    let id2 = sync2["id"].as_str().unwrap().to_owned();
    assert_ne!(id1, id2);

    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id2}),
        NOW + 2,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_batch",
            "id": id2,
            "items": [
                {"id": "sms3", "address": "+989121234567", "body": "thirty", "date": 300, "direction": "in", "row": 30}
            ]
        }),
        NOW + 2,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_unread_batch", "id": id2, "rows": [30]}),
        NOW + 2,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sync_end",
            "id": id2,
            "smsCursor": "300:30",
            "moreSMS": false,
            "smsReadFloor": "0:0",
            "smsReadCeiling": "300:30"
        }),
        NOW + 3,
    );
    let snap = core.snapshot();
    assert!(!snap.syncing);
    assert!(!snap.sync_failed);
    assert_eq!(snap.data.sms_cursor, SmsCursor::decode("300:30"));
    assert_eq!(snap.data.last_synced_at, Some(NOW + 3));
    assert_eq!(snap.data.messages.len(), 4);
    let sms3 = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == "sms3")
        .unwrap();
    assert_eq!(sms3.read, Some(false));
    let sms1 = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == "sms1")
        .unwrap();
    assert_eq!(sms1.read, Some(true));
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SyncCompleted { more: false, .. })));
}

#[test]
fn sync_malformed_frames_reject_without_committing() {
    let (mut core, _state, mut session, sync1) =
        connected_with_capabilities(capabilities(json!({})));
    let id = sync1["id"].as_str().unwrap().to_owned();
    // Batch before sync_begin is invalid.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_batch", "id": id, "items": [sms_json("x", "1", "x", 1, 1, "in")]}),
        NOW,
    );
    assert!(core.snapshot().sync_failed);
    assert!(core.snapshot().data.messages.is_empty());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SyncFailed { .. })));

    // New sync; complete a page to establish cursor "100:10".
    core.request_sync(NOW + 1);
    let sync = open_outbound(&mut core, &mut session);
    let id = sync["id"].as_str().unwrap().to_owned();
    assert_eq!(sync["smsCursor"], "0:0");
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id}),
        NOW + 2,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_batch",
            "id": id,
            "items": [sms_json("ok1", "+989121234567", "ok", 100, 10, "in")]
        }),
        NOW + 2,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": id, "smsCursor": "100:10", "contactsVersion": "f".repeat(64)}),
        NOW + 3,
    );
    assert_eq!(core.snapshot().data.messages.len(), 1);

    // Decreasing cursor is rejected and data stays untouched.
    core.request_sync(NOW + 4);
    let sync = open_outbound(&mut core, &mut session);
    let id = sync["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id}),
        NOW + 5,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_batch",
            "id": id,
            "items": [sms_json("ok2", "+989121234567", "bad", 50, 5, "in")]
        }),
        NOW + 5,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": id, "smsCursor": "50:5"}),
        NOW + 6,
    );
    let snap = core.snapshot();
    assert!(snap.sync_failed);
    assert_eq!(snap.data.messages.len(), 1);
    assert!(snap.data.messages[0].id == "ok1");
    let _ = core.take_events();

    // Invalid contactsVersion digest, invalid call history state, invalid
    // deletion id, invalid unread row, missing cursor on moreSMS, and malformed
    // sync_end bounds all fail cleanly.
    let cases: Vec<(&str, Value)> = vec![
        (
            "contactsVersion",
            json!({"type": "sync_end", "id": "ID", "contactsVersion": "not-a-digest"}),
        ),
        (
            "calls_batch",
            json!({
                "type": "calls_batch",
                "id": "ID",
                "items": [{"id": "history:1", "address": "", "date": 1, "state": "active", "duration": 1, "direction": "in"}]
            }),
        ),
        (
            "sms_deleted_batch",
            json!({"type": "sms_deleted_batch", "id": "ID", "ids": ["UPPERCASE"]}),
        ),
        (
            "sms_unread_batch",
            json!({"type": "sms_unread_batch", "id": "ID", "rows": [0]}),
        ),
        (
            "readbounds",
            json!({
                "type": "sync_end",
                "id": "ID",
                "smsCursor": "110:11",
                "smsReadFloor": "200:0",
                "smsReadCeiling": "100:0"
            }),
        ),
        (
            "readstate_more",
            json!({
                "type": "sync_end",
                "id": "ID",
                "smsCursor": "110:11",
                "moreSMS": true,
                "smsReadFloor": "0:0",
                "smsReadCeiling": "110:11"
            }),
        ),
    ];
    for (label, packet) in cases {
        let before = core.snapshot();
        core.request_sync(NOW + 20);
        let sync = open_outbound(&mut core, &mut session);
        let req_id = sync["id"].as_str().unwrap().to_owned();
        let kind = packet["type"].as_str().unwrap().to_owned();
        let mut body = packet.as_object().cloned().unwrap_or_default();
        body.remove("id");
        body.insert("id".to_owned(), Value::String(req_id.clone()));
        let begin = json!({"type": "sync_begin", "id": req_id});
        send_event(&mut core, &mut session, begin, NOW + 21);
        send_event(
            &mut core,
            &mut session,
            json!({
                "type": "sms_batch",
                "id": req_id,
                "items": [sms_json("page", "+989121234567", "p", 105, 15, "in")]
            }),
            NOW + 21,
        );
        if kind != "sync_end" {
            let typed = {
                let mut body = packet.as_object().cloned().unwrap();
                body.insert("type".to_owned(), Value::String(kind.clone()));
                body.insert("id".to_owned(), Value::String(req_id.clone()));
                Value::Object(body)
            };
            send_event(&mut core, &mut session, typed, NOW + 21);
        } else {
            let end = Value::Object(body);
            send_event(&mut core, &mut session, end, NOW + 22);
        }
        let after = core.snapshot();
        assert!(after.sync_failed, "case {label} should fail");
        assert_eq!(
            after.data.messages, before.data.messages,
            "case {label} must not commit"
        );
        let _ = core.take_events();
    }
}

#[test]
fn contacts_snapshot_version_and_clear() {
    let (mut core, _state, mut session, sync1) =
        connected_with_capabilities(capabilities(json!({})));
    let id1 = sync1["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id1}),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "contacts_batch",
            "id": id1,
            "items": [
                {"id": "c2", "name": "beta", "numbers": ["1"], "revision": "a".repeat(64)},
                {"id": "c1", "name": "Alpha", "numbers": ["2"]}
            ]
        }),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": id1, "smsCursor": "10:1", "contactsVersion": "1".repeat(64)}),
        NOW + 1,
    );
    let snap = core.snapshot();
    assert_eq!(snap.data.contacts.len(), 2);
    assert_eq!(snap.data.contacts[0].name, "Alpha");
    assert_eq!(snap.data.contacts_version, Some("1".repeat(64)));
    let _ = core.take_events();

    // New version with no contacts clears the snapshot.
    core.request_sync(NOW + 2);
    let sync2 = open_outbound(&mut core, &mut session);
    assert_eq!(sync2["contactsVersion"], "1".repeat(64));
    let id2 = sync2["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id2}),
        NOW + 3,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": id2, "smsCursor": "20:2", "contactsVersion": "2".repeat(64)}),
        NOW + 3,
    );
    let snap = core.snapshot();
    assert!(snap.data.contacts.is_empty());
    assert_eq!(snap.data.contacts_version, Some("2".repeat(64)));
    let _ = core.take_events();

    // Omitting contactsVersion leaves contacts intact in an incremental sync.
    core.request_sync(NOW + 4);
    let sync3 = open_outbound(&mut core, &mut session);
    let id3 = sync3["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": id3}),
        NOW + 5,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": id3, "smsCursor": "30:3"}),
        NOW + 5,
    );
    let snap = core.snapshot();
    assert_eq!(snap.data.contacts_version, Some("2".repeat(64)));

    // Revoking contact sharing clears contacts and version.
    send_event(
        &mut core,
        &mut session,
        capabilities(json!({"contacts": false, "incremental_sync": false})),
        NOW + 6,
    );
    let snap = core.snapshot();
    assert!(snap.data.contacts.is_empty());
    assert!(snap.data.contacts_version.is_none());
    assert!(!snap.capabilities.unwrap().incremental_sync);
    let _ = open_outbound(&mut core, &mut session); // new sync request
}

#[test]
fn sms_send_validation_results_and_status_recovery() {
    let (mut core, _state, mut session, sync) =
        connected_with_capabilities(capabilities(json!({})));
    complete_initial_sync(&mut core, &mut session, &sync, NOW);
    let _ = core.take_events();

    assert!(matches!(
        core.send_sms("", "hi", None, NOW),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));
    assert!(matches!(
        core.send_sms("+989121234567", "   ", None, NOW),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));
    let long = "x".repeat(1025);
    assert!(matches!(
        core.send_sms("+989121234567", &long, None, NOW),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));
    assert!(matches!(
        core.send_sms("123", "hi", None, NOW),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));

    let id = core
        .send_sms("09121234567", "hello world", Some(3), NOW)
        .unwrap();
    assert!(core.snapshot().pending_sms.is_some());
    let request = open_outbound(&mut core, &mut session);
    assert_eq!(request["type"], "sms_send");
    assert_eq!(request["id"], id);
    assert_eq!(request["address"], "09121234567");
    assert_eq!(request["body"], "hello world");
    assert_eq!(request["sim"], 3);
    assert!(matches!(
        core.send_sms("+989121234567", "second", None, NOW),
        Err(ezcall_receiver::error::ReceiverError::Busy(_))
    ));
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SmsSendPending { .. })));

    // Failure result surfaces the Sender message.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_result", "id": id, "sent": false, "message": "no service"}),
        NOW + 1,
    );
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsResult {
            sent: false,
            message: Some(message),
            unconfirmed: false,
            ..
        } if message == "no service"
    )));
    assert!(core.snapshot().pending_sms.is_none());

    // Success with message_id stores the confirmed copy and triggers sync.
    let id = core
        .send_sms("+989121234567", "again", None, NOW + 2)
        .unwrap();
    let _request = open_outbound(&mut core, &mut session);
    let message_id = "9".repeat(64);
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_result", "id": id, "sent": true, "message_id": message_id}),
        NOW + 3,
    );
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsResult {
            sent: true,
            message_id: Some(mid),
            ..
        } if *mid == message_id
    )));
    let snap = core.snapshot();
    let stored = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == message_id)
        .unwrap();
    assert_eq!(stored.confirmed_request.as_deref(), Some(id.as_str()));
    let sync = open_outbound(&mut core, &mut session);
    assert_eq!(sync["type"], "sync");

    // Status timeout: checking then unconfirmed.
    let _ = core.take_events();
    let id = core
        .send_sms("+989121234567", "timeout", None, NOW + 10)
        .unwrap();
    let _ = open_outbound(&mut core, &mut session);
    core.tick(NOW + 10 + 30_001);
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsSendStatus {
            state: SmsSendState::Checking,
            ..
        }
    )));
    let status = open_outbound(&mut core, &mut session);
    assert_eq!(status["type"], "sms_status");
    assert_eq!(status["id"], id);
    core.tick(NOW + 10 + 30_000 + 35_001);
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsResult {
            sent: false,
            unconfirmed: true,
            ..
        }
    )));
    assert!(core.snapshot().pending_sms.is_none());

    // sms_status unknown resolves immediately as unconfirmed.
    let id = core
        .send_sms("+989121234567", "unknown", None, NOW + 100)
        .unwrap();
    let _ = open_outbound(&mut core, &mut session);
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_status", "id": id, "state": "unknown"}),
        NOW + 101,
    );
    assert!(core.snapshot().pending_sms.is_none());
    assert!(core.take_events().iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsResult {
            sent: false,
            unconfirmed: true,
            ..
        }
    )));
}

#[test]
fn sms_send_recovery_on_reconnect_and_capability_gate() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({"send_sms": false})));
    assert!(matches!(
        core.send_sms("+989121234567", "x", None, NOW),
        Err(ezcall_receiver::error::ReceiverError::Unsupported(_))
    ));
    // Capabilities enabling send_sms; in-flight request persists for recovery.
    send_event(
        &mut core,
        &mut session,
        capabilities(json!({"send_sms": true})),
        NOW + 1,
    );
    let _ = core.take_events();
    // Consume any restart sync request.
    if !core.take_outbound().is_empty() {
        // open_outbound would expect exactly one.
    }
    // Use fresh connected rig instead to avoid consuming unknown frames.
    let (mut core, _state) = new_core();
    core.set_pairing_secret(SECRET).unwrap();
    let (mut session, _ready) = handshake(&mut core, &SECRET, false, NOW);
    let _ = core.take_events();
    send_event(&mut core, &mut session, capabilities(json!({})), NOW);
    let _ = open_outbound(&mut core, &mut session);
    let id = core
        .send_sms("+989121234567", "recover", None, NOW + 2)
        .unwrap();
    let _ = open_outbound(&mut core, &mut session);
    // Drop while recoverable (sms_status true): pending survives.
    core.on_link_closed(NOW + 3, DisconnectReason::Remote);
    assert_eq!(
        core.snapshot().pending_sms.as_ref().map(|p| p.id.as_str()),
        Some(id.as_str())
    );
    let _ = core.take_events();
    let next = *session.rotation_key();
    let (mut session2, _ready) = handshake(&mut core, &next, false, NOW + 4);
    let _ = core.take_events();
    send_event(&mut core, &mut session2, capabilities(json!({})), NOW + 5);
    let outbound = core.take_outbound();
    // call_resume/sync requests plus sms_status.
    let mut found_status = None;
    for body in outbound {
        let value: Value = serde_json::from_slice(&session2.open(&body).unwrap()).unwrap();
        if value["type"] == "sms_status" {
            found_status = Some(value);
        }
    }
    let status = found_status.expect("sms_status after reconnect");
    assert_eq!(status["id"], id);
}

#[test]
fn sms_read_flow_and_partial_result() {
    let (mut core, _state, mut session, sync) =
        connected_with_capabilities(capabilities(json!({})));
    complete_initial_sync(&mut core, &mut session, &sync, NOW);
    let _ = core.take_events();
    // Live inbox message with provider row; read state explicitly false.
    send_event(
        &mut core,
        &mut session,
        sms_json("m1", "+989121234567", "hi", 100, 10, "in"),
        NOW,
    );
    let snap = core.snapshot();
    let m1 = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == "m1")
        .unwrap();
    assert_eq!(m1.read, Some(false));

    let changed = core
        .mark_sms_read(&["m1".to_owned()], true, NOW + 1)
        .unwrap();
    assert_eq!(changed, vec!["m1".to_owned()]);
    let snap = core.snapshot();
    assert_eq!(snap.data.sms_local.read.get("m1"), Some(&true));
    assert!(snap.data.sms_local.pending.contains("m1"));
    let read_req = open_outbound(&mut core, &mut session);
    assert_eq!(read_req["type"], "sms_read");
    assert_eq!(read_req["read"], true);
    assert_eq!(read_req["items"][0]["id"], "m1");
    assert_eq!(read_req["items"][0]["row"], 10);
    let req_id = read_req["id"].as_str().unwrap().to_owned();

    // Full confirmation updates the message and clears pending/read overrides.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_read_result", "id": req_id, "applied": ["m1"]}),
        NOW + 2,
    );
    let snap = core.snapshot();
    assert_eq!(snap.data.messages[0].read, Some(true));
    assert!(!snap.data.sms_local.read.contains_key("m1"));
    assert!(!snap.data.sms_local.pending.contains("m1"));

    // Partial result with two messages: one applied, one unconfirmed.
    send_event(
        &mut core,
        &mut session,
        sms_json("m2", "+989121234567", "second", 200, 20, "in"),
        NOW + 3,
    );
    send_event(
        &mut core,
        &mut session,
        sms_json("m3", "+989121234567", "third", 300, 30, "in"),
        NOW + 3,
    );
    let changed = core
        .mark_sms_read(&["m2".to_owned(), "m3".to_owned()], true, NOW + 4)
        .unwrap();
    assert_eq!(changed.len(), 2);
    let req = open_outbound(&mut core, &mut session);
    assert_eq!(req["type"], "sms_read");
    assert_eq!(req["items"].as_array().unwrap().len(), 2);
    let req_id = req["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_read_result", "id": req_id, "applied": ["m2"]}),
        NOW + 5,
    );
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SmsReadIssue { .. })));
    let snap = core.snapshot();
    let m2 = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == "m2")
        .unwrap();
    let m3 = snap
        .data
        .messages
        .iter()
        .find(|sms| sms.id == "m3")
        .unwrap();
    assert_eq!(m2.read, Some(true));
    assert_eq!(m3.read, Some(false));
    assert!(!snap.data.sms_local.pending.contains("m2"));
    assert!(!snap.data.sms_local.pending.contains("m3"));
}

#[test]
fn sms_delete_batching_tombstones_and_malformed_receipts() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    // Seed 51 inbox messages so deletion splits into batches of 50 + 1.
    for index in 0..51 {
        send_event(
            &mut core,
            &mut session,
            sms_json(
                &format!("m{index}"),
                "+989121234567",
                &format!("body {index}"),
                NOW + index,
                index + 1,
                "in",
            ),
            NOW,
        );
    }
    let _ = core.take_events();
    let ids: Vec<String> = (0..51).map(|i| format!("m{i}")).collect();
    core.delete_sms(&ids, NOW + 10).unwrap();
    let first = open_outbound(&mut core, &mut session);
    assert_eq!(first["type"], "sms_delete");
    assert_eq!(first["items"].as_array().unwrap().len(), 50);
    let req1 = first["id"].as_str().unwrap().to_owned();
    let applied1: Vec<String> = first["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().to_owned())
        .collect();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_delete_result", "id": req1, "applied": applied1}),
        NOW + 11,
    );
    let second = open_outbound(&mut core, &mut session);
    assert_eq!(second["type"], "sms_delete");
    assert_eq!(second["items"].as_array().unwrap().len(), 1);
    let req2 = second["id"].as_str().unwrap().to_owned();
    let applied2: Vec<String> = second["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().to_owned())
        .collect();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_delete_result", "id": req2, "applied": applied2}),
        NOW + 12,
    );
    let snap = core.snapshot();
    assert!(snap.data.messages.is_empty());
    assert_eq!(snap.data.sms_local.deleted.len(), 51);
    assert!(core.take_events().iter().any(|event| matches!(
        event,
        ReceiverEvent::SmsDeleteResult { ok: true, applied, .. } if applied.len() == 51
    )));

    // Receipt tombstone with id alias removes the message and records row.
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let digest = "d".repeat(64);
    let orig = "c".repeat(64);
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms",
            "id": orig,
            "address": "+989121234567",
            "body": "tomb",
            "date": NOW,
            "direction": "in",
            "row": 5
        }),
        NOW,
    );
    // Alias row 5 under a new digest id; legacy 64-hex id identifies the old row.
    core.delete_sms(std::slice::from_ref(&orig), NOW + 1)
        .unwrap();
    let req = open_outbound(&mut core, &mut session);
    let req_id = req["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_delete_result",
            "id": req_id,
            "applied": [orig.clone()],
            "rows": [{"id": digest, "row": 5, "legacy": orig}]
        }),
        NOW + 2,
    );
    let snap = core.snapshot();
    assert!(snap.data.messages.is_empty());
    assert!(snap.data.sms_local.deleted.contains(&digest));
    assert!(snap
        .data
        .sms_local
        .deleted_rows
        .get(&orig)
        .is_some_and(|rows| rows.contains(&5)));
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SmsDeleteResult { ok: true, .. })));

    // A malformed receipt list aborts the deletion without removing messages.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms", "id": "keep", "address": "+1", "body": "x", "date": NOW, "direction": "in", "row": 9}),
        NOW + 3,
    );
    core.delete_sms(&["keep".to_owned()], NOW + 4).unwrap();
    let req = open_outbound(&mut core, &mut session);
    let req_id = req["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sms_delete_result",
            "id": req_id,
            "applied": ["keep"],
            "rows": [{"id": "bad", "row": 0}]
        }),
        NOW + 5,
    );
    let snap = core.snapshot();
    assert!(snap.data.messages.iter().any(|sms| sms.id == "keep"));
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SmsDeleteResult { ok: false, .. })));
}

#[test]
fn call_flow_actions_errors_and_dtmf_gating() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let call_id = "11111111-1111-4111-8111-111111111111";
    send_event(
        &mut core,
        &mut session,
        call_json(call_id, "+989121234567", 1000, "ringing", "in"),
        NOW,
    );
    let snap = core.snapshot();
    assert_eq!(snap.active_call.as_ref().unwrap().id, call_id);
    assert_eq!(
        snap.active_call.as_ref().unwrap().kind,
        Some(ezcall_receiver::model::CallKind::Incoming)
    );
    assert!(core.take_events().iter().any(|event| matches!(
        event,
        ReceiverEvent::CallUpdated { call, .. } if call.id == call_id
    )));

    core.answer_call(call_id, NOW + 1).unwrap();
    let sent = open_outbound(&mut core, &mut session);
    assert_eq!(sent["type"], "call_answer");
    assert_eq!(sent["id"], call_id);
    assert!(core.snapshot().pending_call.is_some());
    send_event(
        &mut core,
        &mut session,
        call_json(call_id, "+989121234567", 1000, "active", "in"),
        NOW + 2,
    );
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::CallActionCompleted { command, state, .. }
            if command == "call_answer" && *state == ezcall_receiver::model::CallState::Active
    )));
    assert!(core.snapshot().pending_call.is_none());

    // Legacy non-managed DTMF is refused because no audio bridge is implemented.
    assert!(matches!(
        core.send_dtmf(call_id, "5", NOW + 3),
        Err(ezcall_receiver::error::ReceiverError::Unsupported(_))
    ));
    assert!(matches!(
        core.send_dtmf(call_id, "x", NOW + 3),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));

    // Ended event updates history.
    send_event(
        &mut core,
        &mut session,
        call_json(call_id, "+989121234567", 1000, "ended", "in"),
        NOW + 4,
    );
    let snap = core.snapshot();
    assert!(snap.active_call.is_none());

    // Dial creates a request ID and tracks pending until dialing/active/ended.
    let request = core.dial("09120000000", Some(1), NOW + 5).unwrap();
    let dial = open_outbound(&mut core, &mut session);
    assert_eq!(dial["type"], "call_dial");
    assert_eq!(dial["id"], request);
    assert_eq!(dial["address"], "09120000000");
    assert_eq!(dial["sim"], 1);
    // Quick end of a dialing call is accepted and hides dialing state updates.
    core.end_call(&request, NOW + 6).unwrap();
    let end = open_outbound(&mut core, &mut session);
    assert_eq!(end["type"], "call_end");
    assert_eq!(end["id"], request);
    send_event(
        &mut core,
        &mut session,
        call_json(&request, "09120000000", NOW + 6, "dialing", "out"),
        NOW + 7,
    );
    assert!(core.snapshot().pending_call.is_some());

    // call_error clears pending and surfaces detail.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "call_error", "id": request, "message": "Telecom rejected"}),
        NOW + 8,
    );
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::CallError { call_id: Some(id), message } if *id == request && message == "Telecom rejected"
    )));
    assert!(core.snapshot().pending_call.is_none());

    // end_call disabled by capabilities end_call:false.
    send_event(
        &mut core,
        &mut session,
        capabilities(json!({"end_call": false})),
        NOW + 9,
    );
    let _ = core.take_outbound(); // sync request
    send_event(
        &mut core,
        &mut session,
        call_json(
            "22222222-2222-4222-8222-222222222222",
            "+1",
            NOW + 10,
            "ringing",
            "in",
        ),
        NOW + 10,
    );
    assert!(matches!(
        core.end_call("22222222-2222-4222-8222-222222222222", NOW + 11),
        Err(ezcall_receiver::error::ReceiverError::Unsupported(_))
    ));
}

#[test]
fn call_control_managed_calls_and_recovery_resume() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let call_id = "33333333-3333-4333-8333-333333333333";
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "call",
            "id": call_id,
            "address": "+989121234567",
            "date": 2000,
            "state": "active",
            "managed": true,
            "owner": "receiver",
            "hold": true,
            "take": false,
            "incoming": false,
            "call_control": true
        }),
        NOW,
    );
    let snap = core.snapshot();
    assert_eq!(snap.managed_calls.len(), 1);
    assert_eq!(snap.active_call.as_ref().unwrap().id, call_id);

    core.call_control(call_id, CallControlAction::Hold, NOW + 1)
        .unwrap();
    let hold = open_outbound(&mut core, &mut session);
    assert_eq!(hold["type"], "call_control");
    assert_eq!(hold["id"], call_id);
    assert_eq!(hold["action"], "hold");
    // Resume is invalid while active.
    assert!(matches!(
        core.call_control(call_id, CallControlAction::Resume, NOW + 2),
        Err(ezcall_receiver::error::ReceiverError::InvalidInput(_))
    ));
    // DTMF on an owned active managed call is allowed.
    core.send_dtmf(call_id, "#", NOW + 3).unwrap();
    let dtmf = open_outbound(&mut core, &mut session);
    assert_eq!(dtmf["type"], "call_dtmf");
    assert_eq!(dtmf["id"], call_id);
    assert_eq!(dtmf["digit"], "#");

    // Dropping the link retains recovery; reconnect sends call_resume once.
    core.on_link_closed(NOW + 4, DisconnectReason::Remote);
    assert!(core.snapshot().call_recovery.is_some());
    let _ = core.take_events();
    let next = *session.rotation_key();
    let (mut session2, _ready) = handshake(&mut core, &next, false, NOW + 5);
    let _ = core.take_events();
    // Reconnected but capabilities not yet sent: no resume yet.
    send_event(&mut core, &mut session2, capabilities(json!({})), NOW + 6);
    let outbound = core.take_outbound();
    let mut resume = None;
    let mut sync_request = None;
    for body in outbound {
        let value: Value = serde_json::from_slice(&session2.open(&body).unwrap()).unwrap();
        match value["type"].as_str() {
            Some("call_resume") => resume = Some(value),
            Some("sync") => sync_request = Some(value),
            _ => {}
        }
    }
    let resume = resume.expect("call_resume sent on reconnect");
    assert_eq!(resume["id"], call_id);
    assert_eq!(resume["audio"], "0");
    assert!(sync_request.is_some());
    assert!(core.snapshot().call_recovery.as_ref().unwrap().requested);

    send_event(
        &mut core,
        &mut session2,
        json!({"type": "call_resumed", "id": call_id, "audio": false}),
        NOW + 7,
    );
    let events = core.take_events();
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::CallResumed { call_id: resumed, audio: false } if resumed == call_id
    )));
    assert!(core.snapshot().call_recovery.is_none());
    assert_eq!(core.snapshot().active_call.as_ref().unwrap().id, call_id);
}

#[test]
fn decline_call_with_sms_and_sender_status() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let call_id = "44444444-4444-4444-8444-444444444444";
    send_event(
        &mut core,
        &mut session,
        call_json(call_id, "+989121234567", NOW, "ringing", "in"),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "sender_status",
            "battery": 42,
            "network_allowed": true,
            "internet": true,
            "wifi_tools": true,
            "wifi": false,
            "cellular_signal": 3,
            "phone_tools": {"phone_allowed": true, "find": true},
            "sim_routes": {
                "lines": [
                    {"id": 1, "label": "SIM 1", "calls": true},
                    {"id": 2, "label": "SIM 2", "calls": false},
                    {"id": 1, "label": "dupe", "calls": true}
                ],
                "call_default": 1,
                "sms_default": 2,
                "configured": 1,
                "call_selection_required": false
            }
        }),
        NOW,
    );
    let snap = core.snapshot();
    let status = snap.sender_status.as_ref().unwrap();
    assert_eq!(status.battery, Some(42));
    assert_eq!(status.internet, Some(true));
    assert_eq!(status.wifi, Some(false));
    assert_eq!(status.cellular_signal, Some(3));
    assert!(status.phone_tools.is_some());
    let routes = status.sim_routes.as_ref().unwrap();
    assert_eq!(routes.lines.len(), 2);
    assert_eq!(routes.default(true), Some(1));
    assert_eq!(routes.default(false), Some(1));
    assert!(!routes.requires_call_selection());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::SenderStatus(_))));

    let request_id = core
        .decline_call_with_sms(call_id, "Cannot talk", NOW + 1)
        .unwrap();
    let request = open_outbound(&mut core, &mut session);
    assert_eq!(request["type"], "call_decline_sms");
    assert_eq!(request["id"], request_id);
    assert_eq!(request["call"], call_id);
    assert_eq!(request["address"], "+989121234567");
    assert_eq!(request["body"], "Cannot talk");
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sms_result", "id": request_id, "sent": true}),
        NOW + 2,
    );
    assert!(core.snapshot().pending_sms.is_none());
}

#[test]
fn recordings_metadata_parse_and_errors() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let request_id = core.request_recordings(NOW).unwrap();
    let request = open_outbound(&mut core, &mut session);
    assert_eq!(request["type"], "recordings");
    assert_eq!(request["id"], request_id);
    assert!(core.snapshot().recordings_loading);
    let recording_id = "55555555-5555-4555-8555-555555555555";
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "recordings_batch",
            "id": request_id,
            "items": [
                {
                    "recording": recording_id,
                    "call_id": "call-1",
                    "number": "+989121234567",
                    "name": "Mom",
                    "direction": "in",
                    "sim": 1,
                    "started_at": 1000,
                    "ended_at": 2000,
                    "duration_ms": 1000,
                    "bytes": 12345
                },
                {"recording": "bad"}
            ]
        }),
        NOW + 1,
    );
    let snap = core.snapshot();
    assert!(!snap.recordings_loading);
    let items = snap.recordings.as_ref().unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0].recording, recording_id);
    assert_eq!(items[0].name.as_deref(), Some("Mom"));
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Recordings { items } if items.len() == 1)));

    // Fetch a recording; recording_error maps to a download error event.
    let fetch_id = core.fetch_recording(recording_id, NOW + 2).unwrap();
    let fetch = open_outbound(&mut core, &mut session);
    assert_eq!(fetch["type"], "recording_fetch");
    assert_eq!(fetch["id"], fetch_id);
    assert_eq!(fetch["recording"], recording_id);
    assert_eq!(
        core.snapshot().recording_download_id.as_deref(),
        Some(recording_id)
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "recording_error", "id": fetch_id, "message": "same Wi-Fi required"}),
        NOW + 3,
    );
    assert!(core.snapshot().recording_download_id.is_none());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::RecordingDownloadError { .. })));

    // Metadata timeout.
    let request_id = core.request_recordings(NOW + 4).unwrap();
    let _ = open_outbound(&mut core, &mut session);
    core.tick(NOW + 4 + 20_001);
    assert!(core.snapshot().recordings_error.is_some());
    assert!(core
        .take_events()
        .iter()
        .any(|event| matches!(event, ReceiverEvent::RecordingsError { .. })));
    let _ = request_id;
}

#[test]
fn unpair_clears_pairing_and_data_and_acks() {
    let (mut core, state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    // Seed data.
    send_event(
        &mut core,
        &mut session,
        sms_json("m1", "+989121234567", "secret", 100, 10, "in"),
        NOW,
    );
    let _ = core.take_events();
    let id = uuid::Uuid::new_v4().to_string();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "unpair", "id": id}),
        NOW + 1,
    );
    let ack_body = one_outbound(&mut core);
    let ack: Value = serde_json::from_slice(&session.open(&ack_body).unwrap()).unwrap();
    assert_eq!(ack["type"], "unpair_ack");
    assert_eq!(ack["id"], id);
    let snap = core.snapshot();
    assert!(!snap.paired);
    assert!(!snap.pairing_pending);
    assert!(snap.data.messages.is_empty());
    assert_eq!(
        snap.connection,
        ezcall_receiver::core::ConnectionState::Disconnected
    );
    assert!(state.lock().unwrap().is_none());
    assert!(core.take_disconnect_requested());
    let events = core.take_events();
    assert!(events
        .iter()
        .any(|event| matches!(event, ReceiverEvent::Unpaired { .. })));
    assert!(events.iter().any(|event| matches!(
        event,
        ReceiverEvent::Disconnected {
            reason: DisconnectReason::Unpaired
        }
    )));

    // Invalid unpair id is ignored.
    let (mut core2, _state2, mut session2, _sync2) =
        connected_with_capabilities(capabilities(json!({})));
    send_event(
        &mut core2,
        &mut session2,
        json!({"type": "unpair", "id": "not-uuid"}),
        NOW,
    );
    assert!(core2.take_outbound().is_empty());
    assert!(core2.snapshot().paired);
}

#[test]
fn ping_pong_and_sync_changed() {
    let (mut core, _state, mut session, sync1) =
        connected_with_capabilities(capabilities(json!({})));
    let _ = core.take_events();
    let sync_id = sync1["id"].as_str().unwrap().to_owned();
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_begin", "id": sync_id}),
        NOW,
    );
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_end", "id": sync_id, "smsCursor": "1:1"}),
        NOW,
    );
    let _ = core.take_events();
    let ping_id = "66666666-6666-4666-8666-666666666666";
    send_event(
        &mut core,
        &mut session,
        json!({"type": "ping", "id": ping_id}),
        NOW,
    );
    let pong = open_outbound(&mut core, &mut session);
    assert_eq!(pong["type"], "pong");
    assert_eq!(pong["id"], ping_id);
    // Invalid ping id is ignored.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "ping", "id": "bad"}),
        NOW + 1,
    );
    assert!(core.take_outbound().is_empty());
    // Unknown types are ignored.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "future_unknown"}),
        NOW + 2,
    );
    assert!(core.take_outbound().is_empty());
    assert!(core.snapshot().connection == ezcall_receiver::core::ConnectionState::Connected);
    // sync_changed triggers sync when none is active.
    send_event(
        &mut core,
        &mut session,
        json!({"type": "sync_changed"}),
        NOW + 3,
    );
    let sync = open_outbound(&mut core, &mut session);
    assert_eq!(sync["type"], "sync");
}

#[test]
fn dtmf_and_decline_sms_require_all_advertised_capabilities() {
    let (mut core, _state, mut session, _sync) =
        connected_with_capabilities(capabilities(json!({"call_controls": false})));
    let _ = core.take_events();
    let call_id = "99999999-9999-4999-8999-999999999999";
    send_event(
        &mut core,
        &mut session,
        json!({
            "type": "call",
            "id": call_id,
            "address": "+989121234567",
            "date": 1000,
            "state": "active",
            "managed": true,
            "owner": "receiver",
            "hold": true,
            "take": false,
            "incoming": true,
            "call_control": true
        }),
        NOW,
    );
    assert!(matches!(
        core.send_dtmf(call_id, "5", NOW + 1),
        Err(ezcall_receiver::error::ReceiverError::Unsupported(
            "call_dtmf"
        ))
    ));

    let (mut core, _state, mut session, _sync) = connected_with_capabilities(capabilities(
        json!({"send_sms": false, "call_decline_sms": true}),
    ));
    let _ = core.take_events();
    send_event(
        &mut core,
        &mut session,
        call_json(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            "+989121234567",
            NOW,
            "ringing",
            "in",
        ),
        NOW,
    );
    assert!(matches!(
        core.decline_call_with_sms("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "bye", NOW + 1),
        Err(ezcall_receiver::error::ReceiverError::Unsupported(
            "call_decline_sms"
        ))
    ));
}
