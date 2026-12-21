//! Pairing credential persistence abstraction.
//!
//! Production uses the OS keychain via [`KeychainStore`]. Unit tests inject
//! [`MemoryPairStore`] so they never touch the real OS keychain.

use crate::keychain::{self, PairRecord, PairedDevice, StoreError};
use ezcall_protocol::pair::validate_peer_id;
use std::collections::BTreeMap;
use std::sync::Mutex;
use zeroize::Zeroizing;

pub trait PairStore: Send + Sync {
    fn save(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError>;
    fn load(&self, peer_id: &str) -> Result<Option<PairRecord>, StoreError>;
    fn delete(&self, peer_id: &str) -> Result<(), StoreError>;
    fn list(&self) -> Result<Vec<PairedDevice>, StoreError>;
    /// Replace an existing pair record (including rotated `secret`/`next`
    /// keys) under the same peer id. Defaults to `save` for simple test stores.
    fn replace(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
        self.save(peer_id, record)
    }
}

/// OS keychain-backed store (Secret Service, macOS Keychain, Windows
/// Credential Manager through the `keyring` crate).
#[derive(Debug, Default)]
pub struct KeychainStore;

impl PairStore for KeychainStore {
    fn save(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
        keychain::save(peer_id, record)
    }

    fn load(&self, peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
        keychain::load(peer_id)
    }

    fn delete(&self, peer_id: &str) -> Result<(), StoreError> {
        keychain::delete(peer_id)
    }

    fn list(&self) -> Result<Vec<PairedDevice>, StoreError> {
        keychain::list()
    }

    fn replace(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
        keychain::save_replacing(peer_id, record)
    }
}

/// Test-only in-memory store. Encoded records are zeroized on drop.
#[derive(Default)]
pub struct MemoryPairStore {
    records: Mutex<BTreeMap<String, Zeroizing<String>>>,
}

impl MemoryPairStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn len(&self) -> usize {
        self.records.lock().unwrap_or_else(|e| e.into_inner()).len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

impl PairStore for MemoryPairStore {
    fn save(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
        if !validate_peer_id(peer_id) {
            return Err(StoreError::InvalidRecord);
        }
        record.validate()?;
        if record.peer != peer_id {
            return Err(StoreError::InvalidRecord);
        }
        let encoded = record.encode()?;
        let mut guard = self.records.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(raw) = guard.get(peer_id) {
            let existing = PairRecord::decode(raw.as_str())?;
            if existing.peer != peer_id {
                return Err(StoreError::InvalidRecord);
            }
            if existing.secret != record.secret || existing.next != record.next {
                return Err(StoreError::DuplicatePeer);
            }
        }
        guard.insert(peer_id.to_owned(), encoded);
        Ok(())
    }

    fn load(&self, peer_id: &str) -> Result<Option<PairRecord>, StoreError> {
        if !validate_peer_id(peer_id) {
            return Err(StoreError::InvalidRecord);
        }
        let guard = self.records.lock().unwrap_or_else(|e| e.into_inner());
        match guard.get(peer_id) {
            Some(raw) => {
                let record = PairRecord::decode(raw.as_str())?;
                if record.peer != peer_id {
                    return Err(StoreError::InvalidRecord);
                }
                Ok(Some(record))
            }
            None => Ok(None),
        }
    }

    fn delete(&self, peer_id: &str) -> Result<(), StoreError> {
        if !validate_peer_id(peer_id) {
            return Err(StoreError::InvalidRecord);
        }
        self.records
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(peer_id);
        Ok(())
    }

    fn list(&self) -> Result<Vec<PairedDevice>, StoreError> {
        let guard = self.records.lock().unwrap_or_else(|e| e.into_inner());
        let mut devices = Vec::with_capacity(guard.len());
        for (peer_id, raw) in guard.iter() {
            let record = match PairRecord::decode(raw.as_str()) {
                Ok(record) if record.peer == *peer_id => record,
                // Skip mismatched/corrupt records rather than surfacing them
                // under the wrong account.
                Ok(_) | Err(StoreError::InvalidRecord) => continue,
                Err(error) => return Err(error),
            };
            devices.push(PairedDevice {
                peer: record.peer.clone(),
                created_at_ms: record.created_at_ms,
            });
        }
        devices.sort_by(|a, b| a.peer.cmp(&b.peer));
        Ok(devices)
    }

    fn replace(&self, peer_id: &str, record: &PairRecord) -> Result<(), StoreError> {
        if !validate_peer_id(peer_id) {
            return Err(StoreError::InvalidRecord);
        }
        record.validate()?;
        if record.peer != peer_id {
            return Err(StoreError::InvalidRecord);
        }
        let encoded = record.encode()?;
        self.records
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(peer_id.to_owned(), encoded);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn memory_store_round_trip_list_delete_and_validation() {
        let store = MemoryPairStore::new();
        assert!(store.list().unwrap().is_empty());
        assert!(store.is_empty());

        let record = PairRecord::new("Pixel 9", [7u8; 32], 1234).unwrap();
        store.save("Pixel 9", &record).unwrap();
        assert_eq!(store.len(), 1);
        let loaded = store.load("Pixel 9").unwrap().unwrap();
        assert_eq!(loaded.peer, "Pixel 9");
        assert_eq!(loaded.secret, [7u8; 32]);
        assert_eq!(loaded.created_at_ms, 1234);
        assert!(store.load("missing").unwrap().is_none());

        let second = PairRecord::new("Android", [9u8; 32], 5678).unwrap();
        store.save("Android", &second).unwrap();
        let listed = store.list().unwrap();
        assert_eq!(listed.len(), 2);
        assert_eq!(listed[0].peer, "Android");
        assert_eq!(listed[1].peer, "Pixel 9");
        assert_eq!(listed[1].created_at_ms, 1234);

        // Mismatched/mutated peer ids are rejected at the store boundary.
        let mismatch = PairRecord::new("Pixel 9", [1u8; 32], 0).unwrap();
        assert!(matches!(
            store.save("Other", &mismatch),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(store.delete(""), Err(StoreError::InvalidRecord)));

        store.delete("Pixel 9").unwrap();
        assert!(store.load("Pixel 9").unwrap().is_none());
        assert_eq!(store.list().unwrap().len(), 1);
        // Deleting a missing peer is idempotent.
        store.delete("Pixel 9").unwrap();
    }

    #[test]
    fn memory_store_rejects_duplicate_names_mismatches_and_control_peers() {
        let store = MemoryPairStore::new();
        let first = PairRecord::new("Android", [1u8; 32], 1).unwrap();
        store.save("Android", &first).unwrap();
        let different = PairRecord::new("Android", [2u8; 32], 2).unwrap();
        assert!(matches!(
            store.save("Android", &different),
            Err(StoreError::DuplicatePeer)
        ));
        assert_eq!(store.load("Android").unwrap().unwrap().secret, [1u8; 32]);

        // Idempotent same-secret save updates metadata.
        let same = PairRecord::new("Android", [1u8; 32], 3).unwrap();
        store.save("Android", &same).unwrap();
        assert_eq!(store.load("Android").unwrap().unwrap().created_at_ms, 3);

        assert!(matches!(
            store.load("bad\npeer"),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(
            store.delete("bad\npeer"),
            Err(StoreError::InvalidRecord)
        ));
        assert!(matches!(
            store.save("bad\npeer", &first),
            Err(StoreError::InvalidRecord)
        ));

        // Corrupt/mismatched entry is skipped by list rather than reported
        // under the wrong peer id.
        let other = PairRecord::new("Other", [9u8; 32], 4).unwrap();
        store
            .records
            .lock()
            .unwrap()
            .insert("Peer B".to_owned(), other.encode().unwrap());
        let listed = store.list().unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].peer, "Android");
        assert!(matches!(
            store.load("Peer B"),
            Err(StoreError::InvalidRecord)
        ));
    }
}
