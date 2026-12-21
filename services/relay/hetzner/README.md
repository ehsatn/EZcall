# EZcall on Hetzner

The active deployment uses the existing Nginx server on the shared Ubuntu host. This directory records the configuration used on 15 December 2026. Each socket belongs to a pairing or key rotation. It does not represent a unique user. Direct WebRTC traffic does not traverse the signaling process.

| Host | Endpoint | Purpose |
| --- | --- | --- |
| signal.nian.trade | HTTPS /health and WSS /v1/link on 443 | First rendezvous choice, Node 24 and ws 8.23.2 |
| turn.nian.trade | UDP and TCP 3478, TLS 5349 | STUN and restricted TURN with UDP relay ports 65100–65227 |
| connect.nian.trade | HTTPS and WSS 443 | Alias for the original primary Worker |
| connect-backup.nian.trade | HTTPS and WSS 443 | Alias for the original secondary Worker |

The two direct names currently resolve through the existing DNS-only wildcard. Keep them on the Hetzner address if the wildcard changes. Both Cloudflare aliases are separate custom domains on the domain account. Do not proxy TURN through an ordinary HTTPS route.

## Additional TURN servers

The primary accepts a pool of public IPv4 relays with no fixed count limit. A keyed hash of room and lease expiry selects up to three distinct addresses for both capable peers. Reconnecting with the same lease and unchanged pool returns the same addresses, including after a restart. Requests beyond 12 eligible TURN attempts per verified device pair per 60 seconds receive no new relay credentials or overflow. Direct negotiation remains available. There is no daily pair quota. Clients advertise `X-EZ-Turn: 1` on the primary WebSocket. Only a granted primary TURN lease includes additional credentials. Each endpoint uses the same expiring username and its own HMAC secret. Direct attempts, Cloudflare overflow and older clients retain their original behavior. The primary capacity gate still applies.

Maintain `/opt/ezcall/access/extra-turn.json` as a JSON array of objects with `ip` and `secret` fields. Use a distinct random 64-character lowercase hex secret per host matching its coturn static auth secret. Keep this file root:65534 mode 0640 outside Git. Validate the public addresses, check allocation and bidirectional media, then restart only signal during a quiet period. Restarting disconnects waiting sockets. An empty array disables additional endpoints on restart.

The Iran node at 2.188.243.244 runs `ezcall-turn.service` under systemd with a private root at `/opt/ezcall-turn`. It uses the coturn 4.19.2 executable and libraries from the pinned image in compose.yaml. Refresh these separately when updating the image. Protect secret.conf as root-only. Clients use UDP or TCP 3478, with UDP relay ports 65100–65163. The node caps allocations at 48 and bandwidth at 2,304,000 bytes/s per direction. The Hetzner meter does not count Iran allocations. Both transports passed a two-peer synthetic relay test. Device calls remain to be tested.

## Operations

- The project is in /opt/ezcall. The parent is root:www-data mode 0750 so Nginx can read the HTTP challenge directory. Keep both secret directories root:65534 mode 0750 and secret files 0640. The services run as unprivileged container users with read-only filesystems. Docker publishes only the signaling service to loopback. Only the local Nginx proxy supplies X-Real-IP. Use one process because room matching is in memory.
- The deployed app directory contains standalone.cjs, signaling.mjs, guard.cjs, identity.cjs, ticket.mjs, meter.cjs, overflow.cjs, worker.mjs, pool.mjs, report.cjs and the production npm dependencies. Create state/usage as UID 65534 mode 0700 before starting the collector. Keep the two image digests from compose.yaml. Validate changes with `docker compose config -q`. Update only the affected service with `docker compose up -d --no-deps signal` or `docker compose up -d --no-deps turn`. Changes to a bind-mounted file can require restarting the corresponding process. A TURN restart ends relayed calls.
- The Nginx include is /etc/nginx/sites-enabled/zz-ezcall. Check `nginx -t` before a graceful reload. Certbot uses /opt/ezcall/acme and the existing timer. The deployment hook is /etc/letsencrypt/renewal-hooks/deploy/ezcall-signal. It updates the private certificate copies and restarts only TURN after renewal. The first certificate expires on 14 March 2027, so verify renewal before then.
- Keep access/key (matching coturn static-auth-secret), access/signer.pem and access/google.pem private. Protect state/ as mode 0700 owned by the service user. Preserve the SQLite database and journal during upgrades. Losing state resets quotas, enrolled public keys and replay controls. The app uses POST /v2/challenge and /v2/proof on signal.nian.trade for all three hubs. See [installation authorization](../README.md#installation-authorization).
- After a direct attempt fails, authenticated peers can request TURN on the primary. A pair receives distinct two-hour credentials, reused on retries. The primary runs with EZ_TURN_METER=1. Each installation can hold one pair credential at a time. A 35-second hold covers ICE gathering. Once it expires, the admission check counts actual allocations. A socket may remain allocated after a call ends. Disabling the meter flag restores the legacy eight-lease limit. A waiting socket, a lease, an allocation and an active call are different counts.
- Metered Cloudflare overflow is disabled. To enable it after billing approval, provision the read-only access/cloudflare.json secret with TURN_ENABLED set to yes, a positive integer MONTHLY_MB, TURN_KEY_ID, TURN_TOKEN, ACCOUNT_ID and ANALYTICS_TOKEN. Restart only signal. The issuer reserves 180 MB per pair, checks analytics, and declines new grants at the 85% threshold or on analytics failure. The two independent Worker issuers remain disabled. The reservation cannot enforce a provider invoice limit.
- The server caps signaling at 300 open sockets, eight per installation, 40 per address and 60 upgrade requests per minute per source address. The latter can affect many phones sharing one carrier address. TURN caps allocations at 120, per username at 3 and per allocation at 48,000 bytes per second per direction. Several allocations may belong to one device. Neither an allocation count nor these limits guarantee a monthly data allowance. Monitor Hetzner account traffic before widening TURN access.
- To withdraw the service, close new grants first. Keep both Worker aliases and old Workers up. After calls drain, stop only this Compose project and remove the dedicated Nginx include after preserving its configuration. Validate Nginx and reload it gracefully. Do not change the default host, shared listener, firewall, VPN routes or other containers.

## SQLite backup and restore

The signaling state is `/state/access.sqlite` inside the container, stored at `/opt/ezcall/state/access.sqlite` on the host. `backup-sqlite.sh` in this directory (copy it to `/opt/ezcall/`) uses the `sqlite3` CLI's online `.backup` API and `PRAGMA integrity_check`. Install the `sqlite3` package on the host if needed; the CLI is not part of the Node image. Take backups while `signal` is running; committed WAL pages are included:

```sh
cd /opt/ezcall
./backup-sqlite.sh backup state/access.sqlite /var/backups/ezcall/access-$(date +%F-%H%M%S).sqlite
```

Restore only with signaling stopped. Stop `signal` cleanly (`docker compose stop signal`), verify the target has no live WAL/SHM sidecars, then restore. The script validates the backup, preserves the existing file owner (including UID/GID 65534) and mode, and requires `--force` to replace the target or tolerate sidecars:

```sh
cd /opt/ezcall
docker compose stop signal
./backup-sqlite.sh restore /var/backups/ezcall/access-2026-12-22-120000.sqlite state/access.sqlite --force
docker compose start signal
```

Do not replace `state/access.sqlite` while `signal` is running or copy only the main database without its WAL contents. Losing or reverting state resets enrollments, replay markers, quotas and leases; keep backups root-only outside the deployed directory.

## Daily call routes

Run `docker compose exec -T signal node /app/report.cjs` from /opt/ezcall. UTC days include sender samples of established internet calls. A relay candidate on either side of the selected ICE pair counts as TURN. The percentage is 100 × calls_turn / (calls_direct + calls_turn). Unknown paths are separate. A null result means no classified samples. The metric describes the path sampled, without proving that direct connectivity was impossible. Unreported calls, later route changes and unsuccessful negotiations may be absent. Count grants and capacity declines separately.

## Verification on 15 December 2026

After signed admission was enabled, the Galaxy A17 enrolled once through hardware attestation and reused the installation key. The primary and both fallback hubs, including their aliases, accepted fresh signed requests and rejected unsigned, out-of-scope and replayed requests. The following earlier synthetic load measurements predate signed admission.

Existing server load before deployment averaged 87.77% idle CPU for the day. The VM has two vCPUs and 3.7 GiB of RAM, with about 2.5 GiB available. Across 1,274 sysstat samples the mean outgoing traffic was approximately 9 Mbit/s with a peak interval of approximately 86 Mbit/s. These are historical samples, not a measured port limit.

| Test | Result |
| --- | --- |
| WSS, one synthetic unpaired sender socket every 1.35 seconds | 240 concurrent sockets, 0 early closures. Signaling process about 17 MiB near the end. |
| New alias to old workers.dev client, each hub | Encrypted descriptions, control and synthetic voice passed both ways |
| Direct WebRTC on Hetzner | Encrypted descriptions and synthetic control and voice passed |
| Forced TURN over TLS with aiortc | Relay candidates only, authenticated encrypted offer and answer, 1 control message and 100 voice frames per direction on negotiated channels 0 and 2 |
| ICE relay-only samples over TLS and plain TCP | 50 frames each way per transport |
| 20 simultaneous TLS pairs, 500 frames per direction | 19 complete pairs, 19,212 of 20,000 frames. One timeout. |
| 12 simultaneous TLS pairs, 750 frames per direction | 18,000 of 18,000, then 17,413 of 18,000 after the allocation cap changed, one timeout |
| 8 simultaneous TLS pairs, 800 frames per direction | Two complete runs of 12,800 of 12,800 each |

The concurrency probes used independent ICE pairs, 221-byte synthetic payloads and a nominal 20 ms interval on one Windows client. They did not simulate full handset calls. Stop counting a direction when its receive timeout fires. The totals are observed completions and do not measure carrier packet loss. The original eight-pair estimate applied to the earlier quotas. See the later measurements below. Full WebRTC was verified separately over TLS. Chromium did not gather a forced relay candidate on this computer. The local server's UDP STUN check passed but external UDP 3478 from this network timed out. Test real Android and iPhone calls on different carriers before expanding access. All temporary authorization entries were cleared.

## Admission and capacity after tuning

Run the meter alongside TURN. It reads a loopback-only gauge on port 19641 every two seconds and atomically writes state/usage/turn.json. Verify a fresh sample before admitting new pairs. An invalid or missing gauge, a sample over ten seconds old, sustained host CPU over 80% or available memory below 950000 KiB prevents new local reservations. Existing media sockets stay up. Changes to meter.cjs require updating both signal and meter. Recreate meter after replacing its bind-mounted file.

For U UDP allocations, S stream allocations and P pending holds, a new pair requires both inequalities.

- 2U + 3S + 6(P + 1) <= 192
- U + S + 6(P + 1) <= 120

The second limit allows at most 20 simultaneous cold reservations from idle. Counts can overlap while gathering. With two allocations per settled pair the budget corresponds to 32 TLS or 48 UDP pairs. Sequential UDP admissions with one new hold at a time can stop at 47 because the last reservation needs six weighted units. Actual device allocation counts vary. Previously issued credentials can still be used until expiry. Coturn enforces the hard quotas independently. The report shows valid credentials, pending holds, allocation counts and whether another reservation is possible.

With a CPU quota of 8000 per 10000 microseconds, isolated trials on this shared host delivered all 57,600 frames for 48 TLS pairs and all 192,000 for 128 UDP pairs at 50 frames/s per direction. The isolated trials used expanded port and allocation quotas. The host CPU guard stopped trials at 64 TLS and 180 UDP. With production quotas a mixed 32-pair test delivered 208,000/208,000 over 65 seconds. External TLS on 5349 from one Windows client delivered 96,000/96,000 across 32 pairs in 30 seconds. Median delay was 203 ms and p95 was 266 ms including client scheduling and both internet legs. These trials exercised the relay directly with synthetic traffic and did not measure handset audio, simultaneous application admissions or sustained carrier performance. The 250-pair goal remains unverified and exceeds this deployment's configured capacity. Cloudflare TURN was mocked for tests and remains disabled.
