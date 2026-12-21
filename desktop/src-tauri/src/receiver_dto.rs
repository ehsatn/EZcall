//! Serializable DTOs, query helpers and event mapping for the desktop
//! Receiver UI. No secret material is included in any DTO or error.

use ezcall_receiver::core::{
    CallErrorInfo, CallRecoveryInfo, ConnectionState, PendingCallInfo, PendingSmsInfo,
    ReceiverSnapshot,
};
use ezcall_receiver::error::ReceiverError;
use ezcall_receiver::events::{DisconnectReason, ReceiverEvent, SmsSendState};
use ezcall_receiver::model::{
    conversation_key, normalized_number, CallKind, ReceivedCall, ReceivedSms, RecordingMeta,
    SenderCapabilities, SenderStatus, SimRoutes, SmsLocal,
};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap, HashSet};

/// Typed command error returned to the webview. Messages never contain
/// pairing secrets, vault keys or message/contact contents.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ApiError {
    pub code: String,
    pub message: String,
}

impl ApiError {
    pub fn new(code: &str, message: impl Into<String>) -> Self {
        Self {
            code: code.to_owned(),
            message: message.into(),
        }
    }
}

impl std::fmt::Display for ApiError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for ApiError {}

impl From<ReceiverError> for ApiError {
    fn from(error: ReceiverError) -> Self {
        let code = match &error {
            ReceiverError::NotConnected => "not_connected",
            ReceiverError::AlreadyConnected => "already_connected",
            ReceiverError::NoPairing => "no_pairing",
            ReceiverError::AlreadyPaired => "already_paired",
            ReceiverError::Unsupported(_) => "unsupported",
            ReceiverError::Busy(_) => "busy",
            ReceiverError::InvalidInput(_) => "invalid_input",
            ReceiverError::NotFound(_) => "not_found",
            ReceiverError::Store(_) => "storage",
            ReceiverError::PairStore(_) => "keychain",
            ReceiverError::Transport(_) => "transport",
            ReceiverError::Protocol(_) => "protocol",
            ReceiverError::ActorStopped => "actor_stopped",
        };
        Self::new(code, error.to_string())
    }
}

impl From<ezcall_receiver::store::StoreError> for ApiError {
    fn from(error: ezcall_receiver::store::StoreError) -> Self {
        Self::new("storage", error.to_string())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeviceInfo {
    pub id: String,
    pub address: String,
    #[serde(default)]
    pub name: Option<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DeviceDto {
    pub id: String,
    pub address: String,
    pub name: Option<String>,
    pub peer_id: String,
    pub selected: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PairedDeviceDto {
    pub peer_id: String,
    pub created_at_ms: u64,
}

#[derive(Debug, Clone, Default, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ScanStateDto {
    pub scanning: bool,
    pub error: Option<String>,
    pub devices: Vec<DeviceDto>,
}

#[derive(Debug, Clone, Default, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CountsDto {
    pub messages: usize,
    pub unread_messages: usize,
    pub threads: usize,
    pub contacts: usize,
    pub calls: usize,
    pub recordings: usize,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SimLineDto {
    pub id: i64,
    pub label: String,
    pub calls: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SimRoutesDto {
    pub lines: Vec<SimLineDto>,
    pub call_default: Option<i64>,
    pub sms_default: Option<i64>,
    pub configured: Option<i64>,
    pub call_selection_required: bool,
}

impl From<&SimRoutes> for SimRoutesDto {
    fn from(routes: &SimRoutes) -> Self {
        Self {
            lines: routes
                .lines
                .iter()
                .map(|line| SimLineDto {
                    id: line.id,
                    label: line.label.clone(),
                    calls: line.calls,
                })
                .collect(),
            call_default: routes.call_default,
            sms_default: routes.sms_default,
            configured: routes.configured,
            call_selection_required: routes.requires_call_selection(),
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SenderStatusDto {
    pub seen: bool,
    pub battery: Option<u8>,
    pub network_allowed: Option<bool>,
    pub internet: Option<bool>,
    pub internet_toggle: Option<bool>,
    pub hotspot: Option<bool>,
    pub mobile_data: Option<bool>,
    pub wifi_tools: Option<bool>,
    pub wifi: Option<bool>,
    pub cellular_signal: Option<u8>,
    pub sim_routes: Option<SimRoutesDto>,
    pub has_phone_tools: bool,
}

impl From<&SenderStatus> for SenderStatusDto {
    fn from(status: &SenderStatus) -> Self {
        Self {
            seen: status.seen,
            battery: status.battery,
            network_allowed: status.network_allowed,
            internet: status.internet,
            internet_toggle: status.internet_toggle,
            hotspot: status.hotspot,
            mobile_data: status.mobile_data,
            wifi_tools: status.wifi_tools,
            wifi: status.wifi,
            cellular_signal: status.cellular_signal,
            sim_routes: status.sim_routes.as_ref().map(SimRoutesDto::from),
            has_phone_tools: status.phone_tools.is_some(),
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CapabilitiesDto {
    pub control: bool,
    pub dial: bool,
    pub audio: String,
    pub texts: Option<bool>,
    pub contacts: Option<bool>,
    pub send_sms: bool,
    pub end_status: bool,
    pub end_call: bool,
    pub compact_ready: bool,
    pub resume_call: bool,
    pub ring_presented: bool,
    pub call_controls: bool,
    pub take_call: bool,
    pub sim_phone_accounts: bool,
    pub sms_status: bool,
    pub sms_message_id: bool,
    pub sms_read_write: bool,
    pub sms_delete: bool,
    pub call_decline_sms: bool,
    pub call_history: bool,
    pub contact_write: bool,
    pub contact_photo: bool,
    pub recordings: bool,
    pub incremental_sync: bool,
    pub sms_lan_v1: bool,
    pub sms_workflow: bool,
    pub active_call_id: Option<String>,
}

impl From<&SenderCapabilities> for CapabilitiesDto {
    fn from(caps: &SenderCapabilities) -> Self {
        Self {
            control: caps.control,
            dial: caps.dial,
            audio: caps.audio.clone(),
            texts: caps.texts,
            contacts: caps.contacts,
            send_sms: caps.send_sms,
            end_status: caps.end_status,
            end_call: caps.end_call_enabled(),
            compact_ready: caps.compact_ready,
            resume_call: caps.resume_call,
            ring_presented: caps.ring_presented,
            call_controls: caps.call_controls,
            take_call: caps.take_call,
            sim_phone_accounts: caps.sim_phone_accounts,
            sms_status: caps.sms_status,
            sms_message_id: caps.sms_message_id,
            sms_read_write: caps.sms_read_write,
            sms_delete: caps.sms_delete,
            call_decline_sms: caps.call_decline_sms,
            call_history: caps.call_history,
            contact_write: caps.contact_write,
            contact_photo: caps.contact_photo,
            recordings: caps.recordings,
            incremental_sync: caps.incremental_sync,
            sms_lan_v1: caps.sms_lan_v1,
            sms_workflow: caps.sms_workflow,
            active_call_id: caps.active_call_id.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CallControlDto {
    pub owner: String,
    pub hold: bool,
    pub take: bool,
    pub incoming: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CallDto {
    pub id: String,
    pub address: String,
    pub date: i64,
    pub state: String,
    pub kind: Option<String>,
    pub sim: Option<i64>,
    pub duration: Option<i64>,
    pub control_offered: Option<bool>,
    pub control: Option<CallControlDto>,
    pub owned: bool,
    pub accepts_audio: bool,
    pub can_recover_control: bool,
    pub managed: bool,
}

pub fn call_dto(call: &ReceivedCall) -> CallDto {
    CallDto {
        id: call.id.clone(),
        address: call.address.clone(),
        date: call.date,
        state: call.state.as_str().to_owned(),
        kind: call.kind.map(|kind| {
            match kind {
                CallKind::Incoming => "incoming",
                CallKind::Outgoing => "outgoing",
                CallKind::Missed => "missed",
                CallKind::Rejected => "rejected",
                CallKind::Blocked => "blocked",
            }
            .to_owned()
        }),
        sim: call.sim,
        duration: call.duration,
        control_offered: call.control_offered,
        control: call.control.as_ref().map(|control| CallControlDto {
            owner: control.owner.clone(),
            hold: control.hold,
            take: control.take,
            incoming: control.incoming,
        }),
        owned: call.owned(),
        accepts_audio: call.accepts_audio(),
        can_recover_control: call.can_recover_control(),
        managed: call.is_managed(),
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PendingCallDto {
    pub id: String,
    pub command: String,
    pub quick_end: bool,
}

impl From<&PendingCallInfo> for PendingCallDto {
    fn from(info: &PendingCallInfo) -> Self {
        Self {
            id: info.id.clone(),
            command: info.command.clone(),
            quick_end: info.quick_end,
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PendingSmsDto {
    pub id: String,
    pub address: Option<String>,
    pub body: Option<String>,
    pub date: Option<i64>,
    pub checking: bool,
    pub recoverable: bool,
    pub status: String,
}

impl From<&PendingSmsInfo> for PendingSmsDto {
    fn from(info: &PendingSmsInfo) -> Self {
        Self {
            id: info.id.clone(),
            address: info.address.clone(),
            body: info.body.clone(),
            date: info.date,
            checking: info.checking,
            recoverable: info.recoverable,
            status: info.status.clone(),
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CallRecoveryDto {
    pub id: String,
    pub persistent: bool,
    pub requested: bool,
    pub ending: bool,
    pub confirmed_active: bool,
}

impl From<&CallRecoveryInfo> for CallRecoveryDto {
    fn from(info: &CallRecoveryInfo) -> Self {
        Self {
            id: info.id.clone(),
            persistent: info.persistent,
            requested: info.requested,
            ending: info.ending,
            confirmed_active: info.confirmed_active,
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CallErrorDto {
    pub call_id: String,
    pub message: String,
}

impl From<&CallErrorInfo> for CallErrorDto {
    fn from(info: &CallErrorInfo) -> Self {
        Self {
            call_id: info.call_id.clone(),
            message: info.message.clone(),
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ReceiverStatusDto {
    pub initialized: bool,
    pub storage_ready: bool,
    pub storage_error: Option<String>,
    pub connection: String,
    pub reconnecting: bool,
    pub reconnect_attempt: u32,
    pub reconnect_error: Option<String>,
    pub connection_error: Option<String>,
    pub paired: bool,
    pub pairing_pending: bool,
    pub active_peer_id: Option<String>,
    pub paired_devices: Vec<PairedDeviceDto>,
    pub selected_device: Option<DeviceDto>,
    pub capabilities: Option<CapabilitiesDto>,
    pub sender_status: Option<SenderStatusDto>,
    pub active_call: Option<CallDto>,
    pub managed_calls: Vec<CallDto>,
    pub pending_call: Option<PendingCallDto>,
    pub pending_sms: Option<PendingSmsDto>,
    pub syncing: bool,
    pub sync_failed: bool,
    pub sms_read_paused: bool,
    pub call_recovery: Option<CallRecoveryDto>,
    pub call_error: Option<CallErrorDto>,
    pub recordings_supported: bool,
    pub recordings_loading: bool,
    pub recordings_error: Option<String>,
    pub recording_download_id: Option<String>,
    pub recording_download_error: Option<String>,
    pub last_synced_at: Option<i64>,
    pub counts: CountsDto,
    pub scan: ScanStateDto,
}

impl ReceiverStatusDto {
    pub fn initial() -> Self {
        Self {
            connection: ConnectionState::Disconnected.as_str().to_owned(),
            ..Self::default()
        }
    }
}

/// Non-snapshot state merged into the status summary DTO.
pub struct StatusOverlay {
    pub selected_device: Option<DeviceDto>,
    pub paired_devices: Vec<PairedDeviceDto>,
    pub scan: ScanStateDto,
    pub reconnecting: bool,
    pub reconnect_attempt: u32,
    pub reconnect_error: Option<String>,
    pub connection_error: Option<String>,
}

/// Summary fields derived from a full engine snapshot. The data arrays are
/// intentionally omitted; the UI fetches paginated rows with dedicated
/// queries so a 5,000-row sync never crosses IPC on every poll.
pub fn status_from_snapshot(
    snapshot: &ReceiverSnapshot,
    overlay: StatusOverlay,
) -> ReceiverStatusDto {
    let StatusOverlay {
        selected_device,
        paired_devices,
        scan,
        reconnecting,
        reconnect_attempt,
        reconnect_error,
        connection_error,
    } = overlay;
    let local = &snapshot.data.sms_local;
    let visible_messages: Vec<&ReceivedSms> = snapshot
        .data
        .messages
        .iter()
        .filter(|sms| !local.is_deleted(sms))
        .collect();
    let unread_messages = visible_messages
        .iter()
        .filter(|sms| local.unread(sms))
        .count();
    let threads: HashSet<String> = visible_messages
        .iter()
        .map(|sms| conversation_key(&sms.address, &snapshot.data.country))
        .collect();
    let call_ids: HashSet<&str> = snapshot
        .data
        .calls
        .iter()
        .chain(snapshot.data.imported_calls.iter())
        .map(|call| call.id.as_str())
        .collect();
    let recordings = snapshot.recordings.as_ref().map_or(0, Vec::len);
    ReceiverStatusDto {
        initialized: true,
        storage_ready: true,
        storage_error: None,
        connection: snapshot.connection.as_str().to_owned(),
        reconnecting,
        reconnect_attempt,
        reconnect_error,
        connection_error,
        paired: snapshot.paired,
        pairing_pending: snapshot.pairing_pending,
        active_peer_id: None,
        paired_devices,
        selected_device,
        capabilities: snapshot.capabilities.as_ref().map(CapabilitiesDto::from),
        sender_status: snapshot.sender_status.as_ref().map(SenderStatusDto::from),
        active_call: snapshot.active_call.as_ref().map(call_dto),
        managed_calls: snapshot.managed_calls.iter().map(call_dto).collect(),
        pending_call: snapshot.pending_call.as_ref().map(PendingCallDto::from),
        pending_sms: snapshot.pending_sms.as_ref().map(PendingSmsDto::from),
        syncing: snapshot.syncing,
        sync_failed: snapshot.sync_failed,
        sms_read_paused: snapshot.sms_read_paused,
        call_recovery: snapshot.call_recovery.as_ref().map(CallRecoveryDto::from),
        call_error: snapshot.call_error.as_ref().map(CallErrorDto::from),
        recordings_supported: snapshot.recordings_supported,
        recordings_loading: snapshot.recordings_loading,
        recordings_error: snapshot.recordings_error.clone(),
        recording_download_id: snapshot.recording_download_id.clone(),
        recording_download_error: snapshot.recording_download_error.clone(),
        last_synced_at: snapshot.data.last_synced_at,
        counts: CountsDto {
            messages: visible_messages.len(),
            unread_messages,
            threads: threads.len(),
            contacts: snapshot.data.contacts.len(),
            calls: call_ids.len(),
            recordings,
        },
        scan,
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MessageDto {
    pub id: String,
    pub address: String,
    pub body: String,
    pub date: i64,
    pub direction: String,
    pub unread: bool,
    pub read: bool,
    pub pending: bool,
    pub conversation_key: String,
    pub guard_decision: Option<String>,
    pub guard_category: Option<String>,
    pub guard_score: Option<i64>,
    pub guard_reasons: Option<String>,
}

fn message_dto(sms: &ReceivedSms, local: &SmsLocal, country: &str) -> MessageDto {
    let unread = local.unread(sms);
    let read = !unread;
    MessageDto {
        id: sms.id.clone(),
        address: sms.address.clone(),
        body: sms.body.clone(),
        date: sms.date,
        direction: sms.direction.as_str().to_owned(),
        unread,
        read,
        pending: local.pending.contains(&sms.id) || sms.id.starts_with("sent:"),
        conversation_key: conversation_key(&sms.address, country),
        guard_decision: sms.guard_decision.clone(),
        guard_category: sms.guard_category.clone(),
        guard_score: sms.guard_score,
        guard_reasons: sms.guard_reasons.clone(),
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Page<T> {
    pub items: Vec<T>,
    pub total: usize,
    pub offset: usize,
    pub limit: usize,
    pub has_more: bool,
}

impl<T> Page<T> {
    fn from_all(all: Vec<T>, limit: usize, offset: usize) -> Self {
        let total = all.len();
        let items: Vec<T> = all.into_iter().skip(offset).take(limit).collect();
        let has_more = offset.saturating_add(items.len()) < total;
        Self {
            items,
            total,
            offset,
            limit,
            has_more,
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MessagesQuery {
    pub conversation: Option<String>,
    pub search: Option<String>,
    pub unread_only: Option<bool>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ThreadsQuery {
    pub search: Option<String>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactsQuery {
    pub search: Option<String>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CallsQuery {
    pub search: Option<String>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

fn clamp_limit(limit: Option<u32>, default: usize, max: usize) -> usize {
    limit
        .map(|value| value as usize)
        .unwrap_or(default)
        .clamp(1, max)
}

fn clamp_offset(offset: Option<u32>) -> usize {
    offset
        .map(|value| value as usize)
        .unwrap_or(0)
        .min(1_000_000)
}

fn normalized_search(value: Option<&str>) -> Option<String> {
    value
        .map(|query| query.trim().to_lowercase())
        .filter(|query| !query.is_empty())
}

fn preview_text(body: &str) -> String {
    let collapsed = body.split_whitespace().collect::<Vec<_>>().join(" ");
    collapsed.chars().take(160).collect()
}

fn contact_names_by_key(snapshot: &ReceiverSnapshot) -> HashMap<String, String> {
    let mut names = HashMap::new();
    let country = &snapshot.data.country;
    for contact in &snapshot.data.contacts {
        if contact.name.trim().is_empty() {
            continue;
        }
        for number in &contact.numbers {
            names
                .entry(conversation_key(number, country))
                .or_insert_with(|| contact.name.clone());
        }
    }
    names
}

pub fn messages_page(snapshot: &ReceiverSnapshot, query: &MessagesQuery) -> Page<MessageDto> {
    let local = &snapshot.data.sms_local;
    let country = &snapshot.data.country;
    let search = normalized_search(query.search.as_deref());
    let conversation = query
        .conversation
        .as_deref()
        .map(str::trim)
        .filter(|value| !value.is_empty());
    let unread_only = query.unread_only == Some(true);
    let mut rows: Vec<&ReceivedSms> = snapshot
        .data
        .messages
        .iter()
        .filter(|sms| !local.is_deleted(sms))
        .filter(|sms| conversation.is_none_or(|key| conversation_key(&sms.address, country) == key))
        .filter(|sms| !unread_only || local.unread(sms))
        .filter(|sms| {
            search.as_ref().is_none_or(|needle| {
                sms.address.to_lowercase().contains(needle)
                    || sms.body.to_lowercase().contains(needle)
            })
        })
        .collect();
    rows.sort_by(|a, b| b.date.cmp(&a.date).then_with(|| b.id.cmp(&a.id)));
    let total = rows.len();
    let limit = clamp_limit(query.limit, 50, 200);
    let offset = clamp_offset(query.offset);
    let items: Vec<MessageDto> = rows
        .into_iter()
        .skip(offset)
        .take(limit)
        .map(|sms| message_dto(sms, local, country))
        .collect();
    let has_more = offset.saturating_add(items.len()) < total;
    Page {
        items,
        total,
        offset,
        limit,
        has_more,
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ThreadDto {
    pub key: String,
    pub address: String,
    pub name: Option<String>,
    pub last_message_preview: String,
    pub last_date: i64,
    pub last_direction: String,
    pub last_message_id: String,
    pub unread_count: usize,
    pub message_count: usize,
}

pub fn threads_page(snapshot: &ReceiverSnapshot, query: &ThreadsQuery) -> Page<ThreadDto> {
    let local = &snapshot.data.sms_local;
    let country = &snapshot.data.country;
    let search = normalized_search(query.search.as_deref());
    let names = contact_names_by_key(snapshot);
    struct Accumulator {
        address: String,
        last_body: String,
        last_date: i64,
        last_direction: String,
        last_message_id: String,
        unread_count: usize,
        message_count: usize,
    }
    let mut threads: BTreeMap<String, Accumulator> = BTreeMap::new();
    for sms in &snapshot.data.messages {
        if local.is_deleted(sms) {
            continue;
        }
        let key = conversation_key(&sms.address, country);
        let unread = local.unread(sms);
        let entry = threads.entry(key).or_insert_with(|| Accumulator {
            address: sms.address.clone(),
            last_body: preview_text(&sms.body),
            last_date: sms.date,
            last_direction: sms.direction.as_str().to_owned(),
            last_message_id: sms.id.clone(),
            unread_count: 0,
            message_count: 0,
        });
        entry.message_count += 1;
        if unread {
            entry.unread_count += 1;
        }
        if sms.date > entry.last_date
            || (sms.date == entry.last_date && sms.id > entry.last_message_id)
        {
            entry.address = sms.address.clone();
            entry.last_body = preview_text(&sms.body);
            entry.last_date = sms.date;
            entry.last_direction = sms.direction.as_str().to_owned();
            entry.last_message_id = sms.id.clone();
        }
    }
    let mut rows: Vec<ThreadDto> = threads
        .into_iter()
        .map(|(key, item)| {
            let name = names.get(&key).cloned();
            ThreadDto {
                key,
                address: item.address,
                name,
                last_message_preview: item.last_body,
                last_date: item.last_date,
                last_direction: item.last_direction,
                last_message_id: item.last_message_id,
                unread_count: item.unread_count,
                message_count: item.message_count,
            }
        })
        .filter(|thread| {
            search.as_ref().is_none_or(|needle| {
                thread.key.to_lowercase().contains(needle)
                    || thread.address.to_lowercase().contains(needle)
                    || thread
                        .name
                        .as_ref()
                        .is_some_and(|name| name.to_lowercase().contains(needle))
                    || thread.last_message_preview.to_lowercase().contains(needle)
            })
        })
        .collect();
    rows.sort_by(|a, b| {
        b.last_date
            .cmp(&a.last_date)
            .then_with(|| a.key.cmp(&b.key))
    });
    let limit = clamp_limit(query.limit, 30, 100);
    let offset = clamp_offset(query.offset);
    Page::from_all(rows, limit, offset)
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ContactDto {
    pub id: String,
    pub name: String,
    pub numbers: Vec<String>,
    pub has_photo: bool,
}

pub fn contacts_page(snapshot: &ReceiverSnapshot, query: &ContactsQuery) -> Page<ContactDto> {
    let search = normalized_search(query.search.as_deref());
    let digits: Option<String> = search.as_ref().map(|value| {
        value
            .chars()
            .filter(|c| c.is_ascii_digit())
            .collect::<String>()
    });
    let mut rows: Vec<ContactDto> = snapshot
        .data
        .contacts
        .iter()
        .filter(|contact| {
            search.as_ref().is_none_or(|needle| {
                contact.name.to_lowercase().contains(needle)
                    || contact
                        .numbers
                        .iter()
                        .any(|number| number.to_lowercase().contains(needle))
                    || digits.as_ref().is_some_and(|digits| {
                        !digits.is_empty()
                            && contact
                                .numbers
                                .iter()
                                .any(|number| normalized_number(number).contains(digits))
                    })
            })
        })
        .map(|contact| ContactDto {
            id: contact.id.clone(),
            name: if contact.name.trim().is_empty() {
                contact
                    .numbers
                    .first()
                    .cloned()
                    .unwrap_or_else(|| contact.id.clone())
            } else {
                contact.name.clone()
            },
            numbers: contact.numbers.clone(),
            has_photo: contact.photo.is_some(),
        })
        .collect();
    rows.sort_by(|a, b| {
        a.name
            .to_lowercase()
            .cmp(&b.name.to_lowercase())
            .then_with(|| a.id.cmp(&b.id))
    });
    let limit = clamp_limit(query.limit, 100, 500);
    let offset = clamp_offset(query.offset);
    Page::from_all(rows, limit, offset)
}

pub fn calls_page(snapshot: &ReceiverSnapshot, query: &CallsQuery) -> Page<CallDto> {
    let search = normalized_search(query.search.as_deref());
    let mut by_id: BTreeMap<String, CallDto> = BTreeMap::new();
    for call in snapshot
        .data
        .calls
        .iter()
        .chain(snapshot.data.imported_calls.iter())
    {
        by_id
            .entry(call.id.clone())
            .or_insert_with(|| call_dto(call));
    }
    let mut rows: Vec<CallDto> = by_id
        .into_values()
        .filter(|call| {
            search.as_ref().is_none_or(|needle| {
                call.address.to_lowercase().contains(needle)
                    || call
                        .kind
                        .as_deref()
                        .is_some_and(|kind| kind.contains(needle))
                    || call.state.contains(needle)
            })
        })
        .collect();
    rows.sort_by(|a, b| b.date.cmp(&a.date).then_with(|| b.id.cmp(&a.id)));
    let limit = clamp_limit(query.limit, 50, 200);
    let offset = clamp_offset(query.offset);
    Page::from_all(rows, limit, offset)
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct IdDto {
    pub id: String,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct MarkReadDto {
    pub applied: Vec<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SyncRequestDto {
    pub started: bool,
    pub queued: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct RecordingDto {
    pub recording: String,
    pub call_id: String,
    pub number: String,
    pub name: Option<String>,
    pub direction: Option<String>,
    pub sim: Option<i64>,
    pub started_at: i64,
    pub ended_at: i64,
    pub duration_ms: i64,
    pub bytes: i64,
    pub downloaded: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct RecordingsDto {
    pub supported: bool,
    pub loading: bool,
    pub error: Option<String>,
    pub download_id: Option<String>,
    pub download_error: Option<String>,
    pub items: Vec<RecordingDto>,
}

pub fn recordings_dto(
    snapshot: &ReceiverSnapshot,
    downloaded: impl Fn(&str) -> bool,
) -> RecordingsDto {
    let items = snapshot
        .recordings
        .as_ref()
        .map(|list| {
            list.iter()
                .map(|meta: &RecordingMeta| RecordingDto {
                    recording: meta.recording.clone(),
                    call_id: meta.call_id.clone(),
                    number: meta.number.clone(),
                    name: meta.name.clone(),
                    direction: meta.direction.clone(),
                    sim: meta.sim,
                    started_at: meta.started_at,
                    ended_at: meta.ended_at,
                    duration_ms: meta.duration_ms,
                    bytes: meta.bytes,
                    downloaded: downloaded(&meta.recording),
                })
                .collect()
        })
        .unwrap_or_default();
    RecordingsDto {
        supported: snapshot.recordings_supported,
        loading: snapshot.recordings_loading,
        error: snapshot.recordings_error.clone(),
        download_id: snapshot.recording_download_id.clone(),
        download_error: snapshot.recording_download_error.clone(),
        items,
    }
}

/// Webview event payload. The frontend treats this as a change notification
/// and refreshes the relevant view from the snapshot/queries.
#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ReceiverEventDto {
    pub kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub call: Option<CallDto>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub recording_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub state: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ok: Option<bool>,
}

impl ReceiverEventDto {
    pub fn status_changed(message: Option<String>) -> Self {
        Self {
            kind: "status_changed".to_owned(),
            message,
            call: None,
            recording_id: None,
            bytes: None,
            state: None,
            ok: None,
        }
    }
}

pub fn event_dto(event: &ReceiverEvent) -> ReceiverEventDto {
    let mut dto = ReceiverEventDto {
        kind: String::new(),
        message: None,
        call: None,
        recording_id: None,
        bytes: None,
        state: None,
        ok: None,
    };
    match event {
        ReceiverEvent::Connected { rotated } => {
            dto.kind = "connected".to_owned();
            dto.ok = Some(*rotated);
        }
        ReceiverEvent::Disconnected { reason } => {
            dto.kind = "disconnected".to_owned();
            dto.message = Some(match reason {
                DisconnectReason::Local => "Disconnected.".to_owned(),
                DisconnectReason::Remote => "The Sender closed the connection.".to_owned(),
                DisconnectReason::Unpaired => "The Sender removed this pairing.".to_owned(),
                DisconnectReason::Transport(detail) => format!("Connection lost: {detail}"),
                DisconnectReason::Protocol(detail) => format!("Protocol error: {detail}"),
                DisconnectReason::HandshakeFailed(detail) => {
                    format!("Pairing handshake failed: {detail}")
                }
            });
        }
        ReceiverEvent::HandshakeFailed { detail } => {
            dto.kind = "handshake_failed".to_owned();
            dto.message = Some(detail.clone());
        }
        ReceiverEvent::PairingUpdated { rotated } => {
            dto.kind = "pairing_updated".to_owned();
            dto.ok = Some(*rotated);
        }
        ReceiverEvent::Capabilities(_) => dto.kind = "capabilities".to_owned(),
        ReceiverEvent::SenderStatus(_) => dto.kind = "sender_status".to_owned(),
        ReceiverEvent::SyncStarted { .. } => dto.kind = "sync_started".to_owned(),
        ReceiverEvent::SyncCompleted { more, .. } => {
            dto.kind = "sync_completed".to_owned();
            dto.ok = Some(!*more);
        }
        ReceiverEvent::SyncFailed { message } => {
            dto.kind = "sync_failed".to_owned();
            dto.message = Some(message.clone());
        }
        ReceiverEvent::SmsReceived { sms, is_new } => {
            dto.kind = "sms_received".to_owned();
            dto.ok = Some(*is_new);
            dto.state = Some(sms.direction.as_str().to_owned());
        }
        ReceiverEvent::SmsSendPending { id, .. } => {
            dto.kind = "sms_send_pending".to_owned();
            dto.state = Some(id.clone());
        }
        ReceiverEvent::SmsSendStatus { state, detail, .. } => {
            dto.kind = "sms_send_status".to_owned();
            dto.state = Some(
                match state {
                    SmsSendState::Pending => "pending",
                    SmsSendState::Checking => "checking",
                    SmsSendState::Unconfirmed => "unconfirmed",
                }
                .to_owned(),
            );
            dto.message = Some(detail.clone());
        }
        ReceiverEvent::SmsResult {
            sent,
            message,
            unconfirmed,
            ..
        } => {
            dto.kind = "sms_result".to_owned();
            dto.ok = Some(*sent);
            if *unconfirmed {
                dto.state = Some("unconfirmed".to_owned());
            }
            dto.message = message.clone();
        }
        ReceiverEvent::SmsReadIssue { message } => {
            dto.kind = "sms_read_issue".to_owned();
            dto.message = Some(message.clone());
        }
        ReceiverEvent::SmsDeleteResult { ok, .. } => {
            dto.kind = "sms_delete_result".to_owned();
            dto.ok = Some(*ok);
        }
        ReceiverEvent::CallUpdated { call, .. } => {
            dto.kind = "call_updated".to_owned();
            dto.call = Some(call_dto(call));
        }
        ReceiverEvent::CallActionPending { command, .. } => {
            dto.kind = "call_action_pending".to_owned();
            dto.state = Some(command.clone());
        }
        ReceiverEvent::CallActionCompleted { command, state, .. } => {
            dto.kind = "call_action_completed".to_owned();
            dto.state = Some(format!("{}:{}", command, state.as_str()));
        }
        ReceiverEvent::CallError { message, .. } => {
            dto.kind = "call_error".to_owned();
            dto.message = Some(message.clone());
        }
        ReceiverEvent::CallResumed { call_id, audio } => {
            dto.kind = "call_resumed".to_owned();
            dto.state = Some(call_id.clone());
            dto.ok = Some(*audio);
        }
        ReceiverEvent::RecordingsLoading => dto.kind = "recordings_loading".to_owned(),
        ReceiverEvent::Recordings { .. } => dto.kind = "recordings".to_owned(),
        ReceiverEvent::RecordingsError { message } => {
            dto.kind = "recordings_error".to_owned();
            dto.message = Some(message.clone());
        }
        ReceiverEvent::RecordingDownloading { recording_id } => {
            dto.kind = "recording_downloading".to_owned();
            dto.recording_id = Some(recording_id.clone());
        }
        ReceiverEvent::RecordingDownloaded {
            recording_id,
            bytes,
        } => {
            dto.kind = "recording_downloaded".to_owned();
            dto.recording_id = Some(recording_id.clone());
            dto.bytes = Some(*bytes);
        }
        ReceiverEvent::RecordingDownloadError {
            recording_id,
            message,
        } => {
            dto.kind = "recording_download_error".to_owned();
            dto.recording_id = Some(recording_id.clone());
            dto.message = Some(message.clone());
        }
        ReceiverEvent::Unpaired { .. } => {
            dto.kind = "unpaired".to_owned();
            dto.message = Some("The Sender removed this pairing.".to_owned());
        }
        ReceiverEvent::PairingForgotten => {
            dto.kind = "pairing_forgotten".to_owned();
            dto.message = Some("Pairing and synced data were cleared.".to_owned());
        }
        ReceiverEvent::DataChanged => dto.kind = "data_changed".to_owned(),
        ReceiverEvent::ProtocolNotice { message } => {
            dto.kind = "protocol_notice".to_owned();
            dto.message = Some(message.clone());
        }
        ReceiverEvent::StorageError { message } => {
            dto.kind = "storage_error".to_owned();
            dto.message = Some(message.clone());
        }
    }
    dto
}

#[cfg(test)]
#[allow(clippy::field_reassign_with_default)]
mod tests {
    use super::*;
    use ezcall_receiver::model::{
        CallState, Direction, ReceivedCall, ReceivedContact, ReceivedSms, ReceiverData,
        RemoteCallControl,
    };

    fn sms(
        id: &str,
        address: &str,
        body: &str,
        date: i64,
        direction: Direction,
        read: bool,
    ) -> ReceivedSms {
        ReceivedSms {
            id: id.to_owned(),
            address: address.to_owned(),
            body: body.to_owned(),
            date,
            direction,
            row: Some(date),
            read: Some(read),
            confirmed_request: None,
            guard_decision: None,
            guard_category: None,
            guard_score: None,
            guard_reasons: None,
        }
    }

    fn snapshot_with_data(data: ReceiverData) -> ReceiverSnapshot {
        ReceiverSnapshot {
            device_name: "EZcall Desktop".to_owned(),
            connection: ConnectionState::Connected,
            paired: true,
            pairing_pending: false,
            capabilities: None,
            sender_status: None,
            data,
            active_call: None,
            managed_calls: Vec::new(),
            pending_call: None,
            pending_sms: None,
            syncing: false,
            sync_failed: false,
            sms_read_paused: false,
            call_recovery: None,
            call_error: None,
            recordings_supported: true,
            recordings_loading: false,
            recordings: None,
            recordings_error: None,
            recording_download_id: None,
            recording_download_error: None,
        }
    }

    #[test]
    fn threads_group_by_conversation_skip_deleted_and_paginate() {
        let mut data = ReceiverData::default();
        data.country = "IR".to_owned();
        data.messages = vec![
            sms("a1", "09121234567", "old", 10, Direction::In, true),
            sms(
                "a2",
                "+989121234567",
                "latest\nline",
                30,
                Direction::Out,
                true,
            ),
            sms("b1", "+15550100", "other", 20, Direction::In, false),
            sms("gone", "+15550100", "deleted", 40, Direction::In, false),
        ];
        data.sms_local.deleted.insert("gone".to_owned());
        data.contacts.push(ReceivedContact {
            id: "c1".to_owned(),
            name: "Sara".to_owned(),
            numbers: vec!["+989121234567".to_owned()],
            contact_key: None,
            revision: None,
            photo: None,
        });
        let snap = snapshot_with_data(data);
        let page = threads_page(
            &snap,
            &ThreadsQuery {
                search: None,
                limit: Some(1),
                offset: Some(0),
            },
        );
        assert_eq!(page.total, 2);
        assert_eq!(page.items.len(), 1);
        assert!(page.has_more);
        assert_eq!(page.items[0].key, "+989121234567");
        assert_eq!(page.items[0].name.as_deref(), Some("Sara"));
        assert_eq!(page.items[0].message_count, 2);
        assert_eq!(page.items[0].unread_count, 0);
        assert_eq!(page.items[0].last_message_preview, "latest line");
        assert_eq!(page.items[0].last_direction, "out");

        let second = threads_page(
            &snap,
            &ThreadsQuery {
                search: None,
                limit: Some(1),
                offset: Some(1),
            },
        );
        assert_eq!(second.items[0].key, "+15550100");
        assert_eq!(second.items[0].unread_count, 1);
        assert!(!second.has_more);
    }

    #[test]
    fn messages_query_filters_searches_and_reports_effective_read() {
        let mut data = ReceiverData::default();
        data.messages = vec![
            sms(
                "m1",
                "+989121234567",
                "hello world",
                10,
                Direction::In,
                false,
            ),
            sms("m2", "+989121234567", "reply", 20, Direction::Out, true),
            sms("m3", "+15550100", "HELLO there", 30, Direction::In, true),
        ];
        data.sms_local.read.insert("m1".to_owned(), true);
        data.sms_local.pending.insert("m2".to_owned());
        let snap = snapshot_with_data(data);
        let page = messages_page(
            &snap,
            &MessagesQuery {
                conversation: Some("+989121234567".to_owned()),
                search: Some("hello".to_owned()),
                unread_only: None,
                limit: Some(10),
                offset: None,
            },
        );
        assert_eq!(page.total, 1);
        assert_eq!(page.items[0].id, "m1");
        assert!(!page.items[0].unread);
        assert!(page.items[0].read);
        assert_eq!(page.items[0].conversation_key, "+989121234567");

        let all = messages_page(
            &snap,
            &MessagesQuery {
                limit: Some(2),
                ..MessagesQuery::default()
            },
        );
        assert_eq!(all.total, 3);
        assert_eq!(all.items[0].id, "m3");
        assert_eq!(all.items[1].id, "m2");
        assert!(all.items[1].pending);
        assert!(all.has_more);
    }

    #[test]
    fn contacts_and_calls_queries_search_and_page() {
        let mut data = ReceiverData::default();
        data.contacts = vec![
            ReceivedContact {
                id: "c1".to_owned(),
                name: "Zahra".to_owned(),
                numbers: vec!["+98 912 000 0000".to_owned()],
                contact_key: None,
                revision: None,
                photo: Some("AAAA".to_owned()),
            },
            ReceivedContact {
                id: "c2".to_owned(),
                name: "Ali".to_owned(),
                numbers: vec!["+15550100".to_owned()],
                contact_key: None,
                revision: None,
                photo: None,
            },
        ];
        let call = |id: &str, date: i64, state: CallState| ReceivedCall {
            id: id.to_owned(),
            address: "+989121234567".to_owned(),
            date,
            state,
            kind: None,
            control: None,
            sim: None,
            control_offered: None,
            duration: Some(5),
        };
        data.calls = vec![call("live1", 10, CallState::Ended)];
        data.imported_calls = vec![
            call("live1", 10, CallState::Ended),
            call("hist1", 20, CallState::Ended),
        ];
        let snap = snapshot_with_data(data);
        let contacts = contacts_page(
            &snap,
            &ContactsQuery {
                search: Some("912".to_owned()),
                limit: None,
                offset: None,
            },
        );
        assert_eq!(contacts.total, 1);
        assert_eq!(contacts.items[0].name, "Zahra");
        assert!(contacts.items[0].has_photo);

        let calls = calls_page(
            &snap,
            &CallsQuery {
                search: None,
                limit: Some(10),
                offset: None,
            },
        );
        assert_eq!(calls.total, 2);
        assert_eq!(calls.items[0].id, "hist1");
        let filtered = calls_page(
            &snap,
            &CallsQuery {
                search: Some("ended".to_owned()),
                limit: None,
                offset: None,
            },
        );
        assert_eq!(filtered.total, 2);
    }

    #[test]
    fn status_summary_counts_without_rows_and_maps_calls() {
        let mut data = ReceiverData::default();
        data.messages = vec![
            sms("a", "+989121234567", "one", 1, Direction::In, false),
            sms("b", "+989121234567", "two", 2, Direction::Out, true),
            sms("c", "+15550100", "three", 3, Direction::In, true),
        ];
        let mut managed = ReceivedCall {
            id: "call1".to_owned(),
            address: "+989121234567".to_owned(),
            date: 5,
            state: CallState::Active,
            kind: Some(CallKind::Incoming),
            control: Some(RemoteCallControl {
                owner: "receiver".to_owned(),
                hold: true,
                take: false,
                incoming: true,
            }),
            sim: None,
            control_offered: Some(true),
            duration: None,
        };
        let active = managed.clone();
        managed.control.as_mut().unwrap().owner = "receiver".to_owned();
        let mut snap = snapshot_with_data(data);
        snap.active_call = Some(active);
        snap.managed_calls = vec![managed];
        snap.recordings = Some(Vec::new());
        let status = status_from_snapshot(
            &snap,
            StatusOverlay {
                selected_device: None,
                paired_devices: Vec::new(),
                scan: ScanStateDto::default(),
                reconnecting: true,
                reconnect_attempt: 2,
                reconnect_error: Some("retry".to_owned()),
                connection_error: None,
            },
        );
        let json = serde_json::to_value(&status).unwrap();
        assert_eq!(json["counts"]["messages"], 3);
        assert_eq!(json["counts"]["unreadMessages"], 1);
        assert_eq!(json["counts"]["threads"], 2);
        assert!(json.get("messages").is_none());
        assert_eq!(json["connection"], "connected");
        assert_eq!(json["reconnecting"], true);
        assert_eq!(json["activeCall"]["kind"], "incoming");
        assert_eq!(json["activeCall"]["state"], "active");
        assert_eq!(json["activeCall"]["owned"], true);
        assert_eq!(json["activeCall"]["control"]["owner"], "receiver");
    }

    #[test]
    fn event_mapping_has_kinds_and_no_body_for_incoming_sms() {
        let event = ReceiverEvent::SmsReceived {
            sms: sms(
                "id",
                "+989121234567",
                "secret body",
                1,
                Direction::In,
                false,
            ),
            is_new: true,
        };
        let dto = event_dto(&event);
        let json = serde_json::to_string(&dto).unwrap();
        assert_eq!(dto.kind, "sms_received");
        assert!(!json.contains("secret body"));
        assert!(!json.contains("+989121234567"));
        let disconnected = event_dto(&ReceiverEvent::Disconnected {
            reason: DisconnectReason::Transport("link lost".to_owned()),
        });
        assert_eq!(disconnected.kind, "disconnected");
        assert!(disconnected.message.unwrap().contains("link lost"));
    }
}
