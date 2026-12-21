//! Short-code PAKE for desktop pairing.
//!
//! The 6-digit code is fed into SPAKE2 (RustCrypto `spake2` v0.4, Ed25519
//! group). SPAKE2 transcripts do not let a passive LAN observer test code
//! guesses offline; an active peer gets one guess per handshake, which the
//! pairing window rate-limits and expires. The PAKE output is expanded with
//! HKDF into the 32-byte pairing secret used for the v1 P-256 link handshake.
//!
//! # Prototype-only timing caveat
//!
//! The `spake2` 0.4 crate is **not audited here for constant-time execution**
//! (and its Ed25519/Curve25519 arithmetic and error paths may leak timing).
//! Do not claim side-channel resistance for this module. It is a usable
//! protocol prototype paired with online rate limiting and a short TTL; before
//! production, replace or audit it with a constant-time PAKE (e.g. SPAKE2+
//! over P-256 with a reviewed implementation). No secret-dependent code path
//! in *this* module early-returns before computing both confirmation MACs,
//! but that does not make the underlying crate constant-time.
//!
//! The P-256 link protocol is unchanged; this module only bootstraps the same
//! 32-byte PSK that QR pairing provides out of band.

use crate::pair;
use crate::wire::{ct_eq, hmac_sha256};
use hkdf::Hkdf;
use sha2::Sha256;
use spake2::{Ed25519Group, Identity, Password, Spake2};
use thiserror::Error;
use zeroize::Zeroize;

pub const PAKE_ID_A: &[u8] = b"xcall/v1/desktop/android";
const ID_B_PREFIX: &str = "xcall/v1/desktop/";
const LABEL_PAIR: &[u8] = b"xcall/v1/desktop-pair";
const LABEL_CONFIRM: &[u8] = b"xcall/v1/desktop-confirm";
pub const CONFIRM_ANDROID: &[u8] = b"android";
pub const CONFIRM_DESKTOP: &[u8] = b"desktop";

#[derive(Debug, Error, PartialEq, Eq)]
pub enum PakeError {
    #[error("invalid pairing code")]
    InvalidCode,
    #[error("PAKE message rejected")]
    Protocol,
}

fn identity_b(nonce: &[u8; pair::NONCE_LEN]) -> Vec<u8> {
    format!("{ID_B_PREFIX}{}", pair::encode_nonce(nonce)).into_bytes()
}

/// HKDF-SHA256(salt = nonce, ikm = SPAKE2 key, info = "xcall/v1/desktop-pair").
pub fn derive_pair_psk(spake_key: &[u8], nonce: &[u8; pair::NONCE_LEN]) -> [u8; 32] {
    let hk = Hkdf::<Sha256>::new(Some(nonce), spake_key);
    let mut psk = [0u8; 32];
    hk.expand(LABEL_PAIR, &mut psk)
        .expect("32 bytes is a valid HKDF-SHA256 output length");
    psk
}

/// Key-confirmation MAC binding the role, the session nonce and the PSK.
pub fn confirmation_mac(psk: &[u8; 32], nonce: &[u8; pair::NONCE_LEN], role: &[u8]) -> [u8; 32] {
    let mut data = Vec::with_capacity(LABEL_CONFIRM.len() + role.len() + nonce.len());
    data.extend_from_slice(LABEL_CONFIRM);
    data.extend_from_slice(role);
    data.extend_from_slice(nonce);
    hmac_sha256(psk, &data)
}

/// Android-side (role A) starter, useful for tests and future Android support.
///
/// `Spake2` does not implement `Zeroize`; the state is dropped normally on
/// completion. See the module-level prototype-only timing caveat.
pub struct ShortCodeClient {
    state: Spake2<Ed25519Group>,
    nonce: [u8; pair::NONCE_LEN],
}

pub struct ShortCodeClientDone {
    pub psk: [u8; 32],
    /// Send to desktop; desktop verifies it before accepting.
    pub confirm: [u8; 32],
    /// Desktop must send this value back; verify with [`Self::verify_desktop`].
    pub expected_desktop_confirm: [u8; 32],
}

impl ShortCodeClientDone {
    pub fn verify_desktop(&self, confirm: &[u8; 32]) -> bool {
        ct_eq(&self.expected_desktop_confirm, confirm)
    }
}

impl ShortCodeClient {
    pub fn start(code: &str, nonce: &[u8; pair::NONCE_LEN]) -> Result<(Self, Vec<u8>), PakeError> {
        let parsed = pair::parse_code(code).ok_or(PakeError::InvalidCode)?;
        let id_b = identity_b(nonce);
        let (state, message) = Spake2::<Ed25519Group>::start_a(
            &Password::new(&parsed),
            &Identity::new(PAKE_ID_A),
            &Identity::new(&id_b),
        );
        Ok((
            Self {
                state,
                nonce: *nonce,
            },
            message,
        ))
    }

    pub fn finish(self, message_b: &[u8]) -> Result<ShortCodeClientDone, PakeError> {
        let mut spake_key = self
            .state
            .finish(message_b)
            .map_err(|_| PakeError::Protocol)?;
        let psk = derive_pair_psk(&spake_key, &self.nonce);
        spake_key.zeroize();
        Ok(ShortCodeClientDone {
            psk,
            confirm: confirmation_mac(&psk, &self.nonce, CONFIRM_ANDROID),
            expected_desktop_confirm: confirmation_mac(&psk, &self.nonce, CONFIRM_DESKTOP),
        })
    }
}

impl Drop for ShortCodeClientDone {
    fn drop(&mut self) {
        self.psk.zeroize();
    }
}
