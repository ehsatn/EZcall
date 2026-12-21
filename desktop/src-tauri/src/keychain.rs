//! Pairing secret storage through the OS keychain (`keyring` crate).
//!
//! Linux: Secret Service (GNOME Keyring / KWallet) over D-Bus.
//! macOS: Keychain. Windows: Credential Manager.
//!
//! Secrets are stored as one credential per pair under the service
//! `app.ezcall.desktop`; the credential payload is a small JSON document with
//! the pairing secret (and optional pending rotation key) Base64url-encoded.
//! Nothing is written to disk by this application itself. Secret-bearing
//! strings and decoded buffers are wrapped in `Zeroizing` where the keyring /
//! serde APIs return owned values; the keyring crate itself does not expose
//! zeroizing buffers internally.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::{Zeroize, Zeroizing};

pub const SERVICE: &str = "app.ezcall.desktop";
const RECORD_VERSION: u8 = 1;
pub const MAX_PEER_ID_BYTES: usize = 128;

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

fn validate_peer_id(peer: &str) -> Result<(), StoreError> {
    if peer.is_empty() || peer.len() > MAX_PEER_ID_BYTES {
        return Err(StoreError::InvalidRecord);
    }
    Ok(())
}

impl PairRecord {
    pub fn new(peer: impl Into<String>, secret: [u8; 32], now_ms: u64) -> Result<Self, StoreError> {
        let record = Self {
            peer: peer.into(),
            secret,
            next: None,
            created_at_ms: now_ms,
        };
        record.validate()?;
        Ok(record)
    }

    /// Validate the peer identifier (1..=128 UTF-8 bytes). Secret and `next`
    /// are fixed 32-byte arrays; `None` means no pending rotation key.
    pub fn validate(&self) -> Result<(), StoreError> {
        validate_peer_id(&self.peer)
    }

    /// Encode for keychain storage. Rejects an invalid peer identifier.
    pub fn encode(&self) -> Result<Zeroizing<String>, StoreError> {
        self.validate()?;
        let wire = StoredPairWire {
            v: RECORD_VERSION,
            peer: self.peer.clone(),
            secret: URL_SAFE_NO_PAD.encode(self.secret),
            next: self.next.map(|key| URL_SAFE_NO_PAD.encode(key)),
            created_at_ms: self.created_at_ms,
        };
        let raw = serde_json::to_string(&wire).map_err(|_| StoreError::InvalidRecord)?;
        Ok(Zeroizing::new(raw))
    }

    pub fn decode(raw: &str) -> Result<Self, StoreError> {
        let mut wire: StoredPairWire =
            serde_json::from_str(raw).map_err(|_| StoreError::InvalidRecord)?;
        let result = (|| -> Result<Self, StoreError> {
            if wire.v != RECORD_VERSION {
                return Err(StoreError::InvalidRecord);
            }
            validate_peer_id(&wire.peer)?;
            let secret_bytes = Zeroizing::new(
                URL_SAFE_NO_PAD
                    .decode(&wire.secret)
                    .map_err(|_| StoreError::InvalidRecord)?,
            );
            if secret_bytes.len() != 32 {
                return Err(StoreError::InvalidRecord);
            }
            let mut secret = [0u8; 32];
            secret.copy_from_slice(&secret_bytes);
            let next = match wire.next {
                Some(ref encoded) => {
                    let bytes = Zeroizing::new(
                        URL_SAFE_NO_PAD
                            .decode(encoded)
                            .map_err(|_| StoreError::InvalidRecord)?,
                    );
                    if bytes.len() != 32 {
                        secret.zeroize();
                        return Err(StoreError::InvalidRecord);
                    }
                    let mut key = [0u8; 32];
                    key.copy_from_slice(&bytes);
                    Some(key)
                }
                None => None,
            };
            Ok(Self {
                peer: wire.peer.clone(),
                secret,
                next,
                created_at_ms: wire.created_at_ms,
            })
        })();
        // Wipe Base64url copies held by the deserialized wire struct.
        wire.secret.zeroize();
        if let Some(next) = wire.next.as_mut() {
            next.zeroize();
        }
        result
    }
}

fn entry(peer_id: &str) -> Result<keyring::Entry, StoreError> {
    validate_peer_id(peer_id)?;
    keyring::Entry::new(SERVICE, &format!("pair:{peer_id}"))
        .map_err(|e| StoreError::Unavailable(e.to_string()))
}

/// Save (or replace) a pairing record in the OS keychain. Validates that the
/// record's peer matches the keychain account id before touching the OS.
pub fn save(peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
    validate_peer_id(peer_id)?;
    record.validate()?;
    if record.peer != peer_id {
        return Err(StoreError::InvalidRecord);
    }
    let encoded = record.encode()?;
    entry(peer_id)?
        .set_password(encoded.as_str())
        .map_err(|e| StoreError::Unavailable(e.to_string()))
}

/// Load a pairing record from the OS keychain.
pub fn load(peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
    let raw = match entry(peer_id)?.get_password() {
        Ok(raw) => Zeroizing::new(raw),
        Err(keyring::Error::NoEntry) => return Ok(None),
        Err(e) => return Err(StoreError::Unavailable(e.to_string())),
    };
    PairRecord::decode(raw.as_str()).map(Some)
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
        let mut record = PairRecord::new("Pixel 9", [7u8; 32], 1234).unwrap();
        let encoded = record.encode().unwrap();
        assert!(encoded.contains("\"v\":1"));
        assert!(!encoded.contains("07070707"));
        let decoded = PairRecord::decode(encoded.as_str()).unwrap();
        assert_eq!(decoded.peer, "Pixel 9");
        assert_eq!(decoded.secret, [7u8; 32]);
        assert_eq!(decoded.next, None);
        assert_eq!(decoded.created_at_ms, 1234);

        record.next = Some([9u8; 32]);
        let decoded = PairRecord::decode(record.encode().unwrap().as_str()).unwrap();
        assert_eq!(decoded.next, Some([9u8; 32]));

        assert!(PairRecord::decode("not json").is_err());
        assert!(PairRecord::decode(
            r#"{"v":1,"peer":"x","secret":"AA","next":null,"created_at_ms":0}"#
        )
        .is_err());
        assert!(PairRecord::decode(r#"{"v":2,"peer":"x","secret":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","next":null,"created_at_ms":0}"#).is_err());
        // Truncated or oversized `next` key is rejected.
        let bad_next = r#"{"v":1,"peer":"x","secret":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","next":"AAAA","created_at_ms":0}"#;
        assert!(PairRecord::decode(bad_next).is_err());
    }

    #[test]
    fn peer_validation_is_enforced_by_new_encode_decode_and_save() {
        assert!(PairRecord::new("", [1u8; 32], 0).is_err());
        assert!(PairRecord::new("p".repeat(129), [1u8; 32], 0).is_err());
        let max = "p".repeat(128);
        let ok = PairRecord::new(max, [1u8; 32], 0).unwrap();
        assert_eq!(ok.peer.len(), 128);
        assert!(ok.encode().is_ok());

        // Mutating peer after construction is caught by encode/validate.
        let mut record = PairRecord::new("peer-a", [1u8; 32], 0).unwrap();
        record.peer.clear();
        assert!(record.validate().is_err());
        assert!(record.encode().is_err());
        record.peer = "p".repeat(129);
        assert!(record.encode().is_err());
        record.peer = "peer-a".into();
        assert!(record.encode().is_ok());

        // save() rejects a mismatched or invalid peer id before touching the OS keychain.
        let mismatch = PairRecord::new("peer-b", [1u8; 32], 0).unwrap();
        assert!(matches!(
            save("peer-a", &mismatch),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(
            save("", &mismatch),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(
            save(&"p".repeat(129), &mismatch),
            Err(StoreError::InvalidRecord)
        ));

        // decode enforces the same byte limit.
        let secret_b64 = URL_SAFE_NO_PAD.encode([1u8; 32]);
        let too_long = format!(
            r#"{{"v":1,"peer":"{}","secret":"{secret_b64}","next":null,"created_at_ms":0}}"#,
            "p".repeat(129)
        );
        assert!(PairRecord::decode(&too_long).is_err());
        let empty =
            format!(r#"{{"v":1,"peer":"","secret":"{secret_b64}","next":null,"created_at_ms":0}}"#);
        assert!(PairRecord::decode(&empty).is_err());
    }
}
