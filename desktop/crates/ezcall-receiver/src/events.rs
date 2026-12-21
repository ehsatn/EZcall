//! Public events emitted by the receiver core and engine actor.

use crate::model::{
    CallState, ReceivedCall, ReceivedSms, RecordingMeta, SenderCapabilities, SenderStatus,
};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum DisconnectReason {
    Local,
    Remote,
    Unpaired,
    Transport(String),
    Protocol(String),
    HandshakeFailed(String),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum SmsSendState {
    Pending,
    Checking,
    Unconfirmed,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub enum ReceiverEvent {
    /// Handshake plus both sealed `ready` frames completed.
    Connected {
        rotated: bool,
    },
    Disconnected {
        reason: DisconnectReason,
    },
    HandshakeFailed {
        detail: String,
    },
    /// Pairing credentials were persisted/saved after a verified handshake.
    PairingUpdated {
        rotated: bool,
    },
    Capabilities(SenderCapabilities),
    SenderStatus(SenderStatus),
    SyncStarted {
        id: String,
    },
    SyncCompleted {
        id: String,
        more: bool,
        last_synced_at: Option<i64>,
    },
    SyncFailed {
        message: String,
    },
    SmsReceived {
        sms: ReceivedSms,
        is_new: bool,
    },
    SmsSendPending {
        id: String,
        address: String,
        body: String,
        date: i64,
    },
    SmsSendStatus {
        id: String,
        state: SmsSendState,
        detail: String,
    },
    SmsResult {
        id: String,
        sent: bool,
        message: Option<String>,
        message_id: Option<String>,
        unconfirmed: bool,
    },
    SmsReadIssue {
        message: String,
    },
    SmsDeleteResult {
        applied: Vec<String>,
        ok: bool,
    },
    CallUpdated {
        call: ReceivedCall,
        previous: Option<ReceivedCall>,
    },
    CallActionPending {
        id: String,
        command: String,
    },
    CallActionCompleted {
        id: String,
        command: String,
        state: CallState,
    },
    CallError {
        call_id: Option<String>,
        message: String,
    },
    CallResumed {
        call_id: String,
        audio: bool,
    },
    RecordingsLoading,
    Recordings {
        items: Vec<RecordingMeta>,
    },
    RecordingsError {
        message: String,
    },
    RecordingDownloading {
        recording_id: String,
    },
    RecordingDownloaded {
        recording_id: String,
        bytes: u64,
    },
    RecordingDownloadError {
        recording_id: String,
        message: String,
    },
    /// The Sender sent `unpair`; pairing and synced data were cleared and an
    /// `unpair_ack` was queued before disconnect.
    Unpaired {
        id: String,
    },
    PairingForgotten,
    /// Vault contents (messages, contacts, calls or local state) changed.
    DataChanged,
    ProtocolNotice {
        message: String,
    },
    StorageError {
        message: String,
    },
}
