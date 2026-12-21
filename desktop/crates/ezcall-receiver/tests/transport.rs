use ezcall_protocol::wire::{frame, FrameReader};
use ezcall_receiver::transport::{
    att_payload_limit, chunks, frame_chunks, mock_pair, MockConfig, ReceiverTransport,
    TransportError, DEFAULT_ATT_PAYLOAD, MAX_ATT_PAYLOAD,
};

#[test]
fn att_payload_and_chunking() {
    assert_eq!(att_payload_limit(23), DEFAULT_ATT_PAYLOAD);
    assert_eq!(att_payload_limit(0), DEFAULT_ATT_PAYLOAD);
    assert_eq!(att_payload_limit(103), 100);
    assert_eq!(att_payload_limit(185), MAX_ATT_PAYLOAD);
    assert_eq!(att_payload_limit(517), MAX_ATT_PAYLOAD);

    let body = vec![0xABu8; 50];
    let framed = frame(&body).unwrap();
    assert_eq!(framed.len(), 54);
    let parts: Vec<&[u8]> = chunks(&framed, 20).collect();
    assert_eq!(parts.len(), 3);
    assert_eq!(parts[0].len(), 20);
    assert_eq!(parts[1].len(), 20);
    assert_eq!(parts[2].len(), 14);
    let reassembled: Vec<u8> = parts.into_iter().flatten().copied().collect();
    assert_eq!(reassembled, framed);

    let framed_chunks = frame_chunks(&body, 20).unwrap();
    assert_eq!(framed_chunks.len(), 3);
    assert!(framed_chunks.iter().all(|chunk| chunk.len() <= 20));
    assert!(frame_chunks(&[], 20).is_err());
    assert!(chunks(&[1, 2, 3], 0).all(|chunk| chunk.len() == 1));
}

#[tokio::test]
async fn mock_transport_enforces_chunk_size_and_fragments_reads() {
    let (mut transport, mut peer) = mock_pair(MockConfig {
        max_write_len: 20,
        receiver_keys_present: true,
    });
    assert_eq!(transport.max_write_len(), 20);
    assert!(transport.receiver_keys_present());

    // Writing more than the ATT payload is rejected by the mock.
    let error = transport.write_chunk(&[0u8; 21]).await.unwrap_err();
    assert_eq!(error, TransportError::ChunkTooLarge { size: 21, max: 20 });
    assert!(matches!(
        transport.write_chunk(&[]).await,
        Err(TransportError::Frame(_))
    ));

    // Receiver writes are delivered to the peer and reassembled into frames.
    let payload = b"receiver-to-sender-frame";
    let framed = frame(payload).unwrap();
    for chunk in chunks(&framed, transport.max_write_len()) {
        transport.write_chunk(chunk).await.unwrap();
    }
    let received = tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv_frame())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(received, payload);

    // Sender notifications can arrive split at arbitrary byte boundaries.
    let body = b"sender-to-receiver-frame";
    peer.send_frame_fragmented(body, 3).unwrap();
    let mut reader = FrameReader::new();
    let mut bodies = Vec::new();
    loop {
        let chunk = tokio::time::timeout(std::time::Duration::from_secs(1), transport.read_chunk())
            .await
            .unwrap()
            .unwrap()
            .unwrap();
        reader
            .feed(&chunk, |body| bodies.push(body.to_vec()))
            .unwrap();
        if !bodies.is_empty() {
            break;
        }
    }
    assert_eq!(bodies, vec![body.to_vec()]);

    // Remote disconnect surfaces as Ok(None).
    peer.disconnect();
    let end = tokio::time::timeout(std::time::Duration::from_secs(1), transport.read_chunk())
        .await
        .unwrap()
        .unwrap();
    assert!(end.is_none());
    transport.disconnect().await.unwrap();
}
