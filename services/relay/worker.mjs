import {configure,rollover,admission,charge,fits,reserve,active,observe} from './pool.mjs'

import {verifyTicket} from './ticket.mjs'
import {createSignalingEngine,parseLinkAuth} from './signaling.mjs'
const fail = status => new Response(null, {status})
const json = value => Response.json(value, {headers:{'Cache-Control':'no-store'}})
const encoder = new TextEncoder()
const hex = data => Array.from(new Uint8Array(data), b => b.toString(16).padStart(2,'0')).join('')
async function boundedText(request, limit) {
  const reader = request.body?.getReader()
  if (!reader) return ''
  const chunks = []
  let size = 0
  try {
    for (;;) {
      const {done, value} = await reader.read()
      if (done) break
      size += value.byteLength
      if (size > limit) {
        await reader.cancel().catch(() => {})
        throw Error('Body too large')
      }
      chunks.push(value)
    }
  } finally {
    reader.releaseLock?.()
  }
  const bytes = new Uint8Array(size)
  let offset = 0
  for (const chunk of chunks) {
    bytes.set(chunk, offset)
    offset += chunk.byteLength
  }
  return new TextDecoder().decode(bytes)
}
async function sign(secret, text) {
  if (!secret || secret.length < 40) throw Error('Missing relay authentication')
  const k = await crypto.subtle.importKey('raw', encoder.encode(secret),{name:'HMAC', hash:'SHA-256'},false,['sign'])
  return hex(await crypto.subtle.sign('HMAC', k, encoder.encode(text)))
}
function same(a,b) {
  if (!a || !b || a.length !== b.length) return false
  let diff=0
  for (let i=0;i<a.length;i++) diff |= a.charCodeAt(i)^b.charCodeAt(i)
  return diff===0
}

const turnReady = env => env.TURN_ENABLED === 'yes' && !!env.TURN_KEY_ID && !!env.TURN_TOKEN &&
  !!env.ANALYTICS_TOKEN && /^[a-f0-9]{32}$/.test(env.ACCOUNT_ID || '')

// No phone identifiers are needed to measure the team's monthly relay usage.
export async function monthlyUsage(env, date) {
  if (!turnReady(env)) throw Error('TURN disabled')
  const query = `{viewer{accounts(filter:{accountTag:"${env.ACCOUNT_ID}"}){
    callsTurnUsageAdaptiveGroups(filter:{date_geq:"${date.slice(0,7)}-01",date_leq:"${date}"},limit:1){
      sum{egressBytes}
    }
  }}}`
  const res = await fetch('https://api.cloudflare.com/client/v4/graphql',{
    method:'POST',redirect:'error',signal:AbortSignal.timeout(3200),
    headers:{Authorization:'Bearer '+env.ANALYTICS_TOKEN,'Content-Type':'application/json'},
    body:JSON.stringify({query})
  })
  if (!res.ok) throw Error('Analytics unavailable')
  const result=await res.json()
  const rows=result.data?.viewer?.accounts?.[0]?.callsTurnUsageAdaptiveGroups
  if (result.errors?.length || !Array.isArray(rows)) throw Error('Invalid measurements')
  const bytes=rows.length ? rows[0]?.sum?.egressBytes : 0
  if (!Number.isSafeInteger(bytes) || bytes<0) throw Error('Invalid egress')
  return Math.ceil(bytes/1000000)
}
// Matching a public rendezvous alone does not grant paid bandwidth.
// A private installation verifier can authorize rooms without user setup.
export async function authorizedRoom(env,key) {
  if (!/^[a-f0-9]{64}$/.test(key)) return false
  if (same(env.TURN_TEST_ROOM,key)) return true
  if (!env.ENTITLEMENTS) return false
  try {
    const response=await env.ENTITLEMENTS.fetch('https://internal/authorize',{
      method:'POST',body:key,redirect:'error',signal:AbortSignal.timeout(2000)
    })
    return response.status===204
  } catch { return false }
}
export async function provision(request,env) {
  if (!turnReady(env) || !env.ISSUER_SECRET) return fail(403)
  const challenge = request.headers.get('X-Session') || ''
  if (!/^\d{13}:[a-f0-9-]{36}$/.test(challenge) || Math.abs(Date.now()-Number(challenge.slice(0,13)))>15000 ||
      !same(request.headers.get('Authorization'), 'Bearer '+await sign(env.ISSUER_SECRET,challenge))) return fail(403)
  return json(await mint(env,challenge))
}

export async function mint(env,challenge) {
  const grants = await Promise.all(['s','r'].map(async side=>{
    const response = await fetch('https://rtc.live.cloudflare.com/v1/turn/keys/'+encodeURIComponent(env.TURN_KEY_ID)+'/credentials/generate-ice-servers',{
      method:'POST', redirect:'error', signal:AbortSignal.timeout(4500),
      headers:{'Authorization':'Bearer '+env.TURN_TOKEN,'Content-Type':'application/json'},
      body:JSON.stringify({ttl:7200,customIdentifier:side+'-'+challenge.slice(14)})
    })
    if (!response.ok) throw Error('TURN provisioning unavailable')
    const {iceServers} = await response.json()
    const rows = Array.isArray(iceServers) ? iceServers : [iceServers]
    const entry = rows.find(v=>v?.username && v?.credential)
    if (!entry) throw Error('Missing credentials')
    return {username:entry.username,credential:entry.credential}
  }))
  return grants
}

export function limitKey(headers) {
  const ip = headers.get('CF-Connecting-IP') || 'unknown'
  const bucket = headers.get('X-EZ-Bucket')
  if (ip === '2a06:98c0:3600::103' && headers.get('CF-Worker') === 'nian.trade' &&
      /^[a-f0-9]{32}$/.test(bucket || '')) return 'nian:' + bucket
  return ip
}

export default {
  async fetch(req,env) {
    const path = new URL(req.url).pathname
    if (path === '/health' && req.method==='GET') return json({version:1,direct:true,turn:turnReady(env)})
    if (path === '/v1/issue' && req.method==='POST') {
      try { return await provision(req,env) } catch { return fail(503) }
    }
    if (!env.POOL || !env.HUB) return fail(404)
    if (path === '/v1/status' || path === '/v1/usage') {
      if (!env.ADMIN || env.ADMIN.length<40 || !same(req.headers.get('Authorization'),'Bearer '+env.ADMIN)) return fail(403)
    } else if (path === '/v1/link') {
      if (req.method!=='GET'|| req.headers.get('Upgrade')?.toLowerCase()!=='websocket' ||
          !parseLinkAuth(req.headers.get('Authorization')||'')) return fail(400)
      if (!req.headers.has('X-EZ-Ticket')) return fail(401)
      if (!env.LIMITER || !(await env.LIMITER.limit({key:limitKey(req.headers)})).success)
        return fail(429)
      if (!await verifyTicket(req.headers.get('X-EZ-Ticket'),req.headers.get('Authorization'))) return fail(401)
    } else return fail(404)
    return env.HUB.get(env.HUB.idFromName('ezcall-v1')).fetch(req)
  }
}

export class Hub {
  constructor(ctx, env, options = {}) {
    this.ctx=ctx
    this.env=env
    this.clock=options.clock || (()=>Date.now())
    this.engine=createSignalingEngine({
      now: () => this.clock(),
      list: () => ctx?.getWebSockets?.() || [],
      listTag: tag => ctx?.getWebSockets?.(tag) || [],
      isOpen: socket => socket?.readyState === 1,
      meta: socket => socket?.deserializeAttachment?.() || {},
      setMeta: (socket, meta) => socket.serializeAttachment(meta),
      attach: (socket, tags) => ctx?.acceptWebSocket?.(socket, tags),
      send: (socket, data) => socket.send(data),
      close: (socket, code, reason) => socket.close(code, reason),
      uuid: () => crypto.randomUUID(),
      setExpiry: async at => {
        const storage=ctx?.storage
        if (typeof storage?.setAlarm !== 'function') return
        if (at == null) {
          if (typeof storage.deleteAlarm === 'function') await storage.deleteAlarm()
          return
        }
        await storage.setAlarm(at)
      }
    }, options)
    this.pool=configure(env.POOL)
    if (!turnReady(env))
      this.pool.servers = this.pool.servers.filter(s => s.origin !== 'local')
    const sql=ctx?.storage?.sql
    if (sql) {
      const init=()=>{
        sql.exec('CREATE TABLE IF NOT EXISTS redeemed (id TEXT PRIMARY KEY, expires INTEGER)')
        sql.exec('CREATE INDEX IF NOT EXISTS expiry ON redeemed(expires)')
      }
      if (typeof ctx.blockConcurrencyWhile === 'function')
        ctx.blockConcurrencyWhile(async () => { init() })
      else init()
    }
  }
  verifyRequest(ticket, auth) {
    return verifyTicket(ticket, auth)
  }
  async scheduleAlarm() {
    await this.engine.scheduleExpiry()
  }
  async alarm() {
    await this.engine.expire()
  }
  change(fn) {
    const store=this.ctx.storage
    return store.transactionSync(()=>{
      const now=Date.now(), state=rollover(store.kv.get('ledger')||{},now)
      const result=fn(state,now)
      if (result !== false && result !== null) store.kv.put('ledger',state)
      return result
    })
  }
  async fetch(req) {
    const path = new URL(req.url).pathname
    if (path==='/v1/usage') {
      if (req.method!=='POST') return fail(400)
      try {
        const report=JSON.parse(await boundedText(req,1024))
        this.change(state=>observe(this.pool,state,report))
        return fail(204)
      } catch { return fail(400) }
    }
    if (path==='/v1/status') {
      const now=Date.now(), state=rollover(this.ctx.storage.kv.get('ledger')||{},now)
      const accepting=fits(this.pool,state,this.pool.hub,admission)
      const pending={s:0,r:0,negotiating:0}
      for (const w of this.ctx.getWebSockets()) {
        if(w.readyState!==1) continue
        const a=w.deserializeAttachment()
        pending[a.id?'negotiating':a.role]++
      }
      return json({...state,pending,accepting,active:accepting?active(this.pool,state,now).map(s=>s.name):[]})
    }
    const auth=req.headers.get('Authorization')
    const proof=await this.verifyRequest(req.headers.get('X-EZ-Ticket'),auth)
    if (!proof) return fail(401)
    const link=parseLinkAuth(auth)
    if (!link) return fail(400)
    const {role, keys}=link
    const sql=this.ctx.storage.sql
    const nowSec=Math.floor(this.clock()/1000)
    if (!this.lastClean || nowSec-this.lastClean>180) {
      sql.exec('DELETE FROM redeemed WHERE expires <= ?',nowSec)
      this.lastClean=nowSec
    }
    const source=limitKey(req.headers)
    if (this.engine.capacityStatus({device:proof.device, source})) return fail(429)
    const permitted=this.change(state=>{
      if (!fits(this.pool,state,this.pool.hub,admission)) return false
      // Commit the replay marker and its budget reservation together.
      if (!sql.exec('INSERT OR IGNORE INTO redeemed VALUES (?,?)',proof.id,proof.expires).rowsWritten) return null
      charge(state,this.pool.hub,admission)
      state.admitted ??= {s:0,r:0}
      state.admitted[role]++
      return true
    })
    if (permitted===null) return fail(409)
    if (!permitted) return new Response(null,{status:429,headers:{
      'Retry-After':String(Math.ceil((86400000-Date.now()%86400000)/1000))
    }})
    const [client,socket]=Object.values(new WebSocketPair())
    const matched=this.engine.register({socket, role, keys, device:proof.device, source})
    if (matched) this.ctx.waitUntil(this.start([matched.sender, matched.receiver], matched.id, matched.key))
    await this.scheduleAlarm()
    return new Response(null,{status:101,webSocket:client})
  }
  async syncUsage() {
    const now=Date.now()
    const previous=this.ctx.storage.kv.get('ledger')
    const date=new Date(now).toISOString().slice(0,10)
    if (previous?.date===date && now-previous.checkedAt<300000) return
    if (!this.pendingUsage) {
      this.pendingUsage=monthlyUsage(this.env,date).then(turnMB=>{
        this.change(state=>{
          observe(this.pool,state,{date,account:this.pool.hub,usage:{turnMB}})
          state.checkedAt=now
        })
      }).finally(()=>{this.pendingUsage=null})
    }
    await this.pendingUsage
  }
  async start(sockets,id,key) {
    let grants=[{},{}]
    const authorized=this.pool.servers.length>0 && await authorizedRoom(this.env,key)
    for (let attempt=0;authorized && attempt<Math.min(3,this.pool.servers.length);attempt++) {
      if (sockets.some(w=>w.readyState!==1)) return
      if (this.pool.servers.some(s=>s.origin==='local' && s.enabled!==false)) {
        try { await this.syncUsage() } catch { break }
      }
      const s=this.change((state,now)=>reserve(this.pool,state,now))
      if (!s) break
      try {
        const challenge=Date.now()+':'+id
        if (s.origin === 'local') {
          grants = await mint(this.env,challenge)
          break
        }
        const result=await fetch(s.origin+'/v1/issue',{method:'POST',redirect:'error',signal:AbortSignal.timeout(6000),
          headers:{'X-Session':challenge,Authorization:'Bearer '+await sign(this.env[s.secret],challenge)}})
        if (!result.ok) throw Error()
        const ice=await result.json()
        if (!Array.isArray(ice)||ice.length!==2||ice.some(v=>!v.username||!v.credential)) throw Error()
        grants=ice.map(({username,credential})=>({username,credential}))
        break
      } catch { this.change((state,now)=>{state.failures[s.name]=now+300000}) }
    }
    sockets.forEach((w,index)=>{
      if (w.readyState===1) w.send(JSON.stringify({id,key,...grants[index]}))
    })
  }
  webSocketMessage(ws,data) {
    this.engine.signal(ws,data)
  }
  webSocketClose(ws) {
    this.engine.close(ws)
    if (ws.readyState<2) ws.close(1000)
  }
  webSocketError(ws) {this.webSocketClose(ws)}
}
