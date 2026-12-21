//! In-memory token bucket rate limiter keyed by opaque 32-byte hashes.
//! Raw client IPs are never stored.

use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Instant;

#[derive(Clone, Copy, Debug)]
struct Bucket {
    tokens: f64,
    last: Instant,
}

pub struct TokenBucketLimiter {
    capacity: f64,
    refill_per_sec: f64,
    max_keys: usize,
    buckets: Mutex<HashMap<[u8; 32], Bucket>>,
}

impl TokenBucketLimiter {
    pub fn new(capacity: f64, refill_per_sec: f64, max_keys: usize) -> Self {
        Self {
            capacity: capacity.max(1.0),
            refill_per_sec: refill_per_sec.max(0.0),
            max_keys: max_keys.max(1),
            buckets: Mutex::new(HashMap::new()),
        }
    }

    pub fn check(&self, key: [u8; 32]) -> Result<(), f64> {
        self.check_at(key, Instant::now())
    }

    fn check_at(&self, key: [u8; 32], now: Instant) -> Result<(), f64> {
        let mut map = self.buckets.lock().unwrap_or_else(|e| e.into_inner());
        if map.len() >= self.max_keys && !map.contains_key(&key) {
            // Evict fully refilled buckets first; if still full, fail closed for
            // new keys so memory stays bounded.
            let capacity = self.capacity;
            let refill = self.refill_per_sec;
            map.retain(|_, b| {
                let elapsed = now.saturating_duration_since(b.last).as_secs_f64();
                let refilled = (b.tokens + elapsed * refill).min(capacity);
                refilled < capacity - 1e-9
            });
            if map.len() >= self.max_keys {
                return Err(1.0);
            }
        }
        let entry = map.entry(key).or_insert(Bucket {
            tokens: self.capacity,
            last: now,
        });
        let elapsed = now.saturating_duration_since(entry.last).as_secs_f64();
        entry.tokens = (entry.tokens + elapsed * self.refill_per_sec).min(self.capacity);
        entry.last = now;
        if entry.tokens >= 1.0 {
            entry.tokens -= 1.0;
            Ok(())
        } else {
            let wait = if self.refill_per_sec > 0.0 {
                ((1.0 - entry.tokens) / self.refill_per_sec).max(0.001)
            } else {
                3600.0
            };
            Err(wait)
        }
    }
}

/// Hash a client address (or any opaque client hint) with a domain prefix.
pub fn hash_client_key(bucket: &str, client_addr: &str) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(bucket.as_bytes());
    h.update(b"\n");
    h.update(client_addr.as_bytes());
    let out = h.finalize();
    let mut key = [0u8; 32];
    key.copy_from_slice(&out);
    key
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn bucket_exhausts_and_refills() {
        let limiter = TokenBucketLimiter::new(2.0, 1.0, 100);
        let key = hash_client_key("report", "203.0.113.9");
        let t0 = Instant::now();
        assert!(limiter.check_at(key, t0).is_ok());
        assert!(limiter.check_at(key, t0).is_ok());
        let err = limiter.check_at(key, t0).unwrap_err();
        assert!(err > 0.9 && err <= 1.0, "{err}");
        assert!(limiter.check_at(key, t0 + Duration::from_secs(1)).is_ok());
        // A different bucket/address has its own tokens.
        let other = hash_client_key("report", "203.0.113.10");
        assert!(limiter.check_at(other, t0).is_ok());
        assert!(limiter.check_at(other, t0).is_ok());
        assert!(limiter.check_at(other, t0).is_err());
    }

    #[test]
    fn bucket_map_is_bounded() {
        let limiter = TokenBucketLimiter::new(1.0, 0.0, 2);
        let t0 = Instant::now();
        assert!(limiter.check_at(hash_client_key("r", "a"), t0).is_ok());
        assert!(limiter.check_at(hash_client_key("r", "b"), t0).is_ok());
        // Capacity map is full with active (empty) buckets: third key is rejected.
        assert!(limiter.check_at(hash_client_key("r", "c"), t0).is_err());
        {
            let map = limiter.buckets.lock().unwrap();
            assert!(map.len() <= 2);
        }
    }

    #[test]
    fn client_hash_is_stable_and_bucket_scoped() {
        let a = hash_client_key("report", "203.0.113.9");
        let b = hash_client_key("report", "203.0.113.9");
        let c = hash_client_key("lookup", "203.0.113.9");
        assert_eq!(a, b);
        assert_ne!(a, c);
        assert_eq!(hex::encode(a).len(), 64);
    }
}
