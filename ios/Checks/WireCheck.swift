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
    static func main() throws {
        guard CommandLine.arguments.count == 3 else { throw CheckFailure.invalidFixture }
        let raw = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
        let vector = try JSONDecoder().decode(Vector.self, from: raw)
        guard let secret = RelayWire.pairingSecret(vector.qr) else { throw CheckFailure.invalidFixture }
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
        try check(RelayWire.pairingSecret(vector.qr + "=") == nil, "QR parser enforces canonical Base64URL")

        let audioKey = try hex(vector.audioKey)
        let audioPayload = try hex(vector.audioPayload)
        var iPhoneAudio = try AudioSeal(key: audioKey)
        try check(try iPhoneAudio.seal(audioPayload) == hex(vector.c2aAudio0), "iOS audio packet agrees with Android")
        let laterPacket = try hex(vector.a2cAudio1)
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
        let stale = RelayCall(id: "past", address: "1", date: 1, state: .active, simulated: nil, test_audio_confirmation: nil)
        let current = RelayCall(id: "current", address: "2", date: 2, state: .active, simulated: nil, test_audio_confirmation: nil)
        let message = RelaySMS(id: "sms", address: "1", body: "test", date: 1, direction: "in")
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
                  "An unbound code is available only in the picker")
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
        try check(latest.first { $0.source == previousPlain?.source }?.code == "654321",
                  "An opened picker can resolve a replacement code from the selected sender")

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
            RelayCall(id: id, address: "1234567", date: date, state: .ringing, simulated: nil, test_audio_confirmation: nil)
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
                                 simulated: false, test_audio_confirmation: nil, direction: "in")
        let importedAnswer = RelayCall(id: "imported", address: answered.address, date: answered.date, state: .ended,
                                       simulated: nil, test_audio_confirmation: nil, direction: "in")
        let outgoingCall = RelayCall(id: "outgoing", address: "1000002", date: 23_000, state: .ended,
                                     simulated: nil, test_audio_confirmation: nil, direction: "out")
        var widgetCalls = RelayData(calls: [answered, outgoingCall], importedCalls: [importedAnswer, unanswered.ended])
        try check(widgetCalls.newIncomingCalls.isEmpty, "Previously stored calls do not become new on upgrade")
        widgetCalls.callsViewedAt = Date(timeIntervalSince1970: 10)
        try check(widgetCalls.newIncomingCalls.map(\.id) == [importedAnswer.id],
                  "Only the new incoming call is counted and its import is deduplicated")
        widgetCalls.callsViewedAt = answered.timestamp
        let widgetCallsRestored = try JSONDecoder().decode(RelayData.self, from: JSONEncoder().encode(widgetCalls))
        try check(widgetCallsRestored.newIncomingCalls.isEmpty, "Viewing Calls clears the widget count across launches")

        let incoming = RelaySMS(id: "incoming", address: "1234567", body: "New", date: 1_000,
                                direction: "in", read: false)
        var smsData = RelayData()
        try check(smsData.receiveSMS(incoming), "A live SMS enters local history")
        smsData.mergeSMS([RelaySMS(id: incoming.id, address: incoming.address, body: incoming.body,
                                  date: incoming.date, direction: "in", row: 1, read: true)], cursor: nil, more: false)
        try check(smsData.messages.first.map(smsData.unread) == true, "Provider status cannot clear a new arrival")
        let sent = RelaySMS(id: "provider", address: incoming.address, body: "Reply", date: 2_000, direction: "out")
        try check(smsData.receiveSMS(sent), "A confirmed send is recorded before the provider sync")
        try check(smsData.unreadIncomingMessageCount == 1, "The widget counts the unread incoming message")
        var widgetMessages = smsData
        widgetMessages.smsLocal = SMSLocal(overrides: [incoming.id: true, sent.id: false])
        try check(widgetMessages.unreadIncomingMessageCount == 0, "Reading the incoming message clears the widget count")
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
                                 test_audio_confirmation: nil, direction: "out")
        let imported = RelayCall(id: "history:42", address: "1234567", date: 9_000, state: .ended, simulated: nil,
                                 test_audio_confirmation: nil, direction: "out", duration: 30)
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

        for (disposition, label) in [("rejected", "Declined"), ("blocked", "Blocked")] {
            let item = Data("""
                {"id":"history:43","address":"","date":1000,"state":"ended","direction":"in","disposition":"\(disposition)"}
                """.utf8)
            let call = try JSONDecoder().decode(RelayCall.self, from: item)
            let decoded = try JSONDecoder().decode(RelayCall.self, from: JSONEncoder().encode(call))
            try check(decoded.historyLabel == label && RelayData(importedCalls: [decoded]).missedCalls.isEmpty,
                      "Declined and blocked calls retain their display state through a cache round trip")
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
        inbox = try JSONDecoder().decode(RelayData.self, from: cachedInbox)
        try check(inbox.smsCursor == "1:1" && inbox.messages == [message], "Cold restore preserves both rows and their import cursor")
        inbox.mergeSMS([multipart], cursor: "101:2", more: false)
        try check(!inbox.receiveSMS(multipart), "Live delivery and catch-up deduplicate the same message")
        inbox.mergeSMS([], cursor: "101:2", more: false)
        try check(inbox.messages == [multipart, message] && inbox.smsImportComplete == true,
                  "An empty update keeps the local history and completed import")
        let older = (0..<501).map {
            RelaySMS(id: "older-\($0)", address: "1", body: "test", date: 0, direction: "in")
        }
        inbox.mergeSMS(older, cursor: nil, more: false)
        try check(inbox.messages.count == 503, "An import retains more than 500 messages")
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
                try check(call.simulated == true, "Only a simulated call is replayed")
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

