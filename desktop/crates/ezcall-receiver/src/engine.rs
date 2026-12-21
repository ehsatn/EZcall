//! Async actor wrapper around [`ReceiverCore`] and a [`ReceiverTransport`].
//!
//! A link task owns the transport, reads TX notifications and writes framed
//! RX control bodies sequentially in ATT-sized chunks. The actor owns the
//! core, vault and pairing store, receives commands from the host, and emits
//! [`ReceiverEvent`]s on an unbounded stream.

use crate::core::{
    CallControlAction, ReceiverConfig, ReceiverCore, ReceiverSnapshot, RecordingFetchJob,
};
use crate::error::ReceiverError;
use crate::events::{DisconnectReason, ReceiverEvent};
use crate::net;
use crate::pairing::PairStore;
use crate::store::Vault;
use crate::transport::{chunks, ReceiverTransport, TransportError};
use ezcall_protocol::wire::frame;
use std::sync::atomic::Ordering;
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};
use tokio::sync::oneshot;

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| i64::try_from(duration.as_millis()).unwrap_or(i64::MAX))
        .unwrap_or(0)
}

enum LinkCommand {
    Write(Vec<u8>),
    Disconnect,
}

enum Input {
    Chunk {
        generation: u64,
        bytes: Vec<u8>,
    },
    Closed {
        generation: u64,
        reason: LinkCloseReason,
    },
    Download {
        request_id: String,
        recording_id: String,
        epoch: u64,
        result: Result<u64, String>,
    },
}

enum LinkCloseReason {
    Local,
    Remote,
    Transport(String),
}

struct LinkHandle {
    generation: u64,
    commands: UnboundedSender<LinkCommand>,
}

async fn write_body(
    transport: &mut dyn ReceiverTransport,
    body: &[u8],
) -> Result<(), TransportError> {
    let framed = frame(body).map_err(TransportError::from)?;
    let max_write = transport.max_write_len().max(1);
    for chunk in chunks(&framed, max_write) {
        transport.write_chunk(chunk).await?;
    }
    Ok(())
}

async fn run_link(
    mut transport: Box<dyn ReceiverTransport>,
    mut commands: UnboundedReceiver<LinkCommand>,
    input: UnboundedSender<Input>,
    generation: u64,
) {
    loop {
        tokio::select! {
            command = commands.recv() => {
                match command {
                    Some(LinkCommand::Write(body)) => {
                        if let Err(error) = write_body(transport.as_mut(), &body).await {
                            let _ = input.send(Input::Closed {
                                generation,
                                reason: LinkCloseReason::Transport(error.to_string()),
                            });
                            break;
                        }
                    }
                    Some(LinkCommand::Disconnect) => {
                        let _ = transport.disconnect().await;
                        let _ = input.send(Input::Closed {
                            generation,
                            reason: LinkCloseReason::Local,
                        });
                        break;
                    }
                    None => {
                        let _ = transport.disconnect().await;
                        break;
                    }
                }
            }
            read = transport.read_chunk() => {
                match read {
                    Ok(Some(bytes)) => {
                        if !bytes.is_empty()
                            && input
                                .send(Input::Chunk { generation, bytes })
                                .is_err()
                        {
                            let _ = transport.disconnect().await;
                            break;
                        }
                    }
                    Ok(None) => {
                        let _ = input.send(Input::Closed {
                            generation,
                            reason: LinkCloseReason::Remote,
                        });
                        break;
                    }
                    Err(error) => {
                        let _ = input.send(Input::Closed {
                            generation,
                            reason: LinkCloseReason::Transport(error.to_string()),
                        });
                        break;
                    }
                }
            }
        }
    }
}

type ActionResult<T> = Result<T, ReceiverError>;

enum Command {
    Connect {
        transport: Box<dyn ReceiverTransport>,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    Disconnect {
        reply: oneshot::Sender<ActionResult<()>>,
    },
    SetPairingSecret {
        secret: [u8; 32],
        reply: oneshot::Sender<ActionResult<()>>,
    },
    ForgetPairing {
        reply: oneshot::Sender<ActionResult<()>>,
    },
    Snapshot {
        reply: oneshot::Sender<ReceiverSnapshot>,
    },
    SendSms {
        address: String,
        body: String,
        sim: Option<i64>,
        reply: oneshot::Sender<ActionResult<String>>,
    },
    DeclineCallWithSms {
        call_id: String,
        body: String,
        reply: oneshot::Sender<ActionResult<String>>,
    },
    MarkSmsRead {
        ids: Vec<String>,
        read: bool,
        reply: oneshot::Sender<ActionResult<Vec<String>>>,
    },
    DeleteSms {
        ids: Vec<String>,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    Dial {
        address: String,
        sim: Option<i64>,
        reply: oneshot::Sender<ActionResult<String>>,
    },
    Answer {
        call_id: String,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    EndCall {
        call_id: String,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    Dtmf {
        call_id: String,
        digit: String,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    CallControl {
        call_id: String,
        action: CallControlAction,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    PresentRing {
        call_id: String,
        reply: oneshot::Sender<ActionResult<()>>,
    },
    RequestSync {
        reply: oneshot::Sender<ActionResult<bool>>,
    },
    RequestRecordings {
        reply: oneshot::Sender<ActionResult<String>>,
    },
    FetchRecording {
        recording_id: String,
        reply: oneshot::Sender<ActionResult<String>>,
    },
    RecordingBytes {
        recording_id: String,
        reply: oneshot::Sender<ActionResult<Vec<u8>>>,
    },
}

struct Actor {
    core: ReceiverCore,
    events: UnboundedSender<ReceiverEvent>,
    input_tx: UnboundedSender<Input>,
    link: Option<LinkHandle>,
    next_generation: u64,
    allow_loopback_lan: bool,
}

impl Actor {
    fn drain_core(&mut self) {
        let disconnect = self.core.take_disconnect_requested();
        let outbound = self.core.take_outbound();
        let events = self.core.take_events();
        if let Some(link) = &self.link {
            for body in outbound {
                let _ = link.commands.send(LinkCommand::Write(body));
            }
        }
        if disconnect {
            if let Some(link) = self.link.take() {
                let _ = link.commands.send(LinkCommand::Disconnect);
            }
        }
        for event in events {
            let _ = self.events.send(event);
        }
        while let Some(job) = self.core.take_recording_job() {
            self.start_recording_job(job);
        }
    }

    fn start_recording_job(&self, job: RecordingFetchJob) {
        let input = self.input_tx.clone();
        let allow_loopback = self.allow_loopback_lan;
        tokio::task::spawn_blocking(move || {
            let RecordingFetchJob {
                request_id,
                recording_id,
                offer,
                mut writer,
                cancel,
                epoch,
            } = job;
            let result = match net::fetch_recording_blocking_cancellable(
                &offer,
                &mut writer,
                allow_loopback,
                &cancel,
            ) {
                Ok(total) if total == offer.bytes && !cancel.load(Ordering::Relaxed) => {
                    match writer.finish() {
                        Ok((_, bytes)) => Ok(bytes),
                        Err(error) => Err(error.to_string()),
                    }
                }
                Ok(_) => {
                    writer.abort();
                    Err("recording transfer cancelled or size mismatch".to_owned())
                }
                Err(error) => {
                    writer.abort();
                    Err(error.to_string())
                }
            };
            let _ = input.send(Input::Download {
                request_id,
                recording_id,
                epoch,
                result,
            });
        });
    }

    fn handle_command(&mut self, command: Command) {
        match command {
            Command::Connect { transport, reply } => {
                if self.link.is_some()
                    || self.core.snapshot().connection != crate::core::ConnectionState::Disconnected
                {
                    let _ = reply.send(Err(ReceiverError::AlreadyConnected));
                    return;
                }
                if let Err(error) = self
                    .core
                    .on_transport_connected(transport.receiver_keys_present())
                {
                    tokio::spawn(async move {
                        let mut transport = transport;
                        let _ = transport.disconnect().await;
                    });
                    let _ = reply.send(Err(error));
                    return;
                }
                let generation = self.next_generation;
                self.next_generation = self.next_generation.wrapping_add(1);
                let (command_tx, command_rx) = unbounded_channel();
                let input_tx = self.input_tx.clone();
                tokio::spawn(run_link(transport, command_rx, input_tx, generation));
                self.link = Some(LinkHandle {
                    generation,
                    commands: command_tx,
                });
                self.drain_core();
                let _ = reply.send(Ok(()));
            }
            Command::Disconnect { reply } => {
                if let Some(link) = self.link.take() {
                    let _ = link.commands.send(LinkCommand::Disconnect);
                    self.core.on_link_closed(now_ms(), DisconnectReason::Local);
                    self.drain_core();
                }
                let _ = reply.send(Ok(()));
            }
            Command::SetPairingSecret { secret, reply } => {
                let result = self.core.set_pairing_secret(secret);
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::ForgetPairing { reply } => {
                if let Some(link) = self.link.take() {
                    let _ = link.commands.send(LinkCommand::Disconnect);
                }
                let result = self.core.forget_pairing(now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::Snapshot { reply } => {
                let _ = reply.send(self.core.snapshot());
            }
            Command::SendSms {
                address,
                body,
                sim,
                reply,
            } => {
                let result = self.core.send_sms(&address, &body, sim, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::DeclineCallWithSms {
                call_id,
                body,
                reply,
            } => {
                let result = self.core.decline_call_with_sms(&call_id, &body, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::MarkSmsRead { ids, read, reply } => {
                let result = self.core.mark_sms_read(&ids, read, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::DeleteSms { ids, reply } => {
                let result = self.core.delete_sms(&ids, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::Dial {
                address,
                sim,
                reply,
            } => {
                let result = self.core.dial(&address, sim, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::Answer { call_id, reply } => {
                let result = self.core.answer_call(&call_id, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::EndCall { call_id, reply } => {
                let result = self.core.end_call(&call_id, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::Dtmf {
                call_id,
                digit,
                reply,
            } => {
                let result = self.core.send_dtmf(&call_id, &digit, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::CallControl {
                call_id,
                action,
                reply,
            } => {
                let result = self.core.call_control(&call_id, action, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::PresentRing { call_id, reply } => {
                let result = self.core.present_ring(&call_id, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::RequestSync { reply } => {
                let result = self.core.request_sync(now_ms());
                self.drain_core();
                let _ = reply.send(Ok(result));
            }
            Command::RequestRecordings { reply } => {
                let result = self.core.request_recordings(now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::FetchRecording {
                recording_id,
                reply,
            } => {
                let result = self.core.fetch_recording(&recording_id, now_ms());
                self.drain_core();
                let _ = reply.send(result);
            }
            Command::RecordingBytes {
                recording_id,
                reply,
            } => {
                let result = self
                    .core
                    .read_recording(&recording_id)
                    .map_err(ReceiverError::from);
                let _ = reply.send(result);
            }
        }
    }

    fn handle_input(&mut self, input: Input) {
        match input {
            Input::Chunk { generation, bytes } => {
                if self
                    .link
                    .as_ref()
                    .is_some_and(|link| link.generation == generation)
                {
                    self.core.on_bytes(&bytes, now_ms());
                    self.drain_core();
                }
            }
            Input::Closed { generation, reason } => {
                if self
                    .link
                    .as_ref()
                    .is_some_and(|link| link.generation == generation)
                {
                    self.link = None;
                    let reason = match reason {
                        LinkCloseReason::Local => DisconnectReason::Local,
                        LinkCloseReason::Remote => DisconnectReason::Remote,
                        LinkCloseReason::Transport(message) => DisconnectReason::Transport(message),
                    };
                    self.core.on_link_closed(now_ms(), reason);
                    self.drain_core();
                }
            }
            Input::Download {
                request_id,
                recording_id,
                epoch,
                result,
            } => {
                self.core
                    .recording_download_finished(&request_id, &recording_id, epoch, result);
                self.drain_core();
            }
        }
    }
}

/// Handle to the running Receiver actor. Cheap to hold in a Tauri host state;
/// all methods are async commands to the actor.
pub struct ReceiverEngine {
    commands: UnboundedSender<Command>,
    events: UnboundedReceiver<ReceiverEvent>,
}

impl ReceiverEngine {
    /// Spawn the actor. Must be called inside a Tokio runtime.
    pub fn spawn(
        config: ReceiverConfig,
        vault: Vault,
        pair_store: Box<dyn PairStore>,
    ) -> Result<Self, ReceiverError> {
        let allow_loopback_lan = config.allow_loopback_lan;
        let core = ReceiverCore::new(config, vault, pair_store)?;
        Ok(Self::spawn_with_core(core, allow_loopback_lan))
    }

    /// Same as [`Self::spawn`], but opens/loads the vault and pairing store on
    /// Tokio's blocking pool instead of the async worker thread.
    pub async fn spawn_async(
        config: ReceiverConfig,
        vault: Vault,
        pair_store: Box<dyn PairStore>,
    ) -> Result<Self, ReceiverError> {
        let allow_loopback_lan = config.allow_loopback_lan;
        let core =
            tokio::task::spawn_blocking(move || ReceiverCore::new(config, vault, pair_store))
                .await
                .map_err(|_| ReceiverError::ActorStopped)??;
        Ok(Self::spawn_with_core(core, allow_loopback_lan))
    }

    fn spawn_with_core(core: ReceiverCore, allow_loopback_lan: bool) -> Self {
        let (commands, mut command_rx) = unbounded_channel();
        let (events_tx, events) = unbounded_channel();
        let (input_tx, mut input_rx) = unbounded_channel();
        let mut actor = Actor {
            core,
            events: events_tx,
            input_tx,
            link: None,
            next_generation: 1,
            allow_loopback_lan,
        };
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(std::time::Duration::from_millis(250));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            loop {
                tokio::select! {
                    command = command_rx.recv() => {
                        match command {
                            Some(command) => actor.handle_command(command),
                            None => {
                                if let Some(link) = actor.link.take() {
                                    let _ = link.commands.send(LinkCommand::Disconnect);
                                }
                                break;
                            }
                        }
                    }
                    input = input_rx.recv() => {
                        if let Some(input) = input {
                            actor.handle_input(input);
                        }
                    }
                    _ = ticker.tick() => {
                        actor.core.tick(now_ms());
                        actor.drain_core();
                    }
                }
            }
        });
        Self { commands, events }
    }

    pub fn events(&mut self) -> &mut UnboundedReceiver<ReceiverEvent> {
        &mut self.events
    }

    pub async fn next_event(&mut self) -> Option<ReceiverEvent> {
        self.events.recv().await
    }

    pub fn try_next_event(&mut self) -> Option<ReceiverEvent> {
        self.events.try_recv().ok()
    }

    async fn request<T>(
        &self,
        build: impl FnOnce(oneshot::Sender<T>) -> Command,
    ) -> Result<T, ReceiverError> {
        let (reply, receiver) = oneshot::channel();
        self.commands
            .send(build(reply))
            .map_err(|_| ReceiverError::ActorStopped)?;
        receiver.await.map_err(|_| ReceiverError::ActorStopped)
    }

    pub async fn connect(
        &mut self,
        transport: Box<dyn ReceiverTransport>,
    ) -> Result<(), ReceiverError> {
        self.request(|reply| Command::Connect { transport, reply })
            .await?
    }

    pub async fn disconnect(&mut self) -> Result<(), ReceiverError> {
        self.request(|reply| Command::Disconnect { reply }).await?
    }

    pub async fn set_pairing_secret(&mut self, secret: [u8; 32]) -> Result<(), ReceiverError> {
        self.request(|reply| Command::SetPairingSecret { secret, reply })
            .await?
    }

    pub async fn pair_with_qr(&mut self, qr: &str) -> Result<(), ReceiverError> {
        let secret = ezcall_protocol::pair::parse_qr(qr)
            .ok_or_else(|| ReceiverError::InvalidInput("invalid xcall:v1 pairing QR".to_owned()))?;
        self.set_pairing_secret(secret).await
    }

    pub async fn forget_pairing(&mut self) -> Result<(), ReceiverError> {
        self.request(|reply| Command::ForgetPairing { reply })
            .await?
    }

    pub async fn snapshot(&mut self) -> Result<ReceiverSnapshot, ReceiverError> {
        self.request(|reply| Command::Snapshot { reply }).await
    }

    pub async fn send_sms(
        &mut self,
        address: &str,
        body: &str,
        sim: Option<i64>,
    ) -> Result<String, ReceiverError> {
        let address = address.to_owned();
        let body = body.to_owned();
        self.request(|reply| Command::SendSms {
            address,
            body,
            sim,
            reply,
        })
        .await?
    }

    pub async fn decline_call_with_sms(
        &mut self,
        call_id: &str,
        body: &str,
    ) -> Result<String, ReceiverError> {
        let call_id = call_id.to_owned();
        let body = body.to_owned();
        self.request(|reply| Command::DeclineCallWithSms {
            call_id,
            body,
            reply,
        })
        .await?
    }

    pub async fn mark_sms_read(
        &mut self,
        ids: &[String],
        read: bool,
    ) -> Result<Vec<String>, ReceiverError> {
        let ids = ids.to_vec();
        self.request(|reply| Command::MarkSmsRead { ids, read, reply })
            .await?
    }

    pub async fn delete_sms(&mut self, ids: &[String]) -> Result<(), ReceiverError> {
        let ids = ids.to_vec();
        self.request(|reply| Command::DeleteSms { ids, reply })
            .await?
    }

    pub async fn dial(&mut self, address: &str, sim: Option<i64>) -> Result<String, ReceiverError> {
        let address = address.to_owned();
        self.request(|reply| Command::Dial {
            address,
            sim,
            reply,
        })
        .await?
    }

    pub async fn answer_call(&mut self, call_id: &str) -> Result<(), ReceiverError> {
        let call_id = call_id.to_owned();
        self.request(|reply| Command::Answer { call_id, reply })
            .await?
    }

    pub async fn end_call(&mut self, call_id: &str) -> Result<(), ReceiverError> {
        let call_id = call_id.to_owned();
        self.request(|reply| Command::EndCall { call_id, reply })
            .await?
    }

    pub async fn send_dtmf(&mut self, call_id: &str, digit: &str) -> Result<(), ReceiverError> {
        let call_id = call_id.to_owned();
        let digit = digit.to_owned();
        self.request(|reply| Command::Dtmf {
            call_id,
            digit,
            reply,
        })
        .await?
    }

    pub async fn call_control(
        &mut self,
        call_id: &str,
        action: CallControlAction,
    ) -> Result<(), ReceiverError> {
        let call_id = call_id.to_owned();
        self.request(|reply| Command::CallControl {
            call_id,
            action,
            reply,
        })
        .await?
    }

    pub async fn present_ring(&mut self, call_id: &str) -> Result<(), ReceiverError> {
        let call_id = call_id.to_owned();
        self.request(|reply| Command::PresentRing { call_id, reply })
            .await?
    }

    pub async fn request_sync(&mut self) -> Result<bool, ReceiverError> {
        self.request(|reply| Command::RequestSync { reply }).await?
    }

    pub async fn request_recordings(&mut self) -> Result<String, ReceiverError> {
        self.request(|reply| Command::RequestRecordings { reply })
            .await?
    }

    pub async fn fetch_recording(&mut self, recording_id: &str) -> Result<String, ReceiverError> {
        let recording_id = recording_id.to_owned();
        self.request(|reply| Command::FetchRecording {
            recording_id,
            reply,
        })
        .await?
    }

    pub async fn read_recording(&mut self, recording_id: &str) -> Result<Vec<u8>, ReceiverError> {
        let recording_id = recording_id.to_owned();
        self.request(|reply| Command::RecordingBytes {
            recording_id,
            reply,
        })
        .await?
    }
}
