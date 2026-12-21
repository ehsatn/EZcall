//! Pairing credential encoding shared with Android/iOS, plus desktop-only
//! 6-digit code and LAN discovery beacon helpers.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use subtle::ConstantTimeEq;
use thiserror::Error;
use zeroize::Zeroizing;

pub const QR_PREFIX: &str = "xcall:v1:";
pub const SECRET_LEN: usize = 32;
pub const CODE_DIGITS: usize = 6;
pub const NONCE_LEN: usize = 16;
pub const MAX_PEER_ID_BYTES: usize = 128;

/// Validate a peer identifier consistently across LAN, store and commands:
/// 1..=128 UTF-8 bytes and no Unicode control characters.
pub fn validate_peer_id(peer: &str) -> bool {
    !peer.is_empty() && peer.len() <= MAX_PEER_ID_BYTES && !peer.chars().any(char::is_control)
}

/// `xcall:v1:<32 random bytes, unpadded Base64url>` (43 characters).
pub fn encode_qr(secret: &[u8; SECRET_LEN]) -> String {
    format!("{QR_PREFIX}{}", URL_SAFE_NO_PAD.encode(secret))
}

/// Strict parser matching `PairKey.parseQr` and `RelayWire.pairingSecret`:
/// exact length, Base64url alphabet, canonical encoding of exactly 32 bytes.
pub fn parse_qr(value: &str) -> Option<[u8; SECRET_LEN]> {
    let encoded = value.strip_prefix(QR_PREFIX)?;
    if encoded.len() != 43 {
        return None;
    }
    if !encoded
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return None;
    }
    let decoded = Zeroizing::new(URL_SAFE_NO_PAD.decode(encoded).ok()?);
    let secret: [u8; SECRET_LEN] = decoded.as_slice().try_into().ok()?;
    // Reject non-canonical encodings (trailing bits in the last character).
    if URL_SAFE_NO_PAD.encode(secret) != encoded {
        return None;
    }
    Some(secret)
}

/// Fresh 32-byte high-entropy pairing secret.
pub fn random_secret() -> [u8; SECRET_LEN] {
    let mut secret = [0u8; SECRET_LEN];
    OsRng.fill_bytes(&mut secret);
    secret
}

/// Fresh 16-byte desktop session nonce (sent in LAN discovery, not secret).
pub fn random_nonce() -> [u8; NONCE_LEN] {
    let mut nonce = [0u8; NONCE_LEN];
    OsRng.fill_bytes(&mut nonce);
    nonce
}

pub fn encode_nonce(nonce: &[u8; NONCE_LEN]) -> String {
    URL_SAFE_NO_PAD.encode(nonce)
}

pub fn parse_nonce(value: &str) -> Option<[u8; NONCE_LEN]> {
    if value.len() != 22 {
        return None;
    }
    let decoded = URL_SAFE_NO_PAD.decode(value).ok()?;
    let nonce: [u8; NONCE_LEN] = decoded.try_into().ok()?;
    if URL_SAFE_NO_PAD.encode(nonce) != value {
        return None;
    }
    Some(nonce)
}

/// Uniformly random 6-digit code (000000..=999999) using rejection sampling.
pub fn random_code() -> [u8; CODE_DIGITS] {
    const RANGE: u32 = 1_000_000;
    // Largest multiple of RANGE that fits in u32; reject the remainder.
    const LIMIT: u32 = (u32::MAX / RANGE) * RANGE;
    loop {
        let mut bytes = [0u8; 4];
        OsRng.fill_bytes(&mut bytes);
        let value = u32::from_le_bytes(bytes);
        if value < LIMIT {
            let n = value % RANGE;
            return [
                b'0' + (n / 100_000) as u8,
                b'0' + ((n / 10_000) % 10) as u8,
                b'0' + ((n / 1_000) % 10) as u8,
                b'0' + ((n / 100) % 10) as u8,
                b'0' + ((n / 10) % 10) as u8,
                b'0' + (n % 10) as u8,
            ];
        }
    }
}

pub fn format_code(code: &[u8; CODE_DIGITS]) -> String {
    String::from_utf8_lossy(code).into_owned()
}

/// Parse exactly six ASCII digits, preserving leading zeros.
pub fn parse_code(value: &str) -> Option<[u8; CODE_DIGITS]> {
    let bytes = value.as_bytes();
    if bytes.len() != CODE_DIGITS || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    let mut out = [0u8; CODE_DIGITS];
    out.copy_from_slice(bytes);
    Some(out)
}

/// Constant-time comparison of two codes (also requires equal length).
pub fn codes_equal(a: &[u8; CODE_DIGITS], b: &[u8; CODE_DIGITS]) -> bool {
    bool::from(a.ct_eq(b))
}

/// LAN discovery beacon broadcast over UDP. Deliberately carries no pairing
/// secret and no 6-digit code; LAN broadcast is readable by the whole network.
#[derive(Debug, Error, PartialEq, Eq)]
pub enum BeaconError {
    #[error("unsupported beacon version")]
    InvalidVersion,
    #[error("device name must be 1..=64 UTF-8 bytes")]
    InvalidName,
    #[error("port must be nonzero")]
    InvalidPort,
    #[error("invalid session nonce")]
    InvalidNonce,
}

pub const MAX_BEACON_NAME_BYTES: usize = 64;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LanBeacon {
    pub version: u8,
    pub name: String,
    pub port: u16,
    /// Unpadded Base64url of the 16-byte desktop session nonce.
    pub nonce: String,
}

impl LanBeacon {
    /// Build a validated beacon. `name` is limited by UTF-8 byte length
    /// (1..=64 bytes) instead of being silently truncated.
    pub fn new(name: &str, port: u16, nonce: &[u8; NONCE_LEN]) -> Result<Self, BeaconError> {
        let beacon = Self {
            version: 1,
            name: name.to_owned(),
            port,
            nonce: encode_nonce(nonce),
        };
        beacon.validate()?;
        Ok(beacon)
    }

    fn validate(&self) -> Result<(), BeaconError> {
        if self.version != 1 {
            return Err(BeaconError::InvalidVersion);
        }
        if self.name.is_empty() || self.name.len() > MAX_BEACON_NAME_BYTES {
            return Err(BeaconError::InvalidName);
        }
        if self.port == 0 {
            return Err(BeaconError::InvalidPort);
        }
        parse_nonce(&self.nonce).ok_or(BeaconError::InvalidNonce)?;
        Ok(())
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).expect("beacon serialization cannot fail")
    }

    pub fn from_json(json: &str) -> Option<Self> {
        let beacon: Self = serde_json::from_str(json).ok()?;
        beacon.validate().ok()?;
        Some(beacon)
    }
}
