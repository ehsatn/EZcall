# ezcall Bluetooth protocol v1

Android advertises a connectable BLE GATT service. The receiving phone (iPhone or Android) is the central and enables TX indications before writing to RX. These UUIDs are public and the same on every Sender. They contain no personal data, but the fixed service UUID, which iOS needs for background reconnection, lets a nearby scanner recognize an advertising EZcall Sender. The Sender includes its device name in advertisements only while a pairing window is open. See [Bluetooth advertising](security.md#bluetooth-advertising).

| Attribute | UUID | Operation |
| --- | --- | --- |
| ezcall | `1C79EA10-64D7-4F93-94EE-881ACB0D5E74` | Discover |
| RX | `1C79EA11-64D7-4F93-94EE-881ACB0D5E74` | Write with response |
| TX | `1C79EA12-64D7-4F93-94EE-881ACB0D5E74` | Indicate with standard CCCD |
| Audio RX | `1C79EA13-64D7-4F93-94EE-881ACB0D5E74` | Write without response |
| Audio TX | `1C79EA14-64D7-4F93-94EE-881ACB0D5E74` | Notify with standard CCCD |
| Receiver keys | `1C79EA15-64D7-4F93-94EE-881ACB0D5E74` | Presence advertises keyed receiver selection |

Each direction is a byte stream. A frame starts with a four-byte big-endian length in `1...65,536`, followed by that many body bytes. ATT fragments arrive in order and may split any field. The server starts with 20 data bytes per indication and can increase to the lesser of 180 and `MTU - 3`. The central limits each write to the lesser of 180 and the current maximum ordinary ATT payload. Wait for each operation's completion before sending the next fragment. Discard partial frames and all session state on disconnect.

## Pairing and authentication

1. An explicit request on Android opens a short pairing window and shows `xcall:v1:<secret>`. The secret is 32 random bytes encoded in unpadded Base64url. The QR is a credential and is displayed only during enrollment. The pairing window accepts one receiver. Both sides save its derived credential in OS-protected storage. Pairing another receiver opens a new window with a fresh QR.
2. Each side generates a fresh ephemeral P-256 key pair. Receiver sends `01 || c`, where `c` is its 65-byte uncompressed SEC1 public key. Android responds with `02 || s || mac`, where `s` is its public key in the same encoding and `mac = HMAC-SHA256(secret, ASCII("xcall/v1/android") || c || s)`. With the Receiver keys characteristic present, the receiver appends one or two 16-byte tags to its request. For each stored candidate key `k`, the tag is the first 16 bytes of `HMAC-SHA256(k, ASCII("xcall/v1/receiver") || 01 || c)`. The current and pending rotated key may both be supplied. The Sender selects one enabled credential whose tag matches. The receiver verifies the proof with a constant-time check. Reject invalid public keys.
3. Each side computes the 32-byte raw ECDH shared secret and two 32-byte HKDF-SHA256 outputs. The HKDF input key is the shared secret and the salt is `HMAC-SHA256(secret, ASCII("xcall/v1/kdf") || c || s)`. The info labels are `xcall/v1/c2a` (Receiver → Android) and `xcall/v1/a2c` (Android → Receiver).
4. Each encrypted body is `03 || counter || ciphertext || tag`. The unsigned counter is eight-byte big-endian and starts at zero independently for each direction on each connection. The AES-256-GCM nonce is four zero bytes followed by the counter. The first nine body bytes form the associated data and the tag is 16 bytes. Reject an unexpected counter, malformed frame, or failed authentication and terminate the session.
5. The first encrypted JSON object from the receiver is `{"type":"ready"}`. Android proves the reverse direction with its own `{"type":"ready"}`. Sensitive data can only flow after both sides authenticate and Android has granted the corresponding sharing permission.
6. Key rotation keeps a copied QR from working after enrollment. Both sides derive `next` with the same HKDF input and salt and the info label `xcall/v1/next`. A receiver that has stored `next` adds `"rekey":"1"` to its `ready`. Android then saves `next` in place of its secret and uses it for the next handshake. The receiver keeps the key that verified this handshake along with `next`, and accepts Android's proof under either key. Whichever key verifies becomes current, so a lost `ready` never locks the receiver out. New pairings require `rekey`. The untagged hello remains available for the one migrated legacy pairing, or for initial pairing by a legacy receiver when that slot is free. An updated receiver connecting to an older Sender uses the original untagged hello.
7. A migrated pairing that has never rotated its secret can still accept the original secret. Remove the old pairing and pair again after both phones have been updated. Accepting an untagged hello for setup does not bypass the requirement to rotate the key on new pairings.

## Events

Messages are UTF-8 JSON objects. Times use Unix epoch milliseconds. Request IDs are opaque strings echoed in the response.

| Sender | Type | Fields |
| --- | --- | --- |
| Receiver | `ping` | `id` |
| Android | `pong` | `id` |
| Android | `ping` | `id`. Sent only to a Receiver that advertised `ping_reply: "1"` in its authenticated `ready`. |
| Receiver | `pong` | Matching `id` |
| Receiver | `sync` | `id`, optional boolean `watch` to request change notifications for shared data on this link |
| Android | `sync_changed` | Shared contacts or SMS changed. A subscribed receiver can request an update. |
| Android | `sync_begin` | `id`, optional two-letter SIM `country` for matching national and international phone numbers |
| Android | `sms_batch` | `id`, `items` array of SMS objects |
| Android | `contacts_batch` | `id`, `items` array of contact objects |
| Receiver | `contact_save` | New UUID `id`, `name`, `numbers`, and for an edit the snapshot's `contactId` and `revision` |
| Android | `contact_result` | Matching `id` and `status` |
| Android | `sync_end` | `id`, optional incremental sync fields described below |
| Android | `sender_status` | Optional integer `battery` (0–100), boolean `network_allowed`, and optional booleans `internet`, `hotspot`, and `mobile_data` |
| Android | `local_hotspot` | Sender-hosted private hotspot offer. Integer `revision` (positive), `state` (`starting`, `ready`, `unavailable`, or `stopped`); when `ready`, string `ssid`, `password` and `security` (`wpa2` or `wpa3`) plus optional `hosts` (1–4 private or link-local IPv4 strings); otherwise an optional bounded `reason` code. Sent only over an authenticated encrypted session to a Receiver that advertised `lan_hotspot: "1"`. |
| Receiver | `local_hotspot_report` | `id` (new UUID), `revision` from the offer, and `outcome` (`joined`, `left`, `lost`, `failed`, or `auth_failed`). Contains no credentials. |
| Receiver | `network_set` | `id` (new UUID), `setting` (`internet`, `hotspot`, or `mobile_data`), `enabled` (boolean, must be `true` for `internet`) |
| Android | `network_result` | Matching `id` and boolean `ok`, which confirms the requested state was observed |
| Android | `error` | `id`, `message` |
| Android | `sms` | SMS fields |
| Android | `call` | `id`, `address`, `date`, `state`, optional boolean `call_control` for this receiver |

| Android | `capabilities` | `control`, `dial` (booleans), `audio` (`none`, `listen` or `two_way`). Optional booleans `texts`, `contacts`, `send_sms`, `end_status`, `compact_ready`, `resume_call`, `persistent_call`, `ring_presented`, `call_controls`, `take_call`, `sim_phone_accounts`, `audio_route`, `audio_route_v2`, `audio_retry`, `sms_status`, `sms_message_id`, `sms_read_write`, `sms_delete`, `call_decline_sms`, `sms_schedule`, `call_history`, `contact_write`, `contact_photo`, integer `sms_workflow`, and string `active_call_id` (empty when none) advertise Sender support. Optional `end_call: false` means real calls must be ended on the Sender. Optional `incremental_sync` advertises cursor-based sync. Optional `sms_lan_v1: true` is sent to a Receiver that supports LAN SMS sync. An absent field preserves legacy behavior. |
| Receiver | `call_answer` | `id` of a ringing call |
| Receiver | `ring_presented` | `id` of a real incoming call accepted by the receiver's call UI or alert, when advertised by the Sender |
| Receiver | `call_end` | `id` of a ringing, active or requested call |
| Receiver | `call_dial` | `id` (new UUID), `address`, optional `sim` (a callable subscription ID in `sim_routes`) |
| Receiver | `call_dtmf` | Active call `id`, `digit` (one of `0`–`9`, `*`, `#`). For a managed call, the Sender uses Telecom DTMF. Otherwise, send only when `audio_start` advertises `dtmf: true`. |
| Receiver | `audio_number_digit` | Only during guided calibration. Send one ASCII digit with `id`, `audio_session` and `ready_id` for the current activation. This packet never requests a telephone tone. |
| Receiver | `call_resume` | `id` of the interrupted active call, `audio` (`"1"` if the audio session is retained) |
| Android | `call_resumed` | `id`, `audio` (whether the retained audio stream resumed) |
| Receiver | `audio_ready`, `audio_paused` | `id` of the active SIM call. With `audio_route_v2`, include `audio_session` from the offer and a positive `ready_id` for this activation. A pause repeats the activation's `ready_id`. |
| Android | `audio_active` | Sent only with `audio_route_v2`. Includes `id`, `audio_session`, matching `ready_id`, and effective `mode` (`normal` or `redirect`). |
| Android | `call_error` | `id`, `message` |
| Android | `audio_start` | `id`, `key` (Base64, 32 bytes), `uplink` (boolean), optional `audio_pairs` and `dtmf` (booleans). A calibration can specify `audio_calibration: true` and either `audio_number: true` for guided input or `audio_digital: true` for a tone test. |
| Android | `audio_stop` | `id`, optional `message`, and `audio_session` when ending a version 2 attempt. |
| Receiver | `sms_send` | `id` (new UUID), `address`, `body`, optional `sim` (an active subscription ID in `sim_routes`) |
| Android | `sms_result` | `id`, `sent` (boolean), optional `message` |
| Receiver | `sms_status` | Original `sms_send` `id`, when capabilities include `sms_status: true` |
| Android | `sms_status` | Original `id`, `state` (`pending` or `unknown`). A known final outcome is returned as `sms_result`. |
| Android | `unpair` | `id` (new UUID). Sent only to a peer that advertised `unpair: "1"` in its authenticated `ready`. |
| Receiver | `unpair_ack` | Matching `id`, sent after removing the saved pairing and clearing its synced data. |
| Receiver | `sms_read` | Request `id`, boolean `read`, and up to 50 `items` of `{id, row}` when the Sender advertises `sms_read_write` and the Receiver has `sms_workflow`. |
| Android | `sms_read_result` | Matching `id` and `applied` array of SMS IDs whose read state the Sender changed. |
| Android | `sms_unread_batch` | Sync frame with `id` and `rows` array of unread inbox provider row IDs in the snapshot window (up to 250 per frame, 5,000 total). |
| Android | `calls_batch` | Sync frame with `id` and `items` array of call-history objects. |
| Receiver | `call_end_status` | `id` of a relayed outgoing call whose end confirmation is still pending. |
| Android | `call_end_confirmed` | `id` of a relayed call whose end was confirmed by Telecom. |
| Receiver | `audio_retry_support` | Acknowledges Sender `capabilities.audio_retry` for this session. |
| Android | `audio_retry` | Active call `id` and optional `audio_session`, replacing `audio_stop` when the Receiver keeps its microphone ready for a route retry. |
| Android | `audio_calibration_speak`, `audio_calibration_done` | Active call `id`, `audio_session` and `ready_id` for guided real-call calibration prompts. |
| Android | `audio_probe` | `id` of a real-call audio calibration attempt for Receiver-side playback/activation observations. |
| Android | `diagnostic_request` | `id` requesting a bounded Receiver diagnostic report. |
| Receiver | `diagnostic_report` | Matching `id` and bounded `report` object. |
| Receiver | `phone_tools_set` | `id`, `action`, and action-specific fields for opt-in phone/radio/Wi-Fi tools. |
| Android | `phone_tools_result` | Matching `id`, `outcome` and action-specific result fields. |

An SMS object has string `id`, `address`, `body`, numeric `date` and `direction` (`in` or `out`). A contact object has string `id`, `name` and string-array `numbers`. Call states are `ringing`, `active` and `ended` with one ID per observed call. An empty call address means the number was unavailable.

Receivers request thumbnails with `contact_photo: true` on sync. Under contact sharing the Sender can return an optional `photo` (base64 JPEG, up to 2,048 characters) per row. The directory version accounts for changes to the photo. A replacement snapshot without a photo clears the thumbnail. With both `contact_photo` and `contact_write` advertised by the Sender, a contact write can include a square JPEG (base64, up to 16,384 characters). Omission preserves the original and an empty string removes it. Changes use the same revision and provider transaction as the other fields.

Send a contact write only when authenticated `capabilities` includes `contacts: true` and `contact_write: true`. Missing optional fields preserve read-only sync with older peers. The Sender advertises writes only after the owner separately enables them and Android grants Contacts read and write access. Contacts may include a stable opaque `contactKey` and an opaque `revision`, both lowercase 64-digit hexadecimal strings. Use the exact contact `id` and `revision` from the last snapshot for edits. Older Receivers can ignore both properties. Adds omit both edit fields. Names are up to 160 UTF-16 code units and 1–24 numbers up to 80 units each. The Sender reports `saved`, `duplicate`, `denied`, `invalid`, `stale`, `read_only`, `busy`, or `failed`. Receivers refresh after confirmed writes and never replay an unconfirmed request after reconnecting.

The Sender sends `sender_status` after authentication and when its status changes. It includes each network field only when the owner allows remote network control and the privileged component can read the corresponding settings. The Receiver’s **Enable Internet** action uses `internet`, which is `true` when data for the default SIM and the tethered hotspot are on and the Sender’s Wi-Fi client is off. The Sender enables data, disables its Wi-Fi client, then starts the hotspot. It returns success after observing all three settings. The individual `hotspot` and `mobile_data` fields and commands support older Receivers. Send a network change only for a field present in the latest status. The Sender reports any observed state change before its matching result. A missing result leaves the outcome unconfirmed. Clear state on disconnect and require an explicit user action to retry.

Android advertises `send_sms` only when the owner opts in and Android grants the send permission. The receiver waits for the matching result, which reports Android’s send status. A dropped link can leave the result unknown. Retry requires a new explicit action from the user.

The Sender distributes authorized live events over each active authenticated session. Snapshot pages, command replies, and SMS receipts go to the requesting device. Change notifications go to active sessions that requested `watch`. Disconnect pauses authentication for the selected device until the owner resumes it. Forget deletes that device's credential immediately. A closing session may acknowledge `unpair` if the Receiver supports it. A Receiver that did not hear `unpair` can clear its old pairing locally. The Sender no longer offers simulated test calls. Receivers ignore a `call` event with `simulated: true` from an older Sender.

## Calls on the receiving phone

Android sends `capabilities` after each authentication and when call audio starts or stops on Android. Call IDs are lowercase UUID strings and work as CallKit UUIDs on iPhone. For an incoming call, the receiver answers or declines with the ID from `ringing`. For an outgoing call, the receiver sends a new ID with `call_dial`. Android uses it for that call's `active` and `ended` events. The first accepted call action claims ownership for that paired device. Existing call audio, hangup, DTMF, and resume apply to the owner. Receivers that advertise `call_ownership: "1"` in `ready` can show an active call with `call_control: false`. Older receivers receive an ended event when another receiver takes over. The SIM call stays on Android if its owner's link drops.

If Android advertises `resume_call: true` in capabilities, the receiver can retain an active call during a short outage and send `call_resume` after authenticating again. Android confirms the matching active call within its recovery window for the same paired device, even though its authenticated GATT session has changed. Both sides drop queued audio. For a real SIM call with version 2 audio routing, the Sender reports `audio: false` on resume and issues a fresh audio offer, key, and counters. Legacy peers keep the live key and counters when resuming the existing stream. A call that ended during the outage cannot resume.

With `persistent_call: "1"` in authenticated Receiver `ready` and `persistent_call: true` in Sender capabilities, recovery of an eligible real call can outlast the short reconnect timer while the same live SIM call is still owned by that receiver. A managed held call can confirm recovery without opening audio. An expired queued hangup is discarded.

With `ring_presented: true` in Sender capabilities, the Receiver can acknowledge presentation of an incoming call after receiving its authenticated ringing state. The Sender can silence its system ringtone if the owner enabled the setting, the acknowledgment matches the single current non-emergency ring, and EZcall holds the Phone role. A Push wake alone does not authorize silence.

### Managed call controls

The Receiver advertises `call_controls: "1"` in the authenticated `ready` command. The Sender advertises `call_controls: true` when sharing and call control are enabled and EZcall holds Android’s optional Phone role. `take_call: true` also requires the Sender’s two-way audio bridge. The Sender may send managed state to a capable Receiver while call control is disabled so that the Receiver can still show shared call alerts.

Managed `call` events carry `managed: true`, the existing per-call `id`, a state that can also be `held`, `owner` (`sender`, `receiver` for the authenticated recipient, or `other`), and booleans `hold`, `take`, and `incoming`. The optional integer `sim` identifies the Sender subscription when known. A capable Receiver tracks calls by ID. The Sender projects one call at a time for older Receivers. Ownership decides who may control a connected call and receive bridged audio. Each Receiver identity must come from the authenticated link. Raw Receiver identities stay on the Sender.

Send `{"type":"call_control","id":"<call UUID>","action":"…"}` with `hold`, `resume`, `swap` (target the held call), `take` (target an active handset call with `take: true`), or `handset` (explicitly return owned call audio to the Sender). Existing `call_answer` and `call_end` still use call IDs. `call_resume` still means Bluetooth recovery. The Sender publishes the resulting state after Telecom confirmation and reports rejected operations with `call_error`. An active handoff uses the audio readiness handshake.

`sim_phone_accounts: true` advertises per-SIM Android Receiver Phone accounts using `sender_status.sim_routes`. Enable each desired line in Android’s calling account settings. Calls shown through a managed account enter Android’s Telecom call log. The Receiver's fallback uses its in-app history.


For ordinary calls with `audio_health` enabled, the Receiver reports `received`, `sending`, `played` and optional `mic_expected` per three-second window. The last field is true when uplink is enabled and unmuted, including when capture has stalled. Older reports without it fall back to `sending`. Two consecutive missing windows for the same direction and activation can trigger bounded recovery.

For a guided number test, the Sender generates two random digits per activation and clocks the SIM prompt and feedback locally at 20 ms per frame after route commit, independently of Receiver microphone traffic. The Sender suppresses the initial downlink through the prompt and a short echo guard. During the reply window, the Sender may buffer two digits before `audio_calibration_played` arrives. It requires playback, speech and keypad agreement from the same activation before saving. The first introduction is per call. Subsequent activations use a short instruction and a new pair. The Sender recognizes up to 5.2 seconds of returned SIM speech offline. Require exactly two confident Persian digits matching the pair as well as a matching keypad answer. On a mismatch or uncertain speech, allow at most one retry per route within the call deadline. Play spoken error or success feedback over the active audio path. Never persist reply audio or log digits or transcripts. On success `audio_calibration_done` restores normal keypad behavior. Older Receivers send plain `call_dtmf` for this keypad. The Sender consumes those events locally during the test on the owned call. These legacy events lack per-activation tags. A correct answer provides a user check of the return path, without measuring microphone quality, intelligibility or acoustic leakage.

With `audio_route: true`, a receiver with an active two-way audio engine can signal readiness even while muted. Version 2 applies when the Receiver sends `audio_route_v2: "1"` in authenticated `ready` and the Sender advertises `audio_route_v2: true`. The Sender includes a new positive `audio_session` in each real `audio_start` offer. The Receiver checks its playback engine and first microphone buffer, then sends `audio_ready` with a `ready_id` that increases within that session. The Sender verifies the telephony mode and capture and injection streams, then sends `audio_active` before queuing live media. The Receiver transfers audio only after the matching confirmation. A pause clears that activation; a new readiness ID is required to activate the same offer again. Legacy peers continue using the call ID alone.

### Direct Wi-Fi media

A pinned-media Sender includes `audio_media` in the authenticated `audio_start`: `gatt`, `coc` (Bluetooth LE L2CAP credit-based channel), or `wifi`. Hybrid can prefer GATT after repeated verified recoveries. On loss of CoC, peers that negotiated `gatt_switch` in the CoC offer and binding can switch the active stream in place if its Opus packets fit GATT. The Sender transmits `audio_gatt` over the authenticated control channel. The Receiver checks the owner, call ID, `audio_session` and `ready_id`, changes transport and echoes those identifiers in `audio_gatt_ready`. Both sides preserve the existing media key and sequence counters. A close report (`audio_coc_closed`) references the channel offer ID. If live switching is unavailable or unconfirmed within 1.5 seconds, a v2 Hybrid Sender with working GATT can instead offer GATT once with the same call ID, a fresh media key and a new `audio_session`. The usual ready/active exchange applies and the new key starts new sequence counters. When recovery is unavailable, including in CoC-only and Wi-Fi-only, the call can continue on the Sender.

A Receiver that supports direct Wi-Fi adds `lan_audio: "1"` to authenticated `ready`. For a real version-2 audio session, the Sender can offer `lan_port` and up to four `lan_hosts` private or link-local IPv4 addresses in `audio_start`. These addresses come from the Sender's Wi-Fi or hotspot interfaces. The Receiver sends UDP probes over its Wi-Fi interface. Bluetooth remains connected for alerts and control during the call.

A Receiver that supports updates to the Sender's addresses also adds `lan_audio_refresh: "1"` to authenticated `ready`. The Sender includes a positive `lan_revision` in `audio_start` for this Receiver. When its Wi-Fi or hotspot endpoints change, it sends `audio_lan` over BLE with the same call `id` and `audio_session`, a higher `lan_revision`, and the current `lan_hosts` and `lan_port`. An empty `lan_hosts` array with no `lan_port` clears the direct route. The Receiver applies only newer offers for the current session and keeps the existing key and sequence counters.

A probe is byte `06` followed by an audio-shaped AES-GCM packet using the call key, independent sequence counters and nonce directions 3 (Sender) and 4 (Receiver). Its plaintext is two unsigned, big-endian 64-bit values. The first is a positive local monotonic timestamp in milliseconds. The second echoes the peer's timestamp, or is zero before a response. The Receiver probes about every 150 ms. The Sender echoes the Receiver's timestamp and accepts the return echo for a challenge sent to the same endpoint. An echo confirms a path for at most 650 ms measured from the original local probe. Neither side compares its clock to the peer's clock.

Pinned Wi-Fi carries all media over authenticated UDP. Bluetooth provides control. Both directions use Opus with the Android Receiver. An iPhone advertising `lan_pcm_10: "1"` can receive `lan_pcm_10: true` in its offer. With that capability the Sender sends 10 ms blocks of 48 kHz mono PCM16 for iPhone playback and the iPhone sends 20 ms Opus microphone packets over UDP. If Wi-Fi cannot carry the call, the Sender restores local audio.

#### Incoming Hybrid calls with Wi-Fi preparation

A receiver supporting incoming Wi-Fi preparation adds `lan_audio_prepare: "1"` to its authenticated `ready`. For an eligible ringing call in Hybrid, the Sender may send `audio_prepare` after the ringing state. It contains the call `id`, LAN hosts and port, and a one-use 32-byte probe key. Both peers run the same authenticated UDP round trip during ringing. The preparation carries probes only. The offer is optional, uses the bulk control queue, and is dropped if the call leaves ringing before transmission begins.

Hybrid opens the existing Bluetooth audio path without waiting for Wi-Fi. If the matching receiver already has fresh Wi-Fi proof when audio begins and still has it when the audio offer is sent, the Sender can select `wifi` with `lan_prepared: true` in `audio_start`. Both peers reuse the prepared socket and probe state and use the fresh `audio_start` key for voice. Prepared calls use Opus with Bluetooth-compatible packet sizing. A Bluetooth offer discards the preparation. Loss of the prepared path before receiver activation starts the existing Hybrid Bluetooth retry. Preparations expire at the end of the call or within about a minute. Explicit media locks and legacy receiver behavior use their existing paths.

#### Automatic local hotspot

On Android 10 and later, the Receiver advertises `lan_hotspot: "1"` in authenticated `ready`. The Sender advertises `lan_hotspot: true` in `capabilities` and, only when the Receiver advertised the flag, sends a `local_hotspot` event. Older Receivers and older Senders keep the existing shared-Wi-Fi and Bluetooth paths; unknown fields are ignored and the pairing handshake is unchanged. The event is a normal encrypted JSON frame and is sent only to authenticated linked devices. Hotspot credentials never appear in `sender_status`, diagnostics, connection journals, notifications, QR codes or Bluetooth advertisements.

The Sender starts an Android local-only hotspot while local call audio is enabled (Hybrid or Wi-Fi media preference with call sharing and call control enabled) and at least one linked Receiver supports this capability, and only when an active, ringing or dialing call is present, an explicit bounded incoming-call preparation hold is active, or a short Bluetooth-outage retention for an existing local hotspot is in its 20-second grace. An idle linked Receiver does not keep the hotspot running. It stops when the relay stops, when the call ends and no bounded hold remains, when no capable Receiver remains after the outage grace, or when the user disables local call audio. Terminal failures (`unsupported`, `disabled`, `location`, `restricted`, `wifi_off`) advertise unavailable without scheduling a 60-second retry loop; they retry only after a relevant environment change or manual retry. Recording-download hotspot coordination is deferred until the recording feature is available; on this branch the hotspot is requested only for call audio and incoming call Wi-Fi preparation. Each start uses fresh random system-generated SSID and passphrase from `WifiManager.startLocalOnlyHotspot` (Android 8–9 fall back to the legacy Wi-Fi configuration credential read); the Sender never enables mobile-data tethering or changes the user's Wi-Fi radio for this feature. Credentials remain in memory only and are validated as 1–32 UTF-8 byte SSIDs without control characters, 8–63 printable ASCII passphrases, and `wpa2` or `wpa3` security.

`local_hotspot` uses a strictly increasing positive `revision` for each state or credential change. A hosts-only address update may reuse the same revision with unchanged credentials. `state: "ready"` always includes credentials; other states omit them. `hosts` is optional, bounded to four distinct private or link-local IPv4 literal strings. `reason` is at most 32 letters, digits, `_` or `-` (for example `permission`, `wifi_off`, `incompatible`, `no_channel`, `disabled`, `stopped`, `failed`, `timeout`, `invalid`, `location`, `restricted`, `unsupported`). Malformed events, invalid bounds, stale revisions and credential-bearing non-ready events are ignored. Receivers apply only revisions newer than the current authenticated session's last accepted revision and reset this state on link loss; a Sender resends its current offer after authentication.

The Receiver joins the offered network only while an active call audio session or incoming call Wi-Fi preparation needs the local link. On Android 10 and later it uses an app-scoped `WifiNetworkSpecifier` request through `ConnectivityManager.requestNetwork` with a 12-second timeout. It releases the request when the call ends or the Sender link drops so normal Wi-Fi selection is restored. It never persists a Wi-Fi suggestion or saves credentials. The Bluetooth control link remains connected throughout and call audio falls back to Bluetooth if the local link is unavailable. Join failures retry with bounded exponential backoff (1, 2, 4, 8, 16 seconds, then 60 seconds while still needed; an offer revision or Wi-Fi state change resets the join backoff). Consecutive link-loss cycles use an independent bounded 1/2/4/8/16/60-second loss ladder that a brief successful reconnect does not reset; a fresh credential offer does. A `requestNetwork` `IllegalArgumentException` (a rejected specifier/offer) is treated as a failed join and retried by policy, not as permanent unsupported hardware. Outstanding requests are cancelled on permission loss, Location services loss (Android 10–12), Wi-Fi off, service stop or unpair.

The Receiver reports `local_hotspot_report` after join, release, loss and failed attempts. Reports never contain credentials. A 12-second join timeout reports `failed`, as do generic join failures and post-loss retries, so the Sender does not rotate credentials or prompt spuriously. Only immediate non-timeout authentication failures escalate (`auth_failed` on the second and later fast attempts); when the same `revision` reports `auth_failed` repeatedly, the Sender restarts the local-only hotspot with new credentials, subject to a one-minute rotation cooldown. This recovers stale credentials or a Receiver-side credential mismatch without a reconnect storm. The Sender also restarts an unexpectedly stopped hotspot with bounded backoff, detects silent OEM stops by verifying the hotspot interface address (two consecutive 8-second health checks without an address), and the Receiver automatically rejoins when a new ready offer arrives. Unsupported or permanently disabled hotspots are terminal unavailable states without a 60-second retry loop; environment changes or manual retry re-evaluate them. When the Sender lacks a runtime permission (Nearby Wi-Fi on Android 13+, precise and coarse location on Android 8–12), it advertises `unavailable` with `reason: "permission"` and degrades to Bluetooth/shared Wi-Fi without crashing; the app presents a one-time prompt and an Advanced action to grant it. On Android 10–12, if runtime permission is granted but Location services are off, the Sender advertises `unavailable` with `reason: "location"` (and OEM/policy refusals use `restricted`) without auto-retry churn; both apps surface Location-settings guidance. The Receiver advertises the capability in `ready` but waits for its own permission and (on Android 10–12) Location services before joining; a missing permission gets the one-time prompt and Location-off gets Advanced guidance while Bluetooth audio continues.

#### Legacy unpinned Wi-Fi media

In legacy unpinned sessions, BLE can carry media before UDP is proved, during an endpoint update or when the UDP route becomes unavailable. Android can fall back to BLE after failed local UDP sends and requires sustained proof before resuming Wi-Fi. After two short-lived Wi-Fi routes on one pair of IP addresses, Android keeps outbound media on BLE for that pair for the rest of the session. A new pair can qualify for Wi-Fi. Each direction shares one sequence space across both paths for the same key. Legacy PCM behavior is negotiated by the existing capability.

A temporary audio pause, loss of Bluetooth, or a media route failure can interrupt the receiver stream while the cellular call remains connected. On supported phones the audio component retains handset isolation until an explicit handset handoff or the call ends. Automatic can try an alternate SIM audio route using a new offer. A saved calibration gives Hybrid a preferred starting medium, and eligible Bluetooth remains available if a calibrated Wi‑Fi route fails. Explicit media locks retain their meaning.

Audio moves to the receiver only for a call answered or placed from the receiver. When that call is active, Android sends `audio_start` with a fresh key. The audio characteristics then carry one packet per write or notification. Each packet is `05 || sequence || ciphertext || tag`. The sequence is a four-byte big-endian counter that starts at zero in each direction for each `audio_start`. The AES-256-GCM nonce is a four-byte direction (`1` Android → Receiver, `2` Receiver → Android), four zero bytes and the sequence. The first five bytes are the associated data. A receiver accepts any sequence greater than the last one it accepted and drops others. Sequence gaps are allowed because a sender drops stale packets under congestion.

With `dtmf: true`, the Sender synthesizes a tone locally on the active SIM call’s audio uplink. The digit travels on the authenticated control channel, outside the Opus stream. Microphone mute does not affect sender-generated tones. Never replay a digit after a reconnect.

An individual Opus frame carries 20 ms of mono audio at 48 kHz. When the Receiver advertises `audio_pairs: "1"` in authenticated `ready` and the payload limit allows it, the Sender can package two downlink frames in one 40 ms notification. It sets `audio_pairs: true` in that stream's `audio_start`. Each paired payload begins with a two-byte big-endian length for the first packet, followed by both Opus packets. The Opus plaintext payload is limited to 1,024 bytes and the BLE packet must fit in one ATT payload. Without `uplink`, the Receiver only plays audio. Android pauses bulk sync on the audio owner’s link while audio streams. Other receivers can continue syncing through the shared GATT send queue.

Without a cursor, snapshots contain up to 100 recent SMS and 5,000 contacts for compatibility with older receivers.

When Android advertises `incremental_sync`, the receiver can add `smsCursor` to `sync`. Send `"0:0"` to start. Android pages through inbox and sent SMS in ascending order by provider timestamp and row ID, with up to 100 SMS per page. `sync_end` returns the cursor for the next request and sets `moreSMS: true` when another page is ready. A receiver commits the page and its cursor together and merges live events by SMS ID.

The receiver may also send its last `contactsVersion`. Android returns a contacts snapshot and the new version in `sync_end` when the shared contacts change. A new version with no contacts means the current contact list is empty. Omission of the version leaves previously synced contacts intact unless sharing has been revoked. Interrupted pages do not advance the receiver's cursor.

For an interrupted SMS send, query the original UUID after reconnecting. The sender keeps recent outcomes for the life of its relay service and can still return the final result of a pending send. A status request never submits an SMS. If the sender returns `unknown`, show that confirmation is unavailable and have the user check the sender before manually retrying.

An optional `sim_routes` object in `sender_status` reports `lines` with `id`, `label`, and `calls`, optional system defaults `call_default` and `sms_default`, and optional `configured` for the owner's EasyCall default. `call_selection_required: true` means the Receiver must send an explicit callable line because the Sender has multiple selectable lines and no default. An absent field leaves older Sender selection behavior in place. Omit `sim` to use the Sender's configured line or Android default. The Receiver can also offer a local preference to choose a line before each call. A requested SIM that is inactive or cannot perform the action is rejected so the operation cannot switch to another line.

### Session capability and ready flags

After authentication the Sender sends `capabilities` and the Receiver sends `ready`. Optional values are negotiated per connection and ignored when absent.

| Direction | Field | Meaning |
| --- | --- | --- |
| Receiver `ready` | `rekey: "1"` | Receiver stores the rotated key and will rotate the pairing key after a verified handshake. |
| Receiver `ready` | `ping_reply: "1"` | Receiver answers Sender `ping` with `pong`. |
| Receiver `ready` | `sms_tombstones: "1"` | Receiver accepts `sms_deleted_batch` frames during SMS sync. |
| Receiver `ready` | `diagnostics` | Role string for Receiver diagnostic reports: `android_receiver` or `iphone_receiver`. |
| Receiver `ready` | `audio_coc_v2: "1"` | Receiver supports the bracketed L2CAP audio channel offer. |
| Receiver `ready` | `audio_pairs: "1"` | Receiver can play paired 40 ms downlink packets. |
| Receiver `ready` | `call_progress: "1"` | Receiver reports three-second call audio health, including `mic_expected`. |
| Receiver `ready` | `audio_route_v2: "1"` | Receiver uses `audio_session` and `ready_id` activation. |
| Receiver `ready` | `audio_calibration: "1"` | Receiver supports guided number/calibration prompts. |
| Receiver `ready` | `handset_isolation: "1"` | Receiver reports support for Sender handset isolation checks. |
| Receiver `ready` | `persistent_call: "1"`, `call_controls: "1"`, `call_ownership: "1"`, `call_end_ack: "1"` | Managed call controls, call ownership and end confirmation support. |
| Receiver `ready` | `device_name` | Receiver model name for diagnostics. |
| Receiver `ready` | `lan_audio`, `lan_audio_refresh`, `lan_audio_prepare`, `lan_audio_dial`, `lan_audio_keep` | LAN/Wi-Fi audio preparation, refresh and retention capabilities. |
| Receiver `ready` | `lan_pcm_10: "1"`, `libopus_downlink: "1"` | LAN PCM downlink and native Opus codec support. |
| Receiver `ready` | `sms_lan_v1: "1"` | Receiver can receive SMS/contact/call-history pages over an authenticated on-link TCP stream. |
| Receiver `ready` | `lan_hotspot: "1"` | Receiver can automatically join and leave a Sender-hosted local-only hotspot when call audio or incoming call Wi-Fi preparation needs it. |
| Sender `capabilities` | `sms_lan_v1: true` | Sender can send LAN SMS sync pages to this Receiver. |
| Sender `capabilities` | `lan_hotspot: true` | Sender can provision a private local-only hotspot and send authenticated `local_hotspot` offers to a capable Receiver. |

### Synchronized SMS read state

When `sms_workflow` is `1` and `sms_read_write` is true, incremental sync carries read state in both directions.

- The Receiver sends `sync` with `smsWorkflow: 1` and its cursor.
- On the final page of a snapshot (`moreSMS` absent or false), the Sender includes `smsReadFloor` and `smsReadCeiling` cursor values in `sync_end`. It also sends zero or more `sms_unread_batch` frames with `id` equal to the snapshot request and `rows` containing unread inbox `Sms._ID` values in the snapshot window. Each frame has at most 250 rows and a snapshot has at most 5,000 rows. The Receiver applies unread rows only when committing that snapshot.
- When the owner changes a message's read state on the Receiver, the Receiver sends `sms_read` with a new request `id`, boolean `read`, and up to 50 `items` of `{id, row}`. The Sender verifies the provider row, SMS ID and its own current write access, updates `READ` and sets `SEEN` when marking a message read and returns the confirmed IDs in `sms_read_result.applied`. The Sender omits unconfirmed IDs. After 15 seconds without a response, Android and iOS Receivers can retry once with a fresh request ID for eligible pending changes.
- `sms_read_write` is advertised only while the Sender app has Android permission to update the SMS provider. Older Senders omit the field and Receivers remain local-only.

### Call history sync

When `capabilities.call_history` is true, a Receiver may request call history during `sync` by setting `callHistory: true` and optionally sending its last `callHistoryVersion` (64 lowercase hex digits). The Sender compares its versioned history and, when changed, sends one or more `calls_batch` frames with the snapshot `id` and `items` of call-history objects, then includes the new `callHistoryVersion` in `sync_end`. A version with no `calls_batch` means the history is empty.

Call-history objects have `id` prefixed `history:`, `address` (empty when the number is withheld), `date`, `state: "ended"`, `duration` in seconds, `direction` (`in` or `out`), `missed` boolean, and optional `disposition` (`rejected` or `blocked`). The current limit is 5,000 entries and includes rejected and blocked calls; legacy peers receive the 100-entry limit without those dispositions. Malformed or non-`ended` rows invalidate the snapshot.

### Call-end confirmation

A Sender advertising `end_status: true` accepts `call_end_status` with a call `id` and answers with `call_end_confirmed` carrying the matching call `id` after Telecom confirms the hangup. A Receiver advertising `call_end_ack: "1"` sends `call_end`; if confirmation does not arrive it may query `call_end_status` (after about eight seconds) and treats no confirmation within about twenty seconds as unconfirmed rather than silently repeating the hangup. Older Receivers ignore these fields and rely on call state events.

### Audio retry and guided prompts

A Sender advertising `audio_retry: true` accepts `audio_retry_support` from a Receiver. While retrying an audio route, the Sender sends `audio_retry` with the active call `id` and optional `audio_session` instead of `audio_stop`; both sides keep the call and microphone state ready for the next route offer. `audio_stop` retains its original meaning. During guided real-call calibration the Sender sends `audio_calibration_speak` and `audio_calibration_done` with `id`, `audio_session` and `ready_id` to drive Receiver prompts; Receiver readiness and playback checks remain scoped to that activation.

### Diagnostics exchange

A Receiver advertising a `diagnostics` role can answer `diagnostic_request` with `diagnostic_report`. The matching `id` is a UUID; the report is limited to 7 KB and contains only allowlisted model/OS/app/build fields, connection attempt stages and milestones, and bounded calibration observations. `audio_probe` with a UUID requests the Receiver to record calibration activation/playback observations for the matching report. No phone numbers, message contents, contact rows, keys or raw logs are accepted. A Sender requesting diagnostics sends `diagnostic_request` only to authenticated Receivers that advertised the role.

### Phone, radio and Wi-Fi tools

When the owner enables the relevant opt-in on the Sender, `sender_status.phone_tools` reports available tools and `phone_tools_set` executes an action with a fresh request `id`; the Sender replies with `phone_tools_result` carrying the same `id` and an `outcome` such as `ok`, `unsupported`, `busy`, `invalid`, `unknown`, `expired`, `different_screen`, `menu_setup`, `carrier_unavailable`, `carrier_failed`, `wifi_off`, or `verify_link`. Actions include ringer changes, find-phone (`find`), USSD send/reply/cancel (`ussd_send`, `ussd_reply`, `ussd_cancel` with bounded `text` and `session`), Wi-Fi (`wifi_scan`, `wifi_set`, `wifi_join`, `wifi_off`), radio (`airplane`, `airplane_ack`, `bt_tether`, `data_sim`, `network_type`) and `status`. Radio and Wi-Fi changes require explicit owner opt-in and may require confirmation (`confirmed: true` for airplane mode) and a reconnect acknowledgment when the radio drops the link. Results never include passwords, raw screen dumps or unallowlisted text; USSD responses and Wi-Fi scan results are bounded and displayed only on the authenticated Receiver.

### LAN SMS sync

A Receiver advertising `sms_lan_v1: "1"` may fetch a bounded page over an authenticated TCP stream on the local Wi-Fi link when the Sender advertises `sms_lan_v1: true`. The stream uses per-pair HMAC-SHA256 directional keys (`xcall/v1/sms-lan/c2a` and `xcall/v1/sms-lan/a2c`) and `Wire.frame` framing; pages contain the same `sync_begin`, batch frames and `sync_end` envelopes as Bluetooth sync, are limited to 6,000 frames and 72 MB, and require a verified link-local or private on-link endpoint. The stream uses the existing `sync_lan` negotiation fields, and the Bluetooth `ready` and `capabilities` flags remain authoritative for fallback.

Fixed values for interoperability tests are in [protocol-v1.json](../tests/protocol-v1.json), including audio packets in both directions. Its predictable QR secret and audio key are for tests only.

### SMS deletion and declining a call with an SMS

A sender advertises `sms_delete: true` only when the owner has enabled deletion and Android grants SMS provider write access. A receiver sends `sms_delete` with a request ID and up to 50 `items` of `{id, row?}`. The sender verifies each SMS ID against the inbox or sent row before deleting it. If the receiver does not know the provider row yet, the sender accepts only a unique matching ID in the synced SMS history. An `sms_delete_result` with the same request ID lists confirmed IDs in `applied`. Unconfirmed items remain visible on the receiver.

A Receiver advertises `sms_tombstones: "1"` in authenticated `ready` to receive confirmed deletions during sync. With SMS sharing enabled, the Sender can send `sms_deleted_batch` for the same snapshot `id` before `sync_end`. Each `ids` array has up to 100 lowercase hexadecimal SMS IDs, with a total of up to 5,000 IDs in the snapshot. Apply the deletions when committing that snapshot. Older Receivers receive no deletion batches.

A sender advertising `call_decline_sms: true` accepts `call_decline_sms` with the ordinary SMS request ID, a ringing call ID in `call`, and the reply in `body`. The sender derives the recipient and SIM from the actual call. After the call is declined, the ordinary `sms_result` and `sms_status` messages report the reply's outcome. Reactions are ordinary SMS, using the same English action phrase and curly-quoted original message on both receivers.

### Scheduled SMS

When `sms_workflow` is `1` and `sms_schedule` is true in `capabilities`, a Receiver can send `sms_schedule` with `id`, `address`, `body`, `at` as Unix epoch milliseconds, and optional `sim`. `sms_schedule_list` takes a request `id`. `sms_cancel` takes a request `id` and `schedule`, the ID of an existing scheduled message. The Sender returns `sms_schedule_result` with the matching request `id`, an `ok` boolean, and the current `items` when available. The list includes only schedules belonging to the authenticated Receiver. Receivers can refresh it on `sms_schedule_changed`.
