use ezcall_receiver::model::*;
use serde_json::json;
use std::collections::{BTreeMap, BTreeSet};

fn sms(id: &str, body: &str, date: i64, direction: Direction, row: Option<i64>) -> ReceivedSms {
    ReceivedSms {
        id: id.to_owned(),
        address: "+989121234567".to_owned(),
        body: body.to_owned(),
        date,
        direction,
        row,
        read: None,
        confirmed_request: None,
        guard_decision: None,
        guard_category: None,
        guard_score: None,
        guard_reasons: None,
    }
}

#[test]
fn sms_cursor_strict_decode_and_order() {
    assert_eq!(SmsCursor::decode("0:0"), Some(SmsCursor::START));
    let cursor = SmsCursor::decode("1234567890:42").unwrap();
    assert_eq!(cursor.encode(), "1234567890:42");
    assert!(SmsCursor { date: 1, row: 2 } < SmsCursor { date: 1, row: 3 });
    for value in [
        "",
        "1",
        "1:",
        ":1",
        "1:2:3",
        "-1:2",
        "1:-2",
        "1:2a",
        "+1:2",
        " 1:2",
        "1234567890123456789012345678901234567890:1",
    ] {
        assert_eq!(SmsCursor::decode(value), None, "{value:?}");
    }
    assert!(SmsCursor::decode("9223372036854775808:1").is_none());
}

#[test]
fn merge_sms_dedupes_and_fills_fields() {
    let mut latest = sms("a", "from latest", 10, Direction::In, None);
    latest.read = Some(true);
    let mut earlier = sms("a", "from earlier", 5, Direction::In, Some(7));
    earlier.confirmed_request = Some("req".to_owned());
    earlier.guard_score = Some(50);
    let other = sms("b", "other", 20, Direction::Out, Some(8));
    let merged = merge_sms(&[latest], &[earlier, other], false);
    assert_eq!(merged.len(), 2);
    assert_eq!(merged[0].id, "b");
    let a = merged.iter().find(|sms| sms.id == "a").unwrap();
    // A provider row from either copy is kept, and read/confirmed/guard fields
    // fall back to the duplicate.
    assert_eq!(a.row, Some(7));
    assert_eq!(a.body, "from earlier");
    assert_eq!(a.read, Some(true));
    assert_eq!(a.confirmed_request.as_deref(), Some("req"));
    assert_eq!(a.guard_score, Some(50));

    let mut many = Vec::new();
    for index in 0..120 {
        many.push(sms(
            &format!("m{index}"),
            "x",
            index,
            Direction::In,
            Some(index),
        ));
    }
    assert_eq!(merge_sms(&many, &[], false).len(), 100);
    assert_eq!(merge_sms(&many, &[], true).len(), 120);
}

#[test]
fn sms_page_row_alias_replacement_and_sent_copy_matching() {
    let mut data = ReceiverData::default();
    let old_id = "old";
    let old = sms(old_id, "hello", 100, Direction::Out, Some(5));
    data.messages.push(old.clone());
    data.sms_local.read.insert(old_id.to_owned(), true);
    data.sms_local.pending.insert(old_id.to_owned());
    data.sms_local.starred.insert(old_id.to_owned());
    data.sms_local
        .deleted_rows
        .insert(old_id.to_owned(), BTreeSet::from([5]));
    let new_id = "new";
    let mut replacement = sms(new_id, "hello", 100, Direction::Out, Some(5));
    replacement.id = new_id.to_owned();
    replacement.address = old.address.clone();
    apply_sms_page(&mut data, &[replacement], None, true);
    assert!(data.messages.iter().any(|sms| sms.id == new_id));
    assert!(!data.messages.iter().any(|sms| sms.id == old_id));
    assert_eq!(data.sms_local.read.get(new_id), Some(&true));
    assert!(data.sms_local.pending.contains(new_id));
    assert!(data.sms_local.starred.contains(new_id));

    // Provisional `sent:` copy is reconciled against the provider row.
    let mut data = ReceiverData::default();
    let mut stored = sms("sent:request", "reply", 1_000, Direction::Out, Some(9));
    stored.confirmed_request = Some("request".to_owned());
    let mut provider = sms("provider-id", "reply", 1_000, Direction::Out, Some(9));
    provider.confirmed_request = None;
    apply_sms_page(&mut data, &[provider, stored], None, true);
    assert_eq!(data.messages.len(), 1);
    assert_eq!(data.messages[0].id, "provider-id");
    assert_eq!(
        data.messages[0].confirmed_request.as_deref(),
        Some("request")
    );
}

#[test]
fn sent_copy_date_windows_handle_extreme_timestamps() {
    let mut data = ReceiverData::default();
    let mut late = sms("sent:late", "reply", i64::MAX, Direction::Out, None);
    late.confirmed_request = Some("late".to_owned());
    let mut early = sms("sent:early", "reply-min", i64::MIN, Direction::Out, None);
    early.confirmed_request = Some("early".to_owned());
    let provider = sms("provider", "reply", 1_000, Direction::Out, Some(9));
    apply_sms_page(&mut data, &[provider, late, early], None, true);
    let provider = data
        .messages
        .iter()
        .find(|item| item.id == "provider")
        .expect("provider row retained");
    assert_eq!(provider.confirmed_request, None);

    let early_copy = sms("sent:x", "same", i64::MIN, Direction::Out, None);
    let late_candidate = sms("c", "same", i64::MAX, Direction::Out, Some(1));
    assert!(!matches_sent_copy(&late_candidate, &early_copy, ""));
    let late_copy = sms("sent:y", "same", i64::MAX, Direction::Out, None);
    assert!(matches_sent_copy(&late_candidate, &late_copy, ""));
}

#[test]
fn deleting_sms_tombstones_and_read_results() {
    let mut data = ReceiverData::default();
    let mut a = sms("a", "one", 1, Direction::In, Some(1));
    a.read = Some(false);
    let mut b = sms("b", "two", 2, Direction::In, Some(2));
    b.read = Some(false);
    data.messages = vec![b.clone(), a.clone()];
    data.sms_local.read.insert("a".to_owned(), true);
    data.sms_local.pending.insert("a".to_owned());
    data.sms_local.starred.insert("a".to_owned());
    delete_sms(
        &mut data,
        &BTreeSet::from(["a".to_owned()]),
        &[SmsDeletionReceipt {
            id: "a".to_owned(),
            row: 1,
            legacy: Some("a".to_owned()),
        }],
    );
    assert!(!data.messages.iter().any(|sms| sms.id == "a"));
    assert!(!data.sms_local.deleted.contains("a"));
    assert!(data.sms_local.deleted_rows["a"].contains(&1));
    assert!(!data.sms_local.read.contains_key("a"));
    assert!(!data.sms_local.pending.contains("a"));
    assert!(!data.sms_local.starred.contains("a"));

    // Exact deletion without receipt uses the deleted ID set.
    delete_sms(&mut data, &BTreeSet::from(["b".to_owned()]), &[]);
    assert!(data.messages.is_empty());
    assert!(data.sms_local.deleted.contains("b"));

    // Read result partial acknowledgement.
    let mut data = ReceiverData {
        messages: vec![
            sms("m1", "one", 1, Direction::In, Some(1)),
            sms("m2", "two", 2, Direction::In, Some(2)),
        ],
        ..ReceiverData::default()
    };
    data.sms_local.read.insert("m1".to_owned(), true);
    data.sms_local.read.insert("m2".to_owned(), true);
    data.sms_local.pending.insert("m1".to_owned());
    data.sms_local.pending.insert("m2".to_owned());
    let (changed, partial) = apply_sms_read_result(
        &mut data,
        &BTreeSet::from(["m1".to_owned(), "m2".to_owned()]),
        true,
        &BTreeSet::from(["m1".to_owned()]),
    );
    assert!(changed);
    assert!(partial);
    assert_eq!(data.messages[0].read, Some(true));
    assert_eq!(data.messages[1].read, None);
    assert!(!data.sms_local.read.contains_key("m1"));
    assert!(data.sms_local.read.contains_key("m2"));
    assert!(data.sms_local.pending.is_empty());
}

#[test]
fn live_sms_tombstone_and_unread_batch_rules() {
    let mut data = ReceiverData::default();
    data.sms_local
        .deleted_rows
        .insert("dead".to_owned(), BTreeSet::from([4]));
    let mut dead = sms("dead", "gone", 1, Direction::In, Some(4));
    dead.read = Some(false);
    assert!(!apply_live_sms(&mut data, dead, true));
    assert!(data.messages.is_empty());

    let live = sms("live", "hi", 5, Direction::In, Some(3));
    assert!(apply_live_sms(&mut data, live, true));
    assert_eq!(data.messages[0].read, Some(false));
    assert_eq!(data.sms_local.read.get("live"), Some(&false));
    assert!(data.sms_local.unread(&data.messages[0]));

    apply_unread_rows(
        &mut data,
        SmsCursor::START,
        SmsCursor { date: 10, row: 10 },
        &BTreeSet::from([3]),
    );
    assert_eq!(data.messages[0].read, Some(false));
    apply_unread_rows(
        &mut data,
        SmsCursor::START,
        SmsCursor { date: 10, row: 10 },
        &BTreeSet::new(),
    );
    assert_eq!(data.messages[0].read, Some(true));
}

#[test]
fn wire_parsers_validate_and_truncate_like_android() {
    let sms_value = json!({
        "id": "id1",
        "address": "x".repeat(200),
        "body": "y".repeat(20_000),
        "date": 123,
        "direction": "in",
        "row": 0,
        "read": true,
        "guardDecision": "SPAM",
        "guardCategory": "promo",
        "guardScore": 75,
        "guardReasons": "r".repeat(300)
    });
    let parsed = parse_sms(&sms_value).unwrap();
    assert_eq!(parsed.address.chars().count(), 128);
    assert_eq!(parsed.body.chars().count(), 16_384);
    assert_eq!(parsed.row, None);
    assert_eq!(parsed.guard_decision.as_deref(), Some("SPAM"));
    assert_eq!(parsed.guard_score, Some(75));
    assert_eq!(parsed.guard_reasons.as_ref().unwrap().chars().count(), 256);
    assert!(parse_sms(&json!({"id": "x", "direction": "bad"})).is_none());
    assert!(parse_sms(&json!({"id": "", "direction": "in"})).is_none());

    let contact_value = json!({
        "id": "c1",
        "name": "n".repeat(300),
        "numbers": ["+989121234567", " ", "n".repeat(300)],
        "contactKey": "a".repeat(64),
        "revision": "A".repeat(64),
        "photo": "abcd"
    });
    let contact = parse_contact(&contact_value).unwrap();
    assert_eq!(contact.name.chars().count(), 256);
    assert_eq!(contact.numbers[0], "+989121234567");
    assert_eq!(contact.numbers.len(), 2);
    assert_eq!(contact.numbers[1].chars().count(), 128);
    assert_eq!(
        contact.contact_key.as_deref(),
        Some("a".repeat(64).as_str())
    );
    assert!(contact.revision.is_none());
    assert_eq!(contact.photo.as_deref(), Some("abcd"));
    let too_long_photo =
        parse_contact(&json!({"id": "c", "numbers": [], "photo": "x".repeat(2049)})).unwrap();
    assert!(too_long_photo.photo.is_none());
    assert!(parse_contact(&json!({"id": "c"})).is_none());

    let call = parse_call(
        &json!({
            "id": "call-id",
            "state": "ringing",
            "address": "x".repeat(200),
            "date": 10,
            "managed": true,
            "owner": "receiver",
            "hold": true,
            "take": false,
            "incoming": true,
            "sim": 2,
            "call_control": false,
            "duration": 12
        }),
        false,
    )
    .unwrap();
    assert_eq!(call.address.chars().count(), 128);
    assert_eq!(call.control.as_ref().unwrap().owner, "receiver");
    assert!(call.owned());
    assert_eq!(call.sim, Some(2));
    assert_eq!(call.control_offered, Some(false));
    assert_eq!(call.duration, Some(12));
    // Managed call with invalid owner is rejected.
    assert!(parse_call(
        &json!({"id": "c", "state": "active", "managed": true, "owner": "nobody"}),
        false
    )
    .is_none());
    // Simulated legacy test calls are ignored.
    assert!(parse_call(
        &json!({"id": "c", "state": "ringing", "simulated": true}),
        false
    )
    .is_none());
    let history = parse_call(
        &json!({
            "id": "history:abc",
            "state": "ended",
            "direction": "in",
            "disposition": "blocked",
            "date": 10,
            "duration": 3
        }),
        false,
    )
    .unwrap();
    assert_eq!(history.kind, Some(CallKind::Blocked));
    assert!(valid_history_call(&history));
    let saved = parse_call(
        &json!({"id": "c", "state": "ended", "kind": "MISSED", "address": "x"}),
        true,
    )
    .unwrap();
    assert_eq!(saved.kind, Some(CallKind::Missed));

    let capabilities_value = json!({
        "type": "capabilities",
        "control": true,
        "dial": false,
        "audio": "listen",
        "texts": false,
        "contacts": true,
        "send_sms": true,
        "end_call": false,
        "incremental_sync": true,
        "sms_workflow": 1,
        "sms_read_generation": "g",
        "active_call_id": "",
        "resume_call": true,
        "call_controls": true
    });
    let caps = SenderCapabilities::parse(&capabilities_value).unwrap();
    assert!(caps.control);
    assert!(!caps.dial);
    assert_eq!(caps.audio, "listen");
    assert_eq!(caps.texts, Some(false));
    assert_eq!(caps.contacts, Some(true));
    assert!(!caps.end_call_enabled());
    assert!(caps.incremental_sync);
    assert!(caps.sms_workflow);
    assert_eq!(caps.sms_read_generation.as_deref(), Some("g"));
    assert!(caps.resume_call);

    let status = parse_sender_status(&json!({
        "battery": 150,
        "network_allowed": false,
        "internet": true,
        "cellular_signal": 9,
        "sim_routes": {"lines": [{"id": 1, "label": "A", "calls": true}], "call_selection_required": true}
    }))
    .unwrap();
    assert_eq!(status.battery, None);
    assert_eq!(status.internet, None);
    assert_eq!(status.network_allowed, Some(false));
    assert_eq!(status.cellular_signal, None);
    assert!(status.sim_routes.unwrap().requires_call_selection());

    let recording = parse_recording_meta(&json!({
        "recording": "55555555-5555-4555-8555-555555555555",
        "call_id": "c",
        "number": "123",
        "started_at": 100,
        "ended_at": 50,
        "duration_ms": 1000,
        "bytes": 10
    }))
    .unwrap();
    assert_eq!(recording.ended_at, 100);
    assert!(parse_recording_meta(&json!({"recording": "bad"})).is_none());

    assert!(is_digest(&"a".repeat(64)));
    assert!(!is_digest(&"A".repeat(64)));
    assert!(valid_sms_body("hello"));
    assert!(!valid_sms_body(" \n\t "));
    assert!(!valid_sms_body(&"x".repeat(1025)));
    assert_eq!(
        sms_recipient("+98 912 123 4567").as_deref(),
        Some("+989121234567")
    );
    assert_eq!(
        sms_recipient("00989121234567").as_deref(),
        Some("+989121234567")
    );
    assert_eq!(sms_recipient("09121234567").as_deref(), Some("09121234567"));
    assert_eq!(sms_recipient("123"), None);
    assert_eq!(conversation_key("09121234567", "IR"), "+989121234567");
    assert_eq!(conversation_key("+989121234567", "IR"), "+989121234567");
}

#[test]
fn history_kind_and_foreground_selection_and_limits() {
    let mut ringing = parse_call(
        &json!({"id": "c", "state": "ringing", "address": "1"}),
        false,
    )
    .unwrap();
    assert_eq!(history_kind(&ringing, None, None), Some(CallKind::Incoming));
    ringing.kind = Some(CallKind::Incoming);
    let mut ended = ringing.clone();
    ended.state = CallState::Ended;
    assert_eq!(
        history_kind(&ended, Some(&ringing), None),
        Some(CallKind::Missed)
    );
    assert_eq!(
        history_kind(&ended, Some(&ringing), Some("call_end")),
        Some(CallKind::Incoming)
    );
    let dialing = parse_call(
        &json!({"id": "d", "state": "dialing", "address": "1"}),
        false,
    )
    .unwrap();
    assert_eq!(history_kind(&dialing, None, None), Some(CallKind::Outgoing));

    let managed = |id: &str, owner: &str, take: bool, state: &str| ReceivedCall {
        id: id.to_owned(),
        address: "1".to_owned(),
        date: 1,
        state: CallState::parse(state).unwrap(),
        kind: None,
        control: Some(RemoteCallControl {
            owner: owner.to_owned(),
            hold: true,
            take,
            incoming: false,
        }),
        sim: None,
        control_offered: Some(true),
        duration: None,
    };
    let mut calls = BTreeMap::new();
    calls.insert("take".to_owned(), managed("take", "sender", true, "active"));
    calls.insert(
        "owned".to_owned(),
        managed("owned", "receiver", false, "active"),
    );
    calls.insert(
        "ring".to_owned(),
        managed("ring", "other", false, "ringing"),
    );
    assert_eq!(foreground_call(&calls).unwrap().id, "ring");
    calls.remove("ring");
    assert_eq!(foreground_call(&calls).unwrap().id, "owned");
    calls.remove("owned");
    assert_eq!(foreground_call(&calls).unwrap().id, "take");

    let mut data = ReceiverData::default();
    for index in 0..(MAX_MESSAGES + 5) {
        data.messages.push(sms(
            &format!("m{index}"),
            "x",
            index as i64,
            Direction::In,
            None,
        ));
    }
    for index in 0..(MAX_CONTACTS + 5) {
        data.contacts.push(ReceivedContact {
            id: format!("c{index}"),
            name: format!("n{index}"),
            numbers: vec![],
            contact_key: None,
            revision: None,
            photo: None,
        });
    }
    for index in 0..(MAX_CALL_HISTORY + 5) {
        data.imported_calls.push(ReceivedCall {
            id: format!("history:{index}"),
            address: String::new(),
            date: index as i64,
            state: CallState::Ended,
            kind: Some(CallKind::Incoming),
            control: None,
            sim: None,
            control_offered: None,
            duration: Some(1),
        });
    }
    enforce_limits(&mut data);
    assert_eq!(data.messages.len(), MAX_MESSAGES);
    assert_eq!(data.contacts.len(), MAX_CONTACTS);
    assert_eq!(data.imported_calls.len(), MAX_CALL_HISTORY);
    assert_eq!(data.messages[0].date, (MAX_MESSAGES + 4) as i64);

    let mut data = ReceiverData {
        messages: vec![sms("a", "x", 1, Direction::In, None)],
        ..ReceiverData::default()
    };
    data.contacts.push(ReceivedContact {
        id: "c".to_owned(),
        name: "n".to_owned(),
        numbers: vec![],
        contact_key: None,
        revision: None,
        photo: None,
    });
    purge_revoked_data(&mut data, true, true, true);
    assert!(data.messages.is_empty());
    assert!(data.contacts.is_empty());
    assert!(data.sms_cursor.is_none());
}
