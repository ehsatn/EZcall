import CryptoKit
import Foundation

enum SMSAlertTone: String, CaseIterable {
    case system, softChime, doubleChime
    case brightPing = "bright-ping"
    case digitalChime = "digital-chime"
    case echoChime = "echo-chime"
    case glassTap = "glass-tap"
    case pluck
    case softPop = "soft-pop"
    case retroBlip = "retro-blip"
    case bell
    case lowBell = "low-bell"
    case shimmer
    case melodicChime = "melodic-chime"
    case sparkle
    case digitalPulse = "digital-pulse"

    static let preference = "ezcall.smsAlertTone"

    static func selected(in defaults: UserDefaults = .standard) -> Self {
        defaults.string(forKey: preference).flatMap(Self.init(rawValue:)) ?? .system
    }

    var title: String {
        switch self {
        case .system: "System Default"
        case .softChime: "Soft Chime"
        case .doubleChime: "Double Chime"
        case .brightPing: "Bright Ping"
        case .digitalChime: "Digital Chime"
        case .echoChime: "Echo Chime"
        case .glassTap: "Glass Tap"
        case .pluck: "Pluck"
        case .softPop: "Soft Pop"
        case .retroBlip: "Retro Blip"
        case .bell: "Bell"
        case .lowBell: "Low Bell"
        case .shimmer: "Shimmer"
        case .melodicChime: "Melodic Chime"
        case .sparkle: "Sparkle"
        case .digitalPulse: "Digital Pulse"
        }
    }

    var fileName: String? {
        switch self {
        case .system: nil
        case .softChime: "sms-soft-chime.wav"
        case .doubleChime: "sms-double-chime.wav"
        default: "sms-\(rawValue).wav"
        }
    }
}

struct SMSLocal: Codable, Equatable, Sendable {
    var overrides: [String: Bool] = [:]
    var pending: Set<String> = []
    var deleted: Set<String> = []
    var deletedRows: [String: Set<Int64>]? = nil
    var muted: Set<String> = []
    var blocked: Set<String> = []
    var mirrorRead = false
    var pinned: Set<String>? = nil

    func isMuted(_ address: String) -> Bool { matchesThread(address, in: muted) }
    func isBlocked(_ address: String) -> Bool { matchesThread(address, in: blocked) }
    func isPinned(_ address: String) -> Bool { matchesThread(address, in: pinned ?? []) }

    private func matchesThread(_ address: String, in keys: Set<String>) -> Bool {
        let key = smsThreadKey(address)
        return keys.contains(key) || keys.contains { smsThreadKey($0) == key }
    }

    mutating func normalizeThreadSettings() {
        muted = Set(muted.map(smsThreadKey))
        blocked = Set(blocked.map(smsThreadKey))
        if let pinned { self.pinned = Set(pinned.map(smsThreadKey)) }
    }

    mutating func togglePin(_ address: String) {
        var addresses = pinned ?? []
        if addresses.remove(address) == nil { addresses.insert(address) }
        pinned = addresses.isEmpty ? nil : addresses
    }

    func unread(_ sms: RelaySMS) -> Bool {
        if let read = overrides[sms.id] { return !read }
        return sms.direction == "in" && sms.read == false
    }

    mutating func delete(_ ids: Set<String>) {
        deleted.formUnion(ids)
        clearReadChanges(ids)
    }

    func isDeleted(_ sms: RelaySMS) -> Bool {
        deleted.contains(sms.id) || sms.row.map { deletedRows?[sms.id]?.contains($0) == true } == true
    }

    mutating func clearReadChanges(_ ids: Set<String>) {
        pending.subtract(ids)
        for id in ids { overrides.removeValue(forKey: id) }
    }
}

struct SMSReadRequest: Encodable {
    struct Item: Encodable { let id: String; let row: Int64 }
    let type = "sms_read"
    let id: String
    let read: Bool
    let items: [Item]
}

struct SMSDeleteRequest: Encodable {
    struct Item: Encodable { let id: String; let row: Int64? }
    let type = "sms_delete"
    let id: String
    let items: [Item]
}

struct SMSReadResult: Decodable { let id: String; let applied: [String] }
struct SMSDeleteResult: Decodable {
    let id: String
    let applied: [String]
    let rows: [SMSTombstones.Receipt]?
}
struct SMSUnreadBatch: Decodable { let rows: [Int64] }

struct SMSTombstones: Sendable {
    struct Receipt: Decodable, Equatable, Sendable {
        let id: String
        let row: Int64
        let legacy: String?

        var isValid: Bool {
            SMSTombstones.validID(id) && row > 0 && (legacy.map(SMSTombstones.validID) ?? true)
        }

        func matches(_ item: SMSDeleteRequest.Item) -> Bool {
            (item.id == id || item.id == legacy) && (item.row.map { $0 == row } ?? true)
        }
    }
    struct Batch: Decodable { let ids: [String]; let rows: [Receipt]? }
    private(set) var ids: Set<String> = []
    private(set) var rows: [String: Receipt] = [:]
    private var count = 0

    mutating func add(_ batch: [String], rows receipts: [Receipt] = []) -> Bool {
        let incoming = Set(batch)
        guard (1...100).contains(batch.count), count + batch.count <= 5_000, batch.allSatisfy(Self.validID),
              receipts.count <= batch.count, receipts.allSatisfy({ $0.isValid && incoming.contains($0.id) })
        else { return false }
        ids.formUnion(incoming)
        for receipt in receipts { rows[receipt.id] = receipt }
        count += batch.count
        return true
    }

    private static func validID(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
}

struct ScheduledSMS: Decodable, Identifiable {
    let id: String
    let at: Int64
    let address: String
    let state: String

    var date: Date { Date(timeIntervalSince1970: Double(at) / 1_000) }
}

struct SMSScheduleRequest: Encodable {
    enum Action: String, Encodable { case create = "sms_schedule", list = "sms_schedule_list", cancel = "sms_cancel" }
    let type: Action
    var id = UUID().uuidString.lowercased()
    var address: String?
    var body: String?
    var at: Int64?
    var sim: Int?
    var schedule: String?

    static func create(address: String, body: String, date: Date, sim: Int?, now: Date = .now) -> Self? {
        guard let address = smsDestination(address), !body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              body.utf8.count <= 1_024, (5...2_592_000).contains(date.timeIntervalSince(now)) else { return nil }
        let at = Int64(date.timeIntervalSince1970 * 1_000)
        // The Sender deduplicates retries of the same request ID, including after a reconnect.
        guard let input = try? JSONEncoder().encode([address, body, String(at), sim.map(String.init) ?? ""]) else { return nil }
        let b = Array(SHA256.hash(data: input).prefix(16))
        let id = UUID(uuid: (b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
                             b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]))
        return Self(type: .create, id: id.uuidString.lowercased(), address: address, body: body, at: at, sim: sim)
    }
}

struct SMSScheduleResult: Decodable {
    let ok: Bool
    let items: [ScheduledSMS]?
}

struct SMSPosition: Comparable {
    let date: Int64
    let row: Int64

    init?(_ value: String) {
        let parts = value.split(separator: ":", omittingEmptySubsequences: false)
        guard value.utf8.count <= 39, parts.count == 2, let date = Int64(parts[0]), date >= 0,
              let row = Int64(parts[1]), row >= 0 else { return nil }
        self.date = date
        self.row = row
    }

    init(date: Int64, row: Int64) { self.date = date; self.row = row }

    static func < (left: Self, right: Self) -> Bool {
        (left.date, left.row) < (right.date, right.row)
    }
}

private func smsNumberKey(_ value: String, digits: ClosedRange<Int>) -> String? {
    let source = value.trimmingCharacters(in: .whitespacesAndNewlines)
    var destination = ""
    for character in source {
        if let digit = character.wholeNumberValue, (0...9).contains(digit) {
            destination.append(String(digit))
        } else if character == "+", destination.isEmpty {
            destination.append(character)
        } else if !character.isWhitespace && !"-().".contains(character) {
            return nil
        }
    }
    let count = destination.count - (destination.hasPrefix("+") ? 1 : 0)
    return digits.contains(count) ? destination : nil
}

func smsDestination(_ value: String) -> String? {
    smsNumberKey(value, digits: 7...15)
}

func smsThreadKey(_ address: String) -> String {
    let value = address.trimmingCharacters(in: .whitespacesAndNewlines)
    if let number = smsNumberKey(value, digits: 1...32) {
        return number.hasPrefix("00") && number.count > 4 ? "+" + number.dropFirst(2) : number
    }
    return value.lowercased()
}

enum SMSImportCheckpoint {
    static func canDefer(historicalPage: Bool, unsavedPages: Int) -> Bool {
        historicalPage && unsavedPages < 3
    }
}

enum SMSCode {
    static let copyLifetime: TimeInterval = 2 * 60 * 60

    static func copyable(_ text: String, receivedAt: Date, now: Date = Date()) -> String? {
        guard receivedAt <= now, now < receivedAt.addingTimeInterval(copyLifetime) else { return nil }
        return extract(text)
    }

    // Both the notification action and the message bubble use this detector.
    private static let keyword = try! NSRegularExpression(
        pattern: #"(?<![\p{L}\p{M}])(?:code|passcode|otp|pin|verification|کد(?:[‌ ]?(?:ورود|تأیید|تایید))?|رمز(?:[‌ ]?عبور)?|تحقق)(?![\p{L}\p{M}])"#,
        options: .caseInsensitive)
    private static let digits = try! NSRegularExpression(pattern: #"(?<![\p{L}\p{M}\p{Nd}])([\p{Nd}]{4,8})(?![\p{L}\p{M}\p{Nd}])"#)
    private static let persianCode = try! NSRegularExpression(
        pattern: #"(?<![\p{L}\p{M}])(?:کد[ \t]*[:：]|(?:کد[ \t]*(?:ورود|ت[اأ]یید|تصدیق|احراز[ \t]*هویت|فعال[ \t]*سازی|اعتبار[ \t]*سنجی|امنیتی|یک[ \t]*بار[ \t]*مصرف)|رمز[ \t]*(?:ورود|پویا|موقت|یک[ \t]*بار[ \t]*مصرف))(?![\p{L}\p{M}])(?:[^\p{Nd}:：\r\n]{0,60}[:：]|[ \t]*(?:شما[ \t]*)?[-–=]?))\s*([\p{Nd}]{4,8})(?![\p{L}\p{M}\p{Nd}])"#)
    private static let serviceAndCode = try! NSRegularExpression(
        pattern: #"\A\s*(?:<#>\s*)?(?:(?:دیجی[ \t]*کالا|digikala|اسنپ!?|snapp!?)\s*[:：]?\s*\R[ \t]*([\p{Nd}]{4,8})|([\p{Nd}]{4,8})[ \t]*\R[ \t]*(?:دیجی[ \t]*کالا|digikala|اسنپ!?|snapp!?))\s*\z"#,
        options: .caseInsensitive)
    private static let nonLoginCode = try! NSRegularExpression(
        pattern: #"(?<![\p{L}\p{M}])کد[ \t]*(?:تخفیف|سفارش|رهگیری|پیگیری|مرسوله|پستی|معرفی|کالا)(?![\p{L}\p{M}])"#)

    static func extract(_ text: String) -> String? {
        guard SMSReaction.parse(text) == nil else { return nil }
        if let last = RelayPasscode.originLine(in: text) {
            var parts = last.split(whereSeparator: \.isWhitespace).map(String.init)
            if parts.dropFirst().contains(where: { $0.hasPrefix("#") }) {
                parts[1] = parts[1].map { character in
                    if character.unicodeScalars.count == 1,
                       character.unicodeScalars.first?.properties.generalCategory == .decimalNumber,
                       let digit = character.wholeNumberValue { return String(digit) }
                    return String(character)
                }.joined()
                return RelayPasscode.originBound(parts.joined(separator: " "))?.code
            }
        }
        let normalized = String(text.precomposedStringWithCanonicalMapping.unicodeScalars.filter {
            $0.properties.generalCategory != .format && !(0x064B...0x065F).contains($0.value)
        })
            .replacingOccurrences(of: "ي", with: "ی")
            .replacingOccurrences(of: "ك", with: "ک")
        let bounds = NSRange(normalized.startIndex..., in: normalized)
        func code(_ match: NSTextCheckingResult, group: Int = 1) -> String? {
            guard let range = Range(match.range(at: group), in: normalized) else { return nil }
            return normalized[range].compactMap { $0.wholeNumberValue }.map(String.init).joined()
        }
        let labeled = Set(persianCode.matches(in: normalized, range: bounds).compactMap { code($0) })
        if !labeled.isEmpty { return labeled.count == 1 ? labeled.first : nil }
        if let service = serviceAndCode.firstMatch(in: normalized, range: bounds) {
            return code(service) ?? code(service, group: 2)
        }
        guard nonLoginCode.firstMatch(in: normalized, range: bounds) == nil,
              keyword.firstMatch(in: normalized, range: bounds) != nil else { return nil }
        let codes = Set(digits.matches(in: normalized, range: bounds).compactMap { match -> String? in
            guard let range = Range(match.range(at: 1), in: normalized),
                  normalized[..<range.lowerBound].last(where: { !$0.isWhitespace }).map({ $0 != "+" && !$0.isCurrency }) != false
            else { return nil }
            return code(match)
        })
        return codes.count == 1 ? codes.first : nil
    }
}

private extension Character {
    var isCurrency: Bool { unicodeScalars.contains { $0.properties.generalCategory == .currencySymbol } }
}

enum SMSReaction: String, CaseIterable {
    case love = "Loved", like = "Liked", dislike = "Disliked"
    case laugh = "Laughed at", emphasize = "Emphasized", question = "Questioned"

    var label: String {
        switch self {
        case .love: return "Love"
        case .like: return "Like"
        case .dislike: return "Dislike"
        case .laugh: return "Laugh"
        case .emphasize: return "Emphasize"
        case .question: return "Question"
        }
    }

    var emoji: String {
        switch self {
        case .love: return "❤️"
        case .like: return "👍"
        case .dislike: return "👎"
        case .laugh: return "😂"
        case .emphasize: return "‼️"
        case .question: return "❓"
        }
    }

    func message(quoting body: String) -> String { "\(rawValue) “\(body)”" }

    static func targets(in chronologicalMessages: [RelaySMS], showing messageID: String? = nil) -> [String: String] {
        let messageIDs = Set(chronologicalMessages.map(\.id))
        var targetByBody: [String: String] = [:]
        var duplicates = Set<String>()
        var targets: [String: String] = [:]
        for sms in chronologicalMessages {
            if let target = sms.reactionTargetID, messageIDs.contains(target) {
                targets[sms.id] = target
                continue
            }
            if sms.id != messageID, let (_, quoted) = parse(sms.body) {
                let body = normalizedQuote(quoted)
                if let target = targetByBody[body], !duplicates.contains(body) {
                    targets[sms.id] = target
                    continue
                }
            }
            let body = normalizedQuote(sms.body)
            if targetByBody.updateValue(sms.id, forKey: body) != nil { duplicates.insert(body) }
        }
        return targets
    }

    static func parse(_ body: String) -> (SMSReaction, String)? {
        for reaction in allCases {
            let prefix = reaction.rawValue + " "
            guard body.hasPrefix(prefix) else { continue }
            let quoted = body.dropFirst(prefix.count)
            guard quoted.count > 2,
                  (quoted.first == "“" && quoted.last == "”") || (quoted.first == "\"" && quoted.last == "\"")
            else { return nil }
            return (reaction, String(quoted.dropFirst().dropLast()))
        }
        return nil
    }

    static func sameReply(_ first: String, _ second: String) -> Bool {
        guard let (firstReaction, firstQuote) = parse(first), let (secondReaction, secondQuote) = parse(second) else { return false }
        return firstReaction == secondReaction && normalizedQuote(firstQuote) == normalizedQuote(secondQuote)
    }

    private static func normalizedQuote(_ body: String) -> String {
        body.replacingOccurrences(of: "\r\n", with: "\n")
    }
}
