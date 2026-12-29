# ezcall on iPhone

[Download EZcall on the App Store](https://apps.apple.com/app/id6839342016).

Source builds target iOS and iPadOS 16 or later. Calls and Messages each use the full app window. Liquid Glass is available on iOS and iPadOS 26 or later. Use Xcode 26 or later on macOS to build. Open `ezcall.xcodeproj` and select the same signing team for ezcall and ezcallWidgets. Set the project’s `EZCALL_BUNDLE_IDENTIFIER` build setting to a bundle ID belonging to that team. The widget target uses that ID with the `.widgets` suffix. Register the App Group with the `group.` prefix followed by `EZCALL_BUNDLE_IDENTIFIER` and enable it in both targets’ provisioning profiles. Select a physical iPhone or iPad to try Bluetooth and QR scanning. If the live scanner is unavailable, choose a saved image of the Sender’s QR code.

From the repository root, check that the app builds without device signing.

```sh
xcodebuild -project ios/ezcall.xcodeproj -scheme ezcall -sdk iphonesimulator \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

Run the shared wire fixture against the Swift code and CryptoKit on macOS.

```sh
check_dir="$(mktemp -d)"
xcrun --sdk macosx swiftc ios/ezcall/RelayWire.swift ios/ezcall/LocalData.swift ios/ezcall/DialLink.swift ios/ezcall/SmsWorkflow.swift ios/ezcall/RelayPasscode.swift ios/Checks/WireCheck.swift -o "$check_dir/wire-check"
"$check_dir/wire-check" tests/protocol-v1.json tests/protocol-scenario.json
```

Run the recording format, metadata bounds, index validation/quarantine, ring buffer, LAN session and Ogg/Opus checks on macOS.

```sh
check_dir="$(mktemp -d)"
xcrun --sdk macosx swiftc ios/ezcall/RelayWire.swift ios/ezcall/RecordingCore.swift ios/Checks/RecordingsCheck.swift -o "$check_dir/recordings-check"
"$check_dir/recordings-check"
```

These checks cover the pure shared logic only: they compile just the listed source files, not `Recordings.swift` (`RecordingStore` and `RecordingLanClient`), `RecordingsPlayback.swift` (`RecordingPlaybackProducer` and `RecordingPlaybackController`), `RelayController` or the SwiftUI views. They do not exercise the full app, file-system import path, Network framework socket code, `AVAudioEngine`, Keychain calls or the system `AVAudioConverter` Opus fallback (normal builds define `EZCALL_LIBOPUS`, so that fallback is compiled out and remains unexercised). Device checks below are still required for the integrated app. The recording check also validates metadata integer bounds, lenient per-entry index decoding, corrupt-index quarantine, the preallocated PCM ring buffer, the oversized Ogg lacing-packet bound and the `Wire.frame` length vector.

Run the call-routing source checks from the repository root with `swift ios/Checks/CallRoutingCheck.swift`.

Run the shared `ezcall` scheme's UI tests with Product → Test on an iPhone simulator. CI exercises the offline pairing and scanner UI in English and Persian. The **Build ezcall IPA** workflow prepares the unsigned IPA on manual runs. Enable the optional `provenance` input on the default branch to attest that IPA and verify it with `gh attestation verify <ipa> --repo ehsatn/EZcall`.

1. Complete the setup guide in ezcall on Android and show the Bluetooth pairing QR. On iPhone, scan the code in ezcall and finish the Bluetooth, notification, and call-audio permission screens.
2. Tap the gear at the top left of **Calls**, then select **Android** to use **Test Connection**. Send the combined report from **Connection → Send connection report** on Sender while the iPhone is connected. If the link stays down, Calls shows its status at the top of the list. Use **Reconnect Android** to start a fresh Bluetooth scan with the existing link.
3. In **Messages**, search conversations, compose an SMS or reply inside a thread. A sent SMS shows **Sending…**, then **Sent** or **Not Delivered** with a retry option. Tap the name at the top of a thread for the contact card, or the phone button to call. Enable **Send SMS** on the sending phone to use its SIM. SMS alerts use the iPhone’s Show Previews setting for the sender and message text.
4. Use **Settings → Messages and Contacts → Sync Now** after changing Android sharing or use pull-to-refresh in Messages or Contacts. On Android, **Forget iPhone** opens a fresh QR while keeping Android sharing and audio settings. It clears that link and its synced data on a connected, updated iPhone. On iPhone, **Forget Android** lets you keep or delete the local calls, messages, and contacts. Kept data stays in **Calls**, **Messages**, and **Contacts**, including after a relaunch. Use **Settings → Android** to link a phone again. The iPhone keeps its completed setup when you pair again.

After pairing, choose **Internet only** in the connection preferences to require WebRTC for both calls and messages on the next connection. The same choice is available on Android Receiver. It leaves an active link in place. If Internet access fails, the receiver waits for recovery. Change the preference back to Automatic to restore Bluetooth fallback.

With updated phones, a verified incoming call can request a fresh ringing snapshot over an existing Internet link. A pending decline targets only the matching ringing call. The iPhone displays the incoming SIM label when Android provides a matching subscription.

ezcall uses QR pairing and Core Bluetooth. When ezcall is suspended, iOS can wake it for eligible pending Bluetooth events. The app reauthenticates before reading new data. A call can be missed while the phones are out of range or reconnecting. After swiping ezcall away in the App Switcher, reopen it to resume sharing. Leave ezcall Sender running on Android with Bluetooth on so that iPhone can find it. [Apple’s Bluetooth relaunch rules](https://developer.apple.com/documentation/technotes/tn3115-bluetooth-state-restoration-app-relaunch-rules)

When **Call control** is on in ezcall on Android, incoming Android calls appear in the iOS call screen, including the Lock Screen. Answer, decline and end act on Android's SIM call. iOS controls when the call stays full-screen or appears in the system call indicator. Tap the indicator to bring the system call controls back. When ezcall is in the foreground, dialing or answering opens its call screen. Choose **More → Minimize call** to continue using the app. In **Calls**, the expand button beside **End Call** opens the current call again. Use **Keypad** or the phone button beside a recent call or contact number to dial through Android. After call audio is set up on Android, the call plays on iPhone. With two-way audio, ezcall also sends the iPhone microphone. Allow the microphone when asked, or under **Calls** in Settings. Mute in the call screen stops sending the microphone. With compatible versions on both phones, iPhone shows **Reconnecting…** during a short Bluetooth outage and restores the active call and audio after authentication. If recovery expires, the SIM call stays on Android.

When CallKit handles an ezcall call, iPhone also records it in Phone → Recents. Tap an ezcall entry there to redial through the paired Android. Turn on Call control on Android for redialing.

For direct calls, enable **Siri Calling** in **EasyCall → Settings → Calls**. If Siri needs a contact’s number, allow **iPhone Contacts** in the same section. Unlock the iPhone and ask **“Hey Siri, call Mom with EasyCall.”** Enable **Call control** on the paired Android. On the signing team, enable the Siri capability for the EasyCall app ID and refresh its provisioning profile. [Apple’s Siri capability setup](https://developer.apple.com/documentation/xcode/configuring-siri-support)

Open EasyCall once after installing or updating it. With Siri set to English, you can also say **“Siri, Android call in EasyCall”** or **“Siri, Android SMS in EasyCall.”** Those shortcuts ask for a recipient. The SMS shortcut also asks for the message and confirms it before sending. Enable **Send SMS** on the paired Android to send messages.

Say **“Hey Siri, make a call with EasyCall”** to open a contact picker. Tap a number to call it through Android. Say **“Hey Siri, send a message with EasyCall”** to open a new SMS. Choose a contact or enter a number, then write and send the message. The picker shows shared Android contacts and iPhone contacts you’ve allowed EasyCall to access.

- **“Show my missed calls in EasyCall”** opens the missed-call list. EasyCall records missed calls it sees ringing and ending unanswered over the relay.
- **“Call back my last missed call with EasyCall”** asks you to confirm the caller’s number before calling through Android. On iOS 16 and 17, confirm the number in EasyCall.
- **“Check my Android connection with EasyCall”** runs the same Bluetooth round-trip test as Settings and reports the result.
- **“Find Sara in EasyCall”** searches contacts by name. You can also say **“Find a contact in EasyCall”** and give the name when Siri asks. Open EasyCall once after changing contact access or syncing contacts so Siri can refresh the available names.

If Siri says it can’t access EasyCall, check the app’s access under **Settings → Siri** (or **Apple Intelligence & Siri**) **→ Apps → EasyCall**. On iOS 27, check **Settings → Siri → Excluded Apps**. You can also open **Shortcuts**, find **EasyCall** and run **Call Through Android** or **Send Android SMS** to check that the action is available. [Apple’s Siri settings guide](https://support.apple.com/guide/iphone/change-siri-settings-iphc28624b81abc/ios)

To add the shortcut widget, edit the iPhone Home Screen, tap **Add Widget**, search for **ezcall**, and add **Calls & Messages**. On iOS and iPadOS 16, tap the widget to open Calls. On later versions, use the phone or message shortcut to open Calls or Messages in ezcall. The widget shows the last reported Android connection status below the shortcuts. If the previous standalone **Messages** widget is still on the Home Screen after updating, remove it.

## Sender VPN and missed calls

Enable Network Extensions with Packet Tunnel Provider for the app and its `.tunnel` extension, then refresh both provisioning profiles. Check the signed app and `ezcallTunnel.appex` for `com.apple.developer.networking.networkextension` with `packet-tunnel-provider`. Preserve the existing capabilities. Run the [hotspot and VPN device checks](../android/README.md#share-the-sender-vpn) from Phone Tools. The VPN session requires a fresh authenticated offer from the paired sender.

In Calls, use the All Calls and Missed Calls filter. A bell beside a missed number opens the local reminder date and time. Open the bell again to change or cancel it. Verify notification permission, lock-screen delivery, navigation to missed calls and cancellation after deleting a call.

## Call recordings

On the Sender, enable access for each paired device separately under **Recordings**. This defaults to off and covers names, numbers and all recordings. Revocation blocks further requests and closes the transfer server. Copies already downloaded remain on the receiving device. Forgetting the pairing removes its grant.

The Sender (Android) records relayed calls when enabled there and advertises `capabilities.recordings: true`. On iPhone, open **Call Recordings** from the waveform button in **Calls**, or from **Settings → Calls → Call Recordings**. Opening the screen requests the Sender's finalized recording metadata (`recordings` → `recordings_batch`) over the authenticated encrypted link. If the capability is absent, the app explains how to enable sharing or update the Sender and sends no recording requests. Metadata stays bounded, validates integer fields exactly (rejecting values outside practical timestamp, duration and size bounds), and malformed items are skipped.

Downloads happen only when you tap the download button, and only over a direct authenticated LAN TCP connection while both phones are on the same private or link-local Wi-Fi network. The Sender replies to `recording_fetch` with `recording_lan` (a one-use 32-byte key and 1–4 private/link-local IPv4 endpoints) or `recording_error`. The iPhone connects only to validated canonical private/link-local IPv4 endpoints, bound to an on-link Wi-Fi or Personal Hotspot bridge interface, sends one length-prefixed `Wire.frame` containing an empty payload sealed with `SecureLink(smsLanKey:)` (the Receiver central role of `Wire.smsLanSession`), and reads bounded encrypted frames containing at most 16 KiB of plaintext Ogg/Opus each. It enforces connect, write and read timeouts, rejects invalid or trailing data, and requires the plaintext total to equal the offer's `bytes` exactly. Socket handling and chunk re-encryption run on serial background queues; only progress, completion and UI state hop to the main actor. If Wi-Fi is unavailable, the link drops, or either phone leaves the network, the transfer fails with retry guidance and reports an error instead of silently clearing its state; nothing is queued or sent through the relay. An active transfer is also cancelled with an explicit error when the app leaves the foreground (leaving a `.part` file only if the process is suspended before cleanup).

Plaintext is never written to disk, relay services, logs or share sheets. Each received chunk is immediately re-encrypted into the app-private `Library/Application Support/Xcall/recordings` directory using the same chunked AES-256-GCM format as the Sender (`EZREC1 || salt 8 || length LE32`, 64 KiB chunks, 8-byte salt + little-endian chunk index nonce, big-endian index in AAD, 16-byte tag). Keys are protected by platform key storage: the Sender keeps its keys in Android Keystore-backed storage, and the Receiver keeps its 32-byte per-installation vault key in the iOS Keychain with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`. The metadata index is encrypted with AES-256-GCM (`EZIX1 || random nonce || ciphertext + tag`) and decodes entries leniently so one damaged entry does not hide valid recordings. Files use `.completeFileProtectionUntilFirstUserAuthentication`, are written to `.part` files and atomically renamed/indexed on completion. Startup schedules a background orphan sweep when the app launches: `.part` files are removed, unindexed `.ezrec` files are swept only after a valid index was read, and a corrupt or undecryptable index is moved aside as `index.ezidx.corrupt-…` (quarantined) instead of being treated as empty. A storage error is shown, cleanup never deletes recording files while the index is unreadable or a quarantine backup exists, and a later download rebuilds a fresh index while preserving the quarantined file.

Encryption and deletion limits: decrypted chunks, decoded PCM, metadata and key bytes can exist in memory, and Swift/Foundation/Opus copies are not guaranteed to be zeroized on release. Deleting a recording or vault key removes the app's files and Keychain item, and `Forget and Delete Data` clears the encrypted directory first; this is unlink/key removal, not a secure erase of flash storage, APFS snapshots, backups or previously written blocks.

Downloaded recordings can be played on iPhone by tapping **Play**. Playback decrypts chunks in memory, verifies and demuxes the Ogg/Opus pages, decodes with the bundled libopus (`EZCALL_LIBOPUS`; normal builds define this, and the system Opus converter fallback is not exercised by normal builds or the checks), and streams PCM through a preallocated bounded ring buffer (about 600 KiB at the default 144,000 buffered samples plus one 5,760-sample decoded packet) into an `AVAudioEngine` source node without creating a plaintext file. The render callback uses non-blocking lock attempts, never allocates or compacts storage, and outputs silence if the producer is updating the ring indices; the producer waits when the ring is full. Audio interruptions, route changes, engine configuration changes, leaving the screen, backgrounding the app, or a relay call becoming active (`phoneCall`, `activeCall` or `callAudioActive`) stop playback. Recording playback deactivates the audio session only when it still owns that session, so it never deactivates an active call's session. Deleting a recording removes its encrypted file and index entry while leaving the Sender's copy. **Forget Android → Forget and Delete Data**, remote `unpair`, and clearing receiver data also delete local recordings, quarantined index backups and the recording vault key in that order; **Forget and Keep Data** keeps downloaded local copies.

The local network prompt uses `NSLocalNetworkUsageDescription` in `ezcall/Info.plist` (already declared and localized in `InfoPlist.xcstrings`). No new entitlements are required. The Sender advertises the `recordings` capability; the Receiver advertises no extra capability beyond existing protocol fields.

Limitations: recording capture is Sender-only; transfers require both phones on the same private/link-local Wi-Fi or hotspot with the app active on both phones (no background or cellular/VPN transfers), and only mono 48 kHz Ogg/Opus streams in the Sender's format are supported. The demuxer bounds page/packet sizes and applies OpusHead pre-skip, but it does not validate Ogg granule positions or trim the final packet to an EOS granule: playback plays the full decoded packets, which matches the Sender's fixed-frame output but may add trailing padding for other encoders. Playback has no scrubber, export or AirDrop/share action. Plaintext exists only in memory as described above, and deletion is not secure erasure.

## Device checks

1. Open ezcall on an already paired iPhone. Check that Calls opens first and that the bottom tabs switch to Contacts, Keypad and Messages. Open Messages, search and open a thread, send an SMS and check the Sending… and Sent states, then return to the list. In Calls, tap a row to call and the info button for details. On the keypad, hold 0 for + and hold delete to erase. Use VoiceOver to open Settings. Verify that a permission change on Android updates capabilities without re-pairing.
2. With **Test Connection** passing, send ezcall to the background and lock the iPhone. Call the Android phone and let it stop ringing. Check that the generic call alert remains in Notification Center and that ezcall shows the ended call on reopening. Send a new SMS with Show Previews set to Always, When Unlocked and Never. Check that the sender and text follow each setting before and after unlocking. Check that a new alert shows **EasyCall** and opens the conversation both from the background and on a cold launch.
3. Leave ezcall in the background with both phones locked for at least ten minutes. Call the Android phone and send it an SMS, and check that both events reach the iPhone before opening ezcall. Next, with the iPhone still locked, turn Android Bluetooth off for one minute, turn it back on and repeat the Lock Screen check. Then run **Test Connection** with the same pairing. If authentication stalls, compare the iOS **Relay** log for GATT discovery, indication subscription and proof verification with Android’s GATT trace.
4. Swipe ezcall away in the App Switcher. Reopen it, confirm **Test Connection** passes, and check that notifications resume.
5. From the Sender’s **Status**, use **Test call audio** to verify iPhone playback with the test beeps. Tap **I heard the beeps**, then speak to test audio loopback. With **Call control** and call audio set up on Android, ring Android while the iPhone is locked. Answer on iPhone and check both directions of audio, mute, speaker and Bluetooth headset routing, then end from each phone in turn. Place a call from **Keypad** and check ringback and that the far end hears the iPhone. For both incoming and outgoing calls handled on iPhone, verify that the Android speaker is quiet and the far end cannot hear sound made near Android’s microphone. Disconnect Bluetooth, verify that the handset audio returns, then reconnect and verify that audio moves back to iPhone. End a call while muted and place another to check that the microphone starts unmuted. Decline an incoming call. Answer one call on Android and check that the iPhone shows it answered elsewhere and Android keeps the call audio.

6. With Call control on, finish an incoming call and place an outgoing call through ezcall. Check Phone → Recents for both entries and the ezcall attribution iOS displays. Redial each entry and confirm the outgoing call uses Android’s SIM. Repeat from Phone after force-quitting ezcall, then repeat with Bluetooth off. Check that a disconnected redial reports the problem and does not dial later.
7. Add the Home Screen widget and tap both shortcuts. Turn Bluetooth off and back on, then check that the widget shows Disconnected until the Android link reconnects. Send a fresh SMS and check that its Lock Screen notification shows the blue EasyCall app icon.
8. On a paired iPhone, ask Siri to call a named iPhone contact with EasyCall and verify the call uses Android’s SIM. Try a contact with multiple numbers and verify Siri asks which number to call. Repeat while locked and verify iOS requires unlocking. Run the call and SMS shortcuts in Shortcuts. Check that Siri reports the SMS as sent after Android confirms it, that canceling confirmation sends nothing, and that EasyCall reports a connection failure when Android Bluetooth is off.
9. From the Home Screen, say “Make a call with EasyCall.” Choose a phone number from shared Android contacts or an allowed iPhone contact and verify that Android places the call. Say “Send a message with EasyCall,” choose a recipient, and verify the SMS is sent when you tap Send. Cancel each screen and check that no request reaches Android.

10. On the Sender, enable access for this iPhone, record a relayed call with consent and open **Call Recordings** from the Calls toolbar and from **Settings → Calls → Call Recordings** on a paired iPhone. Verify the caller, direction, SIM, duration and size match the Sender's finalized metadata. Turn Wi-Fi off on one phone and tap Download: the transfer must fail with same-Wi-Fi guidance and leave no `.part` or plaintext file. Put both phones on the same private Wi-Fi or hotspot, allow the Local Network prompt if iOS shows it (tap Download again if the first attempt was interrupted while the prompt was shown), and verify progress then **Downloaded** with no plaintext copy on disk. Tap Play/Stop, test a lock-screen or audio interruption, start a call during playback to confirm playback stops without cutting off call audio, background the app during playback, and background an active download to confirm it fails with an error and leaves no stale `.part`, then delete the copy and confirm it disappears while staying on the Sender. Finally test **Forget Android → Forget and Delete Data** removes downloaded recordings and that an older Sender without `capabilities.recordings` shows the sharing and update guidance without sending recording requests.

## Optional sideload build

Run **Build ezcall IPA** manually in Actions and download the `ezcall-unsigned` artifact. The same workflow can be called from a release workflow via `uses: ./.github/workflows/ios-ipa.yml`. It returns `artifact-name` for `actions/download-artifact`. Its archive contains the versioned IPA and `SHA256SUMS`. Verify with `shasum -a 256 -c SHA256SUMS` on macOS or compare the value from `Get-FileHash -Algorithm SHA256 <IPA>` on Windows.

The IPA requires signing with your own Apple provisioning and an installer that supports it. To retain widget and shared status functionality, provision both bundle identifiers and the matching App Group described above. The public release is available on the App Store.

## Required App Store updates

EasyCall checks the [iOS update policy](../docs/ios-update.json) each time it enters the foreground. GitHub Pages serves this file from `docs` on `main`. Publish the file with `minimumSupportedBuild` set to `0` to start. Once a newer build is available on the App Store, set the field to its integer build number. Builds below that number show the required-update dialog. Only builds that include this feature read the policy.

If the request fails, EasyCall uses the last valid policy it received. Before the first successful check, the app opens normally. Publish `0` to remove the requirement. The next successful check applies the change.

To check the policy logic on macOS without building the iPhone app, run from the repository root.

```sh
check_dir="$(mktemp -d)"
xcrun --sdk macosx swiftc ios/ezcall/IOSUpdatePolicy.swift ios/Checks/UpdatePolicyCheck.swift -o "$check_dir/update-policy-check"
"$check_dir/update-policy-check"
```

## Reviews

When the app has a public App Store listing, set `EZCALL_REVIEW_APP_ID` in the ezcall Xcode target to its numeric Apple ID to show **Rate and Review**. The default build offers **Send Feedback**. Both are available from the toolbar and Settings. [Apple's review-link example](https://developer.apple.com/documentation/storekit/requesting-app-store-reviews)

## Platform references

- [Core Bluetooth central role](https://developer.apple.com/library/archive/documentation/NetworkingInternetWeb/Conceptual/CoreBluetooth_concepts/PerformingCommonCentralRoleTasks/PerformingCommonCentralRoleTasks.html)
- [Core Bluetooth background processing and restoration](https://developer.apple.com/library/archive/documentation/NetworkingInternetWeb/Conceptual/CoreBluetooth_concepts/CoreBluetoothBackgroundProcessingForIOSApps/PerformingTasksWhileYourAppIsInTheBackground.html)
- [Conditions for Bluetooth state restoration](https://developer.apple.com/documentation/technotes/tn3115-bluetooth-state-restoration-app-relaunch-rules)
- [Local notifications](https://developer.apple.com/documentation/usernotifications/scheduling-a-notification-locally-from-your-app)
- [Camera scanning](https://developer.apple.com/documentation/visionkit/scanning-data-with-the-camera)
- [Protecting UI snapshots](https://developer.apple.com/documentation/uikit/preparing-your-ui-to-run-in-the-background)
- [CallKit](https://developer.apple.com/documentation/callkit)
- [TelephonyMessagingKit](https://developer.apple.com/documentation/telephonymessagingkit)
- [Apple Human Interface Guidelines](https://developer.apple.com/design/human-interface-guidelines)

## Default Calling and Messaging on iPhone

On iOS 18.2 or later, open **Settings → Apps → Default Apps** and choose EasyCall under **Calling** and **Messaging**. A `tel:` link calls via the paired Android when available. If Android is unpaired or the connection does not become ready, **Use iPhone Phone** places the displayed number using the iPhone's line. An `im:` link with a phone number opens **New Message** with the recipient filled in. Tap **Send** to send SMS via the paired Android. SMS addressed to the iPhone's own line continues to use its carrier messaging app.

Calls started via a system phone link or directly by CallKit from Phone Recents use the iPhone's CallKit interface. iOS controls whether it shows the call full screen or in the system call indicator. The app still shows any permissions or audio handoff prompts needed before the call starts.

The Release target uses `EzcallDefaultCalling.entitlements` for both roles. When testing a signed Debug build, set `EZCALL_CALLING_APP_ENTITLEMENTS=EzcallDefaultCalling.entitlements`. Verify that the final app signature carries both default-app entitlements and that the app and widget retain their shared App Group. See Apple's [calling setup](https://developer.apple.com/documentation/callkit/preparing-your-app-to-be-the-default-calling-app) and [messaging setup](https://developer.apple.com/documentation/messages/preparing-your-app-to-be-the-default-messaging-app).
