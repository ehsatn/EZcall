import Foundation
#if os(iOS)
import UserNotifications
import WidgetKit
#endif

enum WidgetConnection {
    static let kind = "ezcall.calls"
    static let hotspotControlKind = "ezcall.hotspot"

    struct ActivityCounts: Codable, Equatable, Sendable {
        var unreadMessages = 0
        var newCalls = 0
    }

    struct Snapshot: Codable, Equatable, Sendable {
        let status: RelayLiveState
        var activity = ActivityCounts()
        var pairingID: String?
        var lastPhoneValues: [String: Bool]?

        static func decode(_ data: Data) throws -> Self {
            let decoder = JSONDecoder()
            if let current = try? decoder.decode(Self.self, from: data) { return current }
            return Self(status: try decoder.decode(RelayLiveState.self, from: data))
        }

        func needsWidgetReload(since previous: Self?) -> Bool {
            previous?.status.isConnected != status.isConnected ||
            previous?.status.bluetooth != status.bluetooth ||
            previous?.status.batteryPercent != status.batteryPercent ||
            previous?.status.hotspotEnabled != status.hotspotEnabled ||
            previous?.status.wifiEnabled != status.wifiEnabled ||
            previous?.status.internetEnabled != status.internetEnabled ||
            previous?.status.visibleLines != status.visibleLines ||
            previous?.status.phoneControls != status.phoneControls ||
            previous?.activity != activity ||
            previous?.pairingID != pairingID ||
            previous?.lastPhoneValues != lastPhoneValues
        }

        func retainedValues(from previous: Self?) -> [String: Bool] {
            // A complete Sender report replaces the cache, including revoked permissions.
            guard let pairingID, previous?.pairingID == pairingID, status.phoneControls == nil else { return [:] }
            return previous?.lastPhoneValues ?? [:]
        }

        func phoneValue(_ key: String, current: Bool?) -> Bool? {
            if status.isConnected || pairingID == nil { return current }
            return current ?? lastPhoneValues?[key]
        }
    }

    enum HistorySection: String, Sendable {
        case calls, messages
    }

    struct History: Codable, Equatable, Sendable {
        static let limit = 5

        struct Record: Codable, Equatable, Sendable {
            let token: String
            let title: String
            let detail: String
            let date: Date
            let canCall: Bool
            let canMessage: Bool
        }

        let calls: [Record]
        let messages: [Record]

        func record(at position: Int, in section: HistorySection) -> Record? {
            let records = section == .calls ? calls : messages
            guard records.indices.contains(position) else { return nil }
            let record = records[position]
            if section == .messages, !record.detail.contains(where: { !$0.isWhitespace }) { return nil }
            return record
        }

        static func allowsPreviews(authorized: Bool, previewsEnabled: Bool) -> Bool {
            authorized && previewsEnabled
        }
    }

    struct HistoryAction: Equatable, Sendable {
        enum Kind: String, Sendable { case call, message }
        private static let scheme = "app.xcall.relay.widget"
        let kind: Kind
        let section: HistorySection
        let token: String

        init(kind: Kind, section: HistorySection, token: String) {
            self.kind = kind
            self.section = section
            self.token = token
        }

        init?(kind: String, section: String, token: String) {
            guard let kind = Kind(rawValue: kind), let section = HistorySection(rawValue: section),
                  section == .calls || kind == .message,
                  token.utf8.count == 44, Data(base64Encoded: token)?.count == 32 else { return nil }
            self.init(kind: kind, section: section, token: token)
        }

        init?(url: URL) {
            guard url.absoluteString.utf8.count <= 256,
                  let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
                  parts.scheme == Self.scheme, parts.host == "history",
                  parts.user == nil, parts.password == nil, parts.port == nil,
                  parts.path.isEmpty, parts.fragment == nil,
                  let query = parts.queryItems, query.count == 3,
                  query[0].name == "action", let verb = query[0].value,
                  query[1].name == "section", let list = query[1].value,
                  query[2].name == "id", let token = query[2].value else { return nil }
            // An older widget snapshot may still link to Reply until WidgetKit refreshes it.
            self.init(kind: verb == "reply" && list == HistorySection.messages.rawValue ? "message" : verb,
                      section: list, token: token)
        }

        var url: URL {
            var parts = URLComponents()
            parts.scheme = Self.scheme
            parts.host = "history"
            parts.queryItems = [.init(name: "action", value: kind.rawValue),
                                .init(name: "section", value: section.rawValue),
                                .init(name: "id", value: token)]
            return parts.url!
        }

        var fallbackURL: URL {
            URL(string: "\(Self.scheme)://\(kind == .call ? "calls" : "messages")")!
        }
    }

    static func groupIdentifiers(bundleID: String?, configured: String?) -> [String] {
        // iLoader derives the shared group from the re-signed app ID.
        let appID = bundleID.map { $0.hasSuffix(".widgets") ? String($0.dropLast(".widgets".count)) : $0 }
        let derived = appID.map { "group.\($0)" }
        return [derived, configured == derived ? nil : configured].compactMap { $0 }
    }

#if os(iOS)
    private static let container: URL? = {
        let bundle = Bundle.main
        let candidates = groupIdentifiers(bundleID: bundle.bundleIdentifier,
                                          configured: bundle.object(forInfoDictionaryKey: "EzcallWidgetGroup") as? String)
        return candidates.lazy.compactMap { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: $0) }.first
    }()
    private static let snapshotFile = container?.appendingPathComponent("relay-status.json")
    private static let historyFile = container?.appendingPathComponent("widget-history.json")

    static var snapshot: RelayLiveState? { current?.status }

    static var current: Snapshot? {
        guard let snapshotFile, let data = try? Data(contentsOf: snapshotFile) else { return nil }
        excludeFromBackup(snapshotFile)
        return try? Snapshot.decode(data)
    }

    static var history: History? {
        guard let historyFile, let data = try? Data(contentsOf: historyFile) else { return nil }
        excludeFromBackup(historyFile)
        return try? JSONDecoder().decode(History.self, from: data)
    }

    static func phoneValue(_ tool: PhoneToolDestination) -> Bool? {
        guard let current else { return nil }
        return current.phoneValue(tool.rawValue, current: tool.switchValue(in: current.status))
    }

    static func allowsPreviews(_ settings: UNNotificationSettings) -> Bool {
        History.allowsPreviews(authorized: settings.authorizationStatus == .authorized,
                               previewsEnabled: settings.showPreviewsSetting == .always ||
                                settings.showPreviewsSetting == .whenAuthenticated)
    }

    private static func excludeFromBackup(_ url: URL) {
        var target = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do {
            try target.setResourceValues(values)
        } catch {
            NSLog("Could not exclude %@ from backup: %@", url.lastPathComponent, String(describing: error))
        }
    }

    #if !EZCALL_WIDGET
    @MainActor
    static func reloadHomeWidgetAfterUpdate() {
        guard let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String else { return }
        let defaults = UserDefaults.standard
        let key = "ezcall.homeWidgetReloadedBuild"
        guard defaults.string(forKey: key) != build else { return }
        WidgetCenter.shared.reloadTimelines(ofKind: kind)
        defaults.set(build, forKey: key)
    }

    /// Set when the history couldn't be written, usually because the iPhone was locked. Widgets rendered
    /// then had no readable history, so the next successful publish reloads them even if nothing changed.
    @MainActor private static var historyNeedsReload = false

    /// Message previews stay under complete protection, so they're unreadable while the iPhone is locked.
    /// The app publishes again when protected data becomes available.
    @MainActor
    static func publishHistory(_ newHistory: History?) {
        guard let historyFile else { return }
        do {
            if let newHistory {
                guard historyNeedsReload || history != newHistory else { return }
                try JSONEncoder().encode(newHistory).write(to: historyFile, options: [.atomic, .completeFileProtection])
                excludeFromBackup(historyFile)
            } else {
                guard FileManager.default.fileExists(atPath: historyFile.path) else { return }
                try FileManager.default.removeItem(at: historyFile)
            }
            historyNeedsReload = false
            WidgetCenter.shared.reloadTimelines(ofKind: kind)
        } catch {
            historyNeedsReload = true
            NSLog("Could not update the shared widget history")
        }
    }

    @MainActor
    static func publish(_ newSnapshot: Snapshot) {
        guard let snapshotFile else { return }
        let previous = current
        var snapshot = newSnapshot
        if snapshot.pairingID != nil {
            var values = snapshot.retainedValues(from: previous)
            for tool in PhoneToolDestination.switches {
                if let value = tool.switchValue(in: snapshot.status) { values[tool.rawValue] = value }
            }
            snapshot.lastPhoneValues = values
        }
        guard previous != snapshot else { return }
        do {
            let state = snapshot.status
            let previousStatus = previous?.status
            let data = try JSONEncoder().encode(snapshot)
            try data.write(to: snapshotFile, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            excludeFromBackup(snapshotFile)
            if snapshot.needsWidgetReload(since: previous) {
                WidgetCenter.shared.reloadTimelines(ofKind: kind)
            }
            if #available(iOS 18, *), previousStatus?.hotspotEnabled != state.hotspotEnabled {
                ControlCenter.shared.reloadControls(ofKind: hotspotControlKind)
            }
            if #available(iOS 18, *), previousStatus?.batteryPercent != state.batteryPercent {
                ControlCenter.shared.reloadControls(ofKind: PhoneToolDestination.power.kind)
            }
            if #available(iOS 18, *) {
                for tool in [.wifi] + PhoneToolDestination.switches {
                    let oldValue = tool == .wifi ? previousStatus?.wifiEnabled : previous?.phoneValue(tool.rawValue, current: tool.switchValue(in: previousStatus))
                    let newValue = tool == .wifi ? state.wifiEnabled : snapshot.phoneValue(tool.rawValue, current: tool.switchValue(in: state))
                    if oldValue != newValue { ControlCenter.shared.reloadControls(ofKind: tool.kind) }
                }
            }
        } catch {
            NSLog("Could not update the shared relay status")
        }
    }
    #endif
#endif
}
