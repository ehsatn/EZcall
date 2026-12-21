// One signaling process. Only device authorization, budgets and pseudonymous counters persist.
'use strict'
const http = require('node:http')
const { createHmac, randomUUID } = require('node:crypto')
const { readFileSync } = require('node:fs')
const { isIP } = require('node:net')
const { WebSocketServer, WebSocket } = require('ws')
const {
  LIMITS,
  MAX_SIGNAL_FRAME_BYTES,
  createIpQuota,
  createSignalingEngine,
  parseLinkAuth,
  ticketRejection,
} = require('./signaling.mjs')

function extraRelays(file='/run/ezcall/extra-turn.json') {
  try {
    const list=JSON.parse(readFileSync(file,'utf8'))
    if (!Array.isArray(list) || !list.every(r=>
      isIP(r.ip)===4 && !/^(0|10|127|169\.254|172\.(1[6-9]|2\d|3[01])|192\.168|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])|22[4-9]|2[3-5]\d)\./.test(r.ip)
      && typeof r.secret==='string' && /^[a-f0-9]{64}$/.test(r.secret))) throw Error()
    return [...new Map(list.map(r=>[r.ip,r])).values()]
  } catch (e) {
    if (e.code!=='ENOENT') console.error('Ignoring invalid extra TURN configuration')
    return []
  }
}

function createHub({
  capacity = LIMITS.socketLimit,
  proxy = false,
  turnKey = '',
  access,
  overflow,
  extras = [],
  timeout = LIMITS.socketTtl,
  clock = Date.now,
  deviceLimit = LIMITS.deviceSocketLimit,
  ipSocketLimit = LIMITS.ipSocketLimit,
  ipBurst = LIMITS.ipBurst,
  ipWindowMs = LIMITS.ipWindowMs,
  maxIps = LIMITS.maxTrackedIps,
} = {}) {
  // A reconnect must not unlock another batch during the same lease.
  function selectRelays(room,expiry) {
    if (extras.length<=3) return extras
    const start=createHmac('sha256',turnKey).update('relays/v1/'+room+'/'+expiry)
      .digest().readUInt32BE(0)%extras.length
    return [0,1,2].map(i=>extras[(start+i)%extras.length])
  }
  const clientIp=req=>proxy ? req.headers['x-real-ip'] : req.socket.remoteAddress
  const wss = new WebSocketServer({ noServer:true, maxPayload:MAX_SIGNAL_FRAME_BYTES, perMessageDeflate:false })
  const metadata = new WeakMap()
  const socketTags = new WeakMap()
  const quota = createIpQuota({ limit: ipBurst, windowMs: ipWindowMs, maxKeys: maxIps, now: () => clock() })
  let engine
  let expiryTimer = null
  function setExpiry(at) {
    if (expiryTimer) { clearTimeout(expiryTimer); expiryTimer = null }
    if (at == null) return
    expiryTimer = setTimeout(() => {
      expiryTimer = null
      engine.expire().catch(() => {})
    }, Math.max(0, at - clock()))
    expiryTimer.unref?.()
  }
  const host = {
    now: () => clock(),
    list: () => [...wss.clients],
    listTag: tag => [...wss.clients].filter(ws => socketTags.get(ws)?.includes(tag)),
    isOpen: ws => ws.readyState === WebSocket.OPEN,
    meta: ws => metadata.get(ws) || {},
    setMeta: (ws, value) => metadata.set(ws, value),
    attach: (ws, tags) => socketTags.set(ws, tags),
    send: (ws, data) => ws.send(data, { binary: false }),
    close: (ws, code, reason) => {
      if (ws.readyState === WebSocket.OPEN) ws.close(code, reason)
      else if (ws.readyState === WebSocket.CONNECTING) ws.terminate()
    },
    uuid: randomUUID,
    setExpiry,
  }
  engine = createSignalingEngine(host, {
    limits: { socketLimit: capacity, deviceSocketLimit: deviceLimit, ipSocketLimit, socketTtl: timeout },
  })
  const server = http.createServer((req, res) => {
    if (access && (req.url==='/v2/challenge'||req.url==='/v2/proof')) {
      const ip=clientIp(req)
      return access.request(req,res,isIP(ip)?ip:null)
    }
    if (req.method !== 'GET' || req.url !== '/health') return res.writeHead(404).end()
    const status = wss.clients.size < capacity ? 200 : 503
    res.writeHead(status, {'Content-Type':'application/json','Cache-Control':'no-store'})
    res.end(JSON.stringify({version:2,direct:true,turn:!!turnKey,restricted:true,proof:true}))
  })
  server.on('upgrade', async (req, stream, head) => {
    stream.on('error',()=>stream.destroy())
    const reject = code => stream.end('HTTP/1.1 ' + code + ' Rejected\r\nConnection: close\r\nRetry-After: 30\r\nContent-Length: 0\r\n\r\n')
    const auth = req.headers.authorization || ''
    if (req.url !== '/v1/link' || req.method !== 'GET') return reject(400)
    const link = parseLinkAuth(auth)
    if (!link) return reject(400)
    const { role, keys } = link
    const ip = proxy ? req.headers['x-real-ip'] : stream.remoteAddress
    if (!isIP(ip)) return reject(400)
    if (!quota.take(ip)) return reject(429)
    if (engine.capacityStatus({ source: ip })) return reject(429)
    if (!access || !req.headers['x-ez-ticket']) return reject(401)
    try {
      const result=await access.redeem(req.headers['x-ez-ticket'],auth,({device}={})=>{
        if (stream.destroyed) return 401
        return engine.capacityStatus({ device, source: ip })
      })
      const rejected=ticketRejection(result)
      if(rejected)return reject(rejected)
      const device=typeof result==='string'?result:result?.device
      if(!device)return reject(401)
      if(stream.destroyed)return
      if(engine.capacityStatus({device,source:ip}))return reject(429)
      wss.handleUpgrade(req, stream, head, ws => {
        ws.device=device
        ws.ip=ip
        ws.retryRelay=req.headers['x-ez-relay']==='retry'
        ws.supportsExtras=req.headers['x-ez-turn']==='1'
        register(ws,role,keys,device,ip)
      })
    } catch {stream.destroy()}
  })
  function startMatch(sender, receiver, id, key) {
    let expiry=null
    try {
      access.count('matches')
      if(turnKey.length>=40 && (sender.retryRelay||receiver.retryRelay)) {
        expiry=access.lease(key,sender.device,receiver.device)
      }
    } catch { /* Direct negotiation remains available if the budget is unavailable. */ }
    const welcome=(grants=null)=>{
      if(sender.readyState!==WebSocket.OPEN || receiver.readyState!==WebSocket.OPEN)return
      const selected=expiry && (sender.supportsExtras || receiver.supportsExtras) ? selectRelays(key,expiry) : []
      for (const [index,socket] of [sender,receiver].entries()) {
        const hello={id,key}
        if (expiry) {
          // Reuse a username per device and lease so reconnects cannot multiply allocations.
          hello.username=expiry+':'+createHmac('sha256',turnKey).update(socket.device+key).digest('hex').slice(0,32)
          hello.credential=createHmac('sha1',turnKey).update(hello.username).digest('base64')
          if (socket.supportsExtras && selected.length) hello.relays=selected.map(({ip,secret})=>({
            ip, credential:createHmac('sha1',secret).update(hello.username).digest('base64')
          }))
        }
        if (grants) Object.assign(hello,grants[index])
        socket.welcomed=true
        socket.send(JSON.stringify(hello))
      }
    }
    // Only an explicit capacity denial may spend provider budget.
    if(expiry===0 && overflow && (sender.retryRelay||receiver.retryRelay))
      overflow(sender.device,receiver.device,id).then(welcome,()=>welcome())
    else welcome()
  }
  function register(ws, role, keys, device, ip) {
    ws.seen = true
    ws.on('error',()=>ws.terminate())
    ws.on('pong',()=>{ws.seen=true})
    ws.on('ping',()=>{
      if(Date.now()-(ws.lastPing||0)<1000)ws.terminate()
      ws.lastPing=Date.now()
    })
    ws.on('close',()=>{
      engine.close(ws)
    })
    ws.on('message',(data,binary)=>{
      if (binary) return engine.signal(ws, null)
      engine.signal(ws, data.toString('latin1'))
    })
    const matched=engine.register({socket: ws, role, keys, device, source: ip})
    engine.scheduleExpiry().catch(()=>{})
    if (matched) startMatch(matched.sender, matched.receiver, matched.id, matched.key)
  }
  const clockTimer=setInterval(()=>{
    quota.prune()
    for (const ws of wss.clients) {
      if (!ws.seen) {ws.terminate(); continue}
      ws.seen=false
      if (ws.readyState === WebSocket.OPEN) ws.ping()
    }
  },40000)
  clockTimer.unref()
  server.on('close',()=>{
    clearInterval(clockTimer)
    if (expiryTimer) { clearTimeout(expiryTimer); expiryTimer = null }
  })
  return {server, wss}
}
module.exports={createHub,extraRelays}
if (require.main === module) {
  const proxy = process.env.EZ_PROXY === '1'
  const turnKey = process.env.EZ_TURN_KEY_FILE ? readFileSync(process.env.EZ_TURN_KEY_FILE,'utf8').trim() : ''
  const {Access}=require('./guard.cjs')
  const usage=process.env.EZ_TURN_METER==='1'?require('./meter.cjs').snapshot:null
  const access=new Access('/state/access.sqlite',readFileSync('/run/ezcall/signer.pem'),undefined,usage)
  setInterval(()=>access.clean(),60000).unref()
  const {overflow}=require('./overflow.cjs')
  createHub({proxy,turnKey,access,extras:extraRelays(),overflow:overflow(access)}).server.listen(8841,proxy?'0.0.0.0':'127.0.0.1')
}
