use ezcall_protocol::lan::*;
use ezcall_protocol::pair::LanBeacon;
use ezcall_protocol::pairing::{PairingPhase, PairingWindow};
use ezcall_protocol::pake::ShortCodeClient;
use ezcall_protocol::wire::{frame, CentralHello, FrameReader, WireError};
use std::collections::VecDeque;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream, UdpSocket};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const SECRET: [u8; 32] = [0x11; 32];
const CODE: [u8; 6] = *b"123456";
const NONCE: [u8; 16] = [0x22; 16];

#[derive(Debug, Clone, PartialEq, Eq)]
enum Recorded {
    Paired {
        peer_id: String,
        source: Ipv4Addr,
        psk: [u8; 32],
    },
    Failed {
        source: Ipv4Addr,
        reason: String,
    },
}

struct TestRig {
    server: Option<LanServer>,
    pairing: Arc<SharedPairing>,
    events: Arc<Mutex<Vec<Recorded>>>,
}

impl TestRig {
    fn start(config: LanConfig) -> Self {
        Self::start_with_window(config, 180_000, 5)
    }

    fn start_with_window(mut config: LanConfig, ttl_ms: u64, max_attempts: u8) -> Self {
        config.device_name = "Test Desktop".to_owned();
        config.allow_loopback = true;
        config.bind_addrs = Some(vec![Ipv4Addr::LOCALHOST]);
        config.tcp_port = 0;
        let events: Arc<Mutex<Vec<Recorded>>> = Arc::new(Mutex::new(Vec::new()));
        let pairing = Arc::new(SharedPairing::new(PairingWindow::new_with(
            SECRET,
            CODE,
            NONCE,
            0,
            ttl_ms,
            max_attempts,
        )));
        let handler = {
            let events = events.clone();
            move |event: LanEvent| {
                let recorded = match &event {
                    LanEvent::Paired {
                        peer_id,
                        source,
                        psk,
                    } => Recorded::Paired {
                        peer_id: peer_id.clone(),
                        source: *source,
                        psk: *psk,
                    },
                    LanEvent::PairingFailed { source, reason } => Recorded::Failed {
                        source: *source,
                        reason: reason.clone(),
                    },
                };
                events.lock().unwrap().push(recorded);
                true
            }
        };
        let server = LanServer::start(config, pairing.clone(), handler).unwrap();
        Self {
            server: Some(server),
            pairing,
            events,
        }
    }

    fn base_config() -> LanConfig {
        LanConfig {
            discovery_port: 0,
            handshake_timeout: Duration::from_millis(500),
            idle_timeout: Duration::from_secs(1),
            ..LanConfig::default()
        }
    }

    fn addr(&self) -> SocketAddr {
        self.server.as_ref().unwrap().endpoints()[0]
    }

    fn wait_event(&self, timeout: Duration, predicate: impl Fn(&Recorded) -> bool) -> Recorded {
        let deadline = Instant::now() + timeout;
        loop {
            {
                let events = self.events.lock().unwrap();
                if let Some(found) = events.iter().find(|event| predicate(event)) {
                    return found.clone();
                }
            }
            if Instant::now() >= deadline {
                panic!("event not observed; got {:?}", self.events.lock().unwrap());
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    fn events(&self) -> Vec<Recorded> {
        self.events.lock().unwrap().clone()
    }

    fn shutdown(mut self) {
        if let Some(server) = self.server.take() {
            server.shutdown();
        }
    }
}

struct Client {
    stream: TcpStream,
    reader: FrameReader,
    queue: VecDeque<Vec<u8>>,
}

impl Client {
    fn connect(addr: SocketAddr) -> io::Result<Self> {
        let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(1))?;
        Self::from_stream(stream)
    }

    fn from_stream(stream: TcpStream) -> io::Result<Self> {
        stream.set_nodelay(true)?;
        Ok(Self {
            stream,
            reader: FrameReader::new(),
            queue: VecDeque::new(),
        })
    }

    fn send(&mut self, body: &[u8]) -> io::Result<()> {
        let bytes = frame(body).map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, e))?;
        self.stream.write_all(&bytes)?;
        self.stream.flush()
    }

    fn recv(&mut self, timeout: Duration) -> io::Result<Vec<u8>> {
        if let Some(body) = self.queue.pop_front() {
            return Ok(body);
        }
        let deadline = Instant::now() + timeout;
        loop {
            let now = Instant::now();
            if now >= deadline {
                return Err(io::Error::new(io::ErrorKind::TimedOut, "timeout"));
            }
            let slice = (deadline - now)
                .min(Duration::from_millis(50))
                .max(Duration::from_millis(1));
            self.stream.set_read_timeout(Some(slice))?;
            let mut buffer = [0u8; 4096];
            match self.stream.read(&mut buffer) {
                Ok(0) => {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "closed"));
                }
                Ok(count) => {
                    let mut delivered = Vec::new();
                    self.reader
                        .feed(&buffer[..count], |body| delivered.push(body.to_vec()))
                        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "frame"))?;
                    self.queue.extend(delivered);
                    if let Some(body) = self.queue.pop_front() {
                        return Ok(body);
                    }
                }
                Err(error)
                    if matches!(
                        error.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    continue;
                }
                Err(error) => return Err(error),
            }
        }
    }

    fn is_closed(&mut self, timeout: Duration) -> bool {
        match self.recv(timeout) {
            Ok(_) => false,
            Err(error) => matches!(
                error.kind(),
                io::ErrorKind::UnexpectedEof
                    | io::ErrorKind::ConnectionReset
                    | io::ErrorKind::ConnectionAborted
                    | io::ErrorKind::BrokenPipe
            ),
        }
    }
}

fn wait_until(timeout: Duration, predicate: impl Fn() -> bool) -> bool {
    let deadline = Instant::now() + timeout;
    loop {
        if predicate() {
            return true;
        }
        if Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

fn qr_session(
    client: &mut Client,
    secret: &[u8; 32],
    peer: Option<&str>,
) -> ezcall_protocol::Session {
    let central = CentralHello::generate();
    client.send(&central.request()).unwrap();
    let reply = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(reply.len(), 98);
    let mut session = central.accept(secret, &reply).unwrap();
    let ready = client.recv(Duration::from_secs(2)).unwrap();
    let plaintext = session.open(&ready).unwrap();
    let value: serde_json::Value = serde_json::from_slice(&plaintext).unwrap();
    assert_eq!(value["type"], "ready");
    let ready_payload = match peer {
        Some(peer) => format!(r#"{{"type":"ready","peer":"{peer}"}}"#),
        None => r#"{"type":"ready"}"#.to_owned(),
    };
    let sealed = session.seal(ready_payload.as_bytes()).unwrap();
    client.send(&sealed).unwrap();
    session
}

fn pake_start(
    client: &mut Client,
    code: &str,
    peer: Option<&str>,
) -> (ShortCodeClient, Vec<u8>, Vec<u8>) {
    let (state, client_message) = ShortCodeClient::start(code, &NONCE).unwrap();
    let mut body = Vec::new();
    body.push(TAG_PAKE_START);
    body.extend_from_slice(&client_message);
    if let Some(peer) = peer {
        body.extend_from_slice(peer.as_bytes());
    }
    client.send(&body).unwrap();
    let reply = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(reply[0], TAG_PAKE_REPLY);
    assert_eq!(reply.len(), 1 + PAKE_MESSAGE_LEN);
    let server_message = reply[1..].to_vec();
    (state, client_message, server_message)
}

fn pake_finish_frame(client_message: &[u8], confirm: &[u8; 32]) -> Vec<u8> {
    let mut body = Vec::new();
    body.push(TAG_PAKE_FINISH);
    body.push(client_message.len() as u8);
    body.extend_from_slice(client_message);
    body.extend_from_slice(confirm);
    body
}

#[test]
fn lan_ipv4_filter_and_bind_policy() {
    for good in [
        Ipv4Addr::new(10, 0, 0, 1),
        Ipv4Addr::new(172, 16, 0, 1),
        Ipv4Addr::new(172, 31, 255, 254),
        Ipv4Addr::new(192, 168, 1, 20),
        Ipv4Addr::new(169, 254, 10, 20),
    ] {
        assert!(is_lan_ipv4(good), "{good}");
    }
    for bad in [
        Ipv4Addr::UNSPECIFIED,
        Ipv4Addr::LOCALHOST,
        Ipv4Addr::new(8, 8, 8, 8),
        Ipv4Addr::new(172, 32, 0, 1),
        Ipv4Addr::new(100, 64, 0, 1),
        Ipv4Addr::BROADCAST,
    ] {
        assert!(!is_lan_ipv4(bad), "{bad}");
    }

    // Public addresses are refused before any socket is bound.
    let config = LanConfig {
        device_name: "Test".into(),
        bind_addrs: Some(vec![Ipv4Addr::new(8, 8, 8, 8)]),
        ..LanConfig::default()
    };
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| true).err().unwrap();
    assert!(matches!(error, LanError::NonLanBind(ip) if ip == Ipv4Addr::new(8, 8, 8, 8)));

    // Loopback requires the explicit test flag.
    let config = LanConfig {
        device_name: "Test".into(),
        bind_addrs: Some(vec![Ipv4Addr::LOCALHOST]),
        allow_loopback: false,
        ..LanConfig::default()
    };
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| true).err().unwrap();
    assert!(matches!(error, LanError::NonLanBind(_)));

    // Non-matching discovery targets are refused.
    let config = LanConfig {
        device_name: "Test".into(),
        bind_addrs: Some(vec![Ipv4Addr::LOCALHOST]),
        allow_loopback: true,
        discovery_targets: Some(vec![SocketAddr::new(
            IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)),
            8765,
        )]),
        ..LanConfig::default()
    };
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| true).err().unwrap();
    assert!(matches!(error, LanError::InvalidDiscoveryTarget(_)));
}

#[test]
fn beacon_is_private_udp_only_and_carries_no_credentials() {
    let receiver = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    receiver
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let target = receiver.local_addr().unwrap();

    let mut config = TestRig::base_config();
    config.discovery_port = target.port();
    config.discovery_targets = Some(vec![target]);
    config.beacon_interval = Duration::from_millis(30);
    let rig = TestRig::start(config);

    let mut buffer = [0u8; 1024];
    let (count, from) = receiver.recv_from(&mut buffer).unwrap();
    assert_eq!(from.ip(), IpAddr::V4(Ipv4Addr::LOCALHOST));
    let json = std::str::from_utf8(&buffer[..count]).unwrap();
    let beacon = LanBeacon::from_json(json).unwrap();
    assert_eq!(beacon.version, 1);
    assert_eq!(beacon.name, "Test Desktop");
    assert_eq!(beacon.port, rig.server.as_ref().unwrap().port());
    assert_eq!(beacon.nonce, ezcall_protocol::pair::encode_nonce(&NONCE));
    assert!(!json.contains("123456"));
    assert!(!json.contains(&ezcall_protocol::pair::encode_qr(&SECRET)));
    assert!(!json.contains("xcall:v1:"));

    rig.shutdown();
}

#[test]
fn qr_handshake_persists_event_then_secure_ping_channel() {
    let mut config = TestRig::base_config();
    config.idle_timeout = Duration::from_secs(2);
    let rig = TestRig::start(config);
    let addr = rig.addr();

    let mut client = Client::connect(addr).unwrap();
    let mut session = qr_session(&mut client, &SECRET, Some("Pixel Test"));

    let paired = rig.wait_event(Duration::from_secs(2), |event| {
        matches!(event, Recorded::Paired { .. })
    });
    match paired {
        Recorded::Paired {
            peer_id,
            source,
            psk,
        } => {
            assert_eq!(peer_id, "Pixel Test");
            assert_eq!(source, Ipv4Addr::LOCALHOST);
            assert_eq!(psk, SECRET);
        }
        _ => unreachable!(),
    }
    assert_eq!(rig.pairing.phase(), PairingPhase::Authenticated);

    // Authenticated ping/pong over Session-sealed frames.
    let ping = session.seal(br#"{"type":"ping","id":"p1"}"#).unwrap();
    client.send(&ping).unwrap();
    let pong_frame = client.recv(Duration::from_secs(2)).unwrap();
    let plaintext = session.open(&pong_frame).unwrap();
    let value: serde_json::Value = serde_json::from_slice(&plaintext).unwrap();
    assert_eq!(value["type"], "pong");
    assert_eq!(value["id"], "p1");

    // A tampered sealed frame closes the session/connection.
    let mut bad = pong_frame.clone();
    bad[10] ^= 0x80;
    client.send(&bad).unwrap();
    assert!(client.is_closed(Duration::from_secs(2)));
    assert_eq!(rig.events().len(), 1);
    rig.shutdown();
}

#[test]
fn wrong_qr_secret_consumes_an_attempt_and_does_not_pair() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let central = CentralHello::generate();
    client.send(&central.request()).unwrap();
    let reply = client.recv(Duration::from_secs(2)).unwrap();
    let wrong_secret = [0x99u8; 32];
    assert!(matches!(
        central.accept(&wrong_secret, &reply),
        Err(WireError::ProofMismatch)
    ));
    drop(client);
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.attempts_remaining())
            == 4
    }));
    assert!(rig
        .events()
        .iter()
        .all(|event| !matches!(event, Recorded::Paired { .. })));
    assert_eq!(rig.pairing.phase(), PairingPhase::Waiting);
    rig.shutdown();
}

#[test]
fn short_code_pake_manual_info_and_link_handshake() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();

    // Manual IP:port fallback obtains the public session nonce.
    client.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);
    assert_eq!(&info[1..], &NONCE);

    let (state, client_message, server_message) =
        pake_start(&mut client, "123456", Some("Pixel 9"));
    let done = state.finish(&server_message).unwrap();
    client
        .send(&pake_finish_frame(&client_message, &done.confirm))
        .unwrap();
    let accept = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    assert_eq!(accept.len(), 1 + 32);
    let server_confirm: [u8; 32] = accept[1..].try_into().unwrap();
    assert!(done.verify_desktop(&server_confirm));

    // Link handshake with the PAKE-derived PSK on the same connection.
    let mut session = qr_session(&mut client, &done.psk, None);
    let paired = rig.wait_event(Duration::from_secs(2), |event| {
        matches!(event, Recorded::Paired { .. })
    });
    match paired {
        Recorded::Paired {
            peer_id,
            psk,
            source,
        } => {
            assert_eq!(peer_id, "Pixel 9");
            assert_eq!(psk, done.psk);
            assert_eq!(source, Ipv4Addr::LOCALHOST);
        }
        _ => unreachable!(),
    }
    let ping = session.seal(br#"{"type":"ping","id":"manual"}"#).unwrap();
    client.send(&ping).unwrap();
    let pong = client.recv(Duration::from_secs(2)).unwrap();
    let plaintext = session.open(&pong).unwrap();
    let value: serde_json::Value = serde_json::from_slice(&plaintext).unwrap();
    assert_eq!(value["id"], "manual");
    rig.shutdown();
}

#[test]
fn wrong_short_code_rejects_and_frees_slot() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let (state, client_message, server_message) = pake_start(&mut client, "000000", None);
    let done = state.finish(&server_message).unwrap();
    client
        .send(&pake_finish_frame(&client_message, &done.confirm))
        .unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "rejected");
    assert!(client.is_closed(Duration::from_secs(2)));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.active_pake_slots() == 0)
    }));
    assert_eq!(rig.pairing.phase(), PairingPhase::Waiting);
    assert!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining())
            == 4
    );

    // The correct code works afterwards on a fresh connection.
    let mut client = Client::connect(addr).unwrap();
    let (state, client_message, server_message) = pake_start(&mut client, "123456", None);
    let done = state.finish(&server_message).unwrap();
    client
        .send(&pake_finish_frame(&client_message, &done.confirm))
        .unwrap();
    let accept = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    rig.shutdown();
}

#[test]
fn second_peer_cannot_overwrite_active_pake_slot() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut first = Client::connect(addr).unwrap();
    let (state1, message1, server1) = pake_start(&mut first, "123456", Some("First"));

    // A second connection from the same peer address is rejected as busy and
    // must not disturb the first handshake or consume an attempt.
    let mut second = Client::connect(addr).unwrap();
    let (_, message2) = ShortCodeClient::start("123456", &NONCE).unwrap();
    let mut body = vec![TAG_PAKE_START];
    body.extend_from_slice(&message2);
    second.send(&body).unwrap();
    let error = second.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "busy");
    assert!(second.is_closed(Duration::from_secs(2)));
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        5
    );

    // First peer still completes its handshake.
    let done = state1.finish(&server1).unwrap();
    first
        .send(&pake_finish_frame(&message1, &done.confirm))
        .unwrap();
    let accept = first.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    let server_confirm: [u8; 32] = accept[1..].try_into().unwrap();
    assert!(done.verify_desktop(&server_confirm));
    rig.shutdown();
}

#[test]
fn handshake_timeout_and_source_rate_limiting() {
    let mut config = TestRig::base_config();
    config.handshake_timeout = Duration::from_millis(120);
    config.connection_rate_max = 1;
    config.connection_rate_window = Duration::from_secs(5);
    config.max_connections_per_source = 2;
    let rig = TestRig::start(config);
    let addr = rig.addr();

    // Idle connection is closed by the handshake timeout.
    let started = Instant::now();
    let mut idle = Client::connect(addr).unwrap();
    assert!(idle.is_closed(Duration::from_secs(2)));
    assert!(started.elapsed() >= Duration::from_millis(80));

    // The connection attempt was counted: a new connection from the same
    // source within the rate window is dropped even though the first closed.
    let mut limited = Client::connect(addr).unwrap();
    assert!(limited.is_closed(Duration::from_secs(1)));
    rig.shutdown();
}

#[test]
fn per_source_connection_cap_does_not_drop_existing_connection() {
    let mut config = TestRig::base_config();
    config.max_connections_per_source = 1;
    config.connection_rate_max = 10;
    let rig = TestRig::start(config);
    let addr = rig.addr();

    let mut first = Client::connect(addr).unwrap();
    first.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = first.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);

    let mut second = match Client::connect(addr) {
        Ok(client) => client,
        Err(_) => {
            // Some platforms may refuse the extra TCP handshake immediately.
            rig.shutdown();
            drop(first);
            return;
        }
    };
    assert!(second.is_closed(Duration::from_secs(1)));
    // First connection is unaffected (idle for 100 ms, not closed).
    assert!(!first.is_closed(Duration::from_millis(100)));
    rig.shutdown();
}

#[test]
fn idle_paired_session_expires() {
    let mut config = TestRig::base_config();
    config.idle_timeout = Duration::from_millis(150);
    let rig = TestRig::start(config);
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let _session = qr_session(&mut client, &SECRET, None);
    rig.wait_event(Duration::from_secs(2), |event| {
        matches!(event, Recorded::Paired { .. })
    });
    assert!(client.is_closed(Duration::from_secs(2)));
    rig.shutdown();
}

#[test]
fn per_connection_frame_rate_limit_closes_flood() {
    let mut config = TestRig::base_config();
    config.max_frames_per_connection = 4;
    config.frame_rate_window = Duration::from_secs(5);
    config.idle_timeout = Duration::from_secs(2);
    let rig = TestRig::start(config);
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let mut session = qr_session(&mut client, &SECRET, None);
    // Handshake consumed two frames (hello + ready); two more are allowed.
    for id in ["a", "b"] {
        let ping = session
            .seal(format!(r#"{{"type":"ping","id":"{id}"}}"#).as_bytes())
            .unwrap();
        client.send(&ping).unwrap();
        let pong = client.recv(Duration::from_secs(2)).unwrap();
        session.open(&pong).unwrap();
    }
    // Third session frame exceeds the 4-frame budget and the server closes.
    let ping = session.seal(br#"{"type":"ping","id":"c"}"#).unwrap();
    let _ = client.send(&ping);
    assert!(client.is_closed(Duration::from_secs(2)));
    rig.shutdown();
}

fn wait_until_refused(addr: SocketAddr, timeout: Duration) -> bool {
    wait_until(timeout, || {
        TcpStream::connect_timeout(&addr, Duration::from_millis(100)).is_err()
    })
}

fn assert_credentials_hidden(rig: &TestRig) {
    rig.pairing.with_window(|window, _| {
        assert!(window.qr_payload().is_none());
        assert!(window.code_display().is_none());
        assert!(window.nonce().is_none());
        assert!(window.beacon("Desktop", 8765).unwrap().is_none());
    });
}

#[test]
fn window_expiry_closes_listener_and_hides_credentials() {
    let rig = TestRig::start_with_window(TestRig::base_config(), 150, 5);
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    client.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing.phase() == PairingPhase::Expired
    }));
    assert_credentials_hidden(&rig);
    assert!(wait_until_refused(addr, Duration::from_secs(2)));
    assert!(client.is_closed(Duration::from_secs(2)));
    rig.shutdown();
}

#[test]
fn lockout_after_wrong_codes_closes_listener() {
    let mut config = TestRig::base_config();
    // Keep the source unblocked so the window's 5-attempt lockout is what ends
    // the window in this test.
    config.source_failure_max = 100;
    config.connection_rate_max = 100;
    config.max_connections_per_source = 4;
    let rig = TestRig::start(config);
    let addr = rig.addr();
    for attempt in 1..=5 {
        let mut client = Client::connect(addr).unwrap();
        let (state, client_message, server_message) = pake_start(&mut client, "000000", None);
        let done = state.finish(&server_message).unwrap();
        client
            .send(&pake_finish_frame(&client_message, &done.confirm))
            .unwrap();
        let error = client.recv(Duration::from_secs(2)).unwrap();
        assert_eq!(error[0], TAG_ERROR);
        let expected = if attempt == 5 { "locked" } else { "rejected" };
        assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), expected);
        assert!(client.is_closed(Duration::from_secs(2)));
    }
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing.phase() == PairingPhase::Locked
    }));
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        0
    );
    assert_credentials_hidden(&rig);
    assert!(
        rig.events()
            .iter()
            .filter(|event| matches!(event, Recorded::Failed { .. }))
            .count()
            >= 5
    );
    assert!(wait_until_refused(addr, Duration::from_secs(2)));
    rig.shutdown();
}

#[test]
fn source_failure_limit_blocks_and_recovers() {
    let mut config = TestRig::base_config();
    config.source_failure_max = 2;
    config.source_block_duration = Duration::from_millis(250);
    config.source_failure_window = Duration::from_secs(5);
    config.connection_rate_max = 30;
    config.max_connections_per_source = 4;
    let rig = TestRig::start(config);
    let addr = rig.addr();

    for _ in 0..2 {
        let mut client = Client::connect(addr).unwrap();
        client.send(&[0x55]).unwrap();
        let error = client.recv(Duration::from_secs(2)).unwrap();
        assert_eq!(error[0], TAG_ERROR);
        assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "unsupported");
        assert!(client.is_closed(Duration::from_secs(2)));
    }
    // Third connection from the blocked source is dropped before any frame.
    let mut blocked = Client::connect(addr).unwrap();
    assert!(blocked.is_closed(Duration::from_secs(1)));

    // After the short block duration the source can connect again.
    let deadline = Instant::now() + Duration::from_secs(2);
    loop {
        if let Ok(mut client) = Client::connect(addr) {
            if client.send(&[TAG_INFO_REQUEST]).is_ok() {
                if let Ok(info) = client.recv(Duration::from_millis(300)) {
                    if info.first() == Some(&TAG_INFO_REPLY) {
                        break;
                    }
                }
            }
        }
        assert!(Instant::now() < deadline, "source never unblocked");
        std::thread::sleep(Duration::from_millis(25));
    }
    rig.shutdown();
}

#[test]
fn total_connection_cap_drops_new_connection_and_recovers() {
    let mut config = TestRig::base_config();
    config.max_connections = 1;
    config.max_connections_per_source = 4;
    config.connection_rate_max = 30;
    let rig = TestRig::start(config);
    let addr = rig.addr();
    let mut first = Client::connect(addr).unwrap();
    first.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = first.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);

    let mut second = Client::connect(addr).unwrap();
    assert!(second.is_closed(Duration::from_secs(1)));
    assert!(!first.is_closed(Duration::from_millis(100)));

    drop(first);
    let deadline = Instant::now() + Duration::from_secs(2);
    loop {
        if let Ok(mut client) = Client::connect(addr) {
            if client.send(&[TAG_INFO_REQUEST]).is_ok() {
                if let Ok(info) = client.recv(Duration::from_millis(300)) {
                    if info.first() == Some(&TAG_INFO_REPLY) {
                        break;
                    }
                }
            }
        }
        assert!(Instant::now() < deadline, "connection slot never freed");
        std::thread::sleep(Duration::from_millis(25));
    }
    rig.shutdown();
}

#[test]
fn malformed_oversized_and_unknown_handshake_frames_are_rejected() {
    let mut config = TestRig::base_config();
    config.source_failure_max = 50;
    config.connection_rate_max = 100;
    config.max_connections_per_source = 10;
    let rig = TestRig::start(config);
    let addr = rig.addr();

    // Unknown tag.
    let mut client = Client::connect(addr).unwrap();
    client.send(&[0x55]).unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "unsupported");
    assert!(client.is_closed(Duration::from_secs(2)));

    // Oversized handshake body (still within frame limit, over 256 bytes).
    let mut client = Client::connect(addr).unwrap();
    client.send(&vec![0x55u8; MAX_HANDSHAKE_BODY + 1]).unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "malformed");
    assert!(client.is_closed(Duration::from_secs(2)));

    // Malformed PAKE start consumes one attempt and emits PairingFailed.
    let mut client = Client::connect(addr).unwrap();
    client.send(&[TAG_PAKE_START, 1, 2, 3]).unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "malformed");
    assert!(client.is_closed(Duration::from_secs(2)));
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        4
    );

    // Malformed PAKE finish also consumes one attempt and clears the slot.
    let mut client = Client::connect(addr).unwrap();
    let (_, _, _) = pake_start(&mut client, "123456", None);
    client
        .send(&[TAG_PAKE_FINISH, PAKE_MESSAGE_LEN as u8])
        .unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "malformed");
    assert!(client.is_closed(Duration::from_secs(2)));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.active_pake_slots() == 0)
    }));
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        3
    );

    // A frame header claiming a length above MAX_FRAME is a protocol error.
    let mut client = Client::connect(addr).unwrap();
    client
        .stream
        .write_all(&((ezcall_protocol::wire::MAX_FRAME as u32) + 1).to_be_bytes())
        .unwrap();
    client.stream.flush().unwrap();
    assert!(client.is_closed(Duration::from_secs(2)));

    let failed = rig
        .events()
        .iter()
        .filter(|event| matches!(event, Recorded::Failed { .. }))
        .count();
    assert!(failed >= 2);
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        3
    );
    assert_eq!(rig.pairing.phase(), PairingPhase::Waiting);
    rig.shutdown();
}

#[test]
fn absolute_handshake_deadline_and_single_info_request() {
    let mut config = TestRig::base_config();
    config.handshake_timeout = Duration::from_millis(400);
    config.connection_rate_max = 20;
    config.max_connections_per_source = 4;
    config.source_failure_max = 10;
    let rig = TestRig::start(config);
    let addr = rig.addr();

    // Repeated 0x10 requests are rejected after the first instead of looping.
    let mut repeated = Client::connect(addr).unwrap();
    repeated.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = repeated.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);
    repeated.send(&[TAG_INFO_REQUEST]).unwrap();
    let error = repeated.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "repeated-info");
    assert!(repeated.is_closed(Duration::from_secs(2)));

    // The timeout is anchored at accept time across frame/stage boundaries.
    let started = Instant::now();
    let mut stalled = Client::connect(addr).unwrap();
    std::thread::sleep(Duration::from_millis(250));
    stalled.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = stalled.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);
    assert!(stalled.is_closed(Duration::from_secs(2)));
    let elapsed = started.elapsed();
    assert!(
        elapsed >= Duration::from_millis(350),
        "closed too early: {elapsed:?}"
    );
    assert!(
        elapsed < Duration::from_millis(600),
        "deadline was reset after a frame: {elapsed:?}"
    );
    rig.shutdown();
}

#[test]
fn short_code_link_failure_returns_to_waiting_and_emits_failed() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let (state, client_message, server_message) =
        pake_start(&mut client, "123456", Some("Pixel Link"));
    let done = state.finish(&server_message).unwrap();
    client
        .send(&pake_finish_frame(&client_message, &done.confirm))
        .unwrap();
    let accept = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    assert_eq!(rig.pairing.phase(), PairingPhase::Confirming);
    assert_credentials_hidden(&rig);
    // Drop before the P-256 link hello/ready completes.
    drop(client);
    assert!(wait_until(Duration::from_secs(2), || {
        rig.events()
            .iter()
            .any(|event| matches!(event, Recorded::Failed { .. }))
    }));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.attempts_remaining())
            == 4
    }));
    assert_eq!(rig.pairing.phase(), PairingPhase::Waiting);
    assert!(rig
        .events()
        .iter()
        .all(|event| !matches!(event, Recorded::Paired { .. })));

    // A fresh attempt in the same window can still pair.
    let mut retry = Client::connect(addr).unwrap();
    let mut session = qr_session(&mut retry, &SECRET, Some("Retry Peer"));
    rig.wait_event(Duration::from_secs(2), |event| {
        matches!(event, Recorded::Paired { .. })
    });
    let ping = session.seal(br#"{"type":"ping","id":"retry"}"#).unwrap();
    retry.send(&ping).unwrap();
    let pong = retry.recv(Duration::from_secs(2)).unwrap();
    session.open(&pong).unwrap();
    rig.shutdown();
}

#[test]
fn short_code_ready_failure_returns_to_waiting_and_emits_failed() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let (state, client_message, server_message) =
        pake_start(&mut client, "123456", Some("Pixel Ready"));
    let done = state.finish(&server_message).unwrap();
    client
        .send(&pake_finish_frame(&client_message, &done.confirm))
        .unwrap();
    let accept = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    let server_confirm: [u8; 32] = accept[1..].try_into().unwrap();
    assert!(done.verify_desktop(&server_confirm));

    let central = CentralHello::generate();
    client.send(&central.request()).unwrap();
    let reply = client.recv(Duration::from_secs(2)).unwrap();
    let mut session = central.accept(&done.psk, &reply).unwrap();
    let ready = client.recv(Duration::from_secs(2)).unwrap();
    let plaintext = session.open(&ready).unwrap();
    let value: serde_json::Value = serde_json::from_slice(&plaintext).unwrap();
    assert_eq!(value["type"], "ready");
    assert_eq!(rig.pairing.phase(), PairingPhase::Confirming);

    // Invalid ready payload fails confirmation; the window must not stay in a
    // false authenticated state.
    let bad_ready = session.seal(br#"{"type":"not-ready"}"#).unwrap();
    client.send(&bad_ready).unwrap();
    let error = client.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "malformed");
    assert!(client.is_closed(Duration::from_secs(2)));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.events()
            .iter()
            .any(|event| matches!(event, Recorded::Failed { .. }))
    }));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.attempts_remaining())
            == 4
    }));
    assert_eq!(rig.pairing.phase(), PairingPhase::Waiting);
    assert!(rig.pairing.with_window(|window, _| {
        window.active_pake_slots() == 0
            && window.qr_payload().is_some()
            && window.code_display().is_some()
    }));
    assert!(rig
        .events()
        .iter()
        .all(|event| !matches!(event, Recorded::Paired { .. })));
    rig.shutdown();
}

#[test]
fn wrong_qr_drop_accounts_failed_attempt_and_source_failure() {
    let mut config = TestRig::base_config();
    config.source_failure_max = 1;
    config.source_block_duration = Duration::from_secs(5);
    config.connection_rate_max = 20;
    config.max_connections_per_source = 4;
    let rig = TestRig::start(config);
    let addr = rig.addr();
    let mut client = Client::connect(addr).unwrap();
    let central = CentralHello::generate();
    client.send(&central.request()).unwrap();
    // Drop without accepting the hello/ready (wrong-QR / disconnect path).
    drop(client);
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.attempts_remaining())
            == 4
    }));
    assert!(wait_until(Duration::from_secs(2), || {
        rig.events()
            .iter()
            .any(|event| matches!(event, Recorded::Failed { .. }))
    }));
    // The failed attempt also counted as a source failure, so the source is
    // blocked (limit 1) and a fresh connection is dropped.
    let mut blocked = Client::connect(addr).unwrap();
    assert!(blocked.is_closed(Duration::from_secs(1)));
    assert!(rig
        .events()
        .iter()
        .all(|event| !matches!(event, Recorded::Paired { .. })));
    rig.shutdown();
}

#[cfg(target_os = "linux")]
mod loopback_source {
    use super::*;
    use std::os::unix::io::FromRawFd;

    #[repr(C)]
    struct SockAddrIn {
        sin_family: u16,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    extern "C" {
        fn socket(domain: i32, ty: i32, protocol: i32) -> i32;
        fn bind(fd: i32, addr: *const SockAddrIn, len: u32) -> i32;
        fn connect(fd: i32, addr: *const SockAddrIn, len: u32) -> i32;
        fn close(fd: i32) -> i32;
    }

    fn to_sockaddr(ip: Ipv4Addr, port: u16) -> SockAddrIn {
        SockAddrIn {
            sin_family: 2,
            sin_port: port.to_be(),
            sin_addr: u32::from(ip).to_be(),
            sin_zero: [0; 8],
        }
    }

    pub fn connect_from(source: Ipv4Addr, dest: SocketAddr) -> io::Result<TcpStream> {
        let SocketAddr::V4(dest) = dest else {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "IPv4 required"));
        };
        let fd = unsafe { socket(2, 1, 0) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let source_addr = to_sockaddr(source, 0);
        if unsafe { bind(fd, &source_addr, std::mem::size_of::<SockAddrIn>() as u32) } != 0 {
            let error = io::Error::last_os_error();
            unsafe { close(fd) };
            return Err(error);
        }
        let dest_addr = to_sockaddr(*dest.ip(), dest.port());
        if unsafe { connect(fd, &dest_addr, std::mem::size_of::<SockAddrIn>() as u32) } != 0 {
            let error = io::Error::last_os_error();
            unsafe { close(fd) };
            return Err(error);
        }
        Ok(unsafe { TcpStream::from_raw_fd(fd) })
    }
}

#[cfg(target_os = "linux")]
#[test]
fn distinct_loopback_sources_get_independent_pake_slots() {
    let rig = TestRig::start(TestRig::base_config());
    let addr = rig.addr();
    let stream_a = loopback_source::connect_from(Ipv4Addr::LOCALHOST, addr).unwrap();
    let mut client_a = Client::from_stream(stream_a).unwrap();
    let stream_b = loopback_source::connect_from(Ipv4Addr::new(127, 0, 0, 2), addr).unwrap();
    let mut client_b = Client::from_stream(stream_b).unwrap();

    // Peer A starts a PAKE handshake using the wrong code.
    let (state_a, message_a) = ShortCodeClient::start("000000", &NONCE).unwrap();
    let mut body_a = vec![TAG_PAKE_START];
    body_a.extend_from_slice(&message_a);
    client_a.send(&body_a).unwrap();
    let reply_a = client_a.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(reply_a[0], TAG_PAKE_REPLY);
    let server_a = reply_a[1..].to_vec();

    // Peer B from a distinct loopback source gets its own slot (not busy).
    let (state_b, message_b) = ShortCodeClient::start("123456", &NONCE).unwrap();
    let mut body_b = vec![TAG_PAKE_START];
    body_b.extend_from_slice(&message_b);
    body_b.extend_from_slice(b"Peer B");
    client_b.send(&body_b).unwrap();
    let reply_b = client_b.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(reply_b[0], TAG_PAKE_REPLY);
    let server_b = reply_b[1..].to_vec();
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.active_pake_slots()),
        2
    );

    // A's wrong finish consumes one attempt and only removes A's slot.
    let done_a = state_a.finish(&server_a).unwrap();
    client_a
        .send(&pake_finish_frame(&message_a, &done_a.confirm))
        .unwrap();
    let error = client_a.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(error[0], TAG_ERROR);
    assert_eq!(std::str::from_utf8(&error[1..]).unwrap(), "rejected");
    assert!(wait_until(Duration::from_secs(2), || {
        rig.pairing
            .with_window(|window, _| window.active_pake_slots() == 1)
    }));
    assert_eq!(
        rig.pairing
            .with_window(|window, _| window.attempts_remaining()),
        4
    );

    // B's slot survives and still completes.
    let done_b = state_b.finish(&server_b).unwrap();
    client_b
        .send(&pake_finish_frame(&message_b, &done_b.confirm))
        .unwrap();
    let accept = client_b.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(accept[0], TAG_PAKE_ACCEPT);
    let server_confirm: [u8; 32] = accept[1..].try_into().unwrap();
    assert!(done_b.verify_desktop(&server_confirm));
    rig.shutdown();
}
