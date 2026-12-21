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
        try checkIndexCodecAndQuarantine()
        try checkOggAndOpus()
        try checkPCMBuffer()
        try checkRequestReset()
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
        invalid = good
        invalid["started_at"] = NSNumber(value: 9_223_372_036_854_775_808.0)
        try check(RecordingMeta.fromWire(invalid) == nil, "2^63 timestamp rejected")
        invalid = good
        invalid["started_at"] = RecordingMeta.maxTimestampMs + 1
        try check(RecordingMeta.fromWire(invalid) == nil, "Impractical timestamp rejected")
        invalid = good
        invalid["duration_ms"] = NSNumber(value: 10_000.5)
        try check(RecordingMeta.fromWire(invalid) == nil, "Fractional duration rejected")
        invalid = good
        invalid["bytes"] = 1.5
        try check(RecordingMeta.fromWire(invalid) == nil, "Fractional bytes rejected")
        let hugeEnded = good.merging(["ended_at": NSNumber(value: 9_223_372_036_854_775_808.0)]) { _, new in new }
        try check(RecordingMeta.fromWire(hugeEnded)?.endedAt == 1_700_000_000_000,
                  "Out-of-range end time falls back to the start time")
        try check(RecordingMeta.jsonInt64(NSNumber(value: 1_700_000_000_000 as Int64)) == 1_700_000_000_000,
                  "Exact integer timestamp accepted")
        try check(RecordingMeta.jsonInt64(NSNumber(value: 9_007_199_254_740_993 as Int64)) == nil,
                  "Integer beyond exact Double range rejected")

        try check(RecordingMeta.truncate("abc", 2) == "ab", "ASCII truncate")
        try check(RecordingMeta.truncate("a😀b", 2) == "a", "Truncate never splits a surrogate pair")
        try check(RecordingMeta.truncate("😀b", 2) == "😀", "Truncate accepts an exact scalar boundary")
        try check(RecordingMeta.truncate("hello", 0) == "hello", "Non-positive truncate limit leaves text intact")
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

    private static func validMeta(_ id: String, startedAt: Int64 = 1_700_000_000_000) throws -> RecordingMeta {
        let object: [String: Any] = [
            "recording": id,
            "call_id": "call-1",
            "number": "+12025550100",
            "name": "Caller",
            "direction": "in",
            "sim": 1,
            "started_at": startedAt,
            "ended_at": startedAt + 10_000,
            "duration_ms": 10_000,
            "bytes": 123_456
        ]
        guard let meta = RecordingMeta.fromWire(object) else { throw CheckFailure.invalidFixture }
        return meta
    }

    private static func checkIndexCodecAndQuarantine() throws {
        let valid = try validMeta("00000000-0000-0000-0000-000000000001")
        let key = SymmetricKey(data: Data((0..<32).map { UInt8($0) }))

        // One malformed entry must not hide valid entries.
        let badID: [String: Any] = ["id": "not-a-uuid"]
        let rawArray: [Any] = [
            try JSONSerialization.jsonObject(with: JSONEncoder().encode(valid), options: [.fragmentsAllowed]),
            "not an object",
            badID
        ]
        let mixedData = try JSONSerialization.data(withJSONObject: rawArray)
        let decoded = try RecordingIndexCodec.decode(mixedData)
        try check(decoded.entries.count == 1 && decoded.entries[0].id == valid.id && decoded.skipped == 2,
                  "Lenient index decoding keeps valid entries and skips malformed ones")
        try reject("Index decoder rejects a non-array document") {
            _ = try RecordingIndexCodec.decode(Data("{\"id\":1}".utf8))
        }
        try reject("Index decoder rejects invalid JSON") {
            _ = try RecordingIndexCodec.decode(Data("not json".utf8))
        }

        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("ezcall-index-check-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        try check(RecordingIndexStorage.load(directory: directory, key: key) == .absent,
                  "Absent index is distinct from corrupt index")

        let indexURL = directory.appendingPathComponent(RecordingIndexStorage.fileName)
        // Use a deliberately mixed encrypted index too.
        let sealedMixed = try RecordingIndexCipher.seal(mixedData, key: key)
        try sealedMixed.write(to: indexURL)
        let mixedLoad = RecordingIndexStorage.load(directory: directory, key: key)
        try check(mixedLoad == .loaded([valid], skipped: 2),
                  "Encrypted index decodes leniently")

        let corruptBytes = Data("not an encrypted index".utf8)
        try corruptBytes.write(to: indexURL)
        let corruptLoad = RecordingIndexStorage.load(directory: directory, key: key, now: Date(timeIntervalSince1970: 1_700_000_000))
        guard case .corrupt(let quarantinedTo?) = corruptLoad else {
            throw CheckFailure.failed("Corrupt index was not quarantined")
        }
        let quarantineURL = directory.appendingPathComponent(quarantinedTo)
        try check(quarantinedTo.hasPrefix(RecordingIndexStorage.quarantinePrefix) &&
                  !FileManager.default.fileExists(atPath: indexURL.path) &&
                  (try Data(contentsOf: quarantineURL)) == corruptBytes &&
                  RecordingIndexStorage.hasQuarantine(in: directory),
                  "Corrupt index is moved aside to a quarantine file")
        try check(RecordingIndexStorage.load(directory: directory, key: key) == .absent,
                  "Quarantined index leaves the primary path absent for rebuilding")

        let wrongKey = SymmetricKey(data: Data((0..<31).map { UInt8($0) }) + Data([1]))
        let sealedValid = try RecordingIndexCipher.seal(try JSONEncoder().encode([valid]), key: key)
        try sealedValid.write(to: indexURL)
        guard case .corrupt(let secondQuarantine?) = RecordingIndexStorage.load(directory: directory, key: wrongKey) else {
            throw CheckFailure.failed("Undecryptable index was not quarantined")
        }
        try check(secondQuarantine.hasPrefix(RecordingIndexStorage.quarantinePrefix),
                  "Undecryptable index is quarantined separately")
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
        var badMapping = head
        badMapping[18] = 1
        try check(RecordingOpusHead.parse(badMapping) == nil, "OpusHead with a non-zero mapping family rejected")

        // A valid-CRC BOS page whose continued lacing would grow one packet past 16 KiB must fail before append.
        let oversized = try makeOggPage(headerType: 0x02, serial: 0x1234_5678, sequence: 0,
                                        segments: Array(repeating: 255, count: 64) + [65, 0])
        try reject("Oversized Ogg packet in one page") {
            var demux = RecordingOggDemuxer()
            _ = try demux.feed(oversized)
        }
        // A packet continued across pages must also stay capped.
        let firstPage = try makeOggPage(headerType: 0x02, serial: 0x1234_5678, sequence: 0,
                                        segments: Array(repeating: 255, count: 60))
        let continuedPage = try makeOggPage(headerType: 0x01, serial: 0x1234_5678, sequence: 1,
                                            segments: Array(repeating: 255, count: 10))
        try reject("Oversized packet continued across Ogg pages") {
            var demux = RecordingOggDemuxer()
            _ = try demux.feed(firstPage)
            _ = try demux.feed(continuedPage)
        }
        try reject("Oversized feed chunk rejected before append") {
            var demux = RecordingOggDemuxer()
            _ = try demux.feed(Data(count: RecordingChunkCipher.chunkBytes + 1))
        }
    }

    private static func makeOggPage(headerType: UInt8, serial: UInt32, sequence: UInt32,
                                    segments: [UInt8]) throws -> Data {
        guard segments.count <= 255 else { throw CheckFailure.invalidFixture }
        let body = Data(repeating: 0x5a, count: segments.reduce(0) { $0 + Int($1) })
        var page = Data("OggS".utf8)
        page.append(0)
        page.append(headerType)
        page.append(contentsOf: [UInt8](repeating: 0, count: 8)) // granule position
        page.append(contentsOf: bigEndian32(serial))
        page.append(contentsOf: bigEndian32(sequence))
        page.append(contentsOf: [0, 0, 0, 0]) // checksum placeholder
        page.append(UInt8(segments.count))
        page.append(contentsOf: segments)
        page.append(body)
        let crc = RecordingOgg.crc32(Array(page))
        page.replaceSubrange(22..<26, with: littleEndian32(crc))
        return page
    }

    private static func bigEndian32(_ value: UInt32) -> [UInt8] {
        [UInt8((value >> 24) & 0xff), UInt8((value >> 16) & 0xff),
         UInt8((value >> 8) & 0xff), UInt8(value & 0xff)]
    }

    private static func littleEndian32(_ value: UInt32) -> [UInt8] {
        [UInt8(value & 0xff), UInt8((value >> 8) & 0xff),
         UInt8((value >> 16) & 0xff), UInt8((value >> 24) & 0xff)]
    }

    private static func checkPCMBuffer() throws {
        let buffer = RecordingPCMBuffer(maxBufferedSamples: 8, maxPushFrames: 4) // capacity 12
        func pull(_ count: Int) -> [Float] {
            var values = [Float](repeating: -1, count: count)
            values.withUnsafeMutableBufferPointer { pointer in
                buffer.pull(into: pointer.baseAddress!, count: count)
            }
            return values
        }
        buffer.push(Array(0..<10).map(Float.init))
        try check(buffer.bufferedSampleCount == 10, "Ring buffer reports buffered samples")
        try check(pull(6) == [0, 1, 2, 3, 4, 5], "Ring buffer FIFO read")
        buffer.push(Array(10..<18).map(Float.init)) // wraps storage: writeIndex 10, capacity 12
        try check(buffer.bufferedSampleCount == 12 && buffer.capacity == 12, "Ring buffer wraps to capacity")
        try check(pull(12) == Array(6..<18).map(Float.init), "Ring buffer reads across wrap boundary")
        try check(pull(4) == [0, 0, 0, 0], "Ring buffer pads underruns with silence")
        buffer.push([42, 43])
        buffer.finish()
        try check(!buffer.drainedAndFinished, "Finished buffer waits until drained")
        try check(pull(4) == [42, 43, 0, 0], "Finished buffer drains remaining samples")
        try check(buffer.drainedAndFinished, "Finished and drained buffer completes")
        buffer.push([7])
        try check(buffer.bufferedSampleCount == 0, "Push after finish is ignored")

        let cancelled = RecordingPCMBuffer(maxBufferedSamples: 4, maxPushFrames: 2)
        cancelled.push([1, 2])
        cancelled.cancel()
        try check(cancelled.isCancelled && cancelled.bufferedSampleCount == 0 &&
                  cancelled.drainedAndFinished,
                  "Cancel clears buffered samples")
        var zero = [Float](repeating: 9, count: 2)
        zero.withUnsafeMutableBufferPointer { pointer in
            cancelled.pull(into: pointer.baseAddress!, count: 2)
        }
        try check(zero == [0, 0], "Cancelled buffer outputs silence")
    }

    private static func checkRequestReset() throws {
        try check(RecordingRequestReset.outcome(activeRefresh: true, activeDownloadID: "id1", reason: .silent)
                  == RecordingInterruptionOutcome(reportRefreshError: false, reportDownloadError: false, failedDownloadID: nil),
                  "Silent reset hides errors")
        let link = RecordingRequestReset.outcome(activeRefresh: true, activeDownloadID: "id1", reason: .linkLost)
        try check(link == RecordingInterruptionOutcome(reportRefreshError: true, reportDownloadError: true, failedDownloadID: "id1"),
                  "Link loss reports active refresh and download failures")
        let linkIdle = RecordingRequestReset.outcome(activeRefresh: false, activeDownloadID: nil, reason: .linkLost)
        try check(linkIdle == RecordingInterruptionOutcome(reportRefreshError: false, reportDownloadError: false, failedDownloadID: nil),
                  "Link loss without active recording requests stays quiet")
        let background = RecordingRequestReset.outcome(activeRefresh: true, activeDownloadID: "id2", reason: .background)
        try check(background == RecordingInterruptionOutcome(reportRefreshError: false, reportDownloadError: true, failedDownloadID: "id2"),
                  "Backgrounding reports active download failure")
    }

    private static func checkLanSession() throws {
        let key = Data((0..<32).map { UInt8($0) })
        var client = try SecureLink(smsLanKey: key)
        let proof = try client.seal(Data())
        let expectedProof = try hex("030000000000000000e719baa724504ea770569117be3e6a42")
        try check(proof == expectedProof,
                  "Empty recording LAN proof matches Android smsLanSession(key, central=true)")
        try check(proof.count == 25, "Recording LAN proof is one 25-byte SecureLink frame")
        let framed = try RelayWire.frame(proof)
        try check(framed.count == 29 && framed.prefix(4) == Data([0, 0, 0, 25]) &&
                  framed == Data([0, 0, 0, 25]) + proof,
                  "Recording LAN proof frame prefixes the 25-byte body length")
        let maxFramed = try RelayWire.frame(Data(count: RelayWire.limit))
        try check(maxFramed.count == RelayWire.limit + 4 &&
                  maxFramed.prefix(4) == Data([0, 1, 0, 0]),
                  "Wire.frame length prefix matches the body length")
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
