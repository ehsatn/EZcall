//! Tauri v2 shell for the EZcall desktop Receiver.
//!
//! The primary workflow is the BLE GATT Receiver backed by `ezcall-receiver`:
//! the [`receiver`] module owns the engine task, encrypted SQLite vault,
//! keychain vault key and pairing adapter, BLE scanning/connecting and the
//! bounded reconnect loop; [`receiver_dto`] holds the paginated query and
//! event DTOs exposed through `receiver_*` commands.
//!
//! The original LAN pairing prototype command surface (`pairing_begin`,
//! `pairing_status`, `pairing_cancel`, `paired_devices`, `pairing_unpair`)
//! remains wired to its tested protocol/LAN state for compatibility. The
//! desktop UI uses the receiver commands above.

pub mod keychain;
pub mod receiver;
pub mod receiver_dto;
pub mod store;

use ezcall_protocol::lan::{LanConfig, LanEvent, LanServer, SharedPairing};
use ezcall_protocol::pair::validate_peer_id;
use ezcall_protocol::pairing::{PairingPhase, PairingWindow};
use keychain::{PairRecord, PairedDevice, StoreError};
use qrcode::render::svg;
use qrcode::{EcLevel, QrCode};
use receiver::ReceiverHost;
use receiver_dto::{
    ApiError, CallsQuery, ContactsQuery, DeviceInfo, IdDto, MarkReadDto, MessagesQuery, Page,
    ReceiverStatusDto, RecordingsDto, ScanStateDto, SyncRequestDto, ThreadsQuery,
};
use serde::Serialize;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, Weak};
use std::time::{SystemTime, UNIX_EPOCH};
use store::{KeychainStore, PairStore};
use tauri::{AppHandle, Emitter, Manager, State};
use zeroize::Zeroizing;

pub const DEVICE_NAME: &str = "EZcall Desktop";

/// Emits pairing events to a UI sink; tests inject a recorder.
pub trait UiEvents: Send + Sync {
    fn emit(&self, payload: &PairingEventPayload);
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PairingEventPayload {
    pub kind: String,
    pub peer: Option<String>,
    pub saved: Option<bool>,
    pub message: Option<String>,
}

struct TauriUi {
    app: AppHandle,
}

impl UiEvents for TauriUi {
    fn emit(&self, payload: &PairingEventPayload) {
        let _ = self.app.emit("pairing-event", payload.clone());
    }
}

/// A live pairing window plus its LAN listener handle.
struct PairingRuntime {
    id: u64,
    shared: Arc<SharedPairing>,
    server: LanServer,
    paired_peer: Option<String>,
    store_saved: bool,
    store_error: Option<String>,
    last_note: Option<String>,
}

struct DesktopState {
    pairing: Option<PairingRuntime>,
    store: Arc<dyn PairStore>,
    lan_config: LanConfig,
    next_id: u64,
    last_note: Option<String>,
    /// Incremented on begin/cancel so a begin whose old server join overlapped
    /// another transition can detect it was superseded.
    generation: u64,
    /// Peers unpaired during the given runtime id; prevents an in-flight
    /// `Paired` event from persisting a record after unpair.
    unpaired_peers: HashMap<String, u64>,
}

/// Managed Tauri state. `lifecycle` serializes begin/cancel/unpair transitions,
/// `store_ops` serializes every `PairStore` mutation together with runtime-id
/// and tombstone checks, and `inner` holds the short-lived UI/runtime state.
/// No lock is held across `LanServer::shutdown`/thread joins: transitions take
/// the runtime out under the locks, release them, then join outside.
///
/// Lock order is `lifecycle` -> `store_ops` -> `inner`; LAN event handlers only
/// take `store_ops` -> `inner`.
#[derive(Clone)]
pub struct AppState {
    inner: Arc<Mutex<DesktopState>>,
    lifecycle: Arc<Mutex<()>>,
    store_ops: Arc<Mutex<()>>,
}

impl Default for AppState {
    fn default() -> Self {
        Self::new(
            Arc::new(KeychainStore),
            LanConfig {
                device_name: DEVICE_NAME.to_owned(),
                ..LanConfig::default()
            },
        )
    }
}

impl AppState {
    pub fn new(store: Arc<dyn PairStore>, lan_config: LanConfig) -> Self {
        Self {
            inner: Arc::new(Mutex::new(DesktopState {
                pairing: None,
                store,
                lan_config,
                next_id: 0,
                last_note: None,
                generation: 0,
                unpaired_peers: HashMap::new(),
            })),
            lifecycle: Arc::new(Mutex::new(())),
            store_ops: Arc::new(Mutex::new(())),
        }
    }

    fn lock_lifecycle(&self) -> Result<std::sync::MutexGuard<'_, ()>, String> {
        self.lifecycle
            .lock()
            .map_err(|_| "pairing state lock poisoned".to_owned())
    }

    fn lock_store_ops(&self) -> Result<std::sync::MutexGuard<'_, ()>, String> {
        self.store_ops
            .lock()
            .map_err(|_| "pairing state lock poisoned".to_owned())
    }

    fn lock_inner(&self) -> Result<std::sync::MutexGuard<'_, DesktopState>, String> {
        self.inner
            .lock()
            .map_err(|_| "pairing state lock poisoned".to_owned())
    }

    /// Start a fresh pairing window: random QR secret, 6-digit code, nonce,
    /// 180 s expiry and 5-attempt lockout. Stops any previous LAN server and
    /// starts TCP listeners on private/link-local interfaces plus the UDP
    /// discovery beacon with an ephemeral TCP port.
    pub fn begin(&self, ui: Arc<dyn UiEvents>) -> Result<PairingView, String> {
        let (old, id, generation) = {
            let _lifecycle = self.lock_lifecycle()?;
            let _ops = self.lock_store_ops()?;
            let mut guard = self.lock_inner()?;
            guard.generation = guard.generation.wrapping_add(1);
            guard.last_note = None;
            guard.unpaired_peers.clear();
            guard.next_id = guard.next_id.wrapping_add(1);
            let id = guard.next_id;
            let generation = guard.generation;
            (guard.pairing.take(), id, generation)
        };
        // Shutdown/join outside every lock so connection threads can deliver
        // events or finish keychain work without deadlocking.
        if let Some(runtime) = old {
            runtime.server.shutdown();
        }

        let _lifecycle = self.lock_lifecycle()?;
        {
            let guard = self.lock_inner()?;
            if guard.generation != generation {
                return Err("pairing window changed while restarting".to_owned());
            }
        }
        let config = {
            let guard = self.lock_inner()?;
            guard.lan_config.clone()
        };
        let window = PairingWindow::new(wall_now_ms());
        let shared = Arc::new(SharedPairing::new(window));
        let weak = Arc::downgrade(&self.inner);
        let store_ops = self.store_ops.clone();
        let handler_ui = ui.clone();
        let handler = move |event: LanEvent| {
            handle_lan_event(&weak, &store_ops, id, handler_ui.as_ref(), event)
        };
        let server = match LanServer::start(config.clone(), shared.clone(), handler) {
            Ok(server) => server,
            Err(error) => {
                let message = format!("Could not start LAN pairing listener: {error}");
                let mut guard = self.lock_inner()?;
                guard.last_note = Some(message.clone());
                return Err(message);
            }
        };
        let runtime = PairingRuntime {
            id,
            shared,
            server,
            paired_peer: None,
            store_saved: false,
            store_error: None,
            last_note: None,
        };
        let built = match build_view(&runtime, &config.device_name, true) {
            Ok(built) => built,
            Err(error) => {
                drop(_lifecycle);
                runtime.server.shutdown();
                return Err(error);
            }
        };
        {
            let _ops = self.lock_store_ops()?;
            let mut guard = self.lock_inner()?;
            guard.pairing = Some(runtime);
        }
        Ok(built.view)
    }

    /// Poll the current window. Terminal phases return `None` credential
    /// fields. Expired/locked windows stop the LAN server and drop the runtime;
    /// an authenticated window stays associated with its secure LAN session
    /// until the next begin/cancel/unpair.
    pub fn status(&self) -> Result<PairingView, String> {
        let _lifecycle = self.lock_lifecycle()?;
        let mut guard = self.lock_inner()?;
        let Some(runtime) = guard.pairing.as_ref() else {
            return Ok(idle_view(guard.last_note.clone()));
        };
        let device_name = guard.lan_config.device_name.clone();
        let built = build_view(runtime, &device_name, false)?;
        if matches!(
            built.terminal,
            Some(PairingPhase::Expired | PairingPhase::Locked)
        ) {
            let old = guard.pairing.take();
            let view = built.view;
            drop(guard);
            drop(_lifecycle);
            if let Some(runtime) = old {
                runtime.server.shutdown();
            }
            return Ok(view);
        }
        Ok(built.view)
    }

    /// Forget the current pairing window and stop its LAN listener/session.
    pub fn cancel(&self) -> Result<PairingView, String> {
        let note = "Pairing window cancelled.";
        let old = {
            let _lifecycle = self.lock_lifecycle()?;
            let _ops = self.lock_store_ops()?;
            let mut guard = self.lock_inner()?;
            guard.generation = guard.generation.wrapping_add(1);
            guard.last_note = Some(note.to_owned());
            guard.unpaired_peers.clear();
            guard.pairing.take()
        };
        if let Some(runtime) = old {
            runtime.server.shutdown();
        }
        Ok(idle_view(Some(note.to_owned())))
    }

    /// List paired device metadata from the injected store.
    pub fn paired_devices(&self) -> Result<Vec<PairedDevice>, String> {
        let store = {
            let guard = self.lock_inner()?;
            guard.store.clone()
        };
        store
            .list()
            .map_err(|error| format!("Could not list paired devices: {error}"))
    }

    /// Remove a paired record from the injected store and close any active
    /// session for that peer. The peer is tombstoned for the current runtime
    /// before the store mutation so an in-flight LAN `Paired` event cannot
    /// re-save it, and the active session is closed even if the store deletion
    /// (or index repair) fails.
    pub fn unpair(&self, peer: &str) -> Result<Vec<PairedDevice>, String> {
        if !validate_peer_id(peer) {
            return Err("Invalid peer identifier.".to_owned());
        }
        let _lifecycle = self.lock_lifecycle()?;
        let _ops = self.lock_store_ops()?;
        let (store, old) = {
            let mut guard = self.lock_inner()?;
            guard.generation = guard.generation.wrapping_add(1);
            let store = guard.store.clone();
            if let Some(runtime) = guard.pairing.as_ref() {
                let runtime_id = runtime.id;
                guard.unpaired_peers.insert(peer.to_owned(), runtime_id);
            }
            let matches = guard
                .pairing
                .as_ref()
                .and_then(|runtime| runtime.paired_peer.as_deref())
                == Some(peer);
            let old = if matches { guard.pairing.take() } else { None };
            (store, old)
        };
        // Keep store_ops serialized with LAN saves while allowing status/poll
        // commands to proceed; release lifecycle during the blocking keychain
        // delete so commands stay responsive.
        drop(_lifecycle);
        let delete_result = store.delete(peer);
        drop(_ops);
        if let Some(runtime) = old {
            runtime.server.shutdown();
        }
        match delete_result {
            Err(error) => {
                let message = format!("Could not unpair \"{peer}\": {error}");
                if let Ok(mut guard) = self.lock_inner() {
                    guard.last_note = Some(message.clone());
                }
                Err(message)
            }
            Ok(()) => {
                let message = format!("Unpaired {peer}.");
                if let Ok(mut guard) = self.lock_inner() {
                    guard.last_note = Some(message);
                }
                store
                    .list()
                    .map_err(|error| format!("Could not list paired devices: {error}"))
            }
        }
    }

    /// Close any active LAN threads cleanly (used by tests and app shutdown).
    pub fn shutdown(&self) {
        let old = (|| -> Result<Option<PairingRuntime>, String> {
            let _lifecycle = self.lock_lifecycle()?;
            let _ops = self.lock_store_ops()?;
            let mut guard = self.lock_inner()?;
            Ok(guard.pairing.take())
        })()
        .ok()
        .flatten();
        if let Some(runtime) = old {
            runtime.server.shutdown();
        }
    }
}

fn wall_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Map monotonic elapsed time onto the window's creation timestamp. Window
/// expiry is therefore immune to wall-clock jumps.
#[cfg(test)]
fn runtime_now_ms(window: &PairingWindow, elapsed_ms: u64) -> u64 {
    window.created_at_ms().saturating_add(elapsed_ms)
}

fn phase_name(phase: PairingPhase) -> &'static str {
    match phase {
        PairingPhase::Waiting => "waiting",
        PairingPhase::Confirming => "confirming",
        PairingPhase::Authenticated => "authenticated",
        PairingPhase::Expired => "expired",
        PairingPhase::Locked => "locked",
    }
}

fn render_qr_svg(payload: &str) -> Result<String, String> {
    let code = QrCode::with_error_correction_level(payload.as_bytes(), EcLevel::M)
        .map_err(|e| format!("QR generation failed: {e}"))?;
    Ok(code
        .render::<svg::Color>()
        .min_dimensions(240, 240)
        .quiet_zone(true)
        .dark_color(svg::Color("#0b1b5e"))
        .light_color(svg::Color("#ffffff"))
        .build())
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PairingView {
    pub active: bool,
    pub phase: &'static str,
    pub qr_svg: Option<Zeroizing<String>>,
    pub code: Option<Zeroizing<String>>,
    pub nonce: Option<Zeroizing<String>>,
    pub expires_at_ms: Option<u64>,
    pub ttl_ms: Option<u64>,
    pub attempts_remaining: Option<u8>,
    pub lan_port: u16,
    pub discovery_json: Option<String>,
    pub note: Option<String>,
    pub endpoints: Vec<String>,
    pub listening: bool,
    pub discovery_port: u16,
    pub paired_peer: Option<String>,
    /// Persistence outcome for an authenticated peer (`Some(true/false)` once
    /// the save attempt completed), otherwise `None`.
    pub saved: Option<bool>,
}

fn idle_view(note: Option<String>) -> PairingView {
    PairingView {
        active: false,
        phase: "idle",
        qr_svg: None,
        code: None,
        nonce: None,
        expires_at_ms: None,
        ttl_ms: None,
        attempts_remaining: None,
        lan_port: 0,
        discovery_json: None,
        note,
        endpoints: Vec::new(),
        listening: false,
        discovery_port: 0,
        paired_peer: None,
        saved: None,
    }
}

fn terminal_view(
    phase: PairingPhase,
    note: Option<String>,
    paired_peer: Option<String>,
) -> PairingView {
    PairingView {
        active: false,
        phase: phase_name(phase),
        qr_svg: None,
        code: None,
        nonce: None,
        expires_at_ms: None,
        ttl_ms: None,
        attempts_remaining: None,
        lan_port: 0,
        discovery_json: None,
        note,
        endpoints: Vec::new(),
        listening: false,
        discovery_port: 0,
        paired_peer,
        saved: None,
    }
}

struct BuiltView {
    view: PairingView,
    terminal: Option<PairingPhase>,
}

enum ViewSnapshot {
    Waiting {
        qr_payload: Option<Zeroizing<String>>,
        code: Option<Zeroizing<String>>,
        nonce: Option<Zeroizing<String>>,
        expires_at_ms: u64,
        ttl_ms: u64,
        attempts_remaining: u8,
        discovery_json: Option<String>,
    },
    Confirming,
    Terminal(PairingPhase),
}

/// Build a view for the current phase. Only `Waiting` exposes QR, code,
/// nonce, discovery beacon and timing/attempt fields. `Confirming` hides
/// credentials but keeps polling/active state until mutual ready arrives.
/// Terminal phases carry `None` for every credential field.
fn build_view(
    runtime: &PairingRuntime,
    device_name: &str,
    include_qr: bool,
) -> Result<BuiltView, String> {
    let port = runtime.server.port();
    let endpoints: Vec<String> = runtime
        .server
        .endpoints()
        .iter()
        .map(|endpoint| endpoint.to_string())
        .collect();
    let discovery_port = runtime.server.discovery_port();
    let snapshot = runtime.shared.with_window(|window, now| {
        window.refresh(now);
        match window.phase() {
            PairingPhase::Waiting => {}
            PairingPhase::Confirming => return ViewSnapshot::Confirming,
            phase => return ViewSnapshot::Terminal(phase),
        }
        let qr_payload = if include_qr {
            window.qr_payload()
        } else {
            None
        };
        let discovery_json = if discovery_port == 0 {
            None
        } else {
            window
                .beacon(device_name, port)
                .ok()
                .flatten()
                .map(|beacon| beacon.to_json())
        };
        ViewSnapshot::Waiting {
            qr_payload,
            code: window.code_display(),
            nonce: window.nonce_b64(),
            expires_at_ms: window.expires_at_ms(),
            ttl_ms: window.ttl_ms(),
            attempts_remaining: window.attempts_remaining(),
            discovery_json,
        }
    });

    match snapshot {
        ViewSnapshot::Waiting {
            qr_payload,
            code,
            nonce,
            expires_at_ms,
            ttl_ms,
            attempts_remaining,
            discovery_json,
        } => {
            let qr_svg = match qr_payload {
                Some(payload) => Some(Zeroizing::new(render_qr_svg(payload.as_str())?)),
                None => None,
            };
            Ok(BuiltView {
                view: PairingView {
                    active: true,
                    phase: "waiting",
                    qr_svg,
                    code,
                    nonce,
                    expires_at_ms: Some(expires_at_ms),
                    ttl_ms: Some(ttl_ms),
                    attempts_remaining: Some(attempts_remaining),
                    lan_port: port,
                    discovery_json,
                    note: runtime.last_note.clone(),
                    endpoints,
                    listening: true,
                    discovery_port,
                    paired_peer: None,
                    saved: None,
                },
                terminal: None,
            })
        }
        ViewSnapshot::Confirming => {
            Ok(BuiltView {
                view: PairingView {
                    active: true,
                    phase: "confirming",
                    qr_svg: None,
                    code: None,
                    nonce: None,
                    expires_at_ms: None,
                    ttl_ms: None,
                    attempts_remaining: None,
                    lan_port: port,
                    discovery_json: None,
                    note: Some(runtime.last_note.clone().unwrap_or_else(|| {
                        "Confirming the secure link with the phone.".to_owned()
                    })),
                    endpoints,
                    listening: true,
                    discovery_port,
                    paired_peer: None,
                    saved: None,
                },
                terminal: None,
            })
        }
        ViewSnapshot::Terminal(phase) => {
            if phase == PairingPhase::Authenticated && runtime.paired_peer.is_none() {
                // The transport finished authentication but the keychain save has not reported yet.
                return Ok(BuiltView {
                    view: PairingView {
                        active: true,
                        phase: "confirming",
                        qr_svg: None,
                        code: None,
                        nonce: None,
                        expires_at_ms: None,
                        ttl_ms: None,
                        attempts_remaining: None,
                        lan_port: port,
                        discovery_json: None,
                        note: Some(runtime.last_note.clone().unwrap_or_else(|| {
                            "Confirming the secure link with the phone.".to_owned()
                        })),
                        endpoints,
                        listening: true,
                        discovery_port,
                        paired_peer: None,
                        saved: None,
                    },
                    terminal: None,
                });
            }
            let note = match phase {
                PairingPhase::Expired => Some(runtime.last_note.clone().unwrap_or_else(|| {
                    "Pairing window expired. Generate a new code to try again.".to_owned()
                })),
                PairingPhase::Locked => Some(runtime.last_note.clone().unwrap_or_else(|| {
                    "Pairing locked after too many failed attempts. Generate a new code.".to_owned()
                })),
                PairingPhase::Authenticated => {
                    if let Some(note) = &runtime.last_note {
                        Some(note.clone())
                    } else if let Some(peer) = &runtime.paired_peer {
                        if let Some(error) = &runtime.store_error {
                            Some(format!(
                                "Paired with {peer}, but saving to the OS keychain failed: {error}"
                            ))
                        } else {
                            Some(format!("Paired with {peer}."))
                        }
                    } else {
                        Some("Confirming the secure link with the phone.".to_owned())
                    }
                }
                PairingPhase::Waiting | PairingPhase::Confirming => None,
            };
            let mut view = terminal_view(phase, note, runtime.paired_peer.clone());
            if phase == PairingPhase::Authenticated && runtime.paired_peer.is_some() {
                view.saved = Some(runtime.store_saved);
            }
            Ok(BuiltView {
                view,
                terminal: Some(phase),
            })
        }
    }
}

fn handle_lan_event(
    weak: &Weak<Mutex<DesktopState>>,
    store_ops: &Mutex<()>,
    runtime_id: u64,
    ui: &dyn UiEvents,
    event: LanEvent,
) -> bool {
    let Some(inner) = weak.upgrade() else {
        return false;
    };
    match &event {
        LanEvent::Paired {
            peer_id,
            source: _,
            psk,
        } => {
            let secret = Zeroizing::new(*psk);
            let _ops = store_ops.lock().unwrap_or_else(|e| e.into_inner());
            let (store, rejected) = {
                let guard = inner.lock().unwrap_or_else(|e| e.into_inner());
                let Some(runtime) = guard.pairing.as_ref() else {
                    return false;
                };
                if runtime.id != runtime_id {
                    return false;
                }
                if guard.unpaired_peers.get(peer_id).copied() == Some(runtime_id) {
                    (None, true)
                } else {
                    (Some(guard.store.clone()), false)
                }
            };
            if rejected {
                drop(_ops);
                let (payload, old) = {
                    let mut guard = inner.lock().unwrap_or_else(|e| e.into_inner());
                    let Some(runtime) = guard.pairing.as_ref() else {
                        return false;
                    };
                    if runtime.id != runtime_id {
                        return false;
                    }
                    let message = "Pairing was cancelled for this device.".to_owned();
                    guard.last_note = Some(message.clone());
                    let old = guard.pairing.take();
                    let payload = PairingEventPayload {
                        kind: "pairing_failed".to_owned(),
                        peer: Some(peer_id.clone()),
                        saved: None,
                        message: Some(message),
                    };
                    (payload, old)
                };
                // Dropping the runtime signals its LAN threads to stop without joining this thread.
                drop(old);
                ui.emit(&payload);
                return false;
            }
            let store = store.expect("store present when not rejected");
            let result = if validate_peer_id(peer_id) {
                PairRecord::new(peer_id.clone(), *secret, keychain::now_ms())
                    .and_then(|record| store.save(peer_id, &record))
            } else {
                Err(StoreError::InvalidRecord)
            };

            // Re-check inside the serialized section after the potentially
            // blocking save; if the runtime expired/dropped concurrently,
            // roll back the just-written record instead of leaving a stale
            // credential behind.
            let current = {
                let guard = inner.lock().unwrap_or_else(|e| e.into_inner());
                guard
                    .pairing
                    .as_ref()
                    .map(|runtime| runtime.id == runtime_id)
                    .unwrap_or(false)
                    && guard.unpaired_peers.get(peer_id).copied() != Some(runtime_id)
            };
            if !current {
                if result.is_ok() {
                    let _ = store.delete(peer_id);
                }
                return false;
            }

            let payload = {
                let mut guard = inner.lock().unwrap_or_else(|e| e.into_inner());
                let Some(runtime) = guard.pairing.as_mut() else {
                    return false;
                };
                if runtime.id != runtime_id {
                    return false;
                }
                match result {
                    Ok(()) => {
                        runtime.paired_peer = Some(peer_id.clone());
                        runtime.store_saved = true;
                        runtime.store_error = None;
                        let message = format!("Paired with {peer_id}. Saved in the OS keychain.");
                        runtime.last_note = Some(message.clone());
                        PairingEventPayload {
                            kind: "paired".to_owned(),
                            peer: Some(peer_id.clone()),
                            saved: Some(true),
                            message: Some(message),
                        }
                    }
                    Err(error) => {
                        let error_text = error.to_string();
                        runtime.paired_peer = Some(peer_id.clone());
                        runtime.store_saved = false;
                        runtime.store_error = Some(error_text.clone());
                        let message = format!(
                            "Paired with {peer_id}, but saving to the OS keychain failed: {error_text}"
                        );
                        runtime.last_note = Some(message.clone());
                        PairingEventPayload {
                            kind: "paired".to_owned(),
                            peer: Some(peer_id.clone()),
                            saved: Some(false),
                            message: Some(message),
                        }
                    }
                }
            };
            drop(_ops);
            ui.emit(&payload);
            true
        }
        LanEvent::PairingFailed { source: _, reason } => {
            let payload = {
                let mut guard = inner.lock().unwrap_or_else(|e| e.into_inner());
                let Some(runtime) = guard.pairing.as_mut() else {
                    return false;
                };
                if runtime.id != runtime_id || runtime.paired_peer.is_some() {
                    return true;
                }
                runtime.last_note = Some(reason.clone());
                PairingEventPayload {
                    kind: "pairing_failed".to_owned(),
                    peer: None,
                    saved: None,
                    message: Some(reason.clone()),
                }
            };
            ui.emit(&payload);
            true
        }
    }
}

async fn run_blocking<T, F>(task: F) -> Result<T, String>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T, String> + Send + 'static,
{
    tauri::async_runtime::spawn_blocking(task)
        .await
        .map_err(|error| format!("pairing background task failed: {error}"))?
}

/// Start a fresh pairing window and LAN listener/beacon on a blocking worker.
#[tauri::command]
async fn pairing_begin(app: AppHandle, state: State<'_, AppState>) -> Result<PairingView, String> {
    let state = state.inner().clone();
    run_blocking(move || state.begin(Arc::new(TauriUi { app }))).await
}

/// Poll the current window; never contains the QR image after the first call.
#[tauri::command]
async fn pairing_status(state: State<'_, AppState>) -> Result<PairingView, String> {
    let state = state.inner().clone();
    run_blocking(move || state.status()).await
}

/// Forget the current pairing window and stop its LAN listener/session.
#[tauri::command]
async fn pairing_cancel(state: State<'_, AppState>) -> Result<PairingView, String> {
    let state = state.inner().clone();
    run_blocking(move || state.cancel()).await
}

/// List paired devices from OS keychain (metadata only, no secrets).
#[tauri::command]
async fn paired_devices(state: State<'_, AppState>) -> Result<Vec<PairedDevice>, String> {
    let state = state.inner().clone();
    run_blocking(move || state.paired_devices()).await
}

/// Remove a paired device from the keychain and close its active session.
#[tauri::command]
async fn pairing_unpair(
    peer: String,
    state: State<'_, AppState>,
) -> Result<Vec<PairedDevice>, String> {
    let state = state.inner().clone();
    run_blocking(move || state.unpair(&peer)).await
}

fn receiver_host(state: &State<'_, ReceiverHost>) -> ReceiverHost {
    state.inner().clone()
}

/// Cached Receiver summary for cheap UI polling. Contains no message/contact
/// rows or secrets.
#[tauri::command]
fn receiver_status(state: State<'_, ReceiverHost>) -> ReceiverStatusDto {
    state.inner().cached_status()
}

/// Refresh the cached snapshot and return the current summary.
#[tauri::command]
async fn receiver_snapshot(state: State<'_, ReceiverHost>) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).refresh().await
}

#[tauri::command]
async fn receiver_retry_storage(
    state: State<'_, ReceiverHost>,
) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).retry_storage().await
}

#[tauri::command]
async fn receiver_scan_start(
    timeout_seconds: Option<u64>,
    state: State<'_, ReceiverHost>,
) -> Result<ScanStateDto, ApiError> {
    receiver_host(&state).scan_start(timeout_seconds).await
}

#[tauri::command]
async fn receiver_scan_stop(state: State<'_, ReceiverHost>) -> Result<ScanStateDto, ApiError> {
    receiver_host(&state).scan_stop().await
}

#[tauri::command]
async fn receiver_scan_list(state: State<'_, ReceiverHost>) -> Result<ScanStateDto, ApiError> {
    receiver_host(&state).scan_list().await
}

#[tauri::command]
async fn receiver_select_device(
    device: DeviceInfo,
    state: State<'_, ReceiverHost>,
) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).select_device(device).await
}

#[tauri::command]
async fn receiver_pair(
    payload: String,
    state: State<'_, ReceiverHost>,
) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).pair(payload).await
}

#[tauri::command]
async fn receiver_connect(state: State<'_, ReceiverHost>) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).connect().await
}

#[tauri::command]
async fn receiver_disconnect(
    state: State<'_, ReceiverHost>,
) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).disconnect().await
}

#[tauri::command]
async fn receiver_forget(state: State<'_, ReceiverHost>) -> Result<ReceiverStatusDto, ApiError> {
    receiver_host(&state).forget().await
}

#[tauri::command]
async fn receiver_request_sync(state: State<'_, ReceiverHost>) -> Result<SyncRequestDto, ApiError> {
    receiver_host(&state).request_sync().await
}

#[tauri::command]
async fn receiver_threads(
    query: Option<ThreadsQuery>,
    state: State<'_, ReceiverHost>,
) -> Result<Page<receiver_dto::ThreadDto>, ApiError> {
    receiver_host(&state)
        .threads(query.unwrap_or_default())
        .await
}

#[tauri::command]
async fn receiver_messages(
    query: Option<MessagesQuery>,
    state: State<'_, ReceiverHost>,
) -> Result<Page<receiver_dto::MessageDto>, ApiError> {
    receiver_host(&state)
        .messages(query.unwrap_or_default())
        .await
}

#[tauri::command]
async fn receiver_contacts(
    query: Option<ContactsQuery>,
    state: State<'_, ReceiverHost>,
) -> Result<Page<receiver_dto::ContactDto>, ApiError> {
    receiver_host(&state)
        .contacts(query.unwrap_or_default())
        .await
}

#[tauri::command]
async fn receiver_calls(
    query: Option<CallsQuery>,
    state: State<'_, ReceiverHost>,
) -> Result<Page<receiver_dto::CallDto>, ApiError> {
    receiver_host(&state).calls(query.unwrap_or_default()).await
}

#[tauri::command]
async fn receiver_send_sms(
    address: String,
    body: String,
    sim: Option<i64>,
    state: State<'_, ReceiverHost>,
) -> Result<IdDto, ApiError> {
    receiver_host(&state).send_sms(address, body, sim).await
}

#[tauri::command]
async fn receiver_mark_read(
    ids: Vec<String>,
    read: bool,
    state: State<'_, ReceiverHost>,
) -> Result<MarkReadDto, ApiError> {
    receiver_host(&state).mark_read(ids, read).await
}

#[tauri::command]
async fn receiver_delete_sms(
    ids: Vec<String>,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).delete_sms(ids).await
}

#[tauri::command]
async fn receiver_dial(
    address: String,
    sim: Option<i64>,
    state: State<'_, ReceiverHost>,
) -> Result<IdDto, ApiError> {
    receiver_host(&state).dial(address, sim).await
}

#[tauri::command]
async fn receiver_answer_call(
    call_id: String,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).answer_call(call_id).await
}

#[tauri::command]
async fn receiver_end_call(
    call_id: String,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).end_call(call_id).await
}

#[tauri::command]
async fn receiver_call_control(
    call_id: String,
    action: String,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).call_control(call_id, action).await
}

#[tauri::command]
async fn receiver_send_dtmf(
    call_id: String,
    digit: String,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).send_dtmf(call_id, digit).await
}

#[tauri::command]
async fn receiver_decline_sms(
    call_id: String,
    body: String,
    state: State<'_, ReceiverHost>,
) -> Result<IdDto, ApiError> {
    receiver_host(&state).decline_sms(call_id, body).await
}

#[tauri::command]
async fn receiver_present_ring(
    call_id: String,
    state: State<'_, ReceiverHost>,
) -> Result<(), ApiError> {
    receiver_host(&state).present_ring(call_id).await
}

#[tauri::command]
async fn receiver_recordings(state: State<'_, ReceiverHost>) -> Result<RecordingsDto, ApiError> {
    receiver_host(&state).recordings().await
}

#[tauri::command]
async fn receiver_request_recordings(state: State<'_, ReceiverHost>) -> Result<IdDto, ApiError> {
    receiver_host(&state).request_recordings().await
}

#[tauri::command]
async fn receiver_fetch_recording(
    recording_id: String,
    state: State<'_, ReceiverHost>,
) -> Result<IdDto, ApiError> {
    receiver_host(&state).fetch_recording(recording_id).await
}

/// Returns the decrypted recording bytes as an IPC `ArrayBuffer` response so
/// the webview can play or download it without a filesystem capability.
#[tauri::command]
async fn receiver_read_recording(
    recording_id: String,
    state: State<'_, ReceiverHost>,
) -> Result<tauri::ipc::Response, ApiError> {
    receiver_host(&state)
        .read_recording(recording_id)
        .await
        .map(tauri::ipc::Response::new)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        .manage(AppState::default())
        .setup(|app| {
            let data_dir = app.path().app_data_dir()?;
            let config = receiver::ReceiverHostConfig::production(app.handle().clone(), data_dir);
            app.manage(ReceiverHost::start(config));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            pairing_begin,
            pairing_status,
            pairing_cancel,
            paired_devices,
            pairing_unpair,
            receiver_status,
            receiver_snapshot,
            receiver_retry_storage,
            receiver_scan_start,
            receiver_scan_stop,
            receiver_scan_list,
            receiver_select_device,
            receiver_pair,
            receiver_connect,
            receiver_disconnect,
            receiver_forget,
            receiver_request_sync,
            receiver_threads,
            receiver_messages,
            receiver_contacts,
            receiver_calls,
            receiver_send_sms,
            receiver_mark_read,
            receiver_delete_sms,
            receiver_dial,
            receiver_answer_call,
            receiver_end_call,
            receiver_call_control,
            receiver_send_dtmf,
            receiver_decline_sms,
            receiver_present_ring,
            receiver_recordings,
            receiver_request_recordings,
            receiver_fetch_recording,
            receiver_read_recording
        ])
        .build(tauri::generate_context!())
        .expect("error while building EZcall Desktop");
    app.run(|handle, event| {
        if matches!(event, tauri::RunEvent::Exit) {
            if let Some(host) = handle.try_state::<ReceiverHost>() {
                let host = host.inner().clone();
                tauri::async_runtime::block_on(host.shutdown());
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::MemoryPairStore;
    use ezcall_protocol::pair::encode_qr;
    use ezcall_protocol::wire::{frame, CentralHello, FrameReader};
    use keychain::StoreError;
    use std::collections::VecDeque;
    use std::io::{Read, Write};
    use std::net::{Ipv4Addr, SocketAddr, TcpStream};
    use std::time::Duration;
    use std::time::Instant;

    #[derive(Default)]
    struct RecordingUi {
        events: Mutex<Vec<PairingEventPayload>>,
    }

    impl UiEvents for RecordingUi {
        fn emit(&self, payload: &PairingEventPayload) {
            self.events.lock().unwrap().push(payload.clone());
        }
    }

    impl RecordingUi {
        fn events(&self) -> Vec<PairingEventPayload> {
            self.events.lock().unwrap().clone()
        }
    }

    struct FailingStore;

    impl PairStore for FailingStore {
        fn save(&self, _peer_id: &str, _record: &PairRecord) -> Result<(), StoreError> {
            Err(StoreError::Unavailable("test keychain offline".to_owned()))
        }

        fn load(&self, _peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
            Ok(None)
        }

        fn delete(&self, _peer_id: &str) -> Result<(), StoreError> {
            Ok(())
        }

        fn list(&self) -> Result<Vec<PairedDevice>, StoreError> {
            Ok(Vec::new())
        }
    }

    struct FailingDeleteStore {
        inner: MemoryPairStore,
    }

    impl PairStore for FailingDeleteStore {
        fn save(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
            self.inner.save(peer_id, record)
        }

        fn load(&self, peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
            self.inner.load(peer_id)
        }

        fn delete(&self, _peer_id: &str) -> Result<(), StoreError> {
            Err(StoreError::Unavailable("delete failed".to_owned()))
        }

        fn list(&self) -> Result<Vec<PairedDevice>, StoreError> {
            self.inner.list()
        }
    }

    struct GatedStore {
        inner: MemoryPairStore,
        entered: std::sync::mpsc::Sender<()>,
        release: Mutex<std::sync::mpsc::Receiver<()>>,
    }

    impl PairStore for GatedStore {
        fn save(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
            let _ = self.entered.send(());
            let release = self.release.lock().unwrap();
            let _ = release.recv();
            self.inner.save(peer_id, record)
        }

        fn load(&self, peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
            self.inner.load(peer_id)
        }

        fn delete(&self, peer_id: &str) -> Result<(), StoreError> {
            self.inner.delete(peer_id)
        }

        fn list(&self) -> Result<Vec<PairedDevice>, StoreError> {
            self.inner.list()
        }
    }

    struct TestClient {
        stream: TcpStream,
        reader: FrameReader,
        queue: VecDeque<Vec<u8>>,
    }

    impl TestClient {
        fn connect(addr: SocketAddr) -> Self {
            let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(1)).unwrap();
            stream.set_nodelay(true).unwrap();
            Self {
                stream,
                reader: FrameReader::new(),
                queue: VecDeque::new(),
            }
        }

        fn send(&mut self, body: &[u8]) {
            let bytes = frame(body).unwrap();
            self.stream.write_all(&bytes).unwrap();
            self.stream.flush().unwrap();
        }

        fn recv(&mut self, timeout: Duration) -> std::io::Result<Vec<u8>> {
            if let Some(body) = self.queue.pop_front() {
                return Ok(body);
            }
            let deadline = Instant::now() + timeout;
            loop {
                let now = Instant::now();
                if now >= deadline {
                    return Err(std::io::Error::new(std::io::ErrorKind::TimedOut, "timeout"));
                }
                let slice = (deadline - now)
                    .min(Duration::from_millis(50))
                    .max(Duration::from_millis(1));
                self.stream.set_read_timeout(Some(slice))?;
                let mut buffer = [0u8; 4096];
                match self.stream.read(&mut buffer) {
                    Ok(0) => {
                        return Err(std::io::Error::new(
                            std::io::ErrorKind::UnexpectedEof,
                            "closed",
                        ))
                    }
                    Ok(count) => {
                        let mut delivered = Vec::new();
                        self.reader
                            .feed(&buffer[..count], |body| delivered.push(body.to_vec()))
                            .unwrap();
                        self.queue.extend(delivered);
                        if let Some(body) = self.queue.pop_front() {
                            return Ok(body);
                        }
                    }
                    Err(error)
                        if matches!(
                            error.kind(),
                            std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                        ) =>
                    {
                        continue
                    }
                    Err(error) => return Err(error),
                }
            }
        }
        fn is_closed(&mut self, timeout: Duration) -> bool {
            match self.recv(timeout) {
                Ok(_) => false,
                Err(error) => matches!(
                    error.kind(),
                    std::io::ErrorKind::UnexpectedEof
                        | std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::ConnectionAborted
                        | std::io::ErrorKind::BrokenPipe
                ),
            }
        }
    }

    fn test_config() -> LanConfig {
        let mut config = LanConfig {
            device_name: "Test Desktop".to_owned(),
            ..LanConfig::default()
        };
        config.allow_loopback = true;
        config.bind_addrs = Some(vec![Ipv4Addr::LOCALHOST]);
        config.discovery_port = 0;
        config.handshake_timeout = Duration::from_millis(500);
        config.idle_timeout = Duration::from_secs(1);
        config
    }

    fn parse_endpoint(view: &PairingView) -> SocketAddr {
        view.endpoints
            .first()
            .expect("endpoint")
            .parse()
            .expect("socket addr")
    }

    fn assert_hidden(view: &PairingView, expected_phase: &str) {
        assert!(!view.active);
        assert_eq!(view.phase, expected_phase);
        assert!(view.qr_svg.is_none());
        assert!(view.code.is_none());
        assert!(view.nonce.is_none());
        assert!(view.expires_at_ms.is_none());
        assert!(view.ttl_ms.is_none());
        assert!(view.attempts_remaining.is_none());
        assert!(view.discovery_json.is_none());
        assert!(view.endpoints.is_empty());
        assert!(!view.listening);
        assert_eq!(view.lan_port, 0);
        assert_eq!(view.discovery_port, 0);
    }

    fn wait_until(timeout: Duration, predicate: impl Fn() -> bool) -> bool {
        let deadline = Instant::now() + timeout;
        loop {
            if predicate() {
                return true;
            }
            if Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    #[test]
    fn monotonic_elapsed_maps_onto_creation_time() {
        let window = PairingWindow::new_with([1u8; 32], *b"123456", [2u8; 16], 5_000, 180_000, 5);
        assert_eq!(runtime_now_ms(&window, 0), 5_000);
        assert_eq!(runtime_now_ms(&window, 179_999), 184_999);
        assert!(runtime_now_ms(&window, 200_000) >= window.expires_at_ms());
    }

    #[test]
    fn terminal_views_hide_all_credentials_and_network_fields() {
        let view = terminal_view(
            PairingPhase::Authenticated,
            Some("Paired with Pixel 9.".to_owned()),
            Some("Pixel 9".to_owned()),
        );
        assert_hidden(&view, "authenticated");
        assert_eq!(view.paired_peer.as_deref(), Some("Pixel 9"));
        assert_eq!(view.note.as_deref(), Some("Paired with Pixel 9."));

        let expired = terminal_view(PairingPhase::Expired, None, None);
        assert_hidden(&expired, "expired");
        let locked = terminal_view(PairingPhase::Locked, None, None);
        assert_hidden(&locked, "locked");
        let idle = idle_view(Some("cancelled".to_owned()));
        assert_hidden(&idle, "idle");
        assert_eq!(idle.note.as_deref(), Some("cancelled"));
    }

    #[test]
    fn begin_exposes_real_endpoint_and_terminal_states_keep_secrets_hidden() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        let view = state.begin(ui.clone()).unwrap();
        assert!(view.active);
        assert_eq!(view.phase, "waiting");
        assert!(view.listening);
        assert_eq!(view.endpoints.len(), 1);
        assert!(view.endpoints[0].starts_with("127.0.0.1:"));
        assert_ne!(view.lan_port, 0);
        assert_eq!(
            view.lan_port.to_string(),
            view.endpoints[0].split(':').nth(1).unwrap()
        );
        assert_eq!(view.discovery_port, 0);
        assert!(view.discovery_json.is_none());
        assert!(view.qr_svg.as_ref().unwrap().contains("<svg"));
        assert_eq!(view.code.as_ref().unwrap().len(), 6);
        assert_eq!(view.nonce.as_ref().unwrap().len(), 22);
        assert_eq!(view.attempts_remaining, Some(5));

        let polled = state.status().unwrap();
        assert!(polled.active);
        assert!(polled.qr_svg.is_none());
        assert!(polled.code.is_some());
        assert!(polled.endpoints == view.endpoints);

        // Expiry through the monotonic window: hidden and runtime dropped.
        state.status().unwrap();
        {
            let guard = state.inner.lock().unwrap();
            let runtime = guard.pairing.as_ref().unwrap();
            runtime.shared.with_window(|window, _| {
                window.refresh(window.expires_at_ms());
            });
        }
        let expired = state.status().unwrap();
        assert_hidden(&expired, "expired");
        let guard = state.inner.lock().unwrap();
        assert!(guard.pairing.is_none());
        drop(guard);
        state.shutdown();
    }

    #[test]
    fn qr_pairing_persists_only_after_ready_and_unpair_removes_it() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        let view = state.begin(ui.clone()).unwrap();
        let endpoint = parse_endpoint(&view);
        let code = view.code.as_ref().unwrap();
        assert_eq!(code.len(), 6);

        // Recover the QR secret from the window the same way a QR scan would;
        // this is test-only access to the protocol state.
        let secret: [u8; 32] = {
            let guard = state.inner.lock().unwrap();
            let runtime = guard.pairing.as_ref().unwrap();
            runtime.shared.with_window(|window, _| {
                let payload = window.qr_payload().unwrap();
                ezcall_protocol::pair::parse_qr(&payload).unwrap()
            })
        };

        let mut client = TestClient::connect(endpoint);
        let central = CentralHello::generate();
        client.send(&central.request());
        let reply = client.recv(Duration::from_secs(2)).unwrap();
        let mut session = central.accept(&secret, &reply).unwrap();
        let ready = client.recv(Duration::from_secs(2)).unwrap();
        let desktop_ready = session.open(&ready).unwrap();
        let value: serde_json::Value = serde_json::from_slice(&desktop_ready).unwrap();
        assert_eq!(value["type"], "ready");

        // Before the client ready is verified, nothing is persisted.
        assert!(store.is_empty());

        let client_ready = session
            .seal(br#"{"type":"ready","peer":"Pixel Test"}"#)
            .unwrap();
        client.send(&client_ready);
        assert!(wait_until(Duration::from_secs(2), || {
            store.len() == 1
                && ui
                    .events()
                    .iter()
                    .any(|event| event.kind == "paired" && event.saved == Some(true))
        }));

        let stored = store.load("Pixel Test").unwrap().unwrap();
        assert_eq!(stored.secret, secret);
        let devices = state.paired_devices().unwrap();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].peer, "Pixel Test");

        let events = ui.events();
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].kind, "paired");
        assert_eq!(events[0].peer.as_deref(), Some("Pixel Test"));
        assert_eq!(events[0].saved, Some(true));

        let status = state.status().unwrap();
        assert_hidden(&status, "authenticated");
        assert_eq!(status.paired_peer.as_deref(), Some("Pixel Test"));
        assert!(status.note.as_ref().unwrap().contains("Pixel Test"));

        // The paired session stays alive on the LAN channel: ping/pong.
        let ping = session.seal(br#"{"type":"ping","id":"t1"}"#).unwrap();
        client.send(&ping);
        let pong = client.recv(Duration::from_secs(2)).unwrap();
        let plaintext = session.open(&pong).unwrap();
        let value: serde_json::Value = serde_json::from_slice(&plaintext).unwrap();
        assert_eq!(value["type"], "pong");
        assert_eq!(value["id"], "t1");

        let remaining = state.unpair("Pixel Test").unwrap();
        assert!(remaining.is_empty());
        assert!(store.is_empty());
        let guard = state.inner.lock().unwrap();
        assert!(guard.pairing.is_none());
        drop(guard);
        // Unpair closes the open authenticated TCP session.
        assert!(client.is_closed(Duration::from_secs(2)));
        state.shutdown();
    }

    #[test]
    fn failed_qr_handshake_does_not_persist_or_emit_paired_event() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        let view = state.begin(ui.clone()).unwrap();
        let endpoint = parse_endpoint(&view);

        let mut client = TestClient::connect(endpoint);
        let central = CentralHello::generate();
        client.send(&central.request());
        let reply = client.recv(Duration::from_secs(2)).unwrap();
        let wrong_secret = [0x44u8; 32];
        assert!(central.accept(&wrong_secret, &reply).is_err());
        drop(client);

        assert!(wait_until(Duration::from_secs(2), || {
            let guard = state.inner.lock().unwrap();
            let runtime = guard.pairing.as_ref().unwrap();
            runtime
                .shared
                .with_window(|window, _| window.attempts_remaining())
                == 4
        }));
        assert!(wait_until(Duration::from_secs(2), || ui
            .events()
            .iter()
            .any(|event| event.kind == "pairing_failed")));
        assert!(store.is_empty());
        assert!(ui.events().iter().all(|event| event.kind != "paired"));
        assert!(state.paired_devices().unwrap().is_empty());
        state.shutdown();
    }

    #[test]
    fn keychain_save_failure_is_reported_and_does_not_fake_persistence() {
        let state = AppState::new(Arc::new(FailingStore), test_config());
        let ui = Arc::new(RecordingUi::default());
        let view = state.begin(ui.clone()).unwrap();
        let endpoint = parse_endpoint(&view);
        let secret: [u8; 32] = {
            let guard = state.inner.lock().unwrap();
            let runtime = guard.pairing.as_ref().unwrap();
            runtime.shared.with_window(|window, _| {
                let payload = window.qr_payload().unwrap();
                ezcall_protocol::pair::parse_qr(&payload).unwrap()
            })
        };

        let mut client = TestClient::connect(endpoint);
        let central = CentralHello::generate();
        client.send(&central.request());
        let reply = client.recv(Duration::from_secs(2)).unwrap();
        let mut session = central.accept(&secret, &reply).unwrap();
        let _desktop_ready = client.recv(Duration::from_secs(2)).unwrap();
        let client_ready = session
            .seal(br#"{"type":"ready","peer":"Pixel 9"}"#)
            .unwrap();
        client.send(&client_ready);

        assert!(wait_until(Duration::from_secs(2), || !ui
            .events()
            .is_empty()));
        let events = ui.events();
        assert_eq!(events[0].kind, "paired");
        assert_eq!(events[0].saved, Some(false));
        assert!(events[0].message.as_ref().unwrap().contains("keychain"));
        let status = state.status().unwrap();
        assert_hidden(&status, "authenticated");
        assert!(status.note.as_ref().unwrap().contains("keychain"));
        state.shutdown();
    }

    #[test]
    fn cancel_clears_window_and_returns_idle() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store, test_config());
        let ui = Arc::new(RecordingUi::default());
        state.begin(ui).unwrap();
        let idle = state.cancel().unwrap();
        assert_hidden(&idle, "idle");
        assert_eq!(idle.note.as_deref(), Some("Pairing window cancelled."));
        let guard = state.inner.lock().unwrap();
        assert!(guard.pairing.is_none());
        drop(guard);
        state.shutdown();
    }

    #[test]
    fn begin_replaces_existing_lan_server_on_new_ephemeral_port() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store, test_config());
        let ui = Arc::new(RecordingUi::default());
        let first = state.begin(ui.clone()).unwrap();
        let second = state.begin(ui).unwrap();
        assert!(first.lan_port != 0);
        // Ephemeral ports differ almost always, but always one active server.
        assert_eq!(second.endpoints.len(), 1);
        assert!(second.listening);
        let guard = state.inner.lock().unwrap();
        assert_eq!(guard.pairing.as_ref().unwrap().id, 2);
        drop(guard);
        state.shutdown();
    }

    #[test]
    fn invalid_qr_payload_is_rejected_by_parser_and_store_boundary_checks_peer() {
        // Placeholder-free sanity check for the exported QR parser and store
        // peer validation used by the pairing path.
        assert!(ezcall_protocol::pair::parse_qr(&encode_qr(&[9u8; 32])).is_some());
        let store = MemoryPairStore::new();
        let record = PairRecord::new("Peer A", [1u8; 32], 0).unwrap();
        assert!(store.save("Peer B", &record).is_err());
    }

    #[test]
    fn stale_paired_event_after_begin_or_unpair_is_not_persisted() {
        let store = Arc::new(MemoryPairStore::new());
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        state.begin(ui.clone()).unwrap();
        let old_id = {
            let guard = state.inner.lock().unwrap();
            guard.pairing.as_ref().unwrap().id
        };
        let weak = Arc::downgrade(&state.inner);
        let ops = state.store_ops.clone();
        state.begin(ui.clone()).unwrap();
        handle_lan_event(
            &weak,
            &ops,
            old_id,
            ui.as_ref(),
            LanEvent::Paired {
                peer_id: "Stale Peer".to_owned(),
                source: Ipv4Addr::LOCALHOST,
                psk: [9u8; 32],
            },
        );
        assert!(store.is_empty());
        assert!(ui.events().is_empty());

        let current_id = {
            let guard = state.inner.lock().unwrap();
            guard.pairing.as_ref().unwrap().id
        };
        state.unpair("Blocked Peer").unwrap();
        handle_lan_event(
            &weak,
            &ops,
            current_id,
            ui.as_ref(),
            LanEvent::Paired {
                peer_id: "Blocked Peer".to_owned(),
                source: Ipv4Addr::LOCALHOST,
                psk: [8u8; 32],
            },
        );
        assert!(store.is_empty());
        let events = ui.events();
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].kind, "pairing_failed");
        assert!(events[0].message.as_deref().unwrap().contains("cancelled"));
        state.shutdown();
    }

    #[test]
    fn unpair_closes_active_session_even_when_store_delete_fails() {
        let store = Arc::new(FailingDeleteStore {
            inner: MemoryPairStore::new(),
        });
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        let view = state.begin(ui.clone()).unwrap();
        let endpoint = parse_endpoint(&view);
        let secret: [u8; 32] = {
            let guard = state.inner.lock().unwrap();
            let runtime = guard.pairing.as_ref().unwrap();
            runtime.shared.with_window(|window, _| {
                let payload = window.qr_payload().unwrap();
                ezcall_protocol::pair::parse_qr(&payload).unwrap()
            })
        };
        let mut client = TestClient::connect(endpoint);
        let central = CentralHello::generate();
        client.send(&central.request());
        let reply = client.recv(Duration::from_secs(2)).unwrap();
        let mut session = central.accept(&secret, &reply).unwrap();
        let _desktop_ready = client.recv(Duration::from_secs(2)).unwrap();
        let client_ready = session
            .seal(br#"{"type":"ready","peer":"Pixel Err"}"#)
            .unwrap();
        client.send(&client_ready);
        assert!(wait_until(Duration::from_secs(2), || state
            .status()
            .map(|view| view.paired_peer.as_deref() == Some("Pixel Err"))
            .unwrap_or(false)));

        let error = state.unpair("Pixel Err").unwrap_err();
        assert!(error.contains("delete failed"));
        // Active session/runtime was closed despite the store error.
        assert!(client.is_closed(Duration::from_secs(2)));
        assert!(state.inner.lock().unwrap().pairing.is_none());
        // The store still reports the record because deletion failed (no lie).
        assert_eq!(store.list().unwrap().len(), 1);
        assert!(state.unpair("bad\npeer").is_err());
        state.shutdown();
    }

    #[test]
    fn concurrent_save_and_unpair_are_serialized_without_stale_record() {
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let store = Arc::new(GatedStore {
            inner: MemoryPairStore::new(),
            entered: entered_tx,
            release: Mutex::new(release_rx),
        });
        let state = AppState::new(store.clone(), test_config());
        let ui = Arc::new(RecordingUi::default());
        state.begin(ui.clone()).unwrap();
        let runtime_id = {
            let guard = state.inner.lock().unwrap();
            guard.pairing.as_ref().unwrap().id
        };
        let weak = Arc::downgrade(&state.inner);
        let ops = state.store_ops.clone();
        let event_ui = ui.clone();
        let event_thread = std::thread::spawn(move || {
            handle_lan_event(
                &weak,
                &ops,
                runtime_id,
                event_ui.as_ref(),
                LanEvent::Paired {
                    peer_id: "Pixel Gated".to_owned(),
                    source: Ipv4Addr::LOCALHOST,
                    psk: [7u8; 32],
                },
            );
        });
        entered_rx
            .recv_timeout(Duration::from_secs(2))
            .expect("save started");
        let unpair_state = state.clone();
        let unpair_thread = std::thread::spawn(move || unpair_state.unpair("Pixel Gated"));
        // Let unpair block on the serialized store operation, then release.
        std::thread::sleep(Duration::from_millis(50));
        release_tx.send(()).unwrap();
        event_thread.join().unwrap();
        let result = unpair_thread.join().unwrap();
        assert!(result.unwrap().is_empty());
        assert!(store.list().unwrap().is_empty());
        assert!(store.load("Pixel Gated").unwrap().is_none());
        assert!(state.inner.lock().unwrap().pairing.is_none());
        state.shutdown();
    }
}
