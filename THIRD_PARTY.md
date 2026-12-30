# Third-party software | اجزای شخص ثالث

The MIT license covers original ezcall code. Dependencies retain their upstream licenses and notices. مجوز MIT برای کد اصلی ایزی کال است. اجزای زیر تحت شرایط ناشران خود عرضه می‌شوند.

| Component | Use | Upstream terms |
| --- | --- | --- |
| Vazirmatn | Persian typeface on Android and the website | [Bundled SIL Open Font License and copyright](docs/assets/Vazirmatn-OFL.txt) |
| DM Sans | Latin typeface on the website | [Bundled SIL Open Font License and copyright](docs/assets/DM-Sans-OFL.txt) |
| WebRTC SDK 150.7871.10 | Encrypted Android and iOS data channels | [WebRTC BSD license](https://webrtc.googlesource.com/src/+/main/LICENSE) · [Android](https://github.com/webrtc-sdk/android) · [Apple](https://github.com/webrtc-sdk/Specs) |
| OkHttp and Okio | Android signaling | [OkHttp Apache 2.0](https://github.com/square/okhttp/blob/master/LICENSE.txt) · [Okio Apache 2.0](https://github.com/square/okio/blob/master/LICENSE.txt) |
| gVisor netstack, Google B-tree, Go and golang.org/x | Sender VPN gateway | [Bundled notices](android/app/src/main/assets/licenses/vpn-gateway.txt) · [Module versions](android/vpngateway/go.mod) |
| Gradle Wrapper | Android builds | [Gradle license](https://github.com/gradle/gradle/blob/master/LICENSE) |
| Material Components for Android | Android user interface | [Material Components](https://github.com/material-components/material-components-android/blob/master/LICENSE) |
| AndroidX CameraX | Receiver camera preview and live QR scanning | [AndroidX license](https://android.googlesource.com/platform/frameworks/support/+/refs/heads/androidx-main/LICENSE.txt) |
| ZXing core | Pairing QR | [ZXing](https://github.com/zxing/zxing/blob/master/LICENSE) |
| LibADB Android | Optional on-device Wireless debugging setup, including an adapted pairing client with socket cancellation | [LibADB 3.1.1 license and notices](https://github.com/MuntashirAkon/libadb-android/tree/3.1.1) · [Bundled Apache 2.0 license for the adapted client](android/app/src/main/assets/licenses/libadb-android-Apache-2.0.txt) |
| Shizuku API | Optional call audio setup through Shizuku | [Shizuku API licenses and notices](https://github.com/RikkaApps/Shizuku-API) |
| Shizuku app icon | Identifies Shizuku in its setup guide | [RikkaApps Shizuku artwork terms](https://github.com/RikkaApps/Shizuku#license) |
| GitHub mark | Identifies GitHub APK downloads | [Primer Octicons](https://github.com/primer/octicons/blob/main/icons/mark-github-24.svg) · [GitHub brand guidelines](https://brand.github.com/foundations/logo) |
| TestFlight app icon | Identifies the TestFlight installation link | [Apple App Store](https://apps.apple.com/us/app/testflight/id899247664) |
| Android robot | Identifies the Android downloads | [Android brand guidelines](https://developer.android.com/distribute/marketing-tools/brand-guidelines) · [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/) |
| Apple mark | Identifies the iPhone downloads | [Apple website](https://www.apple.com/) |
| Vosk Persian digit model 0.42 | Optional offline recognition for Pezhvak | [Model archive](android/models/vosk-fa-digits-0.42-v1.zip) · [License and modifications](android/app/src/main/assets/vosk-notice.txt) |
| Conscrypt | Android TLS provider | [Conscrypt notices](https://github.com/google/conscrypt/blob/master/NOTICE) |
| Bouncy Castle | Cryptographic dependency on Android | [Bouncy Castle license](https://www.bouncycastle.org/about/license/) |
| libopus 1.5.2 | Cellular call audio encoding in Sender and decoding on Android Receiver and iPhone | [Xiph.Org license](ios/Vendor/Opus/libopus-license.txt) · [Source and build notes](ios/Vendor/Opus/README.md) |

The build declares its direct Android dependencies in the [Sender](android/app/build.gradle.kts) and [Receiver](android/receiver/build.gradle.kts) Gradle files.

## iPhone SMS alert sounds

These sounds are distributed under [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/). The app bundles mono PCM WAV versions with normalized peak levels and trimmed silence. Each name below maps to the original audio file.

| Source | EasyCall tone and original filename |
| --- | --- |
| [Interface Sounds by Kenney](https://opengameart.org/content/interface-sounds) | Bright Ping (`confirmation_001.ogg`), Digital Chime (`confirmation_002.ogg`), Echo Chime (`confirmation_004.ogg`), Glass Tap (`glass_004.ogg`), Pluck (`pluck_002.ogg`), Soft Pop (`bong_001.ogg`), Retro Blip (`select_004.ogg`) |
| [UI Sound Effects by Robin Lamb](https://opengameart.org/content/ui-sound-effects-button-clicks-user-feedback-notifications) | Bell (`Ding.wav`), Low Bell (`ding_deep.wav`), Shimmer (`chimes.wav`) |
| [Chimey UI Sounds by MouseBYTE](https://opengameart.org/content/chimey-ui-sounds) | Melodic Chime (`Chime_Confirm.mp3`), Sparkle (`Chime_Save.mp3`) |
| [Alert/Notification Sound by frosty ham](https://opengameart.org/content/alertnotification-sound) | Digital Pulse (`alert.wav`) |
