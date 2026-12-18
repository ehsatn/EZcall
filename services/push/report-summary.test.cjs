'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const {collect} = require('./report-summary.cjs');

test('reports count each event once, isolate builds and omit unrelated data', () => {
    const groups = new Map();
    const sender = build => ({role: 'sender', report: {
        schema: 1, private_note: 'never-display',
        profile: {device: {model: 'POCO'}, app: {version_code: build},
            call_audio: {shizuku_running: true, shizuku_authorized: false}},
        recent_events: ['AUDIO_FAILED', 'AUDIO_FAILED', 'AUDIO_ACTIVE'],
        audio_setup: {last_shizuku_issue: 'denied'}
    }});
    collect(groups, {reports: [sender(1), sender(2)]});
    collect(groups, {reports: [sender(1)]});
    assert.equal(groups.size, 2);
    const rows = [...groups.values()];
    assert.deepEqual(rows.map(g => g.n), [2, 1]);
    assert.deepEqual(rows[0].counts, [2,0,0,0,0,2,2,2,2,0]);
    assert.ok(!JSON.stringify(rows).includes('never-display'));
});

test('a successful retry retains the initial timeout and stays separate from sender diagnostics', () => {
    const groups = new Map();
    collect(groups, {reports: [{role: 'android_receiver', report: {schema: 2, test: {model: '<phone>'},
        attempts: [{error:'timeout'}, {stage:'round_trip'}]}}, {role:'sender', report:{schema:99}}]});
    assert.equal(groups.size, 1);
    const [row] = groups.values();
    assert.equal(row.labels[0], 'android_receiver test');
    assert.equal(row.labels[2], '_phone_');
    assert.deepEqual(row.counts, [1,0,0,0,0,0,0,0,1]);
});
