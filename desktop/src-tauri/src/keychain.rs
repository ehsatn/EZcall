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
//!
//! The public peer index (`pairs:index`) is updated under a process-local
//! mutex so concurrent save/delete calls cannot lose updates. This lock is not
//! cross-process; two desktop processes using the same keychain service are
//! outside the prototype's guarantees.

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine;
use ezcall_protocol::pair::validate_peer_id;
use serde::{Deserialize, Serialize};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};
use zeroize::{Zeroize, Zeroizing};

pub const SERVICE: &str = "app.ezcall.desktop";
const RECORD_VERSION: u8 = 1;
pub const MAX_PEER_ID_BYTES: usize = ezcall_protocol::pair::MAX_PEER_ID_BYTES;

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("OS keychain unavailable: {0}")]
    Unavailable(String),
    #[error("stored pairing record is invalid")]
    InvalidRecord,
    #[error("a different pairing already uses this peer name; unpair it first")]
    DuplicatePeer,
}

/// Public metadata for a paired Android peer (no secret material).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairedDevice {
    pub peer: String,
    pub created_at_ms: u64,
}

#[derive(Serialize, Deserialize)]
struct PairIndexWire {
    v: u8,
    peers: Vec<String>,
}

const INDEX_VERSION: u8 = 1;
const INDEX_ACCOUNT: &str = "pairs:index";
const MAX_INDEX_PEERS: usize = 256;
/// Dedicated keychain account for the 32-byte AES vault key. It is not listed
/// in `pairs:index`, so peer listing/parsing never treats it as a pairing.
pub const VAULT_KEY_ACCOUNT: &str = "vault:key";
const VAULT_KEY_VERSION: u8 = 1;

#[derive(Serialize, Deserialize)]
struct VaultKeyWire {
    v: u8,
    key: String,
}

fn encode_vault_key(key: &[u8; 32]) -> Result<Zeroizing<String>, StoreError> {
    let mut wire = VaultKeyWire {
        v: VAULT_KEY_VERSION,
        key: URL_SAFE_NO_PAD.encode(key),
    };
    let raw = serde_json::to_string(&wire).map_err(|_| StoreError::InvalidRecord);
    wire.key.zeroize();
    raw.map(Zeroizing::new)
}

fn decode_vault_key(raw: &str) -> Result<Zeroizing<[u8; 32]>, StoreError> {
    let mut wire: VaultKeyWire =
        serde_json::from_str(raw).map_err(|_| StoreError::InvalidRecord)?;
    let result = (|| -> Result<Zeroizing<[u8; 32]>, StoreError> {
        if wire.v != VAULT_KEY_VERSION || wire.key.len() != 43 {
            return Err(StoreError::InvalidRecord);
        }
        let decoded = Zeroizing::new(
            URL_SAFE_NO_PAD
                .decode(wire.key.as_bytes())
                .map_err(|_| StoreError::InvalidRecord)?,
        );
        let key: [u8; 32] = decoded
            .as_slice()
            .try_into()
            .map_err(|_| StoreError::InvalidRecord)?;
        if URL_SAFE_NO_PAD.encode(key) != wire.key {
            return Err(StoreError::InvalidRecord);
        }
        Ok(Zeroizing::new(key))
    })();
    wire.key.zeroize();
    result
}

impl PairIndexWire {
    fn decode(raw: &str) -> Result<Vec<String>, StoreError> {
        let wire: Self = serde_json::from_str(raw).map_err(|_| StoreError::InvalidRecord)?;
        if wire.v != INDEX_VERSION || wire.peers.len() > MAX_INDEX_PEERS {
            return Err(StoreError::InvalidRecord);
        }
        let mut seen = std::collections::BTreeSet::new();
        for peer in &wire.peers {
            validate_peer_id(peer)
                .then_some(())
                .ok_or(StoreError::InvalidRecord)?;
            if !seen.insert(peer.clone()) {
                return Err(StoreError::InvalidRecord);
            }
        }
        Ok(wire.peers)
    }

    fn encode(peers: &[String]) -> Result<Zeroizing<String>, StoreError> {
        if peers.len() > MAX_INDEX_PEERS {
            return Err(StoreError::InvalidRecord);
        }
        let mut seen = std::collections::BTreeSet::new();
        for peer in peers {
            validate_peer_id(peer)
                .then_some(())
                .ok_or(StoreError::InvalidRecord)?;
            if !seen.insert(peer.as_str()) {
                return Err(StoreError::InvalidRecord);
            }
        }
        let raw = serde_json::to_string(&Self {
            v: INDEX_VERSION,
            peers: peers.to_vec(),
        })
        .map_err(|_| StoreError::InvalidRecord)?;
        Ok(Zeroizing::new(raw))
    }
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

fn validate_peer(peer: &str) -> Result<(), StoreError> {
    if validate_peer_id(peer) {
        Ok(())
    } else {
        Err(StoreError::InvalidRecord)
    }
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

    /// Validate the peer identifier (1..=128 UTF-8 bytes, no control chars).
    /// Secret and `next` are fixed 32-byte arrays; `None` means no pending
    /// rotation key.
    pub fn validate(&self) -> Result<(), StoreError> {
        validate_peer(&self.peer)
    }

    /// Encode for keychain storage. Rejects an invalid peer identifier and
    /// zeroizes the temporary Base64url strings held by the wire document.
    pub fn encode(&self) -> Result<Zeroizing<String>, StoreError> {
        self.validate()?;
        let mut wire = StoredPairWire {
            v: RECORD_VERSION,
            peer: self.peer.clone(),
            secret: URL_SAFE_NO_PAD.encode(self.secret),
            next: self.next.map(|key| URL_SAFE_NO_PAD.encode(key)),
            created_at_ms: self.created_at_ms,
        };
        let raw = serde_json::to_string(&wire).map_err(|_| StoreError::InvalidRecord);
        wire.secret.zeroize();
        if let Some(next) = wire.next.as_mut() {
            next.zeroize();
        }
        raw.map(Zeroizing::new)
    }

    pub fn decode(raw: &str) -> Result<Self, StoreError> {
        let mut wire: StoredPairWire =
            serde_json::from_str(raw).map_err(|_| StoreError::InvalidRecord)?;
        let result = (|| -> Result<Self, StoreError> {
            if wire.v != RECORD_VERSION {
                return Err(StoreError::InvalidRecord);
            }
            validate_peer(&wire.peer)?;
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

fn peer_account(peer_id: &str) -> String {
    format!("pair:{peer_id}")
}

trait KeychainBackend: Send + Sync {
    fn get(&self, account: &str) -> Result<Option<String>, StoreError>;
    fn set(&self, account: &str, value: &str) -> Result<(), StoreError>;
    fn delete(&self, account: &str) -> Result<(), StoreError>;
}

struct RealBackend;

fn keyring_entry(account: &str) -> Result<keyring::Entry, StoreError> {
    keyring::Entry::new(SERVICE, account).map_err(|e| StoreError::Unavailable(e.to_string()))
}

impl KeychainBackend for RealBackend {
    fn get(&self, account: &str) -> Result<Option<String>, StoreError> {
        match keyring_entry(account)?.get_password() {
            Ok(raw) => Ok(Some(raw)),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(e) => Err(StoreError::Unavailable(e.to_string())),
        }
    }

    fn set(&self, account: &str, value: &str) -> Result<(), StoreError> {
        keyring_entry(account)?
            .set_password(value)
            .map_err(|e| StoreError::Unavailable(e.to_string()))
    }

    fn delete(&self, account: &str) -> Result<(), StoreError> {
        match keyring_entry(account)?.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(e) => Err(StoreError::Unavailable(e.to_string())),
        }
    }
}

/// Process-local lock guarding read-modify-write of `pairs:index` and the
/// check-then-write sequence in `save`.
static INDEX_LOCK: Mutex<()> = Mutex::new(());

/// Process-local lock guarding first-use creation of the vault key.
static VAULT_KEY_LOCK: Mutex<()> = Mutex::new(());

fn lock_index() -> std::sync::MutexGuard<'static, ()> {
    INDEX_LOCK.lock().unwrap_or_else(|e| e.into_inner())
}

fn read_index_with(backend: &dyn KeychainBackend) -> Result<Vec<String>, StoreError> {
    let raw = match backend.get(INDEX_ACCOUNT)? {
        Some(raw) => Zeroizing::new(raw),
        None => return Ok(Vec::new()),
    };
    PairIndexWire::decode(raw.as_str())
}

fn write_index_with(backend: &dyn KeychainBackend, peers: &[String]) -> Result<(), StoreError> {
    let encoded = PairIndexWire::encode(peers)?;
    backend.set(INDEX_ACCOUNT, encoded.as_str())
}

fn load_with(
    backend: &dyn KeychainBackend,
    peer_id: &str,
) -> Result<Option<PairRecord>, StoreError> {
    validate_peer(peer_id)?;
    let raw = match backend.get(&peer_account(peer_id))? {
        Some(raw) => Zeroizing::new(raw),
        None => return Ok(None),
    };
    let record = PairRecord::decode(raw.as_str())?;
    if record.peer != peer_id {
        return Err(StoreError::InvalidRecord);
    }
    Ok(Some(record))
}

fn save_with(
    backend: &dyn KeychainBackend,
    peer_id: &str,
    record: &PairRecord,
) -> Result<(), StoreError> {
    save_with_options(backend, peer_id, record, false)
}

fn save_replacing_with(
    backend: &dyn KeychainBackend,
    peer_id: &str,
    record: &PairRecord,
) -> Result<(), StoreError> {
    save_with_options(backend, peer_id, record, true)
}

fn save_with_options(
    backend: &dyn KeychainBackend,
    peer_id: &str,
    record: &PairRecord,
    allow_replace: bool,
) -> Result<(), StoreError> {
    validate_peer(peer_id)?;
    record.validate()?;
    if record.peer != peer_id {
        return Err(StoreError::InvalidRecord);
    }
    let encoded = record.encode()?;
    let _index_guard = lock_index();
    // Read any existing credential before overwriting so an index failure can
    // restore the previous secret instead of deleting a valid pre-existing
    // record. Also reject a different pairing that only collides by display
    // name; re-saving the identical secret is idempotent. The receiver adapter
    // uses `save_replacing` because protocol rekeying legitimately rotates the
    // secret and pending `next` key under the same device account.
    let existing = match backend.get(&peer_account(peer_id))? {
        Some(raw) => {
            let raw = Zeroizing::new(raw);
            let decoded = PairRecord::decode(raw.as_str())?;
            if decoded.peer != peer_id {
                return Err(StoreError::InvalidRecord);
            }
            if !allow_replace && (decoded.secret != record.secret || decoded.next != record.next) {
                return Err(StoreError::DuplicatePeer);
            }
            Some(raw)
        }
        None => None,
    };
    backend.set(&peer_account(peer_id), encoded.as_str())?;
    let index_result = (|| -> Result<(), StoreError> {
        let mut peers = read_index_with(backend)?;
        if !peers.iter().any(|peer| peer == peer_id) {
            peers.push(peer_id.to_owned());
            write_index_with(backend, &peers)?;
        }
        Ok(())
    })();
    if let Err(error) = index_result {
        // Restore the previous credential when overwriting; only delete the
        // newly written credential when no prior record existed.
        let rollback_result = match existing {
            Some(previous) => backend.set(&peer_account(peer_id), previous.as_str()),
            None => backend.delete(&peer_account(peer_id)),
        };
        return match rollback_result {
            Ok(()) => Err(error),
            Err(rollback_error) => Err(StoreError::Unavailable(format!(
                "{error}; rollback failed: {rollback_error}"
            ))),
        };
    }
    Ok(())
}

fn delete_with(backend: &dyn KeychainBackend, peer_id: &str) -> Result<(), StoreError> {
    validate_peer(peer_id)?;
    let _index_guard = lock_index();
    backend.delete(&peer_account(peer_id))?;
    let mut peers = read_index_with(backend)?;
    if peers.iter().any(|peer| peer == peer_id) {
        peers.retain(|peer| peer != peer_id);
        write_index_with(backend, &peers)?;
    }
    Ok(())
}

fn list_with(backend: &dyn KeychainBackend) -> Result<Vec<PairedDevice>, StoreError> {
    let _index_guard = lock_index();
    let peers = read_index_with(backend)?;
    let mut devices = Vec::new();
    for peer in peers {
        match load_with(backend, &peer) {
            Ok(Some(record)) if record.peer == peer => devices.push(PairedDevice {
                peer: record.peer.clone(),
                created_at_ms: record.created_at_ms,
            }),
            // Missing/mismatched/corrupt records and stale index entries are
            // filtered out instead of surfacing a secret-bearing record for a
            // different account.
            Ok(_) | Err(StoreError::InvalidRecord) => {}
            Err(error) => return Err(error),
        }
    }
    devices.sort_by(|a, b| a.peer.cmp(&b.peer));
    Ok(devices)
}

/// Save (or idempotently re-save) a pairing record in the OS keychain.
/// Validates that the record's peer matches the keychain account id before
/// touching the OS, rejects a different secret under an existing display
/// name, and updates the public peer index atomically under the process lock.
pub fn save(peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
    save_with(&RealBackend, peer_id, record)
}

/// Replace an existing receiver pairing record (or create it when absent).
/// Used by the BLE receiver core because protocol rekeying rotates the secret
/// and pending `next` key under the same device account. The peer id must
/// still match `record.peer`.
pub fn save_replacing(peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
    save_replacing_with(&RealBackend, peer_id, record)
}

fn load_vault_key_with(
    backend: &dyn KeychainBackend,
    generate: impl FnOnce() -> [u8; 32],
) -> Result<Zeroizing<[u8; 32]>, StoreError> {
    let _guard = VAULT_KEY_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(raw) = backend.get(VAULT_KEY_ACCOUNT)? {
        let raw = Zeroizing::new(raw);
        return decode_vault_key(raw.as_str());
    }
    let key = Zeroizing::new(generate());
    let encoded = encode_vault_key(&key)?;
    backend.set(VAULT_KEY_ACCOUNT, encoded.as_str())?;
    Ok(key)
}

/// Load the vault key from the OS keychain, creating and storing a fresh
/// random 32-byte key on first use. The key is never returned in errors.
pub fn load_or_create_vault_key() -> Result<Zeroizing<[u8; 32]>, StoreError> {
    load_vault_key_with(&RealBackend, ezcall_protocol::pair::random_secret)
}

/// Load a pairing record from the OS keychain, rejecting mismatched peer data.
pub fn load(peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
    load_with(&RealBackend, peer_id)
}

/// Delete a pairing record from the OS keychain and remove it from the index.
/// If index repair fails after the credential is gone, `list` filters the
/// stale entry and a later delete repairs the index.
pub fn delete(peer_id: &str) -> Result<(), StoreError> {
    delete_with(&RealBackend, peer_id)
}

/// List public metadata for stored pairings. Each record is loaded one at a
/// time and zeroized when it drops so mismatched/corrupt records can be
/// rejected; stale index entries are filtered out.
pub fn list() -> Result<Vec<PairedDevice>, StoreError> {
    list_with(&RealBackend)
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
    use std::collections::HashMap;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;

    #[derive(Default)]
    struct FakeBackend {
        entries: Mutex<HashMap<String, String>>,
        fail_index_write: AtomicBool,
        fail_credential_delete: AtomicBool,
    }

    impl FakeBackend {
        fn get_raw(&self, account: &str) -> Option<String> {
            self.entries.lock().unwrap().get(account).cloned()
        }

        fn set_raw(&self, account: &str, value: &str) {
            self.entries
                .lock()
                .unwrap()
                .insert(account.to_owned(), value.to_owned());
        }

        fn remove_raw(&self, account: &str) {
            self.entries.lock().unwrap().remove(account);
        }
    }

    impl KeychainBackend for FakeBackend {
        fn get(&self, account: &str) -> Result<Option<String>, StoreError> {
            Ok(self.get_raw(account))
        }

        fn set(&self, account: &str, value: &str) -> Result<(), StoreError> {
            if account == INDEX_ACCOUNT && self.fail_index_write.load(Ordering::SeqCst) {
                return Err(StoreError::Unavailable("injected index failure".to_owned()));
            }
            self.set_raw(account, value);
            Ok(())
        }

        fn delete(&self, account: &str) -> Result<(), StoreError> {
            if account != INDEX_ACCOUNT && self.fail_credential_delete.load(Ordering::SeqCst) {
                return Err(StoreError::Unavailable(
                    "injected credential delete failure".to_owned(),
                ));
            }
            self.remove_raw(account);
            Ok(())
        }
    }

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
        assert!(PairRecord::new("bad\npeer", [1u8; 32], 0).is_err());
        assert!(PairRecord::new("bad\0peer", [1u8; 32], 0).is_err());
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

        // decode enforces the same byte limit and rejects control characters.
        let secret_b64 = URL_SAFE_NO_PAD.encode([1u8; 32]);
        let too_long = format!(
            r#"{{"v":1,"peer":"{}","secret":"{secret_b64}","next":null,"created_at_ms":0}}"#,
            "p".repeat(129)
        );
        assert!(PairRecord::decode(&too_long).is_err());
        let empty =
            format!(r#"{{"v":1,"peer":"","secret":"{secret_b64}","next":null,"created_at_ms":0}}"#);
        assert!(PairRecord::decode(&empty).is_err());
        let control = format!(
            r#"{{"v":1,"peer":"a\nb","secret":"{secret_b64}","next":null,"created_at_ms":0}}"#
        );
        assert!(PairRecord::decode(&control).is_err());

        let fake = FakeBackend::default();
        let record = PairRecord::new("peer-a", [1u8; 32], 0).unwrap();
        assert!(save_with(&fake, "peer-a", &record).is_ok());
        assert!(matches!(
            load_with(&fake, "bad\npeer"),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(
            save_with(&fake, "peer-a", &mismatch),
            Err(StoreError::InvalidRecord)
        ));
    }

    #[test]
    fn peer_index_encoding_is_validated() {
        let peers = vec!["Peer A".to_owned(), "Peer B".to_owned()];
        let raw = PairIndexWire::encode(&peers).unwrap();
        assert_eq!(PairIndexWire::decode(raw.as_str()).unwrap(), peers);
        assert!(PairIndexWire::encode(&[]).is_ok());
        assert!(PairIndexWire::encode(&["".to_owned()]).is_err());
        assert!(PairIndexWire::encode(&["p".repeat(129)]).is_err());
        assert!(PairIndexWire::encode(&["bad\npeer".to_owned()]).is_err());
        assert!(PairIndexWire::encode(&["dup".to_owned(), "dup".to_owned()]).is_err());
        let many = vec!["p".to_owned(); MAX_INDEX_PEERS + 1];
        assert!(PairIndexWire::encode(&many).is_err());

        assert!(PairIndexWire::decode(r#"{"v":2,"peers":[]}"#).is_err());
        assert!(PairIndexWire::decode(r#"{"v":1,"peers":[""]}"#).is_err());
        assert!(PairIndexWire::decode(r#"{"v":1,"peers":["a","a"]}"#).is_err());
        assert!(PairIndexWire::decode("not json").is_err());
    }

    #[test]
    fn save_index_failure_restores_existing_peer_and_rolls_back_new_peers() {
        let fake = FakeBackend::default();
        let first = PairRecord::new("Pixel 9", [7u8; 32], 1000).unwrap();
        save_with(&fake, "Pixel 9", &first).unwrap();
        let original_raw = fake.get_raw("pair:Pixel 9").unwrap();
        // Simulate a missing index entry so the next save must update the index.
        fake.remove_raw(INDEX_ACCOUNT);
        fake.fail_index_write.store(true, Ordering::SeqCst);
        // Same secret, updated timestamp: the credential write succeeds before
        // the index write fails, so rollback must restore the previous record.
        let updated = PairRecord::new("Pixel 9", [7u8; 32], 2000).unwrap();
        let error = save_with(&fake, "Pixel 9", &updated).unwrap_err();
        assert!(matches!(error, StoreError::Unavailable(_)));
        assert_eq!(
            fake.get_raw("pair:Pixel 9").as_deref(),
            Some(original_raw.as_str())
        );
        assert_eq!(fake.get_raw(INDEX_ACCOUNT), None);

        // A brand new peer is deleted on index failure; existing peers stay.
        let new_peer = PairRecord::new("Second", [8u8; 32], 3000).unwrap();
        let error = save_with(&fake, "Second", &new_peer).unwrap_err();
        assert!(matches!(error, StoreError::Unavailable(_)));
        assert!(fake.get_raw("pair:Second").is_none());
        assert!(fake.get_raw("pair:Pixel 9").is_some());
    }

    #[test]
    fn duplicate_display_names_with_different_secret_are_rejected_and_idempotent_save_works() {
        let fake = FakeBackend::default();
        let first = PairRecord::new("Android", [1u8; 32], 10).unwrap();
        save_with(&fake, "Android", &first).unwrap();
        let different = PairRecord::new("Android", [2u8; 32], 20).unwrap();
        assert!(matches!(
            save_with(&fake, "Android", &different),
            Err(StoreError::DuplicatePeer)
        ));
        // Original secret stays intact.
        let loaded = load_with(&fake, "Android").unwrap().unwrap();
        assert_eq!(loaded.secret, [1u8; 32]);
        assert_eq!(loaded.created_at_ms, 10);

        let same_secret = PairRecord::new("Android", [1u8; 32], 30).unwrap();
        save_with(&fake, "Android", &same_secret).unwrap();
        let loaded = load_with(&fake, "Android").unwrap().unwrap();
        assert_eq!(loaded.created_at_ms, 30);
        assert_eq!(list_with(&fake).unwrap().len(), 1);
    }

    #[test]
    fn load_list_skip_mismatched_records_and_delete_filters_stale_index() {
        let fake = FakeBackend::default();
        let record = PairRecord::new("Peer A", [3u8; 32], 10).unwrap();
        save_with(&fake, "Peer A", &record).unwrap();
        // Store a valid record of a different peer under Peer A's account.
        let other = PairRecord::new("Other", [4u8; 32], 20).unwrap();
        fake.set_raw("pair:Peer A", other.encode().unwrap().as_str());
        assert!(matches!(
            load_with(&fake, "Peer A"),
            Err(StoreError::InvalidRecord)
        ));
        // Index contains mismatched and missing entries; list filters both.
        let mut peers = vec!["Peer A".to_owned(), "Ghost".to_owned()];
        write_index_with(&fake, &peers).unwrap();
        assert!(list_with(&fake).unwrap().is_empty());

        // Restore a valid record, then make index repair fail on delete.
        fake.set_raw("pair:Peer A", record.encode().unwrap().as_str());
        peers = vec!["Peer A".to_owned(), "Ghost".to_owned()];
        write_index_with(&fake, &peers).unwrap();
        fake.fail_index_write.store(true, Ordering::SeqCst);
        assert!(delete_with(&fake, "Peer A").is_err());
        assert!(fake.get_raw("pair:Peer A").is_none());
        // Stale index is filtered even before repair.
        assert!(list_with(&fake).unwrap().is_empty());
        // Credential delete error does not remove the index or report success.
        fake.fail_index_write.store(false, Ordering::SeqCst);
        save_with(
            &fake,
            "Peer B",
            &PairRecord::new("Peer B", [5u8; 32], 30).unwrap(),
        )
        .unwrap();
        fake.fail_credential_delete.store(true, Ordering::SeqCst);
        assert!(delete_with(&fake, "Peer B").is_err());
        assert!(list_with(&fake)
            .unwrap()
            .iter()
            .any(|device| device.peer == "Peer B"));
    }

    #[test]
    fn concurrent_save_and_delete_keep_index_consistent() {
        let fake = Arc::new(FakeBackend::default());
        let mut handles = Vec::new();
        for index in 0..8u8 {
            let fake = fake.clone();
            handles.push(std::thread::spawn(move || {
                let peer = format!("Peer {index}");
                let record =
                    PairRecord::new(peer.clone(), [index.wrapping_add(1); 32], index as u64)
                        .unwrap();
                save_with(fake.as_ref(), &peer, &record).unwrap();
            }));
        }
        for handle in handles {
            handle.join().unwrap();
        }
        let listed = list_with(fake.as_ref()).unwrap();
        assert_eq!(listed.len(), 8);
        let peers = read_index_with(fake.as_ref()).unwrap();
        assert_eq!(peers.len(), 8);

        let mut handles = Vec::new();
        for index in 0..4u8 {
            let fake = fake.clone();
            handles.push(std::thread::spawn(move || {
                delete_with(fake.as_ref(), &format!("Peer {index}")).unwrap();
            }));
        }
        for handle in handles {
            handle.join().unwrap();
        }
        let listed = list_with(fake.as_ref()).unwrap();
        assert_eq!(listed.len(), 4);
        assert!(listed
            .iter()
            .all(|device| !device.peer.starts_with("Peer 0")
                && !device.peer.starts_with("Peer 1")
                && !device.peer.starts_with("Peer 2")
                && !device.peer.starts_with("Peer 3")));
        assert_eq!(read_index_with(fake.as_ref()).unwrap().len(), 4);
    }

    #[test]
    fn vault_key_is_created_once_validated_and_ignored_by_peer_index() {
        let fake = FakeBackend::default();
        let first = load_vault_key_with(&fake, || [0x5a; 32]).unwrap();
        assert_eq!(*first, [0x5a; 32]);
        let stored = fake.get_raw(VAULT_KEY_ACCOUNT).expect("vault key stored");
        assert!(stored.contains("\"v\":1"));
        assert!(!stored.contains("5a5a"));

        // A second load returns the stored key rather than generating another.
        let second = load_vault_key_with(&fake, || [0x77; 32]).unwrap();
        assert_eq!(*second, [0x5a; 32]);

        // The vault key is not a peer and does not appear in the peer index.
        let record = PairRecord::new("Pixel 9", [7u8; 32], 1234).unwrap();
        save_with(&fake, "Pixel 9", &record).unwrap();
        let listed = list_with(&fake).unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].peer, "Pixel 9");
        assert_eq!(read_index_with(&fake).unwrap(), vec!["Pixel 9".to_owned()]);
        assert!(matches!(load_with(&fake, VAULT_KEY_ACCOUNT), Ok(None)));

        // Corrupt/wrong-version vault key entries are rejected, never replaced.
        fake.set_raw(VAULT_KEY_ACCOUNT, "not json");
        assert!(matches!(
            load_vault_key_with(&fake, || [0x88; 32]),
            Err(StoreError::InvalidRecord)
        ));
        fake.set_raw(VAULT_KEY_ACCOUNT, r#"{"v":1,"key":"AAAA"}"#);
        assert!(matches!(
            load_vault_key_with(&fake, || [0x88; 32]),
            Err(StoreError::InvalidRecord)
        ));

        // Keychain availability failures surface as readable errors.
        struct Offline;
        impl KeychainBackend for Offline {
            fn get(&self, _account: &str) -> Result<Option<String>, StoreError> {
                Err(StoreError::Unavailable("secret service offline".to_owned()))
            }
            fn set(&self, _account: &str, _value: &str) -> Result<(), StoreError> {
                Err(StoreError::Unavailable("secret service offline".to_owned()))
            }
            fn delete(&self, _account: &str) -> Result<(), StoreError> {
                Err(StoreError::Unavailable("secret service offline".to_owned()))
            }
        }
        let error = load_vault_key_with(&Offline, || [1u8; 32]).unwrap_err();
        assert!(error.to_string().contains("secret service offline"));
    }

    #[test]
    fn replace_updates_rotation_keys_without_changing_duplicate_save_rules() {
        let fake = FakeBackend::default();
        let initial = PairRecord::new("Pixel 9", [1u8; 32], 10).unwrap();
        save_with(&fake, "Pixel 9", &initial).unwrap();
        let rotated = PairRecord::new("Pixel 9", [2u8; 32], 20).unwrap();
        // Plain save still rejects a different secret under the same name.
        assert!(matches!(
            save_with(&fake, "Pixel 9", &rotated),
            Err(StoreError::DuplicatePeer)
        ));
        save_replacing_with(&fake, "Pixel 9", &rotated).unwrap();
        let loaded = load_with(&fake, "Pixel 9").unwrap().unwrap();
        assert_eq!(loaded.secret, [2u8; 32]);
        assert_eq!(loaded.created_at_ms, 20);
        assert_eq!(read_index_with(&fake).unwrap(), vec!["Pixel 9".to_owned()]);
        // Replace still requires matching peer metadata and creates missing records.
        let mismatch = PairRecord::new("Other", [3u8; 32], 30).unwrap();
        assert!(matches!(
            save_replacing_with(&fake, "Pixel 9", &mismatch),
            Err(StoreError::InvalidRecord)
        ));
        let fresh = PairRecord::new("New Peer", [4u8; 32], 40).unwrap();
        save_replacing_with(&fake, "New Peer", &fresh).unwrap();
        assert_eq!(list_with(&fake).unwrap().len(), 2);
    }
}
