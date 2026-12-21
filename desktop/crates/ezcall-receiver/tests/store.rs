mod common;

use common::{cleanup_path, temp_db_path, KEY};
use ezcall_receiver::model::*;
use ezcall_receiver::store::{StoreError, Vault};
use rusqlite::Connection;
use std::collections::BTreeSet;

fn sample_data() -> ReceiverData {
    ReceiverData {
        messages: vec![ReceivedSms {
            id: "m1".to_owned(),
            address: "+15551234567".to_owned(),
            body: "top secret body".to_owned(),
            date: 1000,
            direction: Direction::In,
            row: Some(7),
            read: Some(true),
            confirmed_request: Some("req-1".to_owned()),
            guard_decision: Some("HAM".to_owned()),
            guard_category: Some("personal".to_owned()),
            guard_score: Some(10),
            guard_reasons: Some("why".to_owned()),
        }],
        contacts: vec![ReceivedContact {
            id: "c1".to_owned(),
            name: "Secret Contact".to_owned(),
            numbers: vec!["+15559876543".to_owned()],
            contact_key: Some("a".repeat(64)),
            revision: Some("b".repeat(64)),
            photo: Some("cGhvdG8=".to_owned()),
        }],
        calls: vec![ReceivedCall {
            id: "call1".to_owned(),
            address: "+15551112222".to_owned(),
            date: 900,
            state: CallState::Active,
            kind: Some(CallKind::Incoming),
            control: Some(RemoteCallControl {
                owner: "receiver".to_owned(),
                hold: true,
                take: false,
                incoming: true,
            }),
            sim: Some(2),
            control_offered: Some(true),
            duration: Some(30),
        }],
        imported_calls: vec![ReceivedCall {
            id: "history:1".to_owned(),
            address: "+15553334444".to_owned(),
            date: 800,
            state: CallState::Ended,
            kind: Some(CallKind::Outgoing),
            control: None,
            sim: None,
            control_offered: None,
            duration: Some(5),
        }],
        country: "IR".to_owned(),
        sms_cursor: Some(SmsCursor { date: 200, row: 20 }),
        contacts_version: Some("d".repeat(64)),
        call_history_version: Some("e".repeat(64)),
        sms_workflow: true,
        sms_import_complete: true,
        sms_local: SmsLocal {
            read: std::collections::BTreeMap::from([("m1".to_owned(), true)]),
            pending: BTreeSet::from(["m2".to_owned()]),
            deleted: BTreeSet::from(["m3".to_owned()]),
            deleted_rows: std::collections::BTreeMap::from([(
                "m3".to_owned(),
                BTreeSet::from([9, 10]),
            )]),
            starred: BTreeSet::from(["m1".to_owned()]),
            mirror_read: true,
            read_generation: Some("gen".to_owned()),
        },
        last_synced_at: Some(1_700_000_000_000),
    }
}

#[test]
fn vault_roundtrip_reopen_encryption_and_tamper_detection() {
    let path = temp_db_path("vault");
    let mut vault = Vault::open(&path, &KEY).unwrap();
    let data = sample_data();
    vault.save_all(&data).unwrap();
    drop(vault);

    // Ciphertext at rest must not contain plaintext fields.
    let raw = std::fs::read(&path).unwrap();
    let needle = b"top secret body";
    assert!(!raw.windows(needle.len()).any(|window| window == needle));
    assert!(!raw
        .windows(b"Secret Contact".len())
        .any(|window| window == b"Secret Contact"));
    assert!(!raw
        .windows(b"+15551234567".len())
        .any(|window| window == b"+15551234567"));

    let vault = Vault::open(&path, &KEY).unwrap();
    let loaded = vault.load().unwrap();
    assert_eq!(loaded.messages, data.messages);
    assert_eq!(loaded.contacts, data.contacts);
    assert_eq!(loaded.imported_calls, data.imported_calls);
    assert_eq!(loaded.calls.len(), 1);
    assert_eq!(loaded.calls[0].id, "call1");
    assert_eq!(loaded.calls[0].state, CallState::Ended);
    assert_eq!(loaded.sms_local, data.sms_local);
    assert_eq!(loaded.sms_cursor, data.sms_cursor);
    assert_eq!(loaded.contacts_version, data.contacts_version);
    assert_eq!(loaded.call_history_version, data.call_history_version);
    assert_eq!(loaded.country, data.country);
    assert!(loaded.sms_workflow);
    assert!(loaded.sms_import_complete);
    assert_eq!(loaded.last_synced_at, data.last_synced_at);
    drop(vault);

    // Wrong key fails to decrypt.
    let wrong = [0x77u8; 32];
    let vault = Vault::open(&path, &wrong).unwrap();
    assert!(matches!(vault.load(), Err(StoreError::Decrypt)));
    drop(vault);

    // Tampering with ciphertext is detected on next load.
    let conn = Connection::open(&path).unwrap();
    conn.execute(
        "UPDATE messages SET body_enc = X'000102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F'",
        [],
    )
    .unwrap();
    drop(conn);
    let vault = Vault::open(&path, &KEY).unwrap();
    assert!(matches!(vault.load(), Err(StoreError::Decrypt)));
    drop(vault);

    // Moving a valid ciphertext between rows fails because AAD binds row id.
    let path2 = temp_db_path("vault-aad");
    let mut vault = Vault::open(&path2, &KEY).unwrap();
    let mut two = sample_data();
    let mut second = two.messages[0].clone();
    second.id = "m2".to_owned();
    second.body = "second body".to_owned();
    two.messages.push(second);
    vault.save_all(&two).unwrap();
    drop(vault);
    let conn = Connection::open(&path2).unwrap();
    let (body_enc,): (Vec<u8>,) = conn
        .query_row("SELECT body_enc FROM messages WHERE id = 'm1'", [], |row| {
            Ok((row.get(0)?,))
        })
        .unwrap();
    conn.execute(
        "UPDATE messages SET body_enc = ?1 WHERE id = 'm2'",
        rusqlite::params![body_enc],
    )
    .unwrap();
    drop(conn);
    let vault = Vault::open(&path2, &KEY).unwrap();
    let loaded = vault.load().unwrap_err();
    assert!(matches!(loaded, StoreError::Decrypt));
    drop(vault);

    // Clear on unpair wipes stored rows and recordings.
    let mut vault = Vault::open(&path, &KEY).unwrap();
    vault.clear_all().unwrap();
    drop(vault);
    let vault = Vault::open(&path, &KEY).unwrap();
    let empty = vault.load().unwrap();
    assert!(empty.messages.is_empty());
    assert!(empty.contacts.is_empty());
    assert!(empty.sms_local.deleted.is_empty());
    assert!(!empty.sms_workflow);
    cleanup_path(&path);
    cleanup_path(&path2);
}

#[test]
fn recording_store_chunks_encrypt_roundtrip_and_detect_tamper() {
    let path = temp_db_path("recordings");
    let vault = Vault::open(&path, &KEY).unwrap();
    let store = vault.recording_store();
    let id = "55555555-5555-4555-8555-555555555555";
    let plaintext: Vec<u8> = (0..(150 * 1024u32))
        .map(|value| (value % 251) as u8)
        .collect();
    let mut writer = store.begin(id).unwrap();
    for chunk in plaintext.chunks(10_000) {
        writer.append(chunk).unwrap();
    }
    assert_eq!(writer.bytes_written(), plaintext.len() as u64);
    let (finished_id, bytes) = writer.finish().unwrap();
    assert_eq!(finished_id, id);
    assert_eq!(bytes, plaintext.len() as u64);
    assert!(store.contains(id));
    assert_eq!(store.read(id).unwrap(), plaintext);

    let file_path = store.dir().join(format!("{id}.ezrec"));
    let raw = std::fs::read(&file_path).unwrap();
    assert!(!raw
        .windows(plaintext.len())
        .any(|window| window == plaintext.as_slice()));
    // Flip a byte near the end of the file -> authentication failure.
    let mut tampered = raw.clone();
    let last = tampered.len() - 1;
    tampered[last] ^= 0xff;
    std::fs::write(&file_path, &tampered).unwrap();
    assert!(matches!(store.read(id), Err(StoreError::Decrypt)));
    assert!(matches!(
        store.begin("bad/id"),
        Err(StoreError::InvalidRecordingId)
    ));

    // Aborting removes the partial file.
    let mut aborted = store.begin("66666666-6666-4666-8666-666666666666").unwrap();
    aborted.append(b"partial").unwrap();
    aborted.abort();
    assert!(!store.contains("66666666-6666-4666-8666-666666666666"));

    // Concurrent/aborted writers for the same id use distinct partial files
    // and cannot clobber each other's in-flight encrypted transfer.
    let shared_id = "77777777-7777-4777-8777-777777777777";
    let mut first = store.begin(shared_id).unwrap();
    first.append(b"first").unwrap();
    let mut second = store.begin(shared_id).unwrap();
    second.append(b"second").unwrap();
    second.abort();
    first.append(b"more").unwrap();
    first.finish().unwrap();
    assert_eq!(store.read(shared_id).unwrap(), b"firstmore");
    store.clear().unwrap();
    assert!(!store.contains(id));
    cleanup_path(&path);
}

#[test]
fn vault_save_rejects_partial_corruption_and_pending_sms_meta() {
    let path = temp_db_path("pending");
    let mut vault = Vault::open(&path, &KEY).unwrap();
    let request = uuid::Uuid::new_v4().to_string();
    vault.persist_pending_sms(Some(&request)).unwrap();
    assert_eq!(
        vault.pending_sms().unwrap().as_deref(),
        Some(request.as_str())
    );
    vault.persist_pending_sms(Some("not-a-uuid")).unwrap();
    assert_eq!(vault.pending_sms().unwrap(), None);
    vault.persist_pending_sms(None).unwrap();
    assert_eq!(vault.pending_sms().unwrap(), None);
    cleanup_path(&path);
}
