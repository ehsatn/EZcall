//! Desktop LAN pairing responder (private/link-local IPv4 only).
//!
//! The desktop listens on each private or link-local IPv4 interface with a
//! shared ephemeral TCP port and periodically broadcasts a [`LanBeacon`] to
//! the configured UDP discovery port. Discovery packets contain only the
//! protocol version, device name, TCP port and public session nonce: never the
//! QR secret or the 6-digit code.
//!
//! # TCP wire protocol
//!
//! Every message is one [`crate::wire::frame`] (`u32` big-endian length in
//! `1..=65_536` followed by the body). Handshake bodies begin with a tag:
//!
//! - `0x01 || c || [tag...]` (66/82/98 bytes): v1 P-256 central hello. The
//!   desktop answers `0x02 || s || mac` with `make_hello` using the QR secret,
//!   then sends its sealed `{"type":"ready"}` session frame.
//! - `0x10` (1 byte): request the public session nonce, used for manual
//!   `IP:port` entry without discovery. Reply is `0x11 || nonce(16)` while the
//!   window is waiting.
//! - `0x20 || client_pake(33) || [peer utf8, 1..=128 bytes]`: start a SPAKE2
//!   short-code handshake. The desktop answers `0x21 || server_pake(33)`.
//! - `0x22 || len(1 byte = 33) || client_pake(33) || client_confirm(32)`:
//!   finish the SPAKE2 handshake. A valid finish is answered with
//!   `0x23 || server_confirm(32)`.
//! - `0x7f || reason utf8` (bounded): generic error frame before close.
//!
//! After a short-code PAKE finish the peer starts the v1 P-256 link handshake
//! with the derived PSK on the same connection (`0x01` hello); the desktop
//! answers `0x02`, sends sealed ready, and expects the peer's sealed ready.
//! Once both ready frames are authenticated the desktop emits
//! [`LanEvent::Paired`] with the derived PSK and peer id. A peer record is
//! only persisted by the application after this event.
//!
//! After pairing the connection stays open as an authenticated JSON channel
//! using `Session` sealed frames: `{"type":"ping","id":"..."}` is answered
//! with `{"type":"pong","id":"..."}`. Unknown event types are ignored. Idle
//! connections are closed after `idle_timeout`.
//!
//! # Security limits
//!
//! - Only private/link-local IPv4 sources are accepted (loopback is an
//!   explicit test-only config flag).
//! - Connection caps, per-source connection rate limits, per-source handshake
//!   failure blocks, per-connection frame rate limits, handshake timeouts and
//!   idle expiry bound LAN abuse.
//! - Short-code PAKE handshakes use per-source slots in [`PairingWindow`] so
//!   one peer cannot overwrite or abort another peer's pending handshake.
//! - SPAKE2 from `spake2` 0.4 is still prototype-only and not side-channel
//!   audited; see the `pake` and `pairing` module docs.

use crate::pair::{self, LanBeacon};
use crate::pairing::{PairingError, PairingPhase, PairingWindow};
use crate::wire::{self, frame, FrameReader, Session};
use if_addrs::{get_if_addrs, IfAddr};
use serde_json::Value;
use std::collections::{HashMap, VecDeque};
use std::fmt;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use thiserror::Error;
use zeroize::{Zeroize, Zeroizing};

pub const DEFAULT_TCP_PORT: u16 = 0;
pub const DEFAULT_DISCOVERY_PORT: u16 = 8765;
pub const DEFAULT_BEACON_INTERVAL: Duration = Duration::from_secs(1);
pub const DEFAULT_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(5);
pub const DEFAULT_IDLE_TIMEOUT: Duration = Duration::from_secs(30);
pub const DEFAULT_MAX_CONNECTIONS: usize = 16;
pub const DEFAULT_MAX_CONNECTIONS_PER_SOURCE: usize = 2;
pub const DEFAULT_CONNECTION_RATE_MAX: usize = 10;
pub const DEFAULT_CONNECTION_RATE_WINDOW: Duration = Duration::from_secs(10);
pub const DEFAULT_SOURCE_FAILURE_MAX: usize = 3;
pub const DEFAULT_SOURCE_FAILURE_WINDOW: Duration = Duration::from_secs(60);
pub const DEFAULT_SOURCE_BLOCK_DURATION: Duration = Duration::from_secs(60);
pub const DEFAULT_MAX_FRAMES_PER_CONNECTION: usize = 64;
pub const DEFAULT_FRAME_RATE_WINDOW: Duration = Duration::from_secs(1);
pub const DEFAULT_MAX_PAKE_SLOTS: usize = crate::pairing::MAX_PAKE_SLOTS;

/// Handshake bodies larger than this are rejected before parsing.
pub const MAX_HANDSHAKE_BODY: usize = 256;
pub const MAX_CONTROL_JSON: usize = 4_096;
pub const MAX_PEER_ID_BYTES: usize = pair::MAX_PEER_ID_BYTES;
pub const PAKE_MESSAGE_LEN: usize = 33;
const MAX_PENDING_FRAMES: usize = 32;

pub const TAG_INFO_REQUEST: u8 = 0x10;
pub const TAG_INFO_REPLY: u8 = 0x11;
pub const TAG_PAKE_START: u8 = 0x20;
pub const TAG_PAKE_REPLY: u8 = 0x21;
pub const TAG_PAKE_FINISH: u8 = 0x22;
pub const TAG_PAKE_ACCEPT: u8 = 0x23;
pub const TAG_ERROR: u8 = 0x7f;

const READ_SLICE: Duration = Duration::from_millis(50);
const ACCEPT_POLL: Duration = Duration::from_millis(15);
const BEACON_SLEEP_SLICE: Duration = Duration::from_millis(20);
const MAX_ERROR_MESSAGE: usize = 128;

/// Private (RFC 1918) or link-local (169.254/16) IPv4, matching Android's
/// `Inet4Address.isSiteLocalAddress || isLinkLocalAddress` LAN rule.
pub fn is_lan_ipv4(ip: Ipv4Addr) -> bool {
    ip.is_private() || ip.is_link_local()
}

fn is_allowed_ip(ip: Ipv4Addr, allow_loopback: bool) -> bool {
    is_lan_ipv4(ip) || (allow_loopback && ip.is_loopback())
}

#[derive(Debug, Error)]
pub enum LanError {
    #[error("invalid device name for LAN beacon: {0}")]
    InvalidDeviceName(String),
    #[error("no private or link-local IPv4 interface is available")]
    NoInterfaces,
    #[error("refusing to bind non-LAN IPv4 address {0}")]
    NonLanBind(Ipv4Addr),
    #[error("invalid discovery target {0}")]
    InvalidDiscoveryTarget(String),
    #[error("could not bind LAN listener on {address}: {source}")]
    Bind {
        address: Ipv4Addr,
        #[source]
        source: io::Error,
    },
    #[error("could not bind discovery socket on {address}: {source}")]
    DiscoveryBind {
        address: Ipv4Addr,
        #[source]
        source: io::Error,
    },
    #[error("network interface lookup failed: {0}")]
    Interfaces(#[source] io::Error),
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
}

#[derive(Debug, Clone)]
pub struct LanInterface {
    pub name: String,
    pub ip: Ipv4Addr,
    pub broadcast: Option<Ipv4Addr>,
}

/// Enumerate private/link-local IPv4 interfaces (loopback only when
/// `allow_loopback` is set for tests).
pub fn lan_interfaces(allow_loopback: bool) -> Result<Vec<LanInterface>, LanError> {
    let interfaces = get_if_addrs().map_err(LanError::Interfaces)?;
    let mut out: Vec<LanInterface> = Vec::new();
    for interface in interfaces {
        let IfAddr::V4(v4) = interface.addr else {
            continue;
        };
        if !is_allowed_ip(v4.ip, allow_loopback) {
            continue;
        }
        let broadcast = if v4.ip.is_loopback() {
            None
        } else if let Some(broadcast) = v4.broadcast {
            Some(broadcast)
        } else if v4.prefixlen > 0 && v4.prefixlen < 32 {
            let mask = !u32::from(v4.netmask);
            Some(Ipv4Addr::from(u32::from(v4.ip) | mask))
        } else {
            None
        };
        if out.iter().any(|item| item.ip == v4.ip) {
            continue;
        }
        out.push(LanInterface {
            name: interface.name,
            ip: v4.ip,
            broadcast,
        });
    }
    out.sort_by_key(|item| u32::from(item.ip));
    Ok(out)
}

#[derive(Debug, Clone)]
pub struct LanConfig {
    pub device_name: String,
    /// TCP port; `0` binds an ephemeral port shared by all listeners.
    pub tcp_port: u16,
    /// UDP destination port for discovery beacons; `0` disables UDP.
    pub discovery_port: u16,
    pub beacon_interval: Duration,
    pub handshake_timeout: Duration,
    pub idle_timeout: Duration,
    pub max_connections: usize,
    pub max_connections_per_source: usize,
    pub connection_rate_max: usize,
    pub connection_rate_window: Duration,
    pub source_failure_max: usize,
    pub source_failure_window: Duration,
    pub source_block_duration: Duration,
    pub max_frames_per_connection: usize,
    pub frame_rate_window: Duration,
    pub max_pake_slots: usize,
    /// Test-only: allow loopback bind/peer addresses.
    pub allow_loopback: bool,
    /// Test-only: explicit bind addresses instead of interface enumeration.
    pub bind_addrs: Option<Vec<Ipv4Addr>>,
    /// Test-only: explicit discovery destinations instead of subnet broadcast.
    pub discovery_targets: Option<Vec<SocketAddr>>,
}

impl Default for LanConfig {
    fn default() -> Self {
        Self {
            device_name: "EZcall Desktop".to_owned(),
            tcp_port: DEFAULT_TCP_PORT,
            discovery_port: DEFAULT_DISCOVERY_PORT,
            beacon_interval: DEFAULT_BEACON_INTERVAL,
            handshake_timeout: DEFAULT_HANDSHAKE_TIMEOUT,
            idle_timeout: DEFAULT_IDLE_TIMEOUT,
            max_connections: DEFAULT_MAX_CONNECTIONS,
            max_connections_per_source: DEFAULT_MAX_CONNECTIONS_PER_SOURCE,
            connection_rate_max: DEFAULT_CONNECTION_RATE_MAX,
            connection_rate_window: DEFAULT_CONNECTION_RATE_WINDOW,
            source_failure_max: DEFAULT_SOURCE_FAILURE_MAX,
            source_failure_window: DEFAULT_SOURCE_FAILURE_WINDOW,
            source_block_duration: DEFAULT_SOURCE_BLOCK_DURATION,
            max_frames_per_connection: DEFAULT_MAX_FRAMES_PER_CONNECTION,
            frame_rate_window: DEFAULT_FRAME_RATE_WINDOW,
            max_pake_slots: DEFAULT_MAX_PAKE_SLOTS,
            allow_loopback: false,
            bind_addrs: None,
            discovery_targets: None,
        }
    }
}

/// Pairing window with a monotonic clock anchored at the window creation
/// time. All LAN connection threads and Tauri polling share one instance.
pub struct SharedPairing {
    window: Mutex<PairingWindow>,
    started: Instant,
}

impl SharedPairing {
    pub fn new(window: PairingWindow) -> Self {
        Self {
            window: Mutex::new(window),
            started: Instant::now(),
        }
    }

    /// Monotonic milliseconds relative to the window's `created_at_ms`.
    pub fn now_ms(&self) -> u64 {
        let window = self.window.lock().unwrap_or_else(|e| e.into_inner());
        window
            .created_at_ms()
            .saturating_add(self.started.elapsed().as_millis() as u64)
    }

    /// Run `f` with the locked window and the monotonic `now_ms`.
    pub fn with_window<R>(&self, f: impl FnOnce(&mut PairingWindow, u64) -> R) -> R {
        let mut window = self.window.lock().unwrap_or_else(|e| e.into_inner());
        let now_ms = window
            .created_at_ms()
            .saturating_add(self.started.elapsed().as_millis() as u64);
        f(&mut window, now_ms)
    }

    pub fn phase(&self) -> PairingPhase {
        self.with_window(|window, now| {
            window.refresh(now);
            window.phase()
        })
    }
}

pub enum LanEvent {
    Paired {
        peer_id: String,
        source: Ipv4Addr,
        /// Pairing PSK after mutual confirmation; zeroized on drop.
        psk: [u8; 32],
    },
    PairingFailed {
        source: Ipv4Addr,
        reason: String,
    },
}

impl fmt::Debug for LanEvent {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            LanEvent::Paired {
                peer_id, source, ..
            } => f
                .debug_struct("Paired")
                .field("peer_id", peer_id)
                .field("source", source)
                .field("psk", &"[redacted]")
                .finish(),
            LanEvent::PairingFailed { source, reason } => f
                .debug_struct("PairingFailed")
                .field("source", source)
                .field("reason", reason)
                .finish(),
        }
    }
}

impl Drop for LanEvent {
    fn drop(&mut self) {
        if let LanEvent::Paired { psk, .. } = self {
            psk.zeroize();
        }
    }
}

pub trait LanEventHandler: Send + Sync {
    /// Handles a pairing event; returns false when the LAN session must stop.
    fn handle(&self, event: LanEvent) -> bool;
}

impl<F> LanEventHandler for F
where
    F: Fn(LanEvent) -> bool + Send + Sync,
{
    fn handle(&self, event: LanEvent) -> bool {
        self(event)
    }
}

/// Running LAN listener and discovery beacon. Call [`LanServer::shutdown`] to
/// stop threads cleanly; dropping only signals the stop flag.
pub struct LanServer {
    stop: Arc<AtomicBool>,
    threads: Option<Vec<JoinHandle<()>>>,
    connection_threads: Arc<Mutex<Vec<JoinHandle<()>>>>,
    port: u16,
    endpoints: Vec<SocketAddr>,
    discovery_port: u16,
}

impl LanServer {
    pub fn start(
        config: LanConfig,
        pairing: Arc<SharedPairing>,
        handler: impl LanEventHandler + 'static,
    ) -> Result<Self, LanError> {
        LanBeacon::new(&config.device_name, 1, &[0u8; 16])
            .map_err(|e| LanError::InvalidDeviceName(e.to_string()))?;

        let interfaces = match config.bind_addrs.as_ref() {
            Some(addrs) => {
                if addrs.is_empty() {
                    return Err(LanError::NoInterfaces);
                }
                let mut out = Vec::new();
                for &ip in addrs {
                    if !is_allowed_ip(ip, config.allow_loopback) {
                        return Err(LanError::NonLanBind(ip));
                    }
                    if out.iter().any(|item: &LanInterface| item.ip == ip) {
                        continue;
                    }
                    out.push(LanInterface {
                        name: "test".to_owned(),
                        ip,
                        broadcast: None,
                    });
                }
                out
            }
            None => lan_interfaces(config.allow_loopback)?,
        };
        if interfaces.is_empty() {
            return Err(LanError::NoInterfaces);
        }

        let mut listeners = Vec::new();
        let mut port = config.tcp_port;
        for (index, interface) in interfaces.iter().enumerate() {
            let bind_port = if index == 0 { config.tcp_port } else { port };
            let address = SocketAddr::new(IpAddr::V4(interface.ip), bind_port);
            let listener = TcpListener::bind(address).map_err(|source| LanError::Bind {
                address: interface.ip,
                source,
            })?;
            if index == 0 {
                port = listener.local_addr()?.port();
            }
            listener.set_nonblocking(true)?;
            listeners.push(listener);
        }
        let endpoints: Vec<SocketAddr> = listeners
            .iter()
            .filter_map(|listener| listener.local_addr().ok())
            .collect();

        let stop = Arc::new(AtomicBool::new(false));
        let handler: Arc<dyn LanEventHandler> = Arc::new(handler);
        let connection_threads = Arc::new(Mutex::new(Vec::new()));
        let shared = Arc::new(ServerShared {
            config: config.clone(),
            pairing,
            handler,
            stop: stop.clone(),
            active_total: AtomicUsize::new(0),
            limits: Mutex::new(LimitState::default()),
            connection_threads: connection_threads.clone(),
        });

        let mut threads = Vec::new();

        if config.discovery_port != 0 {
            let bindings = bind_discovery_sockets(&config, &interfaces)?;
            let shared_beacon = shared.clone();
            let device_name = config.device_name.clone();
            let interval = if config.beacon_interval.is_zero() {
                Duration::from_millis(50)
            } else {
                config.beacon_interval
            };
            threads.push(thread::spawn(move || {
                beacon_loop(shared_beacon, bindings, port, device_name, interval);
            }));
        }

        for listener in listeners {
            let shared_listener = shared.clone();
            threads.push(thread::spawn(move || {
                accept_loop(listener, shared_listener);
            }));
        }

        Ok(Self {
            stop,
            threads: Some(threads),
            connection_threads,
            port,
            endpoints,
            discovery_port: config.discovery_port,
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn endpoints(&self) -> &[SocketAddr] {
        &self.endpoints
    }

    /// UDP destination port for beacons, or `0` if discovery is disabled.
    pub fn discovery_port(&self) -> u16 {
        self.discovery_port
    }

    /// Stop accepting/sending and wait for listener, beacon and connection
    /// threads to exit. Must not be called while holding an application lock
    /// that an event handler may need.
    pub fn shutdown(mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(threads) = self.threads.take() {
            for thread in threads {
                let _ = thread.join();
            }
        }
        let handles: Vec<JoinHandle<()>> = {
            let mut list = self
                .connection_threads
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            list.drain(..).collect()
        };
        for handle in handles {
            let _ = handle.join();
        }
    }
}

impl Drop for LanServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
    }
}

struct DiscoveryBinding {
    socket: UdpSocket,
    targets: Vec<SocketAddr>,
}

fn bind_discovery_sockets(
    config: &LanConfig,
    interfaces: &[LanInterface],
) -> Result<Vec<DiscoveryBinding>, LanError> {
    if let Some(targets) = &config.discovery_targets {
        if targets.is_empty() {
            return Ok(Vec::new());
        }
        for target in targets {
            let IpAddr::V4(ip) = target.ip() else {
                return Err(LanError::InvalidDiscoveryTarget(target.to_string()));
            };
            if !is_allowed_ip(ip, config.allow_loopback) {
                return Err(LanError::InvalidDiscoveryTarget(target.to_string()));
            }
        }
        let interface = &interfaces[0];
        let socket =
            UdpSocket::bind(SocketAddr::new(IpAddr::V4(interface.ip), 0)).map_err(|source| {
                LanError::DiscoveryBind {
                    address: interface.ip,
                    source,
                }
            })?;
        socket.set_broadcast(true)?;
        return Ok(vec![DiscoveryBinding {
            socket,
            targets: targets.clone(),
        }]);
    }
    let mut bindings = Vec::new();
    for interface in interfaces {
        let socket =
            UdpSocket::bind(SocketAddr::new(IpAddr::V4(interface.ip), 0)).map_err(|source| {
                LanError::DiscoveryBind {
                    address: interface.ip,
                    source,
                }
            })?;
        socket.set_broadcast(true)?;
        let target_ip = interface
            .broadcast
            .unwrap_or(Ipv4Addr::new(255, 255, 255, 255));
        bindings.push(DiscoveryBinding {
            socket,
            targets: vec![SocketAddr::new(
                IpAddr::V4(target_ip),
                config.discovery_port,
            )],
        });
    }
    Ok(bindings)
}

fn beacon_loop(
    shared: Arc<ServerShared>,
    bindings: Vec<DiscoveryBinding>,
    port: u16,
    device_name: String,
    interval: Duration,
) {
    loop {
        if shared.stop.load(Ordering::SeqCst) {
            break;
        }
        let (phase, beacon) = shared.pairing.with_window(|window, now| {
            window.refresh(now);
            (
                window.phase(),
                window.beacon(&device_name, port).ok().flatten(),
            )
        });
        match phase {
            PairingPhase::Waiting => {
                if let Some(beacon) = beacon {
                    let payload = beacon.to_json();
                    for binding in &bindings {
                        for target in &binding.targets {
                            let _ = binding.socket.send_to(payload.as_bytes(), target);
                        }
                    }
                }
            }
            // Keep the beacon thread alive while a short-code link is being
            // confirmed; if the link fails the window returns to Waiting and
            // beacons resume without restarting the server.
            PairingPhase::Confirming => {}
            PairingPhase::Authenticated | PairingPhase::Expired | PairingPhase::Locked => break,
        }
        sleep_unless_stopped(interval, &shared.stop);
    }
}

fn sleep_unless_stopped(duration: Duration, stop: &AtomicBool) {
    let deadline = Instant::now() + duration;
    while !stop.load(Ordering::SeqCst) {
        let now = Instant::now();
        if now >= deadline {
            break;
        }
        thread::sleep((deadline - now).min(BEACON_SLEEP_SLICE));
    }
}

const MAX_TRACKED_SOURCES: usize = 1024;
const LIMIT_RETENTION_MARGIN: Duration = Duration::from_secs(60);

#[derive(Default)]
struct LimitState {
    active_per_source: HashMap<Ipv4Addr, usize>,
    connects: HashMap<Ipv4Addr, VecDeque<Instant>>,
    failures: HashMap<Ipv4Addr, VecDeque<Instant>>,
    blocked_until: HashMap<Ipv4Addr, Instant>,
    /// Last time a source was admitted or recorded a failure; used to evict
    /// per-source bookkeeping so an attacker cycling addresses cannot grow
    /// these maps without bound.
    last_seen: HashMap<Ipv4Addr, Instant>,
}

impl LimitState {
    fn prune(&mut self, now: Instant, config: &LanConfig) {
        let retention = config
            .connection_rate_window
            .max(config.source_failure_window)
            .max(config.source_block_duration)
            .saturating_add(LIMIT_RETENTION_MARGIN);
        let mut stale = Vec::new();
        for (source, seen) in &self.last_seen {
            let inactive = self.active_per_source.get(source).copied().unwrap_or(0) == 0;
            let not_blocked = self
                .blocked_until
                .get(source)
                .map_or(true, |until| now >= *until);
            if inactive && not_blocked && now.saturating_duration_since(*seen) > retention {
                stale.push(*source);
            }
        }
        for source in stale {
            self.last_seen.remove(&source);
            self.connects.remove(&source);
            self.failures.remove(&source);
            self.blocked_until.remove(&source);
        }

        let connect_window = config.connection_rate_window;
        for queue in self.connects.values_mut() {
            while let Some(front) = queue.front().copied() {
                if now.saturating_duration_since(front) > connect_window {
                    queue.pop_front();
                } else {
                    break;
                }
            }
        }
        self.connects.retain(|_, queue| !queue.is_empty());
        let failure_window = config.source_failure_window;
        for queue in self.failures.values_mut() {
            while let Some(front) = queue.front().copied() {
                if now.saturating_duration_since(front) > failure_window {
                    queue.pop_front();
                } else {
                    break;
                }
            }
        }
        self.failures.retain(|_, queue| !queue.is_empty());
        self.blocked_until.retain(|_, until| now < *until);

        if self.last_seen.len() > MAX_TRACKED_SOURCES {
            let mut by_age: Vec<(Ipv4Addr, Instant)> = self
                .last_seen
                .iter()
                .map(|(source, seen)| (*source, *seen))
                .collect();
            by_age.sort_by_key(|(_, seen)| *seen);
            let excess = self.last_seen.len() - MAX_TRACKED_SOURCES;
            for (source, _) in by_age.into_iter().take(excess) {
                let inactive = self.active_per_source.get(&source).copied().unwrap_or(0) == 0;
                let not_blocked = self
                    .blocked_until
                    .get(&source)
                    .map_or(true, |until| now >= *until);
                if inactive && not_blocked {
                    self.last_seen.remove(&source);
                    self.connects.remove(&source);
                    self.failures.remove(&source);
                }
            }
        }
    }
}

struct ServerShared {
    config: LanConfig,
    pairing: Arc<SharedPairing>,
    handler: Arc<dyn LanEventHandler>,
    stop: Arc<AtomicBool>,
    active_total: AtomicUsize,
    limits: Mutex<LimitState>,
    connection_threads: Arc<Mutex<Vec<JoinHandle<()>>>>,
}

impl ServerShared {
    fn admit(self: &Arc<Self>, source: Ipv4Addr) -> Option<ConnectionGuard> {
        if !is_allowed_ip(source, self.config.allow_loopback) {
            return None;
        }
        let now = Instant::now();
        let mut limits = self.limits.lock().unwrap_or_else(|e| e.into_inner());
        limits.prune(now, &self.config);
        limits.last_seen.insert(source, now);
        if let Some(until) = limits.blocked_until.get(&source).copied() {
            if now < until {
                return None;
            }
            limits.blocked_until.remove(&source);
        }
        let active = limits.active_per_source.get(&source).copied().unwrap_or(0);
        if active >= self.config.max_connections_per_source {
            return None;
        }
        let total = self.active_total.load(Ordering::SeqCst);
        if total >= self.config.max_connections {
            return None;
        }
        {
            let connects = limits.connects.entry(source).or_default();
            while let Some(front) = connects.front().copied() {
                if now.duration_since(front) > self.config.connection_rate_window {
                    connects.pop_front();
                } else {
                    break;
                }
            }
            if connects.len() >= self.config.connection_rate_max {
                return None;
            }
            connects.push_back(now);
        }
        *limits.active_per_source.entry(source).or_insert(0) += 1;
        self.active_total.fetch_add(1, Ordering::SeqCst);
        Some(ConnectionGuard {
            shared: self.clone(),
            source,
        })
    }

    fn record_source_failure(&self, source: Ipv4Addr) {
        let now = Instant::now();
        let mut limits = self.limits.lock().unwrap_or_else(|e| e.into_inner());
        limits.prune(now, &self.config);
        limits.last_seen.insert(source, now);
        let should_block = {
            let failures = limits.failures.entry(source).or_default();
            while let Some(front) = failures.front().copied() {
                if now.duration_since(front) > self.config.source_failure_window {
                    failures.pop_front();
                } else {
                    break;
                }
            }
            failures.push_back(now);
            failures.len() >= self.config.source_failure_max
        };
        if should_block {
            limits
                .blocked_until
                .insert(source, now + self.config.source_block_duration);
            limits.failures.remove(&source);
        }
    }
}

struct ConnectionGuard {
    shared: Arc<ServerShared>,
    source: Ipv4Addr,
}

impl Drop for ConnectionGuard {
    fn drop(&mut self) {
        self.shared.active_total.fetch_sub(1, Ordering::SeqCst);
        let mut limits = self.shared.limits.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(count) = limits.active_per_source.get_mut(&self.source) {
            *count = count.saturating_sub(1);
            if *count == 0 {
                limits.active_per_source.remove(&self.source);
            }
        }
    }
}

fn accept_loop(listener: TcpListener, shared: Arc<ServerShared>) {
    loop {
        if shared.stop.load(Ordering::SeqCst) {
            break;
        }
        let accepting = shared.pairing.with_window(|window, now| {
            window.refresh(now);
            matches!(
                window.phase(),
                PairingPhase::Waiting | PairingPhase::Confirming
            )
        });
        if !accepting {
            break;
        }
        match listener.accept() {
            Ok((stream, peer)) => {
                let IpAddr::V4(source) = peer.ip() else {
                    drop(stream);
                    continue;
                };
                let Some(guard) = shared.admit(source) else {
                    drop(stream);
                    continue;
                };
                let _ = stream.set_nonblocking(false);
                let _ = stream.set_nodelay(true);
                let handshake_deadline = Instant::now() + shared.config.handshake_timeout;
                let connection_shared = shared.clone();
                match thread::Builder::new()
                    .name("ezcall-lan-conn".to_owned())
                    .spawn(move || {
                        handle_connection(
                            stream,
                            source,
                            connection_shared,
                            guard,
                            handshake_deadline,
                        );
                    }) {
                    Ok(handle) => {
                        let mut list = shared
                            .connection_threads
                            .lock()
                            .unwrap_or_else(|e| e.into_inner());
                        list.retain(|handle| !handle.is_finished());
                        list.push(handle);
                    }
                    Err(_) => {}
                }
            }
            Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(ACCEPT_POLL);
            }
            Err(_) => {
                thread::sleep(ACCEPT_POLL);
            }
        }
    }
}

enum ReadFrameError {
    Stopped,
    Timeout,
    Closed,
    RateLimited,
    TooManyFramesBuffered,
    Protocol,
    Io,
}

struct FrameStream {
    stream: TcpStream,
    reader: FrameReader,
    pending: VecDeque<Vec<u8>>,
    frame_times: VecDeque<Instant>,
}

impl FrameStream {
    fn new(stream: TcpStream) -> Self {
        Self {
            stream,
            reader: FrameReader::new(),
            pending: VecDeque::new(),
            frame_times: VecDeque::new(),
        }
    }

    fn write_frame(&mut self, body: &[u8], timeout: Duration) -> io::Result<()> {
        let bytes =
            frame(body).map_err(|error| io::Error::new(io::ErrorKind::InvalidInput, error))?;
        let timeout = timeout.max(Duration::from_millis(1));
        self.stream.set_write_timeout(Some(timeout))?;
        self.stream.write_all(&bytes)?;
        self.stream.flush()
    }

    /// Write one frame bounded by an absolute deadline. Returns `TimedOut`
    /// once the deadline has passed instead of granting a fresh timeout.
    fn write_frame_until(&mut self, body: &[u8], deadline: Instant) -> io::Result<()> {
        let now = Instant::now();
        if now >= deadline {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "handshake deadline expired",
            ));
        }
        self.write_frame(body, deadline - now)
    }

    fn read_frame(
        &mut self,
        deadline: Instant,
        stop: &AtomicBool,
    ) -> Result<Vec<u8>, ReadFrameError> {
        loop {
            if stop.load(Ordering::SeqCst) {
                return Err(ReadFrameError::Stopped);
            }
            if let Some(body) = self.pending.pop_front() {
                return Ok(body);
            }
            let now = Instant::now();
            if now >= deadline {
                return Err(ReadFrameError::Timeout);
            }
            let slice = (deadline - now)
                .min(READ_SLICE)
                .max(Duration::from_millis(1));
            self.stream
                .set_read_timeout(Some(slice))
                .map_err(|_| ReadFrameError::Io)?;
            let mut buffer = [0u8; 2048];
            match self.stream.read(&mut buffer) {
                Ok(0) => return Err(ReadFrameError::Closed),
                Ok(count) => {
                    let mut delivered = Vec::new();
                    self.reader
                        .feed(&buffer[..count], |body| delivered.push(body.to_vec()))
                        .map_err(|_| ReadFrameError::Protocol)?;
                    if self.pending.len() + delivered.len() > MAX_PENDING_FRAMES {
                        return Err(ReadFrameError::TooManyFramesBuffered);
                    }
                    self.pending.extend(delivered);
                }
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    continue;
                }
                Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                Err(_) => return Err(ReadFrameError::Io),
            }
        }
    }
}

fn check_frame_rate(stream: &mut FrameStream, config: &LanConfig) -> Result<(), ReadFrameError> {
    let now = Instant::now();
    while let Some(front) = stream.frame_times.front().copied() {
        if now.duration_since(front) > config.frame_rate_window {
            stream.frame_times.pop_front();
        } else {
            break;
        }
    }
    if stream.frame_times.len() >= config.max_frames_per_connection {
        return Err(ReadFrameError::RateLimited);
    }
    stream.frame_times.push_back(now);
    Ok(())
}

fn read_checked(
    stream: &mut FrameStream,
    config: &LanConfig,
    stop: &AtomicBool,
    deadline: Instant,
) -> Result<Vec<u8>, ReadFrameError> {
    let body = stream.read_frame(deadline, stop)?;
    check_frame_rate(stream, config)?;
    Ok(body)
}

fn truncate_error_message(message: &str) -> &str {
    if message.len() <= MAX_ERROR_MESSAGE {
        return message;
    }
    let mut end = MAX_ERROR_MESSAGE;
    while end > 0 && !message.is_char_boundary(end) {
        end -= 1;
    }
    &message[..end]
}

fn send_error(stream: &mut FrameStream, deadline: Instant, message: &str) {
    let message = truncate_error_message(message);
    let mut body = Vec::with_capacity(1 + message.len());
    body.push(TAG_ERROR);
    body.extend_from_slice(message.as_bytes());
    let _ = stream.write_frame_until(&body, deadline);
}

struct PakeSlotGuard {
    pairing: Arc<SharedPairing>,
    slot: String,
    armed: bool,
}

impl PakeSlotGuard {
    fn new(pairing: Arc<SharedPairing>, slot: String) -> Self {
        Self {
            pairing,
            slot,
            armed: true,
        }
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for PakeSlotGuard {
    fn drop(&mut self) {
        if self.armed {
            let slot = self.slot.clone();
            self.pairing.with_window(|window, _| {
                window.short_code_abort(&slot);
            });
        }
    }
}

fn validate_peer_id(peer: &str) -> bool {
    pair::validate_peer_id(peer)
}

fn parse_pake_start(body: &[u8]) -> Option<(&[u8], Option<String>)> {
    if body.len() < 1 + PAKE_MESSAGE_LEN || body.len() > 1 + PAKE_MESSAGE_LEN + MAX_PEER_ID_BYTES {
        return None;
    }
    let message = &body[1..1 + PAKE_MESSAGE_LEN];
    let peer_bytes = &body[1 + PAKE_MESSAGE_LEN..];
    if peer_bytes.is_empty() {
        return Some((message, None));
    }
    let peer = std::str::from_utf8(peer_bytes).ok()?.to_owned();
    if !validate_peer_id(&peer) {
        return None;
    }
    Some((message, Some(peer)))
}

fn parse_pake_finish(body: &[u8]) -> Option<(&[u8], [u8; 32])> {
    if body.len() < 2 || body[0] != TAG_PAKE_FINISH {
        return None;
    }
    let length = body[1] as usize;
    if length != PAKE_MESSAGE_LEN || body.len() != 2 + length + 32 {
        return None;
    }
    let message = &body[2..2 + length];
    let mut confirm = [0u8; 32];
    confirm.copy_from_slice(&body[2 + length..]);
    Some((message, confirm))
}

fn parse_ready_peer(plaintext: &[u8], fallback: &str) -> Result<String, ()> {
    if plaintext.is_empty() || plaintext.len() > MAX_CONTROL_JSON {
        return Err(());
    }
    let value: Value = serde_json::from_slice(plaintext).map_err(|_| ())?;
    let object = value.as_object().ok_or(())?;
    if object.get("type").and_then(Value::as_str) != Some("ready") {
        return Err(());
    }
    match object.get("peer") {
        None | Some(Value::Null) => Ok(fallback.to_owned()),
        Some(Value::String(peer)) if validate_peer_id(peer) => Ok(peer.clone()),
        _ => Err(()),
    }
}

fn session_reply(plaintext: &[u8]) -> Result<Option<Vec<u8>>, ()> {
    if plaintext.is_empty() || plaintext.len() > MAX_CONTROL_JSON {
        return Err(());
    }
    let value: Value = serde_json::from_slice(plaintext).map_err(|_| ())?;
    let object = value.as_object().ok_or(())?;
    match object.get("type").and_then(Value::as_str) {
        Some("ping") => {
            let id = object.get("id").and_then(Value::as_str).ok_or(())?;
            if id.is_empty() || id.len() > 64 || id.chars().any(char::is_control) {
                return Err(());
            }
            let reply = serde_json::json!({ "type": "pong", "id": id });
            serde_json::to_vec(&reply).map(Some).map_err(|_| ())
        }
        Some("pong") | Some("ready") | Some(_) | None => Ok(None),
    }
}

fn emit_pairing_failed(shared: &ServerShared, source: Ipv4Addr, reason: &str) {
    let _ = shared.handler.handle(LanEvent::PairingFailed {
        source,
        reason: reason.to_owned(),
    });
}

fn record_failed_attempt(shared: &ServerShared) {
    shared.pairing.with_window(|window, now| {
        let _ = window.record_failed_attempt(now);
    });
}

fn abort_confirmation(shared: &ServerShared, confirmation_id: u64) {
    shared.pairing.with_window(|window, now| {
        let _ = window.abort_short_code_confirmation(confirmation_id, now);
    });
}

fn pairing_error_reason(error: PairingError) -> &'static str {
    match error {
        PairingError::Expired => "expired",
        PairingError::Locked => "locked",
        PairingError::NotWaiting | PairingError::NotConfirming => "not-waiting",
        PairingError::HandshakeInProgress | PairingError::TooManyHandshakes => "busy",
        PairingError::Rejected | PairingError::NotStarted | PairingError::InvalidSlot => "rejected",
    }
}

#[derive(Clone, Copy)]
enum ReadyMode {
    Qr,
    ShortCode { confirmation_id: u64 },
}

fn fail_ready_attempt(shared: &ServerShared, mode: ReadyMode) {
    match mode {
        ReadyMode::Qr => record_failed_attempt(shared),
        ReadyMode::ShortCode { confirmation_id } => {
            abort_confirmation(shared, confirmation_id);
        }
    }
}

fn handle_connection(
    stream: TcpStream,
    source: Ipv4Addr,
    shared: Arc<ServerShared>,
    _guard: ConnectionGuard,
    handshake_deadline: Instant,
) {
    let mut stream = FrameStream::new(stream);
    let config = &shared.config;
    let stop = &shared.stop;
    let mut stage = Stage::Initial;
    let mut pake_guard: Option<PakeSlotGuard> = None;
    let mut pake_peer: Option<String> = None;
    let mut info_requests: u8 = 0;

    loop {
        if stop.load(Ordering::SeqCst) {
            break;
        }
        let current = std::mem::replace(&mut stage, Stage::Initial);
        match current {
            Stage::Initial => {
                let body = match read_checked(&mut stream, config, stop, handshake_deadline) {
                    Ok(body) => body,
                    Err(
                        ReadFrameError::Timeout
                        | ReadFrameError::RateLimited
                        | ReadFrameError::Protocol
                        | ReadFrameError::TooManyFramesBuffered,
                    ) => {
                        shared.record_source_failure(source);
                        break;
                    }
                    Err(_) => break,
                };
                if body.len() > MAX_HANDSHAKE_BODY {
                    shared.record_source_failure(source);
                    send_error(&mut stream, handshake_deadline, "malformed");
                    break;
                }
                if body.len() == 1 && body[0] == TAG_INFO_REQUEST {
                    if info_requests >= 1 {
                        shared.record_source_failure(source);
                        send_error(&mut stream, handshake_deadline, "repeated-info");
                        break;
                    }
                    info_requests = info_requests.saturating_add(1);
                    let nonce = shared.pairing.with_window(|window, now| {
                        window.refresh(now);
                        window.nonce().copied()
                    });
                    let Some(nonce) = nonce else {
                        send_error(&mut stream, handshake_deadline, "not-waiting");
                        break;
                    };
                    let mut reply = Vec::with_capacity(1 + nonce.len());
                    reply.push(TAG_INFO_REPLY);
                    reply.extend_from_slice(&nonce);
                    if stream
                        .write_frame_until(&reply, handshake_deadline)
                        .is_err()
                    {
                        shared.record_source_failure(source);
                        break;
                    }
                    continue;
                }
                if body.first() == Some(&TAG_PAKE_START) {
                    let Some((_client_message, peer)) = parse_pake_start(&body) else {
                        shared.record_source_failure(source);
                        record_failed_attempt(&shared);
                        emit_pairing_failed(&shared, source, "invalid short-code start");
                        send_error(&mut stream, handshake_deadline, "malformed");
                        break;
                    };
                    let slot_key = format!("lan:{source}");
                    let mut guard = PakeSlotGuard::new(shared.pairing.clone(), slot_key.clone());
                    let result = shared.pairing.with_window(|window, now| {
                        window.short_code_start_for(&slot_key, now, config.max_pake_slots)
                    });
                    let server_message = match result {
                        Ok(message) => message,
                        Err(error) => {
                            guard.disarm();
                            shared.record_source_failure(source);
                            emit_pairing_failed(&shared, source, "short-code start rejected");
                            send_error(
                                &mut stream,
                                handshake_deadline,
                                pairing_error_reason(error),
                            );
                            break;
                        }
                    };
                    let mut reply = Vec::with_capacity(1 + server_message.len());
                    reply.push(TAG_PAKE_REPLY);
                    reply.extend_from_slice(&server_message);
                    if stream
                        .write_frame_until(&reply, handshake_deadline)
                        .is_err()
                    {
                        shared.record_source_failure(source);
                        record_failed_attempt(&shared);
                        emit_pairing_failed(&shared, source, "short-code reply failed");
                        break;
                    }
                    pake_peer = peer;
                    pake_guard = Some(guard);
                    stage = Stage::AwaitPakeFinish { slot_key };
                    continue;
                }
                if body.first() == Some(&1) && matches!(body.len(), 66 | 82 | 98) {
                    let secret = shared.pairing.with_window(|window, now| {
                        window.refresh(now);
                        window
                            .qr_payload()
                            .and_then(|payload| pair::parse_qr(payload.as_str()))
                    });
                    let Some(secret) = secret else {
                        send_error(&mut stream, handshake_deadline, "not-waiting");
                        break;
                    };
                    let (reply, session) = match wire::make_hello(&secret, &body) {
                        Ok(result) => result,
                        Err(_) => {
                            record_failed_attempt(&shared);
                            shared.record_source_failure(source);
                            emit_pairing_failed(&shared, source, "invalid QR link hello");
                            send_error(&mut stream, handshake_deadline, "malformed");
                            break;
                        }
                    };
                    if stream
                        .write_frame_until(&reply, handshake_deadline)
                        .is_err()
                    {
                        record_failed_attempt(&shared);
                        shared.record_source_failure(source);
                        emit_pairing_failed(&shared, source, "QR hello reply failed");
                        break;
                    }
                    let mut session = session;
                    let ready = match session.seal(br#"{"type":"ready"}"#) {
                        Ok(ready) => ready,
                        Err(_) => {
                            record_failed_attempt(&shared);
                            shared.record_source_failure(source);
                            emit_pairing_failed(&shared, source, "QR ready seal failed");
                            break;
                        }
                    };
                    if stream
                        .write_frame_until(&ready, handshake_deadline)
                        .is_err()
                    {
                        record_failed_attempt(&shared);
                        shared.record_source_failure(source);
                        emit_pairing_failed(&shared, source, "QR ready reply failed");
                        break;
                    }
                    stage = Stage::AwaitReady {
                        session,
                        psk: Zeroizing::new(secret),
                        fallback_peer: format!("android-{source}"),
                        mode: ReadyMode::Qr,
                    };
                    continue;
                }
                shared.record_source_failure(source);
                send_error(&mut stream, handshake_deadline, "unsupported");
                break;
            }
            Stage::AwaitPakeFinish { slot_key } => {
                let body = match read_checked(&mut stream, config, stop, handshake_deadline) {
                    Ok(body) => body,
                    Err(_) => {
                        shared.record_source_failure(source);
                        emit_pairing_failed(
                            &shared,
                            source,
                            "short-code handshake did not complete",
                        );
                        break;
                    }
                };
                let Some((client_message, confirm)) = parse_pake_finish(&body) else {
                    if let Some(mut guard) = pake_guard.take() {
                        guard.disarm();
                    }
                    shared.pairing.with_window(|window, now| {
                        let _ = window.record_failed_attempt(now);
                        window.short_code_abort(&slot_key);
                    });
                    shared.record_source_failure(source);
                    emit_pairing_failed(&shared, source, "invalid short-code finish");
                    send_error(&mut stream, handshake_deadline, "malformed");
                    break;
                };
                let result = shared.pairing.with_window(|window, now| {
                    window.short_code_finish_for(&slot_key, client_message, &confirm, now)
                });
                if let Some(mut guard) = pake_guard.take() {
                    guard.disarm();
                }
                match result {
                    Ok(accepted) => {
                        let psk = Zeroizing::new(accepted.psk);
                        let server_confirm = accepted.server_confirm;
                        let confirmation_id = accepted.confirmation_id;
                        let mut reply = Vec::with_capacity(1 + server_confirm.len());
                        reply.push(TAG_PAKE_ACCEPT);
                        reply.extend_from_slice(&server_confirm);
                        if stream
                            .write_frame_until(&reply, handshake_deadline)
                            .is_err()
                        {
                            abort_confirmation(&shared, confirmation_id);
                            shared.record_source_failure(source);
                            emit_pairing_failed(
                                &shared,
                                source,
                                "short-code acceptance reply failed",
                            );
                            break;
                        }
                        stage = Stage::AwaitLinkHello {
                            psk,
                            peer_hint: pake_peer.take(),
                            confirmation_id,
                        };
                        continue;
                    }
                    Err(error) => {
                        shared.record_source_failure(source);
                        emit_pairing_failed(&shared, source, "short-code confirmation failed");
                        send_error(&mut stream, handshake_deadline, pairing_error_reason(error));
                        break;
                    }
                }
            }
            Stage::AwaitLinkHello {
                psk,
                peer_hint,
                confirmation_id,
            } => {
                let body = match read_checked(&mut stream, config, stop, handshake_deadline) {
                    Ok(body) => body,
                    Err(_) => {
                        abort_confirmation(&shared, confirmation_id);
                        shared.record_source_failure(source);
                        emit_pairing_failed(
                            &shared,
                            source,
                            "secure link handshake did not complete",
                        );
                        break;
                    }
                };
                if body.len() > MAX_HANDSHAKE_BODY
                    || body.first() != Some(&1)
                    || !matches!(body.len(), 66 | 82 | 98)
                {
                    abort_confirmation(&shared, confirmation_id);
                    shared.record_source_failure(source);
                    send_error(&mut stream, handshake_deadline, "malformed");
                    emit_pairing_failed(&shared, source, "invalid secure link hello");
                    break;
                }
                let (reply, mut session) = match wire::make_hello(psk.as_ref(), &body) {
                    Ok(result) => result,
                    Err(_) => {
                        abort_confirmation(&shared, confirmation_id);
                        shared.record_source_failure(source);
                        send_error(&mut stream, handshake_deadline, "malformed");
                        emit_pairing_failed(&shared, source, "invalid secure link hello");
                        break;
                    }
                };
                if stream
                    .write_frame_until(&reply, handshake_deadline)
                    .is_err()
                {
                    abort_confirmation(&shared, confirmation_id);
                    shared.record_source_failure(source);
                    emit_pairing_failed(&shared, source, "secure link reply failed");
                    break;
                }
                let ready = match session.seal(br#"{"type":"ready"}"#) {
                    Ok(ready) => ready,
                    Err(_) => {
                        abort_confirmation(&shared, confirmation_id);
                        shared.record_source_failure(source);
                        emit_pairing_failed(&shared, source, "secure link ready seal failed");
                        break;
                    }
                };
                if stream
                    .write_frame_until(&ready, handshake_deadline)
                    .is_err()
                {
                    abort_confirmation(&shared, confirmation_id);
                    shared.record_source_failure(source);
                    emit_pairing_failed(&shared, source, "secure link ready reply failed");
                    break;
                }
                let psk = Zeroizing::new(*psk);
                let fallback_peer = peer_hint.unwrap_or_else(|| format!("android-{source}"));
                stage = Stage::AwaitReady {
                    session,
                    psk,
                    fallback_peer,
                    mode: ReadyMode::ShortCode { confirmation_id },
                };
                continue;
            }
            Stage::AwaitReady {
                mut session,
                mut psk,
                fallback_peer,
                mode,
            } => {
                let body = match read_checked(&mut stream, config, stop, handshake_deadline) {
                    Ok(body) => body,
                    Err(_) => {
                        fail_ready_attempt(&shared, mode);
                        shared.record_source_failure(source);
                        emit_pairing_failed(&shared, source, "ready confirmation failed");
                        break;
                    }
                };
                let plaintext = match session.open(&body) {
                    Ok(plaintext) => plaintext,
                    Err(_) => {
                        fail_ready_attempt(&shared, mode);
                        shared.record_source_failure(source);
                        send_error(&mut stream, handshake_deadline, "ready-rejected");
                        emit_pairing_failed(&shared, source, "ready confirmation rejected");
                        break;
                    }
                };
                let peer_id = match parse_ready_peer(&plaintext, &fallback_peer) {
                    Ok(peer) => peer,
                    Err(()) => {
                        fail_ready_attempt(&shared, mode);
                        shared.record_source_failure(source);
                        send_error(&mut stream, handshake_deadline, "malformed");
                        emit_pairing_failed(&shared, source, "invalid ready message");
                        break;
                    }
                };
                let final_psk = match mode {
                    ReadyMode::Qr => match shared
                        .pairing
                        .with_window(|window, now| window.authenticate_qr_session(now))
                    {
                        Ok(secret) => secret,
                        Err(error) => {
                            shared.record_source_failure(source);
                            emit_pairing_failed(&shared, source, pairing_error_reason(error));
                            break;
                        }
                    },
                    ReadyMode::ShortCode { confirmation_id } => {
                        match shared.pairing.with_window(|window, now| {
                            window.complete_short_code_confirmation(confirmation_id, now)
                        }) {
                            Ok(()) => *psk,
                            Err(error) => {
                                shared.record_source_failure(source);
                                emit_pairing_failed(&shared, source, pairing_error_reason(error));
                                break;
                            }
                        }
                    }
                };
                psk.zeroize();
                if !shared.handler.handle(LanEvent::Paired {
                    peer_id,
                    source,
                    psk: final_psk,
                }) {
                    break;
                }
                run_session(&mut stream, &shared, session);
                break;
            }
        }
    }
}

fn run_session(stream: &mut FrameStream, shared: &ServerShared, mut session: Session) {
    let config = &shared.config;
    let stop = &shared.stop;
    loop {
        if stop.load(Ordering::SeqCst) {
            break;
        }
        let deadline = Instant::now() + config.idle_timeout;
        let body = match read_checked(stream, config, stop, deadline) {
            Ok(body) => body,
            Err(_) => break,
        };
        let plaintext = match session.open(&body) {
            Ok(plaintext) => plaintext,
            Err(_) => break,
        };
        match session_reply(&plaintext) {
            Ok(Some(reply)) => {
                let sealed = match session.seal(&reply) {
                    Ok(sealed) => sealed,
                    Err(_) => break,
                };
                if stream
                    .write_frame(&sealed, config.handshake_timeout)
                    .is_err()
                {
                    break;
                }
            }
            Ok(None) => {}
            Err(()) => break,
        }
    }
}

enum Stage {
    Initial,
    AwaitPakeFinish {
        slot_key: String,
    },
    AwaitLinkHello {
        psk: Zeroizing<[u8; 32]>,
        peer_hint: Option<String>,
        confirmation_id: u64,
    },
    AwaitReady {
        session: Session,
        psk: Zeroizing<[u8; 32]>,
        fallback_peer: String,
        mode: ReadyMode,
    },
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn error_truncation_is_utf8_safe() {
        assert_eq!(truncate_error_message("short reason"), "short reason");
        let multibyte = "€".repeat(100);
        let truncated = truncate_error_message(&multibyte);
        assert!(truncated.len() <= MAX_ERROR_MESSAGE);
        assert!(truncated.len() > 0);
        assert!(std::str::from_utf8(truncated.as_bytes()).is_ok());
        assert!(truncated.chars().all(|ch| ch == '€'));
        // A boundary that falls inside a multi-byte character backs off.
        let mixed = format!("a{}", "€".repeat(100));
        let truncated = truncate_error_message(&mixed);
        assert!(truncated.len() <= MAX_ERROR_MESSAGE);
        assert!(mixed.starts_with(truncated));
    }

    #[test]
    fn limit_state_prunes_stale_sources_and_keeps_active_or_blocked() {
        let config = LanConfig::default();
        let now = Instant::now();
        let mut limits = LimitState::default();
        let stale: Ipv4Addr = "10.0.0.1".parse().unwrap();
        let active: Ipv4Addr = "10.0.0.2".parse().unwrap();
        let blocked: Ipv4Addr = "10.0.0.3".parse().unwrap();
        let old = now - (LIMIT_RETENTION_MARGIN + Duration::from_secs(3600));
        for source in [stale, active, blocked] {
            limits.last_seen.insert(source, old);
            limits.connects.insert(source, VecDeque::from([old]));
            limits.failures.insert(source, VecDeque::from([old]));
        }
        limits.active_per_source.insert(active, 1);
        limits
            .blocked_until
            .insert(blocked, now + Duration::from_secs(30));
        limits.prune(now, &config);
        assert!(!limits.last_seen.contains_key(&stale));
        assert!(!limits.connects.contains_key(&stale));
        assert!(!limits.failures.contains_key(&stale));
        assert!(limits.last_seen.contains_key(&active));
        assert!(limits.last_seen.contains_key(&blocked));
    }
}
