import CoreFoundation
import CryptoKit
import Foundation

enum RecordingFormatError: Error {
    case malformed
    case authenticationFailed
}

/// Metadata for one finalized call recording, using the wire field names from `docs/protocol-v1.md`.
/// The same value is stored in the encrypted local index (with Swift's synthesized camelCase keys).
struct RecordingMeta: Codable, Identifiable, Hashable, Sendable {
    static let idPatternLength = 36

    let id: String
    let callId: String
    let number: String
    let name: String?
    let direction: String?
    let sim: Int?
    let startedAt: Int64
    let endedAt: Int64
    let durationMs: Int64
    let bytes: Int64

    var timestamp: Date { Date(timeIntervalSince1970: Double(startedAt) / 1_000) }

    var label: String {
        if let name, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return name }
        if !number.isEmpty { return number }
        return ""
    }

    func normalized() -> RecordingMeta {
        RecordingMeta(
            id: id,
            callId: callId,
            number: number,
            name: name?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? name : nil,
            direction: direction?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? direction : nil,
            sim: sim.flatMap { $0 >= 0 ? $0 : nil },
            startedAt: startedAt,
            endedAt: min(max(endedAt, startedAt), Self.maxTimestampMs),
            durationMs: durationMs,
            bytes: bytes
        )
    }

    func withLocalFile(bytes: Int64, endedAt: Int64) -> RecordingMeta {
        RecordingMeta(id: id, callId: callId, number: number, name: name, direction: direction, sim: sim,
                      startedAt: startedAt, endedAt: endedAt, durationMs: durationMs, bytes: bytes)
    }

    static func validID(_ id: String) -> Bool {
        let bytes = Array(id.utf8)
        guard bytes.count == idPatternLength else { return false }
        return bytes.allSatisfy { byte in
            (48...57).contains(byte) || (65...70).contains(byte) || (97...102).contains(byte) || byte == 45
        }
    }

    /// Practical upper bound for recording timestamps (2100-01-01T00:00:00Z in milliseconds).
    static let maxTimestampMs: Int64 = 4_102_444_800_000

    private static func isBoolean(_ number: NSNumber) -> Bool {
        CFGetTypeID(number) == CFBooleanGetTypeID()
    }

    /// Parses a JSON integer without letting `Double(Int64.max)` rounding admit 2^63.
    static func jsonInt64(_ value: Any?) -> Int64? {
        guard let number = value as? NSNumber, !isBoolean(number) else { return nil }
        let double = number.doubleValue
        guard double.isFinite, double.rounded(.towardZero) == double,
              double >= -9_223_372_036_854_775_808.0,
              double < 9_223_372_036_854_775_808.0 else { return nil }
        let integer = number.int64Value
        let exactDoubleLimit: Int64 = 9_007_199_254_740_992
        guard integer >= -exactDoubleLimit, integer <= exactDoubleLimit,
              Double(integer) == double else { return nil }
        return integer
    }

    /// Truncates to at most `limit` UTF-16 code units without splitting a scalar.
    static func truncate(_ value: String, _ limit: Int) -> String {
        guard limit > 0, value.utf16.count > limit else { return value }
        var scalars: [Unicode.Scalar] = []
        scalars.reserveCapacity(min(limit, value.unicodeScalars.count))
        var used = 0
        for scalar in value.unicodeScalars {
            let width = scalar.utf16.count
            if used + width > limit { break }
            scalars.append(scalar)
            used += width
        }
        return String(String.UnicodeScalarView(scalars))
    }

    static func isValidIndexEntry(_ meta: RecordingMeta) -> Bool {
        validID(meta.id) &&
            meta.startedAt > 0 && meta.startedAt <= maxTimestampMs &&
            meta.endedAt >= meta.startedAt && meta.endedAt <= maxTimestampMs &&
            meta.durationMs >= 0 && meta.durationMs <= 86_400_000 &&
            meta.bytes >= 0 && meta.bytes <= 1_000_000_000
    }

    static func fromWire(_ object: [String: Any]) -> RecordingMeta? {
        guard let id = object["recording"] as? String, validID(id),
              let startedAt = jsonInt64(object["started_at"]),
              (1...maxTimestampMs).contains(startedAt),
              let durationMs = jsonInt64(object["duration_ms"]), (0...86_400_000).contains(durationMs),
              let bytes = jsonInt64(object["bytes"]), (0...1_000_000_000).contains(bytes)
        else { return nil }
        let rawEndedAt = jsonInt64(object["ended_at"]) ?? startedAt
        let endedAt = min(max(rawEndedAt, startedAt), maxTimestampMs)
        let callId = truncate((object["call_id"] as? String) ?? "", 40)
        let number = truncate((object["number"] as? String) ?? "", 80)
        let rawName = truncate((object["name"] as? String) ?? "", 160)
        let name = rawName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : rawName
        let rawDirection = truncate((object["direction"] as? String) ?? "", 16)
        let direction = rawDirection.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : rawDirection
        let sim = jsonInt64(object["sim"]).flatMap { value -> Int? in
            value >= 0 && value <= Int64(Int32.max) ? Int(value) : nil
        }
        return RecordingMeta(id: id, callId: callId, number: number, name: name, direction: direction, sim: sim,
                             startedAt: startedAt, endedAt: endedAt, durationMs: durationMs, bytes: bytes)
    }

    func toWire() -> [String: Any] {
        var object: [String: Any] = [
            "recording": id,
            "call_id": callId,
            "number": number,
            "started_at": startedAt,
            "ended_at": endedAt,
            "duration_ms": durationMs,
            "bytes": bytes
        ]
        if let name, !name.isEmpty { object["name"] = name }
        if let direction, !direction.isEmpty { object["direction"] = direction }
        if let sim { object["sim"] = sim }
        return object
    }
}

struct RecordingLanEndpoint: Equatable, Hashable, Sendable {
    let host: String
    let port: UInt16
}

/// Validated `recording_lan` offer. Endpoints are restricted to canonical private or link-local IPv4.
struct RecordingLanOffer: Equatable, Sendable {
    let recordingId: String
    let bytes: Int64
    let key: Data
    let endpoints: [RecordingLanEndpoint]

    static func parse(_ object: [String: Any]) -> RecordingLanOffer? {
        guard let recordingId = object["recording"] as? String, RecordingMeta.validID(recordingId),
              let bytes = RecordingMeta.jsonInt64(object["bytes"]), (1...500_000_000).contains(bytes),
              let keyString = object["key"] as? String, keyString.utf8.count <= 128,
              let key = Data(base64Encoded: keyString), key.count == 32,
              let rawEndpoints = object["endpoints"] as? [Any], (1...4).contains(rawEndpoints.count)
        else { return nil }
        var endpoints: [RecordingLanEndpoint] = []
        var seen = Set<String>()
        for raw in rawEndpoints {
            guard let item = raw as? [String: Any],
                  let host = item["host"] as? String, isPrivateOrLinkLocalIPv4(host),
                  let portValue = RecordingMeta.jsonInt64(item["port"]), (1_024...65_535).contains(portValue),
                  let port = UInt16(exactly: portValue)
            else { return nil }
            let endpoint = RecordingLanEndpoint(host: host, port: port)
            if seen.insert("\(host):\(port)").inserted { endpoints.append(endpoint) }
        }
        guard !endpoints.isEmpty else { return nil }
        return RecordingLanOffer(recordingId: recordingId, bytes: bytes, key: key, endpoints: endpoints)
    }

    /// Canonical dotted-quad IPv4 check for RFC 1918 private and 169.254/16 link-local ranges.
    static func isPrivateOrLinkLocalIPv4(_ host: String) -> Bool {
        guard (7...15).contains(host.utf8.count) else { return false }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        var octets = [UInt8]()
        octets.reserveCapacity(4)
        for part in parts {
            guard !part.isEmpty, let value = UInt8(part), String(value) == part else { return false }
            octets.append(value)
        }
        return octets[0] == 10 ||
            (octets[0] == 172 && (16...31).contains(octets[1])) ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 169 && octets[1] == 254)
    }
}

/// Chunked AES-256-GCM at-rest format for recordings, matching the Android `RecordingChunkCipher`.
/// `[MAGIC 6][salt 8][4-byte length LE][ciphertext + 16-byte tag]...`
enum RecordingChunkCipher {
    static let magic = Data("EZREC1".utf8)
    static let saltBytes = 8
    static let nonceBytes = 12
    static let tagBytes = 16
    static let chunkBytes = 64 * 1_024
    static let headerBytes = magic.count + saltBytes

    private static func littleEndian(_ value: UInt32) -> Data {
        var bytes = value.littleEndian
        return withUnsafeBytes(of: &bytes) { Data($0) }
    }

    private static func bigEndian(_ value: UInt32) -> Data {
        var bytes = value.bigEndian
        return withUnsafeBytes(of: &bytes) { Data($0) }
    }

    static func nonce(salt: Data, index: UInt32) throws -> AES.GCM.Nonce {
        guard salt.count == saltBytes else { throw RecordingFormatError.malformed }
        return try AES.GCM.Nonce(data: salt + littleEndian(index))
    }

    static func aad(salt: Data, index: UInt32) -> Data {
        magic + salt + bigEndian(index)
    }

    static func seal(key: SymmetricKey, salt: Data, index: UInt32, plaintext: Data, offset: Int = 0,
                     length: Int? = nil) throws -> Data {
        let count = length ?? (plaintext.count - offset)
        guard offset >= 0, count >= 0, count <= chunkBytes, offset + count <= plaintext.count else {
            throw RecordingFormatError.malformed
        }
        let plain = offset == 0 && count == plaintext.count
            ? plaintext
            : Data(plaintext.dropFirst(offset).prefix(count))
        let box = try AES.GCM.seal(plain, using: key, nonce: nonce(salt: salt, index: index),
                                   authenticating: aad(salt: salt, index: index))
        return Data(box.ciphertext) + Data(box.tag)
    }

    static func open(key: SymmetricKey, salt: Data, index: UInt32, sealed: Data) throws -> Data {
        guard sealed.count >= tagBytes, sealed.count <= chunkBytes + tagBytes else {
            throw RecordingFormatError.malformed
        }
        let box = try AES.GCM.SealedBox(
            nonce: nonce(salt: salt, index: index),
            ciphertext: Data(sealed.dropLast(tagBytes)),
            tag: Data(sealed.suffix(tagBytes))
        )
        return try AES.GCM.open(box, using: key, authenticating: aad(salt: salt, index: index))
    }

    static func lengthPrefix(_ length: Int) throws -> Data {
        guard length >= 0, length <= Int(UInt32.max) else { throw RecordingFormatError.malformed }
        return littleEndian(UInt32(length))
    }

    static func readLengthPrefix(_ data: Data) throws -> Int {
        guard data.count >= 4 else { throw RecordingFormatError.malformed }
        let bytes = Array(data.prefix(4))
        let value = UInt32(bytes[0]) | (UInt32(bytes[1]) << 8) |
            (UInt32(bytes[2]) << 16) | (UInt32(bytes[3]) << 24)
        return Int(value)
    }
}

/// AES-256-GCM metadata index blob: `EZIX1 || nonce 12 || ciphertext + tag`.
enum RecordingIndexCipher {
    static let magic = Data("EZIX1".utf8)

    static func seal(_ plaintext: Data, key: SymmetricKey) throws -> Data {
        let box = try AES.GCM.seal(plaintext, using: key)
        guard let combined = box.combined else { throw RecordingFormatError.malformed }
        return magic + combined
    }

    static func open(_ stored: Data, key: SymmetricKey) throws -> Data {
        guard stored.count >= magic.count + 12 + 16, Data(stored.prefix(magic.count)) == magic else {
            throw RecordingFormatError.malformed
        }
        let body = Data(stored.dropFirst(magic.count))
        let box = try AES.GCM.SealedBox(combined: body)
        return try AES.GCM.open(box, using: key)
    }
}

enum RecordingIndexDecodeError: Error {
    case notArray
}

/// Lenient index decoder: one malformed entry is skipped instead of hiding every valid entry.
enum RecordingIndexCodec {
    struct DecodeResult: Equatable, Sendable {
        let entries: [RecordingMeta]
        let skipped: Int
    }

    static func decode(_ data: Data) throws -> DecodeResult {
        let json: Any
        do {
            json = try JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed])
        } catch {
            throw error
        }
        guard let items = json as? [Any] else { throw RecordingIndexDecodeError.notArray }
        var entries: [RecordingMeta] = []
        entries.reserveCapacity(items.count)
        var skipped = 0
        for raw in items {
            guard let object = raw as? [String: Any],
                  JSONSerialization.isValidJSONObject(object),
                  let itemData = try? JSONSerialization.data(withJSONObject: object),
                  let meta = try? JSONDecoder().decode(RecordingMeta.self, from: itemData) else {
                skipped += 1
                continue
            }
            let normalized = meta.normalized()
            guard RecordingMeta.isValidIndexEntry(normalized) else {
                skipped += 1
                continue
            }
            entries.append(normalized)
        }
        return DecodeResult(entries: entries, skipped: skipped)
    }
}

enum RecordingIndexLoadResult: Equatable, Sendable {
    case absent
    case loaded([RecordingMeta], skipped: Int)
    case corrupt(quarantinedTo: String?)
}

/// Loads the encrypted index. A corrupt or undecryptable file is moved aside to an
/// `index.ezidx.corrupt-...` quarantine name instead of being silently treated as empty.
enum RecordingIndexStorage {
    static let fileName = "index.ezidx"
    static let quarantinePrefix = "index.ezidx.corrupt-"

    static func load(directory: URL, key: SymmetricKey, now: Date = Date()) -> RecordingIndexLoadResult {
        let indexURL = directory.appendingPathComponent(fileName)
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: indexURL.path) else { return .absent }
        let stored: Data
        do {
            stored = try Data(contentsOf: indexURL)
        } catch {
            return .corrupt(quarantinedTo: quarantine(indexURL, directory: directory, now: now))
        }
        let plain: Data
        do {
            plain = try RecordingIndexCipher.open(stored, key: key)
        } catch {
            return .corrupt(quarantinedTo: quarantine(indexURL, directory: directory, now: now))
        }
        do {
            let decoded = try RecordingIndexCodec.decode(plain)
            return .loaded(decoded.entries, skipped: decoded.skipped)
        } catch {
            return .corrupt(quarantinedTo: quarantine(indexURL, directory: directory, now: now))
        }
    }

    static func hasQuarantine(in directory: URL) -> Bool {
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: directory.path) else {
            return false
        }
        return names.contains { $0.hasPrefix(quarantinePrefix) }
    }

    private static func quarantine(_ indexURL: URL, directory: URL, now: Date) -> String? {
        let fileManager = FileManager.default
        let stamp = Int64(now.timeIntervalSince1970 * 1_000)
        for attempt in 0..<100 {
            let suffix = attempt == 0 ? "" : "-\(attempt)"
            let destination = directory.appendingPathComponent("\(quarantinePrefix)\(stamp)\(suffix)")
            if fileManager.fileExists(atPath: destination.path) { continue }
            do {
                try fileManager.moveItem(at: indexURL, to: destination)
                return destination.lastPathComponent
            } catch {
                continue
            }
        }
        return nil
    }
}

/// Decides which user-visible errors a reset of in-flight recording requests should surface.
enum RecordingInterruption: Equatable, Sendable {
    case silent
    case linkLost
    case background
}

struct RecordingInterruptionOutcome: Equatable, Sendable {
    let reportRefreshError: Bool
    let reportDownloadError: Bool
    let failedDownloadID: String?
}

enum RecordingRequestReset {
    static func outcome(activeRefresh: Bool, activeDownloadID: String?,
                        reason: RecordingInterruption) -> RecordingInterruptionOutcome {
        switch reason {
        case .silent:
            return RecordingInterruptionOutcome(reportRefreshError: false, reportDownloadError: false,
                                                failedDownloadID: nil)
        case .linkLost:
            return RecordingInterruptionOutcome(reportRefreshError: activeRefresh,
                                                reportDownloadError: activeDownloadID != nil,
                                                failedDownloadID: activeDownloadID)
        case .background:
            return RecordingInterruptionOutcome(reportRefreshError: false,
                                                reportDownloadError: activeDownloadID != nil,
                                                failedDownloadID: activeDownloadID)
        }
    }
}

/// Keeps at most about 600 KiB of preallocated PCM (144,000 buffered samples plus one 5,760-sample
/// decoded packet) for a 48 kHz mono recording. The render callback never allocates, never compacts
/// storage and uses a non-blocking lock attempt; if the producer is updating the indices at that
/// instant the callback outputs silence. `push` waits on the producer thread when the ring is full.
/// Cancelling releases the buffered indexes but the fixed ring remains allocated until the buffer
/// is released; PCM and keys are not zeroized on release.
final class RecordingPCMBuffer: @unchecked Sendable {
    private struct State {
        var readIndex: UInt64 = 0
        var writeIndex: UInt64 = 0
        var finished = false
        var cancelled = false
    }

    let maxBufferedSamples: Int
    let capacity: Int
    private let storage: UnsafeMutablePointer<Float>
    private let lock = NSLock()
    private var state = State()

    init(maxBufferedSamples: Int = 48_000 * 3, maxPushFrames: Int = 5_760) {
        let buffered = max(1, maxBufferedSamples)
        let push = max(1, maxPushFrames)
        self.maxBufferedSamples = buffered
        self.capacity = buffered + push
        self.storage = .allocate(capacity: buffered + push)
        self.storage.initialize(repeating: 0, count: buffered + push)
    }

    deinit { storage.deallocate() }

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.cancelled
    }

    var bufferedSampleCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return Int(state.writeIndex - state.readIndex)
    }

    var drainedAndFinished: Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.finished && state.writeIndex == state.readIndex
    }

    func push(_ frames: [Float]) {
        guard !frames.isEmpty else { return }
        var offset = 0
        while offset < frames.count {
            let startWrite: Int
            let count: Int
            lock.lock()
            if state.cancelled || state.finished {
                lock.unlock()
                return
            }
            let buffered = Int(state.writeIndex - state.readIndex)
            let free = capacity - buffered
            if free == 0 {
                lock.unlock()
                Thread.sleep(forTimeInterval: 0.005)
                continue
            }
            count = min(free, frames.count - offset)
            startWrite = Int(state.writeIndex % UInt64(capacity))
            lock.unlock()

            frames.withUnsafeBufferPointer { source in
                guard let base = source.baseAddress else { return }
                let first = min(count, capacity - startWrite)
                storage.advanced(by: startWrite).update(from: base + offset, count: first)
                if count > first {
                    storage.update(from: base + offset + first, count: count - first)
                }
            }

            lock.lock()
            if state.cancelled || state.finished {
                lock.unlock()
                return
            }
            state.writeIndex += UInt64(count)
            lock.unlock()
            offset += count
        }
    }

    func finish() {
        lock.lock()
        if !state.cancelled { state.finished = true }
        lock.unlock()
    }

    func cancel() {
        lock.lock()
        state.cancelled = true
        state.finished = true
        state.readIndex = 0
        state.writeIndex = 0
        lock.unlock()
    }

    /// Real-time callback path: no allocation, no compaction and no blocking lock wait.
    func pull(into output: UnsafeMutablePointer<Float>, count: Int) {
        guard count > 0 else { return }
        guard lock.try() else {
            output.update(repeating: 0, count: count)
            return
        }
        defer { lock.unlock() }
        if state.cancelled {
            output.update(repeating: 0, count: count)
            return
        }
        let available = Int(state.writeIndex - state.readIndex)
        let take = min(available, count)
        if take > 0 {
            let start = Int(state.readIndex % UInt64(capacity))
            let first = min(take, capacity - start)
            output.update(from: storage.advanced(by: start), count: first)
            if take > first {
                output.advanced(by: first).update(from: storage, count: take - first)
            }
            state.readIndex += UInt64(take)
        }
        if count > take {
            output.advanced(by: take).update(repeating: 0, count: count - take)
        }
    }
}

/// CRC-32/MPEG-2 used by Ogg pages (non-reflected polynomial 0x04c11db7, initial value 0).
enum RecordingOgg {
    private static let crcTable: [UInt32] = {
        var table = [UInt32](repeating: 0, count: 256)
        for index in 0..<256 {
            var remainder = UInt32(index) << 24
            for _ in 0..<8 {
                if (remainder & 0x8000_0000) != 0 {
                    remainder = (remainder << 1) ^ 0x04c1_1db7
                } else {
                    remainder <<= 1
                }
            }
            table[index] = remainder
        }
        return table
    }()

    static func crc32(_ bytes: [UInt8]) -> UInt32 {
        var crc: UInt32 = 0
        for byte in bytes {
            let index = Int((crc >> 24) ^ UInt32(byte)) & 0xff
            crc = (crc << 8) ^ crcTable[index]
        }
        return crc
    }
}

struct RecordingOpusHead: Equatable, Sendable {
    let channels: Int
    let preSkip: Int

    static func parse(_ data: Data) -> RecordingOpusHead? {
        let bytes = Array(data)
        guard bytes.count >= 19,
              Array(bytes[0..<8]) == Array("OpusHead".utf8),
              bytes[8] == 1
        else { return nil }
        let channels = Int(bytes[9])
        guard channels == 1, bytes[18] == 0 else { return nil }
        let preSkip = Int(bytes[10]) | (Int(bytes[11]) << 8)
        return RecordingOpusHead(channels: channels, preSkip: preSkip)
    }
}

/// Incremental Ogg demuxer for the mono 48 kHz Opus stream written by the Sender. Packets may span
/// pages. Only Sender streams are supported: granule positions are not validated and playback does
/// not trim an EOS packet using the Ogg granule; OpusHead pre-skip is applied and the full decoded
/// packets are played. In-progress packets are capped at 16 KiB before appending so a crafted
/// continued-lacing stream cannot grow memory without bound.
struct RecordingOggDemuxer {
    static let maximumPacketBytes = 16 * 1024
    private var buffer: [UInt8] = []
    private var pendingPacket: [UInt8] = []
    private var sawBOS = false
    private var sawEOS = false
    private var streamSerial: UInt32?
    private var nextSequence: UInt32 = 0
    private static let maximumPageBytes = 27 + 255 + 255 * 255

    mutating func feed(_ chunk: Data) throws -> [Data] {
        guard chunk.count <= RecordingChunkCipher.chunkBytes,
              buffer.count + chunk.count <= Self.maximumPageBytes + RecordingChunkCipher.chunkBytes else {
            throw RecordingFormatError.malformed
        }
        buffer.append(contentsOf: chunk)
        var received: [Data] = []
        while true {
            guard buffer.count >= 27 else { break }
            guard buffer[0] == 0x4f, buffer[1] == 0x67, buffer[2] == 0x67, buffer[3] == 0x53,
                  buffer[4] == 0 else { throw RecordingFormatError.malformed }
            let segmentCount = Int(buffer[26])
            let headerLength = 27 + segmentCount
            guard buffer.count >= headerLength else { break }
            var bodyLength = 0
            for index in 0..<segmentCount { bodyLength += Int(buffer[27 + index]) }
            let pageLength = headerLength + bodyLength
            guard buffer.count >= pageLength else { break }
            let page = Array(buffer[0..<pageLength])

            let storedCRC = UInt32(page[22]) | (UInt32(page[23]) << 8) |
                (UInt32(page[24]) << 16) | (UInt32(page[25]) << 24)
            var check = page
            check[22] = 0
            check[23] = 0
            check[24] = 0
            check[25] = 0
            guard RecordingOgg.crc32(check) == storedCRC else { throw RecordingFormatError.malformed }

            let headerType = page[5]
            guard !sawEOS else { throw RecordingFormatError.malformed }
            if (headerType & 0x02) != 0 {
                guard !sawBOS else { throw RecordingFormatError.malformed }
                sawBOS = true
            } else if !sawBOS {
                throw RecordingFormatError.malformed
            }
            let serial = UInt32(page[14]) | (UInt32(page[15]) << 8) |
                (UInt32(page[16]) << 16) | (UInt32(page[17]) << 24)
            if let streamSerial {
                guard streamSerial == serial else { throw RecordingFormatError.malformed }
            } else {
                streamSerial = serial
            }
            let sequence = UInt32(page[18]) | (UInt32(page[19]) << 8) |
                (UInt32(page[20]) << 16) | (UInt32(page[21]) << 24)
            guard sequence == nextSequence else { throw RecordingFormatError.malformed }
            nextSequence &+= 1

            let continued = (headerType & 0x01) != 0
            guard continued == !pendingPacket.isEmpty else { throw RecordingFormatError.malformed }
            var offset = headerLength
            for index in 0..<segmentCount {
                let length = Int(page[27 + index])
                if length > 0 {
                    guard pendingPacket.count + length <= Self.maximumPacketBytes else {
                        throw RecordingFormatError.malformed
                    }
                    pendingPacket.append(contentsOf: page[offset..<(offset + length)])
                }
                offset += length
                if length < 255 {
                    received.append(Data(pendingPacket))
                    pendingPacket.removeAll(keepingCapacity: true)
                }
            }
            if (headerType & 0x04) != 0 {
                guard offset == pageLength, pendingPacket.isEmpty else { throw RecordingFormatError.malformed }
                sawEOS = true
            }
            buffer.removeFirst(pageLength)
        }
        guard buffer.count <= Self.maximumPageBytes else { throw RecordingFormatError.malformed }
        return received
    }

    mutating func finish() throws {
        guard buffer.isEmpty, pendingPacket.isEmpty, sawBOS, sawEOS else {
            throw RecordingFormatError.malformed
        }
    }
}
