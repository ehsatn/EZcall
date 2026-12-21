//! Deterministic snapshot encoding, checksums and Ed25519 signatures.
//!
//! Binary format (`EZCALL-GUARD-SNAPSHOT-V1`):
//!
//! ```text
//! offset  size  field
//! 0       8     magic "EZGSNAP1"
//! 8       8     version (u64, big-endian)
//! 16      8     created_at unix seconds (u64, big-endian)
//! 24      4     entry_count (u32, big-endian)
//! 28      4     reserved = 0 (u32, big-endian)
//! 32      ...   entries sorted ascending by number bytes:
//!               u16 number_len, number bytes (ASCII, includes '+')
//!               u16 label_len,  label bytes (UTF-8, empty if none)
//!               u16 category_len, category bytes (UTF-8)
//!               u16 score_bp (0..=10000, rounded score * 10000)
//!               u16 confidence_bp (0..=10000)
//!               u32 reports (big-endian, saturating)
//!               u64 updated_at unix seconds (big-endian)
//! ```
//!
//! The Ed25519 signature covers `SIG_DOMAIN || snapshot_bytes`.
//! `checksum` is the lowercase hex SHA-256 of `snapshot_bytes`.

use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const SNAPSHOT_MAGIC: &[u8; 8] = b"EZGSNAP1";
pub const SNAPSHOT_FORMAT: &str = "ezcall-guard-snapshot-v1";
pub const SIG_DOMAIN: &[u8] = b"EZCALL-GUARD-SNAPSHOT-V1\0";

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub struct SnapshotEntry {
    pub number: String,
    pub label: Option<String>,
    pub category: String,
    pub score: f64,
    pub confidence: f64,
    pub reports: i64,
    pub updated_at: i64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct SnapshotManifest {
    pub format: String,
    pub version: u64,
    pub created_at: u64,
    pub entries: u32,
    pub bytes: usize,
    pub checksum: String,
    pub signature: String,
    pub public_key: String,
    pub algorithm: String,
    pub signed_message: String,
    pub snapshot_url: String,
}

fn push_u16(out: &mut Vec<u8>, value: usize) -> Result<(), String> {
    let v = u16::try_from(value).map_err(|_| "snapshot field too long".to_string())?;
    out.extend_from_slice(&v.to_be_bytes());
    Ok(())
}

/// Encode entries deterministically. Entries are sorted by number before encoding.
pub fn encode_snapshot(
    version: u64,
    created_at: i64,
    entries: &[SnapshotEntry],
) -> Result<Vec<u8>, String> {
    let mut sorted: Vec<&SnapshotEntry> = entries.iter().collect();
    sorted.sort_by(|a, b| a.number.as_bytes().cmp(b.number.as_bytes()));
    let count = u32::try_from(sorted.len()).map_err(|_| "too many snapshot entries".to_string())?;
    let mut out = Vec::with_capacity(32 + sorted.len() * 48);
    out.extend_from_slice(SNAPSHOT_MAGIC);
    out.extend_from_slice(&version.to_be_bytes());
    out.extend_from_slice(&(created_at.max(0) as u64).to_be_bytes());
    out.extend_from_slice(&count.to_be_bytes());
    out.extend_from_slice(&0u32.to_be_bytes());
    for entry in sorted {
        let label = entry.label.as_deref().unwrap_or("");
        let category = entry.category.as_str();
        push_u16(&mut out, entry.number.len())?;
        out.extend_from_slice(entry.number.as_bytes());
        push_u16(&mut out, label.len())?;
        out.extend_from_slice(label.as_bytes());
        push_u16(&mut out, category.len())?;
        out.extend_from_slice(category.as_bytes());
        let score_bp = (entry.score.clamp(0.0, 1.0) * 10_000.0).round() as u16;
        let confidence_bp = (entry.confidence.clamp(0.0, 1.0) * 10_000.0).round() as u16;
        out.extend_from_slice(&score_bp.to_be_bytes());
        out.extend_from_slice(&confidence_bp.to_be_bytes());
        let reports = u32::try_from(entry.reports.max(0)).unwrap_or(u32::MAX);
        out.extend_from_slice(&reports.to_be_bytes());
        out.extend_from_slice(&(entry.updated_at.max(0) as u64).to_be_bytes());
    }
    Ok(out)
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    let digest = Sha256::digest(bytes);
    hex::encode(digest)
}

/// Sign snapshot bytes: Ed25519 over `SIG_DOMAIN || bytes`.
pub fn sign_snapshot(key: &SigningKey, bytes: &[u8]) -> Signature {
    let mut message = Vec::with_capacity(SIG_DOMAIN.len() + bytes.len());
    message.extend_from_slice(SIG_DOMAIN);
    message.extend_from_slice(bytes);
    key.sign(&message)
}

pub fn verify_snapshot(
    public_key: &[u8; 32],
    bytes: &[u8],
    signature: &Signature,
) -> Result<(), String> {
    let vk = VerifyingKey::from_bytes(public_key).map_err(|e| format!("bad public key: {e}"))?;
    let mut message = Vec::with_capacity(SIG_DOMAIN.len() + bytes.len());
    message.extend_from_slice(SIG_DOMAIN);
    message.extend_from_slice(bytes);
    vk.verify(&message, signature)
        .map_err(|e| format!("signature verification failed: {e}"))
}

/// Decode the header/payload for tests and tooling. Bounds-checked; rejects trailing bytes.
pub fn decode_snapshot(bytes: &[u8]) -> Result<(u64, u64, Vec<SnapshotEntry>), String> {
    if bytes.len() < 32 || &bytes[0..8] != SNAPSHOT_MAGIC {
        return Err("bad magic".into());
    }
    let u64_at = |off: usize| -> Result<u64, String> {
        let slice: [u8; 8] = bytes
            .get(off..off + 8)
            .ok_or_else(|| "truncated header".to_string())?
            .try_into()
            .map_err(|_| "truncated header".to_string())?;
        Ok(u64::from_be_bytes(slice))
    };
    let u16_at = |off: &mut usize| -> Result<usize, String> {
        let slice: [u8; 2] = bytes
            .get(*off..*off + 2)
            .ok_or_else(|| "truncated entry".to_string())?
            .try_into()
            .map_err(|_| "truncated entry".to_string())?;
        *off += 2;
        Ok(u16::from_be_bytes(slice) as usize)
    };
    let u32_at = |off: &mut usize| -> Result<u32, String> {
        let slice: [u8; 4] = bytes
            .get(*off..*off + 4)
            .ok_or_else(|| "truncated entry".to_string())?
            .try_into()
            .map_err(|_| "truncated entry".to_string())?;
        *off += 4;
        Ok(u32::from_be_bytes(slice))
    };
    let u64_cur = |off: &mut usize| -> Result<u64, String> {
        let slice: [u8; 8] = bytes
            .get(*off..*off + 8)
            .ok_or_else(|| "truncated entry".to_string())?
            .try_into()
            .map_err(|_| "truncated entry".to_string())?;
        *off += 8;
        Ok(u64::from_be_bytes(slice))
    };
    let version = u64_at(8)?;
    let created_at = u64_at(16)?;
    let count = u32::from_be_bytes(
        bytes
            .get(24..28)
            .ok_or_else(|| "truncated header".to_string())?
            .try_into()
            .unwrap(),
    );
    let mut off = 32usize;
    let mut entries = Vec::with_capacity(count as usize);
    for _ in 0..count {
        let nlen = u16_at(&mut off)?;
        let number = std::str::from_utf8(
            bytes
                .get(off..off + nlen)
                .ok_or_else(|| "truncated number".to_string())?,
        )
        .map_err(|_| "bad number utf8".to_string())?
        .to_string();
        off += nlen;
        let llen = u16_at(&mut off)?;
        let label_raw = std::str::from_utf8(
            bytes
                .get(off..off + llen)
                .ok_or_else(|| "truncated label".to_string())?,
        )
        .map_err(|_| "bad label utf8".to_string())?
        .to_string();
        off += llen;
        let clen = u16_at(&mut off)?;
        let category = std::str::from_utf8(
            bytes
                .get(off..off + clen)
                .ok_or_else(|| "truncated category".to_string())?,
        )
        .map_err(|_| "bad category utf8".to_string())?
        .to_string();
        off += clen;
        let score_bp = u16_at(&mut off)?;
        let confidence_bp = u16_at(&mut off)?;
        let reports = u32_at(&mut off)? as i64;
        let updated_at = u64_cur(&mut off)? as i64;
        entries.push(SnapshotEntry {
            number,
            label: if label_raw.is_empty() {
                None
            } else {
                Some(label_raw)
            },
            category,
            score: score_bp as f64 / 10_000.0,
            confidence: confidence_bp as f64 / 10_000.0,
            reports,
            updated_at,
        });
    }
    if off != bytes.len() {
        return Err("trailing bytes".into());
    }
    Ok((version, created_at, entries))
}

/// Parse a 32-byte Ed25519 seed from 64 hex characters.
pub fn parse_signing_key(hex_seed: &str) -> Result<SigningKey, String> {
    let bytes = hex::decode(hex_seed.trim()).map_err(|_| "signing key must be hex".to_string())?;
    let seed: [u8; 32] = bytes
        .try_into()
        .map_err(|_| "signing key must be exactly 32 bytes (64 hex chars)".to_string())?;
    Ok(SigningKey::from_bytes(&seed))
}

/// Build a manifest for encoded snapshot bytes.
pub fn build_manifest(
    key: &SigningKey,
    version: u64,
    created_at: i64,
    entry_count: usize,
    bytes: &[u8],
    signature: &Signature,
) -> SnapshotManifest {
    SnapshotManifest {
        format: SNAPSHOT_FORMAT.to_string(),
        version,
        created_at: created_at.max(0) as u64,
        entries: entry_count as u32,
        bytes: bytes.len(),
        checksum: sha256_hex(bytes),
        signature: hex::encode(signature.to_bytes()),
        public_key: hex::encode(key.verifying_key().to_bytes()),
        algorithm: "ed25519".to_string(),
        signed_message: "EZCALL-GUARD-SNAPSHOT-V1\\0 || snapshot_bytes".to_string(),
        snapshot_url: "/v1/snapshot/latest.bin".to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(version: u64) -> Vec<SnapshotEntry> {
        vec![
            SnapshotEntry {
                number: "+989123456789".into(),
                label: Some("Bank".into()),
                category: "verified".into(),
                score: 0.1234,
                confidence: 0.5678,
                reports: 7,
                updated_at: 1_700_000_000,
            },
            SnapshotEntry {
                number: "+15551234567".into(),
                label: None,
                category: "telemarketer".into(),
                score: 0.9,
                confidence: 0.1,
                reports: 3,
                updated_at: 1_700_000_001,
            },
        ]
        .into_iter()
        .map(|mut e| {
            e.number = e.number.clone();
            let _ = version;
            e
        })
        .collect()
    }

    #[test]
    fn encode_is_deterministic_and_sorted() {
        let entries = sample(1);
        let a = encode_snapshot(3, 1_700_000_010, &entries).unwrap();
        let mut reversed = entries.clone();
        reversed.reverse();
        let b = encode_snapshot(3, 1_700_000_010, &reversed).unwrap();
        assert_eq!(a, b);
        let (version, created_at, decoded) = decode_snapshot(&a).unwrap();
        assert_eq!(version, 3);
        assert_eq!(created_at, 1_700_000_010);
        assert_eq!(decoded[0].number, "+15551234567");
        assert_eq!(decoded[1].number, "+989123456789");
        assert_eq!(decoded[1].score, 0.1234);
        assert_eq!(decoded[1].confidence, 0.5678);
        assert_eq!(decoded[1].reports, 7);
        assert_eq!(decoded[0].label, None);
    }

    #[test]
    fn sign_and_verify_roundtrip() {
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let bytes = encode_snapshot(1, 1_700_000_000, &sample(1)).unwrap();
        let sig = sign_snapshot(&key, &bytes);
        let vk = key.verifying_key().to_bytes();
        verify_snapshot(&vk, &bytes, &sig).unwrap();
        let mut tampered = bytes.clone();
        tampered[20] ^= 0xff;
        assert!(verify_snapshot(&vk, &tampered, &sig).is_err());
    }

    #[test]
    fn parse_key_rejects_bad_input() {
        assert!(parse_signing_key("not-hex").is_err());
        assert!(parse_signing_key(&"00".repeat(31)).is_err());
        let key = parse_signing_key(&"11".repeat(32)).unwrap();
        assert_eq!(key.verifying_key().to_bytes().len(), 32);
    }
}
