## Summary

Describe what changed and why. Link related issues if applicable.

## Components affected

- [ ] Android Sender / Receiver
- [ ] iOS app / extensions
- [ ] Desktop client
- [ ] Services (`push`, `relay`, `guard`, `guard-edge`, `audio-test`)
- [ ] Protocol / shared fixtures
- [ ] CI, build, dependencies or documentation

## Verification

- [ ] `make check` passes locally (or list the relevant individual targets)
- [ ] Added or updated tests for behavior changes
- [ ] Protocol/shared fixture changes were verified across affected Android, iOS and desktop implementations
- [ ] Formatting/lint checks pass for changed Rust/JS/Android/iOS code
- [ ] CI workflows and YAML/JSON/lockfiles were validated if changed

Commands run and results:

```text
# Paste the commands and key results here.
```

## Device and platform tests

- [ ] Device/emulator/simulator tests completed (list devices and APIs/OS versions)
- [ ] Real-call or SMS tests completed if call/SMS behavior changed
- [ ] Network/LAN, Bluetooth, VPN/TURN, CallKit/Siri/AutoFill or widget tests completed if relevant
- [ ] Not tested on physical devices (explain why and what remains pending)

Pending device tests:

```text
# List any tests still needed before release, or write "None".
```

## Android APK checklist (if building standalone APKs)

- [ ] Produced general ARM APK (`armeabi-v7a` + `arm64-v8a`) and separate `-arm64` APK (`arm64-v8a` only) per app
- [ ] Verified native libraries, size and signing certificate for each deliverable
- [ ] WebRTC and call features remain intact
- [ ] x86/x86_64 included only if explicitly requested; emulator support preserved in debug builds
- [ ] Google Play bundle configuration preserved

## Design, localization and privacy

- [ ] Android changes follow Material Design; iOS changes follow native SwiftUI/Apple HIG conventions
- [ ] New or changed user-facing strings include English source and Persian (`fa`) localizations in `.xcstrings`
- [ ] No secrets (`.env`, `.p8`/keys, keystores, provisioning profiles, tokens, pairing secrets) are included
- [ ] No personal data, message contents, OTPs, call recordings, phone numbers or unredacted logs are included
- [ ] Logs, reports and fixtures use synthetic data and respect redaction rules

## Security

- [ ] This change does not introduce a public security report; suspected vulnerabilities are handled through [SECURITY.md](https://github.com/ehsatn/EZcall/blob/main/SECURITY.md)
