'use strict';
// Read pages on stdin. Only counters and bounded compatibility labels leave this process.
const {createInterface} = require('node:readline');
const label = v => String(v ?? '?').replace(/[^\p{L}\p{N} ._()+/-]/gu, '_').slice(0, 64);
const failures = new Set(['AUDIO_FAILED', 'BLE_DROPPED', 'BLE_HANDSHAKE_TIMEOUT', 'RELAY_UNCLEAN_RESTART']);
function sample({role, report: r}) {
    if (r?.schema === 1 && role === 'sender' && r.profile?.device) {
        const {device: d, app, call_audio: audio} = r.profile;
        const events = new Set(r.recent_events);
        const flags = [...failures].map(code => +events.has(code));
        const stalled = r.audio_attempts?.some(a => a.stage === 'inject_stalled');
        const issue = r.audio_setup?.last_shizuku_issue;
        const known = audio?.shizuku_running === true && typeof audio.shizuku_authorized === 'boolean';
        return {key: [role, d.brand || d.manufacturer, d.model, d.release, d.incremental, app?.version, app?.version_code],
            flags: [...flags, +!!stalled, +(known && !audio.shizuku_authorized), +known, +!!issue,
                +events.has('AUDIO_ACTIVE'), +(r.audio_attempts?.some(a => a.uplink_check === 'reached') || false)]};
    }
    if (r?.schema === 2 && r.test) {
        const t = r.test;
        const any = error => +(r.attempts?.some(a => a.error === error) || false);
        return {key: [role + ' test', '', t.model, t.os, t.firmware, t.app, t.app_build],
            flags: [any('timeout'), any('link_lost'), any('auth_failed'), any('permission_denied'), any('not_paired'),
                any('gatt_failed'), any('scan_failed'), any('services_failed'),
                +(r.attempts?.some(a => !a.error && a.stage === 'round_trip') || false)]};
    }
    if (r?.schema === 3 && r.device) {
        const d = r.device;
        const codes = new Set(r.events?.map(e => e.code));
        return {key: [role, 'Apple', d.model, d.os, d.firmware, d.app, d.app_build],
            flags: ['ble_link_reset','ble_disconnected','ble_authenticated','call_audio_active'].map(c => +codes.has(c))};
    }
}
function collect(groups, page) {
    for (const row of page.reports) {
        const s = sample(row);
        if (!s) continue;
        const labels = s.key.map(label);
        const key = JSON.stringify(labels);
        const group = groups.get(key) || {labels, n: 0, counts: s.flags.map(() => 0)};
        group.n++;
        s.flags.forEach((v, i) => { group.counts[i] += v; });
        groups.set(key, group);
    }
}
module.exports = {collect};
if (require.main === module) (async () => {
    const groups = new Map();
    let rows = 0, first = Infinity, last = 0, remaining = true;
    for await (const line of createInterface({input: process.stdin})) {
        if (!line.trim()) continue;
        const page = JSON.parse(line.replace(/^\uFEFF/, ''));
        collect(groups, page);
        for (const r of page.reports) {
            rows++;
            first = Math.min(first, r.received);
            last = Math.max(last, r.received);
        }
        remaining = !!page.next_before;
    }
    if (!rows || remaining || !Number.isFinite(first + last)) throw Error();
    const data = JSON.stringify({rows, first, last, groups: [...groups.values()]}).replaceAll('<', '\\u003c');
    const template = require('node:fs').readFileSync(__dirname + '/report-summary.html', 'utf8');
    process.stdout.write(template.replace('/*DATA*/null', () => data));
})().catch(() => { console.error('Report input unavailable or incomplete.'); process.exitCode = 1; });
