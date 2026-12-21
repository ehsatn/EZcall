//! Protocol v1 data model, wire parsing and deterministic merge helpers.
//!
//! Mirrors the field validation and merge semantics of the Android receiver
//! (`ReceiverData.kt`, `SmsWorkflow.kt`, `RemoteCallControl.kt`).

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

pub const MAX_MESSAGES: usize = 5_000;
pub const MAX_CONTACTS: usize = 5_000;
pub const MAX_CALL_HISTORY: usize = 5_000;
pub const MAX_LIVE_CALLS: usize = 100;
pub const MAX_MANAGED_CALLS: usize = 8;
pub const CALL_HISTORY_LIMIT_REQUEST: i64 = 500;
pub const DEVICE_CONTACT_PREFIX: &str = "device:";
pub const MAX_SMS_BODY_BYTES: usize = 1_024;
pub const MAX_SMS_READ_BATCH: usize = 50;
pub const MAX_SMS_DELETE_BATCH: usize = 50;

/// `date:row` cursor into the Sender's SMS provider.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub struct SmsCursor {
    pub date: i64,
    pub row: i64,
}

impl SmsCursor {
    pub const START: SmsCursor = SmsCursor { date: 0, row: 0 };

    pub fn encode(self) -> String {
        format!("{}:{}", self.date, self.row)
    }

    /// Strict parser matching Android `SmsCursor.decode`: non-negative decimal
    /// date and row separated by one colon, total length 3..=39.
    pub fn decode(value: &str) -> Option<Self> {
        if !(3..=39).contains(&value.len()) {
            return None;
        }
        if !value.bytes().all(|b| b.is_ascii_digit() || b == b':') {
            return None;
        }
        let (date, row) = value.split_once(':')?;
        if date.is_empty() || row.is_empty() || row.contains(':') {
            return None;
        }
        let date = date.parse::<i64>().ok()?;
        let row = row.parse::<i64>().ok()?;
        if date < 0 || row < 0 {
            return None;
        }
        Some(Self { date, row })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Direction {
    In,
    Out,
}

impl Direction {
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "in" => Some(Self::In),
            "out" => Some(Self::Out),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::In => "in",
            Self::Out => "out",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CallState {
    Ringing,
    Dialing,
    Active,
    Held,
    Ended,
}

impl CallState {
    pub fn parse(value: &str) -> Option<Self> {
        match value {
            "ringing" => Some(Self::Ringing),
            "dialing" => Some(Self::Dialing),
            "active" => Some(Self::Active),
            "held" => Some(Self::Held),
            "ended" => Some(Self::Ended),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Ringing => "ringing",
            Self::Dialing => "dialing",
            Self::Active => "active",
            Self::Held => "held",
            Self::Ended => "ended",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum CallKind {
    Incoming,
    Outgoing,
    Missed,
    Rejected,
    Blocked,
}

impl CallKind {
    pub fn parse_upper(value: &str) -> Option<Self> {
        match value {
            "INCOMING" => Some(Self::Incoming),
            "OUTGOING" => Some(Self::Outgoing),
            "MISSED" => Some(Self::Missed),
            "REJECTED" => Some(Self::Rejected),
            "BLOCKED" => Some(Self::Blocked),
            _ => None,
        }
    }

    pub fn as_upper(self) -> &'static str {
        match self {
            Self::Incoming => "INCOMING",
            Self::Outgoing => "OUTGOING",
            Self::Missed => "MISSED",
            Self::Rejected => "REJECTED",
            Self::Blocked => "BLOCKED",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReceivedSms {
    pub id: String,
    pub address: String,
    pub body: String,
    pub date: i64,
    pub direction: Direction,
    pub row: Option<i64>,
    pub read: Option<bool>,
    pub confirmed_request: Option<String>,
    pub guard_decision: Option<String>,
    pub guard_category: Option<String>,
    pub guard_score: Option<i64>,
    pub guard_reasons: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReceivedContact {
    pub id: String,
    pub name: String,
    pub numbers: Vec<String>,
    pub contact_key: Option<String>,
    pub revision: Option<String>,
    pub photo: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RemoteCallControl {
    pub owner: String,
    pub hold: bool,
    pub take: bool,
    pub incoming: bool,
}

impl RemoteCallControl {
    pub fn owned(&self) -> bool {
        self.owner == "receiver"
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReceivedCall {
    pub id: String,
    pub address: String,
    pub date: i64,
    pub state: CallState,
    pub kind: Option<CallKind>,
    pub control: Option<RemoteCallControl>,
    pub sim: Option<i64>,
    pub control_offered: Option<bool>,
    pub duration: Option<i64>,
}

impl ReceivedCall {
    pub fn is_managed(&self) -> bool {
        self.control.is_some()
    }

    pub fn owned(&self) -> bool {
        self.control.as_ref().is_some_and(RemoteCallControl::owned)
    }

    pub fn accepts_audio(&self) -> bool {
        matches!(self.state, CallState::Active | CallState::Dialing)
            && self.control_offered != Some(false)
            && self.control.as_ref().is_none_or(RemoteCallControl::owned)
    }

    pub fn can_recover_control(&self) -> bool {
        self.accepts_audio() || (self.state == CallState::Held && self.owned())
    }

    fn foreground_rank(&self) -> Option<u8> {
        match self.state {
            CallState::Ringing => Some(0),
            CallState::Active if self.owned() => Some(1),
            CallState::Dialing if self.owned() => Some(2),
            CallState::Held if self.owned() => Some(3),
            _ if self.control.as_ref().is_some_and(|c| c.take) => Some(4),
            _ => None,
        }
    }
}

/// Foreground managed call matching Android `foregroundCall()`.
pub fn foreground_call(calls: &BTreeMap<String, ReceivedCall>) -> Option<ReceivedCall> {
    calls
        .values()
        .filter_map(|call| call.foreground_rank().map(|rank| (rank, call)))
        .min_by_key(|(rank, _)| *rank)
        .map(|(_, call)| call.clone())
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RecordingMeta {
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
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SimLine {
    pub id: i64,
    pub label: String,
    pub calls: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SimRoutes {
    pub lines: Vec<SimLine>,
    pub call_default: Option<i64>,
    pub sms_default: Option<i64>,
    pub configured: Option<i64>,
    pub call_selection_required: Option<bool>,
}

impl SimRoutes {
    pub fn available(&self, calls: bool) -> Vec<&SimLine> {
        self.lines
            .iter()
            .filter(|line| !calls || line.calls)
            .collect()
    }

    pub fn default(&self, calls: bool) -> Option<i64> {
        let choices = self.available(calls);
        self.configured
            .filter(|id| !calls || choices.iter().any(|line| line.id == *id))
            .or(if calls {
                self.call_default
            } else {
                self.sms_default
            })
            .or_else(|| {
                if choices.len() == 1 && (!calls || self.lines.len() == 1) {
                    Some(choices[0].id)
                } else {
                    None
                }
            })
    }

    pub fn requires_call_selection(&self) -> bool {
        self.call_selection_required
            .unwrap_or_else(|| self.default(true).is_none() && self.available(true).len() > 1)
    }

    pub fn parse(value: &Value) -> Option<Self> {
        let packet = value.as_object()?;
        let rows = packet.get("lines").and_then(Value::as_array);
        let mut lines: Vec<SimLine> = Vec::new();
        for row in rows.into_iter().flatten().take(8) {
            let Some(row) = row.as_object() else {
                continue;
            };
            let Some(id) = row.get("id").and_then(subscription_id) else {
                continue;
            };
            let Some(label) = row
                .get("label")
                .and_then(Value::as_str)
                .map(take_chars_64)
                .filter(|label| !label.is_empty())
            else {
                continue;
            };
            if lines.iter().any(|line| line.id == id) {
                continue;
            }
            let calls = row.get("calls").and_then(Value::as_bool).unwrap_or(false);
            lines.push(SimLine { id, label, calls });
        }
        Some(Self {
            lines,
            call_default: packet.get("call_default").and_then(subscription_id),
            sms_default: packet.get("sms_default").and_then(subscription_id),
            configured: packet.get("configured").and_then(subscription_id),
            call_selection_required: packet
                .get("call_selection_required")
                .and_then(Value::as_bool),
        })
    }
}

/// `sender_status` fields relevant to the desktop UI.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct SenderStatus {
    pub battery: Option<u8>,
    pub network_allowed: Option<bool>,
    pub internet: Option<bool>,
    pub internet_toggle: Option<bool>,
    pub hotspot: Option<bool>,
    pub mobile_data: Option<bool>,
    pub wifi_tools: Option<bool>,
    pub wifi: Option<bool>,
    pub cellular_signal: Option<u8>,
    pub phone_tools: Option<Value>,
    pub sim_routes: Option<SimRoutes>,
    /// True once a `sender_status` frame was received on this connection.
    #[serde(default)]
    pub seen: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SenderCapabilities {
    pub control: bool,
    pub dial: bool,
    pub audio: String,
    pub texts: Option<bool>,
    pub contacts: Option<bool>,
    pub send_sms: bool,
    pub end_status: bool,
    pub end_call: Option<bool>,
    pub compact_ready: bool,
    pub resume_call: bool,
    pub persistent_call: bool,
    pub ring_presented: bool,
    pub call_controls: bool,
    pub take_call: bool,
    pub sim_phone_accounts: bool,
    pub audio_route: bool,
    pub audio_route_v2: bool,
    pub audio_retry: bool,
    pub sms_status: bool,
    pub sms_message_id: bool,
    pub sms_read_write: bool,
    pub sms_delete: bool,
    pub call_decline_sms: bool,
    pub sms_schedule: bool,
    pub call_history: bool,
    pub contact_write: bool,
    pub contact_photo: bool,
    pub recordings: bool,
    pub incremental_sync: bool,
    pub sms_lan_v1: bool,
    pub sms_workflow: bool,
    pub sms_read_generation: Option<String>,
    pub active_call_id: Option<String>,
}

impl SenderCapabilities {
    pub fn parse(value: &Value) -> Option<Self> {
        let obj = value.as_object()?;
        let bool_at = |key: &str| obj.get(key).and_then(Value::as_bool).unwrap_or(false);
        let optional_bool = |key: &str| obj.get(key).and_then(Value::as_bool);
        let audio = match obj.get("audio").and_then(Value::as_str) {
            Some("listen") => "listen",
            Some("two_way") => "two_way",
            _ => "none",
        };
        Some(Self {
            control: bool_at("control"),
            dial: bool_at("dial"),
            audio: audio.to_owned(),
            texts: optional_bool("texts"),
            contacts: optional_bool("contacts"),
            send_sms: bool_at("send_sms"),
            end_status: bool_at("end_status"),
            end_call: optional_bool("end_call"),
            compact_ready: bool_at("compact_ready"),
            resume_call: bool_at("resume_call"),
            persistent_call: bool_at("persistent_call"),
            ring_presented: bool_at("ring_presented"),
            call_controls: bool_at("call_controls"),
            take_call: bool_at("take_call"),
            sim_phone_accounts: bool_at("sim_phone_accounts"),
            audio_route: bool_at("audio_route"),
            audio_route_v2: bool_at("audio_route_v2"),
            audio_retry: bool_at("audio_retry"),
            sms_status: bool_at("sms_status"),
            sms_message_id: bool_at("sms_message_id"),
            sms_read_write: bool_at("sms_read_write"),
            sms_delete: bool_at("sms_delete"),
            call_decline_sms: bool_at("call_decline_sms"),
            sms_schedule: bool_at("sms_schedule"),
            call_history: bool_at("call_history"),
            contact_write: bool_at("contact_write"),
            contact_photo: bool_at("contact_photo"),
            recordings: bool_at("recordings"),
            incremental_sync: bool_at("incremental_sync"),
            sms_lan_v1: bool_at("sms_lan_v1"),
            sms_workflow: obj.get("sms_workflow").and_then(Value::as_i64) == Some(1),
            sms_read_generation: obj
                .get("sms_read_generation")
                .and_then(Value::as_str)
                .map(str::to_owned),
            active_call_id: obj
                .get("active_call_id")
                .and_then(Value::as_str)
                .map(str::to_owned),
        })
    }

    pub fn end_call_enabled(&self) -> bool {
        self.end_call != Some(false)
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsLocal {
    pub read: BTreeMap<String, bool>,
    pub pending: BTreeSet<String>,
    pub deleted: BTreeSet<String>,
    pub deleted_rows: BTreeMap<String, BTreeSet<i64>>,
    pub starred: BTreeSet<String>,
    pub mirror_read: bool,
    pub read_generation: Option<String>,
}

impl SmsLocal {
    pub fn with_read_access(&self, enabled: bool, generation: Option<String>) -> Self {
        let mut next = self.clone();
        next.pending = if enabled && generation == self.read_generation {
            self.pending.clone()
        } else {
            BTreeSet::new()
        };
        next.mirror_read = enabled;
        next.read_generation = generation;
        next
    }

    pub fn unread(&self, sms: &ReceivedSms) -> bool {
        sms.direction == Direction::In
            && !self.read.get(&sms.id).copied().or(sms.read).unwrap_or(true)
    }

    pub fn is_deleted(&self, sms: &ReceivedSms) -> bool {
        self.deleted.contains(&sms.id)
            || sms.row.is_some_and(|row| {
                self.deleted_rows
                    .get(&sms.id)
                    .is_some_and(|rows| rows.contains(&row))
            })
    }

    fn deleting(&self, ids: &BTreeSet<String>) -> Self {
        let mut next = self.clone();
        for id in ids {
            next.read.remove(id);
            next.pending.remove(id);
            next.deleted.insert(id.clone());
            next.starred.remove(id);
        }
        next
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SmsDeletionReceipt {
    pub id: String,
    pub row: i64,
    pub legacy: Option<String>,
}

impl SmsDeletionReceipt {
    pub fn matches(&self, sms: &ReceivedSms) -> bool {
        (self.id == sms.id || self.legacy.as_deref() == Some(sms.id.as_str()))
            && (sms.row.is_none() || sms.row == Some(self.row))
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReceiverData {
    pub messages: Vec<ReceivedSms>,
    pub contacts: Vec<ReceivedContact>,
    /// Observed live call history (stored as ended), capped at 100.
    pub calls: Vec<ReceivedCall>,
    /// Sender call-history snapshot entries (`history:` ids).
    pub imported_calls: Vec<ReceivedCall>,
    pub country: String,
    pub sms_cursor: Option<SmsCursor>,
    pub contacts_version: Option<String>,
    pub call_history_version: Option<String>,
    pub sms_workflow: bool,
    pub sms_import_complete: bool,
    pub sms_local: SmsLocal,
    pub last_synced_at: Option<i64>,
}

pub fn char_len(value: &str) -> usize {
    value.chars().count()
}

pub fn take_chars(value: &str, limit: usize) -> String {
    value.chars().take(limit).collect()
}

fn take_chars_64(value: &str) -> String {
    take_chars(value, 64)
}

pub fn is_digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

pub fn is_canonical_uuid(value: &str) -> bool {
    uuid::Uuid::parse_str(value).is_ok_and(|id| id.to_string() == value)
}

pub fn is_sha_or_uuid_recording_id(value: &str) -> bool {
    char_len(value) == 36 && value.chars().all(|c| c.is_ascii_hexdigit() || c == '-')
}

fn subscription_id(value: &Value) -> Option<i64> {
    value
        .as_i64()
        .filter(|id| (0..i64::from(i32::MAX)).contains(id))
}

fn value_i64(obj: &serde_json::Map<String, Value>, key: &str) -> i64 {
    match obj.get(key) {
        Some(Value::Number(n)) => n
            .as_i64()
            .or_else(|| n.as_u64().and_then(|v| i64::try_from(v).ok()))
            .or_else(|| n.as_f64().map(|v| v as i64))
            .unwrap_or(0),
        Some(Value::String(s)) => s.trim().parse::<i64>().unwrap_or(0),
        _ => 0,
    }
}

fn value_i64_default(obj: &serde_json::Map<String, Value>, key: &str, default: i64) -> i64 {
    if obj.contains_key(key) {
        value_i64(obj, key)
    } else {
        default
    }
}

fn opt_string(obj: &serde_json::Map<String, Value>, key: &str) -> Option<String> {
    obj.get(key).and_then(Value::as_str).map(str::to_owned)
}

/// Mirror `JSONObject.optString` for optional fields (missing/null -> "").
fn opt_string_or_empty(obj: &serde_json::Map<String, Value>, key: &str) -> String {
    match obj.get(key) {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Number(n)) => n.to_string(),
        Some(Value::Bool(b)) => b.to_string(),
        _ => String::new(),
    }
}

pub fn parse_sms(value: &Value) -> Option<ReceivedSms> {
    let obj = value.as_object()?;
    let id = opt_string(obj, "id")?;
    if id.is_empty() || char_len(&id) > 128 {
        return None;
    }
    let direction = Direction::parse(&opt_string_or_empty(obj, "direction"))?;
    let guard_decision = opt_string(obj, "guardDecision")
        .filter(|v| matches!(v.as_str(), "HAM" | "SPAM" | "REVIEW"));
    let guard_category =
        opt_string(obj, "guardCategory").filter(|v| (1..=32).contains(&char_len(v)));
    let guard_score = obj
        .get("guardScore")
        .and_then(Value::as_f64)
        .map(|v| v as i64)
        .filter(|v| (0..=100).contains(v));
    let guard_reasons = opt_string(obj, "guardReasons").map(|v| take_chars(&v, 256));
    let row = value_i64_default(obj, "row", -1);
    Some(ReceivedSms {
        id,
        address: take_chars(&opt_string_or_empty(obj, "address"), 128),
        body: take_chars(&opt_string_or_empty(obj, "body"), 16_384),
        date: value_i64(obj, "date"),
        direction,
        row: (row > 0).then_some(row),
        read: obj.get("read").and_then(Value::as_bool),
        confirmed_request: None,
        guard_decision,
        guard_category,
        guard_score,
        guard_reasons,
    })
}

pub fn parse_contact(value: &Value) -> Option<ReceivedContact> {
    let obj = value.as_object()?;
    let id = opt_string(obj, "id")?;
    if id.is_empty() || char_len(&id) > 128 {
        return None;
    }
    let values = obj.get("numbers")?.as_array()?;
    let numbers = values
        .iter()
        .take(32)
        .filter_map(|item| item.as_str())
        .map(|item| take_chars(item, 128))
        .filter(|item| !item.trim().is_empty())
        .collect();
    let digest = |field: &str| opt_string(obj, field).filter(|v| is_digest(v));
    let photo = opt_string(obj, "photo").filter(|v| (4..=2048).contains(&char_len(v)));
    Some(ReceivedContact {
        id,
        name: take_chars(&opt_string_or_empty(obj, "name"), 256),
        numbers,
        contact_key: digest("contactKey"),
        revision: digest("revision"),
        photo,
    })
}

pub fn parse_call(value: &Value, saved: bool) -> Option<ReceivedCall> {
    let obj = value.as_object()?;
    let id = opt_string(obj, "id")?;
    if id.is_empty() || char_len(&id) > 128 {
        return None;
    }
    let state = CallState::parse(&opt_string_or_empty(obj, "state"))?;
    if obj.get("simulated").and_then(Value::as_bool) == Some(true) {
        return None;
    }
    let kind = if saved {
        CallKind::parse_upper(&opt_string_or_empty(obj, "kind"))
    } else if opt_string_or_empty(obj, "direction") == "in"
        && opt_string_or_empty(obj, "disposition") == "rejected"
    {
        Some(CallKind::Rejected)
    } else if opt_string_or_empty(obj, "direction") == "in"
        && opt_string_or_empty(obj, "disposition") == "blocked"
    {
        Some(CallKind::Blocked)
    } else if obj.get("missed").and_then(Value::as_bool) == Some(true) {
        Some(CallKind::Missed)
    } else if opt_string_or_empty(obj, "direction") == "in" {
        Some(CallKind::Incoming)
    } else if opt_string_or_empty(obj, "direction") == "out" {
        Some(CallKind::Outgoing)
    } else {
        None
    };
    let control = if !saved && obj.get("managed").and_then(Value::as_bool) == Some(true) {
        let owner = opt_string_or_empty(obj, "owner");
        if !matches!(owner.as_str(), "sender" | "receiver" | "other") {
            return None;
        }
        Some(RemoteCallControl {
            owner,
            hold: obj.get("hold").and_then(Value::as_bool).unwrap_or(false),
            take: obj.get("take").and_then(Value::as_bool).unwrap_or(false),
            incoming: obj
                .get("incoming")
                .and_then(Value::as_bool)
                .unwrap_or(false),
        })
    } else {
        None
    };
    let duration = value_i64_default(obj, "duration", -1);
    let duration = (0..=604_800).contains(&duration).then_some(duration);
    Some(ReceivedCall {
        id,
        address: take_chars(&opt_string_or_empty(obj, "address"), 128),
        date: value_i64(obj, "date"),
        state,
        kind,
        control,
        sim: if saved {
            None
        } else {
            obj.get("sim").and_then(subscription_id)
        },
        control_offered: if saved {
            None
        } else {
            obj.get("call_control").and_then(Value::as_bool)
        },
        duration,
    })
}

pub fn parse_recording_meta(value: &Value) -> Option<RecordingMeta> {
    let obj = value.as_object()?;
    let recording = opt_string(obj, "recording")?;
    if !is_sha_or_uuid_recording_id(&recording) {
        return None;
    }
    let started_at = value_i64(obj, "started_at");
    let duration_ms = value_i64(obj, "duration_ms");
    let bytes = value_i64(obj, "bytes");
    if started_at <= 0
        || !(0..=86_400_000).contains(&duration_ms)
        || !(0..=1_000_000_000).contains(&bytes)
    {
        return None;
    }
    let ended_at = value_i64(obj, "ended_at").max(started_at);
    Some(RecordingMeta {
        recording,
        call_id: take_chars(&opt_string_or_empty(obj, "call_id"), 40),
        number: take_chars(&opt_string_or_empty(obj, "number"), 80),
        name: opt_string(obj, "name")
            .filter(|v| !v.trim().is_empty())
            .map(|v| take_chars(&v, 160)),
        direction: opt_string(obj, "direction")
            .filter(|v| !v.trim().is_empty())
            .map(|v| take_chars(&v, 16)),
        sim: obj.get("sim").and_then(subscription_id),
        started_at,
        ended_at,
        duration_ms,
        bytes,
    })
}

/// Canonical bytes for a JSON object field, used by replay/digest logic.
pub fn parse_sender_status(value: &Value) -> Option<SenderStatus> {
    let obj = value.as_object()?;
    let battery = obj
        .get("battery")
        .and_then(Value::as_i64)
        .filter(|v| (0..=100).contains(v))
        .map(|v| v as u8);
    let network_allowed = obj.get("network_allowed").and_then(Value::as_bool);
    let field = |key: &str| obj.get(key).and_then(Value::as_bool);
    let wifi_tools =
        (network_allowed == Some(true) && field("wifi_tools") == Some(true)).then_some(true);
    let phone_tools = obj.get("phone_tools").filter(|v| v.is_object()).cloned();
    let sim_routes = obj.get("sim_routes").and_then(SimRoutes::parse);
    Some(SenderStatus {
        battery,
        network_allowed,
        internet: (network_allowed == Some(true))
            .then(|| field("internet"))
            .flatten(),
        internet_toggle: (network_allowed == Some(true))
            .then(|| field("internet_toggle"))
            .flatten(),
        hotspot: field("hotspot"),
        mobile_data: field("mobile_data"),
        wifi_tools,
        wifi: if wifi_tools.is_some() {
            field("wifi")
        } else {
            None
        },
        cellular_signal: obj
            .get("cellular_signal")
            .and_then(Value::as_i64)
            .filter(|v| (0..=4).contains(v))
            .map(|v| v as u8),
        phone_tools,
        sim_routes,
        seen: true,
    })
}

/// Strict deletion batch parser matching `JSONObject.smsDeletionIDs`.
pub fn parse_sms_deletion_ids(value: &Value) -> Option<BTreeSet<String>> {
    let obj = value.as_object()?;
    let ids = obj.get("ids")?.as_array()?;
    if !(1..=100).contains(&ids.len()) {
        return None;
    }
    let mut out = BTreeSet::new();
    for id in ids {
        let id = id.as_str()?;
        if !is_digest(id) {
            return None;
        }
        out.insert(id.to_owned());
    }
    Some(out)
}

/// Strict tombstone receipt parser matching `JSONObject.smsDeletionReceipts`.
pub fn parse_sms_deletion_receipts(value: &Value, limit: usize) -> Option<Vec<SmsDeletionReceipt>> {
    let obj = value.as_object()?;
    let Some(raw_rows) = obj.get("rows") else {
        return Some(Vec::new());
    };
    if raw_rows.is_null() {
        return None;
    }
    let rows = raw_rows.as_array()?;
    if rows.len() > limit {
        return None;
    }
    let mut out = Vec::with_capacity(rows.len());
    for item in rows {
        let item = item.as_object()?;
        let id = item.get("id")?.as_str()?;
        if !is_digest(id) {
            return None;
        }
        let row = item
            .get("row")
            .and_then(Value::as_i64)
            .filter(|row| *row > 0)?;
        let legacy_value = item.get("legacy");
        let legacy = match legacy_value {
            None | Some(Value::Null) => None,
            Some(Value::String(legacy)) if is_digest(legacy) => Some(legacy.clone()),
            Some(_) => return None,
        };
        out.push(SmsDeletionReceipt {
            id: id.to_owned(),
            row,
            legacy,
        });
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// Phone number helpers (mirrors ReceiverData.kt subset used for merge keys)
// ---------------------------------------------------------------------------

pub fn normalized_number(value: &str) -> String {
    value
        .trim()
        .chars()
        .map(|c| {
            if let Some(d) = unicode_digit(c) {
                char::from(b'0' + d)
            } else {
                c
            }
        })
        .collect()
}

fn unicode_digit(c: char) -> Option<u8> {
    if c.is_ascii_digit() {
        return Some(c as u8 - b'0');
    }
    let code = c as u32;
    let d = match code {
        0x06F0..=0x06F9 => code - 0x06F0, // Persian
        0x0660..=0x0669 => code - 0x0660, // Arabic-Indic
        _ => return None,
    };
    Some(d as u8)
}

fn strip_formatting(value: &str) -> String {
    value
        .chars()
        .filter(|c| !c.is_whitespace() && !matches!(c, '-' | '(' | ')' | '.'))
        .collect()
}

fn valid_sms_number(value: &str) -> bool {
    let body = value.strip_prefix('+').unwrap_or(value);
    (7..=15).contains(&body.len()) && body.bytes().all(|b| b.is_ascii_digit())
}

fn iranian_international_mobile(value: &str) -> Option<String> {
    let national = value
        .strip_prefix("+98")
        .or_else(|| value.strip_prefix("0098"))?;
    let national = national.strip_prefix('0').unwrap_or(national);
    if national.len() == 10 && national.starts_with('9') {
        Some(format!("+98{national}"))
    } else {
        None
    }
}

fn iranian_thread_key(number: &str, country: &str) -> Option<String> {
    if (country.is_empty() || country.eq_ignore_ascii_case("IR"))
        && number.len() == 11
        && number.starts_with("09")
        && number.bytes().all(|b| b.is_ascii_digit())
    {
        return Some(format!("+98{}", &number[1..]));
    }
    iranian_international_mobile(number)
}

pub fn sms_recipient(address: &str) -> Option<String> {
    let normalized = strip_formatting(&normalized_number(address));
    if !valid_sms_number(&normalized) {
        return None;
    }
    Some(iranian_international_mobile(&normalized).unwrap_or(normalized))
}

pub fn conversation_key(address: &str, country: &str) -> String {
    let Some(number) = sms_recipient(address) else {
        return address.trim().to_owned();
    };
    if number.starts_with('+') {
        return number;
    }
    if let Some(key) = iranian_thread_key(&number, country) {
        return key;
    }
    number
}

pub fn valid_sms_body(body: &str) -> bool {
    !body.trim().is_empty() && body.len() <= MAX_SMS_BODY_BYTES
}

// ---------------------------------------------------------------------------
// Deterministic merge helpers
// ---------------------------------------------------------------------------

/// Mirror Android `mergeSms`: merge latest first, fill missing fields from
/// earlier/duplicate entries, sort by descending date, optionally trim to 100.
pub fn merge_sms(
    latest: &[ReceivedSms],
    earlier: &[ReceivedSms],
    keep_history: bool,
) -> Vec<ReceivedSms> {
    let mut order: Vec<String> = Vec::new();
    let mut by_id: HashMap<String, ReceivedSms> = HashMap::new();
    for sms in latest.iter().chain(earlier.iter()) {
        match by_id.get(&sms.id).cloned() {
            None => {
                order.push(sms.id.clone());
                by_id.insert(sms.id.clone(), sms.clone());
            }
            Some(first) => {
                let chosen = if first.row.is_none() && sms.row.is_some() {
                    sms.clone()
                } else {
                    first.clone()
                };
                let guard_decision = chosen
                    .guard_decision
                    .clone()
                    .or_else(|| first.guard_decision.clone())
                    .or_else(|| sms.guard_decision.clone());
                let guard_category = chosen
                    .guard_category
                    .clone()
                    .or_else(|| first.guard_category.clone())
                    .or_else(|| sms.guard_category.clone());
                let guard_score = chosen.guard_score.or(first.guard_score).or(sms.guard_score);
                let guard_reasons = chosen
                    .guard_reasons
                    .clone()
                    .or_else(|| first.guard_reasons.clone())
                    .or_else(|| sms.guard_reasons.clone());
                let mut merged = chosen;
                merged.read = merged.read.or(first.read).or(sms.read);
                merged.confirmed_request = first
                    .confirmed_request
                    .clone()
                    .or_else(|| sms.confirmed_request.clone());
                merged.guard_decision = guard_decision;
                merged.guard_category = guard_category;
                merged.guard_score = guard_score;
                merged.guard_reasons = guard_reasons;
                by_id.insert(first.id.clone(), merged);
            }
        }
    }
    let mut messages: Vec<ReceivedSms> = order
        .into_iter()
        .filter_map(|id| by_id.remove(&id))
        .collect();
    messages.sort_by(|a, b| b.date.cmp(&a.date).then_with(|| a.id.cmp(&b.id)));
    if keep_history {
        messages
    } else {
        messages.truncate(100);
        messages
    }
}

/// Mirror Android `ReceivedSms.matchesSentCopy`.
pub fn matches_sent_copy(sms: &ReceivedSms, copy: &ReceivedSms, country: &str) -> bool {
    sms.direction == Direction::Out
        && copy.direction == Direction::Out
        && sms.body == copy.body
        && conversation_key(&sms.address, country) == conversation_key(&copy.address, country)
        && sms.date >= copy.date.saturating_sub(1_000)
        && sms.date <= copy.date.saturating_add(60_000)
}

/// Mirror Android `ReceiverData.mergeSmsPage`.
pub fn apply_sms_page(
    data: &mut ReceiverData,
    incoming: &[ReceivedSms],
    cursor: Option<SmsCursor>,
    sms_workflow_cap: bool,
) {
    let incoming: Vec<ReceivedSms> = incoming
        .iter()
        .filter(|sms| !data.sms_local.is_deleted(sms))
        .cloned()
        .collect();
    let aliases: BTreeMap<i64, ReceivedSms> = data
        .messages
        .iter()
        .filter(|sms| sms.row.is_some() && data.sms_local.deleted_rows.contains_key(&sms.id))
        .filter_map(|sms| sms.row.map(|row| (row, sms.clone())))
        .collect();
    let mut replaced: BTreeMap<String, ReceivedSms> = BTreeMap::new();
    let mut updated: Vec<ReceivedSms> = Vec::with_capacity(incoming.len());
    for mut sms in incoming {
        let old = sms.row.and_then(|row| aliases.get(&row));
        let replace = old.is_some_and(|old| {
            old.id != sms.id
                && old.date == sms.date
                && old.address == sms.address
                && old.body == sms.body
                && old.direction == sms.direction
        });
        if replace {
            let old = old.expect("checked above");
            replaced.insert(old.id.clone(), sms.clone());
            sms.confirmed_request = sms
                .confirmed_request
                .or_else(|| old.confirmed_request.clone());
            sms.read = sms.read.or(old.read);
            sms.guard_decision = sms.guard_decision.or_else(|| old.guard_decision.clone());
            sms.guard_category = sms.guard_category.or_else(|| old.guard_category.clone());
            sms.guard_score = sms.guard_score.or(old.guard_score);
            sms.guard_reasons = sms.guard_reasons.or_else(|| old.guard_reasons.clone());
        }
        updated.push(sms);
    }
    let existing: Vec<ReceivedSms> = data
        .messages
        .iter()
        .filter(|sms| !replaced.contains_key(&sms.id) && !data.sms_local.is_deleted(sms))
        .cloned()
        .collect();
    let merged = merge_sms(&updated, &existing, true);
    let keep_all = cursor.is_some() || sms_workflow_cap;

    // Follow id aliases in local read/pending/starred state.
    let mut local = data.sms_local.clone();
    for (old, replacement) in &replaced {
        if let Some(read) = local.read.get(old).copied() {
            if !local.read.contains_key(&replacement.id) {
                local.read.insert(replacement.id.clone(), read);
            }
        }
        local.read.remove(old);
        if local.pending.remove(old) {
            local.pending.insert(replacement.id.clone());
        }
        if local.starred.remove(old) {
            local.starred.insert(replacement.id.clone());
        }
    }

    let provisional: Vec<ReceivedSms> = merged
        .iter()
        .rev()
        .filter(|sms| sms.direction == Direction::Out && sms.id.starts_with("sent:"))
        .cloned()
        .collect();
    if provisional.is_empty() {
        let mut messages = merged;
        if !keep_all {
            messages.truncate(100);
        }
        data.messages = messages;
        data.sms_cursor = cursor;
        data.sms_local = local;
        return;
    }

    let mut copies_by_id: HashMap<String, String> = HashMap::new();
    let mut matched_requests: HashMap<String, String> = HashMap::new();
    let mut available: Vec<ReceivedSms> = merged
        .iter()
        .filter(|sms| {
            sms.direction == Direction::Out
                && (sms.row.is_some() || sms.read.is_some())
                && sms.confirmed_request.is_none()
                && !sms.id.starts_with("sent:")
        })
        .cloned()
        .collect();
    for copy in &provisional {
        let matches: Vec<usize> = available
            .iter()
            .enumerate()
            .filter(|(_, candidate)| matches_sent_copy(candidate, copy, &data.country))
            .map(|(index, _)| index)
            .collect();
        let Some(index) = matches
            .into_iter()
            .min_by_key(|index| available[*index].date.abs_diff(copy.date))
        else {
            continue;
        };
        let matched = available.remove(index);
        copies_by_id.insert(copy.id.clone(), matched.id.clone());
        let request = copy
            .confirmed_request
            .clone()
            .unwrap_or_else(|| copy.id.strip_prefix("sent:").unwrap_or(&copy.id).to_owned());
        matched_requests.insert(matched.id.clone(), request);
    }
    let reconciled: Vec<ReceivedSms> = merged
        .into_iter()
        .filter(|sms| !copies_by_id.contains_key(&sms.id))
        .map(|mut sms| {
            if let Some(request) = matched_requests.get(&sms.id) {
                sms.confirmed_request = Some(request.clone());
            }
            sms
        })
        .collect();
    let starred: BTreeSet<String> = local
        .starred
        .iter()
        .map(|id| copies_by_id.get(id).cloned().unwrap_or_else(|| id.clone()))
        .collect();
    let mut messages = reconciled;
    if !keep_all {
        messages.truncate(100);
    }
    data.messages = messages;
    data.sms_cursor = cursor;
    local.starred = starred;
    data.sms_local = local;
}

/// Mirror Android `ReceiverData.deletingSms`.
pub fn delete_sms(
    data: &mut ReceiverData,
    ids: &BTreeSet<String>,
    receipts: &[SmsDeletionReceipt],
) {
    if ids.is_empty() {
        return;
    }
    let mut exact: BTreeSet<String> = ids
        .iter()
        .filter(|id| !data.sms_local.deleted_rows.contains_key(*id))
        .cloned()
        .collect();
    let cached: HashMap<String, &ReceivedSms> = data
        .messages
        .iter()
        .map(|sms| (sms.id.clone(), sms))
        .collect();
    let mut qualified = data.sms_local.deleted_rows.clone();
    for receipt in receipts {
        if !ids.contains(&receipt.id) {
            continue;
        }
        let legacy_same = receipt.legacy.as_deref() == Some(receipt.id.as_str());
        let row_changed = cached
            .get(&receipt.id)
            .and_then(|sms| sms.row)
            .is_some_and(|row| row != receipt.row);
        if legacy_same || row_changed || qualified.contains_key(&receipt.id) {
            exact.remove(&receipt.id);
            qualified
                .entry(receipt.id.clone())
                .or_default()
                .insert(receipt.row);
        }
        if let Some(legacy) = receipt.legacy.as_deref() {
            if legacy != receipt.id {
                qualified
                    .entry(legacy.to_owned())
                    .or_default()
                    .insert(receipt.row);
            }
        }
    }
    let mut local = data.sms_local.deleting(&exact);
    local.deleted_rows = qualified;
    let removed: BTreeSet<String> = data
        .messages
        .iter()
        .filter(|sms| local.is_deleted(sms))
        .map(|sms| sms.id.clone())
        .collect();
    if removed.is_empty() && local == data.sms_local {
        return;
    }
    for id in &removed {
        local.read.remove(id);
        local.pending.remove(id);
        local.starred.remove(id);
    }
    data.messages.retain(|sms| !local.is_deleted(sms));
    data.sms_local = local;
}

/// Mirror `SmsReadRequest.applyTo`. Returns `(changed, partial)` where partial
/// means some locally acknowledged IDs were not confirmed by the Sender.
pub fn apply_sms_read_result(
    data: &mut ReceiverData,
    ids: &BTreeSet<String>,
    read: bool,
    applied: &BTreeSet<String>,
) -> (bool, bool) {
    let acknowledged: BTreeSet<String> = ids
        .iter()
        .filter(|id| data.sms_local.read.get(*id) == Some(&read))
        .cloned()
        .collect();
    let accepted: BTreeSet<String> = acknowledged
        .iter()
        .filter(|id| applied.contains(*id))
        .cloned()
        .collect();
    let mut changed = false;
    for sms in &mut data.messages {
        if accepted.contains(&sms.id) && sms.read != Some(read) {
            sms.read = Some(read);
            changed = true;
        }
    }
    let before_local = data.sms_local.clone();
    for id in &accepted {
        data.sms_local.read.remove(id);
    }
    for id in &acknowledged {
        data.sms_local.pending.remove(id);
    }
    if data.sms_local != before_local {
        changed = true;
    }
    (changed, accepted != acknowledged)
}

/// Apply read floor/ceiling unread rows to messages in the snapshot window.
pub fn apply_unread_rows(
    data: &mut ReceiverData,
    floor: SmsCursor,
    ceiling: SmsCursor,
    rows: &BTreeSet<i64>,
) {
    for sms in &mut data.messages {
        if sms.direction != Direction::In {
            continue;
        }
        let Some(row) = sms.row else {
            continue;
        };
        let cursor = SmsCursor {
            date: sms.date,
            row,
        };
        if cursor < floor || cursor > ceiling {
            continue;
        }
        sms.read = Some(!rows.contains(&row));
    }
}

/// Remove data after a sharing permission is revoked.
pub fn purge_revoked_data(data: &mut ReceiverData, texts: bool, contacts: bool, history: bool) {
    if texts {
        data.messages.clear();
        data.sms_cursor = None;
        data.sms_workflow = false;
        data.sms_import_complete = false;
        data.sms_local = SmsLocal::default();
    }
    if contacts {
        data.contacts.clear();
        data.contacts_version = None;
    }
    if history {
        data.imported_calls.clear();
        data.call_history_version = None;
    }
}

/// Record a live SMS into the merged message list and local state.
pub fn apply_live_sms(data: &mut ReceiverData, sms: ReceivedSms, sms_workflow_cap: bool) -> bool {
    let stored = data.messages.iter().find(|item| item.id == sms.id).cloned();
    let local = data.sms_local.clone();
    if local.is_deleted(&sms)
        || (sms.row.is_none() && stored.is_none() && local.deleted_rows.contains_key(&sms.id))
    {
        return false;
    }
    let known = stored.is_some()
        || sms
            .row
            .is_some_and(|row| data.messages.iter().any(|item| item.row == Some(row)));
    let mut live = sms.clone();
    if stored.is_some() && live.row.is_none() {
        if let Some(stored) = stored {
            live.read = stored.read.or(live.read);
        }
    }
    if live.direction == Direction::In && live.read.is_none() {
        live.read = Some(false);
    }
    let cursor = data.sms_cursor;
    apply_sms_page(
        data,
        &[live.clone()],
        cursor,
        sms_workflow_cap || cursor.is_some(),
    );
    if !known
        && live.direction == Direction::In
        && live.read != Some(true)
        && !data.sms_local.read.contains_key(&live.id)
    {
        data.sms_local.read.insert(live.id.clone(), false);
    }
    true
}

/// Mirrors Android `ReceivedCall.historyKind`.
pub fn history_kind(
    call: &ReceivedCall,
    previous: Option<&ReceivedCall>,
    action: Option<&str>,
) -> Option<CallKind> {
    if matches!(call.kind, Some(CallKind::Rejected | CallKind::Blocked)) {
        return call.kind;
    }
    if call.state == CallState::Ringing {
        return Some(CallKind::Incoming);
    }
    if call.state == CallState::Dialing || action == Some("call_dial") {
        return Some(CallKind::Outgoing);
    }
    if call.state == CallState::Ended
        && previous.is_some_and(|prev| prev.state == CallState::Ringing)
        && action != Some("call_end")
    {
        return Some(CallKind::Missed);
    }
    if call.kind.is_some() {
        return call.kind;
    }
    if let Some(control) = &call.control {
        return Some(if control.incoming {
            CallKind::Incoming
        } else {
            CallKind::Outgoing
        });
    }
    previous.and_then(|prev| prev.kind)
}

/// Validate a call-history snapshot row (mirrors Android `calls_batch` rules).
pub fn valid_history_call(call: &ReceivedCall) -> bool {
    call.id.starts_with("history:")
        && (0..4_102_444_800_000).contains(&call.date)
        && call.state == CallState::Ended
        && call.kind.is_some()
        && call.duration.is_some()
}

/// Canonicalize a contact snapshot list the way Android stores it.
pub fn sort_contacts(contacts: &mut [ReceivedContact]) {
    contacts.sort_by_key(|contact| contact.name.to_lowercase());
}

/// Keep only the most recent `MAX_MESSAGES` messages and contacts cap helper.
pub fn enforce_limits(data: &mut ReceiverData) {
    if data.messages.len() > MAX_MESSAGES {
        data.messages.sort_by_key(|sms| std::cmp::Reverse(sms.date));
        data.messages.truncate(MAX_MESSAGES);
    }
    if data.contacts.len() > MAX_CONTACTS {
        sort_contacts(&mut data.contacts);
        data.contacts.truncate(MAX_CONTACTS);
    }
    if data.imported_calls.len() > MAX_CALL_HISTORY {
        data.imported_calls
            .sort_by_key(|call| std::cmp::Reverse(call.date));
        data.imported_calls.truncate(MAX_CALL_HISTORY);
    }
    if data.calls.len() > MAX_LIVE_CALLS {
        data.calls.sort_by_key(|call| std::cmp::Reverse(call.date));
        data.calls.truncate(MAX_LIVE_CALLS);
    }
}

#[allow(dead_code)]
fn _assert_sets(_: HashSet<String>) {}
