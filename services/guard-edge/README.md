# ezcall-guard-edge (Cloudflare Worker, draft)

> **Not deployed; requires discussion.** This is a draft RFC companion to
> `services/guard`. It contains no secrets and has no deploy script or
> production configuration. Do not deploy it without review.

Edge worker for EZcall Guard:

- serves `/health`;
- serves signed snapshot manifest/binary from an R2 or KV binding (or a local
  env fallback) with ETag/304 and cache headers, including immutable versioned
  snapshot paths;
- optionally proxies `POST /v1/lookup` to `ORIGIN` with strict validation, body
  size limit, per-isolate hashed token-bucket rate limiting, no POST caching,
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
Other methods return 405.

### Snapshots

| Route | Binding key (`SNAPSHOT_PREFIX` default `guard/snapshot/`) | Cache-Control |
| --- | --- | --- |
| `GET /v1/snapshot/latest` | `<prefix>latest.json` | `public, max-age=30, must-revalidate` |
| `GET /v1/snapshot/latest.bin` | `<prefix>latest.bin` | `public, max-age=60, must-revalidate` |
| `GET /v1/snapshot/<digits>.bin` | `<prefix><digits>.bin` | `public, max-age=31536000, immutable` |

- Source precedence: `SNAPSHOT_R2` binding, then `SNAPSHOT_KV` binding, then
  local dev env fallbacks:
  - `SNAPSHOT_MANIFEST`: manifest JSON string (for `latest.json`)
  - `SNAPSHOT_BIN_BASE64`: base64 snapshot bytes (for `latest.bin`)
- ETag is a strong ETag equal to the quoted SHA-256 hex of the served body.
  `If-None-Match` (including weak `W/` values and `*`) returns 304.
- If a binding/fallback source is configured but the key is missing: 404
  `not_found`. If no source is configured: 503 `snapshot_unavailable`.
- The worker serves bytes as-is; it does not verify Ed25519 signatures itself.
  Clients should verify the signature using the process documented in
  `services/guard/README.md` (signature covers the binary snapshot).
- Versioned snapshots must be written alongside `latest` by whatever publishes
  snapshots (manual/CI tooling is not included in this draft).
- Responses include `X-Content-Type-Options: nosniff` and `X-Request-ID`.

### `POST /v1/lookup` (optional origin proxy)

Only active when `ORIGIN` is set to an `http(s)` URL; otherwise returns
503 `origin_not_configured`.

Processing order:

1. Rate limit by SHA-256 of client address (`CF-Connecting-IP`, else first
   `X-Forwarded-For` hop, else `unknown`); no raw IP is stored or logged.
   Token bucket is per isolate/process, in-memory, bounded. 429 includes
   `Retry-After` and `retry_after`.
2. Require `Content-Type: application/json` (415 otherwise).
3. Enforce body size limit (`EDGE_MAX_BODY_BYTES`, default 65536) using
   `Content-Length` when present and a bounded stream read otherwise; 413 on
   excess.
4. Strict JSON validation: body must be an object with only `numbers`, an array
   of 1..=100 strings; numbers are normalized/deduped with the same rules as the
   Rust origin (Persian/Arabic digits, separators, `00`/`+`, 7..=15 digits).
   Invalid input returns 400 without echoing values.
5. Forward canonical `{"numbers":[...]}` to `${ORIGIN}/v1/lookup` with
   `POST`, `Content-Type: application/json`, `Accept: application/json`,
   `X-Request-ID`, and `X-Forwarded-For` (client address when known). Client
   `Authorization`, `Cookie`, and other headers are not forwarded. Redirects are
   not followed.
6. Response status is preserved; `Cache-Control: no-store` is forced on the
   response and `caches.default` is never used (POST is never cached).
   Origin network failures return 502 `origin_unavailable`.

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
| `ORIGIN` | empty | Origin base URL for lookup proxy; empty disables proxy |
| `EDGE_LOOKUP_RATE_CAPACITY` | `60` | Lookup token capacity per client hash |
| `EDGE_LOOKUP_RATE_REFILL_PER_SEC` | `1` | Refill rate per second |
| `EDGE_RATE_MAX_KEYS` | `10000` | Max distinct client hashes tracked |
| `EDGE_MAX_BODY_BYTES` | `65536` | Max lookup request body bytes |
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

Tests use mocked R2/KV bindings and mocked `fetch`, and cover:

- `/health` JSON and safe metadata-only logs;
- snapshot serving via R2, KV, and env fallback; ETag/304, cache-control,
  immutable versioned route, missing source/key, wrong method, custom prefix;
- lookup validation: JSON/schema errors, 1..=100 limit, normalization/dedupe,
  wrong content type, streaming and Content-Length body limits, no origin call
  on invalid input, no raw input echoed;
- origin header hygiene (no Authorization/Cookie forwarding), canonical body,
  origin response caching forced to `no-store`, origin unavailable 502,
  unconfigured 503;
- per-hashed-client rate limiting and retry headers;
- logs never contain raw numbers, IPs, tokens, or request bodies;
- token bucket refill/isolation/bounded map.

## Limitations / discussion points

- **Not deployed; requires discussion.** No deploy script, no custom domain, no
  production secrets.
- **Per-isolate rate limiting**: Cloudflare runs many isolates across PoPs.
  Limits are not global; use a Durable Object/Rate Limiting binding or WAF rules
  if global limits are required. The in-memory map is bounded per isolate.
- **IP header trust**: `CF-Connecting-IP` is set by Cloudflare in production;
  local/XFF fallback is for dev. Origin must be configured with
  `EZCALL_GUARD_TRUST_PROXY=1` to rate limit per `X-Forwarded-For` supplied by
  the worker, and origin should only accept traffic from the edge/private
  network.
- **No signature verification at the edge**: snapshots are served raw; cached
  bytes are only as trustworthy as the R2/KV bucket write access. Consider
  verifying the signature or checking the manifest checksum when snapshots are
  published.
- **Hashing IPs is pseudonymization, not anonymity**: SHA-256 of an IP without a
  secret salt is brute-forceable for small IPv4 spaces, though hashes are only
  held in memory for rate limiting and never logged.
- **Origin response streaming**: lookup responses are streamed through without a
  response size cap; origin is trusted to be well-behaved. No retry/circuit
  breaker. Timeout relies on platform fetch defaults.
- **Snapshot caching**: ETag enables conditional requests/CDN caching, but the
  worker does not use the Cache API or Cache Rules; latest snapshots are read
  from R2/KV on each request. Hashing the body for ETag costs CPU proportional to
  snapshot size.
- **Local env fallback is dev-only**: snapshot bytes in env vars are size-limited
  by platform var limits and not suitable for production snapshots.
- **No CORS, auth, or TLS termination considerations beyond the platform**: add
  explicit policy after discussion; lookup/report stay unauthenticated at the
  origin in this draft.
