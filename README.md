<div align="center">

# EZcall

**Use your Android SIM from your iPhone or a second Android phone.**

Make and answer calls, send and receive SMS, and sync contacts from the Android phone that holds your SIM.

[<img src="docs/assets/readme/telegram.png" width="205" alt="Telegram channel">][telegram] [<img src="docs/assets/readme/youtube.png" width="205" alt="YouTube channel">][youtube] [<img src="docs/assets/readme/instagram.png" width="205" alt="Instagram page">][instagram]

[<img src="docs/assets/readme/en-sender.png" width="157" alt="Download Android Sender APK">][download-sender] [<img src="docs/assets/readme/en-receiver.png" width="157" alt="Download Android Receiver APK">][download-receiver] [<img src="docs/assets/readme/app-store.png" width="157" alt="Download EZcall on the App Store">][app-store]

**[Download](#download) · [Quick setup](#quick-setup) · [Website][website] · [فارسی](README.fa.md)**

</div>

## Download

| Install on | App | Requirements |
| --- | --- | --- |
| Android phone with the SIM | [**Sender APK**][download-sender] | Android 8+, telephony and Bluetooth LE advertising |
| Second Android phone | [**Receiver APK**][download-receiver] | Android 10+ and Bluetooth LE |
| iPhone | [**App Store**][app-store] | iOS 16+ |

Open the APK on the phone that will perform that role. The release page has version history and SHA-256 checksums. [Android releases and checksums][releases]

## Quick setup

1. **Show the pairing code.** Turn on Bluetooth on both phones. On the Sender, open **Connection → Show QR code** and allow access to nearby devices if prompted.
2. **Scan on the receiving phone.** Open EZcall on your iPhone or Android Receiver, scan the QR code, and allow notifications. On the Sender, open **Sharing** and choose what the receiver can access.
3. **Test the connection.** Open **Settings → Test connection** on the receiver. On iPhone, open Settings with the gear in **Recents**. [Illustrated setup guide][guide]

On the Sender, enable **Call control** to dial, answer or decline from the receiver. Enable **Send SMS** to send messages using the Sender’s SIM.

## What you can do

| Feature | How it works |
| --- | --- |
| **Calls** | Dial and answer using the Sender’s SIM. iPhone shows incoming calls through CallKit. For audio on the receiving phone, complete the optional setup on a compatible Android 13+ Sender. [Set up call audio][audio] |
| **Messages and contacts** | Use EZcall to view synced texts and contacts. Turn on **Send SMS** if you want to reply or start a conversation through the Sender’s carrier. [SMS guide][sms] |
| **Bluetooth and internet** | Pair nearby over Bluetooth. Local use works without an account or internet access. Compatible app versions can relay calls and texts when both devices are online and the Sender has cellular service. [Internet setup][internet] |

## Compatibility and privacy

<details>
<summary><strong>Call audio and background delivery</strong></summary>

Call audio support varies by Sender model. On some devices, the receiver can play call audio while the caller still hears the Sender’s microphone. Use the audio test after setup to check both directions. [Call audio guide][audio]

Keep the Sender’s Bluetooth and foreground relay service running for local delivery. If Bluetooth disconnects, Apple PushKit can wake the paired iPhone over the internet for an incoming call. Reopen EZcall after force-quitting it on iPhone. [Background delivery FAQ][background]

</details>

<details>
<summary><strong>Pairings, sync limits and older releases</strong></summary>

The Sender can save up to eight pairings. Open **Connection** to add a receiver, disconnect it or forget it. EZcall can sync up to 5,000 texts and 5,000 contacts. Older releases without paged sync receive up to 100 recent texts.

The Sender’s application ID changed in version 0.1.9. If you are moving from 0.1.8, pair the new Sender and repeat the optional call audio setup. [Android build and device guide](android/README.md)

</details>

<details>
<summary><strong>Privacy and removing a device</strong></summary>

Show the pairing QR code only to a device you trust. To remove an old receiver, forget it under **Connection** on the Sender and clear its pairing and synced data on the receiver. EZcall can send a technical diagnostic report when you choose to share it. [Server and privacy FAQ][server] · [Security documentation](docs/security.md)

</details>

## Build from source

| Component | Documentation |
| --- | --- |
| Android Sender · Kotlin | [Build, sign and test on a device](android/README.md) |
| Android Receiver · Kotlin | [Build and test the receiver](android/receiver/README.md) |
| iPhone · SwiftUI | [Xcode, signing and device checks](ios/README.md) |
| Network services | [Internet relay](services/relay/README.md) · [iPhone call wake-up](services/push/README.md) |
| Bluetooth protocol | [Specification](docs/protocol-v1.md) · [Shared test vector](tests/protocol-v1.json) |

<details>
<summary><strong>Android debug builds and unit tests</strong></summary>

Install JDK 21 and Android SDK 36, then run this command from `android/`. On Windows, replace `./gradlew` with `.\gradlew.bat`.

```sh
./gradlew :app:assembleDebug :receiver:assembleDebug :app:testDebugUnitTest :receiver:testDebugUnitTest
```

</details>

## Help and contributions

For a bug report, include both device models, OS and app versions, and the steps to reproduce it. Remove phone numbers, message contents and pairing codes. For a pull request, describe the affected app or service and how you tested it. [Open an issue][issues]

[FAQ][faq] · [Support EZcall][support] · [MIT License](LICENSE) · [Third-party notices](THIRD_PARTY.md)

[website]: https://ehsatn.github.io/EZcall/en.html
[guide]: https://ehsatn.github.io/EZcall/guide-en.html#pairing
[audio]: https://ehsatn.github.io/EZcall/guide-en.html#audio
[sms]: https://ehsatn.github.io/EZcall/guide-en.html#sms
[internet]: https://ehsatn.github.io/EZcall/guide-en.html#internet
[faq]: https://ehsatn.github.io/EZcall/faq-en.html
[background]: https://ehsatn.github.io/EZcall/faq-en.html#background
[server]: https://ehsatn.github.io/EZcall/faq-en.html#server-use
[support]: https://ehsatn.github.io/EZcall/en.html#support
[download-sender]: https://github.com/ehsatn/EZcall/releases/download/android-0.1.81-0.1.58/ezcall-sender-0.1.81-release.apk
[download-receiver]: https://github.com/ehsatn/EZcall/releases/download/android-0.1.81-0.1.58/ezcall-receiver-0.1.58-release.apk
[releases]: https://github.com/ehsatn/EZcall/releases
[app-store]: https://apps.apple.com/app/id6839342016
[telegram]: https://t.me/ezcallapp
[youtube]: https://www.youtube.com/@EhsanTheMagician
[instagram]: https://www.instagram.com/ezcall.app/
[issues]: https://github.com/ehsatn/EZcall/issues
