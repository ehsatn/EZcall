#!/usr/bin/env node
// Dependency-free HTTP load generator for ezcall-guard.
// Usage: BASE_URL=http://127.0.0.1:18089 MODE=lookup_batch COUNT=500 CONCURRENCY=16 node scripts/load.mjs
// Modes: lookup_batch (100 numbers), lookup_single, report, snapshot.
import http from 'node:http'
import { performance } from 'node:perf_hooks'

const base = new URL(process.env.BASE_URL || 'http://127.0.0.1:18089')
const mode = process.env.MODE || 'lookup_batch'
const count = Number(process.env.COUNT || 500)
const concurrency = Number(process.env.CONCURRENCY || 16)
const adminToken = process.env.EZCALL_GUARD_ADMIN_TOKEN || 'bench-admin-token'

const agent = new http.Agent({ keepAlive: true, maxSockets: concurrency })

function digits(seed, width = 7) {
  return String(seed % 10 ** width).padStart(width, '0')
}

function makeNumbers(offset = 0) {
  const arr = []
  for (let i = 0; i < 100; i++) {
    const n = (offset + i) % 5000
    arr.push(`+98912${digits(n)}`)
  }
  return arr
}

const strNum = (n) => `+98912${digits(n)}`

function requestFor(index) {
  if (mode === 'lookup_batch') {
    const body = JSON.stringify({ numbers: makeNumbers((index * 100) % 5000) })
    return {
      method: 'POST',
      path: '/v1/lookup',
      headers: { 'content-type': 'application/json', 'x-forwarded-for': '203.0.113.10' },
      body,
    }
  }
  if (mode === 'lookup_single') {
    const body = JSON.stringify({ numbers: [strNum(index % 5000)] })
    return {
      method: 'POST',
      path: '/v1/lookup',
      headers: { 'content-type': 'application/json', 'x-forwarded-for': '203.0.113.11' },
      body,
    }
  }
  if (mode === 'report') {
    const body = JSON.stringify({ number: strNum(index % 5000), kind: 'spam' })
    return {
      method: 'POST',
      path: '/v1/report',
      headers: {
        'content-type': 'application/json',
        'x-forwarded-for': '203.0.113.12',
        'idempotency-key': `bench-${process.pid}-${index}`,
      },
      body,
    }
  }
  if (mode === 'snapshot') {
    return { method: 'GET', path: '/v1/snapshot/latest.bin', headers: {} }
  }
  if (mode === 'admin_import') {
    const entries = []
    for (let j = 0; j < 100; j++) {
      const idx = (index * 100 + j) % 5000
      entries.push({ number: strNum(idx), label: `Entry ${idx}`, category: 'bench', updated_at: 1700000000 })
    }
    const body = JSON.stringify({ entries })
    return {
      method: 'POST',
      path: '/v1/admin/import',
      headers: {
        'content-type': 'application/json',
        authorization: `Bearer ${adminToken}`,
      },
      body,
    }
  }
  throw new Error(`unknown MODE: ${mode}`)
}

function once(req) {
  return new Promise((resolve, reject) => {
    const r = http.request(
      {
        hostname: base.hostname,
        port: base.port || 80,
        method: req.method,
        path: req.path,
        headers: {
          ...req.headers,
          ...(req.body ? { 'content-length': Buffer.byteLength(req.body) } : {}),
        },
        agent,
      },
      (res) => {
        res.resume()
        res.on('end', () => resolve(res.statusCode))
      },
    )
    r.on('error', reject)
    if (req.body) r.write(req.body)
    r.end()
  })
}

async function main() {
  const durations = []
  const statuses = new Map()
  let errors = 0
  let next = 0
  const started = performance.now()

  async function worker() {
    while (true) {
      const i = next++
      if (i >= count) return
      const req = requestFor(i)
      const t0 = performance.now()
      try {
        const status = await once(req)
        statuses.set(status, (statuses.get(status) || 0) + 1)
        if (status < 200 || status >= 300) errors++
      } catch {
        errors++
        statuses.set('error', (statuses.get('error') || 0) + 1)
      }
      durations.push(performance.now() - t0)
    }
  }
  await Promise.all(Array.from({ length: concurrency }, worker))
  const totalSeconds = (performance.now() - started) / 1000
  durations.sort((a, b) => a - b)
  const pct = (p) => durations[Math.min(durations.length - 1, Math.floor(p * durations.length))]
  const sum = durations.reduce((a, b) => a + b, 0)
  const result = {
    mode,
    requests: count,
    concurrency,
    total_seconds: Number(totalSeconds.toFixed(3)),
    requests_per_sec: Number((count / totalSeconds).toFixed(1)),
    errors,
    statuses: Object.fromEntries(statuses),
    latency_ms: {
      avg: Number((sum / durations.length).toFixed(3)),
      p50: Number(pct(0.5).toFixed(3)),
      p95: Number(pct(0.95).toFixed(3)),
      p99: Number(pct(0.99).toFixed(3)),
      max: Number(durations[durations.length - 1].toFixed(3)),
    },
  }
  console.log(JSON.stringify(result))
  agent.destroy()
  if (errors > 0) process.exitCode = 1
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
