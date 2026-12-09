'use strict';

const assert = require('node:assert/strict');
const {createHash, randomBytes, randomUUID} = require('node:crypto');
const {once} = require('node:events');
const {DatabaseSync} = require('node:sqlite');
const {test} = require('node:test');
const {pushServer} = require('./server.cjs');

async function fixture(t, deliver, database = new DatabaseSync(':memory:'), auth = randomBytes(32).toString('hex'), reportReadToken) {
    const now = 1_800_000_000_000;
    let time = now;
    const readKeyHash = reportReadToken && createHash('sha256').update(reportReadToken).digest('hex');
    const server = pushServer(database, deliver, () => time, readKeyHash);
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    t.after(async () => {
        await new Promise(resolve => server.close(resolve));
        database.close();
    });
    const request = (path, options) => fetch(`http://127.0.0.1:${server.address().port}${path}`, options);
    const post = async (path, body, bearer = auth) => (await request(path, {
        method: 'POST', headers: {authorization: `Bearer ${bearer}`}, body: JSON.stringify(body),
    })).status;
    return {
        register: (token, revoke = false, bearer) => post('/v1/device', {token, revoke}, bearer),
        ring: (call = randomUUID()) => post('/v1/ring', {call, at: now, proof: 'a'.repeat(64)}),
        request,
        advance: ms => { time += ms; },
        token: randomBytes(32).toString('hex'),
        now,
    };
}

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
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(report),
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

test('one Sender upload links Pong delivery and directional audio evidence to both phones', async t => {
    const token = randomBytes(32).toString('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), undefined, undefined, token);
    const ping = randomUUID();
    const audio = randomUUID();
    const receiverOnly = randomUUID();
    const send = async report => (await client.request('/v1/reports', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(report),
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
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(report),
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

test('pre-migration call rows never imply delivery', async t => {
    const db = new DatabaseSync(':memory:');
    db.exec(`CREATE TABLE routes (id TEXT PRIMARY KEY, token TEXT NOT NULL, expires INTEGER NOT NULL);
        CREATE TABLE calls (route TEXT NOT NULL, id TEXT NOT NULL, sent INTEGER NOT NULL, PRIMARY KEY (route, id));`);
    const auth = randomBytes(32).toString('hex');
    const route = createHash('sha256').update(auth).digest('hex');
    const client = await fixture(t, () => assert.fail('Unexpected call delivery'), db, auth);
    const id = randomUUID();
    db.prepare('INSERT INTO calls (route, id, sent) VALUES (?, ?, ?)').run(route, id, client.now);
    assert.equal(await client.register(client.token), 204);
    assert.equal(await client.ring(id), 502);
});
