const {createHub,extraRelays}=require('./standalone.cjs')
const {test}=require('node:test')
const {once}=require('node:events')
const assert=require('node:assert/strict')
const WebSocket=require('ws')
const {createHmac}=require('node:crypto')
const room='e'.repeat(64), other='f'.repeat(64)
async function setup(t, config={}) {
  const access=config.access ?? {redeem:async(t,auth)=>t==='fixture'?auth[3]:null,count(){},
    lease:key=>config.full?0:config.allow?.(key)?(config.expiry ?? Math.floor(Date.now()/1000)+7200):null}
  const {server,wss}=createHub({...config,access})
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  const port=server.address().port
  t.after(()=>{ for (const ws of wss.clients) ws.terminate();server.close() })
  return (auth,t='fixture',retry=true,modern=false)=>new WebSocket('ws://127.0.0.1:'+port+'/v1/link',{headers:{authorization:auth,'X-EZ-Ticket':t,...(retry?{'X-EZ-Relay':'retry'}:{}),...(modern?{'X-EZ-Turn':'1'}:{})}})
}
test('large TURN pools distribute leases but pin both peers across reconnects',async t=>{
  const fs=require('node:fs')
  const file=require('node:path').join(require('node:os').tmpdir(),require('node:crypto').randomUUID())
  const pool=Array.from({length:10},(_,i)=>({ip:'203.0.113.'+(i+1),secret:'b'.repeat(64)}))
  fs.writeFileSync(file,JSON.stringify([...pool,pool[0]]),{flag:'wx'})
  t.after(()=>fs.unlinkSync(file))
  const extras=extraRelays(file)
  assert.deepEqual(extras,pool)
  const open=await setup(t,{turnKey:'a'.repeat(64),allow:()=>true,extras,expiry:1800000000})
  const seen=new Set()
  let first
  for(let i=0;i<=25;i++){
    const key=(i%25).toString(16).padStart(64,'0')
    const peers=['s','r'].map(r=>open('EZ '+r+' '+key,'fixture',true,true))
    const [a,b]=(await Promise.all(peers.map(ws=>once(ws,'message')))).map(msg=>JSON.parse(msg[0]).relays.map(r=>r.ip))
    assert.deepEqual(a,b)
    assert.equal(new Set(a).size,3)
    if(i===0)first=a
    if(i===25)assert.deepEqual(a,first)
    a.forEach(ip=>seen.add(ip))
    peers.forEach(ws=>ws.close())
  }
  assert.deepEqual(seen,new Set(pool.map(r=>r.ip)))
})
test('only capable peers with a lease get separately signed TURN endpoints',async t=>{
  const secret='b'.repeat(64), ip='203.0.113.1'
  for(const retry of [true,false]){
    const open=await setup(t,{turnKey:'a'.repeat(64),allow:()=>true,extras:[{ip,secret}]})
    const sockets=['s','r'].map(r=>open('EZ '+r+' '+room,'fixture',retry,r==='s'))
    const [modern,legacy]=await Promise.all(sockets.map(async ws=>JSON.parse((await once(ws,'message'))[0])))
    assert.equal(legacy.relays,undefined)
    if(retry){
      assert.deepEqual(modern.relays,[{ip,credential:createHmac('sha1',secret).update(modern.username).digest('base64')}])
      assert.notEqual(modern.credential,modern.relays[0].credential)
      assert.ok(legacy.credential)
    } else assert.equal(modern.relays,undefined)
  }
})
test('only explicit capacity denials on a retry can reach metered overflow',async t=>{
  for(const [full,retry] of [[false,true],[true,false],[true,true]]){
    let issued=0
    const open=await setup(t,{full,turnKey:'a'.repeat(64),overflow:async()=>{
      issued++
      return [0,1].map(i=>({provider:'cloudflare',username:'u'+i,credential:'test'}))
    }})
    const peers=['s','r'].map(r=>open('EZ '+r+' '+room,'fixture',retry))
    const [a,b]=await Promise.all(peers.map(async ws=>JSON.parse((await once(ws,'message'))[0])))
    assert.equal(issued,full && retry?1:0)
    assert.equal(a.provider,issued?'cloudflare':undefined)
    assert.equal(b.username,issued?'u1':undefined)
  }
})
test('duplicate room rejected and global socket bound enforced',async t=>{
  const open=await setup(t,{capacity:1})
  async function rejection(auth) {
    const ws=open(auth)
    const [,res]=await once(ws,'unexpected-response')
    res.resume()
    return res.statusCode
  }
  assert.equal(await rejection('EZ r '+room+' '+room),400)
  const [,denied]=await once(open('EZ r '+room,'forged'),'unexpected-response')
  assert.equal(denied.statusCode,401)
  denied.resume()
  await once(open('EZ r '+room),'open')
  assert.equal(await rejection('EZ s '+room),429)
})
for (const allowed of [true,false]) test('two-key match and restricted credentials, allowed='+allowed,async t=>{
  const turnKey='x'.repeat(64)
  const open=await setup(t,{turnKey,allow:key=>allowed && key===room})
  const receiver=open('EZ r '+other+' '+room)
  const sender=open('EZ s '+room)
  const [a,b]=await Promise.all([receiver,sender].map(async ws=>JSON.parse((await once(ws,'message'))[0])))
  assert.equal(a.id,b.id)
  assert.equal(a.key,room)
  if (allowed) {
    assert.notEqual(a.username,b.username)
    assert.equal(a.credential,createHmac('sha1',turnKey).update(a.username).digest('base64'))
  } else assert.equal(a.username,undefined)
  receiver.send('a'.repeat(44))
  assert.equal((await once(receiver,'close'))[0],1008)
})
test('a receiver must wait for the sender before signaling',async t=>{
  const open=await setup(t)
  const receiverFirst=open('EZ r '+room)
  const senderFirst=open('EZ s '+room)
  await Promise.all([once(receiverFirst,'message'),once(senderFirst,'message')])
  receiverFirst.send('b'.repeat(44))
  assert.equal((await once(receiverFirst,'close'))[0],1008)
  const sender2=open('EZ s '+other)
  const receiver2=open('EZ r '+other)
  await Promise.all([once(receiver2,'message'),once(sender2,'message')])
  sender2.send('a'.repeat(44))
  assert.equal((await once(receiver2,'message'))[0].toString(),'a'.repeat(44))
  receiver2.send('b'.repeat(44))
  assert.equal((await once(sender2,'message'))[0].toString(),'b'.repeat(44))
})
test('ticket redemption distinguishes rate limiting from an invalid ticket',async t=>{
  for(const [status,expected] of [[429,429],[401,401]]){
    const open=await setup(t,{access:{redeem:async()=>({status}),count(){},lease:()=>null}})
    const ws=open('EZ s '+room)
    const [,res]=await once(ws,'unexpected-response')
    res.resume()
    assert.equal(res.statusCode,expected)
  }
})
test('unmatched and matched sockets expire at the hub deadline',async t=>{
  const open=await setup(t,{timeout:150})
  const within=(ws,ms)=>Promise.race([
    once(ws,'close').then(()=>true),
    new Promise(resolve=>setTimeout(()=>resolve(false),ms))
  ])
  const unmatched=open('EZ s '+room)
  await once(unmatched,'open')
  assert.equal(await within(unmatched,600),true)
  const peers=['s','r'].map(role=>open('EZ '+role+' '+other))
  await Promise.all(peers.map(ws=>once(ws,'message')))
  assert.deepEqual(await Promise.all(peers.map(ws=>within(ws,600))),[true,true])
})
