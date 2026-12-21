# ezcall Receiver for Android

Install the receiver on the Android phone that will display calls and messages. Source builds require Android 10 or later and Bluetooth Low Energy. On Android 10 and 11, grant precise location and turn Location on for Bluetooth discovery. Open Receiver after a reboot to resume discovery. Android 12 and later use the Nearby devices permission. The Android sender with the SIM can pair with multiple receivers, including the iPhone app.

1. In ezcall on the sending phone, enable the sharing categories you want and open its pairing QR.
2. In **ezcall Receiver**, tap **Scan QR code**, allow camera access, and point the camera at the pairing QR. Pairing starts as soon as the code is read. You can also tap **Choose QR image** to read a saved image. Allow **Nearby devices** when prompted. Delete any saved QR image after pairing.
3. When the link connects, open **Settings → Connection and sync → Test connection**. With a compatible sender, the receiver imports SMS history in pages and resumes at the last saved page after reconnecting. Older senders provide the latest 100 SMS. The receiver also syncs up to 5,000 contacts. **Sync now** is available for a manual refresh. Under **Alerts**, allow notifications for background call and SMS alerts. SMS alerts show the sender and message. Hiding sensitive notification content in Android settings hides both on the lock screen.
4. Enable **Call alerts** and **Call control** on the sender. On the receiver, open **Settings → Calls in the Phone app** and enable **ezcall Receiver** in Android’s calling accounts. The Phone app can now ring, answer and decline relayed calls. When dialing in the Phone app, select the ezcall account to use the sending phone. If the account is unavailable, the receiver uses its own incoming call screen. On Android 14 or later, **Allow calls on the lock screen** grants full-screen access for this fallback. Both paths follow the phone’s sound settings.
5. For call audio, complete the sender’s [audio setup](../README.md#call-audio). Grant microphone access when answering or dialing so both directions can move together. When a compatible sender offers a private local connection, allow **Nearby Wi-Fi** once on Android 13 and later (or precise location on Android 10–12) in the one-time prompt so the receiver can join it automatically during calls without typing an SSID or password. The request is released after the call and Bluetooth audio continues if it is skipped or fails. Recording-download hotspot coordination is deferred until the recording feature is available; this branch requests the local link only for call audio and incoming call Wi-Fi preparation. **Settings → Phone Tools → Local connection** shows the active transport, join state, retry count and reconnect control, plus a Wi-Fi settings shortcut for manual fallback. The call audio stays on the sender when two-way audio is unavailable.
6. Keep Bluetooth on. The visible Android service reconnects when both phones are nearby. While connected, the link notification shows the sending phone's cellular signal when available. After a system Force Stop, reopen the receiver. To remove the pairing and synced data, open **Settings → Forget sending phone**. On the sender, **Forget receiving phone** opens a fresh QR for the next pairing.

Choose **Settings → App preferences → Language** to switch between English and Persian. The setting applies to this app.

Open **Messages** and tap a conversation to see its history and reply. For a new conversation, tap **New SMS** and enter a number or choose a synced contact. Enable SMS sending on the sender to send from its SIM. Android’s Phone app maintains its own call history for calls handled through the ezcall calling account.

The keypad and message composer show the sending SIM when available. Tap the SIM label to select a different line for that call or message. If Bluetooth drops during an SMS send, the receiver checks the original send's status when it reconnects to a compatible sender.

Build with JDK 21 and Android SDK 36 from the `android` directory.

```powershell
.\gradlew.bat :receiver:assembleDebug :receiver:testDebugUnitTest :receiver:lintDebug
adb install -r .\receiver\build\outputs\apk\debug\receiver-debug.apk
```

Build the unsigned Google Play bundle with `./gradlew :receiver:bundlePlayRelease` (use `.\gradlew.bat` on Windows). The Play build uses Google Play for updates and omits the APK installer entry point and permission. The GitHub builds continue to offer direct updates in Settings.

Verify on two Android phones by pairing, testing the connection, placing an incoming call, receiving an SMS, syncing contacts, then locking and unlocking the receiver. Toggle Bluetooth and check that the connection recovers. With call audio configured, answer a test call and check both directions before relying on it for a SIM call. Test the automatic local connection with the sending phone's hotspot active and with Wi-Fi toggled off/on, then end the call and confirm normal Wi-Fi returns. Real-device hotspot behavior depends on the phone maker and system policy and cannot be verified in a build environment.
