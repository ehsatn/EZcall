# EZcall Desktop (Tauri v2 prototype)

A small desktop client prototype focused on **protocol reuse**, **LAN pairing**
and a **minimal authenticated LAN channel**. It reuses EZcall protocol v1
cryptography from `docs/protocol-v1.md` and the existing Android/iOS
implementations, adds a desktop pairing UX (QR + 6-digit code), and now binds a
real private-network listener and UDP discovery beacon.

Calls, messages, recordings, WebRTC and the full calls/messages/recordings UI
are still intentionally not implemented and are marked as placeholders.

## Layout

```
desktop/
├── Cargo.toml                     # Rust workspace (protocol crate + Tauri app)
├── package.json                   # Tauri CLI scripts only (no frontend build)
├── crates/ezcall-protocol/        # Standalone protocol crate, no Tauri deps
│   ├── src/wire.rs                # P-256 handshake, HKDF, HMAC, AES-GCM, framing
│   ├── src/pair.rs                # xcall:v1 QR, codes, nonces, LAN beacon
│   ├── src/pake.rs                # SPAKE2 short-code PAKE + key confirmation
│   ├── src/pairing.rs             # Expiring, rate-limited window + per-peer PAKE slots
│   ├── src/lan.rs                 # Private-IPv4 listener, UDP beacon, framed transport
│   └── tests/                     # Shared protocol vectors + pairing + LAN tests
├── src-tauri/
│   ├── src/lib.rs                 # Async Tauri commands, state, serialized persistence
│   ├── src/keychain.rs            # OS keychain records, locked public peer index
│   ├── src/store.rs               # PairStore trait, keychain store, in-memory test store
│   ├── capabilities/default.json  # Minimal capability allowlist (unchanged)
│   └── tauri.conf.json            # Restrictive CSP, local-only window (unchanged)
├── src/                           # Plain HTML/CSS/JS frontend (no npm bundle)
│   ├── pairing-gate.js            # Generation/sequence guard against stale polls
│   └── main.js                    # Pairing UI, endpoint/paired-device panels, events
└── tests/pairing-gate.test.mjs    # Node tests for the frontend stale-response gate
```

## Why Tauri v2

- **Small attack surface**: no Node runtime in the shipped app, no file-system,
  shell, HTTP or opener plugins. The webview only calls five custom commands
  and listens to one local `pairing-event` event through `core:default`.
- **Tiny frontend**: plain HTML/CSS/JS loaded from the app bundle, with
  `withGlobalTauri` enabled so no npm bundler or `@tauri-apps/api` is needed.
- **Rust core**: all protocol, LAN transport, limits and tests live in
  `ezcall-protocol` and run without Tauri or a display server.
- **Per-platform hardening**: restrictive CSP, a single local capability, and
  OS keychain access through the `keyring` crate.

## Protocol reuse

`ezcall-protocol` mirrors `android/shared/src/main/java/app/ezcall/android/Wire.kt`,
`PairKey.kt`, and `ios/ezcall/RelayWire.swift`:

| Primitive | Implementation |
| --- | --- |
| Pairing secret / QR | `xcall:v1:<32 bytes unpadded Base64url>`, strict parser matching `PairKey.parseQr` |
| Handshake | Ephemeral P-256 (`p256`), `01 || c`, `02 || s || HMAC-SHA256(psk, "xcall/v1/android" || c || s)` |
| Receiver selection tag | `HMAC-SHA256(k, "xcall/v1/receiver" || 01 || c)[..16]`, one or two tags |
| KDF | `salt = HMAC(psk, "xcall/v1/kdf" || c || s)`, `PRK = HMAC(salt, ECDH)`, HKDF-SHA256 expand for `c2a`, `a2c`, `next` |
| Control session | `03 || counter(8, BE) || ciphertext || GCM tag`, nonce = 4 zero bytes + counter, AAD = first 9 bytes, strict counter order, session closes on any failure |
| Audio packets | `05 || sequence(4, BE) || ciphertext || tag`, direction-separated nonces (1 Android→Receiver, 2 Receiver→Android), replay rejection with gaps allowed |
| Framing | `Wire.frame` 4-byte big-endian length (`1..=65,536`) and incremental `FrameReader` |

### Desktop-specific differences

1. **Pairing direction is inverted.** Protocol v1 normally has the Android
   Sender display the QR while the Receiver scans it and sends `01 || c`. In
   this desktop prototype the *desktop* displays the QR/6-digit code and holds
   the PSK, so the desktop plays the v1 responder role (`make_hello`, reply
   `02 || s || mac`). A future Android "scan desktop" mode acts as the v1
   central (`CentralHello`) using the same primitives. No Android scan mode
   exists yet.
2. **Short-code PAKE is desktop-specific and prototype-only.** Manual 6-digit
   entry uses SPAKE2 (RustCrypto `spake2` 0.4, Ed25519 group) to bootstrap a
   fresh 32-byte PSK:
   - PAKE password = 6 ASCII digits; identities bind the desktop session nonce.
   - `psk = HKDF-SHA256(salt = nonce, ikm = SPAKE2 key, info = "xcall/v1/desktop-pair")`.
   - Both sides confirm with `HMAC-SHA256(psk, "xcall/v1/desktop-confirm" || role || nonce)`.
   - The code is never sent over the network. A wrong code yields a different
     PAKE key, so confirmation fails and consumes one attempt. Malformed PAKE
     messages also consume an attempt and end that PAKE handshake.
   - **Per-peer handshake slots:** `PairingWindow` keeps up to four concurrent
     PAKE slots (configurable via `LanConfig::max_pake_slots`, transport keys
     them by peer LAN IPv4). A second `short_code_start` for the same peer is
     rejected, one peer's bad finish removes only its own slot, and each slot
     expires after 30 seconds. A connection that disconnects before finishing
     aborts its slot without consuming an attempt.
   - Failure paths compute both confirmation MACs before comparing.
   - **Timing caveat:** `spake2` 0.4 is not audited here for constant-time
     execution; do not treat this as side-channel hardened. Treat short-code
     pairing as prototype-only until a reviewed constant-time PAKE replaces it.
   - The PAKE output becomes a normal v1 PSK for the P-256 link handshake and
     for the stored pair record; the QR secret is never revealed by code pairing.
3. **Discovery beacon is desktop-specific.** `LanBeacon` JSON carries only
   version, device name, actual ephemeral TCP port and session nonce. It never
   contains the QR secret or the 6-digit code, because UDP broadcast is readable
   by the whole LAN. The device name is validated by UTF-8 byte length
   (`1..=64` bytes, no silent truncation) and the port must be nonzero;
   constructor and parser enforce the same rules.

## Implemented LAN transport

`ezcall-protocol::lan` is a desktop responder for private/link-local IPv4 only:

- **Binding** (`lan_interfaces`): enumerates IPv4 interfaces with `if-addrs`
  and accepts only RFC 1918 (`10/8`, `172.16/12`, `192.168/16`) or link-local
  (`169.254/16`) addresses, mirroring Android's `isSiteLocalAddress ||
  isLinkLocalAddress` LAN rule. One TCP listener is bound per accepted
  interface on the same ephemeral port (`port 0` chosen by the OS). Loopback is
  allowed only through the explicit test-only `allow_loopback` config flag.
- **Discovery**: a UDP socket per interface sends the `LanBeacon` JSON to the
  interface subnet broadcast address on UDP port `8765` every second while the
  window is `Waiting`. While confirming a short-code link it pauses broadcasts
  without exiting, and resumes if the link fails back to `Waiting`; it exits on
  `Authenticated`, `Expired` or `Locked`. The beacon loop sleeps in slices
  bounded by `BEACON_SLEEP_SLICE` (20 ms), so shutdown/stop latency is about one
  slice rather than necessarily the full beacon interval, and stopping is
  cooperative (not an instant interrupt of an in-progress `send_to`).
- **Framing and limits**: every TCP message is one `Wire.frame` (4-byte
  big-endian length `1..=65,536`), with a 256-byte cap on handshake bodies.
  Connection caps: 16 total, 2 per source. Per-source connection rate: 10 per
  10 s. Handshake failure limit: 3 per source per 60 s, then the source is
  blocked for 60 s. Per-connection frame rate: 64 per 1 s. Handshake timeout:
  5 s, enforced as one absolute deadline anchored at accept time across every
  handshake frame/stage read and write (not reset per frame); idle paired
  session timeout: 30 s per frame. Per-source limit maps are pruned after a
  retention window (max configured window/block duration + 60 s) and bounded to
  1024 tracked sources. All defaults are in `LanConfig` and overridable in
  tests. Source-failure/attempt accounting includes QR hello/ready send
  failures, PAKE reply/accept write failures, invalid/malformed messages and
  ready rejections.
- **TCP handshake tags** (all inside frames):
  - `0x01 || c` (66/82/98-byte v1 central hello): desktop replies
    `0x02 || s || mac` with `make_hello` using the QR secret, then sends its
    sealed `{"type":"ready"}` session frame and expects the phone's sealed
    `ready`.
  - `0x10`: request the public session nonce for manual `IP:port` entry when
    discovery is blocked. Reply `0x11 || nonce(16)` while waiting. At most one
    request is allowed per connection; a repeat gets `0x7f` error
    `repeated-info`, counts as a source failure, and closes the connection.
  - `0x20 || client_pake(33) || [peer ids utf8 1..=128]` → desktop joins/
    starts a per-peer PAKE slot and replies `0x21 || server_pake(33)`.
  - `0x22 || len(1 = 33) || client_pake(33) || client_confirm(32)` → desktop
    verifies the code confirmation and replies `0x23 || server_confirm(32)`.
    The window enters the non-terminal confirming stage; the phone then runs
    the v1 P-256 link handshake on the same connection using the PAKE-derived
    PSK (`0x01` → `0x02`, then sealed `ready` both ways). Only after mutual
    `ready` does the desktop mark the window authenticated and emit `Paired`.
  - `0x7f || reason` (≤128 UTF-8 bytes): readable error before close; the
    message is truncated only on a UTF-8 character boundary so multibyte text
    cannot panic.
- **Session channel**: after mutual `ready`, the connection stays open as an
  authenticated JSON channel over `Session` sealed frames. `{"type":"ping","id":"…"}`
  is answered with `{"type":"pong","id":"…"}`; unknown types are ignored and
  idle connections expire. This proves the framed secure transport but is not
  a calls/messages/recordings implementation.
- **Clean shutdown**: `LanServer::shutdown()` stops listener/beacon/connection
  threads and joins them; connection reads use short timeout slices so shutdown
  does not wait for the full idle timeout.

### Paired record persistence boundary

The LAN module emits `LanEvent::Paired { peer_id, source, psk }` only after the
peer's authenticated `ready` frame succeeds and the pairing window transitions
to `Authenticated` (which also proves the phone received the desktop's
confirmation / link reply). `src-tauri` handles that event by building a
`PairRecord` and saving it through the injected `PairStore` trait
(`KeychainStore` in production, `MemoryPairStore` in tests). Failed PAKE/link/
ready handshakes emit `PairingFailed` and never emit `Paired` or touch the
store. Store failures are reported in the UI/event (`saved: false` plus a
readable message) instead of faking persistence.

Persistence is serialized: `AppState` has a dedicated `store_ops` mutex that
covers every `PairStore` save/delete plus the runtime-id and tombstone checks.
A `Paired` event verifies the runtime is still current and that the peer was
not unpaired inside that serialized section before writing; a begin/cancel/
unpair cannot mutate the runtime check in between. After a blocking save, the
runtime is re-checked and a record written while the window expired/dropped is
deleted. `unpair` marks a per-runtime tombstone and removes/closes the active
session before/when the store delete runs, so an in-flight save cannot
re-create the record and the TCP session is still closed even if the delete or
index repair fails (the command still returns the error honestly). Pairing
events are also scoped by runtime id so a connection from an old window cannot
persist after a new code is generated. `LanServer::shutdown()` joins are always
performed outside the lifecycle/inner/state mutexes to avoid deadlock with LAN
event threads.

The keychain stores one record per peer under service `app.ezcall.desktop`
(account `pair:<peer>`) and a public peer-id index under `pairs:index` so
`paired_devices` can list metadata without exposing secrets in its return
value. `pairing_unpair` deletes the record and index entry and closes an active
session for that peer. Save/delete/index read-modify-write is protected by a
process-local mutex in `keychain.rs` (not a cross-process lock). `save` reads
any prior credential before overwriting: on index write failure it restores the
prior record exactly, and for a new peer it only deletes the newly written
credential. `delete` removes the credential then repairs the index; if index
repair fails, `load`/`list` still reject/skip mismatched or missing records so
stale index entries are filtered, and a later delete repairs the index.
Record load verifies `record.peer == peer_id`, and list skips stale/mismatched/
corrupt entries. Peer ids are consistently validated across LAN, keychain,
store and commands as `1..=128` UTF-8 bytes with no control characters.
Different secrets under the same display peer name are rejected with a readable
`DuplicatePeer` error instead of silently overwriting the earlier device;
re-saving the identical secret is idempotent. Because the protocol carries only
a display name (no stable device id yet), re-pairing a phone under a name that
already exists requires unpairing it first.

`paired_devices` currently loads each indexed record to verify `record.peer`
and read `created_at_ms`; at prototype scale (max 256 indexed peers) this is
acceptable, and storing public metadata directly in the index to avoid loading
secrets is a future optimization. Keychain I/O and LAN server shutdown in Tauri
commands run on Tauri's blocking worker pool (`spawn_blocking`) instead of the
UI/async thread; locks are never held across an `.await`, and capabilities are
unchanged.

## Pairing UX

1. On app start or **New code**, the desktop creates a fresh window and starts
   the LAN listener/beacon with an ephemeral TCP port.
2. The card shows the QR (`xcall:v1:<secret>`), separate 6-digit code,
   180-second countdown, remaining attempts, session-nonce fingerprint, the
   actual private `IP:port` endpoint(s) for manual entry, and the UDP discovery
   status.
3. Android Sender either discovers the UDP beacon (or enters the endpoint
   manually for `0x10` nonce), scans the QR (holding the 256-bit secret) or the
   user enters the 6 digits (SPAKE2 over the LAN connection). Both paths accept
   **one** peer.
4. Failed QR/session attempts and wrong/malformed code finishes consume one of
   five attempts; the fifth failure locks the window. Expiry and lockout both
   require generating a new window/credential. The current window is cancelled
   and its secret zeroized when replaced.
5. QR, code, nonce and beacon data are exposed **only while `Waiting`**. On
   `Confirming` credentials are hidden but the window is not terminal; on
   `Authenticated`, `Expired` or `Locked` the protocol window zeroizes secret,
   code and nonce immediately. Tauri returns terminal fields `None` (confirming
   also returns no credential fields) and the frontend clears the QR SVG, code
   and nonce from the DOM. Poll responses are generation/sequence-guarded so
   stale responses cannot restore credentials or overwrite a newer window.
   The frontend keeps polling while `confirming`, shows `Confirming secure
   link…` rather than `Paired`, and only renders `Paired` when the view is
   `authenticated` with non-empty `pairedPeer` and a `saved` boolean; countdown/
   label text is explicit for `confirming`/`authenticated`/`locked`/`expired`/
   `idle`. Expired/locked windows stop and drop the LAN server; an authenticated
   session stays available for its authenticated ping channel until the next
   begin/cancel/unpair.
6. The **Paired devices** card lists keychain-backed peers and provides
   **Unpair**. Tauri emits `pairing-event` (`paired` with `saved` and message, or
   `pairing_failed`) and the UI also polls; notices show readable errors such as
   a missing keychain or listener failure. Pairing is shown as complete only
   after mutual ready and the persistence attempt reports its outcome.

### Short-code / PAKE security notes

- A 6-digit code is only ~20 bits. Rate limiting (5 attempts), a short TTL
  (180 s), single-use acceptance and a fresh window per attempt are mandatory.
- SPAKE2 is a PAKE: a passive LAN observer cannot test code guesses offline
  from the transcript; an active peer gets one online guess per handshake.
- **Prototype-only timing limitation:** `spake2` 0.4 and its Curve25519
  arithmetic are not audited here as constant-time. Do not claim side-channel
  resistance. Before production, swap in or audit a constant-time PAKE such as
  SPAKE2+ (RFC 9383) over P-256.
- The window still has a global 5-attempt lockout shared by all LAN peers, so
  multiple LAN peers (or a network attacker changing source addresses) could
  still burn attempts; per-source blocking (3 failures) and per-source
  connection/frame caps bound a single peer but the transport is not a
  distributed DoS defense. Per-source attempt budgets would be needed before
  production.
- The nonce is public discovery data, not a secret; it binds PAKE identities
  and prevents cross-session replay.
- For manual entry, consider 8+ alphanumeric characters if long-lived
  credentials are ever accepted; QR remains the 256-bit path.

## Security model

- **No secrets committed.** Pairing secrets exist in memory only while a
  window is open, are hidden from callers outside `Waiting`, and are zeroized
  on `Authenticated`/`Expired`/`Locked` and on drop/replacement. While
  `Confirming` the secret/code/nonce are retained but hidden only so a failed
  link attempt can return to `Waiting` (expiry still zeroizes them). Discovery
  packets and the peer index contain no secrets.
- **Keychain persistence**: `keychain.rs` stores versioned JSON records
  (Base64url secret, optional `next` rotation key) per peer via `keyring`:
  Linux Secret Service over D-Bus, macOS Keychain, Windows Credential Manager.
  Peer ids must be `1..=128` UTF-8 bytes with no control characters;
  `PairRecord::new`/`encode`/`decode` reject invalid peers or malformed `next`
  keys; `save` requires `record.peer == peer_id` before touching the OS.
  Secret-bearing keychain strings and decoded buffers use `Zeroizing`. Unit
  tests inject `MemoryPairStore`/a fake keychain backend and never access the
  real OS keychain.
- **Zeroization coverage and gaps:** `DerivedKeys` derives
  `Zeroize`/`ZeroizeOnDrop`; `derive_keys` wipes temporary salt/PRK buffers;
  `Session::from_keys` wipes the `DerivedKeys` struct after copying; session
  and audio keys wipe on drop; pairing secret/code/nonce clear on terminal
  states; `PairingWindow` accessors return `Zeroizing<String>` for QR payload,
  code display and nonce text; `parse_qr` decodes into `Zeroizing<Vec<u8>>` and
  `verify_qr` wraps its parsed candidate; `PairRecord::encode` zeroizes the
  temporary Base64url strings in its wire document and `decode` zeroizes its
  wire copies; keychain raw/encoded values use `Zeroizing`;
  `LanEvent::Paired` zeroizes its PSK on drop; `PairRecord` zeroizes on drop;
  Tauri's `PairingView` credential/QR fields (`code`, `nonce`, `qr_svg`) are
  `Zeroizing<String>` and wipe on backend drop.
  Remaining gaps we cannot fully control: Tauri IPC JSON serialization copies,
  the webview's JavaScript strings and DOM nodes/SVG needed to display the QR
  and code, the `ShortCodeAccepted` PSK copied into the LAN event before the
  event drops, `spake2::Spake2` (does not implement `Zeroize`; dropped without
  guaranteed wipe; slot nonces are public), `hkdf` internal HMAC state, serde/
  JSON parse allocations, `keyring`/OS keychain/Secret Service internals, and
  compiler copies/registers. Zeroization here is best-effort defense in depth,
  not a guarantee against heap inspection or a compromised OS.
- **Monotonic TTL:** `PairingWindow` requires monotonic milliseconds;
  `SharedPairing` anchors `Instant` at window creation and computes
  `created_at_ms + elapsed`, so wall-clock changes cannot extend or shorten a
  window server-side. The frontend countdown uses wall-clock `expiresAtMs` for
  display only; backend enforcement is monotonic.
- **CSP** (`tauri.conf.json`, unchanged): `default-src 'self'; script-src
  'self'; style-src 'self'; img-src 'self' data:; connect-src ipc:
  http://ipc.localhost; object-src 'none'; base-uri 'none'; form-action 'none';
  frame-ancestors 'none'`. No inline scripts/styles, no remote content.
- **Minimal capabilities** (`capabilities/default.json`, unchanged): only the
  `main` window and `core:default` (window/event plumbing). No fs, shell, HTTP,
  dialog, opener, updater or remote URL permissions. App commands exposed:
  `pairing_begin`, `pairing_status`, `pairing_cancel`, `paired_devices`,
  `pairing_unpair`.
- **Network hardening**: only private/link-local IPv4 bind/source addresses
  (loopback only in tests); framed size limits; connection caps and per-source
  rate/failure blocks with pruned/bounded per-source state; one absolute
  handshake deadline from accept across all stages and writes; one `0x10`
  nonce request per connection; UTF-8-safe error truncation; consistent peer-id
  validation; constant-time proof/MAC/tag comparisons; session closes on any
  auth/counter failure; stream bytes are bounded and malformed frames reject.
- **Production signing/packaging is separate.** Bundling is disabled
  (`bundle.active = false`); code signing, notarization, installer hardening
  and update signing are out of scope.

## Transports

| Transport | Status | Notes |
| --- | --- | --- |
| LAN (same Wi-Fi / private network) | **Implemented prototype** | TCP listener on private/link-local IPv4 interfaces with ephemeral port, UDP discovery beacon (version/name/port/nonce), framed v1 P-256 handshake, SPAKE2 short-code handshake with a pending confirmation stage until mutual `ready`, `Session` sealed `ready`/`ping` channel, serialized keychain persistence boundary. |
| Android hotspot | Same LAN layer | Desktop binds its private interface; Android connects to the desktop endpoint over the hotspot subnet. Manual IP:port fallback uses `0x10`/`0x11` for the nonce. No BLE peripheral assumption. |
| Internet WebRTC relay | Later | Reuse the same v1 handshake/session over an encrypted DataChannel; signaling room sees only opaque ids/ciphertext. Not implemented. |

There is no common BLE peripheral for desktop, so BLE GATT transport is out of
scope; calls/audio over BLE are not planned for desktop.

## Run, test, build

Tested from `desktop/` with Rust 1.100.1:

```sh
cd desktop

# Protocol crate (no Tauri/webkit needed) — 47 tests
cargo test -p ezcall-protocol --offline

# Tauri app library tests — 21 tests (state, persistence boundary, views, store/keychain)
cargo test -p ezcall-desktop --lib --offline

# Frontend state/polling gate tests — 8 tests (no npm install needed)
node --test tests/pairing-gate.test.mjs

# Formatting check
cargo fmt --all -- --check

# Compile-check the Tauri shell (needs webkit2gtk-4.1 / GTK 3 on Linux)
cargo check -p ezcall-desktop --offline
```

Current environment results:

- `cargo test -p ezcall-protocol --offline`: **47 passed** (2 LAN unit tests
  + 10 vector tests + 14 pairing tests + 21 LAN integration tests). Vectors read
  from `../tests/protocol-v1.json` and `../tests/protocol-scenario.json`. LAN
  tests cover private-IP filtering and non-LAN bind refusal, beacon privacy/no
  secrets, QR handshake + paired event + ping/pong, wrong-key rejection and
  attempt consumption, manual-info + SPAKE2 short-code flow, pending
  confirmation stage, PAKE link/ready failures returning to Waiting with
  `PairingFailed`, wrong code rejection, busy slot isolation, distinct
  loopback-source slot isolation, handshake absolute deadline/single-info-request
  loop prevention, source rate/blocking/recovery, total and per-source
  connection caps, malformed/oversized frames/unknown tags, expiry and lockout,
  idle expiry, wrong-QR drop accounting, UTF-8-safe error truncation, and
  per-connection frame flooding.
- `cargo test -p ezcall-desktop --lib --offline`: **21 passed** (protocol
  view gating, monotonic elapsed mapping, keychain record/index validation,
  failure-injected keychain rollback/delete/mismatch/duplicate tests, concurrent
  index save/delete, in-memory store round trip/list/delete/duplicate/mismatch,
  loopback listener start with real endpoint, QR persistence only after
  authenticated ready, failed handshake no persistence/no paired event, stale
  runtime-id/tombstone save rejection, concurrent save/unpair serialization,
  keychain failure reporting, unpair closing an active session even when delete
  fails, unpair/cancel/replace server).
- `node --test tests/pairing-gate.test.mjs`: **8 passed** (stale-response gate
  plus confirming polling, paired-view metadata gating and terminal countdown
  text mapping).
- `cargo fmt --all -- --check`: clean.
- `cargo check -p ezcall-desktop`: passed with Tauri 2.13.1 and
  webkit2gtk 2.52.6 / GTK 3.24.41 present.
- No `npm install` was attempted. `@tauri-apps/cli` is not installed in this
  environment, so `tauri dev` / `tauri build` were not run.

To run the desktop app locally on a workstation:

```sh
cd desktop
npm install            # installs only @tauri-apps/cli (network required)
npx tauri dev          # or install cargo-tauri and run `cargo tauri dev`
```

1. Start the app on the computer and phone on the same private Wi-Fi/hotspot.
2. The desktop card shows one or more private `IP:port` endpoints and the UDP
   beacon state (default UDP destination port 8765). If AP isolation blocks
   broadcast, use the shown `IP:port` manually.
3. Android connects over TCP to the endpoint (manual entry can ask for the
   nonce with `0x10`), then either sends CentralHello with the scanned QR secret
   or runs SPAKE2 with the 6-digit code, completes the link handshake, and
   exchanges sealed `ready` JSON.
4. On success the paired device appears in **Paired devices** and the record is
   in the OS keychain. **Unpair** deletes it. Treat test pairings as disposable.

System prerequisites for Linux: Rust toolchain, `pkg-config`,
`libwebkit2gtk-4.1-dev`, `libgtk-3-dev`, `libayatana-appindicator3-dev` (or
equivalent Tauri v2 deps), plus a running Secret Service (GNOME Keyring/KWallet)
for keychain storage. On a headless session with no keychain, pairing still
works in memory and reports a readable keychain save error instead of faking
persistence.

## Limitations and blockers

- **Android integration is not implemented in this change.** The Android Sender
  still displays a QR for Receivers to scan; it does not yet:
  - listen for/validate the desktop UDP discovery beacon or offer manual
    endpoint entry with the `0x10` nonce request;
  - act as the v1 central for "scan desktop" (use `CentralHello` with the
    scanned QR secret over the framed TCP stream, verify the desktop's
    `0x02 || s || mac`, send sealed `ready`);
  - implement the desktop short-code client flow (SPAKE2 A-side with the
    beacon/manual nonce, send `0x20` start, `0x22` finish with confirmation,
    verify `0x23`, then run `CentralHello` with the derived PSK);
  - send `"peer"` in its ready JSON so the desktop stores a friendly name
    (without it the desktop falls back to `android-<ip>`);
  - handle the desktop error frame `0x7f` and the secure ping channel.
- **Paired reconnect is not wired yet.** App-paired records are persisted and
  listed, but a future connection does not yet authenticate against the stored
  keychain secret (QR/tag selection, rotation/rekey, stored-device handshake).
  Because the ready frame carries only a display name, saving a different
  secret under an existing peer name is rejected; unpair the old record first
  to re-pair under the same name (or use distinct display names).
- **Short-code PAKE is not constant-time audited** (SPAKE2 0.4 + Ed25519) and
  the window has a global 5-attempt lockout; see the security notes above.
- **Discovery is periodic UDP broadcast only.** There is no query responder or
  mDNS; clients wanting automatic discovery must listen on UDP 8765 for beacon
  JSON while a pairing window is open. Manual `IP:port` entry works without
  discovery but still needs the nonce request for code pairing.
- **Keychain runtime not exercised headlessly.** `KeychainStore` is wired into
  the production state path, while unit tests use `MemoryPairStore` and an
  injectable keychain backend for failure injection; a session without Secret
  Service/D-Bus reports a readable save error. The index mutex is process-local
  (not a cross-process lock), `delete` repairs the index but can leave a stale
  filtered entry on index write failure until a later delete, and
  `paired_devices` still loads each indexed record to verify metadata rather
  than storing all metadata in the index. Zeroization is best-effort (Tauri IPC/
  webview copies and OS keyring internals are outside our control); see the
  security model gaps above.
- **Secure message channel is ping/pong only.** Calls, messages, recordings,
  sync, audio LAN/WebRTC, and their UI panels are still placeholders. The
  existing `Session`/`AudioSeal` primitives can seal/open frames and match all
  shared vectors, ready for the real event layer.
- **Tauri CLI and packaging not verified.** No npm install/CLI in this
  environment; bundle disabled; icon is a placeholder generated for config
  validity. No signed installers.

## Next steps

1. Add the Android Sender flow: UDP beacon listener + manual IP:port nonce
   request, "scan desktop" QR using `CentralHello`, SPAKE2 client from
   `pake::ShortCodeClient`, ready `peer` field, and `0x7f` error handling/tests.
2. Wire paired reconnect using stored keychain records (`matches_receiver_hello`
   tags or explicit device selection), rotation (`Session::rotation_key`,
   `"rekey":"1"`) and automatic disconnect on unpair.
3. Add authenticated message envelopes/tests (sync, SMS/contact pages, calls)
   on the existing ping channel and then build the calls/messages/recordings
   panels; keep them clearly non-functional until implemented.
4. Replace/audit SPAKE2 0.4 with a constant-time PAKE (e.g. SPAKE2+ over P-256),
   add per-source attempt budgets outside the global lockout, and evaluate
   WebRTC DataChannel transport for internet relay.
