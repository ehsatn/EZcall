import AuthenticationServices
import UniformTypeIdentifiers
import ActivityKit
import CallKit
import Combine
import CoreBluetooth
import CoreFoundation
import CryptoKit
import Darwin
import Foundation
import OSLog
import PushKit
import Network
import UIKit
import UserNotifications

// Give an already paired peripheral one direct retry before falling back to discovery.
// A scan alone may not deliver a second advertisement while the app is suspended.
struct SavedPeerRecovery {
    private var lastRetry: TimeInterval?
    var hasRetried: Bool { lastRetry != nil }

    mutating func retryImmediately(saved: Bool, verificationFailed: Bool, now: TimeInterval) -> Bool {
        guard saved, !verificationFailed else { return false }
        if let lastRetry, now - lastRetry < 20 { return false }
        lastRetry = now
        return true
    }
}

enum ConnectionTestStage: String, CaseIterable {
    case prerequisites, discovery, gatt, services, authentication, roundTrip = "round_trip"

    var title: String {
        switch self {
        case .prerequisites: "Phone settings"
        case .discovery: "Bluetooth discovery"
        case .gatt: "Bluetooth connection"
        case .services: "Bluetooth service"
        case .authentication: "Secure pairing"
        case .roundTrip: "Test message"
        }
    }
}

enum ConnectionTestIssue: String {
    case bluetoothOff = "bluetooth_off", permissionDenied = "permission_denied", notPaired = "not_paired", paused
    case gattFailed = "gatt_failed", servicesFailed = "services_failed", authFailed = "auth_failed"
    case linkLost = "link_lost", timeout, sendFailed = "send_failed"

    var title: String {
        switch self {
        case .bluetoothOff: "Bluetooth is off"
        case .permissionDenied: "Bluetooth permission is missing"
        case .notPaired: "No phone is paired"
        case .paused: "The connection is paused"
        case .gattFailed: "Bluetooth could not connect"
        case .servicesFailed: "The Bluetooth service did not respond"
        case .authFailed: "Secure pairing failed"
        case .linkLost: "The Bluetooth link dropped"
        case .timeout: "Timed out"
        case .sendFailed: "Could not send the test message"
        }
    }
}

struct ConnectionTestAttempt {
    let stage: ConnectionTestStage
    let issue: ConnectionTestIssue?
    let code: Int?
    let elapsedMs: Int
    let milestones: [ConnectionTestStage]
    let id: String
    let timeline: [ConnectionTestStep]
    var responder = false

    func summary(number: Int) -> String {
        let result = ezText(issue?.title ?? "Connection test passed.")
        let detail = code.map { "\(result) (\($0))" } ?? result
        return ezText("Attempt %lld · %@: %@ (%lld ms)", Int64(number), ezText(stage.title), detail, Int64(elapsedMs))
    }

    var report: [String: Any] {
        var fields: [String: Any] = ["stage": stage.rawValue, "elapsed_ms": elapsedMs,
                                    "milestones": milestones.map(\.rawValue), "attempt_id": id,
                                    "observation": responder ? "responder" : "initiator",
                                    "timeline": timeline.map(\.report)]
        fields["error"] = issue?.rawValue
        fields["status"] = code
        return fields
    }
}

struct ConnectionTestStep {
    let name: String
    let elapsedMs: Int
    let appActive: Bool
    let serviceRunning: Bool
    let issue: ConnectionTestIssue?
    let code: Int?

    var report: [String: Any] {
        var fields: [String: Any] = ["step": name, "elapsed_ms": elapsedMs,
                                    "app_active": appActive, "service_running": serviceRunning]
        fields["error"] = issue?.rawValue
        fields["status"] = code
        return fields
    }
}

private final class DiagnosticReportUpload: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

@MainActor
private final class RelayCoC: NSObject, @preconcurrency StreamDelegate {
    private let channel: CBL2CAPChannel
    private let input: InputStream
    private let output: OutputStream
    private let didBind: () -> Void
    private let onPacket: (Data) -> Void
    private let onWritable: () -> Void
    private let onClosed: (String) -> Void
    private let expectedProof: Data
    private var receivedProof = Data()
    private var incoming = CoCAudioFrames()
    private var pending: Data?
    private var pendingExpiry: ContinuousClock.Instant?
    private var offset = 0
    private var deadline: Task<Void, Never>?
    private var closed = false
    private(set) var bound = false
    var writable: Bool { bound && !closed && pending == nil && output.hasSpaceAvailable }

    init?(channel: CBL2CAPChannel, token: Data, didBind: @escaping () -> Void, onPacket: @escaping (Data) -> Void,
          onWritable: @escaping () -> Void, onClosed: @escaping (String) -> Void) {
        guard let input: InputStream = channel.inputStream, let output: OutputStream = channel.outputStream else { return nil }
        self.channel = channel
        self.input = input
        self.output = output
        self.didBind = didBind
        self.onPacket = onPacket
        self.onWritable = onWritable
        self.onClosed = onClosed
        expectedProof = RelayWire.cocBindingProof(token: token, initiator: false)
        pending = RelayWire.cocBindingProof(token: token, initiator: true)
        super.init()
        for stream in [input as Stream, output as Stream] {
            stream.delegate = self
            stream.schedule(in: .main, forMode: .common)
            stream.open()
        }
        armDeadline(.seconds(8), reason: "setup_timeout")
    }

    private func armDeadline(_ delay: Duration, reason: String) {
        deadline?.cancel()
        deadline = Task { [weak self] in
            do { try await Task.sleep(for: delay) } catch { return }
            self?.fail(reason)
        }
    }

    private func cancelDeadline() {
        deadline?.cancel()
        deadline = nil
    }

    func waitForWritable() {
        guard bound, !closed, pending == nil, !output.hasSpaceAvailable, deadline == nil else { return }
        armDeadline(.milliseconds(1200), reason: "blocked")
    }

    func stopWaitingForWritable() {
        if bound && pending == nil { cancelDeadline() }
    }

    func discardUnwrittenAudio() {
        // A partially written frame must finish to preserve the framing of the byte stream.
        guard bound, offset == 0 else { return }
        pending = nil
        pendingExpiry = nil
        stopWaitingForWritable()
    }

    func send(_ packet: Data, expires: ContinuousClock.Instant? = nil) -> Bool {
        guard writable, let frame = CoCAudioFrames.encode(packet) else { return false }
        pending = frame
        pendingExpiry = expires
        armDeadline(.milliseconds(1200), reason: "write_timeout")
        writePending()
        return !closed
    }

    func close() {
        guard !closed else { return }
        closed = true
        cancelDeadline()
        pending = nil
        receivedProof.removeAll()
        incoming = CoCAudioFrames()
        for stream in [input as Stream, output as Stream] {
            stream.delegate = nil
            stream.remove(from: .main, forMode: .common)
            stream.close()
        }
    }

    private func fail(_ reason: String) {
        guard !closed else { return }
        close()
        onClosed(reason)
    }

    private func writePending() {
        guard let pending, output.hasSpaceAvailable else { return }
        if bound, offset == 0, let pendingExpiry, pendingExpiry <= .now {
            discardUnwrittenAudio()
            return
        }
        let count = pending.withUnsafeBytes { bytes in
            output.write(bytes.bindMemory(to: UInt8.self).baseAddress!.advanced(by: offset), maxLength: pending.count - offset)
        }
        if count < 0 { fail("write"); return }
        offset += count
        if offset == pending.count {
            self.pending = nil
            pendingExpiry = nil
            offset = 0
            if bound { cancelDeadline() }
        }
    }

    private func readAvailable() {
        var buffer = [UInt8](repeating: 0, count: 1_024)
        while !closed && input.hasBytesAvailable {
            let count = input.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { fail(count == 0 ? "end" : "read"); return }
            var start = 0
            if !bound {
                start = min(count, expectedProof.count - receivedProof.count)
                receivedProof.append(contentsOf: buffer.prefix(start))
                guard receivedProof.count == expectedProof.count else { continue }
                let difference = zip(receivedProof, expectedProof).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) }
                guard difference == 0 else { fail("binding"); return }
                receivedProof.removeAll()
                bound = true
                cancelDeadline()
                didBind()
            }
            if closed { return }
            incoming.append(Data(buffer[start..<count]))
            do {
                while !closed, let packet = try incoming.next() { onPacket(packet) }
            } catch {
                fail("frame")
            }
        }
    }

    func stream(_ stream: Stream, handle event: Stream.Event) {
        guard !closed else { return }
        if event.contains(.errorOccurred) || event.contains(.endEncountered) {
            fail(event.contains(.errorOccurred) ? "stream" : "end")
        } else if event.contains(.hasBytesAvailable) {
            readAvailable()
        } else if event.contains(.hasSpaceAvailable) {
            writePending()
            if writable {
                stopWaitingForWritable()
                onWritable()
            }
        }
    }
}

@MainActor
final class RelayController: NSObject, ObservableObject {
    static let shared = RelayController()
    lazy var companion = CompanionSession { [weak self] message in
        guard let self, self.handshake == .authenticated,
              (self.phoneCall == nil || message.type == "tools_ready"), !self.acknowledgingUnpair else { return false }
        return self.send(message)
    }
    static let handsetAudioWarning = "Call Audio isn’t ready. You may not hear the call on this iPhone. Use the sending Android phone for audio."
    private static let handsetAudioWarningKey = "acknowledgedHandsetCallAudio"
    static let outgoingMicrophoneRequired = "Allow microphone access in iPhone Settings to make calls."

    enum Status: Equatable {
        case unlinked, paused, waiting, bluetoothOff, denied, unsupported
        case searching, connecting, authenticating, connected, unavailable

        var title: String {
            switch self {
            case .unlinked: "No phone linked"
            case .paused: "Disconnected"
            case .waiting: "Starting Bluetooth"
            case .bluetoothOff: "Bluetooth is off"
            case .denied: "Bluetooth access is off"
            case .unsupported: "Bluetooth LE unavailable"
            case .searching: "Looking for Android"
            case .connecting: "Connecting to Android"
            case .authenticating: "Securing the link"
            case .connected: "Connected"
            case .unavailable: "Link unavailable"
            }
        }

        var inProgress: Bool {
            [.waiting, .searching, .connecting, .authenticating].contains(self)
        }
    }

    enum AudioMode: String {
        case off = "none", listen, twoWay = "two_way"

        var title: String {
            switch self {
            case .off: "Not set up on Android"
            case .listen: "Listen only"
            case .twoWay: "Two-way"
            }
        }
    }

    private enum Handshake: Equatable { case idle, serverHello, ready, authenticated }

    typealias SimRoutes = RelaySIMRoutes

    struct SenderStatus: Decodable {
        let vpn_allowed: Bool?
        let vpn_tunnel: Bool?
        let vpn_host: String?
        let vpn_port: Int?
        let battery: Int?
        let network_allowed: Bool
        let network_ready: Bool?
        let wifi_tools: Bool?
        let wifi: Bool?
        private let hotspot: Bool?
        private let internet: Bool?
        private let internet_toggle: Bool?
        private let mobile_data: Bool?
        private let cellular_signal: Int?
        let sim_routes: SimRoutes?
        let phone_tools: PhoneToolsStatus?

        var batteryPercent: Int? { battery.flatMap { (0...100).contains($0) ? $0 : nil } }
        var hotspotEnabled: Bool? { network_allowed ? hotspot : nil }
        var internetSharingEnabled: Bool? { network_allowed ? internet : nil }
        var internetEnabled: Bool? { network_allowed ? internet_toggle : nil }
        var mobileDataEnabled: Bool? { network_allowed ? mobile_data : nil }
        var wifiEnabled: Bool? { network_allowed && wifi_tools == true ? wifi : nil }
        var phoneControls: RelayLiveState.PhoneControls {
            let tools = phone_tools
            let canReadRadios = tools?.radio_allowed == true && tools?.radio_ready == true
            return RelayLiveState.PhoneControls(internet: internetEnabled, mobileData: mobileDataEnabled,
                bluetoothTethering: canReadRadios ? tools?.bt_tether : nil,
                airplane: canReadRadios ? tools?.airplane : nil,
                finding: tools?.phone_allowed == true && tools?.find == true ? tools?.finding : nil,
                ringer: tools?.ringerEnabled)
        }
        var radioLines: [RelayLiveState.RadioLine]? {
            if let tools = phone_tools, tools.radio_allowed, let lines = tools.lines, !lines.isEmpty {
                return lines.prefix(8).map { line in
                    .init(label: line.label, signal: line.signal, networkType: line.network,
                          isDataLine: tools.data_sim == line.id)
                }
            }
            return cellular_signal.map { [.init(label: "", signal: $0, networkType: nil, isDataLine: false)] }
        }
    }

    private struct OutgoingRequest: Encodable {
        let type: String
        let id: String
        let address: String
        var body: String? = nil
        let sim: Int?
        var call: String? = nil
    }

    private enum NetworkSetting: String, Encodable {
        case internet = "internet_toggle"
        case hotspot
        case mobileData = "mobile_data"

        func value(in status: SenderStatus?) -> Bool? {
            switch self {
            case .internet: return status?.internetEnabled
            case .hotspot: return status?.hotspotEnabled
            case .mobileData: return status?.mobileDataEnabled
            }
        }
    }

    private struct NetworkChange: Encodable {
        let type = "network_set"
        let id: String
        let setting: NetworkSetting
        let enabled: Bool
    }

    private struct NetworkResult: Decodable {
        let ok: Bool
    }

    private struct Capabilities: Decodable {
        let tools_v1: Bool?
        let control: Bool
        let dial: Bool
        let end_call: Bool?
        let end_status: Bool?
        let decline_ringing: Bool?
        let call_wake: Bool?
        let compact_ready: Bool?
        let sim_phone_accounts: Bool?
        let audio: String
        let resume_call: Bool?
        let persistent_call: Bool?
        let ring_presented: Bool?
        let call_controls: Bool?
        let audio_route: Bool?
        let audio_route_v2: Bool?
        let audio_retry: Bool?
        let pezhvak: Bool?
        let audio_path: Bool?
        let active_call_id: String?
        let texts: Bool?
        let contacts: Bool?
        let call_history: Bool?
        let contact_write: Bool?
        let contact_photo: Bool?
        let send_sms: Bool?
        let incremental_sync: Bool?
        let sms_lan_v1: Bool?
        let sms_workflow: Int?
        let sms_read_write: Bool?
        let sms_read_generation: String?
        let sms_delete: Bool?
        let sms_schedule: Bool?
        let call_decline_sms: Bool?
        let sms_status: Bool?
        let sms_message_id: Bool?
        let recordings: Bool?
    }

    private struct AudioPreparation: Decodable {
        let id: String
        let key: String
        let lan_port: Int
        let lan_hosts: [String]
    }

    private struct AudioStart: Decodable {
        let id: String
        let key: String
        let uplink: Bool
        let audio_pairs: Bool?
        let audio_session: Int?
        let dtmf: Bool?
        let lan_hosts: [String]?
        let lan_port: Int?
        let lan_pcm_10: Bool?
        let lan_prepared: Bool?
        let lan_audio_keep: Bool?
        let audio_media: String?
        let audio_calibration: Bool?
        let audio_digital: Bool?
        let audio_number: Bool?
        let pezhvak_mic: Bool?
        let audio_health: Bool?
        let diagnostic_id: String?
        let libopus_downlink: Bool?
    }

    private enum CallMedia: String, Decodable { case gatt, coc, wifi }

    private struct CallResumed: Decodable {
        let id: UUID
        let audio: Bool
    }

    private struct AudioActive: Decodable {
        let id: UUID
        let audio_session: Int
        let ready_id: Int
        let mode: String
    }

    private struct CalibrationProgress: Decodable {
        let id: UUID
        let audio_session: Int
        let ready_id: Int
    }

    private struct AudioHealth: Encodable {
        let type = "audio_health"
        let id: String
        let audio_session: Int
        let ready_id: Int
        let window: Int
        let received: Bool
        let sending: Bool
        let mic_expected: Bool
        let played: Bool
    }

    private struct NumberDigit: Encodable {
        let type = "audio_number_digit"
        let id: String
        let audio_session: Int
        let ready_id: Int
        let digit: String
    }

    private struct CalibrationPlayback: Encodable {
        let type = "audio_calibration_played"
        let id: String
        let audio_session: Int
        let ready_id: Int
    }

    private struct Notice: Decodable {
        let id: String
        let message: String?
        let audio_session: Int?
    }

    private struct SMSDelivery: Decodable {
        let id: String
        let message_id: String?
        let delivered: Bool
    }

    private struct SMSResult: Decodable {
        let id: String
        let sent: Bool
        let message: String?
        let message_id: String?
    }

    private struct Header: Decodable {
        let type: String
        let sms_changed: Bool?
        let id: String?
        let diagnostic: String?
        let country: String?
    }

    private struct Batch<Row: Decodable>: Decodable {
        let items: [Row]
    }

    private struct StagedSync: Sendable {
        let id: String
        let smsCursor: String?
        var country: String?
        var started = false
        var committing = false
        var smsRevoked = false
        var contactsRevoked = false
        var callsRevoked = false
        var unreadRows: Set<Int64> = []
        var smsTombstones = SMSTombstones()
        var calls: [RelayCall] = []
        var bytes = 0
        var messages: [RelaySMS] = []
        var contacts: [RelayContact] = []
    }

    private struct SyncRequest: Encodable {
        let type = "sync"
        let contact_photo = true
        let id: String
        let watch = true
        let callHistory: Bool?
        let callHistoryLimit: Int?
        let callHistoryVersion: String?
        let smsWorkflow: Int?
        let smsCursor: String?
        let contactsVersion: String?
        let sms_lan_v1: Bool?
    }

    private struct SyncLANOffer: Decodable {
        let key: Data
        let endpoints: [LanSmsSync.Endpoint]
        let frames: Int
    }

    private struct SyncEnd: Decodable, Sendable {
        let callHistoryVersion: String?
        let smsCursor: String?
        let moreSMS: Bool?
        let smsReadFloor: String?
        let smsReadCeiling: String?
        let contactsVersion: String?
    }

    private let service = CBUUID(string: "1C79EA10-64D7-4F93-94EE-881ACB0D5E74")
    private let rx = CBUUID(string: "1C79EA11-64D7-4F93-94EE-881ACB0D5E74")
    private let receiverKeys = CBUUID(string: "1C79EA15-64D7-4F93-94EE-881ACB0D5E74")
    private var usesReceiverKeys = false
    private var controlSubscribed = false
    private let tx = CBUUID(string: "1C79EA12-64D7-4F93-94EE-881ACB0D5E74")
    private let audioRx = CBUUID(string: "1C79EA13-64D7-4F93-94EE-881ACB0D5E74")
    private let audioTx = CBUUID(string: "1C79EA14-64D7-4F93-94EE-881ACB0D5E74")
    private let decoder = JSONDecoder()
    private let logger = Logger(subsystem: "app.xcall.relay", category: "Relay")
    private let lastSyncPreference = "ezcall.lastSuccessfulSync"

    @Published private(set) var status = Status.unlinked {
        didSet { publishRelayStatus() }
    }
    @Published private(set) var isPaired = false
    @Published private(set) var isPairing = false
    private var dataRevision = 0
    @Published private(set) var smsInbox: SMSInbox?
    @Published private(set) var smsContactRevision = 0
    private var smsInboxRefresh: Task<Void, Never>?
    @Published private(set) var data = RelayData() {
        didSet {
            dataRevision &+= 1
            let countryChanged = oldValue.smsLocal?.senderCountry != data.smsLocal?.senderCountry
            let messagesChanged = countryChanged || oldValue.messages != data.messages
            if messagesChanged { cachedConversation = nil }
            let blockedChanged = oldValue.smsLocal?.blocked != data.smsLocal?.blocked
            if messagesChanged || blockedChanged || oldValue.smsLocal?.pinned != data.smsLocal?.pinned ||
                oldValue.smsLocal?.muted != data.smsLocal?.muted ||
                oldValue.smsLocal?.overrides != data.smsLocal?.overrides {
                if blockedChanged || data.messages.count < oldValue.messages.count { smsInbox = nil }
                refreshSMSInbox()
            }
            let smsActivityChanged = messagesChanged || oldValue.smsLocal?.overrides != data.smsLocal?.overrides
            let callActivityChanged = countryChanged || oldValue.calls != data.calls ||
                oldValue.importedCalls != data.importedCalls || oldValue.keptCalls != data.keptCalls ||
                oldValue.callsViewedAt != data.callsViewedAt
            if smsActivityChanged || callActivityChanged {
                activityCounts.update(from: data, sms: smsActivityChanged, calls: callActivityChanged)
                widgetActivity = WidgetConnection.ActivityCounts(unreadMessages: activityCounts.unreadMessages,
                                                                  newCalls: activityCounts.newCalls)
                updateNotificationBadge()
            }
            publishWidgetStatus()
            if oldValue.calls != data.calls || oldValue.importedCalls != data.importedCalls ||
                messagesChanged || blockedChanged {
                publishWidgetHistory()
            }
            if messagesChanged || blockedChanged {
                refreshPasscodes()
            }
        }
    }

    private func refreshSMSInbox() {
        smsInboxRefresh?.cancel()
        guard !data.messages.isEmpty else {
            smsInbox = nil
            return
        }
        let messages = data.messages
        let settings = data.smsLocal
        let worker = Task.detached(priority: .utility) { SMSInbox(messages: messages, settings: settings) }
        smsInboxRefresh = Task { [weak self] in
            let inbox = await withTaskCancellationHandler(operation: { await worker.value }, onCancel: { worker.cancel() })
            guard !Task.isCancelled, let inbox else { return }
            self?.smsInbox = inbox
        }
    }

    func searchSMSInbox(_ inbox: SMSInbox, query: String) async -> Set<String> {
        let contacts = contactIndex
        let unknown = ezText("Unknown")
        let worker = Task.detached(priority: .userInitiated) {
            inbox.matching(query) { address in
                address.isEmpty ? unknown : contacts.contact(for: address)?.name ?? address
            }
        }
        return await withTaskCancellationHandler(operation: { await worker.value }, onCancel: { worker.cancel() })
    }
    private var passcodeRefresh: Task<Void, Never>?
    private(set) var widgetActivity = WidgetConnection.ActivityCounts()
    private var allowsWidgetPreviews: Bool?
    struct PhoneCall {
        let id: UUID
        let address: String
        var connectedAt: Date?
        var endFailed = false
        var sceneID: String? = nil
    }

    @Published private(set) var phoneCall: PhoneCall? {
        didSet {
            if oldValue == nil && phoneCall != nil {
                companion.interrupt()
                armSyncDeadline()
            } else if oldValue != nil && phoneCall == nil {
                _ = after(0) { $0.resumeSyncAfterCall() }
            }
        }
    }
    @Published private(set) var activeCall: RelayCall?
    @Published private(set) var feedback: String?
    @Published private(set) var connectionTestAttempts: [ConnectionTestAttempt] = []
    @Published private(set) var peerConnectionTestAttempts: [ConnectionTestAttempt] = []
    @Published private(set) var connectionTestStage = ConnectionTestStage.discovery
    var testResult: String? {
        guard !testing else { return nil }
        return connectionTestAttempts.last?.summary(number: connectionTestAttempts.count)
    }
    @Published private(set) var syncResult: String?
    @Published private(set) var lastSyncedAt: Date?
    @Published private(set) var testing = false
    @Published private(set) var syncing = false
    @Published private(set) var incrementalSync = false
    @Published private(set) var senderStatus: SenderStatus? {
        didSet { publishRelayStatus() }
    }
    @Published private(set) var liveStatusActive = false
    private var liveStatusStorage: AnyObject?
    @available(iOS 16.2, *)
    private var liveStatusActivity: Activity<RelayActivityAttributes>? {
        get { liveStatusStorage as? Activity<RelayActivityAttributes> }
        set { liveStatusStorage = newValue }
    }
    private var liveStatusObserver: Task<Void, Never>?
    private var liveStatusUpdate: Task<Void, Never>?
    @Published private(set) var networkPending = false
    @Published private(set) var networkFailed = false
    @Published private(set) var alerts = UNAuthorizationStatus.notDetermined
    @Published private(set) var badgesDisabled = false
    @Published private(set) var openedSMSNotifications: [String] = []
    @Published private(set) var copiedSMSCodeMessageID: String?
    private var copiedSMSCodeTimer: Timer?
    private var pendingSMSCodeCopy: String?
    private var smsCodeNotificationTimer: Timer?
    @Published private(set) var callControl = false
    @Published private(set) var enhancedCalls = false
    @Published private(set) var managedCalls: [UUID: RelayCall] = [:]
    private var managedConnectedAt: [UUID: Date] = [:]
    private var takeoverID: UUID?
    private var takeoverSceneID: String?

    var availableHandsetCall: RelayCall? {
        guard enhancedCalls, phoneCall == nil else { return nil }
        return managedCalls.values.filter { $0.state == .active && $0.take == true }.min { $0.date < $1.date }
    }

    var heldRelayCall: UUID? {
        managedCalls.filter { $0.value.owned && $0.value.state == .held && $0.value.hold == true }
            .min { $0.value.date < $1.value.date }?.key
    }
    @Published private(set) var connectionPaused = UserDefaults.standard.bool(forKey: "ezcall.connectionPaused")
    @Published private(set) var canDial = false
    @Published private var senderCanEndCall: Bool?
    private var supportsEndStatus = false
    private var supportsRingingDecline = false
    private var supportsWakeProbe = false
    private var wakeProbe: UUID?
    @Published private var senderProvidesSIMStatus = false
    @Published private(set) var handsetDial: (number: String, sim: Int?, prefersSystemUI: Bool, sceneID: String?)?
    @Published private(set) var dialSIMChoice: DialSIMChoice?

    struct DialSIMChoice {
        let id = UUID()
        let number: String
        let prefersSystemUI: Bool
        let sceneID: String?
        let deadline: ContinuousClock.Instant?
    }

    var awaitingSIMStatus: Bool { senderProvidesSIMStatus && senderStatus == nil }

    var needsHandsetAudioWarning: Bool {
        audioMode != .twoWay && !UserDefaults.standard.bool(forKey: Self.handsetAudioWarningKey)
    }

    func resolveHandsetDial(continueCall: Bool) {
        guard let request = handsetDial else { return }
        handsetDial = nil
        guard continueCall else { return }
        UserDefaults.standard.set(true, forKey: Self.handsetAudioWarningKey)
        submitDial(request.number, sim: request.sim, prefersSystemUI: request.prefersSystemUI, sceneID: request.sceneID)
    }
    @Published private(set) var audioMode = AudioMode.off
    @Published private(set) var audioPath: Bool?
    @Published private(set) var callAudioActive = false
    @Published private var receivedCallTransport: RelayLiveState.CallTransport?
    private var lastWiFiAudioAt: ContinuousClock.Instant?
    @Published private(set) var callReconnecting = false
    @Published private(set) var microphone = RelayMicrophonePermission.current
    @Published private(set) var canSendSMS = false
    @Published private(set) var canDeleteSMS = false
    @Published private(set) var canScheduleSMS = false
    @Published private(set) var scheduledSMS: [ScheduledSMS]?
    @Published private(set) var smsScheduleBusy = false
    @Published private(set) var smsScheduleError: String?
    @Published private(set) var canDeclineWithSMS = false
    @Published private(set) var deletingSMS = false
    @Published private(set) var canWriteContacts = false
    @Published private(set) var contactPhotos = false
    @Published private(set) var contactWritePending = false
    @Published private(set) var sharesContacts = false
    private var contactWrite: (id: String, result: (ContactWriteStatus) -> Void)?
    private var contactWriteDeadline: Timer?
    @Published private(set) var sendingSMS = false
    @Published private(set) var smsStatus: (id: String, sent: Bool, message: String)?
    /// A pending or unconfirmed SMS that is not yet in the local history.
    @Published private(set) var outgoingSMS: OutgoingSMS? {
        didSet { cachedConversation = nil }
    }
    private var cachedConversation: (key: String, showing: String?, value: SMSConversation)?

    func conversation(key: String, showing: String?) -> SMSConversation {
        if let cachedConversation, cachedConversation.key == key, cachedConversation.showing == showing {
            return cachedConversation.value
        }
        let outgoing = outgoingSMS.map {
            RelaySMS(id: $0.id, address: $0.address, body: $0.body, date: $0.date.timeIntervalSince1970 * 1000,
                     direction: "out", reactionTargetID: $0.reactionTargetID)
        }
        let snapshot = SMSConversation(data: data, key: key, messageID: showing, outgoing: outgoing,
                                       canStore: outgoingSMS?.canStoreInHistory == true, inbox: smsInbox)
        cachedConversation = (key, showing, snapshot)
        return snapshot
    }
    /// A one-off problem the person should see now, such as a call that couldn't start.
    @Published var notice: String?
    @Published var siriDestination: SiriDestination?

    struct OutgoingSMS: Equatable {
        let id: String
        let address: String
        let body: String
        let date: Date
        let sim: Int?
        let canStoreInHistory: Bool
        var reactionTargetID: String? = nil
    }

    private var pairing: PairingRecord?
    private var pendingSecret: Data?
    private var contactIndex = RelayContactIndex(RelayData())
    private var manager: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var restoredPeripheral: CBPeripheral?
    private var resettingSubscriptions = Set<CBUUID>()
    private var cancellingConnection = false
    private static let diagnosticEventsKey = "ezcall.receiverDiagnosticEvents"

    private enum DiagnosticEvent: String {
        case disconnected = "ble_disconnected"
        case linkReset = "ble_link_reset"
        case authenticated = "ble_authenticated"
        case audioActive = "call_audio_active"
    }
    private var discoveringRelay = false
    private var discoveredRelayService: CBService?
    private var controlOutput: CBCharacteristic?
    private var audioOutput: CBCharacteristic?
    private var audioSubscriptionFailed = false
    private var writeChannel: CBCharacteristic?
    private var handshake = Handshake.idle
    private var clientKey: P256.KeyAgreement.PrivateKey?
    private var link: SecureLink?
    private var reader = FrameReader()
    private struct ControlWrite {
        let data: Data
        let pongID: String?
        let final: Bool
    }

    private var writes = [ControlWrite]()
    private var pongDelivery: [String: [String: Any]] = [:]
    private var audioDiagnosticID: String?
    private static let audioProbesKey = "ezcall.pairedAudioProbes"
    private static let connectionReportKey = "ezcall.pairedConnectionReport"
    private var writing = false
    private var pendingPairDeadline: Timer?
    private var handshakeDeadline: Timer?
    private var retryTimer: Timer?
    private var discoveryRetries = 0
    private var rejected = [UUID: Date]()
    private var savedPeerRecovery = SavedPeerRecovery()
    private var ping: (id: String, started: TimeInterval)?
    private var testDeadline: Timer?
    private var testStarted: TimeInterval = 0
    private var testAttemptID = ""
    private var testTimeline: [ConnectionTestStep] = []
    private var testMilestones: [ConnectionTestStage] = []
    private var testFailure: (ConnectionTestStage, ConnectionTestIssue, Int?)?
    private var testProfile: [String: Any] = [:]
    private var peerTestProfile: [String: Any] = [:]
    private var pendingNetworkID: String?
    private var phoneToolCommand: PhoneToolsCommand?
    @Published var phoneToolDestination: PhoneToolDestination?
    @Published var widgetHistoryIntent: WidgetConnection.HistoryAction?
    private var phoneToolDeadline: Timer?
    private var phoneToolCompletion: ((PhoneToolsResult) -> Void)?
    @Published private(set) var phoneToolPending = false
    @Published private(set) var phoneToolResult: PhoneToolsResult?
    @Published private(set) var carrierResult: PhoneToolsResult?
    var carrierPending: Bool { phoneToolCommand?.action.hasPrefix("ussd_") == true }
    @Published private(set) var carrierText: String?
    @Published private(set) var carrierSession: String?
    private var networkDeadline: Timer?
    private var networkCompletion: ((Bool) -> Void)?
    private var sync: StagedSync?
    private var syncDeadline: Timer?
    private var supportsSmsLAN = false
    private var requestedSmsLAN = false
    private var smsLANRetryAfter = ContinuousClock.now
    private var smsLAN: LanSmsSync?
    private var smsLANProgress: SmsLanProgress?
    @Published private(set) var recordingSupported = false
    @Published private(set) var recordings: [RecordingMeta] = []
    @Published private(set) var recordingsLoading = false
    @Published private(set) var recordingsError: String?
    @Published private(set) var recordingDownloadID: String?
    @Published private(set) var recordingDownloadProgress: Double?
    @Published private(set) var recordingDownloadError: String?
    @Published private(set) var recordingDownloadErrorID: String?
    private var recordingsRequestID: String?
    private var recordingsDeadline: Timer?
    private var pendingRecordingDownload: (requestID: String, meta: RecordingMeta)?
    private var recordingDownloadDeadline: Timer?
    private var recordingClient: RecordingLanClient?
    private var recordingImport: RecordingStore.Import?
    private var smsImportStartedAt: Double?
    private var needsSync = false
    private var unsavedSMSPages = 0
    private var refreshingInBackground = false
    private var initialized = false
    @Published private(set) var vaultLoading = true
    private var vaultRestoreInProgress = false
    private var vaultLoadTask: Task<Void, Never>?
    private var vaultRead = false
    private lazy var calls = CallBridge()
    private var voipRegistry: PKPushRegistry?
    private let persistQueue = DispatchQueue(label: "app.xcall.relay.persist", qos: .utility)
    private var pendingPersist: DispatchWorkItem?
    private var persistWritesInFlight = 0
    private var persistBackgroundTask = UIBackgroundTaskIdentifier.invalid
    private var notificationLanguage: EzcallLanguage?
    private var voipToken: String?
    private var pushRings = Set<UUID>()
    /// Calls already woken by a push. A later push for one of them, once it isn't live, is a duplicate or replay.
    private var handledPushCalls: [UUID] = []
    /// Ringing calls whose iPhone presentation was ended while only Android could decline them.
    private var silencedRings = Set<UUID>()
    private var pendingPushDecline: (id: UUID, deadline: ContinuousClock.Instant, sent: Bool)?
    private var pushWanted = [String: String]()
    private var pushRevocations = [String: Set<String>]()
    private var pushRegistered = [String: (token: String, date: Date)]()
    private var pushRegistration: Task<Void, Never>?
    private var outgoingDial: (id: UUID, sent: Bool, sim: Int?)?
    private var requestingOutgoingMicrophone = false
    var hasPendingDial: Bool { requestingOutgoingMicrophone || dialSIMChoice != nil || handsetDial != nil }
    private var outgoingCallIDs = Set<UUID>()
    private(set) var systemCallUIIDs = Set<UUID>()
    private var sentOutgoingCall: PhoneCall? { outgoingDial?.sent == true ? phoneCall : nil }
    private var audioChannel: CBCharacteristic?
    private var coc: RelayCoC?
    private var cocOffer: (id: String, psm: UInt16, token: Data, live: Bool, expires: ContinuousClock.Instant)?
    private var callMedia: CallMedia?
    private var pendingAudioWrites: [(packet: Data, readyAt: ContinuousClock.Instant, expires: ContinuousClock.Instant)] = []
    private var nextAudioWriteAt = ContinuousClock.now
    private var audioWriteTimer: Task<Void, Never>?
    private var mutedCoCAudioTimer: Task<Void, Never>?
    private var microphoneMuteChangedAt = ContinuousClock.now
    private var audioStreamID = UUID()
    private var digitalAudioTest = false
    @Published private(set) var numberTest = false
    @Published private(set) var pezhvakTurn: PezhvakWire.Turn? {
        didSet {
            if case .speak = pezhvakTurn { pezhvakSpeechStart = .now }
            else { pezhvakSpeechStart = nil }
        }
    }
    private var pezhvakSpeechStart: ContinuousClock.Instant?

    // Keep capture local for engine readiness. Only fresh speech after the accepted prompt may leave.
    private func permitsTestAudio(_ capturedAt: ContinuousClock.Instant) -> Bool {
        guard microphoneTest && numberTest else { return true }
        guard let start = pezhvakSpeechStart else { return false }
        return capturedAt >= start && capturedAt < start.advanced(by: .seconds(18))
    }
    @Published private(set) var pezhvakResult: [String] = []
    private var pezhvakSupported = false
    private var microphoneTest = false
    private var doctorRequest: String?
    private var doctorReply: String?
    private var doctorTimeout: Timer?

    var checkingPezhvak: Bool { doctorRequest != nil || doctorReply != nil }
    var pezhvakSummary: String {
        pezhvakResult.compactMap { code -> String? in
            switch code {
            case "CHECKING": return senderHealthText("Checking both phones…")
            case "REPAIRING": return senderHealthText("Restoring the connection and checking again…")
            case "READY": return senderHealthText("Both phones are ready for a Pezhvak test call on Sender. Speech has not been tested yet.")
            case "REPAIRED": return senderHealthText("Recovery confirmed. Start a Pezhvak call on Sender to check speech.")
            case "BUSY": return senderHealthText("A call or another test is in progress. Try again when it ends.")
            case "OFFLINE": return senderHealthText("No reply from the other phone. Check the connection on both phones.")
            case "PAUSED": return senderHealthText("This pairing is paused. Resume it in Connection.")
            case "UPDATE": return senderHealthText("Update both apps for the microphone test. The older test checks only the number exchange.")
            case "CONTROL": return senderHealthText("Enable call alerts, call control and permission to answer on Sender.")
            case "SETUP": return senderHealthText("Set up two-way call audio on Sender. Check the selected setup method.")
            case "SHIZUKU": return senderHealthText("Start Shizuku on Sender and allow EZcall to use it.")
            case "MIC": return senderHealthText("Allow microphone access on the receiving phone and check again.")
            case "MEDIA": return senderHealthText("The control link works but the audio channel is unavailable. Check the selected audio route on Sender.")
            case "UNSUPPORTED": return senderHealthText("This Sender does not support SIM call audio with this setup.")
            case "POWER": return senderHealthText("Background activity is restricted on Sender. Check its battery settings.")
            case "RECEIVER_POWER": return senderHealthText("Background activity is restricted on the receiving phone.")
            case "ALERTS": return senderHealthText("Notifications are off on the receiving phone.")
            case "SENDER_ALERTS": return senderHealthText("Notifications are off on Sender.")
            case "BT": return senderHealthText("Allow nearby devices and check Bluetooth on Sender.")
            case "WIRELESS": return senderHealthText("Check wireless debugging and pairing on Sender.")
            case "CONNECTING": return senderHealthText("Waiting for the other phone…")
            case "ENGINE": return senderHealthText("Reconnecting the call audio component…")
            default: return nil
            }
        }.joined(separator: "\n")
    }

    private func finishPezhvak(_ codes: [String]) {
        doctorTimeout?.invalidate()
        doctorTimeout = nil
        doctorRequest = nil
        doctorReply = nil
        pezhvakResult = codes
    }

    func checkPezhvak() {
        guard !checkingPezhvak else { return }
        guard !callTrafficHasPriority, !calls.audioActive else { finishPezhvak(["BUSY"]); return }
        guard !connectionPaused else { finishPezhvak(["PAUSED"]); return }
        SenderTunnel.shared.recover(resetAttempts: true)
        refreshAlerts()
        microphone = RelayMicrophonePermission.current
        doctorRequest = UUID().uuidString.lowercased()
        doctorTimeout = after(22) { $0.finishPezhvak(["OFFLINE"]) }
        if status != .connected || !receivedCapabilities {
            pezhvakResult = ["CONNECTING"]
            if !testing { testConnection() }
            scheduleInternet(urgent: true)
        } else {
            sendPezhvakRequest()
        }
    }

    private func sendPezhvakRequest() {
        guard let id = doctorRequest else { return }
        guard pezhvakSupported else { finishPezhvak(["UPDATE"]); return }
        guard !callTrafficHasPriority else { finishPezhvak(["BUSY"]); return }
        pezhvakResult = ["CHECKING"]
        if !send(["type": "pezhvak_request", "id": id]) { finishPezhvak(["OFFLINE"]) }
    }

    func acceptPezhvak(_ id: UUID) {
        guard case .invite = pezhvakTurn, id == audioCallID, phoneCall?.id == id,
              callAudioActive, numberTest, microphoneTest, !callReconnecting, !muted,
              microphone == .granted, let session = audioSession, let ready = pendingReadyID, ready > 0 else { return }
        if send(PezhvakWire.Accept(id: id.uuidString.lowercased(), audio_session: session, ready_id: ready)) {
            pezhvakTurn = .pending
        }
    }
    private var reportAudioHealth = false
    private var healthReceived = false
    private var healthSent = 0
    private var healthPlayed = false
    private var audioActivation = UUID()
    private var routeRestart: Timer?
    private var microphoneReadiness = MicrophoneReadiness()
    private var microphoneInputTimeout: Task<Void, Never>?
    private var callAudioEngineRunning = false
    private var audioSession: Int?
    private var latestAudioSession = 0
    private var incomingAudioOffer: AudioStart?
    private var lastReadyID = 0
    private var pendingReadyID: Int?
    private var callAudio: CallAudio?
    private var lanAudio: LanAudio?
    private var keepsWiFiAudio = false
    private var preparedLanAudio: (call: UUID, path: LanAudio)?
    private var audioCallID: UUID?
    /// Reject recent key reuse even when calls alternate during recovery.
    private var usedAudioKeys = RecentAudioKeys()
    private static let callAudioReportKey = "ezcall.lastCallAudioDiagnostics"
    private var audioReportCallID: UUID?
    private var audioReport: CallAudioReport?
    private var downlinkPacketMs = 20
    @Published private(set) var muted = false
    private var canResumeCall = false
    private var supportsPersistentCall = false
    private var recoveringPersistentCall = false
    private var recoveryCallID: UUID?
    private var supportsRingPresentation = false
    private var supportsAudioRedirect = false
    private var supportsAudioRouteV2 = false
    private var queuedAnswer: UUID?
    private var resumeRequested = false
    private var resumeRetry: Timer?
    private var resumeAttempts = 0
    private var recoveryDeadline: ContinuousClock.Instant?
    private var recoveryTimer: Timer?
    private var recoveryTask = UIBackgroundTaskIdentifier.invalid
    private var pendingHangUp: (id: UUID, deadline: ContinuousClock.Instant)?
    private var hangUpConfirmations = [UUID: Timer]()
    private var compactReadyPeer: UUID?
    private var dialDeadlines = [UUID: Timer]()
    private var smsWorkflow = false
    private var smsReadRequest: SMSReadRequest?
    private struct SMSDeletion {
        var remaining: [RelaySMS]
        var request: SMSDeleteRequest?
        var allDeleted = true
    }
    private var smsDeletion: SMSDeletion?
    private var smsScheduleRequest: (id: String, completion: ((Bool) -> Void)?)?
    private var watchingSMSSchedules = false
    private var smsSchedulesNeedRefresh = false
    private var callReplyNotifications = Set<String>()
    private var smsStatusLookup = false
    private var smsMessageIDSupported = false
    private var smsChecking = false
    private var smsRequest: String?
    private var smsDeadline: Timer?
    private var smsCompletion: ((Bool, String) -> Void)?
    private(set) var receivedCapabilities = false
    private var sharing: (texts: Bool, contacts: Bool)?
    private var sharesCallHistory = false
    private var callHistoryPurgePending = false
    private var acknowledgingUnpair = false

    func start() {
        guard !initialized else { return }
        initialized = true
        calls.relay = self
        RecordingStore.shared.scheduleStartupCleanup()
        #if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.arguments.contains("--ui-testing-seed-keep-data") {
            seedRetainedHistoryForUITests()
        }
        #endif
        // PushKit comes first: on a cold VoIP launch the push handler only needs the pairing secrets,
        // which it reads from the Keychain if the vault isn't open yet.
        pushRevocations = LocalVault.pendingPushRevocations().mapValues { Set($0) }
        registerForVoIPPushes()
        observeLifecycle()
        restoreVault()
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let kind = path.status != .satisfied ? 0 : path.usesInterfaceType(.wifi) ? 1 :
                path.usesInterfaceType(.cellular) ? 2 : 3
            // A tunnel can change while the underlying Wi-Fi or cellular radio stays the same.
            // An "other" interface is a change signal only, never proof of VPN use.
            let route = kind != 0 && path.usesInterfaceType(.other) ? kind + 4 : kind
            Task { @MainActor in self?.networkPathChanged(route) }
        }
        pathMonitor.start(queue: .main)
        publishRelayStatus()
        WidgetConnection.reloadHomeWidgetAfterUpdate()
        refreshAlerts()
        if !pushRevocations.isEmpty { syncPushRoutes() }
    }

    /// VoIP pushes need a configured push server and a paired Android. Without both the app stays unregistered.
    private func registerForVoIPPushes() {
        #if !DEBUG
        guard voipRegistry == nil, !LocalVault.pairingSecrets().isEmpty else { return }
        let registry = PKPushRegistry(queue: .main)
        registry.delegate = self
        registry.desiredPushTypes = [.voIP]
        voipRegistry = registry
        #endif
    }

    private func observeLifecycle() {
        let center = NotificationCenter.default
        for name in [UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification,
                     UIApplication.willTerminateNotification] {
            center.addObserver(self, selector: #selector(flushPendingSave), name: name, object: nil)
        }
        center.addObserver(self, selector: #selector(recordingLeftForeground),
                           name: UIApplication.willResignActiveNotification, object: nil)
        center.addObserver(self, selector: #selector(preferencesChanged),
                           name: UserDefaults.didChangeNotification, object: nil)
        notificationLanguage = EzcallLanguage.current
    }

    @objc private func flushPendingSave() {
        flushPersist()
    }

    @objc private func recordingLeftForeground() {
        interruptRecordingDownloadForBackground()
    }

    /// A foreground-only LAN transfer cannot continue in the background; stop it cleanly and report why.
    func interruptRecordingDownloadForBackground() {
        guard recordingDownloadID != nil || pendingRecordingDownload != nil ||
                recordingImport != nil || recordingClient != nil else { return }
        resetRecordingRequests(reason: .background)
    }

    @objc nonisolated private func preferencesChanged() {
        // UserDefaults posts this on the thread that made the change.
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if self.notificationLanguage != EzcallLanguage.current {
                self.notificationLanguage = EzcallLanguage.current
                Self.registerNotificationCategories()
            }
        }
    }

    #if DEBUG && targetEnvironment(simulator)
    private func seedRetainedHistoryForUITests() {
        let key = Data(repeating: 93, count: 32)
        let record = PairingRecord(secret: key, next: nil, cacheKey: key, peripheralID: UUID())
        let date = Date.now.timeIntervalSince1970 * 1_000 - 3_000
        let number = "+15550102030"
        let contact = RelayContact(id: "fixture-contact", name: "Dana Example", numbers: [number])
        let message = RelaySMS(id: "fixture-message", address: number, body: "A retained message", date: date,
                               direction: "in", row: 1, read: false)
        let call = RelayCall(id: "fixture-call", address: number, date: date, state: .ended, simulated: nil,
                             missed: true, direction: "in")
        var fixture = RelayData(messages: [message], calls: [call], contacts: [contact], callsViewedAt: .now)
        if ProcessInfo.processInfo.arguments.contains("--store-screenshots") {
            let samples = [
                ("Maya Chen", "See you at the café at six!"),
                ("Ben Carter", "I saved you a seat by the window."),
                ("Leila Noor", "The prints are ready for pickup."),
                ("Alex Rivera", "Thanks for the directions!"),
                ("Nina Park", "Sunday works for me."),
                ("Sam Taylor", "Your book is on my desk."),
                ("Iris Reed", "Can we meet at the gallery?"),
                ("Eli Brooks", "The train is right on time."),
                ("Olivia Lane", "See you tomorrow!"),
                ("Amir Stone", "Lunch near the park?")
            ]
            var contacts = [RelayContact]()
            var messages = [RelaySMS]()
            var calls = [RelayCall]()
            for (index, sample) in samples.enumerated() {
                let phone = "+1202555010\(index)"
                let time = date - Double(index * 780_000)
                contacts.append(RelayContact(id: "person\(index)", name: sample.0, numbers: [phone]))
                messages.append(RelaySMS(id: "sms\(index)", address: phone, body: sample.1, date: time,
                                         direction: "in", row: Int64(index + 1), read: index > 1))
                calls.append(RelayCall(id: "call\(index)", address: phone, date: time, state: .ended, simulated: nil,
                                       missed: index == 1, direction: index.isMultiple(of: 3) ? "out" : "in"))
            }
            fixture = RelayData(messages: messages, calls: calls, contacts: contacts, callsViewedAt: .now)
        }
        do {
            try LocalVault.removeInboxKey()
            try LocalVault.savePairing(record)
            try LocalVault.saveData(fixture, using: key)
            connectionPaused = true
        } catch {
            preconditionFailure("Could not seed the retained-history UI test: \(error)")
        }
    }
    #endif

    func becameActive() {
        start()
        protectedDataBecameAvailable()
        Task { await removeExpiredSMSCodeNotifications() }
        refreshAlerts()
        refreshLiveStatus()
        refreshPasscodes()
        microphone = RelayMicrophonePermission.current
        if let recoveryDeadline, ContinuousClock.now >= recoveryDeadline, !recoveringPersistentCall { expireCallRecovery() }
        if peripheral?.state == .disconnected {
            peripheral = nil
            clearSession()
        }
        if usesModem { resumeModem() }
        if !usesModem && handshake == .idle && !internetConnected && shouldConnect && !isPairing {
            // Foregrounding should not inherit a long retry timer from background suspension.
            internetBackoff = 8
            if internet == nil && (manager?.state != .poweredOn || internetTimer != nil) {
                scheduleInternet(urgent: true)
            } else {
                internet?.checkSignaling()
            }
        }
        tryConnect()
        syncPushRoutes()
        if needsSync || lastSyncedAt.map({ Date().timeIntervalSince($0) >= 60 }) != false {
            checkForUpdates()
        }
    }

    func flushSMSImportCheckpoint() {
        if unsavedSMSPages > 0 { persist() }
        flushPersist()
    }

    static var supportsLiveStatus: Bool {
        if UIDevice.current.userInterfaceIdiom == .pad {
            if #available(iOS 17, *) { return true }
            return false
        }
        if #available(iOS 16.2, *) { return true }
        return false
    }

    func startLiveStatus() -> Bool {
        guard #available(iOS 16.2, *), Self.supportsLiveStatus, isPaired, ActivityAuthorizationInfo().areActivitiesEnabled else { return false }
        if liveStatusActivity != nil { return true }
        do {
            let activity = try Activity.request(
                attributes: RelayActivityAttributes(),
                content: ActivityContent(state: relayStatus(includeCallTransport: true), staleDate: nil),
                pushType: nil
            )
            trackLiveStatus(activity)
            return true
        } catch {
            logger.error("Could not start Live Activity: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    func stopLiveStatus() {
        guard #available(iOS 16.2, *), let activity = liveStatusActivity else { return }
        clearLiveStatus()
        Task { await activity.end(nil, dismissalPolicy: .immediate) }
    }

    var liveStatusState: RelayLiveState { relayStatus() }

    private func relayStatus(includeCallTransport: Bool = false) -> RelayLiveState {
        let bluetooth: RelayLiveState.Bluetooth
        switch manager?.state {
        case .poweredOn: bluetooth = .on
        case .poweredOff: bluetooth = .off
        default: bluetooth = .unknown
        }
        return RelayLiveState(isConnected: status == .connected && handshake == .authenticated, bluetooth: bluetooth,
                              batteryPercent: senderStatus?.batteryPercent,
                              internetEnabled: senderStatus?.internetSharingEnabled,
                              hotspotEnabled: senderStatus?.hotspotEnabled,
                              wifiEnabled: senderStatus?.wifiEnabled,
                              phoneControls: senderStatus?.phoneControls,
                              callTransport: includeCallTransport ? audioCallID.flatMap { callTransport(for: $0) } : nil,
                              radioLines: senderStatus?.radioLines)
    }

    private func publishRelayStatus() {
        refreshLiveStatus()
        publishWidgetStatus()
    }

    private func publishWidgetStatus() {
        guard vaultRead else { return }
        WidgetConnection.publish(.init(status: liveStatusState, activity: widgetActivity, pairingID: widgetPairingID))
    }

    private var widgetPairingID: String? {
        pairing.map { Data(SHA256.hash(data: $0.cacheKey)).base64EncodedString() }
    }

    private func publishWidgetHistory() {
        guard vaultRead, let allowsWidgetPreviews else { return }
        guard isPaired, allowsWidgetPreviews else {
            WidgetConnection.publishHistory(nil)
            return
        }
        let calls = widgetCalls.prefix(WidgetConnection.History.limit).map { call in
            widgetRecord(id: call.id, address: call.address, detail: call.historyLabel, date: call.timestamp)
        }
        let messages = widgetMessages.lazy.compactMap { message -> WidgetConnection.History.Record? in
            let preview = String(message.body.prefix(160)).split(whereSeparator: \.isWhitespace).joined(separator: " ")
            guard !preview.isEmpty else { return nil }
            return self.widgetRecord(id: message.id, address: message.address, detail: preview, date: message.timestamp)
        }
        WidgetConnection.publishHistory(.init(calls: calls, messages: Array(messages.prefix(WidgetConnection.History.limit))))
    }

    private var widgetCalls: some Sequence<RelayCall> {
        data.senderRecentCalls.lazy.filter {
            $0.state == .ended && $0.simulated != true && $0.disposition != .blocked
        }
    }

    private var widgetMessages: some Sequence<RelaySMS> {
        data.messages.lazy.filter {
            self.data.keptMessageIDs?.contains($0.id) != true && !self.isWidgetMessageBlocked($0.address)
        }
    }

    private func isWidgetMessageBlocked(_ address: String) -> Bool {
        data.smsLocal?.isBlocked(address) == true
    }

    private func widgetRecord(id: String, address: String, detail: String, date: Date) -> WidgetConnection.History.Record {
        .init(token: widgetToken(id), title: String(name(for: address).prefix(80)), detail: detail, date: date,
              canCall: DialLink.number(from: address) != nil,
              canMessage: smsDestination(address) != nil && !isWidgetMessageBlocked(address))
    }

    private func widgetToken(_ id: String) -> String {
        Data(SHA256.hash(data: Data(id.utf8))).base64EncodedString()
    }

    func widgetHistoryDestination(for action: WidgetConnection.HistoryAction) -> MessageDestination? {
        if action.section == .messages {
            return widgetMessages.first { widgetToken($0.id) == action.token }
                .map { MessageDestination(address: $0.address, messageID: $0.id) }
        }
        guard let address = widgetCalls.first(where: { widgetToken($0.id) == action.token })?.address else { return nil }
        switch action.kind {
        case .call: return DialLink.number(from: address).map { MessageDestination(address: $0) }
        case .message:
            guard smsDestination(address) != nil, !isWidgetMessageBlocked(address) else { return nil }
            return MessageDestination(address: threadAddress(for: address))
        }
    }

    @available(iOS 16.2, *)
    private func trackLiveStatus(_ activity: Activity<RelayActivityAttributes>) {
        liveStatusActivity = activity
        liveStatusActive = true
        liveStatusObserver = Task { [weak self] in
            for await state in activity.activityStateUpdates {
                guard let self, self.liveStatusActivity?.id == activity.id else { return }
                if state == .ended || state == .dismissed {
                    self.clearLiveStatus()
                    return
                }
            }
        }
        refreshLiveStatus()
    }

    private func clearLiveStatus() {
        liveStatusObserver?.cancel()
        liveStatusUpdate?.cancel()
        liveStatusObserver = nil
        liveStatusUpdate = nil
        liveStatusStorage = nil
        liveStatusActive = false
    }

    private func refreshLiveStatus() {
        guard #available(iOS 16.2, *), let activity = liveStatusActivity, liveStatusUpdate == nil else { return }
        liveStatusUpdate = Task { [weak self] in
            guard let self else { return }
            defer {
                if self.liveStatusActivity?.id == activity.id { self.liveStatusUpdate = nil }
            }
            var displayed = activity.content.state
            while !Task.isCancelled, self.liveStatusActivity?.id == activity.id {
                let next = self.relayStatus(includeCallTransport: true)
                guard next != displayed else { return }
                await activity.update(ActivityContent(state: next, staleDate: nil))
                displayed = next
            }
        }
    }

    func protectedDataBecameAvailable() {
        if !vaultRead { restoreVault() }
        finishSMSNotificationCodeCopy()
        // Writes to protected files fail while the iPhone is locked, so catch up on AutoFill codes and
        // widget history once it unlocks.
        guard UIApplication.shared.isProtectedDataAvailable else { return }
        refreshPasscodes()
        publishWidgetHistory()
    }

    func pair(with code: String) -> Bool {
        guard vaultRead else { return false }
        guard !isPaired, !isPairing else { return false }
        guard let scanned = RelayWire.pairingCode(code) else {
            feedback = "That code does not belong to ezcall."
            return false
        }
        pendingSecret = scanned.secret
        pendingModemHost = scanned.modemHost
        isPairing = true
        rejected.removeAll()
        feedback = nil
        status = .waiting
        pendingPairDeadline = after(65) { relay in
            relay.cancelPairing()
            relay.feedback = "Link timed out. Tap Start pairing on Android and try again."
        }
        prepareBluetooth()
        return true
    }

    func cancelPairing() {
        guard isPairing else { return }
        pendingPairDeadline?.invalidate()
        pendingSecret = nil
        pendingModemHost = nil
        isPairing = false
        rejected.removeAll()
        stopBluetooth()
        feedback = nil
        status = .unlinked
    }

    func setConnectionPaused(_ paused: Bool) {
        guard isPaired, paused != connectionPaused else { return }
        connectionPaused = paused
        if paused {
            cancelHealthAlerts()
            rememberPushRevocations()
        }
        UserDefaults.standard.set(paused, forKey: "ezcall.connectionPaused")
        syncPushRoutes()
        feedback = nil
        if paused {
            stopBluetooth()
            status = .paused
        } else {
            if let id = pairing?.peripheralID { rejected.removeValue(forKey: id) }
            savedPeerRecovery = SavedPeerRecovery()
            status = .waiting
            prepareBluetooth()
        }
    }

    func reconnectAndroid() {
        guard isPaired, !connectionPaused, status.inProgress else { return }
        feedback = nil
        stopBluetooth(allowCallRecovery: true)
        if manager?.state == .poweredOn {
            tryConnect(preferSavedPeer: false)
        } else {
            prepareBluetooth()
        }
    }

    @Published private var inboxKey: Data?
    var hasLocalInbox: Bool { inboxKey != nil }
    private var dataKey: Data? { inboxKey ?? pairing?.cacheKey }

    func importDeviceContacts(_ contacts: [RelayContact]) -> Bool {
        guard vaultRead else { return false }
        var next = data
        next.importDeviceContacts(contacts)
        let key = dataKey ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        drainPersistWrites()
        do {
            try LocalVault.keepInboxKey(key)
            try LocalVault.saveData(next, using: key)
            inboxKey = key
            data = next
            indexContacts()
            return true
        } catch {
            return false
        }
    }

    func refreshPasscodes() {
        guard #available(iOS 18.0, *), vaultRead else { return }
        passcodeRefresh?.cancel()
        if !isPaired || sharing?.texts == false { try? RelayPasscodeStore.write([]) }
        passcodeRefresh = Task { @MainActor [weak self] in
            let store = ASCredentialIdentityStore.shared
            let state = await store.state()
            guard let self, !Task.isCancelled else { return }
            let now = Date()
            var codes: [RelayPasscode] = []
            if state.isEnabled, self.isPaired, self.sharing?.texts != false {
                let cutoff = now.addingTimeInterval(-RelayPasscode.lifetime)
                let recent = self.data.messages.filter { $0.timestamp > cutoff }.sorted {
                    ($0.date, $0.row ?? 0) > ($1.date, $1.row ?? 0)
                }
                for message in recent {
                    guard message.direction == "in", self.data.keptMessageIDs?.contains(message.id) != true,
                          !self.isWidgetMessageBlocked(message.address),
                          let code = RelayPasscode(id: message.id, sender: self.name(for: message.address),
                               senderAddress: self.data.threadKey(message.address),
                              body: message.body, plainCode: SMSCode.extract(message.body),
                              receivedAt: message.timestamp, now: now),
                          // Never cache unbound codes: AutoFill only offers verified domain-bound codes.
                          code.domain != nil
                    else { continue }
                    codes.append(code)
                }
                codes = Array(RelayPasscode.latestBySource(codes).prefix(12))
            }
            do {
                try RelayPasscodeStore.write(codes)
            } catch {
                // Keep the identities iOS already has; the next refresh, such as after unlock, retries.
                self.logger.warning("Could not update the AutoFill code cache")
                return
            }
            guard state.isEnabled else { return }
            let identities: [any ASCredentialIdentity] = codes.compactMap { code -> ASOneTimeCodeCredentialIdentity? in
                guard let domain = code.domain else { return nil }
                return ASOneTimeCodeCredentialIdentity(
                    serviceIdentifier: ASCredentialServiceIdentifier(identifier: domain, type: .domain),
                    label: domain, recordIdentifier: domain)
            }
            store.replaceCredentialIdentities(identities, completion: nil)
            if let expiry = codes.map(\.expiresAt).min() {
                do { try await Task.sleep(for: .seconds(max(0, expiry.timeIntervalSinceNow))) }
                catch { return }
                self.refreshPasscodes()
            }
        }
    }

    func userForgetPhone(keepingData: Bool) {
        forgetPhone(keepingData: keepingData)
    }

    private func forgetPhone(keepingData: Bool = false, acknowledging id: String? = nil) {
        SenderTunnel.shared.stop()
        guard vaultRead else { return }
        companion.forget()
        for key in ["ezcall.callLine", "ezcall.smsLine"] { UserDefaults.standard.removeObject(forKey: key) }
        if id == nil { stopBluetooth() }
        drainPersistWrites()
        resetRecordingRequests(reason: .silent)
        do {
            let keepInbox = keepingData || data.hasDeviceContacts || (id != nil && hasLocalInbox)
            let next: RelayData
            if keepInbox {
                guard let key = dataKey else { throw LocalVault.Failure.corrupt }
                if keepingData {
                    next = data.keepingHistory()
                } else {
                    next = id != nil ? data.withoutSenderData() : data.deviceContactsOnly()
                }
                try LocalVault.keepInboxKey(key)
                inboxKey = key
                try LocalVault.saveData(next, using: key)
            } else {
                next = RelayData()
                try LocalVault.removeArchive()
                try LocalVault.removeInboxKey()
                inboxKey = nil
            }
            // The push route is derived from the pairing secret, so keep its revocation before deleting it.
            rememberPushRevocations()
            try LocalVault.removePairing(keepingInbox: keepInbox)
            if !keepingData {
                RecordingStore.shared.clearAllAndForgetVault()
            }
            recordings = []
            recordingsError = nil
            recordingDownloadError = nil
            recordingDownloadErrorID = nil
            recordingSupported = false
            pairing = nil
            compactReadyPeer = nil
            syncPushRoutes()
            voipRegistry?.desiredPushTypes = []
            voipRegistry = nil
            isPaired = false
            // The full notification reset below also removes both health alerts.
            batteryTier = 0
            refreshPasscodes()
            sharesContacts = false
            ContactCopies.shared.stop()
            connectionPaused = false
            UserDefaults.standard.removeObject(forKey: "ezcall.connectionPaused")
            stopLiveStatus()
            data = next
            WidgetConnection.publishHistory(nil)
            siriDestination = nil
            indexContacts()
            if let request = smsRequest {
                finishSMS(request, sent: false, message: "Android didn’t confirm the SMS. Check Android before retrying.")
            }
            smsDeadline?.invalidate()
            smsDeadline = nil
            smsRequest = nil
            smsCompletion = nil
            smsStatus = nil
            smsChecking = false
            smsStatusLookup = false
            sendingSMS = false
            outgoingSMS = nil
            smsImportStartedAt = nil
            openedSMSNotifications.removeAll()
            notificationQueue.async {
                let center = UNUserNotificationCenter.current()
                center.removeAllPendingNotificationRequests()
                center.removeAllDeliveredNotifications()
            }
            status = .unlinked
            feedback = nil
            testDeadline?.invalidate()
            testDeadline = nil
            testing = false
            ping = nil
            connectionTestAttempts = []
            peerConnectionTestAttempts = []
            peerTestProfile = [:]
            testProfile = [:]
            pongDelivery = [:]
            audioDiagnosticID = nil
            UserDefaults.standard.removeObject(forKey: Self.audioProbesKey)
            UserDefaults.standard.removeObject(forKey: Self.connectionReportKey)
            syncResult = nil
            lastSyncedAt = nil
            UserDefaults.standard.removeObject(forKey: lastSyncPreference)
            if let id {
                acknowledgingUnpair = true
                send(type: "unpair_ack", id: id)
                if acknowledgingUnpair {
                    handshakeDeadline = after(4) { $0.stopBluetooth() }
                }
            }
        } catch {
            stopBluetooth()
            status = .unavailable
            feedback = "Couldn’t remove the link. Unlock this iPhone and try again."
        }
    }

    func testConnection() {
        guard !testing else { return }
        connectionTestAttempts = []
        testProfile = connectionTestProfile()
        testing = true
        beginConnectionTestAttempt()
        let blocked: ConnectionTestIssue? = switch status {
        case .unlinked: .notPaired
        case .paused: .paused
        case .denied: .permissionDenied
        case .bluetoothOff: .bluetoothOff
        case .unsupported: .gattFailed
        default: nil
        }
        if let blocked {
            finishConnectionTestAttempt(stage: .prerequisites, issue: blocked, retry: false)
            return
        }
        if status != .connected { prepareBluetooth() }
        pollConnectionTest()
    }

    private func beginConnectionTestAttempt() {
        testStarted = ProcessInfo.processInfo.systemUptime
        testAttemptID = UUID().uuidString.lowercased()
        testTimeline = [connectionStep(connectionTestStage.rawValue, since: testStarted)]
        testMilestones = [connectionTestStage]
        testFailure = nil
        ping = nil
    }

    private func recordConnectionTest(_ stage: ConnectionTestStage, issue: ConnectionTestIssue? = nil, error: Error? = nil) {
        if stage != connectionTestStage { connectionTestStage = stage }
        guard testing else { return }
        if !testMilestones.contains(stage) { testMilestones.append(stage) }
        if issue == nil, let failed = testFailure?.0,
           let previous = ConnectionTestStage.allCases.firstIndex(of: failed),
           let current = ConnectionTestStage.allCases.firstIndex(of: stage), previous < current {
            testFailure = nil
        }
        if let issue {
            testFailure = (stage, issue, bluetoothErrorCode(error))
        }
        appendConnectionStep(stage.rawValue, issue: issue, code: issue == nil ? nil : testFailure?.2)
    }

    private func pollConnectionTest() {
        guard testing else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if status == .connected && ping == nil {
            let id = testAttemptID
            ping = (id, now)
            testFailure = nil
            recordConnectionTest(.roundTrip)
            if send(["type": "ping", "id": id, "diagnostic": "1"]) {
                appendConnectionStep("ping_sent")
            } else {
                appendConnectionStep(ConnectionTestStage.roundTrip.rawValue, issue: .sendFailed)
                testFailure = (.roundTrip, .sendFailed, nil)
            }
        }
        let limit: TimeInterval = ping == nil ? 16 : 6
        if now - (ping?.started ?? testStarted) >= limit {
            let cause = testFailure ?? (ping == nil ? connectionTestStage : .roundTrip, .timeout, nil)
            finishConnectionTestAttempt(stage: cause.0, issue: cause.1, code: cause.2, retry: connectionTestAttempts.isEmpty)
        } else {
            testDeadline = after(0.25) { $0.pollConnectionTest() }
        }
    }

    private func finishConnectionTestAttempt(stage: ConnectionTestStage, issue: ConnectionTestIssue? = nil,
                                             code: Int? = nil, retry: Bool = false) {
        testDeadline?.invalidate()
        testDeadline = nil
        ping = nil
        if issue != nil || testTimeline.last?.name != "pong_received" {
            appendConnectionStep(stage.rawValue, issue: issue, code: code)
        }
        if !testMilestones.contains(stage) { testMilestones.append(stage) }
        connectionTestAttempts.append(ConnectionTestAttempt(stage: stage, issue: issue, code: code,
            elapsedMs: connectionElapsed(since: testStarted), milestones: testMilestones,
            id: testAttemptID, timeline: testTimeline))
        if retry {
            beginConnectionTestAttempt()
            if status.inProgress && activeCall == nil && !calls.audioActive { reconnectAndroid() }
            pollConnectionTest()
        } else {
            testing = false
            retainConnectionTestReport()
        }
    }

    private func connectionElapsed(since: TimeInterval) -> Int {
        Int(min(max((ProcessInfo.processInfo.systemUptime - since) * 1_000, 0), 120_000))
    }

    private func connectionStep(_ name: String, since: TimeInterval, issue: ConnectionTestIssue? = nil,
                                code: Int? = nil) -> ConnectionTestStep {
        ConnectionTestStep(name: name, elapsedMs: connectionElapsed(since: since),
                           appActive: UIApplication.shared.applicationState == .active,
                           serviceRunning: manager?.state == .poweredOn, issue: issue, code: code)
    }

    private func appendConnectionStep(_ name: String, issue: ConnectionTestIssue? = nil, code: Int? = nil) {
        if testTimeline.count == 24 { testTimeline.remove(at: 12) }
        testTimeline.append(connectionStep(name, since: testStarted, issue: issue, code: code))
    }

    private func respondToConnectionTest(_ id: String, diagnostic: Bool) {
        let started = ProcessInfo.processInfo.systemUptime
        let received = connectionStep("ping_received", since: started)
        let reportID = id.lowercased()
        let tracked = diagnostic && Self.validDiagnosticID(reportID)
        if tracked { pongDelivery[reportID] = [:] }
        let queued = send(["type": "pong", "id": id], pongID: tracked ? reportID : nil)
        guard tracked else { return }
        let issue: ConnectionTestIssue? = queued ? nil : .sendFailed
        let response = connectionStep(queued ? "pong_queued" : ConnectionTestStage.roundTrip.rawValue,
                                      since: started, issue: issue)
        let result = ConnectionTestAttempt(stage: .roundTrip, issue: issue, code: nil,
            elapsedMs: response.elapsedMs, milestones: [.roundTrip], id: reportID,
            timeline: [received, response], responder: true)
        peerTestProfile = connectionTestProfile()
        peerConnectionTestAttempts = Array((peerConnectionTestAttempts.filter { $0.id != reportID } + [result]).suffix(2))
        pongDelivery = pongDelivery.filter { event in peerConnectionTestAttempts.contains { $0.id == event.key } }
        retainConnectionTestReport()
    }

    private func connectionTestProfile() -> [String: Any] {
        var device = utsname()
        uname(&device)
        let model = withUnsafeBytes(of: device.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        var firmware = [CChar](repeating: 0, count: 128)
        var count = firmware.count
        let hasFirmware = firmware.withUnsafeMutableBufferPointer {
            sysctlbyname("kern.osversion", $0.baseAddress, &count, nil, 0) == 0
        }
        var fields: [String: Any] = ["role": "iphone_receiver", "model": model, "os": UIDevice.current.systemVersion,
                "app": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "",
                "app_build": Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "",
                "bluetooth_on": manager?.state == .poweredOn, "nearby_permission": CBManager.authorization == .allowedAlways,
                "service_running": manager?.state == .poweredOn, "app_active": UIApplication.shared.applicationState == .active,
                "power_save": ProcessInfo.processInfo.isLowPowerModeEnabled,
                "background_restricted": UIApplication.shared.backgroundRefreshStatus != .available]
        if hasFirmware { fields["firmware"] = String(decoding: firmware.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self) }
        return fields
    }

    private static func validDiagnosticID(_ id: String) -> Bool {
        UUID(uuidString: id)?.uuidString.lowercased() == id && id.dropFirst(14).first == "4" &&
            (id.dropFirst(19).first.map { "89ab".contains($0) } ?? false)
    }

    private var audioProbes: [[String: Any]] {
        UserDefaults.standard.array(forKey: Self.audioProbesKey) as? [[String: Any]] ?? []
    }

    private func recordAudioProbe(_ id: String?, _ field: String? = nil) {
        guard let id, Self.validDiagnosticID(id) else { return }
        var probes = audioProbes
        var probe = probes.first { $0["diagnostic_id"] as? String == id } ?? ["diagnostic_id": id]
        if let field {
            guard probe[field] as? Bool != true else { return }
            probe[field] = true
        }
        probes.removeAll { $0["diagnostic_id"] as? String == id }
        UserDefaults.standard.set(Array((probes + [probe]).suffix(6)), forKey: Self.audioProbesKey)
    }

    private func connectionTestFields() -> [String: Any] {
        let profile = !connectionTestAttempts.isEmpty ? testProfile :
            (!peerConnectionTestAttempts.isEmpty ? peerTestProfile : connectionTestProfile())
        let saved = UserDefaults.standard.dictionary(forKey: Self.connectionReportKey)
        let sameDevice = saved?["identity"] as? [String] == diagnosticIdentity(profile)
        let responders = peerConnectionTestAttempts.map { attempt in
            var report = attempt.report
            report["pong_delivery"] = pongDelivery[attempt.id]
            return report
        }
        var fields: [String: Any] = ["schema": 2, "test": profile, "attempts": connectionTestAttempts.map(\.report),
                                     "peer_attempts": responders]
        if sameDevice, let previous = saved?["report"] as? [String: Any] {
            if connectionTestAttempts.isEmpty { fields["attempts"] = previous["attempts"] }
            if responders.isEmpty { fields["peer_attempts"] = previous["peer_attempts"] }
        }
        return fields
    }

    private func retainConnectionTestReport() {
        guard !connectionTestAttempts.isEmpty || !peerConnectionTestAttempts.isEmpty else { return }
        let fields = connectionTestFields()
        UserDefaults.standard.set(["identity": diagnosticIdentity(connectionTestProfile()), "report": fields],
                                  forKey: Self.connectionReportKey)
    }

    private func sendConnectionTestReport(_ id: String) {
        guard Self.validDiagnosticID(id) else { return }
        var fields = connectionTestFields()
        fields["audio_probes"] = audioProbes
        let message: [String: Any] = ["type": "diagnostic_report", "id": id, "report": fields]
        guard let payload = try? JSONSerialization.data(withJSONObject: message), link != nil else { return }
        do {
            guard let body = try link?.seal(payload) else { return }
            try enqueue(body)
        } catch {
            dropPeer("The secure link was interrupted.")
        }
    }

    private func bluetoothErrorCode(_ error: Error?) -> Int? {
        guard let error = error as NSError?, [CBErrorDomain, CBATTErrorDomain].contains(error.domain),
              (0...65_535).contains(error.code) else { return nil }
        return error.code
    }

    private func recordDiagnostic(_ event: DiagnosticEvent, error: Error? = nil, isReconnecting: Bool? = nil) {
        let identity = diagnosticIdentity(connectionTestProfile())
        let recent = recentDiagnostics(for: identity)
        var entry: [String: Any] = [
            "code": event.rawValue, "at_ms": Int64(Date().timeIntervalSince1970 * 1000),
            "during_call": activeCall != nil || sentOutgoingCall != nil || audioCallID != nil || callReconnecting
        ]
        if let status = bluetoothErrorCode(error) { entry["status"] = status }
        if let isReconnecting { entry["system_reconnecting"] = isReconnecting }
        UserDefaults.standard.set(["device": identity, "events": Array(recent.suffix(39)) + [entry]],
                                  forKey: Self.diagnosticEventsKey)
    }

    func bugReport() -> Data? {
        let profile = connectionTestProfile()
        let identity = diagnosticIdentity(profile)
        let events = recentDiagnostics(for: identity)
            .sorted { ($0["at_ms"] as? Int64 ?? 0) < ($1["at_ms"] as? Int64 ?? 0) }
        var report: [String: Any] = [
            "schema": 3, "device": profile, "events": events
        ]
        let lastCall = UserDefaults.standard.dictionary(forKey: Self.callAudioReportKey)
        if lastCall?["device"] as? [String] == identity {
            report["last_call_audio"] = lastCall?["audio"]
        }
        return try? JSONSerialization.data(withJSONObject: report)
    }

    private func diagnosticIdentity(_ profile: [String: Any]) -> [String] {
        ["model", "os", "firmware", "app", "app_build"].map { profile[$0] as? String ?? "" }
    }

    private func recentDiagnostics(for identity: [String]) -> [[String: Any]] {
        let stored = UserDefaults.standard.dictionary(forKey: Self.diagnosticEventsKey)
        guard stored?["device"] as? [String] == identity else { return [] }
        return stored?["events"] as? [[String: Any]] ?? []
    }

    var reportCoolingDown: Bool {
        UserDefaults.standard.double(forKey: "diagnostic.next") > Date().timeIntervalSince1970
    }

    func uploadDiagnosticReport(_ data: Data) async -> Bool {
        guard !reportCoolingDown else { return false }
        let prefs = UserDefaults.standard
        let install = prefs.string(forKey: "diagnostic.install") ?? UUID().uuidString.lowercased()
        prefs.set(install, forKey: "diagnostic.install")
        guard let url = URL(string: "https://ezcall-push.chbkn.dev/v1/reports") else { return false }
        var request = URLRequest(url: url, timeoutInterval: 12)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(install, forHTTPHeaderField: "X-Ezcall-Report-ID")
        request.httpBody = data
        do {
            let (_, response) = try await URLSession.shared.data(for: request, delegate: DiagnosticReportUpload())
            guard let http = response as? HTTPURLResponse else { return false }
            if http.statusCode == 204 {
                prefs.set(Date().timeIntervalSince1970 + 86_400, forKey: "diagnostic.next")
                return true
            }
            if http.statusCode == 429, http.value(forHTTPHeaderField: "X-Ezcall-Limit") == "report-day",
               let seconds = Int(http.value(forHTTPHeaderField: "Retry-After") ?? ""), (1...86400).contains(seconds) {
                prefs.set(Date().timeIntervalSince1970 + Double(seconds), forKey: "diagnostic.next")
            }
            return false
        } catch { return false }
    }

    private var callTrafficHasPriority: Bool {
        phoneCall != nil || audioCallID != nil || callReconnecting || !pushRings.isEmpty ||
            (activeCall?.state == .ringing && activeCall?.call_control != false && callControl)
    }

    var canSync: Bool {
        vaultRead && status == .connected && receivedCapabilities && !callTrafficHasPriority && !syncing && smsReadRequest == nil
    }

    var importingSMS: Bool { incrementalSync && sharing?.texts == true && (data.smsImportComplete != true || (smsWorkflow && data.smsWorkflow != true)) }

    func checkForUpdates() {
        guard incrementalSync || lastSyncedAt == nil else { return }
        syncNow()
    }

    func refreshInBackground() async {
        await waitUntilVaultReady()
        refreshAlerts()
        await removeExpiredSMSCodeNotifications()
        guard isPaired, lastSyncedAt != nil else { return }
        refreshingInBackground = true
        defer { refreshingInBackground = false }
        tryConnect()
        let clock = ContinuousClock()
        let connectDeadline = clock.now + .seconds(8)
        let deadline = clock.now + .seconds(24)
        while !receivedCapabilities && clock.now < connectDeadline {
            do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
        }
        guard !Task.isCancelled, incrementalSync, !importingSMS else { return }
        checkForUpdates()
        while (syncing || (needsSync && canSync)) && clock.now < deadline {
            do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
        }
    }

    func syncNow() {
        if callTrafficHasPriority {
            needsSync = true
            return
        }
        guard canSync else { return }
        startSync(useLAN: supportsSmsLAN && sharing?.texts == true && UIApplication.shared.applicationState == .active &&
            ContinuousClock.now >= smsLANRetryAfter)
    }

    private func startSync(useLAN: Bool) {
        syncing = true
        syncResult = nil
        let id = UUID().uuidString
        let cursor = incrementalSync ? (smsWorkflow && data.smsWorkflow != true ? "0:0" : data.smsCursor ?? "0:0") : nil
        if importingSMS, smsImportStartedAt == nil { smsImportStartedAt = Date().timeIntervalSince1970 * 1_000 }
        sync = StagedSync(id: id, smsCursor: cursor)
        requestedSmsLAN = useLAN
        needsSync = false
        send(SyncRequest(id: id, callHistory: sharesCallHistory ? true : nil,
                         callHistoryLimit: sharesCallHistory ? RelayCall.historyLimit : nil,
                         callHistoryVersion: sharesCallHistory ? data.callHistoryVersion : nil,
                         smsWorkflow: smsWorkflow ? 1 : nil, smsCursor: cursor,
                         contactsVersion: incrementalSync ? data.contactsVersion : nil,
                         sms_lan_v1: useLAN ? true : nil))
        armSyncDeadline()
    }

    func enableAlerts() {
        let center = UNUserNotificationCenter.current()
        center.requestAuthorization(options: [.alert, .sound, .badge]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.refreshAlerts() }
        }
    }

    private var activityCounts = RelayData.Activity()
    private var updatingNotificationBadge = false
    private var pendingNotificationBadge: Int?

    private func updateNotificationBadge() {
        guard vaultRead else { return }
        pendingNotificationBadge = activityCounts.badge
        guard !updatingNotificationBadge else { return }
        updatingNotificationBadge = true
        Task {
            while let count = pendingNotificationBadge {
                pendingNotificationBadge = nil
                do { try await UNUserNotificationCenter.current().setBadgeCount(count) }
                catch { logger.warning("iOS could not update the app badge") }
            }
            updatingNotificationBadge = false
        }
    }

    /// Places a call on Android's SIM through the iOS call interface.
    func dial(_ number: String, sim: Int? = nil, usePreferredLine: Bool = true, prefersSystemUI: Bool = false, sceneID: String? = nil) {
        let trimmed = number.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, phoneCall == nil, !requestingOutgoingMicrophone,
              dialSIMChoice == nil, handsetDial == nil else { return }
        guard !CarrierEntry.isCode(trimmed) else {
            report("Use Carrier code (USSD) in Keypad to send this code.")
            return
        }
        guard status == .connected, canDial else {
            report(status == .connected ? "Turn on Call control in ezcall on Android to call from iPhone."
                : "Connect to your Android to make calls.")
            return
        }
        guard !awaitingSIMStatus else { report("Waiting for your Android to connect"); return }
        let preferred = UserDefaults.standard.object(forKey: "ezcall.callLine") as? Int
        let ask = UserDefaults.standard.bool(forKey: SimRoutes.alwaysAskPreference)
        // Do not substitute the carrier default when the preferred subscription disappears.
        let sim = sim ?? (ask || !usePreferredLine ? nil : preferred.flatMap { $0 >= 0 ? $0 : nil })
        if sim == nil && requestDialSIMIfNeeded(trimmed, systemUI: prefersSystemUI, sceneID: sceneID) { return }
        submitDial(trimmed, sim: sim, prefersSystemUI: prefersSystemUI, sceneID: sceneID)
    }

    private func requestDialSIMIfNeeded(_ number: String, systemUI: Bool, sceneID: String?) -> Bool {
        guard let routes = senderStatus?.sim_routes else { return false }
        let alwaysAsk = UserDefaults.standard.bool(forKey: SimRoutes.alwaysAskPreference)
        guard routes.requiresCallChoice(alwaysAsk: alwaysAsk) else {
            if routes.canUseCallDefault { return false }
            report("Set the default calling SIM in Settings on the sending Android phone.")
            return true
        }
        let background = UIApplication.shared.applicationState != .active
        dialSIMChoice = DialSIMChoice(number: number, prefersSystemUI: systemUI, sceneID: sceneID,
                                      deadline: background ? ContinuousClock.now + .seconds(45) : nil)
        if background {
            alert(ezText("Open EasyCall to choose the SIM for this call."), title: ezText("Choose SIM"), id: "dial-sim-choice")
        }
        return true
    }

    func resolveDialSIM(_ id: UUID, placingCall: Bool, sim: Int? = nil) {
        guard let request = dialSIMChoice, request.id == id else { return }
        dialSIMChoice = nil
        removeNotifications(["dial-sim-choice"])
        guard placingCall, request.deadline.map({ ContinuousClock.now < $0 }) ?? true else { return }
        submitDial(request.number, sim: sim, prefersSystemUI: request.prefersSystemUI, sceneID: request.sceneID)
    }

    private func submitDial(_ trimmed: String, sim: Int?, prefersSystemUI: Bool, sceneID: String?) {
        guard phoneCall == nil, !requestingOutgoingMicrophone, canDial, status == .connected else { return }
        if let routes = senderStatus?.sim_routes {
            let valid = sim.map { id in routes.available(calls: true).contains { $0.id == id } } ?? routes.canUseCallDefault
            guard valid else { report("SIM unavailable"); return }
        } else if sim != nil {
            report("SIM unavailable")
            return
        }
        if needsHandsetAudioWarning {
            if handsetDial == nil { handsetDial = (trimmed, sim, prefersSystemUI, sceneID) }
            return
        }
        if audioMode == .twoWay, RelayMicrophonePermission.current == .undetermined,
           UIApplication.shared.applicationState == .active {
            requestingOutgoingMicrophone = true
            requestMicrophone { [weak self] in
                guard let self else { return }
                self.requestingOutgoingMicrophone = false
                if self.microphone == .granted {
                    self.submitDial(trimmed, sim: sim, prefersSystemUI: prefersSystemUI, sceneID: sceneID)
                }
                else { self.report(Self.outgoingMicrophoneRequired) }
            }
            return
        }
        if let message = outgoingAudioProblem { report(message); return }
        let id = UUID()
        outgoingCallIDs.insert(id)
        if prefersSystemUI { systemCallUIIDs.insert(id) }
        prepareOutgoingDial(id, number: trimmed, sim: sim, sceneID: sceneID)
        requestOutgoingCall(id, number: trimmed)
    }

    private var outgoingAudioProblem: String? {
        if audioMode == .twoWay, RelayMicrophonePermission.current != .granted { return Self.outgoingMicrophoneRequired }
        return nil
    }

    private func prepareOutgoingDial(_ id: UUID, number: String, sim: Int? = nil, sceneID: String? = nil) {
        outgoingDial = (id, false, sim)
        feedback = nil
        phoneCall = PhoneCall(id: id, address: number, sceneID: sceneID)
    }

    private func requestOutgoingCall(_ id: UUID, number: String) {
        guard outgoingDial?.id == id else { return }
        guard handshake == .authenticated, canDial else {
            failOutgoingDial(id, message: "Connect to your Android to make calls.")
            return
        }
        if let message = outgoingAudioProblem { failOutgoingDial(id, message: message); return }
        let action = CXStartCallAction(call: id, handle: CXHandle(type: .phoneNumber, value: number))
        dialDeadlines[id] = after(25) { relay in
            relay.failOutgoingDial(id, message: "iPhone couldn’t start the call.")
        }
        calls.requestOutgoingCall(action) { [weak self] in
            guard let self, self.outgoingDial?.sent == false else { return }
            self.failOutgoingDial(id, message: "iPhone couldn’t start the call.")
        }
    }

    private func closeOutgoingDial(_ id: UUID) {
        guard outgoingDial?.id == id else { return }
        outgoingDial = nil
        if pendingHangUp?.id == id { pendingHangUp = nil }
        dialDeadlines.removeValue(forKey: id)?.invalidate()
        phoneCallEnded(id)
    }

    private func failOutgoingDial(_ id: UUID, message: String) {
        guard outgoingDial?.id == id else { return }
        closeOutgoingDial(id)
        calls.ended(id, reason: .failed)
        report(message)
    }

    func requestMicrophone(completion: (@MainActor () -> Void)? = nil) {
        microphone = RelayMicrophonePermission.current
        guard microphone == .undetermined, UIApplication.shared.applicationState == .active else { return }
        RelayMicrophonePermission.request { _ in
            DispatchQueue.main.async {
                RelayController.shared.microphone = RelayMicrophonePermission.current
                completion?()
            }
        }
    }

    var callAvailableToDeclineWithSMS: RelayCall? {
        guard status == .connected, canSendSMS, canDeclineWithSMS, callControl, !sendingSMS else { return nil }
        // During call waiting the foreground call remains active. Reply only to the ringing line.
        let ringing = managedCalls.values.filter { $0.state == .ringing }
        guard ringing.count <= 1, let call = ringing.first ?? activeCall,
              call.state == .ringing, call.call_control != false,
              let id = UUID(uuidString: call.id), !calls.isAnswering(id), hangUpConfirmations[id] == nil,
              let destination = smsDestination(call.address), data.smsLocal?.isBlocked(destination) != true
        else { return nil }
        return call
    }

    @discardableResult
    func declineWithSMS(_ id: String, body: String) -> Bool {
        guard let call = callAvailableToDeclineWithSMS, call.id == id else {
            report(ezText("This call is no longer available to decline with an SMS."))
            return false
        }
        let started = sendSMS(to: call.address, body: body, decliningCall: id) { [weak self] sent, message in
            if !sent { self?.report(ezText(message)) }
        } != nil
        if !started { report(ezText("Enter a shorter message and check the connection.")) }
        return started
    }

    func sendReaction(_ reaction: SMSReaction, to messageID: String, in address: String) -> Bool {
        guard let message = data.messages.first(where: { $0.id == messageID && data.threadKey($0.address) == data.threadKey(address) })
        else { return false }
        return sendSMS(to: address, body: reaction.message(quoting: message.body), sim: message.sim, reactionTargetID: message.id) != nil
    }

    func sendSMS(to address: String, body: String, sim: Int? = nil, decliningCall: String? = nil,
                 reactionTargetID: String? = nil,
                 completion: ((Bool, String) -> Void)? = nil) -> String? {
        guard status == .connected, !awaitingSIMStatus, canSendSMS, smsRequest == nil,
              let destination = smsDestination(address),
              data.smsLocal?.isBlocked(destination) != true,
              !body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              body.utf8.count <= 1_024 else { return nil }
        let id = UUID().uuidString.lowercased()
        let date = Date()
        if smsStatusLookup, let pairing {
            let reaction = reactionTargetID.map { target in
                RelaySMS(id: id, address: address, body: body, date: date.timeIntervalSince1970 * 1_000,
                         direction: "out", reactionTargetID: target)
            }
            do { try LocalVault.savePendingSMS(PendingSMSRequest(id: id, reaction: reaction), using: pairing.cacheKey) }
            catch {
                feedback = "Couldn’t save this SMS request on this iPhone."
                return nil
            }
        }
        smsStatus = nil
        smsChecking = false
        smsRequest = id
        smsCompletion = completion
        outgoingSMS = OutgoingSMS(id: id, address: address, body: body, date: date, sim: sim,
                                  canStoreInHistory: smsMessageIDSupported, reactionTargetID: reactionTargetID)
        sendingSMS = true
        let type = decliningCall == nil ? "sms_send" : "call_decline_sms"
        send(OutgoingRequest(type: type, id: id, address: destination, body: body, sim: sim, call: decliningCall))
        if smsRequest != nil {
            smsDeadline = after(35) { relay in
                relay.checkSMS(id)
            }
        }
        return id
    }

    func scheduleSMS(to address: String, body: String, date: Date, sim: Int?, completion: @escaping (Bool) -> Void) -> Bool {
        guard data.smsLocal?.isBlocked(address) != true,
              let request = SMSScheduleRequest.create(address: address, body: body, date: date, sim: sim) else { return false }
        return sendSMSSchedule(request, completion: completion)
    }

    func refreshScheduledSMS() {
        watchingSMSSchedules = true
        if smsScheduleBusy { smsSchedulesNeedRefresh = true; return }
        _ = sendSMSSchedule(SMSScheduleRequest(type: .list))
    }

    func stopWatchingScheduledSMS() {
        watchingSMSSchedules = false
        smsSchedulesNeedRefresh = false
    }

    func cancelScheduledSMS(_ id: String) {
        guard scheduledSMS?.contains(where: { $0.id == id && $0.state == "scheduled" }) == true else { return }
        _ = sendSMSSchedule(SMSScheduleRequest(type: .cancel, schedule: id))
    }

    private func sendSMSSchedule(_ request: SMSScheduleRequest, completion: ((Bool) -> Void)? = nil) -> Bool {
        guard status == .connected, canScheduleSMS, smsScheduleRequest == nil else { return false }
        smsScheduleError = nil
        smsScheduleRequest = (request.id, completion)
        smsScheduleBusy = true
        send(request)
        _ = after(15) { relay in
            if relay.smsScheduleRequest?.id == request.id { relay.finishSMSSchedule(nil) }
        }
        return true
    }

    private func finishSMSSchedule(_ result: SMSScheduleResult?) {
        guard let request = smsScheduleRequest else { return }
        smsScheduleRequest = nil
        smsScheduleBusy = false
        if let items = result?.items {
            var seen = Set<String>()
            scheduledSMS = items.prefix(100).filter {
                Self.validDigest($0.id) && smsDestination($0.address) != nil && validDate(Double($0.at)) &&
                    seen.insert($0.id).inserted
            }
        }
        let success = result?.ok == true
        if !success {
            smsScheduleError = result == nil ? "Android didn’t confirm the schedule. Refresh Scheduled SMS before retrying."
                : "Couldn’t change scheduled SMS on Android."
        }
        request.completion?(success)
        if smsSchedulesNeedRefresh {
            smsSchedulesNeedRefresh = false
            if watchingSMSSchedules { refreshScheduledSMS() }
        }
    }

    private func checkSMS(_ id: String) {
        guard id == smsRequest else { return }
        guard smsStatusLookup, !smsChecking else {
            finishSMS(id, sent: false, message: "Android didn’t confirm the SMS. Check Android before retrying.")
            return
        }
        smsChecking = true
        if status == .connected { send(type: "sms_status", id: id) }
        smsDeadline?.invalidate()
        smsDeadline = after(20) { relay in
            relay.finishSMS(id, sent: false, message: "Android didn’t confirm the SMS. Check Android before retrying.")
        }
    }

    func markSMS(_ ids: Set<String>, read: Bool, manual: Bool = true) {
        var next = data
        var local = next.smsLocal ?? SMSLocal()
        let outgoingOnly = manual && !read && !next.messages.contains { ids.contains($0.id) && $0.direction == "in" }
        let outgoingMarker = outgoingOnly ? next.messages.first { ids.contains($0.id) }?.id : nil
        let changed = next.messages.filter { sms in
            guard ids.contains(sms.id) else { return false }
            if sms.direction != "in" {
                return read ? local.unread(sms) : sms.id == outgoingMarker && !local.unread(sms)
            }
            return local.unread(sms) == read || (manual && sms.read == nil && local.overrides[sms.id] == nil)
        }
        guard !changed.isEmpty else { return }
        for sms in changed {
            local.overrides[sms.id] = read && sms.direction != "in" ? nil : read
            if local.mirrorRead, sms.direction == "in", data.keptMessageIDs?.contains(sms.id) != true {
                local.pending.insert(sms.id)
            }
        }
        next.smsLocal = local
        if saveLocalState(next) {
            if read { removeSMSNotifications(for: changed) }
            if manual, isPaired, !local.mirrorRead, changed.contains(where: { $0.direction == "in" }) {
                notice = ezText("Read changes apply on this iPhone. Turn on Sync SMS read status in EZcall Sender to update Android messages.")
            }
            flushSMSRead()
        }
    }

    @discardableResult
    func editSMSLocal(_ edit: (inout SMSLocal) -> Void) -> Bool {
        var next = data
        var local = next.smsLocal ?? SMSLocal()
        local.normalizeThreadSettings()
        let previouslySuppressed = local.muted.union(local.blocked)
        let previouslyDeleted = local.deleted
        edit(&local)
        let suppressed = local.muted.union(local.blocked).subtracting(previouslySuppressed)
        let affected = next.messages.filter { local.deleted.contains($0.id) || suppressed.contains(next.threadKey($0.address)) }
        next.messages.removeAll { local.deleted.contains($0.id) }
        next.smsLocal = local
        guard saveLocalData(next) else { return false }
        removeSMSNotifications(for: affected)
        removeDeletedPasscodes(local.deleted.subtracting(previouslyDeleted))
        return true
    }

    func retainedSMSOnly(_ ids: Set<String>) -> Bool {
        !ids.isEmpty && ids.isSubset(of: data.keptMessageIDs ?? [])
    }

    func deleteSMS(_ ids: Set<String>) {
        guard !ids.isEmpty, smsDeletion == nil else { return }
        let retained = ids.intersection(data.keptMessageIDs ?? [])
        let remote = data.messages.filter { ids.contains($0.id) && !retained.contains($0.id) }
        guard remote.isEmpty || (status == .connected && canDeleteSMS) else {
            report(ezText("Connect to Android and allow receivers to delete SMS in Sender sharing settings."))
            return
        }
        if !retained.isEmpty, !editSMSLocal({ $0.delete(retained) }) { return }
        guard !remote.isEmpty else { return }
        smsDeletion = SMSDeletion(remaining: remote)
        deletingSMS = true
        sendSMSDeletion()
    }

    private func sendSMSDeletion() {
        guard var deletion = smsDeletion else { return }
        guard !deletion.remaining.isEmpty else {
            finishSMSDeletion(deletion.allDeleted)
            return
        }
        guard status == .connected, canDeleteSMS else {
            finishSMSDeletion(false)
            return
        }
        let request = SMSDeleteRequest(id: UUID().uuidString.lowercased(),
            items: deletion.remaining.prefix(50).map { .init(id: $0.id, row: $0.row) })
        deletion.request = request
        smsDeletion = deletion
        send(request)
        _ = after(20) { relay in
            if relay.smsDeletion?.request?.id == request.id { relay.finishSMSDeletion(false) }
        }
    }

    private func receiveSMSDeletion(_ result: SMSDeleteResult) {
        guard var deletion = smsDeletion, let request = deletion.request, request.id == result.id else { return }
        let batch = Set(request.items.map(\.id))
        let applied = Set(result.applied.prefix(50)).intersection(batch)
        if !applied.isEmpty {
            let matches = request.items.filter { applied.contains($0.id) }
            var receipts = (result.rows ?? []).prefix(50).filter { row in
                row.isValid && matches.contains(where: row.matches)
            }
            var unqualified: Set<String> = []
            for item in matches where !receipts.contains(where: { $0.matches(item) }) {
                if let row = item.row, let cached = data.messages.first(where: { $0.id == item.id })?.row, cached != row {
                    receipts.append(.init(id: item.id, row: row, legacy: item.id))
                } else {
                    unqualified.insert(item.id)
                }
            }
            var next = data
            let removed = next.applySenderSMSDeletions(unqualified.union(receipts.map(\.id)), rows: receipts)
            guard saveLocalData(next) else { finishSMSDeletion(false); return }
            removeSMSNotifications(ids: removed)
            removeDeletedPasscodes(removed)
        }
        deletion.remaining.removeAll { batch.contains($0.id) }
        deletion.allDeleted = deletion.allDeleted && applied == batch
        smsDeletion = deletion
        sendSMSDeletion()
    }

    private func finishSMSDeletion(_ success: Bool) {
        guard smsDeletion != nil else { return }
        smsDeletion = nil
        deletingSMS = false
        if !success { report(ezText("Android did not confirm every deletion. The remaining messages are still shown.")) }
    }

    func deleteCalls(_ ids: Set<String>) {
        var next = data
        if next.deleteCalls(ids), saveLocalData(next) {
            removeNotifications(ids.map { reminderID($0) })
        }
    }

    func reminderID(_ callID: String) -> String {
        notificationID("call-reminder", callID)
    }

    func cancelReminder(_ callID: String) {
        removeNotifications([reminderID(callID)])
    }

    func scheduleReminder(_ call: RelayCall, at date: Date) async throws {
        let center = UNUserNotificationCenter.current()
        guard try await center.requestAuthorization(options: [.alert, .sound, .badge]) else {
            throw CocoaError(.userCancelled)
        }
        guard date > .now, data.missedCalls.contains(where: { $0.id == call.id }) else {
            throw CocoaError(.fileNoSuchFile)
        }
        let content = UNMutableNotificationContent()
        content.title = receiverText("Call Back Reminder")
        content.body = name(for: call.address)
        content.sound = .default
        let trigger = UNCalendarNotificationTrigger(dateMatching:
            Calendar.current.dateComponents([.year, .month, .day, .hour, .minute], from: date), repeats: false)
        let id = reminderID(call.id)
        try await center.add(UNNotificationRequest(identifier: id, content: content, trigger: trigger))
        if !data.missedCalls.contains(where: { $0.id == call.id }) { cancelReminder(call.id) }
    }

    func markCallsViewed() {
        guard widgetActivity.newCalls > 0, let newest = data.newIncomingCalls.first else { return }
        var next = data
        next.callsViewedAt = max(.now, newest.timestamp)
        _ = saveLocalData(next)
    }

    func deleteContact(_ key: String) {
        var next = data
        if next.deleteContact(key), saveLocalData(next) { indexContacts() }
    }

    private func saveLocalData(_ next: RelayData) -> Bool {
        guard vaultRead, let key = dataKey else { return false }
        drainPersistWrites()
        do {
            try LocalVault.saveData(next, using: key)
            unsavedSMSPages = 0
            data = next
            return true
        } catch {
            notice = ezText("Couldn’t save recent activity on this iPhone.")
            return false
        }
    }

    /// Saves read state in the small journal: rewriting the whole encrypted inbox froze opening a conversation.
    private func saveLocalState(_ next: RelayData) -> Bool {
        guard vaultRead, let key = dataKey else { return false }
        drainPersistWrites()
        do {
            try LocalVault.saveLiveCalls(next, using: key)
            data = next
            return true
        } catch {
            notice = ezText("Couldn’t save recent activity on this iPhone.")
            return false
        }
    }

    func saveContact(_ contact: RelayContact?, name: String, numbers: [String], photo: String? = nil,
                     result: @escaping (ContactWriteStatus) -> Void) {
        guard status == .connected, canWriteContacts else { result(.denied); return }
        guard photo == nil || contactPhotos else { result(.denied); return }
        guard contactWrite == nil else { result(.busy); return }
        guard contact == nil || contact?.revision != nil else { result(.stale); return }
        let id = UUID().uuidString.lowercased()
        contactWrite = (id, result)
        contactWritePending = true
        contactWriteDeadline = after(15) { $0.finishContactWrite(id, status: .unconfirmed) }
        send(ContactWriteRequest(id: id, contactId: contact?.id, revision: contact?.revision, name: name, numbers: numbers, photo: photo))
    }

    func favoriteContact(_ contact: RelayContact) -> Bool {
        guard data.visibleContacts.contains(contact) else { return false }
        var updated = data
        updated.toggleFavorite(contact)
        return saveLocalData(updated)
    }

    private func flushSMSRead(retry: Bool = false) {
        guard status == .connected, smsWorkflow, smsReadRequest == nil, !syncing, !callTrafficHasPriority,
              let local = data.smsLocal, local.mirrorRead, !local.pending.isEmpty else { return }
        let eligible = data.messages.filter { $0.row != nil && local.pending.contains($0.id) }
        guard let first = eligible.first, let read = local.overrides[first.id] else { return }
        let items = eligible.filter { local.overrides[$0.id] == read }.prefix(50).compactMap { sms in
            sms.row.map { SMSReadRequest.Item(id: sms.id, row: $0) }
        }
        let request = SMSReadRequest(id: UUID().uuidString.lowercased(), read: read, items: items)
        smsReadRequest = request
        send(request)
        _ = after(15) { relay in
            if relay.smsReadRequest?.id == request.id {
                relay.smsReadRequest = nil
                if !retry { relay.flushSMSRead(retry: true) }
                if relay.needsSync { relay.checkForUpdates() }
            }
        }
    }

    private func finishSMSRead(_ result: SMSReadResult) {
        guard let request = smsReadRequest, request.id == result.id, var local = data.smsLocal else { return }
        smsReadRequest = nil
        let acknowledged = Set(request.items.map(\.id).filter { local.overrides[$0] == request.read })
        let accepted = acknowledged.intersection(result.applied.prefix(50))
        // Keep the effective state in the small encrypted journal until the next provider
        // window confirms it. Avoid rewriting the entire inbox for every 50 acknowledgements.
        var next = data
        local.pending.subtract(acknowledged)
        next.smsLocal = local
        if saveLocalState(next) {
            needsSync = true
            flushSMSRead()
        }
        if !acknowledged.subtracting(accepted).isEmpty {
            feedback = "Android couldn’t update the read status of every message."
        }
        if needsSync { checkForUpdates() }
    }

    private func finishContactWrite(_ id: String, status: ContactWriteStatus) {
        guard let pending = contactWrite, pending.id == id else { return }
        contactWriteDeadline?.invalidate()
        contactWriteDeadline = nil
        contactWrite = nil
        contactWritePending = false
        if status == .saved || status == .stale {
            needsSync = true
            syncNow()
        }
        pending.result(status)
    }

    private func finishSMS(_ id: String, sent: Bool, message: String, messageID: String? = nil) {
        guard id == smsRequest else { return }
        smsDeadline?.invalidate()
        smsDeadline = nil
        smsRequest = nil
        smsChecking = false
        let completion = smsCompletion
        smsCompletion = nil
        sendingSMS = false
        smsStatus = (id, sent, message)
        var keepPendingReaction = false
        if sent {
            if let outgoing = outgoingSMS, outgoing.id == id,
               outgoing.canStoreInHistory || outgoing.reactionTargetID != nil, sharing?.texts != false {
                let copyID = messageID.flatMap { Self.validDigest($0) ? $0 : nil } ?? "sent:" + id
                var next = data
                if next.smsLocal?.deleted.contains(copyID) == true {
                    outgoingSMS = nil
                } else {
                    if let index = next.messages.firstIndex(where: { $0.id == copyID }) {
                        next.messages[index].confirmedSend = true
                        next.messages[index].reactionTargetID = outgoing.reactionTargetID ?? next.messages[index].reactionTargetID
                    } else {
                        next.receiveSMS(RelaySMS(id: copyID, address: outgoing.address, body: outgoing.body,
                                                date: outgoing.date.timeIntervalSince1970 * 1_000, direction: "out",
                                                confirmedSend: copyID == messageID ? true : nil,
                                                reactionTargetID: outgoing.reactionTargetID))
                    }
                    next.reconcileSentSMS()
                    if saveLocalData(next) { outgoingSMS = nil }
                    else { keepPendingReaction = outgoing.reactionTargetID != nil }
                }
            }
            needsSync = true
            syncNow()
        } else if outgoingSMS?.id == id, outgoingSMS?.reactionTargetID != nil {
            outgoingSMS = nil
            notice = ezText("Could not send this reaction. Check the connection and message length.")
        }
        if !keepPendingReaction { LocalVault.clearPendingSMS() }
        completion?(sent, message)
    }

    // MARK: CallKit actions

    /// The pairing secrets that sign VoIP pushes. Before the vault opens (a cold PushKit launch, or a failed
    /// restore while locked), they come straight from the Keychain so a push can still be verified.
    private var pushKeys: [Data] {
        if vaultRead || pairing != nil { return [pairing?.secret, pairing?.next].compactMap { $0 } }
        return LocalVault.pairingSecrets()
    }

    private func pushRoutes(for keys: [Data]) -> Set<String> {
        Set(keys.map { secret in
            HMAC<SHA256>.authenticationCode(for: Data("ezcall-voip-route-v1".utf8), using: SymmetricKey(data: secret))
                .map { String(format: "%02x", $0) }.joined()
        })
    }

    private func savePushRevocations() {
        LocalVault.savePendingPushRevocations(pushRevocations.mapValues { Array($0) })
    }

    /// Records revocations for every route of the current pairing before its secret is deleted, so the
    /// push server stops waking this iPhone even if the request can't be sent right now.
    private func rememberPushRevocations() {
        let token = voipToken ?? LocalVault.lastVoIPToken()
        for route in pushRoutes(for: pushKeys) {
            var tokens = Set<String>()
            if let token { tokens.insert(token) }
            if let wanted = pushWanted[route] { tokens.insert(wanted) }
            if let registered = pushRegistered[route] { tokens.insert(registered.token) }
            guard !tokens.isEmpty else { continue }
            pushRevocations[route, default: []].formUnion(tokens)
        }
        savePushRevocations()
    }

    private func syncPushRoutes(revoking tokenToRevoke: String? = nil) {
        if let token = tokenToRevoke ?? voipToken {
            let pending = pushRevocations
            let routes: Set<String> = connectionPaused || tokenToRevoke != nil ? [] : pushRoutes(for: pushKeys)
            for (route, previousToken) in pushWanted where !routes.contains(route) {
                pushRevocations[route, default: []].insert(previousToken)
                if let registered = pushRegistered[route] { pushRevocations[route, default: []].insert(registered.token) }
            }
            if let tokenToRevoke {
                for route in pushRoutes(for: pushKeys) { pushRevocations[route, default: []].insert(tokenToRevoke) }
            }
            for route in routes { pushRevocations.removeValue(forKey: route) }
            pushWanted = Dictionary(uniqueKeysWithValues: routes.map { ($0, token) })
            if pushRevocations != pending { savePushRevocations() }
        } else if pushRevocations.isEmpty {
            return
        }
        guard pushRegistration == nil else { return }
        pushRegistration = Task { [weak self] in
            await self?.flushPushRoutes()
        }
    }

    private func flushPushRoutes() async {
        defer { pushRegistration = nil }
        for delay in [0, 2, 5, 15, 30, 60] {
            if delay > 0 { try? await Task.sleep(for: .seconds(delay)) }
            let registrations = pushWanted.filter { route, token in
                guard let registered = pushRegistered[route], registered.token == token else { return true }
                return registered.date.timeIntervalSinceNow < -86_400
            }
            if pushRevocations.isEmpty && registrations.isEmpty { return }
            for (route, tokens) in pushRevocations {
                for token in tokens where pushWanted[route] == nil {
                    if await postPushRoute(route, token: token, revoke: true) {
                        pushRevocations[route]?.remove(token)
                        if pushRevocations[route]?.isEmpty == true { pushRevocations.removeValue(forKey: route) }
                        if pushRegistered[route]?.token == token { pushRegistered.removeValue(forKey: route) }
                        savePushRevocations()
                    }
                }
            }
            for (route, token) in registrations where pushWanted[route] == token {
                if await postPushRoute(route, token: token, revoke: false) {
                    pushRegistered[route] = (token, Date())
                    if pushWanted[route] == nil {
                        pushRevocations[route, default: []].insert(token)
                        savePushRevocations()
                    }
                }
            }
        }
    }

    private func postPushRoute(_ route: String, token: String, revoke: Bool) async -> Bool {
        let url = URL(string: "https://ezcall-push.chbkn.dev/v1/device")!
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 10
        request.setValue("Bearer \(route)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let body: [String: Any] = ["token": token, "revoke": revoke, "environment": PushRouteEnvironment.current]
        request.httpBody = try? JSONSerialization.data(withJSONObject: body)
        guard let (_, response) = try? await URLSession.shared.data(for: request),
              let response = response as? HTTPURLResponse else { return false }
        logger.info("Push registration HTTP \(response.statusCode, privacy: .public)")
        return (200..<300).contains(response.statusCode)
    }

    private func validatedPushCall(_ fields: [AnyHashable: Any]) -> UUID? {
        guard !connectionPaused, let call = fields["call"] as? String, let id = UUID(uuidString: call),
              id.uuidString.lowercased() == call, let at = fields["at"] as? Int64,
              let proof = fields["proof"] as? String, proof.utf8.count == 64 else { return nil }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        guard WakeDecision.fresh(at, now: now) else { return nil }
        let hex = Array(proof.utf8)
        var digest = Data()
        for offset in stride(from: 0, to: hex.count, by: 2) {
            guard let byte = UInt8(String(decoding: hex[offset...offset + 1], as: UTF8.self), radix: 16) else { return nil }
            digest.append(byte)
        }
        let message = Data("ezcall-voip-call-v1\n\(call)\n\(at)".utf8)
        return pushKeys.contains {
            HMAC<SHA256>.isValidAuthenticationCode(digest, authenticating: message, using: SymmetricKey(data: $0))
        } ? id : nil
    }

    func callAnswer(_ id: UUID) -> Bool {
        if pushRings.contains(id) {
            queuedAnswer = id
            scheduleInternet(urgent: true)
            tryConnect()
            return true
        }
        guard let call = managedCalls[id] ?? activeCall, call.state == .ringing, call.call_control != false, UUID(uuidString: call.id) == id,
              call.managed == true || outgoingDial == nil,
              (handshake == .authenticated && callControl) || callReconnecting else { return false }
        guard canAnswerWithAudio(call) else {
            report("Allow the microphone for ezcall in iPhone Settings to talk on calls.")
            return false
        }
        callMuted(false)
        queuedAnswer = id
        if !callReconnecting { sendQueuedAnswer(id) }
        guard handshake == .authenticated || callReconnecting else { return false }
        feedback = nil
        phoneCall = PhoneCall(id: id, address: call.address)
        return true
    }

    private func sendQueuedAnswer(_ id: UUID) {
        guard queuedAnswer == id, calls.isAnswering(id), handshake == .authenticated else { return }
        if let call = managedCalls[id] ?? activeCall, !canAnswerWithAudio(call) {
            queuedAnswer = nil
            calls.ended(id, reason: .failed)
            report("Allow the microphone for ezcall in iPhone Settings to talk on calls.")
            return
        }
        send(type: "call_answer", id: id.uuidString.lowercased())
        if handshake == .authenticated {
            queuedAnswer = nil
            logger.info("Sent answer request to Android")
        }
    }

    private func canAnswerWithAudio(_ call: RelayCall) -> Bool {
        !supportsPersistentCall || audioMode != .twoWay || RelayMicrophonePermission.current == .granted
    }

    func ringPresented(_ id: UUID) {
        guard handshake == .authenticated, supportsRingPresentation, callControl,
              let call = managedCalls[id] ?? activeCall, call.id == id.uuidString.lowercased(),
              call.state == .ringing, call.call_control != false, canAnswerWithAudio(call) else { return }
        send(type: "ring_presented", id: call.id)
    }

    func canEndRelayCall(_ id: UUID) -> Bool {
        relayEndAllowed(senderCanEndCall) ||
            (outgoingDial?.id == id && outgoingDial?.sent == false) || takeoverID == id
    }

    func callHangUp(_ id: UUID, keepPresentation: Bool = false) {
        guard canEndRelayCall(id) else { return }
        guard hangUpConfirmations[id] == nil else { return }
        if outgoingDial?.id == id && outgoingDial?.sent == false {
            closeOutgoingDial(id)
            return
        }
        if pushRings.remove(id) != nil {
            pendingPushDecline = (id, ContinuousClock.now.advanced(by: .seconds(18)), false)
            hangUpConfirmations[id] = after(20) { relay in
                guard relay.hangUpConfirmations.removeValue(forKey: id) != nil else { return }
                if relay.pendingPushDecline?.id == id { relay.pendingPushDecline = nil }
                relay.report("Android didn’t confirm the call ended. Check the call on Android.")
            }
            clearCallPresentation(id)
            scheduleInternet(urgent: true)
            tryConnect()
            resumeSyncAfterCall()
            return
        }
        if takeoverID == id {
            takeoverID = nil
            if handshake == .authenticated {
                send(["type": "call_control", "id": id.uuidString.lowercased(), "action": "handset"])
            }
            return
        }
        if activeCall?.id == id.uuidString.lowercased(), activeCall?.call_control == false { return }
        if data.declineRingingCall(id.uuidString.lowercased()) { persistLiveCalls() }
        hangUpConfirmations.removeValue(forKey: id)?.invalidate()
        // A dropped end indication must not cause another disconnect command.
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self] in
            guard let self, self.hangUpConfirmations[id] != nil, self.supportsEndStatus, self.handshake == .authenticated else { return }
            self.send(type: "call_end_status", id: id.uuidString.lowercased())
        }
        hangUpConfirmations[id] = after(20) { relay in
            if relay.hangUpConfirmations.removeValue(forKey: id) != nil {
                relay.report("Android didn’t confirm the call ended. Check the call on Android.")
            }
        }
        if handshake != .authenticated, callReconnecting,
           recoveryCallID == id || sentOutgoingCall?.id == id,
           let recoveryDeadline {
            let deadline = recoveringPersistentCall ? ContinuousClock.now.advanced(by: .seconds(18)) : recoveryDeadline
            pendingHangUp = (id, deadline)
            logger.notice("Queued SIM hangup during Bluetooth recovery")
        }
        if !keepPresentation { clearCallPresentation(id) }
        guard handshake == .authenticated else { return }
        logger.notice("Sending SIM hangup over the authenticated link")
        sendHangUp(id)
    }

    private func sendHangUp(_ id: UUID) {
        guard relayEndAllowed(senderCanEndCall) else {
            hangUpConfirmations.removeValue(forKey: id)?.invalidate()
            report("End this call on Android.")
            return
        }
        let current = managedCalls[id] ?? activeCall
        if supportsRingingDecline && (pendingPushDecline?.id == id ||
            (current?.id == id.uuidString.lowercased() && current?.state == .ringing && !calls.isAnswering(id))) {
            send(type: "call_decline", id: id.uuidString.lowercased())
            return
        }
        send(type: "call_end", id: id.uuidString.lowercased())
        // Android can cancel a dial before it has a final Telecom call to report.
        guard handshake == .authenticated, sentOutgoingCall?.id == id, phoneCall?.connectedAt == nil else { return }
        if callReconnecting { finishCallRecovery() }
        if activeCall.flatMap({ UUID(uuidString: $0.id) }) == id { activeCall = nil }
        managedCalls.removeValue(forKey: id)
        managedConnectedAt.removeValue(forKey: id)
        closeOutgoingDial(id)
    }

    private func confirmHangUp(_ id: UUID) {
        hangUpConfirmations.removeValue(forKey: id)?.invalidate()
        if pendingHangUp?.id == id { pendingHangUp = nil }
        if pendingPushDecline?.id == id { pendingPushDecline = nil }
    }

    private func consumePushDecline(_ call: RelayCall) -> Bool {
        guard let decline = pendingPushDecline, call.id == decline.id.uuidString.lowercased() else { return false }
        guard call.state == .ringing, call.call_control != false, ContinuousClock.now < decline.deadline,
              let id = UUID(uuidString: call.id), canEndRelayCall(id) else {
            pendingPushDecline = nil
            return false
        }
        if !decline.sent {
            pendingPushDecline?.sent = true
            sendHangUp(decline.id)
            _ = after(6) { relay in
                if relay.hangUpConfirmations[id] != nil, relay.supportsEndStatus, relay.handshake == .authenticated {
                    relay.send(type: "call_end_status", id: call.id)
                }
            }
        }
        return true
    }

    /// CallKit ended a call that Android doesn't let this iPhone end. Android keeps the call; only the iPhone
    /// presentation ends. A ringing call stays silent here until Android reports it ended.
    func endPresentationOnly(_ id: UUID, ringing: Bool) {
        pushRings.remove(id)
        if ringing {
            silencedRings.insert(id)
            if silencedRings.count > 16, let oldest = silencedRings.first(where: { $0 != id }) { silencedRings.remove(oldest) }
        }
        callPresentationEnded(id)
        if !ringing { report("End this call on Android.") }
    }

    func callPresentationEnded(_ id: UUID) {
        if audioCallID == id { notifyPhoneAudio(ready: false) }
        clearCallPresentation(id)
    }

    private func clearCallPresentation(_ id: UUID) {
        if audioCallID == id { stopAudio() }
        guard sentOutgoingCall?.id != id else { return }
        if queuedAnswer == id { queuedAnswer = nil }
        dialDeadlines.removeValue(forKey: id)?.invalidate()
        if recoveryCallID == id {
            finishCallRecovery()
            if activeCall?.id == id.uuidString.lowercased() { activeCall = nil }
        }
    }

    func callDial(_ id: UUID, number: String) -> Bool {
        if outgoingDial?.id != id {
            // Phone Recents can submit a new start action. A cancelled app action may also arrive late.
            guard outgoingCallIDs.insert(id).inserted, outgoingDial == nil, phoneCall == nil,
                  handshake == .authenticated, canDial else { return false }
            guard !CarrierEntry.isCode(number) else {
                report("Use Carrier code (USSD) in Keypad to send this code.")
                return false
            }
            let appIsActive = UIApplication.shared.applicationState == .active
            let canNotify = alerts == .authorized || alerts == .provisional || alerts == .ephemeral
            guard !awaitingSIMStatus, dialSIMChoice == nil, handsetDial == nil,
                  !requestDialSIMIfNeeded(number, systemUI: true, sceneID: nil) else { return false }
            if needsHandsetAudioWarning && (appIsActive || canNotify) {
                if handsetDial == nil {
                    handsetDial = (number, nil, true, nil)
                    if !appIsActive {
                        alert(ezText("Open EasyCall to continue this call using the Android phone for audio."),
                              title: ezText("Call Audio Unavailable"), id: "handset-audio-warning")
                    }
                }
                return false
            }
            if let message = outgoingAudioProblem { report(message); return false }
            systemCallUIIDs.insert(id)
            prepareOutgoingDial(id, number: number)
        }
        guard outgoingDial?.id == id, outgoingDial?.sent == false, phoneCall?.id == id else { return false }
        guard handshake == .authenticated, canDial else {
            failOutgoingDial(id, message: "Connect to your Android to make calls.")
            return false
        }
        if let message = outgoingAudioProblem { failOutgoingDial(id, message: message); return false }
        send(OutgoingRequest(type: "call_dial", id: id.uuidString.lowercased(), address: number, sim: outgoingDial?.sim))
        guard handshake == .authenticated else { return false }
        outgoingDial?.sent = true
        logger.info("Sent outgoing dial to Android: \(id.uuidString, privacy: .public)")
        dialDeadlines.removeValue(forKey: id)?.invalidate()
        dialDeadlines[id] = after(25) { relay in
            relay.failOutgoingDial(id, message: "Android didn’t confirm the call. Check Android before retrying.")
        }
        return true
    }

    func phoneCallConnected(_ id: UUID, at date: Date) {
        guard phoneCall?.id == id, phoneCall?.connectedAt == nil else { return }
        phoneCall?.connectedAt = date
    }

    func phoneCallEnded(_ id: UUID) {
        if incomingAudioOffer.flatMap({ UUID(uuidString: $0.id) }) == id { incomingAudioOffer = nil }
        // CallKit can end its presentation while the Android SIM call is still live.
        guard outgoingDial?.id != id else { return }
        systemCallUIIDs.remove(id)
        guard phoneCall?.id == id else { return }
        phoneCall = nil
        let callID = id.uuidString.lowercased()
        if activeCall?.id == callID, activeCall?.call_control == false { return }
        if managedCalls[id] == nil, data.endCalls(matching: id.uuidString.lowercased()) { persistLiveCalls() }
    }

    func endPhoneCall(_ id: UUID) {
        guard let call = phoneCall, call.id == id, canEndRelayCall(id) else { return }
        phoneCall?.endFailed = false
        if calls.has(id), !call.endFailed {
            calls.requestEnd(id)
        } else if outgoingDial?.id == id {
            if outgoingDial?.sent == false { closeOutgoingDial(id) }
            else if handshake == .authenticated || callReconnecting { callHangUp(id) }
            else { phoneCallEndFailed(id) }
        } else if canSendHangUpWithoutCallKit(id) {
            callHangUp(id, keepPresentation: true)
        }
    }

    func phoneCallEndFailed(_ id: UUID) {
        guard phoneCall?.id == id else { return }
        phoneCall?.endFailed = true
        if canSendHangUpWithoutCallKit(id) { callHangUp(id, keepPresentation: true) }
    }

    private func canSendHangUpWithoutCallKit(_ id: UUID) -> Bool {
        guard handshake == .authenticated || callReconnecting else { return false }
        if sentOutgoingCall?.id == id { return true }
        if let managed = managedCalls[id] {
            return managed.owned && (managed.state == .active || managed.state == .held)
        }
        guard let call = activeCall, call.id == id.uuidString.lowercased(), call.call_control != false else { return false }
        return call.state == .active
    }

    var canPlayKeypadTones: Bool { !calls.hasOngoingCall }

    var canMutePhoneCall: Bool { callAudioActive && callAudio?.uplink == true }

    var canChangeCallOutput: Bool { calls.audioActive && callAudioEngineRunning && !callReconnecting }

    var canSendCallTones: Bool {
        if let id = phoneCall?.id, canSendSystemTone(id) { return true }
        guard handshake == .authenticated, let call = phoneCall, call.id == audioCallID,
              call.connectedAt != nil, canMutePhoneCall, !callReconnecting else { return false }
        return callAudio?.senderDtmf == true || !muted
    }

    func sendCallTone(_ digit: Character, for id: UUID) -> Bool {
        guard "0123456789*#".contains(digit) else { return false }
        if numberTest && id == audioCallID {
            guard callAudioActive, let session = audioSession, let ready = pendingReadyID,
                  ready > 0, digit.isNumber, canSendCallTones else { return false }
            return send(NumberDigit(id: id.uuidString.lowercased(), audio_session: session,
                                    ready_id: ready, digit: String(digit)))
        }
        if canSendSystemTone(id) {
            send(["type": "call_dtmf", "id": id.uuidString.lowercased(), "digit": String(digit)])
            return handshake == .authenticated
        }
        guard phoneCall?.id == id, canSendCallTones, let callAudio else { return false }
        if callAudio.senderDtmf {
            send(["type": "call_dtmf", "id": id.uuidString.lowercased(), "digit": String(digit)])
            return handshake == .authenticated
        }
        return callAudio.enqueueTone(digit)
    }

    func togglePhoneCallMute(_ id: UUID) {
        guard phoneCall?.id == id, canMutePhoneCall else { return }
        calls.requestMute(id, muted: !muted)
    }

    func callMuted(_ muted: Bool) {
        guard self.muted != muted else { return }
        microphoneMuteChangedAt = .now
        self.muted = muted
        callAudio?.muted = muted
        audioReport?.finishDownlink()
        audioReport?.add(.microphoneMuted, details: ["muted": muted])
        if muted {
            pendingAudioWrites.removeAll(keepingCapacity: true)
            coc?.discardUnwrittenAudio()
            startMutedCoCAudio()
        } else {
            mutedCoCAudioTimer?.cancel()
            mutedCoCAudioTimer = nil
        }
    }

    private func startMutedCoCAudio() {
        guard muted, callMedia == .coc, callAudio?.uplink == true, callAudioEngineRunning,
              mutedCoCAudioTimer == nil else { return }
        // Keep the duplex link paced when microphone packets stop, even if the input tap stops too.
        mutedCoCAudioTimer = Task { [weak self] in
            while !Task.isCancelled, self != nil {
                self?.sendMutedCoCAudio()
                try? await Task.sleep(for: .milliseconds(20))
            }
        }
    }

    private func sendMutedCoCAudio() {
        guard muted, callAudioActive, !callReconnecting, handshake == .authenticated, let coc, coc.writable,
              let packet = callAudio?.mutedCoCPacket() else { return }
        _ = coc.send(packet)
        coc.discardUnwrittenAudio()
    }

    func callAudioSession(_ active: Bool) {
        guard let callAudio else { return }
        if callReconnecting {
            if !active { pauseWiFiAudioDuringRecovery() }
            return
        }
        if active {
            startCallAudioEngine(callAudio, keepingConnection: false)
        } else {
            pauseAudioEngine()
            audioReport?.bluetoothWritable()
            audioReport?.add(.sessionPaused)
            notifyPhoneAudio(ready: false)
        }
    }

    func callOutputChanged(_ id: UUID) {
        guard id == audioCallID, callAudioEngineRunning, calls.audioActive else { return }
        scheduleRouteRestart(activation: audioActivation, retries: 2)
    }

    // Speaker overrides can deliver several configuration changes before the input format settles.
    private func scheduleRouteRestart(activation: UUID, retries: Int) {
        guard activation == audioActivation, routeRestart == nil else { return }
        routeRestart = after(retries == 2 ? 0.12 : 0.25) { relay in
            relay.routeRestart = nil
            guard relay.audioActivation == activation, relay.calls.audioActive,
                  let audio = relay.callAudio, let id = relay.audioCallID,
                  relay.hangUpConfirmations[id] == nil else { return }
            let connected = relay.callAudioActive
            relay.pauseAudioEngine(keepingConnection: connected)
            relay.startCallAudioEngine(audio, keepingConnection: connected, routeRetries: retries)
        }
    }

    private func startCallAudioEngine(_ callAudio: CallAudio, keepingConnection: Bool, routeRetries: Int = 0) {
        guard !callAudioEngineRunning else { return }
        let activation = UUID()
        audioActivation = activation
        do {
            try callAudio.start(activation: activation) { [weak self] in
                DispatchQueue.main.async {
                    guard let self, self.audioActivation == activation, self.callAudioEngineRunning,
                          self.microphoneReadiness.verify(activation) else { return }
                    self.microphoneInputTimeout?.cancel()
                    self.microphoneInputTimeout = nil
                    if !keepingConnection || !self.callAudioActive {
                        if self.audioSession == nil { self.callAudioActive = true }
                        self.notifyPhoneAudio(ready: true)
                    }
                }
            }
            callAudioEngineRunning = true
            callAudioActive = keepingConnection || audioSession == nil
            startMutedCoCAudio()
            audioReport?.add(.engineStarted, details: ["uplink": callAudio.uplink])
            if callAudio.uplink {
                awaitMicrophoneInput(activation, routeRetries: routeRetries)
            } else if !keepingConnection && audioSession != nil {
                notifyPhoneAudio(ready: true)
            }
        } catch {
            if routeRetries > 0 {
                scheduleRouteRestart(activation: activation, retries: routeRetries - 1)
                return
            }
            pauseAudioEngine()
            audioReport?.add(.engineStartFailed)
            notifyPhoneAudio(ready: false)
            logger.error("Call audio engine failed: \(error.localizedDescription, privacy: .public)")
            feedback = "Couldn’t start call audio on this iPhone."
        }
    }

    private func awaitMicrophoneInput(_ activation: UUID, routeRetries: Int) {
        let deadline = microphoneReadiness.arm(activation)
        microphoneInputTimeout = Task { [weak self] in
            try? await ContinuousClock().sleep(until: deadline)
            guard !Task.isCancelled, let self, self.audioActivation == activation,
                  self.microphoneReadiness.expire(activation) else { return }
            self.microphoneInputTimeout = nil
            if routeRetries > 0 {
                self.scheduleRouteRestart(activation: activation, retries: routeRetries - 1)
                return
            }
            self.pauseAudioEngine()
            self.audioReport?.add(.microphoneInputTimedOut)
            self.notifyPhoneAudio(ready: false)
        }
    }

    private func pauseAudioEngine(keepingConnection: Bool = false) {
        if !keepingConnection { pezhvakTurn = nil }
        routeRestart?.invalidate()
        routeRestart = nil
        mutedCoCAudioTimer?.cancel()
        mutedCoCAudioTimer = nil
        microphoneInputTimeout?.cancel()
        microphoneInputTimeout = nil
        microphoneReadiness.cancel(keepingDeadline: keepingConnection)
        audioActivation = UUID()
        callAudioEngineRunning = false
        if !keepingConnection {
            callAudioActive = false
            lastWiFiAudioAt = nil
            setReceivedCallTransport(nil)
        }
        if let counters = callAudio?.playbackCounters {
            audioReport?.add(.playout, details: ["underruns": counters.underruns, "trims": counters.trims])
        }
        callAudio?.stop()
        pendingAudioWrites.removeAll(keepingCapacity: true)
        coc?.stopWaitingForWritable()
        audioWriteTimer?.cancel()
        audioWriteTimer = nil
        nextAudioWriteAt = .now
    }

    private func notifyPhoneAudio(ready: Bool) {
        let type = ready ? "audio_ready" : "audio_paused"
        let previous = pendingReadyID
        if !ready { pendingReadyID = nil; pezhvakTurn = nil }
        guard supportsAudioRedirect, handshake == .authenticated, let id = audioCallID else { return }
        if let session = audioSession {
            let revision: Int
            if ready {
                guard previous == nil else { return }
                lastReadyID += 1
                revision = lastReadyID
                pendingReadyID = revision
            } else {
                guard let previous else { return }
                revision = previous
            }
            send(["type": type, "id": id.uuidString.lowercased(),
                  "audio_session": String(session), "ready_id": String(revision)])
        } else if ready && previous == nil {
            pendingReadyID = 0
            send(type: type, id: id.uuidString.lowercased())
        } else if !ready {
            send(type: type, id: id.uuidString.lowercased())
        }
    }

    func callsReset() {
        callAudioSession(false)
        stopAudio()
        // Android can still finish a dial after CallKit resets.
        if sentOutgoingCall != nil { return }
        if let id = outgoingDial?.id { closeOutgoingDial(id) }
        if let id = phoneCall?.id { phoneCallEnded(id) }
        phoneCall = nil
        queuedAnswer = nil
        if callReconnecting { activeCall = nil }
        finishCallRecovery()
        dialDeadlines.values.forEach { $0.invalidate() }
        dialDeadlines.removeAll()
    }

    func callFailed(_ message: String) {
        report(message)
    }

    private func report(_ message: String) {
        feedback = message
        notice = message
    }

    /// Removes a failed SMS from its conversation.
    func discardOutgoingSMS(_ id: String) {
        guard outgoingSMS?.id == id, smsRequest != id else { return }
        outgoingSMS = nil
    }

    func name(for address: String) -> String {
        if address.isEmpty { return ezText("Unknown") }
        return contactName(for: address) ?? address
    }

    /// The synced contact name for a phone number, or nil when the number isn't a contact.
    func contactName(for address: String) -> String? {
        guard let name = contact(for: address)?.name.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty else { return nil }
        return name
    }

    /// The address of an existing SMS thread with this number, so contacts open the right conversation.
    func threadAddress(for number: String) -> String {
        DialLink.threadAddress(for: number, among: data.messages.map(\.address), country: data.smsLocal?.senderCountry)
    }

    /// The synced contact that owns a phone number.
    func photo(for address: String) -> String? {
        contact(for: address)?.photo
    }

    func contact(for address: String) -> RelayContact? {
        contactIndex.contact(for: address)
    }

    private struct VaultLoadResult: Sendable {
        let pairing: PairingRecord?
        let inboxKey: Data?
        let data: RelayData
        let generation: UUID?
        let pendingSMS: PendingSMSRequest?
        let contacts: RelayContactIndex
    }

    private func restoreVault() {
        guard !vaultRestoreInProgress else { return }
        vaultRestoreInProgress = true
        vaultLoading = true
        let unlocked = UIApplication.shared.isProtectedDataAvailable
        let record: PairingRecord?
        let storedKey: Data?
        do {
            record = try LocalVault.loadPairing(canInitialize: unlocked)
            storedKey = try LocalVault.inboxKey()
        } catch {
            vaultRestoreInProgress = false
            vaultLoading = false
            LocalVault.currentGeneration = nil
            status = .unavailable
            feedback = unlocked ? "Couldn’t open the saved inbox. Your data was kept."
                : "Unlock this iPhone to read the saved link."
            return
        }
        let key = storedKey ?? record?.cacheKey
        let worker = Task.detached(priority: .userInitiated) { () throws -> VaultLoadResult in
            let snapshot = try LocalVault.loadSnapshot(using: key)
            var restored = snapshot.data
            var loadedGeneration = snapshot.generation
            var inboxKey = storedKey
            if let archive = try LocalVault.loadArchive() {
                let archiveKey = key ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
                restored.keepHistory(from: archive)
                try LocalVault.keepInboxKey(archiveKey)
                let generation = UUID()
                try LocalVault.writeRestoredSnapshot(restored, using: archiveKey, generation: generation)
                loadedGeneration = generation
                inboxKey = archiveKey
                try LocalVault.removeArchive()
            }
            let pending = record.flatMap { LocalVault.pendingSMS(using: $0.cacheKey) }
            return VaultLoadResult(pairing: record, inboxKey: inboxKey, data: restored,
                                   generation: loadedGeneration, pendingSMS: pending,
                                   contacts: RelayContactIndex(restored))
        }
        vaultLoadTask = Task { [weak self] in
            let result: Result<VaultLoadResult, Error>
            do { result = .success(try await worker.value) }
            catch { result = .failure(error) }
            guard let self else { return }
            self.vaultRestoreInProgress = false
            self.applyRestoredVault(result, unlocked: unlocked)
            self.vaultLoadTask = nil
            self.vaultLoading = false
        }
    }

    /// Waits for the cold-start vault restore so callers that can suspend never act on a half-open inbox.
    func waitUntilVaultReady() async {
        start()
        while !vaultRead {
            guard let task = vaultLoadTask else { return }
            await task.value
            if vaultRead || !vaultRestoreInProgress { return }
        }
    }

    private func applyRestoredVault(_ result: Result<VaultLoadResult, Error>, unlocked: Bool) {
        switch result {
        case .failure:
            LocalVault.currentGeneration = nil
            status = .unavailable
            feedback = unlocked ? "Couldn’t open the saved inbox. Your data was kept."
                : "Unlock this iPhone to read the saved link."
        case .success(let loaded):
            LocalVault.currentGeneration = loaded.generation
            inboxKey = loaded.inboxKey
            pairing = loaded.pairing
            if loaded.pairing != nil { registerForVoIPPushes() }
            data = loaded.data
            if loaded.pairing != nil {
                lastSyncedAt = UserDefaults.standard.object(forKey: lastSyncPreference) as? Date
            }
            if status == .unavailable { feedback = nil }
            if let pending = loaded.pendingSMS {
                smsRequest = pending.id
                if let reaction = pending.reaction {
                    outgoingSMS = OutgoingSMS(id: pending.id, address: reaction.address, body: reaction.body,
                                              date: reaction.timestamp, sim: nil, canStoreInHistory: true,
                                              reactionTargetID: reaction.reactionTargetID)
                }
                smsStatusLookup = true
                sendingSMS = true
            }
            vaultRead = true
            isPaired = loaded.pairing != nil
            updateNotificationBadge()
            indexContacts(loaded.contacts)
            finishSMSNotificationCodeCopy()
            refreshPasscodes()
            guard loaded.pairing != nil else { return }
            let endedCalls = data.endCalls()
            let reconciledSMS = data.reconcileSentSMS()
            let needsCallBaseline = data.callsViewedAt == nil
            if needsCallBaseline { data.callsViewedAt = .now }
            if endedCalls || needsCallBaseline || reconciledSMS { persist() }
            status = connectionPaused ? .paused : .waiting
            if !connectionPaused { prepareBluetooth() }
            if #available(iOS 16.2, *), Self.supportsLiveStatus,
               let activity = Activity<RelayActivityAttributes>.activities.first(where: {
                $0.activityState == .active || $0.activityState == .stale
            }) {
                trackLiveStatus(activity)
            }
        }
    }

    private func refreshAlerts() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            DispatchQueue.main.async {
                guard let self else { return }
                self.alerts = settings.authorizationStatus
                self.badgesDisabled = settings.badgeSetting == .disabled
                self.allowsWidgetPreviews = WidgetConnection.allowsPreviews(settings)
                self.updateNotificationBadge()
                self.publishWidgetHistory()
            }
        }
    }

    private var shouldConnect: Bool {
        isPairing || (pairing != nil && !connectionPaused)
    }

    private var pendingModemHost: String?
    private var modemHost: String? { pendingModemHost ?? pairing?.modemHost }
    var usesModem: Bool { modemHost != nil }
    var modemMessagesAvailable: Bool { canSendSMS || sharing?.texts == true || !data.messages.isEmpty }
    var modemAdminURL: URL? {
        guard usesModem, handshake == .authenticated, let host = modemLink?.host,
              RelayWire.privateIPv4(host) else { return nil }
        return URL(string: "http://\(host)/")
    }
    var deviceStatusTitle: String {
        guard usesModem else { return status.title }
        switch status {
        case .connected: return "Connected via modem Wi-Fi"
        case .waiting, .searching, .connecting: return "Connecting to modem"
        default: return status.title
        }
    }
    private var modemLink: ModemLink?
    private var modemRetry: Timer?
    private var modemHeartbeat: Timer?
    private var modemAttempts = 0
    private var modemLastReply = Date.distantPast

    private func startModem() {
        guard shouldConnect, let host = modemHost, modemLink == nil, modemRetry == nil,
              handshake == .idle else { return }
        // Try the new Wi-Fi gateway on alternate retries if DHCP changed the modem address.
        // Never replace a saved address until the peer has proved the pairing key.
        var destination = host
        if !isPairing && modemAttempts % 2 == 1 && pathMonitor.currentPath.usesInterfaceType(.wifi) {
            for gateway in pathMonitor.currentPath.gateways {
                if case let .hostPort(.ipv4(address), _) = gateway, RelayWire.privateIPv4(address.debugDescription) {
                    destination = address.debugDescription
                    break
                }
            }
        }
        guard let route = ModemLink(host: destination) else { status = .unavailable; return }
        modemLink = route
        status = .connecting
        armHandshakeDeadline(12, "Join the modem Wi-Fi and allow Local Network access in Settings.")
        route.opened = { [weak self, weak route] in
            guard let self, let route, self.modemLink === route, self.shouldConnect else { return }
            self.internetConnected = true
            self.status = .authenticating
            self.armHandshakeDeadline(12, "The secure link was interrupted.")
            let key = P256.KeyAgreement.PrivateKey()
            self.clientKey = key
            self.handshake = .serverHello
            let keys = self.pendingSecret.map { [$0] } ?? self.pushKeys
            do {
                try self.enqueue(RelayWire.receiverHello(Data([1]) + key.publicKey.x963Representation, keys: keys))
            } catch { self.lostModem() }
        }
        route.packet = { [weak self, weak route] data, voice in
            guard let self, let route, self.modemLink === route else { return }
            if voice {
                guard self.handshake == .authenticated else { throw WireError.malformed }
                self.receiveCallAudio(data, over: .gatt)
            } else {
                try self.receive(data)
                self.modemLastReply = Date()
            }
        }
        route.ended = { [weak self, weak route] in
            guard let self, let route, self.modemLink === route else { return }
            self.lostModem()
        }
        route.start()
    }

    private func closeModem() {
        modemRetry?.invalidate()
        modemRetry = nil
        modemHeartbeat?.invalidate()
        modemHeartbeat = nil
        modemLink?.close()
        modemLink = nil
    }

    private func lostModem() {
        guard modemLink != nil else { return }
        closeModem()
        internetConnected = false
        clearSession()
        guard shouldConnect, usesModem else { return }
        status = .searching
        modemAttempts = modemAttempts >= 5 ? 4 : modemAttempts + 1
        let delay = [1.0, 2, 4, 8, 12][min(modemAttempts - 1, 4)]
        modemRetry = after(isPairing || callReconnecting ? 1 : delay) { relay in
            relay.modemRetry = nil
            relay.startModem()
        }
    }

    private func heartbeatModem() {
        modemHeartbeat?.invalidate()
        guard modemLink != nil, handshake == .authenticated else { return }
        guard Date().timeIntervalSince(modemLastReply) < 35 else { lostModem(); return }
        guard send(["type": "modem_ping"]) else { return }
        modemHeartbeat = after(10) { $0.heartbeatModem() }
    }

    private func resumeModem() {
        guard usesModem, shouldConnect else { return }
        if handshake == .authenticated { heartbeatModem() }
        if modemLink == nil {
            modemRetry?.invalidate()
            modemRetry = nil
            startModem()
        }
    }

    private func prepareBluetooth() {
        guard shouldConnect else { return }
        if usesModem { resumeModem(); return }
        if let manager {
            centralManagerDidUpdateState(manager)
        } else {
            manager = CBCentralManager(delegate: self, queue: nil, options: [
                CBCentralManagerOptionRestoreIdentifierKey: "app.xcall.ble.central",
                CBCentralManagerOptionShowPowerAlertKey: false
            ])
        }
    }

    private let pathMonitor = NWPathMonitor()
    private var lastPath: Int?
    private var preferredHub = 0
    private var internetFailure: String?
    private var internetHeadStart: Timer?
    private var triedInternetFirst = false
    private var linkPreference: Int { UserDefaults.standard.integer(forKey: "internetRoutePriority") }
    func routePreferenceChanged() {
        guard !usesModem, routeIdle, !internetConnected, pushRings.isEmpty, pendingPushDecline == nil else { return }
        if internetOnly {
            manager?.stopScan()
            if let peripheral { cancelConnection(peripheral) }
            status = .searching
            scheduleInternet(urgent: true)
        } else {
            tryConnect()
        }
    }

    private var internetOnly: Bool { usesModem || (linkPreference == 3 && pairing != nil && !isPairing) }
    private var routeIdle: Bool {
        shouldConnect && isPaired && !isPairing && !calls.hasOngoingCall && activeCall == nil &&
            !callReconnecting && !callAudioActive && !testing && handshake == .idle
    }

    var activeInternetLink: InternetLink? {
        internetConnected && handshake == .authenticated && status == .connected ? internet : nil
    }

    var internetRouteLabel: String {
        if usesModem {
            return status == .connected ? "Connected via modem Wi-Fi" : "Join the modem Wi-Fi and allow Local Network access in Settings."
        }
        if handshake == .authenticated && status == .connected {
            if callAudioActive && callMedia == .wifi && !internetConnected { return "Call audio via Wi-Fi" }
            return internetConnected ? "Connected via Internet (WebRTC)" : "Connected via Bluetooth"
        }
        if !isPaired || connectionPaused { return "No active connection" }
        if InternetLink.retrySeconds > 0 { return "Server busy. Try again later." }
        if let internet { return internet.matched || !internet.signalingOpen ? "Connecting via Internet…" : "Waiting for the other phone" }
        return internetFailure ?? "No active connection"
    }

    var canTryInternet: Bool {
        !usesModem && routeIdle && internet?.matched != true && (internet == nil || internet?.signalingOpen == true) &&
            InternetLink.retrySeconds == 0 && Date().timeIntervalSince(lastInternetAttempt) >= 8
    }

    private var lastInternetAttempt = Date.distantPast
    func tryInternetNow() {
        guard canTryInternet else { return }
        lastInternetAttempt = Date()
        if internet != nil {
            closeInternet()
            preferredHub = (preferredHub + 1) % InternetLink.hubCount
        } else {
            preferredHub = InternetLink.fastest ?? preferredHub
        }
        internetTimer?.invalidate()
        internetTimer = nil
        internetBackoff = 8
        hubsTried = 0
        internetFailure = "Connecting via Internet…"
        startInternet()
    }
    private var hubsTried = 0

    private func networkPathChanged(_ kind: Int) {
        if kind != 0 && !pushRevocations.isEmpty { syncPushRoutes() }
        if !usesModem && (kind == 1 || kind == 5) && lastPath != 1 && lastPath != 5 {
            SenderTunnel.shared.recover(resetAttempts: true)
        }
        if lastPath != kind { relayRetryUntil = .distantPast }
        defer { lastPath = kind }
        if usesModem {
            if kind == 1 || kind == 5 {
                if modemLink != nil && handshake != .authenticated && lastPath != nil && lastPath != kind { lostModem() }
                resumeModem()
            }
            return
        }
        guard let lastPath, kind != 0, lastPath != kind, shouldConnect, !isPairing,
              handshake == .idle, peripheral == nil, !internetConnected else { return }
        closeInternet()
        hubsTried = 0
        internetBackoff = 8
        scheduleInternet(urgent: true)
    }

    private var internet: InternetLink?
    private var internetTimer: Timer?
    private var internetBackoff: TimeInterval = 8
    private var fullGatherOnRetry = false
    private var relayRetryUntil = Date.distantPast
    @Published private(set) var internetConnected = false

    private func scheduleInternet(urgent: Bool = false) {
        if usesModem {
            if urgent { resumeModem() }
            return
        }
        guard shouldConnect, !isPairing, pairing != nil, handshake == .idle, internet == nil else { return }
        if urgent { internetTimer?.invalidate(); internetTimer = nil }
        guard internetTimer == nil else { return }
        let initial: TimeInterval = (linkPreference == 2 || internetOnly) ? 0.1 : (linkPreference == 1 ? 16 : 8)
        let delay = urgent ? 0.1 : (internetBackoff == 8 ? initial : internetBackoff)
        internetTimer = after(delay) { relay in
            relay.internetTimer = nil
            relay.startInternet()
        }
    }

    private func closeInternet() {
        internetTimer?.invalidate()
        internetTimer = nil
        internet?.close()
        internet = nil
        internetConnected = false
    }

    private func lostInternet() {
        let active = internetConnected
        let matched = internet?.matched == true
        let failedSetup = matched && handshake != .authenticated
        let firstFallback = failedSetup && internet?.exchanged == true &&
            internet?.relayOffered == false && relayRetryUntil <= Date()
        if firstFallback { relayRetryUntil = Date().addingTimeInterval(120) }
        if matched { fullGatherOnRetry = failedSetup && internet?.answeredEarly == true }
        if matched {
            internetFailure = active ? nil : "WebRTC could not establish a path"
        } else {
            internetFailure = internet?.signalingOpen == true ? "Waiting for the other phone" : "Server unreachable"
        }
        let switchImmediately = !matched && hubsTried + 1 < InternetLink.hubCount
        preferredHub = failedSetup ? 0 : (preferredHub + 1) % InternetLink.hubCount
        hubsTried = switchImmediately ? hubsTried + 1 : 0
        closeInternet()
        if switchImmediately {
            scheduleInternet(urgent: true)
            return
        }
        if active {
            clearSession()
            status = .searching
            tryConnect()
        }
        if firstFallback && (UIApplication.shared.applicationState == .active || !pushRings.isEmpty || pendingPushDecline != nil) {
            scheduleInternet(urgent: true)
            return
        }
        // Retry failed ICE promptly while visible. Keep exponential backoff on HTTP failures.
        internetBackoff = matched && UIApplication.shared.applicationState == .active
            ? 8 : min(120,internetBackoff * 2)
        scheduleInternet()
    }

    private func startInternet() {
        guard !usesModem, shouldConnect, !isPairing, pairing != nil, internet == nil, handshake == .idle else { return }
        if hubsTried == 0 && relayRetryUntil > Date() { preferredHub = 0 }
        else if hubsTried == 0, internetFailure == nil, let fastest = InternetLink.fastest { preferredHub = fastest }
        for _ in 0..<InternetLink.hubCount {
            if InternetLink.available(preferredHub) { break }
            preferredHub = (preferredHub + 1) % InternetLink.hubCount
        }
        guard InternetLink.available(preferredHub) else {
            internetBackoff = 60
            scheduleInternet()
            return
        }
        let keys = pushKeys
        let route = InternetLink()
        internetFailure = nil
        route.collectAllCandidates = fullGatherOnRetry
        route.requestRelay = relayRetryUntil > Date()
        internet = route
        route.opened = { [weak self, weak route] in
            guard let self, self.internet === route else { return }
            guard self.shouldConnect, !self.isPairing, self.handshake == .idle else { self.closeInternet(); return }
            self.manager?.stopScan()
            if let pending = self.peripheral {
                self.peripheral = nil
                self.manager?.cancelPeripheralConnection(pending)
            }
            self.retryTimer?.invalidate()
            self.retryTimer = nil
            self.cancellingConnection = false
            self.discoveringRelay = false
            self.internetConnected = true
            self.status = .authenticating
            self.armHandshakeDeadline(12,"The secure link was interrupted.")
            let key = P256.KeyAgreement.PrivateKey()
            self.clientKey = key
            self.handshake = .serverHello
            do {
                try self.enqueue(RelayWire.receiverHello(Data([1]) + key.publicKey.x963Representation, keys: keys))
            } catch { self.lostInternet() }
        }
        route.packet = { [weak self, weak route] packet in
            guard let self, self.internet === route else { return }
            do { try self.receive(packet) } catch { self.lostInternet() }
        }
        route.media = { [weak self, weak route] bytes in
            guard let self, self.internet === route, self.handshake == .authenticated else { return }
            self.receiveCallAudio(bytes, over: .gatt)
        }
        route.ended = { [weak self, weak route] in
            guard let self, self.internet === route else { return }
            self.lostInternet()
        }
        let alternate = (0..<InternetLink.hubCount).contains { $0 != preferredHub && InternetLink.available($0) }
        route.start(keys: keys, hub: preferredHub, quickFallback: hubsTried + 1 < InternetLink.hubCount && alternate)
    }

    private func tryConnect(preferSavedPeer: Bool = true) {
        if usesModem { startModem(); return }
        guard !internetConnected else { return }
        scheduleInternet()
        guard !internetOnly, let manager, manager.state == .poweredOn, shouldConnect,
              peripheral == nil, retryTimer == nil else { return }
        if internetHeadStart != nil, routeIdle { return }
        if linkPreference == 2, !triedInternetFirst, routeIdle, InternetLink.retrySeconds == 0 {
            triedInternetFirst = true
            scheduleInternet(urgent: true)
            internetHeadStart = after(5.5) { relay in
                relay.internetHeadStart = nil
                relay.tryConnect(preferSavedPeer: preferSavedPeer)
            }
            return
        }
        if preferSavedPeer, let id = pairing?.peripheralID, rejected[id, default: .distantPast] <= Date(),
           let saved = manager.retrievePeripherals(withIdentifiers: [id]).first, saved.state != .disconnecting {
            connect(saved)
        } else {
            status = .searching
            scanForRelay(using: manager)
        }
    }

    private func scanForRelay(using manager: CBCentralManager) {
        // The Android advertiser can change address while the pairing secret stays valid.
        guard !internetOnly, !manager.isScanning else { return }
        if peripheral == nil { recordConnectionTest(.discovery) }
        let revisitRejectedPeers = rejected.values.contains { $0 > Date() }
        manager.scanForPeripherals(withServices: [service],
                                   options: revisitRejectedPeers ? [CBCentralManagerScanOptionAllowDuplicatesKey: true] : nil)
    }

    private func connect(_ candidate: CBPeripheral) {
        guard !internetOnly, let manager, peripheral == nil, shouldConnect, !internetConnected else { return }
        manager.stopScan()
        peripheral = candidate
        candidate.delegate = self
        status = .connecting
        recordConnectionTest(.gatt)
        if candidate.state == .connected {
            beginDiscovery(candidate)
            return
        } else if candidate.state == .disconnected {
            if #available(iOS 17, *) {
                manager.connect(candidate, options: [CBConnectPeripheralOptionEnableAutoReconnect: true])
            } else {
                manager.connect(candidate, options: nil)
            }
        }
        if candidate.identifier == pairing?.peripheralID {
            // A system connection request survives suspension. Scan as well if Android changes its address.
            scanForRelay(using: manager)
        } else {
            armHandshakeDeadline(12, "Android didn’t respond. Looking for it again.")
        }
    }

    private func beginDiscovery(_ candidate: CBPeripheral) {
        guard !discoveringRelay else { return }
        recordConnectionTest(.services)
        discoveringRelay = true
        discoveryRetries = 0
        manager?.stopScan()
        candidate.delegate = self
        logger.info("GATT connected, discovering relay service")
        armHandshakeDeadline(12, "Couldn’t open Android’s Bluetooth service.")
        candidate.discoverServices([service])
    }

    private func retryDiscovery(_ candidate: CBPeripheral, service: CBService? = nil) -> Bool {
        guard discoveryRetries < 2 else { return false }
        discoveryRetries += 1
        let first = discoveryRetries == 1
        let deadline = handshakeDeadline
        _ = after(first ? 0.4 : 1) { relay in
            guard relay.handshakeDeadline === deadline, relay.peripheral === candidate, !relay.cancellingConnection,
                  candidate.state == .connected, relay.status == .connecting else { return }
            if let service, relay.discoveredRelayService === service, relay.controlOutput == nil {
                candidate.discoverCharacteristics([relay.rx, relay.tx, relay.audioRx, relay.audioTx, relay.receiverKeys], for: service)
            } else if service == nil, relay.discoveredRelayService == nil {
                candidate.discoverServices([relay.service])
            }
        }
        return true
    }

    private func armHandshakeDeadline(_ seconds: TimeInterval, _ message: String) {
        handshakeDeadline?.invalidate()
        handshakeDeadline = after(seconds) { relay in
            relay.recordConnectionTest(relay.connectionTestStage, issue: .timeout)
            relay.dropPeer(message)
        }
    }

    private func stopBluetooth(allowCallRecovery: Bool = false) {
        closeModem()
        modemAttempts = 0
        internetHeadStart?.invalidate()
        internetHeadStart = nil
        triedInternetFirst = false
        internetFailure = nil
        closeInternet()
        retryTimer?.invalidate()
        retryTimer = nil
        manager?.stopScan()
        if let peripheral { manager?.cancelPeripheralConnection(peripheral) }
        peripheral = nil
        cancellingConnection = false
        if !allowCallRecovery {
            pendingHangUp = nil
            pendingPushDecline = nil
        }
        clearSession(allowCallRecovery: allowCallRecovery, allowWiFiContinuation: false)
    }

    private var monitorLink = false
    private var batteryTier = 0

    // UserNotifications can synchronously wait for a daemon reply. Keep those waits off the
    // main actor and preserve enqueue order when a new message follows a clear or re-pair.
    private let notificationQueue = DispatchQueue(label: "app.xcall.relay.notifications", qos: .userInitiated)

    private func removeNotifications(_ ids: [String], deliveredOnly: Bool = false) {
        guard !ids.isEmpty else { return }
        notificationQueue.async {
            let center = UNUserNotificationCenter.current()
            if !deliveredOnly { center.removePendingNotificationRequests(withIdentifiers: ids) }
            center.removeDeliveredNotifications(withIdentifiers: ids)
        }
    }

    private func cancelHealthAlerts(_ ids: [String] = ["health-link", "health-battery"]) {
        removeNotifications(ids)
    }

    private func healthAlert(_ id: String, _ text: String, delay: TimeInterval = 0) {
        let content = UNMutableNotificationContent()
        content.title = "EZcall"
        content.body = text
        content.sound = .default
        let trigger = delay > 0 ? UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false) : nil
        let request = UNNotificationRequest(identifier: id, content: content, trigger: trigger)
        notificationQueue.async { UNUserNotificationCenter.current().add(request) { _ in } }
    }

    private func clearSession(allowCallRecovery: Bool = true, allowWiFiContinuation: Bool = true) {
        defer { scheduleInternet() }
        if monitorLink {
            monitorLink = false
            cancelHealthAlerts(["health-battery"])
            if isPaired && shouldConnect && !isPairing {
                healthAlert("health-link", usesModem ? ezText("Join the modem Wi-Fi and allow Local Network access in Settings.") : senderHealthText("Sender has been disconnected for two minutes. Check Bluetooth and the distance between phones."), delay: 120)
            }
        }
        clearPreparedLanAudio()
        incomingAudioOffer = nil
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .idle
        companion.disconnect()
        acknowledgingUnpair = false
        clientKey = nil
        usesReceiverKeys = false
        controlSubscribed = false
        writeChannel = nil
        audioChannel = nil
        cocOffer = nil
        coc?.close()
        coc = nil
        discoveringRelay = false
        discoveredRelayService = nil
        controlOutput = nil
        audioOutput = nil
        audioSubscriptionFailed = false
        pendingAudioWrites.removeAll(keepingCapacity: true)
        resettingSubscriptions.removeAll()
        reader = FrameReader()
        link = nil
        let interruptedPongs = Set(writes.compactMap(\.pongID))
        for id in interruptedPongs {
            pongDelivery[id]?["abandoned"] = true
        }
        if !interruptedPongs.isEmpty { retainConnectionTestReport() }
        writes.removeAll()
        writing = false
        resetResumeRequests()
        supportsAudioRedirect = false
        supportsAudioRouteV2 = false
        latestAudioSession = 0
        if !allowCallRecovery || !beginCallRecovery(allowWiFiContinuation: allowWiFiContinuation) {
            // The first authenticated call snapshot can arrive after a failed transport attempt.
            let waiting = allowCallRecovery && shouldConnect && !isPairing ? pushRings : []
            if let answer = queuedAnswer, !waiting.contains(answer) { queuedAnswer = nil }
            if waiting.isEmpty { pushRings.removeAll() }
            finishCallRecovery()
            activeCall = nil
            stopAudio()
            if let id = outgoingDial?.id { closeOutgoingDial(id) }
            calls.endAll(reason: .failed, except: waiting)
            if data.endCalls() { persistLiveCalls() }
        }
        dialDeadlines.values.forEach { $0.invalidate() }
        dialDeadlines.removeAll()
        enhancedCalls = false
        takeoverID = nil
        if !callReconnecting {
            managedCalls.removeAll()
            managedConnectedAt.removeAll()
        }
        callControl = false
        handsetDial = nil
        if let choice = dialSIMChoice { resolveDialSIM(choice.id, placingCall: false) }
        senderProvidesSIMStatus = false
        canDial = false
        canSendSMS = false
        canDeleteSMS = false
        canScheduleSMS = false
        scheduledSMS = nil
        smsSchedulesNeedRefresh = false
        finishSMSSchedule(nil)
        canDeclineWithSMS = false
        finishSMSDeletion(false)
        if !callReplyNotifications.isEmpty {
            let identifiers = callReplyNotifications.map { notificationID("call", $0) }
            removeNotifications(identifiers)
            callReplyNotifications.removeAll()
        }
        canWriteContacts = false
        contactPhotos = false
        sharesContacts = false
        ContactCopies.shared.pause()
        if let pending = contactWrite { finishContactWrite(pending.id, status: .unconfirmed) }
        senderStatus = nil
        SenderTunnel.shared.linkLost()
        let keepAirplaneRequest = allowCallRecovery && shouldConnect &&
            phoneToolCommand?.action == "airplane" && phoneToolCommand?.enabled == true
        if phoneToolPending && !keepAirplaneRequest { finishPhoneTool(PhoneToolsResult(outcome: "unknown")) }
        carrierText = nil
        carrierSession = nil
        if networkPending { finishNetwork(false) }
        receivedCapabilities = false
        pezhvakSupported = false
        if doctorReply != nil || doctorRequest == nil || !shouldConnect { finishPezhvak([]) }
        recordingSupported = false
        resetRecordingRequests(reason: .linkLost)
        supportsEndStatus = false
        supportsRingingDecline = false
        supportsWakeProbe = false
        wakeProbe = nil
        senderCanEndCall = nil
        supportsSmsLAN = false
        smsLANRetryAfter = ContinuousClock.now
        sharesCallHistory = false
        smsMessageIDSupported = false
        incrementalSync = false
        smsWorkflow = false
        smsReadRequest = nil
        sharing = nil
        if let id = smsRequest {
            if smsStatusLookup {
                smsDeadline?.invalidate()
                smsDeadline = nil
                smsChecking = false
            } else {
                finishSMS(id, sent: false, message: "The link dropped. Check Android before sending again.")
            }
        }
        audioMode = .off
        audioPath = nil
        if ping != nil && testFailure == nil { recordConnectionTest(.roundTrip, issue: .linkLost) }
        if syncing { finishSync("Sync was interrupted. Previous items were kept.") }
    }

    private func canKeepWiFiAudio(for id: UUID) -> Bool {
        keepsWiFiAudio && audioCallID == id && callAudioActive && callAudioEngineRunning &&
            calls.audioActive && lanAudio?.isReady == true
    }

    private func pauseWiFiAudioDuringRecovery() {
        guard keepsWiFiAudio, callReconnecting, callAudioActive else { return }
        audioReport?.beginRecovery()
        pauseAudioEngine()
        lanAudio?.close()
        lanAudio = nil
    }

    private func beginCallRecovery(allowWiFiContinuation: Bool) -> Bool {
        guard canResumeCall || callReconnecting else { return false }
        if let recoveryDeadline {
            if !allowWiFiContinuation { pauseWiFiAudioDuringRecovery() }
            return recoveringPersistentCall || ContinuousClock.now < recoveryDeadline
        }
        let id: UUID
        let address: String
        let candidate = audioCallID.flatMap { managedCalls[$0] } ?? activeCall
        if let outgoing = sentOutgoingCall {
            (id, address) = (outgoing.id, outgoing.address)
        } else if let call = candidate, let callID = UUID(uuidString: call.id), calls.has(callID),
                  call.state == .active || call.state == .dialing ||
                    (call.state == .held && supportsPersistentCall && call.owned) ||
                    (call.state == .ringing && (callControl || callReconnecting)) {
            (id, address) = (callID, call.address)
        } else {
            return false
        }
        recoveryCallID = id
        recoveringPersistentCall = supportsPersistentCall &&
            (sentOutgoingCall != nil || candidate?.state != .ringing)
        recoveryDeadline = ContinuousClock.now.advanced(by: .seconds(18))
        callReconnecting = true
        let keepAudio = allowWiFiContinuation && recoveringPersistentCall && candidate?.state == .active &&
            canKeepWiFiAudio(for: id)
        if audioCallID == id {
            audioReport?.bluetoothWritable()
            if !keepAudio { audioReport?.beginRecovery() }
        }
        if !keepAudio {
            pauseAudioEngine()
            pendingReadyID = nil
            if keepsWiFiAudio {
                lanAudio?.close()
                lanAudio = nil
            }
        }
        calls.setReconnecting(id, name: name(for: address), reconnecting: true)
        if keepAudio { logger.info("Keeping authenticated Wi-Fi audio during Bluetooth recovery") }
        else { logger.info("Call waiting for Bluetooth recovery") }
        if recoveryTask != .invalid { UIApplication.shared.endBackgroundTask(recoveryTask) }
        recoveryTask = UIApplication.shared.beginBackgroundTask(withName: "Bluetooth call recovery") { [weak self] in
            // iOS calls the expiration handler on the main thread and suspends the app as soon as it returns,
            // so the task must end synchronously here.
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.recoveryTaskExpired() }
            } else {
                DispatchQueue.main.sync { MainActor.assumeIsolated { self?.recoveryTaskExpired() } }
            }
        }
        recoveryTimer = after(18) { $0.callRecoveryWindowElapsed() }
        return true
    }

    private func recoveryTaskExpired() {
        callRecoveryWindowElapsed()
        if recoveryTask != .invalid {
            UIApplication.shared.endBackgroundTask(recoveryTask)
            recoveryTask = .invalid
        }
    }

    private func callRecoveryWindowElapsed() {
        guard recoveringPersistentCall else {
            expireCallRecovery()
            return
        }
        recoveryTimer?.invalidate()
        recoveryTimer = nil
        if recoveryTask != .invalid {
            UIApplication.shared.endBackgroundTask(recoveryTask)
            recoveryTask = .invalid
        }
    }

    private func resetResumeRequests() {
        resumeRetry?.invalidate()
        resumeRetry = nil
        resumeAttempts = 0
        resumeRequested = false
    }

    private func finishCallRecovery() {
        resetResumeRequests()
        recoveryTimer?.invalidate()
        recoveryTimer = nil
        recoveryDeadline = nil
        recoveringPersistentCall = false
        recoveryCallID = nil
        callReconnecting = false
        if recoveryTask != .invalid {
            UIApplication.shared.endBackgroundTask(recoveryTask)
            recoveryTask = .invalid
        }
    }

    private func expireCallRecovery() {
        guard callReconnecting else { return }
        queuedAnswer = nil
        let id = recoveryCallID
        finishCallRecovery()
        stopAudio()
        if let id {
            closeOutgoingDial(id)
            calls.ended(id, reason: .failed)
            if data.endCalls(matching: id.uuidString.lowercased()) { persistLiveCalls() }
        }
        activeCall = nil
    }

    private func requestCallRecovery() {
        guard handshake == .authenticated, !resumeRequested, let recoveryDeadline, let id = recoveryCallID,
              pendingHangUp?.id != id, hangUpConfirmations[id] == nil,
              let call = managedCalls[id] ?? activeCall, UUID(uuidString: call.id) == id,
              call.state == .active || call.state == .dialing || (recoveringPersistentCall && call.state == .held && call.owned),
              sentOutgoingCall.map({ $0.id == id }) ?? true else { return }
        if sentOutgoingCall?.id == id, !calls.has(id) {
            finishCallRecovery()
            if needsSync { checkForUpdates() }
            return
        }
        guard canResumeCall, (recoveringPersistentCall && supportsPersistentCall) || ContinuousClock.now < recoveryDeadline else {
            expireCallRecovery()
            return
        }
        resumeRequested = true
        let hasAudio = keepsWiFiAudio ? canKeepWiFiAudio(for: id) : audioCallID == id
        guard send(["type": "call_resume", "id": id.uuidString.lowercased(), "audio": hasAudio ? "1" : "0"]) else { return }
        resumeAttempts += 1
        guard resumeAttempts < 3 else { return }
        resumeRetry = after(1.5 * Double(resumeAttempts)) { relay in
            guard relay.recoveryCallID == id, relay.resumeRequested, relay.callReconnecting else { return }
            relay.resumeRequested = false
            relay.requestCallRecovery()
        }
    }

    private func resumeCall(_ result: CallResumed) {
        guard resumeRequested, let recoveryDeadline, recoveryCallID == result.id,
              pendingHangUp?.id != result.id, hangUpConfirmations[result.id] == nil,
              let call = managedCalls[result.id] ?? activeCall, UUID(uuidString: call.id) == result.id else { return }
        guard (recoveringPersistentCall && supportsPersistentCall) || ContinuousClock.now < recoveryDeadline else {
            expireCallRecovery()
            return
        }
        calls.setReconnecting(result.id, name: name(for: call.address), reconnecting: false)
        let deferred = incomingAudioOffer.flatMap { UUID(uuidString: $0.id) == result.id ? $0 : nil }
        incomingAudioOffer = nil
        finishCallRecovery()
        if result.audio && audioCallID == result.id {
            if keepsWiFiAudio && !canKeepWiFiAudio(for: result.id) {
                notifyPhoneAudio(ready: false)
            } else {
                callAudioSession(calls.audioActive)
            }
        } else {
            stopAudio()
        }
        if let deferred { startAudio(deferred) }
        logger.info("Active call resumed, audio active=\(self.callAudioActive)")
        if UIApplication.shared.applicationState == .active, needsSync { checkForUpdates() }
    }

    private func retry(preferSavedPeer: Bool = true) {
        guard shouldConnect, manager?.state == .poweredOn, retryTimer == nil else { return }
        // iOS can suspend the app before a timer starts the next request.
        if !isPairing {
            tryConnect(preferSavedPeer: preferSavedPeer)
            return
        }
        status = .searching
        retryTimer = after(1.5) { relay in
            relay.retryTimer = nil
            relay.tryConnect(preferSavedPeer: preferSavedPeer)
        }
    }

    private func deferFailedPeer(_ candidate: CBPeripheral, verificationFailed: Bool) {
        let id = candidate.identifier
        let saved = !isPairing && id == pairing?.peripheralID
        if savedPeerRecovery.retryImmediately(saved: saved, verificationFailed: verificationFailed,
                                               now: ProcessInfo.processInfo.systemUptime) {
            logger.info("Transient BLE failure, retrying saved Android directly")
            return
        }
        let now = Date()
        rejected = rejected.filter { $0.value > now }
        guard saved || rejected.count < 32 else { return }
        let expiry = now.addingTimeInterval(verificationFailed && !saved && !isPairing ? 600 : 8)
        rejected[id] = expiry
        if saved {
            _ = after(8.1) { relay in
                guard relay.rejected[id] == expiry, relay.peripheral == nil,
                      relay.pairing?.peripheralID == id else { return }
                relay.tryConnect()
            }
        }
    }

    private func dropPeer(_ reason: String, rejectDuringPairing: Bool = false) {
        feedback = reason
        if modemLink != nil { lostModem(); return }
        if internetConnected { lostInternet(); return }
        guard let peripheral, !cancellingConnection else { return }
        recordDiagnostic(.linkReset)
        if (isPairing && rejectDuringPairing) || (isPaired && handshake != .authenticated) {
            deferFailedPeer(peripheral, verificationFailed: rejectDuringPairing)
        }
        cancelConnection(peripheral)
    }

    private func cancelConnection(_ candidate: CBPeripheral) {
        clearSession()
        candidate.delegate = nil
        if candidate.state == .disconnected {
            finishCancellation()
            return
        }
        cancellingConnection = true
        // Wait for Core Bluetooth to finish cancelling before reusing this peripheral.
        handshakeDeadline = after(2) { $0.finishCancellation() }
        manager?.cancelPeripheralConnection(candidate)
    }

    private func finishCancellation() {
        cancellingConnection = false
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        peripheral = nil
        retry()
    }

    private func enqueue(_ body: Data, pongID: String? = nil) throws {
        if internetConnected {
            guard (modemLink?.send(body) ?? internet?.send(body)) == true else { throw WireError.malformed }
            return
        }
        guard let peripheral, writeChannel != nil else { throw WireError.malformed }
        let packet = try RelayWire.frame(body)
        let size = min(peripheral.maximumWriteValueLength(for: .withResponse),
                       peripheral.maximumWriteValueLength(for: .withoutResponse), 180)
        guard size > 0 else { throw WireError.malformed }
        for offset in stride(from: 0, to: packet.count, by: size) {
            writes.append(ControlWrite(data: Data(packet.dropFirst(offset).prefix(size)), pongID: pongID,
                                       final: offset + size >= packet.count))
        }
        nextWrite()
    }

    private func nextWrite() {
        guard !writing, let piece = writes.first, let peripheral, let writeChannel else { return }
        writing = true
        if let id = piece.pongID {
            // Core Bluetooth reports submission errors in the write callback.
            pongDelivery[id]?["submitted"] = true
        }
        peripheral.writeValue(piece.data, for: writeChannel, type: .withResponse)
    }

    private func startHandshake() {
        guard handshake == .idle, writeChannel != nil, controlSubscribed, !internetConnected else { return }
        closeInternet()
        status = .authenticating
        recordConnectionTest(.authentication)
        // Limit the first silent handshake on a known link. Leave new pairing and retries more time.
        let saved = !isPairing && peripheral?.identifier == pairing?.peripheralID
        armHandshakeDeadline(saved && !savedPeerRecovery.hasRetried ? 7 : 16,
                             "Couldn’t verify the Bluetooth link. Keep the phones nearby.")
        let key = P256.KeyAgreement.PrivateKey()
        clientKey = key
        handshake = .serverHello
        do {
            let request = Data([1]) + key.publicKey.x963Representation
            let keys = pendingSecret.map { [$0] } ?? [pairing?.secret, pairing?.next].compactMap { $0 }
            try enqueue(usesReceiverKeys ? RelayWire.receiverHello(request, keys: keys) : request)
        } catch {
            dropPeer("Couldn’t start a secure link.")
        }
    }

    var canRepairVPN: Bool {
        !usesModem && status == .connected && handshake == .authenticated && !connectionPaused &&
            !callTrafficHasPriority && !calls.audioActive && senderStatus?.vpn_allowed == true &&
            senderStatus?.vpn_tunnel == true
    }

    func requestVPNShare(tunnelID: String? = nil) {
        guard !usesModem else { return }
        var list: UnsafeMutablePointer<ifaddrs>?
        if status == .connected, senderStatus?.vpn_allowed == true,
           getifaddrs(&list) == 0, let list {
            defer { freeifaddrs(list) }
            var entry: UnsafeMutablePointer<ifaddrs>? = list
            while let current = entry {
                let item = current.pointee
                entry = item.ifa_next
                guard String(cString: item.ifa_name) == "en0",
                      let local = item.ifa_addr, local.pointee.sa_family == UInt8(AF_INET) else { continue }
                var address = UnsafeRawPointer(local).load(as: sockaddr_in.self).sin_addr
                var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                guard inet_ntop(AF_INET, &address, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else { continue }
                let host = String(cString: buffer)
                if LanAudio.isLocalAddress(host),
                   send(["type": tunnelID == nil ? "vpn_join" : "vpn_tunnel",
                         "id": tunnelID ?? UUID().uuidString, "address": host]) { return }
            }
        }
        if tunnelID != nil { SenderTunnel.shared.fail() }
        feedback = receiverText("Join the sender’s hotspot and try again.")
    }

    func stopVPNShare() { send(type: "vpn_stop", id: UUID().uuidString) }

    private func send(type: String, id: String? = nil) {
        var envelope = ["type": type]
        if let id { envelope["id"] = id }
        send(envelope)
    }

    private func requestSenderNetwork(_ setting: NetworkSetting, enabled: Bool, completion: ((Bool) -> Void)? = nil) {
        guard status == .connected, !networkPending, !phoneToolPending, let current = setting.value(in: senderStatus) else {
            completion?(false)
            return
        }
        guard current != enabled else {
            completion?(true)
            return
        }
        let id = UUID().uuidString.lowercased()
        pendingNetworkID = id
        networkCompletion = completion
        networkPending = true
        networkFailed = false
        networkDeadline = after(35) { $0.finishNetwork(false) }
        send(NetworkChange(id: id, setting: setting, enabled: enabled))
    }

    private func setSenderNetworkFromControl(_ setting: NetworkSetting, enabled: Bool?) async throws {
        try await prepareSenderControl {
            setting.value(in: senderStatus) == nil && senderStatus?.network_allowed != false
        }
        guard let current = setting.value(in: senderStatus) else {
            throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        }
        let target = enabled ?? !current
        guard current != target else { return }
        let confirmed = await withCheckedContinuation { continuation in
            requestSenderNetwork(setting, enabled: target) { continuation.resume(returning: $0) }
        }
        guard confirmed else {
            throw SenderControlError(localizedStringResource: "Change unconfirmed. Check the sending phone before retrying.")
        }
        try await waitForSenderControl(target) { setting.value(in: senderStatus) }
    }

    private func prepareSenderControl(waitingForStatus: () -> Bool) async throws {
        start()
        protectedDataBecameAvailable()
        await waitUntilVaultReady()
        guard isPaired, let pairingID = widgetPairingID else {
            throw SenderControlError(localizedStringResource: "Link your Android to EasyCall first.")
        }
        tryConnect()
        let deadline = ContinuousClock.now + .seconds(8)
        while status.inProgress || (status == .connected && waitingForStatus()) {
            guard ContinuousClock.now < deadline else { break }
            try await Task.sleep(for: .milliseconds(200))
        }
        guard status == .connected, handshake == .authenticated else {
            throw SenderControlError(localizedStringResource: "EasyCall couldn’t connect to your Android.")
        }
        guard widgetPairingID == pairingID else {
            throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        }
        try Task.checkCancellation()
    }

    private func finishNetwork(_ ok: Bool) {
        let completion = networkCompletion
        networkCompletion = nil
        networkDeadline?.invalidate()
        networkDeadline = nil
        pendingNetworkID = nil
        networkPending = false
        networkFailed = !ok
        completion?(ok)
    }

    func usePhoneTool(_ command: PhoneToolsCommand, completion: ((PhoneToolsResult) -> Void)? = nil) {
        let isWiFi = command.action.hasPrefix("wifi_")
        guard status == .connected, isWiFi ? senderStatus?.wifiEnabled != nil : senderStatus?.phone_tools != nil else {
            completion?(PhoneToolsResult(outcome: "unsupported"))
            return
        }
        guard !phoneToolPending, !networkPending else {
            completion?(PhoneToolsResult(outcome: "busy"))
            return
        }
        if command.action.hasPrefix("ussd_") { carrierResult = nil }
        if command.action == "ussd_send" {
            carrierText = nil
            carrierSession = nil
        }
        phoneToolResult = nil
        var pending = command
        pending.wifi_password = nil
        phoneToolCommand = pending
        phoneToolCompletion = completion
        phoneToolPending = true
        phoneToolDeadline = after(55) { $0.finishPhoneTool(PhoneToolsResult(outcome: "unknown")) }
        send(command)
    }

    func setPhoneToolFromControl(_ tool: PhoneToolDestination, enabled requestedValue: Bool?) async throws {
        if await IOSUpdatePolicy.requiresUpdateForExternalAction() {
            throw SenderControlError(localizedStringResource: "Update EasyCall in the App Store to continue.")
        }
        if usesModem && tool != .mobileNetwork {
            throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        }
        if tool == .hotspot {
            try await setSenderNetworkFromControl(.hotspot, enabled: requestedValue)
            return
        }
        if tool == .internet || tool == .mobileNetwork {
            try await setSenderNetworkFromControl(tool == .internet ? .internet : .mobileData, enabled: requestedValue)
            return
        }
        try await prepareSenderControl { senderStatus == nil }
        guard let current = tool.switchValue(in: liveStatusState) else {
            throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        }
        let enabled = requestedValue ?? !current
        guard current != enabled else { return }

        let command: PhoneToolsCommand
        switch tool {
        case .wifi:
            command = PhoneToolsCommand(action: "wifi_set", enabled: enabled)
        case .bluetoothTethering:
            command = PhoneToolsCommand(action: "bt_tether", enabled: enabled, confirmed: true)
        case .airplane:
            command = PhoneToolsCommand(action: "airplane", enabled: enabled, confirmed: true)
        case .find:
            command = PhoneToolsCommand(action: "find", enabled: enabled)
        case .ringer:
            command = PhoneToolsCommand(action: "ringer", mode: enabled ? "normal" : senderStatus?.phone_tools?.quietRingerMode)
        default:
            throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        }

        let result = await withCheckedContinuation { continuation in
            usePhoneTool(command) { continuation.resume(returning: $0) }
        }
        switch result.outcome {
        case "ok": break
        case "alarm_muted": throw SenderControlError(localizedStringResource: "Turn up the alarm volume on the sending phone.")
        case "alarm_dnd": throw SenderControlError(localizedStringResource: "Do Not Disturb may silence the sound. Check the sending phone.")
        case "busy": throw SenderControlError(localizedStringResource: "The sending phone is busy. Try again when it’s idle.")
        case "unsupported": throw SenderControlError(localizedStringResource: "This action is unavailable on the sending phone.")
        default: throw SenderControlError(localizedStringResource: "Change unconfirmed. Check the sending phone before retrying.")
        }

        try await waitForSenderControl(enabled) { tool.switchValue(in: liveStatusState) }
    }

    private func waitForSenderControl(_ enabled: Bool, value: () -> Bool?) async throws {
        let deadline = ContinuousClock.now + .seconds(5)
        while status == .connected, value() != enabled, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(200))
        }
        guard value() == enabled else {
            throw SenderControlError(localizedStringResource: "Change unconfirmed. Check the sending phone before retrying.")
        }
    }

    private func finishPhoneTool(_ result: PhoneToolsResult) {
        guard let command = phoneToolCommand else { return }
        if result.outcome == "verify_link", command.action == "airplane", status == .connected {
            send(PhoneToolsCommand(id: command.id, action: "airplane_ack"))
            return
        }
        phoneToolDeadline?.invalidate()
        phoneToolDeadline = nil
        phoneToolCommand = nil
        let completion = phoneToolCompletion
        phoneToolCompletion = nil
        phoneToolPending = false
        if command.action.hasPrefix("ussd_") {
            carrierResult = result
            carrierSession = result.session.flatMap { UUID(uuidString: $0) == nil ? nil : $0 }
            carrierText = result.text.map { String($0.prefix(2_000)) }
        } else {
            phoneToolResult = result
        }
        completion?(result)
    }

    @discardableResult
    private func send(_ envelope: some Encodable, pongID: String? = nil) -> Bool {
        do {
            let payload = try JSONEncoder().encode(envelope)
            guard let body = try link?.seal(payload) else { throw WireError.malformed }
            try enqueue(body, pongID: pongID)
            return true
        } catch {
            dropPeer("The secure link was interrupted.")
            return false
        }
    }

    private func receive(_ frame: Data) throws {
        switch handshake {
        case .idle:
            throw WireError.malformed
        case .serverHello:
            guard let clientKey else { throw WireError.malformed }
            // Android may still use the old key if it missed the last `ready`, so try both.
            let keys = pendingSecret.map { [$0] } ?? [pairing?.secret, pairing?.next].compactMap { $0 }
            guard let match = keys.lazy.compactMap({ key in
                (try? SecureLink(secret: key, clientKey: clientKey, response: frame)).map { (key: key, link: $0) }
            }).first else { throw WireError.malformed }
            link = match.link
            logger.info("Android handshake proof verified")
            self.clientKey = nil
            handshake = .ready
            sendReady(used: match.key, next: match.link.next)
        case .ready, .authenticated:
            guard let payload = try link?.open(frame) else { throw WireError.malformed }
            let header = try decoder.decode(Header.self, from: payload)
            if handshake == .ready {
                guard header.type == "ready", pairing != nil, !isPairing else { throw WireError.malformed }
                completeHandshake()
            } else {
                try handle(header, payload: payload)
            }
        }
    }

    /// Saves the working key and the next one before `ready`, so Android can switch without locking this phone out.
    private func sendReady(used: Data, next: Data) {
        if internetConnected && modemLink == nil {
            send(["type":"ready", "diagnostics":"iphone_receiver", "unpair":"1", "ping_reply":"1",
                  "call_controls":"1","audio_route_v2":"1","persistent_call":"1","call_ownership":"1",
                  "sms_tombstones":"1","call_progress":"1","call_end_ack":"1","handset_isolation":"1"])
            return
        }
        let identifier = usesModem ? (pairing?.peripheralID ?? UUID()) : peripheral?.identifier
        guard vaultRead, let identifier else { return }
        if !usesModem, let peripheral, !isPairing, peripheral.identifier == pairing?.peripheralID,
           peripheral.identifier == compactReadyPeer, callReconnecting || !hangUpConfirmations.isEmpty {
            // This session already has fresh keys. Defer replacing the stored pairing key until a normal connection.
            send(RelayWire.compactReady)
            return
        }
        let cacheKey = pairing?.cacheKey ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let record = PairingRecord(secret: used, next: next, cacheKey: cacheKey, peripheralID: identifier,
                                   modemHost: modemLink?.host)
        do {
            try LocalVault.savePairing(record)
        } catch {
            if isPairing {
                cancelPairing()
                feedback = "Couldn’t save the link securely. Unlock this iPhone and try again."
            } else {
                send(RelayWire.readyCapabilities)
            }
            return
        }
        pairing = record
        registerForVoIPPushes()
        if isPairing {
            vaultRead = true
            isPaired = true
            isPairing = false
            pendingSecret = nil
            pendingModemHost = nil
            pendingPairDeadline?.invalidate()
            rejected.removeAll()
            data.callsViewedAt = .now
            persist()
            lastSyncedAt = nil
            UserDefaults.standard.removeObject(forKey: lastSyncPreference)
            indexContacts()
            outgoingSMS = nil
        }
        var ready = RelayWire.readyCapabilities
        ready["rekey"] = "1"
        ready["device_name"] = UIDevice.current.model
        ready["handset_isolation"] = "1"
        send(ready)
    }

    private func completeHandshake() {
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .authenticated
        if modemLink != nil {
            modemAttempts = 0
            modemLastReply = Date()
            modemHeartbeat = after(10) { $0.heartbeatModem() }
        }
        if internetConnected { relayRetryUntil = .distantPast }
        triedInternetFirst = false
        internetHeadStart?.invalidate()
        internetHeadStart = nil
        internetFailure = nil
        fullGatherOnRetry = false
        hubsTried = 0
        internetBackoff = 8
        savedPeerRecovery = SavedPeerRecovery()
        status = .connected
        monitorLink = true
        cancelHealthAlerts(["health-link"])
        recordDiagnostic(.authenticated)
        syncPushRoutes()
        if audioSubscriptionFailed, let peripheral, let audioOutput {
            subscribe(to: audioOutput, on: peripheral)
        }
        logger.info("Relay authenticated")
        feedback = nil
        needsSync = true
    }

    private func handle(_ header: Header, payload: Data) throws {
        guard !acknowledgingUnpair else { return }
        switch header.type {
        case "modem_pong" where modemLink != nil: return
        case "audio_coc_v2_offer":
            struct Offer: Decodable { let id: String; let psm: UInt16; let token: Data; let gatt_switch: Bool? }
            guard coc == nil, let peripheral, let offer = try? decoder.decode(Offer.self, from: payload),
                  UUID(uuidString: offer.id) != nil, (0x80...0xff).contains(offer.psm), offer.token.count == 16,
                  cocOffer.map({ $0.expires <= .now }) ?? true else { return }
            cocOffer = (offer.id, offer.psm, offer.token, offer.gatt_switch == true, .now.advanced(by: .seconds(8)))
            peripheral.openL2CAPChannel(offer.psm)
        case "unpair":
            guard let id = header.id, UUID(uuidString: id) != nil else { throw WireError.malformed }
            forgetPhone(acknowledging: id)
        case "ping":
            guard let id = header.id, UUID(uuidString: id) != nil else { return }
            respondToConnectionTest(id, diagnostic: header.diagnostic == "1")
        case "pong":
            guard let ping, ping.id == header.id else { return }
            appendConnectionStep("pong_decoded")
            appendConnectionStep("pong_received")
            finishConnectionTestAttempt(stage: .roundTrip)
        case "pezhvak_check":
            guard pezhvakSupported, let id = header.id, UUID(uuidString: id) != nil,
                  doctorRequest == nil || doctorRequest == id else { return }
            doctorReply = id
            if doctorRequest == nil { SenderTunnel.shared.recover(resetAttempts: true) }
            microphone = RelayMicrophonePermission.current
            doctorTimeout?.invalidate()
            doctorTimeout = after(16) { $0.finishPezhvak(["OFFLINE"]) }
            pezhvakResult = ["CHECKING"]
            if !send(PezhvakWire.Status(id: id, mic: microphone == .granted, alerts: alerts == .authorized ||
                alerts == .provisional || alerts == .ephemeral)) { finishPezhvak(["OFFLINE"]) }
        case "pezhvak_result":
            guard let id = header.id, id == doctorReply || id == doctorRequest,
                  let report = try? decoder.decode(PezhvakWire.Report.self, from: payload) else { return }
            guard let codes = report.codes else { return }
            finishPezhvak(codes)
        case "diagnostic_request":
            if let id = header.id { sendConnectionTestReport(id) }
        case "audio_probe":
            recordAudioProbe(header.id)
        case "vpn_offer":
            if let offer = try? decoder.decode(SenderTunnel.Offer.self, from: payload) {
                SenderTunnel.shared.accept(offer)
            }
        case "vpn_unavailable":
            guard SenderTunnel.shared.unavailable(header.id) || senderStatus?.vpn_tunnel != true else { return }
            feedback = receiverText("Join the sender’s hotspot and try again.")
        case "sender_status":
            if let update = try? decoder.decode(SenderStatus.self, from: payload) {
                let previousLines = senderStatus?.sim_routes?.lines
                let vpnReturned = senderStatus?.vpn_allowed != true && update.vpn_allowed == true
                senderStatus = update
                if !usesModem { SenderTunnel.shared.recover(resetAttempts: vpnReturned) }
                if previousLines != update.sim_routes?.lines {
                    var ringing = managedCalls.filter { $0.value.state == .ringing }
                    if let call = activeCall, call.state == .ringing, let id = UUID(uuidString: call.id) { ringing[id] = call }
                    for (id, call) in ringing where calls.has(id) {
                        calls.updateManaged(id, address: call.address, name: callerDisplay(call), hold: call.hold == true)
                    }
                }
                if let level = update.batteryPercent {
                    let threshold = UserDefaults.standard.integer(forKey: "ezcall.batteryThreshold")
                    let tier = threshold == 0 ? (level <= 10 ? 2 : (level <= 20 ? 1 : 0)) :
                        (level <= threshold ? 1 + (threshold - level) / 5 : 0)
                    if tier > batteryTier {
                        healthAlert("health-battery", senderHealthText("Sender battery is at %lld%%.", Int64(level)))
                    } else if tier == 0 && batteryTier > 0 {
                        cancelHealthAlerts(["health-battery"])
                    }
                    batteryTier = tier
                }
                if update.phone_tools?.phone_allowed != true {
                    carrierText = nil
                    carrierSession = nil
                }
            }
        case "network_result":
            guard let pendingNetworkID, pendingNetworkID == header.id else { return }
            finishNetwork((try? decoder.decode(NetworkResult.self, from: payload))?.ok == true)
        case "phone_tools_result":
            guard phoneToolCommand?.id == header.id, phoneToolCommand != nil,
                  let result = try? decoder.decode(PhoneToolsResult.self, from: payload) else { return }
            finishPhoneTool(result)
        case "contact_result":
            guard let id = header.id, contactWrite?.id == id else { return }
            finishContactWrite(id, status: (try? decoder.decode(ContactWriteResult.self, from: payload))?.status ?? .unconfirmed)
        case "sms":
            var message = try decoder.decode(RelaySMS.self, from: payload)
            message.confirmedSend = nil
            message.deliveryRequest = nil
            message.alerted = nil
            message.reactionTargetID = nil
            if message.direction == "in", message.read == nil { message.read = false }
            guard valid(message) else { throw WireError.malformed }
            guard sharing?.texts != false else {
                logger.info("SMS live packet skipped because sharing is disabled")
                return
            }
            var next = data
            let inserted = next.receiveSMS(message)
            let notification = next.recordSMSAlert(message.id)
            if inserted || notification != nil {
                let saved = saveLocalData(next)
                logger.info("SMS live packet saved=\(saved, privacy: .public)")
                if saved, let notification { alertSMS(notification) }
            } else {
                logger.debug("SMS live packet already known or deleted")
            }
        case "sms_delete_result":
            receiveSMSDeletion(try decoder.decode(SMSDeleteResult.self, from: payload))
        case "sms_read_result":
            finishSMSRead(try decoder.decode(SMSReadResult.self, from: payload))
        case "sms_status":
            if header.id == smsRequest, let id = smsRequest,
               (try? decoder.decode([String: String].self, from: payload))?["state"] == "unknown" {
                finishSMS(id, sent: false, message: "Android didn’t confirm the SMS. Check Android before retrying.")
            }
        case "sync_changed":
            needsSync = true
            if UIApplication.shared.applicationState == .active ||
                (header.sms_changed == true && sharing?.texts == true && data.smsImportComplete == true && !importingSMS) {
                checkForUpdates()
            }
        case "call":
            let call = try decoder.decode(RelayCall.self, from: payload)
            guard validID(call.id), call.address.utf8.count <= 256, validDate(call.date) else {
                throw WireError.malformed
            }
            // Older Senders can still offer a simulated test call. It is no longer supported, so it is ignored.
            if call.simulated == true { return }
            // Ignore stale progress while Android is processing our end request.
            // End, error, and timeout still resolve through the normal confirmation path.
            if let id = UUID(uuidString: call.id), hangUpConfirmations[id] != nil,
               pendingPushDecline?.id != id, pendingHangUp?.id != id,
               call.state == .dialing || (call.state == .active && call.managed == true && !call.owned && !calls.has(id)) { return }
            defer { applyIncomingAudioOffer(for: call) }
            if preparedLanAudio?.call.uuidString.lowercased() == call.id.lowercased(),
               call.state == .ended || call.state == .held ||
               call.state == .active && (call.call_control == false || call.managed == true && !call.owned) {
                clearPreparedLanAudio()
            }
            if call.state == .ended, let id = UUID(uuidString: call.id) {
                confirmHangUp(id)
            }
            if consumePushDecline(call) { return }
            let pushedID = UUID(uuidString: call.id).flatMap { pushRings.remove($0) }
            defer {
                if let pushedID, call.state == .ringing, call.call_control != false, queuedAnswer == pushedID {
                    phoneCall = PhoneCall(id: pushedID, address: call.address)
                    sendQueuedAnswer(pushedID)
                }
                if call.state == .ended || call.call_control == false { resumeSyncAfterCall() }
            }
            if call.state != .ringing && callReplyNotifications.remove(call.id) != nil {
                removeNotifications([notificationID("call", call.id)])
            }
            defer { if receivedCallTransport != nil { refreshLiveStatus() } }
            if call.managed == true {
                guard ["sender", "receiver", "other"].contains(call.owner ?? ""),
                      let id = UUID(uuidString: call.id) else { throw WireError.malformed }
                receiveManagedCall(call, id: id)
                return
            }
            let id = UUID(uuidString: call.id)
            let outgoing = sentOutgoingCall
            let matchesOutgoing = outgoing != nil && outgoing?.id == id
            if call.state != .ended, !matchesOutgoing,
               outgoing != nil || id.map({ outgoingCallIDs.contains($0) }) == true { return }
            if matchesOutgoing, outgoing?.connectedAt != nil, call.state == .ringing { return }
            let controlRestored = activeCall?.id == call.id && activeCall?.call_control == false && call.call_control == true
            let isNew = controlRestored ||
                (data.deletedCallIDs?.contains(call.id) != true && !data.calls.contains { $0.id == call.id })
            defer {
                data.update(call)
                persistLiveCalls()
            }
            let wasRingingDuringRecovery = outgoing == nil && callReconnecting &&
                activeCall?.id == call.id && activeCall?.state == .ringing
            if callReconnecting, outgoing == nil, activeCall?.id != call.id, call.state != .ended { expireCallRecovery() }
            if call.state == .ended {
                if callReconnecting, matchesOutgoing || (outgoing == nil && activeCall?.id == call.id) {
                    finishCallRecovery()
                }
                if activeCall?.id == call.id { activeCall = nil }
            } else {
                activeCall = call
            }
            if call.call_control == false, call.state != .ended, let id {
                if wasRingingDuringRecovery || callReconnecting && phoneCall?.id == id { finishCallRecovery() }
                if queuedAnswer == id { queuedAnswer = nil }
                if audioCallID == id { stopAudio() }
                calls.ended(id, reason: .answeredElsewhere)
                removeNotifications([notificationID("call", call.id)], deliveredOnly: true)
                return
            }
            if wasRingingDuringRecovery, let id = UUID(uuidString: call.id) {
                if call.state == .ringing {
                    calls.setReconnecting(id, name: name(for: call.address), reconnecting: false)
                    finishCallRecovery()
                    if calls.isAnswering(id) { queuedAnswer = id }
                    sendQueuedAnswer(id)
                } else if call.state == .active, queuedAnswer == id || !calls.isAnswering(id) {
                    queuedAnswer = nil
                    finishCallRecovery()
                    calls.ended(id, reason: .answeredElsewhere)
                } else if call.state == .active {
                    requestCallRecovery()
                }
            }
            route(call, isNew: isNew)
            if matchesOutgoing, callReconnecting, call.state == .active || call.state == .dialing { requestCallRecovery() }
        case "call_wake_ack":
            if let rawID = header.id, let id = UUID(uuidString: rawID), wakeProbe == id { wakeProbe = nil }
        case "call_end_confirmed":
            if let rawID = header.id, let id = UUID(uuidString: rawID) { confirmHangUp(id) }
        case "capabilities":
            let capabilities = try decoder.decode(Capabilities.self, from: payload)
            if capabilities.tools_v1 == true && !companion.ready {
                companion.advertiseTools()
            }
            compactReadyPeer = capabilities.compact_ready == true ? peripheral?.identifier : nil
            let firstCapabilities = !receivedCapabilities
            callControl = capabilities.control
            senderCanEndCall = capabilities.end_call
            supportsEndStatus = capabilities.end_status == true
            supportsRingingDecline = capabilities.decline_ringing == true
            supportsWakeProbe = capabilities.call_wake == true
            senderProvidesSIMStatus = capabilities.sim_phone_accounts == true
            if let pendingHangUp {
                self.pendingHangUp = nil
                if ContinuousClock.now < pendingHangUp.deadline {
                    sendHangUp(pendingHangUp.id)
                }
            }
            enhancedCalls = capabilities.call_controls == true
            canDial = capabilities.dial
            canResumeCall = capabilities.resume_call == true
            supportsPersistentCall = capabilities.persistent_call == true
            supportsRingPresentation = capabilities.ring_presented == true
            supportsAudioRedirect = capabilities.audio_route == true
            supportsAudioRouteV2 = capabilities.audio_route_v2 == true
            if !enhancedCalls, managedCalls.isEmpty, let currentID = capabilities.active_call_id {
                if let outgoing = sentOutgoingCall {
                    if callReconnecting, outgoing.connectedAt != nil, UUID(uuidString: currentID) != outgoing.id {
                        expireCallRecovery()
                    }
                } else if let activeCall, activeCall.id != currentID {
                    if callReconnecting { expireCallRecovery() }
                    else {
                        self.activeCall = nil
                        if let id = UUID(uuidString: activeCall.id) {
                            if audioCallID == id { stopAudio() }
                            calls.ended(id, reason: .remoteEnded)
                        }
                    }
                }
                if data.endCalls(except: currentID) { persistLiveCalls() }
            }
            if callReconnecting { requestCallRecovery() }
            if firstCapabilities, capabilities.audio_retry == true {
                send(type: "audio_retry_support", id: UUID().uuidString.lowercased())
            }
            audioMode = AudioMode(rawValue: capabilities.audio) ?? .off
            audioPath = capabilities.audio_path
            canSendSMS = capabilities.send_sms ?? false
            canDeleteSMS = capabilities.texts == true && capabilities.sms_delete == true
            canDeclineWithSMS = capabilities.call_decline_sms == true
            incrementalSync = capabilities.incremental_sync == true
            supportsSmsLAN = capabilities.sms_lan_v1 == true
            recordingSupported = capabilities.recordings == true
            if !recordingSupported {
                resetRecordingRequests(reason: .silent)
                recordings = []
                recordingsError = nil
                recordingDownloadError = nil
                recordingDownloadErrorID = nil
            }
            smsWorkflow = capabilities.sms_workflow == 1
            let scheduleWasAllowed = canScheduleSMS
            canScheduleSMS = smsWorkflow && capabilities.send_sms == true && capabilities.sms_schedule == true
            if !canScheduleSMS {
                scheduledSMS = nil
                smsSchedulesNeedRefresh = false
                finishSMSSchedule(nil)
            } else if !scheduleWasAllowed && watchingSMSSchedules {
                refreshScheduledSMS()
            }
            if smsWorkflow && capabilities.texts == true && data.smsWorkflow != true { needsSync = true }
            smsStatusLookup = capabilities.sms_status == true
            smsMessageIDSupported = capabilities.sms_message_id == true
            if smsStatusLookup, smsChecking, let id = smsRequest { send(type: "sms_status", id: id) }
            if capabilities.call_history == true, !sharesCallHistory { needsSync = true }
            sharesCallHistory = capabilities.call_history == true
            if capabilities.call_history == false {
                sync?.callsRevoked = true
                if data.importedCalls != nil || data.callHistoryVersion != nil || callHistoryPurgePending {
                    data.importedCalls = nil
                    data.callHistoryVersion = nil
                    callHistoryPurgePending = !persistNow()
                }
            }
            sharesContacts = capabilities.contacts == true
            contactPhotos = sharesContacts && capabilities.contact_photo == true
            canWriteContacts = sharesContacts && capabilities.contact_write == true
            if !canWriteContacts, let pending = contactWrite {
                finishContactWrite(pending.id, status: .unconfirmed)
            }
            if capabilities.contacts == false { ContactCopies.shared.stop() }
            receivedCapabilities = true
            if firstCapabilities {
                pezhvakSupported = capabilities.pezhvak == true &&
                    send(["type": "pezhvak_support", "id": UUID().uuidString.lowercased()])
                if doctorRequest != nil { sendPezhvakRequest() }
            }
            var restartSync = false
            if let texts = capabilities.texts {
                let contacts = capabilities.contacts ?? sharing?.contacts ?? false
                let previous = sharing
                sharing = (texts, contacts)
                if !texts && (data.hasSenderSMS || previous?.texts == true) {
                    revokeSMSSharing()
                }
                if !contacts && (!data.contacts.isEmpty || data.contactsVersion != nil || previous?.contacts == true) {
                    sync?.contactsRevoked = true
                    data.replaceContacts([])
                    data.contactsVersion = nil
                    indexContacts()
                    persistNow()
                }
                if let previous, previous.texts != texts || previous.contacts != contacts {
                    needsSync = true
                    restartSync = syncing
                }
            }
            let mirror = smsWorkflow && capabilities.sms_read_write == true && capabilities.texts == true
            let generation = capabilities.sms_read_generation
            let changed = data.smsLocal?.readGeneration != generation
            if !mirror || changed { smsReadRequest = nil }
            if changed || (data.smsLocal?.mirrorRead ?? false) != mirror {
                guard editSMSLocal({
                    $0.mirrorRead = mirror
                    $0.readGeneration = generation
                    if !mirror || changed { $0.pending = [] }
                }) else {
                    smsWorkflow = false
                    return
                }
            }
            if restartSync { finishSync(nil) }
            else { flushSMSRead() }
            if firstCapabilities, let id = smsRequest, !smsChecking { checkSMS(id) }
            if needsSync, UIApplication.shared.applicationState == .active { checkForUpdates() }
        case "sms_delivery":
            let receipt = try decoder.decode(SMSDelivery.self, from: payload)
            let target = receipt.message_id ?? "sent:" + receipt.id
            if sharing?.texts != false,
               let index = data.messages.firstIndex(where: { $0.direction == "out" && ($0.id == target || $0.deliveryRequest == receipt.id) }) {
                var next = data
                next.messages[index].delivered = receipt.delivered
                _ = saveLocalData(next)
            }
        case "sms_result":
            let result = try decoder.decode(SMSResult.self, from: payload)
            let message = result.message ?? (result.sent ? "Sent from Android" : "Android couldn’t send the SMS.")
            finishSMS(result.id, sent: result.sent, message: String(message.prefix(200)), messageID: result.message_id)
        case "sms_schedule_changed":
            if watchingSMSSchedules { refreshScheduledSMS() }
        case "sms_schedule_result":
            if let id = header.id, smsScheduleRequest?.id == id {
                finishSMSSchedule(try? decoder.decode(SMSScheduleResult.self, from: payload))
            }
        case "audio_prepare":
            if let preparation = try? decoder.decode(AudioPreparation.self, from: payload) {
                prepareLanAudio(preparation)
            }
        case "audio_start":
            let offer = try decoder.decode(AudioStart.self, from: payload)
            if callReconnecting, resumeRequested, let id = UUID(uuidString: offer.id), id == recoveryCallID,
               (offer.audio_session ?? 0) > latestAudioSession {
                if (offer.audio_session ?? 0) > (incomingAudioOffer?.audio_session ?? 0) {
                    incomingAudioOffer = offer
                }
            } else if !callReconnecting, let id = UUID(uuidString: offer.id), calls.isAnswering(id), !acceptsCallAudio(id) {
                incomingAudioOffer = offer
            } else {
                startAudio(offer)
            }
        case "audio_gatt":
            // Keep the cipher counters, audio graph and CallKit activation for this exact route.
            let route = try decoder.decode(CalibrationProgress.self, from: payload)
            guard !internetConnected, !callReconnecting, callMedia == .coc, callAudioActive,
                  callAudioEngineRunning, route.id == audioCallID, route.audio_session == audioSession,
                  route.ready_id > 0, route.ready_id == pendingReadyID, audioChannel != nil,
                  let peripheral, peripheral.maximumWriteValueLength(for: .withoutResponse) >= AudioSeal.overhead + 160
            else { return }
            mutedCoCAudioTimer?.cancel()
            mutedCoCAudioTimer = nil
            pendingAudioWrites.removeAll(keepingCapacity: true)
            callMedia = .gatt
            _ = send(["type": "audio_gatt_ready", "id": route.id.uuidString.lowercased(),
                      "audio_session": String(route.audio_session), "ready_id": String(route.ready_id)])
        case "audio_active":
            let route = try decoder.decode(AudioActive.self, from: payload)
            guard route.id == audioCallID, route.audio_session == audioSession, route.ready_id == pendingReadyID,
                  callAudioEngineRunning, !callReconnecting, ["normal", "redirect"].contains(route.mode) else { return }
            if reportAudioHealth && !callAudioActive {
                scheduleAudioHealth(route, streamID: audioStreamID, window: 1)
            }
            callAudioActive = true
            recordDiagnostic(.audioActive)
            if numberTest {
                feedback = String(localized: "Listen to the caller. Enter the two digits they repeat on the call keypad.")
            } else if digitalAudioTest {
                feedback = String(localized: "Testing audio automatically. No speaking needed.")
            } else {
                feedback = callAudio?.calibrating == true ? String(localized: "Listen now. Ask the person on the third phone to speak.") : nil
            }
            audioReport?.add(.senderAudioActive, details: ["mode": route.mode])
            recordAudioProbe(audioDiagnosticID, "active")
        case "pezhvak_mic", "pezhvak_say":
            guard microphoneTest, numberTest, callAudio?.calibrating == true, callAudioActive, !callReconnecting,
                  let prompt = try? decoder.decode(PezhvakWire.Prompt.self, from: payload),
                  prompt.matches(audioCallID, audioSession, pendingReadyID) else { return }
            if header.type == "pezhvak_mic", pezhvakTurn == nil { pezhvakTurn = .invite }
            if header.type == "pezhvak_say", pezhvakTurn == .pending,
               let turn = PezhvakWire.Turn.speech(prompt.digits) { pezhvakTurn = turn }
        case "audio_calibration_speak", "audio_calibration_done":
            let progress = try decoder.decode(CalibrationProgress.self, from: payload)
            guard callAudio?.calibrating == true, callAudioActive, progress.id == audioCallID,
                  progress.audio_session == audioSession, progress.ready_id == pendingReadyID else { return }
            if header.type == "audio_calibration_done", numberTest {
                guard !microphoneTest || pezhvakSpeechStart != nil else { return }
                feedback = microphoneTest
                    ? senderHealthText("Live speech passed. You can hang up.")
                    : senderHealthText("The number test passed. Microphone not verified.")
                numberTest = false
                pezhvakTurn = nil
                return
            }
            feedback = header.type == "audio_calibration_speak" ? String(localized: "Speak into this phone now. Pause between sentences, then ask the other person to reply.")
                : String(localized: "Call audio setup passed. You can hang up.")
        case "audio_retry", "audio_stop":
            let notice = try decoder.decode(Notice.self, from: payload)
            if let offer = incomingAudioOffer, offer.id == notice.id, offer.audio_session == notice.audio_session {
                incomingAudioOffer = nil
            }
            guard let id = UUID(uuidString: notice.id),
                  id == audioCallID || (audioCallID == nil && acceptsCallAudio(id)),
                  audioSession == nil || notice.audio_session == audioSession else { return }
            if audioSession == nil, let session = notice.audio_session, session < latestAudioSession { return }
            stopAudio()
            if header.type == "audio_retry" { feedback = "Connecting…" }
            else if let message = notice.message { feedback = String(message.prefix(200)) }
        case "call_resumed":
            resumeCall(try decoder.decode(CallResumed.self, from: payload))
        case "call_error":
            let notice = try decoder.decode(Notice.self, from: payload)
            if let id = UUID(uuidString: notice.id), let end = hangUpConfirmations.removeValue(forKey: id) {
                end.invalidate()
                if pendingPushDecline?.id == id { pendingPushDecline = nil }
                report(String((notice.message ?? "Android didn’t confirm the call ended. Check the call on Android.").prefix(200)))
                return
            }
            if let id = UUID(uuidString: notice.id), managedCalls[id] != nil || takeoverID == id {
                calls.finishHold(id, with: nil)
                if takeoverID == id {
                    takeoverID = nil
                    calls.ended(id, reason: .failed)
                } else if calls.isAnswering(id) {
                    calls.ended(id, reason: .failed)
                    if queuedAnswer == id { queuedAnswer = nil }
                }
                report(String((notice.message ?? "Android couldn’t complete the call action.").prefix(200)))
                return
            }
            guard let id = UUID(uuidString: notice.id),
                  !outgoingCallIDs.contains(id) || sentOutgoingCall?.id == id,
                  sentOutgoingCall?.id == id || queuedAnswer == id || calls.has(id) else { return }
            if sentOutgoingCall?.id == id, callReconnecting {
                let wasResuming = resumeRequested
                finishCallRecovery()
                if wasResuming, activeCall.flatMap({ UUID(uuidString: $0.id) }) == id {
                    // Android may have gone off-hook while BLE was down. End still works by SIM call UUID.
                    calls.setReconnecting(id, name: name(for: phoneCall?.address ?? ""), reconnecting: false)
                    stopAudio()
                    if needsSync { checkForUpdates() }
                    return
                }
            }
            if queuedAnswer == id { queuedAnswer = nil }
            if activeCall.flatMap({ UUID(uuidString: $0.id) }) == id {
                if callReconnecting { finishCallRecovery() }
                activeCall = nil
            }
            closeOutgoingDial(id)
            if audioCallID == id { stopAudio() }
            calls.ended(id, reason: .failed)
            if data.endCalls(matching: notice.id) { persistLiveCalls() }
            report(String((notice.message ?? "Android couldn’t complete the call action.").prefix(200)))
        case "app_notice", "notice_result", "file_invite", "file_lan", "file_done", "file_cancel":
            if companion.ready && phoneCall == nil,
               let object = try? JSONSerialization.jsonObject(with: payload) as? [String: Any] {
                companion.receive(object)
            }
        case "recordings_batch", "recording_lan", "recording_error":
            handleRecordingMessage(header, payload: payload)
        case "sync_lan", "sync_begin", "sms_batch", "sms_unread_batch", "sms_deleted_batch",
             "contacts_batch", "calls_batch", "sync_end", "error":
            try handleSyncControl(header, payload: payload)
        default:
            throw WireError.malformed
        }
    }

    func managedHoldState(_ id: UUID) -> Bool? {
        guard let call = managedCalls[id], call.owned else { return nil }
        return call.state == .held
    }

    func setManagedHold(_ id: UUID, onHold: Bool) -> Bool {
        guard managedCalls[id]?.hold == true else { return false }
        if onHold { return controlManagedCall(id, action: "hold") }
        let hasOther = managedCalls.contains { $0.key != id && $0.value.owned && $0.value.state == .active }
        return controlManagedCall(id, action: hasOther ? "swap" : "resume")
    }

    func controlManagedCall(_ id: UUID, action: String) -> Bool {
        guard enhancedCalls, callControl, handshake == .authenticated, let call = managedCalls[id] else { return false }
        switch action {
        case "hold": guard call.owned, call.hold == true, call.state == .active else { return false }
        case "resume", "swap": guard call.owned, call.hold == true, call.state == .held else { return false }
        case "handset": guard call.owned, call.state == .active else { return false }
        case "take": guard call.take == true, !call.owned, call.state == .active else { return false }
        default: return false
        }
        feedback = nil
        send(["type": "call_control", "id": id.uuidString.lowercased(), "action": action])
        return handshake == .authenticated
    }

    func takeHandsetCall(_ call: RelayCall, sceneID: String? = nil) {
        guard availableHandsetCall?.id == call.id, let id = UUID(uuidString: call.id), takeoverID == nil else { return }
        let submit: @MainActor () -> Void = { [weak self] in
            guard let self, self.availableHandsetCall?.id == call.id, self.takeoverID == nil else { return }
            guard RelayMicrophonePermission.current == .granted else {
                self.report("Allow microphone access to take the call.")
                return
            }
            self.takeoverID = id
            self.takeoverSceneID = sceneID
            let handle = call.address.isEmpty
                ? CXHandle(type: .generic, value: ezText("Unknown caller")) : CXHandle(type: .phoneNumber, value: call.address)
            self.calls.requestOutgoingCall(CXStartCallAction(call: id, handle: handle), takeover: true) { [weak self] in
                guard let self, self.takeoverID == id else { return }
                self.takeoverID = nil
                self.report("Couldn’t move the call.")
            }
        }
        if RelayMicrophonePermission.current == .undetermined { requestMicrophone(completion: submit) }
        else { submit() }
    }

    func isTakingCall(_ id: UUID) -> Bool { takeoverID == id }

    func takeoverFailed(_ id: UUID) {
        guard takeoverID == id else { return }
        takeoverID = nil
        report("Couldn’t move the call.")
    }

    func canHoldPhoneCall(_ id: UUID) -> Bool {
        guard enhancedCalls, callControl, handshake == .authenticated, !callReconnecting,
              let call = managedCalls[id], call.owned, call.hold == true else { return false }
        return call.state == .active || call.state == .held
    }

    func requestPhoneCallHold(_ id: UUID, held: Bool) {
        guard canHoldPhoneCall(id) else { return }
        calls.requestHold(id, held: held)
    }

    func canSendSystemTone(_ id: UUID) -> Bool {
        enhancedCalls && callControl && handshake == .authenticated && managedCalls[id]?.owned == true &&
            managedCalls[id]?.state == .active
    }

    private func receiveManagedCall(_ call: RelayCall, id: UUID) {
        if call.state != .ended, outgoingCallIDs.contains(id),
           outgoingDial?.id != id, !calls.has(id) { return }
        let previous = managedCalls[id]
        if previous == nil && call.state != .ended && managedCalls.count >= 8 { return }
        let origin = takeoverID == id ? takeoverSceneID : nil
        let isNew = data.deletedCallIDs?.contains(call.id) != true && !data.calls.contains { $0.id == call.id }
        defer {
            data.update(call)
            persistLiveCalls()
        }
        if call.state == .ended {
            managedCalls.removeValue(forKey: id)
            managedConnectedAt.removeValue(forKey: id)
            if takeoverID == id { takeoverID = nil }
            if recoveryCallID == id { finishCallRecovery() }
            route(call, isNew: isNew)
        } else {
            managedCalls[id] = call
            if call.state == .ringing {
                activeCall = call
                route(call, isNew: isNew)
            } else if call.owned {
                if call.state == .active {
                    dialDeadlines.removeValue(forKey: id)?.invalidate()
                    if takeoverID == id { takeoverID = nil }
                    if outgoingDial?.id == id { outgoingDial = nil }
                    if managedConnectedAt[id] == nil { managedConnectedAt[id] = Date() }
                    calls.connected(id)
                } else if call.state == .dialing {
                    dialDeadlines.removeValue(forKey: id)?.invalidate()
                } else if call.state == .held, audioCallID == id {
                    notifyPhoneAudio(ready: false)
                    stopAudio()
                }
                calls.updateManaged(id, address: call.address, name: callerDisplay(call), hold: call.hold == true)
                calls.finishHold(id, with: call.state == .held)
                calls.reconcileHold(id, held: call.state == .held)
            } else if previous?.owned == true || previous?.state == .ringing {
                if audioCallID == id { stopAudio() }
                if takeoverID == id { takeoverID = nil }
                if recoveryCallID == id { finishCallRecovery() }
                calls.ended(id, reason: previous?.state == .ringing ? .answeredElsewhere : .remoteEnded)
            }
        }
        let visible = managedCalls.filter { $0.value.owned && calls.has($0.key) &&
            ($0.value.state == .active || $0.value.state == .held || $0.value.state == .dialing) }.sorted {
                let rank: [RelayCall.State: Int] = [.active: 0, .dialing: 1, .held: 2]
                let first = rank[$0.value.state] ?? 3
                let second = rank[$1.value.state] ?? 3
                return first == second ? $0.value.date < $1.value.date : first < second
            }.first
        if let (visibleID, visibleCall) = visible {
            activeCall = visibleCall
            if callReconnecting { requestCallRecovery() }
            if phoneCall?.id != visibleID {
                phoneCall = PhoneCall(id: visibleID, address: visibleCall.address, connectedAt: managedConnectedAt[visibleID],
                                      sceneID: visibleID == id ? origin : nil)
            } else if let date = managedConnectedAt[visibleID] {
                phoneCallConnected(visibleID, at: date)
            }
        } else if outgoingDial == nil {
            if phoneCall?.id == id && (call.state == .ended || !call.owned && call.state != .ringing) { phoneCall = nil }
            activeCall = managedCalls.values.first { $0.state == .ringing }
        }
    }

    func incomingLine(_ call: RelayCall) -> String? {
        senderStatus?.sim_routes?.incomingLabel(sim: call.sim, incoming: call.direction == "in" || call.state == .ringing)
    }

    func incomingLine(id: UUID) -> String? {
        guard let call = managedCalls[id] ?? activeCall, UUID(uuidString: call.id) == id else { return nil }
        return incomingLine(call)
    }

    private func callerDisplay(_ call: RelayCall) -> String {
        let caller = name(for: call.address)
        guard let line = incomingLine(call) else { return caller }
        return caller + " · " + line
    }

    private func route(_ call: RelayCall, isNew: Bool) {
        let id = UUID(uuidString: call.id)
        switch call.state {
        case .ringing:
            if let id, sentOutgoingCall?.id == id { return }
            // The person dismissed this ring on iPhone while only Android could decline it.
            if let id, silencedRings.contains(id) { return }
            if isNew { logger.info("Authenticated ringing event received") }
            if callTrafficHasPriority { armSyncDeadline() }
            if isNew && callControl && audioMode == .twoWay {
                requestMicrophone()
            }
            if callControl, let id {
                let alertID = notificationID("call", call.id)
                calls.reportIncoming(id, address: call.address, name: callerDisplay(call),
                                     hold: call.hold == true) { [weak self] in
                    guard let self, activeCall?.id == call.id, activeCall?.state == .ringing,
                          activeCall?.call_control != false else { return }
                    if callAvailableToDeclineWithSMS?.id == call.id {
                        callReplyNotifications.insert(call.id)
                        alert(ezText("Incoming call on Android"), id: alertID, replyCall: call.id)
                    } else {
                        alert(ezText("Incoming call on Android"), id: alertID)
                    }
                }
            } else if isNew {
                alert(ezText("Incoming call on Android"), id: notificationID("call", call.id))
            }
        case .dialing:
            guard let id, sentOutgoingCall?.id == id else { return }
            dialDeadlines.removeValue(forKey: id)?.invalidate()
        case .active:
            guard let id else { return }
            dialDeadlines.removeValue(forKey: id)?.invalidate()
            calls.connected(id)
            if sentOutgoingCall?.id == id { phoneCallConnected(id, at: Date()) }
        case .held:
            break
        case .ended:
            guard let id else { return }
            silencedRings.remove(id)
            if queuedAnswer == id { queuedAnswer = nil }
            closeOutgoingDial(id)
            if audioCallID == id { stopAudio() }
            calls.ended(id, reason: .remoteEnded)
        }
    }

    private func acceptsCallAudio(_ id: UUID) -> Bool {
        guard calls.has(id), pendingHangUp?.id != id else { return false }
        if let call = managedCalls[id] {
            return call.owned && (call.state == .active || call.state == .dialing)
        }
        if let call = activeCall, UUID(uuidString: call.id) == id {
            return call.call_control != false && (call.state == .active || call.state == .dialing)
        }
        return sentOutgoingCall?.id == id || queuedAnswer == id
    }

    private func applyIncomingAudioOffer(for call: RelayCall) {
        guard !callReconnecting, let offer = incomingAudioOffer, offer.id == call.id, call.state != .ringing else { return }
        incomingAudioOffer = nil
        if call.state == .active { startAudio(offer) }
    }

    private func clearPreparedLanAudio() {
        preparedLanAudio?.path.close()
        preparedLanAudio = nil
    }

    private func prepareLanAudio(_ offer: AudioPreparation) {
        guard let id = UUID(uuidString: offer.id), preparedLanAudio?.call != id,
              audioCallID != id, pendingHangUp?.id != id else { return }
        let call = managedCalls[id] ?? activeCall
        let ringing = call?.id.lowercased() == offer.id.lowercased() && call?.state == .ringing && call?.call_control != false
        guard ringing || acceptsCallAudio(id),
              offer.key.utf8.count == 44, let key = Data(base64Encoded: offer.key), key.count == 32,
              let path = LanAudio(hosts: offer.lan_hosts, port: offer.lan_port, key: key) else { return }
        clearPreparedLanAudio()
        preparedLanAudio = (id, path)
        DispatchQueue.main.asyncAfter(deadline: .now() + 65) { [weak self, weak path] in
            guard let self, let path, self.preparedLanAudio?.path === path else { return }
            self.clearPreparedLanAudio()
        }
    }

    private func scheduleAudioHealth(_ route: AudioActive, streamID: UUID, window: Int) {
        healthReceived = false
        healthSent = 0
        healthPlayed = false
        DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
            guard let self, self.callAudioActive, self.audioStreamID == streamID,
                  self.audioCallID == route.id, self.audioSession == route.audio_session,
                  self.pendingReadyID == route.ready_id else { return }
            if !self.callReconnecting {
                _ = self.send(AudioHealth(id: route.id.uuidString.lowercased(), audio_session: route.audio_session,
                                          ready_id: route.ready_id, window: window, received: self.healthReceived,
                                          sending: !self.muted && self.healthSent >= 20,
                                          mic_expected: self.callAudio?.uplink == true && !self.muted && self.permitsTestAudio(.now),
                                          played: self.healthPlayed))
            }
            self.scheduleAudioHealth(route, streamID: streamID, window: window + 1)
        }
    }

    private func startAudio(_ start: AudioStart) {
        guard !callReconnecting, let id = UUID(uuidString: start.id), acceptsCallAudio(id),
              let key = Data(base64Encoded: start.key), key.count == 32 else { return }
        let session = supportsAudioRouteV2 ? start.audio_session : nil
        if let session, session <= latestAudioSession { return }
        let media = start.audio_media.flatMap(CallMedia.init(rawValue:))
        guard start.audio_media == nil || media != nil else { return }
        // Each audio offer restarts the AES-GCM counters at zero, so a repeated key would reuse nonces.
        let keyDigest = Data(SHA256.hash(data: key))
        if usedAudioKeys.contains(keyDigest) {
            logger.error("Rejected call audio that reused an earlier key")
            return
        }
        let diagnosticID = start.diagnostic_id
        recordAudioProbe(diagnosticID, "offered")
        var prepared: LanAudio?
        if preparedLanAudio?.call == id {
            if media == .wifi && start.lan_prepared == true { prepared = preparedLanAudio?.path }
            else { clearPreparedLanAudio() }
            preparedLanAudio = nil
        }
        defer {
            if let prepared, lanAudio !== prepared { prepared.close() }
        }
        stopAudio()
        callMedia = media
        keepsWiFiAudio = media == .wifi && session != nil && start.lan_audio_keep == true
        if let session { latestAudioSession = session }
        let gattWrite = internetConnected ? 501 : (peripheral?.maximumWriteValueLength(for: .withoutResponse) ?? 0)
        // A live transport switch keeps the Opus encoder, so bound its output to both usable links.
        let reserveGatt = gattWrite >= AudioSeal.overhead + 160
        let maxWrite = callMedia == .wifi || (callMedia == .coc && !reserveGatt) ?
            AudioSeal.maxGattPacket : min(AudioSeal.maxGattPacket, gattWrite)
        let payloadLimit = maxWrite - AudioSeal.overhead
        let mediaReady = internetConnected || callMedia == .wifi || (callMedia == .coc ? coc?.bound == true : audioChannel != nil)
        let uplink = start.uplink && mediaReady && payloadLimit > 0 &&
            RelayMicrophonePermission.current == .granted
        if session != nil, start.uplink, !uplink {
            // Confirming this route would silence the handset before the receiver can send speech.
            feedback = RelayMicrophonePermission.current == .granted
                ? "Call audio unavailable" : "Allow the microphone for ezcall in iPhone Settings to talk on calls."
            return
        }
        usedAudioKeys.record(keyDigest)
        audioCallID = id
        audioDiagnosticID = diagnosticID
        if requestedSmsLAN { retrySyncOverBluetooth(backoff: false) }
        audioSession = session
        reportAudioHealth = session != nil && ((start.audio_health == true && start.audio_calibration != true) ||
            (start.audio_calibration == true && start.audio_number == true && start.pezhvak_mic == true))
        let streamID = audioStreamID
        armSyncDeadline()
        let lanPCM = session != nil && start.lan_pcm_10 == true
        downlinkPacketMs = start.audio_pairs == true ? 40 : 20
        if audioReportCallID != id {
            audioReportCallID = id
            audioReport = CallAudioReport()
        }
        do {
            let microphoneEvent: (@Sendable (Int?, ContinuousClock.Instant) -> Void)?
            if audioReport != nil {
                microphoneEvent = { [weak self] delayMs, at in
                    DispatchQueue.main.async {
                        guard let self, self.audioStreamID == streamID else { return }
                        if let delayMs {
                            self.audioReport?.add(.microphoneTapLate, at: at, details: ["duration_ms": delayMs])
                        } else {
                            self.audioReport?.add(.microphoneTapStarted, at: at)
                        }
                    }
                }
            } else {
                microphoneEvent = nil
            }
            let calibrationSpeech: (@Sendable () -> Void)?
            if start.audio_calibration == true || reportAudioHealth, let session = start.audio_session {
                calibrationSpeech = { [weak self] in
                    DispatchQueue.main.async {
                        guard let self, self.audioStreamID == streamID, self.audioCallID == id, self.callAudioActive,
                              self.audioSession == session, let ready = self.pendingReadyID else { return }
                        if self.reportAudioHealth {
                            self.healthPlayed = true
                            if !self.microphoneTest { return }
                        }
                        self.recordAudioProbe(diagnosticID, "downlink_played")
                        _ = self.send(CalibrationPlayback(id: id.uuidString.lowercased(), audio_session: session, ready_id: ready))
                    }
                }
            } else {
                calibrationSpeech = nil
            }
            let audio = try CallAudio(key: key, uplink: uplink, payloadLimit: payloadLimit,
                                      pairFrames: start.audio_pairs == true, lanPCM: lanPCM, senderDtmf: start.dtmf == true,
                                      coc: callMedia == .coc,
                                      directOpus: start.libopus_downlink == true,
                                      routeChanged: { [weak self] activation in
                DispatchQueue.main.async {
                    guard let self, self.audioStreamID == streamID, self.audioActivation == activation,
                          self.calls.audioActive, self.callAudio != nil else { return }
                    self.audioReport?.add(.routeChanged)
                    self.scheduleRouteRestart(activation: activation, retries: 2)
                }
            }, calibrating: start.audio_calibration == true, playbackSpeech: calibrationSpeech, microphoneEvent: microphoneEvent) { [weak self] packet, activation, capturedAt in
                let deadline = capturedAt.advanced(by: CallAudio.microphoneBudget)
                DispatchQueue.main.async {
                    guard let self, self.audioStreamID == streamID, self.audioActivation == activation,
                          self.callAudio?.uplink == true, self.callAudioActive, !self.muted,
                          capturedAt >= self.microphoneMuteChangedAt, self.permitsTestAudio(capturedAt) else { return }
                    self.audioReport?.encoded += 1
                    guard ContinuousClock.now < deadline else {
                        self.audioReport?.expired += 1
                        return
                    }
                    if self.reportAudioHealth { self.healthSent += 1 }
                    if self.callMedia == .wifi {
                        _ = self.lanAudio?.send(packet, expires: deadline)
                    } else if lanPCM || self.lanAudio?.send(packet, expires: deadline) != true {
                        self.queueBluetoothAudio(packet, readyAt: capturedAt, expires: deadline)
                    }
                }
            }
            audioReport?.add(.audioSetup, details: ["uplink": uplink, "payload_bytes": max(0, payloadLimit),
                                                  "packet_ms": downlinkPacketMs, "wifi_pcm_offered": lanPCM,
                                                  "media": callMedia?.rawValue ?? "legacy",
                                                  "downlink_codec": audio.downlinkCodec])
            audio.muted = muted
            digitalAudioTest = start.audio_digital == true && start.audio_calibration == true && session != nil
            numberTest = start.audio_number == true && start.audio_calibration == true && !digitalAudioTest && session != nil
            microphoneTest = numberTest && start.pezhvak_mic == true
            pezhvakTurn = nil
            callAudio = audio
            let receiveWifi: (Data) -> Void = { [weak self] packet in
                guard let self, self.audioStreamID == streamID else { return }
                self.receiveCallAudio(packet, over: .wifi)
            }
            if let prepared {
                prepared.onAudio = receiveWifi
                lanAudio = prepared
            } else if (audioSession != nil || callMedia == .wifi), let hosts = start.lan_hosts, let port = start.lan_port {
                lanAudio = LanAudio(hosts: hosts, port: port, key: key, onAudio: receiveWifi, onFallback: { [weak self] packet, expires in
                    guard !lanPCM, let self, self.audioStreamID == streamID, self.callMedia == nil else { return }
                    self.queueBluetoothAudio(packet, readyAt: expires.advanced(by: .zero - CallAudio.microphoneBudget), expires: expires)
                })
            }
            if keepsWiFiAudio {
                lanAudio?.onPathUnavailable = { [weak self] in
                    Task { @MainActor in
                        guard let self, self.audioStreamID == streamID, self.lanAudio?.isReady != true else { return }
                        self.pauseWiFiAudioDuringRecovery()
                    }
                }
            }
            if calls.audioActive { callAudioSession(true) }
            if start.uplink && !uplink {
                feedback = RelayMicrophonePermission.current == .granted
                    ? "Connecting…" : "Allow the microphone for ezcall in iPhone Settings to talk on calls."
            } else if !start.uplink {
                feedback = "Android couldn’t use the iPhone microphone for this call."
            }
        } catch {
            audioReport?.add(.engineStartFailed)
            logger.error("Call audio couldn't start")
            feedback = "Couldn’t start call audio on this iPhone."
        }
    }

    private func stopAudio() {
        let stoppedCall = audioCallID
        keepsWiFiAudio = false
        lanAudio?.close()
        lanAudio = nil
        pauseAudioEngine()
        callAudio = nil
        digitalAudioTest = false
        numberTest = false
        microphoneTest = false
        pezhvakTurn = nil
        callMedia = nil
        audioCallID = nil
        audioStreamID = UUID()
        audioSession = nil
        lastReadyID = 0
        pendingReadyID = nil
        if let stoppedCall {
            if audioReportCallID == stoppedCall {
                audioReport?.bluetoothWritable()
                audioReport?.finishDownlink()
                audioReport?.add(.streamClosed)
                if let audio = audioReport?.diagnostics {
                    UserDefaults.standard.set(["device": diagnosticIdentity(connectionTestProfile()), "audio": audio],
                                              forKey: Self.callAudioReportKey)
                }
            }
            resumeSyncAfterCall()
        }
    }

    private func queueBluetoothAudio(_ packet: Data, readyAt: ContinuousClock.Instant, expires: ContinuousClock.Instant) {
        guard callMedia != .wifi, callAudio?.uplink == true, callAudioActive, !muted,
              ContinuousClock.now < expires else { return }
        if let modemLink { modemLink.send(packet, voice: true); return }
        if internetConnected { internet?.send(packet, voice: true); return }
        if pendingAudioWrites.count == 6 {
            pendingAudioWrites.removeFirst()
            audioReport?.overflow += 1
        }
        pendingAudioWrites.append((packet, readyAt, expires))
        flushAudioWrite()
    }

    func callTransport(for id: UUID) -> RelayLiveState.CallTransport? {
        let call = managedCalls[id] ?? activeCall
        guard callAudioActive, !callReconnecting || canKeepWiFiAudio(for: id), audioCallID == id,
              call.flatMap({ UUID(uuidString: $0.id) }) == id, call?.state == .active else { return nil }
        return receivedCallTransport
    }

    private func setReceivedCallTransport(_ transport: RelayLiveState.CallTransport?) {
        guard receivedCallTransport != transport else { return }
        receivedCallTransport = transport
        refreshLiveStatus()
    }

    private func receiveCallAudio(_ packet: Data, over path: CallAudioReport.Transport) {
        let transport: RelayLiveState.CallTransport = usesModem ? .wifi : (internetConnected ? .internet : (path == .wifi ? .wifi : .bluetooth))
        if callReconnecting {
            guard transport == .wifi, let id = recoveryCallID, canKeepWiFiAudio(for: id) else { return }
        } else {
            guard handshake == .authenticated else { return }
        }
        guard audioSession == nil || callAudioActive,
              let audio = callAudio, let sequence = audio.receive(packet, wifi: transport == .wifi) else { return }
        if reportAudioHealth { healthReceived = true }
        let raw = audio.lanPCM && transport == .wifi
        let now = ContinuousClock.now
        audioReport?.recordDownlink(sequence, transport: raw ? .wifiPCM : path, packetMs: raw ? 10 : downlinkPacketMs,
                                    at: now)
        if transport == .wifi { lastWiFiAudioAt = now }
        if transport.canReplaceWiFi(after: lastWiFiAudioAt?.duration(to: now)) {
            setReceivedCallTransport(transport)
        }
    }

    private func flushAudioWrite() {
        guard !pendingAudioWrites.isEmpty else { return }
        guard handshake == .authenticated, !callReconnecting, callAudio?.uplink == true, callAudioActive,
              !muted, let peripheral else {
            pendingAudioWrites.removeAll(keepingCapacity: true)
            return
        }
        let now = ContinuousClock.now
        let useCoC = callMedia == .coc
        let maxBytes = useCoC ? AudioSeal.maxGattPacket :
            min(AudioSeal.maxGattPacket, peripheral.maximumWriteValueLength(for: .withoutResponse))
        var expired = 0
        var oversized = 0
        pendingAudioWrites.removeAll { entry in
            if entry.expires <= now { expired += 1; return true }
            if entry.packet.count > maxBytes { oversized += 1; return true }
            return false
        }
        if expired > 0 { audioReport?.expired += expired }
        if oversized > 0 { audioReport?.oversized += oversized }
        guard !pendingAudioWrites.isEmpty else { return }
        guard useCoC ? coc?.writable == true : audioChannel != nil && peripheral.canSendWriteWithoutResponse else {
            audioReport?.bluetoothBlocked(at: now)
            if useCoC { coc?.waitForWritable() }
            return
        }
        audioReport?.bluetoothWritable(at: now)
        // A microphone tap may deliver several 20 ms frames at once. Space them out before the sender's audio queue.
        if now >= nextAudioWriteAt {
            let entry = pendingAudioWrites[0]
            if useCoC {
                guard coc?.send(entry.packet, expires: entry.expires) == true else { return }
            } else if let audioChannel {
                peripheral.writeValue(entry.packet, for: audioChannel, type: .withoutResponse)
            }
            pendingAudioWrites.removeFirst()
            audioReport?.recordUplinkQueue(from: entry.readyAt, to: now)
            audioReport?.submitted += 1
            nextAudioWriteAt = max(nextAudioWriteAt + .milliseconds(20), now + .milliseconds(10))
        }
        if !pendingAudioWrites.isEmpty, audioWriteTimer == nil {
            let deadline = nextAudioWriteAt
            audioWriteTimer = Task { [weak self] in
                do { try await Task.sleep(until: deadline, clock: .continuous) }
                catch { return }
                self?.audioWriteTimer = nil
                self?.flushAudioWrite()
            }
        }
    }

    private func handleSyncControl(_ header: Header, payload: Data) throws {
        guard let stage = sync, stage.id == header.id, !stage.committing else { return }
        guard requestedSmsLAN else {
            if header.type != "sync_lan" { try handleSync(header, payload: payload) }
            return
        }
        do {
            switch header.type {
            case "sync_lan":
                guard supportsSmsLAN, smsLANProgress == nil, !stage.started else { throw WireError.malformed }
                let offer = try decoder.decode(SyncLANOffer.self, from: payload)
                guard (1...4).contains(offer.endpoints.count) else { throw WireError.malformed }
                smsLANProgress = try SmsLanProgress(frames: offer.frames)
                smsLAN = LanSmsSync(endpoints: offer.endpoints, link: try SecureLink(smsLanKey: offer.key)) { [weak self] data in
                    self?.receiveLANSyncFrame(data, id: stage.id)
                } onFailure: { [weak self] in
                    guard let self, self.sync?.id == stage.id else { return }
                    self.retrySyncOverBluetooth()
                }
                armSyncDeadline()
            case "sync_end":
                guard smsLANProgress != nil else { throw WireError.malformed }
                try smsLANProgress?.recordCompletion(payload)
                try commitLANSyncIfReady()
            case "sync_begin" where smsLANProgress == nil:
                // The Sender can use BLE immediately when it has no local endpoint.
                clearLANSync()
                try handleSync(header, payload: payload)
            default:
                retrySyncOverBluetooth()
            }
        } catch {
            if requestedSmsLAN { retrySyncOverBluetooth() } else { throw error }
        }
    }

    private func receiveLANSyncFrame(_ payload: Data, id: String) {
        guard sync?.id == id, smsLANProgress != nil else { return }
        do {
            let header = try decoder.decode(Header.self, from: payload)
            guard header.id == id, ["sync_begin", "sms_batch", "sms_unread_batch", "sms_deleted_batch",
                                   "contacts_batch", "calls_batch"].contains(header.type) else { throw WireError.malformed }
            try handleSync(header, payload: payload)
            try smsLANProgress?.recordFrame()
            if smsLANProgress?.remaining == 0 {
                smsLAN?.close()
                smsLAN = nil
                try commitLANSyncIfReady()
            }
        } catch {
            retrySyncOverBluetooth()
        }
    }

    private func commitLANSyncIfReady() throws {
        guard let payload = smsLANProgress?.committablePayload else { return }
        try handleSync(decoder.decode(Header.self, from: payload), payload: payload)
        clearLANSync()
        armSyncDeadline()
    }

    private func clearLANSync() {
        smsLAN?.close()
        smsLAN = nil
        smsLANProgress = nil
        requestedSmsLAN = false
    }

    private func retrySyncOverBluetooth(backoff: Bool = true) {
        guard requestedSmsLAN else { return }
        if backoff { smsLANRetryAfter = .now + .seconds(30) }
        if callTrafficHasPriority {
            needsSync = true
            finishSync(nil)
            return
        }
        clearLANSync()
        logger.info("SMS LAN sync interrupted. Retrying over Bluetooth.")
        startSync(useLAN: false)
    }

    private func handleSync(_ header: Header, payload: Data) throws {
        guard var stage = sync, stage.id == header.id, !stage.committing else { return }
        stage.bytes += payload.count
        // The sender streams 5,000 contacts with up to 24 escaped numbers each, plus one SMS page.
        guard stage.bytes <= 72 * 1_024 * 1_024 else { throw WireError.malformed }
        switch header.type {
        case "sync_begin":
            guard !stage.started else { throw WireError.malformed }
            if let country = header.country, country.utf8.count == 2 {
                stage.country = country.uppercased()
            }
            stage.started = true
            sync = stage
        case "sms_batch":
            let rows = try decoder.decode(Batch<RelaySMS>.self, from: payload).items.map {
                var row = $0
                row.reactionTargetID = nil
                return row
            }
            let limit = stage.smsCursor == nil ? 500 : 100
            guard stage.started, stage.messages.count + rows.count <= limit,
                  rows.allSatisfy(valid) else { throw WireError.malformed }
            stage.messages.append(contentsOf: rows)
            sync = stage
        case "sms_unread_batch":
            let rows = try decoder.decode(SMSUnreadBatch.self, from: payload).rows
            guard smsWorkflow, stage.started, rows.count <= 250, stage.unreadRows.count + rows.count <= 5_000,
                  rows.allSatisfy({ $0 > 0 }) else { throw WireError.malformed }
            stage.unreadRows.formUnion(rows)
            sync = stage
        case "sms_deleted_batch":
            guard !stage.smsRevoked, sharing?.texts == true else { return }
            let batch = try decoder.decode(SMSTombstones.Batch.self, from: payload)
            guard stage.started, stage.smsTombstones.add(batch.ids, rows: batch.rows ?? []) else { throw WireError.malformed }
            sync = stage
        case "calls_batch":
            guard !stage.callsRevoked else { return }
            let rows = try decoder.decode(Batch<RelayCall>.self, from: payload).items
            guard sharesCallHistory, stage.started, stage.calls.count + rows.count <= RelayCall.historyLimit,
                  rows.allSatisfy({ $0.id.hasPrefix("history:") && validID($0.id) && $0.address.utf8.count <= 256 &&
                    validDate($0.date) && $0.state == .ended && $0.simulated != true &&
                    (0...604_800).contains($0.duration ?? -1) && ["in", "out"].contains($0.direction ?? "") }) else {
                throw WireError.malformed
            }
            stage.calls.append(contentsOf: rows)
            sync = stage
        case "contacts_batch":
            let rows = try decoder.decode(Batch<RelayContact>.self, from: payload).items
            guard stage.started, stage.contacts.count + rows.count <= 5_000,
                  rows.allSatisfy({ validID($0.id) && $0.name.utf8.count <= 512 &&
                      $0.numbers.count <= 32 &&
                      ($0.photo?.utf8.count ?? 0) <= 2048 &&
                      ($0.contactKey == nil || Self.validDigest($0.contactKey)) &&
                      ($0.revision == nil || Self.validDigest($0.revision)) &&
                      $0.numbers.allSatisfy { $0.utf8.count <= 256 }
                  }) else { throw WireError.malformed }
            stage.contacts.append(contentsOf: rows)
            sync = stage
        case "sync_end":
            guard stage.started else { throw WireError.malformed }
            let end = try decoder.decode(SyncEnd.self, from: payload)
            let more = end.moreSMS == true && !stage.smsRevoked && sharing?.texts != false
            if let cursor = end.smsCursor {
                guard let previous = stage.smsCursor.flatMap(SMSPosition.init),
                      let next = SMSPosition(cursor), next >= previous else { throw WireError.malformed }
            }
            let floor = end.smsReadFloor.flatMap(SMSPosition.init)
            let ceiling = end.smsReadCeiling.flatMap(SMSPosition.init)
            if end.smsReadFloor != nil || end.smsReadCeiling != nil {
                guard smsWorkflow, let floor, let ceiling, floor <= ceiling, !more else { throw WireError.malformed }
            }
            if more, end.smsCursor == nil || end.smsCursor == stage.smsCursor || stage.messages.isEmpty {
                throw WireError.malformed
            }
            if let version = end.contactsVersion, version.utf8.count != 64 { throw WireError.malformed }
            let completingImport = end.smsCursor != nil && !more && data.smsImportComplete != true
            let deleted = !stage.smsRevoked && sharing?.texts == true
                ? stage.smsTombstones.ids.subtracting(data.keptMessageIDs ?? []) : []
            let updateSMS = !stage.smsRevoked && sharing?.texts != false &&
                (!stage.messages.isEmpty || end.smsCursor != data.smsCursor || completingImport || floor != nil || !deleted.isEmpty)
            let updateContacts = !stage.contactsRevoked && sharing?.contacts != false &&
                (stage.smsCursor == nil || end.contactsVersion != nil)
            if end.callHistoryVersion != nil && !Self.validDigest(end.callHistoryVersion) { throw WireError.malformed }
            let updateCalls = end.callHistoryVersion != nil && sharesCallHistory && !stage.callsRevoked
            guard let key = dataKey else { throw WireError.malformed }
            stage.committing = true
            sync = stage
            let snapshot = stage
            let before = data
            let revision = dataRevision
            let unsavedPages = unsavedSMSPages
            let workflow = smsWorkflow
            let importStartedAt = smsImportStartedAt
            let work = Task.detached(priority: .utility) { () throws -> (RelayData?, LocalVault.PreparedSync?, [RelaySMS], [RelaySMS], Set<String>, RelayContactIndex?) in
                var newAlerts: [RelaySMS] = []
                var removed: Set<String> = []
                if updateSMS || updateContacts || updateCalls {
                    var newData = before
                    if let country = snapshot.country, country != before.smsLocal?.senderCountry {
                        var local = newData.smsLocal ?? SMSLocal()
                        local.senderCountry = country
                        newData.smsLocal = local
                    }
                    if updateCalls {
                        newData.replaceImportedCalls(snapshot.calls)
                        newData.callHistoryVersion = end.callHistoryVersion
                    }
                    if updateSMS {
                        removed = newData.applySenderSMSDeletions(deleted, rows: Array(snapshot.smsTombstones.rows.values))
                        let known = Set(before.messages.map(\.id)).subtracting(removed)
                        let now = Date().timeIntervalSince1970 * 1_000
                        let catchingUp = before.smsImportComplete == true && (!workflow || before.smsWorkflow == true) &&
                            snapshot.smsCursor.map { $0 != "0:0" } == true
                        var page = snapshot.messages
                        for index in page.indices where page[index].direction == "in" && page[index].read == nil &&
                            !known.contains(page[index].id) && (catchingUp || page[index].date >= (importStartedAt ?? .infinity)) {
                            page[index].read = false
                        }
                        removed.formUnion(newData.mergeSMS(page, cursor: end.smsCursor, more: more))
                        if workflow && end.smsCursor != nil { newData.smsWorkflow = true }
                        if let floor, let ceiling {
                            newData.applySMSReadWindow(floor...ceiling, unreadRows: snapshot.unreadRows)
                        }
                        for sms in snapshot.messages where !known.contains(sms.id) && sms.read != true &&
                            (catchingUp || sms.date >= (importStartedAt ?? .infinity)) &&
                            ((now - 180_000)...(now + 60_000)).contains(sms.date) {
                            if let notification = newData.recordSMSAlert(sms.id) {
                                newAlerts.append(notification)
                            }
                        }
                    }
                    if updateContacts {
                        newData.replaceContacts(snapshot.contacts)
                        newData.contactsVersion = end.contactsVersion
                    }
                    if unsavedPages > 0 && !more || updateContacts ||
                       newData.callHistoryVersion != before.callHistoryVersion ||
                       newData.importedCalls != before.importedCalls ||
                       newData.deletedCallIDs != before.deletedCallIDs ||
                        newData.smsCursor != before.smsCursor || newData.messages != before.messages ||
                        newData.smsLocal != before.smsLocal ||
                       newData.smsImportComplete != before.smsImportComplete || newData.smsWorkflow != before.smsWorkflow {
                        let unread = floor == nil ? Set<String>() : Set(before.messages.filter(before.unread).map(\.id))
                        let cleared = newData.messages.filter { unread.contains($0.id) && !newData.unread($0) }
                        let historicalPage = more && before.smsImportComplete != true && !updateContacts && !updateCalls &&
                            floor == nil && deleted.isEmpty && removed.isEmpty && newAlerts.isEmpty &&
                            newData.smsLocal == before.smsLocal &&
                            !before.messages.contains { $0.id.hasPrefix("sent:") }
                        // The saved cursor stays behind any deferred pages, so a restart can fetch them again.
                        if SMSImportCheckpoint.canDefer(historicalPage: historicalPage, unsavedPages: unsavedPages) {
                            return (newData, nil, [], [], [], nil)
                        }
                        let prepared = try LocalVault.prepareSyncSave(newData, using: key)
                        let index = (updateContacts || before.smsLocal?.senderCountry != newData.smsLocal?.senderCountry)
                            ? RelayContactIndex(newData) : nil
                        return (newData, prepared, cleared, newAlerts, removed, index)
                    }
                }
                return (nil, nil, [], newAlerts, removed, nil)
            }
            Task { [weak self] in
                do {
                    let (next, prepared, cleared, newAlerts, removed, index) = try await work.value
                    defer { prepared?.discard() }
                    guard let self, self.sync?.id == snapshot.id else { return }
                    guard self.dataRevision == revision, self.dataKey == key,
                          self.sync?.smsRevoked == snapshot.smsRevoked,
                          self.sync?.contactsRevoked == snapshot.contactsRevoked,
                          self.sync?.callsRevoked == snapshot.callsRevoked else {
                        self.needsSync = true
                        self.finishSync(nil, nextPage: true)
                        return
                    }
                    if let next {
                        if let prepared {
                            self.drainPersistWrites()
                            try LocalVault.commitSyncSave(prepared)
                            self.unsavedSMSPages = 0
                        } else {
                            self.unsavedSMSPages += 1
                        }
                        self.data = next
                        if UIApplication.shared.applicationState != .active { self.flushSMSImportCheckpoint() }
                        if !cleared.isEmpty { self.removeSMSNotifications(for: cleared) }
                        if let index { self.indexContacts(index) }
                    }
                    self.removeSMSNotifications(ids: removed)
                    self.removeDeletedPasscodes(removed)
                    self.logger.info("SMS sync committed rows=\(snapshot.messages.count, privacy: .public) more=\(more, privacy: .public) alerts=\(newAlerts.count, privacy: .public)")
                    newAlerts.forEach(self.alertSMS)
                    if self.sharesContacts && (updateContacts || !more) { ContactCopies.shared.refresh(from: self.data.contacts) }
                    if more {
                        self.needsSync = true
                    } else {
                        self.smsImportStartedAt = nil
                        let now = Date()
                        self.lastSyncedAt = now
                        UserDefaults.standard.set(now, forKey: self.lastSyncPreference)
                    }
                    self.finishSync(more ? nil : "Messages and contacts are up to date.", nextPage: more)
                } catch {
                    guard let self, self.sync?.id == snapshot.id else { return }
                    self.logger.warning("SMS sync could not save local data")
                    self.finishSync("Could not save the update. Previous items were kept.")
                }
            }
        case "error":
            logger.warning("SMS sync failed on Android")
            finishSync("Android couldn’t complete sync. Check sharing on Android.")
        default:
            break
        }
        armSyncDeadline()
    }

    private static func validDigest(_ value: String?) -> Bool {
        value?.utf8.count == 64 && value?.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) } == true
    }

    private func validID(_ id: String) -> Bool {
        !id.isEmpty && id.utf8.count <= 128 && !id.hasPrefix(RelayData.keptIDPrefix)
    }

    private func validDate(_ date: Double) -> Bool {
        date >= 0 && date < 4_102_444_800_000
    }

    private func valid(_ message: RelaySMS) -> Bool {
        validID(message.id) && message.address.utf8.count <= 256 && message.body.utf8.count <= 16_384 &&
            validDate(message.date) && (message.row ?? 1) > 0 && ["in", "out"].contains(message.direction)
    }

    private func persistLiveCalls() {
        guard vaultRead, let key = dataKey else { return }
        // The journal belongs to the newest data file, so it waits for a save already being written.
        drainPersistWrites()
        do {
            try LocalVault.saveLiveCalls(data, using: key)
        } catch {
            feedback = "Couldn’t save recent activity on this iPhone."
        }
    }

    /// Schedules a save of `data`. Saves made within a short window share one write, which is encoded and
    /// encrypted off the main thread. `flushPersist()` writes a pending save at once.
    @discardableResult
    private func persist() -> Bool {
        guard vaultRead, let key = dataKey, key.count == 32 else { return false }
        unsavedSMSPages = 0
        guard pendingPersist == nil else { return true }
        let work = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated { self?.startPersistWrite() }
        }
        pendingPersist = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25, execute: work)
        return true
    }

    /// Saves `data` before returning. Use where removed data must leave the disk right away.
    @discardableResult
    private func persistNow() -> Bool {
        guard vaultRead, let key = dataKey else { return false }
        pendingPersist?.cancel()
        pendingPersist = nil
        drainPersistWrites()
        do {
            try LocalVault.saveData(data, using: key)
            unsavedSMSPages = 0
            return true
        } catch {
            feedback = "Couldn’t save recent activity on this iPhone."
            return false
        }
    }

    /// Starts any scheduled save now, for example before the app is suspended.
    func flushPersist() {
        guard pendingPersist != nil else { return }
        startPersistWrite()
    }

    private func endPersistBackgroundTask() {
        guard persistBackgroundTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(persistBackgroundTask)
        persistBackgroundTask = .invalid
    }

    /// Waits for saves already handed to the write queue, before writing the vault directly.
    private func drainPersistWrites() {
        guard persistWritesInFlight > 0 else { return }
        persistQueue.sync {}
    }

    private func startPersistWrite() {
        pendingPersist?.cancel()
        pendingPersist = nil
        guard vaultRead, let key = dataKey else { return }
        let snapshot = data
        let generation = UUID()
        LocalVault.currentGeneration = generation
        persistWritesInFlight += 1
        if persistBackgroundTask == .invalid {
            persistBackgroundTask = UIApplication.shared.beginBackgroundTask(withName: "Save recent activity") { [weak self] in
                // iOS calls this on the main thread and suspends the app when it returns.
                if Thread.isMainThread {
                    MainActor.assumeIsolated { self?.endPersistBackgroundTask() }
                } else {
                    DispatchQueue.main.sync { MainActor.assumeIsolated { self?.endPersistBackgroundTask() } }
                }
            }
        }
        persistQueue.async { [weak self] in
            var saved = true
            do {
                try LocalVault.writeSealedData(LocalVault.sealData(snapshot, using: key, generation: generation))
            } catch {
                saved = false
            }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.persistWritesInFlight -= 1
                if self.persistWritesInFlight == 0 { self.endPersistBackgroundTask() }
                guard !saved else { return }
                // The file keeps its previous generation; journal writes fall back to full saves.
                if LocalVault.currentGeneration == generation { LocalVault.currentGeneration = nil }
                self.feedback = "Couldn’t save recent activity on this iPhone."
            }
        }
    }

    private func indexContacts(_ prepared: RelayContactIndex? = nil) {
        clearContactThumbnails()
        contactIndex = prepared ?? RelayContactIndex(data)
        smsContactRevision &+= 1
        EzcallSiriShortcuts.updateAppShortcutParameters()
        publishWidgetHistory()
    }

    private func alertSMS(_ message: RelaySMS) {
        let muted = data.smsLocal?.isMuted(message.address) == true
        let blocked = data.smsLocal?.isBlocked(message.address) == true
        if muted || blocked || alerts == .denied {
            logger.info("SMS alert skipped muted=\(muted, privacy: .public) blocked=\(blocked, privacy: .public) authorization=\(self.alerts.rawValue, privacy: .public)")
            return
        }
        let body = message.body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? ezText("New message on Android") : message.body
        let codeExpiry = SMSCode.copyable(message.body, receivedAt: message.timestamp)
            .map { _ in message.timestamp.addingTimeInterval(SMSCode.copyLifetime) }
        alert(body, title: name(for: message.address), id: notificationID("message", message.id),
              messageID: message.id, codeExpiry: codeExpiry,
              canReply: canSendSMS && smsDestination(message.address) != nil,
              thread: smsNotificationThread(message.address))
    }

    /// Groups SMS notifications by conversation without putting the number itself in the identifier.
    private func smsNotificationThread(_ address: String) -> String {
        "sms-" + SHA256.hash(data: Data(smsThreadKey(address).utf8)).prefix(12).map { String(format: "%02x", $0) }.joined()
    }

    private func alert(_ body: String, title: String = "", id: String, messageID: String? = nil,
                       codeExpiry: Date? = nil, canReply: Bool = false, replyCall: String? = nil,
                       thread: String? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        if replyCall == nil && (messageID == nil || activeCall?.state != .active) {
            content.sound = (messageID == nil ? SMSAlertTone.system : SMSAlertTone.selected()).notificationSound
        }
        content.threadIdentifier = "android-relay"
        let badgeAtEnqueue = activityCounts.badge
        if let messageID {
            content.badge = NSNumber(value: badgeAtEnqueue)
            let category = codeExpiry != nil ? "relay-sms-code" : "relay-sms"
            content.categoryIdentifier = canReply ? category : category + "-read-only"
            content.userInfo["messageID"] = messageID
            if let codeExpiry {
                content.userInfo["codeExpiry"] = codeExpiry.timeIntervalSince1970
                scheduleSMSCodeNotificationExpiry(codeExpiry)
            }
            content.threadIdentifier = thread ?? "android-sms"
        }
        if let replyCall {
            content.categoryIdentifier = "relay-call-reply"
            content.userInfo["callID"] = replyCall
        }
        let request = UNNotificationRequest(identifier: id, content: content, trigger: nil)
        let logger = self.logger
        notificationQueue.async { [weak self] in
            if let codeExpiry, codeExpiry <= Date() { return }
            UNUserNotificationCenter.current().add(request) { @Sendable [weak self] error in
                if error != nil {
                    logger.warning("Could not schedule ezcall notification sms=\(messageID != nil, privacy: .public)")
                } else if messageID != nil {
                    logger.info("SMS notification accepted by iOS")
                    Task { @MainActor [weak self] in
                        // A read or another arrival may have overtaken the notification request.
                        if let self, self.activityCounts.badge != badgeAtEnqueue { self.updateNotificationBadge() }
                    }
                } else if id.hasPrefix("call-") {
                    logger.info("Call notification accepted by iOS")
                }
            }
        }
    }

    /// Registers the notification actions in the current app language. iOS keeps the titles it was given,
    /// so this runs again when the language changes.
    static func registerNotificationCategories() {
        let reply = UNTextInputNotificationAction(identifier: "relay-sms-reply", title: ezText("Reply"),
            options: [.authenticationRequired], textInputButtonTitle: ezText("Send"), textInputPlaceholder: ezText("Text Message · SMS"))
        let read = UNNotificationAction(identifier: "relay-sms-read", title: ezText("Mark as Read"), options: [.authenticationRequired])
        let copy = UNNotificationAction(identifier: "relay-sms-copy", title: ezText("Copy Code"),
            options: [.foreground, .authenticationRequired], icon: UNNotificationActionIcon(systemImageName: "doc.on.doc"))
        let decline = UNTextInputNotificationAction(identifier: "relay-call-decline-sms",
            title: ezText("Decline with SMS"), options: [.authenticationRequired],
            textInputButtonTitle: ezText("Send"), textInputPlaceholder: ezText("Text Message · SMS"))
        let placeholder = ezText("New message on Android")
        UNUserNotificationCenter.current().setNotificationCategories([
            CompanionNotifications.replyCategory,
            UNNotificationCategory(identifier: "relay-call-reply", actions: [decline], intentIdentifiers: [], options: []),
            UNNotificationCategory(identifier: "relay-sms", actions: [reply, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: placeholder, options: []),
            UNNotificationCategory(identifier: "relay-sms-code", actions: [copy, reply, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: placeholder, options: []),
            UNNotificationCategory(identifier: "relay-sms-read-only", actions: [read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: placeholder, options: []),
            UNNotificationCategory(identifier: "relay-sms-code-read-only", actions: [copy, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: placeholder, options: [])
        ])
    }

    private func notificationID(_ type: String, _ id: String) -> String {
        type + "-" + Data(SHA256.hash(data: Data(id.utf8))).base64EncodedString()
    }

    var smsNotificationDestination: MessageDestination? {
        for identifier in openedSMSNotifications {
            if let message = data.messages.first(where: {
                $0.id == identifier || notificationID("message", $0.id) == identifier
            }) {
                return MessageDestination(address: message.address, messageID: message.id)
            }
        }
        return nil
    }

    func performSMSNotification(_ action: String, identifier: String, reply: String?) {
        guard action != UNNotificationDefaultActionIdentifier else {
            enqueueSMSNotification(identifier)
            logger.info("SMS notification opened; conversation found=\(self.smsNotificationDestination != nil)")
            return
        }
        if action == "relay-sms-copy" {
            logger.info("Copy Code selected in SMS notification")
            pendingSMSCodeCopy = identifier
            finishSMSNotificationCodeCopy()
            return
        }
        guard sharing?.texts != false, let sms = data.messages.first(where: { $0.id == identifier }),
              data.smsLocal?.isBlocked(sms.address) != true else { return }
        switch action {
        case "relay-sms-read": markSMS([sms.id], read: true)
        case "relay-sms-reply":
            if let reply, !reply.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, reply.utf8.count <= 1_024,
               sendSMS(to: sms.address, body: reply, sim: sms.sim) != nil {
                markSMS([sms.id], read: true)
            } else {
                feedback = "Quick reply was not sent. Open Messages and try again when Android is connected."
            }
        default: break
        }
    }

    private func finishSMSNotificationCodeCopy() {
        guard let identifier = pendingSMSCodeCopy, UIApplication.shared.isProtectedDataAvailable, vaultRead,
              UIApplication.shared.connectedScenes.contains(where: { $0.activationState == .foregroundActive })
        else { return }
        pendingSMSCodeCopy = nil
        guard sharing?.texts != false, let sms = data.messages.first(where: {
            $0.direction == "in" && ($0.id == identifier || notificationID("message", $0.id) == identifier)
        }), data.smsLocal?.isBlocked(sms.address) != true,
              copySMSCode(in: sms.body, receivedAt: sms.timestamp, messageID: sms.id) else {
            logger.info("SMS notification code is no longer available")
            notice = ezText("This code is no longer available.")
            return
        }
        enqueueSMSNotification(sms.id)
        logger.info("Copied code from SMS notification")
    }

    @discardableResult
    func copySMSCode(in body: String, receivedAt: Date, messageID: String) -> Bool {
        guard let code = SMSCode.copyable(body, receivedAt: receivedAt) else { return false }
        copySensitiveSMSText(code, expiresAt: receivedAt.addingTimeInterval(SMSCode.copyLifetime))
        copiedSMSCodeTimer?.invalidate()
        copiedSMSCodeMessageID = messageID
        copiedSMSCodeTimer = after(3) { $0.copiedSMSCodeMessageID = nil }
        UIAccessibility.post(notification: .announcement, argument: ezText("Code Copied"))
        return true
    }

    func copySensitiveSMSText(_ text: String, expiresAt: Date = .distantFuture) {
        UIPasteboard.general.setItems([[UTType.plainText.identifier: text]],
            options: [.localOnly: true, .expirationDate: min(expiresAt, Date().addingTimeInterval(120))])
    }

    private func scheduleSMSCodeNotificationExpiry(_ expiry: Date) {
        if let timer = smsCodeNotificationTimer, timer.fireDate <= expiry { return }
        smsCodeNotificationTimer?.invalidate()
        smsCodeNotificationTimer = after(max(0, expiry.timeIntervalSinceNow)) { relay in
            relay.smsCodeNotificationTimer = nil
            Task { await relay.removeExpiredSMSCodeNotifications() }
        }
    }

    private func removeExpiredSMSCodeNotifications() async {
        let center = UNUserNotificationCenter.current()
        let notifications = await center.deliveredNotifications()
        let now = Date()
        var expired: [String] = []
        for notification in notifications where notification.request.content.categoryIdentifier.hasPrefix("relay-sms-code") {
            let info = notification.request.content.userInfo
            let expiry: Date
            if let deadline = info["codeExpiry"] as? Double {
                expiry = Date(timeIntervalSince1970: deadline)
            } else {
                let id = info["messageID"] as? String
                let received = data.messages.first(where: { $0.id == id })?.timestamp ?? notification.date
                expiry = received.addingTimeInterval(SMSCode.copyLifetime)
            }
            if expiry <= now { expired.append(notification.request.identifier) }
            else { scheduleSMSCodeNotificationExpiry(expiry) }
        }
        removeNotifications(expired, deliveredOnly: true)
    }

    func enqueueSMSNotification(_ identifier: String) {
        guard !identifier.isEmpty, identifier.utf8.count <= 128, sharing?.texts != false,
              !openedSMSNotifications.contains(identifier) else { return }
        openedSMSNotifications = Array((openedSMSNotifications + [identifier]).suffix(32))
    }

    func consumeSMSNotification(_ id: String) {
        let requestID = notificationID("message", id)
        openedSMSNotifications.removeAll { $0 == id || $0 == requestID }
    }

    private func removeSMSNotifications(for messages: [RelaySMS]) {
        removeSMSNotifications(ids: Set(messages.map(\.id)))
    }

    private func removeSMSNotifications(ids messageIDs: Set<String>) {
        guard !messageIDs.isEmpty else { return }
        let requestIDs = messageIDs.map { notificationID("message", $0) }
        let identifiers = messageIDs.union(requestIDs)
        openedSMSNotifications.removeAll { identifiers.contains($0) }
        removeNotifications(requestIDs)
    }

    private func removeDeletedPasscodes(_ ids: Set<String>) {
        if #available(iOS 18, *) {
            do { try RelayPasscodeStore.remove(ids: ids) }
            catch { logger.warning("Could not remove deleted SMS codes from the AutoFill cache") }
        }
    }

    private func revokeSMSSharing() {
        sync?.smsRevoked = true
        smsImportStartedAt = nil
        removeSMSNotifications(for: data.messages)
        openedSMSNotifications.removeAll()
        data.clearSMS()
        refreshPasscodes()
        persistNow()
    }

    func refreshRecordings() {
        guard status == .connected, handshake == .authenticated, link != nil else {
            recordingsError = ezText("Connect to the Sending phone to load its recordings.")
            recordingsLoading = false
            return
        }
        guard recordingSupported else {
            recordingsError = ezText("Update ezcall on the Sending phone to see its call recordings.")
            recordingsLoading = false
            return
        }
        guard recordingsRequestID == nil, !recordingsLoading else { return }
        let id = UUID().uuidString.lowercased()
        recordingsRequestID = id
        recordingsLoading = true
        recordingsError = nil
        recordingsDeadline?.invalidate()
        recordingsDeadline = nil
        if !send(["type": "recordings", "id": id]) {
            recordingsRequestID = nil
            recordingsLoading = false
            recordingsError = ezText("Could not load recordings. Try again.")
            return
        }
        recordingsDeadline = after(20) { relay in
            guard relay.recordingsRequestID == id else { return }
            relay.recordingsRequestID = nil
            relay.recordingsDeadline = nil
            relay.recordingsLoading = false
            relay.recordingsError = ezText("Could not load recordings. Try again.")
        }
    }

    func downloadRecording(_ meta: RecordingMeta) {
        guard recordingDownloadID == nil, pendingRecordingDownload == nil else { return }
        guard status == .connected, handshake == .authenticated, link != nil else {
            recordingDownloadError = ezText("Connect to the Sending phone to load its recordings.")
            recordingDownloadErrorID = meta.id
            return
        }
        guard recordingSupported else {
            recordingDownloadError = ezText("Update ezcall on the Sending phone to see its call recordings.")
            recordingDownloadErrorID = meta.id
            return
        }
        guard RecordingMeta.validID(meta.id) else { return }
        let requestID = UUID().uuidString.lowercased()
        pendingRecordingDownload = (requestID, meta)
        recordingDownloadID = meta.id
        recordingDownloadProgress = 0
        recordingDownloadError = nil
        recordingDownloadErrorID = nil
        recordingDownloadDeadline?.invalidate()
        recordingDownloadDeadline = nil
        if !send(["type": "recording_fetch", "id": requestID, "recording": meta.id]) {
            failRecordingDownload(requestID: requestID,
                                  message: ezText("Transfer failed. Keep both phones on the same Wi-Fi and try again."))
            return
        }
        recordingDownloadDeadline = after(50) { relay in
            guard relay.pendingRecordingDownload?.requestID == requestID else { return }
            relay.failRecordingDownload(requestID: requestID,
                                        message: ezText("Transfer failed. Keep both phones on the same Wi-Fi and try again."))
        }
    }

    private func resetRecordingRequests(reason: RecordingInterruption = .silent) {
        let activeDownloadID = pendingRecordingDownload?.meta.id ?? recordingDownloadID
        let outcome = RecordingRequestReset.outcome(
            activeRefresh: recordingsRequestID != nil || recordingsLoading,
            activeDownloadID: activeDownloadID,
            reason: reason
        )
        recordingClient?.cancel()
        recordingClient = nil
        if let active = recordingImport {
            RecordingStore.shared.abortImport(active)
            recordingImport = nil
        }
        recordingsDeadline?.invalidate()
        recordingsDeadline = nil
        recordingDownloadDeadline?.invalidate()
        recordingDownloadDeadline = nil
        recordingsRequestID = nil
        pendingRecordingDownload = nil
        recordingDownloadID = nil
        recordingDownloadProgress = nil
        recordingsLoading = false
        if outcome.reportRefreshError {
            recordingsError = ezText("Could not load recordings. Try again.")
        }
        if outcome.reportDownloadError {
            recordingDownloadError = reason == .background
                ? ezText("Download stopped because EasyCall left the foreground. Keep the app open and try again.")
                : ezText("Transfer failed. Keep both phones on the same Wi-Fi and try again.")
            recordingDownloadErrorID = outcome.failedDownloadID
        }
    }

    private func failRecordingDownload(requestID: String? = nil, message: String) {
        if let requestID, pendingRecordingDownload?.requestID != requestID { return }
        let failedID = pendingRecordingDownload?.meta.id ?? recordingDownloadID
        recordingDownloadDeadline?.invalidate()
        recordingDownloadDeadline = nil
        recordingClient?.cancel()
        recordingClient = nil
        if let active = recordingImport {
            RecordingStore.shared.abortImport(active)
            recordingImport = nil
        }
        pendingRecordingDownload = nil
        recordingDownloadID = nil
        recordingDownloadProgress = nil
        recordingDownloadError = message
        recordingDownloadErrorID = failedID
    }

    private func senderRecordingNotice(_ raw: String?, fallback: String) -> String {
        let trimmed = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let cleaned = String(trimmed.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) })
        let bounded = RecordingMeta.truncate(cleaned, 250)
        return bounded.isEmpty ? ezText(fallback) : bounded
    }

    private func handleRecordingMessage(_ header: Header, payload: Data) {
        let object: [String: Any]?
        if let json = try? JSONSerialization.jsonObject(with: payload) {
            object = json as? [String: Any]
        } else {
            object = nil
        }
        switch header.type {
        case "recordings_batch":
            guard let id = header.id, id == recordingsRequestID else { return }
            recordingsDeadline?.invalidate()
            recordingsDeadline = nil
            recordingsRequestID = nil
            recordingsLoading = false
            guard let object, let rawItems = object["items"] as? [Any], rawItems.count <= 100 else {
                recordingsError = ezText("Could not load recordings. Try again.")
                return
            }
            var parsed: [RecordingMeta] = []
            parsed.reserveCapacity(rawItems.count)
            for raw in rawItems {
                guard let item = raw as? [String: Any], let meta = RecordingMeta.fromWire(item) else { continue }
                parsed.append(meta)
            }
            recordings = parsed
            recordingsError = nil
            recordingDownloadError = nil
            recordingDownloadErrorID = nil
        case "recording_error":
            guard let id = header.id else { return }
            if id == recordingsRequestID {
                recordingsDeadline?.invalidate()
                recordingsDeadline = nil
                recordingsRequestID = nil
                recordingsLoading = false
                recordingsError = senderRecordingNotice(object?["message"] as? String,
                                                       fallback: "Could not load recordings. Try again.")
                return
            }
            guard id == pendingRecordingDownload?.requestID else { return }
            failRecordingDownload(requestID: id,
                                  message: senderRecordingNotice(object?["message"] as? String,
                                                                 fallback: "Transfer failed. Keep both phones on the same Wi-Fi and try again."))
        case "recording_lan":
            guard let id = header.id, let pending = pendingRecordingDownload, id == pending.requestID else {
                return
            }
            let meta = pending.meta
            let transferFailure = ezText("Transfer failed. Keep both phones on the same Wi-Fi and try again.")
            guard let object, let offer = RecordingLanOffer.parse(object), offer.recordingId == meta.id else {
                failRecordingDownload(requestID: id, message: transferFailure)
                return
            }
            guard recordingImport == nil else {
                failRecordingDownload(requestID: id, message: transferFailure)
                return
            }
            let store = RecordingStore.shared
            Task { @MainActor [weak self] in
                let imported: RecordingStore.Import
                do {
                    imported = try await store.beginImport(meta)
                } catch {
                    self?.failRecordingDownload(requestID: id, message: transferFailure)
                    return
                }
                guard let self, self.pendingRecordingDownload?.requestID == id,
                      self.recordingImport == nil else {
                    store.abortImport(imported)
                    return
                }
                self.recordingImport = imported
                self.recordingDownloadDeadline?.invalidate()
                self.recordingDownloadDeadline = nil
                let client = RecordingLanClient(
                    offer: offer,
                    onChunk: { chunk in
                        try store.appendImport(imported, plaintext: chunk)
                    },
                    onProgress: { [weak self] received in
                        let progress = min(1, Double(received) / Double(offer.bytes))
                        Task { @MainActor [weak self] in
                            guard let self, self.pendingRecordingDownload?.requestID == id else { return }
                            self.recordingDownloadProgress = progress
                        }
                    },
                    onFinished: { [weak self] ok in
                        var finished = false
                        if ok {
                            do {
                                _ = try store.finishImport(imported)
                                finished = true
                            } catch {
                                store.abortImport(imported)
                            }
                        } else {
                            store.abortImport(imported)
                        }
                        Task { @MainActor [weak self] in
                            guard let self, self.pendingRecordingDownload?.requestID == id,
                                  self.recordingImport === imported else { return }
                            self.recordingImport = nil
                            self.recordingClient = nil
                            self.recordingDownloadDeadline?.invalidate()
                            self.recordingDownloadDeadline = nil
                            self.pendingRecordingDownload = nil
                            self.recordingDownloadID = nil
                            self.recordingDownloadProgress = nil
                            self.recordingDownloadError = finished ? nil : transferFailure
                            self.recordingDownloadErrorID = finished ? nil : meta.id
                        }
                    }
                )
                self.recordingClient = client
                client.start()
            }
        default:
            break
        }
    }

    private func after(_ delay: TimeInterval, _ run: @escaping @MainActor (RelayController) -> Void) -> Timer {
        let timer = Timer(timeInterval: delay, repeats: false) { [weak self] _ in
            MainActor.assumeIsolated {
                if let self { run(self) }
            }
        }
        // Common modes keep call, sync and pairing deadlines running while a list is scrolling.
        RunLoop.main.add(timer, forMode: .common)
        return timer
    }

    private func armSyncDeadline() {
        syncDeadline?.invalidate()
        syncDeadline = nil
        // Android holds bulk sync frames while the call has priority.
        guard syncing, !callTrafficHasPriority else { return }
        syncDeadline = after(smsLANProgress == nil ? 25 : 5) { relay in
            if relay.requestedSmsLAN {
                relay.retrySyncOverBluetooth()
                return
            }
            relay.logger.warning("SMS and contacts sync timed out")
            relay.finishSync("Android didn’t finish sync. Previous items were kept.")
        }
    }

    private func resumeSyncAfterCall() {
        guard !callTrafficHasPriority else { return }
        SenderTunnel.shared.recover()
        armSyncDeadline()
        flushSMSRead()
        if needsSync, UIApplication.shared.applicationState == .active { checkForUpdates() }
    }

    private func finishSync(_ result: String?, nextPage: Bool = false) {
        clearLANSync()
        syncDeadline?.invalidate()
        syncDeadline = nil
        sync = nil
        syncing = false
        syncResult = result
        if !nextPage { flushSMSImportCheckpoint() }
        flushSMSRead()
        if nextPage {
            _ = after(0.1) { relay in
                if relay.needsSync, UIApplication.shared.applicationState == .active ||
                    (relay.refreshingInBackground && !relay.importingSMS) { relay.checkForUpdates() }
            }
        } else if needsSync, UIApplication.shared.applicationState == .active || (refreshingInBackground && !importingSMS) {
            checkForUpdates()
        }
    }

}

extension RelayController: @preconcurrency PKPushRegistryDelegate {
    func pushRegistry(_ registry: PKPushRegistry, didUpdate credentials: PKPushCredentials, for type: PKPushType) {
        guard type == .voIP else { return }
        let token = credentials.token.map { String(format: "%02x", $0) }.joined()
        voipToken = token
        LocalVault.saveLastVoIPToken(token)
        syncPushRoutes()
    }

    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        guard type == .voIP, let token = voipToken ?? LocalVault.lastVoIPToken() else { return }
        voipToken = nil
        LocalVault.saveLastVoIPToken(nil)
        syncPushRoutes(revoking: token)
    }

    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingPushWith payload: PKPushPayload,
                      for type: PKPushType, completion: @escaping () -> Void) {
        let verified = type == .voIP ? validatedPushCall(payload.dictionaryPayload) : nil
        handleVoIPPush(verified, mustReport: true, completion: completion)
    }

#if compiler(>=6.3)
    @available(iOS 26.4, *)
    func pushRegistry(_ registry: PKPushRegistry, didReceiveIncomingVoIPPushWith payload: PKPushPayload,
                      metadata: PKVoIPPushMetadata, withCompletionHandler completion: @escaping @Sendable () -> Void) {
        handleVoIPPush(validatedPushCall(payload.dictionaryPayload), mustReport: metadata.mustReport, completion: completion)
    }
#endif

    private func probeWokenLink(_ id: UUID) {
        if let route = modemLink, handshake == .authenticated, supportsWakeProbe {
            wakeProbe = id
            send(type: "call_wake", id: id.uuidString.lowercased())
            _ = after(2.5) { [weak route] relay in
                guard let route, relay.modemLink === route, relay.wakeProbe == id,
                      relay.pushRings.contains(id) || relay.pendingPushDecline?.id == id else { return }
                relay.lostModem()
                relay.resumeModem()
            }
            return
        }
        guard supportsWakeProbe, let route = activeInternetLink else { return }
        wakeProbe = id
        send(type: "call_wake", id: id.uuidString.lowercased())
        _ = after(2.5) { [weak route] relay in
            guard let route, relay.internet === route, relay.wakeProbe == id else { return }
            relay.wakeProbe = nil
            guard WakeDecision.retryUnansweredProbe(ringing: relay.pushRings.contains(id),
                declining: relay.pendingPushDecline?.id == id,
                busy: relay.activeCall != nil || !relay.managedCalls.isEmpty || relay.callAudioActive ||
                    relay.callReconnecting || relay.outgoingDial != nil) else { return }
            relay.lostInternet()
            relay.scheduleInternet(urgent: true)
        }
    }

    private func handleVoIPPush(_ verified: UUID?, mustReport: Bool, completion: @escaping () -> Void) {
        // A live call is already presented; reporting its UUID again changes nothing.
        let live = verified.map { calls.has($0) || pushRings.contains($0) } ?? false
        // A repeated or late push for a call that already finished must not ring again.
        let finished = verified.map { id in
            !live && (handledPushCalls.contains(id) || silencedRings.contains(id) ||
                data.calls.contains { $0.id == id.uuidString.lowercased() && $0.state == .ended })
        } ?? false
        switch WakeDecision.decide(verified: verified != nil, live: live, finished: finished, mustReport: mustReport) {
        case .ignore:
            completion()
            return
        case .end:
            logger.notice("PushKit wake-up ended without ringing verified=\(verified != nil, privacy: .public)")
            // Never end the UUID of an existing call.
            calls.reportEndedPush(UUID(), reason: verified == nil ? .failed : .remoteEnded, completion: completion)
            return
        case .present: break
        }
        guard let id = verified else { return }
        calls.reportPush(id, completion: completion)
        if !handledPushCalls.contains(id) { handledPushCalls.append(id) }
        if handledPushCalls.count > 32 { handledPushCalls.removeFirst(handledPushCalls.count - 32) }
        if !live, managedCalls[id] == nil, activeCall?.id != id.uuidString.lowercased(), pushRings.insert(id).inserted {
            probeWokenLink(id)
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(18))
                guard let self, self.pushRings.remove(id) != nil else { return }
                if self.queuedAnswer == id { self.queuedAnswer = nil }
                self.calls.ended(id, reason: .failed)
                self.resumeSyncAfterCall()
            }
        }
        logger.notice("Authenticated PushKit call wake-up received")
        scheduleInternet(urgent: true)
        armSyncDeadline()
        if manager == nil { prepareBluetooth() }
        else { tryConnect() }
    }
}

extension RelayController: @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard !usesModem else { return }
        defer { publishRelayStatus() }
        guard shouldConnect else {
            if central.state == .poweredOn { central.stopScan() }
            if connectionPaused && isPaired { status = .paused }
            return
        }
        // Core Bluetooth reports radio state even while WebRTC owns the authenticated session.
        if internetConnected {
            restoredPeripheral = nil
            return
        }
        if internetOnly, peripheral == nil {
            if central.state == .poweredOn {
                central.stopScan()
                if let restoredPeripheral { central.cancelPeripheralConnection(restoredPeripheral) }
            }
            restoredPeripheral = nil
            status = .searching
            scheduleInternet()
            return
        }
        switch central.state {
        case .poweredOn:
            let restored = restoredPeripheral
            restoredPeripheral = nil
            if let restored, peripheral == nil {
                switch restored.state {
                case .connected:
                    // The live GATT link still belongs to the old process's encryption session.
                    peripheral = restored
                    status = .connecting
                    cancelConnection(restored)
                case .connecting:
                    connect(restored)
                default:
                    tryConnect()
                }
            } else {
                tryConnect()
            }
        case .poweredOff, .unauthorized, .unsupported, .unknown, .resetting:
            if peripheral != nil || handshake != .idle || !isPaired {
                stopBluetooth(allowCallRecovery: central.state != .unauthorized && central.state != .unsupported)
            }
            if isPaired && !isPairing {
                status = .searching
                scheduleInternet(urgent: true)
                return
            }
            switch central.state {
            case .poweredOff: status = .bluetoothOff
            case .unauthorized: status = .denied
            case .unsupported: status = .unsupported
            default: status = .waiting
            }
            if status == .bluetoothOff { recordConnectionTest(.prerequisites, issue: .bluetoothOff) }
            if status == .denied { recordConnectionTest(.prerequisites, issue: .permissionDenied) }
            if status == .unsupported { recordConnectionTest(.prerequisites, issue: .gattFailed) }
        @unknown default:
            stopBluetooth()
            status = .unavailable
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        let restored = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
        for candidate in restored {
            if shouldConnect && !internetOnly && candidate.identifier == pairing?.peripheralID {
                restoredPeripheral = candidate
                logger.info("Restored Bluetooth state for linked Android")
            } else {
                central.cancelPeripheralConnection(candidate)
            }
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover candidate: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard shouldConnect,
              rejected[candidate.identifier, default: .distantPast] <= Date(),
              candidate.state == .disconnected || candidate.state == .connected else { return }
        if let pending = peripheral {
            guard !cancellingConnection, status == .connecting, handshakeDeadline == nil,
                  pending.state == .connecting || pending.state == .disconnecting,
                  pending.identifier != candidate.identifier else { return }
            peripheral = nil
            central.cancelPeripheralConnection(pending)
        }
        connect(candidate)
    }

    func centralManager(_ central: CBCentralManager, didConnect candidate: CBPeripheral) {
        guard candidate === peripheral, shouldConnect, !internetOnly else {
            central.cancelPeripheralConnection(candidate)
            return
        }
        if !cancellingConnection, status == .connecting {
            beginDiscovery(candidate)
        }
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect candidate: CBPeripheral, error: Error?) {
        guard candidate === peripheral else { return }
        if cancellingConnection {
            finishCancellation()
            return
        }
        guard !discoveringRelay, candidate.state != .connected else { return }
        recordConnectionTest(.gatt, issue: .gattFailed, error: error)
        if isPaired { deferFailedPeer(candidate, verificationFailed: false) }
        peripheral = nil
        clearSession()
        central.stopScan()
        retry()
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral candidate: CBPeripheral, error: Error?) {
        handleDisconnect(candidate, using: central, isReconnecting: false, error: error)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral candidate: CBPeripheral,
                        timestamp: CFAbsoluteTime, isReconnecting: Bool, error: Error?) {
        handleDisconnect(candidate, using: central, isReconnecting: isReconnecting, error: error)
    }

    private func handleDisconnect(_ candidate: CBPeripheral, using central: CBCentralManager, isReconnecting: Bool,
                                  error: Error?) {
        guard candidate === peripheral else {
            if candidate.identifier == pairing?.peripheralID && !internetConnected { tryConnect() }
            return
        }
        if cancellingConnection {
            finishCancellation()
            return
        }
        guard isReconnecting || candidate.state != .connected else { return }
        recordDiagnostic(.disconnected, error: error, isReconnecting: isReconnecting)
        if testing { recordConnectionTest(connectionTestStage, issue: .linkLost, error: error) }
        clearSession()
        if isReconnecting && internetOnly { central.cancelPeripheralConnection(candidate) }
        if isReconnecting && !internetOnly && shouldConnect && candidate.state != .disconnected {
            status = .connecting
            if candidate.state == .connected {
                beginDiscovery(candidate)
            } else {
                // Core Bluetooth keeps its reconnect pending even while the app is suspended.
                scanForRelay(using: central)
            }
            return
        }
        peripheral = nil
        // Keep a Bluetooth request pending before iOS can suspend the app again.
        tryConnect()
    }

    func peripheral(_ candidate: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard candidate === peripheral, invalidatedServices.contains(where: { $0.uuid == service }) else { return }
        dropPeer("Android’s Bluetooth service restarted. Reconnecting…")
    }

    func peripheral(_ candidate: CBPeripheral, didDiscoverServices error: Error?) {
        guard candidate === peripheral, !cancellingConnection, candidate.state == .connected,
              status == .connecting, discoveringRelay, discoveredRelayService == nil else { return }
        guard error == nil, let match = candidate.services?.first(where: { $0.uuid == service }) else {
            recordConnectionTest(.services, issue: .servicesFailed, error: error)
            if retryDiscovery(candidate) { return }
            dropPeer("Android’s Bluetooth service wasn’t available.")
            return
        }
        discoveredRelayService = match
        discoveryRetries = 0
        candidate.discoverCharacteristics([rx, tx, audioRx, audioTx, receiverKeys], for: match)
    }

    func peripheral(_ candidate: CBPeripheral, didDiscoverCharacteristicsFor found: CBService, error: Error?) {
        guard candidate === peripheral, found === discoveredRelayService,
              status == .connecting, controlOutput == nil else { return }
        guard error == nil,
              let input = found.characteristics?.first(where: { $0.uuid == rx && $0.properties.contains(.write) }),
              let output = found.characteristics?.first(where: { $0.uuid == tx && $0.properties.contains(.indicate) })
        else {
            recordConnectionTest(.services, issue: .servicesFailed, error: error)
            if retryDiscovery(candidate, service: found) { return }
            dropPeer("Android’s Bluetooth service didn’t match ezcall.")
            return
        }
        writeChannel = input
        usesReceiverKeys = found.characteristics?.contains(where: { $0.uuid == receiverKeys }) == true
        controlOutput = output
        audioOutput = found.characteristics?.first { $0.uuid == audioTx && $0.properties.contains(.notify) }
        // The Sender can offer audio as soon as it accepts the downlink CCCD, before our callback.
        audioChannel = found.characteristics?.first { $0.uuid == audioRx && $0.properties.contains(.writeWithoutResponse) }
        subscribe(to: output, on: candidate)
    }

    private func subscribe(to characteristic: CBCharacteristic, on candidate: CBPeripheral) {
        // Core Bluetooth can cache a subscription across an Android GATT server restart.
        if characteristic.isNotifying { resettingSubscriptions.insert(characteristic.uuid) }
        candidate.setNotifyValue(!characteristic.isNotifying, for: characteristic)
    }

    func peripheral(_ candidate: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic,
                    error: Error?) {
        guard candidate === peripheral, characteristic === controlOutput || characteristic === audioOutput else { return }
        if resettingSubscriptions.remove(characteristic.uuid) != nil, error == nil, !characteristic.isNotifying {
            candidate.setNotifyValue(true, for: characteristic)
            return
        }
        if characteristic === audioOutput {
            if (error != nil || !characteristic.isNotifying) && !audioSubscriptionFailed {
                audioSubscriptionFailed = true
                if handshake == .authenticated { subscribe(to: characteristic, on: candidate) }
            }
            return
        }
        guard error == nil, characteristic.isNotifying else {
            recordConnectionTest(.services, issue: .servicesFailed, error: error)
            dropPeer("Couldn’t subscribe to Android’s Bluetooth stream.")
            return
        }
        guard !controlSubscribed else { return }
        logger.info("GATT indication subscription enabled")
        controlSubscribed = true
        startHandshake()
        // Media is optional. Start the control handshake before asking for its subscription.
        if let audioOutput { subscribe(to: audioOutput, on: candidate) }
    }

    func peripheral(_ candidate: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard candidate === peripheral else { return }
        if characteristic === audioOutput {
            if error == nil, let value = characteristic.value, callMedia == nil || callMedia == .gatt {
                receiveCallAudio(value, over: .gatt)
            }
            return
        }
        guard characteristic === controlOutput, handshake != .idle else { return }
        guard error == nil, let value = characteristic.value else {
            recordConnectionTest(connectionTestStage, issue: .linkLost, error: error)
            dropPeer("The Bluetooth stream was interrupted.")
            return
        }
        do {
            for frame in try reader.read(value) {
                try receive(frame)
                if handshake == .idle { break }
            }
        } catch {
            if handshake != .authenticated { recordConnectionTest(.authentication, issue: .authFailed) }
            dropPeer("Couldn’t verify the secure link. Check the code on Android.", rejectDuringPairing: true)
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse candidate: CBPeripheral) {
        guard candidate === peripheral else { return }
        audioReport?.bluetoothWritable()
        flushAudioWrite()
    }

    func peripheral(_ candidate: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard candidate === peripheral, handshake == .authenticated, let offer = cocOffer,
              channel == nil || channel?.psm == offer.psm else {
            channel?.inputStream?.close()
            channel?.outputStream?.close()
            return
        }
        cocOffer = nil
        guard error == nil, let channel, offer.expires > .now else {
            channel?.inputStream?.close()
            channel?.outputStream?.close()
            return
        }
        coc = RelayCoC(channel: channel, token: offer.token, didBind: { [weak self] in
            guard let self else { return }
            if !self.send(["type": "audio_coc_v2_ready", "id": offer.id, "gatt_switch": "1"]) {
                self.coc?.close()
                self.coc = nil
            }
        }, onPacket: { [weak self] packet in
            guard let self, self.callMedia == .coc else { return }
            self.receiveCallAudio(packet, over: .l2cap)
        }, onWritable: { [weak self] in
            self?.flushAudioWrite()
        }, onClosed: { [weak self, offerID = offer.id, live = offer.live] reason in
            guard let self else { return }
            if self.callMedia == .coc, self.audioCallID != nil { self.audioReport?.beginRecovery() }
            self.coc = nil
            if live && self.handshake == .authenticated {
                _ = self.send(["type": "audio_coc_closed", "id": offerID, "reason": reason])
            }
        })
    }

    func peripheral(_ candidate: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard candidate === peripheral, characteristic === writeChannel, writing else { return }
        if let piece = writes.first, let id = piece.pongID {
            pongDelivery[id]?["callback"] = true
            pongDelivery[id]?["callback_status"] = error == nil ? 0 : bluetoothErrorCode(error)
            pongDelivery[id]?["complete"] = piece.final && error == nil
            if piece.final || error != nil { retainConnectionTestReport() }
        }
        guard error == nil else {
            dropPeer("A Bluetooth write failed.")
            return
        }
        writing = false
        writes.removeFirst()
        if acknowledgingUnpair && writes.isEmpty {
            stopBluetooth()
            return
        }
        nextWrite()
    }
}

