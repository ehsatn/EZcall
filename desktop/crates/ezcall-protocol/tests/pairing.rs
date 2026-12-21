use ezcall_protocol::pair::{
    self, encode_nonce, encode_qr, parse_code, parse_nonce, parse_qr, BeaconError,
};
use ezcall_protocol::pairing::{PairingError, PairingPhase, PairingWindow};
use ezcall_protocol::pake::ShortCodeClient;

fn fixed_window(now: u64) -> PairingWindow {
    PairingWindow::new_with([0x11u8; 32], *b"123456", [0x22u8; 16], now, 180_000, 5)
}

fn assert_credentials_hidden(window: &PairingWindow) {
    assert!(window.qr_payload().is_none());
    assert!(window.code_display().is_none());
    assert!(window.nonce().is_none());
    assert!(window.nonce_b64().is_none());
    assert!(window.beacon("Desktop", 8765).unwrap().is_none());
}

#[test]
fn qr_parser_is_strict() {
    let secret = [0xABu8; 32];
    let mut payload = encode_qr(&secret);
    assert!(payload.starts_with("xcall:v1:"));
    assert_eq!(payload.len(), "xcall:v1:".len() + 43);
    assert_eq!(parse_qr(&payload), Some(secret));

    assert_eq!(parse_qr(""), None);
    assert_eq!(
        parse_qr("xcall:v2:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
        None
    );
    assert_eq!(
        parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
        None
    );
    assert_eq!(
        parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+"),
        None
    );
    assert_eq!(
        parse_qr("xcall:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        None
    );
    // Extra trailing character.
    let mut non_canonical = payload.clone();
    non_canonical.push('B');
    assert_eq!(parse_qr(&non_canonical), None);
    // Right length, valid alphabet, but non-zero trailing padding bits: keep
    // the four data bits of the final character and set a padding bit (index
    // 0x01) so it decodes to the same 32 bytes only non-canonically.
    let alphabet = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let last = payload.pop().expect("nonempty payload");
    let index = alphabet
        .iter()
        .position(|&symbol| symbol == last as u8)
        .expect("valid canonical final character");
    assert_eq!(
        index % 4,
        0,
        "canonical 32-byte encoding has two zero padding bits"
    );
    let bad = alphabet[index | 1] as char;
    assert_ne!(bad, last);
    assert!(bad.is_ascii_alphanumeric() || bad == '-' || bad == '_');
    let mutated = format!("{payload}{bad}");
    assert_eq!(mutated.len(), 43 + "xcall:v1:".len());
    assert_eq!(parse_qr(&mutated), None);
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
    let beacon = window.beacon("Desktop", 8765).unwrap().unwrap();
    let json = beacon.to_json();
    assert!(!json.contains("11111111111"));
    assert!(!json.contains(&encode_qr(&[0x11u8; 32])));
    assert!(!json.contains("123456"));
    assert_eq!(beacon.nonce, window.nonce_b64().unwrap().as_str());
    assert_eq!(pair::LanBeacon::from_json(&json), Some(beacon));

    assert!(pair::LanBeacon::from_json(
        r#"{"version":2,"name":"x","port":1,"nonce":"AAAAAAAAAAAAAAAAAAAAAA"}"#
    )
    .is_none());
    assert!(pair::LanBeacon::from_json(
        r#"{"version":1,"name":"x","port":0,"nonce":"AAAAAAAAAAAAAAAAAAAAAA"}"#
    )
    .is_none());
    assert!(
        pair::LanBeacon::from_json(r#"{"version":1,"name":"x","port":1,"nonce":"bad"}"#).is_none()
    );
    assert!(pair::LanBeacon::from_json(
        r#"{"version":1,"name":"","port":1,"nonce":"AAAAAAAAAAAAAAAAAAAAAA"}"#
    )
    .is_none());
}

#[test]
fn beacon_name_and_port_validation_is_consistent() {
    let nonce = [0x42u8; 16];
    assert_eq!(
        pair::LanBeacon::new("", 8765, &nonce).unwrap_err(),
        BeaconError::InvalidName
    );
    assert_eq!(
        pair::LanBeacon::new("Desktop", 0, &nonce).unwrap_err(),
        BeaconError::InvalidPort
    );

    // 64 ASCII bytes is the inclusive maximum; 65 is rejected.
    let max = "a".repeat(64);
    let beacon = pair::LanBeacon::new(&max, 8765, &nonce).unwrap();
    let json = beacon.to_json();
    assert_eq!(pair::LanBeacon::from_json(&json), Some(beacon));
    assert_eq!(
        pair::LanBeacon::new(&"a".repeat(65), 8765, &nonce).unwrap_err(),
        BeaconError::InvalidName
    );
    let mut too_long = json.replace(&max, &"a".repeat(65));
    assert_ne!(json, too_long);
    assert!(pair::LanBeacon::from_json(&too_long).is_none());
    too_long.clear();

    // Multibyte names use UTF-8 byte length consistently in constructor and parser.
    let persian = "دسکتاپ EZcall";
    assert!(persian.len() <= 64 && persian.chars().count() < persian.len());
    let beacon = pair::LanBeacon::new(persian, 8765, &nonce).unwrap();
    let json = beacon.to_json();
    assert_eq!(pair::LanBeacon::from_json(&json), Some(beacon));
    assert!(json.contains(persian));

    // 22 three-byte characters = 66 bytes: rejected even though char count < 64.
    let multibyte_over = "€".repeat(22);
    assert_eq!(multibyte_over.chars().count(), 22);
    assert!(multibyte_over.len() > 64);
    assert_eq!(
        pair::LanBeacon::new(&multibyte_over, 8765, &nonce).unwrap_err(),
        BeaconError::InvalidName
    );
    let forged = format!(
        r#"{{"version":1,"name":"{multibyte_over}","port":8765,"nonce":"{}"}}"#,
        encode_nonce(&nonce)
    );
    assert!(pair::LanBeacon::from_json(&forged).is_none());

    // 21 three-byte characters = 63 bytes accepted and round-trips.
    let multibyte_fit = "€".repeat(21);
    assert!(multibyte_fit.len() <= 64);
    let beacon = pair::LanBeacon::new(&multibyte_fit, 8765, &nonce).unwrap();
    let json = beacon.to_json();
    assert_eq!(pair::LanBeacon::from_json(&json), Some(beacon));
}

#[test]
fn qr_pairing_is_single_use_and_rate_limited() {
    let mut window = fixed_window(1_000);
    let good = window.qr_payload().unwrap();
    let wrong = encode_qr(&[0x33u8; 32]);
    assert_eq!(window.verify_qr(&wrong, 1_001), Err(PairingError::Rejected));
    assert_eq!(window.attempts_remaining(), 4);
    assert_eq!(
        window.verify_qr("garbage", 1_002),
        Err(PairingError::Rejected)
    );
    assert_eq!(window.attempts_remaining(), 3);
    assert_eq!(window.verify_qr(&wrong, 1_003), Err(PairingError::Rejected));
    assert_eq!(window.verify_qr(&wrong, 1_004), Err(PairingError::Rejected));
    assert_eq!(window.verify_qr(&wrong, 1_005), Err(PairingError::Locked));
    assert_eq!(window.phase(), PairingPhase::Locked);
    assert_eq!(window.attempts_remaining(), 0);
    // Locked windows hide all credential material and refuse even the good QR.
    assert_credentials_hidden(&window);
    assert_eq!(window.verify_qr(&good, 1_006), Err(PairingError::Locked));

    let mut window = fixed_window(1_000);
    let good = window.qr_payload().unwrap();
    assert_eq!(window.verify_qr(&good, 1_001), Ok([0x11u8; 32]));
    assert_eq!(window.phase(), PairingPhase::Authenticated);
    // Credentials are cleared and inaccessible after authentication.
    assert_credentials_hidden(&window);
    assert_eq!(
        window.verify_qr(&good, 1_002),
        Err(PairingError::NotWaiting)
    );
    assert_eq!(
        window.short_code_start(1_003),
        Err(PairingError::NotWaiting)
    );
}

#[test]
fn pairing_window_expires_and_hides_credentials() {
    let mut window = fixed_window(10_000);
    let good = window.qr_payload().unwrap();
    assert_eq!(window.expires_at_ms(), 190_000);
    window.refresh(189_999);
    assert_eq!(window.phase(), PairingPhase::Waiting);
    assert!(window.qr_payload().is_some());
    assert_eq!(window.short_code_start(190_000), Err(PairingError::Expired));
    assert_eq!(window.phase(), PairingPhase::Expired);
    assert_credentials_hidden(&window);
    assert_eq!(window.verify_qr(&good, 190_001), Err(PairingError::Expired));
}

fn run_short_code(
    window: &mut PairingWindow,
    code: &str,
    nonce: &[u8; 16],
    now: u64,
) -> Result<([u8; 32], bool, u64), PairingError> {
    let (client, client_msg) = ShortCodeClient::start(code, nonce).unwrap();
    let server_msg = window.short_code_start(now)?;
    let done = client.finish(&server_msg).unwrap();
    let accepted = window.short_code_finish(&client_msg, &done.confirm, now)?;
    let verified = done.verify_desktop(&accepted.server_confirm);
    Ok((accepted.psk, verified, accepted.confirmation_id))
}

#[test]
fn short_code_pake_authenticates_without_sending_the_code() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce().unwrap();
    let (psk, server_verified, confirmation_id) =
        run_short_code(&mut window, "123456", &nonce, 1_001).unwrap();
    assert!(server_verified);
    // Not equal to the QR secret; the code path yields an independent,
    // per-handshake PSK (SPAKE2 is randomized).
    assert_ne!(psk, [0x11u8; 32]);
    // PAKE success is only pending until the transport confirms the link and
    // mutual ready exchange; credentials are hidden in the meantime.
    assert_eq!(window.phase(), PairingPhase::Confirming);
    assert_credentials_hidden(&window);
    assert_eq!(
        window
            .complete_short_code_confirmation(confirmation_id + 1, 1_002)
            .unwrap_err(),
        PairingError::NotConfirming
    );
    assert_eq!(window.phase(), PairingPhase::Confirming);
    window
        .complete_short_code_confirmation(confirmation_id, 1_003)
        .unwrap();
    assert_eq!(window.phase(), PairingPhase::Authenticated);
    assert_credentials_hidden(&window);
    // Single use.
    assert_eq!(
        run_short_code(&mut window, "123456", &nonce, 1_004).unwrap_err(),
        PairingError::NotWaiting
    );
    // Two separate handshakes derive different keys.
    let mut a = fixed_window(0);
    let mut b = fixed_window(0);
    let (psk_a, _, _) = run_short_code(&mut a, "123456", &nonce, 1).unwrap();
    let (psk_b, _, _) = run_short_code(&mut b, "123456", &nonce, 1).unwrap();
    assert_ne!(psk_a, psk_b);
}

#[test]
fn wrong_short_code_consumes_attempts_then_locks() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce().unwrap();
    for attempt in 1..=4 {
        assert_eq!(
            run_short_code(&mut window, "000000", &nonce, 1_000 + attempt).unwrap_err(),
            PairingError::Rejected,
            "attempt {attempt}"
        );
        assert_eq!(window.attempts_remaining(), 5 - attempt as u8);
        assert_eq!(window.phase(), PairingPhase::Waiting);
        assert!(window.code_display().is_some());
    }
    assert_eq!(
        run_short_code(&mut window, "000000", &nonce, 1_005).unwrap_err(),
        PairingError::Locked
    );
    assert_eq!(window.phase(), PairingPhase::Locked);
    assert_eq!(window.attempts_remaining(), 0);
    assert_credentials_hidden(&window);
    // Correct code cannot be used after lockout; a new window is required.
    assert_eq!(
        run_short_code(&mut window, "123456", &nonce, 1_006).unwrap_err(),
        PairingError::Locked
    );
}

#[test]
fn short_code_handshake_edge_cases() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce().unwrap();

    // Finish without start.
    assert_eq!(
        window
            .short_code_finish(&[1, 2, 3], &[0u8; 32], 1_001)
            .unwrap_err(),
        PairingError::NotStarted
    );

    // A second start cannot overwrite or abort the active PAKE handshake.
    let server_msg = window.short_code_start(1_002).unwrap();
    assert_eq!(
        window.short_code_start(1_003).unwrap_err(),
        PairingError::HandshakeInProgress
    );
    let (client, client_msg) = ShortCodeClient::start("123456", &nonce).unwrap();
    let done = client.finish(&server_msg).unwrap();
    let accepted = window
        .short_code_finish(&client_msg, &done.confirm, 1_004)
        .unwrap();
    assert!(done.verify_desktop(&accepted.server_confirm));
    assert_eq!(window.phase(), PairingPhase::Confirming);
    window
        .complete_short_code_confirmation(accepted.confirmation_id, 1_005)
        .unwrap();
    assert_eq!(window.phase(), PairingPhase::Authenticated);

    // Malformed PAKE finish consumes one attempt and ends that handshake
    // because `Spake2::finish` consumes the state.
    let mut malformed = fixed_window(2_000);
    let _server_msg = malformed.short_code_start(2_001).unwrap();
    assert_eq!(
        malformed
            .short_code_finish(&[0u8; 4], &[0u8; 32], 2_002)
            .unwrap_err(),
        PairingError::Rejected
    );
    assert_eq!(malformed.attempts_remaining(), 4);
    assert_eq!(malformed.phase(), PairingPhase::Waiting);
    assert_eq!(
        malformed
            .short_code_finish(&[0u8; 4], &[0u8; 32], 2_003)
            .unwrap_err(),
        PairingError::NotStarted
    );

    // Valid PAKE message with a bogus confirmation consumes exactly one attempt.
    let mut fresh = fixed_window(3_000);
    let (client, client_msg) = ShortCodeClient::start("123456", &nonce).unwrap();
    let server_msg = fresh.short_code_start(3_001).unwrap();
    let done = client.finish(&server_msg).unwrap();
    assert!(!done.verify_desktop(&[0u8; 32]));
    assert_eq!(
        fresh
            .short_code_finish(&client_msg, &[0u8; 32], 3_002)
            .unwrap_err(),
        PairingError::Rejected
    );
    assert_eq!(fresh.attempts_remaining(), 4);

    // Client started with the wrong nonce cannot confirm against this window.
    let mut other = fixed_window(4_000);
    let wrong_nonce = [0x99u8; 16];
    let (client, client_msg) = ShortCodeClient::start("123456", &wrong_nonce).unwrap();
    let server_msg = other.short_code_start(4_001).unwrap();
    let done = client.finish(&server_msg).unwrap();
    assert_eq!(
        other
            .short_code_finish(&client_msg, &done.confirm, 4_002)
            .unwrap_err(),
        PairingError::Rejected
    );
}

#[test]
fn fresh_random_windows_are_unique_and_well_formed() {
    let a = PairingWindow::new(0);
    let b = PairingWindow::new(0);
    assert_ne!(a.qr_payload().as_deref(), b.qr_payload().as_deref());
    assert_ne!(a.nonce_b64().as_deref(), b.nonce_b64().as_deref());
    let qr = a.qr_payload().unwrap();
    let code = a.code_display().unwrap();
    let nonce = a.nonce_b64().unwrap();
    assert_eq!(qr.len(), "xcall:v1:".len() + 43);
    assert_eq!(code.len(), 6);
    assert_eq!(a.attempts_remaining(), 5);
    assert_eq!(a.phase(), PairingPhase::Waiting);
    assert!(parse_qr(qr.as_str()).is_some());
    assert!(parse_code(code.as_str()).is_some());
    assert!(parse_nonce(nonce.as_str()).is_some());
    // Both generated 6-digit codes are valid and parseable (avoid asserting
    // they differ: a 1-in-a-million collision is not a bug).
    assert!(parse_code(b.code_display().unwrap().as_str()).is_some());
}

#[test]
fn short_code_slots_are_isolated_per_peer_and_bounded() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce().unwrap();

    // Two independent peers can start handshakes concurrently.
    let server_a = window.short_code_start_for("peer-a", 1_001, 2).unwrap();
    assert_eq!(window.active_pake_slots(), 1);
    let server_b = window.short_code_start_for("peer-b", 1_002, 2).unwrap();
    assert_eq!(window.active_pake_slots(), 2);
    // Same slot cannot be overwritten; third slot exceeds the configured cap.
    assert_eq!(
        window.short_code_start_for("peer-a", 1_003, 2).unwrap_err(),
        PairingError::HandshakeInProgress
    );
    assert_eq!(
        window.short_code_start_for("peer-c", 1_003, 2).unwrap_err(),
        PairingError::TooManyHandshakes
    );

    // A wrong code from peer-b consumes one global attempt and only removes b.
    let (client_b, msg_b) = ShortCodeClient::start("000000", &nonce).unwrap();
    let done_b = client_b.finish(&server_b).unwrap();
    assert_eq!(
        window
            .short_code_finish_for("peer-b", &msg_b, &done_b.confirm, 1_004)
            .unwrap_err(),
        PairingError::Rejected
    );
    assert_eq!(window.active_pake_slots(), 1);
    assert_eq!(window.attempts_remaining(), 4);
    assert_eq!(window.phase(), PairingPhase::Waiting);

    // Peer-a's handshake was not disturbed by peer-b's failure.
    let (client_a, msg_a) = ShortCodeClient::start("123456", &nonce).unwrap();
    let done_a = client_a.finish(&server_a).unwrap();
    let accepted = window
        .short_code_finish_for("peer-a", &msg_a, &done_a.confirm, 1_005)
        .unwrap();
    assert!(done_a.verify_desktop(&accepted.server_confirm));
    assert_eq!(window.active_pake_slots(), 0);

    // Abort frees a slot without consuming an attempt; expired slots are pruned.
    let mut window = fixed_window(2_000);
    assert!(window.short_code_start_for("x", 2_001, 4).is_ok());
    assert!(window.short_code_abort("x"));
    assert!(!window.short_code_abort("x"));
    assert_eq!(window.attempts_remaining(), 5);
    assert!(window.short_code_start_for("y", 2_002, 4).is_ok());
    // Slot TTL is 30 s: at 32_002 it has expired and finish sees NotStarted.
    assert_eq!(
        window
            .short_code_finish_for("y", &[0u8; 33], &[0u8; 32], 32_002)
            .unwrap_err(),
        PairingError::NotStarted
    );
    assert_eq!(window.attempts_remaining(), 5);
    assert_eq!(
        window.short_code_start_for("", 2_003, 4).unwrap_err(),
        PairingError::InvalidSlot
    );
}

#[test]
fn failed_link_confirmation_returns_to_waiting_and_consumes_attempt() {
    let mut window = fixed_window(1_000);
    let nonce = *window.nonce().unwrap();
    let (_, _, confirmation_id) = run_short_code(&mut window, "123456", &nonce, 1_001).unwrap();
    assert_eq!(window.phase(), PairingPhase::Confirming);
    // A failed P-256 link/ready consumes one attempt and lets the window retry.
    assert_eq!(
        window
            .abort_short_code_confirmation(confirmation_id, 1_002)
            .unwrap_err(),
        PairingError::Rejected
    );
    assert_eq!(window.phase(), PairingPhase::Waiting);
    assert_eq!(window.attempts_remaining(), 4);
    assert!(window.code_display().is_some());
    assert!(window.qr_payload().is_some());
    // Stale confirmation tokens cannot complete or abort a new handshake.
    assert_eq!(
        window
            .complete_short_code_confirmation(confirmation_id, 1_003)
            .unwrap_err(),
        PairingError::NotConfirming
    );
    assert_eq!(
        window
            .abort_short_code_confirmation(confirmation_id, 1_004)
            .unwrap_err(),
        PairingError::NotConfirming
    );
    // Retry succeeds and can be confirmed.
    let (_, _, retry_id) = run_short_code(&mut window, "123456", &nonce, 1_005).unwrap();
    window
        .complete_short_code_confirmation(retry_id, 1_006)
        .unwrap();
    assert_eq!(window.phase(), PairingPhase::Authenticated);
}

#[test]
fn aborting_confirmations_locks_and_expiry_clears_confirming_window() {
    let mut window = fixed_window(2_000);
    let nonce = *window.nonce().unwrap();
    for attempt in 1..=4 {
        let (_, _, id) = run_short_code(&mut window, "123456", &nonce, 2_000 + attempt).unwrap();
        assert_eq!(
            window
                .abort_short_code_confirmation(id, 2_000 + attempt)
                .unwrap_err(),
            PairingError::Rejected
        );
        assert_eq!(window.phase(), PairingPhase::Waiting);
        assert_eq!(window.attempts_remaining(), 5 - attempt as u8);
    }
    let (_, _, id) = run_short_code(&mut window, "123456", &nonce, 2_005).unwrap();
    assert_eq!(
        window.abort_short_code_confirmation(id, 2_005).unwrap_err(),
        PairingError::Locked
    );
    assert_eq!(window.phase(), PairingPhase::Locked);
    assert_credentials_hidden(&window);

    let mut expiring = fixed_window(3_000);
    let nonce = *expiring.nonce().unwrap();
    let (_, _, id) = run_short_code(&mut expiring, "123456", &nonce, 3_001).unwrap();
    assert_eq!(expiring.phase(), PairingPhase::Confirming);
    expiring.refresh(3_000 + 180_000);
    assert_eq!(expiring.phase(), PairingPhase::Expired);
    assert_credentials_hidden(&expiring);
    assert_eq!(
        expiring
            .complete_short_code_confirmation(id, 3_000 + 180_001)
            .unwrap_err(),
        PairingError::Expired
    );
}

#[test]
fn peer_validation_rejects_control_characters_and_oversize() {
    assert!(pair::validate_peer_id("Pixel 9"));
    assert!(!pair::validate_peer_id(""));
    assert!(!pair::validate_peer_id(&"p".repeat(129)));
    assert!(!pair::validate_peer_id("bad\npeer"));
    assert!(!pair::validate_peer_id("bad\0peer"));
}
