# EZcall push service

## Local compatibility dashboard

From this directory run `./report-summary.ps1 -OutputPath ./compatibility.html` in PowerShell 7.2+ with Node.js and the operator's DPAPI read key. Use a new output file outside version control for real reports. The script reads all pages and writes a standalone HTML file with grouped counts. Each flag counts once per report. One report can contain both successful and failed attempts. Reports are voluntary and can repeat, so percentages describe reports only. Build differences require at least ten eligible reports per build on matching hardware and firmware. Automatic Shizuku errors require clients and a server accepting the new diagnostics field.

`server.cjs` wakes paired iPhones through APNs VoIP pushes and accepts technical reports (`reports.cjs`). It needs Node.js 22 or later for `node:sqlite`.

## Deployment

The service speaks plain HTTP and listens on `HOST` (default `127.0.0.1`) and `PORT` (default `3000`). Always run it behind a reverse proxy that terminates TLS for `ezcall-push.chbkn.dev`, such as Caddy, nginx or a managed load balancer. Do not expose the Node.js port directly: clients send pair-derived bearer tokens and APNs device tokens, and those must only travel over HTTPS. Set `HOST=0.0.0.0` only when the proxy runs on another host of a private network, and firewall the port to that proxy.

Per-client limits key on the client address, grouped by IPv4 address or IPv6 /64. The proxy must append the client address to `X-Forwarded-For`. When `TRUST_PROXY` is unset, the server trusts one `X-Forwarded-For` hop only from a proxy on the same host (a loopback peer) and otherwise uses the connecting address. When the proxy runs on another host, set `TRUST_PROXY` to the number of proxies you operate in front of the service (normally `1`); the server then uses the right-most `X-Forwarded-For` hop that a trusted proxy did not append. Set `TRUST_PROXY=0` to ignore the header. Without a correctly configured proxy header, every client shares one rate budget.

| Variable | Default | Purpose |
| --- | --- | --- |
| `APNS_TEAM`, `APNS_KEY_ID` | required | Apple developer team and APNs key ID. |
| `APNS_KEY_FILE` | — | Path to the APNs `.p8` key. Preferred. Make the file readable only by the service user. |
| `APNS_KEY_BASE64` | — | Base64 of the `.p8` file, used when `APNS_KEY_FILE` is unset. The server removes it from `process.env` after reading. |
| `HOST`, `PORT` | `127.0.0.1`, `3000` | Listening address. |
| `TRUST_PROXY` | one hop from loopback | Number of trusted reverse proxies that append `X-Forwarded-For`. |
| `EZCALL_PUSH_DATABASE` | `push.sqlite` | SQLite file on a persistent volume. The server enables WAL mode. |
| `EZCALL_REPORT_READ_KEY_SHA256` | — | Enables technical reports. See below. |
| `EZCALL_MAX_ROUTES` | `10000` | Route table size. |
| `EZCALL_ROUTES_PER_CLIENT` | `64` | Never-reached routes one client network may hold. |
| `APNS_RATE_PER_SECOND`, `APNS_RATE_BURST` | `50`, `200` | Global outbound APNs request budget. |
| `EZCALL_MAX_CONNECTIONS` | `1024` | Concurrent HTTP connections. |

The server stops cleanly on `SIGTERM` and `SIGINT`: it stops accepting connections, finishes open requests, closes the APNs connections, checkpoints/truncates the SQLite WAL, closes the database and exits. A forced exit after 10 seconds bounds shutdown. `GET /health` returns 200 only while the database answers and is safe for systemd/reverse-proxy health checks.

### Running as a systemd service

`ezcall-push.service` is a hardened unit matching the table below: it runs as the dedicated unprivileged `ezcall-push` user, reads `/etc/ezcall/push.env`, uses `/var/lib/ezcall-push` as its only writable state directory for `EZCALL_PUSH_DATABASE`, and keeps `/opt/ezcall-push`, `/etc/ezcall` (including the APNs key file) and the rest of the system read-only (`ProtectSystem=strict`, `NoNewPrivileges`, empty capability set, restricted address families, `UMask=0077`).

```sh
# On Debian/Ubuntu with Node.js from the distribution or a Node 22+ package:
sudo useradd --system --home-dir /var/lib/ezcall-push --shell /usr/sbin/nologin ezcall-push
sudo install -d -m 0750 -o root -g ezcall-push /opt/ezcall-push /etc/ezcall /etc/ezcall/apns
sudo install -m 0640 -o root -g ezcall-push server.cjs limits.cjs reports.cjs README.md /opt/ezcall-push/
sudo install -m 0640 -o root -g ezcall-push /path/to/AuthKey.p8 /etc/ezcall/apns/AuthKey.p8
sudo install -m 0640 -o root -g ezcall-push /dev/null /etc/ezcall/push.env  # then edit with secrets
sudo install -m 0644 ezcall-push.service /etc/systemd/system/ezcall-push.service
sudo systemctl daemon-reload
sudo systemctl enable --now ezcall-push
curl -fsS http://127.0.0.1:3000/health
```

Adjust `ExecStart` if Node.js is installed elsewhere. Keep the reverse proxy on the same host (or configure `TRUST_PROXY`) because the service listens on loopback by default and only speaks plain HTTP. Verify `systemctl status ezcall-push`, `journalctl -u ezcall-push`, and `curl /health` after changes; stop with `systemctl stop ezcall-push` (sends `SIGTERM`) before offline database restore.

## Routes and calls

- `POST /v1/device` registers or revokes an iPhone route. The bearer is the route credential derived from the pair secret, and the body is `{"token": "<APNs token>", "revoke": false}`. An optional `"environment": "sandbox"` sends that route's pushes to the APNs sandbox, for debug builds signed with the development `aps-environment`. The default is `"production"`.
- Each client network gets a burst of 20 registration requests, then one per minute, and may hold 64 routes that have not yet received a push. When the table is full, a new route replaces the oldest route that has never received a push and has gone at least 24 hours without renewal. If none qualify, new routes receive HTTP 503. A route that APNs has accepted a push for at least once is never replaced. A token that APNs rejected as `BadDeviceToken` or `Unregistered` cannot be registered again for 10 minutes. A new token can.
- `POST /v1/ring` sends `{"call", "at", "proof"}` with the same bearer. A request whose `at` is more than 20 seconds behind or 10 seconds ahead of the server clock receives HTTP 400 with `{"error": "clock_skew", "server_time": <ms>}`. If an APNs request fails on the network or times out, the server retries it once on a new connection. A later request for the same call attempts delivery again. Each route allows at most eight accepted ring attempts per minute, including retries after an unknown APNs outcome. APNs rejections are final for that call. When the global APNs budget is spent the server answers 503 with `Retry-After: 1`.
- Logs record the APNs status and reason or the error class. They never contain tokens, bearers, route IDs, client addresses or call contents.

## SQLite backup and restore

`backup-sqlite.sh` makes WAL-safe copies of `EZCALL_PUSH_DATABASE` using the `sqlite3` CLI's online `.backup` API and checks each copy with `PRAGMA integrity_check`. It requires the `sqlite3` command on the host (for example the `sqlite3` package); it is not bundled with Node.js. The backup runs while the service is running, includes committed WAL pages and writes a new mode-0600 file without overwriting an existing backup:

```sh
./backup-sqlite.sh backup "$EZCALL_PUSH_DATABASE" /var/backups/ezcall/push-$(date +%F-%H%M%S).sqlite
```

Restore is offline only. Stop the push service cleanly first, then replace the database. The script verifies the backup, preserves the existing file's owner and mode, removes stale `-wal`/`-shm` sidecars, and refuses to replace an existing target or continue with WAL/SHM files present unless `--force` is given:

```sh
# Stop the push service first.
./backup-sqlite.sh restore /var/backups/ezcall/push-2026-12-22-120000.sqlite "$EZCALL_PUSH_DATABASE" --force
# Start the push service and check GET /health.
```

Never replace only the main `.sqlite` file while its `-wal` or `-shm` files are live. Keep backups outside the service directory and apply the same access restrictions as the original database.

## Connection reports

Deploy `server.cjs`, `limits.cjs` and `reports.cjs` together in the existing Node.js push service. Keep `EZCALL_PUSH_DATABASE` pointed at the existing SQLite file on the persistent volume. The server creates the report table on startup. Generate a random 32-byte read token, format it as lowercase hex, and set `EZCALL_REPORT_READ_KEY_SHA256` to the lowercase SHA-256 hash of that 64-character string. Keep the token in the operator’s secret store. Report routes return HTTP 503 until the hash is configured.

**Sender → Connection → Send connection report** sends a schema 1 report after acknowledgment. Sender collects recent diagnostic observations from up to two connected Receivers that advertise support. The Receiver apps answer over the authenticated Bluetooth link. Reconnect any offline receivers before uploading if their observations are needed. The server also accepts standalone schema 2 connection tests from older versions and schema 3 iPhone support reports from **Settings → Support → Send Bug Report**. The server validates the diagnostic fields, caps report size at 16 KB, applies network token buckets (bursts of 6 per minute and 50 per day) and caps accepted reports at 60 per minute globally, keeps the newest 5,000 reports and removes reports after 30 days. The report rows contain no client IP or installation ID.

Each installation can upload one successful report per rolling 24 hours. Local checks, calls and push routes are independent. Send a random UUIDv4 as `X-Ezcall-Report-ID`. The app stores it locally and the server keeps a keyed digest in a separate SQLite quota table. Older clients without the header share a fallback quota by network, role and model. The server returns 429 with `X-Ezcall-Limit: report-day` and `Retry-After` in seconds until the next upload. Failed writes and invalid bodies do not consume the daily upload. Network abuse limits still count attempts. IDs are resettable and do not authenticate a person. Keep both ID and authorization headers out of proxy logs.

On a private container network, verify that the TLS proxy overwrites or appends the client hop before setting `TRUST_PROXY`. Configure `HOST=0.0.0.0` if the private ingress cannot reach loopback. Keep the original persistent database and its WAL files together. Confirm health and access controls before switching traffic.

Deploy the updated validator before releasing the updated clients. It accepts both the original and extended reports. Device and build strings may contain up to 64 letters, digits, spaces and `_.,:/()+-`. SIM state, audio method, audio routes and guided test results accept only the values the apps send.

On HTTP 400, a Sender with recovery details first retries the same snapshot without those fields. If the server still rejects the format with HTTP 400, Sender uses the legacy snapshot. Reports without recovery details go straight to the legacy fallback after HTTP 400. Other responses and transport failures do not trigger a retry.

- `audio_setup.last_shizuku_issue` is a fixed category for the most recent interactive setup problem on this build within 24 hours. Successful setup clears the category. A missing prompt is recorded when the user selects the missing prompt action.
- `audio_attempts[].stall` distinguishes a stationary playback head, a blocked write worker, repeated zero-byte writes, a capture worker gap and stale captured audio. Older running helpers can still report the stage without this field.
- `BLE_HANDSHAKE_TIMEOUT` events can include the flags `subscribed` and `hello`. The latter indicates that Sender had established session keys when the deadline expired. It does not confirm that both peers completed authentication.

- `audio_setup.state` distinguishes a live response, an invalid reply, no configuration and an unreachable helper. `last_component` is a historical sample with `age_minutes` under 1440, scoped to the same Android build, helper version and setup method. Only `audio_component` describes a live helper. Wireless setup reports local pairing state, the wireless debugging toggle when readable and a bounded failure category. No port, pairing code, network address, key or exception text is included.
- `audio_attempts` records telephony RX/TX and interception at call setup, actual sample rates, downlink channel count (`rx_channels`), SIM path (`sim_path`), handset method, playback, microphone trial and uplink check when observed. `direct` describes device-to-device patches. Only a verified two-way candidate with two matching readings of `none` earns the isolation preference. Ordinary calls use one observation. Physical silence requires a listening check. A missing TX at report time alone does not establish a permanent device limitation.
- With a single unpaused receiver, `next_route` reflects its saved and manual route choices. Otherwise this field is the global default. Use actual route and transport events to diagnose a specific call.

- Sender reports include structured disconnect evidence and separate recent audio events. Times are offsets from the first retained journal entry. A Bluetooth stack event can report a status without identifying which device initiated the disconnect.
- Sender reports can include the audio component's execution identity, effective audio permissions and telephony input/output availability. Up to eight completed audio attempts record the actual route, handset mute state, timing, received and voiced audio duration, queue losses and Android playback results as counts and fixed codes. The local attempt and trial numbers connect these summaries to transport, uplink check and guided listening events in the same journal. The counters measure delivery to Android's playback track. The guided listening result records what the other party heard.
- For a connection test, match `connection_test` and `receiver_reports` by `attempt_id`. The initiator’s timeline distinguishes a decoded Pong from a Pong accepted for that request. The responder records queueing plus GATT submission, callback, final completion and any timeout or abandonment. A GATT callback confirms the local Bluetooth operation. The initiator’s `pong_received` confirms acceptance by the other app.
- For a real-call audio calibration, match Sender `audio_tests` entries to Receiver `audio_probes` by `diagnostic_id`. Each route attempt gets a new random ID. Sender records the requested and active audio mode, transport, receiver playback evidence and the SIM uplink check. Receiver independently records the offer, activation and speech playback. False means the diagnostic signal was not observed. These are playback and uplink checks. Physical audibility still depends on the output device and what the listeners hear.
- Audio events identify why Sender selected Normal or Redirect and the paths observed for authenticated uplink packets and locally sent downlink packets. A Bluetooth fallback can appear after Wi-Fi transmission. Reports contain no numbers, contacts, message content, pairing keys or call recordings.
- An iPhone bug report can include `last_call_audio` from the same model and software build. It contains the call audio setup time, up to 50 audio events with millisecond offsets, and uplink packet counts and queue latency. Downlink summaries identify the actual GATT, L2CAP or Wi-Fi path. `audio_resumed` measures the time from the reported interruption to the first decoded downlink packet.

Read the latest 50 reports with `GET /v1/reports` and the `Authorization: Bearer` header using the read token. Each result includes the uploading phone’s `model` and `role`. Use `?model=iPhone15%2C2&role=iphone_receiver` to read standalone reports from that model and role. Filter by `attempt_id` to retrieve a report containing either the connection attempt ID or the audio diagnostic ID, including observations attached to a Sender upload. Pass the response’s `next_before` as the `before` query parameter to read the next page with the same filters. Use HTTPS for both methods. Keep the token and response bodies out of logs and shared chats.

## Tests

Run the push and report summary tests with `node --test services/push/server.test.cjs services/push/report-summary.test.cjs` (or `npm test` in this directory) from the repository root.
