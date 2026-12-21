# Contributing to EZcall

EZcall is a set of Android apps, an iOS app, a desktop receiver and supporting
services that pair phones and relay calls, SMS, contacts and encrypted call
audio. Contributions should keep the shared protocol compatible and respect
platform design conventions.

## Repository layout

| Path | Contents |
| --- | --- |
| `android/` | Android Sender (`app`), Receiver (`receiver`) and shared library (`shared`) Gradle modules; SDK 36, JDK 21. |
| `ios/` | SwiftUI iOS app, widgets, AutoFill extension and checks; Xcode 27 / iOS 27 SDK. |
| `desktop/` | Tauri v2 desktop receiver app plus the standalone `ezcall-protocol` and `ezcall-receiver` Rust crates. |
| `services/push/` | Node.js push/report service (Node 22+, no npm dependencies). |
| `services/relay/` | Cloudflare Worker + Hetzner relay/TURN service (Node 24+). |
| `services/guard/` | Rust Guard origin service. |
| `services/guard-edge/` | Draft Cloudflare Worker for Guard (Node 22+). |
| `services/audio-test/` | Python audio responder for lab testing. |
| `tests/` | Shared protocol vectors, scenario fixtures and diagnostic tools. |
| `docs/` | Protocol, security and research documentation plus static site assets. |
| `.github/workflows/` | CI workflows for services/desktop, Android and iOS. |

## Requirements

- Git and Python 3.12+ (CI uses Python 3).
- Node.js 22+ with npm; `services/relay` requires Node.js 24+ because of its
  dependencies and runtime. CI uses Node 24.
- Stable Rust with `rustfmt` and `clippy` (CI installs stable with those
  components). The latest verified local toolchain is Rust 1.100.1.
- Android builds: Android Studio / Android SDK 36, JDK 21 and the checked-in
  Gradle wrapper. Follow [android/README.md](android/README.md).
- iOS builds: macOS with Xcode 27 or later and the iOS 27 SDK. Follow
  [ios/README.md](ios/README.md).
- Desktop builds: Rust plus Tauri v2 system dependencies; on Linux install
  `libwebkit2gtk-4.1-dev`, `libgtk-3-dev`, `libayatana-appindicator3-dev`,
  `librsvg2-dev`, `libssl-dev`, `libdbus-1-dev`, `pkg-config` and `patchelf`.
  See [desktop/README.md](desktop/README.md).

## Local checks

Install the JavaScript dependencies from their lockfiles once (network
required):

```sh
make install-js
# or individually:
(cd services/relay && npm ci)
(cd services/guard-edge && npm ci)
(cd desktop && npm ci --ignore-scripts)
```

Then run the locally runnable suites without network access:

```sh
make check
```

Individual targets:

- `make test-push` — push service and report summary tests.
- `make test-services` — relay, Guard edge and audio-test suites.
- `make test-desktop` — desktop frontend plus Rust protocol, receiver and
  desktop library tests.
- `make check-js` — push, relay, Guard edge, audio-test and desktop frontend
  suites.
- `make check-rust` — Guard and desktop formatting, Guard and desktop lint,
  Guard tests and desktop Rust tests.

`make check` requires the Node dependencies to be installed and the Rust crates
to be fetched/cached; Android and iOS builds need their platform SDKs and are
not part of `make check`.

### Platform builds and tests

- **Android:** use the commands in [android/README.md](android/README.md) or
  run the **Android CI** workflow locally with `./gradlew --no-daemon`.
  Standalone distribution or physical-device builds must produce two optimized
  APKs per app: the general ARM APK (`armeabi-v7a` and `arm64-v8a`) and the
  separate `-arm64` APK (`arm64-v8a` only). Keep WebRTC and call features intact,
  verify the native libraries, size and signing certificate, and include x86/
  x86_64 only when explicitly requested. Preserve emulator support in debug
  builds and the Google Play bundle configuration.
- **iOS:** follow [ios/README.md](ios/README.md). The **Build ezcall IPA**
  workflow verifies the Swift checks, builds the unsigned app for a physical
  device and runs simulator UI tests; the workflow requires SDK 27 and checks
  that every `.xcstrings` key has a Persian (`fa`) localization.
- **Services and desktop:** use the commands in each component's README and the
  CI workflow commands. `cargo` commands in CI use `--locked`; do not edit a
  lockfile without regenerating it from the package manifest.
- **Shared fixtures:** protocol changes must keep the Android, iOS and desktop
  implementations passing against `tests/protocol-v1.json`,
  `tests/protocol-scenario.json` and `services/guard/testdata/`. Update all
  affected implementations and tests together when the protocol changes.

Report the exact commands you ran and their results in the pull request. List
any physical-device, emulator, simulator or real-network tests that remain
pending rather than claiming them as verified.

## Coding and design conventions

- **Android:** both Sender and Receiver follow Material Design throughout,
  using Material components and patterns for navigation, controls, dialogs,
  typography, color and interaction states. Check affected screens for
  accessibility.
- **iOS:** follow Apple's iOS Human Interface Guidelines using native SwiftUI
  components and patterns for navigation, controls, sheets, lists and system
  interactions. Keep WidgetKit, CallKit, Siri and AutoFill behavior consistent
  with the documented setup and permissions.
- **Localization:** keep English strings as the source and add Persian (`fa`)
  localizations for every new or changed `.xcstrings` key. Persian UI text
  should use natural right-to-left formatting and correct spacing. Never leave
  user-facing keys without `fa`; the iOS CI check fails on missing keys.
- **Privacy and logging:** never log or commit message contents, OTPs, call
  recordings, phone numbers, contacts, tokens, pairing secrets, real IP
  addresses or other personal data. Follow the redaction rules in each
  component README and report validators; use synthetic data in tests.
- **Secrets:** never commit `.env` files, APNs `.p8` keys, PEM/private keys,
  keystores, provisioning profiles, TURN/issuer/admin tokens or signing
  material. Use local ignored `.env` files or the platform secret store.
- **Dependencies:** keep dependencies pinned to exact versions where already
  practiced, commit lockfiles and keep CI installs lockfile-based (`npm ci`,
  `cargo test --locked`). Add `engines.node` when changing Node requirements.
- **Tests:** add or update focused tests for behavior changes and bug fixes,
  and preserve existing tests and fixtures. Run the relevant suites before
  opening a pull request.

## Pull requests and integration

New application work is done directly on the local `main` branch, verified
there, and published through GitHub's protected `main` workflow. GitHub
requires a pull request and the required checks before merge. Do not create
long-lived development branches or worktrees for new work; ask the owner before
creating a temporary remote branch for a pull request, and remove that branch
after merge. Keep existing unfinished worktrees intact until their intended
changes are integrated into `main` (see `AGENTS.md`).

- Use the pull request template and fill in the component, testing and
  device-test checklists.
- Keep pull requests focused and do not mix unrelated formatting or generated
  artifacts into a change.
- Make sure required CI checks pass. The iOS workflow runs on a self-hosted
  `xcode-27` runner: fork pull requests are intentionally skipped there.
  Self-hosted runners must be isolated/ephemeral and must not execute
  untrusted fork code. Maintainers can test a fork contribution by applying it
  to a same-repository branch or an isolated runner after review.
- Do not attach signed APKs/IPAs, provisioning profiles, keystores or real
  device logs containing secrets to a pull request. Unsigned CI artifacts are
  retained briefly and can be verified with the attestation commands in the
  platform READMEs.

## Security

Do not open public issues or pull requests for suspected vulnerabilities.
Follow [SECURITY.md](SECURITY.md) for private reporting and scope. Rotate any
secret that may have been exposed before removing it from history, and never
paste live credentials into CI logs or review comments.

EZcall is MIT licensed. By contributing, you agree that your contributions are
provided under the project's license.
