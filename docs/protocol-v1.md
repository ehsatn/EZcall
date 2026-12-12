# ezcall Bluetooth protocol v1

Android advertises a connectable BLE GATT service. The receiving phone (iPhone or Android) is the central and enables TX indications before writing to RX. These UUIDs are public and carry no personal data.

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
| Receiver | `network_set` | `id` (new UUID), `setting` (`internet`, `hotspot`, or `mobile_data`), `enabled` (boolean, must be `true` for `internet`) |
| Android | `network_result` | Matching `id` and boolean `ok`, which confirms the requested state was observed |
| Android | `error` | `id`, `message` |
| Android | `sms` | SMS fields |
| Android | `call` | `id`, `address`, `date`, `state`, optional boolean `call_control` for this receiver |

| Android | `capabilities` | `control`, `dial` (booleans), `audio` (`none`, `listen` or `two_way`). Optional booleans `texts`, `contacts`, and `send_sms` report Android grants. Optional `end_call: false` means real calls must be ended on the Sender. An absent field preserves legacy behavior. Optional `incremental_sync` advertises cursor-based sync. Optional `active_call_id` is the current relayed call ID, or an empty string when there is none. |
| Receiver | `call_answer` | `id` of a ringing call |
| Receiver | `ring_presented` | `id` of a real incoming call accepted by the receiver's call UI or alert, when advertised by the Sender |
| Receiver | `call_end` | `id` of a ringing, active or requested call |
| Receiver | `call_dial` | `id` (new UUID), `address`, optional `sim` (a callable subscription ID in `sim_routes`) |
| Receiver | `call_dtmf` | Active call `id`, `digit` (one of `0`–`9`, `*`, `#`). For a managed call, the Sender uses Telecom DTMF. Otherwise, send only when `audio_start` advertises `dtmf: true`. |
| Receiver | `call_resume` | `id` of the interrupted active call, `audio` (`"1"` if the audio session is retained) |
| Android | `call_resumed` | `id`, `audio` (whether the retained audio stream resumed) |
| Receiver | `audio_ready`, `audio_paused` | `id` of the active SIM call. With `audio_route_v2`, include `audio_session` from the offer and a positive `ready_id` for this activation. A pause repeats the activation's `ready_id`. |
| Android | `audio_active` | Sent only with `audio_route_v2`. Includes `id`, `audio_session`, matching `ready_id`, and effective `mode` (`normal` or `redirect`). |
| Android | `call_error` | `id`, `message` |
| Android | `audio_start` | `id`, `key` (Base64, 32 bytes), `uplink` (boolean), optional `audio_pairs` and `dtmf` (booleans). |
| Android | `audio_stop` | `id`, optional `message`, and `audio_session` when ending a version 2 attempt. |
| Receiver | `sms_send` | `id` (new UUID), `address`, `body`, optional `sim` (an active subscription ID in `sim_routes`) |
| Android | `sms_result` | `id`, `sent` (boolean), optional `message` |
| Receiver | `sms_status` | Original `sms_send` `id`, when capabilities include `sms_status: true` |
| Android | `sms_status` | Original `id`, `state` (`pending` or `unknown`). A known final outcome is returned as `sms_result`. |
| Android | `unpair` | `id` (new UUID). Sent only to a peer that advertised `unpair: "1"` in its authenticated `ready`. |
| Receiver | `unpair_ack` | Matching `id`, sent after removing the saved pairing and clearing its synced data. |

An SMS object has string `id`, `address`, `body`, numeric `date` and `direction` (`in` or `out`). A contact object has string `id`, `name` and string-array `numbers`. Call states are `ringing`, `active` and `ended` with one ID per observed call. An empty call address means the number was unavailable.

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


With `audio_route: true`, a receiver with an active two-way audio engine can signal readiness even while muted. Version 2 applies when the Receiver sends `audio_route_v2: "1"` in authenticated `ready` and the Sender advertises `audio_route_v2: true`. The Sender includes a new positive `audio_session` in each real `audio_start` offer. The Receiver checks its playback engine and first microphone buffer, then sends `audio_ready` with a `ready_id` that increases within that session. The Sender verifies the telephony mode and capture and injection streams, then sends `audio_active` before queuing live media. The Receiver transfers audio only after the matching confirmation. A pause clears that activation; a new readiness ID is required to activate the same offer again. Legacy peers continue using the call ID alone.

### Direct Wi-Fi media

A pinned-media Sender includes `audio_media` in the authenticated `audio_start`: `gatt`, `coc` (Bluetooth LE L2CAP credit-based channel), or `wifi`. Hybrid selects a bound CoC when available and otherwise uses GATT. When a v2 Hybrid call loses CoC and the authenticated owner still has working GATT control and audio, the Sender can offer GATT once with the same call ID, a fresh media key and a new `audio_session`. The usual ready/active exchange applies and the new key starts new sequence counters. When recovery is unavailable, including in CoC-only and Wi-Fi-only, the call can continue on the Sender.

A Receiver that supports direct Wi-Fi adds `lan_audio: "1"` to authenticated `ready`. For a real version-2 audio session, the Sender can offer `lan_port` and up to four `lan_hosts` private or link-local IPv4 addresses in `audio_start`. These addresses come from the Sender's Wi-Fi or hotspot interfaces. The Receiver sends UDP probes over its Wi-Fi interface. Bluetooth remains connected for alerts and control during the call.

A Receiver that supports updates to the Sender's addresses also adds `lan_audio_refresh: "1"` to authenticated `ready`. The Sender includes a positive `lan_revision` in `audio_start` for this Receiver. When its Wi-Fi or hotspot endpoints change, it sends `audio_lan` over BLE with the same call `id` and `audio_session`, a higher `lan_revision`, and the current `lan_hosts` and `lan_port`. An empty `lan_hosts` array with no `lan_port` clears the direct route. The Receiver applies only newer offers for the current session and keeps the existing key and sequence counters.

A probe is byte `06` followed by an audio-shaped AES-GCM packet using the call key, independent sequence counters and nonce directions 3 (Sender) and 4 (Receiver). Its plaintext is two unsigned, big-endian 64-bit values. The first is a positive local monotonic timestamp in milliseconds. The second echoes the peer's timestamp, or is zero before a response. The Receiver probes about every 150 ms. The Sender echoes the Receiver's timestamp and accepts the return echo for a challenge sent to the same endpoint. An echo confirms a path for at most 650 ms measured from the original local probe. Neither side compares its clock to the peer's clock.

Pinned Wi-Fi carries all media over authenticated UDP. Bluetooth provides control. Both directions use Opus with the Android Receiver. An iPhone advertising `lan_pcm_10: "1"` can receive `lan_pcm_10: true` in its offer. With that capability the Sender sends 10 ms blocks of 48 kHz mono PCM16 for iPhone playback and the iPhone sends 20 ms Opus microphone packets over UDP. If Wi-Fi cannot carry the call, the Sender restores local audio.

#### Incoming Hybrid calls with Wi-Fi preparation

A receiver supporting incoming Wi-Fi preparation adds `lan_audio_prepare: "1"` to its authenticated `ready`. For an eligible ringing call in Hybrid, the Sender may send `audio_prepare` after the ringing state. It contains the call `id`, LAN hosts and port, and a one-use 32-byte probe key. Both peers run the same authenticated UDP round trip during ringing. The preparation carries probes only. The offer is optional, uses the bulk control queue, and is dropped if the call leaves ringing before transmission begins.

Hybrid opens the existing Bluetooth audio path without waiting for Wi-Fi. If the matching receiver already has fresh Wi-Fi proof when audio begins and still has it when the audio offer is sent, the Sender can select `wifi` with `lan_prepared: true` in `audio_start`. Both peers reuse the prepared socket and probe state and use the fresh `audio_start` key for voice. Prepared calls use Opus with Bluetooth-compatible packet sizing. A Bluetooth offer discards the preparation. Loss of the prepared path before receiver activation starts the existing Hybrid Bluetooth retry. Preparations expire at the end of the call or within about a minute. Explicit media locks and legacy receiver behavior use their existing paths.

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

Fixed values for interoperability tests are in [protocol-v1.json](../tests/protocol-v1.json), including audio packets in both directions. Its predictable QR secret and audio key are for tests only.

### SMS deletion and declining a call with an SMS

A sender advertises `sms_delete: true` only when the owner has enabled deletion and Android grants SMS provider write access. A receiver sends `sms_delete` with a request ID and up to 50 `items` of `{id, row?}`. The sender verifies each SMS ID against the inbox or sent row before deleting it. If the receiver does not know the provider row yet, the sender accepts only a unique matching ID in the synced SMS history. An `sms_delete_result` with the same request ID lists confirmed IDs in `applied`. Unconfirmed items remain visible on the receiver.

A Receiver advertises `sms_tombstones: "1"` in authenticated `ready` to receive confirmed deletions during sync. With SMS sharing enabled, the Sender can send `sms_deleted_batch` for the same snapshot `id` before `sync_end`. Each `ids` array has up to 100 lowercase hexadecimal SMS IDs, with a total of up to 5,000 IDs in the snapshot. Apply the deletions when committing that snapshot. Older Receivers receive no deletion batches.

A sender advertising `call_decline_sms: true` accepts `call_decline_sms` with the ordinary SMS request ID, a ringing call ID in `call`, and the reply in `body`. The sender derives the recipient and SIM from the actual call. After the call is declined, the ordinary `sms_result` and `sms_status` messages report the reply's outcome. Reactions are ordinary SMS, using the same English action phrase and curly-quoted original message on both receivers.

### Scheduled SMS

When `sms_workflow` is `1` and `sms_schedule` is true in `capabilities`, a Receiver can send `sms_schedule` with `id`, `address`, `body`, `at` as Unix epoch milliseconds, and optional `sim`. `sms_schedule_list` takes a request `id`. `sms_cancel` takes a request `id` and `schedule`, the ID of an existing scheduled message. The Sender returns `sms_schedule_result` with the matching request `id`, an `ok` boolean, and the current `items` when available. The list includes only schedules belonging to the authenticated Receiver. Receivers can refresh it on `sms_schedule_changed`.
