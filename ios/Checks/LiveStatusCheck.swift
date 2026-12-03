import Foundation

@main
enum LiveStatusCheck {
    static func main() throws {
        let controls = RelayLiveState.PhoneControls(internet: false, mobileData: true, bluetoothTethering: false,
                                                    airplane: false, finding: true, ringer: nil)
        let connected = RelayLiveState(isConnected: true, bluetooth: .on, batteryPercent: 83,
                                       internetEnabled: false, hotspotEnabled: true,
                                       cellularSignals: [4, 0, nil, -1, 5], phoneControls: controls)
        precondition(connected.batteryPercent == 83 && connected.internetEnabled == false && connected.hotspotEnabled == true)
        precondition(connected.showsHotspot && connected.signalLevels == [4, 0, nil, nil, nil])

        let disconnected = RelayLiveState(isConnected: false, bluetooth: .off, batteryPercent: 83,
                                          internetEnabled: true, hotspotEnabled: true,
                                          cellularSignals: [4, 2], phoneControls: controls)
        precondition(disconnected.batteryPercent == nil && disconnected.internetEnabled == nil && disconnected.hotspotEnabled == nil)
        precondition(disconnected.phoneControls == nil)
        precondition(disconnected.bluetooth == .off)
        precondition(!disconnected.showsHotspot && disconnected.signalLevels.isEmpty)

        let unreported = RelayLiveState(isConnected: true, bluetooth: .on, batteryPercent: 83,
                                        internetEnabled: nil, hotspotEnabled: nil)
        precondition(unreported.internetEnabled == nil && unreported.hotspotEnabled == nil)
        precondition(!unreported.showsHotspot && unreported.signalLevels.isEmpty)
        let hotspotOff = RelayLiveState(isConnected: true, bluetooth: .on, batteryPercent: 100,
                                        internetEnabled: true, hotspotEnabled: false, cellularSignals: [2, 1])
        precondition(!hotspotOff.showsHotspot && hotspotOff.signalLevels == [2, 1])
        precondition(hotspotOff.batteryPercent == 100)
        let previousBuild = Data(#"{"isConnected":true,"bluetooth":"on","batteryPercent":83,"internetEnabled":true}"#.utf8)
        let restored = try JSONDecoder().decode(RelayLiveState.self, from: previousBuild)
        precondition(restored.batteryPercent == 83 && restored.hotspotEnabled == nil && restored.phoneControls == nil)
        precondition(!restored.showsHotspot && restored.signalLevels.isEmpty)
        let decoded = try JSONDecoder().decode(RelayLiveState.self, from: JSONEncoder().encode(connected))
        precondition(decoded == connected && decoded.phoneControls == controls)

        let legacySnapshot = try WidgetConnection.Snapshot.decode(previousBuild)
        precondition(legacySnapshot.status == restored && legacySnapshot.activity == .init())
        let snapshot = WidgetConnection.Snapshot(status: connected, activity: .init(unreadMessages: 3, newCalls: 2))
        let reloaded = try WidgetConnection.Snapshot.decode(JSONEncoder().encode(snapshot))
        precondition(reloaded == snapshot && !snapshot.needsWidgetReload(since: reloaded))
        precondition(snapshot.needsWidgetReload(since: .init(status: connected)))
        let weakerSignal = RelayLiveState(isConnected: true, bluetooth: .on, batteryPercent: 83,
                                          internetEnabled: false, hotspotEnabled: true,
                                          cellularSignals: [3, 0, nil, -1, 5], phoneControls: controls)
        precondition(snapshot.needsWidgetReload(since: .init(status: weakerSignal, activity: snapshot.activity)))

        let normal = "group.app.xcall.relay"
        precondition(WidgetConnection.groupIdentifiers(bundleID: "app.xcall.relay.widgets", configured: normal) == [normal])
        for bundleID in ["app.xcall.relay.TEAM", "app.xcall.relay.TEAM.widgets"] {
            precondition(WidgetConnection.groupIdentifiers(bundleID: bundleID, configured: normal) ==
                         ["group.app.xcall.relay.TEAM", normal])
        }
    }
}
