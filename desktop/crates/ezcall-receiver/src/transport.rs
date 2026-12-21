//! Transport abstraction shared by the BLE adapter and deterministic mock.

use async_trait::async_trait;
use ezcall_protocol::wire::{frame, FrameReader, WireError};
use std::collections::VecDeque;
use thiserror::Error;
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};

pub const DEFAULT_ATT_PAYLOAD: usize = 20;
pub const MAX_ATT_PAYLOAD: usize = 180;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum TransportError {
    #[error("transport I/O error: {0}")]
    Io(String),
    #[error("transport is closed")]
    Closed,
    #[error("ATT write chunk exceeds negotiated payload ({size} > {max})")]
    ChunkTooLarge { size: usize, max: usize },
    #[error("invalid frame: {0}")]
    Frame(String),
}

impl From<WireError> for TransportError {
    fn from(value: WireError) -> Self {
        Self::Frame(value.to_string())
    }
}

#[async_trait]
pub trait ReceiverTransport: Send {
    /// Next notification/value chunk from the Sender's TX characteristic.
    /// `Ok(None)` means the remote peer disconnected.
    async fn read_chunk(&mut self) -> Result<Option<Vec<u8>>, TransportError>;

    /// One sequential ATT write (write-with-response for control writes).
    async fn write_chunk(&mut self, chunk: &[u8]) -> Result<(), TransportError>;

    /// Maximum ordinary ATT payload for each write. Defaults to the BLE
    /// minimum of 20 data bytes until an MTU is negotiated.
    fn max_write_len(&self) -> usize {
        DEFAULT_ATT_PAYLOAD
    }

    /// Whether the Sender's GATT service exposes the receiver-keys
    /// characteristic (`...ea15`), enabling tagged hello selection.
    fn receiver_keys_present(&self) -> bool {
        false
    }

    async fn disconnect(&mut self) -> Result<(), TransportError>;
}

/// `min(180, mtu - 3)` clamped to the BLE minimum payload, matching
/// `Wire.AudioSeal.gattPayload` and the protocol's control write rule.
pub fn att_payload_limit(mtu: u16) -> usize {
    usize::from(mtu.saturating_sub(3)).clamp(DEFAULT_ATT_PAYLOAD, MAX_ATT_PAYLOAD)
}

/// Split arbitrary bytes into ATT-sized chunks. `max` is clamped to at least
/// one byte so a misconfigured transport cannot loop forever.
pub fn chunks(data: &[u8], max: usize) -> impl Iterator<Item = &[u8]> {
    let max = max.max(1);
    data.chunks(max)
}

/// Wrap a control body with `Wire.frame` and split it into ATT write chunks.
pub fn frame_chunks(body: &[u8], max_write: usize) -> Result<Vec<Vec<u8>>, TransportError> {
    let framed = frame(body)?;
    Ok(chunks(&framed, max_write).map(<[u8]>::to_vec).collect())
}

/// Deterministic in-memory transport pair for tests.
#[derive(Debug, Clone)]
pub struct MockConfig {
    pub max_write_len: usize,
    pub receiver_keys_present: bool,
}

impl Default for MockConfig {
    fn default() -> Self {
        Self {
            max_write_len: DEFAULT_ATT_PAYLOAD,
            receiver_keys_present: false,
        }
    }
}

pub struct MockTransport {
    max_write_len: usize,
    receiver_keys_present: bool,
    read_rx: UnboundedReceiver<Vec<u8>>,
    write_tx: UnboundedSender<Vec<u8>>,
    closed: bool,
}

pub struct MockPeer {
    read_tx: Option<UnboundedSender<Vec<u8>>>,
    write_rx: UnboundedReceiver<Vec<u8>>,
    reader: FrameReader,
    pending: VecDeque<Vec<u8>>,
}

pub fn mock_pair(config: MockConfig) -> (MockTransport, MockPeer) {
    let (read_tx, read_rx) = unbounded_channel();
    let (write_tx, write_rx) = unbounded_channel();
    let max_write_len = config.max_write_len.max(1);
    (
        MockTransport {
            max_write_len,
            receiver_keys_present: config.receiver_keys_present,
            read_rx,
            write_tx,
            closed: false,
        },
        MockPeer {
            read_tx: Some(read_tx),
            write_rx,
            reader: FrameReader::new(),
            pending: VecDeque::new(),
        },
    )
}

impl MockPeer {
    /// Send raw bytes as one notification chunk (can be a partial frame).
    pub fn send_chunk(&self, bytes: impl Into<Vec<u8>>) -> Result<(), TransportError> {
        let Some(tx) = self.read_tx.as_ref() else {
            return Err(TransportError::Closed);
        };
        tx.send(bytes.into()).map_err(|_| TransportError::Closed)
    }

    /// Send one framed body in a single chunk.
    pub fn send_frame(&self, body: &[u8]) -> Result<(), TransportError> {
        self.send_chunk(frame(body)?)
    }

    /// Send one framed body fragmented into chunks of at most `chunk_size`.
    pub fn send_frame_fragmented(
        &self,
        body: &[u8],
        chunk_size: usize,
    ) -> Result<(), TransportError> {
        let framed = frame(body)?;
        for chunk in chunks(&framed, chunk_size) {
            self.send_chunk(chunk.to_vec())?;
        }
        Ok(())
    }

    pub fn send_bytes_fragmented(
        &self,
        bytes: &[u8],
        chunk_size: usize,
    ) -> Result<(), TransportError> {
        for chunk in chunks(bytes, chunk_size) {
            self.send_chunk(chunk.to_vec())?;
        }
        Ok(())
    }

    /// Next complete frame written by the receiver engine.
    pub async fn recv_frame(&mut self) -> Result<Option<Vec<u8>>, TransportError> {
        loop {
            if let Some(body) = self.pending.pop_front() {
                return Ok(Some(body));
            }
            let Some(chunk) = self.write_rx.recv().await else {
                return Ok(None);
            };
            let mut delivered = Vec::new();
            self.reader
                .feed(&chunk, |body| delivered.push(body.to_vec()))?;
            self.pending.extend(delivered);
        }
    }

    /// Simulate the Sender dropping the link.
    pub fn disconnect(&mut self) {
        self.read_tx = None;
    }
}

#[async_trait]
impl ReceiverTransport for MockTransport {
    async fn read_chunk(&mut self) -> Result<Option<Vec<u8>>, TransportError> {
        if self.closed {
            return Ok(None);
        }
        match self.read_rx.recv().await {
            Some(bytes) => Ok(Some(bytes)),
            None => {
                self.closed = true;
                Ok(None)
            }
        }
    }

    async fn write_chunk(&mut self, chunk: &[u8]) -> Result<(), TransportError> {
        if self.closed {
            return Err(TransportError::Closed);
        }
        if chunk.is_empty() {
            return Err(TransportError::Frame("empty ATT write".to_owned()));
        }
        if chunk.len() > self.max_write_len {
            return Err(TransportError::ChunkTooLarge {
                size: chunk.len(),
                max: self.max_write_len,
            });
        }
        self.write_tx
            .send(chunk.to_vec())
            .map_err(|_| TransportError::Closed)
    }

    fn max_write_len(&self) -> usize {
        self.max_write_len
    }

    fn receiver_keys_present(&self) -> bool {
        self.receiver_keys_present
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        self.closed = true;
        Ok(())
    }
}
