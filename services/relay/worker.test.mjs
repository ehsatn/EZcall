import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import {Hub} from './worker.mjs'

const raw = JSON.parse(fs.readFileSync(new URL('./wrangler.jsonc', import.meta.url))).vars.POOL
const env = {POOL: raw, TURN_ENABLED: 'no'}
const room = 'a'.repeat(64), other = 'b'.repeat(64)

function socket(attachment, tags = []) {
  return {
    readyState: 1,
    attachment,
    tags,
    sent: [],
    closed: null,
    deserializeAttachment() { return this.attachment },
    serializeAttachment(value) { this.attachment = value },
    send(data) { this.sent.push(data) },
    close(code = 1000, reason = '') {
      if (this.closed) return
      this.closed = {code, reason}
      this.readyState = 3
    }
  }
}

function fixture(t) {
  const kv = new Map()
  const redeemed = new Map()
  const sqlCalls = []
  const alarms = []
  const sockets = []
  const pending = []
  let currentAlarm
  const sql = {
    exec(statement, ...args) {
      sqlCalls.push(statement)
      if (statement.startsWith('CREATE TABLE') || statement.startsWith('CREATE INDEX')) {
        return {rowsWritten: 0}
      }
      if (statement.startsWith('DELETE FROM redeemed')) {
        for (const [id, expires] of redeemed) if (expires <= args[0]) redeemed.delete(id)
        return {rowsWritten: 0}
      }
      if (statement.startsWith('INSERT OR IGNORE INTO redeemed')) {
        if (redeemed.has(args[0])) return {rowsWritten: 0}
        redeemed.set(args[0], args[1])
        return {rowsWritten: 1}
      }
      throw Error('Unexpected SQL: ' + statement)
    }
  }
  const ctx = {
    storage: {
      kv: {get: key => kv.get(key), put: (key, value) => kv.set(key, value)},
      sql,
      transactionSync(fn) { return fn() },
      setAlarm: async at => { currentAlarm = at; alarms.push(at) },
      deleteAlarm: async () => { currentAlarm = undefined }
    },
    blockConcurrencyWhile(fn) { return fn() },
    acceptWebSocket(socket, tags) { socket.tags = tags; sockets.push(socket) },
    getWebSockets(tag) { return tag ? sockets.filter(w => w.tags?.includes(tag)) : sockets.slice() },
    waitUntil(promise) { pending.push(Promise.resolve(promise)) }
  }
  const hub = new Hub(ctx, env)
  let tickets = 0
  hub.verifyRequest = async () => ({id: 'ticket-' + (++tickets), device: 'device-1', expires: 0})
  t.after(async () => { await Promise.allSettled(pending) })
  return {
    hub, ctx, kv, redeemed, sqlCalls, alarms, sockets, pending,
    alarm: () => currentAlarm
  }
}

async function withLinkGlobals(fn) {
  const OriginalResponse = globalThis.Response
  const originalPair = globalThis.WebSocketPair
  class Pair {
    constructor() {
      this[0] = {readyState: 1}
      this[1] = socket(undefined)
    }
  }
  class EdgeResponse extends OriginalResponse {
    constructor(body, init = {}) {
      if (init?.status === 101) {
        return {status: 101, webSocket: init.webSocket, headers: new Headers(), body: null}
      }
      super(body, init)
    }
  }
  EdgeResponse.json = (...args) => OriginalResponse.json(...args)
  globalThis.Response = EdgeResponse
  globalThis.WebSocketPair = Pair
  try {
    return await fn()
  } finally {
    globalThis.Response = OriginalResponse
    if (originalPair === undefined) delete globalThis.WebSocketPair
    else globalThis.WebSocketPair = originalPair
  }
}

function linkRequest(role, keys, ip = '203.0.113.1') {
  return new Request('https://hub.test/v1/link', {
    headers: {
      Authorization: `EZ ${role} ${keys.join(' ')}`,
      'X-EZ-Ticket': 'v2.test',
      ...(ip ? {'CF-Connecting-IP': ip} : {})
    }
  })
}

test('hub initializes replay schema once, records admission metadata and schedules expiry', async t => {
  const f = fixture(t)
  const creates = () => f.sqlCalls.filter(statement => statement.startsWith('CREATE'))
  assert.equal(creates().length, 2)
  await withLinkGlobals(async () => {
    const response = await f.hub.fetch(linkRequest('s', [room], '203.0.113.5'))
    assert.equal(response.status, 101)
  })
  assert.equal(creates().length, 2, 'schema is not recreated on the WebSocket hot path')
  assert.equal(f.sockets.length, 1)
  const attachment = f.sockets[0].deserializeAttachment()
  assert.equal(attachment.role, 's')
  assert.equal(attachment.ip, '203.0.113.5')
  assert.ok(Number.isFinite(attachment.at))
  assert.ok(f.alarm() >= attachment.at + 59900 && f.alarm() <= attachment.at + 60100)
})

test('worker lets the sender signal first and rejects receiver-first signaling', async t => {
  const first = fixture(t)
  await withLinkGlobals(async () => {
    assert.equal((await first.hub.fetch(linkRequest('s', [room]))).status, 101)
    assert.equal((await first.hub.fetch(linkRequest('r', [room], '203.0.113.2'))).status, 101)
  })
  await Promise.allSettled(first.pending)
  const [sender, receiver] = first.sockets
  assert.equal(sender.readyState, 1)
  assert.equal(receiver.readyState, 1)
  assert.equal(sender.sent.length, 1)
  assert.equal(receiver.sent.length, 1)
  first.hub.webSocketMessage(receiver, 'b'.repeat(44))
  assert.deepEqual(receiver.closed, {code: 1008, reason: 'invalid signal'})
  first.hub.webSocketClose(receiver, 1008, 'invalid signal')
  assert.deepEqual(sender.closed, {code: 1000, reason: 'gone'})

  const second = fixture(t)
  await withLinkGlobals(async () => {
    assert.equal((await second.hub.fetch(linkRequest('s', [other]))).status, 101)
    assert.equal((await second.hub.fetch(linkRequest('r', [other], '203.0.113.3'))).status, 101)
  })
  await Promise.allSettled(second.pending)
  const [initialSender, answeringReceiver] = second.sockets
  second.hub.webSocketMessage(initialSender, 'a'.repeat(44))
  assert.equal(answeringReceiver.sent.at(-1), 'a'.repeat(44))
  second.hub.webSocketMessage(answeringReceiver, 'b'.repeat(44))
  assert.equal(initialSender.sent.at(-1), 'b'.repeat(44))
  assert.equal(initialSender.closed.code, 1000)
  assert.equal(answeringReceiver.closed.code, 1000)
})

test('worker caps sockets per source address and does not consume tickets when refusing', async t => {
  const f = fixture(t)
  for (let i = 0; i < 40; i++) {
    f.sockets.push(socket({verified: true, id: 'old-' + i, ip: '203.0.113.9'}, []))
  }
  const refused = await f.hub.fetch(linkRequest('s', [room], '203.0.113.9'))
  assert.equal(refused.status, 429)
  assert.equal(f.redeemed.size, 0, 'a per-IP refusal must not consume the replay marker')
  assert.equal(f.sockets.length, 40)
  await withLinkGlobals(async () => {
    const admitted = await f.hub.fetch(linkRequest('s', [room], '203.0.113.10'))
    assert.equal(admitted.status, 101)
  })
  assert.equal(f.sockets.length, 41)
  assert.equal(f.redeemed.size, 1)
})

test('replayed tickets are rejected separately from rate or budget refusals', async t => {
  const f = fixture(t)
  f.hub.verifyRequest = async () => ({id: 'same-ticket', device: 'device-1', expires: 0})
  await withLinkGlobals(async () => {
    const first = await f.hub.fetch(linkRequest('s', [room]))
    assert.equal(first.status, 101)
    const replay = await f.hub.fetch(linkRequest('s', [room]))
    assert.equal(replay.status, 409)
  })
  assert.equal(f.sockets.length, 1)
})

test('alarm closes expired unmatched and matched sockets and reschedules for fresh ones', async t => {
  const f = fixture(t)
  const now = Date.now()
  const staleUnmatched = socket({role: 's', keys: [room], verified: true, at: now - 60001, ip: '1'}, [])
  const freshUnmatched = socket({role: 's', keys: [room], verified: true, at: now - 1000, ip: '2'}, [])
  const staleMatched = socket({role: 's', keys: [room], verified: true, id: 'id1', key: room,
    at: now - 60001, ip: '3'}, [])
  const freshMatched = socket({role: 'r', keys: [room], verified: true, id: 'id2', key: room,
    at: now - 1000, ip: '4'}, [])
  f.sockets.push(staleUnmatched, freshUnmatched, staleMatched, freshMatched)
  await f.hub.alarm()
  assert.deepEqual(staleUnmatched.closed, {code: 1000, reason: 'expired'})
  assert.deepEqual(staleMatched.closed, {code: 1000, reason: 'expired'})
  assert.equal(freshUnmatched.closed, null)
  assert.equal(freshMatched.closed, null)
  assert.ok(f.alarm() >= freshUnmatched.attachment.at + 59900 &&
    f.alarm() <= freshUnmatched.attachment.at + 60100)
})

test('usage endpoint bounds the body by bytes instead of trusting Content-Length', async t => {
  const f = fixture(t)
  const date = new Date().toISOString().slice(0, 10)
  const usage = body => f.hub.fetch(new Request('https://hub.test/v1/usage', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'Content-Length': String(Buffer.byteLength(body))},
    body
  }))
  const oversized = '{"account":"team","date":"' + date + '","usage":{"requests":5},"pad":"' +
    'x'.repeat(1200) + '"}'
  const spoofed = new Request('https://hub.test/v1/usage', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'Content-Length': '10'},
    body: oversized
  })
  assert.equal((await f.hub.fetch(spoofed)).status, 400)
  assert.equal(f.kv.has('ledger'), false)
  const valid = '{"account":"team","date":"' + date + '","usage":{"requests":5}}'
  assert.equal((await usage(valid)).status, 204)
  assert.equal(f.kv.get('ledger').usage.team.requests, 5)
})
