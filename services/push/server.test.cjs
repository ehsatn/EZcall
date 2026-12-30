'use strict';

const assert = require('node:assert/strict');
const {createHash, generateKeyPairSync, randomBytes, randomUUID} = require('node:crypto');
const {once} = require('node:events');
const {spawn} = require('node:child_process');
const fs = require('node:fs');
const http = require('node:http');
const http2 = require('node:http2');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const {DatabaseSync} = require('node:sqlite');
const {test} = require('node:test');
const {apnsSender, pushServer} = require('./server.cjs');
const {networkKey} = require('./limits.cjs');

const hex = () => randomBytes(32).toString('hex');

async function fixture(t, deliver, database = new DatabaseSync(':memory:'), auth = hex(), reportReadToken, options = {}) {
    const now = 1_800_000_000_000;
    let time = now;
    const readKeyHash = reportReadToken && createHash('sha256').update(reportReadToken).digest('hex');
    const server = pushServer(database, deliver, () => time, readKeyHash,
        {...options, reports: {perMinute: 1000, perDay: 1000, ...options.reports}});
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
        server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
        database.close();
    });
    const port = server.address().port;
    const request = (path, options) => fetch(`http://127.0.0.1:${port}${path}`, options);
    const from = address => (address ? {'x-forwarded-for': address} : {});
    const send = (path, body, bearer = auth, address) => request(path, {
        method: 'POST', headers: {authorization: `Bearer ${bearer}`, ...from(address)}, body: JSON.stringify(body),
    });
    const post = async (...args) => (await send(...args)).status;
    return {
        register: (token, revoke = false, bearer, address, environment) =>
            post('/v1/device', {token, revoke, ...(environment ? {environment} : {})}, bearer, address),
        ring: (call = randomUUID(), bearer, at = time) => post('/v1/ring', {call, at, proof: 'a'.repeat(64)}, bearer),
        send,
        request,
        port,
        advance: ms => { time += ms; },
        token: hex(),
        now,
    };
}

test('public model mirror serves the pinned ZIP and resumes without exposing other files', async t => {
    const url = '/models/vosk-fa-digits-0.42-v1.zip';
    const modelFile = path.join(__dirname, '../../android/models', path.basename(url));
    const {request} = await fixture(t, async () => assert.fail(), undefined, undefined, undefined, {modelFile});
    const head = await request(url, {method: 'HEAD'});
    assert.equal(head.status, 200);
    assert.equal(head.headers.get('content-length'), '30511641');
    assert.equal(head.headers.get('accept-ranges'), 'bytes');
    const hash = createHash('sha256');
    for (const range of ['0-1023', '1024-']) {
        const response = await request(url, {headers: {range: 'bytes=' + range}});
        assert.equal(response.status, 206);
        assert.equal(response.headers.get('content-range'), `bytes ${range === '0-1023' ? range : '1024-30511640'}/30511641`);
        for await (const chunk of response.body) hash.update(chunk);
    }
    assert.equal(hash.digest('hex'), 'ee738296a864ad93f231782f94927b71a280024542d6d040f038fac1c52adac9');
    for (const range of ['bytes=30511641-', 'bytes=9-3', 'bytes=1-2,3-4']) {
        assert.equal((await request(url, {headers: {range}})).status, 416);
    }
    assert.equal((await request(url, {method: 'POST'})).status, 405);
    assert.equal((await request('/models/push.sqlite')).status, 404);
    assert.equal((await request('/health')).status, 200);
});

test('only an accepted delivery returns success for the same ring', async t => {
    let response = {status: 503};
    let sends = 0;
    const client = await fixture(t, async () => { sends++; return response; });
    assert.equal(await client.register(client.token), 204);
    const failed = randomUUID();
    assert.equal(await client.ring(failed), 502);
    assert.equal(await client.ring(failed), 502);
    response = {status: 200};
    const accepted = randomUUID();
    assert.equal(await client.ring(accepted), 204);
    assert.equal(await client.ring(accepted), 204);
    assert.equal(sends, 2);
});

test('reports enforce their schema, protect reads and expire', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const report = {schema: 1, profile: {device: {model: 'Test Phone', sdk: 36},
        power: {background_restricted: false}, telephony: {sim_state: 'ready'}},
        journal: {events: 1}, recent_events: ['RELAY_START']};
    const send = body => client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
    });
    const read = auth => client.request('/v1/reports', {headers: {Authorization: `Bearer ${auth}`}});

    assert.equal((await send({...report, phone_number: 'test'})).status, 400);
    assert.equal((await send({...report, recent_events: ['arbitrary message']})).status, 400);
    assert.equal((await send({...report, padding: 'x'.repeat(16_384)})).status, 413);
    assert.equal((await send(report)).status, 204);
    assert.equal((await client.request('/v1/reports')).status, 401);
    assert.equal((await read(client.token)).status, 401);
    const response = await read(token);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.deepEqual(await response.json(), {
        reports: [{id: 1, received: client.now, model: 'Test Phone', role: 'sender', report}], next_before: null,
    });

    client.advance(30 * 24 * 60 * 60_000);
    assert.deepEqual(await (await read(token)).json(), {reports: [], next_before: null});
});

test('connection tests keep the failed stage and retry without accepting raw diagnostic data', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const report = {schema: 2, test: {role: 'android_receiver', model: 'Test Phone', os: '16', app: '1.0',
        bluetooth_on: true, nearby_permission: true, background_restricted: false}, attempts: [
        {stage: 'gatt', elapsed_ms: 16_000, error: 'gatt_failed', status: 133, milestones: ['discovery', 'gatt']},
        {stage: 'round_trip', elapsed_ms: 510, milestones: ['gatt', 'services', 'authentication', 'round_trip']},
    ]};
    const send = body => client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
    });
    assert.equal((await send({...report, test: {...report.test, bluetooth_address: 'private'}})).status, 400);
    assert.equal((await send({...report, attempts: [{...report.attempts[0], error: 'raw exception text'}]})).status, 400);
    assert.equal((await send({...report, attempts: [...report.attempts, report.attempts[1]]})).status, 400);
    assert.equal((await send(report)).status, 204);
    const response = await client.request('/v1/reports', {headers: {Authorization: `Bearer ${token}`}});
    assert.deepEqual((await response.json()).reports[0].report, report);
});

test('stores both observations of a connection attempt and bounded audio and disconnect evidence', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const send = async report => (await client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Ezcall-Report-ID': randomUUID()}, body: JSON.stringify(report),
    })).status;
    const attemptId = randomUUID();
    const initiator = {schema: 2, test: {role: 'sender', model: 'Sender', os: '17', firmware: 'test-build', app_build: '66'},
        attempts: [{attempt_id: attemptId, observation: 'initiator', stage: 'round_trip', elapsed_ms: 6_010,
            milestones: ['authentication', 'round_trip'], error: 'link_lost', status: 0, timeline: [
                {step: 'ping_sent', elapsed_ms: 10, screen_on: false, service_running: true},
                {step: 'round_trip', elapsed_ms: 5_900, error: 'link_lost', status: 0},
            ]}]};
    const responder = {schema: 2, test: {role: 'iphone_receiver', model: 'Receiver', os: '26', app_active: false},
        attempts: [], peer_attempts: [{attempt_id: attemptId, observation: 'responder', stage: 'round_trip', elapsed_ms: 2,
            milestones: ['round_trip'], timeline: [
                {step: 'ping_received', elapsed_ms: 0, app_active: false},
                {step: 'pong_queued', elapsed_ms: 2},
            ]}]};
    const profile = {schema: 1, profile: {device: {model: 'Sender', sdk: 37}}, journal: {},
        recent_events: ['BLE_DROPPED', 'AUDIO_TRANSPORT', 'AUDIO_GUIDED_RESULT'],
        event_details: [{code: 'BLE_DROPPED', elapsed_ms: 80, reason: 'stack_disconnected', source: 'stack',
            status: 8, screen_on: false, relay_running: true}],
        audio_details: [
            {code: 'AUDIO_TRANSPORT', elapsed_ms: 100, route: 'normal', path: 'wifi', direction: 'downlink_sent', attempt: 3},
            {code: 'AUDIO_TRANSPORT', elapsed_ms: 120, route: 'normal', path: 'bluetooth', direction: 'downlink_sent', fallback: true, attempt: 3},
            {code: 'AUDIO_TRANSPORT', elapsed_ms: 120, media: 'coc', source: 'peer', coc_close: 'write_timeout'},
            {code: 'AUDIO_TRANSPORT', elapsed_ms: 120, media: 'gatt', handover: 'confirmed', attempt: 3},
            {code: 'AUDIO_INPUT', elapsed_ms: 121, attempt: 3, packets_received: 40, expired_before_helper: 2},
            {code: 'AUDIO_GUIDED_RESULT', elapsed_ms: 130, route: 'normal', result: 'both', guided: true, trial: 1},
        ]};
    const audioAttempt = {attempt: 3, trial: 1, elapsed_ms: 125, stage: 'inject', route: 'normal',
        active_route: 'normal', output_type: 18, microphone_muted: true, received_ms: 800, voiced_ms: 460,
        missing_ms: 40, expired_frames: 2, overflow_frames: 1, written_receiver_bytes: 63_360, write_error: -6};
    const enhanced = {...profile, audio_attempts: [audioAttempt,
        {attempt: 4, elapsed_ms: 131, stage: 'uplink_open', route: 'redirect',
            received_ms: 0, voiced_ms: 0, open_error: 'permission_denied'}],
        audio_component: {identity: 'shell', bridge: 44, telephony_tx: true, call_audio_interception: true}};

    assert.equal(await send({...responder, peer_attempts: [{...responder.peer_attempts[0], attempt_id: 'device-id'}]}), 400);
    assert.equal(await send({...responder, peer_attempts: [{...responder.peer_attempts[0], timeline: [
        {step: 'pong_queued', elapsed_ms: 2}, {step: 'ping_received', elapsed_ms: 0},
    ]}]}), 400);
    assert.equal(await send({...profile, event_details: [{...profile.event_details[0], reason: 'raw diagnostic text'}]}), 400);
    assert.equal(await send({...profile, audio_details: [{...profile.audio_details[0], audio_buffer: 'raw data'}]}), 400);
    assert.equal(await send({...profile, audio_details: [{...profile.audio_details[0], coc_close: 'raw text'}]}), 400);
    assert.equal(await send({...profile, audio_details: [{...profile.audio_details[0], handover: 'raw text'}]}), 400);
    assert.equal(await send({...enhanced, audio_attempts: [{...audioAttempt, voiced_ms: 801}]}), 400);
    assert.equal(await send({...enhanced, audio_attempts: [{...audioAttempt, stage: 'raw error message'}]}), 400);
    assert.equal(await send({...enhanced, audio_attempts: [{...audioAttempt, write_error: 0}]}), 400);
    assert.equal(await send({...enhanced, audio_attempts: [{...audioAttempt, audio_buffer: 'raw data'}]}), 400);
    assert.equal(await send({...enhanced, audio_attempts: Array(9).fill(audioAttempt)}), 400);
    assert.equal(await send({...enhanced, audio_component: {...enhanced.audio_component, uid: 2000}}), 400);
    for (const report of [initiator, responder, profile, enhanced]) assert.equal(await send(report), 204);
    const get = path => client.request(path, {headers: {Authorization: `Bearer ${token}`}});
    const response = await get('/v1/reports');
    assert.deepEqual((await response.json()).reports.map(row => row.report), [enhanced, profile, responder, initiator]);
    const paired = await get(`/v1/reports?attempt_id=${attemptId}`);
    assert.deepEqual((await paired.json()).reports.map(row => row.report), [responder, initiator]);
    const filtered = await get(`/v1/reports?attempt_id=${attemptId}&model=Sender&role=sender`);
    assert.deepEqual((await filtered.json()).reports.map(row => row.report), [initiator]);
    assert.equal((await get('/v1/reports?attempt_id=device-id')).status, 400);
});

test('wireless reports separate live permissions, previous snapshots and in-call paths', async t => {
    const token = hex();
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const send = async report => (await client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Ezcall-Report-ID': randomUUID()},
        body: JSON.stringify(report),
    })).status;
    const component = {identity: 'shell', bridge: 56, call_audio_interception: true, telephony_tx: false};
    const setup = {state: 'unreachable', last_component: component, age_minutes: 5, wireless_paired: true,
        wireless_enabled: false, last_wireless_error: 'port_not_found'};
    const attempt = {attempt: 2, elapsed_ms: 500, stage: 'ended', route: 'redirect', received_ms: 350,
        voiced_ms: 200, telephony_tx: true, telephony_rx: true, interceptable: true, direct: 'none',
        rx_channels: 2, rx_hz: 16000, tx_hz: 48000, sim_path: 'both', handset_method: 'mute', playback: 'muted', mic_trial: false, uplink_check: 'reached',
        tap_hz: 16000, tap_state: 'matched', tap_score: 9, reply_score: 0};
    const report = {schema: 1, profile: {device: {model: 'Sender', sdk: 36}, call_audio: {method: 'WIRELESS'}},
        journal: {}, recent_events: [], audio_setup: setup, audio_attempts: [attempt],
        audio_details: [{elapsed_ms: 50, code: 'AUDIO_ATTEMPT', selection: 'manual_redirect', media: 'coc'},
            {elapsed_ms: 400, code: 'UPLINK_CHECK', direct: 'none', result: 'reached'}]};
    assert.equal(await send(report), 204);
    assert.equal(await send({...report, audio_setup: {state: 'live'}, audio_component: component}), 204);
    assert.equal(await send({...report, audio_setup: {state: 'unconfigured', last_shizuku_issue: 'bind_timeout'},
        event_details: [{code: 'BLE_HANDSHAKE_TIMEOUT', elapsed_ms: 10, subscribed: true, hello: false}],
        audio_attempts: [{...attempt, stage: 'inject_stalled', stall: 'write_zero'}]}), 204);
    assert.equal(await send({...report, audio_setup: {...setup, last_shizuku_issue: 'private'}}), 400);
    assert.equal(await send({...report, audio_attempts: [{...attempt, stall: 'raw'}]}), 400);
    assert.equal(await send({...report, event_details: [{code: 'BLE_HANDSHAKE_TIMEOUT', elapsed_ms: 10, hello: 'raw'}]}), 400);
    for (const change of [{age_minutes: 1440}, {age_minutes: null}, {state: 'live'}, {port: 5555},
        {last_wireless_error: 'private text'}, {last_component: {...component, raw: 'private'}}]) {
        assert.equal(await send({...report, audio_setup: {...setup, ...change}}), 400);
    }
    for (const change of [{tap_state: 'raw'}, {tap_score: 10}, {reply_score: -1}, {tap_hz: 99},
        {rx_channels: 0}, {rx_channels: 3}, {rx_hz: 42}, {direct: 'address'}, {uplink_check: 'invalid'}, {playback: 'raw'},
        {handset_method: 'private'}, {sim_path: 'unknown'}, {telephony_tx: 'true'}, {mic_trial: 1}]) {
        assert.equal(await send({...report, audio_attempts: [{...attempt, ...change}]}), 400);
    }
});

test('one Sender upload links Pong delivery and directional audio evidence to both phones', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const ping = randomUUID();
    const audio = randomUUID();
    const receiverOnly = randomUUID();
    const send = async report => (await client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Ezcall-Report-ID': randomUUID()}, body: JSON.stringify(report),
    })).status;
    const attempt = {attempt_id: ping, observation: 'initiator', stage: 'round_trip', elapsed_ms: 6000,
        error: 'timeout', milestones: ['round_trip'], timeline: [{step: 'ping_sent', elapsed_ms: 0}]};
    const reply = {attempt_id: ping, observation: 'responder', stage: 'round_trip', elapsed_ms: 3,
        milestones: ['round_trip'], timeline: [{step: 'ping_received', elapsed_ms: 0}, {step: 'pong_queued', elapsed_ms: 3}],
        pong_delivery: {submitted: true, submit_status: 0, timed_out: true, complete: false}};
    const receiver = {schema: 2, test: {role: 'android_receiver', model: 'Receiver', os: '16'},
        attempts: [{...attempt, attempt_id: receiverOnly}], peer_attempts: [reply],
        audio_probes: [{diagnostic_id: audio, offered: true, active: true, downlink_played: true}]};
    const audioTest = {diagnostic_id: audio, attempt: 9, mode: 'normal', active_mode: 'normal', selection: 'calibration',
        media: 'coc', state: 'ended', downlink_played: true, uplink_reached: false};
    const report = {schema: 1, profile: {device: {model: 'Sender', sdk: 37}}, journal: {}, recent_events: [],
        connection_test: {schema: 2, test: {role: 'sender', model: 'Sender', os: '17'}, attempts: [attempt]},
        receiver_reports: [receiver], audio_tests: [audioTest]};

    assert.equal(await send({...report, audio_tests: [{...audioTest, state: 'passed'}]}), 400);
    assert.equal(await send({...report, receiver_reports: [{...receiver, phone_number: 'private'}]}), 400);
    assert.equal(await send({...report, receiver_reports: [{...receiver, peer_attempts: [
        {...reply, pong_delivery: {...reply.pong_delivery, raw_error: 'private detail'}},
    ]}]}), 400);
    assert.equal(await send({...report, receiver_reports: [{...receiver, audio_probes: [
        {diagnostic_id: 'pairing-id', downlink_played: true},
    ]}]}), 400);
    assert.equal(await send(report), 204);
    for (const id of [ping, audio, receiverOnly]) {
        const result = await client.request(`/v1/reports?attempt_id=${id}`, {headers: {Authorization: `Bearer ${token}`}});
        assert.deepEqual((await result.json()).reports.map(row => row.report), [report]);
    }
});

test('iPhone bug reports contain only bounded technical events and read back by exact device model and role', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const send = async report => (await client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Ezcall-Report-ID': randomUUID()}, body: JSON.stringify(report),
    })).status;
    const read = query => client.request(`/v1/reports?${query}`, {headers: {Authorization: `Bearer ${token}`}});
    const drop = {code: 'ble_disconnected', at_ms: client.now, status: 6, during_call: true, system_reconnecting: true};
    const audio = {started_at_ms: client.now - 2000, events: [
        {code: 'route_changed', elapsed_ms: 901},
        {code: 'downlink', elapsed_ms: 2000, transport: 'ble', packet_ms: 20, received: 90, missing: 2, missing_audio_ms: 40},
    ], uplink: {encoded: 95, submitted: 92, expired: 3, overflow: 0, oversized: 0,
        queue_samples: 92, queue_p95_ms: 5, queue_p95_capped: false, queue_max_ms: 8}};
    const report = {schema: 3, device: {role: 'iphone_receiver', model: 'iPhone15,2', os: '26.6',
        app: '0.1.38', app_build: '124'}, events: [drop], last_call_audio: audio};
    const preview = {...report, device: {...report.device, app_build: '135'}, last_call_audio: {...audio, events: [
        {code: 'audio_setup', elapsed_ms: 0, media: 'coc', packet_ms: 40},
        {...audio.events[1], transport: 'l2cap', packet_ms: 40, missing_audio_ms: 80, max_arrival_gap_ms: 145},
        {code: 'link_recovering', elapsed_ms: 2000},
        {code: 'microphone_input_timeout', elapsed_ms: 2800},
        {code: 'audio_resumed', elapsed_ms: 3200, transport: 'gatt', duration_ms: 1200},
    ]}};
    const differentModel = {schema: 3, device: {...report.device, model: 'iPhone16,1', app_build: '123'}, events: []};
    const legacy = {schema: 1, profile: {device: {model: 'iPhone15,2', sdk: 36}}, journal: {}, recent_events: []};

    assert.equal(await send({...report, events: [{...drop, message: 'raw text'}]}), 400);
    assert.equal(await send({...report, events: [drop, {...drop, at_ms: drop.at_ms - 1}]}), 400);
    assert.equal(await send({...report, events: Array(41).fill(drop)}), 400);
    assert.equal(await send({...report, last_call_audio: 'raw report or call recording'}), 400);
    assert.equal(await send({...report, last_call_audio: {...audio, events: [{...audio.events[0], detail: 'phone number'}]}}), 400);
    assert.equal(await send({...report, last_call_audio: {...audio, events: [...audio.events].reverse()}}), 400);
    assert.equal(await send({...report, last_call_audio: {...audio, events: Array(51).fill(audio.events[0])}}), 400);
    for (const event of [
        {code: 'audio_setup', elapsed_ms: 0, media: 'unknown'},
        {code: 'audio_resumed', elapsed_ms: 0, transport: 'unknown', duration_ms: 0},
        {code: 'downlink', elapsed_ms: 0, max_arrival_gap_ms: -1},
    ]) {
        assert.equal(await send({...preview, last_call_audio: {...audio, events: [event]}}), 400);
    }
    assert.equal(await send({...report, device: {...report.device, model: 'Private device name'}}), 400);
    assert.equal(await send({...report, device: {...report.device, app_build: null}}), 400);
    for (const item of [report, differentModel, legacy, preview]) assert.equal(await send(item), 204);
    const result = await read('model=iPhone15%2C2&role=iphone_receiver');
    assert.deepEqual((await result.json()).reports, [
        {id: 4, received: client.now, model: 'iPhone15,2', role: 'iphone_receiver', report: preview},
        {id: 1, received: client.now, model: 'iPhone15,2', role: 'iphone_receiver', report},
    ]);
    assert.deepEqual((await (await read('model=iPhone15%2C2&before=2')).json()).reports.map(row => row.report), [report]);
    assert.deepEqual((await (await read('role=iphone_receiver')).json()).reports.map(row => row.report), [preview, differentModel, report]);
    assert.equal((await read('role=invalid')).status, 400);
    assert.equal((await read('model=')).status, 400);
});

test('a token at its route limit may renew or release an existing route', async t => {
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'));
    const existing = randomBytes(32).toString('hex');
    assert.equal(await client.register(client.token, false, existing), 204);
    for (let index = 1; index < 16; index++) {
        assert.equal(await client.register(client.token, false, randomBytes(32).toString('hex')), 204);
    }
    assert.equal(await client.register(client.token), 429);
    assert.equal(await client.register(client.token, false, existing), 204);
    assert.equal(await client.register(client.token, true, existing), 204);
    assert.equal(await client.register(client.token), 204);
});

test('concurrent rings are deduplicated and a late APNs rejection preserves fresh registration', async t => {
    let entered;
    let deliver;
    const waiting = new Promise(resolve => { entered = resolve; });
    const client = await fixture(t, () => deliver ? Promise.resolve({status: 200}) :
        new Promise(resolve => { deliver = resolve; entered(); }));
    assert.equal(await client.register(client.token), 204);
    const id = randomUUID();
    const first = client.ring(id);
    await waiting;
    try {
        assert.equal(await client.ring(id), 503);
        assert.equal(await client.register(client.token), 204);
    } finally {
        deliver({status: 410, timestamp: client.now});
    }
    assert.equal(await first, 502);
    assert.equal(await client.ring(), 204);
    assert.equal(await client.register(client.token, true), 204);
    assert.equal(await client.ring(), 404);
});

test('expired routes and APNs tokens are pruned without another registration', async t => {
    const db = new DatabaseSync(':memory:');
    const client = await fixture(t, async () => ({status: 200}), db, undefined, undefined, {maintenanceMs: 5});
    assert.equal(await client.register(client.token), 204);
    assert.equal(db.prepare('SELECT count(*) AS total FROM routes').get().total, 1);
    client.advance(30 * 24 * 60 * 60_000 + 1);
    await new Promise(resolve => setTimeout(resolve, 40));
    assert.equal(db.prepare('SELECT count(*) AS total FROM routes').get().total, 0);
});

test('pre-migration call rows never imply delivery and are attempted again', async t => {
    const db = new DatabaseSync(':memory:');
    db.exec(`CREATE TABLE routes (id TEXT PRIMARY KEY, token TEXT NOT NULL, expires INTEGER NOT NULL);
        CREATE TABLE calls (route TEXT NOT NULL, id TEXT NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY (route, id));`);
    const auth = hex();
    const route = createHash('sha256').update(auth).digest('hex');
    let sends = 0;
    const client = await fixture(t, async () => { sends++; return {status: 500}; }, db, auth);
    const id = randomUUID();
    db.prepare('INSERT INTO calls (route, id, sent) VALUES (?, ?, ?)').run(route, id, client.now);
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.ring(id), 502);
    assert.equal(sends, 1);
    const columns = db.prepare('PRAGMA table_info(routes)').all().map(column => column.name);
    for (const column of ['generation', 'delivered_at', 'environment', 'origin']) assert.ok(columns.includes(column));
});


test('a full route table evicts the oldest never-reached route and keeps reached routes', async t => {
    const sends = [];
    const client = await fixture(t, async token => { sends.push(token); return {status: 200}; }, undefined, undefined,
        undefined, {maxRoutes: 3, trustProxy: 1});
    const [reached, oldest, newer, latest] = [hex(), hex(), hex(), hex()];
    const tokens = [hex(), hex(), hex(), hex()];
    assert.equal(await client.register(tokens[0], false, reached, '198.51.100.1'), 204);
    assert.equal(await client.ring(randomUUID(), reached), 204);
    client.advance(1000);
    assert.equal(await client.register(tokens[1], false, oldest, '198.51.100.2'), 204);
    client.advance(1000);
    assert.equal(await client.register(tokens[2], false, newer, '198.51.100.3'), 204);
    client.advance(1000);
    // A new registration must not displace a fresh route.
    assert.equal(await client.register(tokens[3], false, latest, '198.51.100.4'), 503);
    client.advance(86_400_000);
    // The reached route is older than every other route but stays.
    assert.equal(await client.register(tokens[3], false, latest, '198.51.100.4'), 204);
    assert.equal(await client.ring(randomUUID(), oldest), 404);
    for (const bearer of [reached, newer, latest]) assert.equal(await client.ring(randomUUID(), bearer), 204);
    // Renewing an existing route never needs a free slot.
    assert.equal(await client.register(tokens[0], false, reached, '198.51.100.1'), 204);
});

test('registrations are limited per client network and route count', async t => {
    const client = await fixture(t, async () => ({status: 200}), undefined, undefined, undefined,
        {trustProxy: 1, registrationBurst: 4, registrationsPerMinute: 1, routesPerClient: 3});
    // Only the hop appended by the trusted proxy counts; a client-supplied X-Forwarded-For entry is ignored.
    const spoofed = address => `203.0.113.${Math.floor(Math.random() * 250)}, ${address}`;
    for (let index = 0; index < 3; index++) {
        assert.equal(await client.register(hex(), false, hex(), spoofed('192.0.2.10')), 204);
    }
    assert.equal(await client.register(hex(), false, hex(), spoofed('192.0.2.10')), 429, 'route cap per network');
    assert.equal(await client.register(hex(), false, hex(), spoofed('192.0.2.10')), 429, 'registration rate');
    assert.equal(await client.register(hex(), false, hex(), '192.0.2.11'), 204);
    // Addresses in one IPv6 /64 share a budget.
    for (let index = 0; index < 3; index++) {
        assert.equal(await client.register(hex(), false, hex(), `2001:db8:1:2::${index + 1}`), 204);
    }
    assert.equal(await client.register(hex(), false, hex(), '2001:db8:1:2:ffff::9'), 429);
    assert.equal(await client.register(hex(), false, hex(), '2001:db8:1:3::1'), 204);
    client.advance(60_000);
    // The rate budget refilled, but the network still holds three never-reached routes.
    assert.equal(await client.register(hex(), false, hex(), '192.0.2.10'), 429);
    assert.equal(networkKey('::ffff:192.0.2.10'), '192.0.2.10');
    assert.equal(networkKey('2001:db8:1:2:abcd::1'), '2001:0db8:0001:0002::/64');
});

test('a rejected APNs token cannot be registered again for ten minutes', async t => {
    let reply = {status: 400, reason: 'BadDeviceToken'};
    let sends = 0;
    const client = await fixture(t, async () => { sends++; return reply; });
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.ring(), 502);
    assert.equal(await client.ring(), 404);
    assert.equal(await client.register(client.token), 429);
    assert.equal(await client.register(client.token, false, hex()), 429, 'same token on another route');
    assert.equal(await client.register(hex()), 204, 'a new token registers');
    client.advance(10 * 60_000);
    assert.equal(await client.register(client.token), 204);
    reply = {status: 200};
    assert.equal(await client.ring(), 204);
    assert.equal(sends, 2);
});

test('outbound APNs requests share a global rate budget', async t => {
    let sends = 0;
    const client = await fixture(t, async () => { sends++; return {status: 200}; }, undefined, undefined, undefined,
        {apnsBurst: 2, apnsPerSecond: 1});
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.ring(), 204);
    assert.equal(await client.ring(), 204);
    const limited = randomUUID();
    assert.equal(await client.ring(limited), 503);
    client.advance(1000);
    assert.equal(await client.ring(limited), 204);
    assert.equal(sends, 3);
});

test('a ring whose APNs outcome is unknown is attempted again on retry', async t => {
    let sends = 0;
    const client = await fixture(t, async () => {
        if (++sends === 1) throw Object.assign(new Error('socket hang up'), {code: 'ECONNRESET'});
        return {status: 200};
    });
    assert.equal(await client.register(client.token), 204);
    const id = randomUUID();
    assert.equal(await client.ring(id), 502);
    assert.equal(await client.ring(id), 204);
    assert.equal(await client.ring(id), 204);
    assert.equal(sends, 2);
});

test('retries after an unknown APNs outcome respect the per-route ring budget', async t => {
    let sends = 0;
    const client = await fixture(t, async () => {
        sends++;
        throw Object.assign(new Error('socket hang up'), {code: 'ECONNRESET'});
    }, undefined, undefined, undefined, {apnsBurst: 100, apnsPerSecond: 100});
    assert.equal(await client.register(client.token), 204);
    const id = randomUUID();
    for (let attempt = 0; attempt < 8; attempt++) assert.equal(await client.ring(id), 502);
    assert.equal(await client.ring(id), 429);
    assert.equal(sends, 8, 'a retry must not bypass the eight-per-minute route budget');
    client.advance(60_000);
    assert.equal(await client.ring(id), 502);
    assert.equal(sends, 9);
});

test('a ring outside the clock window reports the server time', async t => {
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'));
    assert.equal(await client.register(client.token), 204);
    for (const at of [client.now - 20_001, client.now + 10_001]) {
        const response = await client.send('/v1/ring', {call: randomUUID(), at, proof: 'a'.repeat(64)});
        assert.equal(response.status, 400);
        assert.deepEqual(await response.json(), {error: 'clock_skew', server_time: client.now});
    }
    const malformed = await client.send('/v1/ring', {call: 'not-a-call', at: client.now, proof: 'a'.repeat(64)});
    assert.equal(malformed.status, 400);
    assert.equal(await malformed.text(), '');
});

test('an oversized body receives 413 and the client can continue', async t => {
    const client = await fixture(t, async () => ({status: 200}));
    const agent = new http.Agent({keepAlive: true, maxSockets: 1});
    t.after(() => agent.destroy());
    const call = (path, body) => new Promise((resolve, reject) => {
        const request = http.request({host: '127.0.0.1', port: client.port, path, method: 'POST', agent,
            headers: {authorization: `Bearer ${hex()}`, 'content-type': 'application/json'}}, response => {
            response.resume();
            response.on('end', () => resolve(response));
        });
        request.on('error', reject);
        request.end(body);
    });
    const oversized = await call('/v1/ring', JSON.stringify({padding: 'x'.repeat(4096)}));
    assert.equal(oversized.statusCode, 413);
    assert.equal(oversized.headers.connection, 'close');
    const next = await call('/v1/device', JSON.stringify({token: hex()}));
    assert.equal(next.statusCode, 204);
    const kept = await call('/v1/device', JSON.stringify({token: hex()}));
    assert.equal(kept.statusCode, 204);
    assert.notEqual(kept.headers.connection, 'close');
});

test('sandbox routes deliver through the APNs sandbox', async t => {
    const deliveries = [];
    const client = await fixture(t, async (token, call, environment) => {
        deliveries.push(environment);
        return {status: 200};
    });
    const sandbox = hex();
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.register(hex(), false, sandbox, undefined, 'sandbox'), 204);
    assert.equal(await client.register(hex(), false, hex(), undefined, 'development'), 400);
    assert.equal(await client.ring(), 204);
    assert.equal(await client.ring(randomUUID(), sandbox), 204);
    assert.deepEqual(deliveries, ['production', 'sandbox']);
});

async function fakeApns(t, handle) {
    const server = http2.createServer();
    const requests = [];
    const sessions = new Set();
    server.on('session', session => sessions.add(session));
    server.on('stream', (stream, headers) => {
        requests.push(headers);
        stream.resume();
        stream.on('end', () => handle(stream, requests.length));
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(() => new Promise(resolve => {
        for (const session of sessions) session.destroy();
        server.close(resolve);
    }));
    return {url: `http://127.0.0.1:${server.address().port}`, requests, sessions};
}

test('the APNs sender selects the host per route and retries network failures once on a new connection', async t => {
    const {privateKey} = generateKeyPairSync('ec', {namedCurve: 'P-256'});
    const reply = (stream, status, body = '') => {
        stream.respond({':status': status});
        stream.end(body);
    };
    const production = await fakeApns(t, stream => reply(stream, 200));
    const sandbox = await fakeApns(t, (stream, count) => {
        if (count === 1) return stream.session.destroy();
        if (count === 3) return reply(stream, 400, JSON.stringify({reason: 'BadDeviceToken'}));
        reply(stream, 200);
    });
    const deliver = apnsSender('TEAM', 'KEY', privateKey, {hosts: {production: production.url, sandbox: sandbox.url}});
    t.after(() => deliver.close());
    const token = 'ab'.repeat(32);
    const call = {call: randomUUID(), at: Date.now(), proof: 'a'.repeat(64)};

    assert.equal((await deliver(token, call)).status, 200);
    assert.equal(production.requests.length, 1);
    assert.equal(production.requests[0][':path'], `/3/device/${token}`);
    assert.equal(production.requests[0]['apns-push-type'], 'voip');
    assert.equal(sandbox.requests.length, 0);

    assert.equal((await deliver(token, call, 'sandbox')).status, 200);
    assert.equal(sandbox.requests.length, 2, 'one retry after the connection dropped');
    assert.equal(sandbox.sessions.size, 2, 'the retry used a new connection');

    assert.deepEqual(await deliver(token, call, 'sandbox'), {status: 400, reason: 'BadDeviceToken', timestamp: undefined});
    assert.equal(sandbox.requests.length, 3, 'APNs rejections are not retried');
    assert.equal(production.requests.length, 1);
});

test('reports are limited per client network and the oldest are evicted when storage is full', async t => {
    const token = hex();
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token,
        {trustProxy: 1, reports: {perMinute: 2, perDay: 3, maxStored: 2}});
    const report = model => ({schema: 1, profile: {device: {model, sdk: 36}, telephony: {sim_state: 'other_6'},
        call_audio: {method: 'SHIZUKU', remembered_route: 'normal', next_route: 'redirect',
            guided_tests: {REDIRECT: 'RECEIVER_ONLY', NORMAL: null}}}, journal: {}, recent_events: []});
    const send = (body, address) => client.request('/v1/reports', {method: 'POST',
        headers: {'Content-Type': 'application/json', 'x-forwarded-for': address}, body: JSON.stringify(body)});
    const read = async () => (await (await client.request('/v1/reports',
        {headers: {Authorization: `Bearer ${token}`}})).json()).reports.map(row => row.report.profile.device.model);

    const invalid = [
        {...report('A'), profile: {...report('A').profile, telephony: {sim_state: 'raw carrier name'}}},
        {...report('A'), profile: {...report('A').profile, call_audio: {method: 'something else'}}},
        {...report('A'), profile: {...report('A').profile, call_audio: {guided_tests: {NORMAL: 'heard it'}}}},
        report('<script>'),
    ];
    for (const [index, body] of invalid.entries()) assert.equal((await send(body, `192.0.2.${50 + index}`)).status, 400);
    assert.equal((await send(report('moto g(7) plus'), '192.0.2.1')).status, 204);
    assert.equal((await send(report('Phone 2'), '192.0.2.1')).status, 204);
    const limited = await send(report('Phone 3'), '192.0.2.1');
    assert.equal(limited.status, 429);
    assert.equal(limited.headers.get('retry-after'), '60');
    assert.equal((await send(report('Other network'), '192.0.2.2')).status, 204);
    assert.deepEqual(await read(), ['Other network', 'Phone 2']);
    client.advance(60_000);
    assert.equal((await send(report('Phone 4'), '192.0.2.1')).status, 204);
    client.advance(60_000);
    const daily = await send(report('Phone 5'), '192.0.2.1');
    assert.equal(daily.status, 429);
    assert.equal(daily.headers.get('retry-after'), '3600');
    assert.deepEqual(await read(), ['Phone 4', 'Other network']);
});

test('health checks the database', async t => {
    const database = new DatabaseSync(':memory:');
    const server = pushServer(database, () => assert.fail('Unexpected call delivery'), Date.now);
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(() => new Promise(resolve => server.close(resolve)));
    const health = () => fetch(`http://127.0.0.1:${server.address().port}/health`);
    assert.equal((await health()).status, 200);
    database.close();
    assert.equal((await health()).status, 503);
});

test('SIGTERM stops cleanly, checkpoints WAL and closes the database', async t => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ezcall-push-shutdown-'));
    const database = path.join(dir, 'push.sqlite');
    const keyFile = path.join(dir, 'AuthKey.p8');
    const {privateKey} = generateKeyPairSync('ec', {namedCurve: 'prime256v1'});
    fs.writeFileSync(keyFile, privateKey.export({type: 'pkcs8', format: 'pem'}), {mode: 0o600});
    const port = await new Promise((resolve, reject) => {
        const probe = net.createServer();
        probe.once('error', reject);
        probe.listen(0, '127.0.0.1', () => {
            const selected = probe.address().port;
            probe.close(() => resolve(selected));
        });
    });
    let child;
    t.after(() => {
        if (child && child.exitCode === null) child.kill('SIGKILL');
        fs.rmSync(dir, {recursive: true, force: true});
    });
    let stdout = '', stderr = '';
    // Windows terminates a process immediately on kill(). Exercise the same signal
    // handler through test-only IPC there, and use real SIGTERM on POSIX.
    const windows = process.platform === 'win32';
    const bootstrap = "process.once('message', () => { process.disconnect(); process.emit('SIGTERM'); })";
    child = spawn(process.execPath, windows
        ? ['-e', bootstrap + "; process.argv[1] = require.resolve('./server.cjs'); require('node:module').runMain()"]
        : ['server.cjs'], {
        cwd: __dirname,
        env: {
            ...process.env,
            HOST: '127.0.0.1', PORT: String(port), TRUST_PROXY: '0',
            EZCALL_PUSH_DATABASE: database,
            APNS_TEAM: 'TESTTEAM', APNS_KEY_ID: 'TESTKEY', APNS_KEY_FILE: keyFile,
        },
        stdio: windows ? ['ignore', 'pipe', 'pipe', 'ipc'] : ['ignore', 'pipe', 'pipe'],
    });
    child.stdout.on('data', chunk => { stdout += chunk; });
    child.stderr.on('data', chunk => { stderr += chunk; });
    const exited = new Promise((resolve, reject) => {
        child.once('error', reject);
        child.once('exit', (code, signal) => resolve({code, signal}));
    });
    const deadline = Date.now() + 5_000;
    for (;;) {
        if (child.exitCode !== null) assert.fail(`service exited during startup: ${stderr}`);
        try {
            const response = await fetch(`http://127.0.0.1:${port}/health`);
            const text = await response.text();
            if (response.status === 200 && text === 'ok') break;
        } catch {}
        if (Date.now() > deadline) assert.fail(`service did not become healthy: ${stderr}`);
        await new Promise(resolve => setTimeout(resolve, 50));
    }
    if (windows) child.send('stop');
    else child.kill('SIGTERM');
    const result = await Promise.race([
        exited,
        new Promise((_, reject) => setTimeout(() => reject(Error('SIGTERM shutdown timed out')), 5_000)),
    ]);
    assert.deepEqual(result, {code: 0, signal: null}, stderr);
    assert.match(stdout, /"event":"shutdown","signal":"SIGTERM"/);
    const db = new DatabaseSync(database);
    const integrity = db.prepare('PRAGMA integrity_check').get();
    assert.equal(Object.values(integrity)[0], 'ok');
    db.close();
    const wal = database + '-wal';
    assert.ok(!fs.existsSync(wal) || fs.statSync(wal).size === 0, 'WAL should be checkpointed/truncated');
});

test('by default only a reverse proxy on the same host may name the client address', async t => {
    const client = await fixture(t, async () => ({status: 200}), undefined, undefined, undefined, {registrationBurst: 1});
    assert.equal(await client.register(hex(), false, hex(), '192.0.2.20'), 204);
    assert.equal(await client.register(hex(), false, hex(), '192.0.2.20'), 429);
    assert.equal(await client.register(hex(), false, hex(), '192.0.2.21'), 204);
    const {clientAddress} = require('./limits.cjs');
    const remote = {socket: {remoteAddress: '198.51.100.9'}, headers: {'x-forwarded-for': '192.0.2.20'}};
    assert.equal(clientAddress(remote), '198.51.100.9');
    assert.equal(clientAddress(remote, 0), '198.51.100.9');
    assert.equal(clientAddress({...remote, headers: {'x-forwarded-for': '10.0.0.1, 192.0.2.20, 198.51.100.8'}}, 2), '192.0.2.20');
});

test('report cooldown follows an installation across networks, counts only accepted uploads and expires at 24h', async t => {
    const db = new DatabaseSync(':memory:');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), db, undefined, hex(),
        {reports: {maxStored: 1}});
    const report = {schema: 1, profile: {device: {model: 'Test Phone', sdk: 36}}, journal: {}, recent_events: []};
    const send = (id, address = '192.0.2.1', body = report) => client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json', 'X-Forwarded-For': address,
            ...(id ? {'X-Ezcall-Report-ID': id} : {})}, body: JSON.stringify(body)});
    const id = randomUUID();
    assert.equal((await send('invalid')).status, 400);
    assert.equal((await send(id, undefined, {})).status, 400);
    const results = await Promise.all([send(id), send(id)]);
    assert.deepEqual(results.map(r => r.status).sort(), [204, 429]);
    assert.equal(results.find(r => r.status === 429).headers.get('retry-after'), '86400');
    assert.equal((await send(randomUUID())).status, 204);
    assert.equal((await send()).status, 204);
    assert.equal((await send()).status, 429);
    client.advance(86_399_999);
    const last = await send(id, '192.0.2.2');
    assert.equal(last.status, 429);
    assert.equal(last.headers.get('retry-after'), '1');
    assert.equal(last.headers.get('x-ezcall-limit'), 'report-day');
    client.advance(1);
    assert.equal((await send(id)).status, 204);
    assert.equal(db.prepare('SELECT count(*) AS n FROM report_quota WHERE digest=?').get(id).n, 0);
});

test('report quota survives handler restart and a failed database write does not consume it', async t => {
    const db = new DatabaseSync(':memory:');
    const key = hex();
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), db, undefined, key);
    const id = randomUUID();
    const body = JSON.stringify({schema: 1, profile: {device: {model: 'Test Phone', sdk: 36}},
        journal: {}, recent_events: []});
    const options = {method: 'POST', headers: {'Content-Type': 'application/json', 'X-Ezcall-Report-ID': id}, body};
    db.exec("CREATE TRIGGER broken BEFORE INSERT ON connection_reports BEGIN SELECT RAISE(FAIL, 'test'); END");
    assert.ok((await client.request('/v1/reports', options)).status >= 500);
    db.exec('DROP TRIGGER broken');
    assert.equal((await client.request('/v1/reports', options)).status, 204);
    const restarted = pushServer(db, () => assert.fail('Unexpected call delivery'), () => client.now,
        createHash('sha256').update(key).digest('hex'));
    restarted.listen(0, '127.0.0.1');
    await once(restarted, 'listening');
    try {
        const response = await fetch(`http://127.0.0.1:${restarted.address().port}/v1/reports`, options);
        assert.equal(response.status, 429);
        assert.equal(response.headers.get('retry-after'), '86400');
    } finally {
        await new Promise(resolve => restarted.close(resolve));
    }
});
