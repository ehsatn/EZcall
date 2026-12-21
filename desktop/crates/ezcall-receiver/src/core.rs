//! Deterministic protocol state machine for a desktop EZcall Receiver.
//!
//! The core is transport-agnostic and synchronous: the engine feeds incoming
//! byte chunks, user action calls return typed results, and the engine drains
//! outbound control bodies and [`ReceiverEvent`]s. This makes every protocol
//! transition testable without hardware, sockets or an async runtime.

use crate::error::ReceiverError;
use crate::events::{DisconnectReason, ReceiverEvent, SmsSendState};
use crate::model::{
    apply_live_sms, apply_sms_page, apply_sms_read_result, apply_unread_rows, delete_sms,
    enforce_limits, foreground_call, history_kind, is_canonical_uuid, is_digest, merge_sms,
    parse_call, parse_contact, parse_recording_meta, parse_sender_status, parse_sms,
    parse_sms_deletion_ids, parse_sms_deletion_receipts, purge_revoked_data, sms_recipient,
    sort_contacts, valid_history_call, valid_sms_body, CallState, Direction, ReceivedCall,
    ReceivedContact, ReceivedSms, ReceiverData, RecordingMeta, RemoteCallControl,
    SenderCapabilities, SenderStatus, SmsCursor, SmsDeletionReceipt, CALL_HISTORY_LIMIT_REQUEST,
    MAX_CALL_HISTORY, MAX_CONTACTS, MAX_MANAGED_CALLS, MAX_SMS_DELETE_BATCH, MAX_SMS_READ_BATCH,
};
use crate::net::{RecordingLanOffer, MAX_RECORDING_BYTES};
use crate::pairing::{PairRecord, PairStore};
use crate::store::{RecordingWriter, Vault};
use ezcall_protocol::wire::{
    self, CentralHello, FrameReader, Session, WireError, MAX_FRAME, SESSION_OVERHEAD,
};
use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use zeroize::Zeroize;

const HANDSHAKE_READY_TIMEOUT_MS: i64 = 15_000;
const SMS_TIMEOUT_MS: i64 = 30_000;
const SMS_STATUS_TIMEOUT_MS: i64 = 35_000;
const SMS_DELETE_TIMEOUT_MS: i64 = 20_000;
const SMS_READ_TIMEOUT_MS: i64 = 15_000;
const CALL_ACTION_TIMEOUT_MS: i64 = 16_000;
const CALL_RECOVERY_WINDOW_MS: i64 = 18_000;
const SYNC_TIMEOUT_MS: i64 = 60_000;
const RECORDINGS_TIMEOUT_MS: i64 = 20_000;
const RECORDING_DOWNLOAD_TIMEOUT_MS: i64 = 50_000;

const MAX_ERROR_MESSAGE_CHARS: usize = 250;
const SMS_UNCONFIRMED: &str =
    "No SMS confirmation received. Check the sending phone before retrying.";
const SMS_CHECKING: &str = "Checking SMS status on the sending phone…";
const SMS_READ_UNCONFIRMED: &str = "SMS read state was not confirmed.";
const CALL_UNCONFIRMED: &str = "Call status was not confirmed. Check the sending phone.";
const CALL_LOST: &str = "Call connection lost.";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReceiverConfig {
    pub device_name: String,
    /// Test-only: allow loopback recording endpoints (private/link-local only
    /// when false).
    pub allow_loopback_lan: bool,
}

impl Default for ReceiverConfig {
    fn default() -> Self {
        Self {
            device_name: "EZcall Desktop".to_owned(),
            allow_loopback_lan: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionState {
    Disconnected,
    AwaitingHelloReply,
    AwaitingSenderReady,
    Connected,
}

impl ConnectionState {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Disconnected => "disconnected",
            Self::AwaitingHelloReply => "awaiting_hello_reply",
            Self::AwaitingSenderReady => "awaiting_sender_ready",
            Self::Connected => "connected",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CallControlAction {
    Hold,
    Resume,
    Swap,
    Take,
    Handset,
}

impl CallControlAction {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Hold => "hold",
            Self::Resume => "resume",
            Self::Swap => "swap",
            Self::Take => "take",
            Self::Handset => "handset",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingSmsInfo {
    pub id: String,
    pub address: Option<String>,
    pub body: Option<String>,
    pub date: Option<i64>,
    pub checking: bool,
    pub recoverable: bool,
    pub status: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingCallInfo {
    pub id: String,
    pub command: String,
    pub quick_end: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallRecoveryInfo {
    pub id: String,
    pub persistent: bool,
    pub requested: bool,
    pub ending: bool,
    pub confirmed_active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CallErrorInfo {
    pub call_id: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ReceiverSnapshot {
    pub device_name: String,
    pub connection: ConnectionState,
    pub paired: bool,
    pub pairing_pending: bool,
    pub capabilities: Option<SenderCapabilities>,
    pub sender_status: Option<SenderStatus>,
    pub data: ReceiverData,
    pub active_call: Option<ReceivedCall>,
    pub managed_calls: Vec<ReceivedCall>,
    pub pending_call: Option<PendingCallInfo>,
    pub pending_sms: Option<PendingSmsInfo>,
    pub syncing: bool,
    pub sync_failed: bool,
    pub sms_read_paused: bool,
    pub call_recovery: Option<CallRecoveryInfo>,
    pub call_error: Option<CallErrorInfo>,
    pub recordings_supported: bool,
    pub recordings_loading: bool,
    pub recordings: Option<Vec<RecordingMeta>>,
    pub recordings_error: Option<String>,
    pub recording_download_id: Option<String>,
    pub recording_download_error: Option<String>,
}

pub struct RecordingFetchJob {
    pub request_id: String,
    pub recording_id: String,
    pub offer: RecordingLanOffer,
    pub(crate) writer: RecordingWriter,
    pub(crate) cancel: Arc<AtomicBool>,
    pub(crate) epoch: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum Phase {
    Disconnected,
    AwaitHelloReply,
    AwaitSenderReady,
    Live,
}

#[derive(Debug, Clone)]
struct PendingSms {
    id: String,
    address: String,
    body: String,
    date: i64,
    deadline_ms: i64,
    checking: bool,
    recoverable: bool,
    status: String,
}

#[derive(Debug, Clone)]
struct PendingCallAction {
    id: String,
    command: String,
    deadline_ms: i64,
    quick_end: bool,
}

impl PendingCallAction {
    fn hides(&self, call: &ReceivedCall) -> bool {
        self.quick_end && self.id == call.id && call.state == CallState::Dialing
    }

    fn accepts(&self, call: &ReceivedCall) -> bool {
        self.id == call.id
            && (call.state == CallState::Ended
                || (self.command != "call_end" && call.state == CallState::Active)
                || (self.command == "call_dial" && call.state == CallState::Dialing))
    }
}

#[derive(Debug, Clone)]
struct CallRecovery {
    id: String,
    deadline_ms: i64,
    persistent: bool,
    requested: bool,
    ending: bool,
    confirmed_active: bool,
}

#[derive(Debug, Clone)]
struct SmsReadRequest {
    id: String,
    read: bool,
    ids: BTreeSet<String>,
    retries: u8,
    deadline_ms: i64,
}

#[derive(Debug, Clone)]
struct SmsDeletion {
    messages: Vec<ReceivedSms>,
    next: usize,
    request_id: Option<String>,
    all_deleted: bool,
    deadline_ms: i64,
    applied: Vec<String>,
}

#[derive(Debug, Clone)]
struct PendingDownload {
    request_id: String,
    meta: RecordingMeta,
    deadline_ms: i64,
    job_started: bool,
    cancel: Arc<AtomicBool>,
}

#[derive(Debug, Clone)]
struct SyncStage {
    id: String,
    cursor: Option<SmsCursor>,
    begun: bool,
    country: String,
    messages: Vec<ReceivedSms>,
    deleted_ids: BTreeSet<String>,
    deletion_receipts: Vec<SmsDeletionReceipt>,
    deleted_count: usize,
    unread_rows: BTreeSet<i64>,
    calls: Vec<ReceivedCall>,
    contacts: Vec<ReceivedContact>,
    calls_revoked: bool,
    live: Vec<ReceivedSms>,
    deadline_ms: i64,
}

impl SyncStage {
    fn new(id: String, cursor: Option<SmsCursor>, now_ms: i64, calls_revoked: bool) -> Self {
        Self {
            id,
            cursor,
            begun: false,
            country: String::new(),
            messages: Vec::new(),
            deleted_ids: BTreeSet::new(),
            deletion_receipts: Vec::new(),
            deleted_count: 0,
            unread_rows: BTreeSet::new(),
            calls: Vec::new(),
            contacts: Vec::new(),
            calls_revoked,
            live: Vec::new(),
            deadline_ms: now_ms + SYNC_TIMEOUT_MS,
        }
    }
}

fn upsert_by_id<T>(items: &mut Vec<T>, value: T, id: impl Fn(&T) -> &str) {
    let value_id = id(&value).to_owned();
    if let Some(existing) = items.iter_mut().find(|item| id(item) == value_id) {
        *existing = value;
    } else {
        items.push(value);
    }
}

fn truncate_message(value: &str, fallback: &str) -> String {
    let text = if value.trim().is_empty() {
        fallback
    } else {
        value
    };
    text.chars().take(MAX_ERROR_MESSAGE_CHARS).collect()
}

pub struct ReceiverCore {
    config: ReceiverConfig,
    vault: Vault,
    pair_store: Box<dyn PairStore>,
    secret: Option<[u8; 32]>,
    candidate: Option<[u8; 32]>,
    enrolling: bool,
    data: ReceiverData,

    phase: Phase,
    hello: Option<CentralHello>,
    session: Option<Session>,
    frame_reader: FrameReader,
    rotated_on_handshake: bool,

    capabilities: Option<SenderCapabilities>,
    sender_status: Option<SenderStatus>,
    sharing: Option<(Option<bool>, Option<bool>)>,
    shares_call_history: bool,
    sms_workflow_cap: bool,
    incremental_sync: bool,

    snapshot: Option<SyncStage>,
    sync_again: bool,
    syncing: bool,
    sync_failed: bool,

    sms_read_request: Option<SmsReadRequest>,
    sms_read_paused: bool,
    sms_deletion: Option<SmsDeletion>,
    pending_sms: Option<PendingSms>,

    in_call: Option<ReceivedCall>,
    managed_calls: BTreeMap<String, ReceivedCall>,
    pending_call: Option<PendingCallAction>,
    locally_answered: BTreeSet<String>,
    call_recovery: Option<CallRecovery>,
    last_call_error: Option<CallErrorInfo>,

    recordings: Option<Vec<RecordingMeta>>,
    recordings_request_id: Option<String>,
    recordings_request_deadline: Option<i64>,
    recordings_loading: bool,
    recordings_error: Option<String>,
    pending_download: Option<PendingDownload>,
    recording_download_error: Option<String>,
    recording_job: Option<RecordingFetchJob>,
    vault_epoch: u64,

    outbound: VecDeque<Vec<u8>>,
    events: VecDeque<ReceiverEvent>,
    disconnect_requested: bool,
    handshake_deadline_ms: Option<i64>,
}

impl ReceiverCore {
    pub fn new(
        config: ReceiverConfig,
        vault: Vault,
        mut pair_store: Box<dyn PairStore>,
    ) -> Result<Self, ReceiverError> {
        let record = pair_store.load()?;
        let data = vault.load()?;
        let pending_id = vault.pending_sms().ok().flatten();
        let (secret, candidate, enrolling) = match record {
            Some(record) => (Some(record.secret), record.next, false),
            None => (None, None, false),
        };
        let pending_sms = pending_id.map(|id| PendingSms {
            id,
            address: String::new(),
            body: String::new(),
            date: 0,
            deadline_ms: i64::MAX,
            checking: false,
            recoverable: true,
            status: SMS_CHECKING.to_owned(),
        });
        Ok(Self {
            config,
            vault,
            pair_store,
            secret,
            candidate,
            enrolling,
            data,
            phase: Phase::Disconnected,
            hello: None,
            session: None,
            frame_reader: FrameReader::new(),
            rotated_on_handshake: false,
            capabilities: None,
            sender_status: None,
            sharing: None,
            shares_call_history: false,
            sms_workflow_cap: false,
            incremental_sync: false,
            snapshot: None,
            sync_again: false,
            syncing: false,
            sync_failed: false,
            sms_read_request: None,
            sms_read_paused: false,
            sms_deletion: None,
            pending_sms,
            in_call: None,
            managed_calls: BTreeMap::new(),
            pending_call: None,
            locally_answered: BTreeSet::new(),
            call_recovery: None,
            last_call_error: None,
            recordings: None,
            recordings_request_id: None,
            recordings_request_deadline: None,
            recordings_loading: false,
            recordings_error: None,
            pending_download: None,
            recording_download_error: None,
            recording_job: None,
            vault_epoch: 0,
            outbound: VecDeque::new(),
            events: VecDeque::new(),
            disconnect_requested: false,
            handshake_deadline_ms: None,
        })
    }

    // -- output plumbing ----------------------------------------------------

    pub fn take_outbound(&mut self) -> Vec<Vec<u8>> {
        self.outbound.drain(..).collect()
    }

    pub fn take_events(&mut self) -> Vec<ReceiverEvent> {
        self.events.drain(..).collect()
    }

    pub fn take_disconnect_requested(&mut self) -> bool {
        std::mem::take(&mut self.disconnect_requested)
    }

    pub fn take_recording_job(&mut self) -> Option<RecordingFetchJob> {
        self.recording_job.take()
    }

    fn push_event(&mut self, event: ReceiverEvent) {
        self.events.push_back(event);
    }

    fn send_value(&mut self, value: &Value) -> bool {
        let Some(session) = self.session.as_mut() else {
            return false;
        };
        let Ok(plain) = serde_json::to_vec(value) else {
            return false;
        };
        if plain.len() > MAX_FRAME - SESSION_OVERHEAD {
            return false;
        }
        match session.seal(&plain) {
            Ok(sealed) => {
                self.outbound.push_back(sealed);
                true
            }
            Err(_) => false,
        }
    }

    fn send_typed(
        &mut self,
        kind: &str,
        id: &str,
        fields: impl IntoIterator<Item = (&'static str, Value)>,
    ) -> bool {
        let mut obj = Map::new();
        obj.insert("type".to_owned(), Value::String(kind.to_owned()));
        obj.insert("id".to_owned(), Value::String(id.to_owned()));
        for (key, value) in fields {
            obj.insert(key.to_owned(), value);
        }
        self.send_value(&Value::Object(obj))
    }

    fn publish_data(&mut self, next: ReceiverData, event: bool) {
        let changed = next != self.data;
        if !changed {
            return;
        }
        if let Err(error) = self.vault.save_all(&next) {
            self.push_event(ReceiverEvent::StorageError {
                message: error.to_string(),
            });
            return;
        }
        self.data = next;
        if event {
            self.push_event(ReceiverEvent::DataChanged);
        }
    }

    pub fn snapshot(&self) -> ReceiverSnapshot {
        ReceiverSnapshot {
            device_name: self.config.device_name.clone(),
            connection: match self.phase {
                Phase::Disconnected => ConnectionState::Disconnected,
                Phase::AwaitHelloReply => ConnectionState::AwaitingHelloReply,
                Phase::AwaitSenderReady => ConnectionState::AwaitingSenderReady,
                Phase::Live => ConnectionState::Connected,
            },
            paired: self.secret.is_some() && !self.enrolling,
            pairing_pending: self.enrolling && self.secret.is_some(),
            capabilities: self.capabilities.clone(),
            sender_status: self.sender_status.clone(),
            data: self.data.clone(),
            active_call: self.in_call.clone(),
            managed_calls: self.managed_calls.values().cloned().collect(),
            pending_call: self.pending_call.as_ref().map(|action| PendingCallInfo {
                id: action.id.clone(),
                command: action.command.clone(),
                quick_end: action.quick_end,
            }),
            pending_sms: self.pending_sms.as_ref().map(|sms| PendingSmsInfo {
                id: sms.id.clone(),
                address: (!sms.address.is_empty()).then(|| sms.address.clone()),
                body: (!sms.body.is_empty()).then(|| sms.body.clone()),
                date: (sms.date > 0).then_some(sms.date),
                checking: sms.checking,
                recoverable: sms.recoverable,
                status: sms.status.clone(),
            }),
            syncing: self.syncing,
            sync_failed: self.sync_failed,
            sms_read_paused: self.sms_read_paused,
            call_recovery: self
                .call_recovery
                .as_ref()
                .map(|recovery| CallRecoveryInfo {
                    id: recovery.id.clone(),
                    persistent: recovery.persistent,
                    requested: recovery.requested,
                    ending: recovery.ending,
                    confirmed_active: recovery.confirmed_active,
                }),
            call_error: self.last_call_error.clone(),
            recordings_supported: self
                .capabilities
                .as_ref()
                .is_some_and(|caps| caps.recordings),
            recordings_loading: self.recordings_loading,
            recordings: self.recordings.clone(),
            recordings_error: self.recordings_error.clone(),
            recording_download_id: self
                .pending_download
                .as_ref()
                .map(|download| download.meta.recording.clone()),
            recording_download_error: self.recording_download_error.clone(),
        }
    }

    // -- pairing ------------------------------------------------------------

    pub fn set_pairing_secret(&mut self, secret: [u8; 32]) -> Result<(), ReceiverError> {
        if self.secret.is_some() && !self.enrolling {
            return Err(ReceiverError::AlreadyPaired);
        }
        if let Err(error) = self.vault.clear_all() {
            return Err(error.into());
        }
        self.vault_epoch = self.vault_epoch.wrapping_add(1);
        self.clear_download();
        self.data = ReceiverData::default();
        self.secret = Some(secret);
        self.candidate = None;
        self.enrolling = true;
        self.session = None;
        self.hello = None;
        self.phase = Phase::Disconnected;
        self.frame_reader.reset();
        self.pending_sms = None;
        self.sms_deletion = None;
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.pending_call = None;
        self.call_recovery = None;
        self.in_call = None;
        self.managed_calls.clear();
        self.locally_answered.clear();
        self.last_call_error = None;
        self.recordings = None;
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        self.recordings_error = None;
        self.recording_download_error = None;
        self.snapshot = None;
        self.syncing = false;
        self.sync_again = false;
        self.sync_failed = false;
        self.handshake_deadline_ms = None;
        self.push_event(ReceiverEvent::DataChanged);
        Ok(())
    }

    pub fn forget_pairing(&mut self, _now_ms: i64) -> Result<(), ReceiverError> {
        // Keep the pairing/data intact if the keychain record cannot be
        // removed, so the user can retry forget instead of seeing the pairing
        // resurrect on the next launch.
        self.pair_store.clear()?;
        let vault_result = self.vault.clear_all();
        self.vault_epoch = self.vault_epoch.wrapping_add(1);
        self.clear_download();
        let _ = self.vault.persist_pending_sms(None);
        self.data = ReceiverData::default();
        self.secret = None;
        self.candidate = None;
        self.enrolling = false;
        self.pending_sms = None;
        self.sms_deletion = None;
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.pending_call = None;
        self.in_call = None;
        self.managed_calls.clear();
        self.locally_answered.clear();
        self.call_recovery = None;
        self.last_call_error = None;
        self.recordings = None;
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        self.recordings_error = None;
        self.recording_download_error = None;
        self.snapshot = None;
        self.syncing = false;
        self.sync_again = false;
        self.sync_failed = false;
        if self.phase != Phase::Disconnected {
            self.phase = Phase::Disconnected;
            self.session = None;
            self.hello = None;
            self.frame_reader.reset();
            self.handshake_deadline_ms = None;
            self.capabilities = None;
            self.sender_status = None;
            self.sharing = None;
            self.shares_call_history = false;
            self.sms_workflow_cap = false;
            self.incremental_sync = false;
            self.disconnect_requested = true;
            self.push_event(ReceiverEvent::Disconnected {
                reason: DisconnectReason::Local,
            });
        }
        self.push_event(ReceiverEvent::PairingForgotten);
        self.push_event(ReceiverEvent::DataChanged);
        match vault_result {
            Ok(()) => Ok(()),
            Err(error) => {
                let message = error.to_string();
                self.push_event(ReceiverEvent::StorageError { message });
                Err(error.into())
            }
        }
    }

    pub fn has_pairing(&self) -> bool {
        self.secret.is_some() && !self.enrolling
    }

    pub fn is_pairing_pending(&self) -> bool {
        self.enrolling && self.secret.is_some()
    }

    // -- link lifecycle -----------------------------------------------------

    pub fn on_transport_connected(
        &mut self,
        receiver_keys_present: bool,
    ) -> Result<(), ReceiverError> {
        if self.phase != Phase::Disconnected {
            return Err(ReceiverError::AlreadyConnected);
        }
        let mut keys: Vec<[u8; 32]> = Vec::new();
        if let Some(secret) = self.secret {
            keys.push(secret);
        }
        if let Some(candidate) = self.candidate {
            keys.push(candidate);
        }
        if keys.is_empty() {
            return Err(ReceiverError::NoPairing);
        }
        self.frame_reader.reset();
        self.session = None;
        self.capabilities = None;
        self.sender_status = None;
        self.sharing = None;
        self.shares_call_history = false;
        self.sms_workflow_cap = false;
        self.incremental_sync = false;
        self.snapshot = None;
        self.syncing = false;
        self.sync_again = false;
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        self.clear_download();
        self.last_call_error = None;
        self.disconnect_requested = false;
        self.outbound.clear();

        let hello = CentralHello::generate();
        let request = hello.request();
        let body = if receiver_keys_present {
            let refs: Vec<&[u8; 32]> = keys.iter().collect();
            wire::receiver_hello(&request, &refs)
                .map_err(|error| ReceiverError::Protocol(error.to_string()))?
        } else {
            request.to_vec()
        };
        self.hello = Some(hello);
        self.phase = Phase::AwaitHelloReply;
        self.outbound.push_back(body);
        Ok(())
    }

    pub fn on_link_closed(&mut self, now_ms: i64, reason: DisconnectReason) {
        if self.phase != Phase::Disconnected {
            self.close_link(now_ms, reason, false);
        }
    }

    pub fn on_bytes(&mut self, bytes: &[u8], now_ms: i64) {
        if self.phase == Phase::Disconnected {
            return;
        }
        let mut bodies: Vec<Vec<u8>> = Vec::new();
        let result = self
            .frame_reader
            .feed(bytes, |body| bodies.push(body.to_vec()));
        if result.is_err() {
            self.fail_link(
                now_ms,
                DisconnectReason::Protocol("invalid frame length".to_owned()),
            );
            return;
        }
        for body in bodies {
            if self.phase == Phase::Disconnected {
                break;
            }
            self.process_frame(&body, now_ms);
        }
    }

    fn fail_link(&mut self, now_ms: i64, reason: DisconnectReason) {
        self.close_link(now_ms, reason, true);
    }

    fn fail_protocol(&mut self, now_ms: i64, detail: impl Into<String>) {
        let detail = detail.into();
        self.push_event(ReceiverEvent::ProtocolNotice {
            message: detail.clone(),
        });
        self.fail_link(now_ms, DisconnectReason::Protocol(detail));
    }

    fn close_link(&mut self, now_ms: i64, reason: DisconnectReason, request_disconnect: bool) {
        if self.phase == Phase::Disconnected {
            if request_disconnect {
                self.disconnect_requested = true;
            }
            return;
        }
        let was_live = self.phase == Phase::Live;
        self.phase = Phase::Disconnected;
        self.hello = None;
        self.session = None;
        self.frame_reader.reset();
        self.handshake_deadline_ms = None;
        self.disconnect_requested = self.disconnect_requested || request_disconnect;
        if was_live {
            self.handle_live_link_loss(now_ms);
        } else {
            self.commands_clear_connection_state();
        }
        self.push_event(ReceiverEvent::Disconnected { reason });
    }

    fn clear_download(&mut self) {
        if let Some(download) = self.pending_download.take() {
            download.cancel.store(true, Ordering::Relaxed);
        }
        if let Some(job) = self.recording_job.take() {
            job.cancel.store(true, Ordering::Relaxed);
        }
    }

    fn commands_clear_connection_state(&mut self) {
        self.capabilities = None;
        self.sender_status = None;
        self.sharing = None;
        self.shares_call_history = false;
        self.sms_workflow_cap = false;
        self.incremental_sync = false;
        self.snapshot = None;
        self.syncing = false;
        self.sync_again = false;
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        self.clear_download();
    }

    fn handle_live_link_loss(&mut self, now_ms: i64) {
        if let Some(pending) = self.pending_sms.take() {
            if pending.recoverable {
                let mut kept = pending;
                kept.checking = false;
                kept.deadline_ms = i64::MAX;
                self.pending_sms = Some(kept);
            } else {
                let _ = self.vault.persist_pending_sms(None);
                self.push_event(ReceiverEvent::SmsResult {
                    id: pending.id,
                    sent: false,
                    message: Some(SMS_UNCONFIRMED.to_owned()),
                    message_id: None,
                    unconfirmed: true,
                });
            }
        }
        if let Some(deletion) = self.sms_deletion.take() {
            self.push_event(ReceiverEvent::SmsDeleteResult {
                applied: deletion.applied,
                ok: false,
            });
        }
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.pending_call = None;
        let resume_supported = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.resume_call);
        let persistent = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.persistent_call);
        let mut interrupted = self
            .in_call
            .clone()
            .filter(ReceivedCall::can_recover_control)
            .or_else(|| {
                self.managed_calls
                    .values()
                    .find(|call| call.can_recover_control())
                    .cloned()
            });
        if self.call_recovery.is_none()
            && resume_supported
            && interrupted.is_some()
            && self.capabilities.is_some()
        {
            let call = interrupted.take().expect("checked");
            self.call_recovery = Some(CallRecovery {
                id: call.id,
                deadline_ms: now_ms + CALL_RECOVERY_WINDOW_MS,
                persistent,
                requested: false,
                ending: false,
                confirmed_active: false,
            });
        } else if let Some(recovery) = self.call_recovery.as_mut() {
            recovery.confirmed_active = false;
            recovery.requested = false;
        }
        if let Some(recovery) = self.call_recovery.clone() {
            let id = recovery.id.clone();
            self.managed_calls.retain(|call_id, call| {
                *call_id == id
                    || (recovery.persistent && call.owned() && call.can_recover_control())
            });
            self.in_call = self
                .managed_calls
                .get(&id)
                .cloned()
                .or_else(|| self.in_call.take().filter(|call| call.id == id));
        } else {
            self.in_call = None;
            self.managed_calls.clear();
        }
        let active_id = self
            .call_recovery
            .as_ref()
            .map(|recovery| recovery.id.clone())
            .unwrap_or_default();
        let mut data = self.data.clone();
        let mut changed = false;
        for call in &mut data.calls {
            if call.state != CallState::Ended && call.id != active_id {
                call.state = CallState::Ended;
                changed = true;
            }
        }
        if changed {
            self.publish_data(data, true);
        }
        self.commands_clear_connection_state();
        self.last_call_error = None;
    }

    // -- frame dispatch -----------------------------------------------------

    fn process_frame(&mut self, body: &[u8], now_ms: i64) {
        match self.phase {
            Phase::AwaitHelloReply => self.handle_hello_reply(body, now_ms),
            Phase::AwaitSenderReady => self.handle_sender_ready(body, now_ms),
            Phase::Live => self.handle_live_frame(body, now_ms),
            Phase::Disconnected => {}
        }
    }

    fn pairing_keys(&self) -> Vec<[u8; 32]> {
        let mut keys = Vec::new();
        if let Some(secret) = self.secret {
            keys.push(secret);
        }
        if let Some(candidate) = self.candidate {
            keys.push(candidate);
        }
        keys
    }

    fn handle_hello_reply(&mut self, body: &[u8], now_ms: i64) {
        let Some(hello) = self.hello.take() else {
            self.fail_link(
                now_ms,
                DisconnectReason::HandshakeFailed("unexpected hello state".to_owned()),
            );
            return;
        };
        let keys = self.pairing_keys();
        let refs: Vec<&[u8]> = keys.iter().map(|key| key.as_slice()).collect();
        let accepted = match hello.accept_any(&refs, body) {
            Ok(result) => result,
            Err(error) => {
                let detail = match error {
                    WireError::ProofMismatch => "Android proof failed".to_owned(),
                    other => format!("invalid hello reply: {other}"),
                };
                self.push_event(ReceiverEvent::HandshakeFailed {
                    detail: detail.clone(),
                });
                self.close_link(now_ms, DisconnectReason::HandshakeFailed(detail), true);
                return;
            }
        };
        let (index, session) = accepted;
        let used = keys[index];
        let next = *session.rotation_key();
        let record = PairRecord::new(used, Some(next));
        let rotated = if self.enrolling {
            if let Err(error) = self.pair_store.save(&record) {
                let detail = format!("could not save pairing: {error}");
                self.push_event(ReceiverEvent::HandshakeFailed {
                    detail: detail.clone(),
                });
                self.close_link(now_ms, DisconnectReason::HandshakeFailed(detail), true);
                return;
            }
            self.secret = Some(used);
            self.candidate = Some(next);
            self.enrolling = false;
            true
        } else {
            match self.pair_store.save(&record) {
                Ok(()) => {
                    self.secret = Some(used);
                    self.candidate = Some(next);
                    true
                }
                Err(error) => {
                    self.push_event(ReceiverEvent::StorageError {
                        message: format!("could not persist rotated key: {error}"),
                    });
                    false
                }
            }
        };
        if rotated {
            self.push_event(ReceiverEvent::PairingUpdated { rotated: true });
        }
        self.rotated_on_handshake = rotated;
        self.session = Some(session);
        let ready = self.receiver_ready_value(rotated);
        if !self.send_value(&ready) {
            self.fail_link(
                now_ms,
                DisconnectReason::Protocol("could not seal receiver ready".to_owned()),
            );
            return;
        }
        self.phase = Phase::AwaitSenderReady;
        self.handshake_deadline_ms = Some(now_ms + HANDSHAKE_READY_TIMEOUT_MS);
    }

    fn receiver_ready_value(&self, rotated: bool) -> Value {
        let mut obj = Map::new();
        obj.insert("type".to_owned(), Value::String("ready".to_owned()));
        obj.insert("unpair".to_owned(), Value::String("1".to_owned()));
        obj.insert("ping_reply".to_owned(), Value::String("1".to_owned()));
        obj.insert("sms_tombstones".to_owned(), Value::String("1".to_owned()));
        obj.insert("call_controls".to_owned(), Value::String("1".to_owned()));
        obj.insert("call_ownership".to_owned(), Value::String("1".to_owned()));
        if !self.config.device_name.trim().is_empty() {
            obj.insert(
                "device_name".to_owned(),
                Value::String(self.config.device_name.clone()),
            );
        }
        if rotated {
            obj.insert("rekey".to_owned(), Value::String("1".to_owned()));
        }
        Value::Object(obj)
    }

    fn handle_sender_ready(&mut self, body: &[u8], now_ms: i64) {
        let Some(session) = self.session.as_mut() else {
            self.fail_link(
                now_ms,
                DisconnectReason::Protocol("missing session".to_owned()),
            );
            return;
        };
        let plain = match session.open(body) {
            Ok(plain) => plain,
            Err(error) => {
                self.fail_protocol(now_ms, format!("session open failed: {error}"));
                return;
            }
        };
        let value: Value = match serde_json::from_slice(&plain) {
            Ok(value) => value,
            Err(_) => {
                self.fail_protocol(now_ms, "invalid JSON in ready".to_owned());
                return;
            }
        };
        if value.get("type").and_then(Value::as_str) != Some("ready") {
            self.fail_protocol(now_ms, "expected sender ready".to_owned());
            return;
        }
        self.phase = Phase::Live;
        self.handshake_deadline_ms = None;
        self.push_event(ReceiverEvent::Connected {
            rotated: self.rotated_on_handshake,
        });
    }

    fn handle_live_frame(&mut self, body: &[u8], now_ms: i64) {
        let Some(session) = self.session.as_mut() else {
            self.fail_protocol(now_ms, "missing session".to_owned());
            return;
        };
        let plain = match session.open(body) {
            Ok(plain) => plain,
            Err(error) => {
                self.fail_protocol(now_ms, format!("session open failed: {error}"));
                return;
            }
        };
        let value: Value = match serde_json::from_slice(&plain) {
            Ok(value) => value,
            Err(_) => {
                self.fail_protocol(now_ms, "invalid JSON in sealed frame".to_owned());
                return;
            }
        };
        let Some(kind) = value.get("type").and_then(Value::as_str).map(str::to_owned) else {
            self.fail_protocol(now_ms, "event missing type".to_owned());
            return;
        };
        self.handle_event(&kind, &value, now_ms);
    }

    // -- event handling -----------------------------------------------------

    fn handle_event(&mut self, kind: &str, value: &Value, now_ms: i64) {
        let id = value
            .get("id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_owned();
        match kind {
            "ready" => {}
            "capabilities" => {
                if let Some(caps) = SenderCapabilities::parse(value) {
                    self.receive_capabilities(caps, now_ms);
                }
            }
            "contact_result" => {}
            "ping" => {
                if id.len() == 36
                    && uuid::Uuid::parse_str(&id)
                        .is_ok_and(|uuid| uuid.to_string().eq_ignore_ascii_case(&id))
                {
                    self.send_typed("pong", &id, []);
                }
            }
            "pong" => {}
            "sender_status" => {
                if let Some(status) = parse_sender_status(value) {
                    self.sender_status = Some(status.clone());
                    self.push_event(ReceiverEvent::SenderStatus(status));
                }
            }
            "network_result"
            | "phone_tools_result"
            | "sms_schedule_result"
            | "sms_schedule_changed"
            | "call_end_confirmed" => {}
            "call" => {
                if let Some(mut call) = parse_call(value, false) {
                    self.receive_call(&mut call, now_ms);
                }
            }
            "call_error" => {
                if self
                    .pending_call
                    .as_ref()
                    .is_some_and(|action| action.id == id)
                    || self.call(&id).is_some()
                    || self
                        .call_recovery
                        .as_ref()
                        .is_some_and(|recovery| recovery.id == id)
                {
                    if self
                        .call(&id)
                        .is_some_and(|call| call.state == CallState::Ringing)
                    {
                        self.locally_answered.remove(&id);
                    }
                    if self
                        .pending_call
                        .as_ref()
                        .is_some_and(|action| action.id == id)
                    {
                        self.pending_call = None;
                    }
                    if self
                        .call_recovery
                        .as_ref()
                        .is_some_and(|recovery| recovery.id == id)
                    {
                        self.finish_recovery(now_ms, CALL_LOST, false);
                    }
                    let detail = truncate_message(
                        value.get("message").and_then(Value::as_str).unwrap_or(""),
                        "The sending phone could not complete the call action.",
                    );
                    self.last_call_error = Some(CallErrorInfo {
                        call_id: id.clone(),
                        message: detail.clone(),
                    });
                    self.push_event(ReceiverEvent::CallError {
                        call_id: Some(id),
                        message: detail,
                    });
                }
            }
            "call_resumed" => {
                if self
                    .call_recovery
                    .as_ref()
                    .is_some_and(|recovery| recovery.id == id && !recovery.ending)
                {
                    self.call_recovery = None;
                    let audio = value.get("audio").and_then(Value::as_bool).unwrap_or(false);
                    self.push_event(ReceiverEvent::CallResumed { call_id: id, audio });
                }
            }
            "sms" => {
                if let Some(sms) = parse_sms(value) {
                    let sms = if sms.direction == Direction::In && sms.read.is_none() {
                        ReceivedSms {
                            read: Some(false),
                            ..sms
                        }
                    } else {
                        sms
                    };
                    self.receive_live_sms(sms);
                }
            }
            "sms_read_result" => self.finish_sms_read(&id, value, now_ms),
            "sms_delete_result" => self.sms_deletion_result(&id, value, now_ms),
            "sync_changed" => {
                self.request_sync(now_ms);
            }
            "sms_result" => self.finish_sms_result(&id, value, now_ms),
            "sms_status" => {
                if self.pending_sms.as_ref().is_some_and(|sms| sms.id == id)
                    && value.get("state").and_then(Value::as_str) == Some("unknown")
                {
                    self.finish_sms_unconfirmed();
                }
            }
            "recordings_batch" => self.receive_recordings(&id, value),
            "recording_lan" => self.receive_recording_lan(&id, value, now_ms),
            "recording_error" => self.receive_recording_error(&id, value),
            "sync_lan" | "sync_begin" | "sms_batch" | "sms_deleted_batch" | "sms_unread_batch"
            | "contacts_batch" | "calls_batch" | "sync_end" | "error" => {
                self.handle_sync_control(kind, &id, value, now_ms);
            }
            "unpair" if is_canonical_uuid(&id) => {
                self.handle_unpair(id, now_ms);
            }
            _ => {
                // Unknown event types are ignored gracefully (Android receiver
                // behavior); audio events are intentionally out of scope.
            }
        }
    }

    fn receive_capabilities(&mut self, caps: SenderCapabilities, now_ms: i64) {
        let first_capabilities = self.capabilities.is_none();
        let old_sharing = self.sharing;
        let old_pages = self.incremental_sync;
        let old_workflow = self.sms_workflow_cap;
        let old_call_history = self.shares_call_history;
        let grants = (caps.texts, caps.contacts);
        let pages = caps.incremental_sync;
        let workflow = caps.sms_workflow;
        let call_history = caps.call_history;
        let restart_sync = old_sharing != Some(grants)
            || old_pages != pages
            || old_workflow != workflow
            || old_call_history != call_history;
        if restart_sync {
            self.snapshot = None;
            self.syncing = false;
            self.sync_again = false;
            self.sms_read_request = None;
            self.sms_read_paused = false;
        }
        if !call_history {
            if let Some(stage) = self.snapshot.as_mut() {
                stage.calls_revoked = true;
            }
        }
        self.sharing = Some(grants);
        self.incremental_sync = pages;
        self.sms_workflow_cap = workflow;
        self.shares_call_history = call_history;
        self.capabilities = Some(caps.clone());

        let texts_revoked = caps.texts == Some(false);
        let contacts_revoked = caps.contacts == Some(false);
        let history_revoked = !call_history;
        if texts_revoked || contacts_revoked || history_revoked {
            let mut next = self.data.clone();
            purge_revoked_data(&mut next, texts_revoked, contacts_revoked, history_revoked);
            if next != self.data {
                self.publish_data(next, true);
            }
        }

        let mirror = caps.sms_workflow && caps.texts != Some(false) && caps.sms_read_write;
        let generation = caps.sms_read_generation.clone();
        if !mirror || generation != self.data.sms_local.read_generation {
            self.sms_read_request = None;
            self.sms_read_paused = false;
        }
        let local = self.data.sms_local.with_read_access(mirror, generation);
        if local != self.data.sms_local {
            let mut next = self.data.clone();
            next.sms_local = local;
            if let Err(error) = self.vault.save_all(&next) {
                self.push_event(ReceiverEvent::StorageError {
                    message: error.to_string(),
                });
                self.sms_read_paused = true;
            } else {
                self.data = next;
                self.push_event(ReceiverEvent::DataChanged);
            }
        }

        if !caps.recordings {
            self.recordings = None;
            self.recordings_request_id = None;
            self.recordings_request_deadline = None;
            self.recordings_loading = false;
            self.recordings_error = None;
            self.clear_download();
            self.recording_download_error = None;
        }

        if !caps.call_controls && self.managed_calls.is_empty() {
            if let Some(active) = caps.active_call_id.as_deref() {
                if active.is_empty() || is_canonical_uuid(active) {
                    if self
                        .call_recovery
                        .as_ref()
                        .is_some_and(|recovery| recovery.id != active)
                    {
                        self.finish_recovery(now_ms, CALL_LOST, true);
                    }
                    self.receive_call_history_close(active);
                }
            }
        }

        self.push_event(ReceiverEvent::Capabilities(caps.clone()));

        self.request_call_recovery(now_ms);
        if first_capabilities && self.pending_sms.is_some() {
            self.check_pending_sms(now_ms);
        }
        if restart_sync || (self.sync_again && self.sms_read_request.is_none()) {
            self.sync_again = false;
            if !self.request_sync(now_ms) {
                // request_sync sets sync_again when busy.
            }
        }
        if mirror {
            self.flush_sms_read(now_ms, false);
        }
    }

    fn receive_live_sms(&mut self, sms: ReceivedSms) {
        if self.sharing.and_then(|(texts, _)| texts) == Some(false) {
            return;
        }
        let known = self.data.messages.iter().any(|stored| stored.id == sms.id)
            || sms.row.is_some_and(|row| {
                self.data
                    .messages
                    .iter()
                    .any(|stored| stored.row == Some(row))
            });
        let mut next = self.data.clone();
        let applied = apply_live_sms(&mut next, sms.clone(), self.sms_workflow_cap);
        if !applied {
            return;
        }
        if let Some(stage) = self.snapshot.as_mut() {
            stage.live = merge_sms(std::slice::from_ref(&sms), &stage.live, true);
        }
        self.publish_data(next, true);
        self.push_event(ReceiverEvent::SmsReceived {
            sms,
            is_new: !known,
        });
    }

    // -- sync ---------------------------------------------------------------

    fn texts_allowed(&self) -> bool {
        self.sharing.and_then(|(texts, _)| texts) != Some(false)
    }

    fn contacts_allowed(&self) -> bool {
        self.sharing.and_then(|(_, contacts)| contacts) != Some(false)
    }

    pub fn request_sync(&mut self, now_ms: i64) -> bool {
        if self.phase != Phase::Live || self.sharing.is_none() {
            return false;
        }
        if self.snapshot.is_some() || self.sms_read_request.is_some() {
            self.sync_again = true;
            return false;
        }
        self.start_sync(now_ms)
    }

    fn start_sync(&mut self, now_ms: i64) -> bool {
        let cursor = if !self.incremental_sync {
            None
        } else if self.sms_workflow_cap && !self.data.sms_workflow {
            Some(SmsCursor::START)
        } else {
            Some(self.data.sms_cursor.unwrap_or(SmsCursor::START))
        };
        let id = uuid::Uuid::new_v4().to_string();
        let mut fields: Vec<(&'static str, Value)> = vec![
            ("watch", Value::Bool(true)),
            ("contact_photo", Value::Bool(true)),
        ];
        if let Some(cursor) = cursor {
            fields.push(("smsCursor", Value::String(cursor.encode())));
        }
        if self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.call_history)
        {
            fields.push(("callHistory", Value::Bool(true)));
            fields.push((
                "callHistoryLimit",
                Value::Number(CALL_HISTORY_LIMIT_REQUEST.into()),
            ));
            if let Some(version) = &self.data.call_history_version {
                fields.push(("callHistoryVersion", Value::String(version.clone())));
            }
        }
        if self.sms_workflow_cap && cursor.is_some() {
            fields.push(("smsWorkflow", Value::from(1)));
        }
        if cursor.is_some() {
            if let Some(version) = &self.data.contacts_version {
                fields.push(("contactsVersion", Value::String(version.clone())));
            }
        }
        let calls_revoked = self
            .snapshot
            .as_ref()
            .is_some_and(|stage| stage.calls_revoked);
        if !self.send_typed("sync", &id, fields) {
            return false;
        }
        self.snapshot = Some(SyncStage::new(id.clone(), cursor, now_ms, calls_revoked));
        self.syncing = true;
        self.sync_failed = false;
        self.push_event(ReceiverEvent::SyncStarted { id });
        true
    }

    fn handle_sync_control(&mut self, kind: &str, id: &str, packet: &Value, now_ms: i64) {
        if kind == "sync_lan" {
            return;
        }
        let Some(mut stage) = self.snapshot.take() else {
            return;
        };
        if stage.id != id {
            self.snapshot = Some(stage);
            return;
        }
        match kind {
            "sync_begin" => {
                if stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                stage.begun = true;
                let country = packet
                    .get("country")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_uppercase();
                stage.country = if country.chars().count() == 2
                    && country.bytes().all(|b| b.is_ascii_uppercase())
                {
                    country
                } else {
                    String::new()
                };
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "error" => {
                let message = truncate_message(
                    packet.get("message").and_then(Value::as_str).unwrap_or(""),
                    "Sync failed. Try again.",
                );
                self.finish_sync_failed(message);
            }
            "sms_batch" => {
                if !stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                let Some(items) = packet.get("items").and_then(Value::as_array) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                if items.len() > 100 {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                let parsed: Vec<ReceivedSms> = items.iter().filter_map(parse_sms).collect();
                let mut candidate = stage.messages.clone();
                for sms in parsed {
                    upsert_by_id(&mut candidate, sms, |item| item.id.as_str());
                }
                if candidate.len() > 100 {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                stage.messages = candidate;
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "sms_deleted_batch" => {
                if !stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                if self.sharing.and_then(|(texts, _)| texts) != Some(true) {
                    self.snapshot = Some(stage);
                    return;
                }
                let Some(deleted) = parse_sms_deletion_ids(packet) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                let Some(receipts) = parse_sms_deletion_receipts(packet, deleted.len()) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                if receipts
                    .iter()
                    .any(|receipt| !deleted.contains(&receipt.id))
                {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                let raw_count = packet
                    .get("ids")
                    .and_then(Value::as_array)
                    .map(Vec::len)
                    .unwrap_or(0);
                if stage.deleted_count + raw_count > 5_000 {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                stage.deleted_count += raw_count;
                stage.deleted_ids.extend(deleted);
                for receipt in receipts {
                    if !stage.deletion_receipts.contains(&receipt) {
                        stage.deletion_receipts.push(receipt);
                    }
                }
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "sms_unread_batch" => {
                if !stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                if !self.sms_workflow_cap {
                    self.snapshot = Some(stage);
                    return;
                }
                let Some(rows) = packet.get("rows").and_then(Value::as_array) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                if rows.len() > 250 || stage.unread_rows.len() + rows.len() > 5_000 {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                let mut parsed = Vec::with_capacity(rows.len());
                for row in rows {
                    let Some(row) = row.as_i64().filter(|row| *row > 0) else {
                        self.finish_sync_failed("Sync failed. Try again.".to_owned());
                        return;
                    };
                    parsed.push(row);
                }
                stage.unread_rows.extend(parsed);
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "calls_batch" => {
                if !stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                if !self.shares_call_history || stage.calls_revoked {
                    self.snapshot = Some(stage);
                    return;
                }
                let Some(items) = packet.get("items").and_then(Value::as_array) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                let mut parsed = Vec::with_capacity(items.len());
                for item in items {
                    let Some(call) = parse_call(item, false) else {
                        self.finish_sync_failed("Sync failed. Try again.".to_owned());
                        return;
                    };
                    if !valid_history_call(&call) {
                        self.finish_sync_failed("Sync failed. Try again.".to_owned());
                        return;
                    }
                    parsed.push(call);
                }
                if stage.calls.len() + parsed.len() > MAX_CALL_HISTORY {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                for call in parsed {
                    upsert_by_id(&mut stage.calls, call, |item| item.id.as_str());
                }
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "contacts_batch" => {
                if !stage.begun {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                let Some(items) = packet.get("items").and_then(Value::as_array) else {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                };
                if items.len() > MAX_CONTACTS {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
                for item in items {
                    let Some(contact) = parse_contact(item) else {
                        continue;
                    };
                    if contact.id.starts_with(crate::model::DEVICE_CONTACT_PREFIX) {
                        continue;
                    }
                    if stage.contacts.len() < MAX_CONTACTS {
                        upsert_by_id(&mut stage.contacts, contact, |c| c.id.as_str());
                    }
                }
                stage.deadline_ms = now_ms + SYNC_TIMEOUT_MS;
                self.snapshot = Some(stage);
            }
            "sync_end" => {
                self.commit_sync(stage, packet, now_ms);
            }
            _ => {
                self.snapshot = Some(stage);
            }
        }
    }

    fn finish_sync_failed(&mut self, message: String) {
        self.snapshot = None;
        self.syncing = false;
        self.sync_failed = true;
        self.sync_again = false;
        self.push_event(ReceiverEvent::SyncFailed {
            message: message.clone(),
        });
    }

    fn commit_sync(&mut self, stage: SyncStage, packet: &Value, now_ms: i64) {
        if !stage.begun {
            self.finish_sync_failed("Sync failed. Try again.".to_owned());
            return;
        }
        let sms_allowed = self.texts_allowed();
        let contacts_allowed = self.contacts_allowed();
        let cursor = packet
            .get("smsCursor")
            .and_then(Value::as_str)
            .and_then(SmsCursor::decode);
        let more = sms_allowed
            && packet
                .get("moreSMS")
                .and_then(Value::as_bool)
                .unwrap_or(false);
        let has_cursor_field = packet.get("smsCursor").is_some();
        let version = match packet.get("contactsVersion") {
            None => None,
            Some(value) => match value.as_str().filter(|value| is_digest(value)) {
                Some(version) => Some(version.to_owned()),
                None => {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
            },
        };
        let has_read_state =
            packet.get("smsReadFloor").is_some() || packet.get("smsReadCeiling").is_some();
        let floor = packet
            .get("smsReadFloor")
            .and_then(Value::as_str)
            .and_then(SmsCursor::decode);
        let ceiling = packet
            .get("smsReadCeiling")
            .and_then(Value::as_str)
            .and_then(SmsCursor::decode);
        let call_version = match packet.get("callHistoryVersion") {
            None => None,
            Some(value) => match value.as_str().filter(|value| is_digest(value)) {
                Some(version) => Some(version.to_owned()),
                None => {
                    self.finish_sync_failed("Sync failed. Try again.".to_owned());
                    return;
                }
            },
        };
        if (has_cursor_field
            && (stage.cursor.is_none()
                || cursor.is_none()
                || stage
                    .cursor
                    .is_some_and(|requested| cursor.expect("checked") < requested)))
            || (has_read_state
                && (!self.sms_workflow_cap
                    || floor.is_none()
                    || ceiling.is_none()
                    || floor.expect("checked") > ceiling.expect("checked")
                    || more))
            || (more && (cursor.is_none() || cursor == stage.cursor || stage.messages.is_empty()))
        {
            self.finish_sync_failed("Sync failed. Try again.".to_owned());
            return;
        }
        let update_contacts = contacts_allowed && (stage.cursor.is_none() || version.is_some());
        let update_calls =
            call_version.is_some() && self.shares_call_history && !stage.calls_revoked;
        let deleted = if self.sharing.and_then(|(texts, _)| texts) == Some(true) {
            stage.deleted_ids.clone()
        } else {
            BTreeSet::new()
        };
        let mut next = self.data.clone();
        let country = if stage.country.is_empty() {
            next.country.clone()
        } else {
            stage.country.clone()
        };
        if country != next.country {
            next.country = country;
        }
        delete_sms(&mut next, &deleted, &stage.deletion_receipts);

        if sms_allowed {
            let mut page = stage.messages.clone();
            page.extend(stage.live.iter().cloned());
            if let Some(cursor) = cursor {
                let previous = next.clone();
                apply_sms_page(&mut next, &page, Some(cursor), self.sms_workflow_cap);
                next.sms_workflow = self.sms_workflow_cap || next.sms_workflow;
                next.sms_import_complete = next.sms_import_complete || !more;
                if previous.sms_import_complete
                    && stage.cursor != Some(SmsCursor::START)
                    && (!self.sms_workflow_cap || previous.sms_workflow)
                {
                    let known: BTreeSet<String> =
                        previous.messages.iter().map(|sms| sms.id.clone()).collect();
                    for sms in &page {
                        if sms.direction == Direction::In
                            && !known.contains(&sms.id)
                            && !next.sms_local.is_deleted(sms)
                            && !next.sms_local.read.contains_key(&sms.id)
                        {
                            next.sms_local.read.insert(sms.id.clone(), false);
                        }
                    }
                }
            } else if stage.cursor.is_none() && next.sms_cursor.is_none() {
                apply_sms_page(&mut next, &page, None, self.sms_workflow_cap);
            } else if stage.cursor.is_none() {
                let existing_cursor = next.sms_cursor;
                apply_sms_page(&mut next, &page, existing_cursor, self.sms_workflow_cap);
            }
            if let (Some(floor), Some(ceiling)) = (floor, ceiling) {
                apply_unread_rows(&mut next, floor, ceiling, &stage.unread_rows);
            }
        }
        if update_contacts {
            let mut contacts = stage.contacts.clone();
            sort_contacts(&mut contacts);
            next.contacts = contacts;
            next.contacts_version = version.clone();
        }
        if update_calls {
            next.imported_calls = stage.calls.clone();
            next.call_history_version = call_version.clone();
        }
        if !more {
            next.last_synced_at = Some(now_ms);
        }
        enforce_limits(&mut next);
        let changed = next != self.data;
        if changed {
            if let Err(error) = self.vault.save_all(&next) {
                self.push_event(ReceiverEvent::StorageError {
                    message: error.to_string(),
                });
                self.finish_sync_failed("Could not save the sync. Try again.".to_owned());
                return;
            }
            self.data = next;
            self.push_event(ReceiverEvent::DataChanged);
        }
        self.syncing = false;
        self.sync_failed = false;
        if more {
            self.sync_again = true;
        }
        let id = stage.id.clone();
        self.push_event(ReceiverEvent::SyncCompleted {
            id,
            more,
            last_synced_at: (!more).then_some(now_ms),
        });
        self.flush_sms_read(now_ms, false);
        if self.sync_again && self.sms_read_request.is_none() {
            self.sync_again = false;
            self.request_sync(now_ms);
        }
    }

    // -- SMS send / read / delete ------------------------------------------

    fn finish_sms_unconfirmed(&mut self) {
        if let Some(pending) = self.pending_sms.take() {
            let _ = self.vault.persist_pending_sms(None);
            self.push_event(ReceiverEvent::SmsResult {
                id: pending.id,
                sent: false,
                message: Some(SMS_UNCONFIRMED.to_owned()),
                message_id: None,
                unconfirmed: true,
            });
        }
    }

    fn finish_sms_result(&mut self, id: &str, value: &Value, now_ms: i64) {
        if self.pending_sms.as_ref().is_none_or(|sms| sms.id != id) {
            return;
        }
        let sent = value.get("sent").and_then(Value::as_bool).unwrap_or(false);
        let message = value
            .get("message")
            .and_then(Value::as_str)
            .map(|text| truncate_message(text, ""));
        let message_id = value
            .get("message_id")
            .and_then(Value::as_str)
            .filter(|value| is_digest(value))
            .map(str::to_owned);
        let pending = self.pending_sms.take().expect("checked");
        let _ = self.vault.persist_pending_sms(None);
        let detail = if sent {
            "SMS sent."
        } else {
            message
                .as_deref()
                .filter(|text| !text.is_empty())
                .unwrap_or("The sending phone could not send this SMS.")
        };
        let message = if sent { None } else { Some(detail.to_owned()) };
        self.push_event(ReceiverEvent::SmsResult {
            id: pending.id.clone(),
            sent,
            message: message.clone(),
            message_id: message_id.clone(),
            unconfirmed: false,
        });
        if !sent {
            return;
        }
        let sms_message_id_supported = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.sms_message_id);
        if sms_message_id_supported
            && self.sharing.and_then(|(texts, _)| texts) != Some(false)
            && !pending.address.is_empty()
            && !pending.body.is_empty()
        {
            let message_id = message_id
                .filter(|id| !self.data.sms_local.deleted.contains(id))
                .unwrap_or_else(|| format!("sent:{}", pending.id));
            if !self.data.sms_local.deleted.contains(&message_id) {
                let confirmed = ReceivedSms {
                    id: message_id.clone(),
                    address: pending.address.clone(),
                    body: pending.body.clone(),
                    date: pending.date,
                    direction: Direction::Out,
                    row: None,
                    read: Some(true),
                    confirmed_request: Some(pending.id.clone()),
                    guard_decision: None,
                    guard_category: None,
                    guard_score: None,
                    guard_reasons: None,
                };
                let mut next = self.data.clone();
                if let Some(existing) = next.messages.iter_mut().find(|sms| sms.id == message_id) {
                    existing.confirmed_request = Some(pending.id.clone());
                } else {
                    let cursor = next.sms_cursor;
                    apply_sms_page(&mut next, &[confirmed], cursor, self.sms_workflow_cap);
                }
                self.publish_data(next, true);
            }
        }
        self.request_sync(now_ms);
    }

    pub fn send_sms(
        &mut self,
        address: &str,
        body: &str,
        sim: Option<i64>,
        now_ms: i64,
    ) -> Result<String, ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        if !self.capabilities.as_ref().is_some_and(|caps| caps.send_sms) {
            return Err(ReceiverError::Unsupported("sms_send"));
        }
        if self.pending_sms.is_some() {
            return Err(ReceiverError::Busy("an SMS request is pending"));
        }
        let Some(address) = sms_recipient(address) else {
            return Err(ReceiverError::InvalidInput(
                "enter a valid phone number".to_owned(),
            ));
        };
        if !valid_sms_body(body) {
            return Err(ReceiverError::InvalidInput(
                "message must be non-blank and at most 1,024 UTF-8 bytes".to_owned(),
            ));
        }
        let request_id = uuid::Uuid::new_v4().to_string();
        let mut fields: Vec<(&'static str, Value)> = vec![
            ("address", Value::String(address.clone())),
            ("body", Value::String(body.to_owned())),
        ];
        if let Some(sim) = sim {
            fields.push(("sim", Value::from(sim)));
        }
        let recoverable = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.sms_status);
        if recoverable {
            self.vault.persist_pending_sms(Some(&request_id))?;
        }
        if !self.send_typed("sms_send", &request_id, fields) {
            let _ = self.vault.persist_pending_sms(None);
            return Err(ReceiverError::NotConnected);
        }
        self.pending_sms = Some(PendingSms {
            id: request_id.clone(),
            address: address.clone(),
            body: body.to_owned(),
            date: now_ms,
            deadline_ms: now_ms + SMS_TIMEOUT_MS,
            checking: false,
            recoverable,
            status: "Sending SMS…".to_owned(),
        });
        self.push_event(ReceiverEvent::SmsSendPending {
            id: request_id.clone(),
            address,
            body: body.to_owned(),
            date: now_ms,
        });
        Ok(request_id)
    }

    pub fn decline_call_with_sms(
        &mut self,
        call_id: &str,
        body: &str,
        now_ms: i64,
    ) -> Result<String, ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let caps = self
            .capabilities
            .as_ref()
            .ok_or(ReceiverError::Unsupported("call_decline_sms"))?;
        if !caps.call_decline_sms || !caps.send_sms {
            return Err(ReceiverError::Unsupported("call_decline_sms"));
        }
        if !caps.control {
            return Err(ReceiverError::Unsupported("call_decline_sms"));
        }
        if self.pending_call.is_some() {
            return Err(ReceiverError::Busy("a call action is pending"));
        }
        if self.pending_sms.is_some() {
            return Err(ReceiverError::Busy("an SMS request is pending"));
        }
        let Some(call) = self.call(call_id) else {
            return Err(ReceiverError::NotFound("call".to_owned()));
        };
        if call.state != CallState::Ringing || call.control_offered == Some(false) {
            return Err(ReceiverError::InvalidInput(
                "only a ringing call can be declined with SMS".to_owned(),
            ));
        }
        let Some(address) = sms_recipient(&call.address) else {
            return Err(ReceiverError::InvalidInput(
                "the caller's number is unavailable".to_owned(),
            ));
        };
        if !valid_sms_body(body) {
            return Err(ReceiverError::InvalidInput(
                "message must be non-blank and at most 1,024 UTF-8 bytes".to_owned(),
            ));
        }
        let request_id = uuid::Uuid::new_v4().to_string();
        let recoverable = caps.sms_status;
        if recoverable {
            self.vault.persist_pending_sms(Some(&request_id))?;
        }
        let fields: Vec<(&'static str, Value)> = vec![
            ("address", Value::String(address.clone())),
            ("body", Value::String(body.to_owned())),
            ("call", Value::String(call_id.to_owned())),
        ];
        if !self.send_typed("call_decline_sms", &request_id, fields) {
            let _ = self.vault.persist_pending_sms(None);
            return Err(ReceiverError::NotConnected);
        }
        self.pending_sms = Some(PendingSms {
            id: request_id.clone(),
            address: address.clone(),
            body: body.to_owned(),
            date: now_ms,
            deadline_ms: now_ms + SMS_TIMEOUT_MS,
            checking: false,
            recoverable,
            status: "Sending SMS…".to_owned(),
        });
        self.push_event(ReceiverEvent::SmsSendPending {
            id: request_id.clone(),
            address,
            body: body.to_owned(),
            date: now_ms,
        });
        Ok(request_id)
    }

    fn check_pending_sms(&mut self, now_ms: i64) {
        if self.phase != Phase::Live {
            return;
        }
        let Some((id, recoverable)) = self
            .pending_sms
            .as_ref()
            .map(|pending| (pending.id.clone(), pending.recoverable))
        else {
            return;
        };
        let lookup_supported = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.sms_status);
        if !lookup_supported || !recoverable {
            self.pending_sms = None;
            let _ = self.vault.persist_pending_sms(None);
            self.push_event(ReceiverEvent::SmsResult {
                id,
                sent: false,
                message: Some(SMS_UNCONFIRMED.to_owned()),
                message_id: None,
                unconfirmed: true,
            });
            return;
        }
        if !self.send_typed("sms_status", &id, []) {
            return;
        }
        if let Some(pending) = self.pending_sms.as_mut() {
            pending.checking = true;
            pending.status = SMS_CHECKING.to_owned();
            pending.deadline_ms = now_ms + SMS_STATUS_TIMEOUT_MS;
        }
        self.push_event(ReceiverEvent::SmsSendStatus {
            id,
            state: SmsSendState::Checking,
            detail: SMS_CHECKING.to_owned(),
        });
    }

    pub fn mark_sms_read(
        &mut self,
        ids: &[String],
        read: bool,
        now_ms: i64,
    ) -> Result<Vec<String>, ReceiverError> {
        let wanted: BTreeSet<&str> = ids.iter().map(String::as_str).collect();
        let mut next = self.data.clone();
        let local = next.sms_local.clone();
        let changed: Vec<String> = next
            .messages
            .iter()
            .filter(|sms| {
                wanted.contains(sms.id.as_str())
                    && sms.direction == Direction::In
                    && (local.unread(sms) == read
                        || (sms.read.is_none() && !local.read.contains_key(&sms.id)))
            })
            .map(|sms| sms.id.clone())
            .collect();
        if changed.is_empty() {
            return Ok(changed);
        }
        for id in &changed {
            next.sms_local.read.insert(id.clone(), read);
            if next.sms_local.mirror_read {
                next.sms_local.pending.insert(id.clone());
            }
        }
        self.sms_read_paused = false;
        self.publish_data(next, true);
        self.flush_sms_read(now_ms, false);
        Ok(changed)
    }

    fn flush_sms_read(&mut self, now_ms: i64, retry: bool) {
        if self.phase != Phase::Live
            || !self.sms_workflow_cap
            || self.sharing.and_then(|(texts, _)| texts) == Some(false)
            || !self.data.sms_local.mirror_read
            || self.sms_read_paused
            || self.sms_read_request.is_some()
            || self.snapshot.is_some()
        {
            return;
        }
        let eligible: Vec<(String, i64)> = self
            .data
            .messages
            .iter()
            .filter(|sms| {
                sms.row.is_some()
                    && self.data.sms_local.pending.contains(&sms.id)
                    && self.data.sms_local.read.contains_key(&sms.id)
            })
            .map(|sms| (sms.id.clone(), sms.row.unwrap_or(0)))
            .collect();
        let Some((first_id, _)) = eligible.first() else {
            return;
        };
        let Some(read) = self.data.sms_local.read.get(first_id).copied() else {
            return;
        };
        let batch: Vec<(String, i64)> = eligible
            .into_iter()
            .filter(|(id, _)| self.data.sms_local.read.get(id) == Some(&read))
            .take(MAX_SMS_READ_BATCH)
            .collect();
        let request_id = uuid::Uuid::new_v4().to_string();
        let items: Vec<Value> = batch
            .iter()
            .map(|(id, row)| json!({"id": id, "row": row}))
            .collect();
        let fields: Vec<(&'static str, Value)> =
            vec![("read", Value::Bool(read)), ("items", Value::Array(items))];
        if !self.send_typed("sms_read", &request_id, fields) {
            return;
        }
        self.sms_read_request = Some(SmsReadRequest {
            id: request_id,
            read,
            ids: batch.into_iter().map(|(id, _)| id).collect(),
            retries: u8::from(retry),
            deadline_ms: now_ms + SMS_READ_TIMEOUT_MS,
        });
    }

    fn finish_sms_read(&mut self, id: &str, value: &Value, now_ms: i64) {
        let Some(request) = self
            .sms_read_request
            .as_ref()
            .filter(|request| request.id == id)
            .cloned()
        else {
            return;
        };
        let Some(applied) = value.get("applied").and_then(Value::as_array) else {
            return;
        };
        if applied.len() > MAX_SMS_READ_BATCH {
            return;
        }
        let accepted: BTreeSet<String> = applied
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        self.sms_read_request = None;
        let mut next = self.data.clone();
        let (changed, partial) =
            apply_sms_read_result(&mut next, &request.ids, request.read, &accepted);
        if changed {
            self.publish_data(next, true);
        }
        if partial {
            self.push_event(ReceiverEvent::SmsReadIssue {
                message: "Some read state changes were not confirmed.".to_owned(),
            });
        }
        self.flush_sms_read(now_ms, false);
        if self.sync_again && self.sms_read_request.is_none() {
            self.sync_again = false;
            self.request_sync(now_ms);
        }
    }

    pub fn delete_sms(&mut self, ids: &[String], now_ms: i64) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let caps = self
            .capabilities
            .as_ref()
            .ok_or(ReceiverError::Unsupported("sms_delete"))?;
        if caps.texts != Some(true) || !caps.sms_delete {
            return Err(ReceiverError::Unsupported("sms_delete"));
        }
        if self.sms_deletion.is_some() {
            return Err(ReceiverError::Busy("an SMS deletion is in progress"));
        }
        let wanted: BTreeSet<&str> = ids.iter().map(String::as_str).collect();
        let messages: Vec<ReceivedSms> = self
            .data
            .messages
            .iter()
            .filter(|sms| wanted.contains(sms.id.as_str()))
            .cloned()
            .collect();
        if messages.is_empty() {
            return Err(ReceiverError::NotFound("messages".to_owned()));
        }
        self.sms_deletion = Some(SmsDeletion {
            messages,
            next: 0,
            request_id: None,
            all_deleted: true,
            deadline_ms: i64::MAX,
            applied: Vec::new(),
        });
        self.send_next_sms_deletion(now_ms);
        Ok(())
    }

    fn send_next_sms_deletion(&mut self, now_ms: i64) {
        let Some(deletion) = self.sms_deletion.as_ref() else {
            return;
        };
        if deletion.next >= deletion.messages.len() {
            self.finish_sms_deletion(deletion.all_deleted);
            return;
        }
        let can_delete = self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.texts == Some(true) && caps.sms_delete);
        if !can_delete {
            self.finish_sms_deletion(false);
            return;
        }
        let batch: Vec<ReceivedSms> = deletion
            .messages
            .iter()
            .skip(deletion.next)
            .take(MAX_SMS_DELETE_BATCH)
            .cloned()
            .collect();
        let request_id = uuid::Uuid::new_v4().to_string();
        let items: Vec<Value> = batch
            .iter()
            .map(|sms| {
                let mut item = Map::new();
                item.insert("id".to_owned(), Value::String(sms.id.clone()));
                if let Some(row) = sms.row {
                    item.insert("row".to_owned(), Value::from(row));
                }
                Value::Object(item)
            })
            .collect();
        let fields: Vec<(&'static str, Value)> = vec![("items", Value::Array(items))];
        if !self.send_typed("sms_delete", &request_id, fields) {
            self.finish_sms_deletion(false);
            return;
        }
        if let Some(deletion) = self.sms_deletion.as_mut() {
            deletion.request_id = Some(request_id);
            deletion.deadline_ms = now_ms + SMS_DELETE_TIMEOUT_MS;
        }
    }

    fn sms_deletion_result(&mut self, id: &str, value: &Value, now_ms: i64) {
        let Some(deletion) = self.sms_deletion.clone() else {
            return;
        };
        if deletion.request_id.as_deref() != Some(id) {
            return;
        }
        let requested: Vec<ReceivedSms> = deletion
            .messages
            .iter()
            .skip(deletion.next)
            .take(MAX_SMS_DELETE_BATCH)
            .cloned()
            .collect();
        let batch: BTreeSet<String> = requested.iter().map(|sms| sms.id.clone()).collect();
        let applied: BTreeSet<String> = value
            .get("applied")
            .and_then(Value::as_array)
            .map(|items| {
                items
                    .iter()
                    .take(MAX_SMS_DELETE_BATCH)
                    .filter_map(Value::as_str)
                    .filter(|id| batch.contains(*id))
                    .map(str::to_owned)
                    .collect()
            })
            .unwrap_or_default();
        let mut confirmed_applied: Vec<String> = Vec::new();
        if !applied.is_empty() {
            let confirmed: Vec<ReceivedSms> = requested
                .iter()
                .filter(|sms| applied.contains(&sms.id))
                .cloned()
                .collect();
            let Some(receipts) = parse_sms_deletion_receipts(value, confirmed.len()) else {
                self.finish_sms_deletion(false);
                return;
            };
            let receipts: Vec<SmsDeletionReceipt> = receipts
                .into_iter()
                .filter(|receipt| confirmed.iter().any(|sms| receipt.matches(sms)))
                .collect();
            let known_rows: Vec<SmsDeletionReceipt> = confirmed
                .iter()
                .filter(|sms| !receipts.iter().any(|receipt| receipt.matches(sms)))
                .filter_map(|sms| {
                    let row = sms.row?;
                    let row_changed = self.data.messages.iter().any(|stored| {
                        stored.id == sms.id && stored.row.is_some() && stored.row != Some(row)
                    });
                    if row_changed || self.data.sms_local.deleted_rows.contains_key(&sms.id) {
                        Some(SmsDeletionReceipt {
                            id: sms.id.clone(),
                            row,
                            legacy: Some(sms.id.clone()),
                        })
                    } else {
                        None
                    }
                })
                .collect();
            let mut matched = receipts;
            matched.extend(known_rows);
            let mut ids_to_delete: BTreeSet<String> = confirmed
                .iter()
                .filter(|sms| !matched.iter().any(|receipt| receipt.matches(sms)))
                .map(|sms| sms.id.clone())
                .collect();
            for receipt in &matched {
                ids_to_delete.insert(receipt.id.clone());
            }
            let mut next = self.data.clone();
            delete_sms(&mut next, &ids_to_delete, &matched);
            self.publish_data(next, true);
            confirmed_applied = confirmed.iter().map(|sms| sms.id.clone()).collect();
        }
        let Some(current) = self.sms_deletion.as_mut() else {
            return;
        };
        current.all_deleted &= applied == batch;
        current.next += requested.len();
        current.request_id = None;
        current.applied.extend(confirmed_applied);
        self.send_next_sms_deletion(now_ms);
    }

    fn finish_sms_deletion(&mut self, ok: bool) {
        let Some(deletion) = self.sms_deletion.take() else {
            return;
        };
        self.push_event(ReceiverEvent::SmsDeleteResult {
            applied: deletion.applied,
            ok,
        });
    }

    // -- calls --------------------------------------------------------------

    fn call(&self, id: &str) -> Option<ReceivedCall> {
        self.managed_calls
            .get(id)
            .cloned()
            .or_else(|| self.in_call.clone().filter(|call| call.id == id))
    }

    fn is_dialing(&self, id: &str) -> bool {
        self.pending_call.as_ref().is_some_and(|action| {
            action.id == id && action.command == "call_dial" && self.in_call.is_none()
        })
    }

    fn receive_call(&mut self, call: &mut ReceivedCall, now_ms: i64) {
        if let Some(recovery) = self.call_recovery.as_ref() {
            if recovery.id == call.id && call.control_offered == Some(false) {
                self.finish_recovery(now_ms, CALL_LOST, false);
            } else if recovery.id == call.id {
                if let Some(recovery) = self.call_recovery.as_mut() {
                    recovery.confirmed_active = call.can_recover_control();
                }
            } else if call.control.is_none() && call.state != CallState::Ended {
                self.finish_recovery(now_ms, CALL_LOST, false);
            }
        }
        if self
            .pending_call
            .as_ref()
            .is_some_and(|action| action.hides(call))
        {
            return;
        }
        let previous_in_call = self.in_call.clone();
        let prior_managed = self.managed_calls.get(&call.id).cloned();
        if call.control.is_some()
            && prior_managed.is_none()
            && call.state != CallState::Ended
            && self.managed_calls.len() >= MAX_MANAGED_CALLS
        {
            return;
        }
        let existing = self
            .data
            .calls
            .iter()
            .find(|item| item.id == call.id)
            .cloned();
        let action = self
            .pending_call
            .as_ref()
            .filter(|action| action.id == call.id)
            .map(|action| action.command.clone());
        let prior = prior_managed
            .clone()
            .or_else(|| previous_in_call.clone().filter(|item| item.id == call.id))
            .or(existing);
        let kind = history_kind(call, prior.as_ref(), action.as_deref());
        call.kind = kind;
        if self.last_call_error.as_ref().is_some_and(|error| {
            error.call_id == call.id && prior.as_ref().is_none_or(|p| p.state != call.state)
        }) {
            self.last_call_error = None;
        }
        if call.control.is_some() {
            if call.state == CallState::Ended {
                self.managed_calls.remove(&call.id);
            } else {
                self.managed_calls.insert(call.id.clone(), call.clone());
            }
            self.in_call = foreground_call(&self.managed_calls);
        } else if matches!(
            call.state,
            CallState::Ringing | CallState::Dialing | CallState::Active
        ) {
            self.in_call = Some(call.clone());
        } else if previous_in_call
            .as_ref()
            .is_some_and(|item| item.id == call.id)
        {
            self.in_call = None;
        }
        let completed_action = self
            .pending_call
            .clone()
            .filter(|action| action.accepts(call));
        if let Some(action) = &completed_action {
            self.pending_call = None;
            self.push_event(ReceiverEvent::CallActionCompleted {
                id: action.id.clone(),
                command: action.command.clone(),
                state: call.state,
            });
        }
        if call.control_offered == Some(false)
            && self.locally_answered.remove(&call.id)
            && self
                .pending_call
                .as_ref()
                .is_some_and(|action| action.id == call.id)
        {
            self.pending_call = None;
        }
        let relinquished = call.control_offered == Some(false)
            || (prior_managed.as_ref().is_some_and(|prior| prior.owned())
                && call
                    .control
                    .as_ref()
                    .is_some_and(|control| !control.owned()));
        if relinquished {
            self.pending_call = None;
        }
        if self
            .call_recovery
            .as_ref()
            .is_some_and(|recovery| recovery.id == call.id)
            && call.can_recover_control()
        {
            self.request_call_recovery(now_ms);
        }
        if call.state == CallState::Ended {
            if self
                .call_recovery
                .as_ref()
                .is_some_and(|recovery| recovery.id == call.id)
            {
                self.finish_recovery(now_ms, "Call ended.", false);
            }
            self.locally_answered.remove(&call.id);
        }
        self.push_event(ReceiverEvent::CallUpdated {
            call: call.clone(),
            previous: prior,
        });
        let mut next = self.data.clone();
        let stored = ReceivedCall {
            kind: call.kind,
            ..call.clone()
        };
        next.calls.retain(|item| item.id != stored.id);
        next.calls.insert(0, stored);
        next.calls.sort_by_key(|call| std::cmp::Reverse(call.date));
        next.calls.truncate(crate::model::MAX_LIVE_CALLS);
        self.publish_data(next, false);
    }

    fn receive_call_history_close(&mut self, active: &str) {
        let mut next = self.data.clone();
        let mut changed = false;
        for call in &mut next.calls {
            if call.state != CallState::Ended && call.id != active {
                call.state = CallState::Ended;
                changed = true;
            }
        }
        if changed {
            self.publish_data(next, true);
        }
    }

    pub fn dial(
        &mut self,
        address: &str,
        sim: Option<i64>,
        now_ms: i64,
    ) -> Result<String, ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let Some(caps) = self.capabilities.clone() else {
            return Err(ReceiverError::Unsupported("call_dial"));
        };
        if !caps.dial {
            return Err(ReceiverError::Unsupported("call_dial"));
        }
        if self.in_call.is_some() || self.pending_call.is_some() {
            return Err(ReceiverError::Busy("a call is already in progress"));
        }
        if caps.sim_phone_accounts
            && self
                .sender_status
                .as_ref()
                .is_none_or(|status| !status.seen)
        {
            return Err(ReceiverError::Busy("waiting for sender status"));
        }
        if let Some(status) = &self.sender_status {
            if let Some(routes) = &status.sim_routes {
                if let Some(sim) = sim {
                    if !routes.available(true).iter().any(|line| line.id == sim) {
                        return Err(ReceiverError::InvalidInput(
                            "choose an available SIM line".to_owned(),
                        ));
                    }
                } else if routes.requires_call_selection() {
                    return Err(ReceiverError::InvalidInput(
                        "choose an available SIM line".to_owned(),
                    ));
                }
            }
        }
        let address = address.trim();
        if address.is_empty()
            || address.chars().count() > 128
            || !address.chars().any(|c| c.is_ascii_digit())
        {
            return Err(ReceiverError::InvalidInput(
                "enter a valid phone number".to_owned(),
            ));
        }
        let request_id = uuid::Uuid::new_v4().to_string();
        let mut fields: Vec<(&'static str, Value)> =
            vec![("address", Value::String(address.to_owned()))];
        if let Some(sim) = sim {
            fields.push(("sim", Value::from(sim)));
        }
        if !self.send_typed("call_dial", &request_id, fields) {
            return Err(ReceiverError::NotConnected);
        }
        self.pending_call = Some(PendingCallAction {
            id: request_id.clone(),
            command: "call_dial".to_owned(),
            deadline_ms: now_ms + CALL_ACTION_TIMEOUT_MS,
            quick_end: false,
        });
        self.push_event(ReceiverEvent::CallActionPending {
            id: request_id.clone(),
            command: "call_dial".to_owned(),
        });
        Ok(request_id)
    }

    pub fn answer_call(&mut self, call_id: &str, now_ms: i64) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let Some(caps) = self.capabilities.as_ref() else {
            return Err(ReceiverError::Unsupported("call_answer"));
        };
        if !caps.control {
            return Err(ReceiverError::Unsupported("call_answer"));
        }
        if self.pending_call.is_some() {
            return Err(ReceiverError::Busy("a call action is pending"));
        }
        let Some(call) = self.call(call_id) else {
            return Err(ReceiverError::NotFound("call".to_owned()));
        };
        if call.state != CallState::Ringing || call.control_offered == Some(false) {
            return Err(ReceiverError::InvalidInput(
                "call is not ringing".to_owned(),
            ));
        }
        if !self.send_typed("call_answer", call_id, []) {
            return Err(ReceiverError::NotConnected);
        }
        self.locally_answered.insert(call_id.to_owned());
        self.pending_call = Some(PendingCallAction {
            id: call_id.to_owned(),
            command: "call_answer".to_owned(),
            deadline_ms: now_ms + CALL_ACTION_TIMEOUT_MS,
            quick_end: false,
        });
        self.push_event(ReceiverEvent::CallActionPending {
            id: call_id.to_owned(),
            command: "call_answer".to_owned(),
        });
        Ok(())
    }

    pub fn end_call(&mut self, call_id: &str, now_ms: i64) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let Some(caps) = self.capabilities.clone() else {
            return Err(ReceiverError::Unsupported("call_end"));
        };
        if !caps.end_call_enabled() {
            return Err(ReceiverError::Unsupported("call_end"));
        }
        if let Some(recovery) = self.call_recovery.as_ref() {
            if recovery.id == call_id {
                if recovery.ending {
                    return Ok(());
                }
                if let Some(recovery) = self.call_recovery.as_mut() {
                    recovery.ending = true;
                    recovery.requested = false;
                    if recovery.persistent {
                        recovery.deadline_ms = now_ms + CALL_RECOVERY_WINDOW_MS;
                    }
                }
                self.request_call_recovery(now_ms);
                return Ok(());
            }
        }
        let dialing = self.is_dialing(call_id);
        let call = self.call(call_id);
        let allowed = dialing
            || call.as_ref().is_some_and(|call| {
                call.control_offered != Some(false)
                    && caps.control
                    && (call.control.as_ref().is_none_or(RemoteCallControl::owned)
                        || call.state == CallState::Ringing)
            });
        if !allowed {
            return Err(ReceiverError::Unsupported("call_end"));
        }
        let quick_end = dialing
            || call.as_ref().is_some_and(|call| {
                call.state == CallState::Dialing
                    && call
                        .control
                        .as_ref()
                        .is_none_or(|control| !control.incoming)
            });
        if !self.send_typed("call_end", call_id, []) {
            return Err(ReceiverError::NotConnected);
        }
        if quick_end {
            self.managed_calls.remove(call_id);
            if self.in_call.as_ref().is_some_and(|call| call.id == call_id) {
                self.in_call = foreground_call(&self.managed_calls);
            }
        }
        self.pending_call = Some(PendingCallAction {
            id: call_id.to_owned(),
            command: "call_end".to_owned(),
            deadline_ms: now_ms + CALL_ACTION_TIMEOUT_MS,
            quick_end,
        });
        self.push_event(ReceiverEvent::CallActionPending {
            id: call_id.to_owned(),
            command: "call_end".to_owned(),
        });
        Ok(())
    }

    pub fn send_dtmf(
        &mut self,
        call_id: &str,
        digit: &str,
        now_ms: i64,
    ) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        if digit.chars().count() != 1 || !"0123456789*#".contains(digit) {
            return Err(ReceiverError::InvalidInput(
                "digit must be 0-9, * or #".to_owned(),
            ));
        }
        let Some(caps) = self.capabilities.as_ref() else {
            return Err(ReceiverError::Unsupported("call_dtmf"));
        };
        if !caps.control || !caps.call_controls {
            return Err(ReceiverError::Unsupported("call_dtmf"));
        }
        if self.pending_call.is_some() {
            return Err(ReceiverError::Busy("a call action is pending"));
        }
        let Some(call) = self.call(call_id) else {
            return Err(ReceiverError::NotFound("call".to_owned()));
        };
        let allowed = call.state == CallState::Active
            && call.control_offered != Some(false)
            && call.control.as_ref().is_some_and(|control| control.owned());
        if !allowed {
            return Err(ReceiverError::Unsupported("call_dtmf"));
        }
        let _ = now_ms;
        if !self.send_typed(
            "call_dtmf",
            call_id,
            [("digit", Value::String(digit.to_owned()))],
        ) {
            return Err(ReceiverError::NotConnected);
        }
        Ok(())
    }

    pub fn call_control(
        &mut self,
        call_id: &str,
        action: CallControlAction,
        now_ms: i64,
    ) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let Some(caps) = self.capabilities.as_ref() else {
            return Err(ReceiverError::Unsupported("call_control"));
        };
        if !caps.control || !caps.call_controls {
            return Err(ReceiverError::Unsupported("call_control"));
        }
        if self.pending_call.is_some() {
            return Err(ReceiverError::Busy("a call action is pending"));
        }
        let Some(call) = self.managed_calls.get(call_id).cloned() else {
            return Err(ReceiverError::Unsupported("call_control"));
        };
        let Some(control) = call.control.as_ref() else {
            return Err(ReceiverError::Unsupported("call_control"));
        };
        let valid = match action {
            CallControlAction::Hold => {
                control.owned() && control.hold && call.state == CallState::Active
            }
            CallControlAction::Resume | CallControlAction::Swap => {
                control.owned() && control.hold && call.state == CallState::Held
            }
            CallControlAction::Handset => control.owned() && call.state == CallState::Active,
            CallControlAction::Take => {
                control.take && !control.owned() && call.state == CallState::Active
            }
        };
        if !valid {
            return Err(ReceiverError::InvalidInput(
                "call control action is not available in the current state".to_owned(),
            ));
        }
        let _ = now_ms;
        if !self.send_typed(
            "call_control",
            call_id,
            [("action", Value::String(action.as_str().to_owned()))],
        ) {
            return Err(ReceiverError::NotConnected);
        }
        Ok(())
    }

    pub fn present_ring(&mut self, call_id: &str, now_ms: i64) -> Result<(), ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        let Some(caps) = self.capabilities.as_ref() else {
            return Err(ReceiverError::Unsupported("ring_presented"));
        };
        if !caps.ring_presented || !caps.control {
            return Err(ReceiverError::Unsupported("ring_presented"));
        }
        let Some(call) = self.call(call_id) else {
            return Err(ReceiverError::NotFound("call".to_owned()));
        };
        if call.state != CallState::Ringing || call.control_offered == Some(false) {
            return Err(ReceiverError::InvalidInput(
                "call is not ringing".to_owned(),
            ));
        }
        let _ = now_ms;
        if !self.send_typed("ring_presented", call_id, []) {
            return Err(ReceiverError::NotConnected);
        }
        Ok(())
    }

    fn request_call_recovery(&mut self, now_ms: i64) {
        if self.phase != Phase::Live {
            return;
        }
        let Some(caps) = self.capabilities.as_ref() else {
            return;
        };
        if !caps.resume_call {
            return;
        }
        let Some(recovery) = self.call_recovery.clone() else {
            return;
        };
        if recovery.requested {
            return;
        }
        if let Some(active) = self.call(&recovery.id) {
            let _ = active;
        } else if !recovery.ending
            && !self
                .pending_call
                .as_ref()
                .is_some_and(|action| action.id == recovery.id)
        {
            return;
        }
        if !recovery.persistent && now_ms >= recovery.deadline_ms {
            return;
        }
        if recovery.ending && now_ms >= recovery.deadline_ms {
            return;
        }
        let sent = if recovery.ending {
            if !caps.end_call_enabled() {
                self.finish_recovery(now_ms, CALL_UNCONFIRMED, true);
                return;
            }
            self.send_typed("call_end", &recovery.id, [])
        } else {
            self.send_typed(
                "call_resume",
                &recovery.id,
                [("audio", Value::String("0".to_owned()))],
            )
        };
        if sent {
            if let Some(current) = self.call_recovery.as_mut() {
                current.requested = true;
            }
        }
    }

    fn finish_recovery(&mut self, now_ms: i64, detail: &str, error: bool) {
        let Some(recovery) = self.call_recovery.take() else {
            return;
        };
        if !recovery.confirmed_active {
            self.managed_calls.remove(&recovery.id);
            if self
                .in_call
                .as_ref()
                .is_some_and(|call| call.id == recovery.id)
            {
                self.in_call = foreground_call(&self.managed_calls);
            }
            if !recovery.ending && self.has_pairing() {
                self.receive_call_history_close(&recovery.id);
            }
        }
        if error {
            self.last_call_error = Some(CallErrorInfo {
                call_id: recovery.id.clone(),
                message: detail.to_owned(),
            });
            self.push_event(ReceiverEvent::CallError {
                call_id: Some(recovery.id),
                message: detail.to_owned(),
            });
        }
        let _ = now_ms;
    }

    // -- recordings ---------------------------------------------------------

    pub fn request_recordings(&mut self, now_ms: i64) -> Result<String, ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        if !self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.recordings)
        {
            return Err(ReceiverError::Unsupported("recordings"));
        }
        let id = uuid::Uuid::new_v4().to_string();
        self.recordings_request_id = Some(id.clone());
        self.recordings_request_deadline = Some(now_ms + RECORDINGS_TIMEOUT_MS);
        self.recordings_loading = true;
        self.recordings_error = None;
        if !self.send_typed("recordings", &id, []) {
            self.recordings_request_id = None;
            self.recordings_loading = false;
            return Err(ReceiverError::NotConnected);
        }
        self.push_event(ReceiverEvent::RecordingsLoading);
        Ok(id)
    }

    fn receive_recordings(&mut self, id: &str, value: &Value) {
        if self.recordings_request_id.as_deref() != Some(id) {
            return;
        }
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        let Some(items) = value.get("items").and_then(Value::as_array) else {
            let message = "Could not load recordings.".to_owned();
            self.recordings_error = Some(message.clone());
            self.push_event(ReceiverEvent::RecordingsError { message });
            return;
        };
        if items.len() > 100 {
            let message = "Could not load recordings.".to_owned();
            self.recordings_error = Some(message.clone());
            self.push_event(ReceiverEvent::RecordingsError { message });
            return;
        }
        let parsed: Vec<RecordingMeta> = items.iter().filter_map(parse_recording_meta).collect();
        self.recordings = Some(parsed.clone());
        self.recordings_error = None;
        self.recording_download_error = None;
        self.push_event(ReceiverEvent::Recordings { items: parsed });
    }

    pub fn fetch_recording(
        &mut self,
        recording_id: &str,
        now_ms: i64,
    ) -> Result<String, ReceiverError> {
        if self.phase != Phase::Live {
            return Err(ReceiverError::NotConnected);
        }
        if !self
            .capabilities
            .as_ref()
            .is_some_and(|caps| caps.recordings)
        {
            return Err(ReceiverError::Unsupported("recording_fetch"));
        }
        if self.pending_download.is_some() {
            return Err(ReceiverError::Busy("a recording download is in progress"));
        }
        let meta = self
            .recordings
            .as_ref()
            .and_then(|items| items.iter().find(|item| item.recording == recording_id))
            .cloned()
            .ok_or_else(|| ReceiverError::NotFound("recording".to_owned()))?;
        let request_id = uuid::Uuid::new_v4().to_string();
        self.recording_download_error = None;
        if !self.send_typed(
            "recording_fetch",
            &request_id,
            [("recording", Value::String(recording_id.to_owned()))],
        ) {
            return Err(ReceiverError::NotConnected);
        }
        self.pending_download = Some(PendingDownload {
            request_id: request_id.clone(),
            meta,
            deadline_ms: now_ms.saturating_add(RECORDING_DOWNLOAD_TIMEOUT_MS),
            job_started: false,
            cancel: Arc::new(AtomicBool::new(false)),
        });
        self.push_event(ReceiverEvent::RecordingDownloading {
            recording_id: recording_id.to_owned(),
        });
        Ok(request_id)
    }

    fn receive_recording_lan(&mut self, id: &str, value: &Value, now_ms: i64) {
        let Some(download) = self.pending_download.clone() else {
            return;
        };
        if download.request_id != id || download.job_started {
            return;
        }
        let Some(offer) = RecordingLanOffer::parse(value, self.config.allow_loopback_lan) else {
            self.fail_download("Could not transfer this recording.".to_owned());
            return;
        };
        if offer.recording != download.meta.recording || offer.bytes > MAX_RECORDING_BYTES {
            self.fail_download("Could not transfer this recording.".to_owned());
            return;
        }
        let writer = match self.vault.recording_store().begin(&download.meta.recording) {
            Ok(writer) => writer,
            Err(_) => {
                self.fail_download("Could not transfer this recording.".to_owned());
                return;
            }
        };
        if let Some(current) = self.pending_download.as_mut() {
            current.job_started = true;
            // The transfer starts only after the offer arrives; give the full
            // transfer window from this point rather than from the request.
            current.deadline_ms = now_ms.saturating_add(RECORDING_DOWNLOAD_TIMEOUT_MS);
        }
        self.recording_job = Some(RecordingFetchJob {
            request_id: id.to_owned(),
            recording_id: download.meta.recording,
            offer,
            writer,
            cancel: download.cancel,
            epoch: self.vault_epoch,
        });
    }

    fn receive_recording_error(&mut self, id: &str, value: &Value) {
        if self.recordings_request_id.as_deref() == Some(id) {
            self.recordings_request_id = None;
            self.recordings_request_deadline = None;
            self.recordings_loading = false;
            let message = truncate_message(
                value.get("message").and_then(Value::as_str).unwrap_or(""),
                "Could not load recordings.",
            );
            self.recordings_error = Some(message.clone());
            self.push_event(ReceiverEvent::RecordingsError { message });
            return;
        }
        if self
            .pending_download
            .as_ref()
            .is_some_and(|download| download.request_id == id)
        {
            let message = truncate_message(
                value.get("message").and_then(Value::as_str).unwrap_or(""),
                "Could not transfer this recording.",
            );
            self.fail_download(message);
        }
    }

    fn fail_download(&mut self, message: String) {
        let Some(download) = self.pending_download.take() else {
            return;
        };
        download.cancel.store(true, Ordering::Relaxed);
        if let Some(job) = self.recording_job.take() {
            job.cancel.store(true, Ordering::Relaxed);
        }
        self.recording_download_error = Some(message.clone());
        self.push_event(ReceiverEvent::RecordingDownloadError {
            recording_id: download.meta.recording,
            message,
        });
    }

    pub fn recording_download_finished(
        &mut self,
        request_id: &str,
        recording_id: &str,
        epoch: u64,
        result: Result<u64, String>,
    ) {
        let stale_after_clear = epoch != self.vault_epoch;
        let Some(download) = self.pending_download.as_ref() else {
            // Only remove a file written after the vault was cleared
            // (forget/unpair/re-pair). A late completion for a timeout/error
            // in the current vault must not delete an existing recording or a
            // newer completed download.
            if result.is_ok() && stale_after_clear {
                let _ = self.vault.recording_store().remove(recording_id);
            }
            return;
        };
        if download.request_id != request_id || download.meta.recording != recording_id {
            if result.is_ok() && stale_after_clear {
                let _ = self.vault.recording_store().remove(recording_id);
            }
            return;
        }
        self.pending_download = None;
        match result {
            Ok(bytes) => {
                self.recording_download_error = None;
                self.push_event(ReceiverEvent::RecordingDownloaded {
                    recording_id: recording_id.to_owned(),
                    bytes,
                });
            }
            Err(error) => {
                let message = if error.trim().is_empty() {
                    "Could not transfer this recording.".to_owned()
                } else {
                    truncate_message(&error, "Could not transfer this recording.")
                };
                self.recording_download_error = Some(message.clone());
                self.push_event(ReceiverEvent::RecordingDownloadError {
                    recording_id: recording_id.to_owned(),
                    message,
                });
            }
        }
    }

    pub fn read_recording(&self, recording_id: &str) -> Result<Vec<u8>, crate::store::StoreError> {
        self.vault.recording_store().read(recording_id)
    }

    // -- unpair -------------------------------------------------------------

    fn handle_unpair(&mut self, id: String, now_ms: i64) {
        let ack = self.send_typed("unpair_ack", &id, []);
        let _ = ack;
        let mut storage_error = None;
        if let Err(error) = self.pair_store.clear() {
            storage_error = Some(error.to_string());
        }
        if let Err(error) = self.vault.clear_all() {
            storage_error.get_or_insert_with(|| error.to_string());
        }
        if let Err(error) = self.vault.persist_pending_sms(None) {
            storage_error.get_or_insert_with(|| error.to_string());
        }
        self.vault_epoch = self.vault_epoch.wrapping_add(1);
        self.clear_download();
        self.data = ReceiverData::default();
        self.secret = None;
        self.candidate = None;
        self.enrolling = false;
        self.pending_sms = None;
        self.sms_deletion = None;
        self.sms_read_request = None;
        self.sms_read_paused = false;
        self.pending_call = None;
        self.in_call = None;
        self.managed_calls.clear();
        self.locally_answered.clear();
        self.call_recovery = None;
        self.last_call_error = None;
        self.recordings = None;
        self.recordings_request_id = None;
        self.recordings_request_deadline = None;
        self.recordings_loading = false;
        self.recordings_error = None;
        self.recording_download_error = None;
        self.snapshot = None;
        self.syncing = false;
        self.sync_again = false;
        self.sync_failed = false;
        self.phase = Phase::Disconnected;
        self.session = None;
        self.hello = None;
        self.frame_reader.reset();
        self.capabilities = None;
        self.sender_status = None;
        self.sharing = None;
        self.shares_call_history = false;
        self.sms_workflow_cap = false;
        self.incremental_sync = false;
        self.handshake_deadline_ms = None;
        self.disconnect_requested = true;
        if let Some(message) = storage_error {
            self.push_event(ReceiverEvent::StorageError { message });
        }
        self.push_event(ReceiverEvent::Unpaired { id });
        self.push_event(ReceiverEvent::Disconnected {
            reason: DisconnectReason::Unpaired,
        });
        self.push_event(ReceiverEvent::DataChanged);
        let _ = now_ms;
    }

    // -- timers -------------------------------------------------------------

    pub fn tick(&mut self, now_ms: i64) {
        // Handshake deadline covers hello reply and sender ready.
        if matches!(self.phase, Phase::AwaitHelloReply | Phase::AwaitSenderReady) {
            if let Some(deadline) = self.handshake_deadline_ms {
                if now_ms >= deadline {
                    let detail = "The relay did not respond.".to_owned();
                    self.push_event(ReceiverEvent::HandshakeFailed {
                        detail: detail.clone(),
                    });
                    self.close_link(now_ms, DisconnectReason::HandshakeFailed(detail), true);
                    return;
                }
            } else if self.phase == Phase::AwaitHelloReply {
                self.handshake_deadline_ms = Some(now_ms + HANDSHAKE_READY_TIMEOUT_MS);
            }
        }
        if self.phase == Phase::Live {
            self.tick_live(now_ms);
        }
        self.tick_call_recovery(now_ms);
    }

    fn tick_live(&mut self, now_ms: i64) {
        if let Some(pending) = self.pending_sms.clone() {
            if now_ms >= pending.deadline_ms {
                if pending.checking {
                    let id = pending.id.clone();
                    self.pending_sms = None;
                    let _ = self.vault.persist_pending_sms(None);
                    self.push_event(ReceiverEvent::SmsResult {
                        id,
                        sent: false,
                        message: Some(SMS_UNCONFIRMED.to_owned()),
                        message_id: None,
                        unconfirmed: true,
                    });
                } else if pending.recoverable
                    && self
                        .capabilities
                        .as_ref()
                        .is_some_and(|caps| caps.sms_status)
                {
                    self.check_pending_sms(now_ms);
                } else {
                    self.finish_sms_unconfirmed();
                }
            }
        }
        if self
            .call_recovery
            .as_ref()
            .is_some_and(|recovery| !recovery.requested)
            && self
                .capabilities
                .as_ref()
                .is_some_and(|caps| caps.resume_call)
        {
            self.request_call_recovery(now_ms);
        }
        if let Some(request) = self.sms_read_request.clone() {
            if now_ms >= request.deadline_ms {
                self.sms_read_request = None;
                if request.retries == 0 {
                    self.flush_sms_read(now_ms, true);
                } else {
                    self.sms_read_paused = true;
                    self.push_event(ReceiverEvent::SmsReadIssue {
                        message: SMS_READ_UNCONFIRMED.to_owned(),
                    });
                    if self.sync_again {
                        self.sync_again = false;
                        self.request_sync(now_ms);
                    }
                }
            }
        }
        if self
            .sms_deletion
            .as_ref()
            .is_some_and(|deletion| now_ms >= deletion.deadline_ms)
        {
            self.finish_sms_deletion(false);
        }
        if let Some(action) = self.pending_call.clone() {
            if now_ms >= action.deadline_ms {
                self.pending_call = None;
                self.last_call_error = Some(CallErrorInfo {
                    call_id: action.id.clone(),
                    message: CALL_UNCONFIRMED.to_owned(),
                });
                self.push_event(ReceiverEvent::CallError {
                    call_id: Some(action.id),
                    message: CALL_UNCONFIRMED.to_owned(),
                });
            }
        }
        if self
            .snapshot
            .as_ref()
            .is_some_and(|stage| now_ms >= stage.deadline_ms)
        {
            self.finish_sync_failed("Sync timed out. Try again.".to_owned());
        }
        if self
            .pending_download
            .as_ref()
            .is_some_and(|download| now_ms >= download.deadline_ms)
        {
            let recording_id = self
                .pending_download
                .as_ref()
                .map(|download| download.meta.recording.clone())
                .unwrap_or_default();
            let message = "Could not transfer this recording.".to_owned();
            self.clear_download();
            self.recording_download_error = Some(message.clone());
            self.push_event(ReceiverEvent::RecordingDownloadError {
                recording_id,
                message,
            });
        }
        if self
            .recordings_request_deadline
            .is_some_and(|deadline| now_ms >= deadline)
        {
            self.recordings_request_id = None;
            self.recordings_request_deadline = None;
            self.recordings_loading = false;
            let message = "Could not load recordings.".to_owned();
            self.recordings_error = Some(message.clone());
            self.push_event(ReceiverEvent::RecordingsError { message });
        }
    }

    fn tick_call_recovery(&mut self, now_ms: i64) {
        if let Some(recovery) = self.call_recovery.clone() {
            if now_ms >= recovery.deadline_ms {
                if recovery.persistent && !recovery.ending {
                    if let Some(current) = self.call_recovery.as_mut() {
                        current.deadline_ms = i64::MAX;
                    }
                } else if recovery.ending {
                    self.finish_recovery(now_ms, CALL_UNCONFIRMED, true);
                } else {
                    self.finish_recovery(now_ms, CALL_LOST, true);
                }
            }
        } else if self.phase == Phase::Live
            && self
                .capabilities
                .as_ref()
                .is_some_and(|caps| caps.resume_call)
            && self.call_recovery.is_none()
        {
            // No recovery in progress.
        }
    }
}

impl Drop for ReceiverCore {
    fn drop(&mut self) {
        if let Some(mut secret) = self.secret.take() {
            secret.zeroize();
        }
        if let Some(mut candidate) = self.candidate.take() {
            candidate.zeroize();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pairing::MemoryPairStore;
    use crate::store::Vault;

    #[test]
    fn stale_recording_result_only_removes_files_from_cleared_vault_epoch() {
        let vault = Vault::open_in_memory(&[0x42u8; 32]).unwrap();
        let mut core = ReceiverCore::new(
            ReceiverConfig::default(),
            vault,
            Box::new(MemoryPairStore::new()),
        )
        .unwrap();
        let id = "77777777-7777-4777-8777-777777777777";

        // Same vault epoch: a late completion must not delete a valid file.
        let store = core.vault.recording_store();
        let mut writer = store.begin(id).unwrap();
        writer.append(b"good").unwrap();
        writer.finish().unwrap();
        assert!(store.contains(id));
        let epoch = core.vault_epoch;
        core.recording_download_finished("stale-request", id, epoch, Ok(4));
        assert!(store.contains(id));

        // New vault epoch: a file written by an old in-flight job after the
        // vault was cleared is removed.
        let old_epoch = core.vault_epoch;
        core.set_pairing_secret([0x11; 32]).unwrap();
        assert_eq!(core.vault_epoch, old_epoch.wrapping_add(1));
        let store = core.vault.recording_store();
        let mut writer = store.begin(id).unwrap();
        writer.append(b"late").unwrap();
        writer.finish().unwrap();
        assert!(store.contains(id));
        core.recording_download_finished("stale-request", id, old_epoch, Ok(4));
        assert!(!store.contains(id));
        let _ = std::fs::remove_dir_all(store.dir());
    }

    #[test]
    fn forget_pairing_propagates_pair_store_errors() {
        struct FailingPairStore;
        impl PairStore for FailingPairStore {
            fn load(&mut self) -> Result<Option<PairRecord>, crate::pairing::PairStoreError> {
                Ok(None)
            }
            fn save(&mut self, _: &PairRecord) -> Result<(), crate::pairing::PairStoreError> {
                Ok(())
            }
            fn clear(&mut self) -> Result<(), crate::pairing::PairStoreError> {
                Err(crate::pairing::PairStoreError(
                    "keychain offline".to_owned(),
                ))
            }
        }
        let vault = Vault::open_in_memory(&[0x42u8; 32]).unwrap();
        let mut core =
            ReceiverCore::new(ReceiverConfig::default(), vault, Box::new(FailingPairStore))
                .unwrap();
        core.set_pairing_secret([0x11; 32]).unwrap();
        assert!(core.forget_pairing(0).is_err());
        // Pairing state stays recoverable when the keychain delete fails.
        assert!(core.is_pairing_pending());
    }
}
