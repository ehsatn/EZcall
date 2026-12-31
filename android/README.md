# ezcall Sender for Android

To receive on a second Android phone, install [ezcall Receiver](receiver/README.md).

The basic Sender runs on Android 8 or later. The phone must support advertising as a Bluetooth LE peripheral. A SIM and telephony support are needed for cellular calls and SMS. Relayed SIM call audio normally requires Android 13 or later and compatible hardware. Experimental exceptions include the [Android 11–12 call recorder](#android-1112-call-recorder), [rooted Android 12 and 12L](#direct-root) and the [rooted Hanofer 5300 4G](#hanofer-5300-4g).

## Photos and files

Open **Sharing tools** on both paired devices on the same local Wi-Fi. Select a photo or file, approve it on the destination and keep both pages open. After verification, choose Save. Updated apps support one file up to 256 MiB at a time. After a short Wi-Fi interruption the Sender retries from the last confirmed 2 MiB block. Leaving the page, closing the app or exhausting retries needs a new offer. Older apps use the original 8 MiB single-transfer mode.

## Share the sender VPN

1. Pair the phones. In Sender → Sharing, enable **Share this phone’s VPN**. If several phones are paired, choose one. The choice survives service restarts and reboots. Switching it off or forgetting that pairing revokes it. Pausing the pairing stops access until it resumes.
2. Connect a VPN on Sender that includes EasyCall, supplies a default IPv4 route and permits local Wi-Fi access. Start a password-protected hotspot and join it on the receiver. Hotspot control and VPN access have separate permissions.
3. Disable any old manual Wi-Fi proxy. In Android Receiver settings or iPhone Phone Tools, choose **Connect to Sender VPN**. Review the disclosure and approve the system VPN prompt. This can replace an existing VPN on the receiver. The sender's VPN credentials stay on the sender.
4. To end the session, stop the VPN on the receiver. The sender's permission remains enabled. If the pairing, sender VPN or local network is lost, the receiver keeps its tunnel routes while the VPN service runs. Pezhvak requests up to three fresh offers when the paired sender and its VPN are available and no call is busy. It retries on restored Wi-Fi or when you run **Check and fix**. Stop the tunnel to restore ordinary connectivity. On iPhone, bring EasyCall to the foreground if iOS suspended it.

This device-wide tunnel handles public TCP and UDP traffic. Android Receiver excludes EasyCall itself to preserve the control and call paths. OS routing exceptions and provider rules still apply. The tunnel forwards IPv6 only when the sender VPN has a default IPv6 route. DNS uses the VPN resolver, or 1.1.1.1 through the VPN if none is supplied. Traffic is encrypted to the paired sender, which can observe destinations. The data path is local and does not use EasyCall cloud servers. A stopped service cannot enforce a kill switch.

Older receivers that only request a manual HTTPS proxy retain the one-hour CONNECT session for public IPv4 port 443. Only apps using that proxy are covered. Remove the manual proxy after use. This fallback authorizes the local IP supplied by the paired phone, so use a trusted hotspot.

### Device checks

Compare the public IP in a browser and another app on both phones. Check DNS, UDP and IPv6 with the VPN active and verify the behavior after stopping the sender VPN, switching networks, unpairing and turning the sender switch off. Test the saved choice after a reboot and verify that a different paired phone cannot start a tunnel. Confirm calls and SMS still work during sharing.

## VPN for hotspot guests

On a rooted Samsung SCR01 running Android 11, install Sender and the matching ARM64 Stockland VPN Router 0.6.1 pilot on the modem. In the router, select a profile and use a password-protected hotspot. Turn off other Android VPNs on the modem. In Sender → Sharing, choose **VPN for all hotspot guests** and confirm. Grant root only to the router. No Bluetooth pairing, guest app, manual proxy or QR scan is needed for guests. The phone-to-modem QR is for importing a profile.

Restart the hotspot once after initial setup to apply the offload change. Verify the public IP and DNS from two independent guests, including after stopping the VPN endpoint. The router transparently handles IPv4 TCP and UDP on swlan0. It attempts to block forwarded IPv6 and direct fallback during recovery. The status shows the local routing service, not confirmed internet egress. Hardware offload and cleanup after root loss need physical verification. Stopping sharing can restore ordinary internet on the hotspot. If cleanup is incomplete, restore root and retry Stop in the router. The router only receives local start, stop and status requests from the authorized Sender signature. No profile is returned.

Sender only shows these controls when running on a Samsung SCR01 with Android 11. Phones keep the single paired VPN option even when connected to the modem over Wi-Fi.

## App updates

Open **Settings → Check for updates** in Sender or Receiver to check the public EZcall GitHub Releases. After you confirm the download, the app verifies GitHub's SHA-256 digest, the package and build version, the installed app's signing certificate, and Android/device compatibility. You confirm the update again in the Android installer. If Android asks for permission, allow installs from this app in Android settings, then return to continue the selected update.

Sender 0.1.9 uses the new application ID `app.ezcall.android`. Android installs it separately from Sender 0.1.8. Set up sharing and pair the receiver with the new Sender, then repeat Wireless debugging pairing if using call audio. The receiver’s **Forget sending phone** action clears its local synced history.

Open this directory in Android Studio with Android SDK 36, JDK 21, NDK 28.2.13676358 and Go 1.25.5 or later on PATH. Gradle builds the Sender VPN gateway for each selected ABI. Run `go test ./...` in `android/vpngateway` to exercise local TLS, forwarding, DNS and access policy. The checked-in Gradle wrapper can also build and check the app from PowerShell.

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
| Android Bluetooth is turned off and back on | The relay keeps authenticated Internet sessions and retries paired WebRTC links. Bluetooth discovery resumes when the radio returns. Initial pairing and legacy Bluetooth-only receivers still need Bluetooth. |
| Reboot or update Android's ezcall app | The paired relay can restart when Android delivers the boot or update event and Nearby devices permission remains granted. |
| Force Stop in Android Settings | Reopen ezcall to restart the relay after a system Force Stop. |

During device testing, run **Test connection** on the receiving phone after each recovery, then check call alerts and SMS and contact sync. Test screen lock, Recents and reboot separately. [Android foreground services](https://developer.android.com/develop/connectivity/bluetooth/ble/background) · [Android Force Stop behavior](https://developer.android.com/about/versions/15/behavior-changes-all#enhanced-stop-states)

### Sync SMS read status

When **Text messages** is shared, Sender advertises `sms_read_write` only while it can update the Android SMS provider. If EZcall is not the default SMS app, open **Sharing → Sync SMS read status**, then authorize **WRITE_SMS** through Direct root, Wireless debugging or Shizuku. Direct root is offered on devices with a supported su executable and requires local confirmation. Sender rechecks the write grant before enabling the switch. **Allow receivers to delete SMS** can request the same grant independently. The current messaging app stays the default. When enabled, reading a message on the receiver marks it read on the Sender and refreshes unread state on incremental sync. Turning the toggle off blocks read changes immediately. Updated receivers discard queued changes on the next capability exchange, even after an offline off/on cycle. Older receivers must reconnect while the switch is off to clear their queue. The Android write grant is shared with SMS deletion and remains in place. Each feature has its own switch.

### Deletions from the Android inbox

Sender tracks the provider row and digest of up to 5,000 SMS shared with compatible receivers. On a completed incremental sync, Sender rechecks missing rows twice, 2.5 seconds apart, without date or folder filters. Both queries must return a known visible control row. An empty inbox, revoked read permission, a provider error or more than 100 missing rows defers propagation. A deletion receipt applies to the matching row and digest. Older messages never indexed by this version must first be included in a sync. Allowing a receiver to delete messages from Android is a separate permission.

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

## Wireless debugging

1. Connect Android to Wi-Fi and enable Developer options. In ezcall, open **Settings** and tap **Pair with Wireless debugging** and allow notifications if prompted.
2. In Developer options, open **Wireless debugging**, enable it, then select **Pair device with pairing code**. Leave the code window open.
3. Open the notification shade and tap **Enter code** on the ezcall notification. Enter the six digits. If discovery fails, enter the digits followed by a colon and the port shown in the same Android dialog, for example `123456:37811`.
   If the notification fails, choose **Enter in app** and keep Settings beside ezcall in split screen. Use the pairing port shown with the six-digit code. The connection port belongs to the later audio setup step.
4. Android lists **ezcall** under **Paired devices** after a new pairing. An existing authorization may still appear as **Xcall**. Remove that entry in Wireless debugging to revoke the authorization.

The app pairs with the Android debugger on the same phone using a key in Android Keystore. Call alerts, messages, and contacts use the existing Bluetooth connection with the receiving phone.

If automatic discovery fails, enter the **connection port** from the main Wireless debugging screen in **Settings → Call audio → Enter connection port**. Sender verifies the endpoint before saving it and tries discovery again if the saved port stops working.

## USB debugging

On the Sender phone, enable **USB debugging** in Developer options and approve your computer when you connect the USB cable. Open **Settings → Call audio → Set up with USB** and keep the dialog open. Run the command it shows using Android Platform-Tools. If more than one USB device is attached, run `adb devices` and replace `-d` with `-s SERIAL` for the Sender. When the app reports the audio status, you can unplug the cable. Repeat USB setup if the audio component stops or the phone restarts.

## Android 11–12 call recorder

Open **Settings → Call audio → Audio setup methods**. Choose Wireless debugging, USB or Shizuku and explicitly enable call audio. If wireless pairing already exists, start it again from Call audio. Network setup alone leaves this off. Run Pezhvak with a consenting caller in private before using a normal call.

The experimental helper tries the system downlink recorder, then the mixed call recorder. It checks capture permissions, handset mute and the actual telephony input and output. It does not substitute the handset microphone or loudspeaker. Firmware can refuse either direction. A successful connection test or a port listing alone cannot verify speech. Check that each person hears the other and that the Sender stays silent. The local report includes `recorder_source`, `port_permission`, `capture_silenced`, `tx_matched` and audio levels when available. Root on Android 12 still selects the separate direct route.

## Direct root

On Galaxy A22 5G SM-A226B, Android 13 build A226BXXSBDZC3, restart call audio with Shizuku running as shell. Bridge 82 tries isolated capture with VOICE_DOWNLINK and VOICE_CALL in the local live test. With automatic mode enabled it can then request redirect and check the modem output again. Only save clear two-way audio with a silent Sender. Check the local a22_probe field and both route matches. Physical verification is pending.

On Galaxy A32 SM-A325F, Android 13 build A325FXXSCDYB2, select Direct root and run **Test live two-way audio** with a consenting caller. Bridge 85 tries isolated capture with VOICE_DOWNLINK and VOICE_CALL in the local live test. With automatic mode enabled it can then request redirect and check the modem output again. Only save clear two-way audio with a silent Sender. Check the local a32_probe field and both route matches. Physical verification is pending.

On Android 12 and 12L, **Direct root** is experimental. Use **Settings > Call audio > Audio setup methods > Direct root** and approve the request in your root manager. Run Pezhvak with a consenting caller in private. Check both directions before saving a method. The app requires one telephony input, one telephony output and verified handset mute. A root grant alone cannot make missing modem ports available. Network setup alone does not enable call audio.

Saved JSON reports start with the Sender model and a local timestamp. During testing, check the per-attempt port counts, actual input and output types, route matches, capture silencing and audio levels. Bluetooth frame failures include a direction and a coarse error category. These additional fields stay in the local file.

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

For direct call audio, ezcall prepares a private local connection automatically only when call audio needs it: with local call audio (Hybrid or Wi-Fi connection) enabled and a capable current Receiver linked, the Sender starts an Android local-only hotspot during an active, ringing or dialing call, or for a bounded incoming-call Wi-Fi preparation hold. It does not keep the hotspot running for an idle link. It sends fresh random credentials only over the authenticated encrypted Bluetooth control link. The Receiver joins it only while an active call needs it (or incoming-call preparation holds it) and releases the request afterwards so normal Wi-Fi returns. During a Bluetooth drop in a call, the Sender keeps an existing local hotspot for a short 20-second recovery grace, not for the whole call. ezcall checks the local path when call audio starts and moves the encrypted audio there once it confirms both directions. Bluetooth remains connected for controls and takes over audio if the local path is unavailable or drops. The local connection stays on the local network and requires no internet access. Recording-download hotspot coordination is deferred until the recording feature is available; this branch requests the hotspot only for call audio and incoming call Wi-Fi preparation. If automatic setup is unavailable, connect both phones to the same Wi-Fi network as a manual fallback; **Settings → Advanced → Local connection** shows the active transport, hotspot state, permission/Location action and a reconnect/restart control. On iPhone, allow **Local Network** when prompted. The simulated audio comparisons use Bluetooth.

### Automatic local connection

**Normal use:** First opt in to **Use a temporary Wi-Fi hotspot for calls** in the advanced audio settings. It is off by default, disabled on the SCR01 guest router and suppressed when a VPN receiver is configured. Enable call audio (and choose Hybrid or Wi-Fi under **Call audio → Call audio connection**) and pair a current Receiver. Before the first local connection, Android asks once for **Nearby Wi-Fi** permission on Android 13 and later, or for both precise and coarse location on Android 8–12 (Sender 8–12, Receiver 10–12). On Android 10–12 Location services must also be on; if they are off, the apps show a Location message and an Advanced Location-settings action instead of looping permission prompts or starting the hotspot. Allow the permission and Location service to let the Sender start a private, local-only hotspot automatically. There is no SSID or password to type: the Receiver receives the random credentials over the encrypted link, joins only for the active call or bounded incoming-call preparation, retries join failures with bounded backoff (1, 2, 4, 8, 16 seconds, then 60 seconds), and falls back to Bluetooth audio while waiting. Repeated link loss uses its own bounded 1/2/4/8/16/60-second loss ladder that is not reset by a brief reconnect; only repeated authentication failures rotate credentials, while timeouts report a generic failure. An unsupported or disabled hotspot is reported as terminal unavailable and is retried only on an environment change or manual retry, not every 60 seconds. Silent OEM stops are detected by checking the hotspot interface address, not only the reservation handle. On Android 8–9 the system generates the local-only hotspot credentials through the older Wi-Fi configuration callback; some systems may still reject local-only hotspots while Wi-Fi station mode is in use.

**Advanced and diagnosis:** Open **Settings → Advanced** on the Sender or **Settings → Phone Tools** on the Receiver. The local connection card shows the active transport (Bluetooth, local Wi-Fi or internet relay), hotspot/join state, retry count and automatic recovery state. It offers **Restart local connection** / **Reconnect local link**, a permission action when needed, and a Wi-Fi settings shortcut on the Receiver when manual fallback is needed. No screen shows or logs the hotspot password; credentials live only in memory and travel only inside authenticated encrypted frames. Enabling the separate **Internet** remote network control still uses its existing mobile-data hotspot path and temporarily suppresses the automatic local hotspot while that command is active.

**Device checks:** On two real phones test an incoming and outgoing call with screen off, verify the Receiver shows **Call audio over Wi-Fi** and the Sender Advanced page shows local Wi-Fi/hotspot active, then end the call and confirm the Receiver returns to its normal Wi-Fi network. With no call active, confirm the Sender does not keep a local-only hotspot running just because a Receiver is linked. Toggle Wi-Fi off/on on both phones during a call and confirm the Sender restarts the hotspot with a new revision and the Receiver rejoins without a storm; repeated link drops should show the 1/2/4/8/16/60-second loss ladder. Deny the Wi-Fi permission once and verify Bluetooth audio and a one-time prompt/Advanced action remain available. On Android 10–12 turn Location services off while permission is granted and confirm the app shows Location guidance instead of reporting a missing permission or looping; turn Location services back on and confirm recovery. Restart the relay or disable call audio and confirm the hotspot stops. During an incoming ringing call, toggle Wi-Fi off/on and confirm the Sender restarts the hotspot and the Receiver joins when the call starts. Test at least one Android 8–9 Sender, Android 10–12 Sender/Receiver and Android 13+ Sender/Receiver. Real-device behavior cannot be verified in the build environment: local-only hotspot availability varies by phone maker and system policy, Android 10–11 may show a system confirmation for app-scoped Wi-Fi requests, and the local-only hotspot has no internet gateway so mobile data remains responsible for internet traffic.

The Sender rechecks telephony access in cellular call mode for up to 1.5 seconds. For an answered, relayed call with a missing TX port and unavailable interception, it waits one second and retries opening once within the existing call retry budget. Each direction opens at 48 kHz first. For supported format or initialization failures it also tries 16 and 8 kHz, keeping the transport at 48 kHz. A missing telephony route or denied access can still prevent relaying.

### Ordinary relayed calls

Engine 60 retains the ordinary-call checks introduced in engine 57. It checks capture and injection progress throughout the relay, including a three-second watchdog for blocked writes. After at least 200 ms of voiced receiver audio, it tries one short uplink envelope comparison per route activation. A match provides evidence on the Sender. Silence, mute, an unavailable monitor or a missing match cannot establish failure. Ordinary calls never insert test tones. A confirmed Android route failure can switch Automatic to the other SIM mode once. A manual selection stays fixed.

On versioned audio sessions the Sender requests `audio_health` in the ordinary offer. Updated Receivers send a three-second report with the call ID, session, ready ID, window number and three flags for authenticated downlink reception, microphone activity and rendered speech. Two consecutive reports with missing downlink packets or active uplink transmission without decoded frames trigger media recovery, at most twice per call. Hybrid can move from Wi-Fi to Bluetooth. These failures do not mark the SIM mode as bad. Only current-session playback and a matching uplink qualify an automatic route for learning. Older Receivers still benefit from Sender checks. They cannot confirm playback. Human listening is still needed to verify physical output and remote audibility.

Without a saved profile, Android 13 normally uses Normal mode and retains the previous microphone state. It can transmit nearby speech. The Galaxy A71 DXB1 profile requires handset isolation. Android 14 and later normally require microphone and voice-call playback mute. A minimum volume index alone cannot verify silence.

On Nothing Phone (2a) A142 build 2612031127, Sender 0.1.107 defaults to Normal with system SIM endpoints and minimum call volume when no calibration is saved. The Sender microphone stays muted. People nearby may hear the call. Manual mode and saved calibration take priority. The successful live test did not identify a transport, so the existing connection selection stays in effect. Check ordinary calls and volume restoration on the device.

Starting with Sender 0.1.106, guided and supported live tests on Android 13+ try Normal at minimum volume after the first unsuccessful method on each connection. In live testing, use **Next method** to report inaudible speech when Android still sees a working route. The Sender verifies microphone mute and sets minimum volume before opening capture. People nearby may hear the call. A successful guided check or a live save can reuse that method on the same route. A dedicated minimum-volume test goes straight to that method. Open-microphone diagnostics remain separate.

Sender 0.1.123 test builds resume an already paired, enabled wireless audio setup when the user turns Wireless debugging back on while idle. Use a trusted network. After updating, check the call audio status before testing. With the other person's consent, use a private call and verify both directions, handset silence and restoration after hanging up. A54 A546EXXSPGZL1 uses bridge 81 with extra burst capacity. Moto Z (2) and OPPO CPH2339 can compare direct modem rates, A52 and A52s prioritize direct output, and HONOR RMO-NX1 can test isolated Android 13 outputs. A31 checks for a unique modem output when the public list is empty. The reported Note8 Android 14 build can run the Samsung Shizuku recorder trials. Firmware-specific trials require device confirmation.

Redmi Note 12S (2303CRA44A, OS2.0.215.0.VHZMIXM) uses helper 84. Without a saved preference or calibration, local calls default to Bluetooth CoC, Normal, system SIM ports and minimum call volume. The microphone stays muted but people nearby may hear the call. The optional uplink monitor waits at least 12 seconds on ordinary Normal LOW calls. Compare first_rx_voice_ms and first_tx_voice_ms in the local report with the first words each person hears after activation. These level thresholds cannot prove audibility. Verify startup, both directions and volume restoration on the phone.

On Android 14 and later, guided calibration can also try up to three Normal variants with full handset mute. RX uses a downlink-only recorder pinned to the telephony input. TX requests a speech track on the telephony output. If the device rejects that preference, only silence is sent until the actual output matches the required port. RX + TX uses both. An unchanged direction uses the system call API. The standard test tries these after the system candidates fail. Compare all includes them before reduced-volume trials on the same connection. The app does not try an unverified port variant on an ordinary call.

The helper checks its audio permissions and requires a unique telephony port for each independent endpoint. With system interception available, the system direction does not need a publicly listed port. All three variants require a confirmed telephony output. Android 16 and later reject mirrored playback even in the system modes. The helper prioritizes advertised rates among 16, 48 and 8 kHz. A failed input check discards the frame and permits one reselection per activation. If mono formats fail on a dedicated RX, the helper tries stereo VOICE_DOWNLINK and converts to mono before resampling. The capture clock counts sample frames, including for stereo.

Compare all also saves the lowest-loss verified alternative with full mute and both direct paths absent. A route failure can try this alternative once within the existing retry budget before falling back to the system API or changing automatic mode. A locked mode rejects an alternative in another mode. Recalibration replaces or clears the backup. The saved variant is scoped to the same Android build, Receiver, mode and transport. On an active uplink, one near-silent frame per poll may be trimmed when the queue exceeds the transport reserve and the head is at least one reserve old. Startup buffering stays unchanged. Reports include `rx_channels` (1 or 2) and use `sim_path` values `system`, `rx`, `tx` and `both`. Update the push report validator before rollout.

### Hanofer 5300 4G

The regular Sender includes experimental audio support for the tested API 27 ROM with build O11019/1721448493. It requires the exact model and firmware fingerprint, a 64-bit installation and explicit root setup. Other Android 8 devices keep their existing support limits. The primary output on this ROM can reach the caller. Stop playback and silence notifications before answering. The helper checks mixer controls before lowering gain and restores the previous levels when the session ends.

On the 5300 and Galaxy A17, verify an incoming call, mute and unmute on Receiver, two-way speech, ending the call from Receiver and mixer restoration after hangup or a dropped link. Check that the control connection also has an audio path. Run Pezhvak again after reconnecting if only control is available.

### Call recording

On the Sender, enable access for each paired device separately under **Recordings**. This defaults to off and covers names, numbers and all recordings. Revocation blocks further requests and closes the transfer server. Copies already downloaded remain on the receiving device. Forgetting the pairing removes its grant.

Sender can record a relayed call after the owner taps **Record call** while two-way call audio is active on the Sending phone. The recording screen and the Sender's **Recordings** tab show encrypted local recordings and let the owner play or delete them. No audio is uploaded to EZcall; recordings are kept in app-private encrypted storage and excluded from backups. A paired Receiver can open **Settings → Call recordings** to list the Sender's recordings and download a copy over the same private Wi-Fi/hotspot link; Bluetooth is only used for the metadata and control messages. Call recording consent is the phone owner's responsibility; check local law before recording a conversation.

Recordings are mixed from 20 ms call-audio frames without timestamps. The live call path performs no file I/O or storage waits, but it still performs bounded in-memory tap, copy and queue operations; if the low-priority recording worker falls behind or its bounded queue fills, the oldest queued frames are dropped, and the two directions are paired as the worker processes them. The saved duration is the encoded packet count times 20 ms rather than wall-clock time, so gaps can be missing or shifted and the file is not a sample-accurate call timeline. LAN downloads use a 50-second offer wait/accept idle window, a 50-second base plus 2 seconds per MiB capped at 15 minutes, a 30-second no-progress stall and 30-second read timeout, a 1.5-second connect timeout and a 5-second Sender proof read; the Receiver's overall deadline starts at `recording_fetch` so the offer wait shares the transfer budget and the no-progress window starts once the offer/import is active. The Receiver requires the exact declared plaintext length and clean EOF, rejecting trailing frames or bytes. The encrypted file format and chunk authentication rules are fixed (`EZREC1` chunks of up to 64 KiB, with only the final chunk allowed to be shorter); see the repository security and protocol notes for details.

### Pezhvak audio test

Open **Pezhvak · Health** under Sender **Connection**, in Android Receiver troubleshooting settings, or under **Settings → Android** on iPhone. Check the current connection, call controls, audio path, alerts and shared VPN independently. The VPN row shows tunnel state, including when traffic is blocked. An authenticated tunnel alone cannot prove that every destination is reachable. The receiver also shows its microphone permission.

Start **Check and fix** there or from the Sender audio page or setup guide. Select the intended Receiver if several are paired. The check runs without a call. It checks the paired session, call controls, SIM support, audio helper, media readiness and Receiver microphone permission. Disabled alerts and reported Android background restrictions appear separately.

The Sender can retry the connection, reconnect the existing audio helper and prepare the selected audio link. It can relaunch an authorized Shizuku helper or, for a local check, the selected and already paired wireless helper. A local check can recycle an idle hybrid Bluetooth link. If the audio subscription remains at the default MTU of 23 for 12 seconds without an alternate channel, the Sender can also retry once per receiver per service run. An active call, VPN session or pending transfer prevents this reset. A paused pairing or a missing grant requires user action. A ready result only means the phones can proceed to a call test.

For recovery tests, interrupt Bluetooth during an active call, restore it, check both directions of speech and end the call from Receiver. Repeat with hangup queued while disconnected. For VPN, interrupt Wi-Fi and the Sender VPN separately. Verify that a new session appears only after the network and grant return. Stop sharing during backoff, then restore Wi-Fi and confirm the tunnel stays off. Repeat with the receiver locked and after foregrounding the iPhone app.

For a physical test, keep the three phones in separate rooms and agree on the following steps with the caller.

1. Arm the incoming Pezhvak call on the Sender. Call its SIM from a third phone and answer on the chosen Receiver.
2. The caller repeats the two spoken digits separately in Persian, in order. Enter what you hear on the Receiver call keypad.
3. On an updated Receiver, tap **Start microphone test** and say the two new digits separately in Persian. The caller repeats them in reverse order. For example, if you say seven then two, they say two then seven.
4. Wait for the result, then hang up. The Sender saves the route only when all required checks agree in one activation. A legacy Receiver gets the original number test with a limited result. It cannot verify the live microphone.

Repeat with each Receiver platform. Check denied microphone access, an unanswered invitation, silence, incorrect or repeated digits, a dropped link and a cancellation. A failed test must preserve the previous route. Check that a new activation requires new consent and that an ordinary call shows no test prompts.

The Sender bundles the Vosk engine. The first Pezhvak number test asks to download the 30,511,641-byte Persian digit model before arming a call. Ordinary calls, live conversation tests and setup never download it. The download first tries the pinned GitHub file, then the [Chabokan mirror](../services/push/README.md#optional-pezhvak-model-mirror) on a connection failure, invalid response or integrity failure. Both sources must match the same SHA-256. A partial download resumes with HTTP Range, including when switching sources. A full HTTP 200 replaces the partial file. Cancelling stops the download without switching sources. Only verified archives are unpacked. Recognition stays on the device. Previously extracted copies remain usable offline. Use **Remove speech model** on the test screen to clear the model or a partial download.

The source archive lives in [models](models/), outside the APK. [DigitModelStore](app/src/main/java/app/ezcall/android/DigitModelStore.kt) pins its public HTTPS URL to an immutable Git revision and checks SHA-256 before extraction. For a model update, publish the versioned data first and update the URL, digest, byte count, directory version, file checks and tests together. Never replace the file at an existing version. Test cancellation, resumption, integrity failure and reuse without a network connection. The digit model is specialized for Persian. It keeps the original acoustic model and speaker adaptation weights. The full language graph is replaced with the symbols used by the runtime grammar. For asset maintenance, run `python tools/pack_guided_audio.py <masters>` from `android` with the original `vosk-model-small-fa-0.42.zip` and the five uncompressed `benji_*.pcm` voice files. Rebuild only from original recordings. The bundled libopus decoder removes pre-skip before using the exact 20 ms clip boundaries.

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

Test pairing, reconnecting after a reboot and call control on an Android 11 Sender. Run the test call on Android 12, 12L, 13, 14, 15, 16 and 17 with each phone in the sender and receiver roles. Repeat with the receiver locked and with its microphone permission granted and denied. For real SIM audio, use a supported Android 13 or later Sender or one of the experimental root configurations above. On supported phones, place a call from the receiver and answer an incoming call there. Verify the caller and receiver can hear each other and that the sender's normal call audio stays available. Receive a multipart SMS on the sender during the call and check that it appears on the receiver without a gap in relayed speech. During a relayed call, stop Bluetooth and verify the SIM call continues on the sender. The component log is `/data/local/tmp/ezcall_audio.log` and is readable with `adb shell cat`.

The installer and system control hard-restricted SMS and call-log permissions. For Play distribution, complete the sensitive-permission review for the cross-device synchronization use case. The app supports calls and contacts according to the individual grants available on the device. [Android permission reference](https://developer.android.com/reference/android/Manifest.permission) · [Google Play permission policy](https://support.google.com/googleplay/android-developer/answer/10208820)

To enable the optional **Donate** link, set `support_url` in `app/src/main/res/values/strings.xml` to your HTTPS support page and rebuild. The Bluetooth relay works offline.
