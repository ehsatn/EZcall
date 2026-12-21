#![allow(dead_code)]

use ezcall_protocol::wire::{self, make_hello, Session};
use ezcall_receiver::core::{ReceiverConfig, ReceiverCore};
use ezcall_receiver::events::ReceiverEvent;
use ezcall_receiver::pairing::{PairRecord, PairStore, PairStoreError};
use ezcall_receiver::store::Vault;
use serde_json::Value;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

pub const SECRET: [u8; 32] = [0x11; 32];
pub const KEY: [u8; 32] = [0x42; 32];

#[derive(Clone)]
pub struct SharedPairStore {
    pub state: Arc<Mutex<Option<PairRecord>>>,
}

impl SharedPairStore {
    pub fn new() -> (Self, Arc<Mutex<Option<PairRecord>>>) {
        let state = Arc::new(Mutex::new(None));
        (
            Self {
                state: state.clone(),
            },
            state,
        )
    }

    pub fn boxed(self) -> Box<dyn PairStore> {
        Box::new(self)
    }
}

impl PairStore for SharedPairStore {
    fn load(&mut self) -> Result<Option<PairRecord>, PairStoreError> {
        Ok(self.state.lock().unwrap().clone())
    }

    fn save(&mut self, record: &PairRecord) -> Result<(), PairStoreError> {
        *self.state.lock().unwrap() = Some(record.clone());
        Ok(())
    }

    fn clear(&mut self) -> Result<(), PairStoreError> {
        *self.state.lock().unwrap() = None;
        Ok(())
    }
}

pub fn new_core() -> (ReceiverCore, Arc<Mutex<Option<PairRecord>>>) {
    let vault = Vault::open_in_memory(&KEY).unwrap();
    let (store, state) = SharedPairStore::new();
    let core = ReceiverCore::new(ReceiverConfig::default(), vault, store.boxed()).unwrap();
    (core, state)
}

pub fn temp_db_path(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("ezcall-test-{}-{}", name, uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&dir).unwrap();
    dir.join("receiver.db")
}

pub fn cleanup_path(path: &Path) {
    if let Some(parent) = path.parent() {
        let _ = std::fs::remove_dir_all(parent);
    }
}

pub fn clear_events(core: &mut ReceiverCore) -> Vec<ReceiverEvent> {
    core.take_events()
}

pub fn take_outbound(core: &mut ReceiverCore) -> Vec<Vec<u8>> {
    core.take_outbound()
}

pub fn one_outbound(core: &mut ReceiverCore) -> Vec<u8> {
    let mut out = core.take_outbound();
    assert_eq!(
        out.len(),
        1,
        "expected one outbound frame, got {}",
        out.len()
    );
    out.remove(0)
}

pub fn framed(value: &Value) -> Vec<u8> {
    wire::frame(&serde_json::to_vec(value).unwrap()).unwrap()
}

pub fn sender_frame(session: &mut Session, value: &Value) -> Vec<u8> {
    let sealed = session.seal(&serde_json::to_vec(value).unwrap()).unwrap();
    wire::frame(&sealed).unwrap()
}

pub fn sender_raw_frame(session: &mut Session, plain: &[u8]) -> Vec<u8> {
    let sealed = session.seal(plain).unwrap();
    wire::frame(&sealed).unwrap()
}

/// Drive the receiver handshake from the Sender side. The Core must be
/// disconnected and have pairing credentials configured.
pub fn handshake(
    core: &mut ReceiverCore,
    psk: &[u8],
    receiver_keys_present: bool,
    now: i64,
) -> (Session, Value) {
    core.on_transport_connected(receiver_keys_present).unwrap();
    let hello = one_outbound(core);
    handshake_from_hello(core, psk, &hello, now)
}

pub fn handshake_from_hello(
    core: &mut ReceiverCore,
    psk: &[u8],
    hello: &[u8],
    now: i64,
) -> (Session, Value) {
    let (reply, sender_session) = make_hello(psk, hello).unwrap();
    core.on_bytes(&wire::frame(&reply).unwrap(), now);
    let ready_body = one_outbound(core);
    let mut sender_session = sender_session;
    let ready_plain = sender_session.open(&ready_body).unwrap();
    let ready: Value = serde_json::from_slice(&ready_plain).unwrap();
    let sealed_ready = sender_session.seal(br#"{"type":"ready"}"#).unwrap();
    core.on_bytes(&wire::frame(&sealed_ready).unwrap(), now);
    (sender_session, ready)
}

pub fn open_outbound(core: &mut ReceiverCore, session: &mut Session) -> Value {
    let body = one_outbound(core);
    let plain = session.open(&body).unwrap();
    serde_json::from_slice(&plain).unwrap()
}

pub fn send_event(core: &mut ReceiverCore, session: &mut Session, value: Value, now: i64) {
    let bytes = sender_frame(session, &value);
    core.on_bytes(&bytes, now);
}

pub fn capabilities(overrides: Value) -> Value {
    let mut base = serde_json::json!({
        "type": "capabilities",
        "control": true,
        "dial": true,
        "audio": "two_way",
        "texts": true,
        "contacts": true,
        "send_sms": true,
        "end_status": true,
        "end_call": true,
        "resume_call": true,
        "call_controls": true,
        "take_call": true,
        "sms_status": true,
        "sms_message_id": true,
        "sms_read_write": true,
        "sms_delete": true,
        "call_decline_sms": true,
        "call_history": true,
        "contact_photo": true,
        "incremental_sync": true,
        "sms_workflow": 1,
        "sms_read_generation": "gen-1",
        "recordings": true,
        "active_call_id": ""
    });
    if let (Some(base), Some(extra)) = (base.as_object_mut(), overrides.as_object()) {
        for (key, value) in extra {
            base.insert(key.clone(), value.clone());
        }
    }
    base
}

pub fn sms_json(
    id: &str,
    address: &str,
    body: &str,
    date: i64,
    row: i64,
    direction: &str,
) -> Value {
    serde_json::json!({
        "type": "sms",
        "id": id,
        "address": address,
        "body": body,
        "date": date,
        "direction": direction,
        "row": row
    })
}

pub fn call_json(id: &str, address: &str, date: i64, state: &str, direction: &str) -> Value {
    serde_json::json!({
        "type": "call",
        "id": id,
        "address": address,
        "date": date,
        "state": state,
        "direction": direction
    })
}

pub fn complete_initial_sync(
    core: &mut ReceiverCore,
    session: &mut Session,
    sync: &Value,
    now: i64,
) {
    let id = sync["id"].as_str().unwrap().to_owned();
    send_event(
        core,
        session,
        serde_json::json!({"type": "sync_begin", "id": id}),
        now,
    );
    send_event(
        core,
        session,
        serde_json::json!({"type": "sync_end", "id": id, "smsCursor": "0:0"}),
        now,
    );
    let _ = core.take_events();
}
