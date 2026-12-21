//! Pairing secret storage through the OS keychain (`keyring` crate).
//!
//! Linux: Secret Service (GNOME Keyring / KWallet) over D-Bus.
//! macOS: Keychain. Windows: Credential Manager.
//!
//! Secrets are stored as one credential per pair under the service
//! `app.ezcall.desktop`; the credential payload is a small JSON document with
//! the pairing secret (and optional pending rotation key) Base64url-encoded.
//! Nothing is written to disk by this application itself.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::Zeroize;

pub const SERVICE: &str = "app.ezcall.desktop";
const RECORD_VERSION: u8 = 1;

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("OS keychain unavailable: {0}")]
    Unavailable(String),
    #[error("stored pairing record is invalid")]
    InvalidRecord,
}

#[derive(Serialize, Deserialize)]
struct StoredPairWire {
    v: u8,
    peer: String,
    secret: String,
    next: Option<String>,
    created_at_ms: u64,
}

/// A paired peer's secret material. Zeroized on drop.
#[derive(Zeroize)]
#[zeroize(drop)]
pub struct PairRecord {
    pub peer: String,
    pub secret: [u8; 32],
    pub next: Option<[u8; 32]>,
    #[zeroize(skip)]
    pub created_at_ms: u64,
}

impl PairRecord {
    pub fn new(peer: impl Into<String>, secret: [u8; 32], now_ms: u64) -> Self {
        Self {
            peer: peer.into(),
            secret,
            next: None,
            created_at_ms: now_ms,
        }
    }

    pub fn encode(&self) -> String {
        let wire = StoredPairWire {
            v: RECORD_VERSION,
            peer: self.peer.clone(),
            secret: URL_SAFE_NO_PAD.encode(self.secret),
            next: self.next.map(|key| URL_SAFE_NO_PAD.encode(key)),
            created_at_ms: self.created_at_ms,
        };
        serde_json::to_string(&wire).expect("record serialization cannot fail")
    }

    pub fn decode(raw: &str) -> Result<Self, StoreError> {
        let wire: StoredPairWire =
            serde_json::from_str(raw).map_err(|_| StoreError::InvalidRecord)?;
        if wire.v != RECORD_VERSION || wire.peer.is_empty() || wire.peer.len() > 128 {
            return Err(StoreError::InvalidRecord);
        }
        let secret: [u8; 32] = URL_SAFE_NO_PAD
            .decode(&wire.secret)
            .ok()
            .and_then(|bytes| bytes.try_into().ok())
            .ok_or(StoreError::InvalidRecord)?;
        let next = match wire.next {
            Some(ref encoded) => Some(
                URL_SAFE_NO_PAD
                    .decode(encoded)
                    .ok()
                    .and_then(|bytes| bytes.try_into().ok())
                    .ok_or(StoreError::InvalidRecord)?,
            ),
            None => None,
        };
        Ok(Self {
            peer: wire.peer,
            secret,
            next,
            created_at_ms: wire.created_at_ms,
        })
    }
}

fn entry(peer_id: &str) -> Result<keyring::Entry, StoreError> {
    if peer_id.is_empty() || peer_id.len() > 128 {
        return Err(StoreError::InvalidRecord);
    }
    keyring::Entry::new(SERVICE, &format!("pair:{peer_id}"))
        .map_err(|e| StoreError::Unavailable(e.to_string()))
}

/// Save (or replace) a pairing record in the OS keychain.
pub fn save(peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
    entry(peer_id)?
        .set_password(&record.encode())
        .map_err(|e| StoreError::Unavailable(e.to_string()))
}

/// Load a pairing record from the OS keychain.
pub fn load(peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
    match entry(peer_id)?.get_password() {
        Ok(raw) => PairRecord::decode(&raw).map(Some),
        Err(keyring::Error::NoEntry) => Ok(None),
        Err(e) => Err(StoreError::Unavailable(e.to_string())),
    }
}

/// Delete a pairing record from the OS keychain.
pub fn delete(peer_id: &str) -> Result<(), StoreError> {
    match entry(peer_id)?.delete_credential() {
        Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
        Err(e) => Err(StoreError::Unavailable(e.to_string())),
    }
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn record_round_trip_and_rejects_corruption() {
        let mut record = PairRecord::new("Pixel 9", [7u8; 32], 1234);
        let encoded = record.encode();
        assert!(encoded.contains("\"v\":1"));
        assert!(!encoded.contains("07070707"));
        // Base64url only, no padding or escapes that need extra handling.
        let decoded = PairRecord::decode(&encoded).unwrap();
        assert_eq!(decoded.peer, "Pixel 9");
        assert_eq!(decoded.secret, [7u8; 32]);
        assert_eq!(decoded.next, None);
        assert_eq!(decoded.created_at_ms, 1234);

        record.next = Some([9u8; 32]);
        let decoded = PairRecord::decode(&record.encode()).unwrap();
        assert_eq!(decoded.next, Some([9u8; 32]));

        assert!(PairRecord::decode("not json").is_err());
        assert!(PairRecord::decode(r#"{"v":1,"peer":"x","secret":"AA","next":null,"created_at_ms":0}"#).is_err());
        assert!(PairRecord::decode(r#"{"v":2,"peer":"x","secret":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","next":null,"created_at_ms":0}"#).is_err());
    }
}
