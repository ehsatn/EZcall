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
    fn start(mut config: LanConfig) -> Self {
        config.device_name = "Test Desktop".to_owned();
        config.allow_loopback = true;
        config.bind_addrs = Some(vec![Ipv4Addr::LOCALHOST]);
        config.tcp_port = 0;
        let events: Arc<Mutex<Vec<Recorded>>> = Arc::new(Mutex::new(Vec::new()));
        let pairing = Arc::new(SharedPairing::new(PairingWindow::new_with(
            SECRET, CODE, NONCE, 0, 180_000, 5,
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
        let mut config = LanConfig::default();
        config.discovery_port = 0;
        config.handshake_timeout = Duration::from_millis(500);
        config.idle_timeout = Duration::from_secs(1);
        config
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
    let mut config = LanConfig::default();
    config.device_name = "Test".into();
    config.bind_addrs = Some(vec![Ipv4Addr::new(8, 8, 8, 8)]);
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| {}).err().unwrap();
    assert!(matches!(error, LanError::NonLanBind(ip) if ip == Ipv4Addr::new(8, 8, 8, 8)));

    // Loopback requires the explicit test flag.
    let mut config = LanConfig::default();
    config.device_name = "Test".into();
    config.bind_addrs = Some(vec![Ipv4Addr::LOCALHOST]);
    config.allow_loopback = false;
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| {}).err().unwrap();
    assert!(matches!(error, LanError::NonLanBind(_)));

    // Non-matching discovery targets are refused.
    let mut config = LanConfig::default();
    config.device_name = "Test".into();
    config.bind_addrs = Some(vec![Ipv4Addr::LOCALHOST]);
    config.allow_loopback = true;
    config.discovery_targets = Some(vec![SocketAddr::new(
        IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)),
        8765,
    )]);
    let pairing = Arc::new(SharedPairing::new(PairingWindow::new(0)));
    let error = LanServer::start(config, pairing, |_| {}).err().unwrap();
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
    assert!(rig.events().is_empty());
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
    // First connection is unaffected.
    first.send(&[TAG_INFO_REQUEST]).unwrap();
    let info = first.recv(Duration::from_secs(2)).unwrap();
    assert_eq!(info[0], TAG_INFO_REPLY);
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
