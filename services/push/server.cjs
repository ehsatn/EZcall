'use strict';

const {createHash, createHmac, createPrivateKey, KeyObject, randomBytes, randomUUID, sign} = require('node:crypto');
const {readFileSync} = require('node:fs');
const {modelPath, modelHandler} = require('./model.cjs');
const http = require('node:http');
const http2 = require('node:http2');
const {DatabaseSync} = require('node:sqlite');
const {connectionReports} = require('./reports.cjs');
const {RateLimiter, clientKey, takeAll} = require('./limits.cjs');

const second = 1000;
const minute = 60_000;
const day = 1440 * minute;
const routeLifetime = 30 * day;
const routesPerToken = 16;
const maxBodyBytes = 1024;
const routePattern = /^[a-f0-9]{64}$/;
const tokenPattern = /^(?:[a-f0-9]{2}){16,256}$/;
const uuidPattern = /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/;
const environments = new Set(['production', 'sandbox']);
const apnsHosts = {production: 'https://api.push.apple.com', sandbox: 'https://api.sandbox.push.apple.com'};

const defaults = {
    maxRoutes: 10_000,
    // Routes created from one IPv4 address or IPv6 /64 that have never received a push.
    routesPerClient: 64,
    // Registrations and revocations per client network: a burst of 20, then one per minute.
    registrationBurst: 20,
    registrationsPerMinute: 1,
    // Global APNs request budget shared by all routes.
    apnsPerSecond: 50,
    apnsBurst: 200,
    maxCalls: 200_000,
    // A token APNs rejected cannot be registered again during this period.
    tombstone: 10 * minute,
    // Trust X-Forwarded-For from a reverse proxy on the same host unless TRUST_PROXY says otherwise.
    trustProxy: 'loopback',
};

const log = (event, fields = {}) => console.info(JSON.stringify({event, ...fields}));
// Error class and code only. Tokens, bearers and route IDs never go in logs.
const errorClass = error => error?.code ?? error?.name ?? 'Error';

function migrate(database) {
    database.exec(`
        CREATE TABLE IF NOT EXISTS routes (
          id TEXT PRIMARY KEY, token TEXT NOT NULL, expires INTEGER NOT NULL, generation TEXT);
        CREATE INDEX IF NOT EXISTS routes_by_token ON routes(token);
        CREATE TABLE IF NOT EXISTS calls (route TEXT NOT NULL, id TEXT NOT NULL, sent INTEGER NOT NULL,
          delivery TEXT NOT NULL DEFAULT 'unknown', PRIMARY KEY (route, id));
        CREATE INDEX IF NOT EXISTS calls_by_sent ON calls(sent);
        CREATE TABLE IF NOT EXISTS ring_attempts (route TEXT NOT NULL, at INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS ring_attempts_by_route ON ring_attempts(route, at);
        CREATE TABLE IF NOT EXISTS route_tombstones (token TEXT PRIMARY KEY, removed INTEGER NOT NULL);
    `);
    const columns = table => new Set(database.prepare(`PRAGMA table_info(${table})`).all().map(column => column.name));
    const routeColumns = columns('routes');
    if (!routeColumns.has('generation')) database.exec('ALTER TABLE routes ADD COLUMN generation TEXT');
    // Last APNs acceptance for the route. Routes that were reached once are never evicted for capacity.
    if (!routeColumns.has('delivered_at')) database.exec('ALTER TABLE routes ADD COLUMN delivered_at INTEGER');
    if (!routeColumns.has('environment')) {
        database.exec("ALTER TABLE routes ADD COLUMN environment TEXT NOT NULL DEFAULT 'production'");
    }
    // Keyed hash of the registering network with a per-process secret: unreadable after a restart and
    // cleared once the route has been reached.
    if (!routeColumns.has('origin')) database.exec('ALTER TABLE routes ADD COLUMN origin TEXT');
    if (!columns('calls').has('delivery')) {
        database.exec("ALTER TABLE calls ADD COLUMN delivery TEXT NOT NULL DEFAULT 'unknown'");
    }
    database.exec(`
        CREATE INDEX IF NOT EXISTS routes_undelivered ON routes(expires) WHERE delivered_at IS NULL;
        CREATE INDEX IF NOT EXISTS routes_by_origin ON routes(origin) WHERE delivered_at IS NULL;
    `);
}

async function readBody(req, res) {
    const chunks = [];
    let bytes = 0;
    // Stop reading without destroying the socket, so the client receives the 413.
    for await (const chunk of req.iterator({destroyOnReturn: false})) {
        bytes += chunk.length;
        if (bytes > maxBodyBytes) {
            res.writeHead(413, {Connection: 'close'}).end();
            return undefined;
        }
        chunks.push(chunk);
    }
    return Buffer.concat(chunks).toString('utf8');
}

function pushServer(database, deliver, clock = Date.now, reportReadKeyHash, options = {}) {
    const config = {...defaults, ...Object.fromEntries(Object.entries(options).filter(([, value]) => value != null))};
    migrate(database);
    const originKey = randomBytes(32);
    const origin = client => createHmac('sha256', originKey).update(client).digest('hex').slice(0, 32);

    const route = database.prepare('SELECT token, expires, generation, environment FROM routes WHERE id = ? AND expires > ?');
    const deleteRoute = database.prepare('DELETE FROM routes WHERE id = ? AND token = ?');
    const invalidateRoute = database.prepare('DELETE FROM routes WHERE id = ? AND generation IS ?');
    const saveRoute = database.prepare(`INSERT INTO routes (id, token, expires, generation, environment, origin)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET token = excluded.token, expires = excluded.expires, generation = excluded.generation,
          environment = excluded.environment, origin = CASE WHEN delivered_at IS NULL THEN excluded.origin END`);
    const markDelivered = database.prepare('UPDATE routes SET delivered_at = ?, origin = NULL WHERE id = ? AND generation IS ?');
    const evictRoute = database.prepare(`DELETE FROM routes WHERE id IN (
        SELECT id FROM routes WHERE delivered_at IS NULL AND expires <= ? ORDER BY expires ASC LIMIT 1)`);
    const call = database.prepare('SELECT delivery FROM calls WHERE route = ? AND id = ?');
    const claimCall = database.prepare("INSERT OR IGNORE INTO calls (route, id, sent, delivery) VALUES (?, ?, ?, 'pending')");
    // A call whose APNs outcome is unknown (network failure or timeout) may be attempted again.
    const reclaimCall = database.prepare(
        "UPDATE calls SET delivery = 'pending', sent = ? WHERE route = ? AND id = ? AND delivery = 'unknown'");
    const completeCall = database.prepare('UPDATE calls SET delivery = ? WHERE route = ? AND id = ?');
    const recordAttempt = database.prepare('INSERT INTO ring_attempts (route, at) VALUES (?, ?)');
    const rate = database.prepare('SELECT count(*) AS hits FROM ring_attempts WHERE route = ? AND at > ?');
    const expireAttempts = database.prepare('DELETE FROM ring_attempts WHERE at <= ?');
    const countRoutes = database.prepare('SELECT count(*) AS total FROM routes');
    const countTokenRoutes = database.prepare('SELECT count(*) AS total FROM routes WHERE token = ?');
    const countOriginRoutes = database.prepare(
        'SELECT count(*) AS total FROM routes WHERE origin = ? AND delivered_at IS NULL AND expires > ?');
    const expireRoutes = database.prepare('DELETE FROM routes WHERE expires <= ?');
    const expireCalls = database.prepare('DELETE FROM calls WHERE sent < ?');
    const countCalls = database.prepare('SELECT count(*) AS total FROM calls');
    const trimCalls = database.prepare(`DELETE FROM calls WHERE rowid IN (
        SELECT rowid FROM calls ORDER BY sent ASC LIMIT ?)`);
    const tombstoned = database.prepare('SELECT 1 FROM route_tombstones WHERE token = ? AND removed > ?');
    const bury = database.prepare(`INSERT INTO route_tombstones (token, removed) VALUES (?, ?)
        ON CONFLICT(token) DO UPDATE SET removed = excluded.removed`);
    const expireTombstones = database.prepare('DELETE FROM route_tombstones WHERE removed <= ?');
    const health = database.prepare('SELECT 1 AS ok');
    const reports = connectionReports(database, clock, reportReadKeyHash, config.reports);

    const registrations = new RateLimiter({capacity: config.registrationBurst,
        perMs: minute * config.registrationBurst / config.registrationsPerMinute});
    const apns = new RateLimiter({capacity: config.apnsBurst, perMs: second * config.apnsBurst / config.apnsPerSecond});

    function prune() {
        const now = clock();
        registrations.prune(now);
        expireRoutes.run(now);
        expireCalls.run(now - day);
        expireAttempts.run(now - minute);
        const excess = countCalls.get().total - config.maxCalls;
        if (excess > 0) trimCalls.run(excess);
        expireTombstones.run(now - config.tombstone);
    }
    const maintenance = setInterval(() => {
        try { prune(); } catch (error) { log('maintenance-failed', {error: errorClass(error)}); }
    }, options.maintenanceMs ?? minute).unref();

    async function register(req, res, id, value, client, now) {
        if (typeof value?.token !== 'string' || !tokenPattern.test(value.token)) return res.writeHead(400).end();
        if (value.environment != null && !environments.has(value.environment)) return res.writeHead(400).end();
        if (value.revoke === true) {
            deleteRoute.run(id, value.token);
            return res.writeHead(204).end();
        }
        expireRoutes.run(now);
        if (tombstoned.get(value.token, now - config.tombstone)) {
            return res.writeHead(429, {'Retry-After': String(Math.ceil(config.tombstone / second))}).end();
        }
        const current = route.get(id, now);
        const network = origin(client);
        if (!current) {
            if (countOriginRoutes.get(network, now).total >= config.routesPerClient) {
                return res.writeHead(429, {'Retry-After': '3600'}).end();
            }
        }
        if (current?.token !== value.token && countTokenRoutes.get(value.token).total >= routesPerToken) {
            return res.writeHead(429).end();
        }
        if (!current && countRoutes.get().total >= config.maxRoutes && !evictRoute.run(now + routeLifetime - day).changes) {
            return res.writeHead(503).end();
        }
        saveRoute.run(id, value.token, now + routeLifetime, randomUUID(), value.environment ?? 'production', network);
        return res.writeHead(204).end();
    }

    async function ring(req, res, id, value, now) {
        if (typeof value?.call !== 'string' || !uuidPattern.test(value.call) ||
            typeof value?.proof !== 'string' || !routePattern.test(value.proof) || !Number.isSafeInteger(value.at)) {
            return res.writeHead(400).end();
        }
        if (value.at < now - 20_000 || value.at > now + 10_000) {
            return res.writeHead(400, {'Content-Type': 'application/json'})
                .end(JSON.stringify({error: 'clock_skew', server_time: now}));
        }
        const device = route.get(id, now);
        if (!device) return res.writeHead(404).end();
        expireCalls.run(now - day);
        expireAttempts.run(now - minute);
        const previous = call.get(id, value.call);
        if (previous && previous.delivery !== 'unknown') {
            const status = previous.delivery === 'accepted' ? 204 : previous.delivery === 'pending' ? 503 : 502;
            return res.writeHead(status).end();
        }
        // Count every accepted attempt, including retries after an unknown APNs outcome, against
        // the per-route ring budget so a retry cannot bypass it.
        if (rate.get(id, now - minute).hits >= 8) return res.writeHead(429).end();
        if (!apns.allowed('apns', now)) return res.writeHead(503, {'Retry-After': '1'}).end();
        const claimed = previous ? reclaimCall.run(now, id, value.call) : claimCall.run(id, value.call, now);
        if (!claimed.changes) {
            const concurrent = call.get(id, value.call);
            return res.writeHead(concurrent?.delivery === 'accepted' ? 204 : 503).end();
        }
        recordAttempt.run(id, now);
        apns.take('apns', now);
        let reply;
        try {
            reply = await deliver(device.token, {call: value.call, at: value.at, proof: value.proof},
                device.environment ?? 'production', () => apns.take('apns', clock()));
        } catch (error) {
            completeCall.run('unknown', id, value.call);
            log('call-push-error', {error: errorClass(error), environment: device.environment});
            return res.writeHead(502).end();
        }
        // APNs's 5xx backoff outlasts an incoming call's wake window.
        completeCall.run(reply.status === 200 ? 'accepted' : 'failed', id, value.call);
        if (reply.status === 200) markDelivered.run(clock(), id, device.generation);
        const registered = device.expires - routeLifetime;
        if (reply.reason === 'BadDeviceToken' ||
            (reply.status === 410 && (!Number.isFinite(reply.timestamp) || registered <= reply.timestamp))) {
            if (invalidateRoute.run(id, device.generation).changes) bury.run(device.token, clock());
        }
        // The authorized phone still verifies the call proof. No token, number or pair credential goes in logs.
        log('call-push', {status: reply.status, reason: reply.reason, environment: device.environment});
        return res.writeHead(reply.status === 200 ? 204 : 502).end();
    }

    const sendModel = modelHandler(config.modelFile, config.trustProxy, clock);
    const server = http.createServer(async (req, res) => {
        res.setHeader('Cache-Control', 'no-store');
        if (req.method === 'GET' && req.url === '/health') {
            try { health.get(); } catch { return res.writeHead(503).end('database unavailable'); }
            return res.writeHead(200).end('ok');
        }
        if (req.url === modelPath) return sendModel(req, res);
        const client = clientKey(req, config.trustProxy);
        if (req.url === '/v1/reports' || req.url.startsWith('/v1/reports?')) {
            if (!reports) return res.writeHead(503).end();
            try { return await reports.handle(req, res, new URL(req.url, 'http://localhost'), client); }
            catch { return res.headersSent ? res.end() : res.writeHead(503).end(); }
        }
        if (!['/v1/device', '/v1/ring'].includes(req.url)) return res.writeHead(404).end();
        if (req.method !== 'POST') return res.writeHead(405).end();
        const auth = req.headers.authorization?.match(/^Bearer ([a-f0-9]{64})$/)?.[1];
        if (!routePattern.test(auth ?? '')) return res.writeHead(401).end();
        if (req.url === '/v1/device' && !takeAll([registrations], client, clock())) {
            return res.writeHead(429, {'Retry-After': '60', Connection: 'close'}).end();
        }
        const id = createHash('sha256').update(auth).digest('hex');
        let value;
        try {
            const body = await readBody(req, res);
            if (body === undefined) return;
            value = JSON.parse(body);
        } catch { return res.headersSent ? res.end() : res.writeHead(400).end(); }
        const now = clock();
        try {
            return req.url === '/v1/device' ? await register(req, res, id, value, client, now)
                : await ring(req, res, id, value, now);
        } catch (error) {
            log('request-failed', {error: errorClass(error)});
            return res.headersSent ? res.end() : res.writeHead(503).end();
        }
    });
    server.once('close', () => {
        clearInterval(maintenance);
        reports?.close();
    });
    return server;
}

// Two attempts of at most 4.5 s each fit within the Sender's 9 s read timeout.
function apnsSender(team, keyID, privateKey, {hosts = apnsHosts, timeout = 4500, topic = 'app.xcall.relay.voip'} = {}) {
    const key = privateKey instanceof KeyObject ? privateKey : createPrivateKey(privateKey);
    let jwt;
    let issued = 0;
    const sessions = new Map();
    const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url');

    function token() {
        const now = Math.floor(Date.now() / 1000);
        if (now - issued >= 1800) {
            const input = `${encode({alg: 'ES256', kid: keyID})}.${encode({iss: team, iat: now})}`;
            jwt = `${input}.${sign('sha256', Buffer.from(input), {key, dsaEncoding: 'ieee-p1363'}).toString('base64url')}`;
            issued = now;
        }
        return jwt;
    }

    function connect(environment) {
        const current = sessions.get(environment);
        if (current && !current.destroyed && !current.closed) return current;
        const session = http2.connect(hosts[environment]);
        sessions.set(environment, session);
        session.on('error', error => {
            log('apns-session-error', {error: errorClass(error), environment});
            if (sessions.get(environment) === session) sessions.delete(environment);
        });
        session.on('goaway', () => {
            session.close();
            if (sessions.get(environment) === session) sessions.delete(environment);
        });
        session.on('close', () => {
            if (sessions.get(environment) === session) sessions.delete(environment);
        });
        session.unref?.();
        return session;
    }

    function send(session, device, call) {
        return new Promise((resolve, reject) => {
            const request = session.request({
                ':method': 'POST', ':path': `/3/device/${device}`,
                authorization: `bearer ${token()}`,
                'apns-topic': topic, 'apns-push-type': 'voip',
                'apns-priority': '10', 'apns-expiration': '0', 'content-type': 'application/json',
            });
            let status;
            let body = '';
            request.setEncoding('utf8');
            request.setTimeout(timeout, () => {
                const error = new Error('APNs timeout');
                error.code = 'APNS_TIMEOUT';
                request.destroy(error);
            });
            let settled = false;
            const fail = error => {
                if (settled) return;
                settled = true;
                reject(error);
            };
            request.once('response', headers => { status = headers[':status']; });
            request.on('data', chunk => { body += chunk; });
            request.once('error', fail);
            request.once('end', () => {
                if (settled) return;
                if (status === undefined) return fail(Object.assign(new Error('APNs stream ended'), {code: 'APNS_NO_RESPONSE'}));
                settled = true;
                let details;
                try { details = JSON.parse(body); } catch {}
                resolve({status, reason: details?.reason, timestamp: details?.timestamp});
            });
            // A stream closed with its session (GOAWAY, reset connection) may end without an error event.
            request.once('close', () => fail(Object.assign(new Error('APNs stream closed'), {code: 'APNS_STREAM_CLOSED'})));
            request.end(JSON.stringify({aps: {}, ...call}));
        });
    }

    const deliver = async (device, call, environment = 'production', reserveRetry = () => true) => {
        const target = environments.has(environment) ? environment : 'production';
        const session = connect(target);
        try {
            return await send(session, device, call);
        } catch (error) {
            // Only network and timeout failures reach here: any APNs HTTP answer resolves with its status.
            log('apns-retry', {error: errorClass(error), environment: target});
            if (sessions.get(target) === session) sessions.delete(target);
            session.close();
            if (!reserveRetry()) throw error;
            return await send(connect(target), device, call);
        }
    };
    deliver.close = () => {
        for (const session of sessions.values()) session.close();
        sessions.clear();
    };
    return deliver;
}

function integerSetting(name, fallback) {
    const value = process.env[name];
    if (value == null || value === '') return fallback;
    const number = Number(value);
    if (!Number.isSafeInteger(number) || number < (name === 'TRUST_PROXY' ? 0 : 1)) throw new Error(`Invalid ${name}`);
    return number;
}

function loadApnsKey() {
    const {APNS_KEY_FILE, APNS_KEY_BASE64} = process.env;
    // Keep the encoded key out of the environment that child processes and crash dumps could see.
    delete process.env.APNS_KEY_BASE64;
    if (APNS_KEY_FILE) return createPrivateKey(readFileSync(APNS_KEY_FILE));
    if (APNS_KEY_BASE64) return createPrivateKey(Buffer.from(APNS_KEY_BASE64, 'base64'));
    return undefined;
}

function main() {
    const {APNS_TEAM, APNS_KEY_ID, PORT, HOST, EZCALL_PUSH_DATABASE, EZCALL_REPORT_READ_KEY_SHA256} = process.env;
    const key = loadApnsKey();
    if (!APNS_TEAM || !APNS_KEY_ID || !key) throw new Error('Missing APNs configuration');
    process.umask(0o077);
    const database = new DatabaseSync(EZCALL_PUSH_DATABASE || 'push.sqlite');
    database.exec('PRAGMA journal_mode = WAL; PRAGMA synchronous = NORMAL; PRAGMA busy_timeout = 5000;');
    const deliver = apnsSender(APNS_TEAM, APNS_KEY_ID, key);
    const server = pushServer(database, deliver, Date.now, EZCALL_REPORT_READ_KEY_SHA256, {
        trustProxy: integerSetting('TRUST_PROXY', defaults.trustProxy),
        maxRoutes: integerSetting('EZCALL_MAX_ROUTES', undefined),
        routesPerClient: integerSetting('EZCALL_ROUTES_PER_CLIENT', undefined),
        apnsPerSecond: integerSetting('APNS_RATE_PER_SECOND', undefined),
        apnsBurst: integerSetting('APNS_RATE_BURST', undefined),
    });
    server.headersTimeout = 10_000;
    server.requestTimeout = 12_000;
    server.keepAliveTimeout = 5_000;
    server.maxConnections = integerSetting('EZCALL_MAX_CONNECTIONS', 1024);
    server.listen(Number(PORT || 3000), HOST || '127.0.0.1');

    let stopping = false;
    const stop = signal => {
        if (stopping) return;
        stopping = true;
        log('shutdown', {signal});
        const force = setTimeout(() => process.exit(1), 10_000).unref();
        server.close(() => {
            deliver.close();
            try { database.exec('PRAGMA wal_checkpoint(TRUNCATE)'); } catch {}
            try { database.close(); } catch {}
            clearTimeout(force);
            process.exit(0);
        });
        server.closeIdleConnections();
    };
    process.once('SIGTERM', () => stop('SIGTERM'));
    process.once('SIGINT', () => stop('SIGINT'));
}

if (require.main === module) main();

module.exports = {pushServer, apnsSender};
