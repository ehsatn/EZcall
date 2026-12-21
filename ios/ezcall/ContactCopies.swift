import Contacts
import SwiftUI

/// iOS 18 limited access still exposes the contacts the person selected; only denied or restricted access blocks sync.
private func hasReadableContactsAccess() -> Bool {
    let status = CNContactStore.authorizationStatus(for: .contacts)
    var limited = false
    if #available(iOS 18, *), status == .limited { limited = true }
    return ContactRules.contactsAccessAvailable(authorized: status == .authorized, limited: limited)
}

@MainActor
final class ContactCopies: ObservableObject {
    static let shared = ContactCopies()

    enum Status: Equatable, Sendable { case idle, working, copied(Int), permission, failure, cleanupPermission, cleanupFailure }

    @Published private(set) var enabled = UserDefaults.standard.bool(forKey: "contactCopiesEnabled")
    @Published private(set) var status = Status.idle
    private let store = ContactCopyStore()
    private var work: Task<Void, Never>?

    func enable() async -> Bool {
        if CNContactStore.authorizationStatus(for: .contacts) == .notDetermined {
            _ = try? await CNContactStore().requestAccess(for: .contacts)
        }
        guard hasReadableContactsAccess() else {
            status = .permission
            return false
        }
        setEnabled(true)
        status = .idle
        return true
    }

    func pause() {
        guard enabled else { return }
        work?.cancel()
        if status == .working { status = .idle }
    }

    func stop() {
        setEnabled(false)
        resumeCleanup()
    }

    func resumeCleanup() {
        if !enabled { reconcile(nil) }
    }

    func refresh(from contacts: [RelayContact]) {
        if enabled { reconcile(contacts) }
    }

    /// Identifiers of the contacts EasyCall created in the EasyCall group. Lists of iPhone contacts leave these
    /// out so copies aren't imported back. Older copies also carry an `x-easycall-managed:` URL.
    nonisolated static func managedContactIdentifiers() -> Set<String> {
        ContactCopyStore.managedIdentifiers()
    }

    private func setEnabled(_ value: Bool) {
        enabled = value
        UserDefaults.standard.set(value, forKey: "contactCopiesEnabled")
    }

    private func reconcile(_ contacts: [RelayContact]?) {
        work?.cancel()
        if contacts != nil { status = .working }
        work = Task {
            let update = await store.reconcile(contacts)
            if !Task.isCancelled { status = update }
        }
    }
}

private actor ContactCopyStore {
    private static let author = "app.xcall.easycall-contacts"
    /// Older versions marked copies with a visible URL field. New copies are tracked by identifier in the
    /// ledger only, and the marker is removed from older copies the next time they're reconciled.
    private static let markerPrefix = "x-easycall-managed:"
    private let store = CNContactStore()
    private static var ledgerFile: URL { URL.applicationSupportDirectory.appending(path: "EasyCallContactCopies.json") }
    private var file: URL { Self.ledgerFile }

    private struct Entry: Codable {
        /// The legacy URL marker, or nil for copies tracked only by identifier.
        var marker: String?
        var identifier: String?
        /// Set while a new copy is being saved. If the save never happened, the entry is dropped and retried.
        var pending: Bool? = nil
    }

    static func managedIdentifiers() -> Set<String> {
        guard let data = try? Data(contentsOf: ledgerFile),
              let ledger = try? JSONDecoder().decode(Ledger.self, from: data) else { return [] }
        return Set(ledger.entries.values.compactMap(\.identifier))
    }

    private struct Ledger: Codable {
        var group: String?
        var container: String?
        var historyToken: Data?
        var entries: [String: Entry] = [:]
        var suppressed: Set<String> = []
    }

    private enum Failure: Error { case changed, unverifiableHistory, access }

    func reconcile(_ source: [RelayContact]?) -> ContactCopies.Status {
        do {
            try Task.checkCancellation()
            var ledger = try load()
            let access = ContactRules.copyAccess(enabled: source != nil, verifiedSnapshot: source != nil,
                fullAccess: hasReadableContactsAccess(),
                hasManaged: !ledger.entries.isEmpty || !ledger.suppressed.isEmpty)
            switch access {
            case .wait: return .idle
            case .permission: return source == nil ? .cleanupPermission : .permission
            case .clean, .apply: break
            }

            // Advance the token only after recording which raw rows were changed outside EasyCall.
            guard let before = store.currentHistoryToken else { throw Failure.unverifiableHistory }
            var changed = Set<String>()
            if !ledger.entries.isEmpty {
                guard let token = ledger.historyToken,
                      let history = EZContactHistory.read(store: store, since: token, excludingAuthor: Self.author)
                else { throw Failure.unverifiableHistory }
                changed = history.changedIdentifiers
            }

            let group = try findGroup(ledger.group)
            let members = try group.map { try read(CNContact.predicateForContactsInGroup(withIdentifier: $0.identifier)) } ?? []
            let marked = Dictionary(grouping: members.flatMap { contact in
                contact.urlAddresses.map { ($0.value as String, contact) }
                    .filter { $0.0.hasPrefix(Self.markerPrefix) }
            }, by: { $0.0 })
            let byIdentifier = Dictionary(members.map { ($0.identifier, $0) }) { first, _ in first }
            var owned: [String: CNContact] = [:]
            for (key, entry) in ledger.entries {
                if let marker = entry.marker {
                    let hits = marked[marker, default: []]
                    if let sole = hits.first, hits.count == 1,
                       ContactRules.isManagedCopy(inGroup: true, marker: sole.0, expectedMarker: marker,
                           identifier: sole.1.identifier, expectedID: entry.identifier,
                           externallyChanged: changed.contains(sole.1.identifier)) {
                        owned[key] = sole.1
                        ledger.entries[key]?.identifier = sole.1.identifier
                        continue
                    }
                    // A legacy copy whose marker was already removed is still found by its identifier.
                    if hits.isEmpty, let id = entry.identifier, let member = byIdentifier[id],
                       !member.urlAddresses.contains(where: { ($0.value as String).hasPrefix(Self.markerPrefix) }),
                       ContactRules.isManagedCopy(inGroup: true, marker: marker, expectedMarker: marker,
                           identifier: member.identifier, expectedID: id, externallyChanged: changed.contains(id)) {
                        owned[key] = member
                        ledger.entries[key]?.marker = nil
                        continue
                    }
                    if entry.identifier != nil || !hits.isEmpty { ledger.suppressed.insert(key) }
                    ledger.entries.removeValue(forKey: key)
                } else if let id = entry.identifier, let member = byIdentifier[id],
                          ContactRules.isManagedCopy(inGroup: true, marker: "", expectedMarker: "",
                              identifier: member.identifier, expectedID: id, externallyChanged: changed.contains(id)) {
                    owned[key] = member
                    ledger.entries[key]?.pending = nil
                } else if entry.pending == true, entry.identifier.flatMap({ byIdentifier[$0] }) == nil {
                    // The copy was never saved; copy it again.
                    ledger.entries.removeValue(forKey: key)
                } else {
                    // Missing, moved out of the group or edited outside EasyCall: leave it to the person.
                    ledger.suppressed.insert(key)
                    ledger.entries.removeValue(forKey: key)
                }
            }

            if let source {
                let ownIDs = Set(owned.values.map(\.identifier))
                var occupied = ContactRules.NumberIndex()
                for personal in try read() where !ownIDs.contains(personal.identifier) {
                    for number in personal.phoneNumbers {
                        if let key = ContactRules.numberKey(number.value.stringValue) { occupied.add(key) }
                    }
                }
                let targets = source.sorted { $0.favoriteKey < $1.favoriteKey }.compactMap { contact -> RelayContact? in
                    guard ContactRules.canCopy(id: contact.id, simulated: contact.simulated),
                          !ledger.suppressed.contains(contact.favoriteKey) else { return nil }
                    let numbers = contact.numbers.filter { number in
                        guard let key = ContactRules.numberKey(number), !occupied.includes(key) else { return false }
                        occupied.add(key)
                        return true
                    }
                    guard !numbers.isEmpty else { return nil }
                    var target = RelayContact(id: contact.id, name: contact.name, numbers: numbers)
                    target.contactKey = contact.contactKey
                    return target
                }
                let desiredKeys = Set(targets.map(\.favoriteKey))
                try apply(targets, removing: owned.filter { !desiredKeys.contains($0.key) },
                          owned: owned, group: group, ledger: &ledger, before: before)
                return .copied(targets.count)
            }

            try apply([], removing: owned, owned: [:], group: group, ledger: &ledger, before: before)
            ledger.suppressed = []
            try save(ledger)
            return .idle
        } catch {
            return source == nil ? .cleanupFailure : .failure
        }
    }

    private func apply(_ targets: [RelayContact], removing: [String: CNContact], owned: [String: CNContact],
                       group previousGroup: CNGroup?, ledger: inout Ledger, before: Data) throws {
        try checkStore(before)
        var group = previousGroup
        var baseline = before
        if !targets.isEmpty && group == nil {
            let local = try store.containers(matching: nil).first { $0.type == .local }
            let container = local?.identifier ?? store.defaultContainerIdentifier()
            let created = CNMutableGroup()
            created.name = "EasyCall"
            let request = CNSaveRequest()
            request.transactionAuthor = Self.author
            request.add(created, toContainerWithIdentifier: container)
            try store.execute(request)
            group = created
            ledger.group = created.identifier
            ledger.container = container
            guard let token = store.currentHistoryToken else { throw Failure.unverifiableHistory }
            baseline = token
        }

        let request = CNSaveRequest()
        request.transactionAuthor = Self.author
        var changes = !removing.isEmpty
        var created: [String: CNMutableContact] = [:]
        for contact in removing.values {
            guard let mutable = contact.mutableCopy() as? CNMutableContact else { throw Failure.changed }
            request.delete(mutable)
        }
        for target in targets {
            let key = target.favoriteKey
            if let existing = owned[key] {
                let markers = existing.urlAddresses.filter { ($0.value as String).hasPrefix(Self.markerPrefix) }
                guard !markers.isEmpty || existing.givenName != target.name ||
                    existing.phoneNumbers.map({ $0.value.stringValue }).sorted() != target.numbers.sorted() else { continue }
                guard let mutable = existing.mutableCopy() as? CNMutableContact else { throw Failure.changed }
                fill(mutable, from: target)
                // Remove the legacy marker, which showed as a URL and synced with the person's contacts.
                mutable.urlAddresses = existing.urlAddresses.filter { !($0.value as String).hasPrefix(Self.markerPrefix) }
                ledger.entries[key] = Entry(marker: nil, identifier: existing.identifier)
                request.update(mutable)
                changes = true
            } else if let group, let container = ledger.container {
                let copy = CNMutableContact()
                fill(copy, from: target)
                // Journal the new identifier first so an interrupted copy can still be found and cleaned up.
                ledger.entries[key] = Entry(marker: nil, identifier: copy.identifier, pending: true)
                created[key] = copy
                request.add(copy, toContainerWithIdentifier: container)
                request.addMember(copy, to: group)
                changes = true
            }
        }

        // Journal new copies before writing to Contacts so an interrupted copy can be cleaned.
        ledger.historyToken = baseline
        try save(ledger)
        if changes {
            try checkStore(baseline)
            try store.execute(request)
        }
        for (key, copy) in created { ledger.entries[key] = Entry(marker: nil, identifier: copy.identifier) }
        for key in removing.keys { ledger.entries.removeValue(forKey: key) }
        if !removing.isEmpty || !created.isEmpty { try save(ledger) }
    }

    private func checkStore(_ token: Data) throws {
        try Task.checkCancellation()
        guard hasReadableContactsAccess() else { throw Failure.access }
        guard store.currentHistoryToken == token else { throw Failure.changed }
    }

    private func fill(_ copy: CNMutableContact, from source: RelayContact) {
        copy.givenName = source.name
        copy.phoneNumbers = source.numbers.map {
            CNLabeledValue(label: CNLabelOther, value: CNPhoneNumber(stringValue: $0))
        }
    }

    private func findGroup(_ id: String?) throws -> CNGroup? {
        guard let id else { return nil }
        return try store.groups(matching: CNGroup.predicateForGroups(withIdentifiers: [id])).first
    }

    private func read(_ predicate: NSPredicate? = nil) throws -> [CNContact] {
        var keys = [CNContactIdentifierKey, CNContactPhoneNumbersKey]
        if predicate != nil { keys += [CNContactGivenNameKey, CNContactUrlAddressesKey] }
        let request = CNContactFetchRequest(keysToFetch: keys.map { $0 as NSString })
        request.predicate = predicate
        request.unifyResults = false
        var contacts: [CNContact] = []
        try store.enumerateContacts(with: request) { contact, _ in contacts.append(contact) }
        return contacts
    }

    private func load() throws -> Ledger {
        guard FileManager.default.fileExists(atPath: file.path) else { return Ledger() }
        return try JSONDecoder().decode(Ledger.self, from: Data(contentsOf: file))
    }

    private func save(_ ledger: Ledger) throws {
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(ledger).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
