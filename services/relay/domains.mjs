// Each hostname is an alias of one existing room namespace. Only the two public proof endpoints can reach the fixed issuer.
const origins = new Map([
  ['connect.nian.trade', 'ezcall-connect.ehsatnb.workers.dev'],
  ['connect-backup.nian.trade', 'ezcall-connect-backup.e1gszq85ysqhuo635nweegodhk-wo.workers.dev']
])

export async function forward(request, upstream = fetch, limiter) {
  const url = new URL(request.url)
  const origin = origins.get(url.hostname)
  const reject = status => new Response(null, {status})
  if (!origin || url.protocol !== 'https:' || url.port || url.search)
    return reject(404)
  if (request.method === 'POST' && ['/v2/challenge','/v2/proof'].includes(url.pathname)) {
    const ip = request.headers.get('CF-Connecting-IP')
    const length = Number(request.headers.get('Content-Length'))
    if (!ip || request.headers.get('Content-Type')?.split(';')[0] !== 'application/json' ||
        !Number.isInteger(length) || length < 2 || length > 32768 || request.headers.has('Content-Encoding'))
      return reject(400)
    if (!limiter || !(await limiter.limit({key:ip})).success) return reject(429)
    try {
      const body = await request.arrayBuffer()
      if (body.byteLength !== length) return reject(400)
      const reply = await upstream('https://signal.nian.trade' + url.pathname, {
        method:'POST', redirect:'manual', headers:{'Content-Type':'application/json'}, body,
        signal:AbortSignal.timeout(12000)
      })
      if (reply.status !== 200) return reject(reply.status >= 400 ? reply.status : 502)
      if (reply.headers.get('Content-Type')?.split(';')[0] !== 'application/json') return reject(502)
      return new Response(reply.body, {headers:{'Content-Type':'application/json','Cache-Control':'no-store'}})
    } catch { return reject(502) }
  }
  if (request.method !== 'GET') return reject(404)
  const headers = new Headers()
  if (url.pathname === '/v1/link') {
    const auth = request.headers.get('Authorization') || ''
    if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket' ||
        !/^EZ [sr] [a-f0-9]{64}( [a-f0-9]{64})?$/.test(auth)) return reject(400)
    // The destination sees a shared cross-zone IP. Give it a daily rate bucket without raw client IPs.
    const ip = request.headers.get('CF-Connecting-IP')
    if (ip) {
      const bucket = new TextEncoder().encode(Math.floor(Date.now()/86400000) + ':' + ip)
      const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bucket))
      headers.set('X-EZ-Bucket', Array.from(hash.slice(0,16), b => b.toString(16).padStart(2,'0')).join(''))
    }
    const ticket=request.headers.get('X-EZ-Ticket')
    if (!ticket || ticket.length>200) return reject(401)
    headers.set('X-EZ-Ticket',ticket)
    headers.set('Authorization', auth)
    headers.set('Upgrade', 'websocket')
    for (const name of ['Sec-WebSocket-Key', 'Sec-WebSocket-Version']) {
      if (request.headers.has(name)) headers.set(name, request.headers.get(name))
    }
  } else if (url.pathname !== '/health') return reject(404)
  try {
    const response = await upstream('https://' + origin + url.pathname, {headers, redirect:'manual'})
    if (response.status >= 300 && response.status < 400) return reject(502)
    return response
  } catch { return reject(502) }
}

export default { fetch(request, env) { return forward(request, fetch, env.PROOF_LIMIT) } }
