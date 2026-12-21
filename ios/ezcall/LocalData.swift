import CryptoKit
import Darwin
import Foundation
import Security

struct RelaySMS: Codable, Identifiable, Hashable, Sendable {
    let id: String
    let address: String
    let body: String
    let date: Double
    let direction: String
    var row: Int64? = nil
    var read: Bool? = nil
    var confirmedSend: Bool? = nil
    var alerted: Bool? = nil
    var reactionTargetID: String? = nil

    var timestamp: Date { Date(timeIntervalSince1970: date / 1_000) }

}

/// A read-only inbox snapshot. The message array shares storage with RelayData.
struct SMSInbox: Sendable {
    struct Thread: Identifiable, Sendable {
        let id: String
        var latest: RelaySMS
        var unread: Bool
        let pinned: Bool
        let muted: Bool
        let blocked: Bool
    }

    let id = UUID()
    let threads: [Thread]
    private let messages: [RelaySMS]
    private let country: String?

    init?(messages: [RelaySMS], settings: SMSLocal?) {
        self.messages = messages
        country = settings?.senderCountry
        var local = settings ?? SMSLocal()
        local.normalizeThreadSettings()
        var grouped: [String: Thread] = [:]
        let ids = Set(messages.map(\.id))
        for sms in messages {
            guard !Task.isCancelled else { return nil }
            if let target = sms.reactionTargetID, ids.contains(target) { continue }
            let key = smsThreadKey(sms.address, country: country)
            if var thread = grouped[key] {
                if sms.date > thread.latest.date { thread.latest = sms }
                thread.unread = thread.unread || local.unread(sms)
                grouped[key] = thread
            } else {
                grouped[key] = Thread(id: key, latest: sms, unread: local.unread(sms),
                                      pinned: local.pinned?.contains(key) == true,
                                      muted: local.muted.contains(key), blocked: local.blocked.contains(key))
            }
        }
        threads = grouped.values.sorted { left, right in
            if left.pinned != right.pinned { return left.pinned }
            if left.latest.date == right.latest.date { return left.id < right.id }
            return left.latest.date > right.latest.date
        }
    }

    func matching(_ query: String, name: (String) -> String) -> Set<String> {
        var matches: Set<String> = []
        let queryKey = smsThreadKey(query, country: country)
        for thread in threads {
            guard !Task.isCancelled else { return [] }
            if thread.id == queryKey || thread.id.localizedCaseInsensitiveContains(query) ||
                name(thread.latest.address).localizedCaseInsensitiveContains(query) {
                matches.insert(thread.id)
            }
        }
        for sms in messages {
            guard !Task.isCancelled else { return [] }
            if sms.body.localizedCaseInsensitiveContains(query) { matches.insert(smsThreadKey(sms.address, country: country)) }
        }
        return matches
    }
}

/// An immutable grouping of messages by conversation key, built once per message revision.
/// Lookups return a thread's messages without scanning the whole inbox; memory is bounded by one
/// copy of the message array reference and one index array per message.
struct SMSThreadIndex: Sendable {
    struct Thread: Sendable {
        let key: String
        let indices: [Int]
        let latest: RelaySMS
        let unreadCount: Int
    }

    private let messages: [RelaySMS]
    let threads: [String: Thread]

    init(messages: [RelaySMS], settings: SMSLocal?) {
        self.messages = messages
        var local = settings ?? SMSLocal()
        local.normalizeThreadSettings()
        let country = settings?.senderCountry
        let ids = Set(messages.map(\.id))
        var keys: [String: String] = [:]
        var grouped: [String: [Int]] = [:]
        var latest: [String: RelaySMS] = [:]
        var unread: [String: Int] = [:]
        for (index, sms) in messages.enumerated() {
            let key: String
            if let cached = keys[sms.address] {
                key = cached
            } else {
                key = smsThreadKey(sms.address, country: country)
                keys[sms.address] = key
            }
            grouped[key, default: []].append(index)
            if let target = sms.reactionTargetID, ids.contains(target) { continue }
            if let current = latest[key] {
                if sms.date > current.date { latest[key] = sms }
            } else {
                latest[key] = sms
            }
            if local.unread(sms) { unread[key, default: 0] += 1 }
        }
        var threads: [String: Thread] = [:]
        for (key, indices) in grouped {
            let sorted = indices.sorted { left, right in
                let first = messages[left]
                let second = messages[right]
                return first.date == second.date ? first.id < second.id : first.date < second.date
            }
            guard let last = sorted.last else { continue }
            threads[key] = Thread(key: key, indices: sorted, latest: latest[key] ?? messages[last],
                                  unreadCount: unread[key, default: 0])
        }
        self.threads = threads
    }

    func indices(forKey key: String) -> [Int] {
        threads[key]?.indices ?? []
    }

    func messages(forKey key: String) -> [RelaySMS] {
        guard let indices = threads[key]?.indices else { return [] }
        return indices.map { messages[$0] }
    }

    func unreadCount(forKey key: String) -> Int {
        threads[key]?.unreadCount ?? 0
    }
}

/// Reuse one immutable conversation across draft edits, keyboard events and unrelated relay updates.
struct SMSConversation: Sendable {
    struct Row: Identifiable, Sendable {
        let id: String
        let body: String
        let date: Date
        let received: Bool
        var pending = false
        var separator = false
        var reactions: [SMSReaction] = []
    }

    let ids: Set<String>
    let rows: [Row]
    let showsPending: Bool

    init(data: RelayData, key: String, messageID: String?, outgoing: RelaySMS?, canStore: Bool) {
        var keys: [String: String] = [:]
        let thread = data.messages.filter { sms in
            if let cached = keys[sms.address] { return cached == key }
            let normalized = data.threadKey(sms.address)
            keys[sms.address] = normalized
            return normalized == key
        }
        let candidate = outgoing.flatMap { data.threadKey($0.address) == key ? $0 : nil }
        self.init(thread: thread, key: key, messageID: messageID, candidate: candidate, canStore: canStore)
    }

    init(thread: [RelaySMS], key: String, messageID: String?, candidate: RelaySMS?, canStore: Bool) {
        ids = Set(thread.map(\.id))
        let pending = candidate.flatMap { sms -> RelaySMS? in
            guard sms.reactionTargetID == nil else { return nil }
            if !canStore && thread.contains(where: {
                $0.direction == "out" && $0.body == sms.body && $0.timestamp > sms.timestamp.addingTimeInterval(-300)
            }) { return nil }
            return sms
        }
        showsPending = pending != nil
        let messages = thread.filter { sms in
            guard let outgoing = candidate, outgoing.reactionTargetID != nil else { return true }
            return sms.reactionTargetID != nil || sms.direction != "out" || sms.body != outgoing.body ||
                !(-2...120).contains(sms.timestamp.timeIntervalSince(outgoing.timestamp))
        }.sorted { $0.date == $1.date ? $0.id < $1.id : $0.date < $1.date }
        var rows: [Row] = []
        let targets = SMSReaction.targets(in: messages, showing: messageID)
        var reactions: [String: [String: SMSReaction]] = [:]
        for sms in messages {
            if let target = targets[sms.id], let (reaction, _) = SMSReaction.parse(sms.body) {
                reactions[target, default: [:]][sms.direction] = reaction
            } else {
                rows.append(Row(id: sms.id, body: sms.body, date: sms.timestamp, received: sms.direction == "in"))
            }
        }
        for index in rows.indices {
            if let group = reactions[rows[index].id] {
                rows[index].reactions = ["in", "out"].compactMap { group[$0] }
            }
        }
        if let pending {
            rows.append(Row(id: "pending-" + pending.id, body: pending.body, date: pending.timestamp,
                            received: false, pending: true))
        }
        for index in rows.indices {
            rows[index].separator = index == 0 || rows[index].date.timeIntervalSince(rows[index - 1].date) > 3_600
        }
        self.rows = rows
    }
}

struct RelayCall: Codable, Identifiable, Hashable, Sendable {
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
                  missed: missed, direction: direction, duration: duration,
                  disposition: disposition)
    }
}

struct RelayContact: Codable, Identifiable, Hashable, Sendable {
    let id: String
    let name: String
    let numbers: [String]
    var contactKey: String? = nil
    var revision: String? = nil
    var photo: String? = nil
    var simulated: Bool? = nil

    var favoriteKey: String { contactKey ?? id }
}

struct ContactImportSelection {
    private(set) var candidates: [RelayContact] = []
    private(set) var ids: Set<String> = []
    var selected: [RelayContact] { candidates.filter { ids.contains($0.id) } }
    var allSelected: Bool { !candidates.isEmpty && ids.count == candidates.count }

    mutating func add(_ contacts: [RelayContact], select: Bool) {
        var existing = Set(candidates.map(\.id))
        for contact in contacts {
            if existing.insert(contact.id).inserted { candidates.append(contact) }
            if select { ids.insert(contact.id) }
        }
    }

    mutating func select(_ id: String, _ selected: Bool) {
        guard candidates.contains(where: { $0.id == id }) else { return }
        if selected { ids.insert(id) } else { ids.remove(id) }
    }

    mutating func toggleAll() {
        ids = allSelected ? [] : Set(candidates.map(\.id))
    }
}

struct DeletedCallMatch: Codable, Sendable {
    static let historyTolerance = 15_000.0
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
        call.direction == direction && abs(call.date - date) <= Self.historyTolerance &&
            Self.digest(call.address) == addressDigest
    }

    private static func digest(_ address: String) -> Data {
        Data(SHA256.hash(data: Data((smsDestination(address) ?? address).utf8)))
    }
}

/// A revision-scoped index of visible contacts, normalized number lookups, favorites and sections.
struct ContactDirectory: Sendable {
    struct Label: Sendable, Equatable {
        let name: String
        let photo: String?
    }

    struct Section: Sendable, Identifiable {
        let id: String
        let contacts: [RelayContact]
    }

    private struct CrossMatch: Sendable {
        let order: Int
        let contact: RelayContact
    }

    let contacts: [RelayContact]
    let favorites: [RelayContact]
    let sections: [Section]
    let favoriteKeys: Set<String>
    let byID: [String: RelayContact]
    let byFavoriteKey: [String: RelayContact]
    let namedByNumber: [String: Label]
    let namedAcrossFormats: [String: Label]
    let contactByNumber: [String: RelayContact]
    private let crossMatches: [String: CrossMatch]
    let importedIDs: Set<String>

    init(contacts: [RelayContact], keptContacts: [RelayContact]?, favoriteContacts: Set<String>?,
         country: String?) {
        var visible = contacts
        if let keptContacts, !keptContacts.isEmpty {
            let active = Set(contacts.map(RelayData.keptContactID))
            visible += keptContacts.filter { !active.contains($0.id) }
        }

        let favoriteSet = favoriteContacts ?? []
        let hasKept = !(keptContacts ?? []).isEmpty
        var favoriteKeys = Set<String>()
        var favorites: [RelayContact] = []
        if !favoriteSet.isEmpty {
            for contact in visible {
                if favoriteSet.contains(contact.favoriteKey) ||
                    (hasKept && favoriteSet.contains(RelayData.keptContactID(contact))) {
                    favoriteKeys.insert(contact.favoriteKey)
                    favorites.append(contact)
                }
            }
        }

        var groups: [String: [RelayContact]] = [:]
        for contact in visible where !favoriteKeys.contains(contact.favoriteKey) {
            let trimmed = contact.name.trimmingCharacters(in: .whitespacesAndNewlines)
            let initial: String
            if let first = trimmed.folding(options: .diacriticInsensitive, locale: .current).first, first.isLetter {
                initial = String(first).uppercased(with: .current)
            } else {
                initial = "#"
            }
            groups[initial, default: []].append(contact)
        }
        let initials = groups.keys.sorted { left, right in
            if left == "#" { return false }
            if right == "#" { return true }
            return left.localizedStandardCompare(right) == .orderedAscending
        }

        var byID: [String: RelayContact] = [:]
        var byFavoriteKey: [String: RelayContact] = [:]
        for contact in visible {
            if byID[contact.id] == nil { byID[contact.id] = contact }
            if byFavoriteKey[contact.favoriteKey] == nil { byFavoriteKey[contact.favoriteKey] = contact }
        }

        var namedByNumber: [String: Label] = [:]
        var namedAcrossFormats: [String: Label] = [:]
        var contactByNumber: [String: RelayContact] = [:]
        var crossMatches: [String: CrossMatch] = [:]
        for (order, contact) in visible.enumerated() {
            let kept = contact.id.hasPrefix(RelayData.keptIDPrefix)
            if !contact.name.isEmpty {
                let label = Label(name: contact.name, photo: contact.photo)
                for phone in contact.numbers where !phone.isEmpty {
                    let key = DialLink.addressKey(phone, country: country)
                    if !kept || namedByNumber[key] == nil { namedByNumber[key] = label }
                    for cross in DialLink.crossFormKeys(phone).own where !kept || namedAcrossFormats[cross] == nil {
                        namedAcrossFormats[cross] = label
                    }
                }
            }
            for phone in contact.numbers where !phone.isEmpty {
                let key = DialLink.addressKey(phone, country: country)
                if contactByNumber[key] == nil { contactByNumber[key] = contact }
                for cross in DialLink.crossFormKeys(phone).own where crossMatches[cross] == nil {
                    crossMatches[cross] = CrossMatch(order: order, contact: contact)
                }
            }
        }

        self.contacts = visible
        self.favorites = favorites
        self.sections = initials.map { Section(id: $0, contacts: groups[$0] ?? []) }
        self.favoriteKeys = favoriteKeys
        self.byID = byID
        self.byFavoriteKey = byFavoriteKey
        self.namedByNumber = namedByNumber
        self.namedAcrossFormats = namedAcrossFormats
        self.contactByNumber = contactByNumber
        self.crossMatches = crossMatches
        self.importedIDs = Set((keptContacts ?? []).map(\.id))
    }

    func name(for address: String, country: String?) -> String? {
        let key = DialLink.addressKey(address, country: country)
        if let label = namedByNumber[key] { return label.name }
        for other in DialLink.crossFormKeys(address).other {
            if let label = namedAcrossFormats[other] { return label.name }
        }
        return nil
    }

    func photo(for address: String, country: String?) -> String? {
        let key = DialLink.addressKey(address, country: country)
        if let label = namedByNumber[key] { return label.photo }
        for other in DialLink.crossFormKeys(address).other {
            if let label = namedAcrossFormats[other] { return label.photo }
        }
        return nil
    }

    func contact(for address: String, country: String?) -> RelayContact? {
        let key = DialLink.addressKey(address, country: country)
        if let match = contactByNumber[key] { return match }
        var best: CrossMatch?
        for other in DialLink.crossFormKeys(address).other {
            guard let match = crossMatches[other] else { continue }
            if best == nil || match.order < best!.order { best = match }
        }
        return best?.contact
    }
}

struct RelayData: Codable, Sendable {
    static let keptIDPrefix = "local-kept:"

    private struct CacheKey: Equatable, Sendable {
        let instance: UUID
        let first: UInt64
        let second: UInt64
        let third: UInt64
        let tag: String?

        init(_ instance: UUID, _ first: UInt64, _ second: UInt64 = 0, _ third: UInt64 = 0,
             tag: String? = nil) {
            self.instance = instance
            self.first = first
            self.second = second
            self.third = third
            self.tag = tag
        }
    }

    private final class DerivedCache: @unchecked Sendable {
        private let lock = NSLock()
        private var contactKey: CacheKey?
        private var contactValue: ContactDirectory?
        private var unreadKey: CacheKey?
        private var unreadValue = 0
        private var recentCallsKey: CacheKey?
        private var recentCallsValue: [RelayCall] = []
        private var newCallsKey: CacheKey?
        private var newCallsValue: [RelayCall] = []

        func contactDirectory(key: CacheKey, build: () -> ContactDirectory) -> ContactDirectory {
            lock.lock()
            if contactKey == key, let contactValue {
                lock.unlock()
                return contactValue
            }
            lock.unlock()
            let value = build()
            lock.lock()
            contactKey = key
            contactValue = value
            lock.unlock()
            return value
        }

        func unreadCount(key: CacheKey, build: () -> Int) -> Int {
            lock.lock()
            if unreadKey == key {
                let value = unreadValue
                lock.unlock()
                return value
            }
            lock.unlock()
            let value = build()
            lock.lock()
            unreadKey = key
            unreadValue = value
            lock.unlock()
            return value
        }

        func recentCalls(key: CacheKey, build: () -> [RelayCall]) -> [RelayCall] {
            lock.lock()
            if recentCallsKey == key {
                let value = recentCallsValue
                lock.unlock()
                return value
            }
            lock.unlock()
            let value = build()
            lock.lock()
            recentCallsKey = key
            recentCallsValue = value
            lock.unlock()
            return value
        }

        func newIncomingCalls(key: CacheKey, build: () -> [RelayCall]) -> [RelayCall] {
            lock.lock()
            if newCallsKey == key {
                let value = newCallsValue
                lock.unlock()
                return value
            }
            lock.unlock()
            let value = build()
            lock.lock()
            newCallsKey = key
            newCallsValue = value
            lock.unlock()
            return value
        }
    }

    /// Copies of RelayData share `cache` and `instanceID`, so a per-copy counter could give two diverged
    /// copies the same revision number. Draw every revision from one atomic sequence instead.
    private final class RevisionSource: @unchecked Sendable {
        private let lock = NSLock()
        private var last: UInt64 = 0

        func next() -> UInt64 {
            lock.lock()
            defer { lock.unlock() }
            last &+= 1
            return last
        }
    }

    private static let revisions = RevisionSource()

    func threadKey(_ address: String) -> String {
        smsThreadKey(address, country: smsLocal?.senderCountry)
    }

    let instanceID = UUID()
    private let cache = DerivedCache()
    private(set) var messagesRevision: UInt64 = 0
    private(set) var callsRevision: UInt64 = 0
    private(set) var callsViewedRevision: UInt64 = 0
    private(set) var contactsRevision: UInt64 = 0
    private(set) var smsLocalRevision: UInt64 = 0

    var messages: [RelaySMS] = [] { didSet { messagesRevision = Self.revisions.next() } }
    var calls: [RelayCall] = [] { didSet { callsRevision = Self.revisions.next() } }
    var callJournalGeneration: UUID? = nil
    var importedCalls: [RelayCall]? = nil { didSet { callsRevision = Self.revisions.next() } }
    var callHistoryVersion: String? = nil
    var contacts: [RelayContact] = [] { didSet { contactsRevision = Self.revisions.next() } }
    var smsCursor: String? = nil
    var smsImportComplete: Bool? = nil
    var contactsVersion: String? = nil
    var smsWorkflow: Bool? = nil
    var smsLocal: SMSLocal? = nil { didSet { smsLocalRevision = Self.revisions.next() } }
    var favoriteContacts: Set<String>? = nil { didSet { contactsRevision = Self.revisions.next() } }
    var callsViewedAt: Date? = nil { didSet { callsViewedRevision = Self.revisions.next() } }
    private(set) var deletedCallIDs: Set<String>? = nil { didSet { callsRevision = Self.revisions.next() } }
    private(set) var deletedCallsAwaitingHistory: [DeletedCallMatch]? = nil { didSet { callsRevision = Self.revisions.next() } }
    private(set) var deletedContactKeys: Set<String>? = nil { didSet { contactsRevision = Self.revisions.next() } }
    private(set) var keptCalls: [RelayCall]? = nil { didSet { callsRevision = Self.revisions.next() } }
    private(set) var keptContacts: [RelayContact]? = nil { didSet { contactsRevision = Self.revisions.next() } }
    private(set) var keptMessageIDs: Set<String>? = nil
    private static let deviceContactPrefix = keptIDPrefix + "iphone:"

    private enum CodingKeys: String, CodingKey {
        case messages, calls, callJournalGeneration, importedCalls, callHistoryVersion, contacts,
             smsCursor, smsImportComplete, contactsVersion, smsWorkflow, smsLocal, favoriteContacts,
             callsViewedAt, deletedCallIDs, deletedCallsAwaitingHistory, deletedContactKeys,
             keptCalls, keptContacts, keptMessageIDs
    }

    init(messages: [RelaySMS] = [], calls: [RelayCall] = [], callJournalGeneration: UUID? = nil,
         importedCalls: [RelayCall]? = nil, callHistoryVersion: String? = nil,
         contacts: [RelayContact] = [], smsCursor: String? = nil, smsImportComplete: Bool? = nil,
         contactsVersion: String? = nil, smsWorkflow: Bool? = nil, smsLocal: SMSLocal? = nil,
         favoriteContacts: Set<String>? = nil, callsViewedAt: Date? = nil,
         deletedCallIDs: Set<String>? = nil, deletedCallsAwaitingHistory: [DeletedCallMatch]? = nil,
         deletedContactKeys: Set<String>? = nil, keptCalls: [RelayCall]? = nil,
         keptContacts: [RelayContact]? = nil, keptMessageIDs: Set<String>? = nil) {
        self.messages = messages
        self.calls = calls
        self.callJournalGeneration = callJournalGeneration
        self.importedCalls = importedCalls
        self.callHistoryVersion = callHistoryVersion
        self.contacts = contacts
        self.smsCursor = smsCursor
        self.smsImportComplete = smsImportComplete
        self.contactsVersion = contactsVersion
        self.smsWorkflow = smsWorkflow
        self.smsLocal = smsLocal
        self.favoriteContacts = favoriteContacts
        self.callsViewedAt = callsViewedAt
        self.deletedCallIDs = deletedCallIDs
        self.deletedCallsAwaitingHistory = deletedCallsAwaitingHistory
        self.deletedContactKeys = deletedContactKeys
        self.keptCalls = keptCalls
        self.keptContacts = keptContacts
        self.keptMessageIDs = keptMessageIDs
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        messages = try container.decode([RelaySMS].self, forKey: .messages)
        calls = try container.decode([RelayCall].self, forKey: .calls)
        callJournalGeneration = try container.decodeIfPresent(UUID.self, forKey: .callJournalGeneration)
        importedCalls = try container.decodeIfPresent([RelayCall].self, forKey: .importedCalls)
        callHistoryVersion = try container.decodeIfPresent(String.self, forKey: .callHistoryVersion)
        contacts = try container.decode([RelayContact].self, forKey: .contacts)
        smsCursor = try container.decodeIfPresent(String.self, forKey: .smsCursor)
        smsImportComplete = try container.decodeIfPresent(Bool.self, forKey: .smsImportComplete)
        contactsVersion = try container.decodeIfPresent(String.self, forKey: .contactsVersion)
        smsWorkflow = try container.decodeIfPresent(Bool.self, forKey: .smsWorkflow)
        smsLocal = try container.decodeIfPresent(SMSLocal.self, forKey: .smsLocal)
        favoriteContacts = try container.decodeIfPresent(Set<String>.self, forKey: .favoriteContacts)
        callsViewedAt = try container.decodeIfPresent(Date.self, forKey: .callsViewedAt)
        deletedCallIDs = try container.decodeIfPresent(Set<String>.self, forKey: .deletedCallIDs)
        deletedCallsAwaitingHistory = try container.decodeIfPresent([DeletedCallMatch].self, forKey: .deletedCallsAwaitingHistory)
        deletedContactKeys = try container.decodeIfPresent(Set<String>.self, forKey: .deletedContactKeys)
        keptCalls = try container.decodeIfPresent([RelayCall].self, forKey: .keptCalls)
        keptContacts = try container.decodeIfPresent([RelayContact].self, forKey: .keptContacts)
        keptMessageIDs = try container.decodeIfPresent(Set<String>.self, forKey: .keptMessageIDs)
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(messages, forKey: .messages)
        try container.encode(calls, forKey: .calls)
        try container.encodeIfPresent(callJournalGeneration, forKey: .callJournalGeneration)
        try container.encodeIfPresent(importedCalls, forKey: .importedCalls)
        try container.encodeIfPresent(callHistoryVersion, forKey: .callHistoryVersion)
        try container.encode(contacts, forKey: .contacts)
        try container.encodeIfPresent(smsCursor, forKey: .smsCursor)
        try container.encodeIfPresent(smsImportComplete, forKey: .smsImportComplete)
        try container.encodeIfPresent(contactsVersion, forKey: .contactsVersion)
        try container.encodeIfPresent(smsWorkflow, forKey: .smsWorkflow)
        try container.encodeIfPresent(smsLocal, forKey: .smsLocal)
        try container.encodeIfPresent(favoriteContacts, forKey: .favoriteContacts)
        try container.encodeIfPresent(callsViewedAt, forKey: .callsViewedAt)
        try container.encodeIfPresent(deletedCallIDs, forKey: .deletedCallIDs)
        try container.encodeIfPresent(deletedCallsAwaitingHistory, forKey: .deletedCallsAwaitingHistory)
        try container.encodeIfPresent(deletedContactKeys, forKey: .deletedContactKeys)
        try container.encodeIfPresent(keptCalls, forKey: .keptCalls)
        try container.encodeIfPresent(keptContacts, forKey: .keptContacts)
        try container.encodeIfPresent(keptMessageIDs, forKey: .keptMessageIDs)
    }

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
        let directory = contactDirectory
        return suggestions.filter { !directory.importedIDs.contains(Self.keptIDPrefix + $0.id) } + directory.contacts
    }

    var contactDirectory: ContactDirectory {
        let key = CacheKey(instanceID, contactsRevision, tag: smsLocal?.senderCountry)
        return cache.contactDirectory(key: key) {
            ContactDirectory(contacts: contacts, keptContacts: keptContacts, favoriteContacts: favoriteContacts,
                             country: smsLocal?.senderCountry)
        }
    }

    var visibleContacts: [RelayContact] {
        contactDirectory.contacts
    }

    private static func keptID(_ fields: [String]) -> String {
        let bytes = Data(fields.map { "\($0.utf8.count):\($0)" }.joined().utf8)
        return keptIDPrefix + Data(SHA256.hash(data: bytes)).base64EncodedString()
    }

    private static func keptCallID(_ call: RelayCall) -> String {
        if call.id.hasPrefix(keptIDPrefix) { return call.id }
        return keptID([call.id, call.address, String(call.date)])
    }

    private static let contactIDCache: NSCache<NSString, NSString> = {
        let cache = NSCache<NSString, NSString>()
        cache.countLimit = 2_048
        return cache
    }()

    static func keptContactID(_ contact: RelayContact) -> String {
        if contact.id.hasPrefix(keptIDPrefix) { return contact.id }
        let fields = [contact.favoriteKey, contact.name] + Set(contact.numbers).sorted()
        let cacheKey = fields.map { "\($0.utf8.count):\($0)" }.joined() as NSString
        if let cached = contactIDCache.object(forKey: cacheKey) { return cached as String }
        let id = keptID(fields)
        contactIDCache.setObject(id as NSString, forKey: cacheKey)
        return id
    }

    func isFavorite(_ contact: RelayContact) -> Bool {
        let directory = contactDirectory
        if directory.byID[contact.id] != nil || directory.byFavoriteKey[contact.favoriteKey] != nil {
            return directory.favoriteKeys.contains(contact.favoriteKey)
        }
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
        let key = CacheKey(instanceID, messagesRevision, smsLocalRevision)
        return cache.unreadCount(key: key) {
            let local = smsLocal ?? SMSLocal()
            return messages.reduce(into: 0) { count, sms in
                if sms.direction == "in" && local.unread(sms) { count += 1 }
            }
        }
    }

    @discardableResult
    mutating func receiveSMS(_ message: RelaySMS) -> Bool {
        guard smsLocal?.isDeleted(message) != true,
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
              smsLocal?.isDeleted(messages[index]) != true, unread(messages[index]) else { return nil }
        messages[index].alerted = true
        return messages[index]
    }

    @discardableResult
    mutating func reconcileSentSMS() -> Bool {
        let copies = messages.reversed().filter {
            $0.direction == "out" && $0.id.hasPrefix("sent:") && keptMessageIDs?.contains($0.id) != true
        }
        guard !copies.isEmpty else { return false }
        var replaced: [String: String] = [:]
        for copy in copies {
            let address = threadKey(copy.address)
            // shortcut: match receipts without a provider ID by time and content until Android supplies an exact ID.
            guard let index = messages.indices.filter({ index in
                let provider = messages[index]
                return provider.direction == "out" && (provider.row != nil || provider.read != nil) &&
                    provider.confirmedSend != true &&
                    keptMessageIDs?.contains(provider.id) != true &&
                    (-2_000...30_000).contains(provider.date - copy.date) && threadKey(provider.address) == address &&
                    (provider.body == copy.body || (copy.reactionTargetID != nil && SMSReaction.sameReply(provider.body, copy.body)))
            }).min(by: { abs(messages[$0].date - copy.date) < abs(messages[$1].date - copy.date) }) else { continue }
            messages[index].confirmedSend = true
            messages[index].reactionTargetID = copy.reactionTargetID ?? messages[index].reactionTargetID
            if var local = smsLocal, let read = local.overrides.removeValue(forKey: copy.id) {
                let id = messages[index].id
                if local.overrides[id] == nil { local.overrides[id] = read }
                smsLocal = local
            }
            replaced[copy.id] = messages[index].id
        }
        messages.removeAll { replaced[$0.id] != nil }
        remapReactionTargets(replaced)
        return !replaced.isEmpty
    }

    private mutating func remapReactionTargets(_ replacements: [String: String]) {
        guard !replacements.isEmpty else { return }
        for index in messages.indices {
            if let id = messages[index].reactionTargetID, let replacement = replacements[id] {
                messages[index].reactionTargetID = replacement
            }
        }
    }

    @discardableResult
    mutating func mergeSMS(_ incoming: [RelaySMS], cursor: String?, more: Bool) -> Set<String> {
        var superseded: [String: String] = [:]
        if !incoming.isEmpty {
            var byID: [String: RelaySMS] = [:]
            for message in messages { byID[message.id] = message }
            if let deletedRows = smsLocal?.deletedRows, !deletedRows.isEmpty {
                let aliases = Dictionary(messages.compactMap { sms -> (Int64, RelaySMS)? in
                    guard let row = sms.row, let tombstones = deletedRows[sms.id], !tombstones.contains(row),
                          keptMessageIDs?.contains(sms.id) != true else { return nil }
                    return (row, sms)
                }, uniquingKeysWith: { first, _ in first })
                for var message in incoming where smsLocal?.isDeleted(message) != true &&
                    keptMessageIDs?.contains(message.id) != true {
                    guard let row = message.row, let old = aliases[row], old.id != message.id,
                          byID[old.id]?.row == row, old.date == message.date, old.address == message.address,
                          old.body == message.body, old.direction == message.direction else { continue }
                    byID.removeValue(forKey: old.id)
                    superseded[old.id] = message.id
                    message.confirmedSend = old.confirmedSend
                    message.alerted = true
                    message.reactionTargetID = old.reactionTargetID
                    byID[message.id] = message
                    if var local = smsLocal {
                        var changed = false
                        if let override = local.overrides.removeValue(forKey: old.id) {
                            changed = true
                            if local.overrides[message.id] == nil { local.overrides[message.id] = override }
                        }
                        if local.pending.remove(old.id) != nil {
                            local.pending.insert(message.id)
                            changed = true
                        }
                        if changed { smsLocal = local }
                    }
                }
            }
            for var message in incoming where smsLocal?.isDeleted(message) != true &&
                keptMessageIDs?.contains(message.id) != true {
                let previous = byID[message.id]
                if message.row != nil || previous?.row == nil {
                    message.confirmedSend = previous?.confirmedSend
                    message.alerted = previous?.alerted
                    message.reactionTargetID = previous?.reactionTargetID ?? message.reactionTargetID
                    byID[message.id] = message
                }
            }
            messages = byID.values.sorted { $0.date == $1.date ? $0.id < $1.id : $0.date > $1.date }
            remapReactionTargets(superseded)
            reconcileSentSMS()
        }
        if let cursor {
            smsCursor = cursor
            if !more { smsImportComplete = true }
        }
        return Set(superseded.keys)
    }

    @discardableResult
    mutating func applySenderSMSDeletions(_ ids: Set<String>, rows: [SMSTombstones.Receipt] = []) -> Set<String> {
        let kept = keptMessageIDs ?? []
        var exact = ids.subtracting(kept)
        guard !exact.isEmpty else { return [] }
        var local = smsLocal ?? SMSLocal()
        var qualified = local.deletedRows ?? [:]
        if !rows.isEmpty {
            let cachedRows = Dictionary(messages.compactMap { sms in sms.row.map { (sms.id, $0) } },
                                        uniquingKeysWith: { first, _ in first })
            for receipt in rows where ids.contains(receipt.id) && !kept.contains(receipt.id) {
                if receipt.legacy == receipt.id || cachedRows[receipt.id].map({ $0 != receipt.row }) == true {
                    exact.remove(receipt.id)
                    qualified[receipt.id, default: []].insert(receipt.row)
                }
                if let alias = receipt.legacy, alias != receipt.id, !kept.contains(alias) {
                    // This digest may still identify the other SIM. Only suppress the deleted row.
                    qualified[alias, default: []].insert(receipt.row)
                }
            }
        }
        local.deletedRows = qualified.isEmpty ? nil : qualified
        let removed = Set(messages.filter { !kept.contains($0.id) && local.isDeleted($0) }.map(\.id)).union(exact)
        local.delete(exact)
        local.clearReadChanges(removed)
        smsLocal = local
        messages.removeAll { removed.contains($0.id) }
        return removed
    }

    mutating func clearSMS() {
        let kept = keptMessageIDs ?? []
        messages.removeAll { !kept.contains($0.id) }
        smsCursor = nil
        smsImportComplete = nil
        smsWorkflow = nil
        if !kept.isEmpty, var local = smsLocal {
            let addresses = Set(messages.map { threadKey($0.address) })
            local.normalizeThreadSettings()
            local.overrides = local.overrides.filter { kept.contains($0.key) }
            local.pending = []
            local.deleted.formIntersection(kept)
            local.deletedRows = nil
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
        let key = CacheKey(instanceID, callsRevision, smsLocalRevision)
        return cache.recentCalls(key: key) {
            let active = senderRecentCalls
            guard let keptCalls, !keptCalls.isEmpty else { return active }
            let keptIDs = Set(keptCalls.map(\.id))
            return (keptCalls + active.filter { !keptIDs.contains(Self.keptCallID($0)) })
                .sorted { $0.date > $1.date }
        }
    }

    private var importedCallMatches: [String: String] {
        var remaining = calls.filter { $0.state == .ended && !$0.address.isEmpty }
        var matches: [String: String] = [:]
        for imported in importedCalls ?? [] where !imported.address.isEmpty {
            let number = threadKey(imported.address)
            if let index = remaining.indices.filter({ index in
                let live = remaining[index]
                return threadKey(live.address) == number &&
                    (live.direction == nil || live.direction == imported.direction) &&
                    abs(live.date - imported.date) <= DeletedCallMatch.historyTolerance
            }).min(by: { abs(remaining[$0].date - imported.date) < abs(remaining[$1].date - imported.date) }) {
                matches[imported.id] = remaining.remove(at: index).id
            }
        }
        return matches
    }

    var missedCalls: [RelayCall] {
        recentCalls.filter { $0.state == .ended && $0.missed == true }
    }

    var notificationBadgeCount: Int {
        unreadIncomingMessageCount + newIncomingCalls.filter { $0.missed == true }.count
    }

    var newIncomingCalls: [RelayCall] {
        let key = CacheKey(instanceID, callsRevision, smsLocalRevision, callsViewedRevision)
        return cache.newIncomingCalls(key: key) {
            guard let callsViewedAt else { return [] }
            return recentCalls.filter { call in
                call.state == .ended && call.simulated != true &&
                (call.direction == "in" || (call.direction == nil && call.missed == true)) &&
                call.timestamp > callsViewedAt
            }
        }
    }

    mutating func replaceImportedCalls(_ history: [RelayCall]) {
        var seen = deletedCallIDs ?? []
        var rows = history.filter { seen.insert($0.id).inserted }
        var pending: [DeletedCallMatch] = []
        let live = calls.compactMap(DeletedCallMatch.init)
        let deletions = deletedCallsAwaitingHistory ?? []
        for deletion in deletions {
            let candidates = rows.indices.filter { deletion.matches(rows[$0]) }
            if candidates.count == 1, let index = candidates.first, !live.contains(where: { $0.matches(rows[index]) }),
               deletions.filter({ $0.matches(rows[index]) }).count == 1 {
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
        guard let contact = contactDirectory.byFavoriteKey[key] else { return false }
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
            call.missed = call.disposition == nil &&
                (previous?.missed == true || (previous?.state == .ringing && previous?.missed != false))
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
                                      simulated: call.simulated,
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

struct PairingRecord: Codable, Sendable {
    let secret: Data
    /// Key Android switches to after it accepts `rekey`. Kept until a handshake proves which one Android uses.
    let next: Data?
    let cacheKey: Data
    let peripheralID: UUID
}

struct PendingSMSRequest: Codable, Sendable {
    let id: String
    var reaction: RelaySMS? = nil
}

/// Small changes saved beside the encrypted inbox, so they don't rewrite all of it: live calls and read state.
struct RelayLiveCalls: Codable {
    let generation: UUID
    let calls: [RelayCall]
    var smsLocal: SMSLocal? = nil

    func restore(in data: inout RelayData) {
        guard generation == data.callJournalGeneration, calls.count <= 100 else { return }
        data.calls = calls
        if let smsLocal { data.smsLocal = smsLocal }
    }
}

enum LocalVault {
    @MainActor private static var generation: UUID?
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

    @MainActor static func loadPairing(canInitialize: Bool) throws -> PairingRecord? {
        let marker = try directory().appendingPathComponent("installed")
        do {
            _ = try Data(contentsOf: marker)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            guard canInitialize else { throw Failure.protectedDataUnavailable }
            // A missing installation marker alone is not evidence that the container is new.
            if try !exists(dataFile()) && !exists(archiveFile()) {
                try removeInboxKey()
                try removePairing()
                try removeArchive()
            }
            try Data().write(to: marker, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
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

    @MainActor static func removePairing(keepingInbox: Bool = false) throws {
        try removeItem(query, file: keepingInbox ? nil : dataFile())
        if !keepingInbox {
            generation = nil
            try? FileManager.default.removeItem(at: callJournalFile())
        }
        discardPreparedSyncs()
        clearPendingSMS()
    }

    /// Reads only the pairing secrets, for verifying a VoIP push before the vault opens. A Keychain item left
    /// by an earlier installation doesn't count until this installation has opened the vault once.
    static func pairingSecrets() -> [Data] {
        guard let marker = try? directory().appendingPathComponent("installed"), (try? exists(marker)) == true,
              let raw = try? loadItem(query), let record = try? JSONDecoder().decode(PairingRecord.self, from: raw),
              record.secret.count == 32 else { return [] }
        return [record.secret, record.next].compactMap { $0 }.filter { $0.count == 32 }
    }

    private static var pushRevocationQuery: [String: Any] {
        query.merging([kSecAttrAccount as String: "push-revocations"]) { _, new in new }
    }

    private static var voipTokenQuery: [String: Any] {
        query.merging([kSecAttrAccount as String: "voip-token"]) { _, new in new }
    }

    /// Push routes (bearer secrets) and VoIP tokens still to revoke on the push server.
    static func pendingPushRevocations() -> [String: [String]] {
        guard let raw = try? loadItem(pushRevocationQuery),
              let value = try? JSONDecoder().decode([String: [String]].self, from: raw) else { return [:] }
        return value.filter { !$0.value.isEmpty }
    }

    static func savePendingPushRevocations(_ revocations: [String: [String]]) {
        let pending = revocations.filter { !$0.value.isEmpty }
        if pending.isEmpty {
            _ = SecItemDelete(pushRevocationQuery as CFDictionary)
        } else if let raw = try? JSONEncoder().encode(pending) {
            try? saveItem(raw, query: pushRevocationQuery)
        }
    }

    static func lastVoIPToken() -> String? {
        guard let raw = try? loadItem(voipTokenQuery) else { return nil }
        return String(data: raw, encoding: .utf8)
    }

    static func saveLastVoIPToken(_ token: String?) {
        if let token {
            try? saveItem(Data(token.utf8), query: voipTokenQuery)
        } else {
            _ = SecItemDelete(voipTokenQuery as CFDictionary)
        }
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

    static func savePendingSMS(_ request: PendingSMSRequest, using cacheKey: Data) throws {
        let payload = request.reaction == nil ? Data(request.id.utf8) : try JSONEncoder().encode(request)
        guard let data = try AES.GCM.seal(payload, using: SymmetricKey(data: cacheKey)).combined
        else { throw Failure.corrupt }
        try saveItem(data, query: smsRequestQuery)
    }

    static func pendingSMS(using cacheKey: Data) -> PendingSMSRequest? {
        guard let data = try? loadItem(smsRequestQuery),
              let box = try? AES.GCM.SealedBox(combined: data),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: cacheKey)) else { return nil }
        if let request = try? JSONDecoder().decode(PendingSMSRequest.self, from: plain),
           UUID(uuidString: request.id) != nil { return request }
        guard let id = String(data: plain, encoding: .utf8), UUID(uuidString: id) != nil else { return nil }
        return PendingSMSRequest(id: id)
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

    struct Snapshot: Sendable {
        let data: RelayData
        let generation: UUID?
    }

    /// Reads and decrypts the vault without touching main-actor state, for cold-start restore off the main thread.
    static func loadSnapshot(using key: Data?) throws -> Snapshot {
        guard let key else {
            guard try !exists(dataFile()) else { throw Failure.corrupt }
            return Snapshot(data: RelayData(), generation: nil)
        }
        var data = try loadData(using: key, at: dataFile())
        discardPreparedSyncs()
        let loadedGeneration = data.callJournalGeneration
        if loadedGeneration != nil, let journal = try? load(RelayLiveCalls.self, using: key, at: callJournalFile()) {
            journal.restore(in: &data)
        }
        return Snapshot(data: data, generation: loadedGeneration)
    }

    @MainActor static func loadData(using key: Data?) throws -> RelayData {
        generation = nil
        let snapshot = try loadSnapshot(using: key)
        generation = snapshot.generation
        return snapshot.data
    }

    static func loadArchive() throws -> RelayData? {
        guard let key = try loadItem(archiveQuery) else { return nil }
        return try loadData(using: key, at: archiveFile())
    }

    private static func loadData(using key: Data, at path: URL) throws -> RelayData {
        try load(RelayData.self, using: key, at: path) ?? RelayData()
    }

    private static func load<Value: Decodable>(_ type: Value.Type, using key: Data, at path: URL) throws -> Value? {
        guard key.count == 32 else { throw Failure.corrupt }
        let encrypted: Data
        do {
            encrypted = try Data(contentsOf: path)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return nil
        }
        let box = try AES.GCM.SealedBox(combined: encrypted)
        let plain = try AES.GCM.open(box, using: SymmetricKey(data: key))
        return try JSONDecoder().decode(type, from: plain)
    }

    @MainActor static func saveData(_ data: RelayData, using key: Data) throws {
        var next = data
        next.callJournalGeneration = UUID()
        try save(next, using: key, at: dataFile())
        generation = next.callJournalGeneration
        try? FileManager.default.removeItem(at: callJournalFile())
    }

    /// Writes a merged snapshot off the main actor; the caller adopts the generation on the main actor.
    static func writeRestoredSnapshot(_ data: RelayData, using key: Data, generation: UUID) throws {
        var next = data
        next.callJournalGeneration = generation
        try save(next, using: key, at: dataFile())
        try? FileManager.default.removeItem(at: callJournalFile())
    }

    /// A snapshot encrypted off the main actor for a deferred save.
    struct SealedData: Sendable {
        let generation: UUID
        fileprivate let encrypted: Data
    }

    /// A live-call journal encrypted off the main actor.
    struct SealedJournal: Sendable {
        let generation: UUID
        fileprivate let encrypted: Data
    }

    /// Encodes and encrypts a snapshot. Safe to call on any thread.
    static func sealData(_ data: RelayData, using key: Data, generation: UUID) throws -> SealedData {
        guard key.count == 32 else { throw Failure.corrupt }
        var next = data
        next.callJournalGeneration = generation
        let plain = try JSONEncoder().encode(next)
        guard let encrypted = try AES.GCM.seal(plain, using: SymmetricKey(data: key)).combined else { throw Failure.corrupt }
        return SealedData(generation: generation, encrypted: encrypted)
    }

    /// Writes a sealed snapshot. Run these writes on one serial queue and adopt the generation on the main
    /// actor before queueing, so later live-call journal writes match the new file.
    static func writeSealedData(_ sealed: SealedData) throws {
        try sealed.encrypted.write(to: dataFile(), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        try? FileManager.default.removeItem(at: callJournalFile())
    }

    @MainActor static var currentGeneration: UUID? {
        get { generation }
        set { generation = newValue }
    }

    @MainActor static func saveLiveCalls(_ data: RelayData, using key: Data) throws {
        guard let generation else { return try saveData(data, using: key) }
        try writeSealedJournal(sealLiveCalls(data, using: key, generation: generation))
    }

    /// Encodes and encrypts the live-call journal. Safe to call on any thread.
    static func sealLiveCalls(_ data: RelayData, using key: Data, generation: UUID) throws -> SealedJournal {
        guard key.count == 32 else { throw Failure.corrupt }
        let payload = RelayLiveCalls(generation: generation, calls: data.calls, smsLocal: data.smsLocal)
        let plain = try JSONEncoder().encode(payload)
        guard let encrypted = try AES.GCM.seal(plain, using: SymmetricKey(data: key)).combined
        else { throw Failure.corrupt }
        return SealedJournal(generation: generation, encrypted: encrypted)
    }

    static func writeSealedJournal(_ sealed: SealedJournal) throws {
        try sealed.encrypted.write(to: callJournalFile(),
                                   options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    struct PreparedSync: Sendable {
        let file: URL
        let generation: UUID

        func discard() {
            try? FileManager.default.removeItem(at: file)
        }
    }

    static func prepareSyncSave(_ data: RelayData, using key: Data) throws -> PreparedSync {
        let generation = UUID()
        let file = try directory().appendingPathComponent("relay-sync-\(generation.uuidString).tmp")
        let prepared = PreparedSync(file: file, generation: generation)
        var next = data
        next.callJournalGeneration = generation
        do {
            try save(next, using: key, at: file)
        } catch {
            prepared.discard()
            throw error
        }
        return prepared
    }

    @MainActor static func commitSyncSave(_ prepared: PreparedSync) throws {
        let target = try dataFile()
        let status = prepared.file.path.withCString { source in
            target.path.withCString { destination in Darwin.rename(source, destination) }
        }
        guard status == 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
        generation = prepared.generation
        try? FileManager.default.removeItem(at: callJournalFile())
    }

    private static func discardPreparedSyncs() {
        guard let files = try? FileManager.default.contentsOfDirectory(at: directory(),
                                                                      includingPropertiesForKeys: nil) else { return }
        for file in files where file.lastPathComponent.hasPrefix("relay-sync-") && file.pathExtension == "tmp" {
            try? FileManager.default.removeItem(at: file)
        }
    }

    private static func save<Value: Encodable>(_ data: Value, using key: Data, at path: URL) throws {
        let plain = try JSONEncoder().encode(data)
        guard let encrypted = try AES.GCM.seal(plain, using: SymmetricKey(data: key)).combined else { throw Failure.corrupt }
        try encrypted.write(to: path, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private static func dataFile() throws -> URL {
        try directory().appendingPathComponent("relay.v1")
    }

    private static func callJournalFile() throws -> URL {
        try directory().appendingPathComponent("relay-live-calls.v1")
    }
    private static func archiveFile() throws -> URL {
        try directory().appendingPathComponent("archive.v1")
    }

    private static func exists(_ path: URL) throws -> Bool {
        do {
            _ = try FileManager.default.attributesOfItem(atPath: path.path)
            return true
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return false
        }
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

