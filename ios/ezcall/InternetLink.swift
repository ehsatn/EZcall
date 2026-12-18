import CryptoKit
import DeviceCheck
import Darwin
import Foundation
@preconcurrency import WebRTC

/// Only previously paired devices can authenticate a description or open the wire session.
@MainActor
final class InternetLink: NSObject, @preconcurrency RTCPeerConnectionDelegate, @preconcurrency RTCDataChannelDelegate {
    private static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        let factory = RTCPeerConnectionFactory()
        let options = RTCPeerConnectionFactoryOptions()
        options.ignoreVPNNetworkAdapter = false
        options.disableNetworkMonitor = false
        factory.setOptions(options)
        return factory
    }()
    private var socket: URLSessionWebSocketTask?
    private var session: URLSession?
    private var peer: RTCPeerConnection?
    private var control: RTCDataChannel?
    private var audio: RTCDataChannel?
    private var deadline: Task<Void, Never>?
    private var signal: Task<Void, Never>?
    private var ping: Task<Void, Never>?
    private var loss: Task<Void, Never>?
    private var stopped = false
    private(set) var ready = false
    private(set) var matched = false
    private(set) var answeredEarly = false
    private(set) var exchanged = false
    private(set) var relayOffered = false
    var requestRelay = false
    var collectAllCandidates = false
    private var probe: Task<Void, Never>?

    func checkSignaling() {
        guard !stopped, !matched, let socket, socket.state == .running, probe == nil else { return }
        probe = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(8)) } catch { return }
            if self?.matched == false { self?.fail() }
        }
        socket.sendPing { [weak self] error in
            Task { @MainActor in
                guard let self, !self.stopped, !self.matched else { return }
                self.probe?.cancel()
                self.probe = nil
                if error != nil { self.fail() }
            }
        }
    }
    var opened: (() -> Void)?
    var packet: ((Data) -> Void)?
    var media: ((Data) -> Void)?
    var ended: (() -> Void)?

    private func mac(_ key: Data, _ label: String) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data(label.utf8), using: SymmetricKey(data: key)))
    }

    private struct Relay: Decodable {
        let ip: String
        let credential: String
    }

    private struct Welcome: Decodable {
        let id: String
        let key: String
        let username: String?
        let credential: String?
        let provider: String?
        let relays: [Relay]?
    }

    // Never transmit a pairing identifier to an unverified domain.
    private static let hosts = [
        ["signal.nian.trade"],
        ["connect.nian.trade", "ezcall-connect.ehsatnb.workers.dev"],
        ["connect-backup.nian.trade", "ezcall-connect-backup.e1gszq85ysqhuo635nweegodhk-wo.workers.dev"]
    ]
    static var hubCount: Int { hosts.count }
    private static var aliases = Array(repeating: 0, count: hubCount)
    private static var observations: [Int: (Date, TimeInterval)] = [:]
    private static var measured: (date: Date, index: Int)?
    static var fastest: Int? {
        if let measured, Date().timeIntervalSince(measured.date) < 300, available(measured.index) { return measured.index }
        return observations.filter { available($0.key) && Date().timeIntervalSince($0.value.0) < 300 }
            .min { $0.value.1 < $1.value.1 }?.key
    }
    static var retrySeconds: Int {
        max(0, Int(ceil((pausedUntil.min() ?? .distantPast).timeIntervalSinceNow)))
    }
    static func probeServers() async -> [Int?] {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForResource = 5
        let checker = URLSession(configuration: config, delegate: SocketObserver(), delegateQueue: nil)
        defer { checker.invalidateAndCancel() }
        var times = [Int?](repeating: nil, count: hosts.count)
        await withTaskGroup(of: (Int, Int, Int?).self) { group in
            for (index, alternatives) in hosts.enumerated() {
                group.addTask {
                    for (alias, host) in alternatives.enumerated() {
                        let start = ProcessInfo.processInfo.systemUptime
                        do {
                            let (body, response) = try await checker.data(from: URL(string: "https://\(host)/health")!)
                            guard response.url?.host == host, (response as? HTTPURLResponse)?.statusCode == 200,
                                  body.count <= 1024, let data = try JSONSerialization.jsonObject(with: body) as? [String: Any],
                                  data["direct"] as? Bool == true else { continue }
                            return (index, alias, Int((ProcessInfo.processInfo.systemUptime - start) * 1000))
                        } catch { if Task.isCancelled { break } }
                    }
                    return (index, 0, nil)
                }
            }
            for await (index, alias, elapsed) in group where !Task.isCancelled {
                if elapsed != nil { aliases[index] = alias }
                times[index] = elapsed
            }
        }
        if let index = times.indices.filter({ times[$0] != nil && available($0) }).min(by: { (times[$0] ?? .max) < (times[$1] ?? .max) }) {
            measured = (Date(),index)
        }
        return times
    }
    private static var pausedUntil = Array(repeating: Date.distantPast, count: hubCount)
    private var matchLimit: Task<Void, Never>?

    static func available(_ index: Int) -> Bool { pausedUntil[index] <= Date() }

    private var authorizing: Task<Void, Never>?
    private static let keyName = "ezcall.internet.attest.v2"

    private func proofRequest(_ host: String, _ path: String, _ body: [String: String]) async throws -> [String: Any] {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForResource = path == "challenge" ? 4 : 14
        let client = URLSession(configuration: config, delegate: SocketObserver(), delegateQueue: nil)
        defer { client.invalidateAndCancel() }
        var request = URLRequest(url: URL(string: "https://\(host)/v2/\(path)")!)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await client.data(for: request)
        if let status = (response as? HTTPURLResponse)?.statusCode, status >= 500 {
            throw URLError(.badServerResponse)
        }
        guard (response as? HTTPURLResponse)?.statusCode == 200, data.count <= 2048,
              let result = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw WireError.malformed }
        return result
    }

    private static var signing = false
    private static var enrollAfter = Date.distantPast

    static func verifyInstallation() async -> Bool {
        let room = SHA256.hash(data: Data(UUID().uuidString.utf8)).map { String(format:"%02x",$0) }.joined()
        return (try? await InternetLink().authorize("EZ r " + room)) != nil
    }

    private func authorize(_ auth: String) async throws -> String {
        while Self.signing { try await Task.sleep(for: .milliseconds(150)) }
        try Task.checkCancellation()
        Self.signing = true
        defer { Self.signing = false }
        let service = DCAppAttestService.shared
        guard service.isSupported else { throw WireError.malformed }
        let defaults = UserDefaults.standard
        var id = defaults.string(forKey: Self.keyName) ?? ""
        var issuer = "signal.nian.trade"
        var challenge: [String: Any] = [:]
        // Keep the proof on the selected route. Never replay a consumed nonce.
        for host in [issuer, "connect.nian.trade", "connect-backup.nian.trade"] {
            try Task.checkCancellation()
            do {
                challenge = try await proofRequest(host, "challenge", ["id":id])
                issuer = host
                break
            } catch let error as URLError where error.code != .cancelled {
                continue
            }
        }
        guard let known = challenge["known"] as? Bool else { throw WireError.malformed }
        if !known {
            if !id.isEmpty { challenge = try await proofRequest(issuer, "challenge", ["id":""]) }
            try Task.checkCancellation()
            guard Date() >= Self.enrollAfter else { throw WireError.malformed }
            Self.enrollAfter = Date().addingTimeInterval(60)
            id = try await service.generateKey()
        }
        try Task.checkCancellation()
        guard let nonce = challenge["nonce"] as? String else { throw WireError.malformed }
        let hash = Data(SHA256.hash(data: Data("ezcall/v2\n\(nonce)\n\(id)\n\(auth)".utf8)))
        var body = ["nonce":nonce, "platform":"ios", "auth":auth, "id":id]
        if !known {
            let proof = try await service.attestKey(id, clientDataHash: hash)
            body["attestation"] = proof.base64EncodedString()
        }
        do {
            let assertion = try await service.generateAssertion(id, clientDataHash: hash)
            body["signature"] = assertion.base64EncodedString()
        } catch {
            if (error as NSError).code == DCError.invalidKey.rawValue {
                defaults.removeObject(forKey: Self.keyName)
            }
            throw error
        }
        guard let ticket = try await proofRequest(issuer, "proof", body)["ticket"] as? String, ticket.hasPrefix("v2.") else { throw WireError.malformed }
        defaults.set(id, forKey: Self.keyName)
        return ticket
    }

    func start(keys: [Data], hub: Int, quickFallback: Bool) {
        authorizing = Task { [weak self] in
            guard let self, !self.stopped else { return }
            let auth = "EZ r " + keys.map { self.mac($0, "ezcall/v1/room").map { String(format:"%02x",$0) }.joined() }.joined(separator:" ")
            do {
                let ticket = try await self.authorize(auth)
                guard !self.stopped, !Task.isCancelled else { return }
                self.openSocket(keys: keys, hub: hub, quickFallback: quickFallback, ticket: ticket)
            } catch {
                if !self.stopped { self.fail() }
            }
        }
    }

    private func openSocket(keys: [Data], hub: Int, quickFallback: Bool, ticket: String) {
        let rooms = keys.map { mac($0, "ezcall/v1/room").map { String(format: "%02x", $0) }.joined() }
        let host = Self.hosts[hub][Self.aliases[hub]]
        var request = URLRequest(url: URL(string: "wss://\(host)/v1/link")!)
        request.setValue("EZ r " + rooms.joined(separator: " "), forHTTPHeaderField: "Authorization")
        request.setValue(ticket, forHTTPHeaderField: "X-EZ-Ticket")
        if hub == 0 { request.setValue("1", forHTTPHeaderField: "X-EZ-Turn") }
        if hub == 0 && requestRelay {
            request.setValue("retry", forHTTPHeaderField: "X-EZ-Relay")
        }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForResource = 86400
        let observer = SocketObserver()
        let start = ProcessInfo.processInfo.systemUptime
        observer.onOpen = { [weak self] in
            guard let self, !self.stopped else { return }
            self.signalingOpen = true
            Self.observations[hub] = (Date(), ProcessInfo.processInfo.systemUptime - start)
        }
        let session = URLSession(configuration: config, delegate: observer, delegateQueue: nil)
        self.session = session
        let task = session.webSocketTask(with: request)
        socket = task
        task.resume()
        matchLimit = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(quickFallback ? 5 : 60)) } catch { return }
            guard let self, !self.stopped, !self.matched else { return }
            if !self.signalingOpen && Self.hosts[hub][Self.aliases[hub]] == host {
                Self.aliases[hub] = (Self.aliases[hub] + 1) % Self.hosts[hub].count
            }
            self.fail()
        }
        ping = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(45)) } catch { return }
                guard self?.socket != nil else { return }
                self?.checkSignaling()
            }
        }
        signal = Task { [weak self] in
            do {
                guard case .string(let first) = try await task.receive(),
                      first.utf8.count < 4096 else { throw WireError.malformed }
                let hello = try JSONDecoder().decode(Welcome.self, from: Data(first.utf8))
                guard let index = rooms.firstIndex(of: hello.key), UUID(uuidString: hello.id) != nil,
                      let self, !self.stopped else { throw WireError.malformed }
                self.matched = true
                self.relayOffered = hello.username != nil && hello.credential != nil
                self.matchLimit?.cancel()
                self.probe?.cancel()
                self.deadline = Task { [weak self] in
                    do { try await Task.sleep(for: .seconds(35)) } catch { return }
                    self?.fail()
                }
                guard case .string(let encoded) = try await task.receive(), encoded.utf8.count <= 48000,
                      let sealed = Data(base64Encoded: encoded), !self.stopped else { throw WireError.malformed }
                let label = "ezcall/v1/sdp/" + hello.id + "/"
                let plain = try AES.GCM.open(AES.GCM.SealedBox(combined: sealed),
                    using: SymmetricKey(data: self.mac(keys[index],label + "s")))
                guard let offer = String(data: plain, encoding: .utf8) else { throw WireError.malformed }
                let answer = try await self.answer(offer, hello: hello, hub: hub)
                let box = try AES.GCM.seal(Data(answer.utf8),using: SymmetricKey(data: self.mac(keys[index],label + "r")))
                guard let bytes = box.combined else { throw WireError.malformed }
                try await task.send(.string(bytes.base64EncodedString()))
                self.exchanged = true
                if !self.relayOffered && !self.ready {
                    self.deadline?.cancel()
                    self.deadline = Task { [weak self] in
                        do { try await Task.sleep(for: .seconds(10)) } catch { return }
                        if self?.ready == false { self?.fail() }
                    }
                }
                self.ping?.cancel()
                self.socket = nil
                self.session?.finishTasksAndInvalidate()
                self.session = nil
            } catch {
                guard let self, !self.stopped else { return }
                if let response = task.response as? HTTPURLResponse, response.statusCode == 429 {
                    let seconds = Double(response.value(forHTTPHeaderField: "Retry-After") ?? "") ?? 60
                    Self.pausedUntil[hub] = Date().addingTimeInterval(min(86400, max(1, seconds)))
                } else if !self.matched && Self.hosts[hub][Self.aliases[hub]] == host {
                    Self.aliases[hub] = (Self.aliases[hub] + 1) % Self.hosts[hub].count
                }
                self.fail()
            }
        }
    }

    private(set) var signalingOpen = false

    private final class SocketObserver: NSObject, URLSessionWebSocketDelegate, @unchecked Sendable {
        var onOpen: (@MainActor @Sendable () -> Void)?
        nonisolated func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask,
                                    didOpenWithProtocol protocolName: String?) {
            Task { @MainActor in onOpen?() }
        }
        nonisolated func urlSession(_ session: URLSession, task: URLSessionTask,
                                    willPerformHTTPRedirection response: HTTPURLResponse,
                                    newRequest request: URLRequest,
                                    completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private func answer(_ offer: String, hello: Welcome, hub: Int) async throws -> String {
        let config = RTCConfiguration()
        config.sdpSemantics = .unifiedPlan
        config.candidateNetworkPolicy = .all
        var servers = [RTCIceServer(urlStrings: ["stun:turn.nian.trade:3478", "stun:stun.cloudflare.com:3478"])]
        let independent = hub == 0 && hello.provider != "cloudflare"
        if let username = hello.username, let password = hello.credential {
            config.iceBackupCandidatePairPingInterval = 5000
            let host = independent ? "turn.nian.trade" : "turn.cloudflare.com"
            let fallback = independent ? "turn:\(host):3478?transport=tcp" : "turns:\(host):443?transport=tcp"
            servers.append(RTCIceServer(urlStrings: ["turn:\(host):3478?transport=udp",
                "turns:\(host):5349?transport=tcp", fallback],
                username: username, credential: password))
            if independent {
                for relay in (hello.relays ?? []).prefix(3) {
                    var address = in_addr()
                    guard !relay.ip.utf8.contains(0), inet_pton(AF_INET, relay.ip, &address) == 1,
                          Data(base64Encoded: relay.credential)?.count == 20 else { continue }
                    servers.append(RTCIceServer(urlStrings: ["turn:\(relay.ip):3478?transport=udp",
                        "turn:\(relay.ip):3478?transport=tcp"], username: username, credential: relay.credential))
                }
            }
        }
        config.iceServers = servers
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let pc = Self.factory.peerConnection(with: config, constraints: constraints, delegate: self) else {
            throw WireError.malformed
        }
        peer = pc
        func channel(_ voice: Bool) throws -> RTCDataChannel {
            let options = RTCDataChannelConfiguration()
            options.isNegotiated = true
            options.channelId = voice ? 2 : 0
            if voice { options.isOrdered = false; options.maxRetransmits = 0 }
            guard let c = pc.dataChannel(forLabel: voice ? "voice" : "control", configuration: options) else {
                throw WireError.malformed
            }
            c.delegate = self
            return c
        }
        control = try channel(false)
        audio = try channel(true)
        try await pc.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: offer))
        let answer = try await pc.answer(for: constraints)
        try await pc.setLocalDescription(answer)
        // The Worker forwards just one answer. Keep the full window when a relay
        // is configured, after a failed fast attempt, or without a matching UDP family.
        let fast = !collectAllCandidates && hello.username == nil
        let families = fast ? Self.mappedFamilies(offer) : []
        var usableSince: Int?
        for tick in 0..<170 {
            guard !stopped else { throw WireError.malformed }
            if pc.iceGatheringState == .complete { break }
            if !families.isEmpty, let sdp = pc.localDescription?.sdp,
               !families.isDisjoint(with: Self.mappedFamilies(sdp)) {
                if let first = usableSince, tick - first >= 3 {
                    answeredEarly = true
                    return sdp
                }
                usableSince = usableSince ?? tick
            } else {
                usableSince = nil
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        guard !stopped, let local = pc.localDescription else { throw WireError.malformed }
        return local.sdp
    }

    private static func mappedFamilies(_ sdp: String) -> Set<Int> {
        var result = Set<Int>()
        for line in sdp.split(whereSeparator: { $0.isNewline }) where line.hasPrefix("a=candidate:") {
            let fields = line.split(separator: " ")
            guard fields.count >= 8, fields[1] == "1", fields[2].lowercased() == "udp",
                  fields[6] == "typ", fields[7] == "srflx" else { continue }
            result.insert(fields[4].contains(":") ? 6 : 4)
        }
        return result
    }

    @discardableResult func send(_ bytes: Data, voice: Bool = false) -> Bool {
        guard ready, let c = voice ? audio : control, c.readyState == .open,
              !voice || c.bufferedAmount <= 4096 else { return false }
        return c.sendData(RTCDataBuffer(data: bytes, isBinary: true))
    }

    // Read only the selected ICE pair. A VPN interface alone cannot establish
    // whether a split tunnel actually carries this connection.
    struct PathInfo: Equatable, Sendable {
        let relayed: Bool?
        let vpn: Bool
        let rtt: Int?
    }
    private(set) var pathInfo: PathInfo?
    private var readingPath = false
    func refreshPath() {
        guard ready, !stopped, !readingPath, let peer else { return }
        readingPath = true
        peer.statistics { [weak self] report in
            let rows = report.statistics
            let selected = rows.values.compactMap { $0.values["selectedCandidatePairId"] as? String }.first
            let nominated = rows.values.filter {
                $0.type == "candidate-pair" && $0.values["state"] as? String == "succeeded" &&
                    ($0.values["nominated"] as? NSNumber)?.boolValue == true
            }
            let pair = selected.flatMap { rows[$0] } ?? (nominated.count == 1 ? nominated.first : nil)
            let local = (pair?.values["localCandidateId"] as? String).flatMap { rows[$0] }
            let remote = (pair?.values["remoteCandidateId"] as? String).flatMap { rows[$0] }
            let types = [local, remote].compactMap { $0?.values["candidateType"] as? String }
            let direct = types.count == 2 && types.allSatisfy { ["host", "srflx", "prflx"].contains($0) }
            let vpn = (local?.values["vpn"] as? NSNumber)?.boolValue == true ||
                local?.values["networkType"] as? String == "vpn"
            let seconds = (pair?.values["currentRoundTripTime"] as? NSNumber)?.doubleValue
            let rtt = seconds.flatMap { $0.isFinite && $0 >= 0 && $0 < 3600 ? Int(($0 * 1000).rounded()) : nil }
            let info = PathInfo(relayed: types.contains("relay") ? true : (direct ? false : nil), vpn: vpn, rtt: rtt)
            Task { @MainActor in
                guard let self, !self.stopped else { return }
                self.readingPath = false
                self.pathInfo = info
            }
        }
    }

    func close() {
        guard !stopped else { return }
        stopped = true
        authorizing?.cancel()
        ready = false
        deadline?.cancel()
        matchLimit?.cancel()
        loss?.cancel()
        probe?.cancel()
        signal?.cancel()
        ping?.cancel()
        socket?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
        control?.delegate = nil
        audio?.delegate = nil
        peer?.delegate = nil
        peer?.close()
        peer = nil
        control = nil
        audio = nil
    }

    private func fail() {
        guard !stopped else { return }
        close()
        ended?()
    }

    nonisolated func dataChannelDidChangeState(_ channel: RTCDataChannel) {
        let id = channel.channelId, state = channel.readyState
        Task { @MainActor [weak self] in
            guard let self, !self.stopped else { return }
            if state == .open && id == 0 && !self.ready {
                self.ready = true
                self.deadline?.cancel()
                self.opened?()
            } else if state == .closed || state == .closing { self.fail() }
        }
    }

    nonisolated func dataChannel(_ channel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        let id = channel.channelId, data = buffer.data
        guard buffer.isBinary, data.count <= (id == 0 ? 65536 : 1100) else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, !self.stopped else { return }
            if id == 0 { self.packet?(data) } else { self.media?(data) }
        }
    }
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange state: RTCIceConnectionState) {
        Task { @MainActor [weak self] in
            guard let self, !self.stopped else { return }
            self.loss?.cancel()
            if state == .failed || state == .closed { self.fail() }
            if state == .disconnected {
                self.loss = Task { [weak self] in
                    do { try await Task.sleep(for: .seconds(6)) } catch { return }
                    self?.fail()
                }
            }
        }
    }
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didChange state: RTCSignalingState) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didChange state: RTCIceGatheringState) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnectionShouldNegotiate(_ pc: RTCPeerConnection) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    nonisolated func peerConnection(_ pc: RTCPeerConnection, didOpen channel: RTCDataChannel) { channel.close() }
}
