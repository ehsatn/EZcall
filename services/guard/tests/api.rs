use axum::body::Body;
use axum::http::{HeaderMap, Request, StatusCode};
use axum::Router;
use ed25519_dalek::Signature;
use ezcall_guard::ratelimit::TokenBucketLimiter;
use ezcall_guard::scoring::ScoringParams;
use ezcall_guard::snapshot::{decode_snapshot, sha256_hex, verify_snapshot};
use ezcall_guard::{build_app, unix_now, AppConfig, RuntimeConfig};
use http_body_util::BodyExt;
use serde_json::{json, Value};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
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
fn server_with(
    admin: Option<&str>,
    seed: Option<&str>,
    report_cap: f64,
    report_refill: f64,
    lookup_cap: f64,
    lookup_refill: f64,
    trust_proxy: bool,
) -> TestServer {
    let path = unique_path("api");
    let app_config = AppConfig::new(
        admin,
        seed,
        ScoringParams::default(),
        TokenBucketLimiter::new(report_cap, report_refill, 10_000),
        TokenBucketLimiter::new(lookup_cap, lookup_refill, 10_000),
        trust_proxy,
    )
    .unwrap();
    let runtime = RuntimeConfig {
        host: "127.0.0.1".into(),
        port: 0,
        db_path: path.clone(),
        pool_size: 4,
        app: app_config,
    };
    let app = build_app(&runtime, unix_now()).unwrap();
    TestServer { app, path }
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

async fn send(app: &Router, req: Request<Body>) -> (StatusCode, HeaderMap, Vec<u8>) {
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
    assert_eq!(manifest["signature"].as_str().unwrap().len(), 128);
    assert_eq!(manifest["public_key"].as_str().unwrap().len(), 64);
    let manifest_etag = headers.get("etag").unwrap().to_str().unwrap().to_string();
    assert_eq!(
        manifest_etag,
        format!("\"{}-{}\"", manifest["version"], checksum)
    );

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

    // Independently verify Ed25519 signature and decode the binary format.
    let pk_vec = hex::decode(manifest["public_key"].as_str().unwrap()).unwrap();
    let pk: [u8; 32] = pk_vec.try_into().unwrap();
    let sig_vec = hex::decode(manifest["signature"].as_str().unwrap()).unwrap();
    let sig_arr: [u8; 64] = sig_vec.try_into().unwrap();
    let signature = Signature::from_bytes(&sig_arr);
    verify_snapshot(&pk, &bin_bytes, &signature).unwrap();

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
    assert!(verify_snapshot(&pk, &tampered, &signature).is_err());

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
    let new_sig: [u8; 64] = hex::decode(new_manifest["signature"].as_str().unwrap())
        .unwrap()
        .try_into()
        .unwrap();
    verify_snapshot(&new_pk, &new_bin, &Signature::from_bytes(&new_sig)).unwrap();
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
