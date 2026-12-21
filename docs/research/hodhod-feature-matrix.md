# Hodhod 1.19.0 Feature Matrix (Static Reverse-Engineering Extraction)

## Scope, method, and caveats

- Target: decompiled APK `ir.digitaldreams.hodhod` version `1.19.0` from `/tmp/rea-hodhod`.
- Sources inspected:
  - Manifest: `apktool/AndroidManifest.xml`
  - Decoded resources/assets: `apktool/res/values/strings.xml`, `arrays.xml`, layouts, `res/xml`, `assets/`
  - Java: `jadx-src/sources/ir/digitaldreams/hodhod/**` and relevant merged/obfuscated app classes in `jadx-src/sources/ir/tapsell/plus/**`
- Code vs inference:
  - **Observed** = directly present in decompiled bytecode/resource/manifest.
  - **Inference** = labelled explicitly where intent/behaviour is inferred from wiring, missing callers, or obfuscation.
- Important decompilation caveats:
  - Several `ir.tapsell.plus` files are **name-collision merges** from multi-dex extraction (for example `hk.java` contains both AdMob helpers and the bank-balance parser `k()` at line 1152; `gd6.java` mixes preferences and AdMob code). Treat cited methods, not file-wide class identity, as evidence.
  - Some methods failed JADX codegen (e.g. `et0.invokeSuspend` after building the GrowthBook key/value map). Those paths are inferred conservatively.
  - Some resources/strings/layouts are **legacy or dormant** in 1.19.0; these are catalogued separately below rather than counted as active features.
- No proprietary list values, keys, tokens, or identifiers are copied verbatim into this document. Counts and nature are described instead.

---

## 1. Executive summary

Hodhod 1.19.0 is a **default-SMS replacement + anti-spam/ad blocker + SMS banker/stats utility**, with heavy consumer customization and ad/telemetry SDKs.

Highest-parity areas for EZcall (if EZcall is an SMS/communications app):

1. **SMS conversation/thread UI**: dual-SIM send, scheduled SMS, delayed/undoable send, draft save, multi-select actions, folder move, search, contact/call-log integration, delivery/sent reports, failed-message resend, quick reply/RESPOND_VIA_MESSAGE.
2. **Anti-spam/ad blocker**: hardcoded Persian spam classifier (`pb1`), user black/white lists (`WBDB.db`), blocked SMS folder, inbox scan, report/reminder notifications, remote config list hook (stored but no reader found).
3. **Bank/SMS intelligence**: bank map + bank icon matching, balance extraction (`hk.k()`), category metadata in conversation, 15 SMS statistical reports with shareable image.
4. **Default-SMS onboarding/permissions**: default-app prompt, permission gating, autostart/battery/restricted-settings helpers, reboot restoration.
5. **Notification pipeline**: channels, grouped/stacked notifications, mark-as-read action, popup overlay, custom sound/vibration/LED/icon, contact-name hiding.
6. **App lock PIN/pattern**, custom folders, dual-SIM manual override, themes/fonts/backgrounds/bubbles, app-icon aliases.

Lower-priority / likely **do not copy** unless product requires:
- Hodhod's ad monetization stack (Tapsell Plus, AdMob, Adivery), growth experiments, rating/rate-copy campaigns, promotional strings for Telegram channel/charge store/coins/stickers, and legacy dormant coin/sticker/shop flows.
- Weak obfuscation of app lock password (`sec.conf` reversible character transform); if EZcall adds an app lock, use Android Keystore/EncryptedSharedPreferences or a proper hash/KDF.

---

## 2. Manifest components, permissions, SDKs

### 2.1 User-facing activities (`AndroidManifest.xml`)

| Activity / alias | Role / observed behaviour |
|---|---|
| `ThreadsActivity` (+ `ThreadsActivity_Default` launcher alias and 11 disabled themed launcher aliases: HTC, LG, Android, Hangout, Messenger, Galaxy, Sony, Samsung, Huawei, Simple) | Main conversation list / launcher; consumes SMS/MMS conversations, drawer, search, multi-select, ads, update check, rating dialog, lock gate. Aliases switch launcher icon/branding. |
| `ConversationsActivity` | Thread view; SMS send/receive, draft, schedule, dual SIM, summarize, emoji/sticker panel, folders, popup/reply intents (`SEND`/`SENDTO` with `sms`, `smsto`, `mms`, `mmsto`, `sms_body`). |
| `WizardActivity` | Material intro/onboarding: default-app setup, ad-block promo, customization promo, spam scan. |
| `SearchActivity` | Unified search over contacts and threads/messages. |
| `HandleShareListActivity` | External text/plain `SEND` target; forwards intent into `ConversationsActivity`. |
| `FolderListActivity` | Custom/default folders list. |
| `FolderThreadsActivity` | Threads inside a folder (including built-in Blocked and Favorites). |
| `FolderDetailsActivity` | Single saved/moved message detail view. |
| `BlackWhiteListActivity` | Tabs for user blacklist/whitelist numbers; add from manual input or contacts. |
| `ContactPickerActivity` | Multi-select contacts + contact groups + recent call log (subject to permission). |
| `PopupActivity` (+ `DummyActivity` trampoline) | Floating overlay quick-reply popup; pager across queued messages, emoji, summarize, send via SIM1/SIM2, dismiss/delete/mark read. |
| `ShareViaSMSActivity`, `ShareViaSmsManualActivity`, `ShareViaSmsRandomActivity` | Invite/share app via SMS flows; manual and random variants exist. |
| `ShareViaSMSActivity` is nearly empty layout wrapper; manual is active from side menu and rating flows; random is launched by a background action dispatcher (`bg0`) and manifest. |
| `LockActivity` | PIN or pattern lock; set/change/enter modes; lock timer aware. |
| `SetDefaultAndPermissionsActivity` | Hosts `SetDefaultMessagingAppFragment` for default-SMS app + runtime permissions + restricted settings/autostart guidance. |
| `SpamScannerActivity` | On-demand/automatic inbox spam scan and move-to-blocker flow. |
| `SmsStatsActivity` | Rotating 15 SMS statistics reports with charts and share. |
| `CustomizeActivity` | Theme, app color, backgrounds (conversation/threads/popup), font/size, bubble shape, avatar/divider, app icon. |
| `SettingActivity` | Settings hub: notification, security, summarizer, SIM, general, FAQ, report bug, contact, about. |
| `NotificationSettingActivity` | Notification channel/sound/vibration/LED/icon/popup/screen-on/system notification prefs. |
| `GeneralSettingActivity` | Date type (Shamsi/Gregorian), show contact name, send delay, sent/delivery report type, sound, autostart/battery helper. |
| `SecuritySettingActivity` | App lock enable, PIN/pattern, password change, auto-lock duration. |
| `DualSimSettingActivity` | Auto/manual SIM count, operator icon display, telephony diagnostics / "send technical info". |
| `SummarizeSettingActivity` | Enable summarizer + 3 compression levels. |
| `UpdateAppActivity` | In-app/force update screen driven by remote config. |
| `AboutActivity` | App info, version, support/social links, wizard link. |
| `FAQActivity` | Static FAQ text/HTML. |
| `ContactUsActivity`, `ReportBugsActivity` | Compose email via mailchooser (support email, device/OS + crash log for bug reports). |
| `DeveloperPanelActivity` | Hidden diagnostic screen: SIM/telephony internals, crash log, config dump, SMS columns, "send telephony info". |
| `com.soundcloud.android.crop.CropImageActivity` | Image crop for custom wallpaper. |

### 2.2 App services and receivers (`AndroidManifest.xml`)

| Component | Observed behaviour |
|---|---|
| `HodHodCloudMessagingService` | Firebase Messaging push; builds notification with title/body/click_action/image, default channel `Service Center`; stores FCM token in `UserPreferences`. |
| `SendSmsService` | Foreground `shortService`; sends single/multipart SMS via `SmsManager` or dual-SIM dispatch, posts `SMS_SENT`/`SMS_DELIVERED`, shows silent-update progress notification, retries/no-antenna handling. |
| `QuickResponseIntentService` | Handles `RESPOND_VIA_MESSAGE` (`sms/smsto/mms/mmsto`): sends reply via SMS and stores sent message. |
| `SmsReceiver` | Default-SMS `SMS_DELIVER` receiver; extends `MessageReceiver`. |
| `SmsReceiverNoLimit` | Priority-max `SMS_RECEIVED` receiver; runs `pb1.a(...)`, analytics, reminder throttles, schedules scan-inbox; does not appear to abort broadcast. |
| `MessageReceiver` | Core SMS delivery handling: spam check; non-spam inserted via `ns.f`; spam stored in custom Blocked folder; tracks spam when Hodhod default. |
| `MmsReceiver` | Declared for WAP push MMS, but `onReceive` is a no-op in decompilation. |
| `SmsScheduleReceiver` | Alarm receiver for scheduled messages; sends via `SendSmsService` and removes schedule DB row after attempt. |
| `SmsSentReceiver` (+ nested `ResendClickListener`) | Updates `message_details`/SMS provider status, retries, failure notification with "Send again", sent report sound/toast. |
| `SmsDeliveryReceiver` | Updates delivery status, delivery report toast/notification. |
| `ResendFailedMessageReceiver` | Re-sends failed message from notification action. |
| `BootCompletedReceiver` | On boot/quickboot: restores scheduled messages (`dh5.r`), restores SMS notifications/state (`d92`), re-arms weekly stat alarm (`b61.a`). |
| `ScanInboxForSpamReceiver` | Delayed inbox scan for spam; launches `SpamScannerActivity` auto-scan when a baseline scanner notification exists. |
| `SpamTooMuchReceiver` | Notification reminding user about unread/total blocked spam; opens Blocked folder. |
| `ShowStatReceiver` | Weekly-ish stats-ready notification; opens `SmsStatsActivity`. |
| `IconChangeReceiver` / `SetNewIconReceiver` | Icon-switch flow; `SetNewIconReceiver` enables matching launcher activity alias and persists icon/postfix. |
| `AppUpdateReceiver` | `MY_PACKAGE_REPLACED` / legacy `PACKAGE_REPLACED`; post-update migration/setup (`d9.a`). |
| `SmsNotificationManager$NotificationButtonListener` | Handles "ReadAll"/"Mark read" notification action: marks all unread SMS read, clears notifications, finishes popup. |
| `SmsNotificationManager$NotificationButtonCopyOtpListener` | Handles external `CopyOTP` broadcast: copies `otp` extra, toasts, marks thread read, closes system dialogs. **No sender/addAction for `CopyOTP` was found in current decompiled builders** (dormant/legacy or unrecovered path). |

### 2.3 Permissions (`AndroidManifest.xml`)

| Group | Permission(s) | Observed reason |
|---|---|---|
| SMS/phone | `READ_SMS`, `WRITE_SMS`, `SEND_SMS`, `RECEIVE_SMS`, `READ_PHONE_STATE`, `READ_PRIVILEGED_PHONE_STATE`, `READ_CALL_LOG` | Read/store/send SMS, default SMS role, dual SIM/telephony, recent contacts in picker, call log-based contact suggestions. `READ_PRIVILEGED_PHONE_STATE` is a privileged permission normal apps cannot obtain. |
| Contacts | `READ_CONTACTS` | Contact names/avatars/groups in threads and picker. |
| Notifications/vibration | `VIBRATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK` | Message alerts, reminders, report notifications; wake for background delivery/scheduling. |
| Storage | `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE` | Legacy DB migration `/sdcard/.2d/.hodhod/databases/HodHod_Database`, custom wallpapers/crop, stats share image via MediaStore. |
| System/background | `RECEIVE_BOOT_COMPLETED`, `FOREGROUND_SERVICE`, `SYSTEM_ALERT_WINDOW`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `GET_TASKS`, `SET_ALARM` | Restore schedules after boot, foreground send service, popup overlay, battery/autostart helpers, alarm scheduling. |
| Network/ads/telemetry | `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `com.google.android.gms.permission.AD_ID`, `ACCESS_ADSERVICES_*` | Ads/analytics/GrowthBook, IP/country lookup, ad IDs. |
| Launcher/badge/OEM | `com.android.launcher.permission.INSTALL_SHORTCUT`, many Samsung/HTC/Sony/Huawei/Honor/OPPO/vivo badge permissions, `oppo.permission.OPPO_COMPONENT_SAFE`, Huawei component permission | Launcher shortcuts/badges, OEM autostart/restricted-settings helpers. |

### 2.4 Bundled SDKs / telemetry / monetization observed

| SDK/feature | Evidence | Observed behaviour |
|---|---|---|
| Google Mobile Ads / AdMob + UMP consent | Manifest `com.google.android.gms.ads.*`, `HodHodApplication.initAdNetworks`, ads in threads/conversation/popup | Native ad placements; consent/tracking permissions; ad IDs are hardcoded/remote config. |
| Tapsell Plus | `HodHodApplication`, `TapsellPlus.initialize`, `SmsThreadsFragment`, `ConversationsActivity`, `PopupFragment` | Ad mediation/native ads; remote config selects platform. |
| Adivery | Manifest, `HodHodApplication`, ad holders | Alternative Iranian ad network. |
| AppMetrica | `HodHodApplication.initAppMetrica` | App analytics/crash/telemetry activation. |
| Firebase Analytics | `HodHodApplication.updateUserProperties`, `j3.y`, `r64` analytics event helpers | Sends events such as `received_message`, `sent_message`, `AnalyticsEvent`, `wizard_view`, `update_app`, `active_user`, `shared_hodhod`, `bank_message_view`, `ad_clicked`, `growthbook_experiment_viewed`. |
| Firebase Crashlytics / Sessions / Installations / Messaging / Remote Config | Manifest services/providers, `initRemoteConfig`, `HodHodCloudMessagingService` | Crash logging, session/install IDs, push messaging, remote config map. |
| Fabric API key meta-data (legacy) | Manifest `io.fabric.ApiKey` | Legacy Crashlytics/Fabric key remains packaged. |
| GrowthBook | `com.sdk.growthbook.*`, `et0`, `cq0`, prefs `growthbook_config` | Feature/config fetch with user `id=deviceType/appVersion` attributes; persists config map through `AppConfigPreferences`. Host `cdn.growthbook.io`. |
| IP geolocation (`iplist.cc`) | `e30` Retrofit base URL, `gz0` `GET /api`, `zr1`, `ThreadsActivity.updateIpGeoLocation` | Periodic (about weekly) IP/country check; `UserPreferences.userCountryCode` default `"IR"`. Exact response persistence path partly obfuscated/unclear. |
| Support/rate/update links | Strings, `AboutActivity`, `UpdateAppActivity`, `l42`, `ey`, `xq1` | Cafe Bazaar app page, Telegram support/group/channel, email, website. |
| `io.appmetrica` preload provider, Adivery Sentry DSN | Manifest | Third-party telemetry/config remains in manifest. |

---

## 3. Feature matrix

### 3.1 Core SMS/MMS messaging

| Feature | User-visible behaviour | Implementation evidence | Relevant to EZcall? | Suggested EZcall approach |
|---|---|---|---|---|
| Default SMS app + launcher entry | App can be set as default SMS app; launcher shows conversation list; deep links for `sms:` and MMS intents open app. | `AndroidManifest.xml` aliases + filters; `SetDefaultMessagingAppFragment`; `ThreadsActivity` | Yes — core parity if EZcall handles SMS. | Implement default-SMS role flow and `Telephony` intent filters only if EZcall owns SMS; otherwise deep-link to system/SMS component cleanly. |
| Conversation list | Lists SMS/MMS threads with contact name/avatar/initial, last message snippet, unread indicator, pin, ad slot, swipe/long-press actions, multi-select delete/blacklist/pin. | `ThreadsActivity`, `SmsThreadsFragment`, `ThreadsAdapter`, `NormalThreadViewHolder`, `res/layout/item_thread.xml`, `strings.xml` `threads_*` | Yes — core messaging parity. | Use system `Telephony` thread query/repository with stable IDs; support pin/multi-select/swipe destructive actions with Undo/confirm; avoid ad row unless needed. |
| Conversation view | Shows message list, contact header/call button, send box, SMS char/part counter, dual-SIM send, attach menu, summarizer, emoji/sticker panel, draft save, default-app warning, error states. | `ConversationsActivity`, `ConversationAdapter`, `ConversationViewModel`, `res/layout/act_conversation.xml` | Yes — core messaging parity. | Adopt modern RecyclerView/Paging/Compose equivalent; preserve SMS part counter, draft saving, failed send retry, dual-SIM affordance. |
| SMS receive & store | Non-spam SMS inserted into system SMS inbox; spam intercepted when Hodhod default and stored in Blocked folder DB. | `MessageReceiver.handleNewMessage`, `ns.f`, `xm0` (DB) | Yes, if blocker exists. | Separate “receive to system inbox” vs “filtered/blocked local store”; never silently lose an SMS; consider user-visible quarantine folder. |
| Send SMS / multipart / dual SIM | Sends via selected SIM using `SmsManager` (single/multipart), foreground service, sent/delivered pending intents, retry counter, no-antenna toast/notification retry. | `SendSmsService`, `SmsSentReceiver`, `SmsDeliveryReceiver`, `bz2.t/s`, `strings.xml` `error_message_sending_failed_because_of_no_antena` | Yes — strong parity. | Use `SmsManager` with subscription-aware APIs (`SubscriptionManager`/`SmsManager.createForSubscriptionId`), foreground service, explicit per-part result handling. |
| Delayed send / undo send | Optional 1–5s delay before sending; spinner shown on message; user can cancel send. | `GeneralSettingActivity` (`key_delay_send`, `key_delay_send_time`), `ConversationAdapter` (`PW_DelaySendMessage`), `c0`, `ConversationsActivity.nextSendQueueItem` | Yes — good UX parity. | Implement brief undo window in UI before handing to `SmsManager`; persist “sending” optimistic state; cancel queued job cleanly. |
| Scheduled SMS | Compose -> date/time picker -> saved in `shedule` table -> `AlarmManager` -> `SmsScheduleReceiver` -> `SendSmsService`; restored after reboot; preview shown in compose screen; editable/deletable. | DB `shedule` (`xm0.java:922,938,960`), `ConversationsActivity.sendMessage`, `SmsScheduleReceiver`, `dh5.r`, `BootCompletedReceiver` | Yes — high-value parity. | Use WorkManager/AlarmManager with exact-alarm fallback, store schedules in local DB, restore on boot/timezone change, notify if permission prevents exact alarms. |
| Sent/delivery reports | Settings choose toast vs notification for sent and delivery reports; sound on send if enabled; delivered/sent status icons in bubbles. | `GeneralSettingActivity` (`sent_state`, `sent_report_type`, `delivery_state`, `delivery_report_type`), `SmsSentReceiver`, `SmsDeliveryReceiver`, `b92` channels | Yes. | Decouple sent vs delivered settings; use notification channels, request delivery reports only if carrier supports. |
| Failed send recovery | Failure notification with “Send again” action; optional auto-retry toast and local message status update. | `SmsSentReceiver` (`ResendClickListener`, `ResendFailedMessageReceiver`), strings `title_send_again`, `error_problem_with_sending_*` | Yes. | Store failed state and expose retry action in conversation and notification; cap retries (Hodhod counts attempts). |
| Quick reply / Android auto reply | Handles `RESPOND_VIA_MESSAGE` service; sends reply and stores it as sent. | `QuickResponseIntentService`, manifest `SEND_RESPOND_VIA_MESSAGE` | Yes — system integration. | Support `RESPOND_VIA_MESSAGE` for notification/auto replies, using default SIM or user-selected SIM. |
| SMS/MMS sharing targets | Receives `ACTION_SEND` text/plain; opens conversation composer; also handles `SENDTO`/`sms_body`. | `HandleShareListActivity`, `ConversationsActivity.readIntents`, manifest filters | Yes. | Accept share text into compose; handle `smsto:`/`sms:` URIs and `sms_body`. |
| MMS | Manifest declares WAP push receiver and MMS conversation URI queries; actual `MmsReceiver.onReceive` is empty and compose flow is SMS-centric. | `MmsReceiver.java`, `ns.y` queries `mms-sms`, no MMS compose/download implementation found | No / low priority unless EZcall does MMS. | Don’t claim MMS parity from Hodhod; if needed, implement proper MMS download/send rather than mirroring empty receiver. |
| Drafts | Drafts saved in system SMS Draft provider; warning dialog on leaving non-empty compose; draft folder in custom folders. | `ConversationsActivity` (`saveDraft`, `showDiscardDraftWarning`), `xm0.onCreate` default folder `draft_default_folder_name` | Yes. | Save draft reliably in system provider or local DB; confirm discard only when not saved. |
| Contact/call-log intelligence | Thread contact names/avatars; linkified message actions (call/SMS/add/view contact/copy/share); recent contacts from call log in picker if permission. | `ew`, `ContactPickerActivity`, `ow` action dialog, strings `message_link_action_*`, `msg_give_call_log_permission` | Yes — useful parity. | Resolve contacts once and cache; offer link/number action sheet; request call-log permission only for recent contacts feature. |
| Contact picker | Multi-select contacts, contact groups, search, selected count; returns JSON to compose/folders/blacklist. | `ContactPickerActivity`, `ContactPickerAdapter` | Yes. | Reuse system ContactsContract picker or custom multi-select with search; handle group membership. |
| Search | Search contacts + SMS threads/messages, highlight/query results; tapping contact/thread navigates to conversation or compose. | `SearchActivity`, `ThreadSearchAdapter`, `strings.xml` `msg_search_*`, `error_no_results_found` | Yes. | Debounced local search over contacts and message bodies; avoid loading all SMS into memory on huge inboxes. |
| Message multi-select actions | In conversation: delete, copy, forward, resend, move to folder, share. In thread list: delete, blacklist, pin. | `ConversationsActivity` + `actionbar_conv_multiselect.xml`, `SmsThreadsFragment` + `actionbar_thread_multiselect.xml` | Yes. | Provide standard contextual action bar; batch operations through repository, confirmation for delete/blacklist. |
| Copy OTP / OTP linkification | Message linkifier detects OTP pattern and shows OTP-styled text; notification receiver supports `CopyOTP` action and `otp_code_copied` toast. Current builder wiring for `CopyOTP` not found. | `ir.digitaldreams.widgets.TextView` patterns via `ow.a`, `SmsNotificationManager$NotificationButtonCopyOtpListener`, strings `message_action_copy_otp`, `otp_code_copied` | Yes — high-value modern parity. | Implement reliable OTP extraction + notification “Copy code” action; do not rely on a dormant receiver-only pattern. |
| Bank/operator message categories | Messages classified into categories (bank, operator, activation, government/tax, missed calls, net recharge, malware etc.) and conversation shows category-specific metadata/icon; bank category gets analytics event. | `pb1.a` + `pb1.j`/`b`/`d`/`e`/`f`, `ConversationsActivity` category fields, `strings.xml` | Maybe — yes if EZcall wants smart SMS. | Start with deterministic Sender-ID + keyword rules; expose category chips/icon and action links; avoid sending SMS content to server. |
| Bank balance extraction | Sums parsed “مانده/موجودی” integer amounts from bank SMS in Total Balance stat; tapping stat chart shows balance toast. | `hk.k()` (`ir/tapsell/plus/hk.java:1152`), `SmsStatsFragment` case `STAT_TYPE_TOTAL_BALANCE`, `o92` | Maybe. | Clearly label as heuristic and local-only; parse currency/amount with locale-aware regex, handle negative/withdrawal vs balance correctly (Hodhod simply sums integers, a correctness limitation). |
| Message details / links | Dialog lists message details + extracted links; link actions for call/SMS/contact/copy/share. | `mb1`, `MessageDetailsAdapter`, `LinksAdapter`, `ow` | Yes — useful. | Use `Linkify`/custom span handling with validated intents; show message metadata (sent/delivered dates, SIM, status). |
| Emoji/sticker panel | Emoji picker via `vanniktech:emoji`; sticker tab exists; `#st:` links stored in message body; sticker-only/text+sticker rendering paths. No sticker assets or download service found in 1.19 assets/assets only show icons/backgrounds/fonts. | `ab0`, `ec2`, `ConversationAdapter.messageHasSticker`, `ConversationsActivity` (`btnAddSticker`, `stickerLink`), `res/layout/activity_popup.xml` | Maybe — emoji yes, stickers likely no. | Build modern emoji picker; only add stickers if EZcall has licensed assets and a sync model. Treat Hodhod sticker resources as legacy unless product asks. |

### 3.2 Spam / anti-advertisement blocking

| Feature | User-visible behaviour | Implementation evidence | Relevant to EZcall? | Suggested approach |
|---|---|---|---|---|
| Anti-spam toggle | Settings/popup “anti-advertisement” service turns blocker on/off; toast confirms; persisted `blocker_state` (default true). | `FolderThreadsActivity` (blocker switch, lines ~553–575), strings `folders_advertisement_messages_block_service_*`, `pb1.a` checks `gd6.j blocker_state` | Yes — core if EZcall has blocker. | Explicit user toggle with clear scope (new SMS only), persisted in settings; don’t default silently aggressive without onboarding explanation. |
| Spam classifier pipeline | Order: service-center `@HodHod` bypass -> user blacklist -> whitelist -> blocker disabled -> hardcoded blocked number (`8585`) -> Persian-script check + “jazireh” -> hardcoded verified number / operator exceptions -> bank -> activation -> government/tax -> net recharge/malware/telecom keywords -> contact lookup -> 10-digit mobile number length rule -> cosine-similarity ML spam score > 0.8. | `pb1.a(context, hour, address, body)` `pb1.java:304-4160`; lists at `:30-260`; ML at `:2674-2945` / duplicated branches | Yes — direct blueprint for SMS spam filtering. | Reimplement as structured rule engine + bounded classifier; preserve white/blacklist precedence; log rule reason for debuggability. Do not copy hardcoded lists verbatim; curate/refresh data. |
| Hardcoded service-center/blocked lists | Numeric service-center whitelist has 1 entry (`8585`); verified/sender whitelist/pattern list has about 137 entries (operators, banks, government, bill/merchant IDs, apps); bank-name→icon map 49 keys; bank Sender-ID→bank map 94 keys; operator map 3 entries (Irancell, MCI, Rightel). | `pb1.java` static fields `c`, `d`, `e`, `f`, `g`; bank assets 39 PNGs in `assets/Icons/banks`, 3 operator PNGs in `assets/Icons/operators` | Yes — maintainable data needed. | Store curated rule data in versioned DB/asset and append remote updates; keep local test fixtures. Do not copy list verbatim. |
| ML classifier | 24-element numeric feature vector compared by cosine similarity against 4 learned vectors; threshold > 0.8 marks `Detected By ML`. Features include presence of URLs/symbols (`* # % ؟ ?`), promo keywords (prize, charge, buy, cost, send, 100, toman, free, membership, code, newline), digit density, length, etc. | `pb1.java:20` `Double[][] a` 4×24; `:2696-2945` feature extraction/cosine; repeated branches `:3061-4159` | Maybe (if EZcall does spam). | Use an on-device model with explainable features + user feedback, or a compact logistic/Naive Bayes model; on-device only for privacy. |
| Black/white list DB | User adds/removes numbers manually or from contacts; blacklisted numbers blocked; whitelisted bypass classification; moves between lists delete opposite type. Tabs in `BlackWhiteListActivity`. | `WBDB.db` `cp2` table `wbcontacts(id,name,phone,type)`; `pb1.c/g/h/i/l`; `WhiteBlackListFragment` | Yes. | Local Room/SQLite table with normalized phone numbers; whitelist always wins over heuristics (after explicit service-center bypass); allow import from contacts. |
| Blocked folder | Spam detected while Hodhod is default goes to built-in Blocked folder (ID 4) in `hodhod.db` rather than system inbox; blocked folder has actions: mark all read, delete all, move to inbox, whitelist sender, enable/disable blocker, open black/white list. | `MessageReceiver.handleNewMessage`, `xm0.onCreate` default `Blocked_default_folder_name` ID `fk2.o=4`; `FolderThreadsActivity` lines ~317–1005; `strings.xml` `folders_*`, `msg_blocks` | Yes — if blocking. | Quarantine in local DB, never delete silently; offer “Move to Inbox”, “Never block sender”, bulk delete; preserve unread counts. |
| Inbox spam scan | Wizard/auto scan checks all inbox messages against `pb1.a`, reports count, then moves detected spam to Blocked folder with progress/cancel; automated delayed scan scheduled from `SmsReceiverNoLimit`. | `SpamScannerFragment`, `ScanInboxForSpamReceiver`, `strings.xml` `wizard_scan*`, `msg_x_spams_detected_in_your_inbox`, `msg_spam_scan_completed` | Yes. | Run scan in background WorkManager with progress; preview before moving; don’t block legitimate transactional SMS; keep idempotent marker so no repeated prompts. |
| Reminder notifications | Periodic reminder to enable blocker/free user from spam; “too many spam” notification with unread/total counts; throttles (e.g. 3 days / 30 min / 4h local-notification limits). | `SmsReceiverNoLimit.handleNewMessage`, `SpamTooMuchReceiver`, `strings.xml` `msg_tired_of_*`, `msg_you_have_x_unread_advertisement_messages*`, prefs `spam_reminder_day_period`, `elapsed_spam_remind_day` | Maybe — notifications can annoy; EZcall should be judicious. | Optional, user-controlled; no nagging default campaigns. |
| Remote blocker list hook | GrowthBook/Remote Config keys `blocker_number_list` and `online_contacts` are synced into `AppConfigPreferences`. No consumer of these getters was found in decompiled 1.19.0 code. | `AppConfigPreferences` fields `q`/`r` (`onlineContacts`, `blockerNumberList`), `et0.java:67-68`, `AppConfigPreferences.k` mapping `:220-250`; grep found no other usage | Maybe (future parity). | If implemented, treat remote lists as signed/versioned config with opt-out and privacy review; avoid silent remote blocklist without transparency. |

### 3.3 Folders, search, and organization

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Default folders | Built-in inbox, sent, drafts, blocked, favorites created at DB creation; folder list icons distinguish inbox/sent/draft/favorite/blocked. | `xm0.java:925-929` IDs 1–5 (`fk2.l`..`p`), `FoldersAdapater.java:50-62`, strings `*_default_folder_name` | Yes. | Map system SMS folders for inbox/sent/draft; custom DB table for blocked/favorites and user folders. |
| Custom folders | Create folder, long-press rename/delete; move/copy messages to folder; folder threads can be moved to another folder/whitelist or removed. “Hide folder” menu exists but handler only shows toast `"Hide_Folder"` (stub). | `FolderListActivity`, `FolderThreadsActivity`, `xm0` CRUD `B/O/c0/b0/b0`, `strings.xml` `folders_*`, `dlg_folders_long_click.xml`; `ui/adapters/folders/c.java:37-39` | Yes — optional. | Implement custom labels/folders as local DB metadata; support rename/delete with confirmation; don’t ship stub actions. |
| Legacy external DB migration | If `/sdcard/.2d/.hodhod/databases/HodHod_Database` exists and internal DB doesn’t, copies it to `hodhod.db`; on API 30+ requires All Files Access and prompts dialog if missing. | `xm0.W` `:25-95`, `xm0.a0`, `FolderListActivity`/`FolderThreadsActivity` permission dialog, strings `msg_access_to_file_description` | No — legacy baggage. | Do not carry over legacy external DB path. If migrating from another app, use scoped storage/SAF import. |

### 3.4 Notifications, popup, and background reminders

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Notification channels | Creates channels: `Messages`, `Messages With Popup`, `Delivery Report`, `Sent Report`, `Stats`, `Reminders`, `Service Center`, `Service Promotions`, `Messages In Call`, `Silent Update`. | `ko6.g/f/l` (`ko6.java:622-671`), `HodHodApplication.initNotificationChannels` ~`:536-548` | Yes — parity/Android best practice. | Use stable channels from day one with clear names; group into message/status/reminder categories; let users override. |
| Notification toggles | Enable/disable notification, popup, show sender name, show message content, screen-on, sound/vibration/pattern, LED color, flash, icon (8 variants), system notification settings shortcut, special permission shortcut. | `NotificationSettingActivity` (`show_notif`, `show_popup`, `show_message_name`, `show_message_content`, `on_screen`, `notif_ring*`, `notif_vibration*`, `notif_led_color`, `notif_flash`, `notif_icon`), layouts `activity_setting_notification.xml`, `dlg_vibrate_options.xml` | Yes — high-value. | Provide notification preferences mirroring Android channels; privacy-friendly defaults (hide content/name on lockscreen option); test DND/silent mode. |
| Grouped notifications / inbox style | Multiple threads -> summary with lines; multiple messages in one thread -> inbox style with count; tap opens thread; mark read action; badge count via ShortcutBadger incl. Xiaomi workaround. | `b92.a/h/i/j` (`b92.java:241-443`) | Yes. | Use `NotificationCompat.MessagingStyle`/groups; mark-as-read PendingIntent; avoid custom messy badge hacks unless needed. |
| Notification behavior during calls/silent | If call state not idle, mutes sound and uses vibrate pattern; respects ringer mode and user sound/vibrate settings; supports “view only” (device locked?) path. | `b92.f` lines ~174–210 | Yes. | Respect `AudioManager` ringer mode and call state; consider notification permission policy. |
| Floating popup / quick reply | Overlay activity (`SYSTEM_ALERT_WINDOW`), shows queued messages pager, contact/date/body, emoji, reply box, summarize button, SIM1/SIM2 send, delete, close, swipe; marks thread read when opened; if no overlay permission posts notification to enable it. | `PopupActivity`, `PopupFragment`, `c92`, `AndroidManifest.xml popup activity/affinity`, strings `request_enable_popup_*` | Maybe — yes if EZcall wants heads-up access from other apps. | Android 10+ use Heads-up notification + RemoteInput inline reply instead of overlay; if overlay desired, make optional and clearly permissioned. |
| Screen-on / wake | Option to turn screen on for new message. | `NotificationSettingActivity` `on_screen`, `b92.h` `new Thread(new v8(context, 4))` | Maybe — privacy/battery. | Avoid screen wake by default; if implemented, use `setTurnScreenOn` only on supported/foreground contexts. |
| Service Center & promotion notifications | FCM pushes posted in `Service Center` or `Service Promotions` channel; optional promotional channel present. | `HodHodCloudMessagingService`, strings `channel_id_service_center`, `channel_id_promotion` | No/marketing. | Use only if EZcall has server push; separate channels and opt-in. |
| Local/reminder notifications | Reminder to enable blocker, stats-ready weekly at 21:00 (Saturday?), spam reminder, default-app reminder, all throttled; tapping opens corresponding screen. | `SmsReceiverNoLimit`, `SpamTooMuchReceiver`, `ShowStatReceiver`, `b61.a` (weekly stat alarm), `strings.xml` `title_app_reminder`, `title_hodhod_stat_report` | Maybe. | Keep notifications user-controlled and disableable; use WorkManager. |
| Incoming message popup when locked | Popup checks overlay + default app; if locked `viewOnly` hides content/name and disables alerting in `b92.f`. | `b92.h/f` `zCanDrawOverlays`, `show_message_name/content`, `PopupActivity` | Yes — privacy. | Always gate lockscreen content behind user setting; avoid leaking OTP/content on lockscreen. |

### 3.5 Bank/operator/category intelligence and stats

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Bank sender identification | Detects bank via Sender-ID map or bank name keyword; resolves bank name + icon asset; used in conversation header and stats. | `pb1.j/b/k` `pb1.java:4163-4406`; `assets/Icons/banks` 39 PNGs; `f` map 94 keys; `e` map 49 keys | Maybe. | Normalize Sender IDs; map to local bank metadata asset; update from versioned data; avoid copying proprietary bank lists verbatim unless licensing allows. |
| Operator identification | Maps sender/body to Irancell/Hamrah Aval/Rightel; 3 operator icon assets; operator name shown in dual-SIM/status if enabled. | `pb1.e/f` `:4210-4260`; `assets/Icons/operators` 3 PNGs; `strings.xml` `cd_operator_name*` | Maybe — low effort if Iranian market. | Simple regex/normalization map; pair with SIM operator name from `TelephonyManager` for UI. |
| Balance extraction | Parses lines containing “مانده”/“موجودی”/“موجودي”, strips non-digits, parses int, sums across saved bank messages for Total Balance stat. | `hk.k` `hk.java:1152`; `SmsStatsFragment` case 14 total balance | Maybe — high user value but tricky. | Prefer structured parser per bank template with confidence + currency; never present a single summed “balance” across unrelated accounts as authoritative; label heuristic. |
| SMS statistics reports (15 rotating types) | Charts + descriptions: sent/received count (SMS/word/letter), favorite contact (SMS/word/letter), most repeated word/letter, elapsed time, blocked word/letter, send cost estimate, peak received/sent hours, total balance, favorite bank; share report as PNG. | `jb2` enum 15 types; `SmsStatsFragment` cases 1–15; `fb2` subclasses (`cb2`, `ab2`, `bb2`, `ib2`, `za2`, etc.); share via MediaStore (`SmsStatsFragment:637-646`) | Maybe — nice-to-have. | If parity needed, implement local aggregation in repository/background worker; provide privacy note and opt-in share; cost estimate is hand-wavy (`length` heuristic) so EZcall should use actual carrier/telephony data or label as estimate. |
| Bank message view analytics | When opening bank-category conversation, logs duration/bank name/number to analytics. | `ConversationsActivity.sendBankMessageViewAnalytics` / `setupBankMessageViewAnalytics` | No — telemetry privacy risk. | Don’t log SMS content/phone/bank metadata; aggregate locally only if analytics is explicitly opted in. |

### 3.6 Conversation composer features

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Message summarizer (“خلاصه ساز”) | Button in compose/popup shortens long SMS so it fits fewer SMS parts; 3 levels: remove spaces between symbols, shorten structure, aggressively collapse words/letters; warns if message already one part or cannot digest; undo. Deterministic text compression, not AI. | `SummarizeSettingActivity` (`enable_summarize`, `summarize_level`), `nb1.a(level,text)` `nb1.java:18-300`, `ConversationsActivity` `z.java`, `PopupActivity` summarize callback | Maybe — differentiated. | If needed, implement transparent SMS-segment optimizer (show before/after + estimated parts); avoid random character deletion that makes Persian unreadable; offer preview. |
| Text counter / SMS parts | Shows `(len/parts)` counter, warns one-part/too long, multipart send. | `ConversationsActivity` `tvSmsCounter`, `SmsManager.divideMessage`, `nb1.a` | Yes. | Show segment count using GSM/UCS-2 rules and encoding; warn when Unicode changes encoding. |
| Attach/plus panel | Plus panel currently shows two actions: scheduled message and share contact (into message text). | `PlusViewFragment` hardcoded `"پیام زماندار"`, `"ارسال مخاطب"`, icons `ic_schedule.png`, `ic_share_contact.png` | Yes. | Provide schedule + insert contact + attachments; keep panel extensible. |
| Send contact card | Contact picker -> inserts `Name:\nNumber` text into message. | `ConversationsActivity.onActivityResult` request code 6, `PlusViewFragment` | Maybe. | Use `vCard` or plain text option; avoid duplicated names/numbers. |
| Self-destruct / timed message | UI residues (`rl_self_destruct_preview`, `iv_self_destruct_preview`) but no active compose path found; do not count as active. | `act_conversation.xml` ids; `strings.xml` `threads_x_timed_message`; no timer send implementation found | No (legacy/layout leftover). | Ignore unless product asks. |
| Stickers | Sticker panel/layout strings/assets flow remain but no sticker asset pack or server download in APK; plus view no longer exposes sticker purchase. | `strings.xml` `stickers_*`, layouts `frag_stickers.xml`, `act_stickers.xml`; `plus` classes `ec2`, `ab0`; no sticker files under `assets/` | No. | Ignore unless implementing licensed sticker feature from scratch. |
| Forwarded/shared messages | Multi-select share/forward; link/number action share; invite share. | `ConversationsActivity` `rl_forward`, `rl_share`, `ow`, `l42` | Yes — basic sharing. | Use system share chooser with plain text; preserve message timestamp/contact when forwarding if useful. |

### 3.7 Customization / themes / lock

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Built-in themes | 24 named themes (sun, modern, sport, cinema, waves, romantic, plants, hearts, colorful, nature, sky, girlish, purple, deep sea, teddy, golden, forest, dream, love, wood, 2017, jasmine, lake, rose) with colors/backgrounds; coverflow chooser. | `HodHodApplication` theme initialization (~`:300-500`), `eh2.b`, `ch2`, `strings.xml` `theme_*`; assets `Backgrounds` 33 JPGs | Maybe — polish, not core. | If EZcall has themes, use tokenized Material color schemes and bundled compressed backgrounds; avoid shipping dozens of legacy JPGs. |
| App color / accent | Color picker for primary/secondary/accent/text colors; persisted as JSON in `app_theme_color`; `eh2` derives title/status colors. | `CustomizeActivity`, `eh2.c/g`, color pickers, `tr` | Maybe. | Prefer dynamic Material 3 color schemes; store theme enum/JSON. |
| Custom backgrounds | Separate background image/color for conversation, thread list, popup; choose from built-in assets or gallery + crop; choose black/white text overlay; failure toasts if storage unavailable. | `CustomizeActivity.handleCrop`, `qg`, `eh2.h`, prefs `address_conv_background`, `address_thread_background`, `address_popup_background`; strings `customization_problem_with_*`, `error_crop_problem` | Maybe. | Use storage access framework for picking; compress/copy into app cache; handle missing storage gracefully. |
| Font selection & size | 7 font choices (system default, IranSans, Vazir, Dastnevis, Tanha, Khodkar, Gandom) + 5 sizes (small to very very big); persisted `theme_content_font_name`, `font_size`. | `CustomizeActivity`, `FontSelectorAdapter`, `assets/Font/*.ttf` (8 files incl. bold), strings `font_*_name`, `dlg_font_size.xml` | Maybe — localization/branding. | Use bundleable font resources or downloadable fonts; verify Persian glyph coverage/RTL shaping. |
| Bubble shape | 5 speech-bubble styles; persisted `speech_bubble_index`. | `qk`, `CustomizeActivity`, `ConversationAdapter` `KEY_SPEECH_BUBBLE_INDEX`, drawables `bubble_recieve_*` | Maybe. | Use shape drawables/9-patch; test RTL and dark mode. |
| Avatar/divider | Toggle contact avatars and separators; prefs `show_avatar`, `show_divider`. | `CustomizeActivity`, `SmsThreadsFragment`/`ThreadsActivity`, `strings.xml` `msg_display_avatar`, `msg_display_contact_items_separators` | Yes — low effort. | Respect accessibility/compact list settings; default on for phone-like UX. |
| Day/night mode | Custom toggle cycles day/night/auto; `ui_mode2`; `HodHodApplication` forces AppCompat light and uses own palettes. | `NavigationDrawerFragment.Nav_Toggle_Night_Mode`, `eh2` colors, `gd6.j ui_mode2`, `strings.xml` `cd_change_day_night_theme` | Yes. | Use standard `AppCompatDelegate`/`UiModeManager` night mode or Material dynamic dark theme; avoid custom forced-light workaround. |
| App icons | 11 launcher icon aliases: default, Android, Simple, HTC, Samsung, Sony, Hangout, LG, Messenger, Huawei, Galaxy; choosing icon schedules receiver/warning to avoid duplicate icons; persists index/postfix. | `AndroidManifest.xml` aliases, `SetNewIconReceiver`, `IconChangeReceiver`, `vv0`, strings `msg_app_icon*`, `msg_choose_different_icon_*` | Low/no. | Avoid alias-per-OEM hack; provide one adaptive icon. If branding variants required, use proper activity-alias with careful launcher testing. |
| App lock PIN/pattern | Enable lock; choose PIN or pattern; set/change password; re-enter on app start/lock after chosen delay (immediate on leaving/device lock, 20s, 1m, 5m, 1h, 5h); warns reinstall loses password. | `SecuritySettingActivity`, `LockActivity`, `PatternLockView`, `m61`, `HodHodApplication` lock lifecycle, prefs `hodhod_lock`, `key_lock_mechanism`, `security_duration`; `dlg_lock_time_choose.xml` | Maybe — privacy feature. | If implemented, use secure hash/Keystore; lock on background with configurable timeout; handle biometrics as convenience. |
| Lock credential storage | Password stored in `filesDir/sec.conf` JSON, obfuscated by per-char `(char*2)-20` transform; no PBKDF2/Keystore. | `fk2.n/z` `sec.conf`; `LockActivity` compares `key_password` from `fk2.n` | No — do not replicate weak design. | Never copy; use EncryptedSharedPreferences/derived key or hash+salt. |

### 3.8 Settings / dual SIM / system integrations

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Settings hub | List: Notification, Security, Summarizer, SIM settings, General, FAQ, Report bug, Contact, About. | `SettingActivity`, `activity_setting.xml` | Yes. | Standard settings with clear grouping. |
| General settings | Hijri/Shamsi vs Gregorian date (`date_type`), show contact name instead of number (`key_show_contact_name_instead_number`), send delay on/off + 1–5s, sent/delivery report on/off + toast/notification/sound, autostart helper, battery optimization exemption. | `GeneralSettingActivity`, `activity_setting_general.xml`, `strings.xml` | Yes — parity for messaging prefs. | Implement date preference (Jalali/Gregorian), sender display, send delay, report mode, background guidance only when needed. |
| Dual-SIM settings | Auto/manual SIM count, show/hide operator icon in messages, detects SIMs via Telephony APIs (cached), “send technical info” button, shows first/second operator names/status. | `DualSimSettingActivity`, `r71`, `n90`, `o90`, `s90`, prefs `dual_sim_detect_type`, `dual_sim_manual_sim_count`, `show_operator_icon`; strings `msg_*dual_sim*` | Yes — if Iranian dual-SIM use. | Use `SubscriptionManager` APIs (Android 5.1+) directly; offer manual override only when detection fails; avoid storing IMEI/IMSI. |
| Telephony diagnostics | Developer panel exposes brand/model/SDK, dual-SIM detection info, IMEI/IMSI fields (on permitted devices), SIM DB column, telephony service info, crash log, config values, SMS columns, and “send telephony info to server” JSON builder. | `DeveloperPanelActivity` (`fillTelephonyData`, `SendSimDataToServer`), `DualSimSettingActivity.sendSimDataToServer` | No — sensitive data/exposure. | Do not expose IMEI/IMSI or ship hidden diagnostic panel; if telemetry needed, collect minimal non-identifying diagnostics with consent. |
| Support / about / FAQ | App version, website/email/Telegram channel/group/support, FAQ, share app, open wizard, contact form -> email chooser, bug report -> email chooser including device/OS version and `last_crash_log`. | `AboutActivity`, `FAQActivity`, `ContactUsActivity`, `ReportBugsActivity`, `strings.xml` `msg_hodhod_*` | Maybe — support UX. | Basic About/FAQ/support email; avoid third-party app-specific links unless EZcall has equivalents. |
| App update check | Reads remote `update_min_version`, `update_current_version`, `update_title/description/image/url`, `update_min_target_sdk`; shows update button in threads; force-update if min > installed; asks after 24h cooldown for optional current update; opens Bazaar/URL; telemetry event `update_app`. | `AppConfigPreferences` fields `i`–`p`, `ThreadsActivity.checkForUpdate` (`:180-230`), `UpdateAppActivity`, `AppUpdateReceiver` | Maybe. | If EZcall has distribution channel, implement server-side version check respecting store policies; never hardcode store package checks for non-existent stores; add clear defer/skip semantics. |
| Autostart / restricted settings / battery helpers | Dialogs guide user to enable autostart/battery exemption and OEM restricted settings (MIUI etc.); checks `AppSettingPreferences.isAutoStartEnabled` and throttles checks 2 days; opens settings intents for numerous OEM packages. | `ThreadsActivity.showEnableAutoStartDialog`, `SetDefaultMessagingAppFragment.showEnableRestrictedSettingDialog`, `AppSettingPreferences`, manifest `<queries>` OEM packages; strings `auto_start_*`, `msg_enable_autostart_*` | Maybe. | Provide contextual help only after detecting missed messages; link to system battery/notification settings using generic intents; avoid OEM-specific hidden intents as primary path. |
| Onboarding wizard | Intro flow: default SMS + permissions, ad-block scan, customization promo; triggers spam scan and ends in app. | `WizardActivity`, `SetDefaultMessagingAppFragment`, `SpamScannerFragment`, strings `wizard_*` | Yes — if new user onboarding. | Keep onboarding focused: default SMS, permissions, optional blocker scan; skip promotional slides. |
| Rating / growth prompts | Periodic dialog rotates 7 promo/rate/share/contact asks based on `rate_period_time`/`rating_dialog_index`; links to Bazaar rating or Telegram; optional “don’t show again”. | `ThreadsActivity.initRateDialog`, `xq1`, `ey`, `arrays.xml rate_messages*`, prefs `rate_period_time*`, `rating_dialog_index`, `IsRateClicked` | No — growth hack. | Avoid dark-pattern rating/rate prompts; if EZcall wants Play review prompt, use standard in-app review API. |
| Invite feature | Share app link via SMS; manual/random invite screens; invite text includes Bazaar link; message templates/coins/invite-code strings remain from older coin system. | `ShareViaSmsManualActivity`, `ShareViaSmsRandomActivity`, `bg0`, `l42`, `strings.xml` `message_hodhod_invite_alter_x`, `rate_*`; `dlg_invitation.xml` legacy | No/low. | Simple share-app chooser is fine; skip coins/invite-code/referral system unless product requires it. |

### 3.9 Ads, consent, monetization

| Feature | User-visible behaviour | Evidence | Relevant? | Suggested approach |
|---|---|---|---|---|
| Ad platform selection | Remote config `advertise_platform` selects Tapsell/AdMob/Adivery; `advertise_enabled` gates; zone booleans for threads/conversation/popup; `trial_no_ads_days`; manual ad details JSON; ads shown after delay/timing gates (`last_change_ad_time`, etc.). | `AppConfigPreferences` fields `x`,`y`,`z`,`A`,`B`,`C`,`D`; `HodHodApplication.initAdNetworks`; `Settings`/`PopupFragment`/`ConversationsActivity`/`SmsThreadsFragment`/`AdThreadViewHolder` | No — do not copy ad stack unless EZcall monetizes similarly. | If EZcall has ads, use one mediation SDK; keep config remote; respect consent (UMP), ad ID policy, and never mix ads with sensitive SMS content. |
| Ad placements | Native ad row at top of thread list, native ad in conversation toolbar/header, popup ad page; “Sponsored” label; click tracking events; ad deletion settings (“delete all ads” dialog) for popup? | `SmsThreadsFragment.getTapsellAdItem`, `AdThreadViewHolder`, `ConversationsActivity` ad wrapper layouts, `PopupFragment.getTapsellAdItem/getAdiveryAdItem`, strings `cd_ad_*`, `title_sponser` | No. | Avoid unless product explicitly requires; if so, place only in list/empty states, never inline between messages or in SMS content. |
| Ad consent / privacy | Google UMP/consent strings (`are_you_sure`, `yes/no`) from SDK resources; consent storage `dma_consent_settings`, `IABTCF_gdprApplies` etc. in shared prefs from AdMob. | Manifest permissions, `strings.xml`, `MobileAds`/UMP strings from libraries | No (EZcall policy dependent). | If ads/analytics are added, use a proper CMP/consent flow and data-safety disclosures; include privacy policy. |
| Tracking identifiers | Ad ID, Firebase installation/session IDs, GrowthBook installation UUID, AppMetrica device info, event analytics. | `AndroidManifest.xml` AD_ID permissions, `growthbook_config` installation_id (`et0.java:44-55`), `UserPreferences` firebase token/id, `HodHodApplication.updateUserProperties`, `AppMetrica` | No — privacy risk. | Collect only necessary identifiers; avoid hardcoded activation keys/DSNs in client; allow analytics opt-out and delete on uninstall/data reset. |

---

## 4. Data storage, preferences, and schemas

### 4.1 SQLite databases

| Database / class | Tables / contents | Evidence |
|---|---|---|
| `hodhod.db` v5 (`ir.tapsell.plus.xm0`) | `FoldersTable(_id, isDefault, folder_name)`; `FoldersContentsTable(_id, folder_id, sms_id, address, body, date, status, sim_id, type)`; `shedule(_id, thread_id, sms_id, sms_uri, status, date, body, address, sim_id)`; `message_details(_id, sms_id, thread_id, recipient_id, status, type, send_date, deliver_date)`. Default folders created at `onCreate`: inbox=1, outbox=2, drafts=3, blocked=4, favorites=5. | `xm0.java:919-960`; CRUD throughout `xm0`; `fk2.l..p` |
| `WBDB.db` v1 (`ir.tapsell.plus.cp2`) | `wbcontacts(id, name, phone, type)` where `type` is `"black"`/`"white"`; `onUpgrade` drops and recreates table. | `cp2.java`; `pb1.m/c/g/h/i/l` `pb1.java:4170-4430` |
| Legacy DB migration | External file `/sdcard/.2d/.hodhod/databases/HodHod_Database` copied to internal `hodhod.db` if present and internal DB absent; API 30+ requires `MANAGE_EXTERNAL_STORAGE`. | `xm0.java:25-95`, `xm0.a0`, strings `msg_access_to_file_description` |
| Other DBs in APK (library/SDK) | `google_app_measurement*.db`, `ads.db`, `OfflineUpload.db`, `app_set_id_storage`, `plus.db`/`vq3.db` references mostly from included SDKs/AdMob/WorkManager/room libraries, not Hodhod core feature DBs. | grep across `jadx-src` / `dex*.strings`; flag as SDK-owned unless proven otherwise. |

### 4.2 SharedPreferences stores (`HodHodApplication.initAppConfigs`, lines ~245–290)

| Store name | Purpose / notable keys |
|---|---|
| `HODHOD_APP_SETTING` (`gd6.j`, also referenced via `ir.tapsell.plus.gd6`) | Main app settings: theme (`ui_mode2`, `app_theme_color`, backgrounds, `theme_content_font_name`, `font_size`, `speech_bubble_index`, `show_avatar`, `show_divider`, `theme_changed`), notification prefs, blocker state, send/schedule settings, lock settings (except credential file), PIN list `pinned_thread_id_set`, onboarding/tip flags, rating/update flags, `sms_stat_index`, alarm/reminder timestamps, `installation_time`, `current/previous_app_postfix_name`, `app_flavor`, etc. |
| `HODHOD_APP_STATIS` (`n30.k`) | Spam counters used for statistics: `spam_counts`, `spam_word_counts`, `spam_letter_counts` (and keys from mixed GA code in same decompiled class may be library artifacts). |
| `HODHOD_APP_DUAL_SIM` (`r71.i`) | Dual-SIM detection cache and operators: `network_operator_1/2`, `sim_operator`, `dual_sim_class`, `sim_varint`, `sim_slot_name_1/2`; also `UserPreferences`/`AppSettingPreferences` store via Kotpref in separate preference files. |
| `HODHOD_APP_THEME` (`r64.h`) | Theme/state prefs referenced through `r64.p` in mixed decompiled class; largely theme/UI helper store. |
| `analytics_preferences` (`eb4.l`) | Analytics event dedup/queue/consent-adjacent app analytics flags (mixed with library code). |
| `growthbook_config` | `installation_id` UUID for GrowthBook attributes; config map persisted via `AppConfigPreferences` (Kotpref-managed prefs). |
| Kotpref stores via `AppConfigPreferences` / `UserPreferences` / `AppSettingPreferences` | Remote config fields, user account type default `"free"`, Firebase instance ID/token (`firebaseInstanceId`/`firebaseToken`), `userCountryCode` default `"IR"`, `isAutoStartEnabled`, `lastAutoStartCheckTime`, `lastIpGeoLocationCheckTime`. |
| `filesDir/sec.conf` | App lock JSON transformed by char code `(char*2)-20`; stores `key_password`. Weak obfuscation only. |
| Other vendor prefs | `admob`, `growthbook_config`, `TapsellPreferences`, `tapsellPlusPreferences`, `emoji-recent-manager`, `com.google.firebase.*`, etc. from SDKs. |

### 4.3 Assets shipped

| Asset group | Observed contents | Notes |
|---|---|---|
| `assets/Backgrounds/` | 33 JPG wallpapers (n-b-*, n-w-*, r-b-*) | Used by built-in themes/custom backgrounds. |
| `assets/Icons/banks/` | 39 bank PNG icons (`b_*.png`) | Referenced by `pb1.b/j` via `file:///android_asset/Icons/banks/<slug>.png`. |
| `assets/Icons/operators/` | 3 operator PNGs (`o_irancell`, `o_hamrahaval`, `o_rightel`) | Referenced by `pb1.f`. |
| `assets/Icons/` misc | `ic_remove_msg.png`, `ic_schedule.png`, `ic_bank.png`, `ic_share_contact.png`, `service_center/hodhod.png` | UI/action icons. |
| `assets/Font/` + `assets/fonts/` | 8 Persian fonts (IranSans regular/bold, Vazir regular/bold, Dastnevis, Gandom, Tanha, Khodkar) plus `fonts/Vazir-Regular.ttf` | Custom typography. |
| `res/raw/` | `brick.mp3`, `whoosh2.mp3`, `sent_report_sound.mp3`, `button_click.mp3` | UI/send report sounds. |
| `res/font/` | `iran_sans_normal.ttf`, `iran_sans_bold.ttf`, `roboto_medium_numbers.ttf` | Base UI fonts. |
| `res/xml` | `network_security_config.xml` (cleartext only allowed for `127.0.0.1`), `image_share_filepaths.xml`, `app_tracker.xml` | No cleartext external domains. |

### 4.4 Network endpoints / config observed (no secrets included)

- Firebase: Analytics, Crashlytics, Remote Config (`firebase-settings.crashlytics.com`, `firebaseremoteconfigrealtime.googleapis.com`, etc.), Messaging/FCM, Installations, Sessions.
- GrowthBook: `cdn.growthbook.io/` API, attributes `id`, `deviceType=Android`, `appVersion=1.19.0`; config keys listed in §5.
- Ad networks: Tapsell (`api.tapsell.ir`, `plus.tapsell.ir`, `gateway-tapsell.pegah.tech`), Google AdMob/DoubleClick, Adivery/Sentry (`sentry.yektanet.tech`), AppMetrica (`app-measurement.com`), `iplist.cc/api`, Cafe Bazaar links.
- Contact/support links: Hodhod Telegram support/group/channel, website, Gmail support address; Firebase project `hod-hod-messenger`; no direct source shows an active REST API for SMS content upload (DeveloperPanel only constructs JSON; see §6 gaps).

---

## 5. Spam rules, parsing, scheduling, and statistics details

### 5.1 `pb1.a(Context, hour, address, body)` observed decision pipeline

Implementation: `ir/tapsell/plus/pb1.java:304-4160` (duplicated control-flow branches due decompiler, same logic).

1. Normalize sender (`bv2.e`), normalize body (`ك→ک`, `ي→ی`, `ؤ→و`, lowercase for checks).
2. If sender contains `@HodHod` -> **not spam** (`Hod Hod Service Center`).
3. If sender in user blacklist (`WBDB.db` type black) -> **spam** (`Black Listed`).
4. If sender in user whitelist (`WBDB.db` type white) -> **not spam** (`White Listed`).
5. If `blocker_state` pref false -> **not spam** (`Disabled Anti Spam`).
6. If sender in hardcoded blocked list (`c`, currently one numeric service `8585`) -> **spam** (`Blocked Number`).
7. If body lacks Persian/Arabic-script characters (regex plus `jazireh` exception) -> **not spam** (`English Sms`).
8. If sender in hardcoded verified/pattern list (`d`, ~137 entries: service numbers, banks, operators, government, merchants) -> **not spam** (`Verified Number`) with matching icon/query metadata where applicable.
9. Special operator exception: sender starts `706` or contains `705` -> **not spam** with `Finish Credit` metadata.
10. Bank detection (`j`): bank name keyword in first ~20 chars and/or Sender-ID in `f` (94 keys) -> category `Bank`, icon asset slug.
11. Activation/OTP detection: keywords `کد فعال سازی`, `فعال سازی`, `کد ورود`, `رمز ورود`, `حساب کاربری`, `activation`, `verify`, `confirmation`, `کد تایید`, etc. (with exclusions and only for non-standard sender) -> category `Activation` (`ACT_SMS`).
12. Other category rules: missed calls (`تماس` + `بی پاسخ`/`از دست رفته`), `آسان پرداخت`, `قبض`+`پرداخت`, `netbarg`, `pps`+`balance`, operator credit, tax (`مودی`+`کد اقتصادی/مالیات`), internet package (`اینترنت`+`پایان`), recharge/package (`recharge successful`, `شماره` patterns), net recharge (`صبانت`, `شاتل`), malware (`qbia.info`), etc. -> metadata `name`/`queryParam`.
13. Contact lookup: if sender matches a device contact -> **not spam** (`From Contact`).
14. Numeric sender length rule: non-Persian sender regex `\+?\d+`, if starts `09` or length conditions -> **not spam** (`Detected By Number Length`).
15. ML score: extract 24 features, cosine similarity against 4 class vectors `a`; if max similarity `> 0.8` -> **spam** (`Detected By ML`).
16. Otherwise **not spam**.

Returned `th0` fields: `a` boolean spam, `b` reason/subcategory, `c` category/display name, `d` matched number, plus metadata JSON used by UI/analytics.

### 5.2 ML feature vector (24 features)

Evidence: `pb1.java:20` fixed 4×24 `Double[][] a`, feature extraction around `:2696-2945`. Observed features include:
- URL/symbol indicators (`*`, `#`, `%`, `؟`, `?`);
- promo/action keyword flags (`قرعه`, `قرعه کشی`, `متولد`, `شارژ`, `خرید`, `هزینه`, `بفرست`, `ارسال`, `صد`, `۱۰۰`, `100`, `تومن`, `تومان`, `پیام`, `رایگان`, `عضویت`, `کد`, newline);
- sender/body digit/length and numeric-bearing properties (vector index 23 holds sender length/number-length derived value).
- Exact weighting/threshold `0.8`; no remote model updates found.

### 5.3 Bank/operator metadata

- `pb1.b(sender)`: looks up sender in `f` (94 sender IDs) -> bank name + icon URI `file:///android_asset/Icons/banks/<slug>.png`.
- `pb1.j(body, sender)`: matches bank name substring in `e` (49 keys) or sender map -> category `Bank`; tries to resolve display name and icon; falls back unknown.
- `pb1.e/f/...`: maps `irancell`, `hamrahaval`, `rightel` and numeric prefixes (`706`, `705`, etc.) to operator names/icons.
- `hk.k(body)`: splits body by newline; first line containing `مانده`, `موجودي`, or `موجودی` -> strips non-digits, parses integer, returns it; else 0. Used in total-balance stats; note simple sum heuristic.

### 5.4 Scheduled messages and send lifecycle

- Compose schedule date/time stored in `shedule` table (`xm0.java:922`) with SMS provider URI/id/thread/address/body/sim.
- `ConversationsActivity.sendMessage` if `IsSchedualedForSending` inserts `shedule`, sets `AlarmManager` exact broadcast at chosen time; invalid/past date marks failed/removes schedule.
- `SmsScheduleReceiver.onReceive` reads extras, calls `SendSmsService` via `send()`; DB row cleaned after send attempt (`xm0.R`).
- `dh5.r(context)` restores scheduled messages after boot; `BootCompletedReceiver` calls it.
- `SendSmsService` foreground notification channel `Silent Update`, splits message via `SmsManager.divideMessage`, selects SIM via `bz2.s/t` (dual-SIM) else default manager, PendingIntents for `SMS_SENT`/`SMS_DELIVERED`.
- Failure path: `SmsSentReceiver` retries with backoff-style attempts via `ResendFailedMessageReceiver`, posts notification with `title_send_again` action; delivery report path via `SmsDeliveryReceiver` uses `delivery_report_type` toast vs notification.

### 5.5 Summarizer (`nb1.a`)

Evidence: `ir/tapsell/plus/nb1.java:18-300`; `SummarizeSettingActivity`; `ConversationsActivity/z.java`; `PopupActivity` callback.

- Only processes messages that divide into >1 SMS part; if one part returns `#OneMessage`.
- Level 1: remove whitespace between certain symbols/letters; level 2: preserve structure while compressing; level 3: aggressively removes/drops letters and spaces, random Gaussian sampling for Persian/English; returns `#CannotDigest` if cannot fit target parts.
- Deterministic but crude/garbled; should be treated as “SMS part optimizer,” not semantic AI summarizer.

### 5.6 Statistics types (`jb2`)

Observed 15 types (`ir/tapsell/plus/jb2.java`):
1. Sent/received SMS count
2. Sent/received word count
3. Sent/received letter count
4. Favorite contact by SMS
5. Favorite contact by word
6. Favorite contact by letter
7. Most repeated word
8. Most repeated letter
9. Elapsed time sending/receiving (estimated from character lengths)
10. Blocked word count
11. Blocked letter count
12. Send cost estimate (heuristic per length/Unicode)
13. Most active received/sent hour
14. Total balance from bank SMS
15. Favorite bank (count by bank)

`SmsStatsActivity` opens `SmsStatsFragment` with saved `sms_stat_index`, cycles stats, chart types (pie/column/line), report date, watermark, share-as-PNG through `MediaStore.Images.Media.insertImage`.

---

## 6. Observed gaps, dead code, and risks

| Gap / risk | Evidence / effect |
|---|---|
| JADX class collisions | `hk.java` mixes unrelated AdMob class code with bank `k()`; `gd6.java` mixes prefs with AdMob; some static classes (`n30`, `r64`, `r71`) have merged library helpers. Do not treat file-level class names as clean single responsibilities. |
| Unrecovered/decompiled-error code | `et0.invokeSuspend` throws unsupported after building GrowthBook map; exact config source chooser/write path partly inferred. `cr4` decompile irrelevant; no guarantee we saw every callback body. |
| `online_contacts` / `blocker_number_list` | Read and persisted from GrowthBook/Remote Config, but **no consumer/read of `AppConfigPreferences.q`/`r` getters found** in decompiled code. Likely future/dormant remote config; not active blocklist behavior in 1.19.0. |
| `CopyOTP` action | Receiver + strings exist (`NotificationButtonCopyOtpListener`, `message_action_copy_otp`, `otp_code_copied`), but no `addAction("CopyOTP", ...)` in current notification builders (`b92`). Treat OTP notification button as legacy/dormant or lost in decompilation; app does linkify OTP patterns. |
| Sticker/coin/shop/market flows | Many strings/layouts remain (`stickers_*`, `market_*`, `msg_charge_store`, `dlg_invitation`, `act_stickers`) but no sticker assets in APK and no active coin/charge-store network client references found. `PlusViewFragment` only has schedule + contact actions. Do not count as active 1.19 feature. |
| `Hide_Folder` | Long-click menu offers Hide Folder, but handler is a stub toast `"Hide_Folder"`. |
| `MmsReceiver` | Declared WAP push receiver is empty no-op; MMS send/download not implemented in this code path. |
| `ShareViaSMSActivity` | Empty wrapper layout; no functional logic. |
| `DeveloperPanelActivity` / `DualSimSettingActivity.sendSimDataToServer` | Build a large JSONObject of device/SIM/telephony data, but decompiled methods show no actual network enqueue/upload call (maybe unrecovered/analytics only). Still a severe privacy red flag if active via hidden path. |
| Lock password obfuscation | `sec.conf` uses reversible char transform `(char*2)-20`, not encryption/hash; warns user reinstall required if forgotten. Not safe to copy. |
| Ads third-party identifiers/keys | Hardcoded ad app IDs, SDK keys, Sentry DSN, Fabric key present; not copied here. Review if any parity component touches ads/telemetry. |
| `READ_PRIVILEGED_PHONE_STATE` + OEM queries | Over-broad manifest permissions and OEM package queries; EZcall should request minimal permissions and avoid privilege-only entries. |
| `allowBackup=false` / no explicit backup/restore | Manifest disables Android backup; no app-level SMS backup/export/restore found (only legacy external DB migration). If EZcall needs backup, design a privacy-preserving opt-in export rather than copying legacy path. |
| Deprecated/unsupported APIs | App targets/compiles SDK 37-ish per manifest, but still uses legacy `SmsManager.getDefault`, hidden badges, `PreferenceManager`, old `Telephony` patterns; EZcall should use modern APIs. |

---

## 7. Recommended EZcall parity plan (actionable)

### Must-have if EZcall is an SMS app
1. **SMS thread/conversation core**: receive/store/send, multipart, dual-SIM selection, delivery/sent states, draft, failed retry, multi-select, search, contact resolution, draft/schedule.
2. **Scheduled SMS** with local DB + alarms + boot/timezone restore.
3. **Notification system**: channels, grouped notifications/inbox style, mark-as-read action, stable PendingIntents, inline reply, privacy-safe lockscreen visibility.
4. **Default-app onboarding + permission gating** (READ_SMS, SEND_SMS, READ_CONTACTS, POST_NOTIFICATIONS; optionally READ_CALL_LOG only for recent contacts).
5. **Spam blocker parity only if EZcall wants it**: deterministic rule engine (whitelist/blacklist precedence, bank/operator/activation recognition, promo keywords, Persian-script gate), local Blocked folder, inbox scan, user-manageable lists; avoid hardcoded lists copied verbatim and avoid server upload of SMS.
6. **Settings**: display name vs number, date calendar, send delay/undo, report mode, notification prefs, font size/theme basics.

### High-value optional
- **Message summary/segment optimizer** with preview and part count (not random corruption).
- **Bank/operator identification + balance heuristic** with transparent “estimated” labels and local-only parsing.
- **Stats dashboard** (subset of 15 types; count/time/contact/blocked) with share image.
- **OTP copy action** properly wired into notification and verified against Android notification action limits.
- **App lock** with modern secure credential storage and configurable timeout.
- **Dual-SIM manual override + operator icon** using `SubscriptionManager`.

### Explicitly skip / replace
- Ad mediation networks + hidden ad keys + aggressive promotional/rating dialogs.
- Coins/invite-code/sticker marketplace, abandoned legacy resources.
- OEM activity-alias icon switching, external-storage DB migration, hidden telephony/IMEI diagnostics.
- Weakly obfuscated `sec.conf` password storage.
- Legacy `iplist.cc` IP geolocation and heavy SDK telemetry unless explicitly required and privacy-reviewed.

---

## 8. Quick file index for follow-up verification

- Manifest: `apktool/AndroidManifest.xml`
- Strings/arrays/layouts: `apktool/res/values/strings.xml`, `arrays.xml`, `res/layout/*.xml`
- Assets: `apktool/assets/{Backgrounds,Icons,Font,fonts}`
- Spam/bank/classifier: `jadx-src/sources/ir/tapsell/plus/pb1.java`, `cp2.java`, `hk.java`, `th0.java`
- DB/folders/schedules: `jadx-src/sources/ir/tapsell/plus/xm0.java`, `ym0.java`, `wm0.java`, `lv1.java`, `fk2.java`
- Threads/conversation/folders: `ir/digitaldreams/hodhod/ui/views/threads/ThreadsActivity.java`, `ui/fragments/SmsThreadsFragment.java`, `ui/activities/ConversationsActivity.java`, `ui/views/folderthreads/FolderThreadsActivity.java`, `ui/activities/FolderListActivity.java`
- Stats: `ir/digitaldreams/hodhod/ui/fragments/SmsStatsFragment.java`, `ir/digitaldreams/hodhod/ui/views/smsstats/SmsStatsActivity.java`, `ir/tapsell/plus/jb2.java`, `f92.java`
- Notifications/popup: `ir/tapsell/plus/b92.java`, `c92.java`, `ko6.java`, `vg1.java`, `ui/views/popup/PopupActivity.java`, `ui/fragments/PopupFragment.java`
- Settings/customize/lock: `ui/views/settings/**`, `ui/activities/CustomizeActivity.java`, `ir/tapsell/plus/eh2.java`, `ui/views/lock/LockActivity.java`, `ir/tapsell/plus/fk2.java`
- Sending/scheduling: `services/SendSmsService.java`, `services/QuickResponseIntentService.java`, `receivers/SmsSentReceiver.java`, `SmsDeliveryReceiver.java`, `SmsScheduleReceiver.java`, `BootCompletedReceiver.java`
- Remote config/telemetry: `data/source/local/AppConfigPreferences.java`, `UserPreferences.java`, `AppSettingPreferences.java`, `HodHodApplication.java`, `ir/tapsell/plus/et0.java`, `cr4`/`cq0`/`wu6` GrowthBook, `e30.java`/`gz0.java`/`zr1.java` iplist
- Ads: `HodHodApplication.java`, `ui/fragments/SmsThreadsFragment.java`, `ui/activities/ConversationsActivity.java`, `ui/fragments/PopupFragment.java`, `ui/adapters/threads/viewHolders/AdThreadViewHolder.java`
