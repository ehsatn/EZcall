//! Tauri v2 shell for the EZcall desktop pairing prototype.
//!
//! Only three commands are exposed to the local webview: start a pairing
//! window, poll its state, and cancel it. All cryptography and rate limiting
//! live in the independent `ezcall-protocol` crate.

pub mod keychain;

use ezcall_protocol::pairing::{PairingPhase, PairingWindow};
use qrcode::render::svg;
use qrcode::{EcLevel, QrCode};
use serde::Serialize;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};
use tauri::State;

/// Placeholder LAN port for the future discovery beacon / TCP listener.
/// The listener itself is not wired in this prototype (see README).
pub const LAN_PORT_PLACEHOLDER: u16 = 8765;
pub const DEVICE_NAME: &str = "EZcall Desktop";

#[derive(Default)]
pub struct DesktopState {
    pairing: Option<PairingWindow>,
}

pub struct AppState(pub Mutex<DesktopState>);

impl Default for AppState {
    fn default() -> Self {
        Self(Mutex::new(DesktopState::default()))
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PairingView {
    pub active: bool,
    pub phase: &'static str,
    pub qr_svg: Option<String>,
    pub code: Option<String>,
    pub nonce: Option<String>,
    pub expires_at_ms: u64,
    pub ttl_ms: u64,
    pub attempts_remaining: u8,
    pub lan_port: u16,
    pub discovery_json: Option<String>,
    pub note: Option<String>,
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn phase_name(phase: PairingPhase) -> &'static str {
    match phase {
        PairingPhase::Waiting => "waiting",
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

fn idle_view(note: Option<&str>) -> PairingView {
    PairingView {
        active: false,
        phase: "idle",
        qr_svg: None,
        code: None,
        nonce: None,
        expires_at_ms: 0,
        ttl_ms: 0,
        attempts_remaining: 0,
        lan_port: LAN_PORT_PLACEHOLDER,
        discovery_json: None,
        note: note.map(str::to_owned),
    }
}

fn window_view(window: &PairingWindow, include_qr: bool) -> Result<PairingView, String> {
    let phase = window.phase();
    let active = matches!(phase, PairingPhase::Waiting | PairingPhase::Authenticated);
    let qr_svg = if include_qr && active {
        Some(render_qr_svg(&window.qr_payload())?)
    } else {
        None
    };
    let discovery_json = if active {
        Some(window.beacon(DEVICE_NAME, LAN_PORT_PLACEHOLDER).to_json())
    } else {
        None
    };
    Ok(PairingView {
        active,
        phase: phase_name(phase),
        qr_svg,
        code: if active {
            Some(window.code_display())
        } else {
            None
        },
        nonce: if active {
            Some(window.nonce_b64())
        } else {
            None
        },
        expires_at_ms: window.expires_at_ms(),
        ttl_ms: window.ttl_ms(),
        attempts_remaining: window.attempts_remaining(),
        lan_port: LAN_PORT_PLACEHOLDER,
        discovery_json,
        note: None,
    })
}

/// Start a fresh pairing window: random QR secret, 6-digit code, nonce, 180 s
/// expiry and a 5-attempt lockout. Replaces any previous window.
#[tauri::command]
fn pairing_begin(state: State<'_, AppState>) -> Result<PairingView, String> {
    let now = now_ms();
    let mut guard = state.0.lock().map_err(|_| "state lock poisoned".to_string())?;
    let window = PairingWindow::new(now);
    let view = window_view(&window, true)?;
    guard.pairing = Some(window);
    Ok(view)
}

/// Poll the current window; never contains the QR image after the first call
/// to keep poll payloads tiny.
#[tauri::command]
fn pairing_status(state: State<'_, AppState>) -> Result<PairingView, String> {
    let now = now_ms();
    let mut guard = state.0.lock().map_err(|_| "state lock poisoned".to_string())?;
    match guard.pairing.as_mut() {
        Some(window) => {
            window.refresh(now);
            let mut view = window_view(window, false)?;
            if !view.active {
                // Keep the terminal phase visible (expired/locked/authenticated)
                // and drop secret material from memory.
                guard.pairing = None;
            }
            view.note = None;
            Ok(view)
        }
        None => Ok(idle_view(None)),
    }
}

/// Forget the current pairing window and its secret material.
#[tauri::command]
fn pairing_cancel(state: State<'_, AppState>) -> Result<PairingView, String> {
    let mut guard = state.0.lock().map_err(|_| "state lock poisoned".to_string())?;
    guard.pairing = None;
    Ok(idle_view(Some("Pairing window cancelled.")))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .manage(AppState::default())
        .invoke_handler(tauri::generate_handler![
            pairing_begin,
            pairing_status,
            pairing_cancel
        ])
        .run(tauri::generate_context!())
        .expect("error while running EZcall Desktop");
}
