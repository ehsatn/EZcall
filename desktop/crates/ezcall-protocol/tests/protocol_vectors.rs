use ezcall_protocol::pair;
use ezcall_protocol::wire::{
    decode_utf8, derive_keys, ecdh_shared, frame, matches_receiver_hello, receiver_hello,
    AudioSeal, CentralHello, FrameReader, Session, WireError, DIRECTION_ANDROID_TO_RECEIVER,
    DIRECTION_RECEIVER_TO_ANDROID, MAX_FRAME,
};
use serde_json::Value;
use std::fs;
use std::path::PathBuf;
use zeroize::Zeroize;

fn hex_bytes(value: &str) -> Vec<u8> {
    hex::decode(value).expect("valid hex vector")
}

fn hex32(value: &str) -> [u8; 32] {
    hex_bytes(value).try_into().expect("32-byte vector")
}

fn load_json(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../../tests")
        .join(name);
    let raw = fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    serde_json::from_str(&raw).expect("valid json")
}

fn vector_secret() -> [u8; 32] {
    let mut secret = [0u8; 32];
    for (i, byte) in secret.iter_mut().enumerate() {
        *byte = i as u8;
    }
    secret
}

/// Rebuild the fixed-vector sessions (client scalar 1, android scalar 2)
/// without relying on random key generation.
fn vector_sessions(vectors: &Value) -> (Session, Session) {
    let secret = vector_secret();
    let client_scalar = hex32(vectors["clientPrivate"].as_str().unwrap());
    let android_scalar = hex32(vectors["androidPrivate"].as_str().unwrap());
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    let request = central.request();
    let (reply, responder) =
        ezcall_protocol::wire::make_hello_with_scalar(&secret, &request, &android_scalar).unwrap();
    let initiator = central.accept(&secret, &reply).unwrap();
    (initiator, responder)
}

#[test]
fn pairing_qr_matches_vector() {
    let vectors = load_json("protocol-v1.json");
    let secret = vector_secret();
    let expected = vectors["qr"].as_str().unwrap();
    assert_eq!(pair::encode_qr(&secret), expected);
    assert_eq!(pair::parse_qr(expected), Some(secret));
}

#[test]
fn handshake_and_derived_keys_match_vectors() {
    let vectors = load_json("protocol-v1.json");
    let secret = vector_secret();
    let client_scalar = hex32(vectors["clientPrivate"].as_str().unwrap());
    let android_scalar = hex32(vectors["androidPrivate"].as_str().unwrap());

    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    let request = central.request();
    assert_eq!(
        hex::encode(request),
        vectors["clientHello"].as_str().unwrap()
    );

    let (reply, session) =
        ezcall_protocol::wire::make_hello_with_scalar(&secret, &request, &android_scalar).unwrap();
    assert_eq!(
        hex::encode(reply),
        vectors["androidHello"].as_str().unwrap()
    );

    // Direct key derivation check.
    let server_public: [u8; 65] = reply[1..66].try_into().unwrap();
    let shared = ecdh_shared(&android_scalar, &central.public_key()).unwrap();
    let mut keys = derive_keys(&secret, &shared, &central.public_key(), &server_public).unwrap();
    assert_eq!(hex::encode(keys.c2a), vectors["c2aKey"].as_str().unwrap());
    assert_eq!(hex::encode(keys.a2c), vectors["a2cKey"].as_str().unwrap());
    assert_eq!(hex::encode(keys.next), vectors["nextKey"].as_str().unwrap());
    assert_eq!(session.rotation_key(), &keys.next);
    // DerivedKeys never prints key bytes and zeroizes on explicit zeroize/drop.
    let debug = format!("{keys:?}");
    assert!(!debug.contains(vectors["c2aKey"].as_str().unwrap()));
    assert!(debug.contains("[redacted]"));
    keys.zeroize();
    assert_eq!(keys.c2a, [0u8; 32]);
    assert_eq!(keys.a2c, [0u8; 32]);
    assert_eq!(keys.next, [0u8; 32]);

    let initiator = central.accept(&secret, &reply).unwrap();
    let ready = vectors["ready"].as_str().unwrap().as_bytes();

    let mut initiator = initiator;
    let mut responder = session;
    assert_eq!(
        hex::encode(responder.seal(ready).unwrap()),
        vectors["a2cReady"].as_str().unwrap()
    );
    assert_eq!(
        hex::encode(initiator.seal(ready).unwrap()),
        vectors["c2aReady"].as_str().unwrap()
    );
    assert_eq!(
        initiator
            .open(&hex_bytes(vectors["a2cReady"].as_str().unwrap()))
            .unwrap(),
        ready
    );
    assert_eq!(
        responder
            .open(&hex_bytes(vectors["c2aReady"].as_str().unwrap()))
            .unwrap(),
        ready
    );
}

#[test]
fn ping_vector_matches() {
    let vectors = load_json("protocol-v1.json");
    let (mut initiator, mut responder) = vector_sessions(&vectors);
    let ready = b"{\"type\":\"ready\"}";
    let ping = vectors["ping"].as_str().unwrap().as_bytes();

    // Receiver sends ready (c2a counter 0), Android sends ready (a2c counter 0),
    // then Receiver sends ping (c2a counter 1).
    responder.open(&initiator.seal(ready).unwrap()).unwrap();
    initiator.open(&responder.seal(ready).unwrap()).unwrap();
    let sealed = initiator.seal(ping).unwrap();
    assert_eq!(hex::encode(&sealed), vectors["c2aPing"].as_str().unwrap());
    let opened = responder.open(&sealed).unwrap();
    assert_eq!(
        decode_utf8(&opened).unwrap(),
        vectors["ping"].as_str().unwrap()
    );
}

#[test]
fn scenario_stream_matches_both_directions() {
    let vectors = load_json("protocol-v1.json");
    let scenario = load_json("protocol-scenario.json");
    let (mut initiator, mut responder) = vector_sessions(&vectors);

    for (index, entry) in scenario.as_array().unwrap().iter().enumerate() {
        let from = entry["from"].as_str().unwrap();
        let json = entry["json"].as_str().unwrap();
        let sealed = hex_bytes(entry["sealed"].as_str().unwrap());
        match from {
            "receiver" => {
                assert_eq!(
                    initiator.seal(json.as_bytes()).unwrap(),
                    sealed,
                    "receiver seal at scenario index {index}"
                );
                assert_eq!(
                    responder.open(&sealed).unwrap(),
                    json.as_bytes(),
                    "sender open at scenario index {index}"
                );
            }
            "sender" => {
                assert_eq!(
                    responder.seal(json.as_bytes()).unwrap(),
                    sealed,
                    "sender seal at scenario index {index}"
                );
                assert_eq!(
                    initiator.open(&sealed).unwrap(),
                    json.as_bytes(),
                    "receiver open at scenario index {index}"
                );
            }
            other => panic!("unexpected source {other}"),
        }
    }
}

#[test]
fn handshake_rejects_bad_proof_malformed_keys_and_bad_lengths() {
    let vectors = load_json("protocol-v1.json");
    let secret = vector_secret();
    let wrong_secret = [9u8; 32];
    let client_scalar = hex32(vectors["clientPrivate"].as_str().unwrap());
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    let request = central.request();
    let android_scalar = hex32(vectors["androidPrivate"].as_str().unwrap());
    let (mut reply, _) =
        ezcall_protocol::wire::make_hello_with_scalar(&secret, &request, &android_scalar).unwrap();
    // Flip a proof byte: client must reject.
    reply[80] ^= 1;
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    assert_eq!(
        central.accept(&secret, &reply).unwrap_err(),
        WireError::ProofMismatch
    );

    // Wrong PSK: client proof fails even for an intact reply.
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    let (valid_reply, _) = ezcall_protocol::wire::make_hello_with_scalar(
        &secret,
        &central.request(),
        &hex32(vectors["androidPrivate"].as_str().unwrap()),
    )
    .unwrap();
    assert_eq!(
        central.accept(&wrong_secret, &valid_reply).unwrap_err(),
        WireError::ProofMismatch
    );

    // Invalid reply prefix, key prefix and off-curve key.
    let mut garbage = valid_reply;
    garbage[0] = 3;
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    assert_eq!(
        central.accept(&secret, &garbage).unwrap_err(),
        WireError::Malformed
    );
    let mut garbage = valid_reply;
    garbage[1] = 3;
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    assert_eq!(
        central.accept(&secret, &garbage).unwrap_err(),
        WireError::InvalidPublicKey
    );
    let mut garbage = valid_reply;
    garbage[1..66].fill(0);
    let central = CentralHello::from_scalar(&client_scalar).unwrap();
    assert_eq!(
        central.accept(&secret, &garbage).unwrap_err(),
        WireError::InvalidPublicKey
    );

    // Server rejects malformed client hello.
    assert_eq!(
        ezcall_protocol::wire::make_hello(&secret, &[1u8; 65]).unwrap_err(),
        WireError::Malformed
    );
    let mut bad_point = [0u8; 66];
    bad_point[0] = 1;
    bad_point[1] = 4;
    assert_eq!(
        ezcall_protocol::wire::make_hello(&secret, &bad_point).unwrap_err(),
        WireError::InvalidPublicKey
    );

    // Valid client hello is exactly 66 bytes; only 66/82/98 are accepted.
    let valid_request = CentralHello::from_scalar(&client_scalar).unwrap().request();
    assert!(ezcall_protocol::wire::make_hello(&secret, &valid_request).is_ok());
    for extra in [1usize, 15, 16, 17, 32, 33] {
        let mut off_length = valid_request.to_vec();
        off_length.extend(std::iter::repeat_n(0u8, extra));
        let expected_err = if matches!(off_length.len(), 82 | 98) {
            // 82/98 are structurally valid receiver-tagged lengths; zeros are
            // still a valid untagged prefix, so make_hello accepts the base.
            continue;
        } else {
            WireError::Malformed
        };
        assert_eq!(
            ezcall_protocol::wire::make_hello(&secret, &off_length).unwrap_err(),
            expected_err,
            "hello length {}",
            off_length.len()
        );
    }
    // Explicitly probe the boundary lengths from the review: 67, 81, 83, 97, 99.
    for len in [67usize, 81, 83, 97, 99] {
        let mut hello = vec![0u8; len];
        hello[..66].copy_from_slice(&valid_request);
        assert_eq!(
            ezcall_protocol::wire::make_hello(&secret, &hello).unwrap_err(),
            WireError::Malformed,
            "hello length {len}"
        );
    }
    // Bad prefix byte with otherwise valid key and length.
    for len in [66usize, 82, 98] {
        let mut hello = vec![0u8; len];
        hello[..66].copy_from_slice(&valid_request);
        hello[0] = 2;
        assert_eq!(
            ezcall_protocol::wire::make_hello(&secret, &hello).unwrap_err(),
            WireError::Malformed,
            "bad prefix length {len}"
        );
    }
    // Off-curve 0x04 key (65 bytes, prefix 0x04, zero coordinates).
    let mut off_curve = [0u8; 66];
    off_curve[0] = 1;
    off_curve[1] = 4;
    assert_eq!(
        ezcall_protocol::wire::make_hello(&secret, &off_curve).unwrap_err(),
        WireError::InvalidPublicKey
    );
    // Off-curve 0x04 key with small nonzero coordinates (1, 1).
    let mut off_curve = [0u8; 66];
    off_curve[0] = 1;
    off_curve[1] = 4;
    off_curve[33] = 1; // y = 1
    off_curve[65] = 1; // x = 1
    assert_eq!(
        ezcall_protocol::wire::make_hello(&secret, &off_curve).unwrap_err(),
        WireError::InvalidPublicKey
    );
    // Cross-check via shared ECDH helper and public key parser.
    let off_slice: &[u8; 65] = off_curve[1..66].try_into().unwrap();
    assert_eq!(
        ecdh_shared(&[1u8; 32], off_slice).unwrap_err(),
        WireError::InvalidPublicKey
    );
}

#[test]
fn session_rejects_replay_wrong_counter_tamper_and_closes() {
    let vectors = load_json("protocol-v1.json");
    let (mut initiator, mut responder) = vector_sessions(&vectors);
    let body = responder.seal(b"hello").unwrap();
    let mut tampered = body.clone();
    *tampered.last_mut().unwrap() ^= 0x80;

    // Tampering closes the receiver session.
    assert_eq!(
        initiator.open(&tampered).unwrap_err(),
        WireError::AuthenticationFailed
    );
    assert_eq!(initiator.open(&body).unwrap_err(), WireError::SessionClosed);

    // Replay and skipped counters fail.
    let (mut initiator, mut responder) = vector_sessions(&vectors);
    let first = responder.seal(b"one").unwrap();
    let second = responder.seal(b"two").unwrap();
    assert_eq!(initiator.open(&first).unwrap(), b"one");
    assert_eq!(
        initiator.open(&first).unwrap_err(),
        WireError::CounterMismatch
    );
    let (mut initiator, _) = vector_sessions(&vectors);
    assert_eq!(
        initiator.open(&second).unwrap_err(),
        WireError::CounterMismatch
    );

    // Wrong packet tag and oversized plaintext.
    let (mut initiator, _) = vector_sessions(&vectors);
    let mut wrong_prefix = first.clone();
    wrong_prefix[0] = 4;
    assert_eq!(
        initiator.open(&wrong_prefix).unwrap_err(),
        WireError::Malformed
    );
    let (_, mut responder) = vector_sessions(&vectors);
    assert_eq!(
        responder.seal(&vec![0u8; MAX_FRAME - 25 + 1]).unwrap_err(),
        WireError::Malformed
    );
}

#[test]
fn receiver_hello_tags_match() {
    let vectors = load_json("protocol-v1.json");
    let secret = vector_secret();
    let client_scalar = hex32(vectors["clientPrivate"].as_str().unwrap());
    let request = CentralHello::from_scalar(&client_scalar).unwrap().request();
    let hello = receiver_hello(&request, &[&secret]).unwrap();
    assert_eq!(hello.len(), 82);
    assert!(matches_receiver_hello(&secret, &hello));
    assert!(!matches_receiver_hello(&[7u8; 32], &hello));

    let second = [0xABu8; 32];
    let hello_two = receiver_hello(&hello[..66], &[&second, &secret]).unwrap();
    assert_eq!(hello_two.len(), 98);
    assert!(matches_receiver_hello(&secret, &hello_two));
    assert!(matches_receiver_hello(&second, &hello_two));
    assert!(!matches_receiver_hello(&[7u8; 32], &hello_two));
    assert!(!matches_receiver_hello(&secret, &hello[..81]));

    // Tag matching validates the 66-byte base: prefix 01 and a valid P-256
    // point, otherwise even a correctly-keyed tag must not match.
    let mut bad_prefix = hello.clone();
    bad_prefix[0] = 2;
    assert!(!matches_receiver_hello(&secret, &bad_prefix));
    let mut bad_point = hello.clone();
    bad_point[1] = 4;
    bad_point[2..66].fill(0);
    assert!(!matches_receiver_hello(&secret, &bad_point));
    let mut bad_point_two = hello_two.clone();
    bad_point_two[1] = 4;
    bad_point_two[2..66].fill(0);
    assert!(!matches_receiver_hello(&secret, &bad_point_two));
    for len in [67usize, 81, 83, 97, 99] {
        let mut wrong_len = vec![0u8; len];
        let copy_len = len.min(hello.len());
        wrong_len[..copy_len].copy_from_slice(&hello[..copy_len]);
        assert!(!matches_receiver_hello(&secret, &wrong_len), "length {len}");
    }

    assert_eq!(
        receiver_hello(&request[..65], &[&secret]).unwrap_err(),
        WireError::Malformed
    );
    assert_eq!(
        receiver_hello(&request, &[]).unwrap_err(),
        WireError::Malformed
    );
    // receiver_hello validates the prefix and point too.
    let mut bad_prefix = request;
    bad_prefix[0] = 2;
    assert_eq!(
        receiver_hello(&bad_prefix, &[&secret]).unwrap_err(),
        WireError::Malformed
    );
    let mut bad_point = request;
    bad_point[1] = 4;
    bad_point[2..66].fill(0);
    assert_eq!(
        receiver_hello(&bad_point, &[&secret]).unwrap_err(),
        WireError::InvalidPublicKey
    );
}

#[test]
fn audio_vectors_and_replay_protection() {
    let vectors = load_json("protocol-v1.json");
    let key = hex32(vectors["audioKey"].as_str().unwrap());
    let payload = hex_bytes(vectors["audioPayload"].as_str().unwrap());

    // Android -> Receiver uses direction 1.
    let mut android = AudioSeal::new(
        &key,
        DIRECTION_ANDROID_TO_RECEIVER,
        DIRECTION_RECEIVER_TO_ANDROID,
    )
    .unwrap();
    let mut receiver = AudioSeal::new(
        &key,
        DIRECTION_RECEIVER_TO_ANDROID,
        DIRECTION_ANDROID_TO_RECEIVER,
    )
    .unwrap();

    let p0 = android.seal(&payload).unwrap();
    assert_eq!(hex::encode(&p0), vectors["a2cAudio0"].as_str().unwrap());
    let p1 = android.seal(&payload).unwrap();
    assert_eq!(hex::encode(&p1), vectors["a2cAudio1"].as_str().unwrap());
    assert_eq!(receiver.open(&p0).unwrap(), payload);
    assert_eq!(receiver.open(&p1).unwrap(), payload);
    assert!(receiver.open(&p0).is_none(), "replay must be rejected");
    assert!(receiver.open(&p1).is_none(), "replay must be rejected");

    // Receiver -> Android uses direction 2.
    let mut android2 = AudioSeal::receiver(&key).unwrap();
    let mut receiver2 = AudioSeal::android_sender(&key).unwrap();
    let c0 = android2.seal(&payload).unwrap();
    assert_eq!(hex::encode(&c0), vectors["c2aAudio0"].as_str().unwrap());
    assert_eq!(receiver2.open(&c0).unwrap(), payload);

    // Sequence gaps are allowed; tampering and stale packets are ignored.
    let mut sender = AudioSeal::android_sender(&key).unwrap();
    let gap0 = sender.seal(b"a").unwrap();
    let gap1 = sender.seal(b"b").unwrap();
    let mut tampered = gap1.clone();
    *tampered.last_mut().unwrap() ^= 1;
    let mut receiver = AudioSeal::receiver(&key).unwrap();
    assert!(receiver.open(&tampered).is_none());
    assert_eq!(receiver.open(&gap1).unwrap(), b"b");
    assert!(receiver.open(&gap0).is_none());
}

#[test]
fn audio_pairing_and_limits() {
    let a = [1u8, 2, 3];
    let b = [4u8, 5];
    let paired = AudioSeal::pair(&a, &b).unwrap();
    assert_eq!(&paired[..2], &[0, 3]);
    assert_eq!(
        AudioSeal::split_pair(&paired).unwrap(),
        (a.to_vec(), b.to_vec())
    );
    assert!(AudioSeal::split_pair(&[0, 0]).is_none());
    assert!(AudioSeal::pair(&[], &b).is_err());
    assert!(AudioSeal::new(&[0u8; 32], 1, 1).is_err());
    assert_eq!(AudioSeal::gatt_payload(10), 20);
    assert_eq!(AudioSeal::gatt_payload(185), 182);
    assert_eq!(AudioSeal::gatt_payload(600), 512);
}

#[test]
fn framing_matches_wire_reader() {
    let framed = frame(b"abc").unwrap();
    assert_eq!(framed, vec![0, 0, 0, 3, b'a', b'b', b'c']);
    assert_eq!(frame(&[]).unwrap_err(), WireError::InvalidFrameLength);
    assert_eq!(
        frame(&vec![0u8; MAX_FRAME + 1]).unwrap_err(),
        WireError::InvalidFrameLength
    );

    // Fragment every possible split point.
    let stream = [frame(b"first").unwrap(), frame(b"second").unwrap()].concat();
    for split in 0..=stream.len() {
        let mut reader = FrameReader::new();
        let mut got: Vec<Vec<u8>> = Vec::new();
        reader
            .feed(&stream[..split], |body| got.push(body.to_vec()))
            .unwrap();
        reader
            .feed(&stream[split..], |body| got.push(body.to_vec()))
            .unwrap();
        assert_eq!(
            got,
            vec![b"first".to_vec(), b"second".to_vec()],
            "split {split}"
        );
    }

    // Reject zero length and oversized headers.
    let mut reader = FrameReader::new();
    assert_eq!(
        reader.feed(&[0, 0, 0, 0], |_| {}).unwrap_err(),
        WireError::InvalidFrameLength
    );
    let mut reader = FrameReader::new();
    let too_big = ((MAX_FRAME + 1) as u32).to_be_bytes();
    assert_eq!(
        reader.feed(&too_big, |_| {}).unwrap_err(),
        WireError::InvalidFrameLength
    );

    // Strict UTF-8 decode.
    assert_eq!(decode_utf8(b"ok").unwrap(), "ok");
    assert_eq!(
        decode_utf8(&[0xff, 0xfe]).unwrap_err(),
        WireError::InvalidUtf8
    );
}
