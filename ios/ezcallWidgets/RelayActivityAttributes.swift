#if os(iOS)
import ActivityKit

@available(iOS 16.1, *)
struct RelayActivityAttributes: ActivityAttributes {
    typealias ContentState = RelayLiveState
}
#endif

struct RelayLiveState: Codable, Hashable, Sendable {
    enum Bluetooth: String, Codable, Sendable {
        case on, off, unknown
    }

    struct PhoneControls: Codable, Hashable, Sendable {
        let internet: Bool?
        let mobileData: Bool?
        let bluetoothTethering: Bool?
        let airplane: Bool?
        let finding: Bool?
        let ringer: Bool?
    }

    let isConnected: Bool
    let bluetooth: Bluetooth
    let batteryPercent: Int?
    let internetEnabled: Bool?
    let hotspotEnabled: Bool?
    let phoneControls: PhoneControls?
    private let cellularSignals: [Int?]?

    var showsHotspot: Bool { isConnected && hotspotEnabled == true }

    var signalLevels: [Int?] {
        guard isConnected else { return [] }
        return (cellularSignals ?? []).prefix(8).map { level in
            level.flatMap { (0...4).contains($0) ? $0 : nil }
        }
    }

    init(isConnected: Bool, bluetooth: Bluetooth, batteryPercent: Int?, internetEnabled: Bool?,
         hotspotEnabled: Bool?, cellularSignals: [Int?]? = nil, phoneControls: PhoneControls? = nil) {
        self.isConnected = isConnected
        self.bluetooth = bluetooth
        self.batteryPercent = isConnected ? batteryPercent : nil
        self.internetEnabled = isConnected ? internetEnabled : nil
        self.hotspotEnabled = isConnected ? hotspotEnabled : nil
        self.cellularSignals = isConnected ? cellularSignals : nil
        self.phoneControls = isConnected ? phoneControls : nil
    }
}
