//! In-memory token bucket rate limiter keyed by opaque 32-byte hashes.
//! Raw client IPs are never stored.

use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;
use std::time::Instant;

/// Even when configured with zero refill, allow one token per hour so a client
/// cannot be permanently locked out until process restart.
const MIN_REFILL_PER_SEC: f64 = 1.0 / 3600.0;

#[derive(Clone, Copy, Debug)]
struct Bucket {
    tokens: f64,
    last: Instant,
}

#[derive(Default)]
struct LimiterState {
    buckets: HashMap<[u8; 32], Bucket>,
    order: VecDeque<[u8; 32]>,
}

pub struct TokenBucketLimiter {
    capacity: f64,
    refill_per_sec: f64,
    max_keys: usize,
    state: Mutex<LimiterState>,
}

impl TokenBucketLimiter {
    pub fn new(capacity: f64, refill_per_sec: f64, max_keys: usize) -> Self {
        let capacity = if capacity.is_finite() && capacity > 0.0 {
            capacity.max(1.0)
        } else {
            1.0
        };
        let refill_per_sec = if refill_per_sec.is_finite() {
            refill_per_sec.max(MIN_REFILL_PER_SEC)
        } else {
            MIN_REFILL_PER_SEC
        };
        Self {
            capacity,
            refill_per_sec,
            max_keys: max_keys.max(1),
            state: Mutex::new(LimiterState::default()),
        }
    }

    pub fn check(&self, key: [u8; 32]) -> Result<(), f64> {
        self.check_at(key, Instant::now())
    }

    fn check_at(&self, key: [u8; 32], now: Instant) -> Result<(), f64> {
        let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if !state.buckets.contains_key(&key) {
            // O(1) amortized FIFO eviction keeps both memory and per-request cost bounded.
            while state.buckets.len() >= self.max_keys {
                let Some(oldest) = state.order.pop_front() else {
                    break;
                };
                if state.buckets.remove(&oldest).is_some() {
                    break;
                }
            }
            state.order.push_back(key);
            state.buckets.insert(
                key,
                Bucket {
                    tokens: self.capacity,
                    last: now,
                },
            );
        }
        let entry = state.buckets.get_mut(&key).expect("bucket inserted");
        let elapsed = now.saturating_duration_since(entry.last).as_secs_f64();
        entry.tokens = (entry.tokens + elapsed * self.refill_per_sec).min(self.capacity);
        entry.last = now;
        if entry.tokens >= 1.0 {
            entry.tokens -= 1.0;
            Ok(())
        } else {
            let wait = ((1.0 - entry.tokens) / self.refill_per_sec).max(0.001);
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
    fn bucket_map_is_bounded_with_fifo_eviction() {
        let limiter = TokenBucketLimiter::new(1.0, 0.0, 2);
        let t0 = Instant::now();
        let a = hash_client_key("r", "a");
        let b = hash_client_key("r", "b");
        let c = hash_client_key("r", "c");
        assert!(limiter.check_at(a, t0).is_ok());
        assert!(limiter.check_at(b, t0).is_ok());
        // New key evicts the oldest bucket instead of failing closed or scanning all keys.
        assert!(limiter.check_at(c, t0).is_ok());
        {
            let state = limiter.state.lock().unwrap();
            assert_eq!(state.buckets.len(), 2);
            assert_eq!(state.order.len(), 2);
            assert!(!state.buckets.contains_key(&a));
            assert!(state.buckets.contains_key(&b));
            assert!(state.buckets.contains_key(&c));
        }
        // Evicted key starts fresh on its next request (and evicts another).
        assert!(limiter.check_at(a, t0).is_ok());
    }

    #[test]
    fn zero_refill_is_guarded_against_permanent_lockout() {
        let limiter = TokenBucketLimiter::new(1.0, 0.0, 10);
        let key = hash_client_key("r", "a");
        let t0 = Instant::now();
        assert!(limiter.check_at(key, t0).is_ok());
        assert!(limiter.check_at(key, t0).is_err());
        // One token becomes available after the minimum refill interval (1 hour).
        assert!(limiter
            .check_at(key, t0 + Duration::from_secs(3600))
            .is_ok());
    }

    #[test]
    fn constructor_rejects_non_finite_values() {
        for (cap, refill) in [
            (f64::NAN, 1.0),
            (f64::INFINITY, 1.0),
            (-5.0, 1.0),
            (2.0, f64::NAN),
            (2.0, f64::INFINITY),
            (2.0, f64::NEG_INFINITY),
        ] {
            let limiter = TokenBucketLimiter::new(cap, refill, 10);
            assert!(limiter.capacity.is_finite() && limiter.capacity >= 1.0);
            assert!(limiter.refill_per_sec.is_finite() && limiter.refill_per_sec > 0.0);
            let key = hash_client_key("r", "x");
            let t0 = Instant::now();
            assert!(limiter.check_at(key, t0).is_ok());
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
