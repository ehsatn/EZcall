// Runtime-neutral signaling state machine shared by the Cloudflare Durable
// Object hub and the Node standalone hub.
//
// This module intentionally uses only standard JavaScript (no Node built-ins
// and no DOM-only globals) so it can be imported by both runtimes. Storage,
// timers, WebSocket acceptance and ticket/replay storage stay behind the host
// adapter supplied by each backend. That boundary keeps Cloudflare runtime
// constraints intact while making validation, capacity, matching, renewal,
// signaling, clean-close and expiry behavior identical.

export const LIMITS = Object.freeze({
  socketLimit: 300,
  deviceSocketLimit: 8,
  ipSocketLimit: 40,
  socketTtl: 60000,
  ipBurst: 60,
  ipWindowMs: 60000,
  maxTrackedIps: 4096,
});

export const STATUS = Object.freeze({
  BAD_REQUEST: 400,
  UNAUTHORIZED: 401,
  FORBIDDEN: 403,
  NOT_FOUND: 404,
  CONFLICT: 409,
  TOO_MANY_REQUESTS: 429,
});

export const CLOSE = Object.freeze({
  NORMAL: 1000,
  POLICY: 1008,
  DONE: 'done',
  EXPIRED: 'expired',
  GONE: 'gone',
  INVALID: 'invalid signal',
  RENEWED: 'renewed',
  UPDATE: 'update required',
});

// The shared signal payload cap matches the existing Cloudflare regex.
// Standalone framing allows a little extra so payloads above the application
// limit reach the shared validator and receive the same policy close instead
// of a transport-specific payload-too-large close. Much larger frames are
// still cut off by the WebSocket server's bounded maxPayload.
export const MAX_SIGNAL_BYTES = 48000;
export const MAX_SIGNAL_FRAME_BYTES = 262144;

const LINK_AUTH = /^EZ ([sr]) ([a-f0-9]{64})(?: ([a-f0-9]{64}))?$/;
const SIGNAL = /^[a-zA-Z0-9+/=]{40,48000}$/;

export function parseLinkAuth(value) {
  if (typeof value !== 'string') return null;
  const match = LINK_AUTH.exec(value);
  if (!match) return null;
  const [, role, first, second] = match;
  if (second && second === first) return null;
  return { role, keys: second ? [first, second] : [first], auth: value };
}

export function oppositeRole(role) {
  return role === 's' ? 'r' : 's';
}

export function isValidSignal(data) {
  return typeof data === 'string' && SIGNAL.test(data);
}

// A guard Access.redeem result may be a device string, null, or an object with
// a status. Replay markers are tagged so the hub can distinguish a reused
// ticket (409) from a malformed/expired ticket (401) or a rate limit (429).
export function ticketRejection(result) {
  if (typeof result === 'string') return null;
  if (!result) return STATUS.UNAUTHORIZED;
  if (result.device) return null;
  if (result.replay) return STATUS.CONFLICT;
  return result.status || STATUS.UNAUTHORIZED;
}

// Per-IP rolling window counter used by standalone upgrade admission. The
// Worker path uses Cloudflare's rate-limit binding with the same limits; both
// share LIMITS.ipBurst/ipWindowMs/maxTrackedIps.
export function createIpQuota({
  limit = LIMITS.ipBurst,
  windowMs = LIMITS.ipWindowMs,
  maxKeys = LIMITS.maxTrackedIps,
  now = () => Date.now(),
} = {}) {
  const buckets = new Map();
  return {
    take(ip) {
      const t = now();
      let bucket = buckets.get(ip);
      if (!bucket || bucket.until <= t) {
        if (!bucket && buckets.size >= maxKeys) return false;
        bucket = { until: t + windowMs, n: 0 };
        buckets.set(ip, bucket);
      }
      bucket.n += 1;
      return bucket.n <= limit;
    },
    prune() {
      const t = now();
      for (const [ip, bucket] of buckets) {
        if (bucket.until <= t) buckets.delete(ip);
      }
    },
    get size() {
      return buckets.size;
    },
  };
}

export function createSignalingEngine(host, options = {}) {
  const limits = { ...LIMITS, ...(options.limits || {}) };
  if (options.socketTtl != null) limits.socketTtl = options.socketTtl;
  if (options.capacity != null) limits.socketLimit = options.capacity;

  function capacityStatus({ device, source } = {}) {
    const open = host.list().filter(socket => host.isOpen(socket));
    if (device != null &&
        host.listTag('d' + device).filter(socket => host.isOpen(socket)).length >= limits.deviceSocketLimit)
      return STATUS.TOO_MANY_REQUESTS;
    if (open.length >= limits.socketLimit) return STATUS.TOO_MANY_REQUESTS;
    if (source != null &&
        open.filter(socket => host.meta(socket)?.ip === source).length >= limits.ipSocketLimit)
      return STATUS.TOO_MANY_REQUESTS;
    return null;
  }

  function register({ socket, role, keys, device, source }) {
    const now = host.now();
    // Renewal closes every prior open socket for the same role and room key,
    // including matched ones, so a reconnect cannot leave an old negotiation.
    const renewed = new Set();
    for (const key of keys) {
      for (const prev of host.listTag(role + key)) {
        if (prev === socket || !host.isOpen(prev) || renewed.has(prev)) continue;
        renewed.add(prev);
        host.close(prev, CLOSE.NORMAL, CLOSE.RENEWED);
      }
    }
    host.attach(socket, ['d' + device, ...keys.map(key => role + key)]);
    host.setMeta(socket, { role, keys, verified: true, at: now, ip: source, device });

    let matched = null;
    for (const key of keys) {
      const mate = host.listTag(oppositeRole(role) + key).find(candidate => {
        if (candidate === socket || !host.isOpen(candidate)) return false;
        const meta = host.meta(candidate);
        if (!meta?.verified) {
          host.close(candidate, CLOSE.POLICY, CLOSE.UPDATE);
          return false;
        }
        return !meta.id;
      });
      if (!mate) continue;

      const id = host.uuid();
      const sender = role === 's' ? socket : mate;
      const receiver = role === 's' ? mate : socket;
      for (const [peer, peerRole] of [[sender, 's'], [receiver, 'r']]) {
        const previous = host.meta(peer);
        host.setMeta(peer, {
          role: peerRole,
          id,
          key,
          at: now,
          verified: true,
          ip: previous?.ip,
          device: previous?.device,
        });
      }
      matched = { sender, receiver, id, key };
      break;
    }
    return matched;
  }

  function signal(socket, data) {
    const meta = host.meta(socket);
    if (!meta?.verified || !meta.id || meta.sent || !Number.isFinite(meta.at) ||
        host.now() - meta.at > limits.socketTtl || !isValidSignal(data))
      return host.close(socket, CLOSE.POLICY, CLOSE.INVALID);

    const other = host.listTag(oppositeRole(meta.role) + meta.key)
      .find(candidate => host.meta(candidate)?.id === meta.id);
    if (!other || !host.isOpen(other)) return host.close(socket, CLOSE.NORMAL, CLOSE.GONE);
    // The sender must transmit the first description before the receiver may answer.
    if (meta.role === 'r' && !host.meta(other)?.sent)
      return host.close(socket, CLOSE.POLICY, CLOSE.INVALID);

    host.setMeta(socket, { ...meta, sent: true });
    host.send(other, data);
    if (meta.role === 'r') {
      host.close(other, CLOSE.NORMAL, CLOSE.DONE);
      host.close(socket, CLOSE.NORMAL, CLOSE.DONE);
    }
  }

  function close(socket) {
    const meta = host.meta(socket);
    if (meta?.id && !meta.sent) {
      for (const other of host.listTag(oppositeRole(meta.role) + meta.key)) {
        if (other !== socket && host.isOpen(other) && host.meta(other)?.id === meta.id)
          host.close(other, CLOSE.NORMAL, CLOSE.GONE);
      }
    }
  }

  function nextDeadline() {
    const now = host.now();
    let earliest = Infinity;
    for (const socket of host.list()) {
      if (!host.isOpen(socket)) continue;
      const at = Number(host.meta(socket)?.at);
      const deadline = (Number.isFinite(at) ? at : now) + limits.socketTtl;
      if (deadline > now) earliest = Math.min(earliest, deadline);
    }
    return Number.isFinite(earliest) ? earliest : null;
  }

  async function scheduleExpiry() {
    await host.setExpiry(nextDeadline());
  }

  async function expire() {
    const now = host.now();
    for (const socket of host.list()) {
      if (!host.isOpen(socket)) continue;
      const at = Number(host.meta(socket)?.at);
      if (!Number.isFinite(at) || now - at >= limits.socketTtl)
        host.close(socket, CLOSE.NORMAL, CLOSE.EXPIRED);
    }
    await scheduleExpiry();
  }

  return {
    limits,
    capacityStatus,
    register,
    signal,
    close,
    nextDeadline,
    scheduleExpiry,
    expire,
  };
}
