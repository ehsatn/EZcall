//! Pairing credential persistence injected by the host application.
//!
//! The desktop app keeps pairing secrets in the OS keychain; this crate only
//! defines the trait and an in-memory implementation for tests.

use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

#[derive(Debug, Error, Clone, PartialEq, Eq)]
#[error("pairing store error: {0}")]
pub struct PairStoreError(pub String);

#[derive(Clone, Zeroize, ZeroizeOnDrop)]
pub struct PairRecord {
    pub secret: [u8; 32],
    pub next: Option<[u8; 32]>,
}

impl std::fmt::Debug for PairRecord {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PairRecord")
            .field("secret", &"[redacted]")
            .field("next", &self.next.as_ref().map(|_| "[redacted]"))
            .finish()
    }
}

impl PairRecord {
    pub fn new(secret: [u8; 32], next: Option<[u8; 32]>) -> Self {
        Self { secret, next }
    }
}

pub trait PairStore: Send {
    fn load(&mut self) -> Result<Option<PairRecord>, PairStoreError>;
    fn save(&mut self, record: &PairRecord) -> Result<(), PairStoreError>;
    fn clear(&mut self) -> Result<(), PairStoreError>;
}

#[derive(Default)]
pub struct MemoryPairStore {
    record: Option<PairRecord>,
}

impl MemoryPairStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_record(secret: [u8; 32], next: Option<[u8; 32]>) -> Self {
        Self {
            record: Some(PairRecord::new(secret, next)),
        }
    }

    pub fn current(&self) -> Option<&PairRecord> {
        self.record.as_ref()
    }
}

impl PairStore for MemoryPairStore {
    fn load(&mut self) -> Result<Option<PairRecord>, PairStoreError> {
        Ok(self.record.clone())
    }

    fn save(&mut self, record: &PairRecord) -> Result<(), PairStoreError> {
        self.record = Some(record.clone());
        Ok(())
    }

    fn clear(&mut self) -> Result<(), PairStoreError> {
        self.record = None;
        Ok(())
    }
}
