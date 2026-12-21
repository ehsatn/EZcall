use crate::pairing::PairStoreError;
use crate::store::StoreError;
use crate::transport::TransportError;
use thiserror::Error;

#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum ReceiverError {
    #[error("not connected")]
    NotConnected,
    #[error("a link is already connected")]
    AlreadyConnected,
    #[error("no pairing credential is configured")]
    NoPairing,
    #[error("already paired; forget the existing pairing first")]
    AlreadyPaired,
    #[error("{0} is not supported by the connected Sender")]
    Unsupported(&'static str),
    #[error("busy: {0}")]
    Busy(&'static str),
    #[error("invalid input: {0}")]
    InvalidInput(String),
    #[error("not found: {0}")]
    NotFound(String),
    #[error("store error: {0}")]
    Store(String),
    #[error("pairing store error: {0}")]
    PairStore(String),
    #[error("transport error: {0}")]
    Transport(String),
    #[error("protocol error: {0}")]
    Protocol(String),
    #[error("engine actor stopped")]
    ActorStopped,
}

impl From<StoreError> for ReceiverError {
    fn from(value: StoreError) -> Self {
        Self::Store(value.to_string())
    }
}

impl From<PairStoreError> for ReceiverError {
    fn from(value: PairStoreError) -> Self {
        Self::PairStore(value.0)
    }
}

impl From<TransportError> for ReceiverError {
    fn from(value: TransportError) -> Self {
        Self::Transport(value.to_string())
    }
}
