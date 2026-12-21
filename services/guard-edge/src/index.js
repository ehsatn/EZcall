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
  rateMaxKeys: 10000,
  maxBodyBytes: 65536,
  maxNumbers: 100,
};

const limiterRegistry = new Map();

function configNumber(env, key, fallback, { min = 0, integer = false } = {}) {
  const raw = env?.[key];
  if (raw === undefined || raw === null || raw === '') return fallback;
  const value = Number(raw);
  if (!Number.isFinite(value) || value < min) return fallback;
  return integer ? Math.floor(value) : value;
}

export function createTokenBucket({ capacity, refillPerSec, maxKeys, now = () => Date.now() / 1000 }) {
  const cap = Math.max(1, Number(capacity) || 1);
  const refill = Math.max(0, Number(refillPerSec) || 0);
  const limitKeys = Math.max(1, Math.floor(Number(maxKeys) || 1));
  const buckets = new Map();
  return {
    take(key) {
      const t = now();
      if (!buckets.has(key) && buckets.size >= limitKeys) {
        for (const [k, b] of buckets) {
          const refilled = Math.min(cap, b.tokens + Math.max(0, t - b.last) * refill);
          if (refilled >= cap - 1e-9) buckets.delete(k);
        }
        if (buckets.size >= limitKeys) return { allowed: false, retryAfter: 1 };
      }
      let bucket = buckets.get(key);
      if (!bucket) {
        bucket = { tokens: cap, last: t };
        buckets.set(key, bucket);
      }
      const elapsed = Math.max(0, t - bucket.last);
      bucket.tokens = Math.min(cap, bucket.tokens + elapsed * refill);
      bucket.last = t;
      if (bucket.tokens >= 1) {
        bucket.tokens -= 1;
        return { allowed: true, retryAfter: 0 };
      }
      const wait = refill > 0 ? Math.max(0.001, (1 - bucket.tokens) / refill) : 3600;
      return { allowed: false, retryAfter: wait };
    },
    get size() {
      return buckets.size;
    },
  };
}

function getLookupLimiter(env) {
  const capacity = configNumber(env, 'EDGE_LOOKUP_RATE_CAPACITY', DEFAULTS.lookupCapacity, { min: 1 });
  const refillPerSec = configNumber(env, 'EDGE_LOOKUP_RATE_REFILL_PER_SEC', DEFAULTS.lookupRefillPerSec, { min: 0 });
  const maxKeys = configNumber(env, 'EDGE_RATE_MAX_KEYS', DEFAULTS.rateMaxKeys, { min: 1, integer: true });
  const key = `${capacity}:${refillPerSec}:${maxKeys}`;
  let limiter = limiterRegistry.get(key);
  if (!limiter) {
    limiter = createTokenBucket({ capacity, refillPerSec, maxKeys });
    limiterRegistry.set(key, limiter);
  }
  return limiter;
}

export function resetLimitersForTests() {
  limiterRegistry.clear();
}

export function normalizeNumber(input) {
  if (typeof input !== 'string') return null;
  const trimmed = input.trim();
  if (!trimmed || trimmed.length > 64) return null;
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
  const bytes = typeof data === 'string' ? new TextEncoder().encode(data) : data;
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
  if (typeof value === 'string') return new TextEncoder().encode(value);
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

async function readSnapshotBytes(env, name) {
  const prefix = typeof env?.SNAPSHOT_PREFIX === 'string' ? env.SNAPSHOT_PREFIX : DEFAULTS.prefix;
  const key = `${prefix}${name}`;
  if (env?.SNAPSHOT_R2) {
    const object = await env.SNAPSHOT_R2.get(key);
    if (!object) return null;
    if (typeof object.arrayBuffer === 'function') {
      return new Uint8Array(await object.arrayBuffer());
    }
    return bytesFrom(object);
  }
  if (env?.SNAPSHOT_KV) {
    const value = await env.SNAPSHOT_KV.get(key, 'arrayBuffer');
    return bytesFrom(value);
  }
  // Local development fallback without any binding.
  if (name === 'latest.json' && typeof env?.SNAPSHOT_MANIFEST === 'string') {
    return new TextEncoder().encode(env.SNAPSHOT_MANIFEST);
  }
  if (name === 'latest.bin' && typeof env?.SNAPSHOT_BIN_BASE64 === 'string') {
    return base64ToBytes(env.SNAPSHOT_BIN_BASE64);
  }
  return null;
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

function clientIp(request) {
  const cf = (request.headers.get('cf-connecting-ip') || '').trim();
  if (cf) return cf;
  const xff = (request.headers.get('x-forwarded-for') || '').trim();
  if (xff) {
    const first = xff.split(',')[0].trim();
    if (first) return first;
  }
  return 'unknown';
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
  if (/^\/v1\/snapshot\/[0-9]{1,19}\.bin$/.test(pathname)) {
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

async function handleHealth(request, requestId) {
  if (request.method !== 'GET') return methodNotAllowed(requestId, 'GET');
  return jsonResponse({ ok: true }, 200, requestId);
}

async function handleSnapshot(request, env, requestId, name, { immutable = false } = {}) {
  if (request.method !== 'GET') return methodNotAllowed(requestId, 'GET');
  if (!hasSnapshotSource(env)) {
    return errorResponse(
      503,
      'snapshot_unavailable',
      'no snapshot binding or local fallback is configured',
      requestId,
    );
  }
  const bytes = await readSnapshotBytes(env, name);
  if (!bytes) return errorResponse(404, 'not_found', 'snapshot not found', requestId);
  const checksum = await sha256Hex(bytes);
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
  return new Response(bytes, {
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
}

async function handleLookup(request, env, requestId) {
  if (request.method !== 'POST') return methodNotAllowed(requestId, 'POST');
  const originRaw = typeof env?.ORIGIN === 'string' ? env.ORIGIN.trim() : '';
  if (!originRaw) {
    return errorResponse(503, 'origin_not_configured', 'lookup proxy is not configured', requestId);
  }
  let originUrl;
  try {
    const parsed = new URL(originRaw);
    if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') throw new Error('bad scheme');
    originUrl = parsed;
  } catch {
    return errorResponse(503, 'origin_not_configured', 'lookup proxy is not configured', requestId);
  }

  const ip = clientIp(request);
  const key = await sha256Hex(`edge:${ip}`);
  const limit = getLookupLimiter(env).take(key);
  if (!limit.allowed) {
    const retryAfter = Math.max(1, Math.ceil(limit.retryAfter));
    return jsonResponse(
      { error: 'rate_limited', message: 'too many requests, retry later', retry_after: retryAfter },
      429,
      requestId,
      { 'retry-after': String(retryAfter) },
    );
  }

  const contentType = (request.headers.get('content-type') || '').toLowerCase();
  if (!contentType.startsWith('application/json')) {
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

  const target = `${originUrl.toString().replace(/\/+$/, '')}/v1/lookup`;
  const headers = {
    'content-type': 'application/json',
    accept: 'application/json',
    'x-request-id': requestId,
  };
  if (ip !== 'unknown') headers['x-forwarded-for'] = ip;
  let originResponse;
  try {
    originResponse = await fetch(target, {
      method: 'POST',
      headers,
      body: JSON.stringify({ numbers: validation.numbers }),
      redirect: 'manual',
    });
  } catch {
    return errorResponse(502, 'origin_unavailable', 'lookup origin is unavailable', requestId);
  }
  const responseHeaders = baseHeaders(requestId, {
    'cache-control': 'no-store',
    'content-type': originResponse.headers.get('content-type') || 'application/json; charset=utf-8',
  });
  return new Response(originResponse.body, {
    status: originResponse.status,
    headers: responseHeaders,
  });
}

async function dispatch(request, env, requestId) {
  const url = new URL(request.url);
  const path = url.pathname;
  if (path === '/health') return handleHealth(request, requestId);
  if (path === '/v1/lookup') return handleLookup(request, env, requestId);
  if (path === '/v1/snapshot/latest') {
    return handleSnapshot(request, env, requestId, 'latest.json');
  }
  if (path === '/v1/snapshot/latest.bin') {
    return handleSnapshot(request, env, requestId, 'latest.bin');
  }
  const versioned = /^\/v1\/snapshot\/([0-9]{1,19})\.bin$/.exec(path);
  if (versioned) {
    return handleSnapshot(request, env, requestId, `${versioned[1]}.bin`, { immutable: true });
  }
  return errorResponse(404, 'not_found', 'route not found', requestId);
}

export default {
  async fetch(request, env, _ctx) {
    const requestId =
      typeof crypto.randomUUID === 'function'
        ? crypto.randomUUID()
        : `${Date.now().toString(16)}-${Math.random().toString(16).slice(2)}`;
    const started = Date.now();
    const url = new URL(request.url);
    const route = safeRouteLabel(url.pathname);
    let response;
    try {
      response = await dispatch(request, env, requestId);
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
