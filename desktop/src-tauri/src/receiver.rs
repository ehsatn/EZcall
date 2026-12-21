//! Desktop Receiver host: owns the `ezcall-receiver` engine, encrypted vault,
//! keychain pairing adapter, BLE task scheduling, reconnect backoff and the
//! cached status DTO exposed to the Tauri commands.
//!
//! The long-lived service loop owns the engine; Tauri commands communicate
//! through an unbounded command channel and oneshot replies. Incoming
//! `ReceiverEvent`s are drained on every loop and after every command so the
//! engine's unbounded event channel never fills, while the latest summary is
//! cached behind a small mutex for cheap polling.

use crate::keychain;
use crate::receiver_dto::*;
use crate::store::PairStore as AppPairStore;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use ezcall_receiver::ble::{self, BleOptions};
use ezcall_receiver::core::{CallControlAction, ConnectionState, ReceiverConfig};
use ezcall_receiver::engine::ReceiverEngine;
use ezcall_receiver::events::ReceiverEvent;
use ezcall_receiver::model::is_sha_or_uuid_recording_id;
use ezcall_receiver::pairing::{
    PairRecord as CorePairRecord, PairStore as CorePairStore, PairStoreError,
};
use ezcall_receiver::store::{RecordingStore, Vault};
use ezcall_receiver::transport::ReceiverTransport;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter};
use tokio::sync::{mpsc, oneshot};
use zeroize::Zeroizing;

pub type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;

/// Emits `receiver-event` payloads to the webview.
pub trait ReceiverEvents: Send + Sync {
    fn emit(&self, payload: &ReceiverEventDto);
}

struct TauriReceiverEvents {
    app: AppHandle,
}

impl ReceiverEvents for TauriReceiverEvents {
    fn emit(&self, payload: &ReceiverEventDto) {
        let _ = self.app.emit("receiver-event", payload.clone());
    }
}

/// Supplies the 32-byte vault key (OS keychain in production, fixed key in
/// tests). Returning a readable error leaves the UI in a recoverable
/// `storageError` state instead of crashing startup.
pub trait VaultKeyProvider: Send + Sync {
    fn load_or_create(&self) -> Result<Zeroizing<[u8; 32]>, String>;
}

pub struct KeychainVaultKeyProvider;

impl VaultKeyProvider for KeychainVaultKeyProvider {
    fn load_or_create(&self) -> Result<Zeroizing<[u8; 32]>, String> {
        keychain::load_or_create_vault_key().map_err(|error| error.to_string())
    }
}

/// BLE operations used by the service. Production uses `btleplug` through
/// `ezcall-receiver::ble`; tests inject deterministic mock transports.
pub trait BleBackend: Send + Sync {
    fn scan(&self, timeout: Duration) -> BoxFuture<Result<Vec<DeviceInfo>, ApiError>>;
    fn connect(
        &self,
        device: DeviceInfo,
        connect_timeout: Duration,
    ) -> BoxFuture<Result<Box<dyn ReceiverTransport>, ApiError>>;
}

pub struct BtleBackend;

fn ble_error(error: ble::BleError) -> ApiError {
    match error {
        ble::BleError::NoAdapter => ApiError::new(
            "ble_unavailable",
            "No Bluetooth adapter is available. Turn Bluetooth on and check this app's Bluetooth permission.",
        ),
        ble::BleError::DeviceNotFound => ApiError::new(
            "device_not_found",
            "The selected Sender was not found. Keep the phone nearby, awake and on its EZcall pairing screen.",
        ),
        ble::BleError::Btle(error) => ApiError::new(
            "ble_unavailable",
            format!("Bluetooth is unavailable or permission was denied: {error}"),
        ),
        other => ApiError::new("ble_error", other.to_string()),
    }
}

impl BleBackend for BtleBackend {
    fn scan(&self, timeout: Duration) -> BoxFuture<Result<Vec<DeviceInfo>, ApiError>> {
        Box::pin(async move {
            let adapter = ble::default_adapter().await.map_err(ble_error)?;
            let devices = ble::scan_senders(&adapter, timeout)
                .await
                .map_err(ble_error)?;
            Ok(devices
                .into_iter()
                .map(|device| DeviceInfo {
                    id: device.id,
                    address: device.address,
                    name: device.name,
                })
                .collect())
        })
    }

    fn connect(
        &self,
        device: DeviceInfo,
        connect_timeout: Duration,
    ) -> BoxFuture<Result<Box<dyn ReceiverTransport>, ApiError>> {
        Box::pin(async move {
            let adapter = ble::default_adapter().await.map_err(ble_error)?;
            let selector = if !device.address.trim().is_empty() {
                device.address.trim().to_owned()
            } else {
                device.id.trim().to_owned()
            };
            let options = BleOptions {
                device_id: Some(selector),
                device_name: None,
                scan_timeout: Duration::from_secs(8),
                connect_timeout,
            };
            let transport = ble::connect_sender(&adapter, &options)
                .await
                .map_err(ble_error)?;
            Ok(Box::new(transport) as Box<dyn ReceiverTransport>)
        })
    }
}

pub struct ReceiverHostConfig {
    pub data_dir: PathBuf,
    pub device_name: String,
    pub pair_store: Arc<dyn AppPairStore>,
    pub vault_key: Arc<dyn VaultKeyProvider>,
    pub ble: Arc<dyn BleBackend>,
    pub events: Arc<dyn ReceiverEvents>,
    pub reconnect_delays: Vec<Duration>,
    pub scan_timeout: Duration,
    pub connect_timeout: Duration,
    pub allow_loopback_lan: bool,
}

impl ReceiverHostConfig {
    pub fn production(app: AppHandle, data_dir: PathBuf) -> Self {
        Self {
            data_dir,
            device_name: crate::DEVICE_NAME.to_owned(),
            pair_store: Arc::new(crate::store::KeychainStore),
            vault_key: Arc::new(KeychainVaultKeyProvider),
            ble: Arc::new(BtleBackend),
            events: Arc::new(TauriReceiverEvents { app }),
            reconnect_delays: vec![
                Duration::from_secs(1),
                Duration::from_secs(2),
                Duration::from_secs(4),
                Duration::from_secs(8),
                Duration::from_secs(16),
            ],
            scan_timeout: Duration::from_secs(8),
            connect_timeout: Duration::from_secs(15),
            allow_loopback_lan: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct Settings {
    selected_device: Option<DeviceInfo>,
    last_peer_id: Option<String>,
}

fn settings_path(data_dir: &Path) -> PathBuf {
    data_dir.join("settings.json")
}

fn load_settings(data_dir: &Path) -> Settings {
    let path = settings_path(data_dir);
    let Ok(metadata) = std::fs::metadata(&path) else {
        return Settings::default();
    };
    if metadata.len() > 64 * 1024 {
        return Settings::default();
    }
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return Settings::default();
    };
    let mut settings: Settings = serde_json::from_str(&raw).unwrap_or_default();
    settings.selected_device = settings
        .selected_device
        .and_then(|device| normalize_device(device).ok());
    settings.last_peer_id = settings.last_peer_id.filter(|peer| {
        !peer.is_empty() && peer.len() <= 128 && !peer.chars().any(char::is_control)
    });
    settings
}

fn save_settings(data_dir: &Path, settings: &Settings) {
    if std::fs::create_dir_all(data_dir).is_err() {
        return;
    }
    let Ok(raw) = serde_json::to_string_pretty(settings) else {
        return;
    };
    let path = settings_path(data_dir);
    let temp = data_dir.join("settings.json.tmp");
    if std::fs::write(&temp, raw).is_err() {
        return;
    }
    let _ = std::fs::rename(&temp, &path);
}

fn clean_field(value: &str, max_chars: usize) -> String {
    value
        .trim()
        .chars()
        .filter(|ch| !ch.is_control())
        .take(max_chars)
        .collect()
}

fn normalize_device(device: DeviceInfo) -> Result<DeviceInfo, ApiError> {
    let id = clean_field(&device.id, 256);
    let address = clean_field(&device.address, 128);
    if id.is_empty() && address.is_empty() {
        return Err(ApiError::new(
            "invalid_input",
            "The selected Bluetooth device is missing its identifier.",
        ));
    }
    let name = device
        .name
        .as_deref()
        .map(|name| clean_field(name, 128))
        .filter(|name| !name.is_empty());
    Ok(DeviceInfo { id, address, name })
}

fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn device_peer_id(device: &DeviceInfo) -> String {
    let raw = if !device.address.is_empty() {
        format!("ble:{}", device.address)
    } else {
        format!("ble:{}", device.id)
    };
    if raw.len() <= 128 {
        raw
    } else {
        let hash = fnv1a64(raw.as_bytes());
        let mut prefix = String::new();
        for ch in raw.chars() {
            if prefix.len() + ch.len_utf8() > 80 {
                break;
            }
            prefix.push(ch);
        }
        format!("{prefix}:{hash:016x}")
    }
}

fn peer_file_name(peer_id: &str) -> String {
    URL_SAFE_NO_PAD.encode(peer_id.as_bytes())
}

/// Adapter from the receiver core's single-record `PairStore` to the desktop
/// keychain-backed store. The core passes secret/rotation keys only; the peer
/// id is the selected BLE device's keychain account.
struct ReceiverKeychainPairStore {
    store: Arc<dyn AppPairStore>,
    peer_id: String,
}

impl ReceiverKeychainPairStore {
    fn new(store: Arc<dyn AppPairStore>, peer_id: String) -> Self {
        Self { store, peer_id }
    }
}

impl CorePairStore for ReceiverKeychainPairStore {
    fn load(&mut self) -> Result<Option<CorePairRecord>, PairStoreError> {
        let record = self
            .store
            .load(&self.peer_id)
            .map_err(|error| PairStoreError(error.to_string()))?;
        match record {
            Some(record) => {
                if record.peer != self.peer_id {
                    return Err(PairStoreError(
                        "stored pairing record is invalid".to_owned(),
                    ));
                }
                Ok(Some(CorePairRecord::new(record.secret, record.next)))
            }
            None => Ok(None),
        }
    }

    fn save(&mut self, record: &CorePairRecord) -> Result<(), PairStoreError> {
        let stored = keychain::PairRecord {
            peer: self.peer_id.clone(),
            secret: record.secret,
            next: record.next,
            created_at_ms: keychain::now_ms(),
        };
        self.store
            .replace(&self.peer_id, &stored)
            .map_err(|error| PairStoreError(error.to_string()))
    }

    fn clear(&mut self) -> Result<(), PairStoreError> {
        self.store
            .delete(&self.peer_id)
            .map_err(|error| PairStoreError(error.to_string()))
    }
}

enum ConnectPurpose {
    Pair,
    Manual,
    Auto,
}

struct PendingConnect {
    generation: u64,
    purpose: ConnectPurpose,
    reply: Option<oneshot::Sender<Result<ReceiverStatusDto, ApiError>>>,
}

enum BleTaskResult {
    Scan {
        generation: u64,
        result: Result<Vec<DeviceInfo>, ApiError>,
    },
    Connect {
        generation: u64,
        result: Result<Box<dyn ReceiverTransport>, ApiError>,
    },
}

enum ServiceCommand {
    Refresh {
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    RetryStorage {
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    ScanStart {
        timeout_seconds: Option<u64>,
        reply: oneshot::Sender<Result<ScanStateDto, ApiError>>,
    },
    ScanStop {
        reply: oneshot::Sender<Result<ScanStateDto, ApiError>>,
    },
    ScanList {
        reply: oneshot::Sender<Result<ScanStateDto, ApiError>>,
    },
    SelectDevice {
        device: DeviceInfo,
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    Pair {
        payload: String,
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    Connect {
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    Disconnect {
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    Forget {
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    },
    RequestSync {
        reply: oneshot::Sender<Result<SyncRequestDto, ApiError>>,
    },
    Threads {
        query: ThreadsQuery,
        reply: oneshot::Sender<Result<Page<ThreadDto>, ApiError>>,
    },
    Messages {
        query: MessagesQuery,
        reply: oneshot::Sender<Result<Page<MessageDto>, ApiError>>,
    },
    Contacts {
        query: ContactsQuery,
        reply: oneshot::Sender<Result<Page<ContactDto>, ApiError>>,
    },
    Calls {
        query: CallsQuery,
        reply: oneshot::Sender<Result<Page<CallDto>, ApiError>>,
    },
    SendSms {
        address: String,
        body: String,
        sim: Option<i64>,
        reply: oneshot::Sender<Result<IdDto, ApiError>>,
    },
    MarkRead {
        ids: Vec<String>,
        read: bool,
        reply: oneshot::Sender<Result<MarkReadDto, ApiError>>,
    },
    DeleteSms {
        ids: Vec<String>,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    Dial {
        address: String,
        sim: Option<i64>,
        reply: oneshot::Sender<Result<IdDto, ApiError>>,
    },
    AnswerCall {
        call_id: String,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    EndCall {
        call_id: String,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    CallControl {
        call_id: String,
        action: String,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    Dtmf {
        call_id: String,
        digit: String,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    DeclineSms {
        call_id: String,
        body: String,
        reply: oneshot::Sender<Result<IdDto, ApiError>>,
    },
    PresentRing {
        call_id: String,
        reply: oneshot::Sender<Result<(), ApiError>>,
    },
    Recordings {
        reply: oneshot::Sender<Result<RecordingsDto, ApiError>>,
    },
    RequestRecordings {
        reply: oneshot::Sender<Result<IdDto, ApiError>>,
    },
    FetchRecording {
        recording_id: String,
        reply: oneshot::Sender<Result<IdDto, ApiError>>,
    },
    ReadRecording {
        recording_id: String,
        reply: oneshot::Sender<Result<Vec<u8>, ApiError>>,
    },
    Shutdown {
        reply: oneshot::Sender<()>,
    },
}

fn spawn_background<F>(future: F)
where
    F: Future + Send + 'static,
    F::Output: Send + 'static,
{
    if let Ok(handle) = tokio::runtime::Handle::try_current() {
        std::mem::drop(handle.spawn(future));
    } else {
        tauri::async_runtime::spawn(future);
    }
}

macro_rules! engine_action {
    ($self:expr, |$engine:ident| $body:block) => {{
        let result = match $self.require_engine_mut() {
            Ok($engine) => $body,
            Err(error) => Err(error),
        };
        $self.after_action(result).await
    }};
}

struct Service {
    config: ReceiverHostConfig,
    shared: Arc<Mutex<ReceiverStatusDto>>,
    ble_tx: mpsc::UnboundedSender<BleTaskResult>,
    engine: Option<ReceiverEngine>,
    active_peer: Option<String>,
    selected_device: Option<DeviceInfo>,
    paired_devices: Vec<PairedDeviceDto>,
    settings: Settings,
    vault_key: Option<Zeroizing<[u8; 32]>>,
    recordings_dir: Option<PathBuf>,
    initialized: bool,
    storage_error: Option<String>,
    desired_connected: bool,
    reconnect_attempt: u32,
    next_reconnect_at: Option<Instant>,
    reconnect_error: Option<String>,
    connection_error: Option<String>,
    connect_generation: u64,
    pending_connect: Option<PendingConnect>,
    scan_generation: u64,
    scan_active_generation: Option<u64>,
    scan_scanning: bool,
    scan_error: Option<String>,
    scan_devices: Vec<DeviceInfo>,
    presented_rings: HashSet<String>,
}

impl Service {
    fn new(
        config: ReceiverHostConfig,
        shared: Arc<Mutex<ReceiverStatusDto>>,
        ble_tx: mpsc::UnboundedSender<BleTaskResult>,
    ) -> Self {
        Self {
            config,
            shared,
            ble_tx,
            engine: None,
            active_peer: None,
            selected_device: None,
            paired_devices: Vec::new(),
            settings: Settings::default(),
            vault_key: None,
            recordings_dir: None,
            initialized: false,
            storage_error: None,
            desired_connected: false,
            reconnect_attempt: 0,
            next_reconnect_at: None,
            reconnect_error: None,
            connection_error: None,
            connect_generation: 0,
            pending_connect: None,
            scan_generation: 0,
            scan_active_generation: None,
            scan_scanning: false,
            scan_error: None,
            scan_devices: Vec::new(),
            presented_rings: HashSet::new(),
        }
    }

    fn emit(&self, payload: ReceiverEventDto) {
        self.config.events.emit(&payload);
    }

    fn selected_device_dto(&self) -> Option<DeviceDto> {
        let device = self.selected_device.as_ref()?;
        let peer_id = device_peer_id(device);
        Some(DeviceDto {
            id: device.id.clone(),
            address: device.address.clone(),
            name: device.name.clone(),
            selected: self.active_peer.as_deref() == Some(peer_id.as_str()),
            peer_id,
        })
    }

    fn scan_state(&self) -> ScanStateDto {
        let selected_peer = self.selected_device.as_ref().map(device_peer_id);
        ScanStateDto {
            scanning: self.scan_scanning,
            error: self.scan_error.clone(),
            devices: self
                .scan_devices
                .iter()
                .map(|device| {
                    let peer_id = device_peer_id(device);
                    DeviceDto {
                        id: device.id.clone(),
                        address: device.address.clone(),
                        name: device.name.clone(),
                        selected: selected_peer.as_deref() == Some(peer_id.as_str()),
                        peer_id,
                    }
                })
                .collect(),
        }
    }

    fn offline_status(&self) -> ReceiverStatusDto {
        let mut status = ReceiverStatusDto::initial();
        status.initialized = self.initialized;
        status.storage_ready =
            self.initialized && self.storage_error.is_none() && self.vault_key.is_some();
        status.storage_error = self.storage_error.clone();
        status.connection_error = self.connection_error.clone();
        status.reconnecting = self.reconnecting();
        status.reconnect_attempt = self.reconnect_attempt;
        status.reconnect_error = self.reconnect_error.clone();
        status.active_peer_id = self.active_peer.clone();
        status.paired_devices = self.paired_devices.clone();
        status.selected_device = self.selected_device_dto();
        status.scan = self.scan_state();
        status.paired = self
            .active_peer
            .as_ref()
            .is_some_and(|peer| self.paired_devices.iter().any(|item| &item.peer_id == peer));
        status
    }

    fn reconnecting(&self) -> bool {
        self.next_reconnect_at.is_some()
            || self
                .pending_connect
                .as_ref()
                .is_some_and(|pending| matches!(pending.purpose, ConnectPurpose::Auto))
    }

    fn publish_status(&self, status: ReceiverStatusDto) {
        let mut guard = self
            .shared
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        *guard = status;
    }

    async fn refresh_status(&mut self, notify: bool, message: Option<String>) -> ReceiverStatusDto {
        let snapshot = match self.engine.as_mut() {
            Some(engine) => engine.snapshot().await.ok(),
            None => None,
        };
        if let Some(snapshot) = &snapshot {
            if let Some(call) = snapshot
                .active_call
                .as_ref()
                .filter(|call| call.state.as_str() == "ringing")
            {
                let caps = snapshot.capabilities.as_ref();
                if caps.is_some_and(|caps| caps.ring_presented && caps.control)
                    && call.control_offered != Some(false)
                    && !self.presented_rings.contains(&call.id)
                {
                    let call_id = call.id.clone();
                    let presented = match self.engine.as_mut() {
                        Some(engine) => engine.present_ring(&call_id).await.is_ok(),
                        None => false,
                    };
                    if presented {
                        self.presented_rings.insert(call_id);
                    }
                }
            }
        }
        let status = match snapshot {
            Some(snapshot) => {
                let mut status = status_from_snapshot(
                    &snapshot,
                    StatusOverlay {
                        selected_device: self.selected_device_dto(),
                        paired_devices: self.paired_devices.clone(),
                        scan: self.scan_state(),
                        reconnecting: self.reconnecting(),
                        reconnect_attempt: self.reconnect_attempt,
                        reconnect_error: self.reconnect_error.clone(),
                        connection_error: self.connection_error.clone(),
                    },
                );
                status.active_peer_id = self.active_peer.clone();
                status
            }
            None => self.offline_status(),
        };
        self.publish_status(status.clone());
        if notify {
            self.emit(ReceiverEventDto::status_changed(message));
        }
        status
    }

    fn require_engine_mut(&mut self) -> Result<&mut ReceiverEngine, ApiError> {
        if self.engine.is_none() {
            if let Some(error) = &self.storage_error {
                return Err(ApiError::new("storage_unavailable", error.clone()));
            }
            return Err(ApiError::new(
                "no_device",
                "Scan for an Android Sender and select it first.",
            ));
        }
        Ok(self.engine.as_mut().expect("checked engine"))
    }

    fn refresh_paired_devices(&mut self) {
        if let Ok(list) = self.config.pair_store.list() {
            self.paired_devices = list
                .into_iter()
                .map(|device| PairedDeviceDto {
                    peer_id: device.peer,
                    created_at_ms: device.created_at_ms,
                })
                .collect();
        }
    }

    fn save_settings(&self) {
        save_settings(&self.config.data_dir, &self.settings);
    }

    async fn build_engine(
        &self,
        peer_id: &str,
        key: &[u8; 32],
    ) -> Result<(ReceiverEngine, PathBuf), ApiError> {
        let data_dir = self.config.data_dir.clone();
        let peer_id_owned = peer_id.to_owned();
        let key = *key;
        let (vault, recordings_dir) = tokio::task::spawn_blocking(move || {
            let peers_dir = data_dir.join("peers");
            let recordings_dir = data_dir
                .join("recordings")
                .join(peer_file_name(&peer_id_owned));
            std::fs::create_dir_all(&peers_dir).map_err(|error| {
                ApiError::new(
                    "storage",
                    format!("Could not create the app data directory: {error}"),
                )
            })?;
            std::fs::create_dir_all(&recordings_dir).map_err(|error| {
                ApiError::new(
                    "storage",
                    format!("Could not create the recordings directory: {error}"),
                )
            })?;
            let db_path = peers_dir.join(format!("{}.db", peer_file_name(&peer_id_owned)));
            let vault = Vault::open_with_recordings(&db_path, &key, recordings_dir.clone())
                .map_err(ApiError::from)?;
            Ok::<_, ApiError>((vault, recordings_dir))
        })
        .await
        .map_err(|error| {
            ApiError::new(
                "storage",
                format!("Could not open the encrypted vault: {error}"),
            )
        })??;
        let adapter =
            ReceiverKeychainPairStore::new(self.config.pair_store.clone(), peer_id.to_owned());
        let engine = ReceiverEngine::spawn_async(
            ReceiverConfig {
                device_name: self.config.device_name.clone(),
                allow_loopback_lan: self.config.allow_loopback_lan,
            },
            vault,
            Box::new(adapter),
        )
        .await
        .map_err(ApiError::from)?;
        Ok((engine, recordings_dir))
    }

    async fn set_active_peer(&mut self, peer_id: String) -> Result<(), ApiError> {
        if self.active_peer.as_deref() == Some(peer_id.as_str()) && self.engine.is_some() {
            return Ok(());
        }
        let key = **self.vault_key.as_ref().ok_or_else(|| {
            ApiError::new(
                "storage_unavailable",
                self.storage_error
                    .clone()
                    .unwrap_or_else(|| "The encrypted vault is not ready.".to_owned()),
            )
        })?;
        // Build the new engine before tearing down the old one so a vault open
        // failure leaves the current connection intact.
        let (new_engine, recordings_dir) = self.build_engine(&peer_id, &key).await?;
        self.cancel_pending_connect("Connection attempt cancelled.");
        self.connect_generation = self.connect_generation.wrapping_add(1);
        if let Some(mut old) = self.engine.take() {
            let _ = old.disconnect().await;
        }
        self.engine = Some(new_engine);
        self.active_peer = Some(peer_id);
        self.recordings_dir = Some(recordings_dir);
        self.desired_connected = false;
        self.reconnect_attempt = 0;
        self.next_reconnect_at = None;
        self.reconnect_error = None;
        self.connection_error = None;
        self.presented_rings.clear();
        Ok(())
    }

    fn cancel_pending_connect(&mut self, message: &str) {
        self.connect_generation = self.connect_generation.wrapping_add(1);
        if let Some(pending) = self.pending_connect.take() {
            if let Some(reply) = pending.reply {
                let _ = reply.send(Err(ApiError::new("cancelled", message)));
            }
        }
    }

    async fn initialize(&mut self) {
        match self.initialize_inner().await {
            Ok(()) => {
                self.initialized = true;
                self.storage_error = None;
                let _ = self.refresh_status(false, None).await;
            }
            Err(error) => {
                self.initialized = true;
                self.storage_error = Some(error.message.clone());
                self.engine = None;
                self.vault_key = None;
                self.active_peer = None;
                self.recordings_dir = None;
                let _ = self.refresh_status(true, Some(error.message)).await;
            }
        }
    }

    async fn initialize_inner(&mut self) -> Result<(), ApiError> {
        let key = self
            .config
            .vault_key
            .load_or_create()
            .map_err(|message| ApiError::new("keychain_unavailable", message))?;
        let loaded_settings = load_settings(&self.config.data_dir);
        self.selected_device = loaded_settings.selected_device.clone();
        self.settings = loaded_settings;
        let paired = self
            .config
            .pair_store
            .list()
            .map_err(|error| ApiError::new("keychain_unavailable", error.to_string()))?;
        self.paired_devices = paired
            .iter()
            .map(|device| PairedDeviceDto {
                peer_id: device.peer.clone(),
                created_at_ms: device.created_at_ms,
            })
            .collect();
        self.vault_key = Some(key);
        let candidate =
            self.connected_peer_candidate(paired.iter().map(|item| item.peer.clone()).collect())?;
        if let Some(peer_id) = candidate {
            self.set_active_peer(peer_id).await?;
        }
        Ok(())
    }

    fn connected_peer_candidate(
        &self,
        paired_peers: Vec<String>,
    ) -> Result<Option<String>, ApiError> {
        if let Some(device) = &self.selected_device {
            let peer_id = device_peer_id(device);
            if paired_peers.iter().any(|peer| peer == &peer_id) {
                return Ok(Some(peer_id));
            }
        }
        if let Some(last) = &self.settings.last_peer_id {
            if paired_peers.iter().any(|peer| peer == last) {
                return Ok(Some(last.clone()));
            }
        }
        if let Some(first) = paired_peers.first() {
            return Ok(Some(first.clone()));
        }
        if let Some(device) = &self.selected_device {
            return Ok(Some(device_peer_id(device)));
        }
        Ok(None)
    }

    async fn after_initialize(&mut self) {
        if self.storage_error.is_some() {
            return;
        }
        let snapshot = match self.engine.as_mut() {
            Some(engine) => engine.snapshot().await.ok(),
            None => None,
        };
        if snapshot.as_ref().is_some_and(|snapshot| snapshot.paired)
            && self.selected_device.is_some()
        {
            self.desired_connected = true;
            self.reconnect_attempt = 0;
            self.reconnect_error = None;
            self.connection_error = None;
            self.next_reconnect_at = Some(Instant::now());
            let _ = self
                .refresh_status(true, Some("Reconnecting to the saved Sender…".to_owned()))
                .await;
        }
    }

    async fn drain_engine_events(&mut self) {
        let mut events = Vec::new();
        if let Some(engine) = self.engine.as_mut() {
            while let Some(event) = engine.try_next_event() {
                events.push(event);
            }
        }
        if events.is_empty() {
            return;
        }
        for event in events {
            self.handle_core_event(event).await;
        }
        let _ = self.refresh_status(false, None).await;
    }

    async fn handle_core_event(&mut self, event: ReceiverEvent) {
        let dto = event_dto(&event);
        match &event {
            ReceiverEvent::Connected { .. } => {
                self.reconnect_attempt = 0;
                self.next_reconnect_at = None;
                self.reconnect_error = None;
                self.connection_error = None;
                self.presented_rings.clear();
                self.refresh_paired_devices();
                if let Some(peer) = self.active_peer.clone() {
                    if self.settings.last_peer_id.as_deref() != Some(peer.as_str()) {
                        self.settings.last_peer_id = Some(peer);
                        self.save_settings();
                    }
                }
            }
            ReceiverEvent::Disconnected { reason } => {
                self.presented_rings.clear();
                if let Some(message) = &dto.message {
                    if !matches!(reason, ezcall_receiver::events::DisconnectReason::Local) {
                        self.connection_error = Some(message.clone());
                    }
                }
                match reason {
                    ezcall_receiver::events::DisconnectReason::Local => {}
                    ezcall_receiver::events::DisconnectReason::Unpaired => {
                        self.desired_connected = false;
                        self.next_reconnect_at = None;
                        self.reconnect_attempt = 0;
                        self.reconnect_error = None;
                        self.refresh_paired_devices();
                        if self.settings.last_peer_id == self.active_peer {
                            self.settings.last_peer_id = None;
                            self.save_settings();
                        }
                    }
                    _ => {
                        if self.desired_connected && self.can_auto_reconnect().await {
                            self.schedule_reconnect_attempt();
                        }
                    }
                }
            }
            ReceiverEvent::HandshakeFailed { detail } => {
                self.connection_error = Some(format!("Pairing handshake failed: {detail}"));
            }
            ReceiverEvent::PairingUpdated { .. } => {
                self.refresh_paired_devices();
                if let Some(peer) = self.active_peer.clone() {
                    if self.settings.last_peer_id.as_deref() != Some(peer.as_str()) {
                        self.settings.last_peer_id = Some(peer);
                        self.save_settings();
                    }
                }
            }
            ReceiverEvent::CallUpdated { call, .. } if call.state.as_str() == "ended" => {
                self.presented_rings.remove(&call.id);
            }
            ReceiverEvent::Unpaired { .. } => {
                self.desired_connected = false;
                self.next_reconnect_at = None;
                self.reconnect_attempt = 0;
                self.reconnect_error = None;
                self.refresh_paired_devices();
                if self.settings.last_peer_id == self.active_peer {
                    self.settings.last_peer_id = None;
                    self.save_settings();
                }
            }
            ReceiverEvent::PairingForgotten => {
                self.desired_connected = false;
                self.next_reconnect_at = None;
                self.reconnect_attempt = 0;
                self.reconnect_error = None;
                self.refresh_paired_devices();
                if self.settings.last_peer_id == self.active_peer {
                    self.settings.last_peer_id = None;
                    self.save_settings();
                }
            }
            _ => {}
        }
        self.emit(dto);
    }

    async fn can_auto_reconnect(&mut self) -> bool {
        if self.selected_device.is_none() || self.engine.is_none() {
            return false;
        }
        match self.engine.as_mut() {
            Some(engine) => engine
                .snapshot()
                .await
                .map(|snapshot| snapshot.paired)
                .unwrap_or(false),
            None => false,
        }
    }

    fn schedule_reconnect_attempt(&mut self) -> bool {
        let total = self.config.reconnect_delays.len();
        if total == 0 || self.reconnect_attempt as usize >= total {
            let detail = self
                .reconnect_error
                .clone()
                .or_else(|| self.connection_error.clone())
                .unwrap_or_else(|| "connection lost".to_owned());
            self.desired_connected = false;
            self.next_reconnect_at = None;
            self.connection_error = Some(format!(
                "Reconnect failed after {total} attempts: {detail}. Press Connect to retry."
            ));
            return false;
        }
        let delay = self.config.reconnect_delays[self.reconnect_attempt as usize];
        self.reconnect_attempt = self.reconnect_attempt.saturating_add(1);
        self.next_reconnect_at = Some(Instant::now() + delay);
        true
    }

    async fn on_tick(&mut self) {
        if let Some(due) = self.next_reconnect_at {
            if Instant::now() >= due {
                self.next_reconnect_at = None;
                self.start_auto_connect().await;
            }
        }
    }

    async fn start_auto_connect(&mut self) {
        if self.pending_connect.is_some() {
            return;
        }
        let Some(device) = self.selected_device.clone() else {
            return;
        };
        if self.engine.is_none() {
            return;
        }
        let disconnected = match self.engine.as_mut() {
            Some(engine) => engine
                .snapshot()
                .await
                .map(|snapshot| snapshot.connection == ConnectionState::Disconnected)
                .unwrap_or(false),
            None => false,
        };
        if !disconnected {
            return;
        }
        let generation = self.connect_generation.wrapping_add(1);
        self.connect_generation = generation;
        self.pending_connect = Some(PendingConnect {
            generation,
            purpose: ConnectPurpose::Auto,
            reply: None,
        });
        let backend = self.config.ble.clone();
        let ble_tx = self.ble_tx.clone();
        let timeout = self.config.connect_timeout;
        let _ = self.refresh_status(false, None).await;
        spawn_background(async move {
            let result = backend.connect(device, timeout).await;
            let _ = ble_tx.send(BleTaskResult::Connect { generation, result });
        });
    }

    async fn connection_failed(&mut self, purpose: ConnectPurpose, error: ApiError) {
        self.connection_error = Some(error.message.clone());
        match purpose {
            ConnectPurpose::Auto => {
                self.reconnect_error = Some(error.message);
                if self.desired_connected {
                    self.schedule_reconnect_attempt();
                }
                let message = self
                    .connection_error
                    .clone()
                    .or_else(|| self.reconnect_error.clone());
                let _ = self.refresh_status(true, message).await;
            }
            ConnectPurpose::Pair | ConnectPurpose::Manual => {
                self.desired_connected = false;
                self.next_reconnect_at = None;
                self.reconnect_error = None;
                let _ = self.refresh_status(true, Some(error.message)).await;
            }
        }
    }

    async fn handle_ble_result(&mut self, result: BleTaskResult) {
        match result {
            BleTaskResult::Scan { generation, result } => {
                if self.scan_active_generation == Some(generation) {
                    self.scan_active_generation = None;
                }
                if generation != self.scan_generation {
                    return;
                }
                self.scan_scanning = false;
                match result {
                    Ok(devices) => {
                        self.scan_devices = devices
                            .into_iter()
                            .filter_map(|device| normalize_device(device).ok())
                            .collect();
                        self.scan_error = None;
                    }
                    Err(error) => {
                        self.scan_devices.clear();
                        self.scan_error = Some(error.message);
                    }
                }
                let _ = self.refresh_status(true, None).await;
            }
            BleTaskResult::Connect { generation, result } => {
                // Only consume the pending attempt that this result belongs to;
                // a stale BLE task must never displace a newer pending connect.
                let matches_pending = self
                    .pending_connect
                    .as_ref()
                    .is_some_and(|pending| pending.generation == generation);
                let pending = if matches_pending {
                    self.pending_connect.take()
                } else {
                    None
                };
                let Some(pending) = pending else {
                    if let Ok(mut transport) = result {
                        let _ = transport.disconnect().await;
                    }
                    return;
                };
                if generation != self.connect_generation {
                    if let Ok(mut transport) = result {
                        let _ = transport.disconnect().await;
                    }
                    if let Some(reply) = pending.reply {
                        let _ = reply.send(Err(ApiError::new(
                            "cancelled",
                            "Connection attempt was superseded.",
                        )));
                    }
                    return;
                }
                match result {
                    Ok(mut transport) => {
                        let current = match self.engine.as_mut() {
                            Some(engine) => engine.snapshot().await.ok(),
                            None => None,
                        };
                        let Some(snapshot) = current else {
                            let _ = transport.disconnect().await;
                            let error = ApiError::new(
                                "storage_unavailable",
                                "The receiver vault is not ready.",
                            );
                            if let Some(reply) = pending.reply {
                                let _ = reply.send(Err(error.clone()));
                            }
                            self.connection_failed(pending.purpose, error).await;
                            return;
                        };
                        if snapshot.connection != ConnectionState::Disconnected {
                            let _ = transport.disconnect().await;
                            let error = ApiError::new(
                                "already_connected",
                                "A connection or handshake is already in progress.",
                            );
                            if let Some(reply) = pending.reply {
                                let _ = reply.send(Err(error.clone()));
                            }
                            self.connection_failed(pending.purpose, error).await;
                            return;
                        }
                        let connect_result = match self.engine.as_mut() {
                            Some(engine) => engine.connect(transport).await,
                            None => Err(ezcall_receiver::ReceiverError::ActorStopped),
                        };
                        match connect_result {
                            Ok(()) => {
                                self.connection_error = None;
                                self.desired_connected = true;
                                self.drain_engine_events().await;
                                let status = self.refresh_status(false, None).await;
                                if let Some(reply) = pending.reply {
                                    let _ = reply.send(Ok(status));
                                }
                                self.emit(ReceiverEventDto::status_changed(Some(
                                    "Bluetooth link opened. Completing the secure handshake…"
                                        .to_owned(),
                                )));
                            }
                            Err(error) => {
                                let error = ApiError::from(error);
                                if let Some(reply) = pending.reply {
                                    let _ = reply.send(Err(error.clone()));
                                }
                                self.connection_failed(pending.purpose, error).await;
                            }
                        }
                    }
                    Err(error) => {
                        if let Some(reply) = pending.reply {
                            let _ = reply.send(Err(error.clone()));
                        }
                        self.connection_failed(pending.purpose, error).await;
                    }
                }
            }
        }
    }

    async fn shutdown_cleanup(&mut self) {
        self.desired_connected = false;
        self.next_reconnect_at = None;
        self.cancel_pending_connect("Receiver is shutting down.");
        if let Some(mut engine) = self.engine.take() {
            let _ = engine.disconnect().await;
            // Drop the engine handle so the actor's command channel closes,
            // then drop the vault/database with it.
        }
        self.vault_key = None;
        self.recordings_dir = None;
        self.presented_rings.clear();
    }

    async fn handle_command(&mut self, command: ServiceCommand) -> bool {
        match command {
            ServiceCommand::Shutdown { reply } => {
                self.shutdown_cleanup().await;
                let _ = reply.send(());
                return false;
            }
            ServiceCommand::Refresh { reply } => {
                let status = self.refresh_status(false, None).await;
                let _ = reply.send(Ok(status));
            }
            ServiceCommand::RetryStorage { reply } => {
                if self.engine.is_some() && self.storage_error.is_none() {
                    let status = self.refresh_status(false, None).await;
                    let _ = reply.send(Ok(status));
                } else {
                    self.storage_error = None;
                    self.initialize().await;
                    if let Some(error) = self.storage_error.clone() {
                        let _ = self.refresh_status(false, None).await;
                        let _ = reply.send(Err(ApiError::new("storage_unavailable", error)));
                    } else {
                        self.after_initialize().await;
                        let status = self.refresh_status(false, None).await;
                        let _ = reply.send(Ok(status));
                    }
                }
            }
            ServiceCommand::ScanStart {
                timeout_seconds,
                reply,
            } => {
                if self.scan_active_generation.is_some() {
                    let _ = reply.send(Err(ApiError::new(
                        "busy",
                        "A Bluetooth scan is still finishing. Try again in a moment.",
                    )));
                } else {
                    let seconds = timeout_seconds
                        .unwrap_or(self.config.scan_timeout.as_secs().max(2))
                        .clamp(2, 15);
                    let timeout = Duration::from_secs(seconds);
                    self.scan_generation = self.scan_generation.wrapping_add(1);
                    let generation = self.scan_generation;
                    self.scan_active_generation = Some(generation);
                    self.scan_scanning = true;
                    self.scan_error = None;
                    self.scan_devices.clear();
                    let state = self.scan_state();
                    let _ = reply.send(Ok(state));
                    let backend = self.config.ble.clone();
                    let ble_tx = self.ble_tx.clone();
                    spawn_background(async move {
                        let result = backend.scan(timeout).await;
                        let _ = ble_tx.send(BleTaskResult::Scan { generation, result });
                    });
                    let _ = self
                        .refresh_status(true, Some("Scanning for EZcall Senders…".to_owned()))
                        .await;
                }
            }
            ServiceCommand::ScanStop { reply } => {
                self.scan_generation = self.scan_generation.wrapping_add(1);
                self.scan_scanning = false;
                let state = self.scan_state();
                let _ = reply.send(Ok(state));
                let _ = self
                    .refresh_status(true, Some("Bluetooth scan stopped.".to_owned()))
                    .await;
            }
            ServiceCommand::ScanList { reply } => {
                let _ = reply.send(Ok(self.scan_state()));
            }
            ServiceCommand::SelectDevice { device, reply } => {
                match self.select_device(device).await {
                    Ok(status) => {
                        let _ = reply.send(Ok(status));
                    }
                    Err(error) => {
                        let _ = reply.send(Err(error));
                    }
                }
            }
            ServiceCommand::Pair { payload, reply } => {
                self.handle_pair(payload, reply).await;
            }
            ServiceCommand::Connect { reply } => {
                self.handle_manual_connect(reply).await;
            }
            ServiceCommand::Disconnect { reply } => {
                self.desired_connected = false;
                self.next_reconnect_at = None;
                self.reconnect_attempt = 0;
                self.reconnect_error = None;
                self.connection_error = None;
                self.cancel_pending_connect("Connection attempt cancelled.");
                if let Some(engine) = self.engine.as_mut() {
                    let _ = engine.disconnect().await;
                }
                self.drain_engine_events().await;
                let status = self
                    .refresh_status(true, Some("Disconnected.".to_owned()))
                    .await;
                let _ = reply.send(Ok(status));
            }
            ServiceCommand::Forget { reply } => {
                self.desired_connected = false;
                self.next_reconnect_at = None;
                self.reconnect_attempt = 0;
                self.reconnect_error = None;
                self.cancel_pending_connect("Connection attempt cancelled.");
                let result = match self.engine.as_mut() {
                    Some(engine) => engine.forget_pairing().await.map_err(ApiError::from),
                    None => Err(ApiError::new(
                        "storage_unavailable",
                        self.storage_error
                            .clone()
                            .unwrap_or_else(|| "The receiver vault is not ready.".to_owned()),
                    )),
                };
                self.drain_engine_events().await;
                self.refresh_paired_devices();
                if result.is_ok() {
                    if let Some(device) = &self.selected_device {
                        let peer = device_peer_id(device);
                        if self.settings.last_peer_id.as_deref() == Some(peer.as_str()) {
                            self.settings.last_peer_id = None;
                            self.save_settings();
                        }
                    }
                }
                let status = self.refresh_status(true, None).await;
                let _ = reply.send(result.map(|()| status));
            }
            ServiceCommand::RequestSync { reply } => {
                let result = self.request_sync().await;
                let _ = reply.send(result);
            }
            ServiceCommand::Threads { query, reply } => {
                let result = self
                    .with_snapshot(|snapshot| threads_page(snapshot, &query))
                    .await;
                let _ = reply.send(result);
            }
            ServiceCommand::Messages { query, reply } => {
                let result = self
                    .with_snapshot(|snapshot| messages_page(snapshot, &query))
                    .await;
                let _ = reply.send(result);
            }
            ServiceCommand::Contacts { query, reply } => {
                let result = self
                    .with_snapshot(|snapshot| contacts_page(snapshot, &query))
                    .await;
                let _ = reply.send(result);
            }
            ServiceCommand::Calls { query, reply } => {
                let result = self
                    .with_snapshot(|snapshot| calls_page(snapshot, &query))
                    .await;
                let _ = reply.send(result);
            }
            ServiceCommand::SendSms {
                address,
                body,
                sim,
                reply,
            } => {
                let result = engine_action!(self, |engine| {
                    engine
                        .send_sms(&address, &body, sim)
                        .await
                        .map(|id| IdDto { id })
                        .map_err(ApiError::from)
                });
                let _ = reply.send(result);
            }
            ServiceCommand::MarkRead { ids, read, reply } => {
                let result = match validate_ids(&ids) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine
                            .mark_sms_read(&ids, read)
                            .await
                            .map(|applied| MarkReadDto { applied })
                            .map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::DeleteSms { ids, reply } => {
                let result = match validate_ids(&ids) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine.delete_sms(&ids).await.map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::Dial {
                address,
                sim,
                reply,
            } => {
                let result = engine_action!(self, |engine| {
                    engine
                        .dial(&address, sim)
                        .await
                        .map(|id| IdDto { id })
                        .map_err(ApiError::from)
                });
                let _ = reply.send(result);
            }
            ServiceCommand::AnswerCall { call_id, reply } => {
                let result = match validate_id(&call_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine.answer_call(&call_id).await.map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::EndCall { call_id, reply } => {
                let result = match validate_id(&call_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine.end_call(&call_id).await.map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::CallControl {
                call_id,
                action,
                reply,
            } => {
                let result = match validate_id(&call_id).and_then(|()| parse_call_action(&action)) {
                    Ok(action) => engine_action!(self, |engine| {
                        engine
                            .call_control(&call_id, action)
                            .await
                            .map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::Dtmf {
                call_id,
                digit,
                reply,
            } => {
                let result = match validate_id(&call_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine
                            .send_dtmf(&call_id, &digit)
                            .await
                            .map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::DeclineSms {
                call_id,
                body,
                reply,
            } => {
                let result = match validate_id(&call_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine
                            .decline_call_with_sms(&call_id, &body)
                            .await
                            .map(|id| IdDto { id })
                            .map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::PresentRing { call_id, reply } => {
                let result = match validate_id(&call_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine.present_ring(&call_id).await.map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::Recordings { reply } => {
                let result = self.recordings().await;
                let _ = reply.send(result);
            }
            ServiceCommand::RequestRecordings { reply } => {
                let result = engine_action!(self, |engine| {
                    engine
                        .request_recordings()
                        .await
                        .map(|id| IdDto { id })
                        .map_err(ApiError::from)
                });
                let _ = reply.send(result);
            }
            ServiceCommand::FetchRecording {
                recording_id,
                reply,
            } => {
                let result = match validate_recording_id(&recording_id) {
                    Ok(()) => engine_action!(self, |engine| {
                        engine
                            .fetch_recording(&recording_id)
                            .await
                            .map(|id| IdDto { id })
                            .map_err(ApiError::from)
                    }),
                    Err(error) => Err(error),
                };
                let _ = reply.send(result);
            }
            ServiceCommand::ReadRecording {
                recording_id,
                reply,
            } => {
                let result = self.read_recording(&recording_id).await;
                let _ = reply.send(result);
            }
        }
        true
    }

    async fn select_device(&mut self, device: DeviceInfo) -> Result<ReceiverStatusDto, ApiError> {
        let device = normalize_device(device)?;
        let peer_id = device_peer_id(&device);
        if self.vault_key.is_none() {
            return Err(ApiError::new(
                "storage_unavailable",
                self.storage_error
                    .clone()
                    .unwrap_or_else(|| "The receiver vault is not ready.".to_owned()),
            ));
        }
        self.set_active_peer(peer_id.clone()).await?;
        self.selected_device = Some(device.clone());
        self.settings.selected_device = Some(device);
        if self
            .paired_devices
            .iter()
            .any(|item| item.peer_id == peer_id)
        {
            self.settings.last_peer_id = Some(peer_id);
        }
        self.save_settings();
        let status = self
            .refresh_status(true, Some("Selected Sender device.".to_owned()))
            .await;
        Ok(status)
    }

    async fn handle_pair(
        &mut self,
        payload: String,
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    ) {
        let result = match self.prepare_pair(payload).await {
            Ok(device) => {
                let generation = self.connect_generation.wrapping_add(1);
                self.connect_generation = generation;
                self.pending_connect = Some(PendingConnect {
                    generation,
                    purpose: ConnectPurpose::Pair,
                    reply: Some(reply),
                });
                let backend = self.config.ble.clone();
                let ble_tx = self.ble_tx.clone();
                let timeout = self.config.connect_timeout;
                spawn_background(async move {
                    let result = backend.connect(device, timeout).await;
                    let _ = ble_tx.send(BleTaskResult::Connect { generation, result });
                });
                return;
            }
            Err(error) => Err(error),
        };
        let _ = reply.send(result);
    }

    async fn prepare_pair(&mut self, payload: String) -> Result<DeviceInfo, ApiError> {
        let qr = normalize_pairing_payload(&payload)?;
        let Some(device) = self.selected_device.clone() else {
            return Err(ApiError::new(
                "invalid_input",
                "Scan for and select an Android Sender before entering its pairing QR.",
            ));
        };
        let peer_id = device_peer_id(&device);
        if self.engine.is_none() || self.active_peer.as_deref() != Some(peer_id.as_str()) {
            self.set_active_peer(peer_id.clone()).await?;
        }
        self.cancel_pending_connect("Connection attempt cancelled.");
        let snapshot = match self.engine.as_mut() {
            Some(engine) => engine.snapshot().await.map_err(ApiError::from)?,
            None => {
                return Err(ApiError::new(
                    "storage_unavailable",
                    "The receiver vault is not ready.",
                ));
            }
        };
        if snapshot.paired {
            return Err(ApiError::new(
                "already_paired",
                "This device is already paired. Forget it first to pair again.",
            ));
        }
        if snapshot.connection != ConnectionState::Disconnected {
            return Err(ApiError::new(
                "busy",
                "Disconnect the current link before pairing again.",
            ));
        }
        self.engine
            .as_mut()
            .expect("engine checked")
            .pair_with_qr(&qr)
            .await
            .map_err(ApiError::from)?;
        self.desired_connected = true;
        self.reconnect_attempt = 0;
        self.reconnect_error = None;
        self.connection_error = None;
        self.settings.selected_device = Some(device.clone());
        self.settings.last_peer_id = Some(peer_id);
        self.save_settings();
        self.drain_engine_events().await;
        Ok(device)
    }

    async fn handle_manual_connect(
        &mut self,
        reply: oneshot::Sender<Result<ReceiverStatusDto, ApiError>>,
    ) {
        let result = match self.prepare_connect().await {
            Ok(device) => {
                let generation = self.connect_generation.wrapping_add(1);
                self.connect_generation = generation;
                self.pending_connect = Some(PendingConnect {
                    generation,
                    purpose: ConnectPurpose::Manual,
                    reply: Some(reply),
                });
                let backend = self.config.ble.clone();
                let ble_tx = self.ble_tx.clone();
                let timeout = self.config.connect_timeout;
                spawn_background(async move {
                    let result = backend.connect(device, timeout).await;
                    let _ = ble_tx.send(BleTaskResult::Connect { generation, result });
                });
                return;
            }
            Err(error) => Err(error),
        };
        let _ = reply.send(result);
    }

    async fn prepare_connect(&mut self) -> Result<DeviceInfo, ApiError> {
        if self.pending_connect.is_some() {
            return Err(ApiError::new(
                "busy",
                "A Bluetooth connection attempt is already in progress.",
            ));
        }
        let Some(device) = self.selected_device.clone() else {
            return Err(ApiError::new(
                "no_device",
                "Scan for and select an Android Sender first.",
            ));
        };
        let snapshot = match self.engine.as_mut() {
            Some(engine) => engine.snapshot().await.map_err(ApiError::from)?,
            None => {
                return Err(ApiError::new(
                    "storage_unavailable",
                    self.storage_error
                        .clone()
                        .unwrap_or_else(|| "The receiver vault is not ready.".to_owned()),
                ));
            }
        };
        if !snapshot.paired && !snapshot.pairing_pending {
            return Err(ApiError::new(
                "no_pairing",
                "Paste the Sender's pairing QR payload first.",
            ));
        }
        match snapshot.connection {
            ConnectionState::Connected => {
                return Err(ApiError::new(
                    "already_connected",
                    "Already connected to the Sender.",
                ));
            }
            ConnectionState::AwaitingHelloReply | ConnectionState::AwaitingSenderReady => {
                return Err(ApiError::new(
                    "busy",
                    "A secure handshake is already in progress.",
                ));
            }
            ConnectionState::Disconnected => {}
        }
        self.desired_connected = true;
        self.reconnect_attempt = 0;
        self.reconnect_error = None;
        self.connection_error = None;
        self.next_reconnect_at = None;
        Ok(device)
    }

    async fn after_action<T>(&mut self, result: Result<T, ApiError>) -> Result<T, ApiError> {
        self.drain_engine_events().await;
        let _ = self.refresh_status(false, None).await;
        result
    }

    async fn with_snapshot<T>(
        &mut self,
        build: impl FnOnce(&ezcall_receiver::core::ReceiverSnapshot) -> T,
    ) -> Result<T, ApiError> {
        let snapshot = match self.require_engine_mut() {
            Ok(engine) => engine.snapshot().await.map_err(ApiError::from)?,
            Err(error) => return Err(error),
        };
        Ok(build(&snapshot))
    }

    async fn request_sync(&mut self) -> Result<SyncRequestDto, ApiError> {
        let result = match self.require_engine_mut() {
            Ok(engine) => {
                let before = engine.snapshot().await.map_err(ApiError::from)?;
                if before.connection != ConnectionState::Connected {
                    Err(ApiError::new(
                        "not_connected",
                        "Connect to your Sender before syncing.",
                    ))
                } else if before.capabilities.is_none() {
                    Err(ApiError::new(
                        "busy",
                        "Waiting for the Sender to share its capabilities.",
                    ))
                } else {
                    let started = engine.request_sync().await.map_err(ApiError::from)?;
                    let after = engine.snapshot().await.map_err(ApiError::from)?;
                    Ok(SyncRequestDto {
                        started,
                        queued: !started && after.syncing,
                    })
                }
            }
            Err(error) => Err(error),
        };
        self.drain_engine_events().await;
        let _ = self.refresh_status(false, None).await;
        result
    }

    async fn recordings(&mut self) -> Result<RecordingsDto, ApiError> {
        let snapshot = match self.require_engine_mut() {
            Ok(engine) => engine.snapshot().await.map_err(ApiError::from)?,
            Err(error) => return Err(error),
        };
        let downloaded = |id: &str| {
            let (Some(dir), Some(key)) = (self.recordings_dir.as_ref(), self.vault_key.as_ref())
            else {
                return false;
            };
            RecordingStore::new(dir.clone(), **key).contains(id)
        };
        Ok(recordings_dto(&snapshot, downloaded))
    }

    async fn read_recording(&mut self, recording_id: &str) -> Result<Vec<u8>, ApiError> {
        validate_recording_id(recording_id)?;
        let store = {
            let (Some(dir), Some(key)) = (self.recordings_dir.as_ref(), self.vault_key.as_ref())
            else {
                return Err(ApiError::new(
                    "storage_unavailable",
                    "The recordings store is not ready.",
                ));
            };
            if self.engine.is_none() {
                return Err(self.require_engine_mut().err().unwrap_or_else(|| {
                    ApiError::new("storage_unavailable", "The vault is not ready.")
                }));
            }
            RecordingStore::new(dir.clone(), **key)
        };
        let recording_id_owned = recording_id.to_owned();
        tokio::task::spawn_blocking(move || {
            if !store.contains(&recording_id_owned) {
                return Err(ApiError::new(
                    "not_found",
                    "Download this recording before playing it.",
                ));
            }
            store.read(&recording_id_owned).map_err(ApiError::from)
        })
        .await
        .map_err(|error| {
            ApiError::new(
                "storage",
                format!("Could not read the stored recording: {error}"),
            )
        })?
    }
}

fn validate_text_id(value: &str, label: &str) -> Result<(), ApiError> {
    if value.is_empty() || value.len() > 128 || value.chars().any(char::is_control) {
        return Err(ApiError::new(
            "invalid_input",
            format!("Enter a valid {label}."),
        ));
    }
    Ok(())
}

fn validate_id(value: &str) -> Result<(), ApiError> {
    validate_text_id(value, "identifier")
}

fn validate_ids(ids: &[String]) -> Result<(), ApiError> {
    if ids.is_empty() || ids.len() > ezcall_receiver::model::MAX_MESSAGES {
        return Err(ApiError::new(
            "invalid_input",
            "Select at least one message and at most 5,000 messages.",
        ));
    }
    for id in ids {
        validate_text_id(id, "message identifier")?;
    }
    Ok(())
}

fn validate_recording_id(value: &str) -> Result<(), ApiError> {
    if !is_sha_or_uuid_recording_id(value) {
        return Err(ApiError::new(
            "invalid_input",
            "Enter a valid recording identifier.",
        ));
    }
    Ok(())
}

fn parse_call_action(action: &str) -> Result<CallControlAction, ApiError> {
    match action.trim() {
        "hold" => Ok(CallControlAction::Hold),
        "resume" => Ok(CallControlAction::Resume),
        "swap" => Ok(CallControlAction::Swap),
        "take" => Ok(CallControlAction::Take),
        "handset" => Ok(CallControlAction::Handset),
        _ => Err(ApiError::new(
            "invalid_input",
            "Choose a supported call control action.",
        )),
    }
}

fn normalize_pairing_payload(raw: &str) -> Result<String, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return Err(ApiError::new(
            "invalid_input",
            "Paste the pairing QR payload shown by the Android Sender.",
        ));
    }
    let candidate = if trimmed.starts_with(ezcall_protocol::pair::QR_PREFIX) {
        trimmed.to_owned()
    } else if trimmed.len() == 43
        && trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        format!("{}{trimmed}", ezcall_protocol::pair::QR_PREFIX)
    } else {
        return Err(ApiError::new(
            "invalid_input",
            "Paste the xcall:v1 QR payload or its 43-character pairing secret.",
        ));
    };
    if ezcall_protocol::pair::parse_qr(&candidate).is_none() {
        return Err(ApiError::new(
            "invalid_input",
            "That is not a valid EZcall v1 pairing QR payload.",
        ));
    }
    Ok(candidate)
}

/// Tauri-managed handle to the Receiver service.
#[derive(Clone)]
pub struct ReceiverHost {
    shared: Arc<Mutex<ReceiverStatusDto>>,
    commands: mpsc::UnboundedSender<ServiceCommand>,
}

impl ReceiverHost {
    pub fn start(config: ReceiverHostConfig) -> Self {
        let (commands, command_rx) = mpsc::unbounded_channel();
        let (ble_tx, ble_rx) = mpsc::unbounded_channel();
        let shared = Arc::new(Mutex::new(ReceiverStatusDto::initial()));
        let service = Service::new(config, shared.clone(), ble_tx);
        spawn_background(async move {
            let mut service = service;
            service.initialize().await;
            service.after_initialize().await;
            let mut command_rx = command_rx;
            let mut ble_rx = ble_rx;
            let mut ticker = tokio::time::interval(Duration::from_millis(100));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                service.drain_engine_events().await;
                tokio::select! {
                    command = command_rx.recv() => {
                        match command {
                            Some(command) => {
                                if !service.handle_command(command).await {
                                    break;
                                }
                            }
                            None => {
                                service.shutdown_cleanup().await;
                                break;
                            }
                        }
                    }
                    result = ble_rx.recv() => {
                        if let Some(result) = result {
                            service.handle_ble_result(result).await;
                        }
                    }
                    _ = ticker.tick() => {
                        service.on_tick().await;
                    }
                }
            }
        });
        Self { shared, commands }
    }

    pub fn cached_status(&self) -> ReceiverStatusDto {
        self.shared
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_else(|error| error.into_inner().clone())
    }

    async fn request_result<T>(
        &self,
        build: impl FnOnce(oneshot::Sender<Result<T, ApiError>>) -> ServiceCommand,
    ) -> Result<T, ApiError> {
        let (reply, receiver) = oneshot::channel();
        if self.commands.send(build(reply)).is_err() {
            return Err(ApiError::new(
                "actor_stopped",
                "The desktop Receiver service is not running.",
            ));
        }
        receiver.await.unwrap_or_else(|_| {
            Err(ApiError::new(
                "actor_stopped",
                "The desktop Receiver service stopped.",
            ))
        })
    }

    pub async fn refresh(&self) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Refresh { reply })
            .await
    }

    pub async fn retry_storage(&self) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::RetryStorage { reply })
            .await
    }

    pub async fn scan_start(&self, timeout_seconds: Option<u64>) -> Result<ScanStateDto, ApiError> {
        self.request_result(|reply| ServiceCommand::ScanStart {
            timeout_seconds,
            reply,
        })
        .await
    }

    pub async fn scan_stop(&self) -> Result<ScanStateDto, ApiError> {
        self.request_result(|reply| ServiceCommand::ScanStop { reply })
            .await
    }

    pub async fn scan_list(&self) -> Result<ScanStateDto, ApiError> {
        self.request_result(|reply| ServiceCommand::ScanList { reply })
            .await
    }

    pub async fn select_device(&self, device: DeviceInfo) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::SelectDevice { device, reply })
            .await
    }

    pub async fn pair(&self, payload: String) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Pair { payload, reply })
            .await
    }

    pub async fn connect(&self) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Connect { reply })
            .await
    }

    pub async fn disconnect(&self) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Disconnect { reply })
            .await
    }

    pub async fn forget(&self) -> Result<ReceiverStatusDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Forget { reply })
            .await
    }

    pub async fn request_sync(&self) -> Result<SyncRequestDto, ApiError> {
        self.request_result(|reply| ServiceCommand::RequestSync { reply })
            .await
    }

    pub async fn threads(&self, query: ThreadsQuery) -> Result<Page<ThreadDto>, ApiError> {
        self.request_result(|reply| ServiceCommand::Threads { query, reply })
            .await
    }

    pub async fn messages(&self, query: MessagesQuery) -> Result<Page<MessageDto>, ApiError> {
        self.request_result(|reply| ServiceCommand::Messages { query, reply })
            .await
    }

    pub async fn contacts(&self, query: ContactsQuery) -> Result<Page<ContactDto>, ApiError> {
        self.request_result(|reply| ServiceCommand::Contacts { query, reply })
            .await
    }

    pub async fn calls(&self, query: CallsQuery) -> Result<Page<CallDto>, ApiError> {
        self.request_result(|reply| ServiceCommand::Calls { query, reply })
            .await
    }

    pub async fn send_sms(
        &self,
        address: String,
        body: String,
        sim: Option<i64>,
    ) -> Result<IdDto, ApiError> {
        self.request_result(|reply| ServiceCommand::SendSms {
            address,
            body,
            sim,
            reply,
        })
        .await
    }

    pub async fn mark_read(&self, ids: Vec<String>, read: bool) -> Result<MarkReadDto, ApiError> {
        self.request_result(|reply| ServiceCommand::MarkRead { ids, read, reply })
            .await
    }

    pub async fn delete_sms(&self, ids: Vec<String>) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::DeleteSms { ids, reply })
            .await
    }

    pub async fn dial(&self, address: String, sim: Option<i64>) -> Result<IdDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Dial {
            address,
            sim,
            reply,
        })
        .await
    }

    pub async fn answer_call(&self, call_id: String) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::AnswerCall { call_id, reply })
            .await
    }

    pub async fn end_call(&self, call_id: String) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::EndCall { call_id, reply })
            .await
    }

    pub async fn call_control(&self, call_id: String, action: String) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::CallControl {
            call_id,
            action,
            reply,
        })
        .await
    }

    pub async fn send_dtmf(&self, call_id: String, digit: String) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::Dtmf {
            call_id,
            digit,
            reply,
        })
        .await
    }

    pub async fn decline_sms(&self, call_id: String, body: String) -> Result<IdDto, ApiError> {
        self.request_result(|reply| ServiceCommand::DeclineSms {
            call_id,
            body,
            reply,
        })
        .await
    }

    pub async fn present_ring(&self, call_id: String) -> Result<(), ApiError> {
        self.request_result(|reply| ServiceCommand::PresentRing { call_id, reply })
            .await
    }

    pub async fn recordings(&self) -> Result<RecordingsDto, ApiError> {
        self.request_result(|reply| ServiceCommand::Recordings { reply })
            .await
    }

    pub async fn request_recordings(&self) -> Result<IdDto, ApiError> {
        self.request_result(|reply| ServiceCommand::RequestRecordings { reply })
            .await
    }

    pub async fn fetch_recording(&self, recording_id: String) -> Result<IdDto, ApiError> {
        self.request_result(|reply| ServiceCommand::FetchRecording {
            recording_id,
            reply,
        })
        .await
    }

    pub async fn read_recording(&self, recording_id: String) -> Result<Vec<u8>, ApiError> {
        self.request_result(|reply| ServiceCommand::ReadRecording {
            recording_id,
            reply,
        })
        .await
    }

    pub async fn shutdown(&self) {
        let (reply, receiver) = oneshot::channel();
        if self
            .commands
            .send(ServiceCommand::Shutdown { reply })
            .is_ok()
        {
            let _ = receiver.await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::MemoryPairStore;
    use ezcall_protocol::pair::encode_qr;
    use ezcall_protocol::wire::{make_hello, Session};
    use ezcall_receiver::model::SmsLocal;
    use ezcall_receiver::transport::{mock_pair, MockConfig, MockPeer, MockTransport};
    use serde_json::Value;
    use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};

    const KEY: [u8; 32] = [0x42; 32];
    const SECRET: [u8; 32] = [0x11; 32];

    struct FixedKey;

    impl VaultKeyProvider for FixedKey {
        fn load_or_create(&self) -> Result<Zeroizing<[u8; 32]>, String> {
            Ok(Zeroizing::new(KEY))
        }
    }

    struct OfflineKey;

    impl VaultKeyProvider for OfflineKey {
        fn load_or_create(&self) -> Result<Zeroizing<[u8; 32]>, String> {
            Err("OS keychain unavailable: secret service is not running".to_owned())
        }
    }

    #[derive(Default)]
    struct RecordingEvents {
        events: Mutex<Vec<ReceiverEventDto>>,
    }

    impl RecordingEvents {
        fn kinds(&self) -> Vec<String> {
            self.events
                .lock()
                .unwrap()
                .iter()
                .map(|event| event.kind.clone())
                .collect()
        }
    }

    impl ReceiverEvents for RecordingEvents {
        fn emit(&self, payload: &ReceiverEventDto) {
            self.events.lock().unwrap().push(payload.clone());
        }
    }

    struct FakeBle {
        scan_devices: Arc<Mutex<Vec<DeviceInfo>>>,
        transports: Arc<Mutex<Vec<Box<dyn ReceiverTransport>>>>,
        connect_calls: Arc<AtomicUsize>,
        fail_connect: Arc<Mutex<Option<String>>>,
        scan_delay: Duration,
    }

    struct FakeBleParts {
        ble: Arc<FakeBle>,
        peers: Vec<MockPeer>,
        connect_calls: Arc<AtomicUsize>,
    }

    fn fake_ble(
        devices: Vec<DeviceInfo>,
        pairs: Vec<(MockTransport, MockPeer)>,
        scan_delay: Duration,
    ) -> FakeBleParts {
        let mut transports: Vec<Box<dyn ReceiverTransport>> = Vec::new();
        let mut peers = Vec::new();
        for (transport, peer) in pairs {
            transports.push(Box::new(transport));
            peers.push(peer);
        }
        let connect_calls = Arc::new(AtomicUsize::new(0));
        let ble = Arc::new(FakeBle {
            scan_devices: Arc::new(Mutex::new(devices)),
            transports: Arc::new(Mutex::new(transports)),
            connect_calls: connect_calls.clone(),
            fail_connect: Arc::new(Mutex::new(None)),
            scan_delay,
        });
        FakeBleParts {
            ble,
            peers,
            connect_calls,
        }
    }

    impl BleBackend for FakeBle {
        fn scan(&self, _timeout: Duration) -> BoxFuture<Result<Vec<DeviceInfo>, ApiError>> {
            let devices = self.scan_devices.lock().unwrap().clone();
            let delay = self.scan_delay;
            Box::pin(async move {
                if !delay.is_zero() {
                    tokio::time::sleep(delay).await;
                }
                Ok(devices)
            })
        }

        fn connect(
            &self,
            _device: DeviceInfo,
            _connect_timeout: Duration,
        ) -> BoxFuture<Result<Box<dyn ReceiverTransport>, ApiError>> {
            self.connect_calls.fetch_add(1, Ordering::SeqCst);
            let transports = self.transports.clone();
            let failure = self.fail_connect.clone();
            Box::pin(async move {
                if let Some(message) = failure.lock().unwrap().clone() {
                    return Err(ApiError::new("device_not_found", message));
                }
                let mut guard = transports.lock().unwrap();
                if guard.is_empty() {
                    return Err(ApiError::new("device_not_found", "no mock transport"));
                }
                Ok(guard.remove(0))
            })
        }
    }

    fn temp_dir(name: &str) -> PathBuf {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let id = NEXT.fetch_add(1, Ordering::SeqCst);
        let dir = std::env::temp_dir().join(format!(
            "ezcall-receiver-host-{name}-{}-{id}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn test_config(
        data_dir: PathBuf,
        pair_store: Arc<MemoryPairStore>,
        ble: Arc<dyn BleBackend>,
        events: Arc<RecordingEvents>,
        key: Arc<dyn VaultKeyProvider>,
    ) -> ReceiverHostConfig {
        ReceiverHostConfig {
            data_dir,
            device_name: "EZcall Desktop".to_owned(),
            pair_store,
            vault_key: key,
            ble,
            events,
            reconnect_delays: vec![Duration::from_millis(20), Duration::from_millis(40)],
            scan_timeout: Duration::from_secs(2),
            connect_timeout: Duration::from_secs(2),
            allow_loopback_lan: false,
        }
    }

    async fn wait_until<F, Fut>(mut predicate: F)
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = bool>,
    {
        for _ in 0..300 {
            if predicate().await {
                return;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("timed out waiting for condition");
    }

    async fn wait_status(
        host: &ReceiverHost,
        predicate: impl Fn(&ReceiverStatusDto) -> bool,
    ) -> ReceiverStatusDto {
        let mut last = host.cached_status();
        for _ in 0..300 {
            last = host
                .refresh()
                .await
                .unwrap_or_else(|_| host.cached_status());
            if predicate(&last) {
                return last;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        panic!("timed out waiting for status; last = {last:?}");
    }

    async fn recv_frame(peer: &mut MockPeer) -> Vec<u8> {
        tokio::time::timeout(Duration::from_secs(3), peer.recv_frame())
            .await
            .expect("timed out waiting for receiver frame")
            .expect("frame read error")
            .expect("receiver link closed")
    }

    async fn drive_handshake(peer: &mut MockPeer, psk: &[u8; 32]) -> Session {
        let hello = recv_frame(peer).await;
        let (reply, mut session) = make_hello(psk, &hello).unwrap();
        peer.send_frame_fragmented(&reply, 7).unwrap();
        let ready_body = recv_frame(peer).await;
        let ready: Value = serde_json::from_slice(&session.open(&ready_body).unwrap()).unwrap();
        assert_eq!(ready["type"], "ready");
        let sealed_ready = session.seal(br#"{"type":"ready"}"#).unwrap();
        peer.send_frame_fragmented(&sealed_ready, 11).unwrap();
        session
    }

    fn test_device() -> DeviceInfo {
        DeviceInfo {
            id: "dev-1".to_owned(),
            address: "AA:BB:CC:DD:EE:FF".to_owned(),
            name: Some("Pixel 9".to_owned()),
        }
    }

    #[test]
    fn pairing_payload_validation_accepts_prefix_or_raw_secret_without_leaking() {
        let full = encode_qr(&SECRET);
        assert_eq!(
            normalize_pairing_payload(&format!("  {full}\n")).unwrap(),
            full
        );
        let raw = &full[ezcall_protocol::pair::QR_PREFIX.len()..];
        assert_eq!(normalize_pairing_payload(raw).unwrap(), full);
        assert_eq!(
            normalize_pairing_payload("").unwrap_err().code,
            "invalid_input"
        );
        assert_eq!(
            normalize_pairing_payload("hello").unwrap_err().code,
            "invalid_input"
        );
        let bad = format!("xcall:v1:{}", "!".repeat(43));
        let error = normalize_pairing_payload(&bad).unwrap_err();
        assert_eq!(error.code, "invalid_input");
        assert!(!error.message.contains(&bad));
    }

    #[tokio::test]
    async fn storage_unavailable_is_readable_and_scan_still_works() {
        let dir = temp_dir("offline");
        let store = Arc::new(MemoryPairStore::new());
        let parts = fake_ble(vec![test_device()], Vec::new(), Duration::from_millis(10));
        let events = Arc::new(RecordingEvents::default());
        let host = ReceiverHost::start(test_config(
            dir.clone(),
            store,
            parts.ble.clone(),
            events,
            Arc::new(OfflineKey),
        ));
        let status = wait_status(&host, |status| status.initialized).await;
        assert!(!status.storage_ready);
        assert!(status
            .storage_error
            .as_ref()
            .unwrap()
            .contains("keychain unavailable"));
        let error = host.select_device(test_device()).await.unwrap_err();
        assert_eq!(error.code, "storage_unavailable");
        assert!(!error.message.is_empty());

        // Scanning does not require the vault and still reports devices.
        let scanning = host.scan_start(Some(2)).await.unwrap();
        assert!(scanning.scanning);
        wait_until(|| async {
            host.scan_list()
                .await
                .map(|state| !state.scanning && state.devices.len() == 1)
                .unwrap_or(false)
        })
        .await;
        host.shutdown().await;
        let _ = std::fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn scan_pair_handshake_auto_reconnect_and_forget() {
        let dir = temp_dir("pair");
        let store = Arc::new(MemoryPairStore::new());
        let device = test_device();
        let (t1, p1) = mock_pair(MockConfig {
            max_write_len: 20,
            receiver_keys_present: true,
        });
        let (t2, p2) = mock_pair(MockConfig {
            max_write_len: 20,
            receiver_keys_present: true,
        });
        let parts = fake_ble(
            vec![device.clone()],
            vec![(t1, p1), (t2, p2)],
            Duration::ZERO,
        );
        let mut peers = parts.peers.into_iter();
        let mut first_peer = peers.next().unwrap();
        let mut second_peer = peers.next().unwrap();
        let events = Arc::new(RecordingEvents::default());
        let host = ReceiverHost::start(test_config(
            dir.clone(),
            store.clone(),
            parts.ble.clone(),
            events.clone(),
            Arc::new(FixedKey),
        ));
        let status = wait_status(&host, |status| status.initialized && status.storage_ready).await;
        assert!(!status.paired);
        assert_eq!(status.connection, "disconnected");

        // Scan and select the Sender.
        host.scan_start(Some(2)).await.unwrap();
        wait_until(|| async {
            host.scan_list()
                .await
                .map(|state| !state.scanning && state.devices.len() == 1)
                .unwrap_or(false)
        })
        .await;
        let scan_state = host.scan_list().await.unwrap();
        let scanned = &scan_state.devices[0];
        let selected = host
            .select_device(DeviceInfo {
                id: scanned.id.clone(),
                address: scanned.address.clone(),
                name: scanned.name.clone(),
            })
            .await
            .unwrap();
        let peer_id = selected.selected_device.as_ref().unwrap().peer_id.clone();
        assert_eq!(peer_id, device_peer_id(&device));

        // Invalid payload is rejected before touching Bluetooth.
        let error = host.pair("not a payload".to_owned()).await.unwrap_err();
        assert_eq!(error.code, "invalid_input");
        assert_eq!(parts.connect_calls.load(Ordering::SeqCst), 0);

        let pair_host = host.clone();
        let payload = encode_qr(&SECRET);
        let pair_task = tokio::spawn(async move { pair_host.pair(payload).await });
        let pair_status = pair_task.await.unwrap().unwrap();
        assert!(pair_status.pairing_pending || pair_status.paired);
        let session = drive_handshake(&mut first_peer, &SECRET).await;
        let next1 = *session.rotation_key();
        let connected = wait_status(&host, |status| {
            status.paired && status.connection == "connected"
        })
        .await;
        assert_eq!(connected.reconnect_attempt, 0);
        let kinds = events.kinds();
        assert!(kinds.iter().any(|kind| kind == "connected"));
        assert!(kinds.iter().any(|kind| kind == "pairing_updated"));

        // Core persisted the initial secret and pending rotation key through
        // the keychain adapter, and isolated the vault files per peer.
        let stored = store.load(&peer_id).unwrap().unwrap();
        assert_eq!(stored.secret, SECRET);
        assert_eq!(stored.next, Some(next1));
        assert_eq!(store.list().unwrap().len(), 1);
        let peers_dir = dir.join("peers");
        assert!(std::fs::read_dir(&peers_dir).unwrap().next().is_some());
        assert!(dir.join("recordings").is_dir());

        // Empty paginated queries work over IPC-sized DTOs.
        let messages = host.messages(MessagesQuery::default()).await.unwrap();
        assert_eq!(messages.total, 0);
        // Unsupported action returns a typed error instead of panicking.
        let err = host
            .send_sms("+989121234567".to_owned(), "hello".to_owned(), None)
            .await
            .unwrap_err();
        assert!(matches!(
            err.code.as_str(),
            "unsupported" | "not_connected" | "busy"
        ));

        // Remote drop schedules a bounded reconnect attempt and rotates keys.
        first_peer.disconnect();
        let hello = recv_frame(&mut second_peer).await;
        let (reply, mut session2) = make_hello(&next1, &hello).unwrap();
        second_peer.send_frame_fragmented(&reply, 7).unwrap();
        let ready_body = recv_frame(&mut second_peer).await;
        let ready: Value = serde_json::from_slice(&session2.open(&ready_body).unwrap()).unwrap();
        assert_eq!(ready["type"], "ready");
        let sealed_ready = session2.seal(br#"{"type":"ready"}"#).unwrap();
        second_peer
            .send_frame_fragmented(&sealed_ready, 11)
            .unwrap();
        let reconnected = wait_status(&host, |status| {
            status.connection == "connected" && status.paired && status.reconnect_attempt == 0
        })
        .await;
        assert_eq!(reconnected.connection, "connected");
        assert!(parts.connect_calls.load(Ordering::SeqCst) >= 2);
        let rotated = store.load(&peer_id).unwrap().unwrap();
        assert_eq!(rotated.secret, next1);
        assert_eq!(rotated.next, Some(*session2.rotation_key()));
        let _ = session;

        // Forget clears the keychain record, vault data and settings.
        let forgotten = host.forget().await.unwrap();
        assert!(!forgotten.paired);
        assert!(forgotten.paired_devices.is_empty());
        assert!(store.is_empty());
        assert_eq!(forgotten.counts.messages, 0);
        assert!(events
            .kinds()
            .iter()
            .any(|kind| kind == "pairing_forgotten"));
        host.shutdown().await;
        let _ = std::fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn startup_auto_connects_saved_pairing() {
        let dir = temp_dir("startup");
        let store = Arc::new(MemoryPairStore::new());
        let device = test_device();
        let peer_id = device_peer_id(&device);
        store
            .save(
                &peer_id,
                &keychain::PairRecord::new(peer_id.clone(), SECRET, 1).unwrap(),
            )
            .unwrap();
        save_settings(
            &dir,
            &Settings {
                selected_device: Some(device.clone()),
                last_peer_id: Some(peer_id.clone()),
            },
        );
        let (transport, peer) = mock_pair(MockConfig {
            max_write_len: 20,
            receiver_keys_present: true,
        });
        let parts = fake_ble(vec![device], vec![(transport, peer)], Duration::ZERO);
        let mut peer = parts.peers.into_iter().next().unwrap();
        let events = Arc::new(RecordingEvents::default());
        let host = ReceiverHost::start(test_config(
            dir.clone(),
            store.clone(),
            parts.ble.clone(),
            events,
            Arc::new(FixedKey),
        ));
        let _status = wait_status(&host, |status| status.initialized && status.storage_ready).await;
        // Startup schedules an immediate auto-connect; handshake completes it.
        let _session = drive_handshake(&mut peer, &SECRET).await;
        let status = wait_status(&host, |status| {
            status.paired && status.connection == "connected"
        })
        .await;
        assert_eq!(status.selected_device.as_ref().unwrap().peer_id, peer_id);
        assert_eq!(parts.connect_calls.load(Ordering::SeqCst), 1);

        // Disconnect keeps the pairing; Connect requires a manual action.
        let disconnected = host.disconnect().await.unwrap();
        assert_eq!(disconnected.connection, "disconnected");
        assert!(disconnected.paired);
        assert!(!disconnected.reconnecting);
        assert_eq!(store.list().unwrap().len(), 1);
        host.shutdown().await;
        let _ = std::fs::remove_dir_all(dir);
    }

    #[tokio::test]
    async fn scan_stop_cancels_result_and_actions_require_connection() {
        let dir = temp_dir("scan-stop");
        let store = Arc::new(MemoryPairStore::new());
        let parts = fake_ble(vec![test_device()], Vec::new(), Duration::from_millis(80));
        let events = Arc::new(RecordingEvents::default());
        let host = ReceiverHost::start(test_config(
            dir.clone(),
            store,
            parts.ble.clone(),
            events,
            Arc::new(FixedKey),
        ));
        wait_status(&host, |status| status.initialized && status.storage_ready).await;
        assert_eq!(host.connect().await.unwrap_err().code, "no_device");
        assert!(host.scan_start(Some(2)).await.unwrap().scanning);
        let stopped = host.scan_stop().await.unwrap();
        assert!(!stopped.scanning);
        tokio::time::sleep(Duration::from_millis(150)).await;
        let state = host.scan_list().await.unwrap();
        assert!(!state.scanning);
        assert!(state.devices.is_empty());
        // A fresh scan works once the old one has finished.
        host.scan_start(Some(2)).await.unwrap();
        wait_until(|| async {
            host.scan_list()
                .await
                .map(|state| !state.scanning && state.devices.len() == 1)
                .unwrap_or(false)
        })
        .await;
        host.shutdown().await;
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn device_peer_id_caps_multibyte_ids_to_valid_keychain_length() {
        let device = DeviceInfo {
            id: "x".repeat(300),
            address: "é".repeat(100),
            name: None,
        };
        let peer = device_peer_id(&device);
        assert!(peer.len() <= 128, "peer id was {} bytes", peer.len());
        assert!(ezcall_protocol::pair::validate_peer_id(&peer));
        assert!(peer.starts_with("ble:"));
        let other = DeviceInfo {
            id: "x".repeat(300),
            address: "é".repeat(101),
            name: None,
        };
        assert_ne!(peer, device_peer_id(&other));
    }

    #[tokio::test]
    async fn stale_connect_result_does_not_drop_newer_pending_connect() {
        let dir = temp_dir("stale-connect");
        let store = Arc::new(MemoryPairStore::new());
        let parts = fake_ble(Vec::new(), Vec::new(), Duration::ZERO);
        let events = Arc::new(RecordingEvents::default());
        let config = test_config(
            dir.clone(),
            store,
            parts.ble.clone(),
            events,
            Arc::new(FixedKey),
        );
        let (ble_tx, _ble_rx) = mpsc::unbounded_channel();
        let shared = Arc::new(Mutex::new(ReceiverStatusDto::initial()));
        let mut service = Service::new(config, shared, ble_tx);
        let (reply, mut receiver) = oneshot::channel();
        service.pending_connect = Some(PendingConnect {
            generation: 2,
            purpose: ConnectPurpose::Manual,
            reply: Some(reply),
        });
        service.connect_generation = 2;
        let (transport, _peer) = mock_pair(MockConfig::default());
        service
            .handle_ble_result(BleTaskResult::Connect {
                generation: 1,
                result: Ok(Box::new(transport)),
            })
            .await;
        assert_eq!(
            service
                .pending_connect
                .as_ref()
                .map(|pending| pending.generation),
            Some(2)
        );
        assert!(receiver.try_recv().is_err());
        drop(service.pending_connect.take());
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn status_defaults_and_sms_local_helpers_are_available() {
        let _ = SmsLocal::default();
        let status = ReceiverStatusDto::initial();
        assert_eq!(status.connection, "disconnected");
        assert!(!status.initialized);
        assert!(!status.storage_ready);
    }
}
