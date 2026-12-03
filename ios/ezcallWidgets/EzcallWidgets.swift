import AppIntents
import SwiftUI
import WidgetKit

@main
enum EzcallWidgetExtension {
    @MainActor static func main() {
        // Register one configuration for the same widget kind on each OS version.
        if #available(iOS 17, *) {
            EzcallWidgetBundle<EzcallWidgets>.main()
        } else {
            EzcallWidgetBundle<LegacyEzcallWidgets>.main()
        }
    }
}

private struct EzcallWidgetBundle<HomeWidget: Widget>: WidgetBundle {
    var body: some Widget {
        HomeWidget()
        if #available(iOS 16.2, *) {
            RelayStatusWidget()
        }
        if #available(iOS 18, *) {
            EasyCallHotspotControl()
            AndroidBatteryControl()
            PhoneToolControl<PhoneToolTarget.Overview>()
            PhoneToolSwitch<PhoneToolTarget.Internet>()
            PhoneToolSwitch<PhoneToolTarget.MobileNetwork>()
            PhoneToolSwitch<PhoneToolTarget.BluetoothTethering>()
            PhoneToolSwitch<PhoneToolTarget.Airplane>()
            PhoneToolSwitch<PhoneToolTarget.Find>()
            PhoneToolSwitch<PhoneToolTarget.Ringer>()
            PhoneToolControl<PhoneToolTarget.Carrier>()
        }
    }
}

private protocol PhoneToolControlTarget {
    static var tool: PhoneToolDestination { get }
}

private enum PhoneToolTarget {
    enum Overview: PhoneToolControlTarget { static let tool = PhoneToolDestination.overview }
    enum Internet: PhoneToolControlTarget { static let tool = PhoneToolDestination.internet }
    enum MobileNetwork: PhoneToolControlTarget { static let tool = PhoneToolDestination.mobileNetwork }
    enum BluetoothTethering: PhoneToolControlTarget { static let tool = PhoneToolDestination.bluetoothTethering }
    enum Airplane: PhoneToolControlTarget { static let tool = PhoneToolDestination.airplane }
    enum Find: PhoneToolControlTarget { static let tool = PhoneToolDestination.find }
    enum Ringer: PhoneToolControlTarget { static let tool = PhoneToolDestination.ringer }
    enum Carrier: PhoneToolControlTarget { static let tool = PhoneToolDestination.carrier }
}

@available(iOS 18, *)
private struct PhoneToolControl<Target: PhoneToolControlTarget>: ControlWidget {
    private var tool: PhoneToolDestination { Target.tool }

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: tool.kind) {
            ControlWidgetButton(action: OpenPhoneToolIntent(tool)) {
                Label(String(localized: tool.title), systemImage: tool.symbol)
            }
        }
        .displayName(tool.title)
    }
}

@available(iOS 18, *)
private struct PhoneToolSwitch<Target: PhoneToolControlTarget>: ControlWidget {
    private var tool: PhoneToolDestination { Target.tool }

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: tool.kind, provider: Provider()) { state in
            ControlWidgetToggle(tool.title, isOn: state == true, action: SetPhoneToolIntent(tool)) { isOn in
                if state == nil {
                    Label("Unavailable", systemImage: "questionmark.circle")
                } else if isOn {
                    Label("On", systemImage: tool.symbol)
                } else {
                    Label("Off", systemImage: tool.symbol)
                }
            }
            .tint(.green)
        }
        .displayName(tool.title)
    }

    struct Provider: ControlValueProvider {
        var previewValue: Bool? { false }
        func currentValue() async throws -> Bool? { Target.tool.switchValue(in: WidgetConnection.snapshot) }
    }
}

@available(iOS 18, *)
private struct AndroidBatteryControl: ControlWidget {
    private let tool = PhoneToolDestination.power

    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: tool.kind, provider: Provider()) { value in
            ControlWidgetButton(action: OpenPhoneToolIntent(tool)) {
                if let value {
                    Label {
                        Text(Double(value) / 100, format: .percent.precision(.fractionLength(0)))
                    } icon: {
                        Image(systemName: tool.symbol)
                    }
                } else {
                    Label("Unavailable", systemImage: tool.symbol)
                }
            }
        }
        .displayName(tool.title)
    }

    struct Provider: ControlValueProvider {
        var previewValue: Int? { 83 }
        func currentValue() async throws -> Int? { WidgetConnection.snapshot?.batteryPercent }
    }
}

@available(iOS 17, *)
private struct EzcallWidgets: Widget {
    var body: some WidgetConfiguration {
        // Keep the Calls kind so widgets placed by earlier versions update in place.
        AppIntentConfiguration(kind: WidgetConnection.kind, intent: ConfigureCallsMessagesWidget.self,
                               provider: ConfigurableShortcutProvider()) { entry in
            CallsMessagesWidgetView(entry: entry)
        }
        .callsMessagesWidget()
    }
}

private struct LegacyEzcallWidgets: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: WidgetConnection.kind, provider: ShortcutProvider()) { entry in
            CallsMessagesWidgetView(entry: entry)
        }
        .callsMessagesWidget()
    }
}

private extension WidgetConfiguration {
    func callsMessagesWidget() -> some WidgetConfiguration {
        configurationDisplayName("Calls & Messages")
            .description("See Android connection, hotspot and battery status, and open Calls or Messages.")
            .supportedFamilies([.systemSmall, .systemMedium, .systemLarge, .systemExtraLarge])
    }
}

enum SmallWidgetAppearance: String, AppEnum {
    case status, calls, messages

    static var typeDisplayRepresentation: TypeDisplayRepresentation = "Small Widget"
    static var caseDisplayRepresentations: [Self: DisplayRepresentation] = [
        .status: "Status",
        .calls: "Calls",
        .messages: "Messages"
    ]
}

@available(iOS 17, *)
struct ConfigureCallsMessagesWidget: WidgetConfigurationIntent {
    static var title: LocalizedStringResource = "Calls & Messages"

    @Parameter(title: "Small Widget", default: .status)
    var appearance: SmallWidgetAppearance

    static var parameterSummary: some ParameterSummary {
        Switch(.widgetFamily) {
            Case(.systemSmall) { Summary("\(\.$appearance)") }
            DefaultCase { Summary("Calls & Messages") }
        }
    }
}

private struct ShortcutEntry: TimelineEntry {
    let date = Date.now
    let snapshot: WidgetConnection.Snapshot?
    var appearance = SmallWidgetAppearance.status

    static let preview = WidgetConnection.Snapshot(
        status: RelayLiveState(isConnected: true, bluetooth: .on, batteryPercent: 83,
                               internetEnabled: true, hotspotEnabled: true, cellularSignals: [4, 2]),
        activity: .init(unreadMessages: 3, newCalls: 2)
    )
}

private struct ShortcutProvider: TimelineProvider {
    func placeholder(in context: Context) -> ShortcutEntry { ShortcutEntry(snapshot: ShortcutEntry.preview) }

    func getSnapshot(in context: Context, completion: @escaping (ShortcutEntry) -> Void) {
        completion(ShortcutEntry(snapshot: context.isPreview ? ShortcutEntry.preview : WidgetConnection.current))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<ShortcutEntry>) -> Void) {
        completion(Timeline(entries: [ShortcutEntry(snapshot: WidgetConnection.current)], policy: .never))
    }
}

@available(iOS 17, *)
private struct ConfigurableShortcutProvider: AppIntentTimelineProvider {
    func placeholder(in context: Context) -> ShortcutEntry { ShortcutEntry(snapshot: ShortcutEntry.preview) }

    func snapshot(for configuration: ConfigureCallsMessagesWidget, in context: Context) async -> ShortcutEntry {
        ShortcutEntry(snapshot: context.isPreview ? ShortcutEntry.preview : WidgetConnection.current,
                      appearance: configuration.appearance)
    }

    func timeline(for configuration: ConfigureCallsMessagesWidget, in context: Context) async -> Timeline<ShortcutEntry> {
        let entry = ShortcutEntry(snapshot: WidgetConnection.current, appearance: configuration.appearance)
        return Timeline(entries: [entry], policy: .never)
    }
}

private struct CallsMessagesWidgetView: View {
    @Environment(\.widgetFamily) private var family
    @Environment(\.widgetRenderingMode) private var renderingMode
    let entry: ShortcutEntry

    private enum Shortcut {
        case calls, messages

        var destination: WidgetDestination { self == .calls ? .calls : .messages }
        var title: LocalizedStringKey { self == .calls ? "Calls" : "Messages" }
        var symbol: String { self == .calls ? "phone.fill" : "message.fill" }
        var activityLabel: LocalizedStringKey { self == .calls ? "New Calls" : "Unread Messages" }
    }

    private var singleShortcut: Shortcut? {
        guard family == .systemSmall else { return nil }
        switch entry.appearance {
        case .calls: return .calls
        case .messages: return .messages
        case .status: return nil
        }
    }

    private var supportsLinks: Bool {
        if #available(iOS 17, *) { return true }
        return family == .systemLarge || family == .systemExtraLarge
    }

    var body: some View {
        Group {
            if #available(iOS 17, *) {
                content.containerBackground(for: .widget) { Rectangle().fill(.ultraThinMaterial) }
            } else {
                content.padding(12).background(.ultraThinMaterial)
            }
        }
        .widgetURL(singleShortcut?.destination.url ?? (supportsLinks ? WidgetDestination.status.url : WidgetDestination.calls.url))
    }

    private var content: some View {
        Group {
            if let shortcut = singleShortcut {
                shortcutIcon(shortcut, size: 72)
                    .accessibilityLabel(Text(shortcut.title))
            } else {
                VStack(alignment: .leading, spacing: 8) {
                    status
                    Spacer(minLength: 0)
                    switch family {
                    case .systemSmall:
                        shortcuts
                    case .systemLarge:
                        VStack(spacing: 10) { activityRows }
                    default:
                        HStack(spacing: 10) { activityRows }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    @ViewBuilder
    private var status: some View {
        if let state = entry.snapshot?.status {
            let badge = RelayStatusBadge(state: state)
            HStack(spacing: 6) {
                RelaySignalIndicator(state: state)
                    .accessibilityHidden(state.signalLevels.isEmpty)
                badge.connection
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                Spacer(minLength: 0)
                badge.compactBattery
            }
            .font(.caption.weight(.semibold))
            if state.showsHotspot {
                Label("Hotspot On", systemImage: "personalhotspot")
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(.secondary)
            }
            if family == .systemLarge || family == .systemExtraLarge, let enabled = state.internetEnabled {
                LabeledContent {
                    enabled ? Text("On") : Text("Off")
                } label: {
                    Label("Internet", systemImage: "globe")
                }
                .font(.caption)
                .foregroundStyle(.secondary)
            }
        } else {
            Label("Status Unavailable", systemImage: "questionmark.circle")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
        }
    }

    @ViewBuilder
    private var shortcuts: some View {
        if supportsLinks {
            HStack(spacing: 8) {
                shortcutLink(.calls)
                shortcutLink(.messages)
            }
        } else {
            Label("Calls", systemImage: "phone.fill")
                .font(.subheadline.weight(.semibold))
        }
    }

    private func shortcutLink(_ shortcut: Shortcut) -> some View {
        Link(destination: shortcut.destination.url) {
            shortcutIcon(shortcut, size: 44, fillsWidth: true)
        }
        .accessibilityLabel(Text(shortcut.title))
    }

    private func shortcutIcon(_ shortcut: Shortcut, size: CGFloat, fillsWidth: Bool = false) -> some View {
        Image(systemName: shortcut.symbol)
            .font(.system(size: size * 0.41, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: fillsWidth ? nil : size, height: size)
            .frame(maxWidth: fillsWidth ? .infinity : nil)
            .background {
                RoundedRectangle(cornerRadius: size * 0.27)
                    .fill(renderingMode == .fullColor ? Color(red: 0.02, green: 0.31, blue: 0.80) : .white.opacity(0.18))
                    .widgetAccentable()
            }
    }

    @ViewBuilder
    private var activityRows: some View {
        let activity = entry.snapshot?.activity
        activityRow(.calls, count: activity?.newCalls)
        activityRow(.messages, count: activity?.unreadMessages)
    }

    private func activityRow(_ shortcut: Shortcut, count: Int?) -> some View {
        let row = HStack(spacing: 8) {
            shortcutIcon(shortcut, size: 44)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                if let count {
                    Text(count, format: .number)
                        .font(.title3.weight(.semibold).monospacedDigit())
                        .privacySensitive()
                } else {
                    Text("Unavailable")
                        .font(.caption2.weight(.medium))
                }
                Text(shortcut.activityLabel)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .minimumScaleFactor(0.8)
                    .lineLimit(2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(8)
        .frame(maxHeight: family == .systemLarge || family == .systemExtraLarge ? .infinity : nil)
        .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 16))
        .accessibilityElement(children: .combine)
        return Group {
            if supportsLinks {
                Link(destination: shortcut.destination.url) { row }
            } else {
                row
            }
        }
    }
}

@available(iOS 18, *)
private struct EasyCallHotspotControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: WidgetConnection.hotspotControlKind, provider: Provider()) { state in
            ControlWidgetToggle("EasyCall Hotspot", isOn: state == .on, action: SetEasyCallHotspotIntent()) { isOn in
                if state == .unknown {
                    Label("Unavailable", systemImage: "questionmark.circle")
                } else if isOn {
                    Label("On", systemImage: "personalhotspot")
                } else {
                    Label("Off", systemImage: "personalhotspot.slash")
                }
            }
            .tint(.green)
        }
        .displayName("EasyCall Hotspot")
        .description("Turn the paired Android hotspot on or off.")
    }

    enum State {
        case on, off, unknown
    }

    struct Provider: ControlValueProvider {
        var previewValue: State { .off }

        func currentValue() async throws -> State {
            switch WidgetConnection.snapshot?.hotspotEnabled {
            case true?: .on
            case false?: .off
            case nil: .unknown
            }
        }
    }
}
