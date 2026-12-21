//! HTTP API, runtime configuration, middleware and handlers.

use crate::db::{Db, ImportEntry, LookupResult, ReportInput, ReportKind, ReportSubmit};
use crate::normalize::{
    normalize_batch, normalize_number, validate_category, validate_label, validate_note,
    validate_report_key, MAX_NUMBERS_PER_LOOKUP,
};
use crate::ratelimit::{hash_client_key, TokenBucketLimiter};
use crate::scoring::ScoringParams;
use crate::snapshot::{
    build_manifest, encode_snapshot, parse_signing_key, sha256_hex, sign_snapshot,
};
use axum::body::Body;
use axum::extract::rejection::JsonRejection;
use axum::extract::{ConnectInfo, Request, State};
use axum::http::header::{
    AUTHORIZATION, CACHE_CONTROL, CONTENT_LENGTH, CONTENT_TYPE, ETAG, IF_NONE_MATCH, RETRY_AFTER,
    WWW_AUTHENTICATE,
};
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use bytes::Bytes;
use ed25519_dalek::SigningKey;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const SMALL_BODY_LIMIT: usize = 64 * 1024;
const IMPORT_BODY_LIMIT: usize = 2 * 1024 * 1024;
const MAX_IMPORT_ENTRIES: usize = 5_000;
const MAX_IMPORT_COUNT: i64 = 10_000_000;
const MANIFEST_CACHE: &str = "public, max-age=30, must-revalidate";
const SNAPSHOT_CACHE: &str = "public, max-age=60, must-revalidate";

pub fn unix_now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

fn sha256_token(token: &str) -> [u8; 32] {
    let digest = Sha256::digest(token.as_bytes());
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

fn constant_time_eq(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let mut diff = 0u8;
    for i in 0..32 {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

pub type LogSink = Arc<dyn Fn(&str) + Send + Sync>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Cidr {
    addr: IpAddr,
    prefix: u8,
}

fn canonical_ip_addr(ip: IpAddr) -> IpAddr {
    match ip {
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => IpAddr::V4(v4),
            None => IpAddr::V6(v6),
        },
        other => other,
    }
}

impl Cidr {
    fn parse(raw: &str) -> Result<Self, String> {
        let raw = raw.trim();
        if raw.is_empty() {
            return Err("empty CIDR entry".into());
        }
        let (addr_raw, prefix_raw) = match raw.split_once('/') {
            Some((addr, prefix)) => (addr.trim(), Some(prefix.trim())),
            None => (raw, None),
        };
        let addr: IpAddr = addr_raw
            .parse()
            .map_err(|_| format!("invalid IP address in trusted proxy entry: {addr_raw}"))?;
        let addr = canonical_ip_addr(addr);
        let max_bits: u8 = if addr.is_ipv4() { 32 } else { 128 };
        let prefix = match prefix_raw {
            Some(raw_prefix) => raw_prefix
                .parse::<u8>()
                .map_err(|_| format!("invalid CIDR prefix: {raw_prefix}"))?,
            None => max_bits,
        };
        if prefix > max_bits {
            return Err(format!("CIDR prefix {prefix} exceeds {max_bits} bits"));
        }
        Ok(Self { addr, prefix })
    }

    fn contains(&self, ip: IpAddr) -> bool {
        let ip = canonical_ip_addr(ip);
        match (self.addr, ip) {
            (IpAddr::V4(net), IpAddr::V4(candidate)) => {
                let mask = if self.prefix == 0 {
                    0u32
                } else {
                    u32::MAX << (32 - u32::from(self.prefix))
                };
                (u32::from(net) & mask) == (u32::from(candidate) & mask)
            }
            (IpAddr::V6(net), IpAddr::V6(candidate)) => {
                let mask = if self.prefix == 0 {
                    0u128
                } else {
                    u128::MAX << (128 - u32::from(self.prefix))
                };
                (u128::from(net) & mask) == (u128::from(candidate) & mask)
            }
            _ => false,
        }
    }
}

/// Source ranges allowed to supply forwarding headers when proxy trust is on.
#[derive(Clone, Debug, Default)]
pub struct TrustedProxies {
    ranges: Vec<Cidr>,
}

impl TrustedProxies {
    /// Local host ranges used when no explicit trusted-proxy list is configured.
    pub fn loopback() -> Self {
        Self::parse_csv("127.0.0.0/8,::1/128").expect("loopback CIDRs are valid")
    }

    /// Parse a comma-separated list of IPs or CIDR ranges. Empty entries are
    /// rejected so misconfiguration fails closed at startup.
    pub fn parse_csv(raw: &str) -> Result<Self, String> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Err("trusted proxy list must not be empty".into());
        }
        let mut ranges = Vec::new();
        for part in trimmed.split(',') {
            let part = part.trim();
            if part.is_empty() {
                return Err("trusted proxy list contains an empty entry".into());
            }
            ranges.push(Cidr::parse(part)?);
        }
        Ok(Self { ranges })
    }

    pub fn is_empty(&self) -> bool {
        self.ranges.is_empty()
    }

    pub fn contains(&self, ip: IpAddr) -> bool {
        self.ranges.iter().any(|range| range.contains(ip))
    }
}

#[derive(Clone)]
pub struct AppConfig {
    pub scoring: ScoringParams,
    pub admin_token_sha256: Option<[u8; 32]>,
    pub signing_key: Option<Arc<SigningKey>>,
    pub report_limiter: Arc<TokenBucketLimiter>,
    pub lookup_limiter: Arc<TokenBucketLimiter>,
    pub snapshot_limiter: Arc<TokenBucketLimiter>,
    pub admin_fail_limiter: Arc<TokenBucketLimiter>,
    pub trust_proxy: bool,
    pub trusted_proxies: Arc<TrustedProxies>,
    pub request_timeout: Duration,
    pub report_token_sha256: Option<[u8; 32]>,
    pub report_retention_secs: u64,
    pub report_prune_interval_secs: u64,
    log_sink: Option<LogSink>,
}

impl AppConfig {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        admin_token: Option<&str>,
        signing_seed_hex: Option<&str>,
        scoring: ScoringParams,
        report_limiter: TokenBucketLimiter,
        lookup_limiter: TokenBucketLimiter,
        snapshot_limiter: TokenBucketLimiter,
        admin_fail_limiter: TokenBucketLimiter,
        trust_proxy: bool,
        request_timeout: Duration,
    ) -> Result<Self, String> {
        scoring.validate()?;
        let admin_token_sha256 = admin_token
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .map(sha256_token);
        let signing_key = signing_seed_hex
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| parse_signing_key(s).map(Arc::new))
            .transpose()?;
        Ok(Self {
            scoring,
            admin_token_sha256,
            signing_key,
            report_limiter: Arc::new(report_limiter),
            lookup_limiter: Arc::new(lookup_limiter),
            snapshot_limiter: Arc::new(snapshot_limiter),
            admin_fail_limiter: Arc::new(admin_fail_limiter),
            trust_proxy,
            trusted_proxies: Arc::new(TrustedProxies::loopback()),
            request_timeout,
            report_token_sha256: None,
            report_retention_secs: 30 * 86_400,
            report_prune_interval_secs: 3_600,
            log_sink: None,
        })
    }

    /// Configure the source CIDR ranges whose forwarding headers are trusted.
    pub fn with_trusted_proxies(mut self, trusted_proxies: TrustedProxies) -> Self {
        self.trusted_proxies = Arc::new(trusted_proxies);
        self
    }

    /// Require a bearer token on POST /v1/report when configured.
    pub fn with_report_token(mut self, token: Option<&str>) -> Self {
        self.report_token_sha256 = token
            .map(str::trim)
            .filter(|token| !token.is_empty())
            .map(sha256_token);
        self
    }

    /// Configure raw report retention and periodic prune cadence in seconds.
    pub fn with_report_retention(mut self, retention_secs: u64, prune_interval_secs: u64) -> Self {
        self.report_retention_secs = retention_secs.max(1);
        self.report_prune_interval_secs = prune_interval_secs.max(1);
        self
    }

    /// Test/diagnostic hook: route structured log lines to a custom sink.
    pub fn with_log_sink(mut self, sink: LogSink) -> Self {
        self.log_sink = Some(sink);
        self
    }
}

pub struct CachedSnapshot {
    pub version: u64,
    pub created_at: i64,
    pub bytes: Bytes,
    pub manifest_json: Bytes,
    pub manifest_etag: String,
    pub bin_etag: String,
}

#[derive(Clone)]
pub struct AppState {
    pub db: Db,
    pub config: Arc<AppConfig>,
    pub snapshot_cache: Arc<Mutex<Option<Arc<CachedSnapshot>>>>,
    pub snapshot_build_lock: Arc<tokio::sync::Mutex<()>>,
}

impl AppState {
    pub fn new(db: Db, config: AppConfig) -> Self {
        Self {
            db,
            config: Arc::new(config),
            snapshot_cache: Arc::new(Mutex::new(None)),
            snapshot_build_lock: Arc::new(tokio::sync::Mutex::new(())),
        }
    }
}

#[derive(Clone)]
pub struct RuntimeConfig {
    pub host: String,
    pub port: u16,
    pub db_path: PathBuf,
    pub pool_size: usize,
    pub max_connections: usize,
    pub header_timeout: Duration,
    pub request_timeout: Duration,
    pub shutdown_timeout: Duration,
    pub db_checkout_timeout: Duration,
    pub app: AppConfig,
}

fn env_or(get: &dyn Fn(&str) -> Option<String>, key: &str, default: &str) -> String {
    get(key).unwrap_or_else(|| default.to_string())
}

fn parse_env_f64(
    get: &dyn Fn(&str) -> Option<String>,
    key: &str,
    default: f64,
) -> Result<f64, String> {
    match get(key) {
        None => Ok(default),
        Some(raw) => {
            let value = raw
                .trim()
                .parse::<f64>()
                .map_err(|_| format!("{key} must be a number"))?;
            if !value.is_finite() {
                return Err(format!("{key} must be a finite number"));
            }
            Ok(value)
        }
    }
}

fn parse_env_u64_min(
    get: &dyn Fn(&str) -> Option<String>,
    key: &str,
    default: u64,
    min: u64,
) -> Result<u64, String> {
    match get(key) {
        None => Ok(default),
        Some(raw) => {
            let value = raw
                .trim()
                .parse::<u64>()
                .map_err(|_| format!("{key} must be a non-negative integer"))?;
            if value < min {
                return Err(format!("{key} must be >= {min}"));
            }
            Ok(value)
        }
    }
}

impl RuntimeConfig {
    pub fn from_env() -> Result<Self, String> {
        Self::from_lookup(&|key| std::env::var(key).ok())
    }

    pub fn from_lookup(get: &dyn Fn(&str) -> Option<String>) -> Result<Self, String> {
        let host = env_or(get, "HOST", "127.0.0.1");
        let port = env_or(get, "PORT", "8080")
            .trim()
            .parse::<u16>()
            .map_err(|_| "PORT must be a valid port".to_string())?;
        let db_path = PathBuf::from(env_or(get, "EZCALL_GUARD_DB", "guard.sqlite3"));
        let pool_size = env_or(get, "EZCALL_GUARD_POOL_SIZE", "4")
            .trim()
            .parse::<usize>()
            .map_err(|_| "EZCALL_GUARD_POOL_SIZE must be an integer".to_string())?
            .clamp(1, 64);
        let trust_proxy = matches!(
            env_or(get, "EZCALL_GUARD_TRUST_PROXY", "0").trim(),
            "1" | "true" | "TRUE" | "yes"
        );
        let trusted_proxies = match get("EZCALL_GUARD_TRUSTED_PROXIES") {
            Some(raw) => TrustedProxies::parse_csv(&raw)?,
            None => TrustedProxies::loopback(),
        };
        let max_connections = parse_env_u64_min(get, "EZCALL_GUARD_MAX_CONNECTIONS", 1024, 1)?;
        let max_connections = usize::try_from(max_connections)
            .map_err(|_| "EZCALL_GUARD_MAX_CONNECTIONS is too large".to_string())?;
        let scoring = ScoringParams {
            prior_spam: parse_env_f64(get, "EZCALL_GUARD_SCORE_PRIOR_SPAM", 2.0)?,
            prior_not_spam: parse_env_f64(get, "EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM", 8.0)?,
            half_life_secs: parse_env_f64(get, "EZCALL_GUARD_SCORE_HALF_LIFE_DAYS", 30.0)?
                * 86_400.0,
        };
        scoring.validate()?;

        let report_cap = parse_env_f64(get, "EZCALL_GUARD_REPORT_RATE_CAPACITY", 30.0)?;
        let report_refill = parse_env_f64(get, "EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC", 0.5)?;
        let lookup_cap = parse_env_f64(get, "EZCALL_GUARD_LOOKUP_RATE_CAPACITY", 120.0)?;
        let lookup_refill = parse_env_f64(get, "EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC", 5.0)?;
        let snapshot_cap = parse_env_f64(get, "EZCALL_GUARD_SNAPSHOT_RATE_CAPACITY", 120.0)?;
        let snapshot_refill = parse_env_f64(get, "EZCALL_GUARD_SNAPSHOT_RATE_REFILL_PER_SEC", 5.0)?;
        let admin_fail_cap = parse_env_f64(get, "EZCALL_GUARD_ADMIN_FAIL_RATE_CAPACITY", 10.0)?;
        let admin_fail_refill =
            parse_env_f64(get, "EZCALL_GUARD_ADMIN_FAIL_RATE_REFILL_PER_SEC", 0.1)?;
        let max_keys = env_or(get, "EZCALL_GUARD_RATE_MAX_KEYS", "50000")
            .trim()
            .parse::<usize>()
            .map_err(|_| "EZCALL_GUARD_RATE_MAX_KEYS must be an integer".to_string())?
            .max(1);
        if report_cap <= 0.0
            || lookup_cap <= 0.0
            || snapshot_cap <= 0.0
            || admin_fail_cap <= 0.0
            || report_refill < 0.0
            || lookup_refill < 0.0
            || snapshot_refill < 0.0
            || admin_fail_refill < 0.0
        {
            return Err("rate limit capacity must be > 0 and refill >= 0".into());
        }

        let header_timeout_secs =
            parse_env_u64_min(get, "EZCALL_GUARD_HEADER_TIMEOUT_SECS", 10, 1)?;
        let request_timeout_secs =
            parse_env_u64_min(get, "EZCALL_GUARD_REQUEST_TIMEOUT_SECS", 15, 1)?;
        let shutdown_timeout_secs =
            parse_env_u64_min(get, "EZCALL_GUARD_SHUTDOWN_TIMEOUT_SECS", 10, 1)?;
        let db_checkout_timeout_ms =
            parse_env_u64_min(get, "EZCALL_GUARD_DB_CHECKOUT_TIMEOUT_MS", 5_000, 1)?;
        let report_retention_days =
            parse_env_u64_min(get, "EZCALL_GUARD_REPORT_RETENTION_DAYS", 30, 1)?;
        if report_retention_days > 36_500 {
            return Err("EZCALL_GUARD_REPORT_RETENTION_DAYS must be <= 36500".into());
        }
        let report_retention_secs = report_retention_days * 86_400;
        let report_prune_interval_secs =
            parse_env_u64_min(get, "EZCALL_GUARD_REPORT_PRUNE_INTERVAL_SECS", 3_600, 1)?;

        let admin_token = get("EZCALL_GUARD_ADMIN_TOKEN");
        let report_token = get("EZCALL_GUARD_REPORT_TOKEN").or_else(|| get("EZGUARD_REPORT_TOKEN"));
        let signing_seed = get("EZCALL_GUARD_SIGNING_KEY");
        let request_timeout = Duration::from_secs(request_timeout_secs);
        let app = AppConfig::new(
            admin_token.as_deref(),
            signing_seed.as_deref(),
            scoring,
            TokenBucketLimiter::new(report_cap, report_refill, max_keys),
            TokenBucketLimiter::new(lookup_cap, lookup_refill, max_keys),
            TokenBucketLimiter::new(snapshot_cap, snapshot_refill, max_keys),
            TokenBucketLimiter::new(admin_fail_cap, admin_fail_refill, max_keys),
            trust_proxy,
            request_timeout,
        )?
        .with_trusted_proxies(trusted_proxies)
        .with_report_token(report_token.as_deref())
        .with_report_retention(report_retention_secs, report_prune_interval_secs);
        Ok(Self {
            host,
            port,
            db_path,
            pool_size,
            max_connections,
            header_timeout: Duration::from_secs(header_timeout_secs),
            request_timeout,
            shutdown_timeout: Duration::from_secs(shutdown_timeout_secs),
            db_checkout_timeout: Duration::from_millis(db_checkout_timeout_ms),
            app,
        })
    }
}

// ---------------------------------------------------------------------------
// Logging (metadata-only; pluggable sink for tests)

fn emit_log(config: &AppConfig, line: &str) {
    if let Some(sink) = &config.log_sink {
        sink(line);
    } else {
        eprintln!("{line}");
    }
}

fn log_error(config: &AppConfig, stage: &'static str, class: &'static str) {
    let line = json!({
        "event": "error",
        "ts": unix_now(),
        "stage": stage,
        "class": class,
    });
    emit_log(config, &line.to_string());
}

// ---------------------------------------------------------------------------
// Errors

#[derive(Debug)]
pub struct ApiError {
    status: StatusCode,
    code: &'static str,
    message: String,
    retry_after: Option<u64>,
    extra_headers: Vec<(&'static str, String)>,
}

impl ApiError {
    fn new(status: StatusCode, code: &'static str, message: impl Into<String>) -> Self {
        Self {
            status,
            code,
            message: message.into(),
            retry_after: None,
            extra_headers: Vec::new(),
        }
    }

    fn bad_request(code: &'static str, message: impl Into<String>) -> Self {
        Self::new(StatusCode::BAD_REQUEST, code, message)
    }

    fn internal() -> Self {
        Self::new(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal_error",
            "the request could not be completed",
        )
    }

    fn rate_limited(retry_after: f64) -> Self {
        let seconds = retry_after.ceil().max(1.0) as u64;
        let mut err = Self::new(
            StatusCode::TOO_MANY_REQUESTS,
            "rate_limited",
            "too many requests, retry later",
        );
        err.retry_after = Some(seconds);
        err
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let mut body = json!({
            "error": self.code,
            "message": self.message,
        });
        if let Some(retry) = self.retry_after {
            body["retry_after"] = json!(retry);
        }
        let bytes = serde_json::to_vec(&body).unwrap_or_else(|_| {
            b"{\"error\":\"internal_error\",\"message\":\"internal error\"}".to_vec()
        });
        let mut builder = Response::builder()
            .status(self.status)
            .header(CONTENT_TYPE, "application/json")
            .header(CACHE_CONTROL, "no-store")
            .header("x-content-type-options", "nosniff");
        if let Some(retry) = self.retry_after {
            builder = builder.header(RETRY_AFTER, retry.to_string());
        }
        for (name, value) in self.extra_headers {
            builder = builder.header(name, value);
        }
        builder
            .body(Body::from(bytes))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
    }
}

fn join_error(config: &AppConfig, _err: tokio::task::JoinError) -> ApiError {
    log_error(config, "background_task", "join");
    ApiError::internal()
}

fn map_stage_error(config: &AppConfig, stage: &'static str, err: crate::db::BoxError) -> ApiError {
    let mut class = "other";
    let mut busy = false;
    if let Some(io_err) = err.downcast_ref::<std::io::Error>() {
        if io_err.kind() == std::io::ErrorKind::TimedOut {
            class = "timeout";
            busy = true;
        } else {
            class = "io";
        }
    } else if let Some(sql_err) = err.downcast_ref::<rusqlite::Error>() {
        match sql_err {
            rusqlite::Error::SqliteFailure(e, _)
                if matches!(
                    e.code,
                    rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked
                ) =>
            {
                class = "busy";
                busy = true;
            }
            _ => class = "database",
        }
    }
    log_error(config, stage, class);
    if busy {
        ApiError::new(
            StatusCode::SERVICE_UNAVAILABLE,
            "database_busy",
            "database is busy, retry later",
        )
    } else {
        ApiError::internal()
    }
}

fn map_db_error(config: &AppConfig, err: crate::db::BoxError) -> ApiError {
    map_stage_error(config, "database", err)
}

fn map_json_rejection(rejection: JsonRejection) -> ApiError {
    let status = rejection.status();
    if status == StatusCode::PAYLOAD_TOO_LARGE {
        ApiError::new(
            StatusCode::PAYLOAD_TOO_LARGE,
            "payload_too_large",
            "request body exceeds the allowed size",
        )
    } else if status == StatusCode::UNSUPPORTED_MEDIA_TYPE {
        ApiError::new(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "unsupported_media_type",
            "Content-Type must be application/json",
        )
    } else {
        ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid_json",
            "request body must be valid JSON matching the API schema",
        )
    }
}

// ---------------------------------------------------------------------------
// Middleware

static REQUEST_COUNTER: AtomicU64 = AtomicU64::new(1);

fn next_request_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let counter = REQUEST_COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{nanos:x}-{counter:x}")
}

/// Map a request path to a fixed label so no user-controlled path segment
/// (which could contain a phone number) is ever written to logs.
fn safe_log_path(path: &str) -> &'static str {
    match path {
        "/health" => "/health",
        "/v1/lookup" => "/v1/lookup",
        "/v1/report" => "/v1/report",
        "/v1/admin/import" => "/v1/admin/import",
        "/v1/snapshot/latest" => "/v1/snapshot/latest",
        "/v1/snapshot/latest.bin" => "/v1/snapshot/latest.bin",
        _ => "/other",
    }
}

/// Allowlist HTTP methods before logging; non-standard tokens (which could
/// contain phone-like digits) are logged as `OTHER`.
fn safe_method_label(method: &Method) -> &'static str {
    match method.as_str() {
        "GET" => "GET",
        "POST" => "POST",
        "HEAD" => "HEAD",
        "OPTIONS" => "OPTIONS",
        "PUT" => "PUT",
        "PATCH" => "PATCH",
        "DELETE" => "DELETE",
        _ => "OTHER",
    }
}

#[derive(Clone, Copy)]
struct ClientHash([u8; 32]);

fn canonical_ip(raw: &str) -> Option<String> {
    raw.trim().parse::<IpAddr>().ok().map(|ip| ip.to_string())
}

fn header_first(headers: &HeaderMap, name: &str) -> Option<String> {
    headers
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn derive_client_hash(
    req: &Request,
    trust_proxy: bool,
    trusted_proxies: &TrustedProxies,
) -> [u8; 32] {
    let remote_ip = req
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ci| ci.0.ip());
    let remote = remote_ip.map(|ip| ip.to_string());
    // Forwarding headers are trusted only when proxy trust is enabled *and* the
    // immediate peer is in a configured trusted-proxy source range. A missing
    // ConnectInfo (e.g. direct service calls) fails closed.
    let trusted_peer = trust_proxy
        && remote_ip
            .map(|ip| trusted_proxies.contains(ip))
            .unwrap_or(false);
    let selected: Option<String> = if trusted_peer {
        // Prefer the proxy-validated client IP over X-Forwarded-For.
        let cf = header_first(req.headers(), "cf-connecting-ip").and_then(|v| canonical_ip(&v));
        let xff = header_first(req.headers(), "x-forwarded-for")
            .and_then(|v| v.split(',').map(str::trim).find_map(canonical_ip));
        cf.or(xff).or_else(|| remote.clone())
    } else {
        // Never trust forwarding headers when not behind a trusted proxy.
        remote.clone()
    };
    let source = selected.as_deref().unwrap_or("unknown");
    let mut hasher = Sha256::new();
    hasher.update(b"client:");
    hasher.update(source.as_bytes());
    let digest = hasher.finalize();
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

fn log_request(
    config: &AppConfig,
    request_id: &str,
    method: &Method,
    path: &'static str,
    status: StatusCode,
    duration: Duration,
) {
    // Only request metadata is logged: never headers, bodies, phone numbers, or notes.
    let line = json!({
        "event": "request",
        "ts": unix_now(),
        "request_id": request_id,
        "method": safe_method_label(method),
        "path": path,
        "status": status.as_u16(),
        "duration_ms": (duration.as_secs_f64() * 1000.0 * 100.0).round() / 100.0,
    });
    emit_log(config, &line.to_string());
}

async fn request_context(State(state): State<AppState>, mut req: Request, next: Next) -> Response {
    let request_id = next_request_id();
    let method = req.method().clone();
    let path = safe_log_path(req.uri().path());
    let start = Instant::now();
    let client = ClientHash(derive_client_hash(
        &req,
        state.config.trust_proxy,
        &state.config.trusted_proxies,
    ));
    req.extensions_mut().insert(client);
    let mut response = match tokio::time::timeout(state.config.request_timeout, next.run(req)).await
    {
        Ok(response) => response,
        Err(_) => ApiError::new(
            StatusCode::REQUEST_TIMEOUT,
            "request_timeout",
            "request timed out",
        )
        .into_response(),
    };
    if let Ok(value) = HeaderValue::from_str(&request_id) {
        response.headers_mut().insert("x-request-id", value);
    }
    log_request(
        &state.config,
        &request_id,
        &method,
        path,
        response.status(),
        start.elapsed(),
    );
    response
}

async fn rate_limit(State(state): State<AppState>, req: Request, next: Next) -> Response {
    let target = match req.uri().path() {
        "/v1/lookup" => Some(("lookup", state.config.lookup_limiter.clone())),
        "/v1/report" => Some(("report", state.config.report_limiter.clone())),
        "/v1/snapshot/latest" | "/v1/snapshot/latest.bin" => {
            Some(("snapshot", state.config.snapshot_limiter.clone()))
        }
        "/health" => Some(("health", state.config.lookup_limiter.clone())),
        _ => None,
    };
    if let Some((bucket, limiter)) = target {
        let client = req
            .extensions()
            .get::<ClientHash>()
            .map(|c| c.0)
            .unwrap_or_else(|| {
                derive_client_hash(
                    &req,
                    state.config.trust_proxy,
                    &state.config.trusted_proxies,
                )
            });
        let key = hash_client_key(bucket, &hex::encode(client));
        if let Err(wait) = limiter.check(key) {
            return ApiError::rate_limited(wait).into_response();
        }
    }
    next.run(req).await
}

fn bearer_token(headers: &HeaderMap) -> Option<&str> {
    let raw = headers.get(AUTHORIZATION)?.to_str().ok()?.trim();
    let (scheme, token) = raw.split_once(' ')?;
    if !scheme.eq_ignore_ascii_case("bearer") {
        return None;
    }
    let token = token.trim();
    if token.is_empty() {
        None
    } else {
        Some(token)
    }
}

async fn admin_auth(State(state): State<AppState>, req: Request, next: Next) -> Response {
    let Some(expected) = state.config.admin_token_sha256 else {
        return ApiError::new(
            StatusCode::SERVICE_UNAVAILABLE,
            "admin_disabled",
            "admin import is disabled because EZCALL_GUARD_ADMIN_TOKEN is not set",
        )
        .into_response();
    };
    let authorized = bearer_token(req.headers())
        .map(|token| constant_time_eq(&sha256_token(token), &expected))
        .unwrap_or(false);
    if !authorized {
        let client = req
            .extensions()
            .get::<ClientHash>()
            .map(|c| c.0)
            .unwrap_or([0u8; 32]);
        let key = hash_client_key("admin_fail", &hex::encode(client));
        if let Err(wait) = state.config.admin_fail_limiter.check(key) {
            return ApiError::rate_limited(wait).into_response();
        }
        let mut err = ApiError::new(
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "missing or invalid bearer token",
        );
        err.extra_headers
            .push((WWW_AUTHENTICATE.as_str(), "Bearer".to_string()));
        return err.into_response();
    }
    next.run(req).await
}

async fn report_auth(State(state): State<AppState>, req: Request, next: Next) -> Response {
    let Some(expected) = state.config.report_token_sha256 else {
        return next.run(req).await;
    };
    let authorized = bearer_token(req.headers())
        .map(|token| constant_time_eq(&sha256_token(token), &expected))
        .unwrap_or(false);
    if !authorized {
        let client = req
            .extensions()
            .get::<ClientHash>()
            .map(|c| c.0)
            .unwrap_or([0u8; 32]);
        let key = hash_client_key("report_fail", &hex::encode(client));
        if let Err(wait) = state.config.admin_fail_limiter.check(key) {
            return ApiError::rate_limited(wait).into_response();
        }
        let mut err = ApiError::new(
            StatusCode::UNAUTHORIZED,
            "unauthorized",
            "missing or invalid bearer token",
        );
        err.extra_headers
            .push((WWW_AUTHENTICATE.as_str(), "Bearer".to_string()));
        return err.into_response();
    }
    next.run(req).await
}

// ---------------------------------------------------------------------------
// Handlers

fn compact_json(status: StatusCode, value: &impl Serialize) -> Result<Response, ApiError> {
    let bytes = serde_json::to_vec(value).map_err(|_| ApiError::internal())?;
    Response::builder()
        .status(status)
        .header(CONTENT_TYPE, "application/json")
        .header(CACHE_CONTROL, "no-store")
        .header("x-content-type-options", "nosniff")
        .body(Body::from(bytes))
        .map_err(|_| ApiError::internal())
}

async fn health(State(state): State<AppState>) -> Response {
    let db = state.db.clone();
    let result = tokio::task::spawn_blocking(move || db.health_check()).await;
    let ok = matches!(result, Ok(Ok(())));
    if ok {
        Response::builder()
            .status(StatusCode::OK)
            .header(CONTENT_TYPE, "application/json")
            .header(CACHE_CONTROL, "no-store")
            .body(Body::from("{\"ok\":true}"))
            .unwrap()
    } else {
        Response::builder()
            .status(StatusCode::SERVICE_UNAVAILABLE)
            .header(CONTENT_TYPE, "application/json")
            .header(CACHE_CONTROL, "no-store")
            .body(Body::from("{\"ok\":false}"))
            .unwrap()
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LookupRequest {
    numbers: Vec<String>,
}

async fn lookup(
    State(state): State<AppState>,
    payload: Result<Json<LookupRequest>, JsonRejection>,
) -> Result<Response, ApiError> {
    let Json(req) = payload.map_err(map_json_rejection)?;
    if req.numbers.is_empty() || req.numbers.len() > MAX_NUMBERS_PER_LOOKUP {
        return Err(ApiError::bad_request(
            "invalid_request",
            format!("numbers must contain between 1 and {MAX_NUMBERS_PER_LOOKUP} entries"),
        ));
    }
    let numbers = normalize_batch(&req.numbers).map_err(|idx| {
        ApiError::bad_request(
            "invalid_number",
            format!("numbers[{idx}] is not a valid phone number"),
        )
    })?;
    let now = unix_now();
    let scoring = state.config.scoring;
    let db = state.db.clone();
    let results = tokio::task::spawn_blocking(move || db.lookup_batch(&numbers, now, &scoring))
        .await
        .map_err(|err| join_error(&state.config, err))?
        .map_err(|err| map_db_error(&state.config, err))?;
    compact_json(StatusCode::OK, &json!({ "results": results }))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReportRequest {
    number: String,
    kind: ReportKind,
    #[serde(default)]
    label: Option<String>,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    note: Option<String>,
}

#[derive(Serialize)]
struct ReportResponse {
    ok: bool,
    duplicate: bool,
    #[serde(flatten)]
    result: LookupResult,
}

async fn report(
    State(state): State<AppState>,
    headers: HeaderMap,
    payload: Result<Json<ReportRequest>, JsonRejection>,
) -> Result<Response, ApiError> {
    let raw_key = headers
        .get("idempotency-key")
        .or_else(|| headers.get("x-ezcall-report-id"))
        .and_then(|v| v.to_str().ok())
        .ok_or_else(|| {
            ApiError::bad_request(
                "missing_idempotency_key",
                "Idempotency-Key or X-Ezcall-Report-ID header is required",
            )
        })?;
    let report_key = validate_report_key(raw_key).map_err(|_| {
        ApiError::bad_request(
            "invalid_idempotency_key",
            "idempotency key must be 1-128 token characters",
        )
    })?;

    let Json(req) = payload.map_err(map_json_rejection)?;
    let number = normalize_number(&req.number).map_err(|_| {
        ApiError::bad_request("invalid_number", "number is not a valid phone number")
    })?;
    let label = validate_label(req.label).map_err(|_| {
        ApiError::bad_request("invalid_label", "label must be 1-64 printable characters")
    })?;
    let category = validate_category(req.category).map_err(|_| {
        ApiError::bad_request(
            "invalid_category",
            "category must match [a-z0-9_.-] and be at most 32 characters",
        )
    })?;
    let note = validate_note(req.note).map_err(|_| {
        ApiError::bad_request("invalid_note", "note must be at most 500 characters")
    })?;

    match req.kind {
        ReportKind::Label if label.is_none() => {
            return Err(ApiError::bad_request(
                "invalid_label",
                "label is required for label reports",
            ));
        }
        ReportKind::Correction if label.is_none() && category.is_none() => {
            return Err(ApiError::bad_request(
                "invalid_correction",
                "correction reports require a label or category",
            ));
        }
        _ => {}
    }

    let input = ReportInput {
        report_key,
        number,
        kind: req.kind,
        label,
        category,
        note,
    };
    let now = unix_now();
    let scoring = state.config.scoring;
    let db = state.db.clone();
    let outcome = tokio::task::spawn_blocking(move || db.submit_report(&input, now, &scoring))
        .await
        .map_err(|err| join_error(&state.config, err))?
        .map_err(|err| map_db_error(&state.config, err))?;
    match outcome {
        ReportSubmit::New(result) => compact_json(
            StatusCode::OK,
            &ReportResponse {
                ok: true,
                duplicate: false,
                result,
            },
        ),
        ReportSubmit::Duplicate(result) => compact_json(
            StatusCode::OK,
            &ReportResponse {
                ok: true,
                duplicate: true,
                result,
            },
        ),
        ReportSubmit::Conflict => Err(ApiError::new(
            StatusCode::CONFLICT,
            "idempotency_conflict",
            "this idempotency key was already used for a different number or report kind",
        )),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportEntryRequest {
    number: String,
    #[serde(default)]
    label: Option<String>,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    spam_count: Option<i64>,
    #[serde(default)]
    not_spam_count: Option<i64>,
    #[serde(default)]
    updated_at: Option<i64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportRequest {
    entries: Vec<ImportEntryRequest>,
}

async fn admin_import(
    State(state): State<AppState>,
    payload: Result<Json<ImportRequest>, JsonRejection>,
) -> Result<Response, ApiError> {
    let Json(req) = payload.map_err(map_json_rejection)?;
    if req.entries.is_empty() || req.entries.len() > MAX_IMPORT_ENTRIES {
        return Err(ApiError::bad_request(
            "invalid_request",
            format!("entries must contain between 1 and {MAX_IMPORT_ENTRIES} items"),
        ));
    }
    let mut entries = Vec::with_capacity(req.entries.len());
    for (idx, entry) in req.entries.into_iter().enumerate() {
        let number = normalize_number(&entry.number).map_err(|_| {
            ApiError::bad_request(
                "invalid_number",
                format!("entries[{idx}].number is not a valid phone number"),
            )
        })?;
        let label = validate_label(entry.label).map_err(|_| {
            ApiError::bad_request("invalid_label", format!("entries[{idx}].label is invalid"))
        })?;
        let category = validate_category(entry.category).map_err(|_| {
            ApiError::bad_request(
                "invalid_category",
                format!("entries[{idx}].category is invalid"),
            )
        })?;
        for (name, value) in [
            ("spam_count", entry.spam_count),
            ("not_spam_count", entry.not_spam_count),
        ] {
            if let Some(v) = value {
                if !(0..=MAX_IMPORT_COUNT).contains(&v) {
                    return Err(ApiError::bad_request(
                        "invalid_request",
                        format!("entries[{idx}].{name} is out of range"),
                    ));
                }
            }
        }
        if let Some(updated) = entry.updated_at {
            if !(1..=10_000_000_000).contains(&updated) {
                return Err(ApiError::bad_request(
                    "invalid_request",
                    format!("entries[{idx}].updated_at is out of range"),
                ));
            }
        }
        entries.push(ImportEntry {
            number,
            label,
            category,
            spam_count: entry.spam_count,
            not_spam_count: entry.not_spam_count,
            updated_at: entry.updated_at,
        });
    }
    let now = unix_now();
    let scoring = state.config.scoring;
    let db = state.db.clone();
    let (imported, version) =
        tokio::task::spawn_blocking(move || db.admin_import(&entries, now, &scoring))
            .await
            .map_err(|err| join_error(&state.config, err))?
            .map_err(|err| map_db_error(&state.config, err))?;
    compact_json(
        StatusCode::OK,
        &json!({ "ok": true, "imported": imported, "version": version }),
    )
}

async fn load_snapshot(state: &AppState) -> Result<Arc<CachedSnapshot>, ApiError> {
    let Some(key) = state.config.signing_key.clone() else {
        return Err(ApiError::new(
            StatusCode::SERVICE_UNAVAILABLE,
            "snapshot_unavailable",
            "snapshot signing is disabled because EZCALL_GUARD_SIGNING_KEY is not set",
        ));
    };

    // Fast path: compare cheap meta read with the cached snapshot version.
    let db = state.db.clone();
    let meta = tokio::task::spawn_blocking(move || db.snapshot_meta())
        .await
        .map_err(|err| join_error(&state.config, err))?
        .map_err(|err| map_db_error(&state.config, err))?;
    if let Some(existing) = state
        .snapshot_cache
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
    {
        if existing.version == meta.0 && existing.created_at == meta.1 {
            return Ok(existing.clone());
        }
    }

    // Serialize builds and coalesce concurrent misses.
    let _build_guard = state.snapshot_build_lock.lock().await;
    let db = state.db.clone();
    let meta = tokio::task::spawn_blocking(move || db.snapshot_meta())
        .await
        .map_err(|err| join_error(&state.config, err))?
        .map_err(|err| map_db_error(&state.config, err))?;
    if let Some(existing) = state
        .snapshot_cache
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .as_ref()
    {
        if existing.version == meta.0 && existing.created_at == meta.1 {
            return Ok(existing.clone());
        }
    }

    let db = state.db.clone();
    let scoring = state.config.scoring;
    let cache = state.snapshot_cache.clone();
    let config = state.config.clone();
    let built = tokio::task::spawn_blocking(
        move || -> Result<Arc<CachedSnapshot>, crate::db::BoxError> {
            let (version, created_at, entries) = db.snapshot_data(&scoring)?;
            // Never replace a newer cached snapshot with an older one; reuse equal/newer.
            if let Some(existing) = cache.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
                if existing.version > version
                    || (existing.version == version && existing.created_at >= created_at)
                {
                    return Ok(existing.clone());
                }
            }
            let entry_count = u32::try_from(entries.len())
                .map_err(|_| "too many snapshot entries".to_string())?;
            let bytes = encode_snapshot(version, created_at, &entries)?;
            let snapshot_signature = sign_snapshot(&key, &bytes);
            let manifest = build_manifest(
                &key,
                version,
                created_at,
                entry_count as usize,
                &bytes,
                &snapshot_signature,
            )?;
            let manifest_json = serde_json::to_vec(&manifest)?;
            // Strong ETag over the full manifest bytes (binds signature, key_id and key).
            let manifest_etag = format!("\"{}\"", sha256_hex(&manifest_json));
            let bin_etag = format!("\"{}\"", manifest.checksum);
            let cached = Arc::new(CachedSnapshot {
                version,
                created_at,
                bytes: Bytes::from(bytes),
                manifest_json: Bytes::from(manifest_json),
                manifest_etag,
                bin_etag,
            });
            let mut guard = cache.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(existing) = guard.as_ref() {
                if existing.version > version
                    || (existing.version == version && existing.created_at > created_at)
                {
                    return Ok(existing.clone());
                }
            }
            *guard = Some(cached.clone());
            Ok(cached)
        },
    )
    .await
    .map_err(|err| join_error(&config, err))?
    .map_err(|err| map_stage_error(&config, "snapshot_build", err))?;
    Ok(built)
}

fn if_none_match(headers: &HeaderMap, etag: &str) -> bool {
    headers
        .get(IF_NONE_MATCH)
        .and_then(|v| v.to_str().ok())
        .map(|raw| {
            raw.split(',').any(|part| {
                let part = part.trim();
                part == "*" || part.strip_prefix("W/").unwrap_or(part) == etag
            })
        })
        .unwrap_or(false)
}

async fn snapshot_manifest(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let snap = load_snapshot(&state).await?;
    if if_none_match(&headers, &snap.manifest_etag) {
        return Response::builder()
            .status(StatusCode::NOT_MODIFIED)
            .header(ETAG, &snap.manifest_etag)
            .header(CACHE_CONTROL, MANIFEST_CACHE)
            .header("x-snapshot-version", snap.version.to_string())
            .body(Body::empty())
            .map_err(|_| ApiError::internal());
    }
    Response::builder()
        .status(StatusCode::OK)
        .header(CONTENT_TYPE, "application/json")
        .header(CACHE_CONTROL, MANIFEST_CACHE)
        .header(ETAG, &snap.manifest_etag)
        .header(CONTENT_LENGTH, snap.manifest_json.len().to_string())
        .header("x-snapshot-version", snap.version.to_string())
        .header("x-content-type-options", "nosniff")
        .body(Body::from(snap.manifest_json.clone()))
        .map_err(|_| ApiError::internal())
}

async fn snapshot_bin(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let snap = load_snapshot(&state).await?;
    if if_none_match(&headers, &snap.bin_etag) {
        return Response::builder()
            .status(StatusCode::NOT_MODIFIED)
            .header(ETAG, &snap.bin_etag)
            .header(CACHE_CONTROL, SNAPSHOT_CACHE)
            .header("x-snapshot-version", snap.version.to_string())
            .body(Body::empty())
            .map_err(|_| ApiError::internal());
    }
    Response::builder()
        .status(StatusCode::OK)
        .header(CONTENT_TYPE, "application/octet-stream")
        .header(CACHE_CONTROL, SNAPSHOT_CACHE)
        .header(ETAG, &snap.bin_etag)
        .header(CONTENT_LENGTH, snap.bytes.len().to_string())
        .header("x-snapshot-version", snap.version.to_string())
        .header(
            "x-snapshot-checksum",
            snap.bin_etag.trim_matches('"').to_string(),
        )
        .header("x-content-type-options", "nosniff")
        .body(Body::from(snap.bytes.clone()))
        .map_err(|_| ApiError::internal())
}

async fn not_found() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "route not found")
}

async fn method_not_allowed() -> ApiError {
    ApiError::new(
        StatusCode::METHOD_NOT_ALLOWED,
        "method_not_allowed",
        "method not allowed for this route",
    )
}

pub fn router(state: AppState) -> Router {
    let lookup = Router::new()
        .route("/v1/lookup", post(lookup))
        .layer(axum::extract::DefaultBodyLimit::max(SMALL_BODY_LIMIT))
        .route_layer(middleware::from_fn_with_state(state.clone(), rate_limit));

    let reports = Router::new()
        .route("/v1/report", post(report))
        .layer(axum::extract::DefaultBodyLimit::max(SMALL_BODY_LIMIT))
        .route_layer(middleware::from_fn_with_state(state.clone(), report_auth))
        .route_layer(middleware::from_fn_with_state(state.clone(), rate_limit));

    let snapshots = Router::new()
        .route("/v1/snapshot/latest", get(snapshot_manifest))
        .route("/v1/snapshot/latest.bin", get(snapshot_bin))
        .route_layer(middleware::from_fn_with_state(state.clone(), rate_limit));

    let admin = Router::new()
        .route("/v1/admin/import", post(admin_import))
        .layer(axum::extract::DefaultBodyLimit::max(IMPORT_BODY_LIMIT))
        .route_layer(middleware::from_fn_with_state(state.clone(), admin_auth));

    let health = Router::new()
        .route("/health", get(health))
        .route_layer(middleware::from_fn_with_state(state.clone(), rate_limit));

    Router::new()
        .merge(health)
        .merge(snapshots)
        .merge(lookup)
        .merge(reports)
        .merge(admin)
        .fallback(not_found)
        .method_not_allowed_fallback(method_not_allowed)
        .layer(middleware::from_fn_with_state(
            state.clone(),
            request_context,
        ))
        .with_state(state)
}

fn build_state(config: &RuntimeConfig, now: i64) -> Result<AppState, String> {
    let db = Db::open_with_timeout(
        &config.db_path,
        config.pool_size,
        now,
        config.db_checkout_timeout,
    )
    .map_err(|e| e.to_string())?;
    match db.prune_reports_for_retention(now, config.app.report_retention_secs) {
        Ok(0) => {}
        Ok(removed) => eprintln!("{{\"event\":\"retention_prune\",\"removed\":{removed}}}"),
        Err(_) => eprintln!("{{\"event\":\"retention_prune_failed\"}}"),
    }
    Ok(AppState::new(db, config.app.clone()))
}

/// Open the database and build the router for `RuntimeConfig`.
pub fn build_app(config: &RuntimeConfig, now: i64) -> Result<Router, String> {
    Ok(router(build_state(config, now)?))
}

/// Build both the router and the shared state (including the opened database
/// handle) so the process can run periodic retention maintenance.
pub fn build_app_with_state(
    config: &RuntimeConfig,
    now: i64,
) -> Result<(Router, AppState), String> {
    let state = build_state(config, now)?;
    let app = router(state.clone());
    Ok((app, state))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env_config(pairs: &[(&str, &str)]) -> Result<RuntimeConfig, String> {
        RuntimeConfig::from_lookup(&|key| {
            pairs
                .iter()
                .find(|(name, _)| *name == key)
                .map(|(_, value)| (*value).to_string())
        })
    }

    #[test]
    fn log_paths_are_allowlisted_and_never_reflect_input() {
        assert_eq!(safe_log_path("/health"), "/health");
        assert_eq!(safe_log_path("/v1/lookup"), "/v1/lookup");
        assert_eq!(safe_log_path("/v1/+989123456789"), "/other");
        assert_eq!(safe_log_path("/v1/snapshot/123"), "/other");
        assert_eq!(safe_method_label(&Method::GET), "GET");
        assert_eq!(safe_method_label(&Method::POST), "POST");
        let custom = Method::from_bytes(b"+989123456789").unwrap();
        assert_eq!(safe_method_label(&custom), "OTHER");
    }

    #[test]
    fn config_defaults_are_valid() {
        let cfg = env_config(&[]).unwrap();
        assert_eq!(cfg.port, 8080);
        assert_eq!(cfg.pool_size, 4);
        assert_eq!(cfg.max_connections, 1024);
        assert!(cfg.request_timeout >= Duration::from_secs(1));
        assert!(cfg.header_timeout >= Duration::from_secs(1));
        assert!(cfg.app.report_token_sha256.is_none());
        assert_eq!(cfg.app.report_retention_secs, 30 * 86_400);
        assert_eq!(cfg.app.report_prune_interval_secs, 3_600);
        assert!(!cfg.app.trusted_proxies.is_empty());
        assert!(cfg
            .app
            .trusted_proxies
            .contains("127.0.0.1".parse().unwrap()));
        assert!(cfg.app.trusted_proxies.contains("::1".parse().unwrap()));
        assert!(!cfg
            .app
            .trusted_proxies
            .contains("203.0.113.5".parse().unwrap()));
    }

    #[test]
    fn trusted_proxy_ranges_parse_and_match() {
        let proxies = TrustedProxies::parse_csv("203.0.113.0/24, 2001:db8::/32, 10.0.0.1").unwrap();
        assert!(proxies.contains("203.0.113.200".parse().unwrap()));
        assert!(!proxies.contains("203.0.114.1".parse().unwrap()));
        assert!(proxies.contains("2001:db8::1".parse().unwrap()));
        assert!(!proxies.contains("2001:db9::1".parse().unwrap()));
        assert!(proxies.contains("10.0.0.1".parse().unwrap()));
        assert!(!proxies.contains("10.0.0.2".parse().unwrap()));
        // IPv4-mapped IPv6 peers match IPv4 ranges.
        assert!(proxies.contains("::ffff:203.0.113.7".parse().unwrap()));

        for bad in [
            "",
            " ",
            "not-an-ip",
            "203.0.113.0/33",
            "2001:db8::/129",
            "10.0.0.1,",
            "10.0.0.1/abc",
        ] {
            assert!(
                TrustedProxies::parse_csv(bad).is_err(),
                "expected reject {bad:?}"
            );
        }
        let cfg = env_config(&[("EZCALL_GUARD_TRUSTED_PROXIES", "203.0.113.0/24")]).unwrap();
        assert!(cfg
            .app
            .trusted_proxies
            .contains("203.0.113.9".parse().unwrap()));
        assert!(!cfg
            .app
            .trusted_proxies
            .contains("127.0.0.1".parse().unwrap()));
        assert!(env_config(&[("EZCALL_GUARD_TRUSTED_PROXIES", "bad-cidr")]).is_err());
        assert!(env_config(&[("EZCALL_GUARD_TRUSTED_PROXIES", "")]).is_err());
        assert!(env_config(&[("EZCALL_GUARD_MAX_CONNECTIONS", "0")]).is_err());
        assert!(env_config(&[("EZCALL_GUARD_MAX_CONNECTIONS", "abc")]).is_err());
        let limited = env_config(&[("EZCALL_GUARD_MAX_CONNECTIONS", "64")]).unwrap();
        assert_eq!(limited.max_connections, 64);
    }

    #[test]
    fn config_rejects_non_finite_and_invalid_numeric_values() {
        let float_keys = [
            "EZCALL_GUARD_SCORE_PRIOR_SPAM",
            "EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM",
            "EZCALL_GUARD_SCORE_HALF_LIFE_DAYS",
            "EZCALL_GUARD_REPORT_RATE_CAPACITY",
            "EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_LOOKUP_RATE_CAPACITY",
            "EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_SNAPSHOT_RATE_CAPACITY",
            "EZCALL_GUARD_SNAPSHOT_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_ADMIN_FAIL_RATE_CAPACITY",
            "EZCALL_GUARD_ADMIN_FAIL_RATE_REFILL_PER_SEC",
        ];
        for key in float_keys {
            for bad in [
                "NaN",
                "nan",
                "inf",
                "-inf",
                "Infinity",
                "-Infinity",
                "abc",
                "1e999",
            ] {
                assert!(
                    env_config(&[(key, bad)]).is_err(),
                    "expected reject {key}={bad}"
                );
            }
        }
        for key in [
            "EZCALL_GUARD_HEADER_TIMEOUT_SECS",
            "EZCALL_GUARD_REQUEST_TIMEOUT_SECS",
            "EZCALL_GUARD_SHUTDOWN_TIMEOUT_SECS",
            "EZCALL_GUARD_DB_CHECKOUT_TIMEOUT_MS",
            "EZCALL_GUARD_MAX_CONNECTIONS",
            "EZCALL_GUARD_REPORT_RETENTION_DAYS",
            "EZCALL_GUARD_REPORT_PRUNE_INTERVAL_SECS",
        ] {
            for bad in ["NaN", "inf", "0", "-1", "1.5", "abc"] {
                assert!(
                    env_config(&[(key, bad)]).is_err(),
                    "expected reject {key}={bad}"
                );
            }
        }
        for key in [
            "PORT",
            "EZCALL_GUARD_POOL_SIZE",
            "EZCALL_GUARD_RATE_MAX_KEYS",
        ] {
            for bad in ["NaN", "inf", "-1", "1.5", "abc"] {
                assert!(
                    env_config(&[(key, bad)]).is_err(),
                    "expected reject {key}={bad}"
                );
            }
        }
        for key in [
            "EZCALL_GUARD_REPORT_RATE_CAPACITY",
            "EZCALL_GUARD_LOOKUP_RATE_CAPACITY",
            "EZCALL_GUARD_SNAPSHOT_RATE_CAPACITY",
            "EZCALL_GUARD_ADMIN_FAIL_RATE_CAPACITY",
        ] {
            assert!(env_config(&[(key, "0")]).is_err());
            assert!(env_config(&[(key, "-1")]).is_err());
        }
        for key in [
            "EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_SNAPSHOT_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_ADMIN_FAIL_RATE_REFILL_PER_SEC",
            "EZCALL_GUARD_SCORE_PRIOR_SPAM",
            "EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM",
        ] {
            assert!(env_config(&[(key, "-0.1")]).is_err());
        }
        assert!(env_config(&[
            ("EZCALL_GUARD_SCORE_PRIOR_SPAM", "0"),
            ("EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM", "0")
        ])
        .is_err());
        assert!(env_config(&[("EZCALL_GUARD_SCORE_HALF_LIFE_DAYS", "0")]).is_err());
        assert!(env_config(&[("EZCALL_GUARD_SIGNING_KEY", "not-hex")]).is_err());
    }

    #[test]
    fn config_accepts_valid_overrides() {
        let cfg = env_config(&[
            ("EZCALL_GUARD_REPORT_RATE_CAPACITY", "5"),
            ("EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC", "0"),
            ("EZCALL_GUARD_HEADER_TIMEOUT_SECS", "3"),
            ("EZCALL_GUARD_REQUEST_TIMEOUT_SECS", "4"),
            ("EZCALL_GUARD_SHUTDOWN_TIMEOUT_SECS", "5"),
            ("EZCALL_GUARD_DB_CHECKOUT_TIMEOUT_MS", "250"),
            ("EZCALL_GUARD_REPORT_RETENTION_DAYS", "7"),
            ("EZCALL_GUARD_REPORT_PRUNE_INTERVAL_SECS", "120"),
            ("EZCALL_GUARD_REPORT_TOKEN", "report-secret"),
        ])
        .unwrap();
        assert_eq!(cfg.header_timeout, Duration::from_secs(3));
        assert_eq!(cfg.request_timeout, Duration::from_secs(4));
        assert_eq!(cfg.shutdown_timeout, Duration::from_secs(5));
        assert_eq!(cfg.db_checkout_timeout, Duration::from_millis(250));
        assert_eq!(cfg.app.report_retention_secs, 7 * 86_400);
        assert_eq!(cfg.app.report_prune_interval_secs, 120);
        assert!(cfg.app.report_token_sha256.is_some());
        let empty_token = env_config(&[("EZCALL_GUARD_REPORT_TOKEN", "  ")]).unwrap();
        assert!(empty_token.app.report_token_sha256.is_none());
        let aliased = env_config(&[("EZGUARD_REPORT_TOKEN", "alias-secret")]).unwrap();
        assert!(aliased.app.report_token_sha256.is_some());
        assert!(env_config(&[("EZCALL_GUARD_REPORT_RETENTION_DAYS", "36501")]).is_err());
    }

    #[tokio::test]
    async fn request_timeout_middleware_returns_408() {
        use tower::ServiceExt;
        let path = crate::db::temp_db_path("request-timeout");
        let db = Db::open(&path, 1, 1_700_000_000).unwrap();
        let sink: LogSink = Arc::new(|_line: &str| {});
        let config = AppConfig::new(
            None,
            None,
            ScoringParams::default(),
            TokenBucketLimiter::new(100.0, 1.0, 10),
            TokenBucketLimiter::new(100.0, 1.0, 10),
            TokenBucketLimiter::new(100.0, 1.0, 10),
            TokenBucketLimiter::new(100.0, 1.0, 10),
            false,
            Duration::from_millis(40),
        )
        .unwrap()
        .with_log_sink(sink);
        let state = AppState::new(db, config);
        let app = Router::new()
            .route(
                "/slow",
                get(|| async {
                    tokio::time::sleep(Duration::from_secs(2)).await;
                    "ok"
                }),
            )
            .layer(middleware::from_fn_with_state(
                state.clone(),
                request_context,
            ))
            .with_state(state);
        let response = app
            .oneshot(Request::builder().uri("/slow").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::REQUEST_TIMEOUT);
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(format!("{}-wal", path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", path.display()));
    }
}
