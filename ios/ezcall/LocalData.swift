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
    var confirmedSend: Bool? = nil
    var alerted: Bool? = nil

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
    static let keptIDPrefix = "local-kept:"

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
    private(set) var keptCalls: [RelayCall]? = nil
    private(set) var keptContacts: [RelayContact]? = nil
    private(set) var keptMessageIDs: Set<String>? = nil
    private static let deviceContactPrefix = keptIDPrefix + "iphone:"

    var hasDeviceContacts: Bool {
        keptContacts?.contains { $0.id.hasPrefix(Self.deviceContactPrefix) } == true
    }

    mutating func importDeviceContacts(_ contacts: [RelayContact]) {
        var entries = Dictionary(uniqueKeysWithValues: (keptContacts ?? []).map { ($0.id, $0) })
        for contact in contacts where contact.id.hasPrefix("iphone:") {
            let id = Self.keptIDPrefix + contact.id
            entries[id] = RelayContact(id: id, name: contact.name, numbers: contact.numbers)
        }
        keptContacts = Array(entries.values)
    }

    func deviceContactsOnly() -> RelayData {
        let local = (keptContacts ?? []).filter { $0.id.hasPrefix(Self.deviceContactPrefix) }
        return RelayData(favoriteContacts: favoriteContacts?.intersection(local.map(\.favoriteKey)), keptContacts: local)
    }

    func contactsIncludingDeviceSuggestions(_ suggestions: [RelayContact]) -> [RelayContact] {
        let imported = Set((keptContacts ?? []).map(\.id))
        return suggestions.filter { !imported.contains(Self.keptIDPrefix + $0.id) } + visibleContacts
    }

    var visibleContacts: [RelayContact] {
        guard let keptContacts, !keptContacts.isEmpty else { return contacts }
        let active = Set(contacts.map(Self.keptContactID))
        return contacts + keptContacts.filter { !active.contains($0.id) }
    }

    private static func keptID(_ fields: [String]) -> String {
        let bytes = Data(fields.map { "\($0.utf8.count):\($0)" }.joined().utf8)
        return keptIDPrefix + Data(SHA256.hash(data: bytes)).base64EncodedString()
    }

    private static func keptCallID(_ call: RelayCall) -> String {
        if call.id.hasPrefix(keptIDPrefix) { return call.id }
        return keptID([call.id, call.address, String(call.date)])
    }

    private static func keptContactID(_ contact: RelayContact) -> String {
        if contact.id.hasPrefix(keptIDPrefix) { return contact.id }
        return keptID([contact.favoriteKey, contact.name] + Set(contact.numbers).sorted())
    }

    func isFavorite(_ contact: RelayContact) -> Bool {
        guard let favoriteContacts else { return false }
        return favoriteContacts.contains(contact.favoriteKey) ||
            (keptContacts?.isEmpty == false && favoriteContacts.contains(Self.keptContactID(contact)))
    }

    mutating func toggleFavorite(_ contact: RelayContact) {
        var favorites = favoriteContacts ?? []
        let keptID = Self.keptContactID(contact)
        if isFavorite(contact) {
            favorites.subtract([contact.favoriteKey, keptID])
        } else {
            favorites.insert(contact.favoriteKey)
            if keptContacts?.contains(where: { $0.id == keptID }) == true { favorites.insert(keptID) }
        }
        favoriteContacts = favorites
    }

    var hasSenderSMS: Bool {
        smsCursor != nil || (smsLocal != nil && keptMessageIDs?.isEmpty != false) ||
            messages.contains { keptMessageIDs?.contains($0.id) != true }
    }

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

    mutating func recordSMSAlert(_ id: String) -> RelaySMS? {
        guard let index = messages.firstIndex(where: { $0.id == id }),
              messages[index].direction == "in", messages[index].alerted != true,
              messages[index].read != true, keptMessageIDs?.contains(id) != true,
              smsLocal?.deleted.contains(id) != true, unread(messages[index]) else { return nil }
        messages[index].alerted = true
        return messages[index]
    }

    @discardableResult
    mutating func reconcileSentSMS() -> Bool {
        let copies = messages.reversed().filter {
            $0.direction == "out" && $0.id.hasPrefix("sent:") && keptMessageIDs?.contains($0.id) != true
        }
        guard !copies.isEmpty else { return false }
        var replaced = Set<String>()
        for copy in copies {
            let address = smsDestination(copy.address) ?? copy.address
            // shortcut: match receipts without a provider ID by time and content until Android supplies an exact ID.
            guard let index = messages.indices.filter({ index in
                let provider = messages[index]
                return provider.direction == "out" && (provider.row != nil || provider.read != nil) &&
                    provider.confirmedSend != true &&
                    keptMessageIDs?.contains(provider.id) != true &&
                    (-2_000...30_000).contains(provider.date - copy.date) && provider.body == copy.body &&
                    (smsDestination(provider.address) ?? provider.address) == address
            }).min(by: { abs(messages[$0].date - copy.date) < abs(messages[$1].date - copy.date) }) else { continue }
            messages[index].confirmedSend = true
            if let read = smsLocal?.overrides.removeValue(forKey: copy.id) {
                let id = messages[index].id
                if smsLocal?.overrides[id] == nil { smsLocal?.overrides[id] = read }
            }
            replaced.insert(copy.id)
        }
        messages.removeAll { replaced.contains($0.id) }
        return !replaced.isEmpty
    }

    mutating func mergeSMS(_ incoming: [RelaySMS], cursor: String?, more: Bool) {
        if !incoming.isEmpty {
            var byID: [String: RelaySMS] = [:]
            for message in messages { byID[message.id] = message }
            for var message in incoming where smsLocal?.deleted.contains(message.id) != true &&
                keptMessageIDs?.contains(message.id) != true {
                let previous = byID[message.id]
                if message.row != nil || previous?.row == nil {
                    message.confirmedSend = previous?.confirmedSend
                    message.alerted = previous?.alerted
                    byID[message.id] = message
                }
            }
            messages = byID.values.sorted { $0.date == $1.date ? $0.id < $1.id : $0.date > $1.date }
            reconcileSentSMS()
        }
        if let cursor {
            smsCursor = cursor
            if !more { smsImportComplete = true }
        }
    }

    mutating func clearSMS() {
        let kept = keptMessageIDs ?? []
        messages.removeAll { !kept.contains($0.id) }
        smsCursor = nil
        smsImportComplete = nil
        smsWorkflow = nil
        if !kept.isEmpty, var local = smsLocal {
            let addresses = Set(messages.map(\.address))
            local.overrides = local.overrides.filter { kept.contains($0.key) }
            local.pending = []
            local.deleted.formIntersection(kept)
            local.muted.formIntersection(addresses)
            local.blocked.formIntersection(addresses)
            local.pinned?.formIntersection(addresses)
            local.mirrorRead = false
            smsLocal = local
        } else {
            smsLocal = nil
        }
    }

    var senderRecentCalls: [RelayCall] {
        let duplicates = Set(importedCallMatches.values)
        return (calls.filter { !duplicates.contains($0.id) } + (importedCalls ?? [])).sorted { $0.date > $1.date }
    }

    var recentCalls: [RelayCall] {
        let active = senderRecentCalls
        guard let keptCalls, !keptCalls.isEmpty else { return active }
        let keptIDs = Set(keptCalls.map(\.id))
        return (keptCalls + active.filter { !keptIDs.contains(Self.keptCallID($0)) })
            .sorted { $0.date > $1.date }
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
        keptCalls?.removeAll { finished.contains($0.id) }
        for call in calls + (importedCalls ?? []) where finished.contains(Self.keptCallID(call)) {
            finished.insert(call.id)
        }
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
        guard let contact = visibleContacts.first(where: { $0.favoriteKey == key }) else { return false }
        let keptID = Self.keptContactID(contact)
        deletedContactKeys = (deletedContactKeys ?? []).union([key])
        contacts.removeAll { $0.favoriteKey == key }
        keptContacts?.removeAll { $0.id == keptID }
        favoriteContacts?.subtract([key, keptID])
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
            let keys = self.contacts.map(\.favoriteKey) + (keptContacts ?? []).map(\.favoriteKey)
            var retained = favoriteContacts.intersection(keys)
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

    mutating func keepHistory(from source: RelayData) {
        var callsByID = Dictionary((keptCalls ?? []).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        for call in source.recentCalls {
            let id = Self.keptCallID(call)
            callsByID[id] = RelayCall(id: id, address: call.address, date: call.date, state: .ended,
                                      simulated: call.simulated, test_audio_confirmation: call.test_audio_confirmation,
                                      missed: call.missed, direction: call.direction, duration: call.duration,
                                      disposition: call.disposition)
        }
        keptCalls = Array(callsByID.values)

        var contactsByID = Dictionary((keptContacts ?? []).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var favorites = favoriteContacts ?? []
        for contact in source.visibleContacts {
            let id = Self.keptContactID(contact)
            contactsByID[id] = RelayContact(id: id, name: contact.name, numbers: contact.numbers, simulated: contact.simulated)
            if source.isFavorite(contact) { favorites.insert(id) }
        }
        keptContacts = Array(contactsByID.values)
        favoriteContacts = favorites

        mergeSMS(source.messages, cursor: nil, more: false)
        let kept = (keptMessageIDs ?? []).union(source.messages.map(\.id))
        keptMessageIDs = kept
        for index in messages.indices where kept.contains(messages[index].id) { messages[index].row = nil }
    }

    func keepingHistory() -> RelayData {
        var next = self
        next.keepHistory(from: self)
        return next.withoutSenderData()
    }

    func withoutSenderData() -> RelayData {
        var next = self
        next.clearSMS()
        next.calls = []
        next.importedCalls = nil
        next.callHistoryVersion = nil
        next.replaceContacts([])
        next.contactsVersion = nil
        next.deletedCallIDs = nil
        next.deletedCallsAwaitingHistory = nil
        next.deletedContactKeys = nil
        return next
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

    private static var inboxQuery: [String: Any] {
        query.merging([kSecAttrAccount as String: "inbox"]) { _, new in new }
    }

    private static var smsRequestQuery: [String: Any] {
        query.merging([kSecAttrAccount as String: "pending-sms"]) { _, new in new }
    }

    static func loadPairing(canInitialize: Bool) throws -> PairingRecord? {
        let marker = try directory().appendingPathComponent("installed")
        do {
            _ = try Data(contentsOf: marker)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            guard canInitialize else { throw Failure.protectedDataUnavailable }
            try removeInboxKey()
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

    static func removePairing(keepingInbox: Bool = false) throws {
        try removeItem(query, file: keepingInbox ? nil : dataFile())
        clearPendingSMS()
    }

    static func inboxKey() throws -> Data? {
        guard let key = try loadItem(inboxQuery) else { return nil }
        guard key.count == 32 else { throw Failure.corrupt }
        return key
    }

    static func keepInboxKey(_ key: Data) throws {
        try saveItem(key, query: inboxQuery)
    }

    static func removeInboxKey() throws {
        try removeItem(inboxQuery)
    }

    static func savePendingSMS(_ id: String, using cacheKey: Data) throws {
        guard let data = try AES.GCM.seal(Data(id.utf8), using: SymmetricKey(data: cacheKey)).combined
        else { throw Failure.corrupt }
        try saveItem(data, query: smsRequestQuery)
    }

    static func pendingSMS(using cacheKey: Data) -> String? {
        guard let data = try? loadItem(smsRequestQuery),
              let box = try? AES.GCM.SealedBox(combined: data),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: cacheKey)),
              let id = String(data: plain, encoding: .utf8), UUID(uuidString: id) != nil else { return nil }
        return id
    }

    static func clearPendingSMS() {
        _ = SecItemDelete(smsRequestQuery as CFDictionary)
    }

    static func removeArchive() throws {
        try removeItem(archiveQuery, file: archiveFile())
    }

    private static func removeItem(_ query: [String: Any], file: URL? = nil) throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw Failure.keychain(status)
        }
        if let file, FileManager.default.fileExists(atPath: file.path) { try? FileManager.default.removeItem(at: file) }
    }

    static func loadData(using key: Data) throws -> RelayData {
        try loadData(using: key, at: dataFile())
    }

    static func loadArchive() throws -> RelayData? {
        guard let key = try loadItem(archiveQuery) else { return nil }
        return try loadData(using: key, at: archiveFile())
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

