import AppIntents
import AVFoundation
import BackgroundTasks
import Contacts
import Intents
import SwiftUI
import UIKit
import UserNotifications

@main
@MainActor
struct EzcallApp: App {
    private static let refreshID = "app.xcall.relay.refresh"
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
    @State private var lastCallTab = HomeTab.recents
    @State private var callListID = UUID()
    @State private var showsMissedCalls = false
    @State private var contactQuery = ""
    @State private var searchListID = UUID()
    @State private var messagePath: [MessageDestination] = []
    @State private var composingMessage = false
    @State private var choosingCallRecipient = false
    @State private var pendingCallbackNumber: String?
    @AppStorage("setupComplete") private var setupComplete = false
    @AppStorage("ezcall.minimumSupportedBuild") private var minimumSupportedBuild = 0
    @AppStorage(EzcallLanguage.preference) private var language = EzcallLanguage.en
    @AppStorage(EzcallAppearance.preference) private var appearance = EzcallAppearance.system
    @Environment(\.scenePhase) private var scenePhase

    private struct PendingRedial: Equatable {
        let number: String
        let deadline: ContinuousClock.Instant
        var systemLink = false
    }

    private enum HomeTab: String, CaseIterable {
        case recents = "Calls", contacts = "Contacts", keypad = "Keypad", search = "Search", messages = "Messages"

        var icon: String {
            switch self {
            case .recents: "clock.fill"
            case .contacts: "person.crop.circle.fill"
            case .keypad: "circle.grid.3x3.fill"
            case .search: "magnifyingglass"
            case .messages: "message.fill"
            }
        }
    }

    var body: some Scene {
        WindowGroup { windowContent }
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
                choosingCallRecipient = false
                pendingCallbackNumber = nil
            } else {
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openPhoneToolIfReady()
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
            presentVisibleCall()
        } else if phase == .background {
            scheduleRefresh()
        }
    }

    private var windowContent: some View {
        ZStack {
            if updateRequired {
                RequiredUpdateView()
                    .safeAreaInset(edge: .top, spacing: 0) {
                        if let call = relay.phoneCall, call.id == minimizedCall { ongoingBar(call) }
                    }
            } else {
                availableContent
            }
        }
        .onAppear {
            presentVisibleCall()
            scenePhaseChanged(scenePhase)
        }
        .task(id: scenePhase) {
            guard scenePhase == .active,
                  let minimum = await IOSUpdatePolicy.fetchMinimumSupportedBuild(),
                  !Task.isCancelled else { return }
            minimumSupportedBuild = minimum
        }
        .onChange(of: updateRequired) { required in
            guard required else { return }
            pendingRedial = nil
            pendingCallbackNumber = nil
        }
        .environment(\.locale, language.locale)
        .environment(\.layoutDirection, language.direction)
        .preferredColorScheme(appearance.colorScheme)
    }

    private var updateRequired: Bool {
        IOSUpdatePolicy.requiresUpdate(installedBuild: IOSUpdatePolicy.installedBuild,
                                       minimumSupportedBuild: minimumSupportedBuild)
    }

    private var availableContent: some View {
        routedContent
            .task(id: scenePhase) {
                guard scenePhase == .active else { return }
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(300)) } catch { return }
                    relay.checkForUpdates()
                }
            }
            .onChange(of: relay.canDial) { _ in dialRecentIfReady() }
            .task(id: pendingRedial) {
                guard let redial = pendingRedial else { return }
                do { try await Task.sleep(until: redial.deadline, clock: .continuous) }
                catch { return }
                guard !Task.isCancelled, pendingRedial == redial else { return }
                dialRecentIfReady()
            }
            .alert("Couldn’t Redial", isPresented: $showRedialError) {
                Button("OK", role: .cancel) {}
            } message: {
                Text([ezText(redialError), defaultCallNumber].compactMap { $0 }.joined(separator: "\n"))
            }
            .alert("Call Audio Unavailable", isPresented: Binding(
                get: { relay.handsetDial != nil },
                set: { if !$0 { relay.resolveHandsetDial(continueCall: false) } }
            )) {
                Button("Continue Call") { relay.resolveHandsetDial(continueCall: true) }
                Button("Cancel", role: .cancel) { relay.resolveHandsetDial(continueCall: false) }
            } message: {
                Text(LocalizedStringKey(RelayController.handsetAudioWarning))
            }
            .alert("Call Back Last Missed Call", isPresented: callbackShown, presenting: pendingCallbackNumber) { number in
                Button("Call") { relay.dial(number) }
                Button("Cancel", role: .cancel) {}
            } message: { number in
                Text(number)
            }
    }

    private var callbackShown: Binding<Bool> {
        Binding(get: { pendingCallbackNumber != nil }, set: { if !$0 { pendingCallbackNumber = nil } })
    }

    private var routedContent: some View {
        appContent
            .onOpenURL(perform: openURL)
            .onContinueUserActivity("INStartCallIntent", perform: redial)
            .onContinueUserActivity("INStartAudioCallIntent", perform: redial)
            .onAppear {
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
                openPhoneToolIfReady()
            }
            .onChange(of: setupComplete) { _ in openPhoneToolIfReady() }
            .onChange(of: relay.phoneToolDestination) { _ in openPhoneToolIfReady() }
            .onChange(of: relay.smsNotificationDestination) { _ in openSMSNotificationIfReady() }
            .onChange(of: relay.siriDestination) { _ in openSiriDestinationIfReady() }
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
            }
            .onChange(of: setupComplete) { _ in
                openSMSNotificationIfReady()
                openSiriDestinationIfReady()
            }
    }

    private func scheduleRefresh() {
        guard relay.isPaired, relay.lastSyncedAt != nil else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.refreshID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    private func openSMSNotificationIfReady() {
        guard !updateRequired, scenePhase == .active, relay.isPaired, setupComplete,
              UIApplication.shared.isProtectedDataAvailable,
              let destination = relay.smsNotificationDestination, let messageID = destination.messageID else { return }
        settings = false
        if let id = relay.phoneCall?.id { minimizedCall = id }
        tab = .messages
        messagePath = [destination]
        relay.consumeSMSNotification(messageID)
    }

    private func openSiriDestinationIfReady() {
        guard !updateRequired, scenePhase == .active, relay.isPaired, setupComplete,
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
            pendingCallbackNumber = number
        }
    }

    private func openURL(_ url: URL) {
        if #available(iOS 18.2, *), url.scheme?.lowercased() == "tel" {
            guard !updateRequired, let number = DialLink.number(from: url) else { return }
            relay.start()
            defaultCallNumber = number
            guard relay.isPaired else {
                showRedialFailure("Link your Android to ezcall, then try again.")
                return
            }
            pendingRedial = PendingRedial(number: number, deadline: .now + .seconds(12), systemLink: true)
            dialRecentIfReady()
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
            composingMessage = false
            tab = .messages
        case .status:
            settings = true
        case nil:
            break
        }
    }

    private var visibleCallID: UUID? {
        guard let id = relay.phoneCall?.id, id != minimizedCall else { return nil }
        return id
    }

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
    private var appContent: some View {
        if relay.isPaired && setupComplete {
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
                if let call = relay.phoneCall, call.id == minimizedCall { ongoingBar(call) }
                if let call = relay.availableHandsetCall {
                    takeCallButton(call)
                        .padding(.horizontal)
                }
                homeTabs
            }
            .onChange(of: tab) { selected in
                if selected != .messages { lastCallTab = selected }
                if selected != .contacts { choosingCallRecipient = false }
            }
            .task(id: visibleNewCallCount) {
                guard !Task.isCancelled, visibleNewCallCount > 0 else { return }
                relay.markCallsViewed()
            }
            .sheet(isPresented: $settings, onDismiss: {
                phoneToolDestination = nil
                openSiriDestinationIfReady()
            }) {
                NavigationStack { RelaySettings(relay: relay, phoneToolDestination: $phoneToolDestination) }
            }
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
    private func takeCallButton(_ call: RelayCall) -> some View {
        let button = Button { relay.takeHandsetCall(call) } label: {
            Label("Take Android call", systemImage: "phone.arrow.down.left")
                .frame(minHeight: 44)
        }
        if #available(iOS 26, *) { button.buttonStyle(.glass) }
        else { button.buttonStyle(.bordered) }
    }

    @ToolbarContentBuilder private var settingsMenu: some ToolbarContent {
        ToolbarItem(placement: .navigationBarTrailing) {
            Menu {
                EzcallLanguagePicker()
                EzcallAppearancePicker()
            } label: {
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
        defaultCallNumber = nil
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
            showRedialFailure("Connect to Android and turn on Call control, then try again.")
            return
        }
        guard relay.isPaired, relay.status == .connected, relay.canDial else { return }
        if redial.systemLink, relay.phoneCall != nil {
            pendingRedial = nil
            showRedialFailure("Finish the current call first.")
            return
        }
        if relay.audioMode == .twoWay, RelayMicrophonePermission.current == .undetermined,
           UIApplication.shared.applicationState != .active { return }
        pendingRedial = nil
        defaultCallNumber = nil
        relay.dial(redial.number)
    }

    private func showRedialFailure(_ message: String) {
        redialError = message
        showRedialError = true
    }

    @ViewBuilder
    private var homeTabs: some View {
        HomeNavigation(selection: $tab) { selection in
            homeContent(selection, inSidebar: true)
        } compact: {
            ZStack {
                phoneTabs
                    .opacity(tab == .messages ? 0 : 1)
                    .allowsHitTesting(tab != .messages)
                    .accessibilityHidden(tab == .messages)
                if tab == .messages { homeContent(.messages) }
            }
        }
    }

    @ViewBuilder
    private var phoneTabs: some View {
        let selection = Binding(get: { tab == .messages ? lastCallTab : tab }, set: { tab = $0 })
        if #available(iOS 26, *) {
            TabView(selection: selection) {
                Tab("Calls", systemImage: HomeTab.recents.icon, value: .recents) { homeContent(.recents) }
                Tab("Contacts", systemImage: HomeTab.contacts.icon, value: .contacts) { homeContent(.contacts) }
                Tab("Keypad", systemImage: HomeTab.keypad.icon, value: .keypad) { homeContent(.keypad) }
                Tab(value: .search, role: .search) { homeContent(.search) }
            }
            .tabViewStyle(.sidebarAdaptable)
        } else {
            TabView(selection: selection) {
                ForEach(HomeTab.allCases.filter { $0 != .messages }, id: \.self) { item in
                    homeContent(item)
                        .tabItem { Label(LocalizedStringKey(item.rawValue), systemImage: item.icon) }
                        .tag(item)
                }
            }
        }
    }

    @ViewBuilder
    private func homeContent(_ item: HomeTab, inSidebar: Bool = false) -> some View {
        switch item {
        case .keypad:
            KeypadView(relay: relay)
        case .recents:
            NavigationStack { RecentsView(relay: relay, showsMissedCalls: $showsMissedCalls, openSettings: openSettings)
                    .homeActions(settings: openSettings, messages: inSidebar ? nil : { tab = .messages }) }
                .id(callListID)
        case .contacts:
            NavigationStack {
                if choosingCallRecipient {
                    ContactNumberPicker(contacts: relay.data.contacts) { number in
                        choosingCallRecipient = false
                        if let number { relay.dial(number) }
                    }
                } else {
                    ContactsView(relay: relay).homeActions(settings: openSettings)
                }
            }
        case .search:
            NavigationStack { ContactsView(relay: relay, searchesCalls: true, search: $contactQuery)
                    .homeActions(settings: openSettings, messages: inSidebar ? nil : { tab = .messages }) }
                .id(searchListID)
        case .messages:
            NavigationStack(path: $messagePath) {
                MessagesView(relay: relay, composing: $composingMessage, composerDismissed: openSiriDestinationIfReady,
                             showCalls: inSidebar ? nil : { tab = lastCallTab })
                    .homeActions(settings: openSettings)
            }
        }
    }

    private func openSettings() {
        settings = true
    }

    private func openPhoneToolIfReady() {
        guard relay.isPaired, setupComplete, let destination = relay.phoneToolDestination else { return }
        relay.phoneToolDestination = nil
        phoneToolDestination = destination
        settings = true
    }

    private struct HomeNavigation<Detail: View, Compact: View>: View {
        @Environment(\.horizontalSizeClass) private var width
        @Binding var selection: HomeTab
        @ViewBuilder let detail: (HomeTab) -> Detail
        @ViewBuilder let compact: () -> Compact

        var body: some View {
            if UIDevice.current.userInterfaceIdiom == .pad && width == .regular {
                NavigationSplitView {
                    List(selection: Binding<HomeTab?>(
                        get: { selection },
                        set: { if let item = $0 { selection = item } }
                    )) {
                        ForEach(HomeTab.allCases, id: \.self) { item in
                            NavigationLink(value: item) {
                                Label(LocalizedStringKey(item.rawValue), systemImage: item.icon)
                            }
                        }
                    }
                    .navigationTitle("EasyCall")
                } detail: {
                    detail(selection)
                }
                .navigationSplitViewStyle(.balanced)
            } else {
                compact()
            }
        }
    }
}

private extension View {
    func homeActions(settings: @escaping () -> Void, messages: (() -> Void)? = nil) -> some View {
        toolbar {
            ToolbarItem(placement: .navigationBarLeading) {
                Button(action: settings) {
                    Image(systemName: "gearshape").font(.title3.weight(.semibold))
                        .frame(minWidth: 44, minHeight: 44)
                }
                .accessibilityLabel("Settings")
                .tint(Color.primary)
            }
            if let messages {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(action: messages) {
                        Image(systemName: "message.fill").font(.title3.weight(.semibold))
                            .frame(minWidth: 44, minHeight: 44)
                    }
                    .accessibilityLabel("Messages")
                    .tint(Color.primary)
                }
            }
        }
    }
}

@MainActor
private final class EzcallDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    private let privacyTag = 824_012
    private var callWindow: UIWindow?
    private weak var previousKeyWindow: UIWindow?
    private var requestedCall: (id: UUID, relay: RelayController, minimize: (UUID) -> Void)?
    private var presentedCallID: UUID?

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
        guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
            .first(where: { $0.activationState == .foregroundActive }) else { return }
        if presentedCallID == id, let callWindow, callWindow.windowScene === scene {
            if !callWindow.isKeyWindow || callWindow.isHidden { callWindow.makeKeyAndVisible() }
            return
        }
        let window = callWindow ?? UIWindow(windowScene: scene)
        if window.windowScene !== scene { window.windowScene = scene }
        if callWindow == nil { previousKeyWindow = scene.keyWindow }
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
        let copy = UNNotificationAction(identifier: "relay-sms-copy", title: ezText("Copy Code"), options: [.authenticationRequired])
        UNUserNotificationCenter.current().setNotificationCategories([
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
        NotificationCenter.default.addObserver(self, selector: #selector(coverScene(_:)),
                                               name: UIScene.willDeactivateNotification, object: nil)
        NotificationCenter.default.addObserver(self, selector: #selector(revealScene(_:)),
                                               name: UIScene.didActivateNotification, object: nil)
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
        if request.content.categoryIdentifier.hasPrefix("relay-sms") || request.identifier.hasPrefix("call-") {
            return [.banner, .list, .sound]
        }
        return []
    }

    func applicationProtectedDataDidBecomeAvailable(_ application: UIApplication) {
        RelayController.shared.protectedDataBecameAvailable()
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                           didReceive response: UNNotificationResponse,
                                           withCompletionHandler completionHandler: @escaping @Sendable () -> Void) {
        let request = response.notification.request
        guard request.content.categoryIdentifier.hasPrefix("relay-sms") || request.identifier.hasPrefix("message-") else {
            completionHandler()
            return
        }
        let identifier = request.content.userInfo["messageID"] as? String ?? request.identifier
        let action = response.actionIdentifier
        let reply = (response as? UNTextInputNotificationResponse)?.userText
        Task { @MainActor in
            RelayController.shared.performSMSNotification(action, identifier: identifier, reply: reply)
            completionHandler()
        }
    }

    @objc private func coverScene(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        for window in scene.windows where (window.isKeyWindow || window === previousKeyWindow) && window.viewWithTag(privacyTag) == nil {
            let cover = UIView(frame: window.bounds)
            cover.tag = privacyTag
            cover.backgroundColor = .systemBackground
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            cover.accessibilityViewIsModal = true
            let logo = UIImageView(image: UIImage(named: "CallProviderIcon")?.withRenderingMode(.alwaysTemplate))
            logo.tintColor = .label
            logo.contentMode = .scaleAspectFit
            let title = UILabel()
            title.text = "EasyCall"
            title.textColor = .label
            title.font = .preferredFont(forTextStyle: .title2)
            title.adjustsFontForContentSizeCategory = true
            let preview = UIStackView(arrangedSubviews: [logo, title])
            preview.axis = .vertical
            preview.alignment = .center
            preview.spacing = 12
            preview.translatesAutoresizingMaskIntoConstraints = false
            cover.addSubview(preview)
            NSLayoutConstraint.activate([
                preview.centerXAnchor.constraint(equalTo: cover.centerXAnchor),
                preview.centerYAnchor.constraint(equalTo: cover.centerYAnchor),
                logo.widthAnchor.constraint(equalToConstant: 48),
                logo.heightAnchor.constraint(equalTo: logo.widthAnchor)
            ])
            window.addSubview(cover)
        }
    }

    @objc private func revealScene(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        for window in scene.windows { window.viewWithTag(privacyTag)?.removeFromSuperview() }
        updateCallWindow()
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
                    Text("Link Your Android")
                        .font(.largeTitle.bold())
                        .accessibilityAddTraits(.isHeader)
                    Text("See calls and texts from your Android on this device.")
                        .foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.center)
                .padding(.top, 40)

                VStack(alignment: .leading, spacing: 20) {
                    step("1.circle.fill", "Open ezcall on your Android and tap **Start pairing**.")
                    step("2.circle.fill", "Choose what to share and tap **Show QR code**.")
                    step("3.circle.fill", "Keep both phones nearby while they connect.")
                }

                if let saved = relay.retainedData {
                    NavigationLink("Saved Data") { SavedRelayDataView(data: saved) }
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
                    Text(LocalizedStringKey(relay.status.title)).font(.headline)
                }
                .frame(minHeight: 50)
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.updatesFrequently)

                if relay.status == .denied {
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

@MainActor
private struct RecentsView: View {
    @ObservedObject var relay: RelayController
    @Binding var showsMissedCalls: Bool
    let openSettings: () -> Void
    @State private var detail: CallDetail?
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
            if let last = groups.last?.last, last.address == call.address, last.state == .ended,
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
        .navigationTitle(showsMissedCalls ? LocalizedStringKey("Missed Calls") : LocalizedStringKey("Calls"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if showsMissedCalls {
                ToolbarItem(placement: .principal) {
                    Menu("Missed Calls") {
                        Button("All Calls") { showsMissedCalls = false }
                    }
                }
            }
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
                Text(LocalizedStringKey(relay.status.title)).foregroundStyle(.secondary)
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
        let contactName = relay.contactName(for: call.address)
        let count = group.calls.count > 1 ? " (\(group.calls.count))" : ""
        return HStack(spacing: 10) {
            Button { showDetail(group) } label: {
                HStack(spacing: 12) {
                    Avatar(name: contactName, size: 46)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(relay.name(for: call.address) + count)
                            .font(.body.weight(.semibold))
                            .foregroundStyle(.primary)
                            .lineLimit(1)
                        Text(subtitle(call, named: contactName != nil))
                            .font(.subheadline)
                            .foregroundStyle(call.state == .ended ? Color.secondary : Color.green)
                            .lineLimit(1)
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

            Button { relay.dial(call.address) } label: {
                Image(systemName: "phone.fill").font(.body.weight(.semibold))
                    .frame(width: 44, height: 44)
                    .capsuleGlass()
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("Call")
            .disabled(call.address.isEmpty)
        }
        .padding(.vertical, 7)
        .modifier(HistoryDeleteSwipe(action: call.state == .ended ? {
            relay.deleteCalls(Set(group.calls.map(\.id)))
        } : nil))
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

private struct KeypadDeleteStyle: PrimitiveButtonStyle {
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
    @ObservedObject var relay: RelayController
    @Environment(\.scenePhase) private var scenePhase
    @State private var phoneContacts: [RelayContact] = []
    @State private var contactRevision = 0
    @State private var number = ""
    @State private var lastDialed = ""
    @State private var sim: Int?
    @State private var tones = KeypadTones()
    @State private var showingMatches = false
    @State private var enteredPlus = false
    @State private var contactAction: ContactAction?
    @State private var carrierSIM: Int?
    @State private var showsCarrierResult = false
    @State private var carrierProblem: LocalizedStringKey?

    private enum ContactAction: Hashable, Identifiable {
        case iPhone(String)
        case sender(String)

        var id: Self { self }
    }

    private struct Match: Identifiable {
        let id: String
        let name: String
        let number: String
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
            let key = Self.keySize(for: proxy.size)
            ScrollView {
                VStack(spacing: 0) {
                    lineSelector
                        .frame(maxWidth: key * 3.72, minHeight: 44, alignment: .leading)
                        .padding(.top, 8)
                    Spacer(minLength: 16)
                    display
                    carrierResponse
                    Spacer(minLength: 16)
                    Grid(horizontalSpacing: key * 0.36, verticalSpacing: key * 0.2) {
                        ForEach(0..<4, id: \.self) { row in
                            GridRow {
                                ForEach(0..<3, id: \.self) { column in
                                    let (digit, letters) = keys[row * 3 + column]
                                    digitKey(digit, letters: letters, size: key)
                                }
                            }
                        }
                        GridRow {
                            addContactKey(size: key)
                            callKey(size: key)
                            deleteKey(size: key)
                        }
                    }
                    .padding(.bottom, 24)
                }
                .frame(maxWidth: .infinity, minHeight: proxy.size.height)
            }
            .ezcallContentBounce()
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
            if scenePhase == .active { await loadPhoneContacts() }
            else { phoneContacts = [] }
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
                                Text(match.name).foregroundStyle(.primary)
                                Text(match.number).font(.subheadline).foregroundStyle(.secondary)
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

    private static func keySize(for size: CGSize) -> CGFloat {
        let byWidth = (min(size.width, 400) - 64) / 3.72
        let byHeight = (size.height - 185) / 5.8
        return max(52, min(76, byWidth, byHeight))
    }

    @ViewBuilder private var lineSelector: some View {
        if !isCarrierMode {
            SimLinePicker(routes: relay.senderStatus?.sim_routes, calls: true, selected: $sim)
            if let routes = relay.senderStatus?.sim_routes, routes.lines.count > 1, routes.available(calls: true).isEmpty {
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
            Text(number)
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

            if let first = candidates.first {
                VStack(alignment: .leading, spacing: 0) {
                    Button { select(first) } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "person.crop.circle.fill")
                            Text(first.name).foregroundStyle(.primary).lineLimit(1)
                            Spacer(minLength: 4)
                            Text(first.number).foregroundStyle(.secondary).lineLimit(1)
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
                .frame(maxWidth: 320)
                .background(.thinMaterial, in: .rect(cornerRadius: 20))
                .padding(.horizontal, 24)
            } else {
                Color.clear.frame(height: 24).accessibilityHidden(true)
            }
        }
    }

    private var matches: [Match] {
        let typed = Self.digits(in: number)
        guard !isCarrierMode, typed.count >= 4, !number.contains("*"), !number.contains("#") else { return [] }
        let international = number.hasPrefix("+") || typed.hasPrefix("00")
        let prefix = typed.hasPrefix("00") ? String(typed.dropFirst(2)) : typed
        let localPrefix = !international && typed.hasPrefix("0") ? String(typed.dropFirst()) : nil
        var seen = Set<String>()
        return (phoneContacts + relay.data.contacts).flatMap { contact in
            Set(contact.numbers).sorted().compactMap { address in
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
                guard normalized.hasPrefix(prefix) || matchesLocal else { return nil }
                guard seen.insert(normalized).inserted else { return nil }
                let name = contact.name.isEmpty ? ezText("No Name") : contact.name
                return Match(id: contact.id + "|" + address, name: name, number: address)
            }
        }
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

    private func select(_ match: Match) {
        let address = match.number.trimmingCharacters(in: .whitespacesAndNewlines)
        let digits = Self.digits(in: address)
        number = address.hasPrefix("+") ? "+" + digits : digits
    }

    private func digitKey(_ digit: String, letters: String, size: CGFloat) -> some View {
        Button {
            // Holding 0 already entered "+"; the release shouldn't add a 0 as well.
            if enteredPlus {
                enteredPlus = false
                return
            }
            appendDigit(digit)
        } label: {
            VStack(spacing: 0) {
                if digit == "*" {
                    Image(systemName: "asterisk").font(.system(size: size * 0.3, weight: .medium))
                } else {
                    Text(digit).font(.system(size: size * 0.46, weight: .medium, design: .rounded))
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
        .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in
            guard digit == "0", number.isEmpty else { return }
            enteredPlus = true
            appendDigit("+")
        })
        .accessibilityLabel(digit)
        .accessibilityActions {
            if digit == "0" { Button("Enter Plus") { appendDigit("+") } }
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
        .disabled(relay.phoneCall != nil || relay.carrierPending ||
                  (isCarrierMode ? carrierBusy || number.isEmpty :
                    !SimLinePicker.canUse(relay.senderStatus?.sim_routes, calls: true, selected: sim)))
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

    private func deleteKey(size: CGFloat) -> some View {
        Button {
            if !number.isEmpty { number.removeLast() }
            carrierProblem = nil
        } label: {
            Image(systemName: "delete.left.fill")
                .font(.system(size: size * 0.3))
                .foregroundStyle(Color(uiColor: .systemGray2))
                .frame(width: size, height: size)
                .contentShape(Rectangle())
        }
        .buttonStyle(KeypadDeleteStyle(size: size))
        .opacity(number.isEmpty ? 0 : 1)
        .disabled(number.isEmpty)
        .accessibilityLabel("Delete")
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
        relay.dial(number, sim: sim ?? relay.senderStatus?.sim_routes?.defaultLine(calls: true))
    }

    private func appendDigit(_ digit: String) {
        guard number.count < 64, digit != "+" || number.isEmpty else { return }
        carrierProblem = nil
        if relay.carrierSession == nil && !relay.carrierPending { showsCarrierResult = false }
        number += digit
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
    @State private var importReview: ImportRoute?
    @State private var importSelection: [RelayContact]?
    @State private var contactNotice = false

    private struct EditRoute: Identifiable {
        let id = UUID()
        var contact: RelayContact?
    }

    private struct ImportRoute: Identifiable {
        let id = UUID()
        let contacts: [RelayContact]
    }

    private struct ContactRoute: Hashable {
        let id: String
    }

    init(relay: RelayController, searchesCalls: Bool = false, search: Binding<String> = .constant("")) {
        self.relay = relay
        self.searchesCalls = searchesCalls
        self._search = search
    }

    private var contacts: [RelayContact] { phoneContacts + relay.data.contacts }
    private var query: String { searchesCalls ? search : contactsSearch }
    private var favorites: Set<String> { relay.data.favoriteContacts ?? [] }

    private func isFavorite(_ contact: RelayContact) -> Bool {
        !contact.id.hasPrefix("iphone:") && favorites.contains(contact.favoriteKey)
    }

    private var visibleContacts: [RelayContact] {
        return contacts.filter { contact in
            (!favoritesOnly || isFavorite(contact)) &&
                ContactRules.matches(name: contact.name, numbers: contact.numbers, query: query)
        }
    }

    var body: some View {
        if searchesCalls {
            contactList.searchable(text: $search, prompt: "Search")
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
                .sheet(isPresented: $importing, onDismiss: reviewImportSelection) {
                    ContactImportPicker { contacts in
                        importSelection = contacts
                        importing = false
                    }
                }
                .sheet(item: $importReview) { ContactImportReview(relay: relay, selected: $0.contacts) }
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
            if !searchesCalls && relay.data.contacts.isEmpty && !favoritesOnly && query.isEmpty {
                EzcallEmptyState("No Contacts", systemImage: "person.crop.circle",
                    description: Text("Contacts shared from your Android will appear here."))
            } else if !searchesCalls && visible.isEmpty && (favoritesOnly || !query.isEmpty) {
                EzcallEmptyState("No Matching Contacts", systemImage: "magnifyingglass",
                    description: Text("Change the search or turn off Favorites Only."))
            } else if searchesCalls && !search.isEmpty && visible.isEmpty && matchingCalls.isEmpty {
                EzcallEmptyState.search(text: search)
            }
        }
        .navigationTitle(searchesCalls ? LocalizedStringKey("Search") : LocalizedStringKey("Contacts"))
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
                Avatar(name: contact.name, size: 46)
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

    private func reviewImportSelection() {
        guard let contacts = importSelection else { return }
        importSelection = nil
        if !contacts.isEmpty { importReview = ImportRoute(contacts: contacts) }
    }
}

@MainActor
private struct RelaySettings: View {
    @ObservedObject var relay: RelayController
    @Binding var phoneToolDestination: PhoneToolDestination?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var confirmForget = false
    @State private var showLiveStatusError = false

    var body: some View {
        Form {
            Section {
                LabeledContent {
                    HStack(spacing: 8) {
                        if relay.status.inProgress { ProgressView() }
                        Text(LocalizedStringKey(relay.status.title))
                    }
                } label: {
                    Label("Status", systemImage: "link")
                }
                Button {
                    relay.setConnectionPaused(!relay.connectionPaused)
                } label: {
                    if relay.connectionPaused {
                        Label("Reconnect Android", systemImage: "link")
                    } else {
                        Label("Disconnect Android", systemImage: "link.badge.minus")
                    }
                }
                Button { relay.testConnection() } label: {
                    Label(LocalizedStringKey(relay.testing ? "Testing…" : "Test Connection"), systemImage: "checkmark.circle")
                }
                .disabled(relay.status != .connected || relay.testing)
                if let result = relay.testResult {
                    Text(LocalizedStringKey(result)).font(.footnote).foregroundStyle(.secondary)
                }
                if relay.status == .denied {
                    Button(action: openSettings) {
                        Label("Allow Bluetooth in Settings", systemImage: "gearshape")
                    }
                }
                if relay.status != .connected, let feedback = relay.feedback {
                    Text(LocalizedStringKey(feedback)).font(.footnote).foregroundStyle(.secondary)
                }
            } header: {
                Text("Android")
            } footer: {
                if relay.connectionPaused {
                    Text("Reconnect to resume relaying calls and messages.")
                } else {
                    Text("Keep Bluetooth on and ezcall running on your Android. The phones reconnect automatically when they’re nearby.")
                }
            }

            Section {
                Button {
                    phoneToolDestination = .overview
                } label: {
                    LabeledContent {
                        Image(systemName: "chevron.forward")
                            .font(.footnote.weight(.semibold))
                            .foregroundStyle(.tertiary)
                            .accessibilityHidden(true)
                    } label: {
                        Label("Phone Tools", systemImage: "antenna.radiowaves.left.and.right")
                    }
                }
                if RelayController.supportsLiveStatus {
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
            } header: {
                Text("Sending Phone")
            }

            Section {
                Button { relay.syncNow() } label: {
                    if relay.syncing {
                        Label {
                            Text(relay.importingSMS ? "Importing SMS History…" : "Syncing…")
                        } icon: {
                            ProgressView()
                        }
                    } else {
                        Label("Check for Updates", systemImage: "arrow.clockwise")
                    }
                }
                .disabled(relay.syncing || !relay.canSync)
                LabeledContent {
                    if let date = relay.lastSyncedAt {
                        Text(date, format: .dateTime.month().day().hour().minute())
                    } else {
                        Text("Never")
                    }
                } label: {
                    Label("Last Synced", systemImage: "clock")
                }
                if let result = relay.syncResult {
                    Text(LocalizedStringKey(result)).font(.footnote).foregroundStyle(.secondary)
                }
            } header: {
                Text("Messages and Contacts")
            } footer: {
                if relay.status == .connected && !relay.incrementalSync {
                    Text("Update ezcall on Android to enable automatic checks for missed messages and contact changes.")
                } else {
                    Text("SMS history is imported once and stays on this iPhone. ezcall automatically checks for missed messages and contact changes when Android is nearby.")
                }
            }

            ContactCopiesSettings(relay: relay)

            Section {
                LabeledContent {
                    Text(LocalizedStringKey(relay.callControl ? "On" : "Off"))
                } label: {
                    Label("Answer and Decline", systemImage: "phone.arrow.down.left")
                }
                LabeledContent {
                    Text(LocalizedStringKey(relay.canDial ? "On" : "Off"))
                } label: {
                    Label("Call from iPhone", systemImage: "phone.arrow.up.right")
                }
                LabeledContent {
                    Text(LocalizedStringKey(relay.audioMode.title))
                } label: {
                    Label("Call Audio", systemImage: "speaker.wave.2")
                }
            } header: {
                Text("Calls")
            } footer: {
                Text("Turn on Call control and set up call audio in ezcall on your Android. Incoming calls use the iPhone call screen.")
            }

            Section("Permissions") {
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

            Section {
                switch relay.alerts {
                case .authorized, .provisional, .ephemeral:
                    Button(action: openNotificationSettings) {
                        LabeledContent { Text("On") } label: {
                            Label("Manage Notifications", systemImage: "bell")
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
            } header: {
                Text("Notifications")
            } footer: {
                Text("SMS alerts show the sender and message according to your iPhone’s Show Previews setting.")
            }

            Section("EasyCall") {
                EzcallLanguagePicker()
                EzcallAppearancePicker()
            }

            Section {
                if let report = relay.lastCallAudioReport {
                    ShareLink(item: report) {
                        Label("Share Last Call Audio Report", systemImage: "square.and.arrow.up")
                    }
                }
                AppReviewLink()
            } header: {
                Text("Support")
            }
            .tint(Color(uiColor: .systemBlue))

            Section {
                if let saved = relay.retainedData {
                    NavigationLink {
                        SavedRelayDataView(data: saved)
                    } label: {
                        Label("Saved Data", systemImage: "archivebox")
                    }
                }
                Button(role: .destructive) { confirmForget = true } label: {
                    Label("Forget Android", systemImage: "link.badge.minus")
                }
            }
        }
        .tint(Color.primary)
        .navigationTitle("Settings")
        .ezcallDestination(item: $phoneToolDestination) { destination in
            PhoneToolsView(relay: relay, focus: destination)
        }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
        }
        .confirmationDialog("Forget this Android?", isPresented: $confirmForget, titleVisibility: .visible) {
            Button("Forget and Keep Data") { relay.forgetPhone(keepingData: true) }
            Button("Forget and Delete Data", role: .destructive) { relay.forgetPhone() }
        } message: {
            Text("Choose whether to keep calls, messages and contacts on this iPhone.")
        }
    }

    private func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
    }

    private func openNotificationSettings() {
        if let url = URL(string: UIApplication.openNotificationSettingsURLString) { openURL(url) }
    }
}

private struct SavedRelayDataView: View {
    private enum Category: String, CaseIterable { case calls = "Calls", messages = "Messages", contacts = "Contacts" }

    let data: RelayData
    @State private var category = Category.calls

    var body: some View {
        List {
            Picker("Saved Data", selection: $category) {
                ForEach(Category.allCases, id: \.self) { Text(LocalizedStringKey($0.rawValue)).tag($0) }
            }
            .pickerStyle(.segmented)

            switch category {
            case .calls:
                ForEach(data.calls, id: \.self) { call in
                    VStack(alignment: .leading) {
                        Text(call.address.isEmpty ? ezText("Unknown Caller") : call.address)
                        Text(call.timestamp, format: .dateTime).font(.caption).foregroundStyle(.secondary)
                    }
                }
            case .messages:
                ForEach(data.messages, id: \.self) { message in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(message.address).font(.headline)
                        Text(message.body)
                        Text(message.timestamp, format: .dateTime).font(.caption).foregroundStyle(.secondary)
                    }
                }
            case .contacts:
                ForEach(data.contacts, id: \.self) { contact in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(contact.name).font(.headline)
                        Text(contact.numbers.joined(separator: "\n")).foregroundStyle(.secondary)
                    }
                }
            }
        }
        .navigationTitle("Saved Data")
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

                    ProminentButton(title: "Update in TestFlight") {
                        openURL(IOSUpdatePolicy.testFlightURL)
                    }
                    Text("Turn on Automatic Updates under App Information on EasyCall’s TestFlight page.")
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
