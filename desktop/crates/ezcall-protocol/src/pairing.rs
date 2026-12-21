//! Expiring, rate-limited desktop pairing window.
//!
//! A window holds:
//! - a 32-byte QR secret (`xcall:v1:<secret>`), usable by a Sender that scans;
//! - a 6-digit code for manual entry, verified through SPAKE2 so the code is
//!   never sent and the transcript cannot be brute-forced offline;
//! - a 16-byte session nonce that appears in the LAN beacon and binds the PAKE.
//!
//! The window accepts one peer, expires after `ttl_ms` (default 180 s), and
//! locks after `max_attempts` (default 5) failed QR or short-code attempts.
//! Credential accessors ([`PairingWindow::qr_payload`],
//! [`PairingWindow::code_display`], [`PairingWindow::nonce`],
//! [`PairingWindow::nonce_b64`], [`PairingWindow::beacon`]) return `None`
//! outside [`PairingPhase::Waiting`]. On `Authenticated`, `Expired` or
//! `Locked` the secret, code and nonce are zeroized immediately.
//!
//! # Time source requirement
//!
//! `now_ms` arguments must come from a **monotonic** clock (non-decreasing
//! milliseconds). This type cannot detect a wall clock jumping backwards,
//! which would keep a window open longer than its TTL. The Tauri layer derives
//! `now_ms` from `std::time::Instant` elapsed time to satisfy this.
//!
//! # Timing caveat
//!
//! SPAKE2 comes from `spake2` 0.4 and is not audited here as constant-time.
//! Failure paths compute the same confirmation MACs before comparing, and
//! attempts are strictly rate-limited, but the underlying group operation and
//! MAC comparison timing may still leak information. Treat short-code pairing
//! as prototype-only until replaced or audited (see `pake` module docs).

use crate::pair::{self, BeaconError, LanBeacon, NONCE_LEN};
use crate::pake;
use crate::wire::ct_eq;
use spake2::{Ed25519Group, Identity, Password, Spake2};
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

pub const DEFAULT_TTL_MS: u64 = 180_000;
pub const DEFAULT_MAX_ATTEMPTS: u8 = 5;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PairingPhase {
    Waiting,
    Authenticated,
    Expired,
    Locked,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum PairingError {
    #[error("pairing window expired")]
    Expired,
    #[error("pairing window locked after too many attempts")]
    Locked,
    #[error("pairing window is no longer waiting")]
    NotWaiting,
    #[error("pairing attempt rejected")]
    Rejected,
    #[error("short-code handshake not started")]
    NotStarted,
    #[error("short-code handshake already in progress")]
    HandshakeInProgress,
}

pub struct ShortCodeAccepted {
    /// 32-byte pairing secret to persist for this peer.
    pub psk: [u8; 32],
    /// Confirmation MAC returned to the client.
    pub server_confirm: [u8; 32],
}

impl std::fmt::Debug for ShortCodeAccepted {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ShortCodeAccepted")
            .field("server_confirm", &"[redacted]")
            .finish_non_exhaustive()
    }
}

impl Drop for ShortCodeAccepted {
    fn drop(&mut self) {
        self.psk.zeroize();
    }
}

#[derive(Zeroize, ZeroizeOnDrop)]
pub struct PairingWindow {
    secret: [u8; 32],
    code: [u8; 6],
    nonce: [u8; NONCE_LEN],
    #[zeroize(skip)]
    created_at_ms: u64,
    #[zeroize(skip)]
    expires_at_ms: u64,
    #[zeroize(skip)]
    ttl_ms: u64,
    #[zeroize(skip)]
    max_attempts: u8,
    #[zeroize(skip)]
    attempts: u8,
    #[zeroize(skip)]
    phase: PairingPhase,
    // `spake2::Spake2` does not implement `Zeroize`; dropping it cannot
    // guarantee wiping internal scalars. Documented prototype gap.
    #[zeroize(skip)]
    pake: Option<Spake2<Ed25519Group>>,
    #[zeroize(skip)]
    pake_nonce: [u8; NONCE_LEN],
}

impl PairingWindow {
    /// Create a fresh random window with default TTL and attempt limit.
    pub fn new(now_ms: u64) -> Self {
        Self::new_with(
            pair::random_secret(),
            pair::random_code(),
            pair::random_nonce(),
            now_ms,
            DEFAULT_TTL_MS,
            DEFAULT_MAX_ATTEMPTS,
        )
    }

    /// Deterministic constructor for tests and injected randomness.
    pub fn new_with(
        secret: [u8; 32],
        code: [u8; 6],
        nonce: [u8; NONCE_LEN],
        now_ms: u64,
        ttl_ms: u64,
        max_attempts: u8,
    ) -> Self {
        let ttl_ms = if ttl_ms == 0 { DEFAULT_TTL_MS } else { ttl_ms };
        let max_attempts = if max_attempts == 0 {
            DEFAULT_MAX_ATTEMPTS
        } else {
            max_attempts
        };
        Self {
            secret,
            code,
            nonce,
            created_at_ms: now_ms,
            expires_at_ms: now_ms.saturating_add(ttl_ms),
            ttl_ms,
            max_attempts,
            attempts: 0,
            phase: PairingPhase::Waiting,
            pake: None,
            pake_nonce: [0u8; NONCE_LEN],
        }
    }

    /// QR credential to display during enrollment only. `None` once the window
    /// leaves `Waiting`.
    pub fn qr_payload(&self) -> Option<String> {
        self.is_waiting().then(|| pair::encode_qr(&self.secret))
    }

    /// 6-digit code to display during enrollment only. `None` once the window
    /// leaves `Waiting`.
    pub fn code_display(&self) -> Option<String> {
        self.is_waiting().then(|| pair::format_code(&self.code))
    }

    /// Desktop session nonce while waiting. `None` after `Authenticated`,
    /// `Expired` or `Locked`.
    pub fn nonce(&self) -> Option<&[u8; NONCE_LEN]> {
        self.is_waiting().then_some(&self.nonce)
    }

    pub fn nonce_b64(&self) -> Option<String> {
        self.is_waiting().then(|| pair::encode_nonce(&self.nonce))
    }

    pub fn created_at_ms(&self) -> u64 {
        self.created_at_ms
    }

    pub fn expires_at_ms(&self) -> u64 {
        self.expires_at_ms
    }

    pub fn ttl_ms(&self) -> u64 {
        self.ttl_ms
    }

    pub fn attempts_remaining(&self) -> u8 {
        self.max_attempts.saturating_sub(self.attempts)
    }

    pub fn phase(&self) -> PairingPhase {
        self.phase
    }

    fn is_waiting(&self) -> bool {
        self.phase == PairingPhase::Waiting
    }

    /// Zeroizes all credential material held by the window.
    fn clear_secrets(&mut self) {
        self.secret.zeroize();
        self.code.zeroize();
        self.nonce.zeroize();
        self.pake_nonce.zeroize();
        self.pake = None;
    }

    /// Advance the expiry state at `now_ms` (must be monotonic).
    pub fn refresh(&mut self, now_ms: u64) {
        if self.phase == PairingPhase::Waiting && now_ms >= self.expires_at_ms {
            self.phase = PairingPhase::Expired;
            self.clear_secrets();
        }
    }

    /// Discovery beacon while waiting; never contains the secret or code.
    pub fn beacon(&self, name: &str, port: u16) -> Result<Option<LanBeacon>, BeaconError> {
        if !self.is_waiting() {
            return Ok(None);
        }
        LanBeacon::new(name, port, &self.nonce).map(Some)
    }

    fn ensure_waiting(&mut self, now_ms: u64) -> Result<(), PairingError> {
        self.refresh(now_ms);
        match self.phase {
            PairingPhase::Waiting => Ok(()),
            PairingPhase::Expired => Err(PairingError::Expired),
            PairingPhase::Locked => Err(PairingError::Locked),
            PairingPhase::Authenticated => Err(PairingError::NotWaiting),
        }
    }

    fn record_failure(&mut self) -> PairingError {
        self.attempts = self.attempts.saturating_add(1);
        self.pake = None;
        self.pake_nonce.zeroize();
        if self.attempts >= self.max_attempts {
            self.phase = PairingPhase::Locked;
            self.clear_secrets();
            PairingError::Locked
        } else {
            PairingError::Rejected
        }
    }

    /// Authenticate with the QR credential (`xcall:v1:<secret>`), the same
    /// PSK the Android Sender would use. Returns the PSK on success and
    /// clears all credential material from the window.
    pub fn verify_qr(&mut self, qr: &str, now_ms: u64) -> Result<[u8; 32], PairingError> {
        self.ensure_waiting(now_ms)?;
        let parsed = pair::parse_qr(qr);
        let matches = parsed
            .as_ref()
            .map(|candidate| ct_eq(candidate, &self.secret))
            .unwrap_or(false);
        if !matches {
            return Err(self.record_failure());
        }
        let psk = self.secret;
        self.clear_secrets();
        self.phase = PairingPhase::Authenticated;
        Ok(psk)
    }

    /// Start the desktop side of the SPAKE2 short-code handshake. Returns the
    /// server PAKE message to send to the peer. Only one PAKE handshake may be
    /// active at a time; a second `short_code_start` is rejected until the
    /// first finishes (and consumes an attempt on failure) or the window is
    /// regenerated. This prevents a second LAN peer from overwriting and
    /// aborting the first peer's handshake.
    pub fn short_code_start(&mut self, now_ms: u64) -> Result<Vec<u8>, PairingError> {
        self.ensure_waiting(now_ms)?;
        if self.pake.is_some() {
            return Err(PairingError::HandshakeInProgress);
        }
        let id_b = format!("xcall/v1/desktop/{}", pair::encode_nonce(&self.nonce));
        let (state, message) = Spake2::<Ed25519Group>::start_b(
            &Password::new(&self.code),
            &Identity::new(pake::PAKE_ID_A),
            &Identity::new(id_b.as_bytes()),
        );
        self.pake = Some(state);
        self.pake_nonce = self.nonce;
        Ok(message)
    }

    /// Complete the SPAKE2 handshake. A wrong code yields mismatched keys, so
    /// the client's confirmation MAC fails and consumes one attempt.
    ///
    /// Malformed PAKE messages also consume one attempt and end the active
    /// handshake: `Spake2::finish` consumes the state, so preserving it is not
    /// possible without a cloneable/constant-time PAKE implementation. This
    /// bounds attacker spam to the same 5-attempt lockout as wrong codes.
    ///
    /// Both confirmation MACs are always computed before comparing so the
    /// success/failure branch does not skip MAC work. The underlying SPAKE2
    /// crate is still not claimed constant-time.
    pub fn short_code_finish(
        &mut self,
        client_message: &[u8],
        client_confirm: &[u8; 32],
        now_ms: u64,
    ) -> Result<ShortCodeAccepted, PairingError> {
        self.ensure_waiting(now_ms)?;
        let state = self.pake.take().ok_or(PairingError::NotStarted)?;
        let nonce = self.pake_nonce;
        let mut spake_key = match state.finish(client_message) {
            Ok(key) => key,
            Err(_) => {
                self.pake_nonce.zeroize();
                return Err(self.record_failure());
            }
        };
        let mut psk = pake::derive_pair_psk(&spake_key, &nonce);
        spake_key.zeroize();
        let expected = pake::confirmation_mac(&psk, &nonce, pake::CONFIRM_ANDROID);
        // Compute the success-path MAC too, so the confirm branch is uniform.
        let server_confirm = pake::confirmation_mac(&psk, &nonce, pake::CONFIRM_DESKTOP);
        let confirmed = ct_eq(&expected, client_confirm);
        if !confirmed {
            psk.zeroize();
            return Err(self.record_failure());
        }
        self.clear_secrets();
        self.phase = PairingPhase::Authenticated;
        Ok(ShortCodeAccepted {
            psk,
            server_confirm,
        })
    }
}
