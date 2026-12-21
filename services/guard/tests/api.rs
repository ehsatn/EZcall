use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::http::{HeaderMap, Method, Request, StatusCode};
use axum::Router;
use ezcall_guard::ratelimit::TokenBucketLimiter;
use ezcall_guard::scoring::ScoringParams;
use ezcall_guard::snapshot::{
    decode_snapshot, sha256_hex, verify_manifest_and_snapshot, SnapshotManifest,
};
use ezcall_guard::{
    build_app, unix_now, AppConfig, Db, LogSink, ReportInput, ReportKind, RuntimeConfig,
    TrustedProxies,
};
use futures_util::future::join_all;
use http_body_util::BodyExt;
use serde_json::{json, Value};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tower::ServiceExt;

static COUNTER: AtomicU64 = AtomicU64::new(0);

const ADMIN: &str = "test-admin-token";
const SEED_HEX: &str = "0707070707070707070707070707070707070707070707070707070707070707";

struct TestServer {
    app: Router,
    path: PathBuf,
}

impl Drop for TestServer {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
        let _ = std::fs::remove_file(format!("{}-wal", self.path.display()));
        let _ = std::fs::remove_file(format!("{}-shm", self.path.display()));
    }
}

fn unique_path(tag: &str) -> PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    std::env::temp_dir().join(format!(
        "ezcall-guard-test-{tag}-{}-{nanos}-{n}.sqlite3",
        std::process::id()
    ))
}

#[allow(clippy::too_many_arguments)]
fn build_server_full(
    admin: Option<&str>,
    seed: Option<&str>,
    report_cap: f64,
    report_refill: f64,
    lookup_cap: f64,
    lookup_refill: f64,
    snapshot_cap: f64,
    snapshot_refill: f64,
    admin_fail_cap: f64,
    admin_fail_refill: f64,
    trust_proxy: bool,
    log_sink: Option<LogSink>,
) -> TestServer {
    let path = unique_path("api");
    let mut app_config = AppConfig::new(
        admin,
        seed,
        ScoringParams::default(),
        TokenBucketLimiter::new(report_cap, report_refill, 10_000),
        TokenBucketLimiter::new(lookup_cap, lookup_refill, 10_000),
        TokenBucketLimiter::new(snapshot_cap, snapshot_refill, 10_000),
        TokenBucketLimiter::new(admin_fail_cap, admin_fail_refill, 10_000),
        trust_proxy,
        Duration::from_secs(15),
    )
    .unwrap();
    if let Some(sink) = log_sink {
        app_config = app_config.with_log_sink(sink);
    }
    let runtime = RuntimeConfig {
        host: "127.0.0.1".into(),
        port: 0,
        db_path: path.clone(),
        pool_size: 4,
        max_connections: 1024,
        header_timeout: Duration::from_secs(10),
        request_timeout: Duration::from_secs(15),
        shutdown_timeout: Duration::from_secs(10),
        db_checkout_timeout: Duration::from_millis(5_000),
        app: app_config,
    };
    let app = build_app(&runtime, unix_now()).unwrap();
    TestServer { app, path }
}

fn build_server_with_trusted_proxies(
    trusted_proxies: TrustedProxies,
    report_cap: f64,
    report_refill: f64,
) -> TestServer {
    let path = unique_path("api-trusted");
    let app_config = AppConfig::new(
        Some(ADMIN),
        Some(SEED_HEX),
        ScoringParams::default(),
        TokenBucketLimiter::new(report_cap, report_refill, 10_000),
        TokenBucketLimiter::new(100.0, 0.0, 10_000),
        TokenBucketLimiter::new(100.0, 0.0, 10_000),
        TokenBucketLimiter::new(100.0, 0.0, 10_000),
        true,
        Duration::from_secs(15),
    )
    .unwrap()
    .with_trusted_proxies(trusted_proxies);
    let runtime = RuntimeConfig {
        host: "127.0.0.1".into(),
        port: 0,
        db_path: path.clone(),
        pool_size: 4,
        max_connections: 1024,
        header_timeout: Duration::from_secs(10),
        request_timeout: Duration::from_secs(15),
        shutdown_timeout: Duration::from_secs(10),
        db_checkout_timeout: Duration::from_millis(5_000),
        app: app_config,
    };
    let app = build_app(&runtime, unix_now()).unwrap();
    TestServer { app, path }
}

#[allow(clippy::too_many_arguments)]
fn server_with(
    admin: Option<&str>,
    seed: Option<&str>,
    report_cap: f64,
    report_refill: f64,
    lookup_cap: f64,
    lookup_refill: f64,
    trust_proxy: bool,
) -> TestServer {
    build_server_full(
        admin,
        seed,
        report_cap,
        report_refill,
        lookup_cap,
        lookup_refill,
        10_000.0,
        10_000.0,
        1_000.0,
        1_000.0,
        trust_proxy,
        None,
    )
}

fn server() -> TestServer {
    server_with(
        Some(ADMIN),
        Some(SEED_HEX),
        10_000.0,
        10_000.0,
        10_000.0,
        10_000.0,
        true,
    )
}

async fn send(app: &Router, mut req: Request<Body>) -> (StatusCode, HeaderMap, Vec<u8>) {
    // Default oneshot requests to a loopback peer so tests exercise the default
    // trusted-proxy range; tests that need an untrusted/missing peer insert
    // their own ConnectInfo explicitly.
    if req.extensions().get::<ConnectInfo<SocketAddr>>().is_none() {
        req.extensions_mut()
            .insert(ConnectInfo(SocketAddr::from(([127, 0, 0, 1], 0))));
    }
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let headers = resp.headers().clone();
    let bytes = resp
        .into_body()
        .collect()
        .await
        .unwrap()
        .to_bytes()
        .to_vec();
    (status, headers, bytes)
}

fn json_body(value: &Value) -> String {
    serde_json::to_string(value).unwrap()
}

fn request(
    method: &str,
    uri: &str,
    body: Option<String>,
    headers: &[(&str, &str)],
) -> Request<Body> {
    let mut builder = Request::builder().method(method).uri(uri);
    for (name, value) in headers {
        builder = builder.header(*name, *value);
    }
    builder
        .body(match body {
            Some(text) => Body::from(text),
            None => Body::empty(),
        })
        .unwrap()
}

fn parse(bytes: &[u8]) -> Value {
    serde_json::from_slice(bytes).unwrap()
}

fn import_req(token: Option<&str>, entries: Value) -> Request<Body> {
    let mut headers = vec![("content-type", "application/json")];
    let auth_header;
    let mut all = Vec::new();
    if let Some(token) = token {
        auth_header = format!("Bearer {token}");
        all.push(("authorization", auth_header.as_str()));
    }
    all.append(&mut headers);
    request(
        "POST",
        "/v1/admin/import",
        Some(json_body(&json!({ "entries": entries }))),
        &all,
    )
}

fn lookup_req(numbers: Value, ip: &str) -> Request<Body> {
    request(
        "POST",
        "/v1/lookup",
        Some(json_body(&json!({ "numbers": numbers }))),
        &[
            ("content-type", "application/json"),
            ("x-forwarded-for", ip),
        ],
    )
}

fn report_req(
    number: &str,
    kind: &str,
    key: Option<&str>,
    extra: Value,
    ip: &str,
) -> Request<Body> {
    let mut body = json!({ "number": number, "kind": kind });
    if let Value::Object(map) = extra {
        for (k, v) in map {
            body[k] = v;
        }
    }
    let mut headers: Vec<(&str, String)> = vec![
        ("content-type", "application/json".to_string()),
        ("x-forwarded-for", ip.to_string()),
    ];
    if let Some(key) = key {
        headers.push(("idempotency-key", key.to_string()));
    }
    let refs: Vec<(&str, &str)> = headers.iter().map(|(k, v)| (*k, v.as_str())).collect();
    request("POST", "/v1/report", Some(json_body(&body)), &refs)
}

fn report_req_with_headers(
    number: &str,
    key: &str,
    extra_headers: &[(&str, &str)],
) -> Request<Body> {
    let body = json_body(&json!({ "number": number, "kind": "spam" }));
    let mut headers: Vec<(&str, String)> = vec![
        ("content-type", "application/json".to_string()),
        ("idempotency-key", key.to_string()),
    ];
    for (name, value) in extra_headers {
        headers.push((*name, (*value).to_string()));
    }
    let refs: Vec<(&str, &str)> = headers.iter().map(|(k, v)| (*k, v.as_str())).collect();
    request("POST", "/v1/report", Some(body), &refs)
}

fn with_connect_info(mut req: Request<Body>, addr: [u8; 4], port: u16) -> Request<Body> {
    req.extensions_mut()
        .insert(ConnectInfo(SocketAddr::from((addr, port))));
    req
}

#[tokio::test]
async fn health_returns_ok_only_json() {
    let s = server();
    let (status, headers, body) = send(&s.app, request("GET", "/health", None, &[])).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(body, b"{\"ok\":true}");
    assert_eq!(headers.get("content-type").unwrap(), "application/json");
    assert!(headers.contains_key("x-request-id"));
}

#[tokio::test]
async fn admin_auth_and_import_validation() {
    // Disabled when env token is unset: 503 even without credentials/body.
    let disabled = server_with(None, Some(SEED_HEX), 100.0, 0.0, 100.0, 0.0, true);
    let (status, _, body) = send(&disabled.app, import_req(None, json!([]))).await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(parse(&body)["error"], "admin_disabled");

    let s = server();
    let entries = json!([{
        "number": "+98 912 345 6789",
        "label": "Bank",
        "category": "Verified",
        "updated_at": unix_now()
    }]);

    let (status, headers, body) = send(&s.app, import_req(None, entries.clone())).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(headers.get("www-authenticate").unwrap(), "Bearer");
    assert_eq!(parse(&body)["error"], "unauthorized");

    let (status, _, _) = send(&s.app, import_req(Some("wrong"), entries.clone())).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    let (status, _, body) = send(&s.app, import_req(Some(ADMIN), entries.clone())).await;
    assert_eq!(status, StatusCode::OK);
    let parsed = parse(&body);
    assert_eq!(parsed["ok"], true);
    assert_eq!(parsed["imported"], 1);
    assert_eq!(parsed["version"], 2);

    // Invalid entries are rejected without echoing values.
    let bad_entries = json!([{ "number": "+98 secret-phone" }]);
    let (status, _, body) = send(&s.app, import_req(Some(ADMIN), bad_entries)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let text = String::from_utf8_lossy(&body);
    assert!(!text.contains("secret-phone"));

    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), json!([]))).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let bad_count = json!([{ "number": "+989123456789", "spam_count": -1 }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), bad_count)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let unknown_field = json!([{ "number": "+989123456789", "bogus": true }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), unknown_field)).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

#[tokio::test]
async fn batch_lookup_normalizes_dedupes_and_handles_unknowns() {
    let s = server();
    let now = unix_now();
    let entries = json!([
        {
            "number": "+989123456789",
            "label": "Bank",
            "category": "Verified",
            "updated_at": now
        },
        {
            "number": "+15551234567",
            "label": "Telemarketer",
            "category": "telemarketer",
            "spam_count": 5,
            "not_spam_count": 1,
            "updated_at": now
        }
    ]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);

    let numbers = json!([
        "+98 912 345 6789",
        "+۹۸۹۱۲۳۴۵۶۷۸۹",
        "+15551234567",
        "+15559999999"
    ]);
    let (status, _, body) = send(&s.app, lookup_req(numbers, "203.0.113.1")).await;
    assert_eq!(status, StatusCode::OK);
    let parsed = parse(&body);
    let results = parsed["results"].as_array().unwrap();
    assert_eq!(
        results.len(),
        3,
        "duplicate normalized number must be returned once"
    );
    assert_eq!(results[0]["number"], "+989123456789");
    assert_eq!(results[0]["label"], "Bank");
    assert_eq!(results[0]["category"], "verified");
    assert_eq!(results[0]["score"], 0.0);
    assert_eq!(results[0]["confidence"], 0.0);
    assert_eq!(results[0]["reports"], 0);
    assert_eq!(results[0]["updated_at"], now);

    assert_eq!(results[1]["number"], "+15551234567");
    assert_eq!(results[1]["reports"], 6);
    let score = results[1]["score"].as_f64().unwrap();
    let confidence = results[1]["confidence"].as_f64().unwrap();
    assert!(score > 0.4 && score < 0.5, "score={score}");
    assert!(
        confidence > 0.3 && confidence < 0.4,
        "confidence={confidence}"
    );

    assert_eq!(results[2]["number"], "+15559999999");
    assert_eq!(results[2]["label"], Value::Null);
    assert_eq!(results[2]["category"], "unknown");
    assert_eq!(results[2]["score"], 0.0);
    assert_eq!(results[2]["confidence"], 0.0);
    assert_eq!(results[2]["reports"], 0);
    assert_eq!(results[2]["updated_at"], Value::Null);

    // Validation failures never echo raw input.
    let (status, _, body) = send(
        &s.app,
        lookup_req(json!(["+98 912 abc 6789"]), "203.0.113.1"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(!String::from_utf8_lossy(&body).contains("912 abc"));

    let (status, _, _) = send(&s.app, lookup_req(json!([]), "203.0.113.1")).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let too_many: Vec<String> = (0..101).map(|i| format!("+1555000{i:04}")).collect();
    let (status, _, _) = send(&s.app, lookup_req(json!(too_many), "203.0.113.1")).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let unknown_field = request(
        "POST",
        "/v1/lookup",
        Some(json_body(
            &json!({ "numbers": ["+989123456789"], "extra": 1 }),
        )),
        &[
            ("content-type", "application/json"),
            ("x-forwarded-for", "203.0.113.1"),
        ],
    );
    let (status, _, _) = send(&s.app, unknown_field).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    // Body size limit is 64 KiB for lookup/report.
    let huge = "9".repeat(70 * 1024);
    let big_body = json!({ "numbers": [format!("+{huge}")] }).to_string();
    let big_req = request(
        "POST",
        "/v1/lookup",
        Some(big_body),
        &[
            ("content-type", "application/json"),
            ("x-forwarded-for", "203.0.113.1"),
        ],
    );
    let (status, _, _) = send(&s.app, big_req).await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);
}

#[tokio::test]
async fn reports_are_idempotent_and_update_aggregates() {
    let s = server();
    let number = "+989120000001";

    let (status, _, body) = send(
        &s.app,
        report_req(
            number,
            "spam",
            Some("r-1"),
            json!({ "note": "secret note text" }),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let first = parse(&body);
    assert_eq!(first["ok"], true);
    assert_eq!(first["duplicate"], false);
    assert_eq!(first["reports"], 1);
    assert_eq!(first["number"], number);
    let score_after_spam = first["score"].as_f64().unwrap();
    assert!(score_after_spam > 0.2);
    assert!(!String::from_utf8_lossy(&body).contains("secret note"));

    // Same key + same payload = no double count.
    let (status, _, body) = send(
        &s.app,
        report_req(
            number,
            "spam",
            Some("r-1"),
            json!({ "note": "secret note text" }),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let dup = parse(&body);
    assert_eq!(dup["duplicate"], true);
    assert_eq!(dup["reports"], 1);
    assert_eq!(dup["score"], first["score"]);

    // Same key for different number/kind conflicts.
    let (status, _, body) = send(
        &s.app,
        report_req(
            "+989120000002",
            "spam",
            Some("r-1"),
            json!({}),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);
    assert_eq!(parse(&body)["error"], "idempotency_conflict");

    let (status, _, _) = send(
        &s.app,
        report_req(number, "not_spam", Some("r-1"), json!({}), "203.0.113.2"),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);

    // Missing header is rejected.
    let (status, _, body) = send(
        &s.app,
        report_req(number, "spam", None, json!({}), "203.0.113.2"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(parse(&body)["error"], "missing_idempotency_key");

    // Alternative X-Ezcall-Report-ID header works; not_spam lowers the score.
    let alt_req = request(
        "POST",
        "/v1/report",
        Some(json_body(
            &json!({ "number": "+۹۸۹۱۲ ۰۰۰۰۰۰۱", "kind": "not_spam" }),
        )),
        &[
            ("content-type", "application/json"),
            ("x-forwarded-for", "203.0.113.2"),
            ("x-ezcall-report-id", "r-2"),
        ],
    );
    let (status, _, body) = send(&s.app, alt_req).await;
    assert_eq!(status, StatusCode::OK);
    let second = parse(&body);
    assert_eq!(second["reports"], 2);
    assert!(second["score"].as_f64().unwrap() < score_after_spam);

    // Label report updates label/category.
    let (status, _, body) = send(
        &s.app,
        report_req(
            number,
            "label",
            Some("r-3"),
            json!({ "label": "Delivery", "category": "Courier" }),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let labeled = parse(&body);
    assert_eq!(labeled["label"], "Delivery");
    assert_eq!(labeled["category"], "courier");
    assert_eq!(labeled["reports"], 3);

    // Label kind requires label; correction requires label or category.
    let (status, _, _) = send(
        &s.app,
        report_req(number, "label", Some("r-4"), json!({}), "203.0.113.2"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let (status, _, _) = send(
        &s.app,
        report_req(number, "correction", Some("r-5"), json!({}), "203.0.113.2"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    let (status, _, body) = send(
        &s.app,
        report_req(
            number,
            "correction",
            Some("r-6"),
            json!({ "category": "scam", "label": "Scam" }),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let corrected = parse(&body);
    assert_eq!(corrected["label"], "Scam");
    assert_eq!(corrected["category"], "scam");
    assert_eq!(corrected["reports"], 4);

    // Unknown kinds / extra fields are rejected.
    let (status, _, _) = send(
        &s.app,
        report_req(number, "malware", Some("r-7"), json!({}), "203.0.113.2"),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    let (status, _, _) = send(
        &s.app,
        report_req(
            number,
            "spam",
            Some("r-8"),
            json!({ "extra": 1 }),
            "203.0.113.2",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);

    // The same data is visible via lookup.
    let (status, _, body) = send(&s.app, lookup_req(json!([number]), "203.0.113.2")).await;
    assert_eq!(status, StatusCode::OK);
    let lookup = parse(&body);
    assert_eq!(lookup["results"][0]["reports"], 4);
    assert_eq!(lookup["results"][0]["label"], "Scam");
    assert_eq!(lookup["results"][0]["category"], "scam");
}

#[tokio::test]
async fn report_rate_limit_is_per_client_hash() {
    let s = server_with(Some(ADMIN), Some(SEED_HEX), 2.0, 0.0, 100.0, 100.0, true);
    let number = "+989120000010";
    for (key, expected) in [("k1", StatusCode::OK), ("k2", StatusCode::OK)] {
        let (status, _, _) = send(
            &s.app,
            report_req(number, "spam", Some(key), json!({}), "198.51.100.7"),
        )
        .await;
        assert_eq!(status, expected);
    }
    let (status, headers, body) = send(
        &s.app,
        report_req(number, "spam", Some("k3"), json!({}), "198.51.100.7"),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert!(headers.contains_key("retry-after"));
    let parsed = parse(&body);
    assert_eq!(parsed["error"], "rate_limited");
    assert!(parsed["retry_after"].as_u64().unwrap() >= 1);

    // Another client has its own bucket.
    let (status, _, _) = send(
        &s.app,
        report_req(number, "spam", Some("k4"), json!({}), "198.51.100.8"),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Lookup uses a separate limiter/bucket and is still available.
    let (status, _, _) = send(&s.app, lookup_req(json!([number]), "198.51.100.7")).await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn rate_limit_runs_before_body_extraction_for_lookup_and_report() {
    let s = server_with(Some(ADMIN), Some(SEED_HEX), 1.0, 0.0, 1.0, 0.0, true);
    let headers = [
        ("content-type", "application/json"),
        ("x-forwarded-for", "203.0.113.120"),
    ];

    // Invalid JSON consumes the lookup token before body extraction.
    let (status, _, body) = send(
        &s.app,
        request("POST", "/v1/lookup", Some("{".into()), &headers),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(parse(&body)["error"], "invalid_json");
    let (status, _, _) = send(
        &s.app,
        lookup_req(json!(["+989123456789"]), "203.0.113.120"),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);

    // Oversized body consumes a token before the body-limit extractor runs.
    let big_lookup = format!("{{\"numbers\":[\"+{}\"]}}", "9".repeat(70 * 1024));
    let (status, _, _) = send(
        &s.app,
        request(
            "POST",
            "/v1/lookup",
            Some(big_lookup),
            &[
                ("content-type", "application/json"),
                ("x-forwarded-for", "203.0.113.121"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);
    let (status, _, _) = send(
        &s.app,
        lookup_req(json!(["+989123456789"]), "203.0.113.121"),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);

    // Same for report: invalid JSON is parsed only after throttling.
    let (status, _, body) = send(
        &s.app,
        request(
            "POST",
            "/v1/report",
            Some("{".into()),
            &[
                ("content-type", "application/json"),
                ("idempotency-key", "rl-bad-1"),
                ("x-forwarded-for", "203.0.113.122"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(parse(&body)["error"], "invalid_json");
    let (status, _, _) = send(
        &s.app,
        report_req(
            "+989123456789",
            "spam",
            Some("rl-good-1"),
            json!({}),
            "203.0.113.122",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);

    let big_report = json!({
        "number": "+989123456789",
        "kind": "spam",
        "note": "x".repeat(70 * 1024),
    })
    .to_string();
    let (status, _, _) = send(
        &s.app,
        request(
            "POST",
            "/v1/report",
            Some(big_report),
            &[
                ("content-type", "application/json"),
                ("idempotency-key", "rl-big-1"),
                ("x-forwarded-for", "203.0.113.123"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);
    let (status, _, _) = send(
        &s.app,
        report_req(
            "+989123456789",
            "spam",
            Some("rl-good-2"),
            json!({}),
            "203.0.113.123",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);

    // Normal requests are counted once each (capacity 2 exactly allows two).
    let fresh = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        100.0,
        0.0,
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    for _ in 0..2 {
        let (status, _, _) = send(
            &fresh.app,
            lookup_req(json!(["+989123456789"]), "203.0.113.124"),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }
    let (status, _, _) = send(
        &fresh.app,
        lookup_req(json!(["+989123456789"]), "203.0.113.124"),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
}

#[tokio::test]
async fn admin_failed_auth_limit_still_runs_before_body_parsing() {
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        1.0,
        0.0,
        true,
        None,
    );
    // Invalid JSON body with a wrong token is rejected by auth first and counts.
    let bad_json = request(
        "POST",
        "/v1/admin/import",
        Some("{".into()),
        &[
            ("content-type", "application/json"),
            ("authorization", "Bearer wrong"),
        ],
    );
    let (status, headers, body) = send(&s.app, bad_json).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(headers.get("www-authenticate").unwrap(), "Bearer");
    assert_eq!(parse(&body)["error"], "unauthorized");

    let entries = json!([{ "number": "+989123456789" }]);
    let (status, _, body) = send(&s.app, import_req(Some("still-wrong"), entries.clone())).await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(parse(&body)["error"], "rate_limited");

    // Valid credentials bypass the failed-auth bucket and still import.
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn trusted_proxy_source_ranges_fail_closed_and_use_custom_cidrs() {
    let n = "+989120000260";
    // trust_proxy=1 but the immediate peer is not in the trusted ranges:
    // forwarding headers must be ignored and the peer address used instead.
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    for (key, cf) in [("range-1", "203.0.113.210"), ("range-2", "203.0.113.211")] {
        let req = with_connect_info(
            report_req_with_headers(n, key, &[("cf-connecting-ip", cf), ("x-forwarded-for", cf)]),
            [198, 51, 100, 200],
            1111,
        );
        assert_eq!(send(&s.app, req).await.0, StatusCode::OK);
    }
    let third = with_connect_info(
        report_req_with_headers(
            n,
            "range-3",
            &[
                ("cf-connecting-ip", "203.0.113.212"),
                ("x-forwarded-for", "203.0.113.212"),
            ],
        ),
        [198, 51, 100, 200],
        1111,
    );
    assert_eq!(send(&s.app, third).await.0, StatusCode::TOO_MANY_REQUESTS);

    // Missing ConnectInfo fails closed: no forwarding header is trusted.
    let no_peer = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    for (key, cf) in [("nopeer-1", "203.0.113.220"), ("nopeer-2", "203.0.113.221")] {
        let req = report_req_with_headers(n, key, &[("cf-connecting-ip", cf)]);
        let resp = no_peer.app.clone().oneshot(req).await.unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
    }
    let third = report_req_with_headers(n, "nopeer-3", &[("cf-connecting-ip", "203.0.113.222")]);
    let resp = no_peer.app.clone().oneshot(third).await.unwrap();
    assert_eq!(resp.status(), StatusCode::TOO_MANY_REQUESTS);

    // Explicit trusted CIDR list: peers inside it may supply CF-Connecting-IP.
    let custom = build_server_with_trusted_proxies(
        TrustedProxies::parse_csv("203.0.113.0/24").unwrap(),
        2.0,
        0.0,
    );
    for (key, cf) in [("cidr-1", "198.51.100.1"), ("cidr-2", "198.51.100.1")] {
        let req = with_connect_info(
            report_req_with_headers(n, key, &[("cf-connecting-ip", cf)]),
            [203, 0, 113, 9],
            1111,
        );
        assert_eq!(send(&custom.app, req).await.0, StatusCode::OK);
    }
    let third = with_connect_info(
        report_req_with_headers(n, "cidr-3", &[("cf-connecting-ip", "198.51.100.1")]),
        [203, 0, 113, 9],
        1111,
    );
    assert_eq!(
        send(&custom.app, third).await.0,
        StatusCode::TOO_MANY_REQUESTS
    );
    let other_cf = with_connect_info(
        report_req_with_headers(n, "cidr-4", &[("cf-connecting-ip", "198.51.100.2")]),
        [203, 0, 113, 9],
        1111,
    );
    assert_eq!(send(&custom.app, other_cf).await.0, StatusCode::OK);

    // Same trusted peer + loopback default still works for CF header priority (existing test).
}

#[tokio::test]
async fn snapshot_is_signed_etagged_and_deterministic() {
    let s = server();
    let now = unix_now();
    let entries = json!([
        { "number": "+989123456789", "label": "Bank", "category": "verified", "updated_at": now },
        { "number": "+15551234567", "label": "Spam", "category": "telemarketer", "spam_count": 4, "not_spam_count": 1, "updated_at": now }
    ]);
    let (status, _, body) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);
    let import_version = parse(&body)["version"].as_u64().unwrap();

    // A report bumps the version too.
    let (status, _, _) = send(
        &s.app,
        report_req(
            "+15551234567",
            "spam",
            Some("snap-r1"),
            json!({}),
            "203.0.113.3",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let manifest_req = || request("GET", "/v1/snapshot/latest", None, &[]);
    let bin_req = || request("GET", "/v1/snapshot/latest.bin", None, &[]);

    let (status, headers, manifest_bytes) = send(&s.app, manifest_req()).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers.get("content-type").unwrap(), "application/json");
    let manifest = parse(&manifest_bytes);
    assert_eq!(manifest["format"], "ezcall-guard-snapshot-v1");
    assert_eq!(manifest["algorithm"], "ed25519");
    assert_eq!(manifest["version"], import_version + 1);
    assert_eq!(manifest["entries"], 2);
    assert!(manifest["created_at"].as_u64().unwrap() > 0);
    let checksum = manifest["checksum"].as_str().unwrap().to_string();
    assert_eq!(checksum.len(), 64);
    assert_eq!(manifest["key_id"].as_str().unwrap().len(), 16);
    assert_eq!(manifest["signature"].as_str().unwrap().len(), 128);
    assert_eq!(manifest["snapshot_signature"].as_str().unwrap().len(), 128);
    assert_eq!(manifest["public_key"].as_str().unwrap().len(), 64);
    let manifest_etag = headers.get("etag").unwrap().to_str().unwrap().to_string();
    // Manifest ETag is a strong hash of manifest bytes: binds signature, key_id and key.
    assert_eq!(
        manifest_etag,
        format!("\"{}\"", sha256_hex(&manifest_bytes))
    );
    assert_ne!(manifest_etag, format!("\"{checksum}\""));

    let (status, headers, bin_bytes) = send(&s.app, bin_req()).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        headers.get("content-type").unwrap(),
        "application/octet-stream"
    );
    assert_eq!(bin_bytes.len() as u64, manifest["bytes"].as_u64().unwrap());
    assert_eq!(sha256_hex(&bin_bytes), checksum);
    let bin_etag = headers.get("etag").unwrap().to_str().unwrap().to_string();
    assert_eq!(bin_etag, format!("\"{checksum}\""));
    let cache_control = headers.get("cache-control").unwrap().to_str().unwrap();
    assert!(cache_control.contains("public"));
    assert!(cache_control.contains("max-age="));

    // Independently verify pinned-key manifest + snapshot signatures (strict) and decode.
    let pk_vec = hex::decode(manifest["public_key"].as_str().unwrap()).unwrap();
    let pk: [u8; 32] = pk_vec.try_into().unwrap();
    let manifest_struct: SnapshotManifest = serde_json::from_value(manifest.clone()).unwrap();
    verify_manifest_and_snapshot(&pk, &manifest_struct, &bin_bytes).unwrap();

    let (version, created_at, decoded) = decode_snapshot(&bin_bytes).unwrap();
    assert_eq!(version, manifest["version"].as_u64().unwrap());
    assert_eq!(created_at, manifest["created_at"].as_u64().unwrap());
    assert_eq!(decoded.len(), 2);
    assert_eq!(decoded[0].number, "+15551234567");
    assert_eq!(decoded[0].reports, 6);
    assert_eq!(decoded[0].category, "telemarketer");
    assert_eq!(decoded[1].number, "+989123456789");
    assert_eq!(decoded[1].label.as_deref(), Some("Bank"));

    // Tampering breaks verification.
    let mut tampered = bin_bytes.clone();
    tampered[20] ^= 0x01;
    assert!(verify_manifest_and_snapshot(&pk, &manifest_struct, &tampered).is_err());
    // Wrong pinned key fails verification.
    let wrong_pk = [9u8; 32];
    assert!(verify_manifest_and_snapshot(&wrong_pk, &manifest_struct, &bin_bytes).is_err());

    // Repeated requests return byte-identical content (deterministic while version is unchanged).
    let (_, _, bin_again) = send(&s.app, bin_req()).await;
    assert_eq!(bin_bytes, bin_again);

    // Conditional requests return 304.
    let (status, _, body) = send(
        &s.app,
        request(
            "GET",
            "/v1/snapshot/latest.bin",
            None,
            &[("if-none-match", &bin_etag)],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_MODIFIED);
    assert!(body.is_empty());
    let (status, _, _) = send(
        &s.app,
        request(
            "GET",
            "/v1/snapshot/latest",
            None,
            &[("if-none-match", &manifest_etag)],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_MODIFIED);

    // A new mutation changes version, bytes, ETag and keeps the signature valid.
    let (status, _, _) = send(
        &s.app,
        report_req(
            "+15550000000",
            "not_spam",
            Some("snap-r2"),
            json!({}),
            "203.0.113.3",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, _, new_manifest_bytes) = send(&s.app, manifest_req()).await;
    assert_eq!(status, StatusCode::OK);
    let new_manifest = parse(&new_manifest_bytes);
    assert_eq!(
        new_manifest["version"],
        manifest["version"].as_u64().unwrap() + 1
    );
    let (status, headers, new_bin) = send(&s.app, bin_req()).await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(headers.get("etag").unwrap().to_str().unwrap(), bin_etag);
    let new_pk: [u8; 32] = hex::decode(new_manifest["public_key"].as_str().unwrap())
        .unwrap()
        .try_into()
        .unwrap();
    let new_struct: SnapshotManifest = serde_json::from_value(new_manifest.clone()).unwrap();
    verify_manifest_and_snapshot(&new_pk, &new_struct, &new_bin).unwrap();
}

#[tokio::test]
async fn snapshot_unavailable_without_signing_key() {
    let s = server_with(Some(ADMIN), None, 100.0, 0.0, 100.0, 0.0, true);
    for uri in ["/v1/snapshot/latest", "/v1/snapshot/latest.bin"] {
        let (status, _, body) = send(&s.app, request("GET", uri, None, &[])).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(parse(&body)["error"], "snapshot_unavailable");
    }
}

#[tokio::test]
async fn fallback_and_method_errors_are_json() {
    let s = server();
    let (status, _, body) = send(&s.app, request("GET", "/v1/+989123456789", None, &[])).await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let parsed = parse(&body);
    assert_eq!(parsed["error"], "not_found");
    assert!(!String::from_utf8_lossy(&body).contains("989123456789"));

    let (status, _, body) = send(&s.app, request("GET", "/v1/lookup", None, &[])).await;
    assert_eq!(status, StatusCode::METHOD_NOT_ALLOWED);
    assert_eq!(parse(&body)["error"], "method_not_allowed");

    // Missing content-type is rejected cleanly.
    let (status, _, body) = send(
        &s.app,
        request("POST", "/v1/lookup", Some("{\"numbers\":[]}".into()), &[]),
    )
    .await;
    assert_eq!(status, StatusCode::UNSUPPORTED_MEDIA_TYPE);
    assert_eq!(parse(&body)["error"], "unsupported_media_type");
}

#[tokio::test]
async fn admin_import_preserves_unspecified_counts_and_label_precedence() {
    let s = server();
    let number = "+989120000123";
    let ts = unix_now();
    let entries = json!([{
        "number": number,
        "label": "DirOne",
        "category": "seed",
        "spam_count": 5,
        "not_spam_count": 2,
        "updated_at": ts
    }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);
    let (_, _, body) = send(&s.app, lookup_req(json!([number]), "203.0.113.30")).await;
    let first = parse(&body);
    assert_eq!(first["results"][0]["reports"], 7);
    assert_eq!(first["results"][0]["label"], "DirOne");
    let score_first = first["results"][0]["score"].as_f64().unwrap();
    assert!(score_first > 0.4 && score_first < 0.42, "{score_first}");

    // Partial seed: only spam_count is supplied; not_spam_count must be preserved.
    let partial = json!([{
        "number": number,
        "label": "DirTwo",
        "category": "seed2",
        "spam_count": 8,
        "updated_at": ts
    }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), partial)).await;
    assert_eq!(status, StatusCode::OK);
    let (_, _, body) = send(&s.app, lookup_req(json!([number]), "203.0.113.30")).await;
    let second = parse(&body);
    assert_eq!(second["results"][0]["reports"], 10);
    assert_eq!(second["results"][0]["label"], "DirTwo");
    let score_second = second["results"][0]["score"].as_f64().unwrap();
    assert!(score_second > 0.49 && score_second < 0.51, "{score_second}");

    // Report aggregate label/category takes precedence over the admin directory.
    let (status, _, _) = send(
        &s.app,
        report_req(
            number,
            "label",
            Some("seed-label-1"),
            json!({ "label": "ReportLabel", "category": "reportcat" }),
            "203.0.113.30",
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (_, _, body) = send(&s.app, lookup_req(json!([number]), "203.0.113.30")).await;
    let third = parse(&body);
    assert_eq!(third["results"][0]["label"], "ReportLabel");
    assert_eq!(third["results"][0]["category"], "reportcat");
    assert_eq!(third["results"][0]["reports"], 11);

    // A later admin import updates the directory baseline but cannot override
    // an existing report-derived label/category.
    let dir_update = json!([{
        "number": number,
        "label": "DirThree",
        "category": "seed3"
    }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), dir_update)).await;
    assert_eq!(status, StatusCode::OK);
    let (_, _, body) = send(&s.app, lookup_req(json!([number]), "203.0.113.30")).await;
    let fourth = parse(&body);
    assert_eq!(fourth["results"][0]["label"], "ReportLabel");
    assert_eq!(fourth["results"][0]["category"], "reportcat");
    assert_eq!(fourth["results"][0]["reports"], 11);
}

#[tokio::test]
async fn admin_auth_failures_are_rate_limited() {
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        2.0,
        0.0,
        true,
        None,
    );
    let entries = json!([{ "number": "+989123456789" }]);
    for _ in 0..2 {
        let (status, _, body) = send(&s.app, import_req(Some("wrong"), entries.clone())).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        assert_eq!(parse(&body)["error"], "unauthorized");
    }
    let (status, headers, body) = send(&s.app, import_req(Some("wrong"), entries.clone())).await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(parse(&body)["error"], "rate_limited");
    assert!(headers.contains_key("retry-after"));
    // Valid credentials still work from the same client.
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn client_ip_trust_prefers_cf_header_and_validates_syntax() {
    // trust_proxy = true: CF-Connecting-IP wins over X-Forwarded-For.
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    let n = "+989120000200";
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "cf-1",
            &[
                ("cf-connecting-ip", "203.0.113.50"),
                ("x-forwarded-for", "198.51.100.1"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "cf-2",
            &[
                ("cf-connecting-ip", "203.0.113.50"),
                ("x-forwarded-for", "198.51.100.2"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    // Same CF IP with a new XFF value is still rate limited.
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "cf-3",
            &[
                ("cf-connecting-ip", "203.0.113.50"),
                ("x-forwarded-for", "198.51.100.3"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    // Different valid CF IP has its own bucket.
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "cf-4",
            &[
                ("cf-connecting-ip", "203.0.113.51"),
                ("x-forwarded-for", "198.51.100.3"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Invalid CF value falls back to the first valid XFF hop; invalid XFF is ignored.
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    for key in ["inv-1", "inv-2"] {
        let (status, _, _) = send(
            &s.app,
            report_req_with_headers(
                n,
                key,
                &[
                    ("cf-connecting-ip", "not-an-ip"),
                    ("x-forwarded-for", "203.0.113.60, 10.0.0.1"),
                ],
            ),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "inv-3",
            &[
                ("cf-connecting-ip", "also-bad"),
                ("x-forwarded-for", "203.0.113.60"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(
            n,
            "inv-4",
            &[
                ("cf-connecting-ip", "bad"),
                ("x-forwarded-for", "203.0.113.61"),
            ],
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
}

#[tokio::test]
async fn untrusted_proxy_never_uses_forwarding_headers() {
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        false,
        None,
    );
    let n = "+989120000201";
    // No ConnectInfo in oneshot requests => all share "unknown" despite differing XFF.
    for (key, xff) in [("u-1", "203.0.113.1"), ("u-2", "203.0.113.2")] {
        let (status, _, _) = send(
            &s.app,
            report_req_with_headers(n, key, &[("x-forwarded-for", xff)]),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }
    let (status, _, _) = send(
        &s.app,
        report_req_with_headers(n, "u-3", &[("x-forwarded-for", "203.0.113.3")]),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);

    // With ConnectInfo, remote address is used and headers are ignored.
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        2.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        false,
        None,
    );
    for key in ["c-1", "c-2"] {
        let req = with_connect_info(
            report_req_with_headers(n, key, &[("x-forwarded-for", "198.51.100.9")]),
            [127, 0, 0, 1],
            1111,
        );
        let (status, _, _) = send(&s.app, req).await;
        assert_eq!(status, StatusCode::OK);
    }
    let third = with_connect_info(
        report_req_with_headers(n, "c-3", &[("x-forwarded-for", "198.51.100.10")]),
        [127, 0, 0, 1],
        1111,
    );
    assert_eq!(send(&s.app, third).await.0, StatusCode::TOO_MANY_REQUESTS);
    let other_remote = with_connect_info(
        report_req_with_headers(n, "c-4", &[("x-forwarded-for", "198.51.100.9")]),
        [127, 0, 0, 2],
        2222,
    );
    assert_eq!(send(&s.app, other_remote).await.0, StatusCode::OK);
}

#[tokio::test]
async fn custom_method_is_logged_as_other_without_phone_like_token() {
    let lines: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
    let sink_lines = lines.clone();
    let sink: LogSink = Arc::new(move |line: &str| {
        sink_lines.lock().unwrap().push(line.to_string());
    });
    let s = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        100.0,
        0.0,
        true,
        Some(sink),
    );
    let custom = Method::from_bytes(b"+989123456789").unwrap();
    let req = Request::builder()
        .method(custom)
        .uri("/health")
        .body(Body::empty())
        .unwrap();
    let (status, _, _) = send(&s.app, req).await;
    assert!(status == StatusCode::METHOD_NOT_ALLOWED || status == StatusCode::NOT_FOUND);
    let lines = lines.lock().unwrap();
    let joined = lines.join("\n");
    assert!(!joined.contains("989123456789"));
    assert!(!joined.contains("+98"));
    let request_log = lines
        .iter()
        .map(|l| parse(l.as_bytes()))
        .find(|v| v["event"] == "request")
        .expect("request log present");
    assert_eq!(request_log["method"], "OTHER");
    assert_eq!(request_log["path"], "/health");
}

#[tokio::test]
async fn report_bearer_auth_is_optional_and_checked_before_body() {
    let open = server();
    let (status, _, _) = send(
        &open.app,
        report_req(
            "+989120000020",
            "spam",
            Some("open-report-key"),
            json!({}),
            "203.0.113.60",
        ),
    )
    .await;
    assert_eq!(
        status,
        StatusCode::OK,
        "unset token keeps existing open behavior"
    );

    let token = "report-token-secret";
    let secure = build_server_with_report_token(token);
    let bearer = format!("Bearer {token}");

    let missing = request(
        "POST",
        "/v1/report",
        Some(json_body(
            &json!({ "number": "+989120000021", "kind": "spam", "note": "private note" }),
        )),
        &[
            ("content-type", "application/json"),
            ("idempotency-key", "secure-1"),
            ("x-forwarded-for", "203.0.113.61"),
        ],
    );
    let (status, headers, body) = send(&secure.app, missing).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(headers.get("www-authenticate").unwrap(), "Bearer");
    assert_eq!(parse(&body)["error"], "unauthorized");
    assert!(!String::from_utf8_lossy(&body).contains("private note"));

    // Invalid auth is rejected before JSON extraction or the body-size limit.
    let oversized = json_body(&json!({
        "number": "+989120000022",
        "kind": "spam",
        "note": "x".repeat(70 * 1024),
    }));
    let wrong = request(
        "POST",
        "/v1/report",
        Some(oversized.clone()),
        &[
            ("content-type", "application/json"),
            ("idempotency-key", "secure-2"),
            ("authorization", "Bearer wrong"),
            ("x-forwarded-for", "203.0.113.62"),
        ],
    );
    let (status, _, _) = send(&secure.app, wrong).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);

    let oversized_authed = request(
        "POST",
        "/v1/report",
        Some(oversized),
        &[
            ("content-type", "application/json"),
            ("idempotency-key", "secure-3"),
            ("authorization", bearer.as_str()),
            ("x-forwarded-for", "203.0.113.63"),
        ],
    );
    let (status, _, _) = send(&secure.app, oversized_authed).await;
    assert_eq!(status, StatusCode::PAYLOAD_TOO_LARGE);

    let valid = request(
        "POST",
        "/v1/report",
        Some(json_body(
            &json!({ "number": "+989120000023", "kind": "spam" }),
        )),
        &[
            ("content-type", "application/json"),
            ("idempotency-key", "secure-4"),
            ("authorization", bearer.as_str()),
            ("x-forwarded-for", "203.0.113.64"),
        ],
    );
    let (status, _, body) = send(&secure.app, valid).await;
    assert_eq!(status, StatusCode::OK);
    let parsed = parse(&body);
    assert_eq!(parsed["ok"], true);
    assert_eq!(parsed["duplicate"], false);
}

#[tokio::test]
async fn configured_startup_retention_prunes_old_reports_but_keeps_recent() {
    let path = unique_path("api-retention");
    let now = unix_now();
    let scoring = ScoringParams::default();
    {
        let db = Db::open(&path, 2, now).unwrap();
        let old = ReportInput {
            report_key: "old-report".into(),
            number: "+989120000030".into(),
            kind: ReportKind::Spam,
            label: None,
            category: None,
            note: Some("old private note".into()),
        };
        let recent = ReportInput {
            report_key: "recent-report".into(),
            number: "+989120000031".into(),
            kind: ReportKind::NotSpam,
            label: None,
            category: None,
            note: Some("recent private note".into()),
        };
        db.submit_report(&old, now - 40 * 86_400, &scoring).unwrap();
        db.submit_report(&recent, now - 86_400, &scoring).unwrap();
    }
    let app_config = AppConfig::new(
        Some(ADMIN),
        Some(SEED_HEX),
        scoring,
        TokenBucketLimiter::new(100.0, 1.0, 1_000),
        TokenBucketLimiter::new(100.0, 1.0, 1_000),
        TokenBucketLimiter::new(100.0, 1.0, 1_000),
        TokenBucketLimiter::new(100.0, 1.0, 1_000),
        true,
        Duration::from_secs(15),
    )
    .unwrap()
    .with_report_retention(30 * 86_400, 3_600);
    let runtime = RuntimeConfig {
        host: "127.0.0.1".into(),
        port: 0,
        db_path: path.clone(),
        pool_size: 4,
        max_connections: 1024,
        header_timeout: Duration::from_secs(10),
        request_timeout: Duration::from_secs(15),
        shutdown_timeout: Duration::from_secs(10),
        db_checkout_timeout: Duration::from_millis(5_000),
        app: app_config,
    };
    let app = build_app(&runtime, now).unwrap();
    drop(app);
    let db = Db::open(&path, 1, now).unwrap();
    let conn = db.checkout().unwrap();
    let count: i64 = conn
        .query_row("SELECT count(*) FROM reports", [], |row| row.get(0))
        .unwrap();
    assert_eq!(count, 1);
    let old_count: i64 = conn
        .query_row(
            "SELECT count(*) FROM reports WHERE report_key = 'old-report'",
            [],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(old_count, 0);
    let kept_note: String = conn
        .query_row(
            "SELECT note FROM reports WHERE report_key = 'recent-report'",
            [],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(kept_note, "recent private note");
    drop(conn);
    drop(db);
    let _ = std::fs::remove_file(&path);
    let _ = std::fs::remove_file(format!("{}-wal", path.display()));
    let _ = std::fs::remove_file(format!("{}-shm", path.display()));
}

fn build_server_with_report_token(report_token: &str) -> TestServer {
    let path = unique_path("api-report-auth");
    let app_config = AppConfig::new(
        Some(ADMIN),
        Some(SEED_HEX),
        ScoringParams::default(),
        TokenBucketLimiter::new(10_000.0, 10_000.0, 10_000),
        TokenBucketLimiter::new(10_000.0, 10_000.0, 10_000),
        TokenBucketLimiter::new(10_000.0, 10_000.0, 10_000),
        TokenBucketLimiter::new(10_000.0, 10_000.0, 10_000),
        true,
        Duration::from_secs(15),
    )
    .unwrap()
    .with_report_token(Some(report_token));
    let runtime = RuntimeConfig {
        host: "127.0.0.1".into(),
        port: 0,
        db_path: path.clone(),
        pool_size: 4,
        max_connections: 1024,
        header_timeout: Duration::from_secs(10),
        request_timeout: Duration::from_secs(15),
        shutdown_timeout: Duration::from_secs(10),
        db_checkout_timeout: Duration::from_millis(5_000),
        app: app_config,
    };
    let app = build_app(&runtime, unix_now()).unwrap();
    TestServer { app, path }
}

#[tokio::test]
async fn snapshot_builds_coalesce_and_are_rate_limited() {
    let s = server();
    let entries = json!([{
        "number": "+989123456789",
        "label": "Bank",
        "category": "verified"
    }]);
    let (status, _, _) = send(&s.app, import_req(Some(ADMIN), entries)).await;
    assert_eq!(status, StatusCode::OK);

    let requests = (0..12).map(|_| {
        let app = s.app.clone();
        async move { send(&app, request("GET", "/v1/snapshot/latest.bin", None, &[])).await }
    });
    let responses = join_all(requests).await;
    let first_body = &responses[0].2;
    let first_etag = responses[0]
        .1
        .get("etag")
        .unwrap()
        .to_str()
        .unwrap()
        .to_string();
    assert_eq!(responses[0].0, StatusCode::OK);
    for (status, headers, body) in &responses {
        assert_eq!(*status, StatusCode::OK);
        assert_eq!(body, first_body);
        assert_eq!(headers.get("etag").unwrap().to_str().unwrap(), first_etag);
    }

    // Snapshot endpoint rate limit (separate from lookup/report buckets).
    let limited = build_server_full(
        Some(ADMIN),
        Some(SEED_HEX),
        100.0,
        0.0,
        100.0,
        0.0,
        2.0,
        0.0,
        100.0,
        0.0,
        true,
        None,
    );
    for _ in 0..2 {
        let (status, _, _) = send(
            &limited.app,
            request("GET", "/v1/snapshot/latest", None, &[]),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
    }
    let (status, headers, body) = send(
        &limited.app,
        request("GET", "/v1/snapshot/latest", None, &[]),
    )
    .await;
    assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(parse(&body)["error"], "rate_limited");
    assert!(headers.contains_key("retry-after"));
}
