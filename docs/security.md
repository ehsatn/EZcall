# ezcall security and device verification

The Android phone owner controls the relay. Android provides the approved call, SMS and contact data. Authenticated sessions carry enabled categories to the linked receiver over Bluetooth or the internet. The iPhone keeps its local copy in app-private storage. Both apps support unlinking, which should be performed on both phones when decommissioning a pair.

```mermaid
flowchart LR
  Data[Android phone data] -->|Owner-approved categories| Relay[Visible Android relay]
  Relay <-->|Authenticated encrypted BLE| Phone[ezcall receiver on iPhone or Android]
  Phone -->|Protected copy| Cache[iPhone storage]
  Phone -->|System-controlled preview| Notifications[iOS notifications]
```

| Risk | Control | Check |
| --- | --- | --- |
| Nearby observer or app reads SMS or contacts | Ephemeral P-256 keys, QR-authenticated handshake and AES-256-GCM at the app layer | Compare both implementations against the fixed test vector, then capture a pairing and verify no message content appears in BLE payloads |
| Impostor connects or replays a packet | High-entropy local QR secret, proof in both directions, independent counters and per-connection keys | Try a stale QR, wrong secret, modified ciphertext and repeated frame |
| Device owner loses control of disclosure | Explicit category permissions, visible Android service and unpair | Decline each permission, toggle it off, then unpair and try to reconnect with the old link |
| Private content appears on the iPhone lock screen or in backups | SMS previews follow system notification settings. The protected app-local cache is excluded from backup | Receive a sample SMS while locked, inspect the preview and check backup flags |
| Incomplete sync replaces valid history | Bounded frames, staged snapshots and matching request IDs | Disconnect halfway through a sync, then retry and verify the previous complete snapshot stays visible |
| First pairing confirmation is lost | Each receiver saves both reconnect keys before allowing the sender to rotate | During first pairing, break the link after the sender accepts the encrypted ready message and before its reply reaches the receiver. Restart the receiver, reconnect without scanning again and run Test connection. Repeat with the receiver's ready withheld until after disconnect to exercise the original key. |
| Nearby device stalls enrollment or reconnect | Bounded buffering and timeout for unauthenticated peers | Open an idle BLE connection from another device and verify the real pair can recover |
| Bluetooth or OS lifecycle stops delivery | Reconnect, authenticated test and sync on demand | Test lock, Bluetooth toggles, airplane mode with Bluetooth enabled, OS termination, app force-quit and both phones restarting |

## Call control and call audio

Call control uses Android's answer-calls and phone permissions under the separate **Call control** switch. Call audio needs a component that ezcall starts through the phone's own Wireless debugging connection. It runs as the shell user until Android restarts, because Android lets that user capture call audio. On phones with Android's call audio interception devices, it can also send the iPhone microphone into the call.

| Risk | Control | Check |
| --- | --- | --- |
| Another app uses the shell-user component | It listens only on loopback. A 32-byte token in app-private storage authenticates both sides with HMAC before audio flows. Its audio commands cover start, stop, PCM audio and shutdown; authenticated privileged requests also cover network/radio tools, DTMF and diagnostics used by the phone-tool screens. | Connect from another app or with a wrong token and verify that no audio flows. Check that `ps -A` lists one `ezcall_audio` |
| Nearby observer hears a call | Each call gets a fresh 32-byte audio key over the authenticated link. Packets use AES-256-GCM with direction-separated nonces and replay rejection. | Capture BLE traffic during a call and verify that no audio is recoverable |
| Audio reaches the iPhone without the owner's intent | Only a call answered or placed from the iPhone moves its audio. Calls answered on Android keep their audio there. | Answer on Android while linked and verify that the iPhone shows the call ended elsewhere |
| Caller identity appears on the iPhone lock screen | The iOS call screen shows the name and number when **Caller number** is enabled, like a normal phone call. Fallback call notifications stay generic. | Ring a locked iPhone with and without **Caller number** |
| The component outlives the owner's wish | Restarting Android stops it. Removing ezcall under **Paired devices** in Wireless debugging prevents restarts. | Restart Android and verify that call audio reports stopped |

An onlooker who captures the live pairing QR obtains the pairing credential. Treat it like a password and unpair on Android if it is exposed. Separate session keys protect earlier captured traffic from later exposure of the pairing credential. Device access, Android battery policy, iOS background limits and intentional radio interference affect availability.

### Call recording storage and LAN transfer

The Sender can record an active relayed call only after the owner starts recording from the in-call screen. Audio frames are offered on a low-priority bounded queue; the live call audio path performs no file I/O or storage waits, though it still performs bounded in-memory tap, copy and queue operations (and drops recording frames instead of waiting when the queue is full). Recordings are written as chunked AES-256-GCM files in app-private `noBackupFilesDir`, with the data key wrapped by an Android Keystore key. Only an authenticated paired Receiver can list metadata (`recordings` request) and request a file (`recording_fetch`). A file transfer uses a fresh random one-use key and a direct authenticated TCP handshake over private/link-local Wi-Fi; the Receiver stores its own encrypted copy. The one-use offer key is copied per owner so closing a server does not invalidate an outstanding offer, and each owned key/temporary derivation byte array is zeroized on close; derived session keys live in JVM `SecretKeySpec` objects, and the immutable JSON/Base64 strings and JVM/GC copies of key material cannot be guaranteed to be wiped. Recordings are not included in diagnostics, reports, backups, push, or internet relays. Deleting a recording on the Sender or Receiver removes only that phone's copy; retention and consent are controlled by the phone owner. The owner must follow local call-recording consent rules before recording a conversation.

Recording fidelity and format limits: the recorder works in untimestamped 20 ms frames. If the low-priority worker falls behind or a bounded queue fills, the oldest queued frames are dropped, and downlink and uplink frames are paired by worker turn rather than sample clocks. Gaps are omitted rather than marked, and the reported duration is encoded packet count times 20 ms, not wall-clock call length. A recording can therefore be incomplete or time-shifted and is not a complete, sample-aligned record of the call.

The encrypted recording format is fixed: `EZREC1` magic, an 8-byte random salt, then repeated little-endian 4-byte ciphertext lengths with AES-256-GCM ciphertext and a 16-byte tag for up to 64 KiB of plaintext per chunk. The nonce is the salt followed by the 4-byte little-endian chunk index; the additional authenticated data binds the magic, salt and chunk index. Every chunk except the final one must be exactly 64 KiB of plaintext, and an incomplete trailing chunk is ignored on local at-rest read. The metadata index is separately AES-GCM sealed behind an `EZIX1` header. There is no format version migration or re-encryption path. LAN transfers accept only the exact declared plaintext length with the one-use key and require clean EOF afterwards: trailing frames or extra bytes are rejected, and the Receiver's 30-second socket read timeout bounds an EOF that never arrives. Effective LAN limits are a 50-second offer wait/accept idle, 50-second base plus 2 seconds per MiB capped at 15 minutes, a 30-second no-progress stall, a 30-second read timeout, a 1.5-second connect timeout and a 5-second Sender proof read; the Receiver measures its overall download deadline from `recording_fetch` so offer wait and transfer share one budget, and starts the 30-second no-progress window when the offer/active import is ready; see `docs/protocol-v1.md`. On the Receiver, LAN import encryption/writes and encrypted-stream close run outside the RecordingStore index-transition lock, and store change listeners run outside that lock. Final index writes and the `.part` to `.ezrec` rename remain serialized with listing and deletion, so UI listing/deletion can briefly wait for that finalization transition (but not for LAN chunk I/O or stream close), and Receiver record listing/deletion/playback file opens and forget/unpair clear barriers run off the main thread.

## Threat model for network services and radio exposure

The Bluetooth link protects content between paired phones. The services and radio behavior below reveal metadata to other parties, and each section states what that party learns.

### Internet connection

The signaling Worker sees connection times, IP addresses, opaque room identifiers and encrypted offers and answers. The paired phones protect negotiation with keys derived from their pairing secret. A signaling outage can prevent connection. ICE may disclose network addresses to the peer and STUN service. When TURN is enabled the relay sees endpoint addresses, timing and traffic volume. It forwards encrypted WebRTC traffic. A paired device itself can read the content shared with it.

### Call wake-up server

An iPhone that cannot keep its Bluetooth link alive registers a wake-up route with the push server (`services/push`). The route ID is a SHA-256 hash of a bearer derived from the pair secret with HMAC (`ezcall-voip-route-v1`), so it is stable for a pair and reveals nothing about either phone number. When a call arrives and the iPhone is not connected, the Android Sender asks the server to ring that route. The server forwards `{call, at, proof}` to Apple as a VoIP push. `call` is a random call ID, `at` is the Sender's clock in milliseconds and `proof` is an HMAC of both under the pair secret. The iPhone accepts the push only with a valid proof within its time window.

| Party | Learns | Does not learn |
| --- | --- | --- |
| Push server operator, and the TLS reverse proxy in front of it | The iPhone's APNs token and its IP address at each registration. The Sender's IP address at each ring. The time of every incoming call that needed a wake-up, per route, and whether Apple accepted the push. Through the route, the server can link the Sender's network address to the iPhone's APNs token | Phone numbers, caller names, SMS, contacts, call audio or the pair secret |
| Apple (APNs) | The APNs token, which Apple can associate with the iPhone and its Apple Account, the push time and the `call`, `at` and `proof` payload | The caller, the Sender or the pair secret |
| Network observer | That a phone talks to the push server over HTTPS, and the timing | Request contents |

The server accepts each route for up to 30 days after its last registration and keeps call rows for one day to remove duplicates and limit rates. It holds client addresses in memory for rate limits. Routes that have never received a push store a keyed hash of the registering network whose key exists only in the running process; a successful push clears it. The server logs only APNs status codes, reasons and error classes. Operators should configure the reverse proxy not to keep access logs, or to keep them briefly, because those logs would otherwise retain client addresses. A compromised server can withhold or delay wake-ups and can send VoIP pushes to registered tokens, but without the pair secret it cannot produce a proof the iPhone accepts. Pausing the connection or unpairing on the iPhone revokes its routes when the server is reachable.

### Technical reports

Reports are sent only when the owner chooses **Send connection report** on the Sender or **Send Bug Report** on the iPhone. A report contains the device model, OS and app versions, build identifiers, Bluetooth, power and audio capability flags, enumerated event and error codes, counters, and relative timings. The server rejects free text: device strings are limited to letters, digits and a few punctuation characters, and other fields accept only fixed codes. Reports contain no phone numbers, contacts, message content, pairing keys or call audio. The server stores each report with its receipt time, keeps the newest 5,000 and deletes them after 30 days. Reading reports requires the operator's read token. An upload includes a random installation ID for a rolling 24-hour limit. The service stores only its keyed digest and expiry separately from reports. Older clients share a quota based on a keyed digest of network, role and model. Expired entries are swept hourly. The upload address and installation ID are not saved in report rows.

### Wi-Fi media path

During a call, the Sender can offer its private or link-local IPv4 addresses on its Wi-Fi network or hotspot, and the Receiver then exchanges audio with it over UDP. Each packet uses AES-256-GCM with the per-call key that was exchanged over the authenticated control link. Other devices on the same network can see both phones' local addresses, that a call is in progress, its duration, and packet sizes and timing. Variable-rate Opus packet sizes can reveal when someone is speaking. Those devices can drop or delay packets, which makes the call fall back to Bluetooth or to the Sender, but they cannot decrypt, alter or inject audio. Use the Sender's hotspot or a trusted Wi-Fi network for Wi-Fi calls.

### Remote network settings

When the owner allows remote network control on the Sender, an authenticated Receiver can turn on mobile data and the hotspot and turn off the Sender's Wi-Fi client. The command travels only over the authenticated, encrypted link and has no effect when the setting is off. A compromised or lost Receiver could use it to expose the Sender's hotspot or use mobile data, so unpair a lost Receiver on the Sender. The hotspot password protects the hotspot itself.

### Synchronized SMS state, call history and phone tools

With the owner's SMS sharing enabled, an authenticated Receiver can mark messages read on the Sender when the Sender advertises `sms_read_write`; this requires Android SMS write access; the Sender advertises the mirroring capability only while its own write check passes. An authenticated Receiver with SMS sharing can receive new messages. It cannot send without **Send SMS**, delete without the separate deletion opt-in, or change read state on a disconnected link. When call history sharing is enabled the Sender sends up to 5,000 recent call-log entries (withheld numbers are sent without an address). Phone, radio and Wi-Fi tools run only after the owner separately enables those Sender switches; they accept bounded actions from an authenticated Receiver and can change ringer mode, switch airplane mode/Wi-Fi/Bluetooth tethering, choose the default data SIM, run USSD codes and join Wi-Fi networks. A compromised Receiver can therefore use those enabled controls and can see USSD replies or Wi-Fi SSIDs returned to it; disable the switches or unpair a lost Receiver. Diagnostic requests return only allowlisted model, OS, capability and timing fields (up to 7 KB per Receiver report), never phone numbers, message text, contacts, keys or raw logs.

### Update channels

The Android apps check the project's GitHub Releases through `api.github.com` and download APKs only from GitHub's release hosts. Each download must match the size and SHA-256 digest published for that release asset, and Android installs it only when its signing certificate matches the installed app. Someone controlling the GitHub repository or the signing key controls Android updates. The iPhone app installs updates through the App Store. It reads a minimum build number from the configured update policy URL over HTTPS. Whoever controls that file can require an update before actions, but cannot deliver code.

### Bluetooth advertising

The Sender advertises a fixed EZcall service UUID and service data. iOS needs a stable UUID to reconnect in the background, so a nearby scanner can tell that an EZcall Sender is present and can follow the phone while it advertises. Android rotates the Bluetooth address, which limits long-term tracking by address alone. The Sender includes its Bluetooth device name only while a pairing window is open, so the name does not identify the owner outside pairing. Advertisements carry no phone number, pair key or account identifier.

Before public distribution, verify incoming SMS including multipart messages, outgoing SMS history, contact edit/deletion after sync, caller identity when permitted, hidden caller ID, consecutive calls, notification privacy, consent revocation, unpairing, and recovery from stale pair state. Run on Android 12 and a recent Android release with a physical iPhone, including protection of locked-device data and lock-screen notification behavior.
