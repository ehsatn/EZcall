//! # EZcall desktop Receiver core (protocol v1)
//!
//! This crate is the Tauri-free runtime that lets the desktop app act as an
//! EZcall Receiver paired with the shipped Android Sender over BLE GATT. It
//! mirrors the protocol v1 wire rules and validation of the Android Receiver
//! (`android/receiver`) and `docs/protocol-v1.md`. There are no Tauri,
//! WebView, audio or platform-permission dependencies in this crate.
//!
//! ## What is implemented
//!
//! - Central-role P-256 handshake with tagged `receiver_hello` selection when
//!   the Sender exposes the receiver-keys characteristic (`...ea15`), mutual
//!   sealed `ready`, rekey/rotation persistence (`rekey: "1"`), and
//!   missed-`ready` candidate fallback.
//! - Authenticated control session (`Session`, strict frame reassembly via
//!   `ezcall_protocol::wire::FrameReader`), `ready`, `capabilities` parsing,
//!   `ping`/`pong`, `sender_status` (battery, network flags, SIM routes,
//!   phone-tools availability as JSON), `sync_changed`, `error`, `unpair`.
//! - Incremental and legacy sync: transactional snapshot staging for
//!   `sync_begin`, `sms_batch`, `sms_deleted_batch` tombstones,
//!   `sms_unread_batch`, `contacts_batch`, `calls_batch`, and `sync_end` with
//!   cursor monotonicity, contact/call-history versions, read floor/ceiling
//!   validation and multi-page `moreSMS` continuation. Interrupted or
//!   malformed pages never commit.
//! - Deterministic SMS, contacts and call-history merge helpers mirroring
//!   Android (`model`), including row-alias replacement, provisional `sent:`
//!   copies, delete receipts, and 5,000-row caps.
//! - SMS mutations: `sms_send`, `call_decline_sms`, `sms_read`/`sms_read_result`
//!   (batched by 50, one retry then pause), `sms_delete`/`sms_delete_result`
//!   (batched by 50, tombstone receipts), pending request timeouts and
//!   `sms_status` recovery after reconnect.
//! - Calls: live `call` state/kind tracking, managed call map and foreground
//!   selection, `call_dial`, `call_answer`, `call_end`, `call_dtmf`,
//!   `call_control` (`hold`/`resume`/`swap`/`take`/`handset`), `ring_presented`,
//!   `call_error`, and `call_resume` after reconnect when `resume_call`.
//! - Recordings: metadata request/parse (`recordings_batch`, errors) and LAN
//!   fetch (`recording_fetch` -> `recording_lan` -> authenticated
//!   `sms_lan_session` TCP transfer with exact plaintext size verification and
//!   chunked AES-256-GCM storage).
//! - Encrypted SQLite vault (`store`) with AES-256-GCM field encryption bound
//!   by table/column/row AAD, recordings chunk encryption, reopen/tamper
//!   detection, pending-SMS persistence and clear-on-unpair.
//! - BLE GATT adapter behind the default `ble` feature (`ble`) using
//!   `btleplug`, plus a test-only `MockTransport` and ATT chunker in
//!   `transport`.
//!
//! ## Deferred / intentionally out of scope
//!
//! - Call audio media (GATT/CoC/Wi-Fi Opus/PCM), WebRTC/internet relay,
//!   audio calibration/diagnostics, and attestation are not implemented; the
//!   Receiver does not advertise audio capabilities.
//! - LAN SMS sync (`sms_lan_v1` / `sync_lan`) and contact writes
//!   (`contact_save`) are not implemented and not advertised.
//! - Scheduled SMS, network/phone-tools commands, call-end confirmation
//!   (`call_end_ack`) and persistent-call ready flag are not implemented or
//!   advertised.
//!
//! ## Public API for the Tauri host
//!
//! ```no_run
//! use ezcall_receiver::{ReceiverConfig, ReceiverEngine, ReceiverEvent};
//! use ezcall_receiver::pairing::PairStore;
//! use ezcall_receiver::store::Vault;
//!
//! # async fn example(vault: Vault, pairs: Box<dyn PairStore>, transport: Box<dyn ezcall_receiver::transport::ReceiverTransport>) -> Result<(), Box<dyn std::error::Error>> {
//! let mut engine = ReceiverEngine::spawn(ReceiverConfig::default(), vault, pairs)?;
//! // Pair by scanning the Android Sender's `xcall:v1:<secret>` QR code, then
//! // connect a BLE (or mock/custom) transport. The engine drives handshake,
//! // ready, capabilities and sync automatically.
//! engine.pair_with_qr("xcall:v1:<43 base64url chars>").await?;
//! engine.connect(transport).await?;
//! while let Some(event) = engine.next_event().await {
//!     match event {
//!         ReceiverEvent::Connected { .. } => {}
//!         ReceiverEvent::Capabilities(caps) => { let _ = caps; }
//!         ReceiverEvent::SyncCompleted { .. } => {
//!             let snapshot = engine.snapshot().await?;
//!             let _ = snapshot.data.messages;
//!         }
//!         _ => {}
//!     }
//! }
//! # Ok(()) }
//! ```
//!
//! ### Construction and pairing
//!
//! - [`ReceiverEngine::spawn`] takes a [`ReceiverConfig`], an opened
//!   [`store::Vault`] (SQLite path + 32-byte vault key supplied by the host)
//!   and a boxed [`pairing::PairStore`] implementation (the app backs this
//!   with its OS keychain). The host should call
//!   [`ReceiverEngine::set_pairing_secret`] or
//!   [`ReceiverEngine::pair_with_qr`] with the Sender's QR secret. The
//!   credential is persisted by the core only after a verified handshake
//!   (with the derived `next` rotation key), matching Android.
//! - [`ReceiverEngine::connect`] accepts any [`transport::ReceiverTransport`]
//!   (use [`ble::connect_sender`]/[`ble::default_adapter`] on desktop). A
//!   dropped connection emits [`ReceiverEvent::Disconnected`]; call `connect`
//!   again with a fresh transport to reconnect and rotate keys.
//! - [`ReceiverEngine::disconnect`] closes the current link.
//! - [`ReceiverEngine::forget_pairing`] clears the paired credential and all
//!   synced data/recordings locally. Sender-initiated `unpair` does the same,
//!   queues `unpair_ack`, emits [`ReceiverEvent::Unpaired`], then disconnects.
//! - [`ReceiverEngine::snapshot`] returns a [`ReceiverSnapshot`] containing the
//!   connection state, capabilities, sender status, messages/contacts/calls,
//!   SMS local state, cursors, pending requests, call recovery state and
//!   recordings metadata. Call `snapshot()` when a [`ReceiverEvent::DataChanged`]
//!   or other event arrives.
//!
//! ### Events
//!
//! [`ReceiverEngine::next_event`] / [`events`](ReceiverEngine::events) yield
//! [`ReceiverEvent`] values: `Connected`, `Disconnected`, `Capabilities`,
//! `SenderStatus`, sync start/completed/failed, `SmsReceived`,
//! `SmsSendPending`/`SmsSendStatus`/`SmsResult`, `SmsReadIssue`,
//! `SmsDeleteResult`, call updates/actions/errors/resume, recordings
//! loading/list/download progress, `Unpaired`, `PairingForgotten`,
//! `DataChanged`, `ProtocolNotice` and `StorageError`. The app should treat
//! `Snapshot` as the source of truth and events as change notifications.
//!
//! ### User actions (capability-gated, typed errors)
//!
//! - [`ReceiverEngine::send_sms`] (`sms_send`; validates normalized address,
//!   non-blank body <= 1,024 UTF-8 bytes, one pending request at a time)
//! - [`ReceiverEngine::decline_call_with_sms`] (`call_decline_sms`)
//! - [`ReceiverEngine::mark_sms_read`] (`sms_read`, batched by 50)
//! - [`ReceiverEngine::delete_sms`] (`sms_delete`, batched by 50)
//! - [`ReceiverEngine::dial`], [`ReceiverEngine::answer_call`],
//!   [`ReceiverEngine::end_call`], [`ReceiverEngine::send_dtmf`],
//!   [`ReceiverEngine::call_control`], [`ReceiverEngine::present_ring`]
//! - [`ReceiverEngine::request_sync`], [`ReceiverEngine::request_recordings`],
//!   [`ReceiverEngine::fetch_recording`], [`ReceiverEngine::read_recording`]
//!
//! All actions check the authenticated Sender `capabilities` and return
//! [`error::ReceiverError`] (`Unsupported`, `Busy`, `InvalidInput`,
//! `NotConnected`, `NotFound`, ...) instead of sending unsupported frames.
//!
//! ### Custom transports and tests
//!
//! The synchronous state machine is [`core::ReceiverCore`]; the async actor is
//! [`engine::ReceiverEngine`]. [`transport::MockTransport`] provides a
//! deterministic Sender peer for host/frontend tests (partial frames,
//! fragmentation, disconnect/reconnect, write chunk limit). [`transport::frame_chunks`]
//! and [`transport::att_payload_limit`] expose the BLE ATT chunking rule.

#[cfg(feature = "ble")]
pub mod ble;
pub mod core;
pub mod engine;
pub mod error;
pub mod events;
pub mod model;
pub mod net;
pub mod pairing;
pub mod store;
pub mod transport;

pub use core::{
    CallControlAction, CallErrorInfo, CallRecoveryInfo, ConnectionState, PendingCallInfo,
    PendingSmsInfo, ReceiverConfig, ReceiverCore, ReceiverSnapshot,
};
pub use engine::ReceiverEngine;
pub use error::ReceiverError;
pub use events::{DisconnectReason, ReceiverEvent, SmsSendState};
pub use pairing::{MemoryPairStore, PairRecord, PairStore, PairStoreError};
pub use store::Vault;
pub use transport::{ReceiverTransport, TransportError};
