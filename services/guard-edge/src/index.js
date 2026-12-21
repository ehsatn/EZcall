// EZcall Guard edge worker (draft; not deployed).
//
// - GET  /health
// - GET  /v1/snapshot/latest        signed manifest JSON from R2/KV or env fallback
// - GET  /v1/snapshot/latest.bin    signed snapshot binary
// - GET  /v1/snapshot/<n>.bin       immutable versioned snapshot (if stored)
// - POST /v1/lookup                 strictly validated, rate-limited proxy to ORIGIN
//
// Privacy: request bodies, phone numbers, notes, raw IPs and raw paths are
// never logged. Client addresses are hashed before entering rate-limit state.
// No secrets are stored in this worker; admin/signing keys live on the origin.

const DEFAULTS = {
  prefix: 'guard/snapshot/',
  lookupCapacity: 60,
  lookupRefillPerSec: 1,
  snapshotCapacity: 120,
  snapshotRefillPerSec: 5,
  healthCapacity: 120,
  healthRefillPerSec: 2,
  rateMaxKeys: 10000,
  maxBodyBytes: 65536,
  maxNumbers: 100,
  originTimeoutMs: 8000,
};

// Even with zero configured refill, allow one token per hour per key so a
// client cannot be permanently locked out until isolate restart.
const MIN_REFILL_PER_SEC = 1 / 3600;
const MAX_RETRY_AFTER_SECONDS = 86400;
const enc = new TextEncoder();
const limiterRegistry = new Map();
let snapshotMetaCache = new WeakMap();

function configNumber(env, key, fallback, { min = 0, integer = false } = {}) {
  const raw = env?.[key];
  if (raw === undefined || raw === null || raw === '') return fallback;
  const value = Number(raw);
  if (!Number.isFinite(value) || value < min) return fallback;
  return integer ? Math.floor(value) : value;
}

export function createTokenBucket({
  capacity,
  refillPerSec,
  maxKeys,
  now = () => Date.now() / 1000,
}) {
  const rawCapacity = Number(capacity);
  const cap = Number.isFinite(rawCapacity) && rawCapacity > 0 ? Math.max(1, rawCapacity) : 1;
  const rawRefill = Number(refillPerSec);
  const refill = Number.isFinite(rawRefill) ? Math.max(rawRefill, MIN_REFILL_PER_SEC) : MIN_REFILL_PER_SEC;
  const rawMaxKeys = Math.floor(Number(maxKeys));
  const limitKeys = Number.isFinite(rawMaxKeys) && rawMaxKeys >= 1 ? rawMaxKeys : 1;
  // JS Map preserves insertion order, so deleting the first key is O(1).
  const buckets = new Map();
  return {
    take(key) {
      const t = now();
      if (!buckets.has(key)) {
        while (buckets.size >= limitKeys) {
          const oldest = buckets.keys().next().value;
          if (oldest === undefined) break;
          buckets.delete(oldest);
        }
        buckets.set(key, { tokens: cap, last: t });
      }
      const bucket = buckets.get(key);
      const elapsed = Math.max(0, t - bucket.last);
      bucket.tokens = Math.min(cap, bucket.tokens + elapsed * refill);
      bucket.last = t;
      if (bucket.tokens >= 1) {
        bucket.tokens -= 1;
        return { allowed: true, retryAfter: 0 };
      }
      const wait = Math.max(0.001, (1 - bucket.tokens) / refill);
      return { allowed: false, retryAfter: wait };
    },
    get size() {
      return buckets.size;
    },
  };
}

function getLimiter(env, name, capacityKey, capacityDefault, refillKey, refillDefault) {
  const capacity = configNumber(env, capacityKey, capacityDefault, { min: 1 });
  const refillPerSec = configNumber(env, refillKey, refillDefault, { min: 0 });
  const maxKeys = configNumber(env, 'EDGE_RATE_MAX_KEYS', DEFAULTS.rateMaxKeys, {
    min: 1,
    integer: true,
  });
  const key = `${name}:${capacity}:${refillPerSec}:${maxKeys}`;
  let limiter = limiterRegistry.get(key);
  if (!limiter) {
    limiter = createTokenBucket({ capacity, refillPerSec, maxKeys });
    limiterRegistry.set(key, limiter);
  }
  return limiter;
}

function getLookupLimiter(env) {
  return getLimiter(
    env,
    'lookup',
    'EDGE_LOOKUP_RATE_CAPACITY',
    DEFAULTS.lookupCapacity,
    'EDGE_LOOKUP_RATE_REFILL_PER_SEC',
    DEFAULTS.lookupRefillPerSec,
  );
}

function getSnapshotLimiter(env) {
  return getLimiter(
    env,
    'snapshot',
    'EDGE_SNAPSHOT_RATE_CAPACITY',
    DEFAULTS.snapshotCapacity,
    'EDGE_SNAPSHOT_RATE_REFILL_PER_SEC',
    DEFAULTS.snapshotRefillPerSec,
  );
}

function getHealthLimiter(env) {
  return getLimiter(
    env,
    'health',
    'EDGE_HEALTH_RATE_CAPACITY',
    DEFAULTS.healthCapacity,
    'EDGE_HEALTH_RATE_REFILL_PER_SEC',
    DEFAULTS.healthRefillPerSec,
  );
}

export function resetLimitersForTests() {
  limiterRegistry.clear();
}

export function resetSnapshotCachesForTests() {
  snapshotMetaCache = new WeakMap();
}

const ASCII_TRIM = /^[\t\n\v\f\r ]+|[\t\n\v\f\r ]+$/g;

export function normalizeNumber(input) {
  if (typeof input !== 'string') return null;
  const trimmed = input.replace(ASCII_TRIM, '');
  // Match the Rust origin: 64 UTF-8 bytes, not UTF-16 code units.
  if (!trimmed || enc.encode(trimmed).length > 64) return null;
  let hadPlus = false;
  let leading = true;
  const digits = [];
  for (const ch of trimmed) {
    const code = ch.codePointAt(0);
    if (leading && ch === '+' && !hadPlus) {
      hadPlus = true;
      leading = false;
      continue;
    }
    if (ch === ' ' || ch === '-' || ch === '(' || ch === ')' || ch === '.') {
      if (leading) return null;
      continue;
    }
    leading = false;
    let ascii = null;
    if (code >= 48 && code <= 57) ascii = String.fromCharCode(code);
    else if (code >= 0x06f0 && code <= 0x06f9) ascii = String.fromCharCode(48 + code - 0x06f0);
    else if (code >= 0x0660 && code <= 0x0669) ascii = String.fromCharCode(48 + code - 0x0660);
    if (ascii === null) return null;
    digits.push(ascii);
  }
  let out = digits.join('');
  if (!hadPlus && out.startsWith('00')) out = out.slice(2);
  if (out.length < 7 || out.length > 15) return null;
  if (out.startsWith('0')) return null;
  if (!/^[0-9]+$/.test(out)) return null;
  return `+${out}`;
}

function toHex(bytes) {
  let out = '';
  for (const b of bytes) out += b.toString(16).padStart(2, '0');
  return out;
}

async function sha256Hex(data) {
  const bytes = typeof data === 'string' ? enc.encode(data) : data;
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  return toHex(new Uint8Array(digest));
}

function base64ToBytes(value) {
  const binary = atob(value);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes;
}

function bytesFrom(value) {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string') return enc.encode(value);
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (ArrayBuffer.isView(value)) {
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  }
  return null;
}

function hasSnapshotSource(env) {
  return Boolean(
    env?.SNAPSHOT_R2 ||
      env?.SNAPSHOT_KV ||
      env?.SNAPSHOT_MANIFEST !== undefined ||
      env?.SNAPSHOT_BIN_BASE64 !== undefined,
  );
}

function snapshotPrefix(env) {
  return typeof env?.SNAPSHOT_PREFIX === 'string' ? env.SNAPSHOT_PREFIX : DEFAULTS.prefix;
}

async function readSnapshotObject(env, name) {
  const key = `${snapshotPrefix(env)}${name}`;
  if (env?.SNAPSHOT_R2) {
    const object = await env.SNAPSHOT_R2.get(key);
    if (!object) return null;
    let bytes;
    if (typeof object.arrayBuffer === 'function') {
      bytes = new Uint8Array(await object.arrayBuffer());
    } else {
      bytes = bytesFrom(object);
    }
    if (!bytes) return null;
    let sourceEtag = null;
    if (typeof object.etag === 'string') sourceEtag = object.etag;
    else if (typeof object.httpEtag === 'string') sourceEtag = object.httpEtag;
    return { bytes, sourceEtag };
  }
  if (env?.SNAPSHOT_KV) {
    const value = await env.SNAPSHOT_KV.get(key, 'arrayBuffer');
    const bytes = bytesFrom(value);
    // KV has no object ETag here, so the worker must hash every response.
    return bytes ? { bytes, sourceEtag: null } : null;
  }
  // Local development fallback without any binding.
  if (name === 'latest.json' && typeof env?.SNAPSHOT_MANIFEST === 'string') {
    return { bytes: enc.encode(env.SNAPSHOT_MANIFEST), sourceEtag: null };
  }
  if (name === 'latest.bin' && typeof env?.SNAPSHOT_BIN_BASE64 === 'string') {
    return { bytes: base64ToBytes(env.SNAPSHOT_BIN_BASE64), sourceEtag: null };
  }
  return null;
}

function envMetaCache(env) {
  if (!env || typeof env !== 'object') return null;
  let map = snapshotMetaCache.get(env);
  if (!map) {
    map = new Map();
    snapshotMetaCache.set(env, map);
  }
  return map;
}

function etagMatches(ifNoneMatch, etag) {
  if (!ifNoneMatch) return false;
  return ifNoneMatch.split(',').some((part) => {
    const p = part.trim();
    return p === '*' || p.replace(/^W\//, '') === etag;
  });
}

function baseHeaders(requestId, extra = {}) {
  return {
    'x-content-type-options': 'nosniff',
    'x-request-id': requestId,
    ...extra,
  };
}

function jsonResponse(data, status, requestId, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: baseHeaders(requestId, {
      'content-type': 'application/json; charset=utf-8',
      'cache-control': 'no-store',
      ...extraHeaders,
    }),
  });
}

function errorResponse(status, code, message, requestId, extraHeaders = {}) {
  return jsonResponse({ error: code, message }, status, requestId, extraHeaders);
}

function normalizeIpv4(raw) {
  if (typeof raw !== 'string' || !raw) return null;
  const parts = raw.split('.');
  if (parts.length !== 4) return null;
  const nums = [];
  for (const part of parts) {
    if (!/^(0|[1-9][0-9]{0,2})$/.test(part)) return null;
    const n = Number(part);
    if (n > 255) return null;
    nums.push(n);
  }
  return nums.join('.');
}

function normalizeIpv6(raw) {
  if (typeof raw !== 'string' || !raw || !raw.includes(':')) return null;
  if (raw.includes('%')) return null;
  let text = raw.toLowerCase();
  const lastColon = text.lastIndexOf(':');
  if (lastColon === -1) return null;
  const tail = text.slice(lastColon + 1);
  if (tail.includes('.')) {
    const v4 = normalizeIpv4(tail);
    if (!v4) return null;
    const octets = v4.split('.').map(Number);
    const hi = (octets[0] << 8) | octets[1];
    const lo = (octets[2] << 8) | octets[3];
    text = `${text.slice(0, lastColon + 1)}${hi.toString(16)}:${lo.toString(16)}`;
  }
  const parseGroups = (segment) => {
    if (segment === '') return [];
    const groups = segment.split(':');
    if (groups.some((g) => !/^[0-9a-f]{1,4}$/.test(g))) return null;
    return groups;
  };
  const halves = text.split('::');
  if (halves.length > 2) return null;
  let groups;
  if (halves.length === 2) {
    const left = parseGroups(halves[0]);
    const right = parseGroups(halves[1]);
    if (!left || !right) return null;
    const total = left.length + right.length;
    if (total > 7) return null;
    groups = [...left, ...Array(8 - total).fill('0'), ...right];
  } else {
    const parsed = parseGroups(text);
    if (!parsed || parsed.length !== 8) return null;
    groups = parsed;
  }
  const nums = groups.map((g) => parseInt(g, 16));
  let bestStart = -1;
  let bestLen = 0;
  for (let i = 0; i < nums.length; ) {
    if (nums[i] !== 0) {
      i += 1;
      continue;
    }
    let j = i;
    while (j < nums.length && nums[j] === 0) j += 1;
    if (j - i > bestLen) {
      bestStart = i;
      bestLen = j - i;
    }
    i = j;
  }
  const hex = nums.map((n) => n.toString(16));
  if (bestLen >= 2) {
    const left = hex.slice(0, bestStart).join(':');
    const right = hex.slice(bestStart + bestLen).join(':');
    if (left && right) return `${left}::${right}`;
    if (left) return `${left}::`;
    if (right) return `::${right}`;
    return '::';
  }
  return hex.join(':');
}

export function normalizeClientIp(value) {
  if (typeof value !== 'string') return null;
  const raw = value.trim();
  if (!raw) return null;
  return normalizeIpv4(raw) || normalizeIpv6(raw);
}

function isCloudflareEdgeContext(request) {
  return Boolean(
    request && typeof request === 'object' && request.cf && typeof request.cf === 'object',
  );
}

function trustClientIpHeadersLocally(env) {
  const raw = env?.EDGE_TRUST_CLIENT_IP_HEADERS;
  if (raw === true || raw === 1) return true;
  return ['1', 'true', 'TRUE', 'yes'].includes(String(raw ?? '').trim());
}

function clientIp(request, env) {
  // CF-Connecting-IP is trusted only when the request has Cloudflare edge
  // context (request.cf) or an explicit local/dev opt-in is enabled. Outside
  // that context all forwarding headers are ignored (fail closed to 'unknown').
  const edgeContext = isCloudflareEdgeContext(request);
  const localOptIn = trustClientIpHeadersLocally(env);
  if (!edgeContext && !localOptIn) return 'unknown';
  const cf = normalizeClientIp(request.headers.get('cf-connecting-ip'));
  if (cf) return cf;
  // X-Forwarded-For is only a fallback for explicit local/dev opt-in; in
  // production edge context Cloudflare provides CF-Connecting-IP and XFF is
  // not trusted as a substitute.
  if (localOptIn) {
    const xff = request.headers.get('x-forwarded-for');
    if (xff) {
      for (const part of xff.split(',')) {
        const ip = normalizeClientIp(part);
        if (ip) return ip;
      }
    }
  }
  return 'unknown';
}

function parseOriginUrl(raw) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  if (trimmed.includes('?') || trimmed.includes('#')) return null;
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') return null;
  if (parsed.username || parsed.password) return null;
  if (parsed.search || parsed.hash) return null;
  // Only scheme + host[:port] with an optional trailing slash is accepted.
  if (parsed.pathname !== '/' && parsed.pathname !== '') return null;
  if (!parsed.hostname) return null;
  return `${parsed.protocol}//${parsed.host}`;
}

function safeRetryAfter(value) {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  if (!/^[0-9]{1,9}$/.test(trimmed)) return null;
  const seconds = Number(trimmed);
  if (!Number.isSafeInteger(seconds) || seconds < 0) return null;
  return String(Math.min(seconds, MAX_RETRY_AFTER_SECONDS));
}

async function checkRateLimit(request, env, limiter, bucketName, requestId) {
  const key = await sha256Hex(`edge:${bucketName}:${clientIp(request, env)}`);
  const limit = limiter.take(key);
  if (limit.allowed) return null;
  const retryAfter = Math.max(1, Math.ceil(limit.retryAfter));
  return jsonResponse(
    { error: 'rate_limited', message: 'too many requests, retry later', retry_after: retryAfter },
    429,
    requestId,
    { 'retry-after': String(retryAfter) },
  );
}

async function readBodyLimited(request, maxBytes) {
  const contentLength = request.headers.get('content-length');
  if (contentLength !== null) {
    const n = Number(contentLength);
    if (!Number.isFinite(n) || n < 0) return { error: 'invalid_content_length' };
    if (n > maxBytes) return { tooLarge: true };
  }
  if (!request.body) return { bytes: new Uint8Array(0) };
  if (typeof request.body.getReader !== 'function') {
    const buffer = await request.arrayBuffer();
    if (buffer.byteLength > maxBytes) return { tooLarge: true };
    return { bytes: new Uint8Array(buffer) };
  }
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        try {
          await reader.cancel();
        } catch {
          // ignore cancel failures
        }
        return { tooLarge: true };
      }
      chunks.push(value);
    }
  } finally {
    try {
      reader.releaseLock?.();
    } catch {
      // ignore
    }
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return { bytes };
}

function validateLookupPayload(text) {
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    return { error: 'invalid_json' };
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    return { error: 'invalid_request' };
  }
  const keys = Object.keys(parsed);
  if (keys.length !== 1 || keys[0] !== 'numbers') {
    return { error: 'invalid_request' };
  }
  if (!Array.isArray(parsed.numbers)) return { error: 'invalid_request' };
  if (parsed.numbers.length < 1 || parsed.numbers.length > DEFAULTS.maxNumbers) {
    return { error: 'invalid_request' };
  }
  const seen = new Set();
  const numbers = [];
  for (let i = 0; i < parsed.numbers.length; i++) {
    const normalized = normalizeNumber(parsed.numbers[i]);
    if (!normalized) {
      return { error: 'invalid_number', index: i };
    }
    if (!seen.has(normalized)) {
      seen.add(normalized);
      numbers.push(normalized);
    }
  }
  return { numbers };
}

function safeRouteLabel(pathname) {
  if (pathname === '/health') return '/health';
  if (pathname === '/v1/snapshot/latest') return '/v1/snapshot/latest';
  if (pathname === '/v1/snapshot/latest.bin') return '/v1/snapshot/latest.bin';
  if (/^\/v1\/snapshot\/[0-9]{1,20}\.bin$/.test(pathname)) {
    return '/v1/snapshot/versioned.bin';
  }
  if (pathname === '/v1/lookup') return '/v1/lookup';
  return '/other';
}

function safeMethodLabel(method) {
  return ['GET', 'HEAD', 'POST', 'OPTIONS'].includes(method) ? method : 'OTHER';
}

function logSafe(entry) {
  // Fixed metadata fields only; never bodies, query strings, raw paths, or raw IPs.
  console.log(JSON.stringify(entry));
}

function methodNotAllowed(requestId, allow) {
  return errorResponse(405, 'method_not_allowed', 'method not allowed for this route', requestId, {
    allow,
  });
}

function defaultCache() {
  try {
    return typeof caches !== 'undefined' ? caches.default : null;
  } catch {
    return null;
  }
}

async function cachedImmutableHit(cache, request, requestId) {
  if (!cache) return null;
  try {
    const hit = await cache.match(request);
    if (!hit) return null;
    const etag = hit.headers.get('etag');
    const cacheControl = hit.headers.get('cache-control') || 'public, max-age=31536000, immutable';
    if (etag && etagMatches(request.headers.get('if-none-match'), etag)) {
      return new Response(null, {
        status: 304,
        headers: baseHeaders(requestId, { etag, 'cache-control': cacheControl }),
      });
    }
    const contentType = hit.headers.get('content-type') || 'application/octet-stream';
    const headers = baseHeaders(requestId, {
      'content-type': contentType,
      'cache-control': cacheControl,
    });
    if (etag) headers.etag = etag;
    const length = hit.headers.get('content-length');
    if (length) headers['content-length'] = length;
    return new Response(hit.body, { status: hit.status, headers });
  } catch {
    return null;
  }
}

async function handleHealth(request, env, requestId) {
  if (request.method !== 'GET') return methodNotAllowed(requestId, 'GET');
  const limited = await checkRateLimit(
    request,
    env,
    getHealthLimiter(env),
    'health',
    requestId,
  );
  if (limited) return limited;
  return jsonResponse({ ok: true }, 200, requestId);
}

async function handleSnapshot(request, env, ctx, requestId, name, { immutable = false } = {}) {
  if (request.method !== 'GET') return methodNotAllowed(requestId, 'GET');
  if (!hasSnapshotSource(env)) {
    return errorResponse(
      503,
      'snapshot_unavailable',
      'no snapshot binding or local fallback is configured',
      requestId,
    );
  }
  const limited = await checkRateLimit(
    request,
    env,
    getSnapshotLimiter(env),
    'snapshot',
    requestId,
  );
  if (limited) return limited;

  // Immutable versioned snapshots can be served from the Cache API without
  // touching R2/KV or hashing the body at all.
  const cache = immutable ? defaultCache() : null;
  if (cache) {
    const hit = await cachedImmutableHit(cache, request, requestId);
    if (hit) return hit;
  }

  const object = await readSnapshotObject(env, name);
  if (!object) return errorResponse(404, 'not_found', 'snapshot not found', requestId);
  const { bytes, sourceEtag } = object;
  const metaKey = `${snapshotPrefix(env)}${name}`;
  const meta = envMetaCache(env);
  let checksum = null;
  if (sourceEtag && meta) {
    const cached = meta.get(metaKey);
    if (cached && cached.sourceEtag === sourceEtag) checksum = cached.checksum;
  }
  if (!checksum) {
    checksum = await sha256Hex(bytes);
    if (sourceEtag && meta) meta.set(metaKey, { sourceEtag, checksum });
  }
  const etag = `"${checksum}"`;
  const cacheControl = immutable
    ? 'public, max-age=31536000, immutable'
    : name.endsWith('.json')
      ? 'public, max-age=30, must-revalidate'
      : 'public, max-age=60, must-revalidate';
  if (etagMatches(request.headers.get('if-none-match'), etag)) {
    return new Response(null, {
      status: 304,
      headers: baseHeaders(requestId, { etag, 'cache-control': cacheControl }),
    });
  }
  const response = new Response(bytes, {
    status: 200,
    headers: baseHeaders(requestId, {
      'content-type': name.endsWith('.json')
        ? 'application/json; charset=utf-8'
        : 'application/octet-stream',
      'cache-control': cacheControl,
      etag,
      'content-length': String(bytes.byteLength),
    }),
  });
  if (immutable && cache) {
    const put = cache.put(request, response.clone()).catch(() => {});
    if (ctx && typeof ctx.waitUntil === 'function') ctx.waitUntil(put);
    else void put;
  }
  return response;
}

async function handleLookup(request, env, requestId) {
  if (request.method !== 'POST') return methodNotAllowed(requestId, 'POST');
  const originBase = parseOriginUrl(env?.ORIGIN);
  if (!originBase) {
    return errorResponse(503, 'origin_not_configured', 'lookup proxy is not configured', requestId);
  }

  const limited = await checkRateLimit(
    request,
    env,
    getLookupLimiter(env),
    'lookup',
    requestId,
  );
  if (limited) return limited;

  const contentType = (request.headers.get('content-type') || '').toLowerCase();
  if (contentType.split(';', 1)[0].trim() !== 'application/json') {
    return errorResponse(
      415,
      'unsupported_media_type',
      'Content-Type must be application/json',
      requestId,
    );
  }
  const maxBodyBytes = configNumber(env, 'EDGE_MAX_BODY_BYTES', DEFAULTS.maxBodyBytes, { min: 1 });
  const body = await readBodyLimited(request, maxBodyBytes);
  if (body.error) return errorResponse(400, 'invalid_request', 'invalid request body', requestId);
  if (body.tooLarge) {
    return errorResponse(413, 'payload_too_large', 'request body exceeds the allowed size', requestId);
  }
  let text;
  try {
    text = new TextDecoder().decode(body.bytes);
  } catch {
    return errorResponse(400, 'invalid_json', 'request body must be valid JSON', requestId);
  }
  const validation = validateLookupPayload(text);
  if (validation.error === 'invalid_json') {
    return errorResponse(400, 'invalid_json', 'request body must be valid JSON', requestId);
  }
  if (validation.error === 'invalid_request') {
    return errorResponse(
      400,
      'invalid_request',
      'body must be {"numbers":[...]} with 1-100 numbers and no extra fields',
      requestId,
    );
  }
  if (validation.error === 'invalid_number') {
    return errorResponse(
      400,
      'invalid_number',
      `numbers[${validation.index}] is not a valid phone number`,
      requestId,
    );
  }

  const ip = clientIp(request, env);
  const target = `${originBase}/v1/lookup`;
  const headers = {
    'content-type': 'application/json',
    accept: 'application/json',
    'x-request-id': requestId,
  };
  if (ip !== 'unknown') headers['x-forwarded-for'] = ip;
  const timeoutMs = configNumber(env, 'EDGE_ORIGIN_TIMEOUT_MS', DEFAULTS.originTimeoutMs, {
    min: 1,
    integer: true,
  });
  const signal =
    typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function'
      ? AbortSignal.timeout(timeoutMs)
      : undefined;
  let originResponse;
  try {
    originResponse = await fetch(target, {
      method: 'POST',
      headers,
      body: JSON.stringify({ numbers: validation.numbers }),
      redirect: 'manual',
      ...(signal ? { signal } : {}),
    });
  } catch {
    return errorResponse(502, 'origin_unavailable', 'lookup origin is unavailable', requestId);
  }
  const status = originResponse && typeof originResponse.status === 'number' ? originResponse.status : 0;
  const opaque = !originResponse || originResponse.type === 'opaque';
  // Never follow/forward redirects automatically and never pass opaque/status-0 responses.
  if (
    opaque ||
    !status ||
    status < 200 ||
    (status >= 300 && status < 400 && status !== 304) ||
    status >= 600
  ) {
    return errorResponse(502, 'origin_unavailable', 'lookup origin is unavailable', requestId);
  }
  const responseHeaders = baseHeaders(requestId, {
    'cache-control': 'no-store',
  });
  if (status === 429 || status >= 500) {
    const retryAfter = safeRetryAfter(originResponse.headers.get('retry-after'));
    if (retryAfter !== null) responseHeaders['retry-after'] = retryAfter;
  }
  if (status !== 204 && status !== 304) {
    responseHeaders['content-type'] =
      originResponse.headers.get('content-type') || 'application/json; charset=utf-8';
  }
  if (status === 204 || status === 304) {
    return new Response(null, { status, headers: responseHeaders });
  }
  return new Response(originResponse.body, { status, headers: responseHeaders });
}

async function dispatch(request, env, ctx, requestId) {
  const url = new URL(request.url);
  const path = url.pathname;
  if (path === '/health') return handleHealth(request, env, requestId);
  if (path === '/v1/lookup') return handleLookup(request, env, requestId);
  if (path === '/v1/snapshot/latest') {
    return handleSnapshot(request, env, ctx, requestId, 'latest.json');
  }
  if (path === '/v1/snapshot/latest.bin') {
    return handleSnapshot(request, env, ctx, requestId, 'latest.bin');
  }
  const versioned = /^\/v1\/snapshot\/([0-9]{1,20})\.bin$/.exec(path);
  if (versioned) {
    return handleSnapshot(request, env, ctx, requestId, `${versioned[1]}.bin`, {
      immutable: true,
    });
  }
  return errorResponse(404, 'not_found', 'route not found', requestId);
}

export default {
  async fetch(request, env, ctx) {
    const requestId =
      typeof crypto.randomUUID === 'function'
        ? crypto.randomUUID()
        : `${Date.now().toString(16)}-${Math.random().toString(16).slice(2)}`;
    const started = Date.now();
    const url = new URL(request.url);
    const route = safeRouteLabel(url.pathname);
    let response;
    try {
      response = await dispatch(request, env, ctx, requestId);
    } catch {
      // Never log the underlying error details: they may echo request data.
      logSafe({
        event: 'error',
        request_id: requestId,
        route,
        method: safeMethodLabel(request.method),
      });
      response = errorResponse(500, 'internal_error', 'the request could not be completed', requestId);
    }
    logSafe({
      event: 'request',
      request_id: requestId,
      method: safeMethodLabel(request.method),
      route,
      status: response.status,
      duration_ms: Math.round((Date.now() - started) * 100) / 100,
    });
    return response;
  },
};
