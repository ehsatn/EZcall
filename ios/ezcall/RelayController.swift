import AuthenticationServices
import UniformTypeIdentifiers
import ActivityKit
import CallKit
import Combine
import CoreBluetooth
import CoreFoundation
import CryptoKit
import Foundation
import OSLog
import PushKit
import UIKit
import UserNotifications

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

    struct SimRoutes: Decodable {
        struct Line: Decodable, Identifiable {
            let id: Int
            let label: String
            let calls: Bool
        }

        let lines: [Line]
        let call_default: Int?
        let sms_default: Int?
        let configured: Int?

        func available(calls: Bool) -> [Line] { lines.filter { !calls || $0.calls } }
        func defaultLine(calls: Bool) -> Int? {
            let choices = available(calls: calls)
            let preferred = configured.flatMap { id in !calls || choices.contains { $0.id == id } ? id : nil }
            if let id = preferred ?? (calls ? call_default : sms_default) { return id }
            return choices.count == 1 ? choices.first?.id : nil
        }
    }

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
        let audio: String
        let resume_call: Bool?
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
        let sms_workflow: Int?
        let sms_read_write: Bool?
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
    }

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
    }

    private struct Batch<Row: Decodable>: Decodable {
        let items: [Row]
    }

    private struct StagedSync {
        let id: String
        let smsCursor: String?
        var started = false
        var smsRevoked = false
        var contactsRevoked = false
        var callsRevoked = false
        var unreadRows: Set<Int64> = []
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
    }

    private struct SyncEnd: Decodable {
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
    @Published private(set) var data = RelayData() {
        didSet {
            widgetActivity = WidgetConnection.ActivityCounts(
                unreadMessages: data.unreadIncomingMessageCount,
                newCalls: data.newIncomingCalls.count
            )
            publishWidgetStatus()
            if oldValue.calls != data.calls || oldValue.importedCalls != data.importedCalls ||
                oldValue.messages != data.messages || oldValue.smsLocal?.blocked != data.smsLocal?.blocked {
                publishWidgetHistory()
            }
            if oldValue.messages != data.messages || oldValue.smsLocal?.blocked != data.smsLocal?.blocked {
                refreshPasscodes()
            }
        }
    }
    private var passcodeRefresh: Task<Void, Never>?
    private(set) var widgetActivity = WidgetConnection.ActivityCounts()
    private var allowsWidgetPreviews: Bool?
    struct PhoneCall {
        let id: UUID
        let address: String
        var connectedAt: Date?
        var endFailed = false
    }

    @Published private(set) var phoneCall: PhoneCall?
    @Published private(set) var activeCall: RelayCall?
    @Published private(set) var feedback: String?
    @Published private(set) var testResult: String?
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
    @Published private(set) var callControl = false
    @Published private(set) var enhancedCalls = false
    @Published private(set) var managedCalls: [UUID: RelayCall] = [:]
    private var managedConnectedAt: [UUID: Date] = [:]
    private var takeoverID: UUID?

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
    @Published private(set) var handsetDial: (number: String, sim: Int?, prefersSystemUI: Bool)?

    var needsHandsetAudioWarning: Bool {
        audioMode != .twoWay && !UserDefaults.standard.bool(forKey: Self.handsetAudioWarningKey)
    }

    func resolveHandsetDial(continueCall: Bool) {
        guard let request = handsetDial else { return }
        handsetDial = nil
        guard continueCall else { return }
        UserDefaults.standard.set(true, forKey: Self.handsetAudioWarningKey)
        dial(request.number, sim: request.sim, prefersSystemUI: request.prefersSystemUI)
    }
    @Published private(set) var audioMode = AudioMode.off
    @Published private(set) var callAudioActive = false
    @Published private var receivedCallTransport: RelayLiveState.CallTransport?
    private var lastWiFiAudioAt: ContinuousClock.Instant?
    @Published private(set) var callReconnecting = false
    @Published private(set) var microphone = RelayMicrophonePermission.current
    @Published private(set) var canSendSMS = false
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
    }

    private var pairing: PairingRecord?
    private var pendingSecret: Data?
    private var namedContacts = [String: String]()
    private var namedSuffixes = [String: String]()
    private var manager: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var restoredPeripheral: CBPeripheral?
    private var resettingSubscriptions = Set<CBUUID>()
    private var cancellingConnection = false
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
    private var writes = [Data]()
    private var writing = false
    private var pendingPairDeadline: Timer?
    private var handshakeDeadline: Timer?
    private var retryTimer: Timer?
    private var discoveryRetries = 0
    private var rejected = [UUID: Date]()
    private var ping: (id: String, started: TimeInterval)?
    private var testDeadline: Timer?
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
    private var smsImportStartedAt: Double?
    private var needsSync = false
    private var refreshingInBackground = false
    private var initialized = false
    private var vaultRead = false
    private lazy var calls = CallBridge()
    private var voipRegistry: PKPushRegistry?
    private var voipToken: String?
    private var pushRings = Set<UUID>()
    private var pendingPushDecline: (id: UUID, deadline: ContinuousClock.Instant, sent: Bool)?
    private var pushRoutes = Set<String>()
    private var pushRegistration: Task<Void, Never>?
    private var outgoingDial: (id: UUID, sent: Bool, sim: Int?)?
    private var requestingOutgoingMicrophone = false
    private var outgoingCallIDs = Set<UUID>()
    private(set) var systemCallUIIDs = Set<UUID>()
    private var sentOutgoingCall: PhoneCall? { outgoingDial?.sent == true ? phoneCall : nil }
    private var audioChannel: CBCharacteristic?
    private var pendingAudioWrites: [(packet: Data, readyAt: ContinuousClock.Instant, expires: ContinuousClock.Instant)] = []
    private var nextAudioWriteAt = ContinuousClock.now
    private var audioWriteTimer: Task<Void, Never>?
    private var audioStreamID = UUID()
    private var audioActivation = UUID()
    private var callAudioEngineRunning = false
    private var audioSession: Int?
    private var latestAudioSession = 0
    private var lastReadyID = 0
    private var pendingReadyID: Int?
    private var callAudio: CallAudio?
    private var lanAudio: LanAudio?
    private var audioCallID: UUID?
    private static let callAudioReportKey = "ezcall.lastCallAudioReport"
    private var audioReportCallID: UUID?
    private var audioReport: CallAudioReport?
    private var downlinkPacketMs = 20
    private var reportingLANPCM = false
    @Published private(set) var lastCallAudioReport = UserDefaults.standard.string(forKey: RelayController.callAudioReportKey)
    @Published private(set) var muted = false
    private var canResumeCall = false
    private var supportsAudioRedirect = false
    private var supportsAudioRouteV2 = false
    private var queuedAnswer: UUID?
    private var resumeRequested = false
    private var recoveryDeadline: ContinuousClock.Instant?
    private var recoveryTimer: Timer?
    private var recoveryTask = UIBackgroundTaskIdentifier.invalid
    private var pendingHangUp: (id: UUID, deadline: ContinuousClock.Instant)?
    private var dialDeadlines = [UUID: Timer]()
    private var smsWorkflow = false
    private var smsReadRequest: SMSReadRequest?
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

    func becameActive() {
        start()
        protectedDataBecameAvailable()
        refreshAlerts()
        refreshLiveStatus()
        refreshPasscodes()
        microphone = RelayMicrophonePermission.current
        if let recoveryDeadline, ContinuousClock.now >= recoveryDeadline { expireCallRecovery() }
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
        data.smsLocal?.blocked.contains(where: { Self.samePhone($0, address) }) == true
    }

    private func widgetRecord(id: String, address: String, detail: String, date: Date) -> WidgetConnection.History.Record {
        .init(token: widgetToken(id), title: String(name(for: address).prefix(80)), detail: detail, date: date,
              canCall: DialLink.number(from: address) != nil,
              canMessage: smsDestination(address) != nil && !isWidgetMessageBlocked(address))
    }

    private func widgetToken(_ id: String) -> String {
        Data(SHA256.hash(data: Data(id.utf8))).base64EncodedString()
    }

    func widgetHistoryAddress(for action: WidgetConnection.HistoryAction) -> String? {
        if action.section == .messages {
            return widgetMessages.first { widgetToken($0.id) == action.token }.map { threadAddress(for: $0.address) }
        }
        guard let address = widgetCalls.first(where: { widgetToken($0.id) == action.token })?.address else { return nil }
        switch action.kind {
        case .call: return DialLink.number(from: address)
        case .message:
            guard smsDestination(address) != nil, !isWidgetMessageBlocked(address) else { return nil }
            return threadAddress(for: address)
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
    }

    func pair(with code: String) -> Bool {
        guard vaultRead else {
            feedback = "Unlock this iPhone to read the saved link."
            return false
        }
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
        prepareBluetooth()
        return true
    }

    func cancelPairing() {
        guard isPairing else { return }
        pendingPairDeadline?.invalidate()
        pendingSecret = nil
        isPairing = false
        rejected.removeAll()
        stopBluetooth()
        feedback = nil
        status = .unlinked
    }

    func setConnectionPaused(_ paused: Bool) {
        guard isPaired, paused != connectionPaused else { return }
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
                              senderAddress: message.address,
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

    func forgetPhone(keepingData: Bool = false, acknowledging id: String? = nil) {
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
            testResult = nil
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
        guard status == .connected, !testing else { return }
        testing = true
        testResult = nil
        let id = UUID().uuidString
        ping = (id, ProcessInfo.processInfo.systemUptime)
        send(type: "ping", id: id)
        guard testing else { return }
        testDeadline = after(10) { relay in
            relay.finishTest("Android didn’t respond. Move the phones closer and try again.")
        }
    }

    var canSync: Bool {
        status == .connected && receivedCapabilities && !callReconnecting && audioCallID == nil && !syncing && smsReadRequest == nil
    }

    var importingSMS: Bool { incrementalSync && sharing?.texts == true && (data.smsImportComplete != true || (smsWorkflow && data.smsWorkflow != true)) }

    func checkForUpdates() {
        guard incrementalSync || lastSyncedAt == nil else { return }
        syncNow()
    }

    func refreshInBackground() async {
        start()
        refreshAlerts()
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
        guard canSync else { return }
        syncing = true
        syncResult = nil
        let id = UUID().uuidString
        let cursor = incrementalSync ? (smsWorkflow && data.smsWorkflow != true ? "0:0" : data.smsCursor ?? "0:0") : nil
        if importingSMS, smsImportStartedAt == nil { smsImportStartedAt = Date().timeIntervalSince1970 * 1_000 }
        sync = StagedSync(id: id, smsCursor: cursor)
        needsSync = false
        send(SyncRequest(id: id, callHistory: sharesCallHistory ? true : nil,
                         callHistoryLimit: sharesCallHistory ? RelayCall.historyLimit : nil,
                         callHistoryVersion: sharesCallHistory ? data.callHistoryVersion : nil,
                         smsWorkflow: smsWorkflow ? 1 : nil, smsCursor: cursor,
                         contactsVersion: incrementalSync ? data.contactsVersion : nil))
        armSyncDeadline()
    }

    func enableAlerts() {
        let center = UNUserNotificationCenter.current()
        center.requestAuthorization(options: [.alert, .sound]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.refreshAlerts() }
        }
    }

    /// Places a call on Android's SIM through the iOS call interface.
    func dial(_ number: String, sim: Int? = nil, prefersSystemUI: Bool = false) {
        let trimmed = number.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, phoneCall == nil, !requestingOutgoingMicrophone else { return }
        guard !CarrierEntry.isCode(trimmed) else {
            report("Use Carrier code (USSD) in Keypad to send this code.")
            return
        }
        guard status == .connected, canDial else {
            report(status == .connected ? "Turn on Call control in ezcall on Android to call from iPhone."
                : "Connect to your Android to make calls.")
            return
        }
        if needsHandsetAudioWarning {
            if handsetDial == nil { handsetDial = (trimmed, sim, prefersSystemUI) }
            return
        }
        if audioMode == .twoWay, RelayMicrophonePermission.current == .undetermined,
           UIApplication.shared.applicationState == .active {
            requestingOutgoingMicrophone = true
            requestMicrophone { [weak self] in
                guard let self else { return }
                self.requestingOutgoingMicrophone = false
                if self.microphone == .granted { self.dial(trimmed, sim: sim, prefersSystemUI: prefersSystemUI) }
                else { self.report(Self.outgoingMicrophoneRequired) }
            }
            return
        }
        if let message = outgoingAudioProblem { report(message); return }
        let id = UUID()
        outgoingCallIDs.insert(id)
        if prefersSystemUI { systemCallUIIDs.insert(id) }
        prepareOutgoingDial(id, number: trimmed, sim: sim)
        requestOutgoingCall(id, number: trimmed)
    }

    private var outgoingAudioProblem: String? {
        if audioMode == .twoWay, RelayMicrophonePermission.current != .granted { return Self.outgoingMicrophoneRequired }
        return nil
    }

    private func prepareOutgoingDial(_ id: UUID, number: String, sim: Int? = nil) {
        outgoingDial = (id, false, sim)
        feedback = nil
        phoneCall = PhoneCall(id: id, address: number)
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

    func sendSMS(to address: String, body: String, sim: Int? = nil, completion: ((Bool, String) -> Void)? = nil) -> String? {
        guard status == .connected, canSendSMS, smsRequest == nil,
              data.smsLocal?.blocked.contains(address) != true,
              let destination = smsDestination(address),
              data.smsLocal?.blocked.contains(where: { smsDestination($0) == destination }) != true,
              !body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              body.utf8.count <= 1_024 else { return nil }
        let id = UUID().uuidString.lowercased()
        if smsStatusLookup, let pairing {
            do { try LocalVault.savePendingSMS(id, using: pairing.cacheKey) }
            catch {
                feedback = "Couldn’t save this SMS request on this iPhone."
                return nil
            }
        }
        smsStatus = nil
        smsChecking = false
        smsRequest = id
        smsCompletion = completion
        outgoingSMS = OutgoingSMS(id: id, address: address, body: body, date: Date(), sim: sim,
                                  canStoreInHistory: smsMessageIDSupported)
        sendingSMS = true
        send(OutgoingRequest(type: "sms_send", id: id, address: destination, body: body, sim: sim))
        if smsRequest != nil {
            smsDeadline = after(35) { relay in
                relay.checkSMS(id)
            }
        }
        return id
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
        let visible = local.muted.union(local.blocked)
        edit(&local)
        let suppressed = local.muted.union(local.blocked).subtracting(visible)
        let affected = next.messages.filter { local.deleted.contains($0.id) || suppressed.contains($0.address) }
        next.messages.removeAll { local.deleted.contains($0.id) }
        next.smsLocal = local
        guard saveLocalData(next) else { return false }
        removeSMSNotifications(for: affected)
        return true
    }

    func deleteSMSConversation(_ address: String) {
        let ids = Set(data.messages.lazy.filter { $0.address == address }.map(\.id))
        guard !ids.isEmpty, editSMSLocal({ local in
            local.delete(ids)
            local.pinned?.remove(address)
            local.muted.remove(address)
        }) else { return }
        if let outgoingSMS, outgoingSMS.address == address { discardOutgoingSMS(outgoingSMS.id) }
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
        guard let key = dataKey else { return false }
        do {
            try LocalVault.saveData(next, using: key)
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

    private func flushSMSRead() {
        guard status == .connected, smsWorkflow, smsReadRequest == nil, !syncing,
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
        LocalVault.clearPendingSMS()
        smsRequest = nil
        smsChecking = false
        let completion = smsCompletion
        smsCompletion = nil
        sendingSMS = false
        smsStatus = (id, sent, message)
        if sent {
            if let outgoing = outgoingSMS, outgoing.id == id, outgoing.canStoreInHistory, sharing?.texts != false {
                let copyID = messageID.flatMap { Self.validDigest($0) ? $0 : nil } ?? "sent:" + id
                var next = data
                if next.smsLocal?.deleted.contains(copyID) == true {
                    outgoingSMS = nil
                } else {
                    if let index = next.messages.firstIndex(where: { $0.id == copyID }) {
                        next.messages[index].confirmedSend = true
                    } else {
                        next.receiveSMS(RelaySMS(id: copyID, address: outgoing.address, body: outgoing.body,
                                                date: outgoing.date.timeIntervalSince1970 * 1_000, direction: "out",
                                                confirmedSend: copyID == messageID ? true : nil))
                    }
                    next.reconcileSentSMS()
                    if saveLocalData(next) { outgoingSMS = nil }
                }
            }
            needsSync = true
            syncNow()
        }
        completion?(sent, message)
    }

    // MARK: CallKit actions

    private var pushKeys: [Data] { [pairing?.secret, pairing?.next].compactMap { $0 } }

    private func syncPushRoutes(revoking tokenToRevoke: String? = nil) {
        guard let token = tokenToRevoke ?? voipToken else { return }
        let wanted: Set<String> = connectionPaused || tokenToRevoke != nil ? [] : Set(pushKeys.map { secret in
            HMAC<SHA256>.authenticationCode(for: Data("ezcall-voip-route-v1".utf8), using: SymmetricKey(data: secret))
                .map { String(format: "%02x", $0) }.joined()
        })
        let removed = pushRoutes.subtracting(wanted)
        pushRoutes = wanted
        pushRegistration?.cancel()
        pushRegistration = Task { [weak self] in
            for (routes, revoke) in [(removed, true), (wanted, false)] {
                for route in routes {
                    guard !Task.isCancelled else { return }
                    var request = URLRequest(url: URL(string: "https://ezcall-push.chbkn.dev/v1/device")!)
                    request.httpMethod = "POST"
                    request.timeoutInterval = 10
                    request.setValue("Bearer \(route)", forHTTPHeaderField: "Authorization")
                    request.setValue("application/json", forHTTPHeaderField: "Content-Type")
                    request.httpBody = try? JSONSerialization.data(withJSONObject: ["token": token, "revoke": revoke])
                    do {
                        let (_, response) = try await URLSession.shared.data(for: request)
                        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                        self?.logger.info("Push registration HTTP \(status, privacy: .public)")
                    } catch {
                        if !Task.isCancelled { self?.logger.info("Push registration request did not complete") }
                    }
                }
            }
        }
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
        send(type: "call_answer", id: id.uuidString.lowercased())
        if handshake == .authenticated {
            queuedAnswer = nil
            logger.info("Sent answer request to Android")
        }
    }

    func callHangUp(_ id: UUID) {
        if pushRings.remove(id) != nil {
            pendingPushDecline = (id, ContinuousClock.now.advanced(by: .seconds(15)), false)
            clearCallPresentation(id)
            tryConnect()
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
        if data.declineRingingCall(id.uuidString.lowercased()) { persist() }
        if handshake != .authenticated, callReconnecting,
           sentOutgoingCall?.id == id || activeCall.flatMap({ UUID(uuidString: $0.id) }) == id,
           let recoveryDeadline {
            pendingHangUp = (id, recoveryDeadline)
            logger.notice("Queued SIM hangup during Bluetooth recovery")
        }
        clearCallPresentation(id)
        guard handshake == .authenticated else { return }
        logger.notice("Sending SIM hangup over Bluetooth")
        sendHangUp(id)
    }

    private func sendHangUp(_ id: UUID) {
        send(type: "call_end", id: id.uuidString.lowercased())
        // Android can cancel a dial before it has a final Telecom call to report.
        guard handshake == .authenticated, sentOutgoingCall?.id == id, phoneCall?.connectedAt == nil else { return }
        if callReconnecting { finishCallRecovery() }
        if activeCall.flatMap({ UUID(uuidString: $0.id) }) == id { activeCall = nil }
        managedCalls.removeValue(forKey: id)
        managedConnectedAt.removeValue(forKey: id)
        closeOutgoingDial(id)
    }

    private func consumePushDecline(_ call: RelayCall) -> Bool {
        guard let decline = pendingPushDecline, call.id == decline.id.uuidString.lowercased() else { return false }
        guard call.state == .ringing, call.call_control != false, ContinuousClock.now < decline.deadline else {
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
        if callReconnecting, activeCall.flatMap({ UUID(uuidString: $0.id) }) == id {
            finishCallRecovery()
            activeCall = nil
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
            if needsHandsetAudioWarning && (appIsActive || canNotify) {
                if handsetDial == nil {
                    handsetDial = (number, nil, true)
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
        // CallKit can end its presentation while the Android SIM call is still live.
        guard outgoingDial?.id != id else { return }
        systemCallUIIDs.remove(id)
        guard phoneCall?.id == id else { return }
        phoneCall = nil
        let callID = id.uuidString.lowercased()
        if activeCall?.id == callID, activeCall?.call_control == false { return }
        if managedCalls[id] == nil, data.endCalls(matching: id.uuidString.lowercased()) { persist() }
    }

    func endPhoneCall(_ id: UUID) {
        guard let call = phoneCall, call.id == id else { return }
        phoneCall?.endFailed = false
        if calls.has(id), !call.endFailed || sentOutgoingCall?.id != id {
            calls.requestEnd(id)
        } else if outgoingDial?.id == id {
            if outgoingDial?.sent == false { closeOutgoingDial(id) }
            else if handshake == .authenticated || callReconnecting { callHangUp(id) }
            else { phoneCallEndFailed(id) }
        }
    }

    func phoneCallEndFailed(_ id: UUID) {
        guard phoneCall?.id == id else { return }
        phoneCall?.endFailed = true
    }

    var canPlayKeypadTones: Bool { !calls.hasOngoingCall }

    var canMutePhoneCall: Bool { callAudioActive && callAudio?.uplink == true }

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
        self.muted = muted
        callAudio?.muted = muted
        audioReport?.add("Microphone muted=\(muted)")
        if muted { pendingAudioWrites.removeAll(keepingCapacity: true) }
    }

    func callAudioSession(_ active: Bool) {
        guard !callReconnecting, let callAudio else { return }
        if active {
            guard !callAudioEngineRunning else { return }
            let activation = UUID()
            audioActivation = activation
            do {
                try callAudio.start(activation: activation) { [weak self] in
                    DispatchQueue.main.async {
                        guard let self, self.audioActivation == activation, self.callAudioEngineRunning else { return }
                        self.notifyPhoneAudio(ready: true)
                    }
                }
                callAudioEngineRunning = true
                callAudioActive = audioSession == nil
                audioReport?.add("CallKit audio active; microphone=\(callAudio.uplink)")
                if audioSession == nil && callAudio.uplink { notifyPhoneAudio(ready: true) }
            } catch {
                callAudioActive = false
                audioReport?.add("CallKit audio engine failed to start")
                notifyPhoneAudio(ready: false)
                logger.error("Call audio engine failed: \(error.localizedDescription, privacy: .public)")
                feedback = "Couldn’t start call audio on this iPhone."
            }
        } else {
            pauseAudioEngine()
            audioReport?.bluetoothWritable()
            audioReport?.add("CallKit audio paused")
            notifyPhoneAudio(ready: false)
        }
    }

    private func pauseAudioEngine() {
        audioActivation = UUID()
        callAudioEngineRunning = false
        callAudioActive = false
        lastWiFiAudioAt = nil
        setReceivedCallTransport(nil)
        if let counters = callAudio?.playbackCounters {
            audioReport?.add("BLE playout: underruns=\(counters.underruns) trims=\(counters.trims)")
        }
        callAudio?.stop()
        pendingAudioWrites.removeAll(keepingCapacity: true)
        audioWriteTimer?.cancel()
        audioWriteTimer = nil
        nextAudioWriteAt = .now
    }

    func confirmTestAudio(_ id: UUID) -> Bool {
        guard handshake == .authenticated, !callReconnecting,
              activeCall?.state == .active, activeCall?.test_audio_confirmation == true,
              activeCall?.simulated == true, activeCall?.id == id.uuidString.lowercased() else { return false }
        send(type: "test_audio_heard", id: id.uuidString.lowercased())
        return handshake == .authenticated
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
        let key = Self.phoneKey(address)
        if let name = namedContacts[key] { return name }
        return Self.suffixKey(key).flatMap { namedSuffixes[$0] }
    }

    /// The address of an existing SMS thread with this number, so contacts open the right conversation.
    func threadAddress(for number: String) -> String {
        data.messages.first { Self.samePhone($0.address, number) }?.address ?? number
    }

    /// The synced contact that owns a phone number.
    func contact(for address: String) -> RelayContact? {
        guard !address.isEmpty else { return nil }
        return data.visibleContacts.first { contact in contact.numbers.contains { Self.samePhone($0, address) } }
    }

    private static func samePhone(_ left: String, _ right: String) -> Bool {
        let leftKey = phoneKey(left), rightKey = phoneKey(right)
        if leftKey == rightKey { return true }
        guard let suffix = suffixKey(leftKey) else { return false }
        return suffixKey(rightKey) == suffix
    }

    private func restoreVault() {
        let unlocked = UIApplication.shared.isProtectedDataAvailable
        do {
            let record = try LocalVault.loadPairing(canInitialize: unlocked)
            inboxKey = try LocalVault.inboxKey()
            pairing = record
            do {
                if let key = dataKey { data = try LocalVault.loadData(using: key) }
                if let archive = try LocalVault.loadArchive() {
                    let key = dataKey ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
                    var restored = data
                    restored.keepHistory(from: archive)
                    try LocalVault.keepInboxKey(key)
                    inboxKey = key
                    try LocalVault.saveData(restored, using: key)
                    data = restored
                    try LocalVault.removeArchive()
                }
                if record != nil {
                    lastSyncedAt = UserDefaults.standard.object(forKey: lastSyncPreference) as? Date
                }
            } catch {
                guard unlocked else { throw error }
                feedback = "Couldn’t read the saved inbox. Sync to refresh it."
            }
            if let record, let id = LocalVault.pendingSMS(using: record.cacheKey) {
                smsRequest = id
                smsStatusLookup = true
                sendingSMS = true
            }
            vaultRead = true
            isPaired = record != nil
            indexContacts()
            guard record != nil else { return }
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
        } catch {
            status = .unavailable
            feedback = "Unlock this iPhone to read the saved link."
        }
    }

    private func refreshAlerts() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            DispatchQueue.main.async {
                guard let self else { return }
                self.alerts = settings.authorizationStatus
                self.allowsWidgetPreviews = WidgetConnection.allowsPreviews(settings)
                self.publishWidgetHistory()
            }
        }
    }

    private var shouldConnect: Bool {
        isPairing || (pairing != nil && !connectionPaused)
    }

    private func prepareBluetooth() {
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
        if preferSavedPeer, let id = pairing?.peripheralID,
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
        let revisitRejectedPeers = isPairing && rejected.values.contains { $0 > Date() }
        manager.scanForPeripherals(withServices: [service],
                                   options: revisitRejectedPeers ? [CBCentralManagerScanOptionAllowDuplicatesKey: true] : nil)
    }

    private func connect(_ candidate: CBPeripheral) {
        guard let manager, peripheral == nil, shouldConnect else { return }
        manager.stopScan()
        peripheral = candidate
        candidate.delegate = self
        status = .connecting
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
        handshakeDeadline = after(seconds) { $0.dropPeer(message) }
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
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .idle
        acknowledgingUnpair = false
        clientKey = nil
        usesReceiverKeys = false
        controlSubscribed = false
        writeChannel = nil
        audioChannel = nil
        discoveringRelay = false
        discoveredRelayService = nil
        controlOutput = nil
        audioOutput = nil
        audioSubscriptionFailed = false
        pendingAudioWrites.removeAll(keepingCapacity: true)
        resettingSubscriptions.removeAll()
        reader = FrameReader()
        link = nil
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
            if data.endCalls() { persist() }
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
        canDial = false
        canSendSMS = false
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
        if testing { finishTest("The Bluetooth link was interrupted.") }
        if syncing { finishSync("Sync was interrupted. Previous items were kept.") }
    }

    private func beginCallRecovery() -> Bool {
        guard canResumeCall || callReconnecting else { return false }
        let id: UUID
        let address: String
        if let outgoing = sentOutgoingCall {
            (id, address) = (outgoing.id, outgoing.address)
        } else if let call = activeCall, let callID = UUID(uuidString: call.id), calls.has(callID),
                  call.state == .active || call.state == .dialing ||
                    (call.state == .ringing && call.simulated != true && (callControl || callReconnecting)) {
            (id, address) = (callID, call.address)
        } else {
            return false
        }
        if let recoveryDeadline { return ContinuousClock.now < recoveryDeadline }
        recoveryDeadline = ContinuousClock.now.advanced(by: .seconds(18))
        callReconnecting = true
        if audioCallID == id {
            audioReport?.bluetoothWritable()
            audioReport?.add("Bluetooth disconnected; recovering the call")
        }
        pauseAudioEngine()
        pendingReadyID = nil
        calls.setReconnecting(id, name: name(for: address), reconnecting: true)
        logger.info("Call waiting for Bluetooth recovery")
        recoveryTask = UIApplication.shared.beginBackgroundTask(withName: "Bluetooth call recovery") { [weak self] in
            Task { @MainActor in self?.expireCallRecovery() }
        }
        recoveryTimer = after(18) { $0.expireCallRecovery() }
        return true
    }

    private func finishCallRecovery() {
        recoveryTimer?.invalidate()
        recoveryTimer = nil
        recoveryDeadline = nil
        callReconnecting = false
        if recoveryTask != .invalid {
            UIApplication.shared.endBackgroundTask(recoveryTask)
            recoveryTask = .invalid
        }
    }

    private func expireCallRecovery() {
        guard callReconnecting else { return }
        queuedAnswer = nil
        finishCallRecovery()
        stopAudio()
        if let id = sentOutgoingCall?.id ?? activeCall.flatMap({ UUID(uuidString: $0.id) }) {
            closeOutgoingDial(id)
            calls.ended(id, reason: .failed)
            if data.endCalls(matching: id.uuidString.lowercased()) { persist() }
        }
        activeCall = nil
    }

    private func requestCallRecovery() {
        guard !resumeRequested, let recoveryDeadline, let call = activeCall,
              call.state == .active || call.state == .dialing,
              let id = UUID(uuidString: call.id), sentOutgoingCall.map({ $0.id == id }) ?? true else { return }
        if sentOutgoingCall?.id == id, !calls.has(id) {
            finishCallRecovery()
            if needsSync { checkForUpdates() }
            return
        }
        guard canResumeCall, ContinuousClock.now < recoveryDeadline else {
            expireCallRecovery()
            return
        }
        resumeRequested = true
        send(["type": "call_resume", "id": id.uuidString.lowercased(), "audio": audioCallID == id ? "1" : "0"])
    }

    private func resumeCall(_ result: CallResumed) {
        guard resumeRequested, let recoveryDeadline, let call = activeCall,
              UUID(uuidString: call.id) == result.id else { return }
        guard ContinuousClock.now < recoveryDeadline else {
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
        if isPairing && rejectDuringPairing {
            rejected = rejected.filter { $0.value > Date() }
            if rejected.count < 32 { rejected[peripheral.identifier] = Date().addingTimeInterval(8) }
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

    private func enqueue(_ body: Data) throws {
        guard let peripheral, writeChannel != nil else { throw WireError.malformed }
        let packet = try RelayWire.frame(body)
        let size = min(peripheral.maximumWriteValueLength(for: .withResponse),
                       peripheral.maximumWriteValueLength(for: .withoutResponse), 180)
        guard size > 0 else { throw WireError.malformed }
        for offset in stride(from: 0, to: packet.count, by: size) {
            writes.append(Data(packet.dropFirst(offset).prefix(size)))
        }
        nextWrite()
    }

    private func nextWrite() {
        guard !writing, let piece = writes.first, let peripheral, let writeChannel else { return }
        writing = true
        peripheral.writeValue(piece, for: writeChannel, type: .withResponse)
    }

    private func startHandshake() {
        guard handshake == .idle, writeChannel != nil, controlSubscribed else { return }
        status = .authenticating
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

    private func send(_ envelope: some Encodable) {
        do {
            let payload = try JSONEncoder().encode(envelope)
            guard let body = try link?.seal(payload) else { throw WireError.malformed }
            try enqueue(body)
        } catch {
            dropPeer("The secure link was interrupted.")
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
        guard let peripheral else { return }
        let cacheKey = pairing?.cacheKey ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let record = PairingRecord(secret: used, next: next, cacheKey: cacheKey, peripheralID: peripheral.identifier)
        do {
            try LocalVault.savePairing(record)
        } catch {
            if isPairing {
                cancelPairing()
                feedback = "Couldn’t save the link securely. Unlock this iPhone and try again."
            } else {
                send(["type": "ready", "unpair": "1", "audio_pairs": "1", "call_progress": "1", "audio_route_v2": "1", "lan_audio": "1", "lan_pcm_10": "1", "call_controls": "1", "call_ownership": "1"])
            }
            return
        }
        pairing = record
        if isPairing {
            vaultRead = true
            isPaired = true
            isPairing = false
            pendingSecret = nil
            pendingPairDeadline?.invalidate()
            rejected.removeAll()
            data.callsViewedAt = .now
            persist()
            lastSyncedAt = nil
            UserDefaults.standard.removeObject(forKey: lastSyncPreference)
            indexContacts()
            outgoingSMS = nil
        }
        send(["type": "ready", "unpair": "1", "rekey": "1", "audio_pairs": "1", "call_progress": "1", "audio_route_v2": "1", "lan_audio": "1", "lan_pcm_10": "1", "call_controls": "1", "call_ownership": "1",
              "device_name": UIDevice.current.model])
    }

    private func completeHandshake() {
        handshakeDeadline?.invalidate()
        handshakeDeadline = nil
        handshake = .authenticated
        status = .connected
        syncPushRoutes()
        if audioSubscriptionFailed, let peripheral, let audioOutput {
            subscribe(to: audioOutput, on: peripheral)
        }
        logger.info("Relay authenticated")
        feedback = nil
        needsSync = true
        if let pendingHangUp {
            self.pendingHangUp = nil
            if ContinuousClock.now < pendingHangUp.deadline {
                logger.notice("Sending queued SIM hangup after Bluetooth recovery")
                sendHangUp(pendingHangUp.id)
            }
        }
    }

    private func handle(_ header: Header, payload: Data) throws {
        guard !acknowledgingUnpair else { return }
        switch header.type {
        case "unpair":
            guard let id = header.id, UUID(uuidString: id) != nil else { throw WireError.malformed }
            forgetPhone(acknowledging: id)
        case "pong":
            guard let ping, ping.id == header.id else { return }
            let elapsed = (ProcessInfo.processInfo.systemUptime - ping.started) * 1_000
            finishTest(ezText("Round-trip verified · %lld ms", Int64(max(1, Int(elapsed.rounded())))))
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
            if consumePushDecline(call) { return }
            let pushedID = UUID(uuidString: call.id).flatMap { pushRings.remove($0) }
            defer {
                if let pushedID, call.state == .ringing, call.call_control != false, queuedAnswer == pushedID {
                    phoneCall = PhoneCall(id: pushedID, address: call.address)
                    sendQueuedAnswer(pushedID)
                }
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
            if !simulated { data.update(call) }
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
            if !simulated { persist() }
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
        case "capabilities":
            let capabilities = try decoder.decode(Capabilities.self, from: payload)
            let firstCapabilities = !receivedCapabilities
            callControl = capabilities.control
            enhancedCalls = capabilities.call_controls == true
            canDial = capabilities.dial
            canResumeCall = capabilities.resume_call == true
            supportsAudioRedirect = capabilities.audio_route == true
            supportsAudioRouteV2 = capabilities.audio_route_v2 == true
            if !receivedCapabilities, capabilities.audio_retry == true {
                send(type: "audio_retry_support", id: UUID().uuidString.lowercased())
            }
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
                if data.endCalls(except: currentID) { persist() }
            }
            if callReconnecting { requestCallRecovery() }
            audioMode = AudioMode(rawValue: capabilities.audio) ?? .off
            canSendSMS = capabilities.send_sms ?? false
            incrementalSync = capabilities.incremental_sync == true
            smsWorkflow = capabilities.sms_workflow == 1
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
        case "audio_start":
            startAudio(try decoder.decode(AudioStart.self, from: payload))
        case "audio_active":
            let route = try decoder.decode(AudioActive.self, from: payload)
            guard route.id == audioCallID, route.audio_session == audioSession, route.ready_id == pendingReadyID,
                  callAudioEngineRunning, !callReconnecting, ["normal", "redirect"].contains(route.mode) else { return }
            callAudioActive = true
            feedback = nil
            audioReport?.add("Sender call audio active in \(route.mode) mode")
        case "audio_retry", "audio_stop":
            let notice = try decoder.decode(Notice.self, from: payload)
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
            if data.endCalls(matching: notice.id) { persist() }
            report(String((notice.message ?? "Android couldn’t complete the call action.").prefix(200)))
        case "sync_begin", "sms_batch", "sms_unread_batch", "contacts_batch", "calls_batch", "sync_end", "error":
            try handleSync(header, payload: payload)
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

    func takeHandsetCall(_ call: RelayCall) {
        guard availableHandsetCall?.id == call.id, let id = UUID(uuidString: call.id), takeoverID == nil else { return }
        let submit: @MainActor () -> Void = { [weak self] in
            guard let self, self.availableHandsetCall?.id == call.id, self.takeoverID == nil else { return }
            guard RelayMicrophonePermission.current == .granted else {
                self.report("Allow microphone access to take the call.")
                return
            }
            self.takeoverID = id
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

    func requestPhoneCallHold(_ id: UUID, held: Bool) { calls.requestHold(id, held: held) }

    func canSendSystemTone(_ id: UUID) -> Bool {
        enhancedCalls && callControl && handshake == .authenticated && managedCalls[id]?.owned == true &&
            managedCalls[id]?.state == .active
    }

    private func receiveManagedCall(_ call: RelayCall, id: UUID) {
        if call.state != .ended, outgoingCallIDs.contains(id),
           outgoingDial?.id != id, !calls.has(id) { return }
        let previous = managedCalls[id]
        if previous == nil && call.state != .ended && managedCalls.count >= 8 { return }
        let isNew = data.deletedCallIDs?.contains(call.id) != true && !data.calls.contains { $0.id == call.id }
        data.update(call)
        persist()
        if call.state == .ended {
            managedCalls.removeValue(forKey: id)
            managedConnectedAt.removeValue(forKey: id)
            if takeoverID == id { takeoverID = nil }
            if callReconnecting, activeCall?.id == call.id { finishCallRecovery() }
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
                phoneCall = PhoneCall(id: visibleID, address: visibleCall.address, connectedAt: managedConnectedAt[visibleID])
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
            if isNew && (call.simulated == true || (callControl && audioMode == .twoWay)) {
                requestMicrophone()
            }
            if callControl || call.simulated == true, let id {
                let alertID = notificationID("call", call.id)
                calls.reportIncoming(id, address: call.address, name: name(for: call.address),
                                     simulated: call.simulated == true, hold: call.hold == true) { [weak self] in
                    guard let self, activeCall?.id == call.id, activeCall?.state == .ringing,
                          activeCall?.call_control != false else { return }
                    alert(ezText("Incoming call on Android"), id: alertID)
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

    private func startAudio(_ start: AudioStart) {
        guard !callReconnecting, let id = UUID(uuidString: start.id), acceptsCallAudio(id),
              let key = Data(base64Encoded: start.key), key.count == 32 else { return }
        let session = supportsAudioRouteV2 ? start.audio_session : nil
        if let session, session <= latestAudioSession { return }
        stopAudio()
        audioCallID = id
        audioSession = session
        if let session { latestAudioSession = session }
        let streamID = audioStreamID
        armSyncDeadline()
        let maxWrite = peripheral?.maximumWriteValueLength(for: .withoutResponse) ?? 0
        let payloadLimit = min(AudioSeal.maxGattPacket, maxWrite) - AudioSeal.overhead
        let uplink = start.uplink && audioChannel != nil && payloadLimit > 0 &&
            RelayMicrophonePermission.current == .granted
        let lanPCM = session != nil && start.lan_pcm_10 == true
        downlinkPacketMs = start.audio_pairs == true ? 40 : 20
        if audioReportCallID != id {
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
            let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown"
            audioReportCallID = id
            audioReport = CallAudioReport(device: "\(UIDevice.current.model), iOS \(UIDevice.current.systemVersion), app \(version) (\(build))")
        }
        audioReport?.add("BLE media at setup: GATT")
        if lanPCM { audioReport?.add("Wi-Fi downlink offered: 10 ms PCM; microphone uses paced Bluetooth") }
        audioReport?.add("Audio setup: uplink=\(uplink) payload=\(payloadLimit) bytes downlinkPacketMs=\(downlinkPacketMs)")
        do {
            let microphoneEvent: (@Sendable (String, ContinuousClock.Instant) -> Void)?
            if audioReport != nil {
                microphoneEvent = { [weak self] detail, at in
                    DispatchQueue.main.async {
                        guard let self, self.audioStreamID == streamID else { return }
                        self.audioReport?.add(detail, at: at)
                    }
                }
            } else {
                microphoneEvent = nil
            }
            let audio = try CallAudio(key: key, uplink: uplink, payloadLimit: payloadLimit,
                                      pairFrames: start.audio_pairs == true, lanPCM: lanPCM, senderDtmf: start.dtmf == true,
                                      routeChanged: { [weak self] in
                DispatchQueue.main.async {
                    guard let self, self.audioStreamID == streamID, self.calls.audioActive else { return }
                    self.audioReport?.add("AVAudioEngine route changed")
                    self.callAudioSession(false)
                    self.callAudioSession(true)
                }
            }, microphoneEvent: microphoneEvent) { [weak self] packet, activation, capturedAt in
                let deadline = capturedAt.advanced(by: CallAudio.microphoneBudget)
                DispatchQueue.main.async {
                    guard let self, self.audioStreamID == streamID, self.audioActivation == activation,
                          self.callAudio?.uplink == true, self.callAudioActive, !self.muted else { return }
                    self.audioReport?.encoded += 1
                    guard ContinuousClock.now < deadline else {
                        self.audioReport?.expired += 1
                        return
                    }
                    // Keep the paced microphone path when direct Wi-Fi PCM is available for playback.
                    if lanPCM || self.lanAudio?.send(packet, expires: deadline) != true {
                        self.queueBluetoothAudio(packet, readyAt: capturedAt, expires: deadline)
                    }
                }
            }
            audio.muted = muted
            callAudio = audio
            if audioSession != nil, let hosts = start.lan_hosts, let port = start.lan_port {
                lanAudio = LanAudio(hosts: hosts, port: port, key: key, onAudio: { [weak self] packet in
                    guard let self, self.audioStreamID == streamID else { return }
                    self.receiveCallAudio(packet, over: .wifi)
                }, onFallback: { [weak self] packet, expires in
                    guard !lanPCM, let self, self.audioStreamID == streamID else { return }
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
            audioReport?.add("Could not create the call audio engine")
            logger.error("Call audio couldn't start")
            feedback = "Couldn’t start call audio on this iPhone."
        }
    }

    private func stopAudio() {
        let stoppedCall = audioCallID
        let offeredLanAudio = lanAudio != nil
        lanAudio?.close()
        lanAudio = nil
        pauseAudioEngine()
        callAudio = nil
        audioCallID = nil
        audioStreamID = UUID()
        audioSession = nil
        lastReadyID = 0
        pendingReadyID = nil
        if let stoppedCall {
            if audioReportCallID == stoppedCall, audioReport != nil {
                audioReport?.bluetoothWritable()
                audioReport?.finishDownlink(packetMs: reportingLANPCM ? 10 : downlinkPacketMs,
                                            transport: reportingLANPCM ? "Wi-Fi PCM" : offeredLanAudio ? "Call" : "BLE")
                audioReport?.add("Receiver closed the audio stream")
                lastCallAudioReport = audioReport?.text
                UserDefaults.standard.set(lastCallAudioReport, forKey: Self.callAudioReportKey)
            }
            armSyncDeadline()
            if needsSync, UIApplication.shared.applicationState == .active { checkForUpdates() }
        }
        reportingLANPCM = false
    }

    private func queueBluetoothAudio(_ packet: Data, readyAt: ContinuousClock.Instant, expires: ContinuousClock.Instant) {
        guard callAudio?.uplink == true, callAudioActive, !muted, ContinuousClock.now < expires else { return }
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

    private func receiveCallAudio(_ packet: Data, over transport: RelayLiveState.CallTransport) {
        guard handshake == .authenticated, !callReconnecting, audioSession == nil || callAudioActive,
              let audio = callAudio, let sequence = audio.receive(packet, wifi: transport == .wifi) else { return }
        let raw = audio.lanPCM && transport == .wifi
        if raw != reportingLANPCM {
            audioReport?.finishDownlink(packetMs: reportingLANPCM ? 10 : downlinkPacketMs,
                                        transport: reportingLANPCM ? "Wi-Fi PCM" : "BLE")
            reportingLANPCM = raw
        }
        audioReport?.recordDownlink(sequence, simulated: activeCall?.simulated == true)
        let now = ContinuousClock.now
        if transport == .wifi { lastWiFiAudioAt = now }
        if transport.canReplaceWiFi(after: lastWiFiAudioAt?.duration(to: now)) {
            setReceivedCallTransport(transport)
        }
    }

    private func flushAudioWrite() {
        guard !pendingAudioWrites.isEmpty else { return }
        guard handshake == .authenticated, !callReconnecting, callAudio?.uplink == true, callAudioActive,
              !muted, let peripheral, let audioChannel else {
            pendingAudioWrites.removeAll(keepingCapacity: true)
            return
        }
        let now = ContinuousClock.now
        let maxBytes = min(AudioSeal.maxGattPacket, peripheral.maximumWriteValueLength(for: .withoutResponse))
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
        guard peripheral.canSendWriteWithoutResponse else {
            audioReport?.bluetoothBlocked(at: now)
            return
        }
        audioReport?.bluetoothWritable(at: now)
        // A microphone tap may deliver several 20 ms frames at once. Space them out before the sender's audio queue.
        if now >= nextAudioWriteAt {
            let entry = pendingAudioWrites[0]
            peripheral.writeValue(entry.packet, for: audioChannel, type: .withoutResponse)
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

    private func handleSync(_ header: Header, payload: Data) throws {
        guard var stage = sync, stage.id == header.id else { return }
        stage.bytes += payload.count
        // The sender streams 5,000 contacts with up to 24 escaped numbers each, plus one SMS page.
        guard stage.bytes <= 72 * 1_024 * 1_024 else { throw WireError.malformed }
        switch header.type {
        case "sync_begin":
            guard !stage.started else { throw WireError.malformed }
            stage.started = true
            sync = stage
        case "sms_batch":
            let rows = try decoder.decode(Batch<RelaySMS>.self, from: payload).items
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
            let updateSMS = !stage.smsRevoked && sharing?.texts != false &&
                (!stage.messages.isEmpty || end.smsCursor != data.smsCursor || completingImport || floor != nil)
            let updateContacts = !stage.contactsRevoked && sharing?.contacts != false &&
                (stage.smsCursor == nil || end.contactsVersion != nil)
            if end.callHistoryVersion != nil && !Self.validDigest(end.callHistoryVersion) { throw WireError.malformed }
            let updateCalls = end.callHistoryVersion != nil && sharesCallHistory && !stage.callsRevoked
            guard let key = dataKey else { throw WireError.malformed }
            do {
                var newAlerts: [RelaySMS] = []
                if updateSMS || updateContacts || updateCalls {
                    var newData = data
                    if updateCalls {
                        newData.replaceImportedCalls(stage.calls)
                        newData.callHistoryVersion = end.callHistoryVersion
                    }
                    if updateSMS {
                        let known = Set(data.messages.map(\.id))
                        let now = Date().timeIntervalSince1970 * 1_000
                        let catchingUp = data.smsImportComplete == true && (!smsWorkflow || data.smsWorkflow == true) &&
                            stage.smsCursor.map { $0 != "0:0" } == true
                        var local = newData.smsLocal ?? SMSLocal()
                        for sms in stage.messages where sms.direction == "in" && !known.contains(sms.id) &&
                            !local.deleted.contains(sms.id) && local.overrides[sms.id] == nil {
                            let arrivedDuringImport = sms.date >= (smsImportStartedAt ?? .infinity) && sms.read != true
                            if catchingUp || arrivedDuringImport {
                                local.overrides[sms.id] = false
                            }
                        }
                        newData.smsLocal = local
                        newData.mergeSMS(stage.messages, cursor: end.smsCursor, more: more)
                        if smsWorkflow && end.smsCursor != nil { newData.smsWorkflow = true }
                        if let floor, let ceiling {
                            for index in newData.messages.indices {
                                let sms = newData.messages[index]
                                if sms.direction == "in", let row = sms.row,
                                   (floor...ceiling).contains(SMSPosition(date: Int64(sms.date), row: row)) {
                                    newData.messages[index].read = !stage.unreadRows.contains(row)
                                }
                            }
                        }
                        for sms in stage.messages where !known.contains(sms.id) && sms.read != true &&
                            (catchingUp || sms.date >= (smsImportStartedAt ?? .infinity)) &&
                            ((now - 180_000)...(now + 60_000)).contains(sms.date) {
                            if let notification = newData.recordSMSAlert(sms.id) {
                                newAlerts.append(notification)
                            }
                        }
                    }
                    if updateContacts {
                        newData.replaceContacts(stage.contacts)
                        newData.contactsVersion = end.contactsVersion
                    }
                    if updateContacts || newData.callHistoryVersion != data.callHistoryVersion ||
                       newData.importedCalls != data.importedCalls ||
                       newData.deletedCallIDs != data.deletedCallIDs ||
                       newData.smsCursor != data.smsCursor || newData.messages != data.messages ||
                       newData.smsImportComplete != data.smsImportComplete || newData.smsWorkflow != data.smsWorkflow {
                        try LocalVault.saveData(newData, using: key)
                        let unread = floor == nil ? Set<String>() : Set(data.messages.filter(data.unread).map(\.id))
                        data = newData
                        if !unread.isEmpty {
                            removeSMSNotifications(for: data.messages.filter { unread.contains($0.id) && !data.unread($0) })
                        }
                        if updateContacts { indexContacts() }
                    }
                }
                logger.info("SMS sync committed rows=\(stage.messages.count, privacy: .public) more=\(more, privacy: .public) alerts=\(newAlerts.count, privacy: .public)")
                newAlerts.forEach(alertSMS)
                if sharesContacts && (updateContacts || !more) { ContactCopies.shared.refresh(from: data.contacts) }
                if more {
                    needsSync = true
                } else {
                    smsImportStartedAt = nil
                    let now = Date()
                    lastSyncedAt = now
                    UserDefaults.standard.set(now, forKey: lastSyncPreference)
                }
                finishSync(more ? nil : "Messages and contacts are up to date.", nextPage: more)
            } catch {
                logger.warning("SMS sync could not save local data")
                finishSync("Couldn’t save the update. Previous items were kept.")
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

    @discardableResult
    private func persist() -> Bool {
        guard let key = dataKey else { return false }
        do {
            try LocalVault.saveData(data, using: key)
            return true
        } catch {
            feedback = "Couldn’t save recent activity on this iPhone."
            return false
        }
    }

    private func indexContacts() {
        namedContacts.removeAll(keepingCapacity: true)
        namedSuffixes.removeAll(keepingCapacity: true)
        for contact in data.visibleContacts where !contact.name.isEmpty {
            let kept = contact.id.hasPrefix(RelayData.keptIDPrefix)
            for phone in contact.numbers where !phone.isEmpty {
                let key = Self.phoneKey(phone)
                if !kept || namedContacts[key] == nil { namedContacts[key] = contact.name }
                if let suffix = Self.suffixKey(key), namedSuffixes[suffix] == nil { namedSuffixes[suffix] = contact.name }
            }
        }
        EzcallSiriShortcuts.updateAppShortcutParameters()
        publishWidgetHistory()
    }

    /// Matches national and international forms of a number, such as 0912… and +98912….
    private static func suffixKey(_ key: String) -> String? {
        guard key.count >= 9, key.allSatisfy(\.isNumber) else { return nil }
        return String(key.suffix(9))
    }

    private static func phoneKey(_ value: String) -> String {
        let validFormatting = CharacterSet(charactersIn: "+- ()")
        let digits = value.filter(\.isNumber)
        if !digits.isEmpty,
           value.unicodeScalars.allSatisfy({ validFormatting.contains($0) || CharacterSet.decimalDigits.contains($0) }) {
            return digits
        }
        return value.lowercased()
    }

    private func alertSMS(_ message: RelaySMS) {
        let muted = data.smsLocal?.muted.contains(message.address) == true
        let blocked = data.smsLocal?.blocked.contains(message.address) == true
        if muted || blocked || alerts == .denied {
            logger.info("SMS alert skipped muted=\(muted, privacy: .public) blocked=\(blocked, privacy: .public) authorization=\(self.alerts.rawValue, privacy: .public)")
            return
        }
        let body = message.body.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? ezText("New message on Android") : message.body
        alert(body, title: name(for: message.address), id: notificationID("message", message.id),
              messageID: message.id, hasCode: SMSCode.extract(message.body) != nil,
              canReply: canSendSMS && smsDestination(message.address) != nil)
    }

    private func alert(_ body: String, title: String = "", id: String, messageID: String? = nil,
                       hasCode: Bool = false, canReply: Bool = false) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        if messageID == nil || activeCall?.state != .active {
            content.sound = .default
        }
        content.threadIdentifier = "android-relay"
        if let messageID {
            let category = hasCode ? "relay-sms-code" : "relay-sms"
            content.categoryIdentifier = canReply ? category : category + "-read-only"
            content.userInfo["messageID"] = messageID
            content.threadIdentifier = "android-sms"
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
        guard sharing?.texts != false, let sms = data.messages.first(where: { $0.id == identifier }),
              data.smsLocal?.blocked.contains(sms.address) != true else { return }
        switch action {
        case "relay-sms-read": markSMS([sms.id], read: true)
        case "relay-sms-copy":
            if let code = SMSCode.extract(sms.body) {
                UIPasteboard.general.setItems([[UTType.plainText.identifier: code]],
                    options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(120)])
            }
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
        guard !messages.isEmpty else { return }
        let messageIDs = Set(messages.map(\.id))
        let requestIDs = messageIDs.map { notificationID("message", $0) }
        let identifiers = messageIDs.union(requestIDs)
        openedSMSNotifications.removeAll { identifiers.contains($0) }
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: requestIDs)
        center.removeDeliveredNotifications(withIdentifiers: requestIDs)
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
        // Android holds bulk sync frames until the call's audio stream stops.
        guard syncing, audioCallID == nil else { return }
        syncDeadline = after(25) { relay in
            relay.logger.warning("SMS and contacts sync timed out")
            relay.finishSync("Android didn’t finish sync. Previous items were kept.")
        }
    }

    private func finishSync(_ result: String?, nextPage: Bool = false) {
        syncDeadline?.invalidate()
        syncDeadline = nil
        sync = nil
        syncing = false
        syncResult = result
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

    private func finishTest(_ result: String) {
        testDeadline?.invalidate()
        testDeadline = nil
        ping = nil
        testing = false
        testResult = result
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
        calls.reportPush(verified ?? UUID(), valid: verified != nil, completion: completion)
        guard let id = verified else { return }
        if managedCalls[id] == nil, activeCall?.id != id.uuidString.lowercased(), pushRings.insert(id).inserted {
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(18))
                guard let self, self.pushRings.remove(id) != nil else { return }
                if self.queuedAnswer == id { self.queuedAnswer = nil }
                self.calls.ended(id, reason: .failed)
            }
        }
        logger.notice("Authenticated PushKit call wake-up received")
        tryConnect()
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
        peripheral = nil
        clearSession()
        central.stopScan()
        retry(preferSavedPeer: false)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral candidate: CBPeripheral, error: Error?) {
        handleDisconnect(candidate, using: central, isReconnecting: false)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral candidate: CBPeripheral,
                        timestamp: CFAbsoluteTime, isReconnecting: Bool, error: Error?) {
        handleDisconnect(candidate, using: central, isReconnecting: isReconnecting)
    }

    private func handleDisconnect(_ candidate: CBPeripheral, using central: CBCentralManager, isReconnecting: Bool) {
        guard candidate === peripheral else {
            if candidate.identifier == pairing?.peripheralID { tryConnect() }
            return
        }
        if cancellingConnection {
            finishCancellation()
            return
        }
        guard isReconnecting || candidate.state != .connected else { return }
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
            if error == nil, let value = characteristic.value {
                receiveCallAudio(value, over: .bluetooth)
            }
            return
        }
        guard characteristic === controlOutput, handshake != .idle else { return }
        guard error == nil, let value = characteristic.value else {
            dropPeer("The Bluetooth stream was interrupted.")
            return
        }
        do {
            for frame in try reader.read(value) {
                try receive(frame)
                if handshake == .idle { break }
            }
        } catch {
            dropPeer("Couldn’t verify the secure link. Check the code on Android.", rejectDuringPairing: true)
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse candidate: CBPeripheral) {
        guard candidate === peripheral else { return }
        audioReport?.bluetoothWritable()
        flushAudioWrite()
    }

    func peripheral(_ candidate: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard candidate === peripheral, characteristic === writeChannel, writing else { return }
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

