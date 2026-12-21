import Foundation

@main
struct ContactRulesChecks {
    static func main() throws {
        assert(ContactRules.numberKey("۰۰۹۸ (۹۱۲) ۱۲۳-۴۵۶۷") == "+989121234567")
        assert(ContactRules.matches(name: "آزمایشی", numbers: ["+98 (912) 1234567"], query: "۹۱۲ ۱۲۳"))
        assert(!ContactRules.canCopy(id: "iphone:personal", simulated: nil))
        assert(!ContactRules.canCopy(id: "42", simulated: true))
        assert(ContactRules.canCopy(id: "42", simulated: nil))

        assert(ContactRules.contactsAccessAvailable(authorized: true, limited: false))
        assert(ContactRules.contactsAccessAvailable(authorized: false, limited: true))
        assert(!ContactRules.contactsAccessAvailable(authorized: false, limited: false))

        assert(ContactRules.copyAccess(enabled: true, verifiedSnapshot: false, fullAccess: true, hasManaged: true) == .wait)
        assert(ContactRules.copyAccess(enabled: true, verifiedSnapshot: true, fullAccess: false, hasManaged: true) == .permission)
        assert(ContactRules.copyAccess(enabled: false, verifiedSnapshot: false, fullAccess: false, hasManaged: true) == .permission)
        assert(ContactRules.copyAccess(enabled: false, verifiedSnapshot: false, fullAccess: true, hasManaged: true) == .clean)

        assert(ContactRules.isManagedCopy(inGroup: true, marker: "m", expectedMarker: "m",
            identifier: "id", expectedID: "id", externallyChanged: false))
        assert(!ContactRules.isManagedCopy(inGroup: true, marker: "m", expectedMarker: "m",
            identifier: "id", expectedID: "other", externallyChanged: false))
        assert(!ContactRules.isManagedCopy(inGroup: false, marker: "m", expectedMarker: "m",
            identifier: "id", expectedID: "id", externallyChanged: false))
        assert(!ContactRules.isManagedCopy(inGroup: true, marker: "m", expectedMarker: "m",
            identifier: "id", expectedID: "id", externallyChanged: true))

        var index = ContactRules.NumberIndex()
        index.add("09121234567")
        assert(index.includes("+989121234567"))
        assert(!index.includes("+12125550123"))

        let add = ContactWriteRequest(id: "request", contactId: nil, revision: nil, name: "Fixture", numbers: ["42"])
        let payload = try JSONSerialization.jsonObject(with: JSONEncoder().encode(add)) as? [String: Any]
        assert(payload?["type"] as? String == "contact_save")
        assert(payload?["contactId"] == nil && payload?["revision"] == nil)
    }
}
