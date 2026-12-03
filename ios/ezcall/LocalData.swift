import CryptoKit
import Foundation
import Security

struct RelaySMS: Codable, Identifiable, Hashable {
    let id: String
    let address: String
    let body: String
    let date: Double
    let direction: String
    var row: Int64? = nil
    var read: Bool? = nil

    var timestamp: Date { Date(timeIntervalSince1970: date / 1_000) }

}

struct RelayCall: Codable, Identifiable, Hashable {
    static let historyLimit = 500

    enum Disposition: String, Codable, Hashable { case rejected, blocked }
    enum State: String, Codable, Hashable {
        case ringing, dialing, active, held, ended

        var label: String {
            switch self {
            case .ringing: "Incoming"
            case .dialing: "Dialing"
            case .active: "In progress"
            case .held: "On hold"
            case .ended: "Ended"
            }
        }
    }

    let id: String
    let address: String
    let date: Double
    let state: State
    let simulated: Bool?
    let test_audio_confirmation: Bool?
    var missed: Bool? = nil
    var call_control: Bool? = nil
    var direction: String? = nil
    var duration: Int? = nil
    var disposition: Disposition? = nil

    var managed: Bool? = nil
    var owner: String? = nil
    var hold: Bool? = nil
    var take: Bool? = nil

    var owned: Bool { owner == "receiver" }

    var historyLabel: String {
        switch disposition {
        case .rejected: return "Declined"
        case .blocked: return "Blocked"
        case nil: break
        }
        if missed == true { return "Missed" }
        if direction == "in" { return "Incoming" }
        if direction == "out" { return "Outgoing" }
        return "Call"
    }

    var timestamp: Date { Date(timeIntervalSince1970: date / 1_000) }

    var ended: RelayCall {
        RelayCall(id: id, address: address, date: date, state: .ended, simulated: simulated,
                  test_audio_confirmation: test_audio_confirmation, missed: missed, direction: direction, duration: duration,
                  disposition: disposition)
    }
}

struct RelayContact: Codable, Identifiable, Hashable, Sendable {
    let id: String
    let name: String
    let numbers: [String]
    var contactKey: String? = nil
    var revision: String? = nil
    var simulated: Bool? = nil

    var favoriteKey: String { contactKey ?? id }
}

struct DeletedCallMatch: Codable {
    let date: Double
    let addressDigest: Data
    let direction: String

    init?(_ call: RelayCall) {
        guard let direction = call.direction, !call.address.isEmpty else { return nil }
        date = call.date
        addressDigest = Self.digest(call.address)
        self.direction = direction
    }

    func matches(_ call: RelayCall) -> Bool {
        call.direction == direction && abs(call.date - date) <= 1_000 &&
            Self.digest(call.address) == addressDigest
    }

    private static func digest(_ address: String) -> Data {
        Data(SHA256.hash(data: Data((smsDestination(address) ?? address).utf8)))
    }
}

struct RelayData: Codable {
    var messages: [RelaySMS] = []
    var calls: [RelayCall] = []
    var importedCalls: [RelayCall]? = nil
    var callHistoryVersion: String? = nil
    var contacts: [RelayContact] = []
    var smsCursor: String? = nil
    var smsImportComplete: Bool? = nil
    var contactsVersion: String? = nil
    var smsWorkflow: Bool? = nil
    var smsLocal: SMSLocal? = nil
    var favoriteContacts: Set<String>? = nil
    var callsViewedAt: Date? = nil
    private(set) var deletedCallIDs: Set<String>? = nil
    private(set) var deletedCallsAwaitingHistory: [DeletedCallMatch]? = nil
    private(set) var deletedContactKeys: Set<String>? = nil

    func unread(_ sms: RelaySMS) -> Bool { (smsLocal ?? SMSLocal()).unread(sms) }

    var unreadIncomingMessageCount: Int {
        messages.filter { $0.direction == "in" && unread($0) }.count
    }

    @discardableResult
    mutating func receiveSMS(_ message: RelaySMS) -> Bool {
        guard smsLocal?.deleted.contains(message.id) != true,
              !messages.contains(where: { $0.id == message.id }) else { return false }
        let index = messages.firstIndex { $0.date < message.date } ?? messages.endIndex
        messages.insert(message, at: index)
        if message.direction == "in", message.read == false {
            var local = smsLocal ?? SMSLocal()
            if local.overrides[message.id] == nil { local.overrides[message.id] = false }
            smsLocal = local
        }
        return true
    }

    mutating func mergeSMS(_ incoming: [RelaySMS], cursor: String?, more: Bool) {
        if !incoming.isEmpty {
            var byID: [String: RelaySMS] = [:]
            for message in messages { byID[message.id] = message }
            for message in incoming where smsLocal?.deleted.contains(message.id) != true {
                if message.row != nil || byID[message.id]?.row == nil { byID[message.id] = message }
            }
            messages = byID.values.sorted { $0.date == $1.date ? $0.id < $1.id : $0.date > $1.date }
        }
        if let cursor {
            smsCursor = cursor
            if !more { smsImportComplete = true }
        }
    }

    mutating func clearSMS() {
        messages = []
        smsCursor = nil
        smsImportComplete = nil
        smsWorkflow = nil
        smsLocal = nil
    }

    var recentCalls: [RelayCall] {
        let duplicates = Set(importedCallMatches.values)
        return (calls.filter { !duplicates.contains($0.id) } + (importedCalls ?? [])).sorted { $0.date > $1.date }
    }

    private var importedCallMatches: [String: String] {
        var remaining = calls.filter { $0.state == .ended && !$0.address.isEmpty }
        var matches: [String: String] = [:]
        for imported in importedCalls ?? [] where !imported.address.isEmpty {
            let number = smsDestination(imported.address) ?? imported.address
            if let index = remaining.indices.filter({ index in
                let live = remaining[index]
                return (smsDestination(live.address) ?? live.address) == number &&
                    (live.direction == nil || live.direction == imported.direction) && abs(live.date - imported.date) <= 15_000
            }).min(by: { abs(remaining[$0].date - imported.date) < abs(remaining[$1].date - imported.date) }) {
                matches[imported.id] = remaining.remove(at: index).id
            }
        }
        return matches
    }

    var missedCalls: [RelayCall] {
        recentCalls.filter { $0.state == .ended && $0.missed == true }
    }

    var newIncomingCalls: [RelayCall] {
        guard let callsViewedAt else { return [] }
        return recentCalls.filter { call in
            call.state == .ended && call.simulated != true &&
            (call.direction == "in" || (call.direction == nil && call.missed == true)) &&
            call.timestamp > callsViewedAt
        }
    }

    mutating func replaceImportedCalls(_ history: [RelayCall]) {
        var seen = deletedCallIDs ?? []
        var rows = history.filter { seen.insert($0.id).inserted }
        var pending: [DeletedCallMatch] = []
        let live = calls.compactMap(DeletedCallMatch.init)
        for deletion in deletedCallsAwaitingHistory ?? [] {
            let candidates = rows.indices.filter { deletion.matches(rows[$0]) }
            if candidates.count == 1, let index = candidates.first, !live.contains(where: { $0.matches(rows[index]) }) {
                deletedCallIDs = (deletedCallIDs ?? []).union([rows.remove(at: index).id])
            } else {
                pending.append(deletion)
            }
        }
        deletedCallsAwaitingHistory = pending.isEmpty ? nil : pending
        importedCalls = rows
    }

    mutating func deleteCalls(_ ids: Set<String>) -> Bool {
        let matches = importedCallMatches
        var finished = Set(recentCalls.filter { ids.contains($0.id) && $0.state == .ended }.map(\.id))
        guard !finished.isEmpty else { return false }
        let alreadyImported = Set(matches.values)
        let awaitingHistory = calls.filter { finished.contains($0.id) && !alreadyImported.contains($0.id) }
            .compactMap(DeletedCallMatch.init)
        if !awaitingHistory.isEmpty {
            deletedCallsAwaitingHistory = Array(((deletedCallsAwaitingHistory ?? []) + awaitingHistory).suffix(100))
        }
        finished.formUnion(finished.compactMap { matches[$0] })
        deletedCallIDs = (deletedCallIDs ?? []).union(finished)
        calls.removeAll { finished.contains($0.id) }
        importedCalls?.removeAll { finished.contains($0.id) }
        return true
    }

    mutating func deleteContact(_ key: String) -> Bool {
        guard contacts.contains(where: { $0.favoriteKey == key }) else { return false }
        deletedContactKeys = (deletedContactKeys ?? []).union([key])
        contacts.removeAll { $0.favoriteKey == key }
        favoriteContacts?.remove(key)
        return true
    }

    mutating func update(_ incoming: RelayCall) {
        guard deletedCallIDs?.contains(incoming.id) != true else { return }
        var call = incoming
        let previous = calls.first { $0.id == call.id }
        if call.direction == nil {
            call.direction = previous?.direction
            if call.direction == nil, call.state == .ringing { call.direction = "in" }
            if call.direction == nil, call.state == .dialing { call.direction = "out" }
        }
        switch call.state {
        case .ended:
            call.missed = previous?.missed == true || (previous?.state == .ringing && previous?.missed != false)
        case .ringing:
            call.missed = previous?.missed == false || previous?.state == .active || previous?.state == .dialing ? false : nil
        case .active, .dialing, .held:
            call.missed = nil
        }
        calls.removeAll { $0.id == call.id }
        calls.insert(call, at: 0)
        if calls.count > 100 { calls.removeLast() }
    }

    mutating func declineRingingCall(_ id: String) -> Bool {
        guard let index = calls.firstIndex(where: { $0.id == id && $0.state == .ringing }) else { return false }
        calls[index].missed = false
        return true
    }

    mutating func replaceContacts(_ contacts: [RelayContact]) {
        var legacyFavorites: [String: RelayContact] = [:]
        if let favoriteContacts, !favoriteContacts.isEmpty {
            for contact in self.contacts where contact.contactKey == nil && favoriteContacts.contains(contact.id) {
                legacyFavorites[contact.id] = contact
            }
        }
        var byID: [String: RelayContact] = [:]
        for contact in contacts where deletedContactKeys?.contains(contact.favoriteKey) != true {
            byID[contact.id] = contact
        }
        self.contacts = byID.values.sorted {
            $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        if let favoriteContacts {
            var retained = favoriteContacts.intersection(self.contacts.map(\.favoriteKey))
            for contact in self.contacts {
                if let previous = legacyFavorites[contact.id], previous.name == contact.name,
                   Set(previous.numbers) == Set(contact.numbers) {
                    retained.insert(contact.favoriteKey)
                }
            }
            self.favoriteContacts = retained
        }
    }

    @discardableResult
    mutating func endCalls(matching id: String? = nil, except currentID: String? = nil) -> Bool {
        var changed = false
        for index in calls.indices where calls[index].state != .ended && calls[index].id != currentID {
            guard id == nil || calls[index].id == id else { continue }
            calls[index] = calls[index].ended
            changed = true
        }
        return changed
    }

    func retaining(_ source: RelayData) -> RelayData {
        var retained = RelayData(calls: Set(calls + source.recentCalls.map(\.ended)).sorted { $0.date > $1.date },
                                 contacts: Set(contacts + source.contacts).sorted {
                                     $0.name.localizedStandardCompare($1.name) == .orderedAscending
                                 })
        retained.messages = messages
        retained.mergeSMS(source.messages, cursor: nil, more: false)
        return retained
    }
}

struct PairingRecord: Codable {
    let secret: Data
    /// Key Android switches to after it accepts `rekey`. Kept until a handshake proves which one Android uses.
    let next: Data?
    let cacheKey: Data
    let peripheralID: UUID
}

enum LocalVault {
    enum Failure: Error { case keychain(OSStatus), corrupt, protectedDataUnavailable }

    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "app.xcall.relay.pairing",
        kSecAttrAccount as String: "android"
    ]

    private static var archiveQuery: [String: Any] {
        query.merging([kSecAttrAccount as String: "archive"]) { _, new in new }
    }

    static func loadPairing(canInitialize: Bool) throws -> PairingRecord? {
        let marker = try directory().appendingPathComponent("installed")
        do {
            _ = try Data(contentsOf: marker)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            guard canInitialize else { throw Failure.protectedDataUnavailable }
            try removePairing()
            try removeArchive()
            try Data().write(to: marker, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return nil
        }
        guard let raw = try loadItem(query) else { return nil }
        let record = try JSONDecoder().decode(PairingRecord.self, from: raw)
        guard record.secret.count == 32, record.cacheKey.count == 32, record.next.map({ $0.count == 32 }) ?? true
        else { throw Failure.corrupt }
        return record
    }

    private static func loadItem(_ query: [String: Any]) throws -> Data? {
        var lookup = query
        lookup[kSecReturnData as String] = true
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw Failure.keychain(status) }
        guard let raw = item as? Data else { throw Failure.corrupt }
        return raw
    }

    static func savePairing(_ record: PairingRecord) throws {
        try saveItem(JSONEncoder().encode(record), query: query)
    }

    private static func saveItem(_ value: Data, query: [String: Any]) throws {
        let updates: [String: Any] = [kSecValueData as String: value]
        var status = SecItemUpdate(query as CFDictionary, updates as CFDictionary)
        if status == errSecItemNotFound {
            var attributes = query
            attributes[kSecValueData as String] = value
            attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(attributes as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw Failure.keychain(status) }
    }

    static func removePairing() throws {
        try removeItem(query, file: dataFile())
    }

    static func removeArchive() throws {
        try removeItem(archiveQuery, file: archiveFile())
    }

    private static func removeItem(_ query: [String: Any], file: URL) throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw Failure.keychain(status)
        }
        if FileManager.default.fileExists(atPath: file.path) { try? FileManager.default.removeItem(at: file) }
    }

    static func loadData(using key: Data) throws -> RelayData {
        try loadData(using: key, at: dataFile())
    }

    static func loadArchive() throws -> RelayData? {
        guard let key = try loadItem(archiveQuery) else { return nil }
        return try loadData(using: key, at: archiveFile())
    }

    static func retain(_ data: RelayData) throws -> RelayData {
        let archived = try (loadArchive() ?? RelayData()).retaining(data)
        let key: Data
        if let existing = try loadItem(archiveQuery) {
            key = existing
        } else {
            key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            try saveItem(key, query: archiveQuery)
        }
        try saveData(archived, using: key, at: archiveFile())
        return archived
    }

    private static func loadData(using key: Data, at path: URL) throws -> RelayData {
        guard key.count == 32 else { throw Failure.corrupt }
        let encrypted: Data
        do {
            encrypted = try Data(contentsOf: path)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return RelayData()
        }
        let box = try AES.GCM.SealedBox(combined: encrypted)
        let plain = try AES.GCM.open(box, using: SymmetricKey(data: key))
        return try JSONDecoder().decode(RelayData.self, from: plain)
    }

    static func saveData(_ data: RelayData, using key: Data) throws {
        try saveData(data, using: key, at: dataFile())
    }

    private static func saveData(_ data: RelayData, using key: Data, at path: URL) throws {
        let plain = try JSONEncoder().encode(data)
        guard let encrypted = try AES.GCM.seal(plain, using: SymmetricKey(data: key)).combined else { throw Failure.corrupt }
        try encrypted.write(to: path, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private static func dataFile() throws -> URL {
        try directory().appendingPathComponent("relay.v1")
    }

    private static func archiveFile() throws -> URL {
        try directory().appendingPathComponent("archive.v1")
    }

    private static func directory() throws -> URL {
        let files = FileManager.default
        var directory = try files.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                      appropriateFor: nil, create: true)
            .appendingPathComponent("Xcall", isDirectory: true)
        try files.createDirectory(at: directory, withIntermediateDirectories: true)
        var attributes = URLResourceValues()
        attributes.isExcludedFromBackup = true
        try directory.setResourceValues(attributes)
        return directory
    }

}

