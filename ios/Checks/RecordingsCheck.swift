import CryptoKit
import Foundation

private enum CheckFailure: Error {
    case failed(String)
    case invalidFixture
}

@main
struct RecordingsCheck {
    static func main() throws {
        try checkMetadata()
        try checkOfferValidation()
        try checkChunkCipher()
        try checkIndexCipher()
        try checkOggAndOpus()
        try checkLanSession()
        print("Recording checks passed")
    }

    private static func checkMetadata() throws {
        let good: [String: Any] = [
            "recording": "00000000-0000-0000-0000-000000000001",
            "call_id": "call-1",
            "number": "+12025550100",
            "name": "  ",
            "direction": "in",
            "sim": 2,
            "started_at": 1_700_000_000_000 as Int64,
            "ended_at": 1_700_000_010_000 as Int64,
            "duration_ms": 10_000 as Int64,
            "bytes": 123_456 as Int64
        ]
        guard let meta = RecordingMeta.fromWire(good) else { throw CheckFailure.failed("valid metadata rejected") }
        try check(meta.id == "00000000-0000-0000-0000-000000000001" &&
                  meta.callId == "call-1" && meta.number == "+12025550100" &&
                  meta.name == nil && meta.direction == "in" && meta.sim == 2 &&
                  meta.startedAt == 1_700_000_000_000 && meta.endedAt == 1_700_000_010_000 &&
                  meta.durationMs == 10_000 && meta.bytes == 123_456,
                  "Metadata fields and blank optional name")
        let roundTrip = try JSONSerialization.jsonObject(with: JSONSerialization.data(withJSONObject: meta.toWire()))
        guard let roundObject = roundTrip as? [String: Any],
              let reparsed = RecordingMeta.fromWire(roundObject) else {
            throw CheckFailure.failed("wire metadata did not round trip")
        }
        try check(reparsed == meta, "Wire metadata round trips")

        var invalid = good
        invalid["recording"] = "not-a-uuid"
        try check(RecordingMeta.fromWire(invalid) == nil, "Malformed recording id rejected")
        invalid = good
        invalid["started_at"] = 0
        try check(RecordingMeta.fromWire(invalid) == nil, "Missing start time rejected")
        invalid = good
        invalid["duration_ms"] = 86_400_001
        try check(RecordingMeta.fromWire(invalid) == nil, "Duration over one day rejected")
        invalid = good
        invalid["bytes"] = 1_000_000_001
        try check(RecordingMeta.fromWire(invalid) == nil, "Oversized metadata rejected")
        invalid = good
        invalid["started_at"] = true
        try check(RecordingMeta.fromWire(invalid) == nil, "Boolean timestamps rejected")
        invalid = good
        invalid["call_id"] = String(repeating: "a", count: 100)
        invalid["number"] = String(repeating: "1", count: 100)
        invalid["name"] = String(repeating: "n", count: 300)
        invalid["direction"] = String(repeating: "d", count: 40)
        guard let bounded = RecordingMeta.fromWire(invalid) else {
            throw CheckFailure.failed("bounded metadata rejected")
        }
        try check(bounded.callId.utf16.count == 40 && bounded.number.utf16.count == 80 &&
                  bounded.name?.utf16.count == 160 && bounded.direction?.utf16.count == 16,
                  "Metadata text fields are bounded")
        var endedBeforeStart = good
        endedBeforeStart["ended_at"] = 1 as Int64
        try check(RecordingMeta.fromWire(endedBeforeStart)?.endedAt == 1_700_000_000_000,
                  "End time is clamped to the start time")
    }

    private static func checkOfferValidation() throws {
        let key = Data((0..<32).map { UInt8($0) }).base64EncodedString()
        let validEndpoints: [[String: Any]] = [
            ["host": "192.168.1.5", "port": 49_152],
            ["host": "169.254.10.20", "port": 49_153],
            ["host": "10.0.0.2", "port": 49_152],
            ["host": "192.168.1.5", "port": 49_152]
        ]
        let good: [String: Any] = [
            "recording": "00000000-0000-0000-0000-000000000001",
            "bytes": 70_000,
            "key": key,
            "endpoints": validEndpoints
        ]
        guard let offer = RecordingLanOffer.parse(good) else { throw CheckFailure.failed("valid offer rejected") }
        try check(offer.recordingId == "00000000-0000-0000-0000-000000000001" &&
                  offer.bytes == 70_000 && offer.key.count == 32 && offer.endpoints.count == 3,
                  "Offer keeps deduplicated private/link-local endpoints")
        func endpointList(_ host: String, port: Int = 49_152) -> [[String: Any]] {
            [["host": host, "port": port]]
        }
        for host in ["8.8.8.8", "127.0.0.1", "172.15.0.1", "172.32.0.1", "192.169.0.1",
                     "169.253.0.1", "192.168.01.1", "example.com", "10.0.0.256"] {
            var bad = good
            bad["endpoints"] = endpointList(host)
            try check(RecordingLanOffer.parse(bad) == nil, "Non-private IPv4 rejected: \(host)")
        }
        for host in ["10.0.0.2", "172.16.0.1", "172.31.255.254", "192.168.0.1", "169.254.1.1"] {
            var ok = good
            ok["endpoints"] = endpointList(host)
            try check(RecordingLanOffer.parse(ok) != nil, "Private/link-local IPv4 accepted: \(host)")
        }
        var bad = good
        bad["bytes"] = 0
        try check(RecordingLanOffer.parse(bad) == nil, "Zero length offer rejected")
        bad = good
        bad["bytes"] = 500_000_001
        try check(RecordingLanOffer.parse(bad) == nil, "Oversized offer rejected")
        bad = good
        bad["key"] = Data((0..<31).map { UInt8($0) }).base64EncodedString()
        try check(RecordingLanOffer.parse(bad) == nil, "Short key rejected")
        bad = good
        let oneEndpoint: [String: Any] = ["host": "192.168.1.5", "port": 49_152]
        bad["endpoints"] = Array(repeating: oneEndpoint, count: 5)
        try check(RecordingLanOffer.parse(bad) == nil, "More than four endpoints rejected")
        bad = good
        bad["endpoints"] = []
        try check(RecordingLanOffer.parse(bad) == nil, "Empty endpoint list rejected")
        bad = good
        bad["endpoints"] = endpointList("192.168.1.5", port: 1_023)
        try check(RecordingLanOffer.parse(bad) == nil, "Privileged port rejected")
        bad = good
        bad["recording"] = "not-a-uuid"
        try check(RecordingLanOffer.parse(bad) == nil, "Invalid offer recording id rejected")
    }

    private static func checkChunkCipher() throws {
        let key = SymmetricKey(data: Data((0..<32).map { UInt8($0) }))
        let salt = Data((0..<8).map { UInt8($0) })
        let plain = Data("hello recording".utf8)
        let sealed = try RecordingChunkCipher.seal(key: key, salt: salt, index: 3, plaintext: plain)
        let expectedSealed = try hex("0cd992de6ba2369cc56ec1240c32723df3f9a725c40523cd19f17e629980a4")
        try check(sealed == expectedSealed,
                  "Chunk format and nonce/AAD agree with the Android implementation")
        try check(try RecordingChunkCipher.open(key: key, salt: salt, index: 3, sealed: sealed) == plain,
                  "Chunk decrypts with the same key, salt and index")
        try reject("Chunk with wrong index") {
            _ = try RecordingChunkCipher.open(key: key, salt: salt, index: 4, sealed: sealed)
        }
        var tampered = sealed
        tampered[tampered.index(before: tampered.endIndex)] ^= 1
        try reject("Tampered chunk") {
            _ = try RecordingChunkCipher.open(key: key, salt: salt, index: 3, sealed: tampered)
        }
        let prefix = try RecordingChunkCipher.lengthPrefix(16)
        let decodedPrefix = try RecordingChunkCipher.readLengthPrefix(prefix)
        try check(prefix.prefix(4) == Data([16, 0, 0, 0]) && decodedPrefix == 16,
                  "Chunk length prefix is little-endian")
        let header = RecordingChunkCipher.magic + salt
        try check(header.count == RecordingChunkCipher.headerBytes &&
                  header.prefix(6) == Data("EZREC1".utf8) && header.suffix(8) == salt,
                  "Chunk header layout matches Android")
    }

    private static func checkIndexCipher() throws {
        let key = SymmetricKey(data: Data((0..<32).map { UInt8($0) }))
        let plain = Data("[]".utf8)
        let sealed = try RecordingIndexCipher.seal(plain, key: key)
        try check(sealed.prefix(5) == Data("EZIX1".utf8) && sealed.count == 5 + 12 + plain.count + 16,
                  "Index encryption uses magic, random nonce and GCM tag")
        try check(try RecordingIndexCipher.open(sealed, key: key) == plain, "Index decrypts")
        let wrong = SymmetricKey(data: Data((0..<31).map { UInt8($0) }) + Data([1]))
        try reject("Index with wrong key") {
            _ = try RecordingIndexCipher.open(sealed, key: wrong)
        }
        var tampered = sealed
        tampered[tampered.index(before: tampered.endIndex)] ^= 1
        try reject("Tampered index") {
            _ = try RecordingIndexCipher.open(tampered, key: key)
        }
    }

    private static func checkOggAndOpus() throws {
        try check(RecordingOgg.crc32(Array("123456789".utf8)) == 0x89a1_897f,
                  "Ogg CRC-32/MPEG-2 check vector")
        let head = try hex("4f707573486561640101380180bb0000000000")
        let tags = try hex("4f7075735461677306000000455a63616c6c00000000")
        let silence = try hex("f8fffe")
        let stream = try hex(
            "4f6767530002000000000000000078563412000000003d11c0bb01134f707573486561640101380180bb0000000000" +
            "4f676753000000000000000000007856341201000000c30b412101164f7075735461677306000000455a63616c6c00000000" +
            "4f676753000480070000000000007856341202000000caf0a0a8020303f8fffef8fffe"
        )
        var demuxer = RecordingOggDemuxer()
        var packets: [Data] = []
        for byte in stream {
            packets += try demuxer.feed(Data([byte]))
        }
        try demuxer.finish()
        try check(packets.count == 4 && packets[0] == head && packets[1] == tags &&
                  packets[2] == silence && packets[3] == silence,
                  "Fragmented Ogg/Opus stream demuxes into packets")
        guard let parsedHead = RecordingOpusHead.parse(head) else {
            throw CheckFailure.failed("OpusHead rejected")
        }
        try check(parsedHead.channels == 1 && parsedHead.preSkip == 312, "OpusHead fields parsed")
        try check(RecordingOpusHead.parse(Data("OpusHea".utf8)) == nil, "Short OpusHead rejected")
        var badHead = head
        badHead[9] = 2
        try check(RecordingOpusHead.parse(badHead) == nil, "Stereo OpusHead rejected")
        try reject("Corrupt Ogg CRC") {
            var bad = stream
            bad[60] ^= 1
            var demux = RecordingOggDemuxer()
            _ = try demux.feed(bad)
            try demux.finish()
        }
        var truncated = stream
        _ = truncated.removeLast()
        try reject("Truncated Ogg stream") {
            var demux = RecordingOggDemuxer()
            _ = try demux.feed(truncated)
            try demux.finish()
        }
    }

    private static func checkLanSession() throws {
        let key = Data((0..<32).map { UInt8($0) })
        var client = try SecureLink(smsLanKey: key)
        let proof = try client.seal(Data())
        let expectedProof = try hex("030000000000000000e719baa724504ea770569117be3e6a42")
        try check(proof == expectedProof,
                  "Empty recording LAN proof matches Android smsLanSession(key, central=true)")
        let framed = try RelayWire.frame(proof)
        try check(framed.count == 29 && framed.prefix(4) == Data([0, 0, 0, 29]),
                  "Recording LAN proof is one length-prefixed Wire.frame")
        var receiver = try SecureLink(smsLanKey: key)
        let serverFrame = try hex("030000000000000000f2aff0c5cdf7bb00926ea3f50b862c86fe0cf3")
        try check(try receiver.open(serverFrame) == Data([0xaa, 0xbb, 0xcc]),
                  "Recording LAN receiver opens an Android-sealed chunk frame")
        try reject("Recording LAN replay") {
            _ = try receiver.open(serverFrame)
        }
    }

    private static func check(_ condition: @autoclosure () throws -> Bool, _ label: String) throws {
        guard try condition() else { throw CheckFailure.failed(label) }
    }

    private static func reject(_ label: String, _ run: () throws -> Void) throws {
        do { try run() } catch { return }
        throw CheckFailure.failed("expected rejection: \(label)")
    }

    private static func hex(_ string: String) throws -> Data {
        let bytes = Array(string.utf8)
        guard bytes.count.isMultiple(of: 2) else { throw CheckFailure.invalidFixture }
        var output = Data()
        for position in stride(from: 0, to: bytes.count, by: 2) {
            let pair = String(decoding: bytes[position..<(position + 2)], as: UTF8.self)
            guard let byte = UInt8(pair, radix: 16) else { throw CheckFailure.invalidFixture }
            output.append(byte)
        }
        return output
    }
}
