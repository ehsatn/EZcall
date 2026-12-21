import AppIntents
import Contacts
import Foundation
import Intents
import UIKit

enum SiriDestination: Equatable {
    case call, message, missedCalls
    case search(String)
    case confirmCallback(String)
}

struct EzcallSiriShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: CallThroughAndroidIntent(),
            phrases: ["Android call in \(.applicationName)"],
            shortTitle: "Call Through Android",
            systemImageName: "phone.fill"
        )
        AppShortcut(
            intent: SendAndroidSMSIntent(),
            phrases: ["Android SMS in \(.applicationName)", "Send a text with \(.applicationName)", "Send an SMS with \(.applicationName)"],
            shortTitle: "Send Android SMS",
            systemImageName: "message.fill"
        )
        AppShortcut(
            intent: ChooseCallRecipientIntent(),
            phrases: ["Make a call with \(.applicationName)"],
            shortTitle: "Choose Who to Call",
            systemImageName: "person.crop.circle"
        )
        AppShortcut(
            intent: ComposeAndroidSMSIntent(),
            phrases: ["Send a message with \(.applicationName)"],
            shortTitle: "New Message",
            systemImageName: "square.and.pencil"
        )
        AppShortcut(
            intent: ShowMissedCallsIntent(),
            phrases: ["Show my missed calls in \(.applicationName)"],
            shortTitle: "Missed Calls",
            systemImageName: "phone.arrow.down.left"
        )
        AppShortcut(
            intent: CallBackMissedCallIntent(),
            phrases: ["Call back my last missed call with \(.applicationName)"],
            shortTitle: "Call Back Last Missed Call",
            systemImageName: "phone.arrow.up.right"
        )
        AppShortcut(
            intent: CheckAndroidConnectionIntent(),
            phrases: ["Check my Android connection with \(.applicationName)"],
            shortTitle: "Test Connection",
            systemImageName: "antenna.radiowaves.left.and.right"
        )
        AppShortcut(
            intent: FindContactIntent(),
            phrases: ["Find \(\.$contact) in \(.applicationName)", "Find a contact in \(.applicationName)"],
            shortTitle: "Find Contact",
            systemImageName: "magnifyingglass"
        )
    }
}

struct ShowMissedCallsIntent: AppIntent {
    static let title: LocalizedStringResource = "Missed Calls"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @MainActor
    func perform() async throws -> some IntentResult {
        RelayController.shared.siriDestination = .missedCalls
        return .result()
    }
}

struct CallBackMissedCallIntent: AppIntent {
    static let title: LocalizedStringResource = "Call Back Last Missed Call"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let relay = RelayController.shared
        await relay.waitUntilVaultReady()
        guard let call = relay.data.missedCalls.first else {
            return .result(dialog: "EasyCall hasn’t recorded any missed calls yet.")
        }
        guard let number = siriPhoneNumber(call.address) else {
            return .result(dialog: "This recent call doesn’t have a phone number.")
        }
        if #available(iOS 18, *) {
            let caller = relay.contactName(for: number).map { "\($0), \(number)" } ?? number
            try await requestConfirmation(dialog: "Call back \(caller)?")
        } else {
            _ = try await connectedSiriRelay()
            relay.siriDestination = .confirmCallback(number)
            return .result(dialog: "Confirm the phone number in EasyCall.")
        }
        _ = try await connectedSiriRelay()
        guard relay.canDial else {
            return .result(dialog: "Allow call control in ezcall on Android.")
        }
        guard relay.activeCall == nil, relay.phoneCall == nil else {
            return .result(dialog: "Finish your current call first.")
        }
        try Task.checkCancellation()
        return .result(dialog: dialThroughSiri(relay, number: number))
    }
}

struct CheckAndroidConnectionIntent: AppIntent {
    static let title: LocalizedStringResource = "Test Connection"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        let relay = RelayController.shared
        relay.start()
        await relay.waitUntilVaultReady()
        relay.testConnection()
        while relay.testing {
            try await Task.sleep(for: .milliseconds(200))
        }
        guard let result = relay.testResult else {
            return .result(dialog: "Android didn’t respond. Move the phones closer and try again.")
        }
        return .result(dialog: IntentDialog(LocalizedStringResource(String.LocalizationValue(result))))
    }
}

struct SiriContact: AppEntity {
    static let typeDisplayRepresentation = TypeDisplayRepresentation(name: "Contact")
    static let defaultQuery = SiriContactQuery()

    let id: String
    let name: String

    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(name)") }
}

struct SiriContactQuery: EntityStringQuery {
    func entities(for identifiers: [String]) async throws -> [SiriContact] {
        let names = await contacts()
        let indexed = Dictionary(names.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        return identifiers.compactMap { indexed[$0] }
    }

    func entities(matching string: String) async throws -> [SiriContact] {
        await contacts().filter { $0.name.localizedStandardContains(string) }
    }

    func suggestedEntities() async throws -> [SiriContact] { await contacts() }

    @MainActor
    private func contacts() async -> [SiriContact] {
        guard UIApplication.shared.isProtectedDataAvailable else { return [] }
        let relay = RelayController.shared
        await relay.waitUntilVaultReady()
        guard relay.isPaired else { return [] }
        let local = await fetchPhoneContacts()
        guard relay.isPaired, UIApplication.shared.isProtectedDataAvailable else { return [] }
        return (local + relay.data.contacts).compactMap { contact in
            let name = contact.name.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !name.isEmpty, !contact.numbers.isEmpty else { return nil }
            return SiriContact(id: contact.id, name: name)
        }
    }
}

struct FindContactIntent: AppIntent {
    static let title: LocalizedStringResource = "Find Contact"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @Parameter(title: "Contact", requestValueDialog: "Which contact would you like to find?")
    var contact: SiriContact

    @MainActor
    func perform() async throws -> some IntentResult {
        RelayController.shared.siriDestination = .search(contact.name)
        return .result()
    }
}

struct ChooseCallRecipientIntent: AppIntent {
    static let title: LocalizedStringResource = "Choose Who to Call"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        RelayController.shared.siriDestination = .call
        return .result(dialog: "Choose a contact to call in EasyCall.")
    }
}

struct ComposeAndroidSMSIntent: AppIntent {
    static let title: LocalizedStringResource = "New Message"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        RelayController.shared.siriDestination = .message
        return .result(dialog: "Choose a recipient and write your message in EasyCall.")
    }
}

struct CallThroughAndroidIntent: AppIntent {
    static let title: LocalizedStringResource = "Call Through Android"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @Parameter(title: "Recipient", mode: .phone, requestValueDialog: "Who would you like to call?")
    var recipient: IntentPerson

    static var parameterSummary: some ParameterSummary {
        Summary("Call \(\.$recipient) through Android")
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        guard let number = siriPhoneNumber(recipient, minimumDigits: 1) else {
            return .result(dialog: "Choose a phone number to call.")
        }
        let relay = try await connectedSiriRelay()
        guard relay.canDial else {
            return .result(dialog: "Allow call control in ezcall on Android.")
        }
        guard relay.activeCall == nil, relay.phoneCall == nil else {
            return .result(dialog: "Finish your current call first.")
        }
        try Task.checkCancellation()
        return .result(dialog: dialThroughSiri(relay, number: number))
    }
}

@MainActor
private func dialThroughSiri(_ relay: RelayController, number: String) -> IntentDialog {
    guard !relay.hasPendingDial else { return "Finish your current call first." }
    if let routes = relay.senderStatus?.sim_routes, !routes.canUseCallDefault,
       !routes.requiresCallChoice(alwaysAsk: false) {
        return IntentDialog(LocalizedStringResource("Set the default calling SIM in Settings on the sending Android phone."))
    }
    let needsWarning = relay.needsHandsetAudioWarning
    let needsMicrophone = relay.audioMode == .twoWay && RelayMicrophonePermission.current != .granted
    relay.dial(number)
    if relay.dialSIMChoice != nil { return "Choose the SIM in EasyCall to continue." }
    if needsWarning { return "Confirm the call in EasyCall. You may need to use the Android phone for audio." }
    if needsMicrophone { return "Allow microphone access in iPhone Settings to make calls." }
    return "Call requested through Android."
}

struct SendAndroidSMSIntent: AppIntent {
    static let title: LocalizedStringResource = "Send Android SMS"
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26, *) static var supportedModes: IntentModes { .foreground }

    @Parameter(title: "Recipient", mode: .phone, requestValueDialog: "Who would you like to text?")
    var recipient: IntentPerson

    @Parameter(title: "Message", requestValueDialog: "What should the message say?")
    var message: String

    static var parameterSummary: some ParameterSummary {
        Summary("Send \(\.$message) to \(\.$recipient) through Android")
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        guard let number = siriPhoneNumber(recipient, minimumDigits: 7) else {
            return .result(dialog: "Choose a valid phone number for the SMS.")
        }
        guard !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, message.utf8.count <= 1_024 else {
            return .result(dialog: "Enter a message of up to 1,024 bytes.")
        }
        guard try await $message.requestConfirmation(for: message, dialog: "Send this SMS to \(number) from Android? \(message)") else {
            return .result(dialog: "SMS canceled.")
        }
        let relay = try await connectedSiriRelay()
        guard relay.canSendSMS else {
            return .result(dialog: "Turn on Send SMS in ezcall on the sending phone.")
        }
        guard !relay.sendingSMS else {
            return .result(dialog: "EasyCall is already sending an SMS. Try again when it finishes.")
        }
        try Task.checkCancellation()
        let result = await withCheckedContinuation { (continuation: CheckedContinuation<(Bool, String)?, Never>) in
            let request = relay.sendSMS(to: number, body: message) { sent, detail in
                continuation.resume(returning: (sent, detail))
            }
            if request == nil { continuation.resume(returning: nil) }
        }
        guard let (sent, detail) = result else {
            return .result(dialog: "EasyCall couldn’t start sending this SMS. Check the recipient and try again in EasyCall.")
        }
        return sent
            ? .result(dialog: "SMS sent from Android.")
            : .result(dialog: IntentDialog(LocalizedStringResource(String.LocalizationValue(detail))))
    }
}

private func siriPhoneNumber(_ person: IntentPerson, minimumDigits: Int) -> String? {
    guard let handle = person.handle, case let .phoneNumber(raw) = handle.value else { return nil }
    return siriPhoneNumber(raw, minimumDigits: minimumDigits)
}

private func siriPhoneNumber(_ raw: String, minimumDigits: Int = 1) -> String? {
    let formatting = CharacterSet(charactersIn: "-().").union(.whitespaces)
    let number = raw.components(separatedBy: formatting).joined()
    let digits = number.hasPrefix("+") ? number.dropFirst() : number[...]
    guard (minimumDigits...15).contains(digits.count),
          digits.unicodeScalars.allSatisfy(CharacterSet.decimalDigits.contains) else { return nil }
    return DialLink.number(from: number)
}

final class SiriCallHandler: NSObject, INStartCallIntentHandling {
    func resolveContacts(for intent: INStartCallIntent,
                         with completion: @escaping @Sendable ([INStartCallContactResolutionResult]) -> Void) {
        let contacts = intent.contacts ?? []
        guard !contacts.isEmpty else {
            completion([intent.callRecordToCallBack == nil ? .needsValue() : .notRequired()])
            return
        }
        guard contacts.count == 1, let person = contacts.first else {
            completion(contacts.map { _ in .unsupported() })
            return
        }

        let siriMatches = person.siriMatches ?? []
        let people = siriMatches.isEmpty ? [person] : siriMatches
        var seen = Set<String>()
        let matches = people.flatMap(callablePeople).filter {
            guard let number = phoneNumber($0) else { return false }
            return seen.insert(DialLink.addressKey(number, country: "")).inserted
        }
        switch matches.count {
        case 0: completion([.unsupported()])
        case 1: completion([.success(with: matches[0])])
        default: completion([.disambiguation(with: matches)])
        }
    }

    func resolveCallCapability(for intent: INStartCallIntent,
                               with completion: @escaping @Sendable (INStartCallCallCapabilityResolutionResult) -> Void) {
        completion(intent.callCapability == .videoCall ? .unsupported() : .success(with: .audioCall))
    }

    func handle(intent: INStartCallIntent, completion: @escaping @Sendable (INStartCallIntentResponse) -> Void) {
        guard intent.callCapability != .videoCall, intent.destinationType != .voicemail,
              intent.destinationType != .emergency else {
            completion(.init(code: .failure, userActivity: nil))
            return
        }
        let contacts = intent.contacts?.isEmpty == false ? intent.contacts : intent.callRecordToCallBack?.participants
        guard let contacts, contacts.count == 1, let person = contacts.first, phoneNumber(person) != nil else {
            completion(.init(code: .failureContactNotSupportedByApp, userActivity: nil))
            return
        }
        // Siri supplies the intent in the user activity handled by EzcallApp.
        completion(.init(code: .continueInApp, userActivity: nil))
    }

    private func phoneNumber(_ person: INPerson) -> String? {
        guard let handle = person.personHandle, handle.type == .phoneNumber, let value = handle.value else { return nil }
        return siriPhoneNumber(value)
    }

    private func callablePeople(_ person: INPerson) -> [INPerson] {
        if phoneNumber(person) != nil { return [person] }
        let status = CNContactStore.authorizationStatus(for: .contacts)
        if status != .authorized {
            guard #available(iOS 18, *), status == .limited else { return [] }
        }
        guard let identifier = person.contactIdentifier,
              let contact = try? CNContactStore().unifiedContact(
                  withIdentifier: identifier, keysToFetch: [CNContactPhoneNumbersKey as NSString]
              ) else { return [] }
        return contact.phoneNumbers.compactMap { entry in
            guard let number = siriPhoneNumber(entry.value.stringValue) else { return nil }
            let label = entry.label.map { CNLabeledValue<CNPhoneNumber>.localizedString(forLabel: $0) }
            let displayName = label.map { "\(person.displayName) · \($0)" } ?? "\(person.displayName) · \(number)"
            return INPerson(personHandle: INPersonHandle(value: number, type: .phoneNumber),
                            nameComponents: person.nameComponents, displayName: displayName, image: nil,
                            contactIdentifier: identifier, customIdentifier: nil)
        }
    }
}

private struct SiriRelayError: Error, CustomLocalizedStringResourceConvertible {
    let localizedStringResource: LocalizedStringResource
}

@MainActor
private func connectedSiriRelay() async throws -> RelayController {
    if await IOSUpdatePolicy.requiresUpdateForExternalAction() {
        throw SiriRelayError(localizedStringResource: "Update EasyCall in the App Store to continue.")
    }
    let relay = RelayController.shared
    relay.start()
    await relay.waitUntilVaultReady()
    guard relay.isPaired else {
        throw SiriRelayError(localizedStringResource: "Link your Android to EasyCall first.")
    }
    let deadline = ContinuousClock.now + .seconds(12)
    while relay.status != .connected || !relay.receivedCapabilities || relay.awaitingSIMStatus {
        switch relay.status {
        case .bluetoothOff, .denied, .unsupported, .unavailable:
            throw SiriRelayError(localizedStringResource: "Check Bluetooth in EasyCall and try again.")
        default:
            guard ContinuousClock.now < deadline else {
                throw SiriRelayError(localizedStringResource: "EasyCall couldn’t connect to your Android.")
            }
            try await Task.sleep(for: .milliseconds(200))
        }
    }
    if IOSUpdatePolicy.requiresCachedUpdate {
        throw SiriRelayError(localizedStringResource: "Update EasyCall in the App Store to continue.")
    }
    return relay
}
