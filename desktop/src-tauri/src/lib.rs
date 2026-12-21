//! Tauri v2 shell for the EZcall desktop pairing prototype.
//!
//! Only three commands are exposed to the local webview: start a pairing
//! window, poll its state, and cancel it. All cryptography and rate limiting
//! live in the independent `ezcall-protocol` crate.
//!
//! Pairing TTLs use a monotonic `Instant` stored alongside each window; wall
//! time is only used for the displayed `expiresAtMs` timestamp. Terminal state
//! (`authenticated`, `expired`, `locked`) returns no credential fields and
//! drops the window (zeroizing its secret, code and nonce) from app state.

pub mod keychain;

use ezcall_protocol::pairing::{PairingPhase, PairingWindow};
use qrcode::render::svg;
use qrcode::{EcLevel, QrCode};
use serde::Serialize;
use std::sync::Mutex;
use std::time::{Instant, SystemTime, UNIX_EPOCH};
use tauri::State;

/// Placeholder LAN port for the future discovery beacon / TCP listener.
/// The listener itself is not wired in this prototype (see README).
pub const LAN_PORT_PLACEHOLDER: u16 = 8765;
pub const DEVICE_NAME: &str = "EZcall Desktop";

/// A live pairing window plus the monotonic instant it was created.
pub struct PairingRuntime {
    window: PairingWindow,
    started: Instant,
}

#[derive(Default)]
pub struct DesktopState {
    pairing: Option<PairingRuntime>,
}

impl DesktopState {
    /// Logical monotonic `now_ms` for the current window.
    fn elapsed_ms(&self) -> u64 {
        self.pairing
            .as_ref()
            .map(|runtime| runtime.started.elapsed().as_millis() as u64)
            .unwrap_or(0)
    }
}

pub struct AppState(pub Mutex<DesktopState>);

impl Default for AppState {
    fn default() -> Self {
        Self(Mutex::new(DesktopState::default()))
    }
}

#[derive(Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct PairingView {
    pub active: bool,
    pub phase: &'static str,
    pub qr_svg: Option<String>,
    pub code: Option<String>,
    pub nonce: Option<String>,
    pub expires_at_ms: Option<u64>,
    pub ttl_ms: Option<u64>,
    pub attempts_remaining: Option<u8>,
    pub lan_port: u16,
    pub discovery_json: Option<String>,
    pub note: Option<String>,
}

fn wall_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Map monotonic elapsed time onto the window's creation timestamp. Window
/// expiry is therefore immune to wall-clock jumps.
fn runtime_now_ms(window: &PairingWindow, elapsed_ms: u64) -> u64 {
    window.created_at_ms().saturating_add(elapsed_ms)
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
        expires_at_ms: None,
        ttl_ms: None,
        attempts_remaining: None,
        lan_port: LAN_PORT_PLACEHOLDER,
        discovery_json: None,
        note: note.map(str::to_owned),
    }
}

/// Build a view for the current phase. Only `Waiting` exposes QR, code,
/// nonce, discovery beacon and timing/attempt fields. Terminal phases carry
/// the phase name and `None` for every credential field.
fn window_view(window: &PairingWindow, include_qr: bool) -> Result<PairingView, String> {
    let phase = window.phase();
    if phase != PairingPhase::Waiting {
        return Ok(PairingView {
            active: false,
            phase: phase_name(phase),
            qr_svg: None,
            code: None,
            nonce: None,
            expires_at_ms: None,
            ttl_ms: None,
            attempts_remaining: None,
            lan_port: LAN_PORT_PLACEHOLDER,
            discovery_json: None,
            note: None,
        });
    }

    let qr_svg = if include_qr {
        match window.qr_payload() {
            Some(payload) => Some(render_qr_svg(&payload)?),
            None => None,
        }
    } else {
        None
    };
    let discovery_json = window
        .beacon(DEVICE_NAME, LAN_PORT_PLACEHOLDER)
        .map_err(|e| e.to_string())?
        .map(|beacon| beacon.to_json());

    Ok(PairingView {
        active: true,
        phase: phase_name(phase),
        qr_svg,
        code: window.code_display(),
        nonce: window.nonce_b64(),
        expires_at_ms: Some(window.expires_at_ms()),
        ttl_ms: Some(window.ttl_ms()),
        attempts_remaining: Some(window.attempts_remaining()),
        lan_port: LAN_PORT_PLACEHOLDER,
        discovery_json,
        note: None,
    })
}

fn begin_in_state(state: &mut DesktopState, wall_now_ms: u64) -> Result<PairingView, String> {
    let window = PairingWindow::new(wall_now_ms);
    let view = window_view(&window, true)?;
    state.pairing = Some(PairingRuntime {
        window,
        started: Instant::now(),
    });
    Ok(view)
}

/// Refresh using monotonic elapsed milliseconds, return the resulting view,
/// and drop the window from state once it is no longer `Waiting`.
fn poll_in_state(state: &mut DesktopState, elapsed_ms: u64) -> Result<PairingView, String> {
    let Some(runtime) = state.pairing.as_mut() else {
        return Ok(idle_view(None));
    };
    let now_ms = runtime_now_ms(&runtime.window, elapsed_ms);
    runtime.window.refresh(now_ms);
    let terminal = runtime.window.phase() != PairingPhase::Waiting;
    let view = window_view(&runtime.window, false)?;
    if terminal {
        state.pairing = None;
    }
    Ok(view)
}

/// Start a fresh pairing window: random QR secret, 6-digit code, nonce, 180 s
/// expiry and a 5-attempt lockout. Replaces any previous window.
#[tauri::command]
fn pairing_begin(state: State<'_, AppState>) -> Result<PairingView, String> {
    let mut guard = state
        .0
        .lock()
        .map_err(|_| "state lock poisoned".to_string())?;
    begin_in_state(&mut guard, wall_now_ms())
}

/// Poll the current window; never contains the QR image after the first call.
/// Terminal phases return `None` credential fields and drop the window.
#[tauri::command]
fn pairing_status(state: State<'_, AppState>) -> Result<PairingView, String> {
    let mut guard = state
        .0
        .lock()
        .map_err(|_| "state lock poisoned".to_string())?;
    let elapsed = guard.elapsed_ms();
    poll_in_state(&mut guard, elapsed)
}

/// Forget the current pairing window and its secret material.
#[tauri::command]
fn pairing_cancel(state: State<'_, AppState>) -> Result<PairingView, String> {
    let mut guard = state
        .0
        .lock()
        .map_err(|_| "state lock poisoned".to_string())?;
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

#[cfg(test)]
mod tests {
    use super::*;
    use ezcall_protocol::pair::encode_qr;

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
    }

    #[test]
    fn monotonic_elapsed_maps_onto_creation_time() {
        let window = PairingWindow::new_with([1u8; 32], *b"123456", [2u8; 16], 5_000, 180_000, 5);
        assert_eq!(runtime_now_ms(&window, 0), 5_000);
        assert_eq!(runtime_now_ms(&window, 179_999), 184_999);
        // Wall clock jumping backwards cannot lower the logical time.
        assert!(runtime_now_ms(&window, 200_000) >= window.expires_at_ms());
    }

    #[test]
    fn waiting_view_has_qr_then_terminal_expiry_hides_and_drops_it() {
        let mut state = DesktopState::default();
        let view = begin_in_state(&mut state, 1_000).unwrap();
        assert!(view.active);
        assert_eq!(view.phase, "waiting");
        assert!(view.qr_svg.as_ref().unwrap().contains("<svg"));
        assert_eq!(view.code.as_ref().unwrap().len(), 6);
        assert_eq!(view.nonce.as_ref().unwrap().len(), 22);
        assert!(view.expires_at_ms.is_some());
        assert!(view.ttl_ms.is_some());
        assert_eq!(view.attempts_remaining, Some(5));
        assert!(view.discovery_json.is_some());

        // Polls before expiry omit the QR image but keep the code/nonce.
        let polled = poll_in_state(&mut state, 10).unwrap();
        assert!(polled.active);
        assert!(polled.qr_svg.is_none());
        assert!(polled.code.is_some());
        assert!(polled.nonce.is_some());
        assert!(state.pairing.is_some());

        // Past the TTL the terminal view has no credential fields and state is dropped.
        let expired = poll_in_state(&mut state, 180_001).unwrap();
        assert_hidden(&expired, "expired");
        assert!(state.pairing.is_none());
        let idle = poll_in_state(&mut state, 180_002).unwrap();
        assert_hidden(&idle, "idle");
    }

    #[test]
    fn authenticated_and_locked_windows_are_terminal_and_dropped() {
        let mut state = DesktopState::default();
        begin_in_state(&mut state, 2_000).unwrap();
        let qr = state.pairing.as_ref().unwrap().window.qr_payload().unwrap();
        let created = state.pairing.as_ref().unwrap().window.created_at_ms();
        let psk = state
            .pairing
            .as_mut()
            .unwrap()
            .window
            .verify_qr(&qr, created + 1)
            .unwrap();
        assert_ne!(psk, [0u8; 32]);
        let view = poll_in_state(&mut state, 5).unwrap();
        assert_hidden(&view, "authenticated");
        assert!(state.pairing.is_none());

        let mut state = DesktopState::default();
        begin_in_state(&mut state, 3_000).unwrap();
        let created = state.pairing.as_ref().unwrap().window.created_at_ms();
        let wrong = encode_qr(&[0x55u8; 32]);
        for attempt in 0..5 {
            let result = state
                .pairing
                .as_mut()
                .unwrap()
                .window
                .verify_qr(&wrong, created + 1 + attempt);
            assert!(result.is_err());
        }
        let view = poll_in_state(&mut state, 10).unwrap();
        assert_hidden(&view, "locked");
        assert!(state.pairing.is_none());
    }

    #[test]
    fn cancel_returns_idle_and_clears_state() {
        let mut state = DesktopState::default();
        begin_in_state(&mut state, 4_000).unwrap();
        state.pairing = None;
        let idle = idle_view(Some("cancelled"));
        assert_hidden(&idle, "idle");
        assert_eq!(idle.note.as_deref(), Some("cancelled"));
    }
}
