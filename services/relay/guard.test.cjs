const test=require('node:test')
const assert=require('node:assert/strict')
const {generateKeyPairSync,randomBytes,sign}=require('node:crypto')
const {Access}=require('./guard.cjs')
const {validatePlay,validateAndroid,hash}=require('./identity.cjs')
const {AsnSerializer,OctetString}=require('@peculiar/asn1-schema')
const {AttestationApplicationId,AttestationPackageInfo}=require('@peculiar/asn1-android')
test('Android hardware proof checks binary APK package, signer, boot state and nonce',()=>{
  const pkg='app.ezcall.android'
  const apk=new AttestationApplicationId({packageInfos:[new AttestationPackageInfo({packageName:new TextEncoder().encode(pkg).buffer,version:79})],
    signatureDigests:[Uint8Array.from(Buffer.from('e8b230b36850cb4933e36ef878cb21b0c7684b90657b39cc9e79a213b3c37a8e','hex')).buffer]})
  const desc={attestationSecurityLevel:1,keymasterSecurityLevel:1,attestationChallenge:new OctetString(Buffer.from('nonce')),
    teeEnforced:{origin:0,rootOfTrust:{verifiedBootState:0,deviceLocked:true}},
    softwareEnforced:{attestationApplicationId:new OctetString(AsnSerializer.serialize(apk))}}
  validateAndroid(desc,pkg,'nonce')
  assert.throws(()=>validateAndroid(desc,'app.ezcall.receiver','nonce'))
  assert.throws(()=>validateAndroid(desc,pkg,'wrong'))
  desc.teeEnforced.rootOfTrust.deviceLocked=false
  assert.throws(()=>validateAndroid(desc,pkg,'nonce'))
})
const {verifyTicket}=require('./ticket.mjs')
const {overflow}=require('./overflow.cjs')
const key=generateKeyPairSync('ed25519').privateKey.export({format:'pem',type:'pkcs8'})
const id=randomBytes(32).toString('base64')
const room='a'.repeat(64),auth='EZ s '+room
const ip='192.0.2.1'
function fixture(t,real=false){
  const guard=new Access(':memory:',key,real?undefined:async()=>({role:'s',key:id,method:'play'}))
  t.after(()=>guard.db.close())
  return guard
}
test('challenge and signed socket ticket each work once and only for the chosen role and room',async t=>{
  const g=fixture(t)
  const {nonce}=g.challenge(id,ip)
  const {ticket}=await g.issue({id,nonce,auth},ip)
  await assert.rejects(g.issue({id,nonce,auth},ip))
  assert.deepEqual(await g.redeem(ticket,'EZ r '+room),{status:401})
  assert.deepEqual(await g.redeem(ticket,'EZ s '+'0'.repeat(64)),{status:401})
  assert.ok((await g.redeem(ticket,auth)).device)
  assert.deepEqual(await g.redeem(ticket,auth),{status:401})
  assert.equal(await verifyTicket(ticket,auth),null)
})
test('redeem rate limits before consuming the ticket replay marker',async t=>{
  const g=fixture(t)
  const tickets=[]
  for(let i=0;i<21;i++){
    const {ticket}=await g.issue({id,nonce:g.challenge(id,ip).nonce,auth},ip)
    tickets.push(ticket)
  }
  let device
  for(let i=0;i<20;i++){
    const result=await g.redeem(tickets[i],auth)
    assert.ok(result.device)
    device ??= result.device
    assert.equal(result.device,device)
  }
  assert.deepEqual(await g.redeem(tickets[20],auth),{status:429})
  // The rate-limited call did not burn the ticket: after the window resets it redeems once.
  g.run('UPDATE limits SET expires=0')
  assert.equal((await g.redeem(tickets[20],auth)).device,device)
  assert.deepEqual(await g.redeem(tickets[20],auth),{status:401})
})
test('unverified installation, incorrect role and stale nonce get no ticket',async t=>{
  const g=fixture(t,true)
  const {nonce}=g.challenge(id,ip)
  await assert.rejects(g.issue({id,nonce,auth,platform:'android',pkg:'app.ezcall.android'},ip))
  const f=fixture(t)
  await assert.rejects(f.issue({id,nonce:f.challenge(id,ip).nonce,auth:'EZ r '+room},ip))
  const expired=f.challenge(id,ip).nonce
  f.pending.get(expired).exp=1
  await assert.rejects(f.issue({id,nonce:expired,auth},ip))
})
for(const platform of ['android','ios'])test(platform+' receiver signs a fresh challenge and cannot claim sender rights',async t=>{
  const g=fixture(t,true)
  const {privateKey,publicKey}=generateKeyPairSync('ec',{namedCurve:'prime256v1'})
  const der=publicKey.export({format:'der',type:'spki'})
  const id=hash(der).toString('base64')
  const apple=platform==='ios'
  const record=apple ? {method:'apple',role:'r',count:0,key:publicKey.export({format:'pem',type:'spki'})}
    : {method:'play',role:'r',count:0,key:der.toString('base64')}
  g.run('INSERT INTO devices VALUES(?,?,?)',hash(id).toString('hex'),JSON.stringify(record),Math.floor(Date.now()/1000)+300)
  function request(auth,counter){
    const {nonce}=g.challenge(id,ip)
    const payload=Buffer.from('ezcall/v2\n'+nonce+'\n'+id+'\n'+auth)
    let signature
    if(apple){
      const data=Buffer.concat([hash('SB858X98F2.app.xcall.relay'),Buffer.from([0,0,0,0,counter])])
      const sig=sign('sha256',hash(Buffer.concat([data,hash(payload)])),privateKey)
      // CBOR map with two byte strings in the App Attest assertion format.
      signature=Buffer.concat([Buffer.from([0xa2,0x69]),Buffer.from('signature'),Buffer.from([0x58,sig.length]),sig,
        Buffer.from([0x71]),Buffer.from('authenticatorData'),Buffer.from([0x58,data.length]),data])
    }else signature=sign('sha256',payload,privateKey)
    return g.issue({id,nonce,auth,platform,signature:signature.toString('base64'),publicKey:record.key,pkg:'app.ezcall.receiver'},ip)
  }
  const receive='EZ r '+room
  const {ticket}=await request(receive,1)
  assert.ok((await g.redeem(ticket,receive)).device)
  if(apple)await assert.rejects(request(receive,1))
  await assert.rejects(request(auth,2))
  await assert.rejects(request('sample '+'e'.repeat(32)+' turn',3))
  assert.ok((await request(receive,4)).ticket)
})
test('device admission and eight leases survive repeated requests without duplicate counts',async t=>{
  const g=fixture(t)
  for(let i=0;i<8;i++)assert.ok(g.lease('r'+i,'a'+i,'b'+i))
  assert.ok(g.lease('r0','a0','b0'))
  assert.equal(g.lease('r0','a0','other'),null)
  assert.equal(g.lease('r9','a9','b9'),null)
  for(let i=0;i<2;i++)await g.issue({id,nonce:g.challenge(id,ip).nonce,auth:'sample '+room.slice(0,32)+' turn'},ip)
  assert.equal(g.get("SELECT n FROM daily WHERE metric='calls_turn'").n,1)
  assert.equal(g.get("SELECT n FROM daily WHERE metric='turn_issued_pairs'").n,8)
})
test('TURN burst protection follows the verified pair across rooms and never offers overflow',t=>{
  const g=fixture(t)
  g.usage=()=>({udp:0,stream:64,busy:false,at:Math.floor(Date.now()/1000)})
  for(let i=0;i<12;i++) assert.equal(g.lease('r'+i,'a','b'),0)
  assert.equal(g.lease('next','a','b'),null)
  assert.equal(g.lease('next','a','c'),0)
  g.run('UPDATE limits SET expires=0')
  assert.equal(g.lease('next','a','b'),0)
})
test('live capacity follows coturn allocations, not the credential lifetime',t=>{
  const g=fixture(t),meter=require('./meter.cjs')
  const now=Math.floor(Date.now()/1000)
  const data='# TYPE turn_total_allocations gauge\nturn_total_allocations{type="UDP",protocol="udp",family="ipv4"} 4\nturn_total_allocations{type="TLS/TCP",protocol="tcp",family="ipv4"} 5'
  assert.deepEqual(meter.parse(data),{udp:4,stream:5})
  assert.throws(()=>meter.parse(''))
  assert.throws(()=>meter.parse(data+'x'))
  let live={...meter.parse(data),busy:false,at:now}
  g.usage=()=>live
  const expiry=g.lease('r','a','b')
  assert.ok(expiry>now+7000)
  assert.equal(g.lease('r','a','b'),expiry)
  assert.equal(g.lease('other','a','c'),null)
  assert.equal(g.get('SELECT count(*) n FROM holds').n,1)
  live.stream=64
  assert.equal(g.lease('x','c','d'),0)
  live.stream=0
  live.udp=96
  assert.equal(g.lease('x','c','d'),0)
  live.udp=0
  assert.equal(meter.available({...live,stream:62},0,now),true)
  assert.equal(meter.available({...live,stream:63},0,now),false)
  assert.equal(meter.available({...live,stream:32,udp:45},0,now),true)
  assert.equal(meter.available({...live,stream:32,udp:46},0,now),false)
  live.busy=true
  assert.equal(g.lease('x','c','d'),0)
  live.busy=false
  live.at=now-20
  assert.equal(g.lease('x','c','d'),null)
  live.at=now
  for(let i=1;i<20;i++)assert.ok(g.lease('x'+i,'a'+i,'b'+i))
  assert.equal(g.lease('x','c','d'),0)
  g.run('UPDATE holds SET expires=unixepoch()-1')
  assert.ok(g.lease('x','c','d'))
  assert.equal(g.get('SELECT count(*) n FROM leases').n,21)
})
test('concurrent overflow uses one usage read and reserves atomically',async t=>{
  const g=fixture(t)
  let reads=0, issued=0
  const activate=overflow(g,{TURN_ENABLED:'yes',MONTHLY_MB:1000},async()=>{reads++;return 0},async()=>{
    issued++
    return [0,1].map(i=>({username:'u'+i,credential:'test'}))
  })
  const results=await Promise.all(Array.from({length:10},(_,i)=>activate('a'+i,'b'+i,'id'+i)))
  assert.equal(reads,1)
  assert.equal(issued,4)
  assert.equal(results.filter(Boolean).length,4)
})
test('metered overflow is opt-in, checks measured usage and limits each device',async t=>{
  const g=fixture(t)
  assert.equal(overflow(g,{}),null)
  const config={TURN_ENABLED:'yes',MONTHLY_MB:1000}
  const good=async()=>[0,1].map(i=>({username:'u'+i,credential:'test'}))
  assert.equal(await overflow(g,config,async()=>800,good)('a','b','id'),null)
  const issue=overflow(g,config,async()=>0,good)
  assert.equal((await issue('a','b','id'))[1].provider,'cloudflare')
  assert.equal(await issue('a','b','id'),null)
})
test('Play Integrity requires freshness, app and device verdict and request binding',()=>{
  const pkg='app.ezcall.android',payload=Buffer.from('test')
  const result={requestDetails:{requestPackageName:pkg,requestHash:hash(payload).toString('base64url'),timestampMillis:10000},
    appIntegrity:{appRecognitionVerdict:'PLAY_RECOGNIZED',packageName:pkg,certificateSha256Digest:[Buffer.from('e8b230b36850cb4933e36ef878cb21b0c7684b90657b39cc9e79a213b3c37a8e','hex').toString('base64url')]},
    deviceIntegrity:{deviceRecognitionVerdict:['MEETS_DEVICE_INTEGRITY']}}
  validatePlay(result,pkg,payload,10000)
  assert.throws(()=>validatePlay(result,pkg,payload,160000))
  assert.throws(()=>validatePlay(result,pkg,Buffer.from('other'),10000))
  const play=Buffer.from('5ed6f3a28b3858647296e1f7cedc4c4e1f15070c8ffb22fb8b98834b58da3ab3','hex').toString('base64url')
  result.appIntegrity.certificateSha256Digest=[play]
  assert.throws(()=>validatePlay(result,pkg,payload,10000))
  const receiver='app.ezcall.receiver'
  result.appIntegrity.packageName=result.requestDetails.requestPackageName=receiver
  validatePlay(result,receiver,payload,10000)
  result.appIntegrity.certificateSha256Digest.push(randomBytes(32).toString('base64url'))
  assert.throws(()=>validatePlay(result,receiver,payload,10000))
  result.appIntegrity.certificateSha256Digest=[play]
  result.deviceIntegrity.deviceRecognitionVerdict=[]
  assert.throws(()=>validatePlay(result,receiver,payload,10000))
})
