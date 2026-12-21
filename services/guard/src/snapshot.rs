//! Deterministic snapshot encoding, hardened decoding, checksums and Ed25519
//! signatures for both the binary snapshot and the manifest metadata.
//!
//! Binary format (`EZCALL-GUARD-SNAPSHOT-V1`, magic `EZGSNAP1`):
//!
//! ```text
//! offset  size  field
//! 0       8     magic "EZGSNAP1"
//! 8       8     version (u64, big-endian, must be >= 1)
//! 16      8     created_at unix seconds (u64, big-endian, <= 10_000_000_000)
//! 24      4     entry_count (u32, big-endian)
//! 28      4     reserved = 0 (u32, big-endian, must be zero)
//! 32      ...   entries sorted ascending by number bytes:
//!               u16 number_len, number bytes (canonical E.164 ASCII)
//!               u16 label_len,  label bytes (UTF-8, empty if none)
//!               u16 category_len, category bytes (UTF-8, canonical category)
//!               u16 score_bp (0..=10000, rounded score * 10000)
//!               u16 confidence_bp (0..=10000)
//!               u32 reports (big-endian)
//!               u64 updated_at unix seconds (big-endian, <= 10_000_000_000)
//! ```
//!
//! Signing domains are unambiguous ASCII prefixes:
//! - `SIG_DOMAIN = b"EZCALL-GUARD-SNAPSHOT-V1\0"` signs `SIG_DOMAIN || snapshot_bytes`.
//! - `MANIFEST_SIG_DOMAIN = b"EZCALL-GUARD-MANIFEST-V1\0"` signs canonical
//!   manifest lines (format, key_id, version, created_at, entries, bytes,
//!   checksum, public_key, algorithm, snapshot_signature), each as `name=value\n`.
//! - `checksum` is lowercase hex SHA-256 of `snapshot_bytes`.
//!
//! Trust model: clients must pin the expected Ed25519 public key (or an
//! explicit key_id allowlist during rotation), verify with `verify_strict`,
//! verify the manifest signature and the snapshot signature, check the
//! checksum, and enforce a monotonic `version` plus freshness of `created_at`
//! (see `verify_snapshot_freshness`). An equal version with identical checksum
//! is an idempotent retry; an older version or stale snapshot must be rejected.

use crate::normalize::{is_canonical_number, validate_category};
use ed25519_dalek::{Signature, Signer, SigningKey, VerifyingKey};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const SNAPSHOT_MAGIC: &[u8; 8] = b"EZGSNAP1";
pub const SNAPSHOT_FORMAT: &str = "ezcall-guard-snapshot-v1";
pub const SIG_DOMAIN: &[u8] = b"EZCALL-GUARD-SNAPSHOT-V1\0";
pub const MANIFEST_SIG_DOMAIN: &[u8] = b"EZCALL-GUARD-MANIFEST-V1\0";
pub const SNAPSHOT_SIGNED_MESSAGE: &str = "EZCALL-GUARD-SNAPSHOT-V1\\0 || snapshot_bytes";
pub const MANIFEST_SIGNED_MESSAGE: &str = "EZCALL-GUARD-MANIFEST-V1\\0 || format,key_id,version,created_at,entries,bytes,checksum,public_key,algorithm,snapshot_signature as name=value\\n lines";
/// Upper bound for unix timestamps accepted in snapshots (matches import validation).
pub const MAX_TIMESTAMP: u64 = 10_000_000_000;

const MIN_ENTRY_BYTES: usize = 2 + 2 + 2 + 2 + 2 + 4 + 8;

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
    pub key_id: String,
    pub version: u64,
    pub created_at: u64,
    pub entries: u32,
    pub bytes: usize,
    pub checksum: String,
    pub public_key: String,
    pub algorithm: String,
    pub signed_message: String,
    pub snapshot_signed_message: String,
    pub snapshot_signature: String,
    pub signature: String,
    pub snapshot_url: String,
}

/// Short stable key identifier derived from the public key: first 8 bytes of SHA-256.
pub fn derive_key_id(public_key: &[u8; 32]) -> String {
    let digest = Sha256::digest(public_key);
    hex::encode(&digest[..8])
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
    if version == 0 {
        return Err("snapshot version must be positive".into());
    }
    if created_at < 0 || created_at as u64 > MAX_TIMESTAMP {
        return Err("created_at out of bounds".into());
    }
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

pub fn parse_public_key_hex(hex_key: &str) -> Result<[u8; 32], String> {
    let bytes = hex::decode(hex_key.trim()).map_err(|_| "public key must be hex".to_string())?;
    bytes
        .try_into()
        .map_err(|_| "public key must be 32 bytes".to_string())
}

pub fn parse_signature_hex(hex_sig: &str) -> Result<Signature, String> {
    let bytes = hex::decode(hex_sig.trim()).map_err(|_| "signature must be hex".to_string())?;
    let arr: [u8; 64] = bytes
        .try_into()
        .map_err(|_| "signature must be 64 bytes".to_string())?;
    Ok(Signature::from_bytes(&arr))
}

/// Verify snapshot bytes with `verify_strict` (rejects small-order/torsion keys).
pub fn verify_snapshot(
    public_key: &[u8; 32],
    bytes: &[u8],
    signature: &Signature,
) -> Result<(), String> {
    let vk = VerifyingKey::from_bytes(public_key).map_err(|e| format!("bad public key: {e}"))?;
    let mut message = Vec::with_capacity(SIG_DOMAIN.len() + bytes.len());
    message.extend_from_slice(SIG_DOMAIN);
    message.extend_from_slice(bytes);
    vk.verify_strict(&message, signature)
        .map_err(|e| format!("snapshot signature verification failed: {e}"))
}

fn push_manifest_field(out: &mut Vec<u8>, name: &str, value: &str) {
    out.extend_from_slice(name.as_bytes());
    out.push(b'=');
    out.extend_from_slice(value.as_bytes());
    out.push(b'\n');
}

/// Canonical manifest signing message binding all metadata fields.
pub fn manifest_signing_message(manifest: &SnapshotManifest) -> Vec<u8> {
    let mut out = Vec::with_capacity(512);
    out.extend_from_slice(MANIFEST_SIG_DOMAIN);
    push_manifest_field(&mut out, "format", &manifest.format);
    push_manifest_field(&mut out, "key_id", &manifest.key_id);
    push_manifest_field(&mut out, "version", &manifest.version.to_string());
    push_manifest_field(&mut out, "created_at", &manifest.created_at.to_string());
    push_manifest_field(&mut out, "entries", &manifest.entries.to_string());
    push_manifest_field(&mut out, "bytes", &manifest.bytes.to_string());
    push_manifest_field(&mut out, "checksum", &manifest.checksum);
    push_manifest_field(&mut out, "public_key", &manifest.public_key);
    push_manifest_field(&mut out, "algorithm", &manifest.algorithm);
    push_manifest_field(&mut out, "snapshot_signature", &manifest.snapshot_signature);
    out
}

pub fn sign_manifest(key: &SigningKey, manifest: &SnapshotManifest) -> Signature {
    key.sign(&manifest_signing_message(manifest))
}

/// Verify the manifest signature against a pinned public key and check that all
/// signed metadata is internally consistent.
pub fn verify_manifest(
    pinned_public_key: &[u8; 32],
    manifest: &SnapshotManifest,
) -> Result<(), String> {
    if manifest.format != SNAPSHOT_FORMAT {
        return Err("unexpected manifest format".into());
    }
    if manifest.algorithm != "ed25519" {
        return Err("unexpected signature algorithm".into());
    }
    let manifest_key = parse_public_key_hex(&manifest.public_key)?;
    if &manifest_key != pinned_public_key {
        return Err("manifest public key does not match pinned key".into());
    }
    if manifest.key_id != derive_key_id(pinned_public_key) {
        return Err("manifest key_id does not match pinned key".into());
    }
    if manifest.version == 0 {
        return Err("manifest version must be positive".into());
    }
    if manifest.created_at > MAX_TIMESTAMP {
        return Err("manifest created_at out of bounds".into());
    }
    let signature = parse_signature_hex(&manifest.signature)?;
    let vk = VerifyingKey::from_bytes(pinned_public_key)
        .map_err(|e| format!("bad pinned public key: {e}"))?;
    vk.verify_strict(&manifest_signing_message(manifest), &signature)
        .map_err(|e| format!("manifest signature verification failed: {e}"))
}

/// Verify a complete manifest + snapshot pair against a pinned public key.
pub fn verify_manifest_and_snapshot(
    pinned_public_key: &[u8; 32],
    manifest: &SnapshotManifest,
    snapshot_bytes: &[u8],
) -> Result<(), String> {
    verify_manifest(pinned_public_key, manifest)?;
    if snapshot_bytes.len() != manifest.bytes {
        return Err("snapshot byte length does not match manifest".into());
    }
    if sha256_hex(snapshot_bytes) != manifest.checksum {
        return Err("snapshot checksum does not match manifest".into());
    }
    let snapshot_sig = parse_signature_hex(&manifest.snapshot_signature)?;
    verify_snapshot(pinned_public_key, snapshot_bytes, &snapshot_sig)?;
    let (version, created_at, entries) = decode_snapshot(snapshot_bytes)?;
    if version != manifest.version
        || created_at != manifest.created_at
        || entries.len() as u64 != u64::from(manifest.entries)
    {
        return Err("snapshot header does not match manifest metadata".into());
    }
    Ok(())
}

/// Reject replayed/older versions, future timestamps, and stale snapshots.
///
/// Clients may first treat an equal version with an identical checksum as an
/// idempotent retry; any version <= `last_accepted_version` passed here is
/// rejected as stale/replayed.
pub fn verify_snapshot_freshness(
    version: u64,
    created_at: u64,
    now: u64,
    last_accepted_version: u64,
    max_age_secs: u64,
) -> Result<(), &'static str> {
    if version == 0 {
        return Err("invalid_version");
    }
    if last_accepted_version > 0 && version <= last_accepted_version {
        return Err("stale_or_replayed_version");
    }
    if created_at > now.saturating_add(300) {
        return Err("future_timestamp");
    }
    if now.saturating_sub(created_at) > max_age_secs {
        return Err("stale_snapshot");
    }
    Ok(())
}

struct Reader<'a> {
    bytes: &'a [u8],
    off: usize,
}

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, off: 0 }
    }
    fn take(&mut self, len: usize) -> Result<&'a [u8], String> {
        let end = self
            .off
            .checked_add(len)
            .ok_or_else(|| "truncated snapshot".to_string())?;
        let slice = self
            .bytes
            .get(self.off..end)
            .ok_or_else(|| "truncated snapshot".to_string())?;
        self.off = end;
        Ok(slice)
    }
    fn u16(&mut self) -> Result<u16, String> {
        let slice: [u8; 2] = self.take(2)?.try_into().unwrap();
        Ok(u16::from_be_bytes(slice))
    }
    fn u32(&mut self) -> Result<u32, String> {
        let slice: [u8; 4] = self.take(4)?.try_into().unwrap();
        Ok(u32::from_be_bytes(slice))
    }
    fn u64(&mut self) -> Result<u64, String> {
        let slice: [u8; 8] = self.take(8)?.try_into().unwrap();
        Ok(u64::from_be_bytes(slice))
    }
}

/// Decode and validate a binary snapshot with bounds checks before allocation.
pub fn decode_snapshot(bytes: &[u8]) -> Result<(u64, u64, Vec<SnapshotEntry>), String> {
    if bytes.len() < 32 || &bytes[0..8] != SNAPSHOT_MAGIC {
        return Err("bad magic".into());
    }
    let mut reader = Reader::new(&bytes[8..]);
    let version = reader.u64()?;
    if version == 0 {
        return Err("invalid version".into());
    }
    let created_at_raw = reader.u64()?;
    if created_at_raw > MAX_TIMESTAMP {
        return Err("created_at out of bounds".into());
    }
    let count = reader.u32()?;
    let reserved = reader.u32()?;
    if reserved != 0 {
        return Err("reserved bytes must be zero".into());
    }
    let header_end = reader.off;
    let remaining = bytes.len().saturating_sub(8 + header_end);
    // Every entry needs at least the fixed fields; validate before reserving.
    if u64::from(count) > (remaining / MIN_ENTRY_BYTES) as u64 {
        return Err("entry_count exceeds remaining bytes".into());
    }
    let mut entries: Vec<SnapshotEntry> = Vec::new();
    entries
        .try_reserve(count as usize)
        .map_err(|_| "snapshot entry allocation failed".to_string())?;

    for _ in 0..count {
        let nlen = reader.u16()? as usize;
        let number = std::str::from_utf8(reader.take(nlen)?)
            .map_err(|_| "bad number utf8".to_string())?
            .to_string();
        if !is_canonical_number(&number) {
            return Err("invalid phone number in snapshot".into());
        }
        let llen = reader.u16()? as usize;
        let label_raw =
            std::str::from_utf8(reader.take(llen)?).map_err(|_| "bad label utf8".to_string())?;
        let label = if label_raw.is_empty() {
            None
        } else {
            if label_raw.chars().count() > 64 || label_raw.chars().any(|c| c.is_control()) {
                return Err("invalid label in snapshot".into());
            }
            Some(label_raw.to_string())
        };
        let clen = reader.u16()? as usize;
        let category = std::str::from_utf8(reader.take(clen)?)
            .map_err(|_| "bad category utf8".to_string())?
            .to_string();
        let Some(normalized_category) = validate_category(Some(category.clone()))
            .map_err(|_| "invalid category in snapshot".to_string())?
        else {
            return Err("invalid category in snapshot".into());
        };
        if normalized_category != category {
            return Err("non-canonical category in snapshot".into());
        }
        let score_bp = reader.u16()?;
        let confidence_bp = reader.u16()?;
        if score_bp > 10_000 || confidence_bp > 10_000 {
            return Err("score/confidence out of range".into());
        }
        let reports = reader.u32()? as i64;
        let updated_at_raw = reader.u64()?;
        if updated_at_raw > MAX_TIMESTAMP {
            return Err("updated_at out of bounds".into());
        }
        if let Some(prev) = entries.last() {
            if prev.number.as_bytes() >= number.as_bytes() {
                return Err("entries must be sorted and unique".into());
            }
        }
        entries.push(SnapshotEntry {
            number,
            label,
            category,
            score: f64::from(score_bp) / 10_000.0,
            confidence: f64::from(confidence_bp) / 10_000.0,
            reports,
            updated_at: updated_at_raw as i64,
        });
    }
    if 8 + reader.off != bytes.len() {
        return Err("trailing bytes".into());
    }
    Ok((version, created_at_raw, entries))
}

/// Parse a 32-byte Ed25519 seed from 64 hex characters.
pub fn parse_signing_key(hex_seed: &str) -> Result<SigningKey, String> {
    let bytes = hex::decode(hex_seed.trim()).map_err(|_| "signing key must be hex".to_string())?;
    let seed: [u8; 32] = bytes
        .try_into()
        .map_err(|_| "signing key must be exactly 32 bytes (64 hex chars)".to_string())?;
    Ok(SigningKey::from_bytes(&seed))
}

/// Build and sign a manifest for encoded snapshot bytes. Propagates the u32
/// entry-count conversion instead of truncating.
pub fn build_manifest(
    key: &SigningKey,
    version: u64,
    created_at: i64,
    entry_count: usize,
    bytes: &[u8],
    snapshot_signature: &Signature,
) -> Result<SnapshotManifest, String> {
    if created_at < 0 || created_at as u64 > MAX_TIMESTAMP {
        return Err("created_at out of bounds".into());
    }
    let entries =
        u32::try_from(entry_count).map_err(|_| "too many snapshot entries".to_string())?;
    let public_key = key.verifying_key().to_bytes();
    let mut manifest = SnapshotManifest {
        format: SNAPSHOT_FORMAT.to_string(),
        key_id: derive_key_id(&public_key),
        version,
        created_at: created_at as u64,
        entries,
        bytes: bytes.len(),
        checksum: sha256_hex(bytes),
        public_key: hex::encode(public_key),
        algorithm: "ed25519".to_string(),
        signed_message: MANIFEST_SIGNED_MESSAGE.to_string(),
        snapshot_signed_message: SNAPSHOT_SIGNED_MESSAGE.to_string(),
        snapshot_signature: hex::encode(snapshot_signature.to_bytes()),
        signature: String::new(),
        snapshot_url: "/v1/snapshot/latest.bin".to_string(),
    };
    manifest.signature = hex::encode(sign_manifest(key, &manifest).to_bytes());
    Ok(manifest)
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
        .map(|e| {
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
    fn sign_and_verify_roundtrip_with_strict_verification() {
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let bytes = encode_snapshot(1, 1_700_000_000, &sample(1)).unwrap();
        let sig = sign_snapshot(&key, &bytes);
        let vk = key.verifying_key().to_bytes();
        verify_snapshot(&vk, &bytes, &sig).unwrap();
        let mut tampered = bytes.clone();
        tampered[20] ^= 0xff;
        assert!(verify_snapshot(&vk, &tampered, &sig).is_err());
        // Wrong key fails verification.
        let other_vk = SigningKey::from_bytes(&[8u8; 32])
            .verifying_key()
            .to_bytes();
        assert!(verify_snapshot(&other_vk, &bytes, &sig).is_err());
    }

    #[test]
    fn manifest_binds_metadata_fields_and_public_key() {
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let bytes = encode_snapshot(3, 1_700_000_000, &sample(3)).unwrap();
        let snapshot_sig = sign_snapshot(&key, &bytes);
        let manifest = build_manifest(&key, 3, 1_700_000_000, 2, &bytes, &snapshot_sig).unwrap();
        let pk = key.verifying_key().to_bytes();
        verify_manifest(&pk, &manifest).unwrap();
        verify_manifest_and_snapshot(&pk, &manifest, &bytes).unwrap();

        // Wrong pinned key.
        let other_pk = SigningKey::from_bytes(&[8u8; 32])
            .verifying_key()
            .to_bytes();
        assert!(verify_manifest(&other_pk, &manifest).is_err());
        assert!(verify_manifest_and_snapshot(&other_pk, &manifest, &bytes).is_err());

        // Each signed field change breaks manifest verification.
        for mutate in [
            |m: &mut SnapshotManifest| m.version += 1,
            |m: &mut SnapshotManifest| m.created_at += 1,
            |m: &mut SnapshotManifest| m.entries += 1,
            |m: &mut SnapshotManifest| m.bytes += 1,
            |m: &mut SnapshotManifest| m.checksum = "00".repeat(32),
            |m: &mut SnapshotManifest| m.key_id = "00".repeat(8),
            |m: &mut SnapshotManifest| {
                let other = SnapshotManifest {
                    public_key: hex::encode(
                        SigningKey::from_bytes(&[8u8; 32])
                            .verifying_key()
                            .to_bytes(),
                    ),
                    ..m.clone()
                };
                *m = other;
            },
            |m: &mut SnapshotManifest| m.snapshot_signature = "00".repeat(64),
        ] {
            let mut tampered = manifest.clone();
            mutate(&mut tampered);
            assert!(verify_manifest(&pk, &tampered).is_err());
        }
        // snapshot_url is advisory routing metadata outside the signed payload.
        // Verify that tampering binary bytes breaks checksum/signature validation.
        let mut bad_bytes = bytes.clone();
        bad_bytes[20] ^= 0x01;
        assert!(verify_manifest_and_snapshot(&pk, &manifest, &bad_bytes).is_err());

        // Key rotation changes key_id, manifest signature, and signed metadata.
        let rotated_key = SigningKey::from_bytes(&[9u8; 32]);
        let rotated_sig = sign_snapshot(&rotated_key, &bytes);
        let rotated =
            build_manifest(&rotated_key, 3, 1_700_000_000, 2, &bytes, &rotated_sig).unwrap();
        assert_ne!(manifest.key_id, rotated.key_id);
        assert_ne!(manifest.public_key, rotated.public_key);
        assert_ne!(manifest.signature, rotated.signature);
        assert_ne!(manifest.snapshot_signature, rotated.snapshot_signature);
        // Same snapshot bytes still verify under the rotated key.
        let rotated_pk = rotated_key.verifying_key().to_bytes();
        verify_manifest_and_snapshot(&rotated_pk, &rotated, &bytes).unwrap();
    }

    #[test]
    fn manifest_etag_changes_on_key_rotation() {
        // Manifest ETag is sha256(manifest_json), which includes key_id, public_key,
        // manifest signature and snapshot_signature, so rotating keys changes it even
        // for identical snapshot bytes/version/created_at.
        let bytes = encode_snapshot(3, 1_700_000_000, &sample(3)).unwrap();
        let key_a = SigningKey::from_bytes(&[7u8; 32]);
        let key_b = SigningKey::from_bytes(&[9u8; 32]);
        let manifest_a = build_manifest(
            &key_a,
            3,
            1_700_000_000,
            2,
            &bytes,
            &sign_snapshot(&key_a, &bytes),
        )
        .unwrap();
        let manifest_b = build_manifest(
            &key_b,
            3,
            1_700_000_000,
            2,
            &bytes,
            &sign_snapshot(&key_b, &bytes),
        )
        .unwrap();
        assert_eq!(manifest_a.checksum, manifest_b.checksum);
        let json_a = serde_json::to_vec(&manifest_a).unwrap();
        let json_b = serde_json::to_vec(&manifest_b).unwrap();
        assert_ne!(sha256_hex(&json_a), sha256_hex(&json_b));
        let etag_a = format!("\"{}\"", sha256_hex(&json_a));
        let etag_b = format!("\"{}\"", sha256_hex(&json_b));
        assert_ne!(etag_a, etag_b);
    }

    #[test]
    fn freshness_and_replay_rules() {
        let now = 1_700_000_100;
        assert!(verify_snapshot_freshness(5, 1_700_000_000, now, 4, 3600).is_ok());
        assert_eq!(
            verify_snapshot_freshness(4, 1_700_000_000, now, 4, 3600),
            Err("stale_or_replayed_version")
        );
        assert_eq!(
            verify_snapshot_freshness(3, 1_700_000_000, now, 4, 3600),
            Err("stale_or_replayed_version")
        );
        assert_eq!(
            verify_snapshot_freshness(6, now + 400, now, 4, 3600),
            Err("future_timestamp")
        );
        assert_eq!(
            verify_snapshot_freshness(6, now - 4000, now, 4, 3600),
            Err("stale_snapshot")
        );
        assert_eq!(
            verify_snapshot_freshness(0, now, now, 0, 3600),
            Err("invalid_version")
        );
    }

    #[test]
    fn decode_rejects_malformed_snapshots() {
        let version = 2u64;
        let created = 1_700_000_000i64;

        // Too-short / bad magic / bad reserved / zero version.
        assert!(decode_snapshot(&[]).is_err());
        let mut bad = encode_snapshot(version, created, &[]).unwrap();
        bad[0] = b'X';
        assert!(decode_snapshot(&bad).is_err());
        let mut bad = encode_snapshot(version, created, &[]).unwrap();
        bad[28..32].copy_from_slice(&1u32.to_be_bytes());
        assert!(decode_snapshot(&bad).is_err());
        let bad = encode_snapshot(0, created, &[]).unwrap_err();
        assert!(bad.contains("version"));

        // Header entry_count larger than remaining bytes must fail before allocation.
        let mut header = Vec::new();
        header.extend_from_slice(SNAPSHOT_MAGIC);
        header.extend_from_slice(&version.to_be_bytes());
        header.extend_from_slice(&(created as u64).to_be_bytes());
        header.extend_from_slice(&u32::MAX.to_be_bytes());
        header.extend_from_slice(&0u32.to_be_bytes());
        assert!(decode_snapshot(&header).is_err());

        // Trailing bytes.
        let mut trailing = encode_snapshot(version, created, &sample(version)).unwrap();
        trailing.push(0);
        assert!(decode_snapshot(&trailing).is_err());

        fn single_raw(
            number: &str,
            label: &str,
            category: &str,
            score_bp: u16,
            conf_bp: u16,
            updated_at: u64,
        ) -> Vec<u8> {
            let mut out = Vec::new();
            out.extend_from_slice(SNAPSHOT_MAGIC);
            out.extend_from_slice(&1u64.to_be_bytes());
            out.extend_from_slice(&1_700_000_000u64.to_be_bytes());
            out.extend_from_slice(&1u32.to_be_bytes());
            out.extend_from_slice(&0u32.to_be_bytes());
            for s in [number, label, category] {
                out.extend_from_slice(&(s.len() as u16).to_be_bytes());
                out.extend_from_slice(s.as_bytes());
            }
            out.extend_from_slice(&score_bp.to_be_bytes());
            out.extend_from_slice(&conf_bp.to_be_bytes());
            out.extend_from_slice(&1u32.to_be_bytes());
            out.extend_from_slice(&updated_at.to_be_bytes());
            out
        }

        // Valid baseline.
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "Bank",
            "verified",
            5000,
            5000,
            1_700_000_000
        ))
        .is_ok());
        // Invalid phone formats.
        for number in ["989123456789", "+0123456789", "+123456", "+98 9123456789"] {
            assert!(
                decode_snapshot(&single_raw(number, "", "unknown", 0, 0, 1_700_000_000)).is_err(),
                "number={number}"
            );
        }
        // Score/confidence range.
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "",
            "unknown",
            10_001,
            0,
            1_700_000_000
        ))
        .is_err());
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "",
            "unknown",
            0,
            10_001,
            1_700_000_000
        ))
        .is_err());
        // updated_at out of bounds.
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "",
            "unknown",
            0,
            0,
            MAX_TIMESTAMP + 1
        ))
        .is_err());
        // Invalid category / label control char.
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "Bad\nLabel",
            "unknown",
            0,
            0,
            1_700_000_000
        ))
        .is_err());
        assert!(decode_snapshot(&single_raw(
            "+989123456789",
            "",
            "Unknown",
            0,
            0,
            1_700_000_000
        ))
        .is_err());

        // Unsorted / duplicate entries.
        let unsorted = vec![
            SnapshotEntry {
                number: "+989123456789".into(),
                label: None,
                category: "unknown".into(),
                score: 0.0,
                confidence: 0.0,
                reports: 0,
                updated_at: 0,
            },
            SnapshotEntry {
                number: "+15551234567".into(),
                label: None,
                category: "unknown".into(),
                score: 0.0,
                confidence: 0.0,
                reports: 0,
                updated_at: 0,
            },
        ];
        let raw = encode_snapshot(1, 1_700_000_000, &unsorted).unwrap();
        assert!(decode_snapshot(&raw).is_ok());
        // Manually splice the two entries in reverse order to test unsorted rejection.
        let mut raw_unsorted = raw[..32].to_vec();
        // Re-encode entries in reversed order by swapping the individual entry byte
        // ranges. Entry 0 length is computed from its encoded fields.
        let split =
            32 + (2 + "+15551234567".len()) + (2 + 0) + (2 + "unknown".len()) + 2 + 2 + 4 + 8;
        raw_unsorted.extend_from_slice(&raw[split..]);
        raw_unsorted.extend_from_slice(&raw[32..split]);
        assert!(decode_snapshot(&raw_unsorted).is_err());
    }

    #[test]
    fn duplicate_entries_are_rejected() {
        let entry = SnapshotEntry {
            number: "+989123456789".into(),
            label: None,
            category: "unknown".into(),
            score: 0.0,
            confidence: 0.0,
            reports: 0,
            updated_at: 0,
        };
        // Encode once, then splice a duplicate raw entry by rewriting header count.
        let mut raw = encode_snapshot(1, 1_700_000_000, &[entry]).unwrap();
        let entry_bytes = raw[32..].to_vec();
        raw.extend_from_slice(&entry_bytes);
        raw[24..28].copy_from_slice(&2u32.to_be_bytes());
        assert!(decode_snapshot(&raw).is_err());
    }

    #[test]
    fn build_manifest_propagates_u32_count() {
        let key = SigningKey::from_bytes(&[7u8; 32]);
        let bytes = encode_snapshot(1, 1_700_000_000, &[]).unwrap();
        let sig = sign_snapshot(&key, &bytes);
        assert!(build_manifest(&key, 1, 1_700_000_000, 0, &bytes, &sig).is_ok());
        if usize::BITS > 32 {
            let too_many = u32::MAX as usize + 1;
            assert!(build_manifest(&key, 1, 1_700_000_000, too_many, &bytes, &sig).is_err());
        }
    }

    #[test]
    fn parse_key_rejects_bad_input() {
        assert!(parse_signing_key("not-hex").is_err());
        assert!(parse_signing_key(&"00".repeat(31)).is_err());
        let key = parse_signing_key(&"11".repeat(32)).unwrap();
        assert_eq!(key.verifying_key().to_bytes().len(), 32);
    }
}
