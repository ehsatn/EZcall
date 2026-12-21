import Foundation

@main
struct DialLinkCheck {
    static func main() {
        let cases: [(String, String?)] = [
            ("tel:+1%20(202)-555.0100", "+12025550100"),
            ("TEL:%DB%B1%DB%B2%DB%B3", "123"),
            ("tel:%2b12025550100", "+12025550100"),
            ("tel:911", "911"),
            ("https://example.com/123", nil),
            ("tel://alice/123", nil),
            ("tel:12+34", nil),
            ("tel:+", nil),
            ("tel:123;ext=45", nil),
            ("tel:123%23", nil),
            ("tel:123?transfer=1", nil),
            ("tel:123%2523", nil),
            ("tel:" + String(repeating: "1", count: 33), nil)
        ]
        for (link, expected) in cases {
            precondition(URL(string: link).flatMap(DialLink.number(from:)) == expected, link)
        }
        let messages: [(String, String?)] = [
            ("im:+1-202-555.0100", "+12025550100"),
            ("IM:%2B12025550100", "+12025550100"),
            ("im:123%23", nil),
            ("im:123?body=hello", nil),
            ("im:123#fragment", nil),
            ("im:123,456", nil),
            ("im://123", nil),
            ("im:alice%2Btest%40example.com", "alice+test@example.com"),
            ("im:alice@example.com?body=hello", nil),
            ("im:alice@example.com%0A", nil),
            ("sms:123", nil),
            ("tel:123", nil),
            ("app.xcall.relay.widget://messages", nil)
        ]
        for (link, expected) in messages {
            precondition(URL(string: link).flatMap(DialLink.messageRecipient(from:)) == expected, link)
        }
        let pasted: [(String, String?)] = [
            (" +98 (912) 123-4567\n", "+989121234567"),
            ("0912 123 4567", "09121234567"),
            ("۰۹۱۲ ۱۲۳ ۴۵۶۷", "09121234567"),
            ("tel:+98 912 123 4567", nil),
            ("Call me at 09121234567", nil),
            ("0912\n1234567", nil),
            ("*123#", nil),
            ("+", nil),
            ("   ", nil),
            (String(repeating: "1", count: 33), nil),
            ("1" + String(repeating: " ", count: 257) + "23", nil)
        ]
        for (value, expected) in pasted {
            precondition(DialLink.pastedNumber(from: value) == expected, value)
        }
        let mobile = "+989121234567"
        for form in ["09121234567", "+9809121234567", "00989121234567", "۰۰۹۸۰۹۱۲۱۲۳۴۵۶۷", "+98 (912) 123-4567"] {
            precondition(DialLink.addressKey(form) == mobile)
            precondition(DialLink.threadAddress(for: form, among: [mobile]) == mobile)
        }
        precondition(DialLink.addressKey("09121234567", country: "JP") != mobile)
        precondition(DialLink.addressKey("09121234567", country: "IR") == mobile)
        precondition(DialLink.addressKey("+449121234567") != mobile)
        precondition(DialLink.addressKey("0912123456") != mobile)
        precondition(DialLink.addressKey("Bank09121234567") != mobile)
        let foreign = "+442079460000"
        let selected = "+12079460000"
        precondition(DialLink.threadAddress(for: selected, among: [foreign]) == selected)
        precondition(DialLink.threadAddress(for: selected, among: [foreign, "+1 (207) 946-0000"]) == "+1 (207) 946-0000")
        precondition(DialLink.threadAddress(for: selected, among: ["+1 (207) 946-0000", selected]) == selected)
        precondition(DialLink.addressKey(selected) != DialLink.addressKey("12079460000"))
        func crossMatch(_ address: String, _ saved: String) -> Bool {
            !Set(DialLink.crossFormKeys(address).other).isDisjoint(with: DialLink.crossFormKeys(saved).own)
        }
        precondition(crossMatch("+989121234567", "09121234567") && crossMatch("0912 123 4567", "+98 912 123 4567"))
        precondition(crossMatch("+442079460000", "02079460000") && !crossMatch(selected, foreign))
        precondition(!crossMatch("09121234567", "09121234567") && !crossMatch("+989121234567", "02121234567"))
        precondition(!crossMatch("+98912", "0912") && !crossMatch("00989121234567", "09121234567"))
        let callable = #"[{"id":10,"label":"SIM 1","calls":true},{"id":11,"label":"SIM 2","calls":true}]"#
        let partiallyMapped = #"[{"id":10,"label":"SIM 1","calls":true},{"id":11,"label":"SIM 2","calls":false}]"#
        func routes(_ lines: String, fields: String = "") throws -> RelaySIMRoutes {
            try JSONDecoder().decode(RelaySIMRoutes.self, from: Data(("{\"lines\":" + lines + fields + "}").utf8))
        }
        let legacy = try! routes(callable)
        precondition(legacy.requiresCallChoice(alwaysAsk: false) && !legacy.canUseCallDefault)
        let systemDefault = try! routes(callable, fields: #","call_selection_required":false"#)
        precondition(systemDefault.defaultLine(calls: true) == nil && systemDefault.canUseCallDefault)
        precondition(!systemDefault.requiresCallChoice(alwaysAsk: false) && systemDefault.requiresCallChoice(alwaysAsk: true))
        let singleMapped = try! routes(partiallyMapped, fields: #","call_selection_required":false"#)
        precondition(singleMapped.defaultLine(calls: true) == nil && singleMapped.canUseCallDefault)
        precondition(!singleMapped.requiresCallChoice(alwaysAsk: true))
        let legacyPartial = try! routes(partiallyMapped)
        precondition(legacyPartial.requiresCallChoice(alwaysAsk: false) && !legacyPartial.canUseCallDefault)
        let legacyKnownDefault = try! routes(partiallyMapped, fields: #","call_default":10"#)
        precondition(!legacyKnownDefault.requiresCallChoice(alwaysAsk: false) && legacyKnownDefault.canUseCallDefault)
        let required = try! routes(callable, fields: #","call_default":10,"call_selection_required":true"#)
        precondition(required.requiresCallChoice(alwaysAsk: false))
        print("Dial and message link checks passed (\(cases.count + messages.count) cases).")
    }
}
