# ezcall-guard

Draft standalone directory / caller-reputation server for EZcall (Numberbox-style
caller and spam ID) with Ed25519-signed snapshots for edge distribution.

> **Status:** draft RFC implementation for discussion. Not deployed, not audited,
> and not a drop-in replacement for any existing service. See the limitations
> section before considering production use.

## Architecture

- **Single Rust binary** (`ezcall-guard`): `axum` + `tokio` HTTP server with a
  bundled SQLite (`rusqlite` with `bundled` feature) storage layer.
- **SQLite** runs in WAL mode with `synchronous=NORMAL`, a 5 s busy timeout, a
  cached prepared-statement path, and a small bounded connection pool
  (`EZCALL_GUARD_POOL_SIZE`, default 4). Every database call runs inside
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
  - With no spam/not_spam signal, `score=0` and `confidence=0`.
- **Snapshots**: deterministic compact binary plus a JSON manifest, signed with
  Ed25519. Built lazily in `spawn_blocking` and cached by `(version, created_at)`;
  any mutation (report/import) bumps the version.
- **Rate limiting**: in-memory token buckets keyed by SHA-256 of the client
  address (and endpoint bucket name). Raw IPs are not stored in limiter state.
- **Privacy**: logs contain only request metadata (allowlisted route label,
  sanitized method, status, duration, request id). Bodies, headers, raw paths,
  phone numbers, notes and raw IPs are never logged.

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
supports graceful shutdown on SIGINT/SIGTERM. The parent directory of the DB path
is created automatically. Do not commit `data/`, DB files, or `target/` (see
`.gitignore`).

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

- Persian (`۰-۹`) and Arabic-Indic (`٠-٩`) digits are normalized to ASCII.
- Optional leading `+` (or `00` international prefix), common separators
  (space, `-`, `(`, `)`, `.`) are accepted. Letters, control chars, a misplaced
  `+`, and anything outside 7..=15 digits are rejected (400).
- Numbers are normalized to `+<digits>` and de-duplicated preserving first
  occurrence order. Unknown numbers are returned with `label: null`,
  `category: "unknown"`, `score: 0`, `confidence: 0`, `reports: 0`,
  `updated_at: null`.
- Batch lookup is a single SQL query (`WITH requested(number) AS (VALUES ...)`)
  in one connection checkout.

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
- `label`: optional for `spam`/`not_spam`, required for `label`; 1..=64 chars,
  no control characters.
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

Raw report events are retained indefinitely in this draft (no retention/pruning
job yet).

### `POST /v1/admin/import`

Requires `Authorization: Bearer <EZCALL_GUARD_ADMIN_TOKEN>`.

- If `EZCALL_GUARD_ADMIN_TOKEN` is unset/empty, always returns 503
  `admin_disabled` (checked in middleware before the body is parsed).
- Missing/wrong token returns 401 with `WWW-Authenticate: Bearer`. No endpoint
  bypasses this check.

Request: `{"entries":[{"number":"+98...","label":"Bank","category":"verified","spam_count":3,"not_spam_count":0,"updated_at":1700000000}]}`
(1..=5000 entries, unknown fields rejected).

- Upserts `directory` label/category (when provided, otherwise defaults/preserves).
- If `spam_count` or `not_spam_count` is provided, seed `report_aggregates`
  absolute counts/weights for that number (labelled "seed" not raw report events).
  Existing aggregate label/category/label/correction counters are preserved.
- Whole batch is one `IMMEDIATE` transaction; bumps snapshot version once.
- Response: `{"ok":true,"imported":N,"version":V}`.

### Snapshots

- `GET /v1/snapshot/latest` — JSON manifest (see below).
- `GET /v1/snapshot/latest.bin` — binary snapshot bytes.

Both return 503 `snapshot_unavailable` if `EZCALL_GUARD_SIGNING_KEY` is unset.
Both emit strong `ETag` and honor `If-None-Match` with 304. Cache-Control:
manifest `public, max-age=30, must-revalidate`, binary
`public, max-age=60, must-revalidate`. No gzip is implemented in this binary
(terminate compression at a reverse proxy/edge if desired).

Accelerated deterministic evaluation: snapshot scores are computed at the
snapshot's `created_at` (the version update time), so the same version always
produces identical bytes, independent of request time. Lookups still decay live.

#### Binary snapshot format (`format "ezcall-guard-snapshot-v1"`)

All integers are big-endian.

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 8 | magic `EZGSNAP1` |
| 8 | 8 | `version` (u64) |
| 16 | 8 | `created_at` unix seconds (u64) |
| 24 | 4 | `entry_count` (u32) |
| 28 | 4 | reserved = 0 (u32) |
| 32 | ... | entries, sorted ascending by number bytes |

Each entry:

| Size | Field |
| --- | --- |
| u16 + bytes | `number_len`, ASCII number including `+` |
| u16 + bytes | `label_len`, UTF-8 label (empty if none) |
| u16 + bytes | `category_len`, UTF-8 category |
| u16 | `score_bp` = round(score * 10000), 0..=10000 |
| u16 | `confidence_bp` = round(confidence * 10000), 0..=10000 |
| u32 | `reports` raw report count (saturating) |
| u64 | `updated_at` unix seconds |

- `checksum` = lowercase hex SHA-256 of the entire binary snapshot.
- `signature` = Ed25519 signature (hex) over
  `b"EZCALL-GUARD-SNAPSHOT-V1\0" || snapshot_bytes`.
- `public_key` = Ed25519 verifying key (hex).

Manifest fields: `format`, `version`, `created_at`, `entries`, `bytes`,
`checksum`, `signature`, `public_key`, `algorithm`, `signed_message`,
`snapshot_url`. The manifest is authenticated by verifying the snapshot bytes
and matching `version`/`created_at`/`entries`/`checksum` against the signed
header/bytes. A client that only reads the manifest without the binary cannot
verify its metadata; fetch and verify the binary.

Signing key: `EZCALL_GUARD_SIGNING_KEY` is 64 hex characters (32-byte Ed25519
seed). Generating a key is out of scope; use a CSPRNG and a secret manager in
any real deployment. The public key is exposed in the manifest.

## Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| `HOST` | `127.0.0.1` | Listen IP address (must parse as an IP) |
| `PORT` | `8080` | Listen TCP port |
| `EZCALL_GUARD_DB` | `guard.sqlite3` | SQLite file path |
| `EZCALL_GUARD_POOL_SIZE` | `4` | Max pooled SQLite connections (clamped 1..64) |
| `EZCALL_GUARD_ADMIN_TOKEN` | unset | Admin bearer token; unset => import 503 |
| `EZCALL_GUARD_SIGNING_KEY` | unset | 32-byte Ed25519 seed as 64 hex chars; unset => snapshots 503 |
| `EZCALL_GUARD_TRUST_PROXY` | `0` | `1`/`true` trusts `X-Forwarded-For`/`CF-Connecting-IP` first hop before `ConnectInfo` remote addr |
| `EZCALL_GUARD_REPORT_RATE_CAPACITY` | `30` | Report bucket capacity |
| `EZCALL_GUARD_REPORT_RATE_REFILL_PER_SEC` | `0.5` | Report refill rate |
| `EZCALL_GUARD_LOOKUP_RATE_CAPACITY` | `120` | Lookup bucket capacity |
| `EZCALL_GUARD_LOOKUP_RATE_REFILL_PER_SEC` | `5` | Lookup refill rate |
| `EZCALL_GUARD_RATE_MAX_KEYS` | `50000` | Max distinct client hashes tracked per limiter (fail-closed for new keys when full of active buckets) |
| `EZCALL_GUARD_SCORE_PRIOR_SPAM` | `2` | Beta prior spam pseudo-count |
| `EZCALL_GUARD_SCORE_PRIOR_NOT_SPAM` | `8` | Beta prior not_spam pseudo-count |
| `EZCALL_GUARD_SCORE_HALF_LIFE_DAYS` | `30` | Report weight half-life in days |

Invalid numeric or key values cause startup failure with a message that does not
print secret contents. Startup logs show configuration summary only
(`admin_enabled`, `snapshot_enabled`, db path, listen address).

## Tests

```bash
cargo test
```

Coverage includes:

- normalization of Persian/Arabic digits, separators, E.164 bounds, malformed
  inputs, batch dedupe, label/category/note/key validation;
- Bayesian smoothing, time decay, threshold behavior;
- token bucket exhaustion/refill, key isolation, bounded map;
- integration API tests: health, admin auth (503/401/200), import validation,
  batch lookups (one query, unknowns, dedupe, body-size limit), idempotent reports
  and idempotency conflicts, label/correction updates, rate limiting per hashed
  client, snapshot manifest/binary/ETag/304/determinism/tamper detection/Ed25519
  verification, version bumping, JSON fallback/method errors, log route
  sanitization.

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
| Batch lookup (100 numbers) | 400 | 16 | 4601.8 req/s | 3.275 ms | 2.715 ms | 6.778 ms | 12.558 ms | 14.812 ms |
| Single lookup (1 number) | 2000 | 16 | 8306.6 req/s | 1.891 ms | 1.629 ms | 3.082 ms | 5.270 ms | 12.530 ms |
| Report (new idempotency key) | 1000 | 8 | 4855.7 req/s | 1.482 ms | 0.746 ms | 2.106 ms | 13.896 ms | 129.481 ms |
| Snapshot binary (cached, 5000 entries) | 200 | 4 | 2250.8 req/s | 1.735 ms | 1.167 ms | 3.101 ms | 20.929 ms | 20.970 ms |

Curl single batch-lookup sample: 0.000826 s (`time_total`). No non-2xx
responses; server log privacy check passed (no raw numbers found). Treat the
report `max` outlier as a single slow fsync/checkpoint event; results vary by
machine and are not a guarantee. A second run on the same shared host was
notably slower (e.g. lookup batch 3276 req/s, report 2033 req/s, snapshot
988 req/s), illustrating that these loopback numbers are noisy and not a
capacity guarantee.

## Security, privacy and limitations (honest list)

- **Unauthenticated reports**: `/v1/report` has no account/device auth in this
  draft. Rate limiting is per hashed client address and can be Sybil-attacked
  (rotating IPs) or distorted by proxy headers if `EZCALL_GUARD_TRUST_PROXY=1`
  is configured incorrectly. Production needs edge validation, attestation or
  API tokens, and abuse review before trusting scores. Do not trust scores as a
  sole blocklist signal.
- **Rate limits are per process and in-memory**: they reset on restart and do
  not coordinate across instances. The key map is bounded; when full of active
  keys new clients are rejected (fail closed) until buckets refill/evict.
- **Raw notes are stored**: notes are kept in plaintext in SQLite and retained
  indefinitely; there is no encryption-at-rest, retention job, or delete API.
  The API returns no notes and logs no notes/numbers, but DB backups/operators
  can see them.
- **SQLite single writer**: WAL allows concurrent readers, but writes serialize
  on one database writer. Suitable for modest report volume on one instance, not
  a globally sharded high-write service. No replication/backup automation here.
- **No TLS, CORS, or built-in auth for lookup/snapshot**: terminate TLS at a
  reverse proxy/edge and restrict network exposure. CORS headers are not set.
- **Snapshot memory**: the latest snapshot is built/cached in memory (bytes +
  manifest + entries during build), bounded by database size; very large
  directories need pagination/streaming or a different distribution format.
- **Manifest authentication caveat**: the Ed25519 signature covers the binary
  snapshot (which embeds version/created_at/entries), not the JSON manifest
  itself; verify the binary and cross-check manifest fields as documented.
- **Scoring is heuristic**: priors/half-life defaults are placeholders for
  discussion, not calibrated on real traffic. Label/correction reports update
  labels and counts but do not move spam/not_spam weights. Snapshot scores are
  evaluated at the version timestamp, so decay is only reflected on the next
  mutation/version in snapshots.
- **Admin import seeds**: seeded counts are not raw report events and are not
  idempotent across repeated imports with changed counts; they overwrite
  aggregate spam/not_spam counts/labels. Admin token is compared via SHA-256
  constant-time digest comparison; token still lives in process env.
- **Single binary/static-friendliness**: rusqlite is bundled (no system SQLite
  needed). The binary still links the platform C runtime by default; use a musl
  target if a fully static binary is required (untested here).
- **No gzip**: JSON/binary responses are uncompressed; gzip optional and left to
  a proxy/edge.
- **Idempotency retention**: report keys are retained with raw reports forever,
  so uniqueness is permanent; a replay after retention would only matter if
  retention is added later.
