import Foundation
#if os(iOS)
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

        static func decode(_ data: Data) throws -> Self {
            let decoder = JSONDecoder()
            if let current = try? decoder.decode(Self.self, from: data) { return current }
            return Self(status: try decoder.decode(RelayLiveState.self, from: data))
        }

        func needsWidgetReload(since previous: Self?) -> Bool {
            previous?.status.isConnected != status.isConnected ||
            previous?.status.batteryPercent != status.batteryPercent ||
            previous?.status.hotspotEnabled != status.hotspotEnabled ||
            previous?.status.internetEnabled != status.internetEnabled ||
            previous?.status.signalLevels != status.signalLevels ||
            previous?.activity != activity
        }
    }

    static func groupIdentifiers(bundleID: String?, configured: String?) -> [String] {
        // iLoader derives the shared group from the re-signed app ID.
        let appID = bundleID.map { $0.hasSuffix(".widgets") ? String($0.dropLast(".widgets".count)) : $0 }
        let derived = appID.map { "group.\($0)" }
        return [derived, configured == derived ? nil : configured].compactMap { $0 }
    }

#if os(iOS)
    private static let snapshotFile: URL? = {
        let bundle = Bundle.main
        let candidates = groupIdentifiers(bundleID: bundle.bundleIdentifier,
                                          configured: bundle.object(forInfoDictionaryKey: "EzcallWidgetGroup") as? String)
        return candidates.lazy.compactMap { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: $0) }
            .first?.appendingPathComponent("relay-status.json")
    }()

    static var snapshot: RelayLiveState? { current?.status }

    static var current: Snapshot? {
        guard let snapshotFile, let data = try? Data(contentsOf: snapshotFile) else { return nil }
        return try? Snapshot.decode(data)
    }

    #if !EZCALL_WIDGET
    @MainActor
    static func publish(_ snapshot: Snapshot) {
        guard let snapshotFile else { return }
        let previous = current
        guard previous != snapshot else { return }
        do {
            let state = snapshot.status
            let previousStatus = previous?.status
            let data = try JSONEncoder().encode(snapshot)
            try data.write(to: snapshotFile, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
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
                for tool in PhoneToolDestination.switches where tool.switchValue(in: previousStatus) != tool.switchValue(in: state) {
                    ControlCenter.shared.reloadControls(ofKind: tool.kind)
                }
            }
        } catch {
            NSLog("Could not update the shared relay status")
        }
    }
    #endif
#endif
}
