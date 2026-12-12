import Foundation
import Network
import OSLog

@MainActor
final class LanAudio {
    private final class Peer {
        let host: NWEndpoint.Host
        var connection: NWConnection?
        var ready = false
        var receiving = false
        var retryAt: UInt64 = 0
        var inFlight = 0

        init(_ host: NWEndpoint.Host) { self.host = host }
    }

    private let port: NWEndpoint.Port
    private let peers: [Peer]
    var onAudio: ((Data) -> Void)?
    var onPathUnavailable: (() -> Void)?
    private let onFallback: (Data, ContinuousClock.Instant) -> Void
    private var proof: LanAudioProof
    private var active: Peer?
    private var confirmedProbe: UInt64 = 0
    private var firstProbe: UInt64 = 0
    private var lastProbe: UInt64 = 0
    private var echo: UInt64 = 0
    private var targetOffset = 0
    private var timer: Task<Void, Never>?
    private let logger = Logger(subsystem: "app.xcall.relay", category: "LAN audio")

    init?(hosts: [String], port: Int, key: Data, onAudio: ((Data) -> Void)? = nil,
          onFallback: @escaping (Data, ContinuousClock.Instant) -> Void = { _, _ in }) {
        guard (1...4).contains(hosts.count), (1024...65535).contains(port),
              let socketPort = NWEndpoint.Port(rawValue: UInt16(port)),
              let proof = try? LanAudioProof(key: key) else { return nil }
        var seen = Set<String>()
        let peers = hosts.compactMap { host -> Peer? in
            guard Self.isLocalAddress(host), seen.insert(host).inserted else { return nil }
            return Peer(NWEndpoint.Host(host))
        }
        guard !peers.isEmpty else { return nil }
        self.port = socketPort
        self.peers = peers
        self.proof = proof
        self.onAudio = onAudio
        self.onFallback = onFallback
        timer = Task { [weak self] in
            while !Task.isCancelled, self != nil {
                self?.probe()
                try? await Task.sleep(for: .milliseconds(Int(LanAudioProof.interval)))
            }
        }
    }

    func send(_ bytes: Data, expires: ContinuousClock.Instant) -> Bool {
        guard let peer = active, let connection = peer.connection, peer.ready,
              LanAudioProof.fresh(confirmedProbe, now: Self.now), ContinuousClock.now < expires,
              peer.inFlight < 5 else { return false }
        peer.inFlight += 1
        connection.send(content: bytes, completion: .contentProcessed { [weak self, weak peer, weak connection] error in
            DispatchQueue.main.async {
                guard let self, let peer, let connection, self.timer != nil, peer.connection === connection else { return }
                peer.inFlight -= 1
                if error != nil {
                    if self.active === peer { self.use(nil) }
                    if ContinuousClock.now < expires { self.onFallback(bytes, expires) }
                }
            }
        })
        return true
    }

    var isReady: Bool {
        active?.ready == true && LanAudioProof.fresh(confirmedProbe, now: Self.now)
    }

    func close() {
        timer?.cancel()
        timer = nil
        use(nil)
        for peer in peers {
            peer.connection?.cancel()
            peer.connection = nil
        }
    }

    private func probe() {
        let now = Self.now
        if active != nil && !LanAudioProof.fresh(confirmedProbe, now: now) { use(nil) }
        for peer in peers where peer.connection == nil && peer.retryAt <= now { open(peer) }
        let destinations = active.map { [$0] } ?? peers.filter { $0.ready }
        guard !destinations.isEmpty else { return }
        if firstProbe == 0 { firstProbe = now }
        lastProbe = now
        for index in destinations.indices {
            let peer = destinations[(targetOffset + index) % destinations.count]
            if let bytes = try? proof.packet(time: now, echo: active == nil ? 0 : echo) {
                peer.connection?.send(content: bytes, completion: .idempotent)
            }
        }
        if active == nil { targetOffset = (targetOffset + 1) % destinations.count }
    }

    private func open(_ peer: Peer) {
        let parameters = NWParameters.udp
        parameters.requiredInterfaceType = .wifi
        let connection = NWConnection(host: peer.host, port: port, using: parameters)
        peer.connection = connection
        connection.stateUpdateHandler = { [weak self, weak peer, weak connection] state in
            DispatchQueue.main.async {
                guard let self, let peer, let connection, peer.connection === connection else { return }
                switch state {
                case .ready:
                    peer.ready = true
                    if !peer.receiving {
                        peer.receiving = true
                        self.receive(peer, connection)
                    }
                case .waiting:
                    peer.ready = false
                    if self.active === peer { self.use(nil) }
                case .failed, .cancelled:
                    self.retry(peer, connection)
                default: break
                }
            }
        }
        connection.start(queue: .main)
    }

    private func receive(_ peer: Peer, _ connection: NWConnection) {
        connection.receiveMessage { [weak self, weak peer, weak connection] bytes, _, _, error in
            DispatchQueue.main.async {
                guard let self, let peer, let connection, peer.connection === connection else { return }
                if let bytes { self.process(bytes, from: peer) }
                if error == nil { self.receive(peer, connection) }
                else { self.retry(peer, connection) }
            }
        }
    }

    private func retry(_ peer: Peer, _ connection: NWConnection) {
        if active === peer { use(nil) }
        peer.ready = false
        peer.receiving = false
        peer.inFlight = 0
        peer.connection = nil
        peer.retryAt = Self.now + 1_000
        connection.cancel()
    }

    private func process(_ bytes: Data, from peer: Peer) {
        let now = Self.now
        if active != nil && !LanAudioProof.fresh(confirmedProbe, now: now) { use(nil) }
        if let active, active !== peer { return }
        if bytes.first == LanAudioProof.type {
            guard peer.ready, let reply = proof.read(bytes), reply.echo >= firstProbe, reply.echo <= lastProbe,
                  LanAudioProof.fresh(reply.echo, now: now) else { return }
            confirmedProbe = reply.echo
            echo = reply.time
            use(peer)
        } else if active === peer, bytes.first == 5,
                  (AudioSeal.overhead + 1...AudioSeal.overhead + AudioSeal.maxPayload).contains(bytes.count) {
            onAudio?(bytes)
        }
    }

    private func use(_ peer: Peer?) {
        let lost = active != nil && peer == nil
        if (active == nil) != (peer == nil) {
            let state = peer == nil ? "unavailable" : "verified"
            logger.info("Call Wi-Fi path \(state, privacy: .public)")
        }
        if peer == nil { echo = 0 }
        active = peer
        if lost && timer != nil { onPathUnavailable?() }
    }

    private static var now: UInt64 { DispatchTime.now().uptimeNanoseconds / 1_000_000 }

    static func isLocalAddress(_ host: String) -> Bool {
        guard (7...15).contains(host.utf8.count) else { return false }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        let octets = parts.compactMap { part -> UInt8? in
            guard let value = UInt8(part), String(value) == part else { return nil }
            return value
        }
        guard parts.count == 4, octets.count == 4 else { return false }
        return octets[0] == 10 || octets[0] == 172 && (16...31).contains(octets[1]) ||
            octets[0] == 192 && octets[1] == 168 || octets[0] == 169 && octets[1] == 254
    }
}
