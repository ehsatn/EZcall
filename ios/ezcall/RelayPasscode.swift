import Foundation

struct RelayPasscode: Codable, Identifiable {
    static let lifetime: TimeInterval = 180
    let id: String
    let sender: String
    let senderAddress: String?
    let code: String
    let domain: String?
    let expiresAt: Date

    var source: String {
        if let domain { return "domain:\(domain)" }
        if let senderAddress { return "sender:\(senderAddress)" }
        return "message:\(id)"
    }

    func matchesSelection(_ selected: Self) -> Bool {
        id == selected.id && source == selected.source && code == selected.code
    }

    func isVisibleForAutoFill(domains: Set<String>) -> Bool {
        guard let domain else { return false }
        return domains.contains(domain)
    }

    static func latestBySource(_ entries: [Self]) -> [Self] {
        var seen = Set<String>()
        return entries.sorted { $0.expiresAt > $1.expiresAt }.filter { seen.insert($0.source).inserted }
    }

    init?(id: String, sender: String, senderAddress: String? = nil, body: String, plainCode: String?,
          receivedAt: Date, now: Date) {
        let expiresAt = receivedAt.addingTimeInterval(Self.lifetime)
        guard receivedAt <= now, now < expiresAt else { return nil }

        if let line = Self.originLine(in: body) {
            guard let bound = Self.originBound(line) else { return nil }
            // Embedded sign-in requires verifying both origins. Leave these codes in Copy Code.
            guard !bound.embedded else { return nil }
            code = bound.code
            domain = bound.domain
        } else {
            guard let plainCode else { return nil }
            code = plainCode
            domain = nil
        }
        self.id = id
        self.sender = sender
        self.senderAddress = senderAddress
        self.expiresAt = expiresAt
    }

    static func originLine(in body: String) -> String? {
        let last = body.trimmingCharacters(in: .whitespacesAndNewlines)
            .split(whereSeparator: \.isNewline).last?.trimmingCharacters(in: .whitespaces) ?? ""
        return last.hasPrefix("@") ? last : nil
    }

    static func originBound(_ line: String) -> (code: String, domain: String, embedded: Bool)? {
        let parts = line.split(whereSeparator: \.isWhitespace)
        guard (2...3).contains(parts.count), parts[0].hasPrefix("@"), parts[1].hasPrefix("#"),
              let domain = host(String(parts[0].dropFirst())),
              parts.count == 2 || (parts[2].hasPrefix("%") && host(String(parts[2].dropFirst())) != nil)
        else { return nil }
        // Normalize only the code. Keep the origin and embedded-origin checks strict.
        let code = parts[1].dropFirst().map { character -> String in
            if character.unicodeScalars.count == 1,
               character.unicodeScalars.first?.properties.generalCategory == .decimalNumber,
               let digit = character.wholeNumberValue { return String(digit) }
            return String(character)
        }.joined()
        guard code.range(of: "^[A-Za-z0-9]{4,10}$", options: .regularExpression) != nil,
              code.range(of: "[0-9]", options: .regularExpression) != nil else { return nil }
        return (code, domain, parts.count == 3)
    }

    private static func host(_ value: String) -> String? {
        guard value.utf8.count <= 253,
              value.range(of: #"^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\.)+[A-Za-z](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$"#,
                          options: .regularExpression) != nil else { return nil }
        return value.lowercased()
    }
}

enum RelayPasscodeStore {
    static func groupIdentifiers(bundleID: String?, configured: String?) -> [String] {
        let appID = bundleID.map { $0.hasSuffix(".autofill") ? String($0.dropLast(".autofill".count)) : $0 }
        let derived = appID.map { "group.\($0)" }
        return [derived, configured == derived ? nil : configured].compactMap { $0 }
    }

    private static var file: URL? {
        let bundle = Bundle.main
        let candidates = groupIdentifiers(bundleID: bundle.bundleIdentifier,
                                          configured: bundle.object(forInfoDictionaryKey: "EzcallWidgetGroup") as? String)
        return candidates.lazy.compactMap { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: $0) }.first?
            .appendingPathComponent("recent-relay-passcodes.json")
    }

    static func current() -> [RelayPasscode] {
        let now = Date()
        guard let file, let bytes = try? Data(contentsOf: file),
              let entries = try? JSONDecoder().decode([RelayPasscode].self, from: bytes) else { return [] }
        excludeFromBackup(file)
        return RelayPasscode.latestBySource(entries.filter { now < $0.expiresAt })
    }

    private static func excludeFromBackup(_ url: URL) {
        var target = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do {
            try target.setResourceValues(values)
        } catch {
            NSLog("Could not exclude %@ from backup: %@", url.lastPathComponent, String(describing: error))
        }
    }

    static func write(_ entries: [RelayPasscode]) throws {
        guard let file else { throw CocoaError(.fileNoSuchFile) }
        if entries.isEmpty {
            do {
                try FileManager.default.removeItem(at: file)
            } catch let error as CocoaError where error.code == .fileNoSuchFile {}
        } else {
            // Atomic replacement creates a new file even while locked. Once closed, the cache
            // cannot be reopened until unlock. The protected-data callback also retries failed writes.
            try JSONEncoder().encode(entries).write(to: file, options: [.atomic, .completeFileProtectionUnlessOpen])
            excludeFromBackup(file)
        }
    }

    static func remove(ids: Set<String>) throws {
        guard !ids.isEmpty else { return }
        let entries = current()
        let kept = entries.filter { !ids.contains($0.id) }
        if kept.count != entries.count { try write(kept) }
    }
}
