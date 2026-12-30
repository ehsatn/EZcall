import Foundation
import Network
import SwiftUI

/// Direct SCR01 control and sealed call audio. Never resolve a hostname or fall back to cellular.
@MainActor
final class ModemLink {
    private let connection: NWConnection
    let host: String
    private var closed = false
    private var queued = 0
    var opened: (() -> Void)?
    var packet: ((Data, Bool) throws -> Void)?
    var ended: (() -> Void)?

    init?(host: String) {
        guard RelayWire.privateIPv4(host), let address = IPv4Address(host) else { return nil }
        self.host = host
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 15
        tcp.keepaliveInterval = 5
        tcp.keepaliveCount = 3
        let parameters = NWParameters(tls: nil, tcp: tcp)
        parameters.requiredInterfaceType = .wifi
        connection = NWConnection(host: .ipv4(address), port: 49327, using: parameters)
    }

    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                switch state {
                case .ready:
                    guard let opened = self.opened else { return }
                    self.opened = nil
                    opened()
                    self.receive(count: 5)
                case .waiting where self.opened == nil: self.fail()
                case .failed, .cancelled: self.fail()
                default: break
                }
            }
        }
        connection.start(queue: .main)
    }

    private func receive(count: Int, voice: Bool? = nil) {
        guard !closed else { return }
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { [weak self] data, _, done, error in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                guard let data, data.count == count, error == nil else { self.fail(); return }
                do {
                    if let voice {
                        try self.packet?(data, voice)
                        if done { self.fail() } else { self.receive(count: 5) }
                    } else {
                        let header = try RelayWire.modemHeader(data)
                        self.receive(count: header.count, voice: header.voice)
                    }
                } catch { self.fail() }
            }
        }
    }

    @discardableResult
    func send(_ bytes: Data, voice: Bool = false) -> Bool {
        guard !closed, !voice || (bytes.count <= 1100 && queued <= 4096),
              let framed = try? RelayWire.frame(bytes), queued + framed.count < 262144 else { return false }
        let data = Data([voice ? 1 : 0]) + framed
        queued += data.count
        connection.send(content: data, completion: .contentProcessed { [weak self] error in
            MainActor.assumeIsolated {
                guard let self, !self.closed else { return }
                self.queued -= data.count
                if error != nil { self.fail() }
            }
        })
        return true
    }

    private func fail() {
        guard !closed else { return }
        close()
        ended?()
    }

    func close() {
        closed = true
        connection.stateUpdateHandler = nil
        connection.cancel()
    }
}

/// A modem owns its hotspot and its guest VPN. Controlling the receiver's personal VPN
/// or toggling the hotspot here would break the path used by this screen.
@MainActor
struct ModemDashboard: View {
    @ObservedObject var relay: RelayController
    @State private var changingData = false
    @State private var confirmDataOff = false
    @State private var changeError = false

    private var status: RelayController.SenderStatus? {
        relay.status == .connected ? relay.senderStatus : nil
    }

    var body: some View {
        List {
            Section {
                HStack(spacing: 14) {
                    Image(systemName: "wifi.router.fill")
                        .font(.largeTitle).foregroundStyle(Color.accentColor)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(verbatim: "Samsung SCR01").font(.headline)
                        Text(LocalizedStringKey(relay.deviceStatusTitle))
                            .font(.subheadline)
                            .foregroundStyle(relay.status == .connected ? Color.green : Color.secondary)
                    }
                    Spacer()
                    if relay.status.inProgress { ProgressView() }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("modem.status")
                if let battery = status?.batteryPercent {
                    LabeledContent("Modem battery", value: battery.formatted() + "%")
                }
                if relay.connectionPaused {
                    Button("Reconnect modem") { relay.setConnectionPaused(false) }
                } else if relay.status != .connected {
                    Button("Reconnect modem") { relay.reconnectAndroid() }
                        .disabled(!relay.status.inProgress)
                } else {
                    Button(action: relay.testConnection) {
                        if relay.testing { ProgressView() }
                        else { Label("Test Connection", systemImage: "checkmark.circle") }
                    }
                    .disabled(relay.testing)
                }
            } footer: {
                if relay.status == .connected {
                    if let result = relay.connectionTestAttempts.last {
                        Text(result.summary(number: relay.connectionTestAttempts.count))
                    }
                } else if !relay.connectionPaused {
                    Text("Join the modem Wi-Fi and allow Local Network access in Settings.")
                }
            }

            if let status {
                cellular(status)
                Section {
                    Label("Hotspot VPN", systemImage: "lock.shield")
                    Text("Manage guest VPN sharing in EZcall on the modem. Other devices on its Wi-Fi use the same connection.")
                        .font(.subheadline).foregroundStyle(.secondary)
                }
                if let address = relay.modemAdminURL {
                    Section {
                        Link(destination: address) {
                            Label("Open modem settings", systemImage: "safari")
                        }
                    } footer: {
                        Text("Check data usage and network settings in the modem’s web interface. The modem may ask you to sign in.")
                    }
                }
            }
        }
        .navigationTitle("Modem")
        .confirmationDialog("Turn off modem mobile data?", isPresented: $confirmDataOff, titleVisibility: .visible) {
            Button("Turn Off", role: .destructive) { changeData(false) }
        } message: {
            Text("Devices on the hotspot may lose internet access.")
        }
        .alert("Couldn’t change mobile data. Check the modem.", isPresented: $changeError) {
            Button("OK", role: .cancel) {}
        }
    }

    @ViewBuilder private func cellular(_ status: RelayController.SenderStatus) -> some View {
        let lines = status.radioLines ?? []
        let names = status.phone_tools.flatMap { $0.radio_allowed ? $0.lines?.map(\.label) : nil }
        let labels = names?.isEmpty == false ? names ?? [] : status.sim_routes?.lines.map(\.label) ?? []
        if !lines.isEmpty || !labels.isEmpty || status.mobileDataEnabled != nil {
            Section("SIM and signal") {
                ForEach(0..<max(lines.count, labels.count), id: \.self) { index in
                    let line = lines.indices.contains(index) ? lines[index] : nil
                    let name = labels.indices.contains(index) ? labels[index] : ""
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(name.isEmpty ? "SIM" : name).font(.headline)
                            Spacer()
                            if let network = line?.network { Text(verbatim: network) }
                        }
                        if let level = line?.level {
                            LabeledContent("Signal strength", value: "\(level) / 4")
                            ProgressView(value: Double(level), total: 4).accessibilityHidden(true)
                        }
                        if line?.isDataLine == true {
                            Text("Data SIM").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityElement(children: .combine)
                }
                if let enabled = status.mobileDataEnabled {
                    Toggle("Modem mobile data", isOn: Binding(get: { enabled }, set: { value in
                        if value { changeData(true) } else { confirmDataOff = true }
                    }))
                    .disabled(changingData || relay.networkPending || relay.phoneToolPending)
                }
            }
        }
    }

    private func changeData(_ enabled: Bool) {
        guard !changingData else { return }
        changingData = true
        Task { @MainActor in
            defer { changingData = false }
            do { try await relay.setPhoneToolFromControl(.mobileNetwork, enabled: enabled) }
            catch { changeError = true }
        }
    }
}