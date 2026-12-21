import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import {once} from 'node:events'
import {createRequire} from 'node:module'
import {Hub} from './worker.mjs'
import {LIMITS} from './signaling.mjs'

const require = createRequire(import.meta.url)
const {createHub} = require('./standalone.cjs')
const rawPool = JSON.parse(fs.readFileSync(new URL('./wrangler.jsonc', import.meta.url))).vars.POOL
const room = 'a'.repeat(64)
const key = n => n.toString(16).padStart(64, '0')
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

async function waitFor(check, timeout = 2000, interval = 5) {
  const deadline = Date.now() + timeout
  for (;;) {
    const value = check()
    if (value) return value
    if (Date.now() >= deadline) throw Error('timed out waiting for condition')
    await sleep(interval)
  }
}

function isHello(value) {
  if (typeof value !== 'string' || !value.startsWith('{')) return false
  try { return typeof JSON.parse(value).id === 'string' } catch { return false }
}

async function withLinkGlobals(fn) {
  const OriginalResponse = globalThis.Response
  const originalPair = globalThis.WebSocketPair
  class Pair {
    constructor() {
      this[0] = {readyState: 1}
      this[1] = globalThis.__conformancePairSocket()
    }
  }
  class EdgeResponse extends OriginalResponse {
    constructor(body, init = {}) {
      if (init?.status === 101) return {status: 101, webSocket: init.webSocket, headers: new Headers(), body: null}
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

async function workerBackend(t, options = {}) {
  const kv = new Map(), redeemed = new Map(), sockets = [], pending = []
  let currentAlarm, alarmTimer = null, disposed = false, hub
  const sql = {
    exec(statement, ...args) {
      if (statement.startsWith('CREATE TABLE') || statement.startsWith('CREATE INDEX')) return {rowsWritten: 0}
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
    },
  }
  function makeSocket(attachment) {
    return {
      readyState: 1, attachment, tags: [], sent: [], closed: null,
      deserializeAttachment() { return this.attachment },
      serializeAttachment(value) { this.attachment = value },
      send(data) { this.sent.push(data) },
      close(code = 1000, reason = '') {
        if (this.closed) return
        this.closed = {code, reason}
        this.readyState = 3
        // Durable Object runtime delivers webSocketClose after a server-initiated close.
        queueMicrotask(() => { if (!disposed) hub.webSocketClose(this, code, reason) })
      },
    }
  }
  const ctx = {
    storage: {
      kv: {get: k => kv.get(k), put: (k, v) => kv.set(k, v)},
      sql,
      transactionSync(fn) { return fn() },
      setAlarm: async at => {
        currentAlarm = at
        if (alarmTimer) clearTimeout(alarmTimer)
        alarmTimer = setTimeout(async () => {
          alarmTimer = null
          currentAlarm = undefined
          if (disposed) return
          try { await hub.alarm() } catch {}
        }, Math.max(0, at - Date.now()))
        alarmTimer.unref?.()
      },
      deleteAlarm: async () => {
        currentAlarm = undefined
        if (alarmTimer) { clearTimeout(alarmTimer); alarmTimer = null }
      },
    },
    blockConcurrencyWhile(fn) { return fn() },
    acceptWebSocket(socket, tags) { if (disposed) return; socket.tags = tags; sockets.push(socket) },
    getWebSockets(tag) { return tag ? sockets.filter(w => w.tags?.includes(tag)) : sockets.slice() },
    waitUntil(promise) { pending.push(Promise.resolve(promise).catch(() => {})) },
  }
  const env = {POOL: rawPool, TURN_ENABLED: 'no'}
  hub = new Hub(ctx, env, {
    capacity: options.capacity,
    socketTtl: options.timeout,
    clock: options.clock,
  })
  const tickets = new Map()
  hub.verifyRequest = async ticket => {
    if (!ticket || !tickets.has(ticket)) return null
    const entry = tickets.get(ticket)
    return {id: ticket, device: entry.device, expires: Math.floor(Date.now() / 1000) + 120}
  }
  t.after(async () => {
    disposed = true
    if (alarmTimer) clearTimeout(alarmTimer)
    await Promise.allSettled(pending)
  })

  async function connect(config = {}) {
    const {role = 's', keys = [room], ticket, device, source = '192.0.2.1', auth} = config
    if (ticket && !config.invalidTicket && !tickets.has(ticket)) {
      tickets.set(ticket, {device: device ?? 'device-' + ticket})
    }
    const headers = {
      Authorization: auth ?? `EZ ${role} ${keys.join(' ')}`,
      'CF-Connecting-IP': source,
    }
    if (ticket != null) headers['X-EZ-Ticket'] = ticket
    return withLinkGlobals(async () => {
      globalThis.__conformancePairSocket = () => makeSocket(undefined)
      const response = await hub.fetch(new Request('https://hub.test/v1/link', {headers}))
      if (response.status !== 101) return {status: response.status, ok: false}
      const server = sockets.at(-1)
      assert.ok(server, 'accepted socket was not registered')
      return {
        status: 101, ok: true,
        socket: {
          async waitClose() {
            await waitFor(() => server.closed)
            return server.closed
          },
          async close() {
            if (!server.closed) hub.webSocketClose(server)
            await waitFor(() => server.closed)
          },
          send(data, opts = {}) {
            const value = opts.binary && typeof data === 'string' ? Buffer.from(data) : data
            hub.webSocketMessage(server, value)
          },
          dataMessages() { return server.sent.filter(value => typeof value === 'string' && !value.startsWith('{')) },
          isClosed() { return !!server.closed },
          async waitHello() {
            await waitFor(() => server.sent.some(isHello))
            return server.sent.find(isHello)
          },
          setAttachment(value) { server.serializeAttachment(value) },
          attachment() { return server.deserializeAttachment() },
        },
      }
    })
  }
  return {name: 'worker', connect, get alarm() { return currentAlarm }}
}

async function standaloneBackend(t, options = {}) {
  const tickets = new Map(), used = new Set()
  const access = {
    async redeem(ticket, auth, admit) {
      if (!ticket || !tickets.has(ticket)) return {status: 401}
      if (used.has(ticket)) {
        const result = {status: 401}
        Object.defineProperty(result, 'replay', {value: true, enumerable: false})
        return result
      }
      const device = tickets.get(ticket)
      if (admit) {
        const denied = await admit({device})
        if (denied) return {status: denied}
      }
      used.add(ticket)
      return {device}
    },
    count() {},
    lease() { return null },
    request(req, res) { res.writeHead(404).end() },
  }
  const {server, wss} = createHub({
    capacity: options.capacity,
    timeout: options.timeout,
    deviceLimit: options.deviceLimit,
    ipSocketLimit: options.ipSocketLimit,
    ipBurst: options.ipBurst,
    proxy: true,
    access,
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const url = 'ws://127.0.0.1:' + server.address().port + '/v1/link'
  let disposed = false
  t.after(async () => {
    disposed = true
    for (const ws of wss.clients) ws.terminate()
    await new Promise(resolve => server.close(() => resolve()))
  })

  function connect(config = {}) {
    const {role = 's', keys = [room], ticket, device, source = '192.0.2.1', auth} = config
    if (ticket && !config.invalidTicket && !tickets.has(ticket)) {
      tickets.set(ticket, device ?? 'device-' + ticket)
    }
    const headers = {
      authorization: auth ?? `EZ ${role} ${keys.join(' ')}`,
      'x-real-ip': source,
    }
    if (ticket != null) headers['x-ez-ticket'] = ticket
    return new Promise(resolve => {
      const WebSocket = require('ws')
      const ws = new WebSocket(url, {headers})
      const messages = []
      let closeInfo = null, settled = false
      const closeWaiters = []
      ws.on('message', (data, binary) => { if (!binary) messages.push(data.toString()) })
      ws.on('close', (code, reason) => {
        closeInfo = {code, reason: reason?.toString?.() || ''}
        for (const waiter of closeWaiters.splice(0)) waiter(closeInfo)
      })
      ws.on('unexpected-response', (req, res) => {
        res.resume()
        if (settled) return
        settled = true
        resolve({status: res.statusCode, ok: false})
      })
      ws.on('error', error => {
        if (settled) return
        settled = true
        resolve({status: 0, ok: false, error})
      })
      ws.on('open', () => {
        if (settled) return
        settled = true
        resolve({
          status: 101, ok: true,
          socket: {
            waitClose(timeout = 2000) {
              if (closeInfo) return Promise.resolve(closeInfo)
              return new Promise((resolveClose, reject) => {
                const timer = setTimeout(() => reject(Error('close timeout')), timeout)
                closeWaiters.push(info => { clearTimeout(timer); resolveClose(info) })
              })
            },
            async close() {
              if (!disposed && ws.readyState === WebSocket.OPEN) ws.close(1000)
              else if (ws.readyState === WebSocket.CONNECTING) ws.terminate()
              if (!closeInfo && !disposed) await Promise.race([this.waitClose(), sleep(200)])
              await sleep(5)
            },
            send(data, opts = {}) {
              if (opts.binary) ws.send(Buffer.from(data), {binary: true})
              else ws.send(data)
            },
            dataMessages() { return messages.filter(value => !value.startsWith('{')) },
            isClosed() { return !!closeInfo || ws.readyState === WebSocket.CLOSED },
            async waitHello() {
              await waitFor(() => messages.some(isHello))
              return messages.find(isHello)
            },
            describe() { return {readyState: ws.readyState} },
          },
        })
      })
    })
  }
  return {name: 'standalone', connect}
}

const backends = [['worker', workerBackend], ['standalone', standaloneBackend]]

function both(title, fn) {
  test(title, async t => {
    for (const [name, factory] of backends) {
      await t.test(name, async st => { await fn(factory, st) })
    }
  })
}

async function pair(factory, t, suffix, options = {}) {
  const backend = await factory(t, options)
  const roomKey = key(suffix)
  const source = options.source ?? `192.0.2.${(suffix % 200) + 1}`
  const receiver = await backend.connect({
    role: 'r', keys: [roomKey], ticket: `r-${suffix}`, device: `dev-r-${suffix}`, source,
  })
  const sender = await backend.connect({
    role: 's', keys: [roomKey], ticket: `s-${suffix}`, device: `dev-s-${suffix}`, source,
  })
  assert.equal(receiver.status, 101, `${backend.name} receiver admitted`)
  assert.equal(sender.status, 101, `${backend.name} sender admitted`)
  await Promise.all([receiver.socket.waitHello(), sender.socket.waitHello()])
  return {backend, receiver: receiver.socket, sender: sender.socket}
}

both('receiver-first rejection and sender-first exchange match across backends', async (factory, t) => {
  const {receiver, sender} = await pair(factory, t, 1)
  receiver.send('B'.repeat(44))
  assert.deepEqual(await receiver.waitClose(), {code: 1008, reason: 'invalid signal'})
  assert.deepEqual(await sender.waitClose(), {code: 1000, reason: 'gone'})

  const second = await pair(factory, t, 2)
  second.sender.send('A'.repeat(44))
  await waitFor(() => second.receiver.dataMessages().includes('A'.repeat(44)))
  second.receiver.send('B'.repeat(44))
  await waitFor(() => second.sender.dataMessages().includes('B'.repeat(44)))
  assert.deepEqual(await second.sender.waitClose(), {code: 1000, reason: 'done'})
  assert.deepEqual(await second.receiver.waitClose(), {code: 1000, reason: 'done'})
})

both('capacity, per-IP and per-device caps match across backends', async (factory, t) => {
  const limited = await factory(t, {capacity: 3})
  const opened = []
  for (let i = 0; i < 3; i++) {
    const result = await limited.connect({
      role: 's', keys: [key(100 + i)], ticket: `cap-${i}`, device: `cap-dev-${i}`,
      source: `198.51.100.${i + 1}`,
    })
    assert.equal(result.status, 101)
    opened.push(result.socket)
  }
  const refused = await limited.connect({
    role: 's', keys: [key(110)], ticket: 'cap-refused', device: 'cap-dev-refused',
    source: '198.51.100.99',
  })
  assert.equal(refused.status, 429)
  await opened[0].close()
  // A capacity refusal must not consume the ticket or replay marker.
  const retried = await limited.connect({
    role: 's', keys: [key(110)], ticket: 'cap-refused', device: 'cap-dev-refused',
    source: '198.51.100.99',
  })
  assert.equal(retried.status, 101)
  for (const socket of opened.slice(1)) await socket.close()
  await retried.socket.close()

  const perIp = await factory(t)
  for (let i = 0; i < 40; i++) {
    const result = await perIp.connect({
      role: 's', keys: [key(200 + i)], ticket: `ip-${i}`, device: `ip-dev-${i}`,
      source: '203.0.113.7',
    })
    assert.equal(result.status, 101)
  }
  const ipRefused = await perIp.connect({
    role: 's', keys: [key(299)], ticket: 'ip-refused', device: 'ip-dev-refused',
    source: '203.0.113.7',
  })
  assert.equal(ipRefused.status, 429)

  const perDevice = await factory(t)
  for (let i = 0; i < 8; i++) {
    const result = await perDevice.connect({
      role: 's', keys: [key(300 + i)], ticket: `dev-${i}`, device: 'same-device',
      source: `203.0.113.${20 + i}`,
    })
    assert.equal(result.status, 101)
  }
  const devRefused = await perDevice.connect({
    role: 's', keys: [key(399)], ticket: 'dev-refused', device: 'same-device',
    source: '203.0.113.250',
  })
  assert.equal(devRefused.status, 429)
  assert.equal(LIMITS.socketLimit, 300)
  assert.equal(LIMITS.deviceSocketLimit, 8)
  assert.equal(LIMITS.ipSocketLimit, 40)
})

both('unmatched and matched sockets expire on the shared TTL', async (factory, t) => {
  const backend = await factory(t, {timeout: 70})
  const unmatched = await backend.connect({
    role: 's', keys: [key(400)], ticket: 'ttl-unmatched', device: 'ttl-dev-1', source: '192.0.2.10',
  })
  assert.equal(unmatched.status, 101)
  assert.deepEqual(await unmatched.socket.waitClose(), {code: 1000, reason: 'expired'})

  const paired = await pair(factory, t, 401, {timeout: 70, source: '192.0.2.11'})
  const [senderClose, receiverClose] = await Promise.all([
    paired.sender.waitClose(), paired.receiver.waitClose(),
  ])
  assert.deepEqual(senderClose, {code: 1000, reason: 'expired'})
  assert.deepEqual(receiverClose, {code: 1000, reason: 'expired'})
})

both('tickets are single-use and renewal closes prior matches', async (factory, t) => {
  const backend = await factory(t)
  const first = await backend.connect({
    role: 's', keys: [key(500)], ticket: 'once-ticket', device: 'once-device', source: '192.0.2.20',
  })
  assert.equal(first.status, 101)
  const replay = await backend.connect({
    role: 's', keys: [key(500)], ticket: 'once-ticket', device: 'once-device', source: '192.0.2.20',
  })
  assert.equal(replay.status, 409)

  const initial = await pair(factory, t, 501, {source: '192.0.2.21'})
  const renewed = await initial.backend.connect({
    role: 's', keys: [key(501)], ticket: 'renew-ticket', device: 'dev-s-501', source: '192.0.2.21',
  })
  assert.equal(renewed.status, 101)
  assert.deepEqual(await initial.sender.waitClose(), {code: 1000, reason: 'renewed'})
  assert.deepEqual(await initial.receiver.waitClose(), {code: 1000, reason: 'gone'})
  assert.equal(renewed.socket.isClosed(), false)
  await renewed.socket.close()
  await first.socket.close()
})

both('signal size, malformed messages and binary frames are rejected identically', async (factory, t) => {
  for (const [suffix, payload, opts] of [
    [600, 'A'.repeat(48001), {}],
    [601, '!'.repeat(44), {}],
    [602, 'short', {}],
    [603, JSON.stringify({hello: 'world'}), {}],
    [604, 'A'.repeat(44), {binary: true}],
  ]) {
    const {receiver, sender} = await pair(factory, t, suffix, {source: `192.0.3.${(suffix % 200) + 1}`})
    sender.send(payload, opts)
    assert.deepEqual(await sender.waitClose(), {code: 1008, reason: 'invalid signal'})
    assert.deepEqual(await receiver.waitClose(), {code: 1000, reason: 'gone'})
  }
  const unmatched = await factory(t)
  const waiting = await unmatched.connect({
    role: 's', keys: [key(605)], ticket: 'unmatched-msg', device: 'unmatched-dev', source: '192.0.3.250',
  })
  waiting.socket.send('A'.repeat(44))
  assert.deepEqual(await waiting.socket.waitClose(), {code: 1008, reason: 'invalid signal'})
})

both('invalid upgrades are rejected before signaling', async (factory, t) => {
  const backend = await factory(t)
  const duplicate = await backend.connect({
    role: 's', keys: [room, room], ticket: 'dup-auth', device: 'dup-dev', source: '192.0.4.1',
  })
  assert.equal(duplicate.status, 400)
  const malformed = await backend.connect({
    auth: 'EZ x ' + room, ticket: 'bad-auth', device: 'bad-dev', source: '192.0.4.2',
  })
  assert.equal(malformed.status, 400)
  const missing = await backend.connect({
    role: 's', keys: [room], ticket: null, device: 'missing-dev', source: '192.0.4.3',
  })
  assert.equal(missing.status, 401)
  const unknown = await backend.connect({
    role: 's', keys: [room], ticket: 'not-issued', invalidTicket: true, device: 'unknown-dev', source: '192.0.4.4',
  })
  assert.equal(unknown.status, 401)
})

both('clean close notifies an unsent peer and closes cleanly', async (factory, t) => {
  const {receiver, sender} = await pair(factory, t, 700, {source: '192.0.5.1'})
  await sender.close()
  assert.deepEqual(await receiver.waitClose(), {code: 1000, reason: 'gone'})

  const backend = await factory(t)
  const lone = await backend.connect({
    role: 's', keys: [key(701)], ticket: 'clean-lone', device: 'clean-dev', source: '192.0.5.2',
  })
  await lone.socket.close()
  assert.equal(lone.socket.isClosed(), true)
})
