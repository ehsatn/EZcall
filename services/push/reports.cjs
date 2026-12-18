'use strict';

const {createHash, createHmac, randomBytes, timingSafeEqual} = require('node:crypto');
const {RateLimiter} = require('./limits.cjs');

const minute = 60_000;
const day = 1440 * minute;
const retention = 30 * day;
// A Sender upload can embed two Receiver observations of up to 7 KB each.
const maxBytes = 16 * 1024;
const maxStored = 5_000;
const readLimit = 50;
const hexKey = /^[a-f0-9]{64}$/;
const readTokenPattern = /^Bearer ([a-f0-9]{64})$/;
const eventCodes = new Set(`RELAY_START RELAY_STOP RELAY_UNCLEAN_RESTART BLUETOOTH_OFF BLE_ADVERTISE_FAILED
    BLE_UNSUPPORTED BLE_SERVER_RESTART BLE_CONNECTED BLE_AUTHENTICATED BLE_HANDSHAKE_TIMEOUT BLE_DROPPED BLE_LINK_ENDED
    AUDIO_COMPONENT AUDIO_OFFERED AUDIO_ACTIVE AUDIO_FAILED AUDIO_ROUTE_SWITCH AUDIO_ENDED UPLINK_CHECK
    AUDIO_ATTEMPT AUDIO_TRANSPORT AUDIO_GUIDED_RESULT AUDIO_INPUT`.split(/\s+/));

const fields = (keys, check) => Object.fromEntries(keys.split(/\s+/).map(key => [key, check]));
// Device and build identifiers: Build.MODEL values such as "moto g(7) plus" and Apple models such as "iPhone15,2"
// need parentheses, plus and comma. No other punctuation, no control characters and no non-ASCII text.
const text = value => typeof value === 'string' && /^[A-Za-z0-9 _.,:/()+-]{0,64}$/.test(value);
const integer = value => Number.isSafeInteger(value) && value >= 0;
const counter = value => integer(value) && value <= 2_147_483_647;
const ordinal = value => counter(value) && value > 0;
const flag = value => typeof value === 'boolean';
const choices = values => {
    const allowed = new Set(values.split(/\s+/));
    return value => allowed.has(value);
};
const status = value => integer(value) && value <= 65_535;
const attemptTime = value => integer(value) && value <= 120_000;
const modelName = value => text(value) && value.length > 0 && value === value.trim();
const reportRole = choices('sender android_receiver iphone_receiver');
const ordered = (value, limit, check) => Array.isArray(value) && value.length <= limit &&
    value.every((entry, index) => check(entry) && (index === 0 || entry.elapsed_ms >= value[index - 1].elapsed_ms));
const route = choices('normal redirect');
const simState = value => typeof value === 'string' && /^(?:absent|ready|locked|network_locked|other_\d{1,3})$/.test(value);
const audioMethod = choices('ROOT SHIZUKU WIRELESS USB');
const guidedResult = choices('BOTH RECEIVER_ONLY THIRD_PHONE_ONLY NEITHER UNAVAILABLE');
const eventDetails = {
    code: code => eventCodes.has(code),
    elapsed_ms: integer,
    reason: choices(`stack_disconnected acl_disconnected peer_unsubscribed receiver_disconnected
        handshake_timeout gatt_subscription gatt_write gatt_indication gatt_indication_timeout
        gatt_audio_timeout frame_failed sharing_changed
        unknown`),
    source: choices('sender peer stack unknown'),
    status,
    screen_on: flag,
    relay_running: flag,
    subscribed: flag,
    hello: flag,
    route,
    selection: choices('calibration guided platform_normal manual_normal manual_redirect firmware_normal saved_calibration learned automatic fallback'),
    media: choices('wifi gatt coc'),
    direct: choices('unknown both playback microphone none'),
    guided: flag,
    path: choices('wifi bluetooth'),
    direction: choices('uplink_received downlink_sent'),
    result: choices('both receiver_only third_phone_only neither unavailable reached unknown'),
    fallback: flag,
    coc_close: choices('setup_timeout binding frame end read write blocked write_timeout stream local'),
    handover: choices('requested confirmed restart learned'),
    route_failed: flag,
    attempt: ordinal,
    trial: ordinal,
    ...fields('packets_received expired_before_helper', counter),
};
const audioStage = choices(`intercept_unavailable redirect_unavailable call_mode downlink_open uplink_open
    waiting_receiver activate isolation route_lost capture capture_stalled inject inject_stalled ended`);
const audioAttempt = {
    attempt: ordinal,
    trial: ordinal,
    elapsed_ms: integer,
    stage: audioStage,
    stall: choices('playback_head capture_worker write_worker stale_capture write_zero'),
    route,
    active_route: route,
    ...fields(`duration_ms received_ms voiced_ms missing_ms downlink_ms expired_frames overflow_frames
        underruns first_pcm_ms output_type`, counter),
    written_receiver_bytes: integer,
    open_error: choices('permission_denied unsupported invalid_format invalid_state api_missing not_initialized not_recording unknown'),
    ...fields('read_error write_error', value => Number.isInteger(value) && value >= -65_535 && value < 0),
    ...fields('microphone_muted mute_requested', flag),
    ...fields('telephony_rx telephony_tx interceptable mic_trial', flag),
    tap_state: choices('pending reading unavailable no_data silent weak unmatched matched capture_silenced tap_silenced read_error'),
    ...fields('tap_score reply_score', value => Number.isInteger(value) && value >= 0 && value <= 9),
    ...fields('rx_hz tx_hz tap_hz', value => [8000, 16000, 48000].includes(value)),
    rx_channels: value => value === 1 || value === 2,
    sim_path: choices('system rx tx both'),
    handset_method: choices('default mute low gain'),
    playback: choices('muted minimum audible'),
    direct: eventDetails.direct,
    uplink_check: choices('reached unknown'),
};
const componentIdentity = choices('shell root other');
const bridgeVersion = value => ordinal(value) && value <= 255;
const validComponent = value => validFields(value, {
    identity: componentIdentity,
    bridge: bridgeVersion,
    ...fields(`telephony_tx telephony_rx capture_audio_output call_audio_interception
        modify_audio_routing modify_phone_state read_privileged_phone_state`, flag),
}) && componentIdentity(value.identity) && bridgeVersion(value.bridge);
const setupState = choices('live invalid unconfigured unreachable');
const validSetup = value => validFields(value, {
    state: setupState,
    last_component: validComponent,
    age_minutes: age => integer(age) && age < 1440,
    last_wireless_error: choices('port_not_found connect_failed identity_unverified timeout permission_denied component_not_ready other'),
    last_shizuku_issue: choices('inactive unsupported denied request_failed no_prompt limited_audio bind_timeout component_not_ready launch_failed'),
    ...fields('wireless_enabled wireless_paired', flag),
}) && setupState(value.state) && (value.last_component == null
    ? value.age_minutes == null
    : value.state !== 'live' && integer(value.age_minutes));
const profile = {
    device: {...fields('manufacturer brand model device incremental release security_patch soc', text), sdk: integer},
    app: {version: text, version_code: integer},
    bluetooth: {...fields(`adapter enabled le_peripheral le_2m_phy le_coded_phy le_extended_advertising`, flag),
        le_max_advertising_data: integer},
    telephony: {feature: flag, sim_state: simState, modems: integer},
    call_audio: {...fields(`pstn_audio_api handset_isolation_api enabled normal_mode_only root_available
        shizuku_running shizuku_supported shizuku_authorized interceptable uplink_confirmed_normal uplink_confirmed_redirect`, flag),
        method: audioMethod, ...fields('remembered_route next_route', route),
        guided_tests: fields('REDIRECT NORMAL', guidedResult)},
    power: {...fields(`ignoring_battery_optimizations background_restricted power_save device_idle
        notifications_enabled xiaomi_family`, flag), standby_bucket: integer},
    network: {wifi: flag},
    relay: {...fields('running connected waiting_for_bluetooth nearby_permission', flag),
        ...fields('paired_receivers paused_receivers', integer)},
};
const reportFields = {
    schema: value => value === 1,
    profile,
    journal: {...fields(`events relay_starts unclean_restarts reboots links_authenticated links_dropped connected_minutes
        handshake_timeouts server_restarts bluetooth_off audio_offered audio_active audio_failed audio_route_switches`, integer),
        drops_per_connected_hour: value => typeof value === 'string' && /^\d{1,5}\.\d{2}$/.test(value)},
    recent_events: value => Array.isArray(value) && value.length <= 40 && value.every(code => eventCodes.has(code)),
    event_details: value => ordered(value, 40, entry => validFields(entry, eventDetails) &&
        eventCodes.has(entry.code) && eventDetails.elapsed_ms(entry.elapsed_ms)),
    audio_details: value => ordered(value, 40, entry => validFields(entry, eventDetails) &&
        eventCodes.has(entry.code) && eventDetails.elapsed_ms(entry.elapsed_ms)),
    audio_component: validComponent,
    audio_setup: validSetup,
    audio_attempts: value => ordered(value, 8, entry => validFields(entry, audioAttempt) &&
        ordinal(entry.attempt) && integer(entry.elapsed_ms) && route(entry.route) && audioStage(entry.stage) &&
        counter(entry.received_ms) && counter(entry.voiced_ms) && entry.voiced_ms <= entry.received_ms),
    connection_test: value => validConnectionTest(value) && value.test.role === 'sender',
    receiver_reports: value => Array.isArray(value) && value.length <= 2 && value.every(validReceiverObservation),
    audio_tests: value => Array.isArray(value) && value.length <= 6 && value.every(validAudioTest),
};

const stages = new Set('prerequisites discovery gatt services authentication round_trip'.split(' '));
const issues = new Set(`bluetooth_off permission_denied not_paired paused relay_off location_off scan_failed gatt_failed
    services_failed auth_failed link_lost timeout send_failed`.split(/\s+/));
const timelineSteps = choices(`${[...stages].join(' ')} ping_sent ping_received pong_queued pong_received pong_decoded pong_rejected`);
const timelineFields = {
    step: timelineSteps, elapsed_ms: attemptTime, error: value => issues.has(value), status,
    screen_on: flag, service_running: flag, app_active: flag,
};
const attemptId = value => typeof value === 'string' &&
    /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(value);
const attemptFields = {
    stage: value => stages.has(value), error: value => issues.has(value),
    status, elapsed_ms: attemptTime, attempt_id: attemptId,
    observation: choices('initiator responder'),
    pong_delivery: {...fields('submitted callback complete timed_out abandoned', flag),
        submit_status: status, callback_status: status},
    timeline: value => ordered(value, 24, entry => validFields(entry, timelineFields) &&
        timelineSteps(entry.step) && attemptTime(entry.elapsed_ms)),
    milestones: value => Array.isArray(value) && value.length <= stages.size && value.every(stage => stages.has(stage)),
};
const attempts = value => Array.isArray(value) && value.length <= 2 && value.every(attempt =>
        validFields(attempt, attemptFields) && stages.has(attempt.stage) && integer(attempt.elapsed_ms) &&
        Array.isArray(attempt.milestones) && (attempt.error != null || attempt.stage === 'round_trip') &&
        (attempt.observation == null || attemptId(attempt.attempt_id)) &&
        (attempt.pong_delivery == null || attempt.observation === 'responder') &&
        (attempt.timeline == null || attempt.timeline.every(step => step.elapsed_ms <= attempt.elapsed_ms)));
const testFields = {
    schema: value => value === 2,
    test: {role: reportRole,
        ...fields('model os app firmware app_build', text),
        ...fields('bluetooth_on nearby_permission power_save battery_optimized background_restricted screen_on service_running app_active', flag)},
    attempts: value => attempts(value) && value.every(attempt => attempt.observation !== 'responder'),
    peer_attempts: value => attempts(value) && value.every(attempt => attempt.observation === 'responder'),
};
function validConnectionTest(value) {
    return value?.schema === 2 && validFields(value, testFields) && !!value.test?.role && !!value.test?.model?.trim() &&
        !!value.test.os?.trim() && Array.isArray(value.attempts) &&
        (value.attempts.length > 0 || value.peer_attempts?.length > 0);
}

const probeEntries = value => Array.isArray(value) && value.length <= 6 && value.every(probe =>
    validFields(probe, {diagnostic_id: attemptId, ...fields('offered active downlink_played', flag)}) && attemptId(probe.diagnostic_id));
function validReceiverObservation(value) {
    return value?.schema === 2 && validFields(value, {...testFields, audio_probes: probeEntries}) &&
        (value.test?.role === 'android_receiver' || value.test?.role === 'iphone_receiver') &&
        !!value.test.model?.trim() && !!value.test.os?.trim() && Array.isArray(value.attempts);
}

const audioTestFields = {
    diagnostic_id: attemptId, attempt: ordinal, mode: route, active_mode: route,
    media: choices('gatt coc wifi'), selection: choices('calibration'),
    state: choices('started active ended passed'), ...fields('downlink_played uplink_reached', flag),
};
function validAudioTest(value) {
    return validFields(value, audioTestFields) && attemptId(value.diagnostic_id) && ordinal(value.attempt) &&
        route(value.mode) && audioTestFields.media(value.media) && value.selection === 'calibration' &&
        audioTestFields.state(value.state) && flag(value.downlink_played) && flag(value.uplink_reached) &&
        (value.state !== 'passed' || (value.downlink_played && value.uplink_reached));
}
const receiverEvent = choices('ble_disconnected ble_link_reset ble_authenticated call_audio_active');
const receiverEventFields = {
    code: receiverEvent,
    at_ms: integer,
    during_call: flag,
    system_reconnecting: flag,
    status,
};
const appleModel = value => typeof value === 'string' && /^(iPhone|iPad)\d{1,3},\d{1,3}$/.test(value);
const softwareVersion = value => typeof value === 'string' && /^\d{1,9}(\.\d{1,9}){0,3}$/.test(value);
const appleFirmware = value => typeof value === 'string' && /^\d{1,3}[A-Z]\d{1,6}[a-z]?$/.test(value);
const receiverAudioEvent = choices(`microphone_tap_started microphone_tap_late microphone_muted microphone_input_timeout engine_started
    engine_start_failed session_paused route_changed link_recovering audio_resumed sender_audio_active audio_setup
    bluetooth_write_paused playout downlink stream_closed`);
const receiverAudioEventFields = {
    code: receiverAudioEvent,
    elapsed_ms: integer,
    mode: route,
    transport: choices('ble call gatt l2cap wifi wifi_pcm'),
    media: choices('legacy gatt coc wifi'),
    ...fields('muted uplink wifi_pcm_offered', flag),
    ...fields('duration_ms payload_bytes packet_ms underruns trims received missing missing_audio_ms max_arrival_gap_ms', integer),
};
const receiverAudioFields = {
    started_at_ms: integer,
    events: value => ordered(value, 50, entry => validFields(entry, receiverAudioEventFields) &&
        receiverAudioEvent(entry.code) && integer(entry.elapsed_ms)),
    uplink: {
        ...fields('encoded submitted expired overflow oversized queue_samples queue_p95_ms queue_max_ms', integer),
        queue_p95_capped: flag,
    },
};
const receiverReportFields = {
    schema: value => value === 3,
    device: {...testFields.test, model: appleModel, os: softwareVersion, app: softwareVersion,
        app_build: softwareVersion, firmware: appleFirmware},
    events: value => Array.isArray(value) && value.length <= 40 && value.every((entry, index) =>
        validFields(entry, receiverEventFields) && receiverEvent(entry.code) && integer(entry.at_ms) &&
        flag(entry.during_call) && (index === 0 || entry.at_ms >= value[index - 1].at_ms)),
    last_call_audio: value => validFields(value, receiverAudioFields) && integer(value.started_at_ms) &&
        Array.isArray(value.events) && !!value.uplink,
};

function validFields(value, rules) {
    return value !== null && typeof value === 'object' && !Array.isArray(value) &&
        Object.entries(value).every(([key, item]) => {
            if (!Object.hasOwn(rules, key)) return false;
            const rule = rules[key];
            return typeof rule === 'function' ? item === null || rule(item) : validFields(item, rule);
        });
}

function validReport(value) {
    if (value?.schema === 3) {
        return validFields(value, receiverReportFields) && value.device?.role === 'iphone_receiver' &&
            appleModel(value.device.model) && softwareVersion(value.device.os) && softwareVersion(value.device.app) &&
            softwareVersion(value.device.app_build) && Array.isArray(value.events);
    }
    if (value?.schema === 2) {
        return validConnectionTest(value);
    }
    return validFields(value, reportFields) && value.schema === 1 && !!value.profile?.device?.model?.trim() &&
        integer(value.profile.device.sdk) && !!value.journal && Array.isArray(value.recent_events);
}

function connectionReports(database, clock, readKeyHash, limits = {}) {
    if (!hexKey.test(readKeyHash ?? '')) return null;
    const perMinute = new RateLimiter({capacity: limits.perMinute ?? 6, perMs: minute});
    const perDay = new RateLimiter({capacity: limits.perDay ?? 50, perMs: day});
    const stored = limits.maxStored ?? maxStored;
    const readKeyDigest = Buffer.from(readKeyHash, 'hex');
    database.exec(`
        CREATE TABLE IF NOT EXISTS report_quota (digest TEXT PRIMARY KEY, until_ms INTEGER NOT NULL);
        CREATE INDEX IF NOT EXISTS report_quota_expiry ON report_quota(until_ms);
        CREATE TABLE IF NOT EXISTS report_salt (id INTEGER PRIMARY KEY CHECK(id=1), secret BLOB NOT NULL);
        CREATE TABLE IF NOT EXISTS connection_reports (
            id INTEGER PRIMARY KEY AUTOINCREMENT, received INTEGER NOT NULL, report TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS connection_reports_by_received ON connection_reports(received);
    `);
    database.prepare('INSERT OR IGNORE INTO report_salt VALUES (1, ?)').run(randomBytes(32));
    const salt = database.prepare('SELECT secret FROM report_salt WHERE id=1').get().secret;
    const quota = database.prepare('SELECT until_ms FROM report_quota WHERE digest=?');
    const charge = database.prepare('INSERT OR REPLACE INTO report_quota VALUES (?, ?)');
    const clearQuota = database.prepare('DELETE FROM report_quota WHERE until_ms <= ?');
    const expire = database.prepare('DELETE FROM connection_reports WHERE received <= ?');
    const recent = database.prepare('SELECT count(*) AS total FROM connection_reports WHERE received > ?');
    const count = database.prepare('SELECT count(*) AS total FROM connection_reports');
    const save = database.prepare('INSERT INTO connection_reports (received, report) VALUES (?, ?)');
    // Keep intake open when storage is full: the newest reports describe the current builds.
    const evict = database.prepare(`DELETE FROM connection_reports WHERE id IN (
        SELECT id FROM connection_reports ORDER BY id ASC LIMIT ?)`);
    const list = database.prepare(`
        WITH identified AS (
            SELECT id, received, report,
                trim(coalesce(json_extract(report, '$.device.model'), json_extract(report, '$.test.model'),
                    json_extract(report, '$.profile.device.model'))) AS model,
                coalesce(json_extract(report, '$.device.role'), json_extract(report, '$.test.role'), 'sender') AS role
            FROM connection_reports WHERE id < $before
        )
        SELECT id, received, report, model, role FROM identified
        WHERE ($model IS NULL OR model = $model) AND ($role IS NULL OR role = $role)
        AND ($attempt IS NULL
            OR EXISTS (SELECT 1 FROM json_each(report, '$.attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
            OR EXISTS (SELECT 1 FROM json_each(report, '$.peer_attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
            OR EXISTS (SELECT 1 FROM json_each(report, '$.connection_test.attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
            OR EXISTS (SELECT 1 FROM json_each(report, '$.connection_test.peer_attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
            OR EXISTS (SELECT 1 FROM json_each(report, '$.audio_tests') WHERE json_extract(value, '$.diagnostic_id') = $attempt)
            OR EXISTS (
                SELECT 1 FROM json_each(report, '$.receiver_reports') AS receiver
                WHERE EXISTS (SELECT 1 FROM json_each(receiver.value, '$.attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
                   OR EXISTS (SELECT 1 FROM json_each(receiver.value, '$.peer_attempts') WHERE json_extract(value, '$.attempt_id') = $attempt)
                   OR EXISTS (SELECT 1 FROM json_each(receiver.value, '$.audio_probes') WHERE json_extract(value, '$.diagnostic_id') = $attempt)))
        ORDER BY id DESC LIMIT $limit
    `);
    const cleanup = setInterval(() => {
        const now = clock();
        perMinute.prune(now);
        perDay.prune(now);
        try { expire.run(now - retention); clearQuota.run(now); }
        catch { console.warn('Connection report cleanup failed'); }
    }, 60 * minute).unref();

    return {close: () => clearInterval(cleanup), async handle(req, res, url, client = 'unknown') {
        if (req.method === 'GET') {
            const key = readTokenPattern.exec(req.headers.authorization ?? '')?.[1];
            if (!key || !timingSafeEqual(readKeyDigest, createHash('sha256').update(key).digest())) {
                return res.writeHead(401).end();
            }
            const before = Number(url.searchParams.get('before') ?? Number.MAX_SAFE_INTEGER);
            const attempt = url.searchParams.get('attempt_id');
            const model = url.searchParams.get('model');
            const role = url.searchParams.get('role');
            if (!Number.isSafeInteger(before) || before < 1 || (attempt !== null && !attemptId(attempt)) ||
                (model !== null && !modelName(model)) || (role !== null && !reportRole(role))) {
                return res.writeHead(400).end();
            }
            expire.run(clock() - retention);
            const rows = list.all({before, attempt, model, role, limit: readLimit});
            const reports = rows.map(row => ({...row, report: JSON.parse(row.report)}));
            res.writeHead(200, {'Content-Type': 'application/json'}).end(JSON.stringify({reports,
                next_before: reports.length === readLimit ? reports.at(-1).id : null}));
            return;
        }
        if (req.method !== 'POST') return res.writeHead(405, {Allow: 'GET, POST'}).end();
        if (req.headers['content-type']?.split(';')[0].trim() !== 'application/json') return res.writeHead(415).end();
        const installation = req.headers['x-ezcall-report-id'];
        if (installation !== undefined && !/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(installation)) {
            return res.writeHead(400, {Connection: 'close'}).end();
        }
        // Separate abuse limits apply even to clients rotating their anonymous installation ID.
        const arrival = clock();
        if (!perMinute.allowed(client, arrival) || !perDay.allowed(client, arrival)) {
            const wait = perDay.allowed(client, arrival) ? 60 : 3600;
            return res.writeHead(429, {'Retry-After': String(wait), Connection: 'close'}).end();
        }
        perMinute.take(client, arrival);
        perDay.take(client, arrival);
        const chunks = [];
        let bytes = 0;
        let value;
        try {
            for await (const chunk of req.iterator({destroyOnReturn: false})) {
                bytes += chunk.length;
                if (bytes > maxBytes) return res.writeHead(413, {Connection: 'close'}).end();
                chunks.push(chunk);
            }
            value = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        } catch { return res.writeHead(400).end(); }
        if (!validReport(value)) return res.writeHead(400).end();
        const now = clock();
        // Older apps lack a random installation ID. Approximate their quota by network, role and model.
        const device = value.device ?? value.test ?? value.profile.device;
        const identity = installation ?? JSON.stringify([client, device.role ?? 'sender', device.model.trim()]);
        const digest = createHmac('sha256', salt).update(identity).digest('hex');
        database.exec('BEGIN IMMEDIATE');
        try {
            const remaining = (quota.get(digest)?.until_ms ?? 0) - now;
            if (remaining > 0) {
                database.exec('ROLLBACK');
                return res.writeHead(429, {'Retry-After': String(Math.ceil(remaining / 1000)),
                    'X-Ezcall-Limit': 'report-day'}).end();
            }
            if (recent.get(now - minute).total >= (limits.globalPerMinute ?? 60)) {
                database.exec('ROLLBACK');
                return res.writeHead(429, {'Retry-After': '60'}).end();
            }
            expire.run(now - retention);
            const excess = count.get().total - stored + 1;
            if (excess > 0) evict.run(excess);
            save.run(now, JSON.stringify(value));
            charge.run(digest, now + day);
            database.exec('COMMIT');
        } catch (error) {
            database.exec('ROLLBACK');
            throw error;
        }
        return res.writeHead(204).end();
    }};
}

module.exports = {connectionReports};
