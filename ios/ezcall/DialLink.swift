import Foundation

struct RelaySIMRoutes: Decodable {
    static let alwaysAskPreference = "ezcall.alwaysAskCallSIM"

    struct Line: Decodable, Identifiable {
        let id: Int
        let label: String
        let calls: Bool
    }

    let lines: [Line]
    let call_default: Int?
    let sms_default: Int?
    let configured: Int?
    let call_selection_required: Bool?

    func available(calls: Bool) -> [Line] { lines.filter { !calls || $0.calls } }

    func defaultLine(calls: Bool) -> Int? {
        let choices = available(calls: calls)
        let preferred = configured.flatMap { id in choices.contains { $0.id == id } ? id : nil }
        return preferred ?? (calls ? call_default : sms_default) ?? (lines.count == 1 ? choices.first?.id : nil)
    }

    var canUseCallDefault: Bool {
        if let call_selection_required { return !call_selection_required }
        // Legacy Sender can silently choose its only mapped account on a dual-SIM phone.
        return defaultLine(calls: true) != nil || lines.count < 2 || available(calls: true).isEmpty
    }

    func requiresCallChoice(alwaysAsk: Bool) -> Bool {
        let choices = available(calls: true)
        return !choices.isEmpty && (!canUseCallDefault || (alwaysAsk && choices.count > 1))
    }
}

enum DialLink {
    static func number(from url: URL) -> String? {
        value(from: url, scheme: "tel").flatMap(number(from:))
    }

    static func messageRecipient(from url: URL) -> String? {
        guard let value = value(from: url, scheme: "im") else { return nil }
        if let number = number(from: value) { return number }
        let email = #"\A[A-Za-z0-9_+%-]+(?:\.[A-Za-z0-9_+%-]+)*@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+\z"#
        return value.range(of: email, options: .regularExpression) == nil ? nil : value
    }

    private static func value(from url: URL, scheme: String) -> String? {
        guard url.scheme?.lowercased() == scheme, url.absoluteString.utf8.count <= 256 else { return nil }
        return url.absoluteString.dropFirst(scheme.count + 1).removingPercentEncoding
    }

    static func number(from value: String) -> String? {
        var result = ""
        for character in value {
            if character == "+", result.isEmpty {
                result.append(character)
            } else if character.unicodeScalars.count == 1,
                      character.unicodeScalars.allSatisfy(CharacterSet.decimalDigits.contains),
                      let digit = character.wholeNumberValue {
                result.append(String(digit))
            } else if !" -().".contains(character) {
                return nil
            }
        }
        let count = result.first == "+" ? result.count - 1 : result.count
        return (1...32).contains(count) ? result : nil
    }

    /// Normalizes a whole clipboard value pasted into the keypad. Never extracts a number from surrounding prose.
    static func pastedNumber(from value: String) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 256 else { return nil }
        return number(from: trimmed)
    }

    // Only complete Iranian mobile numbers qualify. Never match arbitrary suffixes or short codes.
    static func iranianMobile(_ number: String, country: String? = nil) -> String? {
        let national: Substring
        if number.count == 11, number.hasPrefix("09") {
            guard country == nil || country == "IR" else { return nil }
            national = number.dropFirst()
        } else {
            guard number.hasPrefix("+98") || number.hasPrefix("0098") else { return nil }
            let digits = number.dropFirst(number.hasPrefix("+") ? 1 : 2)
            if digits.count == 13, digits.hasPrefix("9809") { national = digits.dropFirst(3) }
            else if digits.count == 12, digits.hasPrefix("989") { national = digits.dropFirst(2) }
            else { return nil }
        }
        return "+98" + national
    }

    static func addressKey(_ address: String, country: String? = nil) -> String {
        guard let number = number(from: address) else { return address.lowercased() }
        return iranianMobile(number, country: country) ?? number
    }

    /// Lets a local number ("09121234567") and the same number with a country code ("+989121234567") find each
    /// other: index a number under `own` and look it up under `other`. Two international or two local numbers never
    /// match this way, so "+12079460000" and "+442079460000" stay apart.
    /// shortcut: guesses a 1-3 digit country code instead of knowing it; use libphonenumber if numbers collide.
    static func crossFormKeys(_ address: String) -> (own: [String], other: [String]) {
        guard let number = number(from: address) else { return ([], []) }
        if number.hasPrefix("+") {
            let national = (1...3).map { String(number.dropFirst(1 + $0)) }.filter { $0.count >= 8 }
            return (national.map { "i" + $0 }, national.map { "l" + $0 })
        }
        guard number.hasPrefix("0"), !number.hasPrefix("00"), number.count >= 9 else { return ([], []) }
        let national = String(number.dropFirst())
        return (["l" + national], ["i" + national])
    }

    static func threadAddress(for address: String, among threads: [String], country: String? = nil) -> String {
        if threads.contains(address) { return address }
        let key = addressKey(address, country: country)
        return threads.first { addressKey($0, country: country) == key } ?? address
    }
}
