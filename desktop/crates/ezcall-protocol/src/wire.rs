//! Wire-compatible cryptography for EZcall protocol v1.
//!
//! Mirrors `android/shared/src/main/java/app/ezcall/android/Wire.kt` and
//! `ios/ezcall/RelayWire.swift`. Fixed interoperability vectors live in
//! `tests/protocol-v1.json` and `tests/protocol-scenario.json` at the repo root.

use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use hkdf::Hkdf;
use hmac::{Hmac, Mac};
use p256::ecdh::diffie_hellman;
use p256::elliptic_curve::sec1::ToEncodedPoint;
use p256::{PublicKey, SecretKey};
use rand::rngs::OsRng;
use sha2::Sha256;
use subtle::ConstantTimeEq;
use thiserror::Error;
use zeroize::{Zeroize, ZeroizeOnDrop};

pub const MAX_FRAME: usize = 65_536;
pub const KEY_LEN: usize = 32;
/// `03 || counter(8) || ciphertext || tag(16)`
pub const SESSION_OVERHEAD: usize = 25;
pub const AUDIO_MAX: usize = 1_024;
pub const AUDIO_OVERHEAD: usize = 21;

pub const DIRECTION_ANDROID_TO_RECEIVER: u32 = 1;
pub const DIRECTION_RECEIVER_TO_ANDROID: u32 = 2;

pub const LABEL_KDF: &[u8] = b"xcall/v1/kdf";
pub const LABEL_C2A: &[u8] = b"xcall/v1/c2a";
pub const LABEL_A2C: &[u8] = b"xcall/v1/a2c";
pub const LABEL_NEXT: &[u8] = b"xcall/v1/next";
pub const LABEL_ANDROID_PROOF: &[u8] = b"xcall/v1/android";
pub const LABEL_RECEIVER_TAG: &[u8] = b"xcall/v1/receiver";
pub const LABEL_SMS_LAN_C2A: &[u8] = b"xcall/v1/sms-lan/c2a";
pub const LABEL_SMS_LAN_A2C: &[u8] = b"xcall/v1/sms-lan/a2c";

const SESSION_PACKET: u8 = 3;
const AUDIO_PACKET: u8 = 5;

type HmacSha256 = Hmac<Sha256>;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum WireError {
    #[error("malformed input")]
    Malformed,
    #[error("invalid P-256 public key")]
    InvalidPublicKey,
    #[error("proof verification failed")]
    ProofMismatch,
    #[error("unexpected counter")]
    CounterMismatch,
    #[error("authentication failed")]
    AuthenticationFailed,
    #[error("frame length out of range")]
    InvalidFrameLength,
    #[error("counter exhausted")]
    CounterExhausted,
    #[error("session is closed after a failure")]
    SessionClosed,
    #[error("invalid UTF-8")]
    InvalidUtf8,
    #[error("cryptographic operation failed")]
    Crypto,
}

/// HMAC-SHA256 helper matching `Wire.hmac`.
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(key).expect("HMAC accepts any key length");
    mac.update(data);
    mac.finalize().into_bytes().into()
}

/// Constant-time byte comparison (length must match for equality).
pub fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.ct_eq(b).into()
}

/// Generate 32 random bytes from the OS CSPRNG.
pub fn random_key() -> [u8; 32] {
    let mut key = [0u8; 32];
    rand::RngCore::fill_bytes(&mut OsRng, &mut key);
    key
}

#[derive(Zeroize, ZeroizeOnDrop)]
pub struct DerivedKeys {
    pub c2a: [u8; 32],
    pub a2c: [u8; 32],
    pub next: [u8; 32],
}

impl std::fmt::Debug for DerivedKeys {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DerivedKeys")
            .field("c2a", &"[redacted]")
            .field("a2c", &"[redacted]")
            .field("next", &"[redacted]")
            .finish()
    }
}

/// Derive the directional session keys and the rotation key.
///
/// Salt = HMAC-SHA256(psk, "xcall/v1/kdf" || client || server);
/// PRK  = HMAC-SHA256(salt, ecdh_shared);
/// keys = HKDF-Expand(PRK, info_label, 32) for c2a / a2c / next.
///
/// This is identical to `Wire.derive` in Kotlin (single-block HKDF expand is
/// `HMAC(PRK, info || 0x01)`). Temporary salt/PRK buffers are zeroized before
/// returning; the returned [`DerivedKeys`] zeroizes itself on drop.
pub fn derive_keys(
    psk: &[u8],
    shared: &[u8],
    client: &[u8],
    server: &[u8],
) -> Result<DerivedKeys, WireError> {
    let mut salt_input = Vec::with_capacity(LABEL_KDF.len() + client.len() + server.len());
    salt_input.extend_from_slice(LABEL_KDF);
    salt_input.extend_from_slice(client);
    salt_input.extend_from_slice(server);
    let mut salt = hmac_sha256(psk, &salt_input);
    salt_input.zeroize();
    let mut prk = hmac_sha256(&salt, shared);
    salt.zeroize();
    let mut keys = DerivedKeys {
        c2a: [0u8; 32],
        a2c: [0u8; 32],
        next: [0u8; 32],
    };
    let result = (|| -> Result<(), WireError> {
        let hk = Hkdf::<Sha256>::from_prk(&prk).map_err(|_| WireError::Crypto)?;
        hk.expand(LABEL_C2A, &mut keys.c2a)
            .map_err(|_| WireError::Crypto)?;
        hk.expand(LABEL_A2C, &mut keys.a2c)
            .map_err(|_| WireError::Crypto)?;
        hk.expand(LABEL_NEXT, &mut keys.next)
            .map_err(|_| WireError::Crypto)?;
        Ok(())
    })();
    prk.zeroize();
    result?;
    Ok(keys)
}

/// Parse and validate a 65-byte uncompressed SEC1 P-256 public key.
pub fn parse_public_key(bytes: &[u8]) -> Result<PublicKey, WireError> {
    if bytes.len() != 65 || bytes[0] != 4 {
        return Err(WireError::InvalidPublicKey);
    }
    PublicKey::from_sec1_bytes(bytes).map_err(|_| WireError::InvalidPublicKey)
}

fn encode_public_key(key: &PublicKey) -> [u8; 65] {
    let point = key.to_encoded_point(false);
    let bytes = point.as_bytes();
    let mut out = [0u8; 65];
    out.copy_from_slice(bytes);
    out
}

/// Raw 32-byte ECDH x-coordinate for a local secret scalar and peer public key.
pub fn ecdh_shared(local_secret: &[u8; 32], peer_public: &[u8; 65]) -> Result<[u8; 32], WireError> {
    let secret = SecretKey::from_slice(local_secret).map_err(|_| WireError::InvalidPublicKey)?;
    let peer = parse_public_key(peer_public)?;
    let shared = diffie_hellman(secret.to_nonzero_scalar(), peer.as_affine());
    let mut out = [0u8; 32];
    out.copy_from_slice(shared.raw_secret_bytes().as_slice());
    Ok(out)
}

/// `proof = HMAC-SHA256(psk, "xcall/v1/android" || client || server)`
pub fn android_proof(psk: &[u8], client: &[u8; 65], server: &[u8; 65]) -> [u8; 32] {
    let mut data = Vec::with_capacity(LABEL_ANDROID_PROOF.len() + 130);
    data.extend_from_slice(LABEL_ANDROID_PROOF);
    data.extend_from_slice(client);
    data.extend_from_slice(server);
    hmac_sha256(psk, &data)
}

/// `tag = first 16 bytes of HMAC-SHA256(psk, "xcall/v1/receiver" || 01 || client)`
pub fn receiver_tag(psk: &[u8], request: &[u8; 66]) -> [u8; 16] {
    let mut data = Vec::with_capacity(LABEL_RECEIVER_TAG.len() + 66);
    data.extend_from_slice(LABEL_RECEIVER_TAG);
    data.extend_from_slice(request);
    let mac = hmac_sha256(psk, &data);
    let mut tag = [0u8; 16];
    tag.copy_from_slice(&mac[..16]);
    tag
}

/// Append one or two receiver tags to a 66-byte client hello.
pub fn receiver_hello(request: &[u8], keys: &[&[u8; 32]]) -> Result<Vec<u8>, WireError> {
    if request.len() != 66 || request[0] != 1 || keys.is_empty() || keys.len() > 2 {
        return Err(WireError::Malformed);
    }
    let request_arr: &[u8; 66] = request.try_into().map_err(|_| WireError::Malformed)?;
    parse_public_key(&request[1..66])?;
    let mut out = Vec::with_capacity(66 + 16 * keys.len());
    out.extend_from_slice(request);
    for key in keys {
        out.extend_from_slice(&receiver_tag(*key, request_arr));
    }
    Ok(out)
}

/// Parse a client hello of exact length 66 (untagged), 82 (one receiver tag)
/// or 98 (two tags), validate its `01` prefix and P-256 public key.
fn parse_client_hello(incoming: &[u8]) -> Result<[u8; 65], WireError> {
    if !matches!(incoming.len(), 66 | 82 | 98) || incoming[0] != 1 {
        return Err(WireError::Malformed);
    }
    let client: [u8; 65] = incoming[1..66]
        .try_into()
        .map_err(|_| WireError::Malformed)?;
    parse_public_key(&client)?;
    Ok(client)
}

/// Check whether an 82- or 98-byte receiver hello is a well-formed client
/// hello (`01 || valid P-256 point` plus one or two 16-byte tags) carrying the
/// tag for `secret`.
pub fn matches_receiver_hello(secret: &[u8; 32], request: &[u8]) -> bool {
    if request.len() != 82 && request.len() != 98 {
        return false;
    }
    let Ok(base): Result<&[u8; 66], _> = request[..66].try_into() else {
        return false;
    };
    if base[0] != 1 || parse_public_key(&base[1..66]).is_err() {
        return false;
    }
    let tag = receiver_tag(secret, base);
    request[66..]
        .as_chunks::<16>()
        .0
        .iter()
        .any(|candidate| ct_eq(&tag, candidate))
}

/// Receiver/central initiated handshake. Request is `01 || c` (66 bytes).
pub struct CentralHello {
    secret: SecretKey,
    client: [u8; 65],
}

impl CentralHello {
    /// Generate a fresh ephemeral key pair.
    pub fn generate() -> Self {
        let secret = SecretKey::random(&mut OsRng);
        let client = encode_public_key(&secret.public_key());
        Self { secret, client }
    }

    /// Deterministic key from a 32-byte scalar. Exposed for interoperability
    /// vectors only; production callers must use [`CentralHello::generate`].
    pub fn from_scalar(scalar: &[u8; 32]) -> Result<Self, WireError> {
        let secret = SecretKey::from_slice(scalar).map_err(|_| WireError::InvalidPublicKey)?;
        let client = encode_public_key(&secret.public_key());
        Ok(Self { secret, client })
    }

    /// `01 || c`
    pub fn request(&self) -> [u8; 66] {
        let mut out = [0u8; 66];
        out[0] = 1;
        out[1..].copy_from_slice(&self.client);
        out
    }

    /// Client public key `c` (65 bytes, uncompressed SEC1).
    pub fn public_key(&self) -> [u8; 65] {
        self.client
    }

    /// Verify `02 || s || mac`, perform ECDH and derive the session.
    pub fn accept(&self, psk: &[u8], reply: &[u8]) -> Result<Session, WireError> {
        if reply.len() != 98 || reply[0] != 2 {
            return Err(WireError::Malformed);
        }
        let server: [u8; 65] = reply[1..66].try_into().map_err(|_| WireError::Malformed)?;
        let server_key = parse_public_key(&server)?;
        let expected = android_proof(psk, &self.client, &server);
        if !ct_eq(&expected, &reply[66..98]) {
            return Err(WireError::ProofMismatch);
        }
        let shared = diffie_hellman(self.secret.to_nonzero_scalar(), server_key.as_affine());
        let mut shared_bytes = [0u8; 32];
        shared_bytes.copy_from_slice(shared.raw_secret_bytes().as_slice());
        let keys = derive_keys(psk, &shared_bytes, &self.client, &server)?;
        shared_bytes.zeroize();
        Ok(Session::from_keys(keys, true))
    }

    /// Try each pairing key in order and return the index of the key whose
    /// proof matched together with the derived session. Mirrors the Android
    /// receiver trying its current secret and pending rotation candidate.
    pub fn accept_any(&self, psks: &[&[u8]], reply: &[u8]) -> Result<(usize, Session), WireError> {
        let mut last_error = WireError::ProofMismatch;
        for (index, psk) in psks.iter().enumerate() {
            match self.accept(psk, reply) {
                Ok(session) => return Ok((index, session)),
                Err(WireError::Malformed) => return Err(WireError::Malformed),
                Err(WireError::InvalidPublicKey) => return Err(WireError::InvalidPublicKey),
                Err(WireError::ProofMismatch) => last_error = WireError::ProofMismatch,
                Err(error) => last_error = error,
            }
        }
        Err(last_error)
    }
}

/// Directional LAN session derived from a one-use or per-pair key.
/// `central = true` (Receiver side) sends with `c2a` and receives with `a2c`.
pub fn sms_lan_session(key: &[u8; 32], central: bool) -> Session {
    let c2a = hmac_sha256(key, LABEL_SMS_LAN_C2A);
    let a2c = hmac_sha256(key, LABEL_SMS_LAN_A2C);
    let (receive, send) = if central { (a2c, c2a) } else { (c2a, a2c) };
    Session::from_directional_keys(receive, send)
}

/// Android/Sender side of the handshake: parse `01 || c` and reply with
/// `02 || s || mac` plus the derived session. `incoming` must be exactly 66
/// (untagged), 82 (one receiver tag) or 98 (two tags) bytes with a `01` prefix
/// and a valid P-256 public key; trailing garbage is rejected.
pub fn make_hello(psk: &[u8], incoming: &[u8]) -> Result<([u8; 98], Session), WireError> {
    let secret = SecretKey::random(&mut OsRng);
    make_hello_with_secret(psk, incoming, &secret)
}

fn make_hello_with_secret(
    psk: &[u8],
    incoming: &[u8],
    secret: &SecretKey,
) -> Result<([u8; 98], Session), WireError> {
    let client = parse_client_hello(incoming)?;
    let client_key = parse_public_key(&client)?;
    let server = encode_public_key(&secret.public_key());
    let shared = diffie_hellman(secret.to_nonzero_scalar(), client_key.as_affine());
    let mut shared_bytes = [0u8; 32];
    shared_bytes.copy_from_slice(shared.raw_secret_bytes().as_slice());
    let keys = derive_keys(psk, &shared_bytes, &client, &server)?;
    shared_bytes.zeroize();
    let mac = android_proof(psk, &client, &server);
    let mut reply = [0u8; 98];
    reply[0] = 2;
    reply[1..66].copy_from_slice(&server);
    reply[66..98].copy_from_slice(&mac);
    Ok((reply, Session::from_keys(keys, false)))
}

/// Deterministic responder for interoperability vectors only.
pub fn make_hello_with_scalar(
    psk: &[u8],
    incoming: &[u8],
    server_scalar: &[u8; 32],
) -> Result<([u8; 98], Session), WireError> {
    let secret = SecretKey::from_slice(server_scalar).map_err(|_| WireError::InvalidPublicKey)?;
    make_hello_with_secret(psk, incoming, &secret)
}

/// Encrypted control session. `open`/`seal` match `Wire.Session`.
pub struct Session {
    receive: [u8; 32],
    send: [u8; 32],
    next: [u8; 32],
    next_receive: u64,
    next_send: u64,
    closed: bool,
}

impl Session {
    fn from_keys(mut keys: DerivedKeys, central: bool) -> Self {
        let c2a = keys.c2a;
        let a2c = keys.a2c;
        let next = keys.next;
        keys.zeroize();
        let (receive, send) = if central { (a2c, c2a) } else { (c2a, a2c) };
        Self {
            receive,
            send,
            next,
            next_receive: 0,
            next_send: 0,
            closed: false,
        }
    }

    fn from_directional_keys(receive: [u8; 32], send: [u8; 32]) -> Self {
        Self {
            receive,
            send,
            next: [0u8; 32],
            next_receive: 0,
            next_send: 0,
            closed: false,
        }
    }

    /// Next rotation key (`xcall/v1/next`). Present it to the peer's `ready`
    /// with `"rekey":"1"` and replace the stored pairing secret once verified.
    pub fn rotation_key(&self) -> &[u8; 32] {
        &self.next
    }

    fn nonce(counter: u64) -> [u8; 12] {
        let mut nonce = [0u8; 12];
        // Four zero bytes followed by the eight-byte big-endian counter.
        nonce[4..].copy_from_slice(&counter.to_be_bytes());
        nonce
    }

    /// Decrypt `03 || counter || ciphertext || tag`. Rejects malformed bodies,
    /// unexpected counters and failed authentication; the session is closed on
    /// any failure (drop it and reconnect).
    pub fn open(&mut self, body: &[u8]) -> Result<Vec<u8>, WireError> {
        if self.closed {
            return Err(WireError::SessionClosed);
        }
        if body.len() < SESSION_OVERHEAD || body.len() > MAX_FRAME || body[0] != SESSION_PACKET {
            self.closed = true;
            return Err(WireError::Malformed);
        }
        if self.next_receive >= i64::MAX as u64 {
            self.closed = true;
            return Err(WireError::CounterExhausted);
        }
        let counter = u64::from_be_bytes(body[1..9].try_into().expect("8 bytes"));
        if counter != self.next_receive {
            self.closed = true;
            return Err(WireError::CounterMismatch);
        }
        let cipher = Aes256Gcm::new_from_slice(&self.receive).map_err(|_| WireError::Crypto)?;
        let nonce = Self::nonce(counter);
        let aad = &body[..9];
        let ciphertext = &body[9..];
        let plaintext = cipher
            .decrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: ciphertext,
                    aad,
                },
            )
            .map_err(|_| {
                self.closed = true;
                WireError::AuthenticationFailed
            })?;
        self.next_receive += 1;
        Ok(plaintext)
    }

    /// Encrypt `plaintext` as `03 || counter || ciphertext || tag`.
    pub fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>, WireError> {
        if self.closed {
            return Err(WireError::SessionClosed);
        }
        if plaintext.len() > MAX_FRAME - SESSION_OVERHEAD {
            return Err(WireError::Malformed);
        }
        if self.next_send >= i64::MAX as u64 {
            self.closed = true;
            return Err(WireError::CounterExhausted);
        }
        let counter = self.next_send;
        let cipher = Aes256Gcm::new_from_slice(&self.send).map_err(|_| WireError::Crypto)?;
        let nonce = Self::nonce(counter);
        let mut aad = [0u8; 9];
        aad[0] = SESSION_PACKET;
        aad[1..9].copy_from_slice(&counter.to_be_bytes());
        let ciphertext = cipher
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: plaintext,
                    aad: &aad,
                },
            )
            .map_err(|_| WireError::Crypto)?;
        self.next_send += 1;
        let mut body = Vec::with_capacity(9 + ciphertext.len());
        body.extend_from_slice(&aad);
        body.extend_from_slice(&ciphertext);
        Ok(body)
    }
}

impl std::fmt::Debug for Session {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Session")
            .field("closed", &self.closed)
            .finish_non_exhaustive()
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.receive.zeroize();
        self.send.zeroize();
        self.next.zeroize();
    }
}

/// `Wire.AudioSeal`: one AES-256-GCM packet per datagram/frame with a 4-byte
/// sequence number, direction-separated nonce, and replay rejection. Gaps are
/// allowed because congestion may drop packets.
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct AudioSeal {
    key: [u8; 32],
    outgoing: u32,
    incoming: u32,
    next_send: u64,
    #[zeroize(skip)]
    last_received: i64,
}

impl AudioSeal {
    pub fn new(key: &[u8; 32], outgoing: u32, incoming: u32) -> Result<Self, WireError> {
        if outgoing == incoming {
            return Err(WireError::Malformed);
        }
        Ok(Self {
            key: *key,
            outgoing,
            incoming,
            next_send: 0,
            last_received: -1,
        })
    }

    /// Android -> Receiver seal (direction 1).
    pub fn android_sender(key: &[u8; 32]) -> Result<Self, WireError> {
        Self::new(
            key,
            DIRECTION_ANDROID_TO_RECEIVER,
            DIRECTION_RECEIVER_TO_ANDROID,
        )
    }

    /// Receiver -> Android seal (direction 2).
    pub fn receiver(key: &[u8; 32]) -> Result<Self, WireError> {
        Self::new(
            key,
            DIRECTION_RECEIVER_TO_ANDROID,
            DIRECTION_ANDROID_TO_RECEIVER,
        )
    }

    pub fn seal(&mut self, payload: &[u8]) -> Result<Vec<u8>, WireError> {
        if payload.is_empty() || payload.len() > AUDIO_MAX || self.next_send > u32::MAX as u64 {
            return Err(WireError::Malformed);
        }
        let sequence = self.next_send as u32;
        let cipher = Aes256Gcm::new_from_slice(&self.key).map_err(|_| WireError::Crypto)?;
        let mut header = [0u8; 5];
        header[0] = AUDIO_PACKET;
        header[1..5].copy_from_slice(&sequence.to_be_bytes());
        let mut nonce = [0u8; 12];
        nonce[0..4].copy_from_slice(&self.outgoing.to_be_bytes());
        nonce[8..12].copy_from_slice(&sequence.to_be_bytes());
        let sealed = cipher
            .encrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: payload,
                    aad: &header,
                },
            )
            .map_err(|_| WireError::Crypto)?;
        self.next_send += 1;
        let mut packet = Vec::with_capacity(5 + sealed.len());
        packet.extend_from_slice(&header);
        packet.extend_from_slice(&sealed);
        Ok(packet)
    }

    /// Open a packet. Returns `None` for malformed, replayed or unauthenticated
    /// packets, matching `Wire.AudioSeal.open`; the stream stays usable.
    pub fn open(&mut self, packet: &[u8]) -> Option<Vec<u8>> {
        if packet.len() < AUDIO_OVERHEAD + 1
            || packet.len() > AUDIO_MAX + AUDIO_OVERHEAD
            || packet[0] != AUDIO_PACKET
        {
            return None;
        }
        let sequence = Self::sequence(packet)?;
        if i64::from(sequence) <= self.last_received {
            return None;
        }
        let cipher = Aes256Gcm::new_from_slice(&self.key).ok()?;
        let mut nonce = [0u8; 12];
        nonce[0..4].copy_from_slice(&self.incoming.to_be_bytes());
        nonce[8..12].copy_from_slice(&sequence.to_be_bytes());
        let header = &packet[..5];
        let plaintext = cipher
            .decrypt(
                Nonce::from_slice(&nonce),
                Payload {
                    msg: &packet[5..],
                    aad: header,
                },
            )
            .ok()?;
        self.last_received = i64::from(sequence);
        Some(plaintext)
    }

    pub fn sequence(packet: &[u8]) -> Option<u32> {
        if packet.len() < 5 || packet[0] != AUDIO_PACKET {
            return None;
        }
        Some(u32::from_be_bytes(packet[1..5].try_into().ok()?))
    }

    pub fn gatt_payload(mtu: usize) -> usize {
        mtu.saturating_sub(3).clamp(20, 512)
    }

    /// Two-byte big-endian length for the first packet, then both packets.
    pub fn pair(first: &[u8], second: &[u8]) -> Result<Vec<u8>, WireError> {
        let size = 2 + first.len() + second.len();
        if first.is_empty()
            || second.is_empty()
            || size > AUDIO_MAX
            || first.len() > u16::MAX as usize
        {
            return Err(WireError::Malformed);
        }
        let mut out = Vec::with_capacity(size);
        out.extend_from_slice(&(first.len() as u16).to_be_bytes());
        out.extend_from_slice(first);
        out.extend_from_slice(second);
        Ok(out)
    }

    pub fn split_pair(payload: &[u8]) -> Option<(Vec<u8>, Vec<u8>)> {
        if !(4..=AUDIO_MAX).contains(&payload.len()) {
            return None;
        }
        let first_size = u16::from_be_bytes([payload[0], payload[1]]) as usize;
        let split = 2 + first_size;
        if first_size == 0 || split >= payload.len() {
            return None;
        }
        Some((payload[2..split].to_vec(), payload[split..].to_vec()))
    }
}

/// `Wire.frame`: four-byte big-endian length (1..=65536) followed by body.
pub fn frame(body: &[u8]) -> Result<Vec<u8>, WireError> {
    if body.is_empty() || body.len() > MAX_FRAME {
        return Err(WireError::InvalidFrameLength);
    }
    let mut out = Vec::with_capacity(4 + body.len());
    out.extend_from_slice(&(body.len() as u32).to_be_bytes());
    out.extend_from_slice(body);
    Ok(out)
}

/// Incremental framed-stream reader matching `Wire.Reader`. Handles arbitrary
/// fragmentation (ATT or TCP) and rejects malformed lengths.
#[derive(Default)]
pub struct FrameReader {
    header: [u8; 4],
    header_len: usize,
    payload: Option<Vec<u8>>,
    payload_target: usize,
}

impl FrameReader {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn reset(&mut self) {
        self.header = [0; 4];
        self.header_len = 0;
        self.payload = None;
        self.payload_target = 0;
    }

    pub fn feed<F: FnMut(&[u8])>(
        &mut self,
        mut bytes: &[u8],
        mut deliver: F,
    ) -> Result<(), WireError> {
        while !bytes.is_empty() {
            if let Some(payload) = self.payload.as_mut() {
                let need = self.payload_target - payload.len();
                let take = need.min(bytes.len());
                payload.extend_from_slice(&bytes[..take]);
                bytes = &bytes[take..];
                if payload.len() == self.payload_target {
                    let done = self.payload.take().expect("payload present");
                    self.payload_target = 0;
                    deliver(&done);
                }
            } else {
                let need = 4 - self.header_len;
                let take = need.min(bytes.len());
                self.header[self.header_len..self.header_len + take]
                    .copy_from_slice(&bytes[..take]);
                self.header_len += take;
                bytes = &bytes[take..];
                if self.header_len == 4 {
                    let len = u32::from_be_bytes(self.header) as usize;
                    self.header_len = 0;
                    if len == 0 || len > MAX_FRAME {
                        self.reset();
                        return Err(WireError::InvalidFrameLength);
                    }
                    self.payload = Some(Vec::with_capacity(len));
                    self.payload_target = len;
                }
            }
        }
        Ok(())
    }
}

/// Strict UTF-8 decode matching `Wire.decode`.
pub fn decode_utf8(bytes: &[u8]) -> Result<String, WireError> {
    std::str::from_utf8(bytes)
        .map(str::to_owned)
        .map_err(|_| WireError::InvalidUtf8)
}
