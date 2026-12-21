import Combine
import Foundation
import SwiftUI

@MainActor
struct RecordingsView: View {
    private struct RecordingRow: Identifiable {
        let meta: RecordingMeta
        let downloaded: Bool
        var id: String { meta.id }
    }

    private struct DayGroup: Identifiable {
        let id: String
        let title: String
        let rows: [RecordingRow]
    }

    @ObservedObject var relay: RelayController
    @StateObject private var player = RecordingPlaybackController()
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var localRecordings: [RecordingMeta] = []
    @State private var localError: String?
    @State private var localLoadID = 0
    @State private var pendingDelete: RecordingMeta?

    private let store = RecordingStore.shared

    private var callActive: Bool {
        relay.callAudioActive || relay.phoneCall != nil || relay.activeCall != nil
    }

    private var rows: [RecordingRow] {
        let localIDs = Set(localRecordings.map(\.id))
        var result = localRecordings.map { RecordingRow(meta: $0, downloaded: true) }
        var seen = localIDs
        for meta in relay.recordings where seen.insert(meta.id).inserted {
            result.append(RecordingRow(meta: meta, downloaded: false))
        }
        return result.sorted { left, right in
            left.meta.startedAt == right.meta.startedAt
                ? left.id < right.id : left.meta.startedAt > right.meta.startedAt
        }
    }

    private var groups: [DayGroup] {
        let calendar = Calendar.current
        var order: [String] = []
        var byDay: [String: [RecordingRow]] = [:]
        for row in rows {
            let day = calendar.startOfDay(for: row.meta.timestamp)
            let key = "\(day.timeIntervalSince1970)"
            if byDay[key] == nil {
                order.append(key)
                byDay[key] = []
            }
            byDay[key]?.append(row)
        }
        return order.map { key in
            let items = byDay[key] ?? []
            return DayGroup(id: key, title: items.first.map { RelayDates.day($0.meta.timestamp) } ?? "",
                            rows: items)
        }
    }

    var body: some View {
        let groups = self.groups
        let rows = self.rows
        List {
            Section {
                if relay.recordingsLoading {
                    HStack(spacing: 10) {
                        ProgressView().controlSize(.small)
                        Text("Loading recordings…").foregroundStyle(.secondary)
                    }
                }
                if relay.status != .connected {
                    Text("Connect to the Sending phone to load its recordings.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                } else if !relay.recordingSupported {
                    Text("Update ezcall on the Sending phone to see its call recordings.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                if let error = relay.recordingsError {
                    Text(error)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                }
                if let error = localError {
                    Text(error)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                }
                if let error = relay.recordingDownloadError,
                   let failedID = relay.recordingDownloadErrorID,
                   !rows.contains(where: { $0.id == failedID }) {
                    Text(error)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                }
                if let error = player.playbackError {
                    Text(error)
                        .font(.subheadline)
                        .foregroundStyle(.red)
                }
            } footer: {
                Text("Recordings from the linked Sender. Download them over the same Wi-Fi to keep an encrypted copy on this phone.")
            }

            if groups.isEmpty {
                if !relay.recordingsLoading {
                    Section {
                        Text("No call recordings yet. Record a relayed call from the Sending phone, then refresh here.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                }
            } else {
                ForEach(groups) { group in
                    Section {
                        ForEach(group.rows) { row in
                            recordingRow(row)
                        }
                    } header: {
                        Text(group.title)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("Call Recordings")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button {
                    reloadLocal()
                    relay.refreshRecordings()
                } label: {
                    if relay.recordingsLoading {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: "arrow.clockwise")
                    }
                }
                .disabled(relay.recordingsLoading || relay.status != .connected || !relay.recordingSupported)
                .accessibilityLabel(Text("Refresh"))
            }
        }
        .onAppear {
            player.updateCallState(active: callActive)
            reloadLocal()
            if relay.status == .connected && relay.recordingSupported {
                relay.refreshRecordings()
            }
        }
        .onChange(of: callActive) { active in
            player.updateCallState(active: active)
        }
        .onChange(of: relay.status) { status in
            if status == .connected {
                reloadLocal()
                if relay.recordingSupported { relay.refreshRecordings() }
            }
        }
        .onChange(of: relay.recordingSupported) { supported in
            if supported && relay.status == .connected {
                relay.refreshRecordings()
            }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                reloadLocal()
                if relay.status == .connected && relay.recordingSupported {
                    relay.refreshRecordings()
                }
            } else {
                player.stop()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: RecordingStore.changedNotification)) { _ in
            reloadLocal()
            if let playing = player.playingID,
               !localRecordings.contains(where: { $0.id == playing }) {
                player.stop()
            }
        }
        .onDisappear {
            player.stop()
        }
        .confirmationDialog(
            "Delete downloaded copy?",
            isPresented: Binding(
                get: { pendingDelete != nil },
                set: { if !$0 { pendingDelete = nil } }
            ),
            titleVisibility: .visible,
            presenting: pendingDelete
        ) { meta in
            Button("Delete copy", role: .destructive) { delete(meta) }
            Button("Cancel", role: .cancel) { pendingDelete = nil }
        } message: { _ in
            Text("This removes the encrypted copy from this phone. The recording stays on the Sending phone.")
        }
    }

    private func recordingRow(_ row: RecordingRow) -> some View {
        let meta = row.meta
        let downloading = relay.recordingDownloadID == meta.id
        let playing = player.playingID == meta.id
        let title = displayTitle(meta)
        return VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 12) {
                Avatar(name: title, size: 40, photo: meta.number.isEmpty ? nil : relay.photo(for: meta.number))
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .font(.body.weight(.semibold))
                        .lineLimit(1)
                    Text(details(meta, title: title))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                    status(row, downloading: downloading)
                }
                Spacer(minLength: 8)
                HStack(spacing: 4) {
                    if row.downloaded {
                        Button {
                            player.toggle(meta.id)
                        } label: {
                            Image(systemName: playing ? "stop.fill" : "play.fill")
                                .frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .disabled(!playing && callActive)
                        .accessibilityLabel(Text(verbatim: playing ? ezText("Stop") : ezText("Play")))
                        Button(role: .destructive) {
                            pendingDelete = meta
                        } label: {
                            Image(systemName: "trash")
                                .frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(Text("Delete copy"))
                    } else if downloading {
                        ProgressView()
                            .frame(minWidth: 44, minHeight: 44)
                    } else {
                        Button {
                            relay.downloadRecording(meta)
                        } label: {
                            Image(systemName: "arrow.down.circle")
                                .frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .disabled(relay.status != .connected || !relay.recordingSupported ||
                                  relay.recordingDownloadID != nil)
                        .accessibilityLabel(Text("Download"))
                    }
                }
            }
        }
        .padding(.vertical, 4)
        .modifier(HistoryDeleteSwipe(action: row.downloaded ? { pendingDelete = meta } : nil))
    }

    @ViewBuilder
    private func status(_ row: RecordingRow, downloading: Bool) -> some View {
        let meta = row.meta
        if downloading {
            VStack(alignment: .leading, spacing: 4) {
                Text("Downloading over Wi-Fi…")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if let progress = relay.recordingDownloadProgress {
                    let clamped = max(0, min(1, progress))
                    ProgressView(value: clamped)
                        .progressViewStyle(.linear)
                        .frame(maxWidth: 220)
                        .animation(reduceMotion ? nil : Animation.linear(duration: 0.15), value: clamped)
                        .accessibilityLabel(Text("Downloading over Wi-Fi…"))
                        .accessibilityValue(Text(verbatim: "\(Int((clamped * 100).rounded()))%"))
                } else {
                    ProgressView().controlSize(.small)
                }
            }
        } else if row.downloaded {
            Text("Downloaded")
                .font(.footnote)
                .foregroundStyle(Color.accentColor)
        } else {
            Text("On Sending phone — download over the same Wi-Fi")
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        if relay.recordingDownloadErrorID == meta.id, let error = relay.recordingDownloadError {
            Text(error)
                .font(.footnote)
                .foregroundStyle(.red)
        }
    }

    private func displayTitle(_ meta: RecordingMeta) -> String {
        if let name = meta.name?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty {
            return name
        }
        if !meta.number.isEmpty {
            return relay.contactName(for: meta.number) ?? meta.number
        }
        return ezText("Unknown caller")
    }

    private func details(_ meta: RecordingMeta, title: String) -> String {
        var parts: [String] = []
        if !meta.number.isEmpty && meta.number != title {
            parts.append(meta.number)
        }
        switch meta.direction {
        case "in": parts.append(ezText("Incoming"))
        case "out": parts.append(ezText("Outgoing"))
        default: break
        }
        parts.append(RelayDates.time(meta.timestamp))
        parts.append(duration(meta.durationMs))
        parts.append(ByteCountFormatter.string(fromByteCount: meta.bytes, countStyle: .file))
        if let sim = meta.sim {
            parts.append(ezText("SIM %d", sim))
        }
        return parts.joined(separator: " · ")
    }

    private func duration(_ milliseconds: Int64) -> String {
        let total = max(0, Int(milliseconds / 1_000))
        let hours = total / 3_600
        let minutes = (total % 3_600) / 60
        let seconds = total % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, seconds)
        }
        return String(format: "%d:%02d", minutes, seconds)
    }

    private func reloadLocal() {
        localLoadID += 1
        let loadID = localLoadID
        let store = self.store
        Task { @MainActor in
            let result = await store.list()
            guard loadID == self.localLoadID else { return }
            self.localRecordings = result.entries
            switch result.issue {
            case .corruptIndex:
                self.localError = ezText("The local recording list was damaged and has been set aside. Download a recording again to rebuild it.")
            case .keyUnavailable:
                self.localError = ezText("Could not unlock saved recordings.")
            case .storageUnavailable:
                self.localError = ezText("Could not read saved recordings.")
            case nil:
                self.localError = nil
            }
            if let playing = self.player.playingID,
               !self.localRecordings.contains(where: { $0.id == playing }) {
                self.player.stop()
            }
        }
    }

    private func delete(_ meta: RecordingMeta) {
        if player.playingID == meta.id {
            player.stop()
        }
        pendingDelete = nil
        let id = meta.id
        let store = self.store
        Task { @MainActor in
            _ = await store.delete(id)
            self.reloadLocal()
        }
    }
}
