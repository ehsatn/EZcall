//! HTTP API, runtime configuration, middleware and handlers.

use crate::db::{Db, ImportEntry, LookupResult, ReportInput, ReportKind, ReportSubmit};
use crate::normalize::{
    normalize_batch, normalize_number, validate_category, validate_label, validate_note,
    validate_report_key, MAX_NUMBERS_PER_LOOKUP,
};
use crate::ratelimit::{hash_client_key, TokenBucketLimiter};
use crate::scoring::ScoringParams;
use crate::snapshot::{
    build_manifest, encode_snapshot, parse_signing_key, sign_snapshot, SnapshotEntry,
};
use axum::body::Body;
use axum::extract::rejection::JsonRejection;
use axum::extract::{ConnectInfo, Extension, Request, State};
use axum::http::header::{
    AUTHORIZATION, CACHE_CONTROL, CONTENT_LENGTH, CONTENT_TYPE, ETAG, IF_NONE_MATCH, RETRY_AFTER,
    WWW_AUTHENTICATE,
};
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use ed25519_dalek::SigningKey;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::net::SocketAddr;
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

#[derive(Clone)]
pub struct AppConfig {
    pub scoring: ScoringParams,
    pub admin_token_sha256: Option<[u8; 32]>,
    pub signing_key: Option<Arc<SigningKey>>,
    pub report_limiter: Arc<TokenBucketLimiter>,
    pub lookup_limiter: Arc<TokenBucketLimiter>,
    pub trust_proxy: bool,
}

impl AppConfig {
    pub fn new(
        admin_token: Option<&str>,
        signing_seed_hex: Option<&str>,
        scoring: ScoringParams,
        report_limiter: TokenBucketLimiter,
        lookup_limiter: TokenBucketLimiter,
        trust_proxy: bool,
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
            trust_proxy,
        })
    }
}

pub struct CachedSnapshot {
    pub version: u64,
    pub created_at: i64,
    pub bytes: Vec<u8>,
    pub manifest_json: Vec<u8>,
    pub manifest_etag: String,
    pub bin_etag: String,
}

#[derive(Clone)]
pub struct AppState {
    pub db: Db,
    pub config: Arc<AppConfig>,
    pub snapshot_cache: Arc<Mutex<Option<Arc<CachedSnapshot>>>>,
}

impl AppState {
    pub fn new(db: Db, config: AppConfig) -> Self {
        Self {
            db,
            config: Arc::new(config),
            snapshot_cache: Arc::new(Mutex::new(None)),
        }
    }
}

#[derive(Clone)]
pub struct RuntimeConfig {
    pub host: String,
    pub port: u16,
    pub db_path: PathBuf,
    pub pool_size: usize,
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
        Some(raw) => raw
            .trim()
            .parse::<f64>()
            .map_err(|_| format!("{key} must be a number")),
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
        let max_keys = env_or(get, "EZCALL_GUARD_RATE_MAX_KEYS", "50000")
            .trim()
            .parse::<usize>()
            .map_err(|_| "EZCALL_GUARD_RATE_MAX_KEYS must be an integer".to_string())?
            .max(1);
        if report_cap <= 0.0 || lookup_cap <= 0.0 || report_refill < 0.0 || lookup_refill < 0.0 {
            return Err("rate limit capacity must be > 0 and refill >= 0".into());
        }

        let admin_token = get("EZCALL_GUARD_ADMIN_TOKEN");
        let signing_seed = get("EZCALL_GUARD_SIGNING_KEY");
        let app = AppConfig::new(
            admin_token.as_deref(),
            signing_seed.as_deref(),
            scoring,
            TokenBucketLimiter::new(report_cap, report_refill, max_keys),
            TokenBucketLimiter::new(lookup_cap, lookup_refill, max_keys),
            trust_proxy,
        )?;
        Ok(Self {
            host,
            port,
            db_path,
            pool_size,
            app,
        })
    }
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

fn join_error(_err: tokio::task::JoinError) -> ApiError {
    // Log only a fixed stage label: join errors could in principle include task payload text.
    eprintln!("{{\"event\":\"error\",\"stage\":\"background_task\"}}");
    ApiError::internal()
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

#[derive(Clone, Copy)]
struct ClientHash([u8; 32]);

fn derive_client_hash(req: &Request, trust_proxy: bool) -> [u8; 32] {
    let mut source = "unknown";
    let header_value = |name: &str| -> Option<String> {
        req.headers()
            .get(name)
            .and_then(|v| v.to_str().ok())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    };
    let forwarded = header_value("x-forwarded-for").and_then(|v| {
        v.split(',')
            .next()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
    });
    let cf_ip = header_value("cf-connecting-ip");
    let remote = req
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ci| ci.0.ip().to_string());

    let owned: String;
    if trust_proxy {
        if let Some(ip) = forwarded.or(cf_ip) {
            owned = ip;
            source = owned.as_str();
        } else if let Some(ip) = remote {
            owned = ip;
            source = owned.as_str();
        }
    } else if let Some(ip) = remote {
        owned = ip;
        source = owned.as_str();
    } else if let Some(ip) = forwarded.or(cf_ip) {
        owned = ip;
        source = owned.as_str();
    }
    let mut hasher = Sha256::new();
    hasher.update(b"client:");
    hasher.update(source.as_bytes());
    let digest = hasher.finalize();
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

fn log_request(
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
        "method": method.as_str(),
        "path": path,
        "status": status.as_u16(),
        "duration_ms": (duration.as_secs_f64() * 1000.0 * 100.0).round() / 100.0,
    });
    eprintln!("{line}");
}

async fn request_context(State(state): State<AppState>, mut req: Request, next: Next) -> Response {
    let request_id = next_request_id();
    let method = req.method().clone();
    let path = safe_log_path(req.uri().path());
    let start = Instant::now();
    let client = ClientHash(derive_client_hash(&req, state.config.trust_proxy));
    req.extensions_mut().insert(client);
    let mut response = next.run(req).await;
    if let Ok(value) = HeaderValue::from_str(&request_id) {
        response.headers_mut().insert("x-request-id", value);
    }
    log_request(
        &request_id,
        &method,
        path,
        response.status(),
        start.elapsed(),
    );
    response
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
    let ok = match result {
        Ok(Ok(())) => true,
        _ => false,
    };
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
    Extension(client): Extension<ClientHash>,
    payload: Result<Json<LookupRequest>, JsonRejection>,
) -> Result<Response, ApiError> {
    let bucket_key = hash_client_key("lookup", &hex::encode(client.0));
    state
        .config
        .lookup_limiter
        .check(bucket_key)
        .map_err(ApiError::rate_limited)?;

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
        .map_err(join_error)?
        .map_err(|_| ApiError::internal())?;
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
    Extension(client): Extension<ClientHash>,
    headers: HeaderMap,
    payload: Result<Json<ReportRequest>, JsonRejection>,
) -> Result<Response, ApiError> {
    let bucket_key = hash_client_key("report", &hex::encode(client.0));
    state
        .config
        .report_limiter
        .check(bucket_key)
        .map_err(ApiError::rate_limited)?;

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
        .map_err(join_error)?
        .map_err(|_| ApiError::internal())?;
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
    let db = state.db.clone();
    let (imported, version) = tokio::task::spawn_blocking(move || db.admin_import(&entries, now))
        .await
        .map_err(join_error)?
        .map_err(|_| ApiError::internal())?;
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
    let db = state.db.clone();
    let scoring = state.config.scoring;
    let cache = state.snapshot_cache.clone();
    let built = tokio::task::spawn_blocking(
        move || -> Result<Arc<CachedSnapshot>, crate::db::BoxError> {
            let (version, created_at) = db.snapshot_meta()?;
            if let Some(existing) = cache.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
                if existing.version == version && existing.created_at == created_at {
                    return Ok(existing.clone());
                }
            }
            let entries: Vec<SnapshotEntry> = db.snapshot_entries(created_at, &scoring)?;
            let bytes = encode_snapshot(version, created_at, &entries)?;
            let signature = sign_snapshot(&key, &bytes);
            let manifest =
                build_manifest(&key, version, created_at, entries.len(), &bytes, &signature);
            let manifest_json = serde_json::to_vec(&manifest)?;
            let manifest_etag = format!("\"{}-{}\"", version, manifest.checksum);
            let bin_etag = format!("\"{}\"", manifest.checksum);
            let cached = Arc::new(CachedSnapshot {
                version,
                created_at,
                bytes,
                manifest_json,
                manifest_etag,
                bin_etag,
            });
            *cache.lock().unwrap_or_else(|e| e.into_inner()) = Some(cached.clone());
            Ok(cached)
        },
    )
    .await
    .map_err(join_error)?
    .map_err(|_err| {
        // Fixed log line only; do not risk echoing stored values from an error.
        eprintln!("{{\"event\":\"error\",\"stage\":\"snapshot_build\"}}");
        ApiError::internal()
    })?;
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
    let lookup_and_report = Router::new()
        .route("/v1/lookup", post(lookup))
        .route("/v1/report", post(report))
        .layer(axum::extract::DefaultBodyLimit::max(SMALL_BODY_LIMIT));

    let admin = Router::new()
        .route("/v1/admin/import", post(admin_import))
        .layer(axum::extract::DefaultBodyLimit::max(IMPORT_BODY_LIMIT))
        .route_layer(middleware::from_fn_with_state(state.clone(), admin_auth));

    Router::new()
        .route("/health", get(health))
        .route("/v1/snapshot/latest", get(snapshot_manifest))
        .route("/v1/snapshot/latest.bin", get(snapshot_bin))
        .merge(lookup_and_report)
        .merge(admin)
        .fallback(not_found)
        .method_not_allowed_fallback(method_not_allowed)
        .layer(middleware::from_fn_with_state(
            state.clone(),
            request_context,
        ))
        .with_state(state)
}

/// Open the database and build the router for `RuntimeConfig`.
pub fn build_app(config: &RuntimeConfig, now: i64) -> Result<Router, String> {
    let db = Db::open(&config.db_path, config.pool_size, now).map_err(|e| e.to_string())?;
    Ok(router(AppState::new(db, config.app.clone())))
}

#[cfg(test)]
mod tests {
    use super::safe_log_path;

    #[test]
    fn log_paths_are_allowlisted_and_never_reflect_input() {
        assert_eq!(safe_log_path("/health"), "/health");
        assert_eq!(safe_log_path("/v1/lookup"), "/v1/lookup");
        assert_eq!(safe_log_path("/v1/+989123456789"), "/other");
        assert_eq!(safe_log_path("/v1/snapshot/123"), "/other");
    }
}
