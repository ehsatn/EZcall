import CryptoKit
import Foundation

private struct Vector: Decodable {
    let qr: String
    let clientPrivate: String
    let clientHello: String
    let androidHello: String
    let nextKey: String
    let ready: String
    let c2aReady: String
    let a2cReady: String
    let ping: String
    let c2aPing: String
    let audioKey: String
    let audioPayload: String
    let a2cAudio0: String
    let a2cAudio1: String
    let c2aAudio0: String
}

private struct ScenarioEvent: Decodable {
    let from: String
    let json: String
    let sealed: String
}

private struct ScenarioEnvelope: Decodable {
    let type: String
    let id: String?
    let smsCursor: String?
}

private struct Batch<Item: Decodable>: Decodable {
    let items: [Item]
}

private enum CheckFailure: Error {
    case invalidFixture, failed(String), expectedRejection(String)
}

@main
struct WireCheck {
    private static func checkPezhvak() throws {
        let id = UUID()
        let prompt = PezhvakWire.Prompt(id: id, audio_session: 3, ready_id: 7, digits: "72")
        try check(prompt.matches(id, 3, 7), "Pezhvak current session")
        try check(!prompt.matches(UUID(), 3, 7) && !prompt.matches(id, 2, 7) && !prompt.matches(id, 3, 6),
                  "Reject delayed prompts from another call, route or activation")
        try check(PezhvakWire.Turn.speech(prompt.digits) == .speak("7", "2"), "Keep the spoken order")
        for invalid in ["7", "11", "03", "۱۷", "27 ", "999", "ab"] {
            try check(PezhvakWire.Turn.speech(invalid) == nil, "Reject an invalid microphone challenge")
        }
        try check(PezhvakWire.Report(result: "READY,POWER,ALERTS").codes == ["READY", "POWER", "ALERTS"],
                  "Display only fixed status codes")
        for invalid in ["", "CHECKING", "ALERTS", "READY,MIC", "READY,ALERTS,ALERTS", "arbitrary"] {
            try check(PezhvakWire.Report(result: invalid).codes == nil, "Reject invalid preflight reports")
        }
        let accept = PezhvakWire.Accept(id: id.uuidString.lowercased(), audio_session: 3, ready_id: 7)
        let data = try JSONEncoder().encode(accept)
        let object = try JSONSerialization.jsonObject(with: data) as? [String: Any]
        try check(object?["type"] as? String == "pezhvak_accept" && object?["audio_session"] as? Int == 3 &&
                  object?["ready_id"] as? Int == 7 && object?["digits"] == nil, "Bind acceptance to one audio activation")
    }

    static func main() throws {
        try checkPezhvak()
        try checkSmsLAN()
        try checkReceiverAuditChanges()
        guard CommandLine.arguments.count == 3 else { throw CheckFailure.invalidFixture }
        let raw = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
        let vector = try JSONDecoder().decode(Vector.self, from: raw)
        guard let secret = RelayWire.pairingSecret(vector.qr) else { throw CheckFailure.invalidFixture }
        let peer = UUID()
        let legacy = try JSONSerialization.data(withJSONObject: [
            "secret": secret.base64EncodedString(),
            "cacheKey": secret.base64EncodedString(),
            "peripheralID": peer.uuidString
        ])
        let saved = try JSONDecoder().decode(PairingRecord.self, from: legacy)
        try check(saved.peripheralID == peer, "Existing links still decode")
        let client = try P256.KeyAgreement.PrivateKey(rawRepresentation: hex(vector.clientPrivate))
        let request = Data([1]) + client.publicKey.x963Representation
        try check(request == hex(vector.clientHello), "SEC1 client hellos match")

        let taggedHello = try RelayWire.receiverHello(request, keys: [secret])
        try check(try taggedHello == request + hex("2885f635c034da92225f25cf055b5bc3"), "Receiver key tag agrees with Android")
        let rotated = try hex(vector.nextKey)
        let reconnect = try RelayWire.receiverHello(request, keys: [secret, rotated])
        try check(reconnect.prefix(taggedHello.count) == taggedHello && reconnect.count == 98,
                  "Reconnect keeps both current and rotated key tags")
        let response = try hex(vector.androidHello)
        var link = try SecureLink(secret: secret, clientKey: client, response: response)
        try check(link.next == hex(vector.nextKey), "iOS derives the rotated pairing key")
        let ready = Data(vector.ready.utf8)
        let sealedReady = try link.seal(ready)
        try check(sealedReady == hex(vector.c2aReady), "iOS AES-GCM ready agrees with Android")
        let sealedPing = try link.seal(Data(vector.ping.utf8))
        try check(sealedPing == hex(vector.c2aPing), "iOS advances the outgoing counter")

        let androidReady = try hex(vector.a2cReady)
        let frame = try RelayWire.frame(androidReady)
        var reader = FrameReader()
        let first = try reader.read(Data(frame.prefix(2)))
        let second = try reader.read(Data(frame.dropFirst(2).prefix(19)))
        let completed = try reader.read(Data(frame.dropFirst(21)))
        try check(first.isEmpty && second.isEmpty && completed == [androidReady], "ATT fragments reassemble")
        let opened = try link.open(androidReady)
        try check(opened == ready, "Android AES-GCM ready opens on iOS")
        try reject("replayed counter") { _ = try link.open(androidReady) }
        try reject("wrong QR secret") {
            _ = try SecureLink(secret: Data(repeating: 255, count: 32), clientKey: client, response: response)
        }
        var corrupted = androidReady
        let last = corrupted.index(before: corrupted.endIndex)
        corrupted[last] ^= 1
        var fresh = try SecureLink(secret: secret, clientKey: client, response: response)
        try reject("tampered GCM tag") { _ = try fresh.open(corrupted) }
        try reject("invalid frame size") { _ = try reader.read(Data([0, 1, 0, 1])) }
        let modem = RelayWire.pairingCode("ezmodem:1:192.168.10.1:" + vector.qr)
        try check(modem?.secret == secret && modem?.modemHost == "192.168.10.1", "Modem QR")
        try check(saved.modemHost == nil && RelayWire.pairingCode(vector.qr)?.modemHost == nil, "Existing pairing")
        for host in ["localhost", "127.0.0.1", "8.8.8.8", "192.168.01.1", "172.32.0.1", "10.0.0.256", "10.0.0.1:80"] {
            try check(RelayWire.pairingSecret("ezmodem:1:" + host + ":" + vector.qr) == nil, "Reject invalid modem address")
        }
        let header = try RelayWire.modemHeader(Data([0,0,0,0,2]))
        try check(header.count == 2 && !header.voice, "Modem frame")
        for invalid in [[1,0,0,4,77], [0,0,1,0,1], [2,0,0,0,1], [0,0,0,0,0]] as [[UInt8]] {
            try check((try? RelayWire.modemHeader(Data(invalid))) == nil, "Invalid modem frame")
        }
        try check(RelayWire.pairingSecret(vector.qr + "=") == nil, "QR parser enforces canonical Base64URL")

        let audioKey = try hex(vector.audioKey)
        let audioPayload = try hex(vector.audioPayload)
        var iPhoneAudio = try AudioSeal(key: audioKey)
        try check(try iPhoneAudio.seal(audioPayload) == hex(vector.c2aAudio0), "iOS audio packet agrees with Android")
        let laterPacket = try hex(vector.a2cAudio1)
        let bindingToken = Data(0..<16)
        try check(try RelayWire.cocBindingProof(token: bindingToken, initiator: true) ==
                  hex("c228d197db9ab9f49c1c486a1b7c11d4b2f6d261446ff39d13aa543b41930283"), "CoC client proof agrees with Android")
        try check(try RelayWire.cocBindingProof(token: bindingToken, initiator: false) ==
                  hex("6f824a92284240844bb89454e35d54b507301dc5e918388acc829099638ce6fc"), "CoC server proof agrees with Android")
        let cocPacket = Data((0..<512).map { UInt8($0 % 251) })
        guard let cocFrame = CoCAudioFrames.encode(cocPacket) else { throw CheckFailure.invalidFixture }
        try check(cocFrame.prefix(2) == Data([2, 0]), "CoC length agrees with Android")
        var coc = CoCAudioFrames()
        coc.append(Data(cocFrame.prefix(1)))
        try check(try coc.next() == nil, "CoC tolerates a fragmented length")
        coc.append(Data(cocFrame.dropFirst().prefix(2)))
        try check(try coc.next() == nil, "CoC waits for the full sealed packet")
        coc.append(Data(cocFrame.dropFirst(3)) + cocFrame)
        try check(try coc.next() == cocPacket, "CoC reassembles the first sealed packet")
        try check(try coc.next() == cocPacket, "CoC reads the next frame from the same chunk")
        try check(try coc.next() == nil, "CoC consumes both frames")
        coc.append(Data([2, 1]))
        try reject("invalid CoC frame size") { _ = try coc.next() }
        try check(iPhoneAudio.open(laterPacket) == audioPayload, "Android audio opens on iOS after a gap")
        try check(iPhoneAudio.open(try hex(vector.a2cAudio0)) == nil, "Older audio sequence is rejected")
        try check(iPhoneAudio.open(laterPacket) == nil, "Replayed audio is rejected")
        var androidAudio = try AudioSeal(key: audioKey, outgoing: AudioSeal.androidToIPhone,
                                         incoming: AudioSeal.iPhoneToAndroid)
        try check(try androidAudio.seal(audioPayload) == hex(vector.a2cAudio0), "Audio directions use separate nonces")
        let singleNotification = try androidAudio.seal(hex("0002aabbcc"))
        var pairedAudio = try AudioSeal(key: audioKey)
        let pair = pairedAudio.open(singleNotification).flatMap(AudioSeal.splitPair)
        try check(pair?.0 == Data([0xaa, 0xbb]) && pair?.1 == Data([0xcc]), "iOS separates both 20 ms frames")
        for malformed in ["0000aabb", "0002aabb", "0003aabb", "0001aa"] {
            try check(try AudioSeal.splitPair(hex(malformed)) == nil, "iOS rejects an invalid audio pair")
        }
        var lan = try LanAudioProof(key: audioKey)
        let probe = try lan.packet(time: 1_000, echo: 0)
        try check(try probe == hex("060500000000e7389dbffab8ef0fb434879184f60650b2c45e82535cf4d20b7f5a20c042c99f"),
                  "iPhone Wi-Fi probe agrees with Android")
        let reply = try hex("06050000000047376eefd1b3f4fc392608bf64c0b988961d7a3622090d663aea13a69cc6279a")
        var tamperedReply = reply
        tamperedReply[tamperedReply.index(before: tamperedReply.endIndex)] ^= 1
        try check(lan.read(tamperedReply) == nil, "Tampered Wi-Fi proof is rejected")
        let openedReply = lan.read(reply)
        try check(openedReply?.time == 2_900 && openedReply?.echo == 1_000, "Android Wi-Fi proof opens on iPhone")
        try check(lan.read(reply) == nil && lan.read(probe) == nil, "Wi-Fi proofs reject replays and reflections")
        try check(LanAudioProof.fresh(100, now: 749) && !LanAudioProof.fresh(100, now: 750),
                  "Wi-Fi round-trip proof expires at 650 ms")
        let stale = RelayCall(id: "past", address: "1", date: 1, state: .active, simulated: nil)
        let current = RelayCall(id: "current", address: "2", date: 2, state: .active, simulated: nil)
        let message = RelaySMS(id: "sms", address: "1", body: "test", date: 1, direction: "in")
        var withLine = message
        withLine.sim = 43
        let restoredLine = try JSONDecoder().decode(RelaySMS.self, from: JSONEncoder().encode(withLine))
        try check(restoredLine.sim == 43, "Incoming SMS retains the sender subscription")
        var lineHistory = RelayData()
        _ = lineHistory.mergeSMS([restoredLine], cursor: nil, more: false)
        _ = lineHistory.mergeSMS([message], cursor: nil, more: false)
        try check(lineHistory.messages.first?.sim == 43, "A legacy SMS copy preserves the known line")
        let contact = RelayContact(id: "contact", name: "Test", numbers: ["1"])
        var data = RelayData(messages: [message], calls: [current, stale], contacts: [contact])
        try check(data.endCalls(except: current.id) && data.calls.map(\.state) == [.active, .ended], "Only the current call remains active")
        data.favoriteContacts = [contact.favoriteKey]
        data.smsLocal = SMSLocal(overrides: [message.id: false], pending: [message.id], mirrorRead: true)
        data.smsCursor = "1:1"
        let phoneContact = RelayContact(id: "iphone:local", name: "On this iPhone", numbers: ["3"])
        var importedFromPhone = data
        importedFromPhone.importDeviceContacts([phoneContact, phoneContact])
        let localOnly = importedFromPhone.deviceContactsOnly()
        try check(localOnly.visibleContacts.map(\.name) == [phoneContact.name] && localOnly.messages.isEmpty,
                  "Importing a phone contact is idempotent and keeps it when Sender data is removed")
        try check(localOnly.contactsIncludingDeviceSuggestions([phoneContact]).count == 1,
                  "A saved phone contact does not duplicate the live suggestion")

        let now = Date(timeIntervalSince1970: 1_000)
        let boundCode = RelayPasscode(id: "bound", sender: "Sender", body: "Code 123456\n@Example.com #123456",
                                      plainCode: nil, receivedAt: now, now: now)
        try check(boundCode?.code == "123456" && boundCode?.domain == "example.com",
                  "Only the explicit SMS domain is eligible for a direct suggestion")
        let plain = RelayPasscode(id: "plain", sender: "Sender", body: "Code 123456",
                                  plainCode: "123456", receivedAt: now, now: now)
        try check(plain?.code == "123456" && plain?.domain == nil,
                  "Unbound codes are parsed for copy actions only and are never offered through AutoFill")
        try check(boundCode?.isVisibleForAutoFill(domains: ["example.com"]) == true &&
                  boundCode?.isVisibleForAutoFill(domains: ["bank.example"]) == false &&
                  plain?.isVisibleForAutoFill(domains: ["example.com", ""]) == false,
                  "AutoFill only lists codes bound to one of the requesting service domains")
        try check(RelayPasscode(id: "old", sender: "Sender", body: "Code 123456", plainCode: "123456",
                                receivedAt: now.addingTimeInterval(-RelayPasscode.lifetime), now: now) == nil,
                  "Old synced codes cannot be offered to AutoFill")
        let earlier = now.addingTimeInterval(-1)
        let previousBound = RelayPasscode(id: "old-bound", sender: "Another Sender",
                                          body: "@example.com #111111", plainCode: nil, receivedAt: earlier, now: now)
        let previousPlain = RelayPasscode(id: "old-plain", sender: "Old contact name", senderAddress: "1313",
                                          body: "Code 111111", plainCode: "111111", receivedAt: earlier, now: now)
        let latestPlain = RelayPasscode(id: "new-plain", sender: "Sender", senderAddress: "1313",
                                        body: "Code 654321", plainCode: "654321", receivedAt: now, now: now)
        let otherPlain = RelayPasscode(id: "other-plain", sender: "Sender", senderAddress: "1414",
                                       body: "Code 222222", plainCode: "222222", receivedAt: earlier, now: now)
        let latest = RelayPasscode.latestBySource([previousBound, previousPlain, otherPlain, boundCode, latestPlain].compactMap { $0 })
        try check(latest.map(\.id) == ["bound", "new-plain", "other-plain"],
                  "AutoFill keeps the newest code for each domain or unbound sender address")
        try check(previousPlain.map { old in !latest.contains { $0.matchesSelection(old) } } == true &&
                  latestPlain.map { current in latest.contains { $0.matchesSelection(current) } } == true,
                  "A tap on an outdated code cannot silently fill its replacement")
        for text in ["@example.com #۱۲۳۴۵۶", "@example.com #١٢٣٤٥٦"] {
            let code = RelayPasscode(id: "digits", sender: "Sender", body: text,
                                     plainCode: nil, receivedAt: now, now: now)
            try check(code?.domain == "example.com" && code?.code == "123456" &&
                      SMSCode.extract(text) == code?.code, "Copy and AutoFill agree on decimal digits")
        }

        let kept = data.keepingHistory().keepingHistory()
        let keptInbox = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(kept))
        try check(keptInbox.messages == [message] && keptInbox.visibleContacts.map(\.name) == [contact.name] &&
                  keptInbox.recentCalls.map(\.state) == [.ended, .ended],
                  "Retained rows stay in the normal inbox across a relaunch without duplicates")
        try check(keptInbox.visibleContacts.first.map(keptInbox.isFavorite) == true &&
                  keptInbox.unread(message) && keptInbox.smsCursor == nil && keptInbox.smsLocal?.pending.isEmpty == true,
                  "Retaining the inbox keeps local favorites and unread state without the previous Sender's sync state")

        var newLink = keptInbox
        let liveMessage = RelaySMS(id: "new-sms", address: "9", body: "New sender", date: 3, direction: "in", row: 1)
        let liveContact = RelayContact(id: contact.id, name: "Another contact", numbers: ["9"])
        newLink.mergeSMS([liveMessage], cursor: "3:1", more: false)
        newLink.replaceContacts([liveContact])
        try check(newLink.visibleContacts.count == 2 && newLink.visibleContacts.contains(liveContact),
                  "A new Sender may reuse a contact ID without replacing a kept contact")
        let separateContact = RelayContact(id: "separate", name: contact.name, numbers: contact.numbers)
        newLink.replaceContacts([contact, separateContact])
        try check(newLink.visibleContacts.count == 2 && newLink.messages.count == 2,
                  "Sync deduplicates the kept contact and preserves distinct contacts with the same details")
        newLink = newLink.withoutSenderData()
        try check(newLink.messages == [message] && newLink.visibleContacts.map(\.name) == [contact.name],
                  "Revoking a new Sender drops only its data")
        if let localContact = newLink.visibleContacts.first {
            try check(newLink.deleteContact(localContact.favoriteKey) && newLink.visibleContacts.isEmpty,
                      "The regular contact list can delete a kept contact")
        }

        func ringing(_ id: String, date: Double) -> RelayCall {
            RelayCall(id: id, address: "1234567", date: date, state: .ringing, simulated: nil)
        }
        let unanswered = ringing("unanswered", date: 3)
        let declined = ringing("declined", date: 4)
        let interrupted = ringing("interrupted", date: 5)
        data.update(unanswered)
        data.update(unanswered.ended)
        data.update(unanswered.ended)
        data.update(declined)
        try check(data.declineRingingCall(declined.id), "A local decline is recorded while the call is ringing")
        data.update(declined.ended)
        data.update(interrupted)
        try check(data.endCalls(matching: interrupted.id), "A disconnected call is closed locally")
        data.update(current)
        data.update(ringing(current.id, date: current.date))
        data.update(current.ended)
        let restoredCalls = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(data))
        try check(restoredCalls.missedCalls.map(\.id) == [unanswered.id],
                  "Only an observed unanswered call is offered for callback after restoring the history")

        let answered = RelayCall(id: "answered", address: "1000001", date: 22_000, state: .ended,
                                 simulated: false, direction: "in")
        let importedAnswer = RelayCall(id: "imported", address: answered.address, date: answered.date, state: .ended,
                                       simulated: nil, direction: "in")
        let outgoingCall = RelayCall(id: "outgoing", address: "1000002", date: 23_000, state: .ended,
                                     simulated: nil, direction: "out")
        var widgetCalls = RelayData(calls: [answered, outgoingCall], importedCalls: [importedAnswer, unanswered.ended])
        try check(widgetCalls.newIncomingCalls.isEmpty, "Previously stored calls do not become new on upgrade")
        widgetCalls.callsViewedAt = Date(timeIntervalSince1970: 10)
        try check(widgetCalls.newIncomingCalls.map(\.id) == [importedAnswer.id],
                  "Only the new incoming call is counted and its import is deduplicated")
        widgetCalls.callsViewedAt = answered.timestamp
        let widgetCallsRestored = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(widgetCalls))
        try check(widgetCallsRestored.newIncomingCalls.isEmpty, "Viewing Calls clears the widget count across launches")

        let incomingCall = try JSONDecoder().decode(RelayCall.self, from: Data(
            #"{"id":"test","address":"","date":1000,"state":"ringing","sim":43}"#.utf8))
        let lines = RelaySIMRoutes(lines: [.init(id: 5, label: "SIM 1", calls: true),
                                           .init(id: 43, label: "SIM 2 · Work", calls: true)],
                                  call_default: 5, sms_default: nil, configured: nil, call_selection_required: nil)
        try check(lines.incomingLabel(sim: incomingCall.sim, incoming: true) == "SIM 2 · Work" &&
                  lines.incomingLabel(sim: 43, incoming: false) == nil &&
                  lines.incomingLabel(sim: 2, incoming: true) == nil && lines.incomingLabel(sim: nil, incoming: true) == nil,
                  "Only the reported incoming subscription can select a SIM label")
        let incoming = RelaySMS(id: "incoming", address: "1234567", body: "New", date: 1_000,
                                direction: "in", read: false)
        let pictured = RelayContact(id: "photo", name: "Alex", numbers: ["+989121234567"], photo: "sample")
        let duplicate = RelayContact(id: "duplicate", name: "Alex", numbers: ["09121234567"])
        let unnamed = RelayContact(id: "unnamed", name: "", numbers: ["1234567"], photo: "another")
        let directory = RelayContactIndex(RelayData(contacts: [pictured, duplicate, unnamed],
                                                    smsLocal: SMSLocal(senderCountry: "IR")))
        try check(directory.contact(for: "۰۹۱۲۱۲۳۴۵۶۷") == pictured && directory.contact(for: "1234567") == unnamed,
                  "Directory aliases keep the photo, even with a duplicate row or an empty name")
        let refreshedDirectory = RelayContactIndex(RelayData(contacts: [duplicate]))
        try check(refreshedDirectory.contact(for: "09121234567")?.photo == nil,
                  "A removed photo does not persist in a refreshed directory")
        var smsData = RelayData()
        try check(smsData.receiveSMS(incoming), "A live SMS enters local history")
        smsData.mergeSMS([RelaySMS(id: incoming.id, address: incoming.address, body: incoming.body,
                                  date: incoming.date, direction: "in", row: 1, read: true)], cursor: nil, more: false)
        try check(smsData.unreadIncomingMessageCount == 0, "A new arrival follows its Android provider row")
        let window = SMSPosition(date: 1_000, row: 1)...SMSPosition(date: 1_000, row: 1)
        smsData.applySMSReadWindow(window, unreadRows: [1])
        try check(smsData.notificationBadgeCount == 1, "Marking unread on Android restores the badge")
        var mirrored = smsData
        mirrored.smsLocal = SMSLocal(overrides: [incoming.id: false], mirrorRead: true)
        mirrored.applySMSReadWindow(window, unreadRows: [])
        try check(mirrored.notificationBadgeCount == 0 && mirrored.smsLocal?.overrides.isEmpty == true,
                  "Opening a live arrival on Android clears an old unread override")
        mirrored.smsLocal = SMSLocal(overrides: [incoming.id: true], pending: [incoming.id], mirrorRead: true)
        mirrored.applySMSReadWindow(window, unreadRows: [1])
        try check(mirrored.notificationBadgeCount == 0 && mirrored.smsLocal?.pending == [incoming.id],
                  "An offline read stays pending across a stale provider snapshot")
        mirrored.smsLocal?.pending = []
        mirrored.applySMSReadWindow(window, unreadRows: [1])
        try check(mirrored.notificationBadgeCount == 1, "Later Android edits win after acknowledgement")
        var archiveInbox = mirrored.keepingHistory()
        archiveInbox.applySMSReadWindow(window, unreadRows: [])
        try check(archiveInbox.unreadIncomingMessageCount == 1, "A reused row cannot modify retained history")
        mirrored.smsLocal = SMSLocal(overrides: [incoming.id: true])
        mirrored.applySMSReadWindow(window, unreadRows: [1])
        try check(mirrored.unreadIncomingMessageCount == 0, "Local-only read changes survive a refresh")
        let secondIncoming = RelaySMS(id: "another", address: incoming.address, body: "Second",
                                      date: 1_000, direction: "in", row: 2, read: false)
        var twoSMS = smsData
        try check(twoSMS.receiveSMS(secondIncoming), "A second unread message enters the thread")
        let indexed = SMSInbox(messages: twoSMS.messages, settings: twoSMS.smsLocal)
        try check(indexed?.threads.first?.unreadCount == 2, "The conversation counts both unread messages")
        twoSMS.applySMSReadWindow(window, unreadRows: [])
        try check(twoSMS.notificationBadgeCount == 1 && indexed?.messages(for: incoming.address, in: twoSMS) == nil,
                  "Read boundaries include the row number and a stale index is ignored")
        let refreshed = SMSInbox(messages: twoSMS.messages, settings: twoSMS.smsLocal)
        try check(refreshed?.threads.first?.unreadCount == 1 &&
                  refreshed?.messages(for: incoming.address, in: twoSMS) == twoSMS.messages,
                  "A refreshed thread keeps its messages and exact count")
        let sent = RelaySMS(id: "provider", address: incoming.address, body: "Reply", date: 2_000, direction: "out")
        try check(smsData.receiveSMS(sent), "A confirmed send is recorded before the provider sync")
        try check(smsData.unreadIncomingMessageCount == 1, "The widget counts the unread incoming message")
        var widgetMessages = smsData
        widgetMessages.smsLocal = SMSLocal(overrides: [incoming.id: true, sent.id: false])
        try check(widgetMessages.unreadIncomingMessageCount == 0, "Reading the incoming message clears the widget count")
        var badge = smsData
        badge.calls = [answered, outgoingCall]
        badge.callsViewedAt = .distantPast
        badge.update(unanswered)
        badge.update(unanswered.ended)
        try check(badge.notificationBadgeCount == 2, "The app badge counts an unread SMS and missed call")
        badge.smsLocal = SMSLocal(overrides: [incoming.id: true])
        try check(badge.notificationBadgeCount == 1, "Reading SMS leaves only the missed call")
        badge.callsViewedAt = .now
        try check(badge.notificationBadgeCount == 0, "Viewing Calls clears the missed-call badge")
        let provider = RelaySMS(id: "provider", address: sent.address, body: sent.body, date: 2_500, direction: "out", row: 2)
        var deleted = smsData
        var local = deleted.smsLocal ?? SMSLocal()
        local.delete([sent.id])
        deleted.smsLocal = local
        deleted.messages.removeAll { $0.id == sent.id }
        let separate = RelaySMS(id: "separate", address: sent.address, body: sent.body, date: provider.date, direction: "out")
        deleted.mergeSMS([provider, separate], cursor: nil, more: false)
        try check(!deleted.messages.contains(provider) && deleted.messages.contains(separate),
                  "A locally deleted message stays deleted without hiding another SMS with the same text")
        smsData.mergeSMS([provider], cursor: nil, more: false)
        try check(smsData.messages.filter { $0.direction == "out" } == [provider], "A provider row replaces only its local send")

        let fallback = RelaySMS(id: "sent:receipt", address: "123-4567", body: sent.body, date: 2_000, direction: "out")
        var fallbackInbox = RelayData(messages: [fallback], smsLocal: SMSLocal(overrides: [fallback.id: false]))
        fallbackInbox.mergeSMS([provider], cursor: "2500:2", more: true)
        try check(fallbackInbox.messages.map(\.id) == [provider.id] && fallbackInbox.unread(fallbackInbox.messages[0]),
                  "A provider row replaces a receipt without an ID and keeps its unread state")
        let secondFallback = RelaySMS(id: "sent:second", address: sent.address, body: sent.body, date: 2_510, direction: "out")
        fallbackInbox.receiveSMS(secondFallback)
        fallbackInbox.mergeSMS([provider], cursor: "2500:2", more: false)
        try check(fallbackInbox.messages.count == 2, "A repeated page cannot consume a second identical send")
        let secondProvider = RelaySMS(id: "provider2", address: sent.address, body: sent.body, date: 2_520, direction: "out", row: 3)
        fallbackInbox.receiveSMS(secondProvider)
        try check(fallbackInbox.reconcileSentSMS() && Set(fallbackInbox.messages.map(\.id)) == [provider.id, secondProvider.id],
                  "A synced row can arrive before its send receipt")

        var liveDelivery = RelayData()
        liveDelivery.mergeSMS([incoming], cursor: "1000:1", more: true)
        try check(!liveDelivery.receiveSMS(incoming) && liveDelivery.recordSMSAlert(incoming.id) != nil,
                  "A live notification can be issued for a message that was already imported")
        liveDelivery.mergeSMS([incoming], cursor: "1000:1", more: false)
        liveDelivery = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(liveDelivery))
        try check(liveDelivery.recordSMSAlert(incoming.id) == nil,
                  "A page replay and cold restore preserve the single notification")

        let liveCall = RelayCall(id: "live", address: "1234567", date: 10_000, state: .ended, simulated: nil,
                                 direction: "out")
        let generation = UUID()
        let journal = RelayLiveCalls(generation: generation, calls: [liveCall])
        var journalBase = RelayData(smsCursor: "100:1")
        journal.restore(in: &journalBase)
        try check(journalBase.calls.isEmpty, "A legacy cache without a generation ignores newer journal files")
        journalBase.callJournalGeneration = generation
        journal.restore(in: &journalBase)
        try check(journalBase.calls == [liveCall] && journalBase.smsCursor == "100:1",
                  "Restoring live calls does not change the durable SMS cursor")
        var readState = SMSLocal()
        readState.overrides["read"] = true
        var readBase = RelayData(smsCursor: "100:1")
        readBase.callJournalGeneration = generation
        RelayLiveCalls(generation: generation, calls: [], smsLocal: readState).restore(in: &readBase)
        try check(readBase.smsLocal == readState, "Read changes saved in the journal survive a restart")
        journal.restore(in: &readBase)
        try check(readBase.smsLocal == readState, "An older journal without read state keeps the saved read state")
        journalBase.calls = []
        journalBase.callJournalGeneration = UUID()
        journal.restore(in: &journalBase)
        try check(journalBase.calls.isEmpty, "A stale journal cannot resurrect a call removed in a full commit")
        let imported = RelayCall(id: "history:42", address: "1234567", date: 5_000, state: .ended, simulated: nil,
                                 direction: "out", duration: 30)
        var history = RelayData(calls: [liveCall], importedCalls: [imported])
        try check(history.recentCalls == [imported], "The imported entry supplies call direction and duration without duplicating live history")
        var keptHistory = history.keepingHistory()
        keptHistory.replaceImportedCalls([imported])
        try check(keptHistory.recentCalls.map(\.duration) == [imported.duration],
                  "Keeping imported calls preserves duration and does not duplicate the next sync")
        try check(keptHistory.deleteCalls(Set(keptHistory.recentCalls.map(\.id))) && keptHistory.recentCalls.isEmpty,
                  "Deleting a kept call also removes any matching synced copy")
        try check(history.deleteCalls([imported.id]) && history.recentCalls.isEmpty &&
                  history.deletedCallIDs?.contains(liveCall.id) == true, "Deleting an imported call also removes its live copy")
        var pendingHistory = RelayData(calls: [liveCall])
        try check(pendingHistory.deleteCalls([liveCall.id]), "A live call can be deleted before its provider record arrives")
        pendingHistory.replaceImportedCalls([imported])
        try check(pendingHistory.recentCalls.isEmpty && pendingHistory.deletedCallIDs?.contains(imported.id) == true,
                  "A later call-log sync cannot restore the deleted call")
        let otherImported = RelayCall(id: "history:44", address: imported.address, date: 7_000, state: .ended,
                                      simulated: nil, direction: "out")
        var ambiguousHistory = RelayData(calls: [liveCall])
        _ = ambiguousHistory.deleteCalls([liveCall.id])
        ambiguousHistory.replaceImportedCalls([imported, otherImported])
        try check(ambiguousHistory.recentCalls.count == 2, "Two possible provider calls are preserved")

        for (disposition, label) in [("rejected", "Declined"), ("blocked", "Blocked")] {
            let item = Data("""
                {"id":"history:43","address":"","date":1000,"state":"ended","direction":"in","disposition":"\(disposition)"}
                """.utf8)
            let call = try JSONDecoder().decode(RelayCall.self, from: item)
            let decoded = try JSONDecoder().decode(RelayCall.self, from: JSONEncoder().encode(call))
            try check(decoded.historyLabel == label && RelayData(importedCalls: [decoded]).missedCalls.isEmpty,
                      "Declined and blocked calls retain their display state through a cache round trip")
            var liveDisposition = RelayData(calls: [ringing(call.id, date: call.date)])
            liveDisposition.update(decoded)
            try check(liveDisposition.missedCalls.isEmpty,
                      "An explicit declined or blocked disposition is not treated as a missed call")
        }

        let oldCache = Data(#"{"messages":[],"calls":[],"contacts":[]}"#.utf8)
        var activity = try JSONDecoder().decode(RelayData.self, from: oldCache)
        activity.replaceContacts([contact])
        activity.favoriteContacts = [contact.favoriteKey]
        activity.update(stale.ended)
        activity.update(current)
        try check(activity.deleteContact(contact.favoriteKey) && activity.deleteCalls([stale.id, current.id]),
                  "Delete removes the contact and the finished call")
        activity = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(activity))
        activity.replaceContacts([contact])
        activity.update(stale.ended)
        try check(activity.contacts.isEmpty && activity.favoriteContacts?.isEmpty == true && activity.calls == [current],
                  "Deleted records stay gone after restore and replay while the active call stays")
        for text in ["OTP:482913", "PIN:482913", "کد:۴۸۲۹۱۳", "رمز:٤٨٢٩١٣"] {
            precondition(SMSCode.extract(text) == "482913")
        }
        for text in ["Your postcode is 482913", "Your shipping number is 482913", "Your verification code is +482913",
                     "Code costs $ 482913", "Loved “OTP:482913”", "Code 482013 or 182401"] {
            precondition(SMSCode.extract(text) == nil)
        }
        let persianCodes = [
            "دیجی‌کالا\nکد تأیید ورود شما به دیجی‌کالا: \u{200F}۰۴۸۲۹\nاعتبار کد: ۱۲۰ ثانیه",
            "اسنپ\nكد فعال‌سازي：\n٠٤٨٢٩\nاعتبار تا ۱۲۰ ثانیه",
            "Snapp!\n04829",
            "۰۴۸۲۹\nدیجی‌کالا",
            "رمز یک‌بارمصرف: ۰۴۸۲۹\nشناسه درخواست: ۹۸۷۶۵",
            "کدِ اعتبارسنجی: ۰۴۸۲۹\n@snapp",
            "کد ورود: ۰۴۸۲۹\n@digikala.com #۰۴۸۲۹"
        ]
        let delivered = Date(timeIntervalSince1970: 60)
        for sms in persianCodes {
            try check(SMSCode.copyable(sms, receivedAt: delivered, now: delivered.addingTimeInterval(7199)) == "04829",
                      "Persian login and service templates prefer the labeled code and preserve leading zeros")
            try check(SMSCode.copyable(sms, receivedAt: delivered, now: delivered.addingTimeInterval(7200)) == nil,
                      "Persian copy actions expire after two hours")
        }
        for sms in ["دیجی‌کالا\nکد تخفیف: ۰۴۸۲۹", "اسنپ\nکد پیگیری: ۰۴۸۲۹",
                    "کد تایید: 04829\nکد تایید: 92567", "اسنپ\n۰۴۸۲۹ تومان",
                    "کد تایید: 04829\n@invalid #04829"] {
            try check(SMSCode.extract(sms) == nil, "Persian marketing, tracking and ambiguous codes are ignored")
        }
        try check((0..<3).allSatisfy { SMSImportCheckpoint.canDefer(historicalPage: true, unsavedPages: $0) } &&
                  !SMSImportCheckpoint.canDefer(historicalPage: true, unsavedPages: 3) &&
                  !SMSImportCheckpoint.canDefer(historicalPage: false, unsavedPages: 0),
                  "Only historical pages can wait, and only three at a time")
        let reactionText = "Line 1\nسلام"
        precondition(SMSReaction.like.message(quoting: reactionText) == "Liked “Line 1\nسلام”")
        for reaction in SMSReaction.allCases {
            let parsed = SMSReaction.parse(reaction.message(quoting: reactionText))
            precondition(parsed?.0 == reaction && parsed?.1 == reactionText)
        }
        precondition(SMSReaction.parse("Liked “hello” later") == nil)
        let olderReactionTarget = RelaySMS(id: "older-reacted", address: "1234567", body: reactionText, date: 1_000,
                                           direction: "in")
        let newerReactionTarget = RelaySMS(id: "newer-repeated", address: "1234567", body: reactionText, date: 2_000,
                                           direction: "in")
        let reactionBody = SMSReaction.like.message(quoting: reactionText)
        let localReaction = RelaySMS(id: "sent:reaction", address: "1234567", body: reactionBody, date: 3_000,
                                     direction: "out", reactionTargetID: olderReactionTarget.id)
        let providerBody = "Liked \"Line 1\r\nسلام\""
        let providerReaction = RelaySMS(id: "provider-reaction", address: "1234567", body: providerBody, date: 3_100,
                                        direction: "out", row: 3)
        try check(SMSReaction.targets(in: [olderReactionTarget, newerReactionTarget, localReaction]) ==
                  [localReaction.id: olderReactionTarget.id], "Identical SMS bodies do not retarget a local reaction")
        try check(SMSReaction.targets(in: [olderReactionTarget, newerReactionTarget, providerReaction]).isEmpty,
                  "An ambiguous old reaction does not guess the newest matching message")
        try check(SMSReaction.targets(in: [olderReactionTarget, providerReaction]) == [providerReaction.id: olderReactionTarget.id],
                  "A legacy reaction with straight quotes and CRLF attaches to its unambiguous original")
        var reactionInbox = RelayData(messages: [localReaction, newerReactionTarget, olderReactionTarget])
        reactionInbox.mergeSMS([providerReaction], cursor: nil, more: false)
        reactionInbox = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(reactionInbox))
        reactionInbox.mergeSMS([providerReaction], cursor: nil, more: false)
        try check(reactionInbox.messages.count == 3 &&
                  SMSReaction.targets(in: Array(reactionInbox.messages.reversed())) ==
                  [providerReaction.id: olderReactionTarget.id],
                  "Provider reconciliation and a second sync preserve the selected reaction without a duplicate SMS row")
        try check(SMSInbox(messages: reactionInbox.messages, settings: nil)?.threads.first?.latest.id == newerReactionTarget.id,
                  "An attached reaction does not replace the conversation's SMS preview")
        let threadKey = reactionInbox.threadKey(olderReactionTarget.address)
        let threadSnapshot = SMSConversation(data: reactionInbox, key: threadKey, messageID: nil,
                                             outgoing: nil, canStore: false)
        try check(threadSnapshot.ids.contains(providerReaction.id) &&
                  !threadSnapshot.rows.contains(where: { $0.id == providerReaction.id }) &&
                  threadSnapshot.rows.first(where: { $0.id == olderReactionTarget.id })?.reactions.count == 1,
                  "A cached conversation retains the read ID of an attached reaction")
        let linkedSnapshot = SMSConversation(data: reactionInbox, key: threadKey, messageID: providerReaction.id,
                                             outgoing: nil, canStore: false)
        try check(linkedSnapshot.rows.contains(where: { $0.id == providerReaction.id }),
                  "Opening a linked reaction exposes its own message")
        let deleteRequest = SMSDeleteRequest(id: "delete-test", items: [.init(id: "sms", row: 9)])
        let deleteJSON = try JSONSerialization.jsonObject(with: JSONEncoder().encode(deleteRequest)) as? [String: Any]
        precondition(deleteJSON?["type"] as? String == "sms_delete")
        precondition((deleteJSON?["items"] as? [[String: Any]])?.first?["row"] as? Int == 9)

        let suite = "ezcall.sms-tone-check.\(UUID().uuidString)"
        guard let preferences = UserDefaults(suiteName: suite) else { throw CheckFailure.invalidFixture }
        defer { preferences.removePersistentDomain(forName: suite) }
        try check(SMSAlertTone.selected(in: preferences).fileName == nil, "Existing installs use the system sound")
        let toneFiles = Set(SMSAlertTone.allCases.compactMap(\.fileName))
        try check(toneFiles.count == SMSAlertTone.allCases.count - 1, "Each custom SMS tone has its own sound file")
        for tone in SMSAlertTone.allCases {
            preferences.set(tone.rawValue, forKey: SMSAlertTone.preference)
            try check(SMSAlertTone.selected(in: preferences) == tone, "Stored values select their SMS tone")
        }
        preferences.set(SMSAlertTone.system.rawValue, forKey: SMSAlertTone.preference)
        try check(SMSAlertTone.selected(in: preferences).fileName == nil, "The user can return to the system sound")
        preferences.set("unknown-tone", forKey: SMSAlertTone.preference)
        try check(SMSAlertTone.selected(in: preferences).fileName == nil, "Unknown tones fall back to the system sound")

        let oldSMSLocal = Data(#"{"overrides":{},"pending":[],"deleted":[],"muted":[],"blocked":[],"mirrorRead":false}"#.utf8)
        var settings = try JSONDecoder().decode(SMSLocal.self, from: oldSMSLocal)
        settings.togglePin(message.address)
        settings.muted.insert(message.address)
        settings = try JSONDecoder().decode(SMSLocal.self, from: JSONEncoder().encode(settings))
        try check(settings.pinned == [message.address] && settings.muted == [message.address],
                  "Pin and mute settings survive a cold restore")
        settings.togglePin(message.address)
        let outgoing = RelaySMS(id: "outgoing", address: message.address, body: "sent", date: 2, direction: "out")
        settings.overrides[outgoing.id] = false
        try check(settings.pinned == nil && settings.unread(outgoing), "An outgoing-only thread can be marked unread")
        settings.delete([message.id, outgoing.id])
        activity.smsLocal = settings
        activity.mergeSMS([message, outgoing], cursor: "2:2", more: false)
        try check(activity.messages.isEmpty && !activity.receiveSMS(message) && settings.overrides.isEmpty,
                  "A deleted conversation stays gone across sync and live replay")
        var inbox = try JSONDecoder().decode(RelayData.self, from: oldCache)
        let multipart = RelaySMS(id: "multipart", address: "synthetic", body: ["Test ", "message"].joined(),
                                 date: 101, direction: "in")
        try check(inbox.receiveSMS(message), "Live SMS can arrive during the initial import")
        inbox.mergeSMS([message], cursor: "1:1", more: true)
        try check(inbox.smsImportComplete == nil, "A partial page does not complete the import")
        let cachedInbox = try JSONEncoder().encode(inbox)
        let nextHistoricalPage = RelaySMS(id: "history-next", address: "synthetic", body: "Historical page",
                                          date: 50, direction: "in")
        try check(SMSImportCheckpoint.canDefer(historicalPage: true, unsavedPages: 0),
                  "An intermediate history page can remain in memory")
        inbox.mergeSMS([nextHistoricalPage], cursor: "50:2", more: true)
        let inMemoryInbox = inbox
        inbox = try JSONDecoder().decode(RelayData.self, from: cachedInbox)
        try check(inbox.smsCursor == "1:1" && inbox.messages == [message], "Cold restore preserves both rows and their import cursor")
        inbox.mergeSMS([nextHistoricalPage], cursor: "50:2", more: true)
        try check(inbox.messages == inMemoryInbox.messages && inbox.smsCursor == inMemoryInbox.smsCursor,
                  "Replaying a deferred page from the durable cursor restores the same inbox")
        inbox.mergeSMS([multipart], cursor: "101:3", more: false)
        try check(!inbox.receiveSMS(multipart), "Live delivery and catch-up deduplicate the same message")
        inbox.mergeSMS([], cursor: "101:3", more: false)
        try check(inbox.messages == [multipart, nextHistoricalPage, message] && inbox.smsImportComplete == true,
                  "An empty update keeps the local history and completed import")
        let older = (0..<501).map {
            RelaySMS(id: "older-\($0)", address: "1", body: "test", date: 0, direction: "in")
        }
        inbox.mergeSMS(older, cursor: nil, more: false)
        try check(inbox.messages.count == 504, "An import retains more than 500 messages")
        var inboxSettings = SMSLocal()
        inboxSettings.pinned = ["SYNTHETIC"]
        inboxSettings.muted = ["SYNTHETIC"]
        inboxSettings.blocked = ["1"]
        inboxSettings.overrides[nextHistoricalPage.id] = false
        let summaries = SMSInbox(messages: inbox.messages, settings: inboxSettings)
        let firstThread = summaries?.threads.first
        try check(firstThread?.latest.id == multipart.id && firstThread?.unread == true && firstThread?.muted == true,
                  "The pinned summary preserves its latest message and older unread state")
        try check(summaries?.threads.first(where: { $0.id == "1" })?.blocked == true,
                  "Blocked conversations are flagged independently of paging")
        try check(summaries?.matching("historical page", name: { $0 }) == ["synthetic"],
                  "Inbox search finds a match in an older message outside the preview")
        inbox.clearSMS()
        try check(inbox.messages.isEmpty && inbox.smsCursor == nil && inbox.smsImportComplete == nil,
                  "Revocation clears the inbox and import metadata")
        try replayScenario(using: SecureLink(secret: secret, clientKey: client, response: response))
        print("iOS wire fixture passed")
    }

    private static func replayScenario(using session: SecureLink) throws {
        let decoder = JSONDecoder()
        let fixture = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[2]))
        let events = try decoder.decode([ScenarioEvent].self, from: fixture)
        var link = session
        var reader = FrameReader()
        var stored = RelayData()
        var syncID: String?
        var contacts: [RelayContact] = []
        var messages: [RelaySMS] = []
        var callStates: [RelayCall.State] = []
        var requests: [String] = []
        for event in events {
            let payload = Data(event.json.utf8)
            let ciphertext = try hex(event.sealed)
            if event.from == "receiver" {
                try check(try link.seal(payload) == ciphertext, "iPhone requests match Android's wire contract")
                requests.append(try decoder.decode(ScenarioEnvelope.self, from: payload).type)
                continue
            }
            try check(event.from == "sender", "Scenario direction is valid")
            let framed = try RelayWire.frame(ciphertext)
            var received: [Data] = []
            for offset in stride(from: 0, to: framed.count, by: 20) {
                received += try reader.read(Data(framed.dropFirst(offset).prefix(20)))
            }
            try check(received == [ciphertext], "Fragmented scenario delivers one authenticated event")
            let data = try link.open(ciphertext)
            try check(data == payload, "Sender event matches its declared payload")
            try reject("replay of a scenario event") { _ = try link.open(ciphertext) }
            let envelope = try decoder.decode(ScenarioEnvelope.self, from: data)
            switch envelope.type {
            case "ready": break
            case "sync_begin": syncID = envelope.id
            case "contacts_batch", "sms_batch", "sync_end":
                try check(syncID != nil && envelope.id == syncID, "Snapshot replies share the request identity")
                switch envelope.type {
                case "contacts_batch": contacts += try decoder.decode(Batch<RelayContact>.self, from: data).items
                case "sms_batch": messages += try decoder.decode(Batch<RelaySMS>.self, from: data).items
                default:
                    stored.replaceContacts(contacts)
                    stored.mergeSMS(messages, cursor: envelope.smsCursor, more: false)
                    syncID = nil
                }
            case "call":
                let call = try decoder.decode(RelayCall.self, from: data)
                stored.update(call)
                callStates.append(call.state)
            case "sms":
                let message = try decoder.decode(RelaySMS.self, from: data)
                try check(!stored.receiveSMS(message), "Live SMS after sync deduplicates the synthetic item")
            default: throw CheckFailure.invalidFixture
            }
        }
        try check(requests == ["ready", "sync", "call_answer", "call_end"], "Receiver sends the expected request sequence")
        try check(stored.contacts.map(\.name) == ["QA contact"] && stored.messages.map(\.id) == ["fixture-sms"] &&
                  stored.smsCursor == "1700000001000:1" && stored.smsImportComplete == true,
                  "Completed sync retains one contact, one SMS, and the cursor")
        try check(callStates == [.ringing, .active, .ended] && stored.calls.map(\.state) == [.ended] &&
                  stored.missedCalls.isEmpty, "Answered synthetic call ends without a missed-call entry")
    }

    private static func checkReceiverAuditChanges() throws {
        try check(RelayWire.readyCapabilities["ping_reply"] == "1" &&
                  RelayWire.readyCapabilities["sms_tombstones"] == "1", "Every ready template advertises both new capabilities")
        try check(RelayWire.readyCapabilities["lan_audio_dial"] == "1" &&
                  RelayWire.compactReady["lan_audio_dial"] == "1", "Outgoing Wi-Fi preparation survives reconnects")
        let compactReady = try JSONEncoder().encode(RelayWire.compactReady)
        let fullReady = try JSONEncoder().encode(RelayWire.readyCapabilities)
        try check(RelayWire.readyCapabilities["call_end_ack"] == "1" && compactReady.count < fullReady.count / 2,
                  "An existing authenticated connection can send a short ready message")
        #if EZCALL_LIBOPUS
        let expectedLibOpus: String? = "1"
        #else
        let expectedLibOpus: String? = nil
        #endif
        try check(RelayWire.readyCapabilities["libopus_downlink"] == expectedLibOpus &&
                  RelayWire.compactReady["libopus_downlink"] == expectedLibOpus,
                  "Both ready messages advertise the bundled decoder only when present")
        try check(relayEndAllowed(nil) && relayEndAllowed(true) && !relayEndAllowed(false),
                  "Only an explicit end denial keeps a call from ending on the Receiver")

        let iranian = ["09121234567", "+989121234567", "+9809121234567", "۰۰۹۸۰۹۱۲۱۲۳۴۵۶۷"]
        let messagesIR = iranian.enumerated().map { index, number in
            RelaySMS(id: "m-\(index)", address: number, body: "test", date: Double(index),
                     direction: index == 0 ? "out" : "in", read: false)
        }
        let preferencesIR = SMSLocal(muted: [iranian[0]], blocked: [iranian[2]], senderCountry: "IR", pinned: [iranian[3]])
        let inboxIR = SMSInbox(messages: messagesIR, settings: preferencesIR)
        let threadIR = inboxIR?.threads.first
        try check(inboxIR?.threads.count == 1 && threadIR?.id == iranian[1] && threadIR?.latest.id == "m-3" &&
                  threadIR?.muted == true && threadIR?.blocked == true && threadIR?.pinned == true &&
                  threadIR?.unread == true, "Iranian SMS aliases share one thread and legacy settings")
        try check(inboxIR?.matching(iranian[0], name: { $0 }) == [iranian[1]], "Local number finds international thread")
        try check(smsDestination(iranian[2]) == iranian[1] && smsDestination(iranian[0]) == iranian[0],
                  "Repair redundant international trunk prefix without rewriting local destinations")
        var callsIR = RelayData()
        callsIR.smsLocal = preferencesIR
        callsIR.calls = [RelayCall(id: "live", address: iranian[0], date: 1_000, state: .ended, simulated: nil, direction: "in")]
        callsIR.importedCalls = [RelayCall(id: "history:1", address: iranian[2], date: 1_010, state: .ended,
                                          simulated: nil, direction: "in")]
        try check(callsIR.senderRecentCalls.map { $0.id } == ["history:1"], "Match the same call across Iranian number formats")
        callsIR.importedCalls?[0].direction = "out"
        try check(callsIR.senderRecentCalls.count == 2, "Keep distinct calls with opposite directions")
        let rawAddress = "+1 (202) 555-0100"
        let canonical = "+12025550100"
        var settings = SMSLocal(muted: [rawAddress], blocked: ["0012025550100"], pinned: ["+۱۲۰۲۵۵۵۰۱۰۰"])
        try check(settings.isMuted(canonical) && settings.isBlocked(canonical) && settings.isPinned(canonical),
                  "Legacy thread settings follow separator, digit and international-prefix changes")
        settings.normalizeThreadSettings()
        settings.blocked.remove(canonical)
        try check(!settings.isBlocked(rawAddress) && settings.isMuted(rawAddress), "Unblocking one alias clears the setting for the thread")

        let id = String(repeating: "a", count: 64)
        let otherID = String(repeating: "b", count: 64)
        let keptID = String(repeating: "c", count: 64)
        let message = RelaySMS(id: id, address: rawAddress, body: "Code", date: 1_000, direction: "in", row: 1, read: false)
        let oldMessage = RelaySMS(id: keptID, address: rawAddress, body: "Older Sender", date: 500, direction: "in", row: 1)
        var inbox = RelayData()
        inbox.keepHistory(from: RelayData(messages: [oldMessage]))
        let retained = inbox.keptMessageIDs ?? []
        precondition(retained == [keptID] && inbox.receiveSMS(message))
        inbox.smsLocal = SMSLocal(overrides: [id: true], pending: [id])
        let raw = Data(#"{"ids":["\#(id)","\#(otherID)"]}"#.utf8)
        let batch = try JSONDecoder().decode(SMSTombstones.Batch.self, from: raw)
        let legacyResult = try JSONDecoder().decode(SMSDeleteResult.self,
            from: Data(#"{"id":"request","applied":["\#(id)"]}"#.utf8))
        try check(legacyResult.applied == [id] && legacyResult.rows == nil && batch.rows == nil,
                  "An older Sender may omit row qualifiers from a deletion result or snapshot")
        var staged = SMSTombstones()
        try check(staged.add(batch.ids), "A valid deletion batch stages provider IDs")
        try check(!staged.add([id.uppercased()]) && !staged.add(Array(repeating: id, count: 101)) &&
                  !staged.add(["sent:temporary"]), "Invalid or oversized deletion batches do not alter the stage")
        try check(inbox.messages.contains(message), "Staging does not change the inbox")
        inbox.applySenderSMSDeletions(staged.ids.union(retained))
        inbox.mergeSMS([message], cursor: nil, more: false)
        try check(Set(inbox.messages.map(\.id)) == retained && inbox.smsLocal?.overrides[id] == nil &&
                  inbox.smsLocal?.pending.contains(id) == false && inbox.smsLocal?.deleted.contains(otherID) == true,
                  "Committing clears read state and prevents replay while retaining the previous Sender's copies")
        var full = SMSTombstones()
        for _ in 0..<50 { precondition(full.add(Array(repeating: id, count: 100))) }
        try check(!full.add([id]), "The aggregate cap applies even to duplicate IDs")

        let variant = RelaySMS(id: otherID, address: rawAddress, body: "Code", date: 1_000, direction: "in", row: 1)
        let otherSIM = RelaySMS(id: id, address: rawAddress, body: "Code", date: 1_000, direction: "in", row: 2)
        let withAlias = SMSTombstones.Receipt(id: otherID, row: 1, legacy: id)
        let primary = SMSTombstones.Receipt(id: id, row: 2, legacy: id)
        var upgraded = RelayData(messages: [message], smsLocal: SMSLocal(overrides: [id: true], pending: [id]))
        try check(!staged.add([id], rows: [withAlias]), "Unexpected receipt IDs cannot qualify a deletion")
        try check(upgraded.applySenderSMSDeletions([otherID], rows: [withAlias]) == [id, otherID],
                  "Deleting a secondary SIM message removes its cached alias on the exact row")
        upgraded = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(upgraded))
        upgraded.mergeSMS([message, otherSIM], cursor: nil, more: false)
        try check(upgraded.messages == [otherSIM], "A replay cannot restore the deleted row or hide the surviving SIM")
        var survived = RelayData(messages: [message], smsLocal: SMSLocal(overrides: [id: true], pending: [id]))
        try check(survived.applySenderSMSDeletions([id], rows: [primary]).isEmpty,
                  "Deleting the primary SIM never removes a different cached row with the same digest")
        try check(survived.mergeSMS([variant], cursor: nil, more: false) == [id] &&
                  survived.messages.map(\.id) == [otherID] && survived.smsLocal?.pending == [otherID],
                  "The surviving legacy row adopts its current identity without a duplicate or lost read change")

        let now = Date(timeIntervalSince1970: 10_000)
        let date = now.addingTimeInterval(60)
        guard let schedule = SMSScheduleRequest.create(address: rawAddress, body: "Text", date: date, sim: nil, now: now)
        else { throw CheckFailure.invalidFixture }
        let retry = SMSScheduleRequest.create(address: canonical, body: "Text", date: date, sim: nil, now: now)
        let differentSIM = SMSScheduleRequest.create(address: canonical, body: "Text", date: date, sim: 2, now: now)
        let packet = try JSONSerialization.jsonObject(with: JSONEncoder().encode(schedule)) as? [String: Any]
        try check(schedule.id == retry?.id && schedule.id != differentSIM?.id &&
                  packet?["type"] as? String == "sms_schedule" && packet?["sim"] == nil &&
                  packet?["at"] as? Int == 10_060_000, "Identical schedule retries reuse their ID and default SIM is omitted")
        try check(SMSScheduleRequest.create(address: canonical, body: "Text", date: now, sim: nil, now: now) == nil,
                  "Scheduling requires a future time")

        let domain = "@example.com #A1B2C"
        let embedded = "@example.com #A1B2C %embedded.example"
        try check(SMSCode.extract(domain) == "A1B2C" && SMSCode.extract(embedded) == "A1B2C" &&
                  SMSCode.extract("@example.com #A1B2C %malformed") == nil, "Copy Code recognizes only valid origin-bound messages")
        for (text, code) in [("OTP: 482913", "482913"), (domain, "A1B2C"), (embedded, "A1B2C")] {
            try check(SMSCode.copyable(text, receivedAt: now, now: now) == code &&
                      SMSCode.copyable(text, receivedAt: now, now: now.addingTimeInterval(7_199)) == code,
                      "Copy Code works from receipt until just before two hours")
            try check(SMSCode.copyable(text, receivedAt: now, now: now.addingTimeInterval(7_200)) == nil &&
                      SMSCode.copyable(text, receivedAt: now, now: now.addingTimeInterval(7_201)) == nil &&
                      SMSCode.copyable(text, receivedAt: now, now: now.addingTimeInterval(-1)) == nil,
                      "Copy Code is unavailable at the two-hour boundary, later, and before receipt")
        }
        try check(RelayPasscode(id: id, sender: "Sender", body: embedded, plainCode: "A1B2C",
                                receivedAt: now, now: now) == nil, "Copy support does not bypass the embedded-origin AutoFill gate")

        let first = RelayContact(id: "first", name: "First", numbers: [canonical])
        let second = RelayContact(id: "second", name: "Second", numbers: ["+12025550101"])
        var selection = ContactImportSelection()
        selection.toggleAll()
        try check(!selection.allSelected && selection.selected.isEmpty, "Empty contact lists have no bulk selection")
        selection.add([first, second], select: false)
        selection.select(first.id, true)
        selection.toggleAll()
        try check(selection.allSelected && selection.selected == [first, second], "Select All keeps the individual selection and adds the rest")
        selection.toggleAll()
        selection.add([second, second], select: true)
        try check(selection.selected == [second] && selection.candidates.count == 2, "Deselect All clears selection and the manual picker deduplicates")
    }

    private static func checkSmsLAN() throws {
        var link = try SecureLink(smsLanKey: Data((0..<32).map(UInt8.init)))
        let proof = try link.seal(Data())
        try check(try proof == hex("030000000000000000e719baa724504ea770569117be3e6a42"),
                  "SMS LAN client proof agrees with Android")
        let message = try hex("0300000000000000002b6d52ef7c0aad79ea1a7efe1992dd68545034a02f81dcdbd38820036f")
        try check(try link.open(message) == Data("synthetic SMS".utf8), "SMS LAN payload agrees with Android")
        try reject("SMS LAN replay") { _ = try link.open(message) }

        let originalCursor = "1000:20"
        let completion = Data(#"{"type":"sync_end","smsCursor":"2000:21"}"#.utf8)
        var progress = try SmsLanProgress(frames: 3)
        try progress.recordFrame()
        try progress.recordFrame()
        try progress.recordCompletion(completion)
        let cursorAfterDrop = try progress.committablePayload.map {
            try JSONDecoder().decode(ScenarioEnvelope.self, from: $0).smsCursor
        } ?? originalCursor
        try check(cursorAfterDrop == originalCursor, "Dropping the LAN page leaves the retry at the previous cursor")
        try progress.recordFrame()
        try check(progress.committablePayload == completion, "All LAN frames and the BLE end release the page")
        try reject("SMS LAN extra frame") { try progress.recordFrame() }
        var framesFirst = try SmsLanProgress(frames: 1)
        try framesFirst.recordFrame()
        try check(framesFirst.committablePayload == nil, "LAN frames alone cannot commit")
        try framesFirst.recordCompletion(completion)
        try check(framesFirst.committablePayload == completion, "Late BLE end can commit a complete LAN page")
    }

    private static func check(_ condition: @autoclosure () throws -> Bool, _ label: String) throws {
        guard try condition() else { throw CheckFailure.failed(label) }
    }

    private static func reject(_ label: String, _ run: () throws -> Void) throws {
        do { try run() } catch { return }
        throw CheckFailure.expectedRejection(label)
    }

    private static func hex(_ string: String) throws -> Data {
        let bytes = Array(string.utf8)
        guard bytes.count.isMultiple(of: 2) else { throw CheckFailure.invalidFixture }
        var output = Data()
        for position in stride(from: 0, to: bytes.count, by: 2) {
            let pair = String(decoding: bytes[position..<(position + 2)], as: UTF8.self)
            guard let byte = UInt8(pair, radix: 16) else { throw CheckFailure.invalidFixture }
            output.append(byte)
        }
        return output
    }
}

