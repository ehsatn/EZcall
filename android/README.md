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

Sender firmware exceptions live in [SenderFirmware.kt](app/src/main/java/app/ezcall/android/SenderFirmware.kt). Each exception applies to an exact model and Android build. Other builds use runtime capability checks and the phone's own test results. Confirm both directions on a real call before promoting a guided audio workaround to regular calls. For route selection, a guided trial uses the requested mode even when the phone has a saved calibration. Regular calls apply a Normal-only setting or firmware rule before consulting the saved calibration.

### Compare Bluetooth audio packet sizes

Run both simulated audio tests under **Audio → Start test** with the same paired devices and position. The 20 ms choice sends one Opus frame per notification. The 40 ms choice sends two frames per notification when the receiver and negotiated payload support them. Both use the same test cue and encoder limit. The microphone always sends 20 ms packets.

Compare the Sender and Receiver reports. Queue P95 and maximum use the transmitting device's clock and cover packet readiness to local GATT submission. In 40 ms mode the Sender also reports the separate wait to assemble two frames for the cue. Sequence gaps count missing packets between authenticated packets. They can include transmitter queue drops and exclude unobserved edges, so compare those separately from local write results. The reports contain no recording of the conversation.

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

## Call audio

On a dual-SIM Sender, use **Sharing → Default SIM** to select EasyCall's preferred line for outgoing calls and SMS. Leave it on **Android default** to use the system defaults. The receiver can pick a different available line for an individual call or SMS.

1. Enable **Call alerts**, then **Call control** to answer and place calls from the receiving phone. Android asks for the phone and answer-calls permissions. With another **Phone** app, Android 9 and later can end an unambiguous foreground SIM call remotely when Telecom allows it. Android 9 through 11 require a single active SIM subscription for this check. Use the Sender to end emergency calls or if EZcall cannot verify the foreground call. Set ezcall as the **Phone** app to control a specific call when multiple calls are present. On Android 8 through 12L, use the sending phone for call audio. Android versions below 11 use the system-selected SIM for calls. Two-way relayed SIM audio requires Android 13 or later and support from the sending phone's audio hardware. Shizuku and the other setup methods use the same audio route.
2. In **Settings → Call audio**, choose direct root, Shizuku, USB, or Wireless debugging. ezcall starts a local audio component and reports what this phone allows.
3. **Two-way audio ready** means the receiver can take over both directions. **Audio stays on this phone** means the sender can still relay call controls while the conversation stays on the sender.
4. Answer or place a call on the receiving phone. Calls answered on Android keep their audio on Android.

On phones that support PSTN call audio access, ezcall streams audio when the receiver is ready. Android continues to manage the sender’s microphone and speaker throughout the call. The audio relay pauses or stops when the receiver pauses audio, Bluetooth drops, or the call ends. Use current builds on both phones.

For direct call audio, connect both phones to the same Wi-Fi network or join the Sender's hotspot from the Receiver. ezcall checks the local path when call audio starts and moves the encrypted audio there once it confirms both directions. Bluetooth continues to carry call controls and takes over the audio if Wi-Fi is unavailable or drops. The call audio stays on the local network and requires no internet access. On iPhone, allow **Local Network** when prompted. The simulated audio comparisons use Bluetooth.

During guided audio tests and calibration, the call audio component compares the receiver’s voice with the phone’s own call uplink capture. A match confirms that the voice reached the SIM call. Some phones take that capture before the receiver’s voice is mixed in, so check both directions by listening during the guided test. Ordinary calls start relaying as soon as the required audio route and handset controls are ready.

On Android 13, EasyCall uses Telecom’s normal call mode and leaves the Sender’s call volume and microphone state alone during the relay. On Android 14 and later, **Settings → Call audio → Call audio mode** chooses how the SIM call is handled while the receiver has it. **Automatic** reuses the last stable mode on the current Android build and starts in Normal when it has no saved mode. If Android reports a route failure, Automatic can try the other mode once. Quiet speech and temporary gaps in audio frames do not trigger a mode change. **Normal call mode** keeps Telecom’s in-call mode. The app mutes or lowers this phone’s call volume while the relay is active. The choice applies from the next call.

Open **Audio → Start test → Test a real call** to try Redirect and Normal call mode with a third phone. Call the Sender’s SIM from the third phone and answer on the paired Receiver, or dial the third phone from ezcall on the Receiver. Keep the Sender out of earshot and take turns speaking on the Receiver and the third phone. Hang up and return to the test to report which sides heard clearly. The report records which mode carried audio in both directions on this Android build. After updating the Sender, run USB audio setup again if USB was used to start the previous audio component.

For call audio problems, use **Connection → Send connection report**. Its call audio section has the setup method, the route the next call will try first, and the guided test results.

Enable **Floating call button** in the sender’s **Settings → Call audio** and allow ezcall to display over other apps. Tap **Use audio on this phone** while the call is ringing or using the receiver. The receiver closes its call screen and the SIM call continues on Android. The same action is available in the sender’s relay notification.

If you use Wireless debugging, after Android restarts, connect the sender to Wi-Fi, turn on **Developer options → Wireless debugging**, then return to ezcall and tap **Restart call audio**. You can close the settings screen. Only the initial pairing needs the code window. If discovery fails, tap **Enter connection port** and enter the port shown under **IP address and port** on the main Wireless debugging screen. ezcall also tries to restart the component when the relay starts and when a call needs audio, if Wireless debugging is on. Remove ezcall under **Paired devices** in Wireless debugging to stop future restarts.

Test pairing, reconnecting after a reboot and call control on an Android 11 Sender. Run the test call on Android 12, 12L, 13, 14, 15, 16 and 17 with each phone in the sender and receiver roles. Repeat with the receiver locked and with its microphone permission granted and denied. For real SIM audio, the sender requires Android 13 or later and device support for PSTN call audio access. On supported phones, place a call from the receiver and answer an incoming call there. Verify the caller and receiver can hear each other and that the sender's normal call audio stays available. Receive a multipart SMS on the sender during the call and check that it appears on the receiver without a gap in relayed speech. During a relayed call, stop Bluetooth and verify the SIM call continues on the sender. The component log is `/data/local/tmp/ezcall_audio.log` and is readable with `adb shell cat`.

The installer and system control hard-restricted SMS and call-log permissions. For Play distribution, complete the sensitive-permission review for the cross-device synchronization use case. The app supports calls and contacts according to the individual grants available on the device. [Android permission reference](https://developer.android.com/reference/android/Manifest.permission) · [Google Play permission policy](https://support.google.com/googleplay/android-developer/answer/10208820)

To enable the optional **Donate** link, set `support_url` in `app/src/main/res/values/strings.xml` to your HTTPS support page and rebuild. The Bluetooth relay works offline.
