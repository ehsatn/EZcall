import SwiftUI

struct RelayStatusBadge: View {
    let state: RelayLiveState

    var body: some View {
        HStack(spacing: 8) {
            connectionIcon
            if state.showsHotspot || state.batteryPercent != nil {
                Divider().frame(height: 14).accessibilityHidden(true)
            }
            hotspotIcon
            compactBattery
        }
        .font(.caption.weight(.semibold))
        .lineLimit(1)
        .padding(.leading, 8)
        .padding(.trailing, 12)
        .padding(.vertical, 3)
        .background(.regularMaterial, in: Capsule())
        .overlay { Capsule().strokeBorder(Color.primary.opacity(0.12), lineWidth: 1) }
        .accessibilityElement(children: .combine)
    }

    var connectionIcon: some View {
        Image(systemName: state.isConnected
            ? "antenna.radiowaves.left.and.right"
            : "antenna.radiowaves.left.and.right.slash")
            .font(.system(size: 17, weight: .semibold))
            .frame(width: 26, height: 26)
            .foregroundStyle(state.isConnected ? Color.blue : Color.secondary)
            .accessibilityLabel(connection)
    }

    var connection: Text {
        state.isConnected ? Text("Connected") : Text("Disconnected")
    }

    @ViewBuilder
    var hotspotIcon: some View {
        if state.showsHotspot {
            Image(systemName: "personalhotspot")
                .font(.caption.weight(.semibold))
                .foregroundStyle(Color(uiColor: .systemGreen))
                .accessibilityLabel(Text("Hotspot On"))
        }
    }

    @ViewBuilder
    var compactBattery: some View {
        if let value = state.batteryPercent {
            Image(systemName: "battery.0percent")
                .resizable()
                .scaledToFit()
                .frame(width: 26, height: 14)
                .foregroundStyle(.secondary)
                .overlay {
                    Text(value, format: .number.grouping(.never))
                        .font(.system(size: 9, weight: .bold, design: .rounded).monospacedDigit())
                        .foregroundStyle(.primary)
                        .offset(x: -1)
                }
                .environment(\.layoutDirection, .leftToRight)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text("Android Battery"))
                .accessibilityValue(Text(Double(value) / 100, format: .percent.precision(.fractionLength(0))))
        }
    }
}

struct RelaySignalIndicator: View {
    let state: RelayLiveState
    var limit = 2

    @ViewBuilder
    var body: some View {
        let levels = Array(state.signalLevels.prefix(limit))
        if !state.isConnected {
            RelayStatusBadge(state: state).connectionIcon
        } else if levels.isEmpty {
            Image(systemName: "waveform")
                .font(.footnote.weight(.semibold))
                .accessibilityLabel(RelayStatusBadge(state: state).connection)
        } else {
            VStack(alignment: .leading, spacing: 2) {
                ForEach(levels.indices, id: \.self) { index in
                    if let level = levels[index] {
                        RelaySignalBars(level: level)
                    } else {
                        Image(systemName: "questionmark")
                            .font(.system(size: 9, weight: .semibold))
                            .frame(width: 14.5, height: 10)
                    }
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text("Android Cellular Signal"))
            .accessibilityValue(Text(verbatim: levels.map { level in
                level.map { "\($0)/4" } ?? String(localized: "Unavailable")
            }.joined(separator: ", ")))
        }
    }
}

private struct RelaySignalBars: View {
    let level: Int

    var body: some View {
        HStack(alignment: .bottom, spacing: 1.5) {
            ForEach(0..<4) { bar in
                Capsule()
                    .fill(Color.primary.opacity(bar < level ? 1 : 0.28))
                    .frame(width: 2.5, height: CGFloat(4 + 2 * bar))
            }
        }
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityElement(children: .ignore)
    }
}
