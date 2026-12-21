import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import worker, {
  createTokenBucket,
  normalizeClientIp,
  normalizeNumber,
  resetLimitersForTests,
  resetSnapshotCachesForTests,
} from '../src/index.js'

const enc = new TextEncoder()
// Explicit local/dev opt-in used by tests that send forwarding headers from
// plain Node Request objects (which have no Cloudflare edge `request.cf`).
const TRUST_LOCAL_IP_HEADERS = '1'
const sha = (value) =>
  createHash('sha256')
    .update(Buffer.from(typeof value === 'string' ? enc.encode(value) : value))
    .digest('hex')

function request(method, path, { body, headers } = {}) {
  const init = { method, headers: headers || {} }
  if (body !== undefined) init.body = body
  return new Request(`https://edge.test${path}`, init)
}

function mockR2(files, { etags = {} } = {}) {
  const reads = { count: 0 }
  const binding = {
    async get(key) {
      reads.count += 1
      if (!(key in files)) return null
      const value = files[key]
      const bytes = typeof value === 'string' ? enc.encode(value) : value
      const object = {
        async arrayBuffer() {
          return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength)
        },
        async text() {
          return new TextDecoder().decode(bytes)
        },
      }
      if (key in etags) object.etag = etags[key]
      return object
    },
    reads,
  }
  return binding
}

function mockKV(files) {
  return {
    async get(key, type) {
      if (!(key in files)) return null
      const value = files[key]
      if (type === 'arrayBuffer') {
        if (typeof value === 'string') return enc.encode(value).buffer
        return value.buffer.slice(value.byteOffset, value.byteOffset + value.byteLength)
      }
      return typeof value === 'string' ? value : new TextDecoder().decode(value)
    },
  }
}

function withMockOrigin(handler) {
  const original = globalThis.fetch
  const calls = []
  globalThis.fetch = async (input, init = {}) => {
    const url = typeof input === 'string' ? input : input.url
    calls.push({ url, init })
    return handler(url, init)
  }
  return {
    calls,
    restore() {
      globalThis.fetch = original
    },
  }
}

async function captureLogs(fn) {
  const lines = []
  const original = console.log
  console.log = (...args) => {
    lines.push(args.map(String).join(' '))
  }
  try {
    const value = await fn()
    return { value, lines }
  } finally {
    console.log = original
  }
}

test('health returns ok json and safe logs', async () => {
  resetLimitersForTests()
  const { value: res, lines } = await captureLogs(() =>
    worker.fetch(request('GET', '/health'), {}, {}),
  )
  assert.equal(res.status, 200)
  assert.deepEqual(await res.json(), { ok: true })
  assert.equal(res.headers.get('cache-control'), 'no-store')
  assert.equal(res.headers.get('x-content-type-options'), 'nosniff')
  assert.ok(res.headers.get('x-request-id'))
  assert.equal(lines.length, 1)
  const log = JSON.parse(lines[0])
  assert.equal(log.event, 'request')
  assert.equal(log.route, '/health')
  assert.equal(log.method, 'GET')
  assert.equal(log.status, 200)
})

test('unknown path with a phone-like segment is not reflected or logged', async () => {
  resetLimitersForTests()
  const { value: res, lines } = await captureLogs(() =>
    worker.fetch(request('GET', '/v1/+989123456789'), {}, {}),
  )
  assert.equal(res.status, 404)
  assert.deepEqual(await res.json(), { error: 'not_found', message: 'route not found' })
  assert.ok(!lines.join('\n').includes('989123456789'))
  assert.equal(JSON.parse(lines[0]).route, '/other')
})

test('snapshot endpoints from R2 have ETag, caching and versioned immutable route', async () => {
  resetLimitersForTests()
  const manifest = JSON.stringify({
    format: 'ezcall-guard-snapshot-v1',
    version: 3,
    checksum: 'abc',
    signature: 'sig',
    public_key: 'pk',
  })
  const bin = enc.encode('EZGSNAP1-binary-snapshot-payload')
  const env = {
    SNAPSHOT_R2: mockR2({
      'guard/snapshot/latest.json': manifest,
      'guard/snapshot/latest.bin': bin,
      'guard/snapshot/3.bin': bin,
    }),
  }

  const manifestRes = await worker.fetch(request('GET', '/v1/snapshot/latest'), env, {})
  assert.equal(manifestRes.status, 200)
  assert.equal(manifestRes.headers.get('content-type'), 'application/json; charset=utf-8')
  assert.equal(manifestRes.headers.get('cache-control'), 'public, max-age=30, must-revalidate')
  const manifestEtag = `"${sha(manifest)}"`
  assert.equal(manifestRes.headers.get('etag'), manifestEtag)
  assert.equal(await manifestRes.text(), manifest)

  const notModified = await worker.fetch(
    request('GET', '/v1/snapshot/latest', { headers: { 'if-none-match': manifestEtag } }),
    env,
    {},
  )
  assert.equal(notModified.status, 304)
  assert.equal(notModified.headers.get('etag'), manifestEtag)
  assert.equal((await notModified.arrayBuffer()).byteLength, 0)

  const binRes = await worker.fetch(request('GET', '/v1/snapshot/latest.bin'), env, {})
  assert.equal(binRes.status, 200)
  assert.equal(binRes.headers.get('content-type'), 'application/octet-stream')
  assert.equal(binRes.headers.get('cache-control'), 'public, max-age=60, must-revalidate')
  const binEtag = `"${sha(bin)}"`
  assert.equal(binRes.headers.get('etag'), binEtag)
  assert.deepEqual(new Uint8Array(await binRes.arrayBuffer()), bin)

  const weakConditional = await worker.fetch(
    request('GET', '/v1/snapshot/latest.bin', { headers: { 'if-none-match': `W/${binEtag}` } }),
    env,
    {},
  )
  assert.equal(weakConditional.status, 304)

  const versioned = await worker.fetch(request('GET', '/v1/snapshot/3.bin'), env, {})
  assert.equal(versioned.status, 200)
  assert.equal(
    versioned.headers.get('cache-control'),
    'public, max-age=31536000, immutable',
  )
  assert.equal(versioned.headers.get('etag'), binEtag)
  assert.deepEqual(new Uint8Array(await versioned.arrayBuffer()), bin)

  const missingVersion = await worker.fetch(request('GET', '/v1/snapshot/4.bin'), env, {})
  assert.equal(missingVersion.status, 404)

  const emptyBinding = { SNAPSHOT_R2: mockR2({}) }
  const missing = await worker.fetch(request('GET', '/v1/snapshot/latest'), emptyBinding, {})
  assert.equal(missing.status, 404)
  assert.equal((await missing.json()).error, 'not_found')

  const unconfigured = await worker.fetch(request('GET', '/v1/snapshot/latest'), {}, {})
  assert.equal(unconfigured.status, 503)
  assert.equal((await unconfigured.json()).error, 'snapshot_unavailable')

  const wrongMethod = await worker.fetch(request('POST', '/v1/snapshot/latest'), env, {})
  assert.equal(wrongMethod.status, 405)
  assert.equal(wrongMethod.headers.get('allow'), 'GET')

  const customPrefix = {
    SNAPSHOT_PREFIX: 'custom/',
    SNAPSHOT_R2: mockR2({ 'custom/latest.json': manifest }),
  }
  const prefixed = await worker.fetch(request('GET', '/v1/snapshot/latest'), customPrefix, {})
  assert.equal(prefixed.status, 200)
})

test('snapshot endpoints work with KV binding and local env fallback', async () => {
  resetLimitersForTests()
  const manifest = JSON.stringify({ version: 1 })
  const bin = enc.encode('kv-snapshot-bytes')
  const kvEnv = {
    SNAPSHOT_KV: mockKV({
      'guard/snapshot/latest.json': manifest,
      'guard/snapshot/latest.bin': bin,
    }),
  }
  const manifestRes = await worker.fetch(request('GET', '/v1/snapshot/latest'), kvEnv, {})
  assert.equal(manifestRes.status, 200)
  assert.equal(await manifestRes.text(), manifest)
  const binRes = await worker.fetch(request('GET', '/v1/snapshot/latest.bin'), kvEnv, {})
  assert.equal(binRes.status, 200)
  assert.deepEqual(new Uint8Array(await binRes.arrayBuffer()), bin)

  const fallbackEnv = {
    SNAPSHOT_MANIFEST: manifest,
    SNAPSHOT_BIN_BASE64: Buffer.from(bin).toString('base64'),
  }
  const fallbackManifest = await worker.fetch(
    request('GET', '/v1/snapshot/latest'),
    fallbackEnv,
    {},
  )
  assert.equal(fallbackManifest.status, 200)
  assert.equal(await fallbackManifest.text(), manifest)
  const fallbackBin = await worker.fetch(
    request('GET', '/v1/snapshot/latest.bin'),
    fallbackEnv,
    {},
  )
  assert.equal(fallbackBin.status, 200)
  assert.deepEqual(new Uint8Array(await fallbackBin.arrayBuffer()), bin)
})

test('lookup proxy validates, normalizes, dedupes and never caches POST', async () => {
  resetLimitersForTests()
  const mock = withMockOrigin(async () => {
    return new Response(JSON.stringify({ results: [{ number: '+989123456789', score: 0 }] }), {
      status: 200,
      headers: { 'content-type': 'application/json', 'cache-control': 'public, max-age=999' },
    })
  })
  try {
    const env = {
      ORIGIN: 'http://origin.test/',
      EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
      EDGE_LOOKUP_RATE_CAPACITY: '10',
      EDGE_LOOKUP_RATE_REFILL_PER_SEC: '0',
    }
    const res = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: {
          'content-type': 'application/json; charset=utf-8',
          'cf-connecting-ip': '203.0.113.5',
          authorization: 'Bearer should-not-forward',
          cookie: 'session=should-not-forward',
        },
        body: JSON.stringify({
          numbers: ['+۹۸ 912 345 6789', '+989123456789', '+15551234567'],
        }),
      }),
      env,
      {},
    )
    assert.equal(res.status, 200)
    assert.deepEqual(await res.json(), { results: [{ number: '+989123456789', score: 0 }] })
    assert.equal(res.headers.get('cache-control'), 'no-store')
    assert.equal(res.headers.get('content-type'), 'application/json')
    assert.ok(res.headers.get('x-request-id'))
    assert.equal(mock.calls.length, 1)
    const call = mock.calls[0]
    assert.equal(call.url, 'http://origin.test/v1/lookup')
    assert.equal(call.init.method, 'POST')
    assert.equal(call.init.headers['content-type'], 'application/json')
    assert.equal(call.init.headers['x-forwarded-for'], '203.0.113.5')
    assert.equal(call.init.headers.authorization, undefined)
    assert.equal(call.init.headers.cookie, undefined)
    assert.deepEqual(JSON.parse(call.init.body), {
      numbers: ['+989123456789', '+15551234567'],
    })
  } finally {
    mock.restore()
  }
})

test('lookup rejects malformed requests without echoing raw input or contacting origin', async () => {
  resetLimitersForTests()
  const mock = withMockOrigin(async () => new Response('{}', { status: 200 }))
  try {
    const env = {
      ORIGIN: 'http://origin.test',
      EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
    }
    const send = (body, headers = { 'content-type': 'application/json' }) =>
      worker.fetch(
        request('POST', '/v1/lookup', {
          headers: { ...headers, 'cf-connecting-ip': '198.51.100.40' },
          body,
        }),
        env,
        {},
      )

    const badJson = await send('{')
    assert.equal(badJson.status, 400)
    assert.equal((await badJson.json()).error, 'invalid_json')

    const extraField = await send(JSON.stringify({ numbers: ['+989123456789'], extra: 1 }))
    assert.equal(extraField.status, 400)
    assert.equal((await extraField.json()).error, 'invalid_request')

    const empty = await send(JSON.stringify({ numbers: [] }))
    assert.equal(empty.status, 400)

    const tooMany = await send(
      JSON.stringify({
        numbers: Array.from(
          { length: 101 },
          (_, i) => `+98912${String(i).padStart(7, '0')}`,
        ),
      }),
    )
    assert.equal(tooMany.status, 400)

    const badNumber = await send(JSON.stringify({ numbers: ['secret+98912abc'] }))
    assert.equal(badNumber.status, 400)
    const badNumberText = await badNumber.text()
    assert.ok(!badNumberText.includes('secret+98912abc'))
    assert.equal(JSON.parse(badNumberText).error, 'invalid_number')

    const wrongType = await send('{}', { 'content-type': 'text/plain' })
    assert.equal(wrongType.status, 415)

    const method = await worker.fetch(request('GET', '/v1/lookup'), env, {})
    assert.equal(method.status, 405)
    assert.equal(method.headers.get('allow'), 'POST')

    assert.equal(mock.calls.length, 0)

    // Streaming body limit (env-configured smaller than payload).
    const tiny = {
      ORIGIN: 'http://origin.test',
      EDGE_MAX_BODY_BYTES: '20',
      EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
    }
    const oversized = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: { 'content-type': 'application/json', 'cf-connecting-ip': '198.51.100.41' },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      tiny,
      {},
    )
    assert.equal(oversized.status, 413)
    assert.equal((await oversized.json()).error, 'payload_too_large')

    // Explicit Content-Length over limit is rejected before reading.
    const lengthHeader = await worker.fetch(
      {
        method: 'POST',
        url: 'https://edge.test/v1/lookup',
        headers: new Headers({
          'content-type': 'application/json',
          'content-length': '999999',
          'cf-connecting-ip': '198.51.100.42',
        }),
        body: null,
      },
      env,
      {},
    )
    assert.equal(lengthHeader.status, 413)
    assert.equal(mock.calls.length, 0)
  } finally {
    mock.restore()
  }
})

test('lookup returns 503 when ORIGIN is unset and 502 when origin fails', async () => {
  resetLimitersForTests()
  const unset = await worker.fetch(
    request('POST', '/v1/lookup', {
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ numbers: ['+989123456789'] }),
    }),
    {},
    {},
  )
  assert.equal(unset.status, 503)
  assert.equal((await unset.json()).error, 'origin_not_configured')

  const original = globalThis.fetch
  globalThis.fetch = async () => {
    throw new Error('network down')
  }
  try {
    const failed = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: { 'content-type': 'application/json', 'cf-connecting-ip': '203.0.113.99' },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      { ORIGIN: 'https://origin.example', EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS },
      {},
    )
    assert.equal(failed.status, 502)
    assert.equal((await failed.json()).error, 'origin_unavailable')
  } finally {
    globalThis.fetch = original
  }
})

test('lookup rate limit is per hashed client address', async () => {
  resetLimitersForTests()
  const mock = withMockOrigin(async () => new Response('{"results":[]}', { status: 200 }))
  try {
    const env = {
      ORIGIN: 'https://origin.example',
      EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
      EDGE_LOOKUP_RATE_CAPACITY: '2',
      EDGE_LOOKUP_RATE_REFILL_PER_SEC: '0',
    }
    const call = (ip) =>
      worker.fetch(
        request('POST', '/v1/lookup', {
          headers: { 'content-type': 'application/json', 'cf-connecting-ip': ip },
          body: JSON.stringify({ numbers: ['+989123456789'] }),
        }),
        env,
        {},
      )
    assert.equal((await call('203.0.113.70')).status, 200)
    assert.equal((await call('203.0.113.70')).status, 200)
    const limited = await call('203.0.113.70')
    assert.equal(limited.status, 429)
    assert.ok(Number(limited.headers.get('retry-after')) >= 1)
    const body = await limited.json()
    assert.equal(body.error, 'rate_limited')
    assert.ok(body.retry_after >= 1)
    assert.equal(mock.calls.length, 2)
    assert.equal((await call('203.0.113.71')).status, 200)
    assert.equal(mock.calls.length, 3)
  } finally {
    mock.restore()
  }
})

test('worker logs never contain raw phone numbers, IPs or headers', async () => {
  resetLimitersForTests()
  const mock = withMockOrigin(async () => new Response('{"results":[]}', { status: 200 }))
  try {
    const env = {
      ORIGIN: 'https://origin.example',
      EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
    }
    const { lines } = await captureLogs(() =>
      worker.fetch(
        request('POST', '/v1/lookup', {
          headers: {
            'content-type': 'application/json',
            'cf-connecting-ip': '203.0.113.88',
            authorization: 'Bearer very-secret-token',
          },
          body: JSON.stringify({ numbers: ['+989123456789'] }),
        }),
        env,
        {},
      ),
    )
    assert.equal(lines.length, 1)
    const joined = lines.join('\n')
    assert.ok(!joined.includes('989123456789'))
    assert.ok(!joined.includes('+98912'))
    assert.ok(!joined.includes('203.0.113.88'))
    assert.ok(!joined.includes('very-secret-token'))
    const log = JSON.parse(lines[0])
    assert.deepEqual(Object.keys(log).sort(), [
      'duration_ms',
      'event',
      'method',
      'request_id',
      'route',
      'status',
    ])
    assert.equal(log.route, '/v1/lookup')
    assert.equal(log.status, 200)
  } finally {
    mock.restore()
  }
})

test('number normalization mirrors the Rust origin rules and shared fixture', () => {
  assert.equal(normalizeNumber('+۹۸ ۹۱۲ ۳۴۵ ۶۷۸۹'), '+989123456789')
  assert.equal(normalizeNumber('+٩٨٩١٢٣٤٥٦٧٨٩'), '+989123456789')
  assert.equal(normalizeNumber('0098-912-345-6789'), '+989123456789')
  assert.equal(normalizeNumber('989123456789'), '+989123456789')
  for (const bad of [
    '',
    '+98 912 abc 6789',
    '123',
    '( +98 ) 9123456789',
    '9891+23456789',
    '+1234567890123456',
    '+0123456789',
    '+98\t9123456789',
    '+98\u00a09123456789',
  ]) {
    assert.equal(normalizeNumber(bad), null, `expected reject: ${JSON.stringify(bad)}`)
  }

  // 15 Persian digits (30 bytes) + '+' + 34 internal spaces = 65 UTF-8 bytes,
  // which must be rejected despite being only 50 UTF-16 code units.
  const tooLong = `+${'۹'.repeat(7)}${' '.repeat(34)}${'۹'.repeat(8)}`
  const ok = `+${'۹'.repeat(7)}${' '.repeat(33)}${'۹'.repeat(8)}`
  assert.equal(enc.encode(tooLong).length, 65)
  assert.equal(enc.encode(ok).length, 64)
  assert.equal(normalizeNumber(tooLong), null)
  assert.equal(normalizeNumber(ok), '+999999999999999')

  const fixture = JSON.parse(
    readFileSync(new URL('../../guard/testdata/normalize_cases.json', import.meta.url), 'utf8'),
  )
  assert.ok(fixture.length > 0)
  for (const { input, output } of fixture) {
    assert.equal(normalizeNumber(input), output, `fixture input ${JSON.stringify(input)}`)
  }
})

test('token bucket refills, isolates keys and evicts oldest in O(1)', () => {
  let now = 0
  const bucket = createTokenBucket({
    capacity: 2,
    refillPerSec: 1,
    maxKeys: 10,
    now: () => now,
  })
  assert.equal(bucket.take('a').allowed, true)
  assert.equal(bucket.take('a').allowed, true)
  const denied = bucket.take('a')
  assert.equal(denied.allowed, false)
  assert.ok(denied.retryAfter > 0.9 && denied.retryAfter <= 1.0)
  now = 1
  assert.equal(bucket.take('a').allowed, true)
  assert.equal(bucket.take('b').allowed, true)

  const tiny = createTokenBucket({ capacity: 1, refillPerSec: 0, maxKeys: 2, now: () => 0 })
  assert.equal(tiny.take('x').allowed, true)
  assert.equal(tiny.take('y').allowed, true)
  // New key evicts oldest instead of failing closed or scanning all keys.
  assert.equal(tiny.take('z').allowed, true)
  assert.equal(tiny.size, 2)
  // Evicted key starts fresh; refill=0 is guarded by a minimum one-per-hour refill.
  let t = 0
  const guarded = createTokenBucket({
    capacity: 1,
    refillPerSec: 0,
    maxKeys: 10,
    now: () => t,
  })
  assert.equal(guarded.take('k').allowed, true)
  assert.equal(guarded.take('k').allowed, false)
  t = 3600
  assert.equal(guarded.take('k').allowed, true)

  // Defensive handling of non-finite configuration.
  for (const cfg of [
    { capacity: Number.NaN, refillPerSec: 1 },
    { capacity: Number.POSITIVE_INFINITY, refillPerSec: 1 },
    { capacity: 2, refillPerSec: Number.NaN },
    { capacity: 2, refillPerSec: Number.POSITIVE_INFINITY },
    { capacity: 2, refillPerSec: 0.5, maxKeys: Number.NaN },
  ]) {
    const b = createTokenBucket({ ...cfg, now: () => 0 })
    assert.equal(b.take('z').allowed, true)
  }
})

test('snapshot metadata cache and Cache API avoid unnecessary work', async () => {
  resetLimitersForTests()
  resetSnapshotCachesForTests()
  let payload = 'first-manifest'
  let sourceEtag = 'v1'
  const binding = {
    reads: 0,
    async get() {
      this.reads += 1
      const bytes = enc.encode(payload)
      return {
        etag: sourceEtag,
        async arrayBuffer() {
          return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength)
        },
      }
    },
  }
  const env = { SNAPSHOT_R2: binding }
  const first = await worker.fetch(request('GET', '/v1/snapshot/latest'), env, {})
  assert.equal(first.status, 200)
  const firstEtag = first.headers.get('etag')
  assert.equal(firstEtag, `"${sha(payload)}"`)

  // Same binding ETag => cached checksum reused even before body changes are published.
  payload = 'second-manifest'
  const cachedMeta = await worker.fetch(request('GET', '/v1/snapshot/latest'), env, {})
  assert.equal(cachedMeta.status, 200)
  assert.equal(cachedMeta.headers.get('etag'), firstEtag)
  assert.equal(await cachedMeta.text(), 'second-manifest')
  assert.equal(binding.reads, 2)

  // New binding ETag invalidates cached metadata and recomputes the strong ETag.
  sourceEtag = 'v2'
  const fresh = await worker.fetch(request('GET', '/v1/snapshot/latest'), env, {})
  assert.equal(fresh.headers.get('etag'), `"${sha('second-manifest')}"`)

  // Cache API serves immutable versioned snapshots without re-reading R2.
  resetLimitersForTests()
  resetSnapshotCachesForTests()
  const originalCaches = globalThis.caches
  const store = new Map()
  const pending = []
  globalThis.caches = {
    default: {
      async match(req) {
        const hit = store.get(req.url)
        return hit ? hit.clone() : null
      },
      async put(req, res) {
        store.set(req.url, res.clone())
      },
    },
  }
  try {
    const version = '12345678901234567890' // 20-digit version
    const bin = enc.encode('immutable-bytes')
    const r2 = mockR2({ [`guard/snapshot/${version}.bin`]: bin })
    const immutableEnv = { SNAPSHOT_R2: r2 }
    const ctx = { waitUntil(p) { pending.push(p) } }
    const url = `https://edge.test/v1/snapshot/${version}.bin`
    const firstV = await worker.fetch(new Request(url), immutableEnv, ctx)
    assert.equal(firstV.status, 200)
    assert.equal(firstV.headers.get('cache-control'), 'public, max-age=31536000, immutable')
    await Promise.all(pending)
    const secondV = await worker.fetch(new Request(url), immutableEnv, ctx)
    assert.equal(secondV.status, 200)
    assert.deepEqual(new Uint8Array(await secondV.arrayBuffer()), bin)
    assert.equal(r2.reads.count, 1, 'second immutable request should come from Cache API')
    assert.notEqual(secondV.headers.get('x-request-id'), firstV.headers.get('x-request-id'))
    const etag = secondV.headers.get('etag')
    const notModified = await worker.fetch(
      new Request(url, { headers: { 'if-none-match': etag } }),
      immutableEnv,
      ctx,
    )
    assert.equal(notModified.status, 304)
    assert.equal(r2.reads.count, 1)
  } finally {
    globalThis.caches = originalCaches
  }
})

test('health and snapshot endpoints are rate limited per hashed client', async () => {
  resetLimitersForTests()
  const healthEnv = {
    EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
    EDGE_HEALTH_RATE_CAPACITY: '1',
    EDGE_HEALTH_RATE_REFILL_PER_SEC: '0',
  }
  const healthReq = (ip) =>
    request('GET', '/health', { headers: { 'cf-connecting-ip': ip } })
  assert.equal((await worker.fetch(healthReq('203.0.113.90'), healthEnv, {})).status, 200)
  const limited = await worker.fetch(healthReq('203.0.113.90'), healthEnv, {})
  assert.equal(limited.status, 429)
  assert.ok(Number(limited.headers.get('retry-after')) >= 1)
  assert.equal((await worker.fetch(healthReq('203.0.113.91'), healthEnv, {})).status, 200)

  resetLimitersForTests()
  const env = {
    SNAPSHOT_MANIFEST: '{"version":1}',
    EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
    EDGE_SNAPSHOT_RATE_CAPACITY: '1',
    EDGE_SNAPSHOT_RATE_REFILL_PER_SEC: '0',
  }
  const snapReq = (ip) =>
    request('GET', '/v1/snapshot/latest', { headers: { 'cf-connecting-ip': ip } })
  assert.equal((await worker.fetch(snapReq('203.0.113.92'), env, {})).status, 200)
  const snapLimited = await worker.fetch(snapReq('203.0.113.92'), env, {})
  assert.equal(snapLimited.status, 429)
  assert.equal((await snapLimited.json()).error, 'rate_limited')
  assert.equal((await worker.fetch(snapReq('203.0.113.93'), env, {})).status, 200)
})

test('origin proxy rejects redirects, opaque/zero status and handles 204/304', async () => {
  resetLimitersForTests()
  const run = async (originResponse, envExtra = {}) => {
    const mock = withMockOrigin(async () => originResponse())
    try {
      const env = {
        ORIGIN: 'https://origin.example',
        EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
        ...envExtra,
      }
      return await worker.fetch(
        request('POST', '/v1/lookup', {
          headers: { 'content-type': 'application/json', 'cf-connecting-ip': '203.0.113.95' },
          body: JSON.stringify({ numbers: ['+989123456789'] }),
        }),
        env,
        {},
      )
    } finally {
      mock.restore()
    }
  }
  const redirect = await run(
    () => new Response(null, { status: 302, headers: { location: 'https://evil.example' } }),
    { EDGE_ORIGIN_TIMEOUT_MS: '500' },
  )
  assert.equal(redirect.status, 502)
  assert.equal(redirect.headers.get('location'), null)
  assert.equal((await redirect.json()).error, 'origin_unavailable')

  const opaque = await run(() => ({ type: 'opaque', status: 0, body: null, headers: new Headers() }), {
    EDGE_ORIGIN_TIMEOUT_MS: '500',
  })
  assert.equal(opaque.status, 502)

  const zero = await run(() => ({ type: 'basic', status: 0, body: null, headers: new Headers() }), {
    EDGE_ORIGIN_TIMEOUT_MS: '500',
  })
  assert.equal(zero.status, 502)

  const noContent = await run(() => new Response(null, { status: 204 }), {
    EDGE_ORIGIN_TIMEOUT_MS: '500',
  })
  assert.equal(noContent.status, 204)
  assert.equal(noContent.headers.get('cache-control'), 'no-store')
  assert.equal((await noContent.arrayBuffer()).byteLength, 0)

  const notModified = await run(() => new Response(null, { status: 304 }), {
    EDGE_ORIGIN_TIMEOUT_MS: '500',
  })
  assert.equal(notModified.status, 304)
  assert.equal((await notModified.arrayBuffer()).byteLength, 0)
})

test('origin proxy passes an AbortSignal timeout and maps aborts to 502', async () => {
  resetLimitersForTests()
  const original = globalThis.fetch
  let observedSignal = null
  globalThis.fetch = async (_url, init = {}) => {
    observedSignal = init.signal
    return new Response('{"results":[]}', { status: 200 })
  }
  try {
    const ok = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: { 'content-type': 'application/json', 'cf-connecting-ip': '203.0.113.96' },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      { ORIGIN: 'https://origin.example', EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS },
      {},
    )
    assert.equal(ok.status, 200)
    assert.ok(observedSignal instanceof AbortSignal)
  } finally {
    globalThis.fetch = original
  }

  resetLimitersForTests()
  globalThis.fetch = (_url, init = {}) =>
    new Promise((_resolve, reject) => {
      if (init.signal) {
        init.signal.addEventListener('abort', () => reject(new Error('aborted')))
      }
    })
  // Node's AbortSignal.timeout timer is unref'd; keep the test event loop alive briefly.
  const keepAlive = setTimeout(() => {}, 100)
  try {
    const timedOut = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: { 'content-type': 'application/json', 'cf-connecting-ip': '203.0.113.97' },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      {
        ORIGIN: 'https://origin.example',
        EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
        EDGE_ORIGIN_TIMEOUT_MS: '15',
      },
      {},
    )
    assert.equal(timedOut.status, 502)
    assert.equal((await timedOut.json()).error, 'origin_unavailable')
  } finally {
    clearTimeout(keepAlive)
    globalThis.fetch = original
  }
})

test('edge logs sanitize custom methods and health/snapshot config rejects non-finite values', async () => {
  resetLimitersForTests()
  resetSnapshotCachesForTests()
  const { lines } = await captureLogs(() =>
    worker.fetch(
      request('GET', '/v1/snapshot/latest', {
        headers: { 'cf-connecting-ip': '203.0.113.98' },
      }),
      {
        SNAPSHOT_MANIFEST: '{"version":1}',
        EDGE_SNAPSHOT_RATE_CAPACITY: 'NaN',
        EDGE_SNAPSHOT_RATE_REFILL_PER_SEC: 'Infinity',
        EDGE_RATE_MAX_KEYS: 'NaN',
      },
      {},
    ),
  )
  assert.equal(JSON.parse(lines[lines.length - 1]).status, 200)

  // Custom HTTP method containing a phone-like token is logged as OTHER.
  resetLimitersForTests()
  const customReq = new Request('https://edge.test/health', {
    method: '+989123456789',
    headers: { 'cf-connecting-ip': '203.0.113.99' },
  })
  const custom = await captureLogs(() => worker.fetch(customReq, {}, {}))
  assert.ok([405, 404].includes(custom.value.status))
  const customJoined = custom.lines.join('\n')
  assert.ok(!customJoined.includes('989123456789'))
  const customLog = JSON.parse(custom.lines[custom.lines.length - 1])
  assert.equal(customLog.method, 'OTHER')
})

function edgeRequest(method, path, options) {
  const req = request(method, path, options)
  Object.defineProperty(req, 'cf', {
    value: { colo: 'TEST' },
    enumerable: true,
    configurable: true,
  })
  return req
}

test('client IP parsing normalizes valid addresses and rejects invalid ones', () => {
  assert.equal(normalizeClientIp('203.0.113.5'), '203.0.113.5')
  assert.equal(normalizeClientIp(' 203.0.113.5 '), '203.0.113.5')
  assert.equal(normalizeClientIp('::1'), '::1')
  assert.equal(normalizeClientIp('2001:0db8::1'), '2001:db8::1')
  assert.equal(normalizeClientIp('::ffff:192.0.2.1'), '::ffff:c000:201')
  for (const bad of [
    '',
    'not-an-ip',
    '203.0.113.256',
    '203.0.113.05',
    '1.2.3',
    '1.2.3.4.5',
    '1:2:3:4:5:6:7:8:9',
    '2001:db8:::1',
    'fe80::1%eth0',
    '1.2.3.4, 5.6.7.8',
  ]) {
    assert.equal(normalizeClientIp(bad), null, `expected reject ${bad}`)
  }
})

test('client IP headers fail closed outside edge context unless local opt-in is set', async () => {
  resetLimitersForTests()
  const env = {
    EDGE_HEALTH_RATE_CAPACITY: '1',
    EDGE_HEALTH_RATE_REFILL_PER_SEC: '0',
  }
  const callWithHeaders = (headers) =>
    worker.fetch(request('GET', '/health', { headers }), env, {})
  // No request.cf and no opt-in: both attacker-chosen headers map to unknown.
  assert.equal((await callWithHeaders({ 'cf-connecting-ip': '203.0.113.10' })).status, 200)
  assert.equal((await callWithHeaders({ 'cf-connecting-ip': '203.0.113.11' })).status, 429)
  assert.equal((await callWithHeaders({ 'x-forwarded-for': '203.0.113.12' })).status, 429)

  // Without trust, the lookup proxy does not forward untrusted XFF.
  resetLimitersForTests()
  const mock = withMockOrigin(async () => new Response('{"results":[]}', { status: 200 }))
  try {
    const res = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: {
          'content-type': 'application/json',
          'cf-connecting-ip': '203.0.113.13',
          'x-forwarded-for': '203.0.113.14',
        },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      { ORIGIN: 'https://origin.example' },
      {},
    )
    assert.equal(res.status, 200)
    assert.equal(mock.calls.length, 1)
    assert.equal(mock.calls[0].init.headers['x-forwarded-for'], undefined)
  } finally {
    mock.restore()
  }
})

test('client IP uses CF-Connecting-IP in edge context and XFF fallback only for local opt-in', async () => {
  // Edge context (request.cf present) trusts a validated CF-Connecting-IP and
  // ignores X-Forwarded-For as a substitute.
  resetLimitersForTests()
  const edgeEnv = {
    ORIGIN: 'https://origin.example',
    EDGE_HEALTH_RATE_CAPACITY: '1',
    EDGE_HEALTH_RATE_REFILL_PER_SEC: '0',
  }
  const edgeWith = (cf, xff) =>
    edgeRequest('GET', '/health', {
      headers: {
        ...(cf !== undefined ? { 'cf-connecting-ip': cf } : {}),
        ...(xff !== undefined ? { 'x-forwarded-for': xff } : {}),
      },
    })
  assert.equal((await worker.fetch(edgeWith('203.0.113.20'), edgeEnv, {})).status, 200)
  assert.equal((await worker.fetch(edgeWith('203.0.113.20'), edgeEnv, {})).status, 429)
  assert.equal((await worker.fetch(edgeWith('203.0.113.21'), edgeEnv, {})).status, 200)

  const mock = withMockOrigin(async () => new Response('{"results":[]}', { status: 200 }))
  try {
    // Invalid CF header + valid XFF in edge context: CF is authoritative and
    // XFF is not trusted without explicit local opt-in -> unknown, not forwarded.
    const spoofed = await worker.fetch(
      edgeRequest('POST', '/v1/lookup', {
        headers: {
          'content-type': 'application/json',
          'cf-connecting-ip': 'bad',
          'x-forwarded-for': '203.0.113.22',
        },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      { ORIGIN: 'https://origin.example' },
      {},
    )
    assert.equal(spoofed.status, 200)
    assert.equal(mock.calls[0].init.headers['x-forwarded-for'], undefined)

    // Valid edge CF header is normalized and forwarded.
    const good = await worker.fetch(
      edgeRequest('POST', '/v1/lookup', {
        headers: {
          'content-type': 'application/json',
          'cf-connecting-ip': '203.0.113.23',
        },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      { ORIGIN: 'https://origin.example' },
      {},
    )
    assert.equal(good.status, 200)
    assert.equal(mock.calls[1].init.headers['x-forwarded-for'], '203.0.113.23')

    // Explicit local opt-in allows validated XFF fallback (skipping invalid hops).
    resetLimitersForTests()
    const local = await worker.fetch(
      request('POST', '/v1/lookup', {
        headers: {
          'content-type': 'application/json',
          'cf-connecting-ip': 'not-an-ip',
          'x-forwarded-for': 'garbage, 203.0.113.24, 10.0.0.1',
        },
        body: JSON.stringify({ numbers: ['+989123456789'] }),
      }),
      {
        ORIGIN: 'https://origin.example',
        EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
      },
      {},
    )
    assert.equal(local.status, 200)
    assert.equal(mock.calls[2].init.headers['x-forwarded-for'], '203.0.113.24')
  } finally {
    mock.restore()
  }
})

test('ORIGIN validation rejects paths, query, fragments and userinfo', async () => {
  resetLimitersForTests()
  const mock = withMockOrigin(async () => new Response('{"results":[]}', { status: 200 }))
  try {
    const send = (ORIGIN) =>
      worker.fetch(
        request('POST', '/v1/lookup', {
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ numbers: ['+989123456789'] }),
        }),
        { ORIGIN },
        {},
      )
    for (const bad of [
      '',
      'not a url',
      'ftp://origin.example',
      'https://user:pass@origin.example',
      'https://user@origin.example',
      'https://origin.example/base',
      'https://origin.example/base/',
      'https://origin.example//',
      'https://origin.example/?x=1',
      'https://origin.example?',
      'https://origin.example/#frag',
    ]) {
      const res = await send(bad)
      assert.equal(res.status, 503, `ORIGIN=${JSON.stringify(bad)}`)
      assert.equal((await res.json()).error, 'origin_not_configured')
    }
    assert.equal(mock.calls.length, 0)

    const good = await send('https://origin.example/')
    assert.equal(good.status, 200)
    assert.equal(mock.calls[0].url, 'https://origin.example/v1/lookup')
  } finally {
    mock.restore()
  }
})

test('origin Retry-After is preserved safely only on 429 and 5xx responses', async () => {
  resetLimitersForTests()
  const run = async (status, retryAfter) => {
    resetLimitersForTests()
    const headers = { 'content-type': 'application/json' }
    if (retryAfter !== undefined) headers['retry-after'] = retryAfter
    const mock = withMockOrigin(async () => new Response('{"error":"origin"}', { status, headers }))
    try {
      return await worker.fetch(
        request('POST', '/v1/lookup', {
          headers: {
            'content-type': 'application/json',
            'cf-connecting-ip': '203.0.113.150',
          },
          body: JSON.stringify({ numbers: ['+989123456789'] }),
        }),
        {
          ORIGIN: 'https://origin.example',
          EDGE_TRUST_CLIENT_IP_HEADERS: TRUST_LOCAL_IP_HEADERS,
        },
        {},
      )
    } finally {
      mock.restore()
    }
  }
  let res = await run(429, '120')
  assert.equal(res.status, 429)
  assert.equal(res.headers.get('retry-after'), '120')
  assert.equal(res.headers.get('cache-control'), 'no-store')

  res = await run(503, '5')
  assert.equal(res.status, 503)
  assert.equal(res.headers.get('retry-after'), '5')

  res = await run(500, '999999')
  assert.equal(res.status, 500)
  assert.equal(res.headers.get('retry-after'), '86400')

  res = await run(429, '0')
  assert.equal(res.headers.get('retry-after'), '0')

  for (const invalid of ['-5', 'soon', '1.5', '120x', 'Wed, 21 Oct 2015 07:28:00 GMT', '']) {
    res = await run(429, invalid)
    assert.equal(res.status, 429)
    assert.equal(res.headers.get('retry-after'), null, `expected drop for ${invalid}`)
  }

  res = await run(400, '120')
  assert.equal(res.status, 400)
  assert.equal(res.headers.get('retry-after'), null)

  res = await run(200, '120')
  assert.equal(res.status, 200)
  assert.equal(res.headers.get('retry-after'), null)
})
