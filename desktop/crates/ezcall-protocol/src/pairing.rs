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
//! After a valid SPAKE2 finish the window enters a non-terminal
//! [`PairingPhase::Confirming`] state until the transport confirms the P-256
//! link and mutual sealed `ready` exchange; only then does it become
//! [`PairingPhase::Authenticated`]. A failed link/ready confirmation consumes
//! one attempt and returns to `Waiting` while the window is still alive, so the
//! peer can retry or the window can expire normally.
//!
//! Credential accessors ([`PairingWindow::qr_payload`],
//! [`PairingWindow::code_display`], [`PairingWindow::nonce`],
//! [`PairingWindow::nonce_b64`], [`PairingWindow::beacon`]) return `None`
//! outside [`PairingPhase::Waiting`]. On `Authenticated`, `Expired` or
//! `Locked` the secret, code and nonce are zeroized immediately. While
//! `Confirming` the credentials are hidden from callers but retained in memory
//! only so a failed link attempt can return to `Waiting`; expiry still
//! zeroizes them.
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
use std::collections::BTreeMap;
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

pub const DEFAULT_TTL_MS: u64 = 180_000;
pub const DEFAULT_MAX_ATTEMPTS: u8 = 5;
/// Maximum concurrent short-code PAKE handshakes unless a transport overrides it.
pub const MAX_PAKE_SLOTS: usize = 4;
/// A pending PAKE slot is discarded if its finish does not arrive in time.
pub const PAKE_SLOT_TTL_MS: u64 = 30_000;
const LEGACY_SLOT: &str = "default";
const MAX_SLOT_KEY_BYTES: usize = 128;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PairingPhase {
    Waiting,
    /// SPAKE2 succeeded (PSK derived), waiting for the P-256 link handshake and
    /// mutual sealed `ready` frames. Not yet paired; credentials stay hidden.
    Confirming,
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
    #[error("pairing confirmation is no longer pending")]
    NotConfirming,
    #[error("pairing attempt rejected")]
    Rejected,
    #[error("short-code handshake not started")]
    NotStarted,
    #[error("short-code handshake already in progress")]
    HandshakeInProgress,
    #[error("too many short-code handshakes in progress")]
    TooManyHandshakes,
    #[error("invalid handshake slot")]
    InvalidSlot,
}

pub struct ShortCodeAccepted {
    /// 32-byte pairing secret to persist for this peer.
    pub psk: [u8; 32],
    /// Confirmation MAC returned to the client.
    pub server_confirm: [u8; 32],
    /// Opaque token tying the follow-up link/ready completion to this PAKE
    /// success. A failed link attempt aborts this confirmation.
    pub confirmation_id: u64,
}

impl std::fmt::Debug for ShortCodeAccepted {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ShortCodeAccepted")
            .field("server_confirm", &"[redacted]")
            .field("confirmation_id", &self.confirmation_id)
            .finish_non_exhaustive()
    }
}

impl Drop for ShortCodeAccepted {
    fn drop(&mut self) {
        self.psk.zeroize();
    }
}

struct PakeSlot {
    state: Spake2<Ed25519Group>,
    nonce: [u8; NONCE_LEN],
    created_at_ms: u64,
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
    pending_confirmation: Option<u64>,
    #[zeroize(skip)]
    next_confirmation_id: u64,
    // `Spake2` does not implement `Zeroize`; dropping a slot cannot guarantee
    // wiping its internal scalars. Documented prototype gap.
    #[zeroize(skip)]
    pake_slots: BTreeMap<String, PakeSlot>,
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
            pending_confirmation: None,
            next_confirmation_id: 0,
            pake_slots: BTreeMap::new(),
        }
    }

    /// QR credential to display during enrollment only. `None` once the window
    /// leaves `Waiting`.
    pub fn qr_payload(&self) -> Option<Zeroizing<String>> {
        self.is_waiting()
            .then(|| Zeroizing::new(pair::encode_qr(&self.secret)))
    }

    /// 6-digit code to display during enrollment only. `None` once the window
    /// leaves `Waiting`.
    pub fn code_display(&self) -> Option<Zeroizing<String>> {
        self.is_waiting()
            .then(|| Zeroizing::new(pair::format_code(&self.code)))
    }

    /// Desktop session nonce while waiting. `None` after `Confirming`,
    /// `Authenticated`, `Expired` or `Locked`.
    pub fn nonce(&self) -> Option<&[u8; NONCE_LEN]> {
        self.is_waiting().then_some(&self.nonce)
    }

    pub fn nonce_b64(&self) -> Option<Zeroizing<String>> {
        self.is_waiting()
            .then(|| Zeroizing::new(pair::encode_nonce(&self.nonce)))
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
        self.pake_slots.clear();
        self.pending_confirmation = None;
    }

    fn prune_pake_slots(&mut self, now_ms: u64) {
        self.pake_slots
            .retain(|_, slot| now_ms < slot.created_at_ms.saturating_add(PAKE_SLOT_TTL_MS));
    }

    /// Advance the expiry state at `now_ms` (must be monotonic) and drop
    /// short-code handshakes that timed out.
    pub fn refresh(&mut self, now_ms: u64) {
        if matches!(self.phase, PairingPhase::Waiting | PairingPhase::Confirming)
            && now_ms >= self.expires_at_ms
        {
            self.phase = PairingPhase::Expired;
            self.clear_secrets();
        } else if self.phase == PairingPhase::Waiting {
            self.prune_pake_slots(now_ms);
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
            PairingPhase::Confirming | PairingPhase::Authenticated => Err(PairingError::NotWaiting),
        }
    }

    fn record_failure(&mut self) -> PairingError {
        self.attempts = self.attempts.saturating_add(1);
        if self.attempts >= self.max_attempts {
            self.phase = PairingPhase::Locked;
            self.clear_secrets();
            PairingError::Locked
        } else {
            PairingError::Rejected
        }
    }

    /// Record a failed QR/session attempt from the transport layer (for
    /// example a peer that could not complete the authenticated `ready`
    /// exchange). Consumes one attempt and locks the window at the limit.
    pub fn record_failed_attempt(&mut self, now_ms: u64) -> PairingError {
        if let Err(error) = self.ensure_waiting(now_ms) {
            return error;
        }
        self.record_failure()
    }

    /// Number of short-code handshakes currently awaiting a finish frame.
    pub fn active_pake_slots(&self) -> usize {
        self.pake_slots.len()
    }

    /// Abort a pending short-code slot without consuming an attempt (used
    /// when a transport connection closes or its handshake times out).
    pub fn short_code_abort(&mut self, slot: &str) -> bool {
        self.pake_slots.remove(slot).is_some()
    }

    /// Authenticate with the QR credential (`xcall:v1:<secret>`), the same
    /// PSK the Android Sender would use. Returns the PSK on success and
    /// clears all credential material from the window.
    ///
    /// This helper marks the window `Authenticated` immediately and is kept
    /// for protocol tests/legacy callers; transports must use
    /// [`PairingWindow::authenticate_qr_session`] only after mutual `ready`.
    pub fn verify_qr(&mut self, qr: &str, now_ms: u64) -> Result<[u8; 32], PairingError> {
        self.ensure_waiting(now_ms)?;
        let parsed = pair::parse_qr(qr).map(Zeroizing::new);
        let matches = parsed
            .as_deref()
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

    /// Complete QR authentication after the transport verified the peer's
    /// authenticated `ready` frame. Returns the same 32-byte secret used by
    /// the P-256 link handshake, clears all credential material, and marks the
    /// window authenticated. A failed attempt must use
    /// [`PairingWindow::record_failed_attempt`] instead.
    pub fn authenticate_qr_session(&mut self, now_ms: u64) -> Result<[u8; 32], PairingError> {
        self.ensure_waiting(now_ms)?;
        let psk = self.secret;
        self.clear_secrets();
        self.phase = PairingPhase::Authenticated;
        Ok(psk)
    }

    /// Start the desktop side of the SPAKE2 short-code handshake for a
    /// per-peer `slot`. Returns the server PAKE message to send to the peer.
    ///
    /// Each slot is keyed by the transport (for example the peer's LAN
    /// address), so one peer cannot overwrite or abort another peer's
    /// handshake and the window can hold up to `max_slots` concurrent
    /// handshakes. Slots expire after [`PAKE_SLOT_TTL_MS`]. A repeated start
    /// for an occupied slot returns [`PairingError::HandshakeInProgress`].
    pub fn short_code_start_for(
        &mut self,
        slot: &str,
        now_ms: u64,
        max_slots: usize,
    ) -> Result<Vec<u8>, PairingError> {
        if slot.is_empty() || slot.len() > MAX_SLOT_KEY_BYTES {
            return Err(PairingError::InvalidSlot);
        }
        self.ensure_waiting(now_ms)?;
        if self.pake_slots.contains_key(slot) {
            return Err(PairingError::HandshakeInProgress);
        }
        let max_slots = max_slots.max(1);
        if self.pake_slots.len() >= max_slots {
            return Err(PairingError::TooManyHandshakes);
        }
        let nonce = self.nonce;
        let id_b = format!("xcall/v1/desktop/{}", pair::encode_nonce(&nonce));
        let (state, message) = Spake2::<Ed25519Group>::start_b(
            &Password::new(&self.code),
            &Identity::new(pake::PAKE_ID_A),
            &Identity::new(id_b.as_bytes()),
        );
        self.pake_slots.insert(
            slot.to_owned(),
            PakeSlot {
                state,
                nonce,
                created_at_ms: now_ms,
            },
        );
        Ok(message)
    }

    /// Legacy single-slot start. Kept for existing callers and tests;
    /// transports should use [`PairingWindow::short_code_start_for`].
    pub fn short_code_start(&mut self, now_ms: u64) -> Result<Vec<u8>, PairingError> {
        self.short_code_start_for(LEGACY_SLOT, now_ms, MAX_PAKE_SLOTS)
    }

    /// Complete the SPAKE2 handshake for one per-peer `slot`. A wrong code
    /// yields mismatched keys, so the client's confirmation MAC fails and
    /// consumes one attempt; only that slot is removed, other peers' slots
    /// remain usable unless the window locks.
    ///
    /// A successful finish moves the window to [`PairingPhase::Confirming`]
    /// rather than `Authenticated`: the caller must complete the P-256 link
    /// handshake and mutual sealed `ready` exchange, then call
    /// [`PairingWindow::complete_short_code_confirmation`] (or
    /// [`PairingWindow::abort_short_code_confirmation`] on failure/timeout).
    ///
    /// Malformed PAKE messages also consume one attempt and end that slot:
    /// `Spake2::finish` consumes the state, so preserving it is not possible
    /// without a cloneable/constant-time PAKE implementation. This bounds
    /// attacker spam to the same 5-attempt lockout as wrong codes.
    ///
    /// Both confirmation MACs are always computed before comparing so the
    /// success/failure branch does not skip MAC work. The underlying SPAKE2
    /// crate is still not claimed constant-time.
    pub fn short_code_finish_for(
        &mut self,
        slot: &str,
        client_message: &[u8],
        client_confirm: &[u8; 32],
        now_ms: u64,
    ) -> Result<ShortCodeAccepted, PairingError> {
        if slot.is_empty() || slot.len() > MAX_SLOT_KEY_BYTES {
            return Err(PairingError::InvalidSlot);
        }
        self.ensure_waiting(now_ms)?;
        let PakeSlot {
            state,
            nonce,
            created_at_ms: _,
        } = self
            .pake_slots
            .remove(slot)
            .ok_or(PairingError::NotStarted)?;
        let mut spake_key = match state.finish(client_message) {
            Ok(key) => key,
            Err(_) => {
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
        self.pake_slots.clear();
        self.next_confirmation_id = self.next_confirmation_id.wrapping_add(1);
        let confirmation_id = self.next_confirmation_id;
        self.pending_confirmation = Some(confirmation_id);
        self.phase = PairingPhase::Confirming;
        Ok(ShortCodeAccepted {
            psk,
            server_confirm,
            confirmation_id,
        })
    }

    /// Legacy single-slot finish; transports use
    /// [`PairingWindow::short_code_finish_for`].
    pub fn short_code_finish(
        &mut self,
        client_message: &[u8],
        client_confirm: &[u8; 32],
        now_ms: u64,
    ) -> Result<ShortCodeAccepted, PairingError> {
        self.short_code_finish_for(LEGACY_SLOT, client_message, client_confirm, now_ms)
    }

    /// Finish a pending short-code confirmation after the transport has
    /// authenticated the peer's P-256 link and mutual sealed `ready` frames.
    /// Clears credentials and transitions to `Authenticated`.
    pub fn complete_short_code_confirmation(
        &mut self,
        confirmation_id: u64,
        now_ms: u64,
    ) -> Result<(), PairingError> {
        self.refresh(now_ms);
        match self.phase {
            PairingPhase::Expired => Err(PairingError::Expired),
            PairingPhase::Locked => Err(PairingError::Locked),
            PairingPhase::Confirming if self.pending_confirmation == Some(confirmation_id) => {
                self.clear_secrets();
                self.phase = PairingPhase::Authenticated;
                Ok(())
            }
            PairingPhase::Confirming | PairingPhase::Waiting | PairingPhase::Authenticated => {
                Err(PairingError::NotConfirming)
            }
        }
    }

    /// Abort a pending short-code confirmation (link/ready failure or
    /// transport error). Consumes one attempt; if the window still has
    /// attempts left it returns to `Waiting` so the peer may retry while the
    /// window TTL is still valid. Returns the resulting `PairingError` so the
    /// caller can report `rejected`/`locked`/`expired`.
    pub fn abort_short_code_confirmation(
        &mut self,
        confirmation_id: u64,
        now_ms: u64,
    ) -> Result<(), PairingError> {
        self.refresh(now_ms);
        match self.phase {
            PairingPhase::Expired => return Err(PairingError::Expired),
            PairingPhase::Locked => return Err(PairingError::Locked),
            PairingPhase::Confirming if self.pending_confirmation == Some(confirmation_id) => {}
            _ => return Err(PairingError::NotConfirming),
        }
        self.pending_confirmation = None;
        let error = self.record_failure();
        if self.phase != PairingPhase::Locked {
            self.phase = PairingPhase::Waiting;
        }
        Err(error)
    }
}
