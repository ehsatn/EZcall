# ezcall Sender for Android

To receive on a second Android phone, install [ezcall Receiver](receiver/README.md).

The basic Sender runs on Android 8 or later. The phone must support advertising as a Bluetooth LE peripheral. A SIM and telephony support are needed for cellular calls and SMS. Relayed SIM call audio requires Android 13 or later and compatible hardware.

Open **Settings → Check for app updates** in Sender or Receiver to check the public EZcall GitHub Releases. After you confirm the download, the app verifies GitHub's SHA-256 digest, the package and build version, the installed app's signing certificate, and Android/device compatibility. You confirm the update again in the Android installer. If Android asks for permission, allow installs from this app in Android settings, then return to continue the selected update.

Sender 0.1.9 uses the new application ID `app.ezcall.android`. Android installs it separately from Sender 0.1.8. Set up sharing and pair the receiver with the new Sender, then repeat Wireless debugging pairing if using call audio. The receiver’s **Forget sending phone** action clears its local synced history.

Open this directory in Android Studio with Android SDK 36 and JDK 21. The checked-in Gradle wrapper can also build and check the app from PowerShell.

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

For the second command, install [Android SDK Platform Tools](https://developer.android.com/tools/releases/platform-tools), enable USB debugging on the test phone, and approve that computer from the phone.

After **Test connection**, collect the `EzcallPong` log and Bluetooth controller metadata from each phone with Python 3 and ADB. Run this from the repository root and substitute the serial shown by `adb devices`.

```powershell
python tests/ble_connection_log.py --serial SERIAL > connection.log
```

The collector includes the vendor firmware property or Qualcomm's reported initialization version fields when available. For HCI and LMP version fields, append `--hci-capture bugreport.zip` or pass an Android H4 `btsnoop_hci.log` from the same phone. Enable Bluetooth HCI snoop in Developer options and restart Bluetooth before capturing the bug report so it includes controller initialization. The collector reads the capture locally and prints only the local controller's version response. HCI and LMP subversions are vendor-specific and may lack a public mapping to a firmware build or part number. [Android Bluetooth debugging](https://source.android.com/docs/core/connect/bluetooth/verifying_debugging)

On a dedicated test emulator running Android 12 or later, run `./gradlew :app:connectedDebugAndroidTest :receiver:connectedDebugAndroidTest`. The update UI tests use synthetic releases. The Receiver JVM suite replays the shared [Wire scenario](../tests/protocol-scenario.json) with test contacts, a simulated call and a synthetic SMS.

The **Android CI** workflow builds unsigned release APKs on manual runs. Enable the optional `provenance` input on the default branch to attest the exact unsigned files. Use `gh attestation verify <apk> --repo ehsatn/EZcall` with an APK from that run. Signing an APK changes which file the attestation covers.

### Standalone APKs

1. Run `./gradlew :app:assembleRelease :receiver:assembleRelease` for the general ARM APKs (ARMv7 and ARM64). Copy both APKs from each module’s `build/outputs/apk/release/` directory before the next command overwrites them.
2. Run `./gradlew :app:assembleRelease :receiver:assembleRelease -PsenderAbi=arm64 -PreceiverAbi=arm64` for the smaller ARM64-only APKs. Keep these files separately with an `-arm64` suffix.

CI retains both variants of each app. For an explicitly requested universal APK including x86 and x86_64, set the corresponding property to `universal`. Debug builds retain emulator support. The Receiver Play bundle uses its own unrestricted build type.

1. On first launch, choose **Start setup guide** or **Skip setup**. To pair, grant Nearby devices access if Android asks, turn on Bluetooth and show the QR code. A saved pairing skips this step in the guide. After pairing, choose what to share and grant the requested permissions. You can finish call audio setup and test both modes with a third phone later. Reopen the guide from **Settings → Setup guide**.
2. Scan the two-minute QR in ezcall on iPhone or ezcall Receiver on Android. On iPhone, open **Settings** with the gear in **Recents** and tap **Test Connection**. On Android Receiver, open **Settings** and tap **Test connection**.
3. Use **Connection**, **Sharing** and **Audio** to check the relay and enabled features. The relay reconnects automatically after pairing.
4. Open **Connection → Add receiving device** to pair another phone, up to eight saved pairings. Tap a saved device to disconnect it or forget it. Audio and sharing settings are kept.
5. Open **Settings** from the top bar to change the app language, set up call audio, allow notifications or allow the relay to keep running with the screen off.

| Situation | Expected Android behavior |
| --- | --- |
| Switch apps, close ezcall from Recents, or lock the screen | The foreground relay stays active while Android allows it. |
| The receiving phone goes out of range or the Bluetooth link drops | Android advertises again. The receiving phone reconnects and authenticates when it can reach Android. If the handshake times out, Android opens a fresh GATT server. |
| Android Bluetooth is turned off and back on | The relay waits with no live link and resumes advertising when Bluetooth returns. |
| Reboot or update Android's ezcall app | The paired relay can restart when Android delivers the boot or update event and Nearby devices permission remains granted. |
| Force Stop in Android Settings | Reopen ezcall to restart the relay after a system Force Stop. |

During device testing, run **Test connection** on the receiving phone after each recovery, then check call alerts and SMS and contact sync. Test screen lock, Recents and reboot separately. [Android foreground services](https://developer.android.com/develop/connectivity/bluetooth/ble/background) · [Android Force Stop behavior](https://developer.android.com/about/versions/15/behavior-changes-all#enhanced-stop-states)

### Sync SMS read status

When **Text messages** is shared, Sender advertises `sms_read_write` only while it can update the Android SMS provider. If EZcall is not the default SMS app, open **Sharing → Sync SMS read status**, then allow EZcall through Wireless debugging or Shizuku to grant the helper **WRITE_SMS** AppOp. The current messaging app stays the default. When enabled, reading a message on the receiver marks it read on the Sender and refreshes unread state on incremental sync. Turning the toggle off blocks read changes immediately. Updated receivers discard queued changes on the next capability exchange, even after an offline off/on cycle. Older receivers must reconnect while the switch is off to clear their queue. The Android write grant is shared with SMS deletion and remains in place. Each feature has its own switch.

### Diagnose a missing SMS

Capture `adb logcat -v threadtime -s EzcallSms:D` on the Sender and, for an Android Receiver, on the receiving phone. On iPhone, use Console and filter for subsystem `app.xcall.relay` and category `Relay`. Request one real OTP and send an ordinary SMS as a control. Note the times and check whether each message appeared in the Sender's default messaging app. The EZcall logs record permission, broadcast, provider page, relay queue, save and notification events. They contain no message text, OTP values or sender addresses. A queued packet or accepted notification is a local result. Check the paired phone to confirm receipt and presentation.

Android may reserve the live broadcast for the app targeted by an SMS Retriever hash and delay access to the SMS provider for other apps. Provider sync rechecks recent inbox rows that fit in a page without moving the saved cursor backwards. Connected watchers receive a recheck request every 30 minutes while SMS provider access is available. iPhone processes these requests when it can run its sync routine, including when the app is open. Receivers post a notification for newly synced unread messages received within the last three minutes after initial import. [Android SMS broadcast rules](https://developer.android.com/reference/android/provider/Telephony.Sms.Intents#SMS_RECEIVED_ACTION) · [Android SMS provider access](https://developer.android.com/reference/android/provider/Telephony.Sms)

Xiaomi, Redmi and POCO phones also restrict background apps through their own Autostart and battery saver settings. With those left at their defaults, a Xiaomi 12 Lite stopped relaying calls to the receiving phone while its screen was off. On these phones, **Settings → Allow relay with screen off** also opens Autostart, to turn ezcall on, and ezcall's battery saver, to choose **No restrictions**.

To check Doze on a test phone, leave both phones locked and use `adb shell dumpsys deviceidle force-idle`. Ring the Android SIM and check for the call on the receiving phone. Run `adb shell dumpsys deviceidle unforce` afterward. [Doze testing](https://developer.android.com/training/monitoring-device-state/doze-standby#testing_doze)

Once the receiving phone is connected, open **Audio**, tap **Start test**, and choose **Simulated audio test**. Answer on the receiving phone, wait for the test tones, then speak. The tones test sender-to-receiver playback even with the receiver microphone off. The echo tests microphone capture and the return path. The test uses no SIM call. With Android Receiver, it ends after all checks pass or after 45 seconds of active testing.

The sender’s **Test report** shows the outgoing test tone and the microphone audio it receives. Android Receiver shows its microphone and incoming audio. Speak after the tones. The apps report the test result automatically after Android plays the tone and returned microphone signal. For device diagnostics, capture logs on both phones with the `EzcallTestCall` Logcat tag and match the test IDs. Each phone uses its own elapsed-time clock. `ECHO_PLAYED` means the Receiver’s Android playback position advanced past non-silent returned microphone audio. Physical audibility depends on the output device and volume.

### Device profile and connection journal

Sender keeps a journal of connection and call audio events on the phone: relay starts and unclean restarts, Bluetooth links authenticated, dropped or timed out, Bluetooth server restarts, and call audio offers, active routes, failures, route switches and uplink checks. Each event has a fixed code and a short developer-written detail. Sender keeps the latest 400 events and includes only counts and recent event codes when the user sends a report.

**Connection → Send connection report** on Sender collects the recent test results from connected, updated Receivers and sends them together with Sender diagnostics to the EZcall server. Keep Receiver connected to include both observations. After a drop, reconnect Receiver before sending. The first upload starts after the user accepts the notice. The report contains technical connection and audio evidence and no call recording. The server keeps reports for 30 days.

On a test device or a cloud test lab with ADB, print the local diagnostic profile and journal as JSON without a call or a paired receiver:

```powershell
adb shell am broadcast -a app.ezcall.android.PROBE -n app.ezcall.android/.ProbeReceiver
```

The output is in `data=` and in Logcat under `EzcallProbe`. The receiver requires the `DUMP` permission, which only ADB's shell user and the system hold. Firmware audio support appears once the call audio component is running, for example after USB setup.

Wireless debugging, USB and shell-mode Shizuku launch the same helper. Pairing alone does not prove that the firmware exposes a two-way SIM path. Check the helper identity and audio permissions, then compare the attempt's telephony RX and TX flags with the current snapshot. Bridge 56 records structured setup, mute, isolation and playback evidence in authorized reports. See the [report schema and compatibility notes](../services/push/README.md#connection-reports).

Sender firmware exceptions live in [SenderFirmware.kt](app/src/main/java/app/ezcall/android/SenderFirmware.kt). Each exception applies to an exact model and Android build. Other builds use runtime capability checks and the phone's own test results. Confirm both directions on a real call before promoting a guided audio workaround to regular calls. For route selection, a guided trial uses the requested mode even when the phone has a saved calibration. Regular calls apply a Normal-only setting or firmware rule before consulting the saved calibration.

### Compare Bluetooth audio packet sizes

Run both simulated audio tests under **Audio → Start test** with the same paired devices and position. The 20 ms choice sends one Opus frame per notification. The 40 ms choice sends two frames per notification when the receiver and negotiated payload support them. Both use the same test cue and encoder limit. The microphone always sends 20 ms packets.

Compare the Sender and Receiver reports. Queue P95 and maximum use the transmitting device's clock and cover packet readiness to local GATT submission. In 40 ms mode the Sender also reports the separate wait to assemble two frames for the cue. Sequence gaps count missing packets between authenticated packets. They can include transmitter queue drops and exclude unobserved edges, so compare those separately from local write results. The reports contain no recording of the conversation.

## Link EZcall Desktop over Wi-Fi

Sender can link to the EZcall Desktop prototype on the same private Wi-Fi network or hotspot. Open **Settings → Link desktop**, or **Link desktop** from the Connection tab.

- Keep the desktop pairing card open. Sender listens on UDP port `8765` for the desktop discovery beacon and shows discovered desktops. Discovery beacons are **unauthenticated**: any LAN host can spoof or replay them, so treat discovered names as untrusted; Sender sanitizes Unicode format/bidi controls and unpaired surrogates, rate-limits beacons, coalesces UI updates, closes partially created and active sockets, reports discovery unavailable on bind/setup/unexpected receive errors, and clears discovery state so it can be restarted; stopping also closes the socket and clears the worker thread. If the beacon is blocked, choose **Enter desktop address manually** and enter the desktop’s private IPv4 address and port (`IP:port`); Sender requests the public session nonce with `0x10` over the connection. Public, loopback and non-IPv4 endpoints are rejected. Manual entry and discovered selection are separate; editing/clearing the manual field preserves the selected discovered desktop.
- With the 6-digit code shown on the desktop, tap **Pair with code**. The code is verified with SPAKE2 and is never sent over the network. The desktop enforces the real five-attempt lockout and window expiry. Sender also keeps a process-memory client-side UX attempt budget per desktop endpoint across nonce rotation and Activity rotation/recreation; it does not treat nonce changes, a new desktop code/window, or screen recreation as a reset. The local budget is reset for an endpoint after a successful pairing, cleared by **Forget desktop** once record removal is confirmed, and lost on app process restart; it is not a substitute for desktop enforcement. Connect/read/write operations are deadline-bounded (a write watchdog closes the socket only if a write is still incomplete at the deadline, never after a completed write), the pairing Cancel button or Back cancels and closes the in-flight socket, and Activity rotations retain the operation/result/limiter/session so a completed pairing is not lost. Starting a pairing is blocked while a link test or Forget desktop is busy, and a stale ping callback cannot leave the link test stuck busy.
- To use the QR code, tap **Scan QR code** (allow camera access when asked), **Choose image**, or paste the `xcall:v1:…` payload into the QR field and tap **Pair with QR**. The camera is optional and the Sender manifest declares it as not required. The scanner is non-exported, sets `FLAG_SECURE`, catches analyzer/decode failures, accepts only one result, and uses a localized back description. Only QR codes from the current desktop pairing card work.
- After both sides verify the secure link, the paired desktop card appears and **Test link** sends an encrypted ping/pong over the open channel. **Forget desktop** closes the channel off the main thread and removes the saved record; if record removal fails, Sender keeps the record and reports failure; if record removal succeeds but encryption-key deletion fails, Sender clears the paired card and attempt budget and reports key cleanup failure separately instead of silently claiming success. Ping and close never hold a lock across socket I/O or block the main thread.
- The desktop record (name, endpoint, peer label, timestamp and a 32-byte PSK encrypted by Android Keystore AES-GCM in private preferences with canonical `version/name/endpoint/peer/pairedAt` AAD) is persisted for future updates. Tampering with any AAD-bound field or the ciphertext fails authentication. On load, malformed, tampered or undecryptable records are ignored and preference removal is attempted; if removal is not confirmed, `load` still returns no record and the stale preference remains until overwritten or cleared. Decryption failure resets/recreates the alias and retries once. On save, only a known Keystore key invalidation deletes/recreates the alias and retries once; other encryption failures, a failed retry or failed preference write leave the previous preference document in place, and non-invalidation failures leave the old alias intact. SharedPreferences are acquired lazily on first store use, and Store/Keystore work runs on a background executor. If saving the record fails, the live session stays in memory with a session-only notice instead of being discarded. Automatic reconnect with a stored key is not available yet because the desktop prototype only accepts a fresh pairing window; the screen says so, and a new pairing code on the desktop is required for a new live session. Secrets are never logged, though in-memory session keys/`SecretKeySpec`, SPAKE2 password scalars/state and AES-GCM buffers cannot be reliably zeroized by the JVM or the SPAKE2 library; the PSK/secret buffers are wiped on failure/discard paths as a best effort only, not a guarantee.
- Verification scope: desktop pairing currently has JVM unit tests and fixed golden vectors/scripted loopback responders derived from the desktop protocol, but it has **not** been verified on a physical device against the real desktop app. Device camera/QR scanning, real LAN discovery/firewall behavior, Wi-Fi/hotspot switching and multi-device interop remain pending manual testing. Loopback tests do not prove real-device behavior.
- This first desktop link carries pairing and the authenticated ping channel only; calls, messages, recordings and audio are not yet supported over the desktop connection. Short-code SPAKE2 uses prototype Ed25519 arithmetic and is not side-channel hardened.

## Wireless debugging

1. Connect Android to Wi-Fi and enable Developer options. In ezcall, open **Settings** and tap **Pair with Wireless debugging** and allow notifications if prompted.
2. In Developer options, open **Wireless debugging**, enable it, then select **Pair device with pairing code**. Leave the code window open.
3. Open the notification shade and tap **Enter code** on the ezcall notification. Enter the six digits. If discovery fails, enter the digits followed by a colon and the port shown in the same Android dialog, for example `123456:37811`.
4. Android lists **ezcall** under **Paired devices** after a new pairing. An existing authorization may still appear as **Xcall**. Remove that entry in Wireless debugging to revoke the authorization.

The app pairs with the Android debugger on the same phone using a key in Android Keystore. Call alerts, messages, and contacts use the existing Bluetooth connection with the receiving phone.

If automatic discovery fails, enter the **connection port** from the main Wireless debugging screen in **Settings → Call audio → Enter connection port**. Sender verifies the endpoint before saving it and tries discovery again if the saved port stops working.

## USB debugging

On the Sender phone, enable **USB debugging** in Developer options and approve your computer when you connect the USB cable. Open **Settings → Call audio → Set up with USB** and keep the dialog open. Run the command it shows using Android Platform-Tools. If more than one USB device is attached, run `adb devices` and replace `-d` with `-s SERIAL` for the Sender. When the app reports the audio status, you can unplug the cable. Repeat USB setup if the audio component stops or the phone restarts.

## Direct root

On an Android 13 or later Sender with `su` available to the app, open **Settings → Call audio → Audio setup methods** and approve ezcall in the root manager. The first setup offers direct root automatically. If permission is denied or call audio cannot start, use Shizuku, Wireless debugging, or USB from the same screen.

## Shizuku

1. Install and start [Shizuku](https://shizuku.rikka.app/guide/setup/) 13 or later on the Sender phone using root, USB or Wireless debugging.
2. In ezcall Sender, open **Settings → Call audio → Audio setup methods → Set up with Shizuku** and allow ezcall in the Shizuku permission prompt.
3. After a phone restart, start Shizuku again. In ezcall, use **Restart with Shizuku** if call audio is stopped.

Shizuku starts the same local call audio component as the USB and Wireless debugging methods. Receiver pairing continues over Bluetooth.

On Xiaomi, Redmi and POCO, check the Shizuku status on the setup screen. If the permission dialog does not appear, use **No Shizuku permission prompt?** to open Shizuku and check Authorized applications. On a compatible Sender, shell-mode Shizuku may still lack audio routing permissions. Review the separate USB debugging security setting only for trusted debugging devices. Receiver has its own Autostart and battery shortcuts in **Settings → Troubleshooting**.

### Recovery checks after an update

Restart the audio helper before testing the new playback recovery. The loopback protocol remains compatible with an already running helper. Test normal and muted calls, a lost audio activation acknowledgement, a short write stall and a persistent stall. Verify that only the same active session can repeat an acknowledgement, mute and handset isolation persist, and stale speech is discarded. Test calibration and DTMF separately. Check a Bluetooth off/on cycle and a screen-off reconnect with a paired Android Receiver. Repeat on a previously working device and a Xiaomi-family device.

## Call audio

On a dual-SIM Sender, use **Sharing → Default SIM** to select EasyCall's preferred line for outgoing calls and SMS. Leave it on **Android default** to use the system defaults. The receiver can pick a different available line for an individual call or SMS.

1. Enable **Call alerts**, then **Call control** to answer and place calls from the receiving phone. Android asks for the phone and answer-calls permissions. With another **Phone** app, Android 9 and later can end an unambiguous foreground SIM call remotely when Telecom allows it. Android 9 through 11 require a single active SIM subscription for this check. Use the Sender to end emergency calls or if EZcall cannot verify the foreground call. Set ezcall as the **Phone** app to control a specific call when multiple calls are present. On Android 8 through 12L, use the sending phone for call audio. Android versions below 11 use the system-selected SIM for calls. Two-way relayed SIM audio requires Android 13 or later and support from the sending phone's audio hardware. Shizuku and the other setup methods use the same audio route.
2. In **Settings → Call audio**, choose direct root, Shizuku, USB, or Wireless debugging. ezcall starts a local audio component and reports what this phone allows.
3. **Two-way audio ready** means the receiver can take over both directions. **Audio stays on this phone** means the sender can still relay call controls while the conversation stays on the sender.
4. Answer or place a call on the receiving phone. Calls answered on Android keep their audio on Android.

On phones that support PSTN call audio access, ezcall streams audio when the receiver is ready. Android continues to manage the sender’s microphone and speaker throughout the call. The audio relay pauses or stops when the receiver pauses audio, Bluetooth drops, or the call ends. Use current builds on both phones.

For direct call audio, connect both phones to the same Wi-Fi network or join the Sender's hotspot from the Receiver. ezcall checks the local path when call audio starts and moves the encrypted audio there once it confirms both directions. Bluetooth continues to carry call controls and takes over the audio if Wi-Fi is unavailable or drops. The call audio stays on the local network and requires no internet access. On iPhone, allow **Local Network** when prompted. The simulated audio comparisons use Bluetooth.

The Sender rechecks telephony access in cellular call mode for up to 1.5 seconds. For an answered, relayed call with a missing TX port and unavailable interception, it waits one second and retries opening once within the existing call retry budget. Each direction opens at 48 kHz first. For supported format or initialization failures it also tries 16 and 8 kHz, keeping the transport at 48 kHz. A missing telephony route or denied access can still prevent relaying.

### Ordinary relayed calls

Engine 60 retains the ordinary-call checks introduced in engine 57. It checks capture and injection progress throughout the relay, including a three-second watchdog for blocked writes. After at least 200 ms of voiced receiver audio, it tries one short uplink envelope comparison per route activation. A match provides evidence on the Sender. Silence, mute, an unavailable monitor or a missing match cannot establish failure. Ordinary calls never insert test tones. A confirmed Android route failure can switch Automatic to the other SIM mode once. A manual selection stays fixed.

On versioned audio sessions the Sender requests `audio_health` in the ordinary offer. Updated Receivers send a three-second report with the call ID, session, ready ID, window number and three flags for authenticated downlink reception, microphone activity and rendered speech. Two consecutive reports with missing downlink packets or active uplink transmission without decoded frames trigger media recovery, at most twice per call. Hybrid can move from Wi-Fi to Bluetooth. These failures do not mark the SIM mode as bad. Only current-session playback and a matching uplink qualify an automatic route for learning. Older Receivers still benefit from Sender checks. They cannot confirm playback. Human listening is still needed to verify physical output and remote audibility.

Without a comparison profile, Android 13 uses Normal mode and retains the previous microphone state. It can transmit nearby speech. Android 14 and later require microphone and voice-call playback mute by default. A minimum volume index alone cannot verify silence.

On Android 14 and later, guided calibration can also try up to three Normal variants with full handset mute. RX uses a downlink-only recorder pinned to the telephony input. TX requests a speech track on the telephony output. If the device rejects that preference, only silence is sent until the actual output matches the required port. RX + TX uses both. An unchanged direction uses the system call API. The standard test tries these after the system candidates fail. Compare all includes them before reduced-volume trials on the same connection. The app does not try an unverified port variant on an ordinary call.

The helper checks its audio permissions and requires a unique telephony port for each independent endpoint. With system interception available, the system direction does not need a publicly listed port. All three variants require a confirmed telephony output. Android 16 and later reject mirrored playback even in the system modes. The helper prioritizes advertised rates among 16, 48 and 8 kHz. A failed input check discards the frame and permits one reselection per activation. If mono formats fail on a dedicated RX, the helper tries stereo VOICE_DOWNLINK and converts to mono before resampling. The capture clock counts sample frames, including for stereo.

Compare all also saves the lowest-loss verified alternative with full mute and both direct paths absent. A route failure can try this alternative once within the existing retry budget before falling back to the system API or changing automatic mode. A locked mode rejects an alternative in another mode. Recalibration replaces or clears the backup. The saved variant is scoped to the same Android build, Receiver, mode and transport. On an active uplink, one near-silent frame per poll may be trimmed when the queue exceeds the transport reserve and the head is at least one reserve old. Startup buffering stays unchanged. Reports include `rx_channels` (1 or 2) and use `sim_path` values `system`, `rx`, `tx` and `both`. Update the push report validator before rollout.

### Pezhvak audio test

The Sender audio page and setup guide offer a single guided test. Start it, call the SIM from a third phone, and answer on the paired Receiver. Ask the caller to repeat each digit in Persian. Enter what you hear on the Receiver call keypad. The Sender verifies playback, the spoken reply and the keypad answer before saving a route. On success both sides hear a closing message. The user controls hangup.

The Sender bundles an offline Persian Vosk model specialized for digits. It keeps the original acoustic model and speaker adaptation weights. The full language graph is replaced with the symbols used by the runtime grammar. For asset maintenance, run `python tools/pack_guided_audio.py <masters>` from `android` with the original `vosk-model-small-fa-0.42.zip` and the five uncompressed `benji_*.pcm` voice files. Rebuild only from original recordings. The bundled libopus decoder removes pre-skip before using the exact 20 ms clip boundaries.

### Digital test protocol for the lab

The digital probe is retained for compatibility with the dedicated responder. It is not a consumer test option. Current Receiver builds honor the optional `audio_digital` flag while retaining the authenticated playback callback.

The test compares up to five fully muted methods on the first selected connection, with an eight-second active window per method and a 60-second comparison deadline. One pilot goes to the Receiver. Its playback callback and at least 25 decoded return frames establish media flow. Another random pattern goes into SIM injection. A match on the [Android uplink monitor](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_UPLINK) provides internal evidence. Some phones cannot expose this tap. Internal results display the best candidate without replacing saved calibration or backups. The call stays under user control unless automatic hangup was explicitly selected.

For remote verification, connect the [test responder](../services/audio-test/README.md) to a dedicated test line calling the Sender. A transformed response on SIM capture, Receiver playback and return traffic qualify a candidate for storage. An ordinary echo cannot qualify. Actual microphone quality, speaker audibility and speech intelligibility still need a separate check.

### Legacy speakerphone protocol

The legacy speakerphone test is available only in the underlying calibration engine. The guided test does not require placing phones next to each other or enabling speakerphone.

The Sender compares up to five full-mute routes on each eligible connection. Each active attempt lasts at most 15 seconds. The helper replaces outgoing sound in both directions with silence or separate random nine-note patterns. The first pattern travels from Receiver playback through the third phone microphone to SIM capture. The other travels from SIM injection through the third phone speaker to the authenticated Receiver microphone stream. Each can repeat once. The helper requires at least eight matching notes per direction within one activation. A stale response, speech activity or a single successful direction cannot select a route. Ordinary CoC codec negotiation applies, including libopus downlink where available. The Receiver needs no new protocol or speech prompts.

Only a verified comparison can replace a saved route. A failed check is inconclusive, since room noise, echo cancellation, volume and placement affect the result. On success the relay stops instead of opening a live feedback loop while both speakerphones are together. Use a separate ordinary call to check speech quality, isolation and delay. The guided speech test remains available.

### Legacy comparison protocol

The internal comparison engine supports the following methods on a real incoming call. Use a private room and get consent. Reduced playback can be audible nearby, and reduced microphone gain can still transmit local sound, including during future relayed calls if the method wins.

- Normal with microphone and call playback muted.
- Redirect with both muted where supported.
- Normal with both muted and a verified telephony port for RX, TX or both, where available. Each combination is a separate attempt.
- Normal with a muted microphone and the lowest nonzero call volume.
- Normal with the same low volume and at least 60 dB of microphone gain reduction. This requires an identifiable physical mic feeding telephony directly, an independent gain control and successful readback. Unsupported controls, mixed routes and pre-existing microphone mute exclude this method.

Follow the Receiver prompts for each attempt. The test compares supported methods on the first connection with a verified result. If none pass it tries another available connection. Each active attempt has up to 35 seconds. Among verified two-way candidates, prefer removal of both direct device patches (telephony RX to a physical output and physical input to telephony TX). Check before opening the uplink monitor and again when speech matches. Both readings must expose the RX capture and TX injection mixes without either direct patch. Unknown or changing graphs earn no preference. This cannot prove physical silence. Within the same isolation priority, full mute wins over reduced playback, then reduced microphone gain. Within the same priority, fewer rejected downlink submissions as a proportion of all submissions win. Ties keep the earlier method. The winning mode, method and connection are saved locally for this Receiver and Android build. Manual choices still take precedence. Reduced methods only apply on the matching route.

Taking the call on the Sender cancels testing and pending relay retries. The component releases its redirect and restores microphone gain, mute and call volume changes it owns. A temporary transport interruption while the Receiver still owns a call keeps handset protection active. To switch back deliberately use **Use audio on this phone**. Check physical audibility and restoration on the actual handset.

In Automatic mode, a failed SIM route can trigger one switch between Normal and Redirect where supported. The Sender detects stale capture, blocked writes and a previously advancing playback counter that has stopped for two seconds. Quiet speech alone cannot trigger a switch. Manual mode choices stay fixed.

For local diagnosis, save the connection report as JSON. Under `audio_attempts`, check `stage`, `handset_method`, `rx_hz`, `tx_hz`, `playback`, `mute_requested`, `microphone_muted`, `voiced_ms` and `written_receiver_bytes`. The two rates, handset method and playback state are local-only fields. A successful write means Android accepted data. Verify audibility with the third phone.

Enable **Floating call button** in the sender’s **Settings → Call audio** and allow ezcall to display over other apps. Tap **Use audio on this phone** while the call is ringing or using the receiver. The receiver closes its call screen and the SIM call continues on Android. The same action is available in the sender’s relay notification.

If you use Wireless debugging, after Android restarts, connect the sender to Wi-Fi, turn on **Developer options → Wireless debugging**, then return to ezcall and tap **Restart call audio**. You can close the settings screen. Only the initial pairing needs the code window. If discovery fails, tap **Enter connection port** and enter the port shown under **IP address and port** on the main Wireless debugging screen. ezcall also tries to restart the component when the relay starts and when a call needs audio, if Wireless debugging is on. Remove ezcall under **Paired devices** in Wireless debugging to stop future restarts.

Test pairing, reconnecting after a reboot and call control on an Android 11 Sender. Run the test call on Android 12, 12L, 13, 14, 15, 16 and 17 with each phone in the sender and receiver roles. Repeat with the receiver locked and with its microphone permission granted and denied. For real SIM audio, the sender requires Android 13 or later and device support for PSTN call audio access. On supported phones, place a call from the receiver and answer an incoming call there. Verify the caller and receiver can hear each other and that the sender's normal call audio stays available. Receive a multipart SMS on the sender during the call and check that it appears on the receiver without a gap in relayed speech. During a relayed call, stop Bluetooth and verify the SIM call continues on the sender. The component log is `/data/local/tmp/ezcall_audio.log` and is readable with `adb shell cat`.

The installer and system control hard-restricted SMS and call-log permissions. For Play distribution, complete the sensitive-permission review for the cross-device synchronization use case. The app supports calls and contacts according to the individual grants available on the device. [Android permission reference](https://developer.android.com/reference/android/Manifest.permission) · [Google Play permission policy](https://support.google.com/googleplay/android-developer/answer/10208820)

To enable the optional **Donate** link, set `support_url` in `app/src/main/res/values/strings.xml` to your HTTPS support page and rebuild. The Bluetooth relay works offline.
