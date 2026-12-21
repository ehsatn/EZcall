//! EZcall protocol v1 primitives shared with the Android Sender / Receiver apps.
//!
//! This crate has no Tauri or platform dependencies so its tests run standalone
//! with `cargo test -p ezcall-protocol`.
//!
//! - [`wire`]: P-256 ephemeral handshake, HKDF-SHA256 session derivation,
//!   HMAC proofs, AES-256-GCM control/audio sealing and `Wire.frame` framing.
//! - [`pair`]: `xcall:v1:<secret>` QR encoding, 6-digit codes, session nonces
//!   and the LAN discovery beacon (which never carries the secret or code).
//! - [`pake`]: SPAKE2 short-code key exchange used by the desktop pairing UI.
//! - [`pairing`]: expiry- and rate-limited pairing window state machine.
//! - [`lan`]: private/link-local IPv4 responder listener, discovery beacons
//!   and framed handshake/session transport.

pub mod lan;
pub mod pair;
pub mod pairing;
pub mod pake;
pub mod wire;

pub use pairing::{PairingError, PairingPhase, PairingWindow, ShortCodeAccepted};
pub use wire::{sms_lan_session, AudioSeal, CentralHello, Session, WireError};
