use ezcall_protocol::pair::{self, encode_nonce, encode_qr, parse_code, parse_nonce, parse_qr};
use ezcall_protocol::pake::ShortCodeClient;
use ezcall_protocol::pairing::{PairingError, PairingPhase, PairingWindow};

fn fixed_window(now: u64) -> PairingWindow {
    PairingWindow::new_with(
        [0x11u8; 32],
        *b"123456",
        [0x22u8; 16],
        now,
        180_000,
        5,
    )
}

#[test]
fn qr_parser_is_strict() {
    let secret = [0xABu8; 32];
    let mut payload = encode_qr(&secret);
    assert!(payload.starts_with("xcall:v1:"));
    assert_eq!(payload.len(), "xcall:v1:".len() + 43);
    assert_eq!(parse_qr(&payload), Some(secret));

    assert_eq!(parse_qr(""), None);
    assert_eq!(parse_qr("xcall:v2:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), None);
    assert_eq!(parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), None);
    assert_eq!(parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+"), None);
    assert_eq!(parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="), None);
    // Non-canonical trailing bits in the last base64url character.
    let mut non_canonical = payload.clone();
    non_canonical.push('B');
    assert_eq!(parse_qr(&non_canonical), None);
    // Right length but the padding bits are not zero for 32 bytes (43 chars, last char must be A/Q/g/w).
    let last = payload.pop().unwrap();
    if last == 'A' {
        assert_eq!(parse_qr(&format!("{payload}Q")), None);
    }
}

#[test]
fn code_and_nonce_helpers() {
    for _ in 0..200 {
        let code = pair::random_code();
        assert!(code.iter().all(u8::is_ascii_digit));
        let text = pair::format_code(&code);
        assert_eq!(text.len(), 6);
        assert_eq!(parse_code(&text), Some(code));
    }
    assert_eq!(parse_code("012345"), Some(*b"012345"));
    assert_eq!(parse_code("12345"), None);
    assert_eq!(parse_code("12345a"), None);
    assert_eq!(parse_code("١٢٣٤٥٦"), None);
    assert!(pair::codes_equal(b"123456", b"123456"));
    assert!(!pair::codes_equal(b"123456", b"123457"));

    let nonce = [0x5Au8; 16];
    let encoded = encode_nonce(&nonce);
    assert_eq!(encoded.len(), 22);
    assert_eq!(parse_nonce(&encoded), Some(nonce));
    assert_eq!(parse_nonce(&format!("{encoded}A")), None);
    assert_ne!(parse_nonce("not-a-real-nonce-value"), Some(nonce));
}

#[test]
fn discovery_beacon_never_leaks_secret_or_code() {
    let window = fixed_window(1_000);
    let beacon = window.beacon("Desktop", 8765);
    let json = beacon.to_json();
    assert!(!json.contains("11111111111"));
    assert!(!json.contains(&encode_qr(&[0x11u8; 32])));
    assert!(!json.contains("123456"));
    assert_eq!(beacon.nonce, window.nonce_b64());
    assert_eq!(pair::LanBeacon::from_json(&json), Some(beacon));

    assert!(pair::LanBeacon::from_json(r#"{"version":2,"name":"x","port":1,"nonce":"AAAAAAAAAAAAAAAAAAAAAA"}"#).is_none());
    assert!(pair::LanBeacon::from_json(r#"{"version":1,"name":"x","port":0,"nonce":"AAAAAAAAAAAAAAAAAAAAAA"}"#).is_none());
    assert!(pair::LanBeacon::from_json(r#"{"version":1,"name":"x","port":1,"nonce":"bad"}"#).is_none());
}

#[test]
fn qr_pairing_is_single_use_and_rate_limited() {
    let mut window = fixed_window(1_000);
    let wrong = encode_qr(&[0x33u8; 32]);
    assert_eq!(window.verify_qr(&wrong, 1_001), Err(PairingError::Rejected));
    assert_eq!(window.attempts_remaining(), 4);
    assert_eq!(window.verify_qr("garbage", 1_002), Err(PairingError::Rejected));
    assert_eq!(window.attempts_remaining(), 3);
    assert_eq!(window.verify_qr(&wrong, 1_003), Err(PairingError::Rejected));
    assert_eq!(window.verify_qr(&wrong, 1_004), Err(PairingError::Rejected));
    assert_eq!(window.verify_qr(&wrong, 1_005), Err(PairingError::Locked));
    assert_eq!(window.phase(), PairingPhase::Locked);
    assert_eq!(window.attempts_remaining(), 0);
    // Correct credential is refused once locked.
    let good = window.qr_payload();
    assert_eq!(window.verify_qr(&good, 1_006), Err(PairingError::Locked));

    let mut window = fixed_window(1_000);
    let good = window.qr_payload();
    assert_eq!(window.verify_qr(&good, 1_001), Ok([0x11u8; 32]));
    assert_eq!(window.phase(), PairingPhase::Authenticated);
    assert_eq!(window.verify_qr(&good, 1_002), Err(PairingError::NotWaiting));
}

#[test]
fn pairing_window_expires() {
    let mut window = fixed_window(10_000);
    assert_eq!(window.expires_at_ms(), 190_000);
    window.refresh(189_999);
    assert_eq!(window.phase(), PairingPhase::Waiting);
    assert_eq!(window.short_code_start(190_000), Err(PairingError::Expired));
    assert_eq!(window.phase(), PairingPhase::Expired);
    assert_eq!(window.verify_qr(&window.qr_payload(), 190_001), Err(PairingError::Expired));
}

fn run_short_code(
    window: &mut PairingWindow,
    code: &str,
    nonce: &[u8; 16],
    now: u64,
) -> Result<([u8; 32], bool), PairingError> {
    let (client, client_msg) = ShortCodeClient::start(code, nonce).unwrap();
    let server_msg = window.short_code_start(now)?;
    let done = client.finish(&server_msg).unwrap();
    let accepted = window.short_code_finish(&client_msg, &done.confirm, now)?;
    let verified = done.verify_desktop(&accepted.server_confirm);
    Ok((accepted.psk, verified))
}

#[test]
fn short_code_pake_authenticates_without_sending_the_code() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce();
    let (psk, server_verified) = run_short_code(&mut window, "123456", &nonce, 1_001).unwrap();
    assert!(server_verified);
    // Not equal to the QR secret; the code path yields an independent,
    // per-handshake PSK (SPAKE2 is randomized).
    assert_ne!(psk, [0x11u8; 32]);
    assert_eq!(window.phase(), PairingPhase::Authenticated);
    // Single use.
    assert_eq!(
        run_short_code(&mut window, "123456", &nonce, 1_002).unwrap_err(),
        PairingError::NotWaiting
    );
    // Two separate handshakes derive different keys.
    let mut a = fixed_window(0);
    let mut b = fixed_window(0);
    let (psk_a, _) = run_short_code(&mut a, "123456", &nonce, 1).unwrap();
    let (psk_b, _) = run_short_code(&mut b, "123456", &nonce, 1).unwrap();
    assert_ne!(psk_a, psk_b);
}

#[test]
fn wrong_short_code_consumes_attempts_then_locks() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce();
    for attempt in 1..=4 {
        assert_eq!(
            run_short_code(&mut window, "000000", &nonce, 1_000 + attempt).unwrap_err(),
            PairingError::Rejected,
            "attempt {attempt}"
        );
        assert_eq!(window.attempts_remaining(), 5 - attempt as u8);
        assert_eq!(window.phase(), PairingPhase::Waiting);
    }
    assert_eq!(
        run_short_code(&mut window, "000000", &nonce, 1_005).unwrap_err(),
        PairingError::Locked
    );
    assert_eq!(window.phase(), PairingPhase::Locked);
    assert_eq!(window.attempts_remaining(), 0);
    // Correct code cannot be used after lockout; a new window is required.
    assert_eq!(
        run_short_code(&mut window, "123456", &nonce, 1_006).unwrap_err(),
        PairingError::Locked
    );
}

#[test]
fn short_code_handshake_edge_cases() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce();

    // Finish without start.
    assert_eq!(
        window.short_code_finish(&[1, 2, 3], &[0u8; 32], 1_001).unwrap_err(),
        PairingError::NotStarted
    );

    // Malformed PAKE message does not consume an attempt.
    let _server_msg = window.short_code_start(1_001).unwrap();
    assert_eq!(
        window.short_code_finish(&[0u8; 4], &[0u8; 32], 1_002).unwrap_err(),
        PairingError::InvalidHandshake
    );
    assert_eq!(window.attempts_remaining(), 5);

    // Valid PAKE message with a bogus confirmation consumes exactly one attempt.
    let (client, client_msg) = ShortCodeClient::start("123456", &nonce).unwrap();
    let server_msg = window.short_code_start(1_003).unwrap();
    let done = client.finish(&server_msg).unwrap();
    assert!(!done.verify_desktop(&[0u8; 32]));
    assert_eq!(
        window.short_code_finish(&client_msg, &[0u8; 32], 1_004).unwrap_err(),
        PairingError::Rejected
    );
    assert_eq!(window.attempts_remaining(), 4);

    // Client started with the wrong nonce cannot confirm against this window.
    let mut fresh = fixed_window(2_000);
    let wrong_nonce = [0x99u8; 16];
    let (client, client_msg) = ShortCodeClient::start("123456", &wrong_nonce).unwrap();
    let server_msg = fresh.short_code_start(2_001).unwrap();
    let done = client.finish(&server_msg).unwrap();
    assert_eq!(
        fresh.short_code_finish(&client_msg, &done.confirm, 2_002).unwrap_err(),
        PairingError::Rejected
    );
}

#[test]
fn fresh_random_windows_are_unique_and_well_formed() {
    let a = PairingWindow::new(0);
    let b = PairingWindow::new(0);
    assert_ne!(a.qr_payload(), b.qr_payload());
    assert_ne!(a.code_display(), b.code_display());
    assert_ne!(a.nonce_b64(), b.nonce_b64());
    assert_eq!(a.qr_payload().len(), "xcall:v1:".len() + 43);
    assert_eq!(a.code_display().len(), 6);
    assert_eq!(a.attempts_remaining(), 5);
    assert_eq!(a.phase(), PairingPhase::Waiting);
    assert_eq!(parse_qr(&a.qr_payload()).is_some(), true);
    assert_eq!(parse_code(&a.code_display()).is_some(), true);
    assert_eq!(parse_nonce(&a.nonce_b64()).is_some(), true);
}
