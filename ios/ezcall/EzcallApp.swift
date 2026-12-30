import AuthenticationServices
import AppIntents
import AVFoundation
import BackgroundTasks
import Contacts
import Intents
import SwiftUI
import UIKit
import OSLog
import UserNotifications

extension SMSAlertTone {
    var notificationSound: UNNotificationSound {
        fileName.map { UNNotificationSound(named: UNNotificationSoundName(rawValue: $0)) } ?? .default
    }

    static var previewID: String { "sms-sound-preview" }
}

private struct RelaySceneID: EnvironmentKey {
    static let defaultValue: String? = nil
}

extension EnvironmentValues {
    var relaySceneID: String? {
        get { self[RelaySceneID.self] }
        set { self[RelaySceneID.self] = newValue }
    }
}

private struct RelayWindow<Content: View>: View {
    @State private var sceneID: String?
    let content: (String?) -> Content

    var body: some View {
        content(sceneID)
            .environment(\.relaySceneID, sceneID)
            .background(Reader { sceneID = $0 }.accessibilityHidden(true))
    }

    private struct Reader: UIViewRepresentable {
        let report: (String) -> Void

        func makeUIView(context: Context) -> SceneView {
            let view = SceneView()
            view.isUserInteractionEnabled = false
            view.report = report
            return view
        }

        func updateUIView(_ uiView: SceneView, context: Context) { uiView.report = report }

        final class SceneView: UIView {
            var report: ((String) -> Void)?

            override func didMoveToWindow() {
                super.didMoveToWindow()
                DispatchQueue.main.async { [weak self] in
                    guard let self, let identifier = self.window?.windowScene?.session.persistentIdentifier else { return }
                    self.report?(identifier)
                }
            }
        }
    }
}

@main
@MainActor
struct EzcallApp: App {
    private static let refreshID = "app.xcall.relay.refresh"
    private static let navigation = Logger(subsystem: "app.xcall.relay", category: "Navigation")
    @UIApplicationDelegateAdaptor(EzcallDelegate.self) private var appDelegate
    @StateObject private var relay = RelayController.shared
    @State private var settings = false
    @State private var phoneToolDestination: PhoneToolDestination?
    @State private var minimizedCall: UUID?
    @State private var pendingRedial: PendingRedial?
    @State private var redialError = ""
    @State private var showRedialError = false
    @State private var defaultCallNumber: String?
    @State private var tab = HomeTab.recents
    @State private var lastPhoneTab = HomeTab.recents
    @State private var callListID = UUID()
    @State private var showsMissedCalls = false
    @State private var contactQuery = ""
    @State private var searchListID = UUID()
    @State private var messagePath: [MessageDestination] = []
    @State private var pendingMessage: MessageDestination?
    @State private var messageSearch = ""
    @State private var messageDockSafeBottom: CGFloat = 0
    @State private var selectingMessageThreads = false
    @State private var messageFilter = "inbox"
    @State private var showingScheduledSMS = false
    @State private var composingMessage = false
    @State private var composeRecipient: String?
    @State private var composeText = ""
    @State private var pendingDefaultMessage: String?
    @State private var messageFallbackRecipient: String?
    @State private var choosingCallRecipient = false
    @State private var pendingCallback: Callback?
    @State private var pendingWidgetAction: WidgetConnection.HistoryAction?
    @AppStorage("setupComplete") private var setupComplete = false
    @AppStorage(IOSUpdatePolicy.minimumBuildKey) private var minimumSupportedBuild = 0
    @AppStorage(EzcallLanguage.preference) private var language = EzcallLanguage.en
    @AppStorage(EzcallAppearance.preference) private var appearance = EzcallAppearance.system
    @Environment(\.scenePhase) private var scenePhase

    private struct PendingRedial: Equatable {
        let number: String
        let deadline: ContinuousClock.Instant
        var requiresIdle = false
        var fromDefaultCalling = false
    }

    private struct Callback {
        let number: String
        var missed = false
    }

    private enum HomeTab: String, CaseIterable {
        case modem = "Modem"
        case recents = "Calls", contacts = "Contacts", keypad = "Keypad", search = "Search", messages = "Messages"

        var icon: String {
            switch self {
            case .modem: "wifi.router.fill"
            case .recents: "clock.fill"
            case .contacts: "person.crop.circle.fill"
            case .keypad: "circle.grid.3x3.fill"
            case .search: "magnifyingglass"
            case .messages: "message.fill"
            }
        }
    }

    var body: some Scene {
        WindowGroup {
            RelayWindow { id in
                ProtectedWindow { windowContent(sceneID: id) }
                    .environment(\.locale, language.locale)
                    .environment(\.layoutDirection, language.direction)
                    .preferredColorScheme(appearance.colorScheme)
            }
        }
        .backgroundTask(.appRefresh(Self.refreshID)) {
            await relay.refreshInBackground()
            await scheduleRefresh()
        }
        .onChange(of: visibleCallID) { _ in presentVisibleCall() }
        .onChange(of: scenePhase) { phase in scenePhaseChanged(phase) }
        .onChange(of: relay.isPaired) { paired in
            if !paired {
                BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
                settings = false
                pendingRedial = nil
                tab = .recents
                showsMissedCalls = false
                contactQuery = ""
                composingMessage = false
                composeRecipient = nil
                composeText = ""
                pendingDefaultMessage = nil
                messagePath = []
                choosingCallRecipient = false
                pendingCallback = nil
                pendingWidgetAction = nil
                relay.widgetHistoryIntent = nil
            } else {
                if relay.usesModem { tab = .modem }
                settings = false
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openPhoneToolIfReady()
                openWidgetActionIfReady()
                openDefaultMessageIfReady()
            }
        }
    }

    private func scenePhaseChanged(_ phase: ScenePhase) {
        if phase == .active {
            ContactCopies.shared.resumeCleanup()
            relay.becameActive()
            dialRecentIfReady()
            openSMSNotificationIfReady()
            openSiriDestinationIfReady()
            openWidgetActionIfReady()
            openDefaultMessageIfReady()
            presentVisibleCall()
        } else if phase == .background {
            relay.flushSMSImportCheckpoint()
            scheduleRefresh()
        }
    }

    private func windowContent(sceneID: String?) -> some View {
        ZStack {
            if updateRequired {
                RequiredUpdateView()
                    .safeAreaInset(edge: .top, spacing: 0) {
                        if let call = relay.phoneCall, call.id == minimizedCall,
                           !relay.systemCallUIIDs.contains(call.id) { ongoingBar(call) }
                    }
            } else {
                availableContent(sceneID: sceneID)
            }
        }
        .onAppear {
            presentVisibleCall()
            scenePhaseChanged(scenePhase)
        }
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            await relay.waitUntilVaultReady()
            guard !Task.isCancelled else { return }
            if relay.isPaired && !relay.usesModem { await SenderTunnel.shared.refresh(relay: relay) }
            await IOSUpdatePolicy.refreshMinimumSupportedBuild()
        }
        .onChange(of: updateRequired) { required in
            guard required else { return }
            pendingRedial = nil
            pendingCallback = nil
            pendingWidgetAction = nil
            relay.widgetHistoryIntent = nil
            pendingDefaultMessage = nil
            messageFallbackRecipient = nil
            if let choice = relay.dialSIMChoice { relay.resolveDialSIM(choice.id, placingCall: false) }
        }
        .environment(\.locale, language.locale)
        .environment(\.layoutDirection, language.direction)
        .preferredColorScheme(appearance.colorScheme)
    }

    private var updateRequired: Bool {
        IOSUpdatePolicy.requiresUpdate(installedBuild: IOSUpdatePolicy.installedBuild,
                                       minimumSupportedBuild: minimumSupportedBuild)
    }

    private func availableContent(sceneID: String?) -> some View {
        routedContent(sceneID: sceneID)
            .task(id: scenePhase) {
                guard scenePhase == .active else { return }
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(300)) } catch { return }
                    relay.checkForUpdates()
                }
            }
            .onChange(of: relay.vaultLoading) { loading in
                guard !loading else { return }
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openWidgetActionIfReady()
                openDefaultMessageIfReady()
                dialRecentIfReady()
                openPhoneToolIfReady()
            }
            .onChange(of: relay.canDial) { _ in dialRecentIfReady() }
            .onChange(of: relay.awaitingSIMStatus) { _ in dialRecentIfReady() }
            .onChange(of: relay.dialSIMChoice?.id) { _ in appDelegate.presentDialSIMChoice(relay: relay) }
            .task(id: pendingRedial) {
                guard let redial = pendingRedial else { return }
                do { try await Task.sleep(until: redial.deadline, clock: .continuous) }
                catch { return }
                guard !Task.isCancelled, pendingRedial == redial else { return }
                dialRecentIfReady()
            }
            .alert("Couldn’t Redial", isPresented: $showRedialError) {
                if let number = defaultCallNumber {
                    Button("Use iPhone Phone") {
                        if let url = URL(string: "telephony:\(number)") { UIApplication.shared.open(url) }
                    }
                }
                Button("OK", role: .cancel) {}
            } message: {
                Text([ezText(redialError), defaultCallNumber].compactMap { $0 }.joined(separator: "\n"))
            }
            .alert(messageFallbackRecipient?.contains("@") == true
                   ? LocalizedStringKey("Use Messages for Email Addresses")
                   : LocalizedStringKey("Link Your Android to Send SMS"), isPresented: Binding(
                get: { messageFallbackRecipient != nil },
                set: { if !$0 { messageFallbackRecipient = nil } }
            ), presenting: messageFallbackRecipient) { recipient in
                Button("Open Messages") {
                    var destination = URLComponents()
                    destination.scheme = "sms"
                    destination.path = recipient
                    if let url = destination.url { UIApplication.shared.open(url) }
                }
                Button("Cancel", role: .cancel) {}
            } message: { recipient in
                Text(recipient)
            }
            .alert("Call Audio Unavailable", isPresented: Binding(
                get: { relay.handsetDial != nil && (relay.handsetDial?.sceneID == nil || relay.handsetDial?.sceneID == sceneID) },
                set: { if !$0 { relay.resolveHandsetDial(continueCall: false) } }
            )) {
                Button("Continue Call") { relay.resolveHandsetDial(continueCall: true) }
                Button("Cancel", role: .cancel) { relay.resolveHandsetDial(continueCall: false) }
            } message: {
                Text(LocalizedStringKey(RelayController.handsetAudioWarning))
            }
            .alert(pendingCallback?.missed == true ? LocalizedStringKey("Call Back Last Missed Call") : "Call",
                   isPresented: callbackShown, presenting: pendingCallback) { callback in
                Button("Call") { relay.dial(callback.number, sceneID: sceneID) }
                Button("Cancel", role: .cancel) {}
            } message: { callback in
                Text(callback.number)
            }
    }

    private var callbackShown: Binding<Bool> {
        Binding(get: { pendingCallback != nil }, set: { if !$0 { pendingCallback = nil } })
    }

    private func routedContent(sceneID: String?) -> some View {
        appContent(sceneID: sceneID)
            .sheet(isPresented: $settings, onDismiss: {
                phoneToolDestination = nil
                showPendingMessage()
                openDefaultMessageIfReady()
                openSiriDestinationIfReady()
            }) {
                settingsNavigation
            }
            .onOpenURL(perform: openURL)
            .onContinueUserActivity("INStartCallIntent", perform: redial)
            .onContinueUserActivity("INStartAudioCallIntent", perform: redial)
            .onAppear {
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openPhoneToolIfReady()
                openWidgetActionIfReady()
            }
            .onChange(of: setupComplete) { _ in openPhoneToolIfReady() }
            .onChange(of: relay.phoneToolDestination) { _ in openPhoneToolIfReady() }
            .onChange(of: relay.smsNotificationDestination) { _ in openSMSNotificationIfReady() }
            .onChange(of: relay.siriDestination) { _ in openSiriDestinationIfReady() }
            .onChange(of: relay.widgetHistoryIntent) { _ in openWidgetActionIfReady() }
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
                openSMSNotificationIfReady()
            }
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openWidgetActionIfReady()
                openDefaultMessageIfReady()
                dialRecentIfReady()
            }
            .onChange(of: setupComplete) { _ in
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openWidgetActionIfReady()
                openDefaultMessageIfReady()
                dialRecentIfReady()
            }
    }

    private func scheduleRefresh() {
        guard relay.isPaired, relay.lastSyncedAt != nil else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.refreshID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    private func openSMSNotificationIfReady() {
        guard !relay.vaultLoading else { return }
        // The App's scenePhase can be stale here, so ask UIKit whether a scene is in front.
        let active = UIApplication.shared.connectedScenes.contains { $0.activationState == .foregroundActive }
        guard !updateRequired, active, relay.isPaired, readyForHome,
              UIApplication.shared.isProtectedDataAvailable,
              let destination = relay.smsNotificationDestination, let messageID = destination.messageID else { return }
        let closingSettings = settings
        settings = false
        if let id = relay.phoneCall?.id { minimizedCall = id }
        selectingMessageThreads = false
        tab = .messages
        pendingMessage = destination
        relay.consumeSMSNotification(messageID)
        // The settings sheet's dismissal shows the conversation once the sheet has closed.
        if !closingSettings { showPendingMessage() }
    }

    private func showPendingMessage() {
        guard tab == .messages, !settings, let destination = pendingMessage else { return }
        pendingMessage = nil
        // A path set while the Messages stack is still being created, or a sheet is closing, is dropped.
        DispatchQueue.main.async {
            messagePath = [destination]
            Self.navigation.info("SMS notification conversation shown")
        }
    }

    private func openSiriDestinationIfReady() {
        guard !relay.vaultLoading else { return }
        guard !updateRequired, scenePhase == .active, relay.isPaired, readyForHome,
              UIApplication.shared.isProtectedDataAvailable,
              let destination = relay.siriDestination else { return }
        if settings {
            settings = false
            return
        }
        if composingMessage && destination != .message { return }
        relay.siriDestination = nil
        switch destination {
        case .call:
            choosingCallRecipient = true
            tab = .contacts
        case .message:
            if let id = relay.phoneCall?.id { minimizedCall = id }
            tab = .messages
            if !composingMessage { messagePath = [] }
            composingMessage = true
        case .missedCalls:
            if let id = relay.phoneCall?.id { minimizedCall = id }
            showsMissedCalls = true
            callListID = UUID()
            tab = .recents
        case .search(let name):
            if let id = relay.phoneCall?.id { minimizedCall = id }
            contactQuery = name
            searchListID = UUID()
            tab = .search
        case .confirmCallback(let number):
            pendingCallback = Callback(number: number, missed: true)
        }
    }

    private func openWidgetActionIfReady() {
        guard !relay.vaultLoading else { return }
        guard !updateRequired, scenePhase == .active, relay.isPaired, readyForHome,
              UIApplication.shared.isProtectedDataAvailable else { return }
        let intent = relay.widgetHistoryIntent
        guard let action = intent ?? pendingWidgetAction else { return }
        relay.widgetHistoryIntent = nil
        pendingWidgetAction = nil
        guard let destination = relay.widgetHistoryDestination(for: action) else {
            openURL(action.fallbackURL)
            return
        }
        settings = false
        if action.kind == .call {
            if intent != nil {
                pendingRedial = PendingRedial(number: destination.address, deadline: .now + .seconds(12), requiresIdle: true)
                dialRecentIfReady()
            } else {
                pendingCallback = Callback(number: destination.address)
            }
        } else {
            if let id = relay.phoneCall?.id { minimizedCall = id }
            tab = .messages
            messagePath = [destination]
        }
    }

    private func openURL(_ url: URL) {
        if #available(iOS 18.2, *) {
            switch url.scheme?.lowercased() {
            case "tel":
                guard !updateRequired, let number = DialLink.number(from: url) else { return }
                if pendingRedial?.fromDefaultCalling == true, pendingRedial?.number == number { return }
                relay.start()
                pendingCallback = nil
                pendingRedial = PendingRedial(number: number, deadline: .now + .seconds(12),
                                              requiresIdle: true, fromDefaultCalling: true)
                dialRecentIfReady()
                return
            case "im":
                guard !updateRequired, let recipient = DialLink.messageRecipient(from: url) else { return }
                if composingMessage, composeRecipient == recipient { return }
                pendingDefaultMessage = recipient
                openDefaultMessageIfReady()
                return
            default:
                break
            }
        }
        if let action = WidgetConnection.HistoryAction(url: url) {
            pendingWidgetAction = action
            openWidgetActionIfReady()
            return
        }
        switch WidgetDestination(rawValue: url.absoluteString) {
        case .calls:
            settings = false
            showsMissedCalls = false
            callListID = UUID()
            tab = .recents
        case .messages:
            settings = false
            messagePath = []
            tab = .messages
        case .status:
            settings = true
        case nil:
            break
        }
    }

    private func openDefaultMessageIfReady() {
        guard !relay.vaultLoading else { return }
        guard !updateRequired, scenePhase == .active, UIApplication.shared.isProtectedDataAvailable,
              !composingMessage, let recipient = pendingDefaultMessage else { return }
        if settings {
            settings = false
            return
        }
        if recipient.contains("@") || !relay.isPaired || !readyForHome || (relay.usesModem && !relay.canSendSMS) {
            pendingDefaultMessage = nil
            messageFallbackRecipient = recipient
            return
        }
        pendingDefaultMessage = nil
        if let id = relay.phoneCall?.id { minimizedCall = id }
        composeRecipient = recipient
        composingMessage = true
    }

    private func composerDismissed() {
        composeRecipient = nil
        composeText = ""
        openDefaultMessageIfReady()
        openSiriDestinationIfReady()
    }

    private var visibleCallID: UUID? {
        guard let id = relay.phoneCall?.id, id != minimizedCall, !relay.systemCallUIIDs.contains(id) else { return nil }
        return id
    }

    // A data modem does not need the phone's microphone setup. Never mark phone setup complete here.
    private var readyForHome: Bool { setupComplete || relay.usesModem }

    private var visibleNewCallCount: Int {
        guard tab == .recents, !showsMissedCalls, !settings, scenePhase == .active else { return 0 }
        return relay.widgetActivity.newCalls
    }

    private func presentVisibleCall() {
        appDelegate.presentCall(visibleCallID, relay: relay) { id in
            if relay.phoneCall?.id == id { minimizedCall = id }
        }
    }

    @ViewBuilder
    private func appContent(sceneID: String?) -> some View {
        if relay.vaultLoading {
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity).accessibilityLabel("Inbox")
        } else if relay.isPaired ? readyForHome : relay.hasLocalInbox {
            VStack(spacing: 0) {
                if relay.liveStatusActive {
                    Button(action: openSettings) {
                        RelayStatusBadge(state: relay.liveStatusState)
                            .padding(.horizontal, 12)
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
                if let call = relay.phoneCall, call.id == minimizedCall,
                   !relay.systemCallUIIDs.contains(call.id) { ongoingBar(call) }
                IncomingSMSReply(relay: relay)
                if let call = relay.availableHandsetCall {
                    takeCallButton(call, sceneID: sceneID)
                        .padding(.horizontal)
                }
                homeTabs
            }
            .onChange(of: tab) { selected in
                if selected != .contacts { choosingCallRecipient = false }
                if selected != .messages { lastPhoneTab = selected }
            }
            .task(id: visibleNewCallCount) {
                guard !Task.isCancelled, visibleNewCallCount > 0 else { return }
                relay.markCallsViewed()
            }
            .sheet(isPresented: $composingMessage, onDismiss: composerDismissed) {
                NavigationStack {
                    NewMessageView(relay: relay, initialText: composeText, initialRecipient: composeRecipient ?? "")
                }
            }
            .environment(\.openSMSForward, { text in
                guard !composingMessage else { return }
                composeText = text
                composingMessage = true
            })
            .alert(ezText(relay.notice ?? ""), isPresented: noticeShown) {
                if relay.notice == RelayController.outgoingMicrophoneRequired {
                    Button("Open Settings") {
                        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
                    }
                }
                Button("OK", role: .cancel) {}
            }
        } else if !relay.isPaired {
            NavigationStack { PairView(relay: relay).toolbar { settingsMenu } }
        } else {
            NavigationStack { SetupPermissionsView(relay: relay) { setupComplete = true }.toolbar { settingsMenu } }
        }
    }

    @ViewBuilder
    private func takeCallButton(_ call: RelayCall, sceneID: String?) -> some View {
        let button = Button { relay.takeHandsetCall(call, sceneID: sceneID) } label: {
            Label("Take Android call", systemImage: "phone.arrow.down.left")
                .frame(minHeight: 44)
        }
        if #available(iOS 26, *) { button.buttonStyle(.glass) }
        else { button.buttonStyle(.bordered) }
    }

    @ToolbarContentBuilder private var settingsMenu: some ToolbarContent {
        ToolbarItem(placement: .navigationBarTrailing) {
            Button(action: openSettings) {
                Label("Settings", systemImage: "gearshape")
            }
        }
        ToolbarItem(placement: .navigationBarLeading) {
            AppReviewLink().labelStyle(.iconOnly)
        }
    }

    private var noticeShown: Binding<Bool> {
        Binding(get: { relay.notice != nil && !settings },
                set: { if !$0 { relay.notice = nil } })
    }

    private func redial(_ activity: NSUserActivity) {
        guard !updateRequired else { return }
        let handle: INPersonHandle?
        switch activity.interaction?.intent {
        case let intent as INStartCallIntent:
            guard intent.callCapability != .videoCall, intent.destinationType != .voicemail,
                  intent.destinationType != .emergency else { return }
            let contacts = intent.contacts?.isEmpty == false ? intent.contacts : intent.callRecordToCallBack?.participants
            handle = contacts?.count == 1 ? contacts?.first?.personHandle : nil
        case let intent as INStartAudioCallIntent:
            handle = intent.contacts?.count == 1 ? intent.contacts?.first?.personHandle : nil
        default:
            return
        }
        guard let handle, handle.type == .phoneNumber,
              let number = handle.value, !number.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            showRedialFailure("This recent call doesn’t have a phone number.")
            return
        }
        relay.start()
        if relay.vaultLoading {
            pendingRedial = PendingRedial(number: number, deadline: ContinuousClock.now + .seconds(12))
            return
        }
        guard relay.isPaired else {
            showRedialFailure("Link your Android to ezcall, then try again.")
            return
        }
        pendingRedial = PendingRedial(number: number, deadline: ContinuousClock.now + .seconds(12))
        dialRecentIfReady()
    }

    private func dialRecentIfReady() {
        guard !updateRequired, let redial = pendingRedial else { return }
        if ContinuousClock.now >= redial.deadline {
            pendingRedial = nil
            showRedialFailure("Connect to Android and turn on Call control, then try again.",
                              fallbackNumber: redial.fromDefaultCalling ? redial.number : nil)
            return
        }
        if relay.vaultLoading { return }
        if redial.fromDefaultCalling {
            guard scenePhase == .active, UIApplication.shared.isProtectedDataAvailable else { return }
            guard relay.isPaired, readyForHome else {
                pendingRedial = nil
                showRedialFailure("Link your Android to ezcall, then try again.", fallbackNumber: redial.number)
                return
            }
        }
        guard relay.isPaired, relay.status == .connected, relay.canDial, !relay.awaitingSIMStatus else { return }
        if redial.requiresIdle, relay.phoneCall != nil {
            pendingRedial = nil
            showRedialFailure("Finish the current call first.")
            return
        }
        if relay.audioMode == .twoWay, RelayMicrophonePermission.current == .undetermined,
           UIApplication.shared.applicationState != .active { return }
        pendingRedial = nil
        relay.dial(redial.number, prefersSystemUI: redial.fromDefaultCalling)
    }

    private func showRedialFailure(_ message: String, fallbackNumber: String? = nil) {
        redialError = message
        defaultCallNumber = fallbackNumber
        showRedialError = true
    }

    private var modemTabs: [HomeTab] {
        var items: [HomeTab] = [.modem]
        if relay.callControl || relay.canDial { items.append(.recents) }
        if relay.canDial { items.append(.keypad) }
        if relay.modemMessagesAvailable { items.append(.messages) }
        return items
    }

    @ViewBuilder
    private var homeTabs: some View {
        if relay.usesModem {
            let items = modemTabs
            if items.count == 1 {
                homeContent(.modem)
            } else {
                TabView(selection: Binding(get: { items.contains(tab) ? tab : .modem }, set: { tab = $0 })) {
                    ForEach(items, id: \.self) { item in
                        homeContent(item)
                            .tabItem { Label(LocalizedStringKey(item.rawValue), systemImage: item.icon) }
                            .tag(item)
                    }
                }
            }
        } else if #available(iOS 26, *) {
            liquidGlassHomeTabs
        } else {
            TabView(selection: $tab) {
                ForEach(HomeTab.allCases.filter { $0 != .modem }, id: \.self) { item in
                    homeContent(item)
                        .tabItem { Label(LocalizedStringKey(item.rawValue), systemImage: item.icon) }
                        .tag(item)
                }
            }
            .environment(\.layoutDirection, language.direction)
        }
    }

    @available(iOS 26, *)
    private var liquidGlassHomeTabs: some View {
        let messagesRole: TabRole
        #if compiler(>=6.4)
        if #available(iOS 27, *) {
            messagesRole = .prominent
        } else {
            // iOS 26 uses the search role for the detached tab position.
            messagesRole = .search
        }
        #else
        messagesRole = .search
        #endif
        return TabView(selection: $tab) {
            ForEach(HomeTab.allCases.filter { $0 != .messages && $0 != .modem }, id: \.self) { item in
                Tab(LocalizedStringKey(item.rawValue), systemImage: item.icon, value: item) {
                    homeContent(item)
                        .tint(Color.accentColor)
                        .environment(\.layoutDirection, language.direction)
                }
            }
            Tab("Messages", systemImage: HomeTab.messages.icon, value: HomeTab.messages, role: messagesRole) {
                homeContent(.messages)
                    .toolbar(.hidden, for: .tabBar)
                    .environment(\.layoutDirection, language.direction)
            }
        }
        .tabBarMinimizeBehavior(.never)
        .tint(Color.primary)
        .environment(\.layoutDirection, .leftToRight)
    }

    @ViewBuilder
    private func homeContent(_ item: HomeTab) -> some View {
        switch item {
        case .modem:
            NavigationStack {
                ModemDashboard(relay: relay).toolbar { settingsMenu }
            }
        case .keypad:
            NavigationStack {
                KeypadView(relay: relay)
                    .navigationTitle("Keypad")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar(.hidden, for: .navigationBar)
            }
        case .recents:
            NavigationStack {
                homeActions(RecentsView(relay: relay, showsMissedCalls: $showsMissedCalls, openSettings: openSettings))
            }
                .id(callListID)
        case .contacts:
            NavigationStack {
                if choosingCallRecipient {
                    ContactNumberPicker(contacts: relay.data.visibleContacts) { number, sceneID in
                        choosingCallRecipient = false
                        if let number { relay.dial(number, sceneID: sceneID) }
                    }
                } else {
                    homeActions(ContactsView(relay: relay))
                }
            }
        case .search:
            NavigationStack {
                homeActions(ContactsView(relay: relay, searchesCalls: true, search: $contactQuery))
            }
                .id(searchListID)
        case .messages:
            NavigationStack(path: $messagePath) {
                homeActions(MessagesView(relay: relay, search: $messageSearch,
                                         selectingThreads: $selectingMessageThreads, filter: $messageFilter,
                                         showingScheduledSMS: $showingScheduledSMS), messages: true)
                    .safeAreaInset(edge: .bottom, spacing: 0) {
                        if messagePath.isEmpty && !selectingMessageThreads {
                            messageInboxDock
                        }
                    }
            }
            .onGeometryChange(for: CGFloat.self) { $0.safeAreaInsets.bottom } action: { messageDockSafeBottom = $0 }
        }
    }

    @ViewBuilder
    private var messageInboxDock: some View {
        if #available(iOS 26, *), !relay.usesModem {
            glassMessageInboxDock
        } else {
            MessageInboxActions(search: $messageSearch, canCompose: relay.isPaired && (!relay.usesModem || relay.canSendSMS), height: 50) {
                composingMessage = true
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 4)
        }
    }

    @available(iOS 26, *)
    private var glassMessageInboxDock: some View {
        // The native iPhone tab bar extends into the home-indicator safe area.
        let height: CGFloat = 63
        let offset = (21..<60).contains(messageDockSafeBottom) ? messageDockSafeBottom - 17 : 0
        return GlassEffectContainer(spacing: 8) {
            HStack(spacing: 8) {
                MessageInboxActions(search: $messageSearch, canCompose: relay.isPaired, height: height) {
                    composingMessage = true
                }
                .environment(\.layoutDirection, language.direction)
                Button {
                    tab = lastPhoneTab
                } label: {
                    Image(systemName: "phone.fill")
                        .font(.system(size: 26, weight: .semibold))
                        .frame(width: height, height: height)
                        .contentShape(Circle())
                        .capsuleGlass()
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Back to Calls")
            }
        }
        .foregroundStyle(Color.primary)
        .padding(.horizontal, 20)
        .padding(.vertical, 4)
        .offset(y: offset)
        .environment(\.layoutDirection, .leftToRight)
    }

    private func homeActions<Content: View>(_ content: Content, messages: Bool = false) -> some View {
        let rtl = language.direction == .rightToLeft
        return content.toolbar {
            ToolbarItem(placement: rtl ? .navigationBarTrailing : .navigationBarLeading) {
                Button(action: openSettings) {
                    Image(systemName: "gearshape").font(.title3.weight(.semibold))
                        .frame(minWidth: 44, minHeight: 44)
                }
                .accessibilityLabel("Settings")
                .tint(Color.primary)
            }
            if messages {
                ToolbarItem(placement: rtl ? .navigationBarLeading : .navigationBarTrailing) {
                    messageOptions
                }
            }
        }
    }

    private var messageOptions: some View {
        Menu {
            Picker("Filter Messages", selection: $messageFilter) {
                Text("Inbox").tag("inbox")
                Text("Unread").tag("unread")
                Text("Blocked").tag("blocked")
            }
            if relay.canScheduleSMS {
                Button {
                    messagePath.removeAll()
                    showingScheduledSMS = true
                } label: { Label("Scheduled SMS", systemImage: "clock") }
            }
            Button {
                messagePath.removeAll()
                selectingMessageThreads.toggle()
            } label: {
                Label(LocalizedStringKey(selectingMessageThreads ? "Done" : "Select Conversations"),
                      systemImage: "checkmark.circle")
            }
        } label: {
            Label("Filter Messages", systemImage: "line.3.horizontal.decrease.circle")
                .labelStyle(.iconOnly)
                .frame(minWidth: 44, minHeight: 44)
        }
        .tint(Color.primary)
    }

    private func openSettings() {
        settings = true
    }

    private var settingsNavigation: some View {
        NavigationStack { RelaySettings(relay: relay, phoneToolDestination: $phoneToolDestination) }
            .environment(\.locale, language.locale)
            .environment(\.layoutDirection, language.direction)
            .multilineTextAlignment(.leading)
    }

    private func openPhoneToolIfReady() {
        guard !relay.vaultLoading else { return }
        guard relay.isPaired, readyForHome, let destination = relay.phoneToolDestination else { return }
        relay.phoneToolDestination = nil
        if relay.usesModem {
            settings = false
            phoneToolDestination = nil
            tab = .modem
            return
        }
        phoneToolDestination = destination
        settings = true
    }

}

@MainActor
private final class EzcallDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    private var callWindow: UIWindow?
    private weak var previousKeyWindow: UIWindow?
    private weak var activeScene: UIWindowScene?
    private var privacyCovers = [ObjectIdentifier: [UIView]]()
    private var requestedCall: (id: UUID, relay: RelayController, minimize: (UUID) -> Void)?
    private var presentedCallID: UUID?
    private weak var dialSIMAlert: UIAlertController?
    private var presentedDialSIMID: UUID?

    func presentDialSIMChoice(relay: RelayController) {
        guard let request = relay.dialSIMChoice else {
            if dialSIMAlert?.isBeingDismissed == false { dialSIMAlert?.dismiss(animated: true) }
            presentedDialSIMID = nil
            return
        }
        guard presentedDialSIMID != request.id else { return }
        if let deadline = request.deadline, ContinuousClock.now >= deadline {
            relay.resolveDialSIM(request.id, placingCall: false)
            return
        }
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive }
        let scene = request.sceneID.flatMap { id in scenes.first { $0.session.persistentIdentifier == id } }
            ?? scenes.first { $0 === activeScene } ?? scenes.first
        guard let root = scene?.keyWindow?.rootViewController,
              let routes = relay.senderStatus?.sim_routes else { return }
        var presenter = root
        while let child = presenter.presentedViewController, !child.isBeingDismissed { presenter = child }
        let picker = UIAlertController(title: ezText("Choose SIM"), message: request.number, preferredStyle: .alert)
        if routes.canUseCallDefault {
            picker.addAction(UIAlertAction(title: ezText("Default SIM"), style: .default) { _ in
                Task { @MainActor in relay.resolveDialSIM(request.id, placingCall: true) }
            })
        }
        for line in routes.available(calls: true) {
            picker.addAction(UIAlertAction(title: line.label, style: .default) { _ in
                Task { @MainActor in relay.resolveDialSIM(request.id, placingCall: true, sim: line.id) }
            })
        }
        picker.addAction(UIAlertAction(title: ezText("Cancel"), style: .cancel) { _ in
            Task { @MainActor in relay.resolveDialSIM(request.id, placingCall: false) }
        })
        presentedDialSIMID = request.id
        dialSIMAlert = picker
        presenter.present(picker, animated: true)
    }

    // A separate scene window can cover a composer or settings sheet without losing its contents.
    func presentCall(_ id: UUID?, relay: RelayController, minimize: @escaping (UUID) -> Void) {
        requestedCall = id.map { ($0, relay, minimize) }
        updateCallWindow()
    }

    private func updateCallWindow() {
        guard let (id, relay, minimize) = requestedCall, relay.phoneCall?.id == id else {
            let wasKey = callWindow?.isKeyWindow == true
            callWindow?.isHidden = true
            callWindow = nil
            presentedCallID = nil
            if wasKey { previousKeyWindow?.makeKey() }
            previousKeyWindow = nil
            return
        }
        let foreground = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .filter { $0.activationState == .foregroundActive }
        let preferred = relay.phoneCall?.sceneID.flatMap { identifier in
            foreground.first { $0.session.persistentIdentifier == identifier }
        }
        guard let scene = preferred ?? [callWindow?.windowScene, activeScene].compactMap({ $0 })
            .first(where: { $0.activationState == .foregroundActive }) ?? foreground.first else { return }
        if presentedCallID == id, let callWindow, callWindow.windowScene === scene {
            if !callWindow.isKeyWindow || callWindow.isHidden { callWindow.makeKeyAndVisible() }
            return
        }
        if let oldWindow = callWindow, oldWindow.windowScene !== scene {
            let wasKey = oldWindow.isKeyWindow
            oldWindow.isHidden = true
            if wasKey { previousKeyWindow?.makeKey() }
            callWindow = nil
        }
        let window = callWindow ?? UIWindow(windowScene: scene)
        if callWindow == nil {
            previousKeyWindow = scene.keyWindow
        }
        window.windowLevel = UIWindow.Level(rawValue: UIWindow.Level.normal.rawValue + 1)
        let language = EzcallLanguage.current
        window.rootViewController = UIHostingController(rootView: InCallView(relay: relay, callID: id) { minimize(id) }
            .environment(\.locale, language.locale)
            .environment(\.layoutDirection, language.direction))
        window.accessibilityViewIsModal = true
        callWindow = window
        presentedCallID = id
        window.makeKeyAndVisible()
    }

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        let reply = UNTextInputNotificationAction(identifier: "relay-sms-reply", title: ezText("Reply"),
            options: [.authenticationRequired], textInputButtonTitle: ezText("Send"), textInputPlaceholder: ezText("Text Message · SMS"))
        let read = UNNotificationAction(identifier: "relay-sms-read", title: ezText("Mark as Read"), options: [.authenticationRequired])
        let copy = UNNotificationAction(identifier: "relay-sms-copy", title: ezText("Copy Code"),
            options: [.foreground, .authenticationRequired], icon: UNNotificationActionIcon(systemImageName: "doc.on.doc"))
        let decline = UNTextInputNotificationAction(identifier: "relay-call-decline-sms",
            title: ezText("Decline with SMS"), options: [.authenticationRequired],
            textInputButtonTitle: ezText("Send"), textInputPlaceholder: ezText("Text Message · SMS"))
        UNUserNotificationCenter.current().setNotificationCategories([
            CompanionNotifications.replyCategory,
            UNNotificationCategory(identifier: "relay-call-reply", actions: [decline], intentIdentifiers: [], options: []),
            UNNotificationCategory(identifier: "relay-sms", actions: [reply, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: ezText("New message on Android"), options: []),
            UNNotificationCategory(identifier: "relay-sms-code", actions: [copy, reply, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: ezText("New message on Android"), options: []),
            UNNotificationCategory(identifier: "relay-sms-read-only", actions: [read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: ezText("New message on Android"), options: []),
            UNNotificationCategory(identifier: "relay-sms-code-read-only", actions: [copy, read], intentIdentifiers: [],
                                   hiddenPreviewsBodyPlaceholder: ezText("New message on Android"), options: [])
        ])
        RelayController.shared.start()
        EzcallSiriShortcuts.updateAppShortcutParameters()
        NotificationCenter.default.addObserver(self, selector: #selector(refreshSiriContacts(_:)),
                                               name: .CNContactStoreDidChange, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(revealScene(_:)),
                                               name: UIScene.didActivateNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(finishPendingNotificationActions),
                                               name: UIApplication.didBecomeActiveNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(coverScene(_:)),
                                               name: UIScene.willDeactivateNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(forgetScene(_:)),
                                               name: UIScene.didDisconnectNotification, object: nil)
        return true
    }

    @objc private func refreshSiriContacts(_ notification: Notification) {
        EzcallSiriShortcuts.updateAppShortcutParameters()
    }

    func application(_ application: UIApplication, handlerFor intent: INIntent) -> Any? {
        guard intent is INStartCallIntent else { return nil }
        return SiriCallHandler()
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                           willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let request = notification.request
        if request.identifier == SMSAlertTone.previewID { return [.sound] }
        if request.identifier.hasPrefix("easycall-mirror-") { return [.banner, .list] }
        if request.content.categoryIdentifier.hasPrefix("relay-sms") || request.identifier.hasPrefix("call-") || request.identifier.hasPrefix("health-") {
            return [.banner, .list, .sound, .badge]
        }
        return []
    }

    func applicationProtectedDataDidBecomeAvailable(_ application: UIApplication) {
        RelayController.shared.protectedDataBecameAvailable()
        // The protected AutoFill cache could not be written while the phone was locked.
        RelayController.shared.refreshPasscodes()
    }

    @objc private func finishPendingNotificationActions() {
        RelayController.shared.protectedDataBecameAvailable()
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                           didReceive response: UNNotificationResponse,
                                           withCompletionHandler completionHandler: @escaping @Sendable () -> Void) {
        let request = response.notification.request
        if request.identifier.hasPrefix("easycall-mirror-") {
            if response.actionIdentifier == "easycall-app-reply",
               let text = (response as? UNTextInputNotificationResponse)?.userText {
                let id = String(request.identifier.dropFirst("easycall-mirror-".count))
                Task { @MainActor in
                    RelayController.shared.companion.reply(id: id, text: text)
                    completionHandler()
                }
            } else { completionHandler() }
            return
        }
        if request.identifier.hasPrefix("call-reminder-") {
            Task { @MainActor in
                RelayController.shared.siriDestination = .missedCalls
                completionHandler()
            }
            return
        }
        if response.actionIdentifier == "relay-call-decline-sms",
           let call = request.content.userInfo["callID"] as? String,
           let body = (response as? UNTextInputNotificationResponse)?.userText {
            Task { @MainActor in
                await RelayController.shared.waitUntilVaultReady()
                RelayController.shared.declineWithSMS(call, body: body)
                completionHandler()
            }
            return
        }
        guard request.content.categoryIdentifier.hasPrefix("relay-sms") || request.identifier.hasPrefix("message-") else {
            completionHandler()
            return
        }
        let identifier = request.content.userInfo["messageID"] as? String ?? request.identifier
        let action = response.actionIdentifier
        let reply = (response as? UNTextInputNotificationResponse)?.userText
        Task { @MainActor in
            await RelayController.shared.waitUntilVaultReady()
            RelayController.shared.performSMSNotification(action, identifier: identifier, reply: reply)
            completionHandler()
        }
    }

    @objc private func revealScene(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        activeScene = scene
        forgetScene(notification)
        finishPendingNotificationActions()
        updateCallWindow()
        presentDialSIMChoice(relay: RelayController.shared)
    }

    @objc private func coverScene(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        let key = ObjectIdentifier(scene)
        guard privacyCovers[key] == nil else { return }
        privacyCovers[key] = scene.windows.filter { !$0.isHidden && $0.rootViewController != nil }.map { window in
            let cover = UIView(frame: window.bounds)
            cover.backgroundColor = .systemBackground
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            cover.accessibilityElementsHidden = true
            window.addSubview(cover)
            return cover
        }
    }

    @objc private func forgetScene(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        privacyCovers.removeValue(forKey: ObjectIdentifier(scene))?.forEach { $0.removeFromSuperview() }
    }
}

/// The large onboarding button used by Apple's setup screens.
private struct ProminentButton: View {
    let title: LocalizedStringKey
    var systemImage: String?
    let action: () -> Void

    var body: some View {
        let button = Button(action: action) {
            label
                .font(.headline)
                .frame(maxWidth: .infinity, minHeight: 50)
        }
        if #available(iOS 26, *) {
            button.buttonStyle(.glassProminent).buttonBorderShape(.capsule)
        } else {
            button.buttonStyle(.borderedProminent).buttonBorderShape(.roundedRectangle(radius: 14))
        }
    }

    @ViewBuilder
    private var label: some View {
        if let systemImage {
            Label(title, systemImage: systemImage)
        } else {
            Text(title)
        }
    }
}

@MainActor
private struct PairView: View {
    @ObservedObject var relay: RelayController
    @Environment(\.openURL) private var openURL
    @State private var scanner = false

    var body: some View {
        ScrollView {
            VStack(spacing: 36) {
                VStack(spacing: 14) {
                    Image(systemName: "iphone.gen3.radiowaves.left.and.right")
                        .font(.system(size: 64))
                        .symbolRenderingMode(.hierarchical)
                        .foregroundStyle(.tint)
                        .accessibilityHidden(true)
                    Text("Link a phone or modem")
                        .font(.largeTitle.bold())
                        .accessibilityAddTraits(.isHeader)
                    Text("Scan the QR code in EZcall to choose the right connection automatically.")
                        .foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.center)
                .padding(.top, 40)

                VStack(alignment: .leading, spacing: 20) {
                    step("iphone", "For a phone, open EZcall on Android and show the pairing QR code. Keep Bluetooth on.")
                    step("wifi", "For SCR01, join the modem Wi-Fi before scanning its QR code. Allow Local Network access when asked.")
                }

                if let feedback = relay.feedback {
                    Label(LocalizedStringKey(feedback), systemImage: "exclamationmark.circle")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityAddTraits(.updatesFrequently)
                }
            }
            .padding(.horizontal, 32)
            .padding(.bottom, 24)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
        }
        .ezcallContentBounce()
        .safeAreaInset(edge: .bottom, spacing: 0) {
            pairingAction
                .frame(maxWidth: 440)
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
                .frame(maxWidth: .infinity)
                .background(Color(uiColor: .systemBackground))
        }
        .sheet(isPresented: $scanner) {
            ScannerSheet { scannedCode in
                if relay.pair(with: scannedCode) {
                    scanner = false
                }
            }
        }
    }

    private func step(_ symbol: String, _ text: LocalizedStringKey) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 14) {
            Image(systemName: symbol)
                .font(.title2)
                .foregroundStyle(.tint)
                .frame(width: 30)
            Text(text).fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var pairingAction: some View {
        if relay.isPairing {
            VStack(spacing: 8) {
                HStack(spacing: 10) {
                    if relay.status.inProgress { ProgressView() }
                    Text(LocalizedStringKey(relay.deviceStatusTitle)).font(.headline)
                }
                .frame(minHeight: 50)
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.updatesFrequently)
                if relay.status == .denied || (relay.usesModem && relay.feedback != nil) {
                    ProminentButton(title: "Open Settings", action: openSettings)
                }
                Button("Cancel") { relay.cancelPairing() }
                    .frame(minHeight: 44)
            }
        } else {
            ProminentButton(title: "Scan QR Code", systemImage: "qrcode.viewfinder") { scanner = true }
        }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }
}

/// One permission per page with the system prompt behind the primary button, as in Apple's setup flows.
@MainActor
private struct SetupPermissionsView: View {
    @ObservedObject var relay: RelayController
    let finish: () -> Void
    @State private var microphoneStep = false
    @Environment(\.openURL) private var openURL

    private var needsMicrophone: Bool {
        relay.audioMode == .twoWay && relay.microphone != .granted
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Image(systemName: microphoneStep ? "mic.fill" : "bell.badge.fill")
                    .font(.system(size: 60))
                    .symbolRenderingMode(.hierarchical)
                    .foregroundStyle(.tint)
                    .padding(.bottom, 8)
                    .accessibilityHidden(true)
                Text(LocalizedStringKey(microphoneStep ? "Talk Through iPhone" : "Get Call and Text Alerts"))
                    .font(.largeTitle.bold())
                    .accessibilityAddTraits(.isHeader)
                Text(LocalizedStringKey(microphoneStep
                     ? "Allow the microphone so callers can hear you on calls you answer or place through your Android."
                     : "ezcall can notify you when your Android gets a call or SMS. SMS alerts show the sender and message according to your iPhone’s Show Previews setting."))
                    .foregroundStyle(.secondary)
            }
            .multilineTextAlignment(.center)
            .padding(.horizontal, 32)
            .padding(.top, 80)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
            .id(microphoneStep)
            .transition(.opacity)
        }
        .ezcallContentBounce()
        .safeAreaInset(edge: .bottom, spacing: 0) {
            VStack(spacing: 8) {
                if microphoneStep { microphoneActions } else { notificationActions }
            }
            .frame(maxWidth: 440)
            .padding(.horizontal, 24)
            .padding(.vertical, 12)
            .frame(maxWidth: .infinity)
        }
        .animation(.easeInOut(duration: 0.25), value: microphoneStep)
        .onChange(of: relay.alerts) { [old = relay.alerts] new in
            if !microphoneStep, old == .notDetermined, new != .notDetermined { next() }
        }
    }

    @ViewBuilder
    private var notificationActions: some View {
        switch relay.alerts {
        case .notDetermined:
            ProminentButton(title: "Turn On Notifications") { relay.enableAlerts() }
            Button("Not Now", action: next).frame(minHeight: 44)
        case .denied:
            ProminentButton(title: "Continue", action: next)
            Button("Open Settings", action: openSettings).frame(minHeight: 44)
        default:
            ProminentButton(title: "Continue", action: next)
        }
    }

    @ViewBuilder
    private var microphoneActions: some View {
        if relay.microphone == .denied {
            ProminentButton(title: "Continue", action: finish)
            Button("Open Settings", action: openSettings).frame(minHeight: 44)
        } else {
            ProminentButton(title: "Allow Microphone") { relay.requestMicrophone(completion: finish) }
            Button("Not Now", action: finish).frame(minHeight: 44)
        }
    }

    private func next() {
        if needsMicrophone { microphoneStep = true } else { finish() }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }
}

private enum ContactAction: Hashable, Identifiable {
    case iPhone(String)
    case sender(String)

    var id: Self { self }
}

@MainActor
private struct RecentsView: View {
    @Environment(\.relaySceneID) private var sceneID
    @ObservedObject var relay: RelayController
    @Binding var showsMissedCalls: Bool
    let openSettings: () -> Void
    @State private var conversation: String?
    @State private var contactAction: ContactAction?
    @State private var detail: CallDetail?
    @State private var reminder: RelayCall?
    @State private var showStatus = false

    private struct CallDetail: Hashable {
        let ids: Set<String>
    }

    private struct CallGroup: Identifiable {
        let calls: [RelayCall]
        var id: String { calls[0].id }
        var latest: RelayCall { calls[0] }
    }

    /// Consecutive finished calls with the same number on the same day share a row, as in Phone.
    private var groups: [CallGroup] {
        let calendar = Calendar.current
        var groups: [[RelayCall]] = []
        let calls = showsMissedCalls ? relay.data.missedCalls : relay.data.recentCalls
        for call in calls {
            if let last = groups.last?.last, last.state == .ended,
               (last.missed == true) == (call.missed == true),
               relay.data.threadKey(last.address) == relay.data.threadKey(call.address),
               call.state == .ended, calendar.isDate(last.timestamp, inSameDayAs: call.timestamp) {
                groups[groups.count - 1].append(call)
            } else {
                groups.append([call])
            }
        }
        return groups.map { CallGroup(calls: $0) }
    }

    var body: some View {
        let groups = self.groups
        List {
            if showStatus && relay.status != .connected {
                connectionRow
            }
            ForEach(groups) { group in row(group) }
        }
        .listStyle(.plain)
        .overlay {
            if showsMissedCalls && groups.isEmpty {
                EzcallEmptyState("No Missed Calls", systemImage: "phone.arrow.down.left")
            } else if groups.isEmpty {
                EzcallEmptyState("No Calls", systemImage: "clock",
                    description: Text("Calls from your Android will appear here."))
            }
        }
        .navigationTitle(LocalizedStringKey(showsMissedCalls ? "Missed Calls" : "Calls"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                NavigationLink {
                    RecordingsView(relay: relay)
                } label: {
                    Image(systemName: "waveform")
                        .frame(minWidth: 44, minHeight: 44)
                }
                .accessibilityLabel("Call Recordings")
            }
            ToolbarItem(placement: .principal) {
                Picker("Calls", selection: $showsMissedCalls) {
                    Text("All Calls").tag(false)
                    Text("Missed Calls").tag(true)
                }
                .pickerStyle(.segmented)
            }
        }
        .sheet(item: $reminder) { call in
            CallReminderSheet(relay: relay, call: call)
        }
        .sheet(item: $contactAction) { action in
            switch action {
            case .iPhone(let number):
                PhoneContactActions(number: number) {
                    contactAction = nil
                }
            case .sender(let number):
                ContactEditor(relay: relay, original: nil, initialNumber: number)
            }
        }
        .ezcallDestination(item: $conversation) { address in
            ConversationView(relay: relay, address: address)
        }
        .ezcallDestination(item: $detail) { detail in CallHistoryCard(relay: relay, ids: detail.ids) }
        .task(id: relay.status == .connected) {
            // Launch and short reconnects stay quiet; only a lasting problem shows the status row.
            guard relay.status != .connected else {
                showStatus = false
                return
            }
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            withAnimation { showStatus = true }
        }
    }

    private var connectionRow: some View {
        Button(action: openSettings) {
            HStack(spacing: 10) {
                if relay.status.inProgress {
                    ProgressView()
                } else {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
                }
                Text(LocalizedStringKey(relay.deviceStatusTitle)).foregroundStyle(.secondary)
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(.tertiary)
            }
            .font(.subheadline)
        }
        .accessibilityHint("Opens Settings")
    }

    private func row(_ group: CallGroup) -> some View {
        let call = group.latest
        let missed = call.state == .ended && call.missed == true
        let contactName = relay.contactName(for: call.address)
        let count = group.calls.count > 1 ? " (\(group.calls.count))" : ""
        return HStack(spacing: 10) {
            Button { showDetail(group) } label: {
                HStack(spacing: 12) {
                    Avatar(name: contactName, size: 46, photo: relay.photo(for: call.address))
                    VStack(alignment: .leading, spacing: 1) {
                        Text(relay.name(for: call.address) + count)
                            .font(.body.weight(.semibold))
                            .foregroundStyle(missed ? Color.red : Color.primary)
                            .lineLimit(1)
                        HStack(spacing: 4) {
                            if missed { Image(systemName: "phone.arrow.down.left").accessibilityHidden(true) }
                            Text(subtitle(call, named: contactName != nil)).lineLimit(1)
                        }
                        .font(.subheadline)
                        .foregroundStyle(missed ? Color.red : call.state == .ended ? Color.secondary : Color.green)
                    }
                    .frame(minHeight: 42)
                    Spacer(minLength: 8)
                    Text(RelayDates.list(call.timestamp))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityHint("Shows details")
            .contextMenu { recentActions(call.address) }
            .accessibilityActions { recentActions(call.address) }

            if missed && !call.address.isEmpty {
                Button { reminder = call } label: {
                    Image(systemName: "bell.badge").frame(width: 44, height: 44)
                }
                .buttonStyle(.borderless)
                .accessibilityLabel(receiverText("Remind Me to Call Back") + " " + relay.name(for: call.address))
            }

            Button { relay.dial(call.address, sceneID: sceneID) } label: {
                Image(systemName: "phone.fill").font(.body.weight(.semibold))
                    .frame(width: 44, height: 44)
                    .capsuleGlass()
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("Call")
            .disabled(!relay.isPaired || call.address.isEmpty)
        }
        .padding(.vertical, 7)
        .modifier(HistoryDeleteSwipe(action: call.state == .ended ? {
            relay.deleteCalls(Set(group.calls.map(\.id)))
        } : nil))
    }

    @ViewBuilder
    private func recentActions(_ number: String) -> some View {
        let digits = number.hasPrefix("+") ? number.dropFirst() : number[...]
        if !digits.isEmpty && digits.allSatisfy(\.isNumber) {
            Button { conversation = relay.threadAddress(for: number) } label: {
                Label("Send Message", systemImage: "message")
            }
            Button { contactAction = .iPhone(number) } label: {
                Label("iPhone Contacts", systemImage: "person.badge.plus")
            }
            if relay.canWriteContacts {
                Button { contactAction = .sender(number) } label: {
                    Label("Add Contact on Sender", systemImage: "person.badge.plus")
                }
            }
        }
    }

    private func subtitle(_ call: RelayCall, named: Bool) -> String {
        guard call.state == .ended else { return ContactCard.label(call.state) }
        let kind = ezText(call.historyLabel)
        return named ? [kind, call.address].joined(separator: " · ") : kind
    }

    private func showDetail(_ group: CallGroup) {
        detail = CallDetail(ids: Set(group.calls.map(\.id)))
    }
}

@MainActor
private struct CallReminderSheet: View {
    @ObservedObject var relay: RelayController
    let call: RelayCall
    @Environment(\.dismiss) private var dismiss
    @State private var date = Date.now.addingTimeInterval(1800)
    @State private var scheduled = false
    @State private var saving = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(relay.name(for: call.address)).font(.headline)
                    DatePicker(receiverText("Reminder Time"), selection: $date, in: Date.now...,
                               displayedComponents: [.date, .hourAndMinute])
                    if let error { Text(error).foregroundStyle(.red) }
                }
                Section {
                    Button(receiverText("Save Reminder")) {
                        saving = true
                        Task {
                            do {
                                try await relay.scheduleReminder(call, at: date)
                                dismiss()
                            } catch {
                                self.error = receiverText((error as? CocoaError)?.code == .userCancelled
                                    ? "Allow notifications in Settings to receive a reminder."
                                    : "Couldn’t save this reminder. Try again.")
                            }
                            saving = false
                        }
                    }
                    .disabled(date <= .now || saving)
                    if scheduled {
                        Button(receiverText("Cancel Reminder"), role: .destructive) {
                            relay.cancelReminder(call.id)
                            dismiss()
                        }.disabled(saving)
                    }
                }
            }
            .navigationTitle(receiverText("Call Back Reminder"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
            .task {
                let requests = await UNUserNotificationCenter.current().pendingNotificationRequests()
                let id = relay.reminderID(call.id)
                if let trigger = requests.first(where: { $0.identifier == id })?.trigger as? UNCalendarNotificationTrigger,
                   let next = trigger.nextTriggerDate() {
                    date = next
                    scheduled = true
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

@MainActor
private struct CallHistoryCard: View {
    @ObservedObject var relay: RelayController
    @Environment(\.dismiss) private var dismiss
    let ids: Set<String>

    var body: some View {
        let calls = relay.data.recentCalls.filter { ids.contains($0.id) }
        if let latest = calls.first {
            let contact = relay.contact(for: latest.address)
            ContactCard(relay: relay, name: contact.flatMap { $0.name.isEmpty ? nil : $0.name },
                        numbers: contact.map { Array(Set($0.numbers)).sorted() }
                            ?? (latest.address.isEmpty ? [] : [latest.address]),
                        calls: calls)
        } else {
            Color.clear.task { dismiss() }
        }
    }
}

private extension EzcallApp {
    func ongoingBar(_ call: RelayController.PhoneCall) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(relay.name(for: call.address))
                    .font(.headline)
                    .lineLimit(1)
                Group {
                    if call.endFailed {
                        Text("Couldn’t end the call. Try again.")
                    } else if relay.callReconnecting {
                        Text("Reconnecting…")
                    } else if let connectedAt = call.connectedAt {
                        Text(connectedAt, style: .timer).monospacedDigit()
                    } else {
                        Text("Calling…")
                    }
                }
                .font(.subheadline)
                .foregroundStyle(call.endFailed ? Color.red : Color.green)
            }
            .accessibilityElement(children: .combine)
            Spacer(minLength: 0)
            Button {
                if relay.phoneCall?.id == call.id { minimizedCall = nil }
            } label: {
                Image(systemName: "arrow.up.left.and.arrow.down.right")
                    .frame(width: 44, height: 44)
            }
            .accessibilityLabel("Return to call")
            Button(role: .destructive) {
                relay.endPhoneCall(call.id)
            } label: {
                Image(systemName: "phone.down.fill")
                    .font(.title3)
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .background(Circle().fill(Color(uiColor: .systemRed)))
            }
            .buttonStyle(PressDimStyle())
            .accessibilityLabel("End Call")
            .disabled(!relay.canEndRelayCall(call.id))
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 8)
        .background(.bar)
    }
}

/// Dims a custom-drawn control while it is held down.
private struct PressDimStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.6 : 1)
            .animation(configuration.isPressed ? nil : .easeOut(duration: 0.2), value: configuration.isPressed)
    }
}

private struct KeypadKeyStyle: ButtonStyle {
    let size: CGFloat
    var tint: Color?

    func makeBody(configuration: Configuration) -> some View {
        surface(configuration.label, pressed: configuration.isPressed)
    }

    @ViewBuilder
    func surface<Label: View>(_ content: Label, pressed: Bool) -> some View {
        let label = content.frame(width: size, height: size).contentShape(Circle())
        if #available(iOS 26, *) {
            label.glassEffect(.regular.tint(tint).interactive(), in: Circle())
                .opacity(pressed ? 0.75 : 1)
        } else {
            label.background(tint ?? Color(uiColor: .tertiarySystemFill), in: Circle())
                .opacity(pressed ? 0.65 : 1)
        }
    }
}

private struct LegacyKeypadDeleteStyle: PrimitiveButtonStyle {
    let size: CGFloat

    func makeBody(configuration: Configuration) -> some View {
        DeleteKey(configuration: configuration, size: size)
    }

    private struct DeleteKey: View {
        let configuration: PrimitiveButtonStyleConfiguration
        let size: CGFloat
        @Environment(\.isEnabled) private var isEnabled
        @Environment(\.scenePhase) private var scenePhase
        @GestureState private var isHeld = false

        private var repeating: Bool { isHeld && isEnabled && scenePhase == .active }

        var body: some View {
            let hold = LongPressGesture(minimumDuration: 0.28)
                .sequenced(before: DragGesture(minimumDistance: 0))
                .updating($isHeld) { value, held, _ in
                    guard case .second(true, let drag) = value else { return }
                    held = drag.map { (0...size).contains($0.location.x) && (0...size).contains($0.location.y) } ?? true
                }
            let tap = TapGesture().onEnded { if isEnabled { configuration.trigger() } }

            KeypadKeyStyle(size: size).surface(configuration.label, pressed: isHeld)
                .gesture(hold.exclusively(before: tap))
                .accessibilityAction { if isEnabled { configuration.trigger() } }
                .task(id: repeating) {
                    guard repeating else { return }
                    // A completed hold consumes the tap, so lifting the finger won't delete another digit.
                    while !Task.isCancelled {
                        configuration.trigger()
                        do { try await Task.sleep(for: .milliseconds(65)) }
                        catch { return }
                    }
                }
        }
    }
}

@MainActor
private struct KeypadView: View {
    @Environment(\.relaySceneID) private var sceneID
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @ObservedObject var relay: RelayController
    @Environment(\.scenePhase) private var scenePhase
    @State private var phoneContacts: [RelayContact] = []
    @State private var contactRevision = 0
    @State private var number = ""
    @State private var lastDialed = ""
    @AppStorage("ezcall.callLine") private var preferredLine = -1
    @State private var pickedLine: Int?
    @State private var pickedExplicitly = false
    private var sim: Int? {
        if pickedExplicitly { return pickedLine }
        return preferredLine >= 0 && relay.senderStatus?.sim_routes != nil ? preferredLine : nil
    }
    @AppStorage(RelaySIMRoutes.alwaysAskPreference) private var alwaysAskSIM = false
    @State private var tones = KeypadTones()
    @State private var keypadHaptics = UISelectionFeedbackGenerator()
    @State private var showingMatches = false
    @State private var enteredPlus = false
    @State private var contactAction: ContactAction?
    @State private var carrierSIM: Int?
    @State private var showsCarrierResult = false
    @State private var carrierProblem: LocalizedStringKey?

    private struct Match: Identifiable {
        let id: String
        let name: String
        let number: String
        let rank: Int
        let favorite: Bool
        let highlight: Range<String.Index>?

        var title: Text {
            guard let highlight else { return Text(verbatim: name) }
            return Text(verbatim: String(name[..<highlight.lowerBound])) +
                Text(verbatim: String(name[highlight])).bold() +
                Text(verbatim: String(name[highlight.upperBound...]))
        }
    }

    private static let persianKeys = ["", "بپتث", "ا", "سشصض", "دذرزژ", "جچحخ", "نوهی", "فقکگلم", "طظعغ", "", "+", ""]
    private static let letterDigits: [Character: Character] = {
        var table: [Character: Character] = [:]
        for (index, group) in ["abcبپتث", "defاآإأ", "ghiسشصض", "jklدذرزژ", "mnoجچحخ",
                               "pqrsنوهیيئؤ", "tuvفقکگلمك", "wxyzطظعغ"].enumerated() {
            for letter in group { table[letter] = Character(String(index + 2)) }
        }
        return table
    }()

    private static func spelled(_ digits: String, in name: String) -> (Int, Range<String.Index>)? {
        for (offset, word) in name.split(whereSeparator: { !$0.isLetter }).enumerated() {
            let prefix = word.prefix(digits.count)
            if prefix.count == digits.count && zip(prefix.lowercased(), digits).allSatisfy({ letterDigits[$0.0] == $0.1 }) {
                return (offset == 0 ? 1 : 2, prefix.startIndex..<prefix.endIndex)
            }
        }
        return nil
    }

    private let keys = [("1", ""), ("2", "ABC"), ("3", "DEF"), ("4", "GHI"), ("5", "JKL"), ("6", "MNO"),
                        ("7", "PQRS"), ("8", "TUV"), ("9", "WXYZ"), ("*", ""), ("0", "+"), ("#", "")]

    private var canSaveNumber: Bool {
        let digits = number.hasPrefix("+") ? number.dropFirst() : number[...]
        return relay.carrierSession == nil && !digits.isEmpty && digits.allSatisfy(\.isNumber)
    }

    private var isCarrierMode: Bool { CarrierEntry.isCode(number) || relay.carrierSession != nil }
    private var carrierBusy: Bool { relay.phoneToolPending || relay.networkPending }
    private var carrierLines: [PhoneToolsStatus.Line] {
        relay.senderStatus?.phone_tools?.lines?.filter { $0.ussd == true } ?? []
    }

    private var carrierLine: PhoneToolsStatus.Line? {
        if let selected = carrierSIM ?? sim { return carrierLines.first { $0.id == selected } }
        let preferred = relay.senderStatus?.sim_routes?.defaultLine(calls: true)
        return carrierLines.first { $0.id == preferred } ?? (carrierLines.count == 1 ? carrierLines.first : nil)
    }

    var body: some View {
        GeometryReader { proxy in
            let keypadSpace = proxy.size
            let landscape = verticalSizeClass == .compact && keypadSpace.width >= 320
            ScrollView {
                Group {
                    if landscape {
                        HStack(alignment: .center, spacing: 12) {
                            VStack(spacing: 6) {
                                lineSelector
                                display
                                carrierResponse
                                HStack(spacing: 5) {
                                    addContactKey(size: 44)
                                    callKey(size: 44)
                                    deleteKey(size: 44)
                                }
                                .environment(\.layoutDirection, .leftToRight)
                            }
                            digitGrid(size: 44, landscape: true)
                        }
                        .frame(maxWidth: 540)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 4)
                    } else {
                        let key = Self.keySize(for: keypadSpace)
                        VStack(spacing: 0) {
                            lineSelector
                                .frame(maxWidth: key * 3.72, minHeight: 44, alignment: .leading)
                                .padding(.top, 8)
                            Spacer(minLength: 16)
                            display
                            carrierResponse
                            Spacer(minLength: 16)
                            digitGrid(size: key, landscape: false)
                        }
                        .padding(.bottom, 24)
                    }
                }
                .frame(maxWidth: .infinity, minHeight: proxy.size.height)
            }
            .ezcallContentBounce()
        }
        .onChange(of: relay.isPaired) { paired in
            if !paired { pickedExplicitly = false; pickedLine = nil; carrierSIM = nil }
        }
        .onChange(of: relay.phoneCall?.id) { _ in
            if relay.phoneCall != nil { number = "" }
        }
        .onChange(of: relay.carrierSession) { _ in
            number = ""
            carrierProblem = nil
        }
        .sheet(item: $contactAction) { action in
            switch action {
            case .iPhone(let number):
                PhoneContactActions(number: number) {
                    contactAction = nil
                    contactRevision += 1
                }
            case .sender(let number):
                ContactEditor(relay: relay, original: nil, initialNumber: number)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .CNContactStoreDidChange)) { _ in
            contactRevision += 1
        }
        .task(id: scenePhase == .active ? contactRevision : -1) {
            if scenePhase == .active {
                await loadPhoneContacts()
            } else { phoneContacts = [] }
        }
        .sheet(isPresented: $showingMatches) {
            NavigationStack {
                List(matches) { match in
                    Button {
                        select(match)
                        showingMatches = false
                    } label: {
                        HStack(spacing: 12) {
                            Avatar(name: match.name, size: 36)
                            VStack(alignment: .leading, spacing: 1) {
                                match.title.foregroundStyle(.primary)
                                phoneNumberText(match.number).font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                .listStyle(.plain)
                .navigationTitle("Matching Contacts")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel") { showingMatches = false }
                    }
                }
            }
            .presentationDetents([.medium, .large])
        }
    }

    private func digitGrid(size: CGFloat, landscape: Bool) -> some View {
        Grid(horizontalSpacing: landscape ? 8 : size * 0.36, verticalSpacing: landscape ? 6 : size * 0.2) {
            ForEach(0..<4, id: \.self) { row in
                GridRow {
                    ForEach(0..<3, id: \.self) { column in
                        let (digit, letters) = keys[row * 3 + column]
                        digitKey(digit, letters: EzcallLanguage.current == .fa ? Self.persianKeys[row * 3 + column] : letters, size: size)
                    }
                }
            }
            if !landscape {
                GridRow {
                    addContactKey(size: size)
                    callKey(size: size)
                    deleteKey(size: size)
                }
            }
        }
        .environment(\.layoutDirection, .leftToRight)
    }

    private static func keySize(for size: CGSize) -> CGFloat {
        let byWidth = (min(size.width, 400) - 64) / 3.72
        let byHeight = (size.height - 185) / 5.8
        return max(52, min(76, byWidth, byHeight))
    }

    @ViewBuilder private var lineSelector: some View {
        if !isCarrierMode {
            if !alwaysAskSIM { SimLinePicker(routes: relay.senderStatus?.sim_routes, calls: true, selected: Binding(get: { sim }, set: { pickedLine = $0; pickedExplicitly = true })) }
            if let routes = relay.senderStatus?.sim_routes, !routes.canUseCallDefault, routes.available(calls: true).isEmpty {
                Text("Set the default calling SIM in Settings on the sending Android phone.")
                    .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
        } else if relay.carrierSession == nil, !carrierLines.isEmpty {
            Menu {
                ForEach(carrierLines) { line in
                    Button(line.label) {
                        carrierSIM = line.id
                        carrierProblem = nil
                    }
                }
            } label: {
                Label(carrierLine?.label ?? ezText("Choose SIM"), systemImage: "simcard")
                    .font(.subheadline.weight(.medium))
                    .padding(.horizontal, 12)
                    .frame(minHeight: 44)
                    .capsuleGlass()
            }
            .accessibilityLabel("Choose SIM")
            .accessibilityValue(carrierLine?.label ?? "")
            .disabled(carrierBusy)
        }
    }

    @ViewBuilder private var carrierResponse: some View {
        if let carrierProblem {
            Text(carrierProblem)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .padding(.horizontal, 24)
        }
        if showsCarrierResult || relay.carrierSession != nil {
            VStack(alignment: .leading, spacing: 4) {
                if relay.carrierPending {
                    ProgressView("Waiting for the sending phone…")
                } else {
                    if let answer = relay.carrierText {
                        ScrollView {
                            Text(answer).textSelection(.enabled)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .frame(maxHeight: 96)
                    }
                    if let result = relay.carrierResult, relay.carrierText == nil || result.outcome != "ok" {
                        Text(result.description).font(.footnote).foregroundStyle(.secondary)
                    }
                    if let session = relay.carrierSession {
                        Button("Cancel carrier menu", role: .destructive) {
                            relay.usePhoneTool(PhoneToolsCommand(action: "ussd_cancel", session: session))
                        }
                        .buttonStyle(.bordered)
                        .disabled(carrierBusy)
                    } else {
                        Button("Done") { showsCarrierResult = false }.buttonStyle(.bordered)
                    }
                }
            }
            .font(.subheadline)
            .frame(maxWidth: 320, alignment: .leading)
            .padding(.horizontal, 24)
        }
    }

    private var display: some View {
        let candidates = matches
        return VStack(spacing: 4) {
            phoneNumberText(number)
                .font(.system(size: 40, weight: .medium, design: .rounded).monospacedDigit())
                .lineLimit(1)
                .minimumScaleFactor(0.5)
                .truncationMode(.head)
                .frame(maxWidth: .infinity, minHeight: 50)
                .environment(\.layoutDirection, .leftToRight)
                .padding(.horizontal, 24)
                .contextMenu {
                    if !number.isEmpty {
                        Button { UIPasteboard.general.string = number } label: { Label("Copy", systemImage: "doc.on.doc") }
                    }
                }
                .accessibilityLabel(number.isEmpty ? ezText("No number entered") : number)
                .accessibilityIdentifier("keypad.number")

            if !isCarrierMode {
                PasteButton(payloadType: String.self) { strings in
                    guard strings.count == 1, let value = strings.first else { return }
                    applyPasted(value)
                }
                .labelStyle(.titleAndIcon)
                .buttonBorderShape(.capsule)
                .frame(minHeight: 44)
                .accessibilityIdentifier("keypad.paste")
            }

            if let first = candidates.first {
                VStack(alignment: .leading, spacing: 0) {
                    Button { select(first) } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "person.crop.circle.fill")
                            first.title.foregroundStyle(.primary).lineLimit(1)
                            Spacer(minLength: 4)
                            phoneNumberText(first.number).foregroundStyle(.secondary).lineLimit(1)
                                .layoutPriority(1)
                        }
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                    }
                    if candidates.count > 1 {
                        Divider()
                        Button { showingMatches = true } label: {
                            Label(ezText("%lld more", Int64(candidates.count - 1)), systemImage: "magnifyingglass")
                                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                    }
                }
                .font(.subheadline)
                .buttonStyle(.plain)
                .padding(.horizontal, 14)
                .frame(maxWidth: 320, minHeight: 89)
                .background(.thinMaterial, in: .rect(cornerRadius: 20))
                .padding(.horizontal, 24)
            } else {
                Color.clear.frame(height: 89).accessibilityHidden(true)
            }
        }
    }

    private var matches: [Match] {
        let typed = Self.digits(in: number)
        guard !isCarrierMode, typed.count >= 2, !number.contains("*"), !number.contains("#") else { return [] }
        let international = number.hasPrefix("+") || typed.hasPrefix("00")
        let prefix = typed.hasPrefix("00") ? String(typed.dropFirst(2)) : typed
        guard prefix.count >= 2 else { return [] }
        let localPrefix = !international && typed.hasPrefix("0") ? String(typed.dropFirst()) : nil
        var seen = Set<String>()
        let results: [Match] = relay.data.contactsIncludingDeviceSuggestions(phoneContacts).flatMap { contact -> [Match] in
            let spelled = international ? nil : Self.spelled(prefix, in: contact.name)
            let favorite = !contact.id.hasPrefix("iphone:") && relay.data.isFavorite(contact)
            return Set(contact.numbers).sorted().compactMap { address -> Match? in
                let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
                let body = trimmed.hasPrefix("+") ? trimmed.dropFirst() : trimmed[...]
                guard body.allSatisfy({ $0.isNumber || $0.isWhitespace || "-().".contains($0) }) else { return nil }
                let digits = Self.digits(in: trimmed)
                guard (1...63).contains(digits.count) else { return nil }
                let normalized = digits.hasPrefix("00") ? String(digits.dropFirst(2)) : digits
                let formattedInternational = trimmed.hasPrefix("+") || digits.hasPrefix("00")
                let matchesLocal = localPrefix.map { local in
                    formattedInternational && (1...3).contains { normalized.dropFirst($0).hasPrefix(local) }
                } ?? false
                let iranian = prefix.hasPrefix("98") && prefix.count > 2 && normalized.hasPrefix("0" + String(prefix.dropFirst(2)))
                guard spelled != nil || normalized.contains(prefix) || matchesLocal || iranian else { return nil }
                let rank = normalized == prefix ? 0 : (spelled?.0 ?? (normalized.hasPrefix(prefix) || matchesLocal || iranian ? 3 : 4))
                let name = contact.name.isEmpty ? ezText("No Name") : contact.name
                return Match(id: contact.id + "|" + address, name: name, number: address,
                             rank: rank, favorite: favorite, highlight: spelled?.1)
            }
        }
        let sorted = results.sorted {
            if $0.rank != $1.rank { return $0.rank < $1.rank }
            if $0.favorite != $1.favorite { return $0.favorite }
            return $0.name < $1.name
        }
        return Array(sorted.lazy.filter { seen.insert(Self.digits(in: $0.number)).inserted }.prefix(21))
    }

    private func loadPhoneContacts() async {
        let fetched = await fetchPhoneContacts()
        if !Task.isCancelled, scenePhase == .active { phoneContacts = fetched }
    }

    private static func digits(in value: String) -> String {
        value.compactMap { character in
            guard let digit = character.wholeNumberValue, (0...9).contains(digit) else { return nil }
            return String(digit)
        }.joined()
    }

    private func phoneNumberText(_ value: String) -> Text {
        Text(verbatim: "\u{2066}\(value)\u{2069}")
    }

    private func select(_ match: Match) {
        let address = match.number.trimmingCharacters(in: .whitespacesAndNewlines)
        let digits = Self.digits(in: address)
        number = address.hasPrefix("+") ? "+" + digits : digits
    }

    @ViewBuilder private func digitKey(_ digit: String, letters: String, size: CGFloat) -> some View {
        let key = Button {
            // Holding 0 already entered "+"; the release shouldn't add a 0 as well.
            if enteredPlus {
                enteredPlus = false
                if digit == "0" { return }
            }
            appendDigit(digit)
        } label: {
            VStack(spacing: 0) {
                if digit == "*" {
                    Image(systemName: "asterisk").font(.system(size: size * 0.3, weight: .medium))
                } else {
                    Text(verbatim: digit).font(.system(size: size * 0.46, weight: .medium, design: .rounded))
                }
                if !letters.isEmpty || digit == "1" {
                    Text(letters.isEmpty ? " " : letters)
                        .font(.system(size: size * 0.13, weight: .bold))
                        .tracking(size * 0.025)
                        .padding(.top, -size * 0.04)
                }
            }
            .foregroundStyle(.primary)
        }
        .buttonStyle(KeypadKeyStyle(size: size))
        .accessibilityLabel(digit)
        if digit == "0" {
            key.simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in
                guard number.isEmpty else { return }
                enteredPlus = true
                appendDigit("+")
            })
            .accessibilityActions { Button("Enter Plus") { appendDigit("+") } }
        } else {
            key
        }
    }

    private func callKey(size: CGFloat) -> some View {
        let replying = relay.carrierSession != nil
        return Button(action: call) {
            Image(systemName: replying ? "arrow.up" : isCarrierMode ? "number" : "phone.fill")
                .font(.system(size: size * 0.36))
                .foregroundStyle(.white)
                .frame(width: size, height: size)
        }
        .buttonStyle(KeypadKeyStyle(size: size, tint: Color(uiColor: .systemGreen).opacity(0.85)))
        .accessibilityLabel(replying ? Text("Reply") : isCarrierMode ? Text("Send code") : Text("Call"))
        .disabled(relay.phoneCall != nil || relay.carrierPending || (isCarrierMode && (carrierBusy || number.isEmpty)))
    }

    private func addContactKey(size: CGFloat) -> some View {
        let icon = Image(systemName: "person.badge.plus")
            .font(.title3.weight(.semibold))
            .foregroundStyle(Color.accentColor)
            .frame(width: size, height: size)
            .capsuleGlass()
            .contentShape(Circle())
        return Group {
            if relay.canWriteContacts {
                Menu {
                    Button { contactAction = .iPhone(number) } label: {
                        Label("iPhone Contacts", systemImage: "person.crop.circle")
                    }
                    Button { contactAction = .sender(number) } label: {
                        Label("Add Contact on Sender", systemImage: "person.badge.plus")
                    }
                } label: {
                    icon
                }
                .menuIndicator(.hidden)
            } else {
                Button {
                    contactAction = .iPhone(number)
                } label: {
                    icon
                }
                .buttonStyle(PressDimStyle())
            }
        }
        .opacity(canSaveNumber ? 1 : 0)
        .disabled(!canSaveNumber)
        .accessibilityHidden(!canSaveNumber)
        .accessibilityLabel("Add to Contacts")
    }

    @ViewBuilder private func deleteKey(size: CGFloat) -> some View {
        let key = Button {
            if !number.isEmpty { number.removeLast() }
            carrierProblem = nil
        } label: {
            Image(systemName: "delete.left.fill")
                .font(.system(size: size * 0.3))
                .foregroundStyle(Color(uiColor: .systemGray2))
                .frame(width: size, height: size)
                .contentShape(Rectangle())
        }
        .opacity(number.isEmpty ? 0 : 1)
        .disabled(number.isEmpty)
        .accessibilityLabel("Delete")
        .accessibilityIdentifier("keypad.delete")
        .simultaneousGesture(LongPressGesture(minimumDuration: 0.65).onEnded { _ in
            number = ""
            carrierProblem = nil
        })
        if #available(iOS 17, *) {
            key.buttonStyle(KeypadKeyStyle(size: size)).buttonRepeatBehavior(.enabled)
        } else {
            key.buttonStyle(LegacyKeypadDeleteStyle(size: size))
        }
    }

    /// Like Phone, an empty call press brings back the last number dialed here.
    private func call() {
        if isCarrierMode {
            sendCarrierEntry()
            return
        }
        guard !number.isEmpty else {
            number = lastDialed
            return
        }
        lastDialed = number
        relay.dial(number, sim: alwaysAskSIM ? nil : sim, usePreferredLine: !pickedExplicitly, sceneID: sceneID)
    }

    private func applyPasted(_ value: String) {
        guard !isCarrierMode, let normalized = DialLink.pastedNumber(from: value) else { return }
        carrierProblem = nil
        if relay.carrierSession == nil && !relay.carrierPending { showsCarrierResult = false }
        number = normalized
        keypadHaptics.selectionChanged()
    }

    private func appendDigit(_ digit: String) {
        guard number.count < 64, digit != "+" || number.isEmpty else { return }
        carrierProblem = nil
        if relay.carrierSession == nil && !relay.carrierPending { showsCarrierResult = false }
        number += digit
        keypadHaptics.selectionChanged()
        if relay.canPlayKeypadTones { tones.play(digit) }
    }

    private func sendCarrierEntry() {
        carrierProblem = nil
        guard relay.status == .connected else {
            carrierProblem = "Connect to the sending phone to use these tools."
            return
        }
        guard relay.senderStatus?.phone_tools?.phone_allowed == true else {
            carrierProblem = "Allow Phone Tools in Sharing on the sending phone."
            return
        }
        if relay.carrierSession == nil, relay.senderStatus?.phone_tools?.ussd_permission == false {
            carrierProblem = "Allow Phone permissions on the sending phone to send a carrier code."
            return
        }
        let entry: CarrierEntry
        if let session = relay.carrierSession {
            entry = CarrierEntry(session: session)
        } else if let line = carrierLine {
            entry = CarrierEntry(sim: line.id, interactive: line.menu == true)
        } else {
            carrierProblem = carrierLines.isEmpty
                ? "No active SIMs are available." : "Choose SIM"
            return
        }
        guard let command = entry.command(for: number) else {
            carrierProblem = "Enter a valid carrier code or menu option."
            return
        }
        showsCarrierResult = true
        number = ""
        relay.usePhoneTool(command)
    }
}

@MainActor
private struct ContactsView: View {
    @ObservedObject var relay: RelayController
    var searchesCalls = false
    @Binding var search: String
    @Environment(\.scenePhase) private var scenePhase
    @State private var phoneContacts: [RelayContact] = []
    @State private var selectedContact: ContactRoute?
    @State private var contactsSearch = ""
    @State private var favoritesOnly = false
    @State private var editing: EditRoute?
    @State private var importing = false
    @State private var contactNotice = false

    private struct EditRoute: Identifiable {
        let id = UUID()
        var contact: RelayContact?
    }

    private struct ContactRoute: Hashable {
        let id: String
    }

    init(relay: RelayController, searchesCalls: Bool = false, search: Binding<String> = .constant("")) {
        self.relay = relay
        self.searchesCalls = searchesCalls
        self._search = search
    }

    private var contacts: [RelayContact] { relay.data.contactsIncludingDeviceSuggestions(phoneContacts) }
    private var query: String { searchesCalls ? search : contactsSearch }
    private func isFavorite(_ contact: RelayContact) -> Bool {
        !contact.id.hasPrefix("iphone:") && relay.data.isFavorite(contact)
    }

    private var visibleContacts: [RelayContact] {
        return contacts.filter { contact in
            (!favoritesOnly || isFavorite(contact)) &&
                ContactRules.matches(name: contact.name, numbers: contact.numbers, query: query)
        }
    }

    var body: some View {
        if searchesCalls {
            contactList.searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search")
                .task(id: scenePhase) {
                    guard scenePhase == .active else {
                        phoneContacts = []
                        return
                    }
                    let fetched = await fetchPhoneContacts()
                    if !Task.isCancelled { phoneContacts = fetched }
                }
        } else {
            contactList.searchable(text: $contactsSearch, prompt: "Search Contacts")
                .toolbar {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Menu {
                            Toggle("Favorites Only", isOn: $favoritesOnly)
                            if relay.canWriteContacts {
                                Button {
                                    editing = EditRoute()
                                } label: { Label("Add Contact on Sender", systemImage: "person.badge.plus") }
                                Button { importing = true } label: { Label("Import from iPhone", systemImage: "square.and.arrow.up") }
                            } else if relay.isPaired {
                                Text(ContactWriteStatus.denied.message)
                            }
                        } label: {
                            Label("Contact Options", systemImage: favoritesOnly ? "star.circle.fill" : "ellipsis.circle")
                        }
                    }
                }
                .sheet(isPresented: $importing) { ContactImportReview(relay: relay, target: .sender) }
        }
    }

    private var contactList: some View {
        let visible = visibleContacts
        let matchingCalls = searchesCalls && !search.isEmpty ? relay.data.recentCalls.filter {
            relay.name(for: $0.address).localizedCaseInsensitiveContains(search)
                || $0.address.localizedCaseInsensitiveContains(search)
        }.sorted { $0.date > $1.date } : []
        let starred = visible.filter(isFavorite)
        let sections = Dictionary(grouping: visible.filter { !isFavorite($0) }) { contact in
            guard let initial = contact.name.trimmingCharacters(in: .whitespacesAndNewlines)
                    .folding(options: .diacriticInsensitive, locale: .current).first, initial.isLetter else { return "#" }
            return String(initial).uppercased(with: .current)
        }
        let initials = sections.keys.sorted { left, right in
            if left == "#" { return false }
            if right == "#" { return true }
            return left.localizedStandardCompare(right) == .orderedAscending
        }

        return List {
            if searchesCalls {
                if !search.isEmpty {
                    if !visible.isEmpty { Section("Contacts") { ForEach(visible, content: contactRow) } }
                    if !matchingCalls.isEmpty {
                        Section("Calls") {
                            ForEach(matchingCalls) { call in
                                NavigationLink {
                                    CallHistoryCard(relay: relay, ids: [call.id])
                                } label: {
                                    HStack {
                                        Avatar(name: relay.contactName(for: call.address), size: 44)
                                        Text(relay.name(for: call.address)).lineLimit(1)
                                        Spacer()
                                        Text(RelayDates.list(call.timestamp)).foregroundStyle(.secondary)
                                    }
                                }
                                .modifier(HistoryDeleteSwipe(action: call.state == .ended ? {
                                    relay.deleteCalls([call.id])
                                } : nil))
                            }
                        }
                    }
                }
            } else {
                if !starred.isEmpty { Section("Favorites") { ForEach(starred, content: contactRow) } }
                ForEach(initials, id: \.self) { initial in
                    let section = Section(initial) {
                        ForEach(sections[initial, default: []], content: contactRow)
                    }
                    if #available(iOS 26, *) {
                        section.sectionIndexLabel(Text(initial))
                    } else {
                        section
                    }
                }
                if !visible.isEmpty {
                    Text(ezText("Contacts: %lld", Int64(visible.count)))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity)
                        .listRowSeparator(.hidden)
                }
            }
        }
        .listStyle(.plain)
        .overlay {
            if !searchesCalls && relay.data.visibleContacts.isEmpty && !favoritesOnly && query.isEmpty {
                EzcallEmptyState("No Contacts", systemImage: "person.crop.circle",
                    description: Text("Contacts shared from your Android will appear here."))
            } else if !searchesCalls && visible.isEmpty && (favoritesOnly || !query.isEmpty) {
                EzcallEmptyState("No Matching Contacts", systemImage: "magnifyingglass",
                    description: Text("Change the search or turn off Favorites Only."))
            } else if searchesCalls && !search.isEmpty && visible.isEmpty && matchingCalls.isEmpty {
                EzcallEmptyState.search(text: search)
            }
        }
        .navigationTitle(LocalizedStringKey(searchesCalls ? "Search" : "Contacts"))
        .navigationBarTitleDisplayMode(.inline)
        .ezcallDestination(item: $selectedContact) { route in
            if let contact = contacts.first(where: { $0.id == route.id }) {
                ContactCard(relay: relay, name: contact.name.isEmpty ? nil : contact.name,
                            numbers: Array(Set(contact.numbers)).sorted())
                    .toolbar {
                        if !contact.id.hasPrefix("iphone:") {
                            ToolbarItem(placement: .navigationBarTrailing) {
                                Menu {
                                    contactActions(contact)
                                } label: { Label("Contact Options", systemImage: "ellipsis.circle") }
                            }
                        }
                    }
            } else {
                EzcallEmptyState("Contact Unavailable", systemImage: "person.crop.circle")
            }
        }
        .sheet(item: $editing) { ContactEditor(relay: relay, original: $0.contact) }
        .alert("Couldn’t save the contact change. Try again.", isPresented: $contactNotice) {
            Button("OK", role: .cancel) {}
        }
        .refreshable { await relay.refresh() }
    }

    private func contactRow(_ contact: RelayContact) -> some View {
        Button {
            selectedContact = ContactRoute(id: contact.id)
        } label: {
            HStack(spacing: 14) {
                Avatar(name: contact.name, size: 46, photo: contact.photo)
                Text(contact.name.isEmpty ? ezText("No Name") : contact.name)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if isFavorite(contact) {
                    Image(systemName: "star.fill").foregroundStyle(.tint).accessibilityLabel("Favorite")
                }
            }
            .padding(.vertical, 8)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu { if !contact.id.hasPrefix("iphone:") { contactActions(contact) } }
        .modifier(HistoryDeleteSwipe(action: contact.id.hasPrefix("iphone:") ? nil : {
            relay.deleteContact(contact.favoriteKey)
        }))
    }

    @ViewBuilder
    private func contactActions(_ contact: RelayContact) -> some View {
        Button {
            if !relay.favoriteContact(contact) { contactNotice = true }
        } label: {
            Label(isFavorite(contact) ? LocalizedStringKey("Remove from Favorites") : LocalizedStringKey("Add to Favorites"),
                  systemImage: isFavorite(contact) ? "star.slash" : "star")
        }
        if relay.canWriteContacts && contact.revision != nil && contact.simulated != true {
            Button { editing = EditRoute(contact: contact) } label: { Label("Edit Contact on Sender", systemImage: "pencil") }
        }
    }

}

@MainActor
private struct InternetSettings: View {
    @ObservedObject var relay: RelayController
    @AppStorage("internetRoutePriority") private var priority = 0
    @State private var checking = false
    @State private var results: [Int?] = []
    @State private var verified: Bool?

    private var connection: some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            let link = relay.activeInternetLink
            let path = link?.pathInfo
            VStack(alignment: .leading, spacing: 14) {
                Label {
                    Text(LocalizedStringKey(relay.internetRouteLabel)).font(.headline)
                } icon: {
                    Image(systemName: link != nil ? "globe" : relay.status == .connected ? "link" : "antenna.radiowaves.left.and.right")
                        .foregroundStyle(relay.status == .connected ? Color.green : Color.accentColor)
                }
                if link != nil {
                    Divider()
                    LabeledContent("WebRTC route") {
                        if let relayed = path?.relayed {
                            if relayed { Text("Relayed via TURN") } else { Text("Direct connection") }
                        } else { Text("Checking route…") }
                    }
                    if let ms = path?.rtt {
                        LabeledContent("Round-trip time") { Text(verbatim: "\(ms) ms").monospacedDigit() }
                    }
                }
                LabeledContent {
                    if path?.vpn == true { Text("VPN in use") }
                    else { Text("System routing") }
                } label: { Label("VPN", systemImage: "lock.shield") }
                if InternetLink.retrySeconds > 0 {
                    Text("Retry in") + Text(" \(InternetLink.retrySeconds) ") + Text("seconds")
                }
                if relay.isPaired && !relay.connectionPaused && relay.status != .connected {
                    Button(action: relay.tryInternetNow) {
                        Label("Try Internet now", systemImage: "arrow.clockwise").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(!relay.canTryInternet)
                }
            }
            .padding(.vertical, 4)
        }
        .task {
            while !Task.isCancelled {
                relay.activeInternetLink?.refreshPath()
                do { try await Task.sleep(for: .seconds(5)) } catch { break }
            }
        }
    }

    var body: some View {
        Form {
            Section {
                connection
            } header: {
                Text("Connection status")
            } footer: {
                if !relay.isPaired || relay.connectionPaused {
                    Text("Pair the phones and start the service first.")
                } else {
                    Text("If a VPN is available to this app, the system can use it. Your VPN settings control which routes are allowed.")
                }
            }
            Section {
                Picker("Connection preference", selection: $priority) {
                    Text("Automatic").tag(0)
                    Text("Prefer Bluetooth").tag(1)
                    Text("Prefer Internet").tag(2)
                    Text(receiverText("Internet only")).tag(3)
                }
                .pickerStyle(.menu)
                .onChange(of: priority) { _ in relay.routePreferenceChanged() }
            } footer: {
                Text("Applies to the next connection. Calls and active links stay connected.")
                if priority == 3 {
                    Text(receiverText("Calls and messages require Internet. Bluetooth is still used for pairing."))
                }
            }
            Section {
                Button { checking = true } label: {
                    if checking { ProgressView("Checking servers…") }
                    else { Label("Check servers", systemImage: "network") }
                }
                .disabled(checking)
                .task(id: checking) {
                    guard checking else { return }
                    async let installation = InternetLink.verifyInstallation()
                    results = await InternetLink.probeServers()
                    verified = await installation
                    checking = false
                }
                if !checking {
                    if let verified {
                        if verified { Label("App verified", systemImage: "checkmark.shield") }
                        else { Label("Could not verify this installation", systemImage: "exclamationmark.shield") }
                    }
                    ForEach(results.indices, id: \.self) { index in
                        let title = index == 0 ? ezText("Primary") : ezText("Backup") + " \(index)"
                        LabeledContent(title) {
                            if !InternetLink.available(index) { Text("Server busy. Try again later.") }
                            else if let ms = results[index] { Text(verbatim: "\(ms) ms") }
                            else { Text("Server unreachable") }
                        }
                    }
                }
            } header: {
                Text("Server check")
            } footer: {
                Text("Signaling only. This check does not test call audio.")
            }
        }
        .navigationTitle("Internet connection")
    }
}

@MainActor
private struct PezhvakHealth: View {
    @ObservedObject var relay: RelayController
    @ObservedObject private var tunnel = SenderTunnel.shared

    private var vpn: String {
        if tunnel.status == .connected { return "Connected" }
        if tunnel.status == .reasserting { return tunnel.recovering ? "Restoring VPN…" : "Traffic blocked" }
        if tunnel.active || tunnel.busy { return "Connecting…" }
        guard let status = relay.senderStatus else { return "Awaiting status" }
        if status.vpn_allowed == true { return status.vpn_tunnel == true ? "Ready" : "Proxy available" }
        return status.vpn_tunnel == true ? "Waiting for Sender VPN" : "Off"
    }

    private var audio: String {
        if relay.callReconnecting { return "Reconnecting…" }
        if relay.callAudioActive { return "In use" }
        guard relay.status == .connected else { return "Awaiting status" }
        if relay.audioMode == .off { return "Setup required" }
        if relay.audioPath == false { return "Audio path unavailable" }
        return relay.audioMode == .twoWay ? "Two-way" : "Listen only"
    }

    private func row(_ title: String, _ symbol: String, _ value: String) -> some View {
        LabeledContent {
            Text(senderHealthText(value)).multilineTextAlignment(.trailing)
        } label: { Label(senderHealthText(title), systemImage: symbol) }
        .accessibilityElement(children: .combine)
    }

    var body: some View {
        LabeledContent {
            if relay.status == .connected {
                Text(relay.usesModem ? ezText("Connected via modem Wi-Fi") :
                     senderHealthText(relay.internetConnected ? "Via internet" : "Via Bluetooth"))
            } else {
                Text(LocalizedStringKey(relay.deviceStatusTitle))
            }
        } label: { Label(senderHealthText("Connection"), systemImage: "link") }
        row("Call control", "phone", relay.status != .connected ? "Awaiting status" : relay.callControl ? "Enabled" : "Off")
        row("Call audio", "waveform", audio)
        row("Microphone", "mic", relay.microphone == .granted ? "Enabled" : "Needs attention")
        row("Notifications", "bell", [.authorized, .provisional, .ephemeral].contains(relay.alerts) ? "Enabled" : "Off")
        row("Shared VPN", "lock.shield", vpn)
        if tunnel.status == .reasserting {
            Text(senderHealthText("Traffic blocked until VPN reconnects or you stop sharing.")).font(.footnote)
            Button(senderHealthText("Retry VPN")) { tunnel.recover(resetAttempts: true) }
                .disabled(tunnel.recovering || !relay.canRepairVPN)
            Button(receiverText("Stop VPN sharing"), role: .destructive) {
                tunnel.stop()
                relay.stopVPNShare()
            }
        }
    }
}

private struct RelaySettings: View {
    @AppStorage("ezcall.batteryThreshold") private var batteryThreshold = 0
    @AppStorage("ezcall.callLine") private var callLine = -1
    @AppStorage("ezcall.smsLine") private var smsLine = -1
    @ObservedObject var relay: RelayController
    @Binding var phoneToolDestination: PhoneToolDestination?
    @AppStorage(SMSAlertTone.preference) private var smsAlertTone = SMSAlertTone.system
    @AppStorage(RelaySIMRoutes.alwaysAskPreference) private var alwaysAskSIM = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var confirmForget = false
    @State private var showLiveStatusError = false
    @State private var confirmBugReport = false
    @State private var sendingBugReport = false
    @State private var bugReportStatus: LocalizedStringKey?
    @State private var importingDeviceContacts = false

    @AppStorage(EzcallLanguage.preference) private var language = EzcallLanguage.en

    var body: some View {
        Form {
            Section {
                AppLockSetting()
            }
            Section(language == .fa ? "اتصال" : "Connection") {
                NavigationLink {
                    if relay.isPaired {
                        androidSettings
                    } else {
                        PairView(relay: relay)
                    }
                } label: {
                    androidStatus
                }
                .accessibilityIdentifier("settings.android")
            }

            if relay.isPaired && !relay.usesModem {
                Section(language == .fa ? "اشتراک‌گذاری" : "Sharing") {
                    NavigationLink {
                        callSettings
                    } label: {
                        settingsLabel("Calls", systemImage: "phone.fill")
                    }
                    NavigationLink {
                        CompanionView(session: relay.companion)
                    } label: {
                        Label(language == .fa ? "ابزارهای اشتراک‌گذاری" : "Sharing tools",
                              systemImage: "square.and.arrow.up")
                    }
                    NavigationLink {
                        syncSettings
                    } label: {
                        settingsLabel("Messages and Contacts", systemImage: "arrow.triangle.2.circlepath")
                    }
                }
            }

            Section {
                NavigationLink {
                    notificationSettings
                } label: {
                    settingsLabel("Notifications", systemImage: "bell.badge")
                }
                if relay.isPaired && !relay.usesModem {
                    NavigationLink {
                        PhoneToolsView(relay: relay)
                    } label: {
                        settingsLabel("Phone Tools", systemImage: "antenna.radiowaves.left.and.right")
                    }
                }
            }

            Section(language == .fa ? "پیشرفته" : "Advanced") {
                if !relay.usesModem {
                    NavigationLink {
                        permissionSettings
                    } label: {
                        settingsLabel("Permissions", systemImage: "hand.raised")
                    }
                }
                Link(destination: URL(string: "https://ehsatn.github.io/EZcall/privacy.html")!) {
                    Label(language == .fa ? "حریم خصوصی" : "Privacy Policy", systemImage: "lock.shield")
                }
                Button { confirmBugReport = true } label: {
                    if sendingBugReport {
                        ProgressView("Send Bug Report")
                    } else {
                        Label("Send Bug Report", systemImage: "paperplane")
                    }
                }
                .disabled(sendingBugReport)
                .alert("Send Bug Report", isPresented: $confirmBugReport) {
                    Button("Cancel", role: .cancel) {}
                    Button("Send Bug Report") {
                        sendingBugReport = true
                        bugReportStatus = nil
                        Task { @MainActor in
                            let sent: Bool
                            if let report = relay.bugReport() {
                                sent = await relay.uploadDiagnosticReport(report)
                            } else {
                                sent = false
                            }
                            if sent { bugReportStatus = "Bug report sent." }
                            else if relay.reportCoolingDown { bugReportStatus = "You can send one report every 24 hours." }
                            else { bugReportStatus = "Could not send the bug report. Please try again." }
                            sendingBugReport = false
                        }
                    }
                } message: {
                    Text("Send your phone model, software versions, recent connection events and, when available, audio diagnostics from your last call to EasyCall?")
                }
                if let bugReportStatus { Text(bugReportStatus).font(.footnote).foregroundStyle(.secondary) }
                EzcallLanguagePicker()
                    .pickerStyle(.navigationLink)
                EzcallAppearancePicker()
                    .pickerStyle(.navigationLink)
            }

            Section(language == .fa ? "درباره برنامه" : "About") {
                if let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
                   let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String {
                    LabeledContent("Version", value: "\(version) (\(build))")
                }
                AppReviewLink()
            }
        }
        .navigationTitle("Settings")
        .navigationBarTitleDisplayMode(.large)
        .ezcallDestination(item: $phoneToolDestination) { destination in
            if relay.usesModem { ModemDashboard(relay: relay) }
            else { PhoneToolsView(relay: relay, focus: destination) }
        }
        .toolbar {
            ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
        }
    }

    private var androidStatus: some View {
        HStack(spacing: 12) {
            Image(systemName: relay.usesModem ? "wifi.router.fill" : "iphone")
                .font(.title2.weight(.medium))
                .foregroundStyle(Color(uiColor: .systemBlue))
                .frame(width: 44, height: 44)
                .background(Color(uiColor: .systemBlue).opacity(0.12), in: Circle())
                .accessibilityHidden(true)

            VStack(alignment: .leading, spacing: 4) {
                Text(LocalizedStringKey(relay.usesModem ? "Modem" : "Android"))
                    .font(.headline)
                HStack(spacing: 6) {
                    if relay.status.inProgress {
                        ProgressView().controlSize(.small).accessibilityHidden(true)
                    } else {
                        Circle()
                            .fill(relay.status == .connected ? Color(uiColor: .systemGreen) : Color(uiColor: .systemGray))
                            .frame(width: 7, height: 7)
                            .accessibilityHidden(true)
                    }
                    Text(LocalizedStringKey(relay.isPaired ? relay.deviceStatusTitle : "Link a phone or modem"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .accessibilityAddTraits(.updatesFrequently)
            }
        }
        .padding(.vertical, 6)
    }

    private var androidSettings: some View {
        Form {
            Section {
                LabeledContent("Status") { Text(LocalizedStringKey(relay.deviceStatusTitle)) }
                if relay.usesModem {
                    if !relay.connectionPaused {
                        Label(LocalizedStringKey(relay.internetRouteLabel), systemImage: "wifi")
                        if relay.status != .connected {
                            Button(action: openSettings) {
                                Label("Local Network settings", systemImage: "gearshape")
                            }
                        }
                    }
                } else {
                    NavigationLink {
                        InternetSettings(relay: relay)
                    } label: {
                        Label {
                            VStack(alignment: .leading) {
                                Text("Internet connection")
                                if relay.status == .connected {
                                    Text(LocalizedStringKey(relay.internetRouteLabel)).font(.footnote).foregroundStyle(.secondary)
                                }
                            }
                        } icon: { Image(systemName: "globe") }
                    }
                }
                if relay.status == .denied {
                    Button(action: openSettings) {
                        Label("Allow Bluetooth in Settings", systemImage: "gearshape")
                    }
                }
                if relay.isPaired, !relay.connectionPaused, relay.status.inProgress {
                    Button(action: relay.reconnectAndroid) {
                        Label(LocalizedStringKey(relay.usesModem ? "Reconnect modem" : "Reconnect Android"), systemImage: "arrow.clockwise")
                    }
                }
                Button {
                    relay.setConnectionPaused(!relay.connectionPaused)
                } label: {
                    if relay.connectionPaused {
                        Label(LocalizedStringKey(relay.usesModem ? "Reconnect modem" : "Reconnect Android"), systemImage: "link")
                    } else {
                        Label(LocalizedStringKey(relay.usesModem ? "Disconnect modem" : "Disconnect Android"), systemImage: "antenna.radiowaves.left.and.right.slash")
                    }
                }
                Button { relay.testConnection() } label: {
                    if relay.testing {
                        ProgressView(ezText("Testing: %@", ezText(relay.connectionTestStage.title)))
                    } else {
                        Label("Test Connection", systemImage: "checkmark.circle")
                    }
                }
                .disabled(relay.testing)
            } footer: {
                if relay.status != .connected, let feedback = relay.feedback {
                    Text(LocalizedStringKey(feedback))
                }
                ForEach(relay.connectionTestAttempts.indices, id: \.self) { index in
                    Text(relay.connectionTestAttempts[index].summary(number: index + 1))
                }
            }

            if relay.isPaired && !relay.usesModem {
                Section {
                    PezhvakHealth(relay: relay)
                    Button { relay.checkPezhvak() } label: {
                        Label(senderHealthText("Pezhvak · Check and fix"), systemImage: "stethoscope")
                    }
                    .disabled(relay.testing || relay.checkingPezhvak)
                    if relay.pezhvakResult.contains("MIC") {
                        if relay.microphone == .undetermined {
                            Button("Allow Microphone") {
                                relay.requestMicrophone { relay.checkPezhvak() }
                            }
                        } else if relay.microphone == .denied {
                            Button("Allow Microphone in Settings", action: openSettings)
                        }
                    }
                    if relay.pezhvakResult.contains("ALERTS") {
                        Button("Open Settings", action: openSettings)
                    }
                } header: {
                    Text(senderHealthText("Pezhvak · Health"))
                } footer: {
                    if relay.pezhvakResult.isEmpty {
                        Text(senderHealthText("Check the connection, call audio and permissions on both phones."))
                    } else {
                        Text(relay.pezhvakSummary).accessibilityAddTraits(.updatesFrequently)
                    }
                }
                .onChange(of: relay.microphone) { permission in
                    if permission == .granted && relay.pezhvakResult.contains("MIC") { relay.checkPezhvak() }
                }
            }

            if !relay.usesModem && RelayController.supportsLiveStatus {
                Section {
                    Button {
                        if relay.liveStatusActive {
                            relay.stopLiveStatus()
                        } else if !relay.startLiveStatus() {
                            showLiveStatusError = true
                        }
                    } label: {
                        Label(
                            relay.liveStatusActive ? LocalizedStringKey("Hide Live Status") : LocalizedStringKey("Show Live Status"),
                            systemImage: "waveform"
                        )
                    }
                    .alert("Live Activities Unavailable", isPresented: $showLiveStatusError) {
                        Button("OK", role: .cancel) {}
                    } message: {
                        Text("Allow Live Activities for EasyCall in iPhone Settings and try again.")
                    }
                }
            }

            Section {
                Button(role: .destructive) { confirmForget = true } label: {
                    Label(LocalizedStringKey(relay.usesModem ? "Forget modem" : "Forget Android"), systemImage: "link.badge.minus")
                }
            }
        }
        .navigationTitle(LocalizedStringKey(relay.usesModem ? "Modem" : "Android"))
        .navigationBarTitleDisplayMode(.inline)
        .confirmationDialog(LocalizedStringKey(relay.usesModem ? "Forget this modem?" : "Forget this Android?"), isPresented: $confirmForget, titleVisibility: .visible) {
            Button("Forget and Keep Data") { relay.userForgetPhone(keepingData: true) }
            Button("Forget and Delete Data", role: .destructive) { relay.userForgetPhone(keepingData: false) }
        } message: {
            Text("Choose whether to keep calls, messages and contacts on this iPhone.")
        }
    }

    private var callSettings: some View {
        Form {
            Section {
                LabeledContent("Answer and Decline") {
                    Text(LocalizedStringKey(relay.callControl ? "On" : "Off"))
                }
                LabeledContent("Call from iPhone") {
                    Text(LocalizedStringKey(relay.canDial ? "On" : "Off"))
                }
            }
            Section {
                LabeledContent("Call Audio") {
                    Text(LocalizedStringKey(relay.audioMode.title))
                }
            } footer: {
                Text("Set up call control and audio on Android.")
            }
            Section {
                Toggle("Always Ask for SIM", isOn: $alwaysAskSIM)
                if let routes = relay.senderStatus?.sim_routes, routes.lines.count > 1 {
                    if !alwaysAskSIM {
                        Picker(receiverText("SIM for calls"), selection: $callLine) {
                            Text(receiverText("Phone default")).tag(-1)
                            ForEach(routes.available(calls: true)) { Text($0.label).tag($0.id) }
                        }
                    }
                    Picker(receiverText("SIM for new messages"), selection: $smsLine) {
                        Text(receiverText("Phone default")).tag(-1)
                        ForEach(routes.lines) { Text($0.label).tag($0.id) }
                    }
                }
            } footer: {
                Text("Choose a SIM for each call when more than one line can place calls.")
            }
            Section {
                Picker(receiverText("Sender battery alert"), selection: $batteryThreshold) {
                    Text("20% / 10%").tag(0)
                    Text("Off").tag(-1)
                    ForEach([10, 15, 20, 25, 30, 40, 50], id: \.self) { value in
                        Text(verbatim: "\(value)%").tag(value)
                    }
                }
            } footer: {
                Text(receiverText("Custom alerts repeat every five percentage points."))
            }
            Section {
                DisclosureGroup(receiverText("Test your first call")) {
                    Text(receiverText("1. Check that call audio is ready."))
                    Text(receiverText("2. Lock this iPhone and call the Sender SIM from another phone."))
                    Text(receiverText("3. Answer here and test speech in both directions."))
                    Text(receiverText("4. Hang up and check that both phones end the call."))
                }
            }
            Section {
                NavigationLink {
                    RecordingsView(relay: relay)
                } label: {
                    Label("Call Recordings", systemImage: "waveform")
                }
            } footer: {
                Text("Recordings stay on the Sending phone until downloaded over the same Wi-Fi.")
            }
        }
        .navigationTitle("Calls")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var syncSettings: some View {
        Form {
            Section {
                Button { relay.syncNow() } label: {
                    if relay.syncing {
                        ProgressView {
                            Text(relay.importingSMS ? "Importing SMS History…" : "Syncing…")
                        }
                    } else {
                        Label("Sync Now", systemImage: "arrow.clockwise")
                    }
                }
                .disabled(relay.syncing || !relay.canSync)
                LabeledContent("Last Synced") {
                    if let date = relay.lastSyncedAt {
                        Text(date, format: .dateTime.month().day().hour().minute())
                    } else {
                        Text("Never")
                    }
                }
            } footer: {
                if let result = relay.syncResult {
                    Text(LocalizedStringKey(result))
                }
                if relay.status == .connected && !relay.incrementalSync {
                    Text("Update ezcall on Android to enable automatic checks for missed messages and contact changes.")
                }
            }

            ContactCopiesSettings(relay: relay)
        }
        .navigationTitle("Messages and Contacts")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var notificationSettings: some View {
        Form {
            Section {
                switch relay.alerts {
                case .authorized, .provisional, .ephemeral:
                    Button(action: openNotificationSettings) {
                        LabeledContent("Manage Notifications") { Text("On") }
                    }
                    if relay.badgesDisabled {
                        Button(action: openNotificationSettings) {
                            Label {
                                Text("Turn On App Icon Badges in Settings", tableName: "NotificationSettings")
                            } icon: { Image(systemName: "app.badge") }
                        }
                    }
                case .denied:
                    Button(action: openNotificationSettings) {
                        Label("Turn On Notifications in Settings", systemImage: "bell.slash")
                    }
                default:
                    Button { relay.enableAlerts() } label: {
                        Label("Turn On Notifications", systemImage: "bell")
                    }
                }
            } footer: {
                Text("SMS previews follow your iPhone’s Show Previews setting.")
            }
            Section {
                NavigationLink {
                    smsSoundSettings
                } label: {
                    LabeledContent("SMS Alert Sound", value: ezText(smsAlertTone.title))
                }
            }
        }
        .navigationTitle("Notifications")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var smsSoundSettings: some View {
        Form {
            Section {
                ForEach(SMSAlertTone.allCases, id: \.self) { tone in
                    HStack {
                        Button { smsAlertTone = tone } label: {
                            HStack {
                                Text(LocalizedStringKey(tone.title)).foregroundStyle(.primary)
                                Spacer()
                                if smsAlertTone == tone {
                                    Image(systemName: "checkmark").accessibilityHidden(true)
                                }
                            }
                            .contentShape(Rectangle())
                        }
                        .accessibilityAddTraits(smsAlertTone == tone ? .isSelected : [])
                        Button {
                            let content = UNMutableNotificationContent()
                            content.body = ezText(tone.title)
                            content.sound = tone.notificationSound
                            UNUserNotificationCenter.current().add(
                                UNNotificationRequest(identifier: SMSAlertTone.previewID, content: content, trigger: nil)
                            )
                        } label: {
                            Image(systemName: "play.circle").frame(minWidth: 44, minHeight: 44)
                        }
                        .accessibilityLabel(Text("Preview Sound", tableName: "NotificationSettings"))
                        .accessibilityValue(Text(LocalizedStringKey(tone.title)))
                        .disabled(relay.alerts != .authorized || relay.phoneCall != nil)
                    }
                    .buttonStyle(.borderless)
                }
            } footer: {
                if #available(iOS 17.2, *) {
                    Text("To use Note, select System Default here and choose Note in iPhone Settings → Sounds & Haptics → Default Alerts.",
                         tableName: "NotificationSettings")
                }
            }
        }
        .navigationTitle("SMS Alert Sound")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var permissionSettings: some View {
        Form {
            Section {
                switch relay.microphone {
                case .granted:
                    LabeledContent {
                        Text("Allowed")
                    } label: {
                        Label("Microphone", systemImage: "mic")
                    }
                case .denied:
                    Button(action: openSettings) { Label("Allow Microphone in Settings", systemImage: "mic") }
                default:
                    Button { relay.requestMicrophone() } label: { Label("Allow Microphone", systemImage: "mic") }
                }
                Button {
                    if CNContactStore.authorizationStatus(for: .contacts) == .notDetermined {
                        Task { _ = try? await CNContactStore().requestAccess(for: .contacts) }
                    } else {
                        openSettings()
                    }
                } label: {
                    Label("iPhone Contacts", systemImage: "person.crop.circle")
                }
                Button { importingDeviceContacts = true } label: {
                    Label("Import Contacts to EasyCall", systemImage: "person.crop.circle.badge.plus")
                }
                Button {
                    if INPreferences.siriAuthorizationStatus() == .notDetermined {
                        INPreferences.requestSiriAuthorization { _ in }
                    } else {
                        openSettings()
                    }
                } label: {
                    Label("Siri Calling", systemImage: "waveform")
                }
            }
            if #available(iOS 18.0, *) {
                Section {
                    PasscodeAutoFillPermission(relay: relay)
                } footer: {
                    Text("Suggest recent SMS codes from the linked Android.")
                }
            }
        }
        .navigationTitle("Permissions")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $importingDeviceContacts) {
            ContactImportReview(relay: relay, target: .easyCall)
        }
    }

    private func settingsLabel(_ title: LocalizedStringKey, systemImage: String) -> some View {
        Label {
            Text(title)
        } icon: {
            Image(systemName: systemImage)
                .foregroundStyle(Color(uiColor: .systemBlue))
                .frame(width: 24)
        }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }

    private func openNotificationSettings() {
        if let url = URL(string: UIApplication.openNotificationSettingsURLString) { openURL(url) }
    }
}

@available(iOS 18.0, *)
private struct PasscodeAutoFillPermission: View {
    @ObservedObject var relay: RelayController
    @Environment(\.scenePhase) private var scenePhase
    @State private var enabled = false
    @State private var requesting = false

    var body: some View {
        Button {
            Task {
                requesting = true
                defer { requesting = false }
                if enabled {
                    ASSettingsHelper.openCredentialProviderAppSettings(completionHandler: nil)
                } else {
                    enabled = await ASSettingsHelper.requestToTurnOnCredentialProviderExtension()
                    if enabled { relay.refreshPasscodes() }
                }
            }
        } label: {
            LabeledContent {
                Text(enabled ? "On" : "Off")
            } label: {
                Label("SMS Code AutoFill", systemImage: "number.square")
            }
        }
        .disabled(requesting)
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            enabled = await ASCredentialIdentityStore.shared.state().isEnabled
        }
    }
}

@MainActor
private final class KeypadTones {
    private var player: AVAudioPlayer?
    private var waves: [Character: Data] = [:]

    func play(_ digit: String) {
        guard let key = digit.first, let (low, high) = CallAudio.frequencies(key) else { return }
        if waves[key] == nil { waves[key] = wave(low: low, high: high) }
        guard let data = waves[key] else { return }
        do {
            let session = AVAudioSession.sharedInstance()
            if session.category != .ambient { try session.setCategory(.ambient) }
            player?.stop()
            let tone = try AVAudioPlayer(data: data)
            tone.volume = 0.12
            player = tone
            tone.play()
        } catch {
            player = nil
        }
    }

    private func wave(low: Double, high: Double) -> Data {
        let rate = 16_000
        let count = 1_280
        var data = Data("RIFF".utf8)
        func append<T: FixedWidthInteger>(_ value: T) {
            var little = value.littleEndian
            withUnsafeBytes(of: &little) { data.append(contentsOf: $0) }
        }
        append(UInt32(36 + count * 2))
        data.append(contentsOf: "WAVEfmt ".utf8)
        append(UInt32(16))
        append(UInt16(1))
        append(UInt16(1))
        append(UInt32(rate))
        append(UInt32(rate * 2))
        append(UInt16(2))
        append(UInt16(16))
        data.append(contentsOf: "data".utf8)
        append(UInt32(count * 2))
        for index in 0..<count {
            let phase = 2 * Double.pi * Double(index) / Double(rate)
            let envelope = Double(min(80, index, count - index - 1)) / 80
            append(Int16(5_000 * envelope * (sin(phase * low) + sin(phase * high))))
        }
        return data
    }
}

private struct AppReviewLink: View {
    private static var reviewURL: URL? {
        guard let id = Bundle.main.object(forInfoDictionaryKey: "EzcallReviewAppID") as? String,
              !id.isEmpty, id.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
        return URL(string: "https://apps.apple.com/app/id\(id)?action=write-review")
    }

    var body: some View {
        if let url = Self.reviewURL {
            Link(destination: url) { Label("Rate and Review", systemImage: "star") }
        } else {
            Link(destination: URL(string: "https://github.com/ehsatn/EZcall/issues")!) {
                Label("Send Feedback", systemImage: "text.bubble")
            }
        }
    }
}

private struct RequiredUpdateView: View {
    @Environment(\.openURL) private var openURL

    var body: some View {
        GeometryReader { geometry in
            ScrollView {
                VStack(spacing: 16) {
                    Image(systemName: "arrow.down.circle.fill")
                        .font(.largeTitle)
                        .symbolRenderingMode(.hierarchical)
                        .foregroundStyle(Color.accentColor)
                        .accessibilityHidden(true)

                    Text("Update Required")
                        .font(.title2.bold())
                        .accessibilityAddTraits(.isHeader)
                    Text("Install the latest beta to keep using EasyCall.")
                        .foregroundStyle(.secondary)

                    ProminentButton(title: "Update in App Store") {
                        openURL(IOSUpdatePolicy.appStoreURL)
                    }
                    Text("Open the App Store to get the latest version of EasyCall.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.center)
                .padding(24)
                .frame(maxWidth: 380)
                .background(Color(uiColor: .secondarySystemGroupedBackground),
                            in: RoundedRectangle(cornerRadius: 28))
                .padding(24)
                .frame(maxWidth: .infinity, minHeight: geometry.size.height)
            }
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
    }
}
