'use strict';

const {open} = require('node:fs/promises');
const {join} = require('node:path');
const {pipeline} = require('node:stream/promises');
const {RateLimiter, clientKey} = require('./limits.cjs');

// A single public artifact, independent of the authenticated push and report APIs.
// Never resolve user-supplied paths against the service directory or its database volume.
const modelPath = '/models/vosk-fa-digits-0.42-v1.zip';
const modelBytes = 30_511_641;

async function serveModel(req, res, file) {
    if (!['GET', 'HEAD'].includes(req.method)) return res.writeHead(405, {Allow: 'GET, HEAD'}).end();
    const range = req.headers.range;
    const match = range?.match(/^bytes=(\d+)-(\d*)$/);
    const start = match ? Number(match[1]) : 0;
    const end = match?.[2] ? Math.min(Number(match[2]), modelBytes - 1) : modelBytes - 1;
    if ((range != null && !match) || start > end) {
        return res.writeHead(416, {'Content-Range': `bytes */${modelBytes}`}).end();
    }
    let handle;
    try {
        handle = await open(file, 'r');
        const stat = await handle.stat();
        if (!stat.isFile() || stat.size !== modelBytes) return res.writeHead(503).end();
        const headers = {
            'Content-Type': 'application/zip',
            'Content-Length': end - start + 1,
            'Accept-Ranges': 'bytes',
            'Cache-Control': 'public, max-age=31536000, immutable, no-transform',
            'X-Content-Type-Options': 'nosniff',
        };
        if (match) headers['Content-Range'] = `bytes ${start}-${end}/${modelBytes}`;
        res.writeHead(match ? 206 : 200, headers);
        if (req.method === 'HEAD') return res.end();
        await pipeline(handle.createReadStream({start, end}), res);
    } catch (error) {
        if (!res.headersSent) res.writeHead(error.code === 'ENOENT' ? 404 : 503).end();
        else res.destroy();
    } finally {
        await handle?.close().catch(() => {});
    }
}

function modelHandler(file = join(__dirname, modelPath), trustProxy = 'loopback', clock = Date.now) {
    const downloads = new RateLimiter({capacity: 24, perMs: 60_000});
    let active = 0;
    return async (req, res) => {
        if (active >= 16 || !downloads.take(clientKey(req, trustProxy), clock())) {
            return res.writeHead(429, {'Retry-After': '10'}).end();
        }
        active++;
        try { return await serveModel(req, res, file); }
        finally { active--; }
    };
}

module.exports = {modelPath, modelHandler};
