'use strict'
const {DatabaseSync}=require('node:sqlite')
const {randomBytes,sign,createPrivateKey,createPublicKey,webcrypto}=require('node:crypto')
const {verifyTicket}=require('./ticket.mjs')
const meter=require('./meter.cjs')
const {hash,verifyDevice}=require('./identity.cjs')
const digest=s=>hash(s).toString('hex')
const random=n=>randomBytes(n).toString('hex')
const time=()=>Math.floor(Date.now()/1000)
const fail=(code=403)=>{throw Object.assign(Error('rejected'),{status:code})}
const day=now=>new Date(now*1000).toISOString().slice(0,10)
const link=/^EZ [sr] [a-f0-9]{64}( [a-f0-9]{64})?$/
const sample=/^sample ([a-f0-9]{32}) (direct|turn|unknown)$/
class Access {
  constructor(file,signer,check=verifyDevice,usage=null){
    this.usage=usage
    this.db=new DatabaseSync(file)
    this.signer=createPrivateKey(signer)
    this.public=webcrypto.subtle.importKey('spki',createPublicKey(this.signer).export({format:'der',type:'spki'}),'Ed25519',false,['verify'])
    this.check=check
    this.pending=new Map()
    this.busy=0
    this.db.exec(`PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL; PRAGMA busy_timeout=1000;
      CREATE TABLE IF NOT EXISTS devices(id TEXT PRIMARY KEY, entry TEXT, expires INTEGER);
      CREATE TABLE IF NOT EXISTS used(id TEXT PRIMARY KEY,expires INTEGER);
      CREATE TABLE IF NOT EXISTS limits(id TEXT PRIMARY KEY,n INTEGER,expires INTEGER);
      CREATE TABLE IF NOT EXISTS leases(room TEXT PRIMARY KEY,a TEXT,b TEXT,expires INTEGER);
      CREATE TABLE IF NOT EXISTS holds(room TEXT PRIMARY KEY,expires INTEGER);
      CREATE INDEX IF NOT EXISTS lease_a ON leases(a);
      CREATE INDEX IF NOT EXISTS lease_b ON leases(b);
      CREATE TABLE IF NOT EXISTS calls(event TEXT PRIMARY KEY,day TEXT,path TEXT);
      CREATE TABLE IF NOT EXISTS daily(day TEXT,metric TEXT,n INTEGER,PRIMARY KEY(day,metric));`)
    this.clean()
  }
  get(sql,...args){return this.db.prepare(sql).get(...args)}
  run(sql,...args){return this.db.prepare(sql).run(...args)}
  clean(){
    const now=time()
    for(const table of ['devices','used','limits','leases','holds'])this.run('DELETE FROM '+table+' WHERE expires<=?',now)
    this.run('DELETE FROM calls WHERE day<?',day(now-2*86400))
    this.run('DELETE FROM daily WHERE day<?',day(now-90*86400))
    for (const [k,v] of this.pending) if(v.exp<=now)this.pending.delete(k)
    this.nextClean=now+60
  }
  count(metric,amount=1){
    this.run('INSERT INTO daily VALUES(?,?,?) ON CONFLICT(day,metric) DO UPDATE SET n=n+excluded.n',day(time()),metric,amount)
  }
  take(key,cap,seconds){
    const t=time()
    const result=this.get(`INSERT INTO limits VALUES(?,1,?) ON CONFLICT(id) DO UPDATE SET
      n=CASE WHEN expires<=? THEN 1 ELSE n+1 END, expires=CASE WHEN expires<=? THEN excluded.expires ELSE expires END RETURNING n`,
      digest(key),t+seconds,t,t)
    return result.n<=cap
  }
  lookup(id){
    const row=this.get('SELECT entry FROM devices WHERE id=? AND expires>?',digest(id),time())
    return row?JSON.parse(row.entry):null
  }
  challenge(id,ip){
    if(time()>=this.nextClean)this.clean()
    if(this.pending.size>=2048 || !this.take('challenge'+ip,90,60))fail(429)
    if(typeof id!=='string'||(id!==''&&!/^[A-Za-z0-9+/]{43}=$/.test(id)))fail(400)
    const nonce=random(24)
    this.pending.set(nonce,{id,exp:time()+120})
    return {nonce,known:!!id && !!this.lookup(id)}
  }
  async issue(input,ip){
    const {nonce,id,auth}=input
    const challenge=this.pending.get(nonce)
    this.pending.delete(nonce)
    if(!challenge || challenge.exp<=time() || (challenge.id && challenge.id!==id))fail(401)
    if(typeof id!=='string'||!/^[A-Za-z0-9+/]{43}=$/.test(id)||typeof auth!=='string'||auth.length>140)fail()
    const event=sample.exec(auth)
    if(!event&&!link.test(auth))fail()
    const saved=this.lookup(id)
    if(this.busy>=12 || !this.take('proof'+ip,90,60) || (!saved&&!this.take('new'+ip,12,60)))fail(429)
    const payload=Buffer.from('ezcall/v2\n'+nonce+'\n'+id+'\n'+auth)
    this.busy++
    let record
    try {
      record=await this.check(input,payload,saved,()=>this.take('google'+day(time()),8000,86400))
    } catch (error) {
      // Only count the local validation stage, never the challenge, credential or request body.
      const stage=[...String(error?.stack).matchAll(/identity\.cjs:(\d+):/g)].slice(0,3).map(m=>m[1]).join('_') || 'unknown'
      const appleLine=input.platform==='ios' && String(error?.stack)
        .match(/node-app-attest[/\\]src[/\\]verify(Attestation|Assertion)\.js:(\d+):/)
      if(appleLine)this.count('rejected_apple_'+appleLine[1]+'_'+appleLine[2])
      else this.count('rejected_stage_'+stage)
      fail()
    } finally { this.busy-- }
    if(record.role!==(event?'s':auth[3]))fail()
    const current=this.lookup(id)
    if(current && (current.key!==record.key || (record.method==='apple' && record.count<=current.count)))fail(409)
    const device=digest(id).slice(0,32)
    if(!this.take('device'+device,40,60))fail(429)
    if(!current && this.get('SELECT count(*) n FROM devices').n>=50000)fail(429)
    if(!current || record.method==='apple'){
      const expiry=time()+(record.method==='play'?86400:90*86400)
      this.run('INSERT OR REPLACE INTO devices VALUES(?,?,?)',digest(id),JSON.stringify(record),expiry)
      if(!current)this.count('enrolled_'+record.method)
    }
    if(event){
      if(!this.take('calls'+device,120,3600))fail(429)
      const key=digest(device+event[1]),path=event[2]
      const prev=this.get('SELECT path FROM calls WHERE event=?',key)
      if(!prev){
        this.run('INSERT INTO calls VALUES(?,?,?)',key,day(time()),path)
        this.count('calls_'+path)
      }
      return {accepted:true}
    }
    const prefix='v2.'+(time()+120)+'.'+random(16)+'.'+device
    const signature=sign(null,Buffer.from(prefix+'\n'+auth),this.signer)
    return {ticket:prefix+'.'+signature.toString('base64url')}
  }
  async redeem(ticket,auth,admit){
    const proof=await verifyTicket(ticket,auth,this.public)
    if(!proof)return {status:401}
    // Check the per-device open budget before consuming the single-use replay marker:
    // a rate-limited client must still be able to use the ticket after backing off.
    if(!this.take('open'+proof.device,20,60))return {status:429}
    // Capacity admission also runs before consuming the replay marker so a client
    // refused for capacity can retry with the same still-valid ticket.
    if(admit){
      const denied=await admit({device:proof.device})
      if(denied)return {status:denied}
    }
    if(!this.run('INSERT OR IGNORE INTO used VALUES(?,?)',proof.id,proof.expires).changes){
      const result={status:401}
      Object.defineProperty(result,'replay',{value:true,enumerable:false})
      return result
    }
    return {device:proof.device}
  }
  lease(room,a,b){
    if(!a || !b || a===b)return null
    const key=digest(room), now=time()
    const old=this.get('SELECT * FROM leases WHERE room=? AND expires>?',key,now)
    if(old && (old.a!==a || old.b!==b || old.expires<=now+90))return null
    if(!old && this.get('SELECT room FROM leases WHERE expires>? AND (a=? OR b=?)',now,a,b))return null
    // Throttle bursts before capacity checks so denial cannot trigger paid overflow.
    if(!this.take('turn-retry:'+a+':'+b,12,60)){
      this.count('turn_retry_throttled')
      return null
    }
    if(this.usage){
      const live=this.usage()
      const current=this.get('SELECT expires FROM holds WHERE room=? AND expires>?',key,now)
      const pending=this.get('SELECT count(*) n FROM holds WHERE expires>?',now).n
      if(!meter.valid(live,now)){
        this.count('turn_meter_unavailable')
        return null
      }
      if(!current && !meter.available(live,pending,now)){
        this.count('turn_declined_capacity')
        return 0
      }
      // The short hold covers both peers gathering ICE. After it expires,
      // only actual coturn allocations consume capacity. Reuse credentials
      // for this pair to prevent a reconnect from multiplying user quotas.
      if(!current)this.run('INSERT OR REPLACE INTO holds VALUES(?,?)',key,now+35)
    }else if(!old && this.get('SELECT count(*) n FROM leases WHERE expires>?',now).n>=8){
      this.count('turn_declined_capacity')
      return null
    }
    if(old)return old.expires
    const expiry=now+7200
    this.run('INSERT OR REPLACE INTO leases VALUES(?,?,?,?)',key,a,b,expiry)
    this.count('turn_issued_pairs')
    return expiry
  }
  async request(req,res,ip){
    const reply=(status,data)=>{if(!res.destroyed)res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'}).end(JSON.stringify(data))}
    try {
      if(!ip || req.method!=='POST' || req.headers['content-type']?.split(';')[0]!=='application/json')fail(400)
      let n=0
      const chunks=[]
      for await(const part of req){n+=part.length;if(n>32768)fail(413);chunks.push(part)}
      const input=JSON.parse(Buffer.concat(chunks).toString())
      if(req.url==='/v2/challenge')reply(200,this.challenge(input.id,ip))
      else if(req.url==='/v2/proof')reply(200,await this.issue(input,ip))
      else fail(404)
    } catch(e){reply(e?.status||403,{accepted:false})}
  }
}
module.exports={Access}
