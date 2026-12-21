import Foundation

struct ContactWriteRequest: Encodable {
    let type = "contact_save"
    let id: String
    let contactId: String?
    let revision: String?
    let name: String
    let numbers: [String]
    var photo: String? = nil
}

struct ContactWriteResult: Decodable {
    let status: ContactWriteStatus
}

enum ContactWriteStatus: String, Decodable {
    case saved, duplicate, denied, invalid, stale, busy, failed, unconfirmed
    case readOnly = "read_only"
}

enum ContactRules {
    enum CopyAccess: Equatable { case wait, permission, apply, clean }

    static func contactsAccessAvailable(authorized: Bool, limited: Bool) -> Bool {
        authorized || limited
    }

    static func copyAccess(enabled: Bool, verifiedSnapshot: Bool, fullAccess: Bool, hasManaged: Bool) -> CopyAccess {
        if enabled && !verifiedSnapshot { return .wait }
        if !enabled && !hasManaged { return .wait }
        if !fullAccess { return .permission }
        return enabled ? .apply : .clean
    }

    static func matches(name: String, numbers: [String], query rawQuery: String) -> Bool {
        let query = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        if query.isEmpty || name.localizedStandardContains(query) { return true }
        let digits = numberKey(query)?.filter(\.isNumber)
        return numbers.contains { number in
            if number.localizedStandardContains(query) { return true }
            guard let digits, !digits.isEmpty, let key = numberKey(number) else { return false }
            return key.contains(digits)
        }
    }

    static func numberKey(_ input: String) -> String? {
        var number = ""
        for character in input {
            if let digit = character.wholeNumberValue, (0...9).contains(digit) { number += String(digit) }
            else if character == "+", number.isEmpty { number += "+" }
            else if !character.isWhitespace, !"-().".contains(character) { return nil }
        }
        if number.hasPrefix("00"), number.count > 4 { number = "+" + number.dropFirst(2) }
        return number.contains(where: \.isNumber) ? number : nil
    }

    static func isManagedCopy(inGroup: Bool, marker: String, expectedMarker: String,
                              identifier: String, expectedID: String?, externallyChanged: Bool) -> Bool {
        inGroup && !externallyChanged && marker == expectedMarker && (expectedID == nil || identifier == expectedID)
    }

    static func canCopy(id: String, simulated: Bool?) -> Bool {
        simulated != true && (UInt64(id) ?? 0) > 0
    }

    struct NumberIndex {
        private var exact: Set<String> = []
        private var local: Set<String> = []
        private var international: Set<String> = []

        mutating func add(_ key: String) {
            exact.insert(key)
            if let suffix = Self.localSuffix(key) {
                if key.hasPrefix("+") { international.insert(suffix) } else { local.insert(suffix) }
            }
        }

        func includes(_ key: String) -> Bool {
            if exact.contains(key) { return true }
            guard let suffix = Self.localSuffix(key) else { return false }
            return key.hasPrefix("+") ? local.contains(suffix) : international.contains(suffix)
        }

        // Treat ambiguous local/international matches conservatively when making optional copies.
        private static func localSuffix(_ key: String) -> String? {
            key.filter(\.isNumber).count >= 9 ? String(key.suffix(9)) : nil
        }
    }
}
