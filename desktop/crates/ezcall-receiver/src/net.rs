//! LAN recording transfer client (private/link-local IPv4 only).
//!
//! Mirrors `RecordingLanTransfer.kt` (`RecordingLanClient` / `RecordingLanOffer`):
//! the Receiver connects to one of 1–4 offered on-link TCP endpoints, sends one
//! `Wire.frame` containing an empty payload sealed with `sms_lan_session(key,
//! central=true)`, then reads framed sealed chunks until exactly `bytes`
//! plaintext bytes were received.

use crate::model::is_sha_or_uuid_recording_id;
use crate::store::{RecordingWriter, StoreError};
use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use ezcall_protocol::lan::is_lan_ipv4;
use ezcall_protocol::wire::{self, sms_lan_session, FrameReader, WireError};
use serde_json::Value;
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use thiserror::Error;

pub const MAX_RECORDING_BYTES: u64 = crate::store::MAX_RECORDING_BYTES;
const CONNECT_TIMEOUT: Duration = Duration::from_millis(1_500);
const IO_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RecordingLanOffer {
    pub recording: String,
    pub bytes: u64,
    pub key: [u8; 32],
    pub endpoints: Vec<SocketAddr>,
}

impl RecordingLanOffer {
    /// Parse a `recording_lan` event body. `allow_loopback` is for tests only.
    pub fn parse(value: &Value, allow_loopback: bool) -> Option<Self> {
        let obj = value.as_object()?;
        let recording = obj.get("recording")?.as_str()?.to_owned();
        if !is_sha_or_uuid_recording_id(&recording) {
            return None;
        }
        let bytes = obj.get("bytes")?.as_i64()?;
        if !(1..=MAX_RECORDING_BYTES as i64).contains(&bytes) {
            return None;
        }
        let encoded_key = obj.get("key")?.as_str()?;
        let key_bytes = STANDARD.decode(encoded_key.as_bytes()).ok()?;
        let key: [u8; 32] = key_bytes.try_into().ok()?;
        let list = obj.get("endpoints")?.as_array()?;
        if !(1..=4).contains(&list.len()) {
            return None;
        }
        let mut endpoints: Vec<SocketAddr> = Vec::new();
        for item in list {
            let item = item.as_object()?;
            let host = item.get("host")?.as_str()?;
            let ip: Ipv4Addr = host.parse().ok()?;
            if !is_lan_ipv4(ip) && !(allow_loopback && ip.is_loopback()) {
                return None;
            }
            let port = item.get("port")?.as_i64()?;
            if !(1024..=65_535).contains(&port) {
                return None;
            }
            let endpoint = SocketAddr::new(IpAddr::V4(ip), port as u16);
            if !endpoints.contains(&endpoint) {
                endpoints.push(endpoint);
            }
        }
        if endpoints.is_empty() {
            return None;
        }
        Some(Self {
            recording,
            bytes: bytes as u64,
            key,
            endpoints,
        })
    }
}

#[derive(Debug, Error)]
pub enum NetError {
    #[error("no on-link recording endpoint was reachable")]
    NoEndpoint,
    #[error("network I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("protocol error: {0}")]
    Wire(#[from] WireError),
    #[error("recording transfer size mismatch")]
    SizeMismatch,
    #[error("recording store error: {0}")]
    Store(#[from] StoreError),
    #[error("recording transfer cancelled")]
    Cancelled,
}

/// Connect, authenticate and stream all plaintext chunks into `writer`.
/// The caller owns finishing/aborting the writer after checking the returned
/// byte count.
pub fn fetch_recording_blocking(
    offer: &RecordingLanOffer,
    writer: &mut RecordingWriter,
    allow_loopback: bool,
) -> Result<u64, NetError> {
    fetch_recording_blocking_inner(offer, writer, allow_loopback, None)
}

/// Same as [`fetch_recording_blocking`], but observes a cancellation flag
/// checked between socket reads/chunks so a timed-out or forgotten download
/// stops without waiting for the full transfer.
pub fn fetch_recording_blocking_cancellable(
    offer: &RecordingLanOffer,
    writer: &mut RecordingWriter,
    allow_loopback: bool,
    cancel: &AtomicBool,
) -> Result<u64, NetError> {
    fetch_recording_blocking_inner(offer, writer, allow_loopback, Some(cancel))
}

fn is_cancelled(cancel: Option<&AtomicBool>) -> bool {
    cancel.is_some_and(|flag| flag.load(Ordering::Relaxed))
}

fn fetch_recording_blocking_inner(
    offer: &RecordingLanOffer,
    writer: &mut RecordingWriter,
    allow_loopback: bool,
    cancel: Option<&AtomicBool>,
) -> Result<u64, NetError> {
    for endpoint in &offer.endpoints {
        if is_cancelled(cancel) {
            return Err(NetError::Cancelled);
        }
        let IpAddr::V4(ip) = endpoint.ip() else {
            continue;
        };
        if !is_lan_ipv4(ip) && !(allow_loopback && ip.is_loopback()) {
            continue;
        }
        let Ok(mut stream) = TcpStream::connect_timeout(endpoint, CONNECT_TIMEOUT) else {
            continue;
        };
        let _ = stream.set_nodelay(true);
        let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
        let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
        return stream_recording(offer, writer, &mut stream, cancel);
    }
    Err(NetError::NoEndpoint)
}

fn stream_recording(
    offer: &RecordingLanOffer,
    writer: &mut RecordingWriter,
    stream: &mut TcpStream,
    cancel: Option<&AtomicBool>,
) -> Result<u64, NetError> {
    if is_cancelled(cancel) {
        return Err(NetError::Cancelled);
    }
    let mut session = sms_lan_session(&offer.key, true);
    let proof = session.seal(&[])?;
    let framed_proof = wire::frame(&proof)?;
    stream.write_all(&framed_proof)?;
    stream.flush()?;

    let mut reader = FrameReader::new();
    let mut total: u64 = 0;
    let mut buffer = [0u8; 8 * 1024];
    while total < offer.bytes {
        if is_cancelled(cancel) {
            return Err(NetError::Cancelled);
        }
        let count = stream.read(&mut buffer)?;
        if count == 0 {
            return Err(NetError::SizeMismatch);
        }
        if is_cancelled(cancel) {
            return Err(NetError::Cancelled);
        }
        let mut bodies: Vec<Vec<u8>> = Vec::new();
        reader.feed(&buffer[..count], |body| bodies.push(body.to_vec()))?;
        for body in bodies {
            if is_cancelled(cancel) {
                return Err(NetError::Cancelled);
            }
            let plain = session.open(&body)?;
            if plain.is_empty() || total + plain.len() as u64 > offer.bytes {
                return Err(NetError::SizeMismatch);
            }
            writer.append(&plain)?;
            total += plain.len() as u64;
            if total == offer.bytes {
                break;
            }
        }
    }
    if total != offer.bytes {
        return Err(NetError::SizeMismatch);
    }
    Ok(total)
}
