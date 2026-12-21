# EZcall Desktop (Tauri v2 prototype)

A small desktop client prototype focused on **protocol reuse** and **pairing**.
It reuses EZcall protocol v1 cryptography from `docs/protocol-v1.md` and the
existing Android/iOS implementations, adds a desktop pairing UX (QR + 6-digit
code), and renders a minimal Material-inspired pairing shell.

Calls, messages, recordings, LAN sockets and WebRTC are intentionally not
implemented yet; their UI surfaces are placeholders.

## Layout

```
desktop/
├── Cargo.toml                     # Rust workspace (protocol crate + Tauri app)
├── package.json                   # Tauri CLI scripts only (no frontend build)
├── crates/ezcall-protocol/        # Standalone protocol crate, no Tauri deps
│   ├── src/wire.rs                # P-256 handshake, HKDF, HMAC, AES-GCM, framing
│   ├── src/pair.rs                # xcall:v1 QR, codes, nonces, LAN beacon
│   ├── src/pake.rs                # SPAKE2 short-code PAKE + key confirmation
│   ├── src/pairing.rs             # Expiring, rate-limited pairing window
│   └── tests/                     # Shared protocol vectors + pairing tests
├── src-tauri/
│   ├── src/lib.rs                 # Three Tauri commands + QR SVG rendering
│   ├── src/keychain.rs            # OS keychain storage via `keyring`
│   ├── capabilities/default.json  # Minimal capability allowlist
│   └── tauri.conf.json            # Restrictive CSP, local-only window
└── src/                           # Plain HTML/CSS/JS frontend (no npm bundle)
```

## Why Tauri v2

- **Small attack surface**: no Node runtime in the shipped app, no file-system,
  shell, HTTP or opener plugins. The webview only talks to three custom
  commands through Tauri IPC.
- **Tiny frontend**: the UI is plain HTML/CSS/JS loaded from the app bundle,
  with `withGlobalTauri` enabled so no npm bundler or `@tauri-apps/api` is
  needed.
- **Rust core**: the same protocol crate can later power LAN/WebRTC transports
  and be tested without Tauri or a display server.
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
   `02 || s || mac`). A future Android "scan desktop" mode would act as the
   central (`CentralHello`) using the same primitives. No Android scan mode
   exists in this change.
2. **Short-code PAKE is desktop-specific.** QR pairing reuses the exact
   32-byte v1 secret. Manual 6-digit entry uses SPAKE2 (RustCrypto `spake2`,
   Ed25519 group) to bootstrap a fresh 32-byte PSK:
   - PAKE password = 6 ASCII digits; identities bind the desktop session nonce.
   - `psk = HKDF-SHA256(salt = nonce, ikm = SPAKE2 key, info = "xcall/v1/desktop-pair")`.
   - Both sides confirm with `HMAC-SHA256(psk, "xcall/v1/desktop-confirm" || role || nonce)`.
   - The code is never sent over the network. A wrong code yields a different
     PAKE key, so confirmation fails and consumes an attempt. Malformed PAKE
     messages do not consume attempts.
   - The PAKE output becomes a normal v1 PSK for the P-256 handshake and for
     the stored pair record; the QR secret is never revealed by code pairing.
3. **Discovery beacon is desktop-specific.** `LanBeacon` (JSON) carries only
   version, device name, placeholder port and session nonce. It never contains
   the QR secret or the 6-digit code, because LAN discovery is readable by the
   whole network.

### Pairing UX

1. User clicks **New code** (or the app opens one automatically).
2. Desktop shows a QR (`xcall:v1:<secret>`) and a separate 6-digit code, with a
   180-second countdown, remaining attempts, and a nonce fingerprint.
3. Android Sender either scans the QR (has the 256-bit secret) or the user
   enters the 6 digits (SPAKE2 handshake over the LAN layer). Both paths accept
   **one** peer.
4. Failed QR or code attempts consume one of 5 attempts; the 5th failure locks
   the window permanently. Expiry and lockout both require generating a new
   window/credential. The current window is cancelled and its secret zeroized
   when replaced.

### Short-code / PAKE security notes

- A 6-digit code is only ~20 bits. Rate limiting (5 attempts), a short TTL
  (180 s), single-use acceptance and a fresh window per attempt are therefore
  mandatory, not optional.
- SPAKE2 is a PAKE: a passive LAN observer cannot test code guesses offline
  from the transcript; an active peer gets one online guess per handshake.
- Recommendation for production: keep SPAKE2 or move to SPAKE2+ (RFC 9383)
  over P-256 to share the existing curve dependency, bind the handshake to the
  LAN endpoint/session nonce, and add **per-source** rate limiting so one LAN
  peer cannot lock a window for others. For manual entry, consider 8+
  alphanumeric characters if long-lived credentials are ever accepted; QR
  remains the 256-bit path.
- The nonce is public discovery data, not a secret; it exists to bind PAKE
  identities and prevent cross-session replay.

## Security model

- **No secrets committed or persisted by the app.** Pairing secrets exist in
  memory only while a window is open and are zeroized on drop/replacement.
  `keychain.rs` stores paired credentials (versioned JSON with Base64url secret
  and optional rotation key) in the OS keychain under service
  `app.ezcall.desktop` using `keyring`:
  - Linux: Secret Service over D-Bus (`sync-secret-service`, `crypto-rust`)
  - macOS: Keychain
  - Windows: Credential Manager
  The keychain save/load/delete API is implemented and unit-tested for record
  encoding, but is not yet invoked by a live handshake because the LAN
  listener is not wired.
- **CSP** (`tauri.conf.json`): `default-src 'self'; script-src 'self';
  style-src 'self'; img-src 'self' data:; connect-src ipc: http://ipc.localhost;
  object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`.
  No inline scripts or styles, no remote content, no external fonts.
- **Minimal capabilities** (`capabilities/default.json`): only the `main`
  window and `core:default` (window/event plumbing). No fs, shell, HTTP,
  dialog, opener, updater or remote URL permissions. Only three app commands
  are exposed: `pairing_begin`, `pairing_status`, `pairing_cancel`.
- **Session hygiene**: session-wide counter checks, reject malformed frames,
  close the session after any authentication/counter error, validate P-256
  points (uncompressed, on curve), constant-time proof/MAC/tag comparisons,
  zeroize key material.
- **Production signing/packaging is separate.** Tauri bundling is disabled in
  this prototype (`bundle.active = false`); code signing, notarization,
  installer hardening and update signing are out of scope here.

## Transports

| Transport | Status | Notes |
| --- | --- | --- |
| LAN (same Wi-Fi / private network) | Protocol layer ready, socket placeholder | `Wire.frame` framing is transport-agnostic. Next: bind a TCP listener on private/link-local interfaces only, UDP/mDNS beacon for discovery (beacon carries nonce only), length-prefixed handshake then `Session` frames. |
| Android hotspot | Same LAN layer | Desktop connects to the Sender's hotspot; validate endpoint is private/link-local and on-link (mirrors `sms_lan_v1` rules). No BLE peripheral assumption. |
| Internet WebRTC relay | Later | Reuse the same v1 handshake/session over an encrypted DataChannel; signaling room sees only opaque ids/ciphertext. Not implemented. |

There is no common BLE peripheral for desktop, so BLE GATT transport is out of
scope; calls/audio over BLE are not planned for desktop.

## Run, test, build

Tested from `desktop/` with Rust 1.100.1:

```sh
cd desktop

# Protocol crate (no Tauri/webkit needed) — 19 tests
cargo test -p ezcall-protocol

# Tauri app library tests — 1 test (keychain record encoding)
cargo test -p ezcall-desktop --lib

# Compile-check the Tauri shell (needs webkit2gtk-4.1 / GTK 3 on Linux)
cargo check -p ezcall-desktop
```

Current environment results:

- `cargo test -p ezcall-protocol`: **19 passed** (10 vector tests + 9 pairing
  tests). Vectors read at runtime from `../tests/protocol-v1.json` and
  `../tests/protocol-scenario.json`; asserts exact QR, `clientHello`,
  `androidHello`, `c2aKey`, `a2cKey`, `nextKey`, `c2aReady`, `a2cReady`,
  `c2aPing`, the full scenario stream in both directions, and all audio
  packets (`a2cAudio0/1`, `c2aAudio0`).
- `cargo test -p ezcall-desktop --lib`: **1 passed**.
- `cargo check -p ezcall-desktop`: **passed** (Tauri 2.13.1 resolved from
  crates.io; webkit2gtk 2.52.6 and GTK 3.24.41 present).
- No `npm install` was attempted. `@tauri-apps/cli` is not installed in this
  environment, so `tauri dev` / `tauri build` were not run.

To run the desktop app on a workstation:

```sh
cd desktop
npm install            # installs only @tauri-apps/cli (network required)
npx tauri dev          # or install cargo-tauri and run `cargo tauri dev`
```

System prerequisites for Linux: Rust toolchain, `pkg-config`, `libwebkit2gtk-4.1-dev`,
`libgtk-3-dev`, `libayatana-appindicator3-dev` (or equivalent Tauri v2 deps).
For a distributable bundle, enable `bundle.active`, add platform icons, and
configure signing separately.

## Limitations and blockers

- **No live LAN listener/socket yet.** `pairing_begin` creates a window and a
  discovery beacon JSON placeholder, but nothing binds a port or broadcasts;
  the status card says so honestly. `short_code_start/finish` and
  `verify_qr` are implemented and tested in the protocol crate but not exposed
  to the network or Tauri UI.
- **Android integration missing.** The Android Sender currently displays a QR
  for Receivers to scan; it does not yet scan a desktop QR, act as the v1
  central, or implement the desktop SPAKE2 short-code flow. The desktop QR
  format is byte-identical to v1 (`xcall:v1:<secret>`), so the central
  handshake primitives are reusable, but app-side UI/scanner work remains.
- **Keychain runtime not exercised.** The `keyring` dependency compiled, and
  record encoding is tested, but a headless session without Secret Service /
  D-Bus cannot read or write credentials. Persistence is not wired into the
  handshake path yet.
- **Tauri CLI and packaging not verified.** No npm install/CLI in this
  environment; bundle disabled; icon is a placeholder generated for config
  validity. No signed installers.
- **No messaging/call/recording features.** Only the pairing shell and
  placeholders exist; `Session` and `AudioSeal` can seal/open frames and match
  all shared vectors, ready for a messaging layer.

## Next steps

1. Add a desktop LAN listener (private/link-local bind, size-bounded
   `FrameReader`, per-source handshake limits) and wire `PairingWindow` +
   `Session` into it with Tauri events for live status.
2. Add Android Sender "scan desktop QR" (central role) and short-code SPAKE2
   client, using the shared test vectors and a cross-implementation scenario.
3. Persist accepted pair records via `keychain.rs`, implement rotation
   (`Session::rotation_key`, `"rekey":"1"`) and unpair/delete.
4. Add authenticated `ready`/`ping`/`sync` message envelope tests, then
   calls/messages/recordings panels over the LAN session.
5. Evaluate SPAKE2+ over P-256 and per-source rate limiting, then WebRTC
   DataChannel transport.
