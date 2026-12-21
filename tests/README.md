# EZcall test vectors and platform checks

This directory holds shared fixtures and small test drivers used on hosts and
on physical phones. Run commands from the repository root unless noted.

## Shared protocol vectors

`protocol-v1.json` and `protocol-scenario.json` are the common wire-format
fixtures for the pairing handshake, authenticated frames, audio packets, CoC
binding and a complete sync scenario. The iOS host check compiles the Swift
protocol code with `CryptoKit` against both files (requires macOS with Xcode):

```sh
check_dir="$(mktemp -d)"
xcrun --sdk macosx swiftc ios/ezcall/RelayWire.swift ios/ezcall/LocalData.swift \
  ios/ezcall/DialLink.swift ios/ezcall/SmsWorkflow.swift ios/ezcall/RelayPasscode.swift \
  ios/Checks/WireCheck.swift -o "$check_dir/wire-check"
"$check_dir/wire-check" tests/protocol-v1.json tests/protocol-scenario.json
```

The desktop Rust crate and Android receiver tests read the same files from this
directory through their own test runners (`cargo test -p ezcall-protocol` and
the Receiver JVM tests).

## Host Swift checks (macOS / Xcode required)

These compile pure-Foundation/CryptoKit code with the macOS SDK. They do not
build or launch the iOS app.

```sh
check_dir="$(mktemp -d)"

# Contact-copy access and write helpers
xcrun --sdk macosx swiftc ios/ezcall/ContactRules.swift tests/contact-rules.swift \
  -o "$check_dir/contact-check"
"$check_dir/contact-check"

# VoIP wake decisions and push-environment routing
xcrun --sdk macosx swiftc ios/ezcall/WakeSafety.swift tests/wake-safety.swift \
  -o "$check_dir/wake-check"
"$check_dir/wake-check"

# iOS update policy against docs/ios-update.json
xcrun --sdk macosx swiftc ios/ezcall/IOSUpdatePolicy.swift ios/Checks/UpdatePolicyCheck.swift \
  -o "$check_dir/update-check"
"$check_dir/update-check"

# Shared DialLink URL parsing
xcrun --sdk macosx swiftc ios/ezcall/DialLink.swift ios/Checks/DialLinkCheck.swift \
  -o "$check_dir/link-check"
"$check_dir/link-check"

# Recording format, LAN transfer and playback checks
xcrun --sdk macosx swiftc ios/ezcall/RelayWire.swift ios/ezcall/RecordingCore.swift \
  ios/Checks/RecordingsCheck.swift -o "$check_dir/recordings-check"
"$check_dir/recordings-check"
xcrun --sdk macosx swiftc ios/ezcall/RelayWire.swift ios/ezcall/CallAudio.swift \
  ios/Checks/AudioJitterCheck.swift -o "$check_dir/audio-check"
"$check_dir/audio-check"

# Call-routing source-text assertions (no CallKit on the host)
xcrun swift ios/Checks/CallRoutingCheck.swift
```

The **Build ezcall IPA** GitHub Actions workflow runs the same Swift checks on
its Xcode SDK 27 runner, builds the unsigned iOS app, validates all
`.xcstrings` catalogs have Persian (`fa`) strings, and runs the simulator UI
tests. The live status check compiles
`ios/ezcallWidgets/RelayActivityAttributes.swift`,
`ios/ezcallWidgets/WidgetConnection.swift` and `ios/Checks/LiveStatusCheck.swift`.

## BLE connection log helpers

These are standard-library Python scripts and can run on any OS with Python 3:

```sh
cd tests
python3 -m unittest -v test_ble_connection_log
```

Collecting a log requires `adb` and a connected Android device:

```sh
python3 tests/ble_connection_log.py --serial SERIAL > connection.log
python3 tests/ble_connection_log.py --serial SERIAL --hci-capture bugreport.zip > connection.log
```

`ble-media-benchmark.ps1` is a PowerShell helper that reads instrumented
Sender/Receiver logcat tags from one or two Android devices attached to `adb`;
it needs physical phones running the test build and is not part of `make
check`.

## Requires macOS, Xcode or a physical device

The following cannot be verified on Linux or by the host Swift checks above:

- Building `ios/ezcall.xcodeproj` or compiling the app/widgets/AutoFill
  targets (UIKit, SwiftUI, CallKit, CoreBluetooth, PushKit, BackgroundTasks,
  AppIntents, WidgetKit, Contacts and AuthenticationServices are iOS SDK
  frameworks; CI uses the iOS 27 SDK).
- Simulator UI tests (`xcodebuild -project ios/ezcall.xcodeproj -scheme ezcall
  -destination ... test`) and store screenshot tests.
- Bluetooth pairing, scanning, background restoration, call audio routing,
  PushKit incoming-call wakeups, CallKit Recents/redial, Siri/App Intents
  metadata, WidgetKit updates, AutoFill one-time-code fill and CarPlay.
- End-to-end relay/push service tests against an APNs environment, and
  physical Android Sender/Receiver APK checks. See `ios/README.md`,
  `android/README.md`, `desktop/README.md` and the service READMEs for those
  device and signing steps.

`make check` only runs the JavaScript/Rust service and desktop checks; it does
not run Swift, Android or iOS builds.
