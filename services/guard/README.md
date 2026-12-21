# ezcall-guard

Draft standalone directory / caller-reputation server for EZcall with
Ed25519-signed snapshots for edge distribution.

> **Status:** draft RFC implementation for discussion. Not deployed, not audited,
> and not a drop-in replacement for any existing service. See the limitations
> section before considering production use.

## Architecture

- **Single Rust binary** (`ezcall-guard`): `axum` + `tokio` HTTP server with a
  bundled SQLite (`rusqlite` with `bundled` feature) storage layer. A small
  hyper/axum serve wrapper adds an HTTP/1 header-read timeout
  (`EZCALL_GUARD_HEADER_TIMEOUT_SECS`), a concurrent-connection cap
  (`EZCALL_GUARD_MAX_CONNECTIONS`, default 1024; excess accepted sockets are
  closed immediately without being served), a request timeout middleware
  (`EZCALL_GUARD_REQUEST_TIMEOUT_SECS`), and a bounded graceful-shutdown drain
  (`EZCALL_GUARD_SHUTDOWN_TIMEOUT_SECS`).
- **SQLite** runs in WAL mode with `synchronous=NORMAL`, a 5 s busy timeout, a
  cached prepared-statement path, and a small bounded connection pool
  (`EZCALL_GUARD_POOL_SIZE`, default 4) whose checkout waits at most
  `EZCALL_GUARD_DB_CHECKOUT_TIMEOUT_MS` (default 5000 ms) before returning a
  sanitized 503 `database_busy`. Every database call runs inside
  `tokio::task::spawn_blocking` so the async runtime is never blocked.
- **Schema**
  - `directory`: seeded/admin-managed labels and categories per number.
  - `reports`: raw report events retained with a UNIQUE `report_key` for
    idempotency; indexed by `(number, created_at)`.
  - `report_aggregates`: counters and decayed weights per number, updated in the
    same `IMMEDIATE` transaction as the raw report insert.
  - `meta`: snapshot version and update timestamp.
- **Scoring**: spoof-resistant Beta prior with exponential time decay (defaults:
  prior `prior_spam=2`, `prior_not_spam=8` => prior mean 0.2, half-life 30 days).
  On each report, stored `spam_weight`/`not_spam_weight` are decayed to `now`
  before adding the new event; reads decay on the fly from `last_report_at`.
  - `score = (spam_w + prior_spam) / (spam_w + not_spam_w + prior_spam + prior_not_spam)`
  - `confidence = (spam_w + not_spam_w) / (spam_w + not_spam_w + prior_spam + prior_not_spam)`
  - Numbers with no report aggregate (`last_report_at=0`, including unknown and
    directory-only entries) return `score=0`, `confidence=0`. An aggregate whose
    reports have decayed to zero weight returns the prior mean with confidence 0,
    avoiding a discontinuity when old evidence decays away.
- **Snapshots**: deterministic compact binary plus a signed JSON manifest with
  Ed25519 (`verify_strict` on verification). `snapshot_meta` reads version and
  updated_at in one SQL statement, and `snapshot_data` reads the same pair plus
  all entries in a single deferred transaction on one connection, so cache
  metadata and content never tear across concurrent writes. Builds are
  serialized with a build mutex and double-checked cache so concurrent misses
  coalesce. Cached snapshot bytes/manifest are stored as `bytes::Bytes` and
  shared with cheap refcount clones; a newer cached version is never replaced by
  an older one. Any mutation (report/import) bumps version and timestamp in the
  same transaction. Snapshot endpoint requests are rate limited separately.
- **Rate limiting**: in-memory token buckets keyed by SHA-256 of the client
  address (and endpoint bucket name). Raw IPs are not stored in limiter state.
  Separate buckets exist for lookup, report, snapshot, and failed admin auth.
  Lookup, report, and snapshot limits run as route middleware **before JSON/body
  extraction**, so malformed or oversized bodies cannot bypass throttling; the
  request is counted once and handlers do not check the limiter again. Admin
  auth runs before its body extractor as well, so failed auth attempts are
  counted before parsing. The key map is bounded with O(1) FIFO eviction, and
  even `refill=0` is clamped to a minimum of one token per hour so clients
  cannot be permanently locked out.
- **Proxy trust (fail closed)**: forwarding headers are consulted only when
  `EZCALL_GUARD_TRUST_PROXY=1` **and** the immediate socket peer is inside
  `EZCALL_GUARD_TRUSTED_PROXIES` (comma-separated IPs/CIDRs; default loopback
  `127.0.0.0/8,::1/128`). Only then is a syntactically valid
  `CF-Connecting-IP` preferred, then the first valid `X-Forwarded-For` hop, then
  the socket remote address. When proxy trust is disabled, the peer is outside
  the trusted ranges, or the peer address is unknown (no `ConnectInfo`), all
  forwarding headers are ignored and the socket address (or `unknown`) is used.
  Invalid/empty CIDR configuration fails startup. In deployment, set
  `EZCALL_GUARD_TRUSTED_PROXIES` to the exact proxy subnet(s) (for example the
  loopback address of a local reverse proxy, or the published edge/proxy egress
  ranges) and restrict network access so clients cannot connect to the origin
  directly; do not pair `TRUST_PROXY=1` with an overly broad range.
- **Privacy**: logs contain only request metadata (allowlisted route label,
  allowlisted method with non-standard tokens mapped to `OTHER`, status,
  duration, request id). Bodies, headers, raw paths, phone numbers, notes and
  raw IPs are never logged. DB/pool errors are logged as sanitized classes
  (`timeout`, `busy`, `database`, `io`, `other`) without error text.

## Build and run locally

Requires a recent stable Rust toolchain. `cargo build --release --offline` works
if the crates in `Cargo.lock` are cached; otherwise use `cargo build --release`.

```bash
cd services/guard
cargo test

# Generate a throwaway 32-byte seed (64 hex chars) for local snapshots.
SEED="$(printf '07%.0s' {1..32})"

HOST=127.0.0.1 PORT=8080 \
EZCALL_GUARD_DB=./data/guard.sqlite3 \
EZCALL_GUARD_ADMIN_TOKEN=dev-admin-token \
EZCALL_GUARD_SIGNING_KEY="$SEED" \
cargo run --release
```

The binary is `target/release/ezcall-guard`. It listens on `HOST`/`PORT` and
drains gracefully on SIGINT/SIGTERM with a bounded shutdown timeout. The parent
directory of the DB path is created automatically. Do not commit `data/`, DB
files, or `target/` (see `.gitignore`).

Quick manual check:

```bash
curl -s http://127.0.0.1:8080/health
# {"ok":true}

curl -s -X POST http://127.0.0.1:8080/v1/admin/import \
  -H "Authorization: Bearer dev-admin-token" \
  -H 'Content-Type: application/json' \
  -d '{"entries":[{"number":"+989123456789","label":"Bank","category":"verified"}]}'

curl -s -X POST http://127.0.0.1:8080/v1/lookup \
  -H 'Content-Type: application/json' \
  -d '{"numbers":["+989123456789","+989120000000"]}'

curl -s -X POST http://127.0.0.1:8080/v1/report \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-report-1' \
  -d '{"number":"+989123456789","kind":"spam","label":"Telemarketer","category":"telemarketer","note":"optional private note"}'

curl -s http://127.0.0.1:8080/v1/snapshot/latest
curl -s http://127.0.0.1:8080/v1/snapshot/latest.bin -o snapshot.bin
```

## API v1

All responses are compact JSON unless noted. Request bodies are limited to
64 KiB for lookup/report and 2 MiB for admin import. Unknown JSON fields are
rejected (`deny_unknown_fields`). Error bodies are
`{"error":"code","message":"safe text"}` and never echo raw phone numbers,
notes, or rejected input.

### `GET /health`

Returns `{"ok":true}` with status 200 only if SQLite answers `SELECT 1`;
otherwise `{"ok":false}` with status 503.

### `POST /v1/lookup`

Request: `{"numbers":["+98...","+98..."]}` — 1..=100 entries.

- Input is trimmed with ASCII whitespace only and capped at 64 UTF-8 bytes
  (mirrored in the Worker; shared fixture in `testdata/normalize_cases.json`).
  Persian (`۰-۹`) and Arabic-Indic (`٠-٩`) digits are normalized to ASCII.
- Optional leading `+` (or `00` international prefix), common separators
  (space, `-`, `(`, `)`, `.`) are accepted. Letters, control chars, a misplaced
  `+`, and anything outside 7..=15 digits are rejected (400).
- Numbers are normalized to `+<digits>` and de-duplicated preserving first
  occurrence order. Unknown numbers are returned with `label: null`,
  `category: "unknown"`, `score: 0`, `confidence: 0`, `reports: 0`,
  `updated_at: null`.
- Batch lookup is a single SQL query using `json_each(?1)` (one cached prepared
  statement for all batch sizes, no per-size cache churn) in one connection
  checkout. Label/category precedence: report aggregate label/category (from
  `label`/`correction` reports) overrides admin `directory` label/category;
  directory is the fallback/baseline.

Response:

```json
{
  "results": [
    {
      "number": "+989123456789",
      "label": "Bank",
      "category": "verified",
      "score": 0.0,
      "confidence": 0.0,
      "reports": 0,
      "updated_at": 1700000000
    }
  ]
}
```

Rate limited per client (lookup token bucket). Cache headers are `no-store`
(lookups reflect recent reports).

### `POST /v1/report`

Requires header `Idempotency-Key` or `X-Ezcall-Report-ID` (1..=128 characters
from `[A-Za-z0-9._:-]`).

When `EZCALL_GUARD_REPORT_TOKEN` (or legacy/alias `EZGUARD_REPORT_TOKEN`) is
set, the endpoint also requires `Authorization: Bearer <token>`; missing/wrong
tokens receive 401 with `WWW-Authenticate: Bearer` before JSON body parsing,
and failed attempts are rate limited in the `report_fail` bucket. When both
variables are unset the endpoint keeps its backward-compatible open behavior,
and startup logs a warning. Body reads are bounded by the 64 KiB
`DefaultBodyLimit` (oversized bodies return 413).

Request:

```json
{
  "number": "+989123456789",
  "kind": "spam",
  "label": "Telemarketer",
  "category": "telemarketer",
  "note": "optional up to 500 chars"
}
```

- `kind`: `spam` | `not_spam` | `label` | `correction`.
- `label`: optional for `spam`/`not_spam`, required for `label`; 1..=64 chars.
  Control characters are rejected before trimming (so edge control chars cannot
  be stripped silently).
- `category`: optional; normalized to lowercase and must match
  `[a-z0-9_.-]{1,32}`.
- `correction` requires at least a `label` or `category`.
- `note`: optional, stored in SQLite, never logged or returned in responses.
- Idempotency: the raw report table has a UNIQUE index on `report_key`. Repeating
  the same key with the same number/kind returns the current state with
  `"duplicate": true` and does not double count. Reusing a key for a different
  number or kind returns 409 `idempotency_conflict`.
- On success returns `ok: true`, `duplicate: bool`, plus the same fields as a
  lookup result (current aggregate/decayed score).
- Rate limited per client (report token bucket); 429 includes `Retry-After` and
  a `retry_after` JSON field.

Raw report events (including plaintext notes) are pruned after
`EZCALL_GUARD_REPORT_RETENTION_DAYS` (default 30 days): pruning runs on startup
and then periodically on the configured interval (`EZCALL_GUARD_REPORT_PRUNE_INTERVAL_SECS`,
default 3600 seconds) in a bounded-batch tokio background task. Aggregates and
directory entries are retained, while pruned raw rows and their idempotency
keys are removed (a replay of a pruned key creates a new report).

### `POST /v1/admin/import`

Requires `Authorization: Bearer <EZCALL_GUARD_ADMIN_TOKEN>`.

- If `EZCALL_GUARD_ADMIN_TOKEN` is unset/empty, always returns 503
  `admin_disabled` (checked in middleware before the body is parsed).
- Missing/wrong token returns 401 with `WWW-Authenticate: Bearer`; repeated
  failed auth attempts from a client are rate limited (429) by a separate
  failed-auth token bucket. Valid credentials are not blocked by that bucket.
  No endpoint bypasses this check.

Request: `{"entries":[{"number":"+98...","label":"Bank","category":"verified","spam_count":3,"not_spam_count":0,"updated_at":1700000000}]}`
(1..=5000 entries, unknown fields rejected).

- Upserts `directory` label/category (when provided, otherwise preserves the
  existing/default value; `updated_at` never moves backwards).
- If `spam_count` and/or `not_spam_count` is provided, seeds those aggregate
  counts/weights (labelled "seed" not raw report events). An unspecified count
  and its weight are preserved (decayed to the later timestamp), not zeroed.
  Existing aggregate label/category and label/correction counters are preserved;
  total reports is recomputed as spam + not_spam + label + correction counts.
- Label/category precedence: report aggregate label/category (from
  `label`/`correction` reports) overrides the admin directory baseline; a later
  admin import updates the directory but does not override an existing
  report-derived label/category.
- Whole batch is one `IMMEDIATE` transaction; bumps snapshot version once.
- Response: `{"ok":true,"imported":N,"version":V}`.

### Snapshots

- `GET /v1/snapshot/latest` — signed JSON manifest (see below).
- `GET /v1/snapshot/latest.bin` — binary snapshot bytes.

Both return 503 `snapshot_unavailable` if `EZCALL_GUARD_SIGNING_KEY` is unset,
and both are rate limited per hashed client by the snapshot token bucket. Both
emit strong `ETag` and honor `If-None-Match` with 304. Cache-Control: manifest
`public, max-age=30, must-revalidate`, binary `public, max-age=60, must-revalidate`.
No gzip is implemented in this binary (terminate compression at a reverse
proxy/edge if desired).

Strong ETags:
- Binary: quoted hex SHA-256 of the snapshot bytes (`checksum`).
- Manifest: quoted hex SHA-256 of the **full manifest JSON bytes**, so a signing
  key rotation (new `key_id`, `public_key`, `signature`, `snapshot_signature`)
  changes the manifest ETag even when snapshot content/version are unchanged.
  The Worker edge uses the same formula (`"` + sha256(body) + `"`).

Accelerated deterministic evaluation: snapshot scores are computed at the
snapshot's `created_at` (the version update time), so the same version always
produces identical bytes, independent of request time. Lookups still decay live.
Builds read meta + entries atomically in one deferred transaction, are
serialized by a build mutex with cache double-checks (coalescing stampedes), and
never replace a newer cached version with an older one.

#### Binary snapshot format (`format "ezcall-guard-snapshot-v1"`)

All integers are big-endian. The decoder validates before allocation: magic,
reserved bytes are zero, `version >= 1`, `created_at <= 10_000_000_000`,
`entry_count` against remaining bytes (before `try_reserve`), canonical E.164
numbers, valid label/category, sorted strictly ascending unique numbers,
`score_bp`/`confidence_bp <= 10000`, `updated_at <= 10_000_000_000`, and no
trailing bytes. The encoder applies the same bounds (canonical number,
non-empty ≤64-character label with no control chars, canonical lowercase
category, finite score/confidence in `0..=1`, non-negative `reports` fitting
u32, `updated_at` in bounds, no duplicate numbers, version/timestamp bounds) and
returns an error instead of clamping or emitting an undecodable snapshot.

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 8 | magic `EZGSNAP1` |
| 8 | 8 | `version` (u64, >= 1) |
| 16 | 8 | `created_at` unix seconds (u64, <= 10_000_000_000) |
| 24 | 4 | `entry_count` (u32) |
| 28 | 4 | reserved = 0 (u32) |
| 32 | ... | entries, sorted ascending by number bytes, unique |

Each entry:

| Size | Field |
| --- | --- |
| u16 + bytes | `number_len`, canonical E.164 ASCII number including `+` |
| u16 + bytes | `label_len`, UTF-8 label (empty if none, no control chars) |
| u16 + bytes | `category_len`, canonical lowercase category |
| u16 | `score_bp` = round(score * 10000), 0..=10000 |
| u16 | `confidence_bp` = round(confidence * 10000), 0..=10000 |
| u32 | `reports` raw report count (saturating) |
| u64 | `updated_at` unix seconds (<= 10_000_000_000) |

Signing domains are unambiguous ASCII prefixes:
- Snapshot bytes: `SIG_DOMAIN = b"EZCALL-GUARD-SNAPSHOT-V1\0"`, signature over
  `SIG_DOMAIN || snapshot_bytes` (`snapshot_signature`).
- Manifest: `MANIFEST_SIG_DOMAIN = b"EZCALL-GUARD-MANIFEST-V1\0"`, signature over
  the canonical manifest lines `name=value\n` for `format`, `key_id`, `version`,
  `created_at`, `entries`, `bytes`, `checksum`, `public_key`, `algorithm`,
  `snapshot_signature` (`signature`). `checksum` is hex SHA-256 of the binary.
- Verification uses Ed25519 `verify_strict` (rejects non-canonical/small-order
  keys and signatures).

Manifest fields: `format`, `key_id` (first 8 bytes of SHA-256(public_key), hex),
`version`, `created_at`, `entries`, `bytes`, `checksum`, `public_key`,
`algorithm`, `signed_message`, `snapshot_signed_message`, `snapshot_signature`,
`signature`, `snapshot_url`. `key_id` and all signed metadata are bound by the
manifest signature; `snapshot_url` is advisory routing metadata outside the
signed payload.

**Pinned-key trust model, rotation and replay/freshness.** Clients must pin the
expected Ed25519 public key or an explicit `key_id` allowlist (never trust an
embedded key blindly), verify the manifest signature with `verify_manifest`,
verify the binary `snapshot_signature` with `verify_snapshot` using
`verify_strict`, and check byte length/checksum/header consistency
(`verify_manifest_and_snapshot`). Key rotation: publish a new key with a new
`key_id` (and manifest ETag), overlap old/new keys in client allowlists during a
rollout, then remove the old key. Replay protection: after trusting a snapshot,
enforce a monotonically increasing `version` and a freshness window on
`created_at`. `verify_snapshot_freshness` is strict and rejects every
`version <= last_accepted_version` (including equal versions), future
timestamps, and stale snapshots. Callers that support idempotent retries should
use `verify_snapshot_update`, which returns `SnapshotUpdate::New` for a newer
version, `SnapshotUpdate::IdempotentRetry` only for an equal version whose
checksum exactly matches the previously accepted checksum, and errors for an
equal version with a missing/different checksum or an older version; freshness
is still enforced. An attacker replaying an older signed snapshot is rejected
even though its signature is valid.

Signing key: `EZCALL_GUARD_SIGNING_KEY` is 64 hex characters (32-byte Ed25519
seed). Generating a key is out of scope; use a CSPRNG and a secret manager in
any real deployment. The public key and derived `key_id` are exposed in the
manifest.

## Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| `HOST` | `127.0.0.1` | Listen IP address (must parse as an IP) |
| `PORT` | `8080` | Listen TCP port |
| `EZCALL_GUARD_DB` | `guard.sqlite3` | SQLite file path |
| `EZCALL_GUARD_POOL_SIZE` | `4` | Max pooled SQLite connections (clamped 1..64) |
| `EZCALL_GUARD_ADMIN_TOKEN` | unset | Admin bearer token; unset => import 503 |
| `EZCALL_GUARD_REPORT_TOKEN` | unset | Optional bearer token for `POST /v1/report` (alias `EZGUARD_REPORT_TOKEN`); unset => open (startup warning), set => 401 without valid `Authorization: Bearer` |
| `EZCALL_GUARD_REPORT_RETENTION_DAYS` | `30` | Delete raw reports older than this many days (1..=36500) on startup and periodically |
| `EZCALL_GUARD_REPORT_PRUNE_INTERVAL_SECS` | `3600` | Periodic retention prune interval in seconds (>= 1) |
| `EZCALL_GUARD_SIGNING_KEY` | unset | 32-byte Ed25519 seed as 64 hex chars; unset => snapshots 503 |
| `EZCALL_GUARD_TRUST_PROXY` | `0` | `1`/`true`: trust forwarding headers only from peers in `EZCALL_GUARD_TRUSTED_PROXIES` (then prefer valid `CF-Connecting-IP`, then first valid `X-Forwarded-For` hop, then socket remote addr). `0`: use socket remote addr only, never forwarding headers. Missing peer info fails closed |
| `EZCALL_GUARD_TRUSTED_PROXIES` | `127.0.0.0/8,::1/128` | Comma-separated IP/CIDR source ranges allowed to supply forwarding headers when proxy trust is on; invalid/empty values fail startup |
| `EZCALL_GUARD_REPORT_RATE_CAPACITY` | `30` | Report bucket capacity |
| `EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC` | `0.5` | Report refill rate (minimum effective refill 1/hour) |
| `EZCALL_GUARD_LOOKUP_RATE_CAPACITY` | `120` | Lookup bucket capacity |
| `EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC` | `5` | Lookup refill rate |
| `EZCALL_GUARD_SNAPSHOT_RATE_CAPACITY` | `120` | Snapshot endpoint bucket capacity |
| `EZCALL_GUARD_SNAPSHOT_RATE_REFILL_PER_SEC` | `5` | Snapshot endpoint refill rate |
| `EZCALL_GUARD_ADMIN_FAIL_RATE_CAPACITY` | `10` | Failed admin-auth attempt bucket capacity |
| `EZCALL_GUARD_ADMIN_FAIL_RATE_REFILL_PER_SEC` | `0.1` | Failed admin-auth refill rate |
| `EZCALL_GUARD_RATE_MAX_KEYS` | `50000` | Max distinct client hashes per limiter; oldest entries are evicted FIFO in O(1) |
| `EZCALL_GUARD_SCORE_PRIOR_SPAM` | `2` | Beta prior spam pseudo-count |
| `EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM` | `8` | Beta prior not_spam pseudo-count |
| `EZCALL_GUARD_SCORE_HALF_LIFE_DAYS` | `30` | Report weight half-life in days |
| `EZCALL_GUARD_HEADER_TIMEOUT_SECS` | `10` | HTTP/1 header-read timeout (seconds, >= 1) |
| `EZCALL_GUARD_REQUEST_TIMEOUT_SECS` | `15` | Per-request handler timeout (seconds, >= 1) |
| `EZCALL_GUARD_SHUTDOWN_TIMEOUT_SECS` | `10` | Graceful-shutdown drain timeout (seconds, >= 1) |
| `EZCALL_GUARD_DB_CHECKOUT_TIMEOUT_MS` | `5000` | Max wait for a pooled SQLite connection (ms, >= 1) |
| `EZCALL_GUARD_MAX_CONNECTIONS` | `1024` | Max concurrent TCP connections served (>= 1); connections over the cap are accepted then closed immediately |

Invalid numeric or key values (including NaN, infinity, non-finite values, and
integer values out of range) cause startup failure. Environment values are
validated as finite before constructing limiters, and `TokenBucketLimiter::new`
also defensively replaces non-finite values. Startup logs show configuration
summary only (`admin_enabled`, `snapshot_enabled`, `report_auth_enabled`, db
path, listen address, pool/connection sizes, report retention days and prune
interval).

## Tests

```bash
cargo test
```

Coverage includes:

- normalization of Persian/Arabic digits, separators, E.164 bounds, malformed
  inputs, UTF-8 byte-length boundary, ASCII trim, shared differential fixture
  with the Worker (`testdata/normalize_cases.json`), batch dedupe,
  label/category/note/key validation (including control chars before trim);
- Bayesian smoothing, time decay, score continuity when evidence decays to zero,
  parameter validation;
- token bucket exhaustion/refill, FIFO eviction, refill=0 guard, non-finite
  config defense, key isolation, bounded map;
- snapshot encoder/decoder validation parity (invalid numbers, labels,
  categories, scores/confidences, reports, timestamps and duplicate entries
  error), freshness/idempotent `verify_snapshot_update` semantics;
- storage tests: pool checkout timeout, atomic snapshot meta+entries
  transaction, concurrent consistency of version/updated_at in `snapshot_meta`;
- integration API tests: health, admin auth (503/401/429/200) and import
  validation, optional report bearer auth (open default, 401/WWW-Authenticate,
  rejection before body parsing, oversized body still 413), startup retention
  pruning preserving recent rows/aggregates, failed-auth throttling before body
  parsing, partial count seeding
  preservation, label/category precedence, batch lookups (one `json_each` query,
  unknowns, dedupe, body-size limit), idempotent reports and conflicts,
  label/correction updates, rate limiting per hashed client and throttling of
  invalid-JSON/oversized bodies before extraction without double-counting,
  client-IP trust (`CF-Connecting-IP` priority, syntax validation, trusted
  source CIDRs, untrusted/missing-peer fail closed), custom method logging
  allowlist, snapshot manifest/binary/ETag formula/304/determinism/tamper/
  wrong-key/key-rotation/strict Ed25519 verification, coalesced concurrent
  snapshot builds and snapshot rate limit, version bumping, JSON fallback/method
  errors, request timeout;
- server tests: stalled HTTP header connection closed by header-read timeout,
  graceful-shutdown timeout, concurrent connection cap closes excess sockets and
  releases permits after disconnect.

## Benchmark / load script

Scripts: `scripts/bench.sh` (starts a release server with a temp DB, seeds 5000
entries, runs `scripts/load.mjs` keep-alive load cases and a curl sample, checks
server logs contain no phone-like strings) and `scripts/load.mjs`
(dependency-free Node HTTP load generator).

```bash
cd services/guard
./scripts/bench.sh
# or skip rebuild:
SKIP_BUILD=1 ./scripts/bench.sh
```

Requires bash, cargo (unless `SKIP_BUILD=1`), curl, node >= 18. Uses a temp
directory and cleans up.

### Local results (single run, loopback, synthetic)

Environment: Linux 7.2.15 x86_64, 16 logical CPUs, Rust 1.100.1, release profile
(`lto="thin"`, `codegen-units=1`), Node v22.20.0 load generator, 5000 seeded
directory entries, rate limits raised for the benchmark, WAL +
`synchronous=NORMAL`. These measure loopback HTTP + SQLite behavior, not a
production deployment.

| Case | Requests | Concurrency | Throughput | avg | p50 | p95 | p99 | max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Batch lookup (100 numbers) | 400 | 16 | 1632.5 req/s | 9.358 ms | 8.114 ms | 18.161 ms | 35.667 ms | 38.144 ms |
| Single lookup (1 number) | 2000 | 16 | 3702.0 req/s | 4.249 ms | 3.304 ms | 9.728 ms | 16.504 ms | 23.976 ms |
| Report (new idempotency key) | 1000 | 8 | 1838.2 req/s | 4.260 ms | 2.972 ms | 12.588 ms | 21.890 ms | 40.804 ms |
| Snapshot binary (cached, 5000 entries) | 200 | 4 | 655.2 req/s | 5.968 ms | 4.371 ms | 10.616 ms | 49.515 ms | 51.411 ms |

Curl single batch-lookup sample: 0.001597 s (`time_total`). No non-2xx
responses; server log privacy check passed (no raw numbers found). Results on
this shared host are very noisy: earlier runs of the same benchmark reached
~4.6k req/s batch lookup / ~8.3k req/s single lookup / ~4.9k req/s report /
~2.3k req/s snapshot (with a later run around 3.3k/6.1k/2.0k/1.0k). Treat these
as rough order-of-magnitude loopback numbers, not a capacity guarantee; run on
a quiet dedicated host for meaningful figures.

## Security, privacy and limitations (honest list)

- **Optional report auth**: `/v1/report` has no account/device auth unless
  `EZCALL_GUARD_REPORT_TOKEN` is configured; without it, rate limiting is per
  hashed client address and can be Sybil-attacked (rotating IPs) or distorted
  by proxy headers if `EZCALL_GUARD_TRUST_PROXY=1` and
  `EZCALL_GUARD_TRUSTED_PROXIES` are configured incorrectly (for example
  trusting a range that clients can connect from directly). With a report token
  configured, clients must present the shared bearer token (invalid attempts are
  rate limited in a separate bucket). Keep the origin network-restricted to the
  proxy and configure exact proxy CIDRs. Production needs edge validation,
  attestation or per-installation tokens, and abuse review before trusting
  scores. Do not trust scores as a sole blocklist signal.
- **Rate limits are per process and in-memory**: they reset on restart and do
  not coordinate across instances. The key map is bounded with FIFO eviction:
  an attacker rotating many keys can evict other active buckets (limits for
  evicted clients reset), and even `refill=0` still grants one token per hour per
  key to avoid permanent lockout. Failed admin auth attempts are rate limited
  per hashed client, but a valid token bypasses the failure bucket.
- **Raw notes are stored until retention**: notes are kept in plaintext in
  SQLite until pruned (default 30 days) and there is no per-record delete API
  or encryption-at-rest. The API returns no notes and logs no notes/numbers,
  but DB backups/operators can see them while retained and in older backups.
- **SQLite single writer / pool saturation**: WAL allows concurrent readers, but
  writes serialize on one database writer. Connection checkout is bounded by a
  timeout and returns 503 `database_busy`; expired requests that were spawned in
  blocking tasks may still finish in the background after the client times out.
  No replication/backup automation here.
- **Connection cap is global, not per-IP**: the server keeps at most
  `EZCALL_GUARD_MAX_CONNECTIONS` concurrent TCP tasks and closes accepted
  sockets over the cap immediately (no HTTP 503 response or queue). A client
  opening many idle connections can still consume the cap and starve others;
  use a reverse proxy/edge with per-client connection limits or a firewall if
  that is a concern. HTTP/2 connection-level flow control and per-request body
  streaming limits beyond the configured JSON body caps are not implemented in
  this draft.
- **No TLS, CORS, or built-in auth for lookup/snapshot**: terminate TLS at a
  reverse proxy/edge and restrict network exposure. CORS headers are not set.
  Header-read timeout is per HTTP/1 header read via hyper's configurable timeout;
  request timeout returns 408 but does not cancel already-running blocking work.
- **Snapshot memory**: the latest snapshot is built/cached in memory (Bytes for
  binary + manifest, entries during build), bounded by database size; very large
  directories need pagination/streaming or a different distribution format.
  Snapshot build mutex serializes rebuilds (concurrency 1) and snapshot
  endpoint requests are rate limited per client.
- **Manifest/trust caveats**: manifest fields are signed and snapshot bytes are
  signed separately with `verify_strict`, but `snapshot_url` is advisory and
  unsigned; replay/freshness/key-pinning enforcement is the client's
  responsibility (`verify_snapshot_freshness`, `verify_snapshot_update` with
  explicit checksum idempotency, and key/key_id allowlists are provided as
  helpers/documentation). Key rotation requires overlapping pinned keys on
  clients; no key-distribution channel is built in.
- **Scoring is heuristic**: priors/half-life defaults are placeholders for
  discussion, not calibrated on real traffic. Label/correction reports update
  labels and counts but do not move spam/not_spam weights. Snapshot scores are
  evaluated at the version timestamp, so decay is only reflected on the next
  mutation/version in snapshots. Zero-weight aggregates report the prior mean
  with confidence 0, while no-aggregate/unknown numbers report score 0.
- **Admin import seeds**: seeded counts are not raw report events; supplying one
  count preserves the other existing count/weight (decayed to the seed timestamp)
  rather than zeroing it, and repeated imports overwrite only supplied counts/
  weights. Report-derived labels override directory labels; admin import does not
  clear report-derived labels (no delete/reset API yet). Admin token is compared
  via SHA-256 constant-time digest comparison; token still lives in process env.
- **Single binary/static-friendliness**: rusqlite is bundled (no system SQLite
  needed). The binary still links the platform C runtime by default; use a musl
  target if a fully static binary is required (untested here).
- **No gzip**: JSON/binary responses are uncompressed; gzip optional and left to
  a proxy/edge.
- **Idempotency retention**: report keys are kept with their raw reports and
  pruned together after the retention window, so a replay after pruning creates
  a new report while replays inside the window stay idempotent.
