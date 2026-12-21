# EZcall Desktop Receiver (Tauri v2)

A desktop **Receiver** for EZcall protocol v1. It pairs with the shipped
Android **Sender** over Bluetooth LE GATT and provides the desktop UI for data
synced from the phone plus SMS, contact, call-control and recording actions.
The receiver engine lives in the Tauri-free `crates/ezcall-receiver` crate; the
Tauri shell owns the vault key, encrypted SQLite vault, keychain pairing
adapter, BLE scan/connect tasks and the receiver command surface.

## Current features

### Pairing and devices

- Scan for nearby EZcall Sender peripherals over BLE using `btleplug`.
- Select a Sender and paste its pairing QR payload (`xcall:v1:<43-char
  Base64url secret>`) or the bare 43-character secret.
- Pair over a central-role P-256 handshake with mutual sealed `ready`. The
  pairing and rotation keys are persisted in the OS keychain **only after** a
  verified handshake.
- Connect, disconnect, finish a pending pairing or manually reconnect.
- On startup, restore settings/keychain pairings, load the per-device vault
  and auto-connect to the last selected paired Sender when one exists.
- Reconnect automatically after an unexpected BLE drop with bounded backoff
  (1 s, 2 s, 4 s, 8 s, 16 s; up to five attempts, then manual Connect).
- Forget the active device: clears its keychain pairing and its encrypted
  local data/recordings.
- Display connection state, sender battery, network flags, SIM routes,
  capability summary and saved-pairing metadata.

### Messages

- Incremental SMS/contacts/call-history sync and live SMS updates from the
  Sender across the authenticated BLE control session.
- Paginated conversation list with search and unread counts.
- Paginated conversation view with read/unread toggles, mark-all-read and
  delete (when the Sender advertises `sms_delete`).
- Compose SMS with recipient validation, UTF-8 byte limit (1,024 bytes) and
  optional SIM line selection from Sender SIM routes.
- Pending-send status and delivery result feedback.

### Contacts

- Paginated, searchable contacts synced from the Sender.
- Call and message actions from each number.

### Calls

- Call history with search, call-back and SIM-aware dialer.
- Active/ringing call panel with answer, decline/end, hold, resume, take
  control, DTMF keypad and decline-with-SMS reply (all capability/state
  gated, using the same rules as the core).
- Honest UI notice: **desktop call audio media is not implemented**. Audio
  stays on the Sender phone; the desktop controls and displays call state.

### Recordings

- Request recording metadata from the Sender and fetch selected recordings
  over a direct private/link-local LAN transfer (`recording_fetch` →
  `recording_lan` → authenticated `sms_lan_session` TCP stream).
- Recordings are verified against the offered byte count and stored as
  chunked AES-256-GCM files in the app data directory.
- Downloaded recordings can be read for in-memory playback (Web Audio) or a
  decrypted "Save copy" download. Playback depends on the platform webview's
  Ogg Opus decoding support.

### Other UI

- Accessible desktop layout with keyboard tabs, semantic roles/labels, live
  regions, visible focus rings, loading/empty/error states and toasts.
- No `innerHTML` for dynamic content; all dynamic text uses DOM APIs and text
  nodes. No inline scripts or event handlers; scripts/styles are external
  files under the strict CSP.

## Limitations (explicitly out of scope / pending)

- **No desktop call audio media.** BLE/LAN/Opus/PCM audio, WebRTC media and
  audio calibration/diagnostics are not implemented; the receiver does not
  advertise audio capabilities. Call control, ringing UI and history are
  implemented.
- **No internet relay, WebRTC or attestation.** All control uses the local
  encrypted BLE GATT link.
- **No LAN SMS sync (`sms_lan_v1`) or contact writes (`contact_save`).** These
  Sender capabilities are not advertised or implemented.
- **No scheduled SMS, network/phone-tools commands, call-end acknowledgement
  or persistent-call ready flag** (not implemented/advertised by the core).
- **Hardware/OS verification pending.** Real-device BLE scanning, pairing,
  reconnect, permissions and adapter-off behavior have not been exercised on
  physical Linux/macOS/Windows hardware in this environment. Unit tests use
  deterministic mock BLE transports.
- **Recording playback is format/webview dependent.** The desktop webview may
  not decode Ogg Opus; saving a copy still works. LAN recording transfer
  requires the Sender to provide private/link-local IPv4 endpoints.
- **The old LAN pairing prototype backend commands remain** for the tested
  protocol/LAN crate and its tests, but the desktop UI uses the receiver
  workflow as primary.
- **Packaging is not configured.** `bundle.active` is false; no signed
  installers/updaters are produced here.

## Pairing with the Android Sender

1. Start the Android Sender and open its pairing QR screen.
2. In **Devices & Settings**, press **Scan for Senders** and select the
   matching Android device.
3. Paste the QR payload (`xcall:v1:...`) or its 43-character secret into the
   pairing field and press **Pair and connect**.
4. Keep the Sender nearby. The desktop opens the BLE link, verifies the
   encrypted handshake and stores the pairing + rotation key in the OS
   keychain. The status chip changes to **Connected** once sealed `ready`
   frames complete, and the initial sync starts automatically.
5. If Bluetooth drops, the app emits disconnect updates and retries with
   bounded backoff. Press **Connect** on the Devices tab if automatic retries
   stop.

The desktop cannot use a camera to scan the QR itself; it accepts the QR
payload/secret pasted from the Sender, and discovers the BLE peripheral by
scanning.

## Architecture

```
desktop/
├── Cargo.toml                         # Workspace: protocol + receiver + Tauri app
├── crates/
│   ├── ezcall-protocol/               # Standalone v1 wire/PAKE/LAN primitives
│   └── ezcall-receiver/               # Tauri-free Receiver core, engine, vault, BLE adapter
├── src-tauri/
│   ├── src/lib.rs                     # Tauri commands (receiver_* + retained LAN prototype commands)
│   ├── src/receiver.rs                # ReceiverHost/Service task, keychain adapter, BLE/reconnect loop
│   ├── src/receiver_dto.rs            # camelCase DTOs, paginated query helpers, event mapping, tests
│   ├── src/keychain.rs                # OS keychain pair records, peer index, vault:key, rotation replace
│   ├── src/store.rs                   # PairStore trait, KeychainStore, in-memory test store
│   ├── capabilities/default.json      # Minimal capability allowlist (unchanged: core:default)
│   └── tauri.conf.json                # Strict CSP, local-only window (capability/CSP unchanged)
├── src/
│   ├── index.html                     # Receiver UI markup (no inline code)
│   ├── styles.css                     # External stylesheet
│   ├── receiver-model.js              # Pure/testable formatting, validation, QR, SIM/call/state helpers
│   ├── main.js                        # Tauri IPC wiring, rendering and event handling
│   └── pairing-gate.js                # Retained UMD helper + tests for the old LAN pairing view
├── tests/
│   ├── receiver-model.test.mjs        # Node tests for pure receiver helpers
│   └── pairing-gate.test.mjs          # Retained LAN pairing view gate tests
└── package.json                       # Tauri CLI and test scripts only (no frontend bundler)
```

### Runtime wiring

- `ReceiverHost` is managed Tauri state created in `.setup()`. A background
  service task owns the `ReceiverEngine`, selected device, per-peer vault path
  and settings. Commands send requests through an unbounded channel with
  oneshot replies, so the service can keep draining engine events while
  handling commands and BLE task results.
- `ReceiverEvent`s are drained continuously and after every engine action,
  mapped to a camelCase `receiver-event` payload emitted to the webview, and
  used to refresh a cached summary status behind a mutex. The cached summary
  omits message/contact/call rows; the UI polls it cheaply and fetches rows
  only through paginated `receiver_threads`, `receiver_messages`,
  `receiver_contacts`, `receiver_calls` and `receiver_recordings` queries.
- The service loop also runs a 100 ms ticker for reconnect deadlines and
  receives BLE scan/connect results from spawned tasks through a channel.
  `ring_presented` is issued while refreshing status for an unacknowledged
  ringing call.
- On app exit (`RunEvent::Exit`) and explicit `shutdown`, the engine is
  disconnected, the actor handle/vault/database are dropped and pending
  connection attempts are cancelled.

### Storage and keychain

- **Vault key:** a random 32-byte key stored in the OS keychain under the
  dedicated account `vault:key` (`keychain::load_or_create_vault_key`). It is
  a versioned JSON Base64url value, validated on decode, zeroized while held
  and never returned in errors. It is **not** in `pairs:index`, so existing
  peer index parsing/listing ignores it. If the keychain is unavailable,
  startup reports a readable `storageError`, keeps the app usable, and offers
  **Retry storage** (`receiver_retry_storage`).
- **Pairing records:** `ReceiverKeychainPairStore` adapts the core's
  single-record `PairStore` to the existing keychain record/peer index. The
  peer account is derived from the selected BLE device
  (`ble:<address-or-id>`, sanitized/capped to 128 bytes with an FNV hash suffix
  for long ids). `save`/`replace` maps core secret + rotation `next` keys to
  the existing `keychain::PairRecord`; rotation uses
  `keychain::save_replacing`, while the old LAN prototype `pairing_unpair`
  path keeps the original duplicate-name rejection semantics and tests.
  `keychain.rs` zeroizes secret-bearing strings/records on drop.
- **Vault files:** each active peer gets its own encrypted SQLite DB under
  `<app_data_dir>/peers/<base64url(peer_id)>.db` and recordings directory
  under `<app_data_dir>/recordings/<base64url(peer_id)>/` (created as needed
  when downloads begin; cleared on unpair/forget). Sensitive fields are sealed
  with AES-256-GCM bound by table/column/row AAD; recordings use chunked
  AES-256-GCM with per-chunk sequence AAD and exact-size verification.
- **Settings:** `<app_data_dir>/settings.json` stores only non-secret UI state
  (selected BLE device metadata and last peer id). No secrets are stored in
  webview storage (no `localStorage`/`sessionStorage` use).

## Tauri command surface

All new commands use serde camelCase DTOs and typed errors
`{ "code": "...", "message": "..." }`; error messages never include pairing
secrets, vault keys, message bodies or contact details.

- Status/lifecycle: `receiver_status` (cached summary), `receiver_snapshot`
  (fresh summary), `receiver_retry_storage`
- Devices: `receiver_scan_start`, `receiver_scan_stop`, `receiver_scan_list`,
  `receiver_select_device`, `receiver_pair`, `receiver_connect`,
  `receiver_disconnect`, `receiver_forget`
- Sync/data queries: `receiver_request_sync`, `receiver_threads`,
  `receiver_messages`, `receiver_contacts`, `receiver_calls`
- SMS: `receiver_send_sms`, `receiver_mark_read`, `receiver_delete_sms`
- Calls: `receiver_dial`, `receiver_answer_call`, `receiver_end_call`,
  `receiver_call_control`, `receiver_send_dtmf`, `receiver_decline_sms`,
  `receiver_present_ring`
- Recordings: `receiver_recordings`, `receiver_request_recordings`,
  `receiver_fetch_recording`, `receiver_read_recording` (decrypted bytes as a
  raw IPC `ArrayBuffer` response)

The original `pairing_begin`, `pairing_status`, `pairing_cancel`,
`paired_devices`, `pairing_unpair` commands remain for the tested LAN
prototype/manual tooling; the UI does not call them.

## Security model

- **Minimal Tauri surface:** only the `main` window and `core:default` are
  granted; no fs, shell, HTTP, dialog, opener or updater plugins. No new
  plugins/capabilities were added. Recording bytes cross IPC as a raw
  `ArrayBuffer` response from a dedicated command instead of exposing a
  filesystem capability.
- **CSP unchanged:** `default-src 'self'; script-src 'self'; style-src
  'self'; img-src 'self' data:; font-src 'self'; connect-src ipc:
  http://ipc.localhost; object-src 'none'; base-uri 'none'; form-action
  'none'; frame-ancestors 'none'`. Scripts and styles are external files; no
  remote content.
- **No dynamic HTML injection:** the frontend never uses `innerHTML`,
  `outerHTML`, `insertAdjacentHTML`, `eval` or `new Function`; dynamic
  content is built with DOM nodes and `textContent`. No inline handlers or
  scripts.
- **Input validation:** pairing payload/secret validation happens in both
  the frontend helper and backend (`xcall:v1:` + strictly canonical 43-char
  Base64url), phone numbers/message bodies/DTMF are validated before IPC and
  again by the core, IDs are bounded/checked for control characters, device
  fields are sanitized, and query limits/offsets are clamped.
- **Secrets:** pairing secrets live in the keychain only after a verified
  handshake; the paste field is cleared after pairing starts; vault key and
  keychain record copies use `Zeroizing`/drop zeroization where the platform
  APIs allow. Webview strings, IPC serialization, OS keyring internals and
  compiler copies remain best-effort gaps as with the LAN prototype.
- **No secret logs:** the desktop host does not log secrets or message
  contents; event payloads omit SMS bodies/addresses for received SMS
  notifications and status DTOs omit rows.
- **Network:** BLE GATT only for control; LAN recording fetch accepts only
  private/link-local IPv4 endpoints (loopback only via test config).

## Test and check commands

Run from `desktop/`:

```sh
# All Rust workspace tests: protocol + receiver core + desktop Tauri state/DTOs
cargo test --locked --workspace

# Clippy on all targets
cargo clippy --locked --workspace --all-targets

# Formatting check
cargo fmt --all -- --check

# Compile-check the Tauri shell (Linux needs webkit2gtk-4.1 / GTK 3)
cargo check --locked -p ezcall-desktop

# Desktop library tests only
cargo test --locked -p ezcall-desktop --lib

# Frontend pure-helper + retained pairing-gate tests (Node 22+, no npm install needed)
node --test tests/*.test.mjs
```

Current environment results:

- `cargo test --locked --workspace`: **124 passed** total (including 1 doc
  test), including
  - `ezcall-desktop` library: **36 passed** (keychain vault-key/replace and
    persistence tests, old LAN prototype boundary tests, receiver service
    storage/scan/pair/auto-connect/auto-reconnect/forget/shutdown tests,
    stale-connect/device-id tests, paginated DTO query tests and event mapping
    tests).
  - `ezcall-receiver`: **40 passed** + 1 doc test (core unit/regression tests,
    engine, model, net, store, transport).
  - `ezcall-protocol`: **47 passed** (wire/vectors, pairing, LAN).
- `cargo clippy --locked --workspace --all-targets`: clean (no warnings).
- `cargo fmt --all -- --check`: clean.
- `cargo check --locked -p ezcall-desktop`: passed with Tauri 2.13.1,
  webkit2gtk 2.52.6 and GTK 3.24.41 present.
- `node --test tests/*.test.mjs`: **17 passed** (9 receiver-model helper tests
  + 8 retained pairing-gate tests).

## Manual test checklist

Use a disposable test pairing and a phone/computer you can re-pair.

1. **Startup / storage:** launch via `npx tauri dev` (or `cargo tauri dev`).
   Confirm no storage banner; if the OS keychain/Secret Service is unavailable,
   confirm a readable "Storage unavailable" banner and that **Retry storage**
   recovers after unlocking the keychain.
2. **Scan / permissions:** open Devices & Settings, press **Scan for Senders**.
   Confirm adapter-off or denied-permission errors are readable, and that a
   normal scan lists the Android Sender. Press **Stop scan** and confirm the
   spinner/state stops.
3. **Pair:** select the Sender, paste its `xcall:v1:` payload, pair. Confirm
   the Sender shows the receiving side and the desktop status reaches
   **Connected** after the handshake. Confirm the pairing appears in Saved
   pairings and survives an app restart with auto-connect.
4. **Security checks:** inspect the paste field is cleared after pairing; check
   the app logs contain no secret/QR payload; confirm the webview has no
   filesystem/shell permissions (capability file unchanged).
5. **Sync/data:** complete an initial sync. Verify messages thread grouping,
   search, open conversation, mark read/unread, mark all read, delete, and
   send SMS from a conversation/new recipient (including a SIM selector if the
   Sender exposes routes). Verify contacts search and Call/Message actions.
6. **Calls:** place a call from the dialer (exercise SIM selection if
   required), receive an incoming call and test ring panel/Answer/Decline/
   Decline with SMS, End, Hold/Resume, Take control and DTMF on a managed
   call. Confirm the "Call audio is not available on desktop yet" notice is
   visible and no audio is played locally.
7. **Recordings:** with a Sender recording available and both devices on the
   same private LAN, load recordings, download one, confirm it plays or report
   webview codec failure, and test Save copy.
8. **Reconnect/forget:** turn phone Bluetooth off/on or walk out of range and
   back. Confirm disconnect banner and bounded reconnect attempts; test manual
   **Connect** and **Disconnect**. Use **Forget device** (two-step confirm) and
   confirm both keychain pairing and local vault/recordings are gone.
9. **Shutdown:** close the app while connected; confirm it exits cleanly and
   the Sender sees disconnect; relaunch and confirm no stale lock/DB error.

## Local setup notes

- Linux prerequisites: Rust toolchain, `pkg-config`, `libwebkit2gtk-4.1-dev`,
  `libgtk-3-dev`, plus a running Secret Service (GNOME Keyring/KWallet) and
  BlueZ/Bluetooth permissions for real BLE.
- `@tauri-apps/cli` is pinned in `package.json`/`package-lock.json`; network is
  required for `npm ci`. No frontend bundler/build step is needed.
- `bundle.active` remains false; packaging/signing is out of scope.
