# ezcall-guard-edge (Cloudflare Worker, draft)

> **Not deployed; requires discussion.** This is a draft RFC companion to
> `services/guard`. It contains no secrets and has no deploy script or
> production configuration. Do not deploy it without review.

Edge worker for EZcall Guard:

- serves `/health` (rate limited per hashed client);
- serves signed snapshot manifest/binary from an R2 or KV binding (or a local
  env fallback) with ETag/304, cache headers, metadata caching and Cache API for
  immutable versioned snapshots, plus snapshot rate limiting;
- optionally proxies `POST /v1/lookup` to a strictly validated `ORIGIN`
  (scheme + host/port only, optional trailing slash) with strict request
  validation, body size limit, per-isolate hashed token-bucket rate limiting,
  validated client-IP trust, no POST caching, redirect/opaque/zero-status
  rejection, safe `Retry-After` preservation on origin 429/5xx, fetch timeout,
  and no logging of raw numbers/notes/IPs.

## Layout

- `src/index.js` — plain ESM Worker, no runtime dependencies.
- `test/worker.test.mjs` — `node:test` unit tests using mocked R2/KV/fetch.
- `wrangler.jsonc` — draft config (vars only, no secrets, no routes/custom
  domains).
- `package.json` — `test` and `dev` scripts; `wrangler` is a devDependency.

## Routes

### `GET /health`

Returns `200 {"ok":true}` with `Cache-Control: no-store` and `X-Request-ID`.
Rate limited per hashed client (health bucket). Other methods return 405.

### Snapshots

| Route | Binding key (`SNAPSHOT_PREFIX` default `guard/snapshot/`) | Cache-Control |
| --- | --- | --- |
| `GET /v1/snapshot/latest` | `<prefix>latest.json` | `public, max-age=30, must-revalidate` |
| `GET /v1/snapshot/latest.bin` | `<prefix>latest.bin` | `public, max-age=60, must-revalidate` |
| `GET /v1/snapshot/<1-20 digits>.bin` | `<prefix><digits>.bin` | `public, max-age=31536000, immutable` |

- Source precedence: `SNAPSHOT_R2` binding, then `SNAPSHOT_KV` binding, then
  local dev env fallbacks:
  - `SNAPSHOT_MANIFEST`: manifest JSON string (for `latest.json`)
  - `SNAPSHOT_BIN_BASE64`: base64 snapshot bytes (for `latest.bin`)
- Snapshot routes are rate limited per hashed client (snapshot bucket).
- ETag is a strong ETag equal to the quoted SHA-256 hex of the served body.
  This matches the Rust origin formula for binary (`checksum`) and manifest
  (hash of full manifest bytes including signature/key). `If-None-Match`
  (including weak `W/` values and `*`) returns 304.
- Caching work avoidance:
  - R2 objects carrying an `etag`/`httpEtag` use an in-isolate metadata cache
    keyed by source ETag, so the SHA-256 for the response ETag is only computed
    when the R2 object changes (body bytes are still read to serve them).
  - KV has no object ETag here, so KV responses hash the body per request.
  - Immutable versioned snapshots use the Cloudflare Cache API (`caches.default`)
    when available, avoiding both R2/KV reads and hashing on cache hits.
- If a binding/fallback source is configured but the key is missing: 404
  `not_found`. If no source is configured: 503 `snapshot_unavailable`.
- The worker serves bytes as-is; it does not verify Ed25519 signatures itself.
  Clients should verify the manifest and binary using the pinned-key/rotation/
  freshness rules documented in `services/guard/README.md`.
- Versioned snapshots must be written alongside `latest` by whatever publishes
  snapshots (manual/CI tooling is not included in this draft).
- Responses include `X-Content-Type-Options: nosniff` and `X-Request-ID`.

### `POST /v1/lookup` (optional origin proxy)

Only active when `ORIGIN` is set to a valid `http(s)` origin: scheme, host and
optional port with at most a single trailing slash. Paths, query strings,
fragments, and userinfo (`user:pass@`) are rejected with 503
`origin_not_configured`; there is no base-path support.

Processing order:

1. Rate limit by SHA-256 of the normalized client address; no raw IP is stored
   or logged. Client IP trust is fail-closed:
   - With Cloudflare edge context (`request.cf` present), a syntactically valid
     `CF-Connecting-IP` (IPv4/IPv6 parser, normalized) is authoritative.
   - In local/dev without edge context, all forwarding headers are ignored and
     the key is `unknown` unless `EDGE_TRUST_CLIENT_IP_HEADERS=1` is explicitly
     set. That opt-in (dev/test only) trusts a valid `CF-Connecting-IP`, then
     the first valid `X-Forwarded-For` hop.
   - Invalid IP header values are ignored and never used as keys.
   Token bucket is per isolate/process, in-memory, bounded. 429 includes
   `Retry-After` and `retry_after`.
2. Require `Content-Type: application/json` (415 otherwise).
3. Enforce body size limit (`EDGE_MAX_BODY_BYTES`, default 65536) using
   `Content-Length` when present and a bounded stream read otherwise; 413 on
   excess.
4. Strict JSON validation: body must be an object with only `numbers`, an array
   of 1..=100 strings; numbers are normalized/deduped with the same rules as the
   Rust origin (ASCII trim, 64 UTF-8 byte input cap, Persian/Arabic digits,
   separators, `00`/`+`, 7..=15 digits; shared fixture in
   `../guard/testdata/normalize_cases.json`). Invalid input returns 400 without
   echoing values.
5. Forward canonical `{"numbers":[...]}` to `${ORIGIN}/v1/lookup` with
   `POST`, `Content-Type: application/json`, `Accept: application/json`,
   `X-Request-ID`, and `X-Forwarded-For` (validated client address when known).
   Client `Authorization`, `Cookie`, and other headers are not forwarded.
   Redirects are not followed (`redirect: 'manual'`), and a fetch timeout is
   enforced via `AbortSignal.timeout(EDGE_ORIGIN_TIMEOUT_MS)`.
6. Response status is preserved for 2xx/4xx/5xx, including empty-body 204/304.
   Redirects (3xx except 304), opaque responses, status 0/invalid status, and
   fetch/abort failures return 502 `origin_unavailable` (no `Location` is
   forwarded). On origin 429 or 5xx responses, a valid delta-seconds
   `Retry-After` header is forwarded (digits only, clamped to 86400 seconds;
   HTTP-date or malformed values are dropped). `Cache-Control: no-store` is
   forced on the response and `caches.default` is never used for POST (POST is
   never cached).

This worker never proxies `/v1/report` or `/v1/admin/import`. Those stay on the
origin.

## Bindings and configuration

No secrets belong in this worker. `ORIGIN` is a public URL; admin token and
Ed25519 signing seed stay only on the Rust origin.

| Binding / var | Default | Meaning |
| --- | --- | --- |
| `SNAPSHOT_R2` (optional R2 binding) | unset | R2 bucket containing snapshot keys |
| `SNAPSHOT_KV` (optional KV binding) | unset | KV namespace containing snapshot keys |
| `SNAPSHOT_PREFIX` | `guard/snapshot/` | Key prefix inside R2/KV |
| `ORIGIN` | empty | Origin base URL for lookup proxy (`scheme://host[:port]` with optional trailing slash only; no path/query/fragment/userinfo); empty disables proxy |
| `EDGE_TRUST_CLIENT_IP_HEADERS` | `0` | Dev/test only: `1`/`true` allows validated forwarding headers outside Cloudflare edge context. Keep `0` in production |
| `EDGE_LOOKUP_RATE_CAPACITY` | `60` | Lookup token capacity per client hash |
| `EDGE_LOOKUP_RATE_REFILL_PER_SEC` | `1` | Lookup refill rate per second (min effective 1/hour) |
| `EDGE_SNAPSHOT_RATE_CAPACITY` | `120` | Snapshot endpoint capacity per client hash |
| `EDGE_SNAPSHOT_RATE_REFILL_PER_SEC` | `5` | Snapshot refill rate |
| `EDGE_HEALTH_RATE_CAPACITY` | `120` | Health endpoint capacity per client hash |
| `EDGE_HEALTH_RATE_REFILL_PER_SEC` | `2` | Health refill rate |
| `EDGE_RATE_MAX_KEYS` | `10000` | Max distinct client hashes tracked per limiter (FIFO eviction) |
| `EDGE_MAX_BODY_BYTES` | `65536` | Max lookup request body bytes |
| `EDGE_ORIGIN_TIMEOUT_MS` | `8000` | Origin lookup fetch timeout via `AbortSignal.timeout` |
| `SNAPSHOT_MANIFEST` (local fallback) | unset | Manifest JSON string, dev only |
| `SNAPSHOT_BIN_BASE64` (local fallback) | unset | Base64 binary snapshot, dev only |

`wrangler.jsonc` contains commented R2/KV binding examples. No account IDs,
routes, tokens, or secrets are committed.

## Local development

No deployment. For local testing:

```bash
cd services/guard-edge
npm install            # installs wrangler devDependency only
npx wrangler dev --local
# or
npm run dev            # wrangler dev --local
```

Wrangler 4 runs locally by default with `--local` accepted. Without bindings,
use dev vars (for example in a gitignored `.dev.vars` or `--var`) to serve a
local snapshot and/or point at a locally running `ezcall-guard`:

```bash
npx wrangler dev --local \
  --var ORIGIN:http://127.0.0.1:8080 \
  --var SNAPSHOT_PREFIX:guard/snapshot/
```

For R2/KV local simulation, uncomment the binding block in `wrangler.jsonc` and
let Wrangler create local storage; populate keys matching the table above. No
bucket or namespace is created or deployed by this draft.

## Tests

Plain Node ESM tests, no network or Wrangler needed:

```bash
cd services/guard-edge
node --test
# or
npm test
```

Tests use mocked R2/KV bindings, mocked `fetch`, mocked Cache API, and mocked
timers/signals, and cover:

- `/health` JSON and safe metadata-only logs, health rate limiting;
- snapshot serving via R2, KV, and env fallback; ETag/304, cache-control,
  immutable versioned route (including 20-digit versions), missing source/key,
  wrong method, custom prefix, snapshot rate limiting;
- R2 metadata cache keyed by object ETag, Cache API serving of immutable
  versioned snapshots without re-reading the binding, 304 from cache hits;
- lookup validation: JSON/schema errors, 1..=100 limit, normalization/dedupe,
  wrong content type, streaming and Content-Length body limits, no origin call
  on invalid input, no raw input echoed;
- origin header hygiene (no Authorization/Cookie forwarding), canonical body,
  origin response caching forced to `no-store`, origin unavailable 502,
  unconfigured 503, origin URL validation (rejects paths/query/fragment/
  userinfo), redirect/opaque/status-0 rejection, 204/304 handling,
  `AbortSignal` timeout and abort-to-502 mapping, safe `Retry-After`
  preservation on 429/5xx (clamping and invalid/date/other-status dropping);
- client IP validation/normalization, edge-context CF header trust, fail-closed
  non-edge behavior, explicit local opt-in XFF fallback and no forwarding of
  untrusted headers;
- per-hashed-client rate limiting for lookup/health/snapshot and retry headers;
- logs never contain raw numbers, IPs, tokens, request bodies, or custom-method
  tokens (allowlisted methods, else `OTHER`);
- shared normalization differential fixture with the Rust origin, UTF-8 byte
  length cap, token bucket refill/isolation/O(1) eviction/refill-0 guard and
  non-finite config defense.

## Limitations / discussion points

- **Not deployed; requires discussion.** No deploy script, no custom domain, no
  production secrets.
- **Per-isolate rate limiting**: Cloudflare runs many isolates across PoPs.
  Limits (lookup, snapshot, health) are not global; use a Durable Object/Rate
  Limiting binding or WAF rules if global limits are required. The in-memory map
  is bounded per isolate with FIFO eviction; rotating keys can evict active
  buckets, and `refill=0` still allows one token per hour per key. Invalid or
  non-finite numeric env values fall back to defaults defensively.
- **IP header trust**: In production Cloudflare provides `request.cf` and
  `CF-Connecting-IP`; the worker validates and trusts that header only in edge
  context. Outside edge context forwarding headers are ignored unless
  `EDGE_TRUST_CLIENT_IP_HEADERS=1` is set for local development/tests, so a
  direct/non-Cloudflare request cannot spoof its rate-limit bucket. `X-Forwarded-For`
  is never a production fallback for a missing/invalid `CF-Connecting-IP`. The
  origin should be configured with `EZCALL_GUARD_TRUST_PROXY=1` and
  `EZCALL_GUARD_TRUSTED_PROXIES` matching only the worker/edge egress network
  (or a private tunnel) so it trusts the worker-supplied `X-Forwarded-For`, and
  origin should only accept traffic from that network. If the origin is reached
  directly, it must disable proxy trust.
- **No signature verification at the edge**: snapshots are served raw; cached
  bytes are only as trustworthy as the R2/KV bucket write access. Clients must
  pin keys, verify strict Ed25519 signatures, enforce monotonic versions and
  freshness, as documented in `services/guard/README.md`.
- **Hashing IPs is pseudonymization, not anonymity**: SHA-256 of an IP without a
  secret salt is brute-forceable for small IPv4 spaces, though hashes are only
  held in memory for rate limiting and never logged.
- **Origin response streaming**: lookup responses are streamed through without a
  response size cap; origin is trusted to be well-behaved. Fetch has an
  `AbortSignal.timeout` bound, redirects are not followed, and 3xx (except 304)/
  opaque/status-0 responses map to 502, but there is no retry/circuit breaker.
  `AbortSignal.timeout` availability depends on the Workers runtime (guarded).
  `Retry-After` is accepted only as delta-seconds and clamped to 86400; HTTP-date
  values and non-429/5xx responses are not forwarded.
- **Snapshot caching**: R2 metadata caching relies on the binding's object ETag;
  KV and env fallback have no object version here, so they hash the body on each
  request. Manifest responses are not cached in the Cache API (only immutable
  versioned snapshots are); latest snapshots still use ETag/304 and short
  Cache-Control. Cache API entries depend on Cloudflare cache semantics and are
  per-colo; tests use a mocked cache.
- **Local env fallback is dev-only**: snapshot bytes in env vars are size-limited
  by platform var limits and not suitable for production snapshots.
- **Endpoint coverage**: the worker only proxies lookup and serves snapshots/
  health; report/admin routes stay on the origin. It does not enforce TLS or
  origin auth itself.
- **No CORS, auth, or TLS termination considerations beyond the platform**: add
  explicit policy after discussion; lookup/report stay unauthenticated at the
  origin in this draft.
