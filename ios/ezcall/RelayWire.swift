import CryptoKit
import Foundation

enum WireError: Error {
    case malformed, outOfOrder
}

func relayEndAllowed(_ capability: Bool?) -> Bool { capability != false }

enum PezhvakWire {
    struct Status: Encodable {
        let type = "pezhvak_status"
        let id: String
        let mic: Bool
        let alerts: Bool
    }
    struct Report: Decodable {
        let result: String
        var codes: [String]? {
            let parts = result.components(separatedBy: ",")
            let final = ["READY", "REPAIRED", "BUSY", "OFFLINE", "PAUSED", "UPDATE", "CONTROL",
                         "SETUP", "SHIZUKU", "MIC", "MEDIA", "UNSUPPORTED", "BT", "WIRELESS"]
            let warnings = ["POWER", "RECEIVER_POWER", "ALERTS", "SENDER_ALERTS"]
            guard parts.count <= 5, let first = parts.first, final.contains(first),
                  Set(parts).count == parts.count, parts.dropFirst().allSatisfy(warnings.contains) else { return nil }
            return parts
        }
    }
    struct Accept: Encodable {
        let type = "pezhvak_accept"
        let id: String
        let audio_session: Int
        let ready_id: Int
    }
    struct Prompt: Decodable {
        let id: UUID
        let audio_session: Int
        let ready_id: Int
        let digits: String?

        func matches(_ call: UUID?, _ session: Int?, _ ready: Int?) -> Bool {
            id == call && audio_session == session && ready_id > 0 && ready_id == ready
        }
    }
    enum Turn: Equatable {
        case invite, pending, speak(String, String)
        static func speech(_ value: String?) -> Turn? {
            guard let value, value.utf8.count == 2, value.utf8.allSatisfy({ (49...57).contains($0) }),
                  value.first != value.last else { return nil }
            return .speak(String(value.prefix(1)), String(value.suffix(1)))
        }
    }
}

enum RelayWire {
    static let limit = 65_536
    static let codePrefix = "xcall:v1:"
    static let compactReady = advertiseDownlinkCodec([
        "type": "ready", "rc": "1", "diagnostics": "iphone_receiver", "persistent_call": "1",
        "lan_audio_prepare": "1", "lan_audio_dial": "1", "lan_audio_keep": "1"
    ])
    static let readyCapabilities = advertiseDownlinkCodec([
        "type": "ready", "unpair": "1", "audio_pairs": "1", "call_progress": "1",
        "audio_route_v2": "1", "audio_calibration": "1", "lan_audio": "1", "lan_pcm_10": "1", "call_controls": "1",
        "call_ownership": "1", "ping_reply": "1", "sms_tombstones": "1", "sms_lan_v1": "1", "audio_coc_v2": "1",
        "call_end_ack": "1", "persistent_call": "1", "diagnostics": "iphone_receiver",
        "lan_audio_prepare": "1", "lan_audio_dial": "1", "lan_audio_keep": "1"
    ])

    private static func advertiseDownlinkCodec(_ ready: [String: String]) -> [String: String] {
        #if EZCALL_LIBOPUS
        var ready = ready
        ready["libopus_downlink"] = "1"
        #endif
        return ready
    }

    static func cocBindingProof(token: Data, initiator: Bool) -> Data {
        let role = initiator ? "client" : "server"
        return Data(HMAC<SHA256>.authenticationCode(for: Data("xcall/v2/audio-coc/\(role)".utf8),
                                                   using: SymmetricKey(data: token)))
    }

    static func pairingSecret(_ input: String) -> Data? {
        pairingCode(input)?.secret
    }

    static func privateIPv4(_ host: String) -> Bool {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        let bytes = parts.compactMap { UInt8($0) }
        guard bytes.count == 4, bytes.map({ String($0) }).joined(separator: ".") == host else { return false }
        return bytes[0] == 10 || (bytes[0] == 172 && (16...31).contains(bytes[1])) ||
            (bytes[0] == 192 && bytes[1] == 168)
    }

    static func pairingCode(_ input: String) -> (secret: Data, modemHost: String?)? {
        var token = input.trimmingCharacters(in: .whitespacesAndNewlines)
        var host: String?
        let prefix = "ezmodem:1:"
        if token.hasPrefix(prefix) {
            let fields = token.dropFirst(prefix.count).split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            guard fields.count == 2, privateIPv4(String(fields[0])) else { return nil }
            host = String(fields[0])
            token = String(fields[1])
        }
        guard token.hasPrefix(codePrefix) else { return nil }
        let code = String(token.dropFirst(codePrefix.count))
        guard code.utf8.count == 43,
              code.utf8.allSatisfy({
                  switch $0 {
                  case 65...90, 97...122, 48...57, 45, 95: return true
                  default: return false
                  }
              }),
              let key = Data(base64Encoded: code
                  .replacingOccurrences(of: "-", with: "+")
                  .replacingOccurrences(of: "_", with: "/") + "="),
              key.count == 32,
              key.base64EncodedString()
                  .replacingOccurrences(of: "+", with: "-")
                  .replacingOccurrences(of: "/", with: "_")
                  .replacingOccurrences(of: "=", with: "") == code
        else { return nil }
        return (key, host)
    }

    static func modemHeader(_ data: Data) throws -> (voice: Bool, count: Int) {
        guard data.count == 5, let kind = data.first, kind <= 1 else { throw WireError.malformed }
        let count = data.dropFirst().reduce(0) { ($0 << 8) | Int($1) }
        guard (1...(kind == 1 ? 1100 : limit)).contains(count) else { throw WireError.malformed }
        return (kind == 1, count)
    }

    static func receiverHello(_ request: Data, keys: [Data]) throws -> Data {
        guard request.count == 66, (1...2).contains(keys.count) else { throw WireError.malformed }
        let authenticated = Data("xcall/v1/receiver".utf8) + request
        return keys.reduce(into: request) { hello, key in
            hello.append(contentsOf: HMAC<SHA256>.authenticationCode(for: authenticated,
                using: SymmetricKey(data: key)).prefix(16))
        }
    }

    static func bytes<T: FixedWidthInteger>(_ integer: T) -> Data {
        var value = integer.bigEndian
        return withUnsafeBytes(of: &value) { Data($0) }
    }

    static func frame(_ body: Data) throws -> Data {
        guard (1...limit).contains(body.count) else { throw WireError.malformed }
        return bytes(UInt32(body.count)) + body
    }
}

struct CoCAudioFrames {
    private var bytes = Data()

    static func encode(_ packet: Data) -> Data? {
        guard valid(packet.count) else { return nil }
        return RelayWire.bytes(UInt16(packet.count)) + packet
    }

    mutating func append(_ chunk: Data) { bytes.append(chunk) }

    mutating func next() throws -> Data? {
        guard bytes.count >= 2 else { return nil }
        let length = bytes.prefix(2).reduce(0) { ($0 << 8) | Int($1) }
        guard Self.valid(length) else { throw WireError.malformed }
        guard bytes.count >= length + 2 else { return nil }
        let packet = Data(bytes.dropFirst(2).prefix(length))
        bytes.removeFirst(length + 2)
        return packet
    }

    private static func valid(_ length: Int) -> Bool {
        (AudioSeal.overhead + 1...AudioSeal.maxGattPacket).contains(length)
    }
}

// One sealed payload per media datagram, BLE write or notification. The key arrives in `audio_start`
// over the authenticated link. Skipped packets are allowed, but a sequence number is never accepted twice.
struct AudioSeal {
    static let androidToIPhone: UInt32 = 1
    static let iPhoneToAndroid: UInt32 = 2
    static let maxPayload = 1_024
    static let overhead = 21
    static let maxGattPacket = 512

    static func splitPair(_ payload: Data) -> (Data, Data)? {
        guard (4...maxPayload).contains(payload.count) else { return nil }
        let firstSize = payload.prefix(2).reduce(0) { ($0 << 8) | Int($1) }
        let frames = payload.dropFirst(2)
        guard firstSize > 0, firstSize < frames.count else { return nil }
        return (Data(frames.prefix(firstSize)), Data(frames.dropFirst(firstSize)))
    }

    private let key: SymmetricKey
    private let outgoing: UInt32
    private let incoming: UInt32
    private var nextSend: UInt32 = 0
    private var lastReceived: Int64 = -1

    init(key: Data, outgoing: UInt32 = iPhoneToAndroid, incoming: UInt32 = androidToIPhone) throws {
        guard key.count == 32, outgoing != incoming else { throw WireError.malformed }
        self.key = SymmetricKey(data: key)
        self.outgoing = outgoing
        self.incoming = incoming
    }

    mutating func seal(_ payload: Data) throws -> Data {
        guard (1...Self.maxPayload).contains(payload.count), nextSend < UInt32.max else { throw WireError.malformed }
        let header = Data([5]) + RelayWire.bytes(nextSend)
        let box = try AES.GCM.seal(payload, using: key, nonce: Self.nonce(outgoing, nextSend), authenticating: header)
        nextSend += 1
        return header + box.ciphertext + box.tag
    }

    mutating func open(_ packet: Data) -> Data? {
        let bytes = [UInt8](packet)
        guard ((Self.overhead + 1)...(Self.maxPayload + Self.overhead)).contains(bytes.count), bytes[0] == 5 else { return nil }
        let sequence = bytes[1...4].reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        guard Int64(sequence) > lastReceived,
              let nonce = try? Self.nonce(incoming, sequence),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: Data(bytes[5..<(bytes.count - 16)]),
                                               tag: Data(bytes.suffix(16))),
              let payload = try? AES.GCM.open(box, using: key, authenticating: Data(bytes[0..<5]))
        else { return nil }
        lastReceived = Int64(sequence)
        return payload
    }

    private static func nonce(_ direction: UInt32, _ sequence: UInt32) throws -> AES.GCM.Nonce {
        try AES.GCM.Nonce(data: RelayWire.bytes(direction) + Data(count: 4) + RelayWire.bytes(sequence))
    }
}

struct LanAudioProof {
    static let type: UInt8 = 6
    static let interval: UInt64 = 150
    static let timeout: UInt64 = 650
    private var seal: AudioSeal

    init(key: Data) throws {
        seal = try AudioSeal(key: key, outgoing: 4, incoming: 3)
    }

    mutating func packet(time: UInt64, echo: UInt64) throws -> Data {
        try Data([Self.type]) + seal.seal(RelayWire.bytes(time) + RelayWire.bytes(echo))
    }

    mutating func read(_ bytes: Data) -> (time: UInt64, echo: UInt64)? {
        guard bytes.count == 1 + AudioSeal.overhead + 16, bytes.first == Self.type,
              let payload = seal.open(Data(bytes.dropFirst())) else { return nil }
        let time = payload.prefix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        let echo = payload.suffix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        guard time > 0, time <= UInt64(Int64.max), echo <= UInt64(Int64.max) else { return nil }
        return (time, echo)
    }

    static func fresh(_ time: UInt64, now: UInt64) -> Bool {
        time > 0 && now >= time && now - time < timeout
    }
}

struct FrameReader {
    private var buffer = Data()

    mutating func read(_ part: Data) throws -> [Data] {
        guard !part.isEmpty, part.count <= 512, buffer.count <= RelayWire.limit + 4 else {
            throw WireError.malformed
        }
        buffer.append(part)
        var frames = [Data]()
        while buffer.count >= 4 {
            let size = buffer.prefix(4).reduce(0) { ($0 << 8) | Int($1) }
            guard (1...RelayWire.limit).contains(size) else { throw WireError.malformed }
            guard buffer.count >= 4 + size else { break }
            frames.append(Data(buffer.dropFirst(4).prefix(size)))
            buffer.removeFirst(4 + size)
        }
        return frames
    }
}

struct SecureLink {
    /// Replaces the pairing secret once Android accepts `rekey`, so a copied QR stops working.
    let next: Data
    private let outgoing: SymmetricKey
    private let incoming: SymmetricKey
    private var writeCounter: UInt64 = 0
    private var readCounter: UInt64 = 0

    init(smsLanKey: Data) throws {
        guard smsLanKey.count == 32 else { throw WireError.malformed }
        let key = SymmetricKey(data: smsLanKey)
        func derive(_ direction: String) -> SymmetricKey {
            SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(
                for: Data("xcall/v1/sms-lan/\(direction)".utf8), using: key)))
        }
        outgoing = derive("c2a")
        incoming = derive("a2c")
        next = Data()
    }

    init(secret: Data, clientKey: P256.KeyAgreement.PrivateKey, response: Data) throws {
        guard secret.count == 32, response.count == 98, response.first == 2 else {
            throw WireError.malformed
        }
        let serverBytes = Data(response.dropFirst().prefix(65))
        let transcript = clientKey.publicKey.x963Representation + serverBytes
        let preSharedKey = SymmetricKey(data: secret)
        guard HMAC<SHA256>.isValidAuthenticationCode(
            Data(response.suffix(32)),
            authenticating: Data("xcall/v1/android".utf8) + transcript,
            using: preSharedKey
        ) else { throw WireError.malformed }
        let remote = try P256.KeyAgreement.PublicKey(x963Representation: serverBytes)
        let shared = try clientKey.sharedSecretFromKeyAgreement(with: remote)
        let salt = Data(HMAC<SHA256>.authenticationCode(
            for: Data("xcall/v1/kdf".utf8) + transcript, using: preSharedKey
        ))
        outgoing = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self, salt: salt, sharedInfo: Data("xcall/v1/c2a".utf8), outputByteCount: 32
        )
        incoming = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self, salt: salt, sharedInfo: Data("xcall/v1/a2c".utf8), outputByteCount: 32
        )
        next = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self, salt: salt, sharedInfo: Data("xcall/v1/next".utf8), outputByteCount: 32
        ).withUnsafeBytes { Data($0) }
    }

    mutating func seal(_ plaintext: Data) throws -> Data {
        guard writeCounter < UInt64.max, plaintext.count <= RelayWire.limit - 25 else {
            throw WireError.malformed
        }
        let counter = RelayWire.bytes(writeCounter)
        let header = Data([3]) + counter
        let nonce = try AES.GCM.Nonce(data: Data(repeating: 0, count: 4) + counter)
        let box = try AES.GCM.seal(plaintext, using: outgoing, nonce: nonce, authenticating: header)
        writeCounter += 1
        return header + box.ciphertext + box.tag
    }

    mutating func open(_ frame: Data) throws -> Data {
        guard (25...RelayWire.limit).contains(frame.count), frame.first == 3,
              readCounter < UInt64.max else { throw WireError.malformed }
        let counter = RelayWire.bytes(readCounter)
        let header = Data(frame.prefix(9))
        guard header == Data([3]) + counter else { throw WireError.outOfOrder }
        let nonce = try AES.GCM.Nonce(data: Data(repeating: 0, count: 4) + counter)
        let box = try AES.GCM.SealedBox(
            nonce: nonce,
            ciphertext: Data(frame.dropFirst(9).dropLast(16)),
            tag: Data(frame.suffix(16))
        )
        let plaintext = try AES.GCM.open(box, using: incoming, authenticating: header)
        readCounter += 1
        return plaintext
    }

}

struct SmsLanProgress {
    private(set) var remaining: Int
    private var completion: Data?
    var committablePayload: Data? { remaining == 0 ? completion : nil }

    init(frames: Int) throws {
        guard (1...6_000).contains(frames) else { throw WireError.malformed }
        remaining = frames
    }

    mutating func recordFrame() throws {
        guard remaining > 0 else { throw WireError.malformed }
        remaining -= 1
    }

    mutating func recordCompletion(_ payload: Data) throws {
        guard completion == nil else { throw WireError.malformed }
        completion = payload
    }
}

