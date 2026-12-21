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

use crate::pair::{self, NONCE_LEN};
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
    #[error("malformed short-code handshake message")]
    InvalidHandshake,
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

    /// QR credential to display during enrollment only.
    pub fn qr_payload(&self) -> String {
        pair::encode_qr(&self.secret)
    }

    pub fn code_display(&self) -> String {
        pair::format_code(&self.code)
    }

    pub fn nonce(&self) -> &[u8; NONCE_LEN] {
        &self.nonce
    }

    pub fn nonce_b64(&self) -> String {
        pair::encode_nonce(&self.nonce)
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

    /// Advance the expiry state at `now_ms`.
    pub fn refresh(&mut self, now_ms: u64) {
        if self.phase == PairingPhase::Waiting && now_ms >= self.expires_at_ms {
            self.phase = PairingPhase::Expired;
            self.pake = None;
        }
    }

    pub fn beacon(&self, name: &str, port: u16) -> pair::LanBeacon {
        pair::LanBeacon::new(name, port, &self.nonce)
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
        if self.attempts >= self.max_attempts {
            self.phase = PairingPhase::Locked;
            PairingError::Locked
        } else {
            PairingError::Rejected
        }
    }

    /// Authenticate with the QR credential (`xcall:v1:<secret>`), the same
    /// PSK the Android Sender would use. Returns the PSK on success.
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
        self.phase = PairingPhase::Authenticated;
        self.pake = None;
        Ok(self.secret)
    }

    /// Start the desktop side of the SPAKE2 short-code handshake. Returns the
    /// server PAKE message to send to the peer.
    pub fn short_code_start(&mut self, now_ms: u64) -> Result<Vec<u8>, PairingError> {
        self.ensure_waiting(now_ms)?;
        let id_b = format!(
            "xcall/v1/desktop/{}",
            pair::encode_nonce(&self.nonce)
        );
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
    /// the client's confirmation MAC fails and consumes one attempt. Malformed
    /// PAKE messages are rejected without consuming an attempt.
    pub fn short_code_finish(
        &mut self,
        client_message: &[u8],
        client_confirm: &[u8; 32],
        now_ms: u64,
    ) -> Result<ShortCodeAccepted, PairingError> {
        self.ensure_waiting(now_ms)?;
        let state = self.pake.take().ok_or(PairingError::NotStarted)?;
        let nonce = self.pake_nonce;
        let mut spake_key = state
            .finish(client_message)
            .map_err(|_| PairingError::InvalidHandshake)?;
        let psk = pake::derive_pair_psk(&spake_key, &nonce);
        spake_key.zeroize();
        let expected = pake::confirmation_mac(&psk, &nonce, pake::CONFIRM_ANDROID);
        if !ct_eq(&expected, client_confirm) {
            let mut psk = psk;
            psk.zeroize();
            return Err(self.record_failure());
        }
        let server_confirm = pake::confirmation_mac(&psk, &nonce, pake::CONFIRM_DESKTOP);
        self.phase = PairingPhase::Authenticated;
        Ok(ShortCodeAccepted { psk, server_confirm })
    }
}
