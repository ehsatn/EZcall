import AccessorySetupKit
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
import UIKit
import UserNotifications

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
    private let onClosed: () -> Void
    private let expectedProof: Data
    private var receivedProof = Data()
    private var incoming = CoCAudioFrames()
    private var pending: Data?
    private var offset = 0
    private var deadline: Task<Void, Never>?
    private var closed = false
    private(set) var bound = false
    var writable: Bool { bound && !closed && pending == nil && output.hasSpaceAvailable }

    init?(channel: CBL2CAPChannel, token: Data, didBind: @escaping () -> Void, onPacket: @escaping (Data) -> Void,
          onWritable: @escaping () -> Void, onClosed: @escaping () -> Void) {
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
        armDeadline(.seconds(8))
    }

    private func armDeadline(_ delay: Duration) {
        deadline?.cancel()
        deadline = Task { [weak self] in
            do { try await Task.sleep(for: delay) } catch { return }
            self?.fail()
        }
    }

    private func cancelDeadline() {
        deadline?.cancel()
        deadline = nil
    }

    func waitForWritable() {
        guard bound, !closed, pending == nil, !output.hasSpaceAvailable, deadline == nil else { return }
        armDeadline(.milliseconds(500))
    }

    func stopWaitingForWritable() {
        if bound && pending == nil { cancelDeadline() }
    }

    func discardUnwrittenAudio() {
        // A partially written frame must finish to preserve the framing of the byte stream.
        guard bound, offset == 0 else { return }
        pending = nil
        stopWaitingForWritable()
    }

    func send(_ packet: Data) -> Bool {
        guard writable, let frame = CoCAudioFrames.encode(packet) else { return false }
        pending = frame
        armDeadline(.milliseconds(500))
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

    private func fail() {
        guard !closed else { return }
        close()
        onClosed()
    }

    private func writePending() {
        guard let pending, output.hasSpaceAvailable else { return }
        let count = pending.withUnsafeBytes { bytes in
            output.write(bytes.bindMemory(to: UInt8.self).baseAddress!.advanced(by: offset), maxLength: pending.count - offset)
        }
        if count < 0 { fail(); return }
        offset += count
        if offset == pending.count {
            self.pending = nil
            offset = 0
            if bound { cancelDeadline() }
        }
    }

    private func readAvailable() {
        var buffer = [UInt8](repeating: 0, count: 1_024)
        while !closed && input.hasBytesAvailable {
            let count = input.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { fail(); return }
            var start = 0
            if !bound {
                start = min(count, expectedProof.count - receivedProof.count)
                receivedProof.append(contentsOf: buffer.prefix(start))
                guard receivedProof.count == expectedProof.count else { continue }
                let difference = zip(receivedProof, expectedProof).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) }
                guard difference == 0 else { fail(); return }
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
                fail()
            }
        }
    }

    func stream(_ stream: Stream, handle event: Stream.Event) {
        guard !closed else { return }
        if event.contains(.errorOccurred) || event.contains(.endEncountered) {
            fail()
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
        var cellularSignals: [Int?]? {
            if let tools = phone_tools, tools.radio_allowed, let lines = tools.lines, !lines.isEmpty {
                return lines.map(\.signal)
            }
            return cellular_signal.map { [$0] }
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
        let control: Bool
        let dial: Bool
        let end_call: Bool?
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
        let active_call_id: String?
        let texts: Bool?
        let contacts: Bool?
        let call_history: Bool?
        let contact_write: Bool?
        let send_sms: Bool?
        let incremental_sync: Bool?
        let sms_lan_v1: Bool?
        let sms_workflow: Int?
        let sms_read_write: Bool?
        let sms_delete: Bool?
        let sms_schedule: Bool?
        let call_decline_sms: Bool?
        let sms_status: Bool?
        let sms_message_id: Bool?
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
        let test_echo_sequence: UInt32?
        let audio_media: String?
        let audio_calibration: Bool?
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

    private struct SMSResult: Decodable {
        let id: String
        let sent: Bool
        let message: String?
        let message_id: String?
    }

    private struct Header: Decodable {
        let type: String
        let id: String?
        let diagnostic: String?
    }

    private struct Batch<Row: Decodable>: Decodable {
        let items: [Row]
    }

    private struct StagedSync: Sendable {
        let id: String
        let smsCursor: String?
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
            let messagesChanged = oldValue.messages != data.messages
            let blockedChanged = oldValue.smsLocal?.blocked != data.smsLocal?.blocked
            if messagesChanged || blockedChanged || oldValue.smsLocal?.pinned != data.smsLocal?.pinned ||
                oldValue.smsLocal?.muted != data.smsLocal?.muted ||
                oldValue.smsLocal?.overrides != data.smsLocal?.overrides {
                if blockedChanged || data.messages.count < oldValue.messages.count { smsInbox = nil }
                refreshSMSInbox()
            }
            widgetActivity = WidgetConnection.ActivityCounts(
                unreadMessages: data.unreadIncomingMessageCount,
                newCalls: data.newIncomingCalls.count
            )
            if messagesChanged || oldValue.smsLocal?.overrides != data.smsLocal?.overrides ||
                oldValue.calls != data.calls || oldValue.importedCalls != data.importedCalls ||
                oldValue.keptCalls != data.keptCalls || oldValue.callsViewedAt != data.callsViewedAt {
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
        let names = namedContacts
        let unknown = ezText("Unknown")
        let worker = Task.detached(priority: .userInitiated) {
            inbox.matching(query) { address in
                address.isEmpty ? unknown : names[DialLink.addressKey(address)] ?? address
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
    @Published private(set) var callAudioActive = false
    @Published private(set) var testAudioEvidence = TestAudioEvidence()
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
    @Published private(set) var contactWritePending = false
    @Published private(set) var sharesContacts = false
    private var contactWrite: (id: String, result: (ContactWriteStatus) -> Void)?
    private var contactWriteDeadline: Timer?
    @Published private(set) var sendingSMS = false
    @Published private(set) var smsStatus: (id: String, sent: Bool, message: String)?
    /// A pending or unconfirmed SMS that is not yet in the local history.
    @Published private(set) var outgoingSMS: OutgoingSMS?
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
    @Published private(set) var awaitingAccessorySetup = false
    @Published private(set) var accessorySessionReady = false
    @Published private(set) var choosingBluetoothAccessory = false
    private var accessorySession: AnyObject?
    private var accessorySessionID: UUID?
    private var accessoryPickerRequest: UUID?
    private var pickerAccessoryID: UUID?
    private var pickerAccessoryAuthorized = false
    private var pairingAccessoryID: UUID?
    private var rejectedAccessories = Set<UUID>()
    private var accessoryConnectDeadline: Timer?
    enum AccessoryAccess: String {
        case checking = "Checking…"
        case authorized = "Allowed by iOS"
        case legacy = "Not set up"
        case needsRepair = "Access needs to be restored"
        case unavailable = "Couldn’t check access"
    }
    enum AccessoryOperation {
        case migrating, repairing, verifying, forgetting
    }
    @Published private(set) var accessoryAccess: AccessoryAccess = .checking
    @Published private(set) var accessoryOperation: AccessoryOperation?
    @Published private(set) var accessoryFeedback: String?
    private var linkedAccessorySession: AnyObject?
    private var linkedAccessorySessionID: UUID?
    private var linkedAccessoryDeadline: Timer?
    private var linkedAccessoryRequest: UUID?
    private var repairAccessoryID: UUID?
    private var offerAccessoryDiscovery = false
    static var supportsAccessoryManagement: Bool {
        #if targetEnvironment(simulator)
        return false
        #else
        if #available(iOS 18, *) { return true }
        return false
        #endif
    }
    private var namedContacts = [String: String]()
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
    private var smsImportStartedAt: Double?
    private var needsSync = false
    private var unsavedSMSPages = 0
    private var refreshingInBackground = false
    private var initialized = false
    private var vaultRead = false
    private lazy var calls = CallBridge()
    private var voipRegistry: PKPushRegistry?
    private var voipToken: String?
    private var pushRings = Set<UUID>()
    private var pendingPushDecline: (id: UUID, deadline: ContinuousClock.Instant, sent: Bool)?
    private var pushWanted = [String: String]()
    private var pushRevocations = [String: Set<String>]()
    private var pushRegistered = [String: (token: String, date: Date)]()
    private var pushRegistration: Task<Void, Never>?
    private var outgoingDial: (id: UUID, sent: Bool, sim: Int?)?
    private var requestingOutgoingMicrophone = false
    private var outgoingCallIDs = Set<UUID>()
    private(set) var systemCallUIIDs = Set<UUID>()
    private var sentOutgoingCall: PhoneCall? { outgoingDial?.sent == true ? phoneCall : nil }
    private var audioChannel: CBCharacteristic?
    private var coc: RelayCoC?
    private var cocOffer: (id: String, psm: UInt16, token: Data, expires: ContinuousClock.Instant)?
    private var callMedia: CallMedia?
    private var pendingAudioWrites: [(packet: Data, readyAt: ContinuousClock.Instant, expires: ContinuousClock.Instant)] = []
    private var nextAudioWriteAt = ContinuousClock.now
    private var audioWriteTimer: Task<Void, Never>?
    private var mutedCoCAudioTimer: Task<Void, Never>?
    private var microphoneMuteChangedAt = ContinuousClock.now
    private var audioStreamID = UUID()
    private var audioActivation = UUID()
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
    private var audioCallID: UUID?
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
    private var recoveryDeadline: ContinuousClock.Instant?
    private var recoveryTimer: Timer?
    private var recoveryTask = UIBackgroundTaskIdentifier.invalid
    private var pendingHangUp: (id: UUID, deadline: ContinuousClock.Instant, simulated: Bool)?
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
        #if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.arguments.contains("--ui-testing-seed-keep-data") {
            seedRetainedHistoryForUITests()
        }
        #endif
        restoreVault()
        #if !DEBUG
        let registry = PKPushRegistry(queue: .main)
        registry.delegate = self
        registry.desiredPushTypes = [.voIP]
        voipRegistry = registry
        #endif
        publishRelayStatus()
        WidgetConnection.reloadHomeWidgetAfterUpdate()
        refreshAlerts()
    }

    #if DEBUG && targetEnvironment(simulator)
    private func seedRetainedHistoryForUITests() {
        let key = Data(repeating: 93, count: 32)
        let record = PairingRecord(secret: key, next: nil, cacheKey: key, peripheralID: UUID(), accessoryRegistered: nil)
        let date = Date.now.timeIntervalSince1970 * 1_000 - 3_000
        let number = "+15550102030"
        let contact = RelayContact(id: "fixture-contact", name: "Dana Example", numbers: [number])
        let message = RelaySMS(id: "fixture-message", address: number, body: "A retained message", date: date,
                               direction: "in", row: 1, read: false)
        let call = RelayCall(id: "fixture-call", address: number, date: date, state: .ended, simulated: nil,
                             test_audio_confirmation: nil, missed: true, direction: "in")
        let fixture = RelayData(messages: [message], calls: [call], contacts: [contact], callsViewedAt: .now)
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
        if #available(iOS 18, *) { checkLinkedAccessory() }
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
        tryConnect()
        syncPushRoutes()
        if needsSync || lastSyncedAt.map({ Date().timeIntervalSince($0) >= 60 }) != false {
            checkForUpdates()
        }
    }

    func flushSMSImportCheckpoint() {
        if unsavedSMSPages > 0 { persist() }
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
                              cellularSignals: senderStatus?.cellularSignals, phoneControls: senderStatus?.phoneControls,
                              callTransport: includeCallTransport ? audioCallID.flatMap { callTransport(for: $0) } : nil)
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
    }

    func pair(with code: String) -> Bool {
        guard vaultRead else { return false }
        guard !isPaired, !isPairing else { return false }
        guard let secret = RelayWire.pairingSecret(code) else {
            feedback = "That code does not belong to ezcall."
            return false
        }
        pendingSecret = secret
        isPairing = true
        rejected.removeAll()
        feedback = nil
        status = .waiting
        pendingPairDeadline = after(65) { relay in
            relay.cancelPairing()
            relay.feedback = "Link timed out. Tap Start pairing on Android and try again."
        }
        if #available(iOS 18, *) {
            awaitingAccessorySetup = true
            rejectedAccessories.removeAll()
            activateAccessorySession()
        } else {
            prepareBluetooth()
        }
        return true
    }

    func cancelPairing() {
        guard isPairing else { return }
        endAccessoryPicker()
        accessoryConnectDeadline?.invalidate()
        accessoryConnectDeadline = nil
        awaitingAccessorySetup = false
        pairingAccessoryID = nil
        pendingPairDeadline?.invalidate()
        pendingSecret = nil
        isPairing = false
        rejected.removeAll()
        stopBluetooth()
        feedback = nil
        status = .unlinked
    }

    func setConnectionPaused(_ paused: Bool) {
        guard isPaired, accessoryOperation == nil, paused != connectionPaused else { return }
        connectionPaused = paused
        UserDefaults.standard.set(paused, forKey: "ezcall.connectionPaused")
        syncPushRoutes()
        feedback = nil
        if paused {
            stopBluetooth()
            status = .paused
        } else {
            status = .waiting
            prepareBluetooth()
        }
    }

    func reconnectAndroid() {
        guard isPaired, accessoryOperation == nil, !connectionPaused, status.inProgress else { return }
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
        guard #available(iOS 18.0, *) else { return }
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
                let recent = self.data.messages.prefix(while: { $0.timestamp > cutoff }).sorted {
                    ($0.date, $0.row ?? 0) > ($1.date, $1.row ?? 0)
                }
                for message in recent {
                    guard message.direction == "in", self.data.keptMessageIDs?.contains(message.id) != true,
                          !self.isWidgetMessageBlocked(message.address),
                          let code = RelayPasscode(id: message.id, sender: self.name(for: message.address),
                               senderAddress: smsThreadKey(message.address),
                              body: message.body, plainCode: SMSCode.extract(message.body),
                              receivedAt: message.timestamp, now: now)
                    else { continue }
                    codes.append(code)
                }
                codes = Array(RelayPasscode.latestBySource(codes).prefix(12))
            }
            do {
                try RelayPasscodeStore.write(codes)
            } catch {
                codes = []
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
        guard accessoryOperation == nil, let id = pairing?.peripheralID else { return }
        if #available(iOS 18, *), Self.supportsAccessoryManagement {
            guard let session = linkedAccessorySession as? ASAccessorySession,
                  accessoryAccess != .checking, accessoryAccess != .unavailable else {
                accessoryFeedback = "Check accessory access before forgetting Android."
                checkLinkedAccessory()
                return
            }
            if let accessory = session.accessories.first(where: { $0.bluetoothIdentifier == id }) {
                accessoryOperation = .forgetting
                accessoryFeedback = nil
                stopBluetooth()
                status = connectionPaused ? .paused : .waiting
                let request = linkedAccessorySessionID
                Task { @MainActor in
                    do {
                        try await session.removeAccessory(accessory)
                        guard linkedAccessorySessionID == request, pairing?.peripheralID == id else { return }
                        accessoryOperation = nil
                        forgetPhone(keepingData: keepingData)
                    } catch {
                        guard linkedAccessorySessionID == request, pairing?.peripheralID == id else { return }
                        accessoryOperation = nil
                        if !session.accessories.contains(where: { $0.bluetoothIdentifier == id }) {
                            forgetPhone(keepingData: keepingData)
                        } else {
                            accessoryFeedback = "iOS couldn’t remove the accessory. Try Forget again."
                            prepareBluetooth()
                        }
                    }
                }
                return
            }
        }
        forgetPhone(keepingData: keepingData)
    }

    private func forgetPhone(keepingData: Bool = false, acknowledging id: String? = nil) {
        guard vaultRead else { return }
        if id == nil { stopBluetooth() }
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
            try LocalVault.removePairing(keepingInbox: keepInbox)
            pairing = nil
            resetLinkedAccessory()
            accessoryFeedback = nil
            compactReadyPeer = nil
            syncPushRoutes()
            isPaired = false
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
            let notifications = UNUserNotificationCenter.current()
            notifications.removeAllPendingNotificationRequests()
            notifications.removeAllDeliveredNotifications()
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

    func uploadDiagnosticReport(_ data: Data) async -> Bool {
        guard let url = URL(string: "https://ezcall-push.chbkn.dev/v1/reports") else { return false }
        var request = URLRequest(url: url, timeoutInterval: 12)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = data
        do {
            let (_, response) = try await URLSession.shared.data(for: request, delegate: DiagnosticReportUpload())
            return (response as? HTTPURLResponse)?.statusCode == 204
        } catch { return false }
    }

    private var callTrafficHasPriority: Bool {
        phoneCall != nil || audioCallID != nil || callReconnecting || !pushRings.isEmpty ||
            (activeCall?.state == .ringing && activeCall?.call_control != false &&
                (callControl || activeCall?.simulated == true))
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
        start()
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

    private var updatingNotificationBadge = false
    private var pendingNotificationBadge: Int?

    private func updateNotificationBadge() {
        guard vaultRead else { return }
        pendingNotificationBadge = data.notificationBadgeCount
        guard !updatingNotificationBadge else { return }
        updatingNotificationBadge = true
        Task {
            while let count = pendingNotificationBadge {
                pendingNotificationBadge = nil
                try? await UNUserNotificationCenter.current().setBadgeCount(count)
            }
            updatingNotificationBadge = false
        }
    }

    /// Places a call on Android's SIM through the iOS call interface.
    func dial(_ number: String, sim: Int? = nil, prefersSystemUI: Bool = false, sceneID: String? = nil) {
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
        let notifications = UNUserNotificationCenter.current()
        notifications.removePendingNotificationRequests(withIdentifiers: ["dial-sim-choice"])
        notifications.removeDeliveredNotifications(withIdentifiers: ["dial-sim-choice"])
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
        guard status == .connected, canSendSMS, canDeclineWithSMS, callControl, !sendingSMS,
              let call = activeCall, call.state == .ringing, call.call_control != false,
              call.simulated != true, smsDestination(call.address) != nil else { return nil }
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
        guard let message = data.messages.first(where: { $0.id == messageID && smsThreadKey($0.address) == address })
        else { return false }
        return sendSMS(to: address, body: reaction.message(quoting: message.body), reactionTargetID: message.id) != nil
    }

    func sendSMS(to address: String, body: String, sim: Int? = nil, decliningCall: String? = nil,
                 reactionTargetID: String? = nil,
                 completion: ((Bool, String) -> Void)? = nil) -> String? {
        guard status == .connected, canSendSMS, smsRequest == nil,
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
        if saveLocalData(next) {
            if read { removeSMSNotifications(for: changed) }
            if manual, isPaired, !local.mirrorRead, changed.contains(where: { $0.direction == "in" }) {
                notice = ezText("Read changes apply on this iPhone. Android only allows the default SMS app to update its inbox.")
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
        let affected = next.messages.filter { local.deleted.contains($0.id) || suppressed.contains(smsThreadKey($0.address)) }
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
        if next.deleteCalls(ids) { _ = saveLocalData(next) }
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

    func saveContact(_ contact: RelayContact?, name: String, numbers: [String],
                     result: @escaping (ContactWriteStatus) -> Void) {
        guard status == .connected, canWriteContacts else { result(.denied); return }
        guard contactWrite == nil else { result(.busy); return }
        guard contact == nil || contact?.revision != nil else { result(.stale); return }
        let id = UUID().uuidString.lowercased()
        contactWrite = (id, result)
        contactWritePending = true
        contactWriteDeadline = after(15) { $0.finishContactWrite(id, status: .unconfirmed) }
        send(ContactWriteRequest(id: id, contactId: contact?.id, revision: contact?.revision, name: name, numbers: numbers))
    }

    func favoriteContact(_ contact: RelayContact) -> Bool {
        guard data.visibleContacts.contains(contact) else { return false }
        var updated = data
        updated.toggleFavorite(contact)
        return saveLocalData(updated)
    }

    private func flushSMSRead(retry: Bool = false) {
        guard status == .connected, smsWorkflow, smsReadRequest == nil, !syncing, !callTrafficHasPriority,
              let local = data.smsLocal, local.mirrorRead else { return }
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
        var next = data
        for index in next.messages.indices where accepted.contains(next.messages[index].id) {
            next.messages[index].read = request.read
        }
        local.pending.subtract(acknowledged)
        for id in accepted { local.overrides.removeValue(forKey: id) }
        next.smsLocal = local
        if saveLocalData(next) { flushSMSRead() }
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

    private var pushKeys: [Data] { [pairing?.secret, pairing?.next].compactMap { $0 } }

    private func syncPushRoutes(revoking tokenToRevoke: String? = nil) {
        guard let token = tokenToRevoke ?? voipToken else { return }
        let routes: Set<String> = connectionPaused || tokenToRevoke != nil ? [] : Set(pushKeys.map { secret in
            HMAC<SHA256>.authenticationCode(for: Data("ezcall-voip-route-v1".utf8), using: SymmetricKey(data: secret))
                .map { String(format: "%02x", $0) }.joined()
        })
        for (route, previousToken) in pushWanted where !routes.contains(route) {
            pushRevocations[route, default: []].insert(previousToken)
            if let registered = pushRegistered[route] { pushRevocations[route, default: []].insert(registered.token) }
        }
        for route in routes { pushRevocations.removeValue(forKey: route) }
        pushWanted = Dictionary(uniqueKeysWithValues: routes.map { ($0, token) })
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
                    }
                }
            }
            for (route, token) in registrations where pushWanted[route] == token {
                if await postPushRoute(route, token: token, revoke: false) {
                    pushRegistered[route] = (token, Date())
                    if pushWanted[route] == nil { pushRevocations[route, default: []].insert(token) }
                }
            }
        }
    }

    private func postPushRoute(_ route: String, token: String, revoke: Bool) async -> Bool {
        var request = URLRequest(url: URL(string: "https://ezcall-push.chbkn.dev/v1/device")!)
        request.httpMethod = "POST"
        request.timeoutInterval = 10
        request.setValue("Bearer \(route)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try? JSONSerialization.data(withJSONObject: ["token": token, "revoke": revoke])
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
        guard at >= now - 30_000, at <= now + 15_000 else { return nil }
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
            tryConnect()
            return true
        }
        guard let call = managedCalls[id] ?? activeCall, call.state == .ringing, call.call_control != false, UUID(uuidString: call.id) == id,
              call.managed == true || outgoingDial == nil,
              (handshake == .authenticated && (callControl || call.simulated == true)) || callReconnecting else { return false }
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
        !supportsPersistentCall || call.simulated == true || audioMode != .twoWay || RelayMicrophonePermission.current == .granted
    }

    func ringPresented(_ id: UUID) {
        guard handshake == .authenticated, supportsRingPresentation, callControl,
              let call = managedCalls[id] ?? activeCall, call.id == id.uuidString.lowercased(),
              call.state == .ringing, call.call_control != false, call.simulated != true, canAnswerWithAudio(call) else { return }
        send(type: "ring_presented", id: call.id)
    }

    func canEndRelayCall(_ id: UUID) -> Bool {
        relayEndAllowed(senderCanEndCall, simulated: isAudioTestCall(id)) ||
            (outgoingDial?.id == id && outgoingDial?.sent == false) || takeoverID == id
    }

    private func isAudioTestCall(_ id: UUID) -> Bool {
        activeCall?.id == id.uuidString.lowercased() && activeCall?.simulated == true
    }

    func callHangUp(_ id: UUID, keepPresentation: Bool = false) {
        guard canEndRelayCall(id) else { return }
        guard hangUpConfirmations[id] == nil else { return }
        if outgoingDial?.id == id && outgoingDial?.sent == false {
            closeOutgoingDial(id)
            return
        }
        if pushRings.remove(id) != nil {
            pendingPushDecline = (id, ContinuousClock.now.advanced(by: .seconds(15)), false)
            clearCallPresentation(id)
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
        let simulated = isAudioTestCall(id)
        if data.declineRingingCall(id.uuidString.lowercased()) { persistLiveCalls() }
        hangUpConfirmations.removeValue(forKey: id)?.invalidate()
        hangUpConfirmations[id] = after(20) { relay in
            if relay.hangUpConfirmations.removeValue(forKey: id) != nil {
                relay.report("Android didn’t confirm the call ended. Check the call on Android.")
            }
        }
        if handshake != .authenticated, callReconnecting,
           recoveryCallID == id || sentOutgoingCall?.id == id,
           let recoveryDeadline {
            let deadline = recoveringPersistentCall ? ContinuousClock.now.advanced(by: .seconds(18)) : recoveryDeadline
            pendingHangUp = (id, deadline, simulated)
            logger.notice("Queued SIM hangup during Bluetooth recovery")
        }
        if !keepPresentation { clearCallPresentation(id) }
        guard handshake == .authenticated else { return }
        logger.notice("Sending SIM hangup over Bluetooth")
        sendHangUp(id, simulated: simulated)
    }

    private func sendHangUp(_ id: UUID, simulated: Bool = false) {
        guard relayEndAllowed(senderCanEndCall, simulated: simulated) else {
            hangUpConfirmations.removeValue(forKey: id)?.invalidate()
            report("End this call on Android.")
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
        }
        return true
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
              call.connectedAt != nil, canMutePhoneCall, !callReconnecting,
              activeCall?.simulated != true else { return false }
        return callAudio?.senderDtmf == true || !muted
    }

    func sendCallTone(_ digit: Character, for id: UUID) -> Bool {
        guard "0123456789*#".contains(digit) else { return false }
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
        guard !callReconnecting, let callAudio else { return }
        if active {
            startCallAudioEngine(callAudio, keepingConnection: false)
        } else {
            pauseAudioEngine()
            audioReport?.bluetoothWritable()
            audioReport?.add(.sessionPaused)
            notifyPhoneAudio(ready: false)
        }
    }

    private func startCallAudioEngine(_ callAudio: CallAudio, keepingConnection: Bool) {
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
                awaitMicrophoneInput(activation)
            } else if !keepingConnection && audioSession != nil {
                notifyPhoneAudio(ready: true)
            }
        } catch {
            pauseAudioEngine()
            audioReport?.add(.engineStartFailed)
            notifyPhoneAudio(ready: false)
            logger.error("Call audio engine failed: \(error.localizedDescription, privacy: .public)")
            feedback = "Couldn’t start call audio on this iPhone."
        }
    }

    private func awaitMicrophoneInput(_ activation: UUID) {
        let deadline = microphoneReadiness.arm(activation)
        microphoneInputTimeout = Task { [weak self] in
            try? await ContinuousClock().sleep(until: deadline)
            guard !Task.isCancelled, let self, self.audioActivation == activation,
                  self.microphoneReadiness.expire(activation) else { return }
            self.microphoneInputTimeout = nil
            self.callAudioActive = false
            self.pendingAudioWrites.removeAll(keepingCapacity: true)
            self.coc?.stopWaitingForWritable()
            self.lastWiFiAudioAt = nil
            self.setReceivedCallTransport(nil)
            self.audioReport?.add(.microphoneInputTimedOut)
            self.notifyPhoneAudio(ready: false)
        }
    }

    private func pauseAudioEngine(keepingConnection: Bool = false) {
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

    func confirmTestAudio(_ id: UUID) -> Bool {
        guard handshake == .authenticated, !callReconnecting, callAudioActive, audioCallID == id,
              activeCall?.state == .active, activeCall?.test_audio_confirmation == true,
              activeCall?.simulated == true, activeCall?.id == id.uuidString.lowercased() else { return false }
        send(type: "test_audio_heard", id: id.uuidString.lowercased())
        guard handshake == .authenticated else { return false }
        testAudioEvidence.heardCue = true
        return true
    }

    func confirmTestEcho(_ id: UUID) {
        guard handshake == .authenticated, !callReconnecting, callAudioActive, !muted, audioCallID == id,
              activeCall?.simulated == true, activeCall?.state == .active, testAudioEvidence.canConfirmEcho else { return }
        let callID = id.uuidString.lowercased()
        send(["type": "test_audio_status", "id": callID, "step": "ECHO_HEARD"])
        guard handshake == .authenticated else { return }
        // A decoded echo plus the user's confirmation proves speech reached the Sender.
        send(["type": "test_audio_status", "id": callID, "step": "MIC_SIGNAL"])
        if handshake == .authenticated { testAudioEvidence.confirmedEcho = true }
    }

    private func notifyPhoneAudio(ready: Bool) {
        let type = ready ? "audio_ready" : "audio_paused"
        let previous = pendingReadyID
        if !ready { pendingReadyID = nil }
        guard supportsAudioRedirect, handshake == .authenticated, let id = audioCallID,
              activeCall?.simulated != true else { return }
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
        namedContacts[DialLink.addressKey(address)]
    }

    /// The address of an existing SMS thread with this number, so contacts open the right conversation.
    func threadAddress(for number: String) -> String {
        DialLink.threadAddress(for: number, among: data.messages.map(\.address))
    }

    /// The synced contact that owns a phone number.
    func contact(for address: String) -> RelayContact? {
        guard !address.isEmpty else { return nil }
        let key = DialLink.addressKey(address)
        return data.visibleContacts.first { contact in contact.numbers.contains { DialLink.addressKey($0) == key } }
    }

    private func restoreVault() {
        let unlocked = UIApplication.shared.isProtectedDataAvailable
        do {
            let record = try LocalVault.loadPairing(canInitialize: unlocked)
            var storedInboxKey = try LocalVault.inboxKey()
            let key = storedInboxKey ?? record?.cacheKey
            var restored = try LocalVault.loadData(using: key)
            if let archive = try LocalVault.loadArchive() {
                let archiveKey = key ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
                restored.keepHistory(from: archive)
                try LocalVault.keepInboxKey(archiveKey)
                try LocalVault.saveData(restored, using: archiveKey)
                storedInboxKey = archiveKey
                try LocalVault.removeArchive()
            }
            inboxKey = storedInboxKey
            pairing = record
            data = restored
            if record != nil {
                lastSyncedAt = UserDefaults.standard.object(forKey: lastSyncPreference) as? Date
            }
            if status == .unavailable { feedback = nil }
            if let record, let pending = LocalVault.pendingSMS(using: record.cacheKey) {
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
            isPaired = record != nil
            updateNotificationBadge()
            indexContacts()
            guard record != nil else { return }
            let endedCalls = data.endCalls()
            let reconciledSMS = data.reconcileSentSMS()
            let needsCallBaseline = data.callsViewedAt == nil
            if needsCallBaseline { data.callsViewedAt = .now }
            if endedCalls || needsCallBaseline || reconciledSMS { persist() }
            status = connectionPaused ? .paused : .waiting
            if #available(iOS 18, *) { checkLinkedAccessory() }
            if !connectionPaused { prepareBluetooth() }
            if #available(iOS 16.2, *), Self.supportsLiveStatus,
               let activity = Activity<RelayActivityAttributes>.activities.first(where: {
                $0.activityState == .active || $0.activityState == .stale
            }) {
                trackLiveStatus(activity)
            }
        } catch {
            status = .unavailable
            feedback = unlocked ? "Couldn’t open the saved inbox. Your data was kept."
                : "Unlock this iPhone to read the saved link."
        }
    }

    private func refreshAlerts() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            DispatchQueue.main.async {
                guard let self else { return }
                self.alerts = settings.authorizationStatus
                self.allowsWidgetPreviews = WidgetConnection.allowsPreviews(settings)
                self.updateNotificationBadge()
                self.publishWidgetHistory()
            }
        }
    }

    private var shouldConnect: Bool {
        guard accessoryOperation != .migrating, accessoryOperation != .repairing, accessoryOperation != .forgetting else { return false }
        return (isPairing && !awaitingAccessorySetup) || (pairing != nil && !connectionPaused)
    }

    var canSetUpLinkedAccessory: Bool {
        accessoryOperation == nil && !connectionPaused && activeCall == nil && sentOutgoingCall == nil &&
            audioCallID == nil && !callReconnecting
    }

    @available(iOS 18, *)
    func checkLinkedAccessory() {
        guard Self.supportsAccessoryManagement, pairing != nil else { return }
        if let session = linkedAccessorySession as? ASAccessorySession {
            if accessoryAccess != .checking { refreshLinkedAccessory(in: session) }
            return
        }
        let session = ASAccessorySession()
        let request = UUID()
        linkedAccessorySession = session
        linkedAccessorySessionID = request
        accessoryAccess = .checking
        linkedAccessoryDeadline = after(8) { relay in
            relay.resetLinkedAccessory()
            relay.accessoryAccess = .unavailable
        }
        session.activate(on: .main) { [weak self] event in
            MainActor.assumeIsolated {
                guard let self, self.linkedAccessorySessionID == request,
                      let session = self.linkedAccessorySession as? ASAccessorySession else { return }
                switch event.eventType {
                case .activated:
                    self.linkedAccessoryDeadline?.invalidate()
                    self.linkedAccessoryDeadline = nil
                    self.refreshLinkedAccessory(in: session)
                case .accessoryAdded, .accessoryChanged, .accessoryRemoved, .migrationComplete:
                    if self.accessoryOperation == .repairing, event.eventType == .accessoryAdded {
                        self.repairAccessoryID = event.accessory?.bluetoothIdentifier
                    }
                    self.refreshLinkedAccessory(in: session)
                    if event.eventType == .migrationComplete, self.accessoryOperation == .migrating,
                       self.accessoryAccess == .authorized {
                        self.finishLinkedAccessorySetup()
                    }
                case .pickerDidDismiss:
                    self.linkedAccessoryPickerDismissed(in: session)
                case .invalidated:
                    if let operation = self.accessoryOperation {
                        let message = operation == .forgetting ? "iOS couldn’t remove the accessory. Try Forget again." :
                            "Couldn’t set up accessory access. Try again."
                        self.finishLinkedAccessorySetup(error: message)
                    }
                    self.resetLinkedAccessory()
                    self.accessoryAccess = .unavailable
                default:
                    break
                }
            }
        }
    }

    @available(iOS 18, *)
    private func refreshLinkedAccessory(in session: ASAccessorySession) {
        guard let record = pairing else { return }
        let accessory = session.accessories.first { $0.bluetoothIdentifier == record.peripheralID }
        if accessory?.state == .authorized {
            accessoryAccess = .authorized
            offerAccessoryDiscovery = false
            if record.accessoryRegistered != true {
                let updated = PairingRecord(secret: record.secret, next: record.next, cacheKey: record.cacheKey,
                                            peripheralID: record.peripheralID, accessoryRegistered: true)
                do {
                    try LocalVault.savePairing(updated)
                    pairing = updated
                } catch {
                    logger.warning("Could not save the iOS accessory registration flag")
                }
            }
        } else {
            accessoryAccess = accessory != nil || record.accessoryRegistered == true ? .needsRepair : .legacy
        }
    }

    @available(iOS 18, *)
    func setUpLinkedAccessory() {
        guard canSetUpLinkedAccessory, let id = pairing?.peripheralID,
              let session = linkedAccessorySession as? ASAccessorySession,
              let image = UIImage(named: "CallProviderIcon"),
              accessoryAccess == .legacy || accessoryAccess == .needsRepair else { return }
        let migration = accessoryAccess == .legacy && !offerAccessoryDiscovery
        let request = UUID()
        linkedAccessoryRequest = request
        accessoryOperation = migration ? .migrating : .repairing
        accessoryFeedback = nil
        // AccessorySetupKit requires migration to run before Core Bluetooth starts.
        releaseBluetoothManager()
        status = .waiting
        let item: ASPickerDisplayItem
        if migration {
            let existing = ASMigrationDisplayItem(name: ezText("Android"), productImage: image, descriptor: accessoryDescriptor())
            existing.peripheralIdentifier = id
            item = existing
        } else {
            item = ASPickerDisplayItem(name: ezText("Android"), productImage: image, descriptor: accessoryDescriptor())
        }
        session.showPicker(for: [item]) { [weak self] error in
            guard let error else { return }
            let cancelled = (error as? ASError)?.code == .userCancelled
            Task { @MainActor in
                guard let self, self.linkedAccessoryRequest == request,
                      self.accessoryOperation != .verifying else { return }
                if migration, !cancelled { self.offerAccessoryDiscovery = true }
                self.finishLinkedAccessorySetup(error: cancelled ? nil : self.accessorySetupRetryMessage)
            }
        }
    }

    @available(iOS 18, *)
    private func linkedAccessoryPickerDismissed(in session: ASAccessorySession) {
        guard pairing != nil, accessoryOperation == .migrating || accessoryOperation == .repairing else { return }
        refreshLinkedAccessory(in: session)
        if accessoryAccess == .authorized {
            finishLinkedAccessorySetup()
        } else if accessoryOperation == .repairing, let id = repairAccessoryID,
                  session.accessories.contains(where: { $0.bluetoothIdentifier == id && $0.state == .authorized }) {
            // iOS can issue a new identifier after reauthorization. Verify it with the saved pairing keys.
            pairingAccessoryID = id
            rejected.removeValue(forKey: id)
            accessoryOperation = .verifying
            linkedAccessoryDeadline = after(20) {
                $0.finishLinkedAccessorySetup(error: "Couldn’t verify this Android. Try again with the linked phone nearby.")
            }
            prepareBluetooth()
        } else if accessoryOperation == .migrating {
            linkedAccessoryDeadline = after(1) { relay in
                relay.refreshLinkedAccessory(in: session)
                let needsDiscovery = relay.accessoryAccess != .authorized
                if needsDiscovery { relay.offerAccessoryDiscovery = true }
                relay.finishLinkedAccessorySetup(error: needsDiscovery ? relay.accessorySetupRetryMessage : nil)
            }
        } else {
            finishLinkedAccessorySetup(error: repairAccessoryID == nil ? nil : "Couldn’t set up accessory access. Try again.")
        }
    }

    private var accessorySetupRetryMessage: String {
        offerAccessoryDiscovery ? "Try again and select your linked Android in the iOS picker." :
            "Couldn’t set up accessory access. Try again."
    }

    private func finishLinkedAccessorySetup(error: String? = nil) {
        let operation = accessoryOperation
        linkedAccessoryDeadline?.invalidate()
        linkedAccessoryDeadline = nil
        linkedAccessoryRequest = nil
        repairAccessoryID = nil
        accessoryOperation = nil
        accessoryFeedback = error
        if operation == .verifying { pairingAccessoryID = nil }
        if operation == .verifying, error != nil { stopBluetooth() }
        if operation == .migrating || operation == .repairing || (operation != nil && error != nil) {
            prepareBluetooth()
        }
    }

    private func resetLinkedAccessory() {
        linkedAccessoryDeadline?.invalidate()
        linkedAccessoryDeadline = nil
        linkedAccessorySessionID = nil
        linkedAccessoryRequest = nil
        repairAccessoryID = nil
        if accessoryOperation == .verifying { pairingAccessoryID = nil }
        accessoryOperation = nil
        accessoryAccess = .checking
        offerAccessoryDiscovery = false
        if #available(iOS 18, *), let session = linkedAccessorySession as? ASAccessorySession {
            linkedAccessorySession = nil
            session.invalidate()
        }
    }

    func continueWithoutAccessorySetup() {
        guard isPairing, awaitingAccessorySetup, !choosingBluetoothAccessory else { return }
        endAccessoryPicker()
        awaitingAccessorySetup = false
        feedback = nil
        prepareBluetooth()
    }

    @available(iOS 18, *)
    private func activateAccessorySession() {
        releaseBluetoothManager()
        let session = ASAccessorySession()
        let request = UUID()
        accessorySession = session
        accessorySessionID = request
        session.activate(on: .main) { [weak self] event in
            MainActor.assumeIsolated {
                guard let self, self.accessorySessionID == request,
                      let session = self.accessorySession as? ASAccessorySession else { return }
                switch event.eventType {
                case .activated:
                    self.accessorySessionReady = true
                case .accessoryAdded, .accessoryChanged:
                    if self.choosingBluetoothAccessory, let accessory = event.accessory, let id = accessory.bluetoothIdentifier,
                       event.eventType == .accessoryAdded || id == self.pickerAccessoryID {
                        self.pickerAccessoryID = id
                        self.pickerAccessoryAuthorized = accessory.state == .authorized
                    }
                case .pickerDidDismiss:
                    let id = self.pickerAccessoryID
                    let authorized = self.pickerAccessoryAuthorized || session.accessories.contains {
                        id != nil && $0.bluetoothIdentifier == id && $0.state == .authorized
                    }
                    self.resetAccessorySelection()
                    guard authorized, let id else { return }
                    self.logger.notice("Android accessory authorized by iOS")
                    self.endAccessoryPicker()
                    self.pairingAccessoryID = id
                    self.awaitingAccessorySetup = false
                    self.prepareBluetooth()
                case .invalidated:
                    self.endAccessoryPicker()
                default:
                    break
                }
            }
        }
    }

    private func releaseBluetoothManager() {
        stopBluetooth()
        manager?.delegate = nil
        manager = nil
        restoredPeripheral = nil
    }

    @available(iOS 18, *)
    private func accessoryDescriptor() -> ASDiscoveryDescriptor {
        let descriptor = ASDiscoveryDescriptor()
        descriptor.bluetoothServiceUUID = service
        descriptor.bluetoothServiceDataBlob = Data("EZ".utf8)
        descriptor.bluetoothServiceDataMask = Data([0xff, 0xff])
        return descriptor
    }

    @available(iOS 18, *)
    func chooseBluetoothAccessory() {
        guard isPairing, awaitingAccessorySetup, accessorySessionReady, !choosingBluetoothAccessory,
              let session = accessorySession as? ASAccessorySession,
              let image = UIImage(named: "CallProviderIcon") else { return }
        let known = session.accessories.compactMap { accessory -> UUID? in
            guard accessory.state == .authorized, let id = accessory.bluetoothIdentifier,
                  !rejectedAccessories.contains(id) else { return nil }
            return id
        }
        if known.count == 1, let id = known.first {
            endAccessoryPicker()
            pairingAccessoryID = id
            awaitingAccessorySetup = false
            feedback = nil
            logger.notice("Using the Android accessory already authorized by iOS")
            prepareBluetooth()
            accessoryConnectDeadline = after(10) { relay in
                guard relay.isPairing, relay.pairingAccessoryID == id, relay.peripheral?.state != .connected else { return }
                relay.retryAccessorySetup(for: id)
            }
            return
        }
        let request = UUID()
        accessoryPickerRequest = request
        choosingBluetoothAccessory = true
        feedback = nil
        let item = ASPickerDisplayItem(name: ezText("Android"), productImage: image, descriptor: accessoryDescriptor())
        session.showPicker(for: [item]) { [weak self] error in
            guard let error else { return }
            let cancelled = (error as? ASError)?.code == .userCancelled
            let detail = error as NSError
            Task { @MainActor in
                guard let self, self.accessoryPickerRequest == request else { return }
                self.resetAccessorySelection()
                if !cancelled {
                    self.logger.warning("Bluetooth accessory picker error: \(detail.domain, privacy: .public) \(detail.code, privacy: .public)")
                    self.feedback = "Couldn’t open Android’s Bluetooth service."
                }
            }
        }
    }

    private func resetAccessorySelection() {
        accessoryPickerRequest = nil
        choosingBluetoothAccessory = false
        pickerAccessoryID = nil
        pickerAccessoryAuthorized = false
    }

    private func retryAccessorySetup(for id: UUID) {
        accessoryConnectDeadline?.invalidate()
        accessoryConnectDeadline = nil
        rejectedAccessories.insert(id)
        pairingAccessoryID = nil
        awaitingAccessorySetup = true
        status = .waiting
        feedback = "Couldn’t open Android’s Bluetooth service."
        if #available(iOS 18, *) { activateAccessorySession() }
    }

    private func endAccessoryPicker() {
        resetAccessorySelection()
        accessorySessionReady = false
        accessorySessionID = nil
        if #available(iOS 18, *), let session = accessorySession as? ASAccessorySession {
            accessorySession = nil
            session.invalidate()
        }
    }

    private func prepareBluetooth() {
        guard shouldConnect else { return }
        if let manager {
            centralManagerDidUpdateState(manager)
        } else {
            manager = CBCentralManager(delegate: self, queue: nil, options: [
                CBCentralManagerOptionRestoreIdentifierKey: "app.xcall.ble.central",
                CBCentralManagerOptionShowPowerAlertKey: false
            ])
        }
    }

    private func tryConnect(preferSavedPeer: Bool = true) {
        guard let manager, manager.state == .poweredOn, shouldConnect,
              peripheral == nil, retryTimer == nil else { return }
        if (preferSavedPeer || pairingAccessoryID != nil),
           let id = pairingAccessoryID ?? pairing?.peripheralID, rejected[id, default: .distantPast] <= Date(),
           let saved = manager.retrievePeripherals(withIdentifiers: [id]).first, saved.state != .disconnecting {
            connect(saved)
        } else {
            status = .searching
            scanForRelay(using: manager)
        }
    }

    private func scanForRelay(using manager: CBCentralManager) {
        // The Android advertiser can change address while the pairing secret stays valid.
        guard !manager.isScanning else { return }
        if peripheral == nil { recordConnectionTest(.discovery) }
        let revisitRejectedPeers = rejected.values.contains { $0 > Date() }
        manager.scanForPeripherals(withServices: [service],
                                   options: revisitRejectedPeers ? [CBCentralManagerScanOptionAllowDuplicatesKey: true] : nil)
    }

    private func connect(_ candidate: CBPeripheral) {
        guard let manager, peripheral == nil, shouldConnect else { return }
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
        clearSession(allowCallRecovery: allowCallRecovery)
    }

    private func clearSession(allowCallRecovery: Bool = true) {
        incomingAudioOffer = nil
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .idle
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
        resumeRequested = false
        supportsAudioRedirect = false
        supportsAudioRouteV2 = false
        latestAudioSession = 0
        if !allowCallRecovery || !beginCallRecovery() {
            queuedAnswer = nil
            finishCallRecovery()
            activeCall = nil
            stopAudio()
            if let id = outgoingDial?.id { closeOutgoingDial(id) }
            calls.endAll(reason: .failed)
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
            let center = UNUserNotificationCenter.current()
            center.removePendingNotificationRequests(withIdentifiers: identifiers)
            center.removeDeliveredNotifications(withIdentifiers: identifiers)
            callReplyNotifications.removeAll()
        }
        canWriteContacts = false
        sharesContacts = false
        ContactCopies.shared.pause()
        if let pending = contactWrite { finishContactWrite(pending.id, status: .unconfirmed) }
        senderStatus = nil
        let keepAirplaneRequest = allowCallRecovery && shouldConnect &&
            phoneToolCommand?.action == "airplane" && phoneToolCommand?.enabled == true
        if phoneToolPending && !keepAirplaneRequest { finishPhoneTool(PhoneToolsResult(outcome: "unknown")) }
        carrierText = nil
        carrierSession = nil
        if networkPending { finishNetwork(false) }
        receivedCapabilities = false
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
        if ping != nil && testFailure == nil { recordConnectionTest(.roundTrip, issue: .linkLost) }
        if syncing { finishSync("Sync was interrupted. Previous items were kept.") }
    }

    private func beginCallRecovery() -> Bool {
        guard canResumeCall || callReconnecting else { return false }
        if let recoveryDeadline { return recoveringPersistentCall || ContinuousClock.now < recoveryDeadline }
        let id: UUID
        let address: String
        let candidate = audioCallID.flatMap { managedCalls[$0] } ?? activeCall
        if let outgoing = sentOutgoingCall {
            (id, address) = (outgoing.id, outgoing.address)
        } else if let call = candidate, let callID = UUID(uuidString: call.id), calls.has(callID),
                  call.state == .active || call.state == .dialing ||
                    (call.state == .held && supportsPersistentCall && call.owned) ||
                    (call.state == .ringing && call.simulated != true && (callControl || callReconnecting)) {
            (id, address) = (callID, call.address)
        } else {
            return false
        }
        recoveryCallID = id
        recoveringPersistentCall = supportsPersistentCall && candidate?.simulated != true &&
            (sentOutgoingCall != nil || candidate?.state != .ringing)
        recoveryDeadline = ContinuousClock.now.advanced(by: .seconds(18))
        callReconnecting = true
        if audioCallID == id {
            audioReport?.bluetoothWritable()
            audioReport?.beginRecovery()
        }
        pauseAudioEngine()
        pendingReadyID = nil
        calls.setReconnecting(id, name: name(for: address), reconnecting: true)
        logger.info("Call waiting for Bluetooth recovery")
        recoveryTask = UIApplication.shared.beginBackgroundTask(withName: "Bluetooth call recovery") { [weak self] in
            Task { @MainActor in self?.callRecoveryWindowElapsed() }
        }
        recoveryTimer = after(18) { $0.callRecoveryWindowElapsed() }
        return true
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

    private func finishCallRecovery() {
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
        guard !resumeRequested, let recoveryDeadline, let id = recoveryCallID,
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
        send(["type": "call_resume", "id": id.uuidString.lowercased(), "audio": audioCallID == id ? "1" : "0"])
    }

    private func resumeCall(_ result: CallResumed) {
        guard resumeRequested, let recoveryDeadline, recoveryCallID == result.id,
              let call = managedCalls[result.id] ?? activeCall, UUID(uuidString: call.id) == result.id else { return }
        guard (recoveringPersistentCall && supportsPersistentCall) || ContinuousClock.now < recoveryDeadline else {
            expireCallRecovery()
            return
        }
        calls.setReconnecting(result.id, name: name(for: call.address), reconnecting: false)
        finishCallRecovery()
        if result.audio && audioCallID == result.id {
            callAudioSession(calls.audioActive)
        } else {
            stopAudio()
        }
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

    private func dropPeer(_ reason: String, rejectDuringPairing: Bool = false) {
        feedback = reason
        guard let peripheral, !cancellingConnection else { return }
        recordDiagnostic(.linkReset)
        if isPairing, rejectDuringPairing, let pairingAccessoryID {
            retryAccessorySetup(for: pairingAccessoryID)
            return
        }
        if (isPairing && rejectDuringPairing) || (isPaired && handshake != .authenticated) {
            rejected = rejected.filter { $0.value > Date() }
            if rejected.count < 32 {
                let id = peripheral.identifier
                let expiry = Date().addingTimeInterval(8)
                rejected[id] = expiry
                if id == pairing?.peripheralID {
                    _ = after(8.1) { relay in
                        guard relay.rejected[id] == expiry, relay.peripheral == nil else { return }
                        relay.tryConnect()
                    }
                }
            }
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
        guard handshake == .idle, writeChannel != nil, controlSubscribed else { return }
        status = .authenticating
        recordConnectionTest(.authentication)
        armHandshakeDeadline(16, "Couldn’t verify the Bluetooth link. Keep the phones nearby.")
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
            throw SenderControlError(localizedStringResource: "Update EasyCall in TestFlight to continue.")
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
        guard vaultRead, let peripheral else { return }
        if !isPairing, peripheral.identifier == pairing?.peripheralID,
           peripheral.identifier == compactReadyPeer, callReconnecting || !hangUpConfirmations.isEmpty {
            // This session already has fresh keys. Defer replacing the stored pairing key until a normal connection.
            send(RelayWire.compactReady)
            return
        }
        let cacheKey = pairing?.cacheKey ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let wasRegistered = pairing?.accessoryRegistered == true
        var isAccessory = pairingAccessoryID == peripheral.identifier || (wasRegistered && pairing?.peripheralID == peripheral.identifier)
        if #available(iOS 18, *), let session = linkedAccessorySession as? ASAccessorySession,
           accessoryAccess != .checking {
            isAccessory = session.accessories.contains { $0.bluetoothIdentifier == peripheral.identifier && $0.state == .authorized }
        }
        if accessoryOperation == .verifying, !isAccessory {
            finishLinkedAccessorySetup(error: "Couldn’t set up accessory access. Try again.")
            return
        }
        let record = PairingRecord(secret: used, next: next, cacheKey: cacheKey, peripheralID: peripheral.identifier,
                                   accessoryRegistered: isAccessory || wasRegistered ? true : nil)
        do {
            try LocalVault.savePairing(record)
        } catch {
            if isPairing {
                cancelPairing()
                feedback = "Couldn’t save the link securely. Unlock this iPhone and try again."
            } else if accessoryOperation == .verifying {
                finishLinkedAccessorySetup(error: "Couldn’t save the link securely. Unlock this iPhone and try again.")
            } else {
                send(RelayWire.readyCapabilities)
            }
            return
        }
        pairing = record
        if isPairing {
            vaultRead = true
            isPaired = true
            isPairing = false
            pendingSecret = nil
            pairingAccessoryID = nil
            accessoryConnectDeadline?.invalidate()
            accessoryConnectDeadline = nil
            pendingPairDeadline?.invalidate()
            rejected.removeAll()
            data.callsViewedAt = .now
            persist()
            lastSyncedAt = nil
            UserDefaults.standard.removeObject(forKey: lastSyncPreference)
            indexContacts()
            outgoingSMS = nil
        }
        if accessoryOperation == .verifying { finishLinkedAccessorySetup() }
        if #available(iOS 18, *) { checkLinkedAccessory() }
        var ready = RelayWire.readyCapabilities
        ready["rekey"] = "1"
        ready["device_name"] = UIDevice.current.model
        ready["handset_isolation"] = "1"
        if isAccessory { ready["accessory_bond"] = "1" }
        send(ready)
    }

    private func completeHandshake() {
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .authenticated
        status = .connected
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
        case "audio_coc_v2_offer":
            struct Offer: Decodable { let id: String; let psm: UInt16; let token: Data }
            guard coc == nil, let peripheral, let offer = try? decoder.decode(Offer.self, from: payload),
                  UUID(uuidString: offer.id) != nil, (0x80...0xff).contains(offer.psm), offer.token.count == 16,
                  cocOffer.map({ $0.expires <= .now }) ?? true else { return }
            cocOffer = (offer.id, offer.psm, offer.token, .now.advanced(by: .seconds(8)))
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
        case "diagnostic_request":
            if let id = header.id { sendConnectionTestReport(id) }
        case "audio_probe":
            recordAudioProbe(header.id)
        case "sender_status":
            if let update = try? decoder.decode(SenderStatus.self, from: payload) {
                senderStatus = update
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
            if UIApplication.shared.applicationState == .active { checkForUpdates() }
        case "call":
            let call = try decoder.decode(RelayCall.self, from: payload)
            guard validID(call.id), call.address.utf8.count <= 256, validDate(call.date) else {
                throw WireError.malformed
            }
            defer { applyIncomingAudioOffer(for: call) }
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
                let center = UNUserNotificationCenter.current()
                let identifiers = [notificationID("call", call.id)]
                center.removePendingNotificationRequests(withIdentifiers: identifiers)
                center.removeDeliveredNotifications(withIdentifiers: identifiers)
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
            let simulated = call.simulated == true
            if call.state != .ended, !matchesOutgoing,
               outgoing != nil || id.map({ outgoingCallIDs.contains($0) }) == true { return }
            if matchesOutgoing, outgoing?.connectedAt != nil, call.state == .ringing { return }
            let controlRestored = activeCall?.id == call.id && activeCall?.call_control == false && call.call_control == true
            let isNew = controlRestored || (simulated ? activeCall?.id != call.id :
                data.deletedCallIDs?.contains(call.id) != true && !data.calls.contains { $0.id == call.id })
            defer {
                if !simulated {
                    data.update(call)
                    persistLiveCalls()
                }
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
                UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [notificationID("call", call.id)])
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
        case "call_end_confirmed":
            if let rawID = header.id, let id = UUID(uuidString: rawID) { confirmHangUp(id) }
        case "capabilities":
            let capabilities = try decoder.decode(Capabilities.self, from: payload)
            compactReadyPeer = capabilities.compact_ready == true ? peripheral?.identifier : nil
            let firstCapabilities = !receivedCapabilities
            callControl = capabilities.control
            senderCanEndCall = capabilities.end_call
            senderProvidesSIMStatus = capabilities.sim_phone_accounts == true
            if let pendingHangUp {
                self.pendingHangUp = nil
                if ContinuousClock.now < pendingHangUp.deadline {
                    sendHangUp(pendingHangUp.id, simulated: pendingHangUp.simulated)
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
            canSendSMS = capabilities.send_sms ?? false
            canDeleteSMS = capabilities.texts == true && capabilities.sms_delete == true
            canDeclineWithSMS = capabilities.call_decline_sms == true
            incrementalSync = capabilities.incremental_sync == true
            supportsSmsLAN = capabilities.sms_lan_v1 == true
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
                    callHistoryPurgePending = !persist()
                }
            }
            sharesContacts = capabilities.contacts == true
            canWriteContacts = sharesContacts && capabilities.contact_write == true
            if !canWriteContacts, let pending = contactWrite {
                finishContactWrite(pending.id, status: .unconfirmed)
            }
            if capabilities.contacts == false { ContactCopies.shared.stop() }
            receivedCapabilities = true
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
                    persist()
                }
                if let previous, previous.texts != texts || previous.contacts != contacts {
                    needsSync = true
                    restartSync = syncing
                }
            }
            let mirror = smsWorkflow && capabilities.sms_read_write == true && capabilities.texts == true
            if !mirror { smsReadRequest = nil }
            if (data.smsLocal?.mirrorRead ?? false) != mirror {
                editSMSLocal {
                    $0.mirrorRead = mirror
                    if !mirror { $0.pending = [] }
                }
            }
            if restartSync { finishSync(nil) }
            else { flushSMSRead() }
            if firstCapabilities, let id = smsRequest, !smsChecking { checkSMS(id) }
            if needsSync, UIApplication.shared.applicationState == .active { checkForUpdates() }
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
        case "audio_start":
            let offer = try decoder.decode(AudioStart.self, from: payload)
            if !callReconnecting, let id = UUID(uuidString: offer.id), calls.isAnswering(id), !acceptsCallAudio(id) {
                incomingAudioOffer = offer
            } else {
                startAudio(offer)
            }
        case "audio_active":
            let route = try decoder.decode(AudioActive.self, from: payload)
            guard route.id == audioCallID, route.audio_session == audioSession, route.ready_id == pendingReadyID,
                  callAudioEngineRunning, !callReconnecting, ["normal", "redirect"].contains(route.mode) else { return }
            callAudioActive = true
            recordDiagnostic(.audioActive)
            feedback = callAudio?.calibrating == true ? String(localized: "Listen now. Ask the person on the third phone to speak.") : nil
            audioReport?.add(.senderAudioActive, details: ["mode": route.mode])
            recordAudioProbe(audioDiagnosticID, "active")
        case "audio_calibration_speak", "audio_calibration_done":
            let progress = try decoder.decode(CalibrationProgress.self, from: payload)
            guard callAudio?.calibrating == true, callAudioActive, progress.id == audioCallID,
                  progress.audio_session == audioSession, progress.ready_id == pendingReadyID else { return }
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
                finishCallRecovery()
                if resumeRequested, activeCall.flatMap({ UUID(uuidString: $0.id) }) == id {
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
                calls.updateManaged(id, address: call.address, name: name(for: call.address), hold: call.hold == true)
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

    private func route(_ call: RelayCall, isNew: Bool) {
        let id = UUID(uuidString: call.id)
        switch call.state {
        case .ringing:
            if let id, sentOutgoingCall?.id == id { return }
            if isNew { logger.info("Authenticated ringing event received") }
            if callTrafficHasPriority { armSyncDeadline() }
            if isNew && (call.simulated == true || (callControl && audioMode == .twoWay)) {
                requestMicrophone()
            }
            if callControl || call.simulated == true, let id {
                let alertID = notificationID("call", call.id)
                if isNew && callAvailableToDeclineWithSMS?.id == call.id {
                    callReplyNotifications.insert(call.id)
                    alert(ezText("Incoming call on Android"), id: alertID, replyCall: call.id)
                }
                calls.reportIncoming(id, address: call.address, name: name(for: call.address),
                                     simulated: call.simulated == true, hold: call.hold == true) { [weak self] in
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
        guard let offer = incomingAudioOffer, offer.id == call.id, call.state != .ringing else { return }
        incomingAudioOffer = nil
        if call.state == .active { startAudio(offer) }
    }

    private func startAudio(_ start: AudioStart) {
        guard !callReconnecting, let id = UUID(uuidString: start.id), acceptsCallAudio(id),
              let key = Data(base64Encoded: start.key), key.count == 32 else { return }
        let session = supportsAudioRouteV2 ? start.audio_session : nil
        if let session, session <= latestAudioSession { return }
        let media = start.audio_media.flatMap(CallMedia.init(rawValue:))
        guard start.audio_media == nil || media != nil else { return }
        let diagnosticID = start.diagnostic_id
        recordAudioProbe(diagnosticID, "offered")
        stopAudio()
        callMedia = media
        if let session { latestAudioSession = session }
        let gattWrite = peripheral?.maximumWriteValueLength(for: .withoutResponse) ?? 0
        let maxWrite = callMedia == .wifi || callMedia == .coc ? AudioSeal.maxGattPacket : min(AudioSeal.maxGattPacket, gattWrite)
        let payloadLimit = maxWrite - AudioSeal.overhead
        let mediaReady = callMedia == .wifi || (callMedia == .coc ? coc?.bound == true : audioChannel != nil)
        let uplink = start.uplink && mediaReady && payloadLimit > 0 &&
            RelayMicrophonePermission.current == .granted
        if session != nil, start.uplink, !uplink, activeCall?.simulated != true {
            // Confirming this route would silence the handset before the receiver can send speech.
            feedback = RelayMicrophonePermission.current == .granted
                ? "Call audio unavailable" : "Allow the microphone for ezcall in iPhone Settings to talk on calls."
            return
        }
        audioCallID = id
        audioDiagnosticID = diagnosticID
        if requestedSmsLAN { retrySyncOverBluetooth(backoff: false) }
        testAudioEvidence = TestAudioEvidence(marker: activeCall?.simulated == true ? start.test_echo_sequence : nil)
        audioSession = session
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
            if start.audio_calibration == true, let session = start.audio_session {
                calibrationSpeech = { [weak self] in
                    DispatchQueue.main.async {
                        guard let self, self.audioStreamID == streamID, self.audioCallID == id, self.callAudioActive,
                              self.audioSession == session, let ready = self.pendingReadyID else { return }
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
                          self.calls.audioActive, !self.callReconnecting, let audio = self.callAudio else { return }
                    self.audioReport?.add(.routeChanged)
                    // Rebuilding the local engine can keep the Sender's already negotiated audio route.
                    let connected = self.callAudioActive
                    self.pauseAudioEngine(keepingConnection: connected)
                    self.startCallAudioEngine(audio, keepingConnection: connected)
                }
            }, calibrationSpeech: calibrationSpeech, microphoneEvent: microphoneEvent) { [weak self] packet, activation, capturedAt in
                let deadline = capturedAt.advanced(by: CallAudio.microphoneBudget)
                DispatchQueue.main.async {
                    guard let self, self.audioStreamID == streamID, self.audioActivation == activation,
                          self.callAudio?.uplink == true, self.callAudioActive, !self.muted,
                          capturedAt >= self.microphoneMuteChangedAt else { return }
                    self.audioReport?.encoded += 1
                    guard ContinuousClock.now < deadline else {
                        self.audioReport?.expired += 1
                        return
                    }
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
            callAudio = audio
            if (audioSession != nil || callMedia == .wifi), let hosts = start.lan_hosts, let port = start.lan_port {
                lanAudio = LanAudio(hosts: hosts, port: port, key: key, onAudio: { [weak self] packet in
                    guard let self, self.audioStreamID == streamID else { return }
                    self.receiveCallAudio(packet, over: .wifi)
                }, onFallback: { [weak self] packet, expires in
                    guard !lanPCM, let self, self.audioStreamID == streamID, self.callMedia == nil else { return }
                    self.queueBluetoothAudio(packet, readyAt: expires.advanced(by: .zero - CallAudio.microphoneBudget), expires: expires)
                })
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
        lanAudio?.close()
        lanAudio = nil
        pauseAudioEngine()
        callAudio = nil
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
        if pendingAudioWrites.count == 6 {
            pendingAudioWrites.removeFirst()
            audioReport?.overflow += 1
        }
        pendingAudioWrites.append((packet, readyAt, expires))
        flushAudioWrite()
    }

    func callTransport(for id: UUID) -> RelayLiveState.CallTransport? {
        let call = managedCalls[id] ?? activeCall
        guard callAudioActive, !callReconnecting, audioCallID == id,
              call.flatMap({ UUID(uuidString: $0.id) }) == id, call?.state == .active else { return nil }
        return receivedCallTransport
    }

    private func setReceivedCallTransport(_ transport: RelayLiveState.CallTransport?) {
        guard receivedCallTransport != transport else { return }
        receivedCallTransport = transport
        refreshLiveStatus()
    }

    private func receiveCallAudio(_ packet: Data, over path: CallAudioReport.Transport) {
        let transport: RelayLiveState.CallTransport = path == .wifi ? .wifi : .bluetooth
        guard handshake == .authenticated, !callReconnecting, audioSession == nil || callAudioActive,
              let audio = callAudio, let sequence = audio.receive(packet, wifi: transport == .wifi) else { return }
        let raw = audio.lanPCM && transport == .wifi
        let now = ContinuousClock.now
        audioReport?.recordDownlink(sequence, transport: raw ? .wifiPCM : path, packetMs: raw ? 10 : downlinkPacketMs,
                                    simulated: activeCall?.simulated == true, at: now)
        if activeCall?.simulated == true, testAudioEvidence.supportsEchoReport, !testAudioEvidence.receivedEcho {
            var evidence = testAudioEvidence
            evidence.recordDecoded(sequence)
            if evidence != testAudioEvidence { testAudioEvidence = evidence }
        }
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
                guard coc?.send(entry.packet) == true else { return }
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
            let work = Task.detached(priority: .utility) { () throws -> (RelayData?, LocalVault.PreparedSync?, [RelaySMS], [RelaySMS], Set<String>) in
                var newAlerts: [RelaySMS] = []
                var removed: Set<String> = []
                if updateSMS || updateContacts || updateCalls {
                    var newData = before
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
                        var local = newData.smsLocal ?? SMSLocal()
                        for sms in snapshot.messages where sms.direction == "in" && !known.contains(sms.id) &&
                            !local.isDeleted(sms) && local.overrides[sms.id] == nil {
                            let arrivedDuringImport = sms.date >= (importStartedAt ?? .infinity) && sms.read != true
                            if catchingUp || arrivedDuringImport {
                                local.overrides[sms.id] = false
                            }
                        }
                        newData.smsLocal = local
                        removed.formUnion(newData.mergeSMS(snapshot.messages, cursor: end.smsCursor, more: more))
                        if workflow && end.smsCursor != nil { newData.smsWorkflow = true }
                        if let floor, let ceiling {
                            for index in newData.messages.indices {
                                let sms = newData.messages[index]
                                if sms.direction == "in", let row = sms.row,
                                   (floor...ceiling).contains(SMSPosition(date: Int64(sms.date), row: row)) {
                                    newData.messages[index].read = !snapshot.unreadRows.contains(row)
                                }
                            }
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
                            return (newData, nil, [], [], [])
                        }
                        let prepared = try LocalVault.prepareSyncSave(newData, using: key)
                        return (newData, prepared, cleared, newAlerts, removed)
                    }
                }
                return (nil, nil, [], newAlerts, removed)
            }
            Task { [weak self] in
                do {
                    let (next, prepared, cleared, newAlerts, removed) = try await work.value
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
                            try LocalVault.commitSyncSave(prepared)
                            self.unsavedSMSPages = 0
                        } else {
                            self.unsavedSMSPages += 1
                        }
                        self.data = next
                        if UIApplication.shared.applicationState != .active { self.flushSMSImportCheckpoint() }
                        if !cleared.isEmpty { self.removeSMSNotifications(for: cleared) }
                        if updateContacts { self.indexContacts() }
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
        do {
            try LocalVault.saveLiveCalls(data, using: key)
        } catch {
            feedback = "Couldn’t save recent activity on this iPhone."
        }
    }

    @discardableResult
    private func persist() -> Bool {
        guard vaultRead, let key = dataKey else { return false }
        do {
            try LocalVault.saveData(data, using: key)
            unsavedSMSPages = 0
            return true
        } catch {
            feedback = "Couldn’t save recent activity on this iPhone."
            return false
        }
    }

    private func indexContacts() {
        let previous = namedContacts
        namedContacts.removeAll(keepingCapacity: true)
        for contact in data.visibleContacts where !contact.name.isEmpty {
            let kept = contact.id.hasPrefix(RelayData.keptIDPrefix)
            for phone in contact.numbers where !phone.isEmpty {
                let key = DialLink.addressKey(phone)
                if !kept || namedContacts[key] == nil { namedContacts[key] = contact.name }
            }
        }
        if namedContacts != previous { smsContactRevision &+= 1 }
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
              canReply: canSendSMS && smsDestination(message.address) != nil)
    }

    private func alert(_ body: String, title: String = "", id: String, messageID: String? = nil,
                       codeExpiry: Date? = nil, canReply: Bool = false, replyCall: String? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        if replyCall == nil && (messageID == nil || activeCall?.state != .active) {
            content.sound = (messageID == nil ? SMSAlertTone.system : SMSAlertTone.selected()).notificationSound
        }
        content.threadIdentifier = "android-relay"
        if let messageID {
            let category = codeExpiry != nil ? "relay-sms-code" : "relay-sms"
            content.categoryIdentifier = canReply ? category : category + "-read-only"
            content.userInfo["messageID"] = messageID
            if let codeExpiry {
                content.userInfo["codeExpiry"] = codeExpiry.timeIntervalSince1970
                scheduleSMSCodeNotificationExpiry(codeExpiry)
            }
            content.threadIdentifier = "android-sms"
        }
        if let replyCall {
            content.categoryIdentifier = "relay-call-reply"
            content.userInfo["callID"] = replyCall
        }
        let request = UNNotificationRequest(identifier: id, content: content, trigger: nil)
        let logger = self.logger
        UNUserNotificationCenter.current().add(request) { @Sendable error in
            if error != nil {
                logger.warning("Could not schedule ezcall notification sms=\(messageID != nil, privacy: .public)")
            } else if messageID != nil {
                logger.info("SMS notification accepted by iOS")
            } else if id.hasPrefix("call-") {
                logger.info("Call notification accepted by iOS")
            }
        }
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
        guard action != UNNotificationDefaultActionIdentifier else { enqueueSMSNotification(identifier); return }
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
               sendSMS(to: sms.address, body: reply) != nil {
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
        if !expired.isEmpty { center.removeDeliveredNotifications(withIdentifiers: expired) }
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
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: requestIDs)
        center.removeDeliveredNotifications(withIdentifiers: requestIDs)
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
        persist()
    }

    private func after(_ delay: TimeInterval, _ run: @escaping @MainActor (RelayController) -> Void) -> Timer {
        Timer.scheduledTimer(withTimeInterval: delay, repeats: false) { [weak self] _ in
            MainActor.assumeIsolated {
                if let self { run(self) }
            }
        }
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
        voipToken = credentials.token.map { String(format: "%02x", $0) }.joined()
        syncPushRoutes()
    }

    func pushRegistry(_ registry: PKPushRegistry, didInvalidatePushTokenFor type: PKPushType) {
        guard type == .voIP, let token = voipToken else { return }
        voipToken = nil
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

    private func handleVoIPPush(_ verified: UUID?, mustReport: Bool, completion: @escaping () -> Void) {
        if !mustReport {
            guard let id = verified, !calls.has(id), !pushRings.contains(id),
                  !data.calls.contains(where: { $0.id == id.uuidString.lowercased() && $0.state == .ended }) else {
                completion()
                return
            }
        }
        calls.reportPush(verified ?? UUID(), valid: verified != nil, completion: completion)
        guard let id = verified else { return }
        if managedCalls[id] == nil, activeCall?.id != id.uuidString.lowercased(), pushRings.insert(id).inserted {
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(18))
                guard let self, self.pushRings.remove(id) != nil else { return }
                if self.queuedAnswer == id { self.queuedAnswer = nil }
                self.calls.ended(id, reason: .failed)
                self.resumeSyncAfterCall()
            }
        }
        logger.notice("Authenticated PushKit call wake-up received")
        armSyncDeadline()
        if manager == nil { prepareBluetooth() }
        else { tryConnect() }
    }
}

extension RelayController: @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        defer { publishRelayStatus() }
        guard shouldConnect else {
            if central.state == .poweredOn { central.stopScan() }
            if connectionPaused && isPaired { status = .paused }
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
            stopBluetooth(allowCallRecovery: central.state != .unauthorized && central.state != .unsupported)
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
            if shouldConnect && candidate.identifier == pairing?.peripheralID {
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
              pairingAccessoryID == nil || candidate.identifier == pairingAccessoryID,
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
        guard candidate === peripheral, shouldConnect else {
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
        peripheral = nil
        clearSession()
        central.stopScan()
        retry(preferSavedPeer: false)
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
            if candidate.identifier == pairing?.peripheralID { tryConnect() }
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
        if isReconnecting && shouldConnect {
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
            if !self.send(["type": "audio_coc_v2_ready", "id": offer.id]) {
                self.coc?.close()
                self.coc = nil
            }
        }, onPacket: { [weak self] packet in
            guard let self, self.callMedia == .coc else { return }
            self.receiveCallAudio(packet, over: .l2cap)
        }, onWritable: { [weak self] in
            self?.flushAudioWrite()
        }, onClosed: { [weak self] in
            guard let self else { return }
            if self.callMedia == .coc, self.audioCallID != nil { self.audioReport?.beginRecovery() }
            self.coc = nil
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

