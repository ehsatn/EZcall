import CryptoKit
import Darwin
import Foundation
import Network
import Security

enum RecordingVaultError: Error {
    case keychain(OSStatus)
    case corruptKey
    case missingKey
}

enum RecordingFiles {
    static let directoryName = "recordings"

    static func directory(create: Bool) throws -> URL {
        let fileManager = FileManager.default
        var root = try fileManager.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                       appropriateFor: nil, create: create)
            .appendingPathComponent("Xcall", isDirectory: true)
            .appendingPathComponent(directoryName, isDirectory: true)
        if create {
            try fileManager.createDirectory(at: root, withIntermediateDirectories: true)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? root.setResourceValues(values)
            try? fileManager.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: root.path
            )
        }
        return root
    }

    static func randomBytes(_ count: Int) -> Data {
        var generator = SystemRandomNumberGenerator()
        var data = Data()
        data.reserveCapacity(count)
        for _ in 0..<count {
            data.append(UInt8.random(in: 0...255, using: &generator))
        }
        return data
    }
}

/// Random per-installation 32-byte key kept in the Keychain, accessible after first unlock on this device only.
enum RecordingVault {
    private static let query: [String: Any] = [
        kSecClass as String: kSecClassGenericPassword,
        kSecAttrService as String: "app.xcall.relay.recordings",
        kSecAttrAccount as String: "vault-key"
    ]
    private static let lock = NSLock()

    static func key() throws -> Data {
        lock.lock()
        defer { lock.unlock() }
        try ensureInstallationMarker()
        if let existing = try loadKey() { return existing }
        if hasStoredRecordingData() { throw RecordingVaultError.missingKey }
        let generated = RecordingFiles.randomBytes(32)
        var attributes = query
        attributes[kSecValueData as String] = generated
        attributes[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let added = SecItemAdd(attributes as CFDictionary, nil)
        if added == errSecDuplicateItem {
            if let existing = try loadKey() { return existing }
            throw RecordingVaultError.keychain(added)
        }
        guard added == errSecSuccess else {
            throw RecordingVaultError.keychain(added)
        }
        return generated
    }

    private static func ensureInstallationMarker() throws {
        let directory = try RecordingFiles.directory(create: true)
        let marker = directory.appendingPathComponent("installed")
        guard !FileManager.default.fileExists(atPath: marker.path) else { return }
        // Keychain items survive uninstall; a fresh container has no recording files, so a stale key is discarded.
        if !hasStoredRecordingData() {
            _ = SecItemDelete(query as CFDictionary)
        }
        try Data().write(to: marker, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private static func loadKey() throws -> Data? {
        var lookup = query
        lookup[kSecReturnData as String] = true
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else { throw RecordingVaultError.keychain(status) }
        guard let data = item as? Data, data.count == 32 else { throw RecordingVaultError.corruptKey }
        return data
    }

    static func forget() {
        lock.lock()
        defer { lock.unlock() }
        _ = SecItemDelete(query as CFDictionary)
    }

    private static func hasStoredRecordingData() -> Bool {
        guard let directory = try? RecordingFiles.directory(create: false),
              let files = try? FileManager.default.contentsOfDirectory(atPath: directory.path) else {
            return false
        }
        return files.contains { $0.hasSuffix(".ezrec") || $0.hasSuffix(".part") || $0 == "index.ezidx" }
    }
}

/// Local encrypted recording storage. Files use the same chunked AES-256-GCM format as the Sender,
/// with a separate installation key from the Keychain. Only finalized files appear in the encrypted index.
final class RecordingStore: @unchecked Sendable {
    static let shared = RecordingStore()
    static let changedNotification = Notification.Name("app.xcall.relay.recordings.changed")

    final class Import {
        let meta: RecordingMeta
        let partURL: URL
        let finalURL: URL
        let key: SymmetricKey
        let salt: Data
        let handle: FileHandle
        var buffer = Data()
        var chunkIndex: UInt32 = 0
        var totalPlain: Int64 = 0
        var closed = false
        var published = false

        init(meta: RecordingMeta, partURL: URL, finalURL: URL, key: SymmetricKey, salt: Data, handle: FileHandle) {
            self.meta = meta
            self.partURL = partURL
            self.finalURL = finalURL
            self.key = key
            self.salt = salt
            self.handle = handle
        }
    }

    private let lock = NSLock()

    private init() {
        cleanupOrphans()
    }

    func list() -> [RecordingMeta] {
        lock.lock()
        defer { lock.unlock() }
        guard let directory = try? RecordingFiles.directory(create: true),
              let entries = try? readIndexLocked(directory: directory) else { return [] }
        let existing = entries.filter { entry in
            guard RecordingMeta.validID(entry.id), let file = finalURL(directory, entry.id) else { return false }
            return FileManager.default.fileExists(atPath: file.path)
        }
        if existing.count != entries.count {
            try? writeIndexLocked(existing, directory: directory)
        }
        return existing.sorted { left, right in
            left.startedAt == right.startedAt ? left.id < right.id : left.startedAt > right.startedAt
        }
    }

    func delete(_ id: String) -> Bool {
        guard RecordingMeta.validID(id) else { return false }
        var removed = false
        var changed = false
        lock.lock()
        defer {
            lock.unlock()
            if changed { notifyChanged() }
        }
        guard let directory = try? RecordingFiles.directory(create: true) else { return false }
        if let final = finalURL(directory, id) {
            if FileManager.default.fileExists(atPath: final.path) {
                try? FileManager.default.removeItem(at: final)
                changed = true
            }
        }
        let part = directory.appendingPathComponent("\(id).ezrec.part")
        if FileManager.default.fileExists(atPath: part.path) {
            try? FileManager.default.removeItem(at: part)
            changed = true
        }
        if let entries = try? readIndexLocked(directory: directory) {
            let remaining = entries.filter { $0.id != id }
            if remaining.count != entries.count {
                removed = true
                changed = true
                try? writeIndexLocked(remaining, directory: directory)
            }
        }
        return removed
    }

    @discardableResult
    func clearAll() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let directory = try? RecordingFiles.directory(create: false) else { return true }
        guard let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        else { return false }
        var removedAll = true
        for file in files where file.lastPathComponent.hasSuffix(".ezrec") ||
            file.lastPathComponent.hasSuffix(".part") || file.lastPathComponent == "index.ezidx" {
            do { try FileManager.default.removeItem(at: file) }
            catch { removedAll = false }
        }
        DispatchQueue.main.async {
            NotificationCenter.default.post(name: RecordingStore.changedNotification, object: nil)
        }
        return removedAll
    }

    func beginImport(_ meta: RecordingMeta) throws -> Import {
        guard RecordingMeta.validID(meta.id) else { throw RecordingFormatError.malformed }
        lock.lock()
        defer { lock.unlock() }
        let directory = try RecordingFiles.directory(create: true)
        let final = directory.appendingPathComponent("\(meta.id).ezrec")
        let part = directory.appendingPathComponent("\(meta.id).ezrec.part")
        try? FileManager.default.removeItem(at: part)
        let keyData = try RecordingVault.key()
        let key = SymmetricKey(data: keyData)
        let salt = RecordingFiles.randomBytes(RecordingChunkCipher.saltBytes)
        guard FileManager.default.createFile(
            atPath: part.path,
            contents: nil,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
        ) else { throw RecordingFormatError.malformed }
        let handle = try FileHandle(forWritingTo: part)
        do {
            try handle.write(contentsOf: RecordingChunkCipher.magic + salt)
        } catch {
            try? handle.close()
            try? FileManager.default.removeItem(at: part)
            throw error
        }
        return Import(meta: meta, partURL: part, finalURL: final, key: key, salt: salt, handle: handle)
    }

    func appendImport(_ active: Import, plaintext: Data) throws {
        guard !active.closed, !plaintext.isEmpty, plaintext.count <= RecordingChunkCipher.chunkBytes else {
            throw RecordingFormatError.malformed
        }
        lock.lock()
        defer { lock.unlock() }
        guard active.totalPlain + Int64(plaintext.count) <= 500_000_000 else {
            throw RecordingFormatError.malformed
        }
        active.buffer.append(plaintext)
        active.totalPlain += Int64(plaintext.count)
        while active.buffer.count >= RecordingChunkCipher.chunkBytes {
            let chunk = Data(active.buffer.prefix(RecordingChunkCipher.chunkBytes))
            let sealed = try RecordingChunkCipher.seal(key: active.key, salt: active.salt,
                                                       index: active.chunkIndex, plaintext: chunk)
            try active.handle.write(contentsOf: RecordingChunkCipher.lengthPrefix(sealed.count) + sealed)
            active.buffer.removeFirst(RecordingChunkCipher.chunkBytes)
            active.chunkIndex &+= 1
        }
    }

    func finishImport(_ active: Import) throws -> RecordingMeta {
        var finished: RecordingMeta?
        var changed = false
        lock.lock()
        defer {
            lock.unlock()
            if changed { notifyChanged() }
        }
        guard !active.closed, active.totalPlain > 0 else { throw RecordingFormatError.malformed }
        do {
            if !active.buffer.isEmpty {
                let sealed = try RecordingChunkCipher.seal(key: active.key, salt: active.salt,
                                                           index: active.chunkIndex, plaintext: active.buffer)
                try active.handle.write(contentsOf: RecordingChunkCipher.lengthPrefix(sealed.count) + sealed)
                active.buffer.removeAll(keepingCapacity: false)
                active.chunkIndex &+= 1
            }
            active.closed = true
            try active.handle.close()
            let fileManager = FileManager.default
            if fileManager.fileExists(atPath: active.finalURL.path) {
                _ = try fileManager.replaceItemAt(active.finalURL, withItemAt: active.partURL)
            } else {
                try fileManager.moveItem(at: active.partURL, to: active.finalURL)
            }
            active.published = true
            let values = try? active.finalURL.resourceValues(forKeys: [.fileSizeKey])
            let size = Int64(values?.fileSize ?? 0)
            let endedAt = active.meta.endedAt > 0 ? active.meta.endedAt
                : Int64(Date().timeIntervalSince1970 * 1_000)
            let meta = active.meta.withLocalFile(bytes: size, endedAt: endedAt)
            let directory = try RecordingFiles.directory(create: true)
            var entries = try readIndexLocked(directory: directory)
            entries.removeAll { $0.id == meta.id }
            entries.append(meta)
            try writeIndexLocked(entries, directory: directory)
            finished = meta
            changed = true
        } catch {
            if !active.closed {
                active.closed = true
                try? active.handle.close()
            }
            try? FileManager.default.removeItem(at: active.partURL)
            if active.published {
                try? FileManager.default.removeItem(at: active.finalURL)
            }
            throw error
        }
        return finished!
    }

    func abortImport(_ active: Import) {
        lock.lock()
        defer { lock.unlock() }
        if !active.closed {
            active.closed = true
            try? active.handle.close()
        }
        active.buffer.removeAll(keepingCapacity: false)
        try? FileManager.default.removeItem(at: active.partURL)
        if active.published {
            try? FileManager.default.removeItem(at: active.finalURL)
        }
    }

    func openReader(_ id: String) throws -> RecordingStreamReader {
        guard RecordingMeta.validID(id) else { throw RecordingFormatError.malformed }
        lock.lock()
        defer { lock.unlock() }
        let directory = try RecordingFiles.directory(create: true)
        let file = directory.appendingPathComponent("\(id).ezrec")
        guard FileManager.default.fileExists(atPath: file.path) else {
            throw RecordingFormatError.malformed
        }
        let key = SymmetricKey(data: try RecordingVault.key())
        return try RecordingStreamReader(url: file, key: key)
    }

    private func cleanupOrphans() {
        lock.lock()
        defer { lock.unlock() }
        guard let directory = try? RecordingFiles.directory(create: true),
              let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        else { return }
        for file in files where file.lastPathComponent.hasSuffix(".part") {
            try? FileManager.default.removeItem(at: file)
        }
        let indexURL = directory.appendingPathComponent("index.ezidx")
        let entries: [RecordingMeta]?
        if FileManager.default.fileExists(atPath: indexURL.path) {
            entries = try? readIndexLocked(directory: directory)
        } else {
            entries = []
        }
        guard let entries else { return }
        let ids = Set(entries.map(\.id))
        for file in files where file.lastPathComponent.hasSuffix(".ezrec") {
            let name = file.lastPathComponent
            let id = String(name.dropLast(".ezrec".count))
            if !RecordingMeta.validID(id) || !ids.contains(id) {
                try? FileManager.default.removeItem(at: file)
            }
        }
        let existing = entries.filter { entry in
            guard RecordingMeta.validID(entry.id), let file = finalURL(directory, entry.id) else { return false }
            return FileManager.default.fileExists(atPath: file.path)
        }
        if existing.count != entries.count {
            try? writeIndexLocked(existing, directory: directory)
        }
    }

    private func readIndexLocked(directory: URL) throws -> [RecordingMeta] {
        let indexURL = directory.appendingPathComponent("index.ezidx")
        guard FileManager.default.fileExists(atPath: indexURL.path) else { return [] }
        let stored = try Data(contentsOf: indexURL)
        let key = SymmetricKey(data: try RecordingVault.key())
        let plain = try RecordingIndexCipher.open(stored, key: key)
        let entries = try JSONDecoder().decode([RecordingMeta].self, from: plain)
        return entries.map { $0.normalized() }.filter {
            RecordingMeta.validID($0.id) && $0.startedAt > 0 && $0.durationMs >= 0 && $0.bytes >= 0
        }
    }

    private func writeIndexLocked(_ entries: [RecordingMeta], directory: URL) throws {
        let key = SymmetricKey(data: try RecordingVault.key())
        let plain = try JSONEncoder().encode(entries)
        let sealed = try RecordingIndexCipher.seal(plain, key: key)
        try sealed.write(to: directory.appendingPathComponent("index.ezidx"),
                         options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private func finalURL(_ directory: URL, _ id: String) -> URL? {
        guard RecordingMeta.validID(id) else { return nil }
        return directory.appendingPathComponent("\(id).ezrec")
    }

    private func notifyChanged() {
        DispatchQueue.main.async {
            NotificationCenter.default.post(name: RecordingStore.changedNotification, object: nil)
        }
    }
}

/// Sequential decrypting reader for one finalized local recording. Only one 64 KiB chunk is held in memory.
final class RecordingStreamReader: @unchecked Sendable {
    private let handle: FileHandle
    private let key: SymmetricKey
    private let salt: Data
    private let fileLength: UInt64
    private var offset: UInt64
    private var chunkIndex: UInt32 = 0
    private var closed = false

    init(url: URL, key: SymmetricKey) throws {
        let handle = try FileHandle(forReadingFrom: url)
        do {
            let length = try handle.seekToEnd()
            try handle.seek(toOffset: 0)
            guard length >= UInt64(RecordingChunkCipher.headerBytes) else {
                throw RecordingFormatError.malformed
            }
            guard let header = try handle.read(upToCount: RecordingChunkCipher.headerBytes),
                  header.count == RecordingChunkCipher.headerBytes,
                  Data(header.prefix(RecordingChunkCipher.magic.count)) == RecordingChunkCipher.magic
            else { throw RecordingFormatError.malformed }
            self.handle = handle
            self.key = key
            self.salt = Data(header.suffix(RecordingChunkCipher.saltBytes))
            self.fileLength = length
            self.offset = UInt64(RecordingChunkCipher.headerBytes)
        } catch {
            try? handle.close()
            throw error
        }
    }

    deinit { close() }

    func nextChunk() throws -> Data? {
        guard !closed else { return nil }
        guard offset < fileLength else { return nil }
        guard fileLength - offset >= 4,
              let lengthData = try handle.read(upToCount: 4), lengthData.count == 4 else {
            throw RecordingFormatError.malformed
        }
        let length = try RecordingChunkCipher.readLengthPrefix(lengthData)
        guard length >= RecordingChunkCipher.tagBytes,
              length <= RecordingChunkCipher.chunkBytes + RecordingChunkCipher.tagBytes,
              offset + 4 + UInt64(length) <= fileLength,
              let sealed = try handle.read(upToCount: length), sealed.count == length else {
            throw RecordingFormatError.malformed
        }
        let plain = try RecordingChunkCipher.open(key: key, salt: salt, index: chunkIndex, sealed: sealed)
        let isLast = offset + 4 + UInt64(length) == fileLength
        if isLast {
            guard !plain.isEmpty else { throw RecordingFormatError.malformed }
        } else {
            guard plain.count == RecordingChunkCipher.chunkBytes else { throw RecordingFormatError.malformed }
        }
        offset += 4 + UInt64(length)
        chunkIndex &+= 1
        return plain
    }

    func close() {
        guard !closed else { return }
        closed = true
        try? handle.close()
    }
}

/// On-demand TCP client for one `recording_lan` offer. Binds to an on-link Wi-Fi/bridge interface,
/// sends the authenticated empty proof frame, validates every bounded frame and the exact plaintext size,
/// and rejects trailing bytes after the last chunk.
@MainActor
final class RecordingLanClient {
    private final class Peer {
        enum Stage { case connecting, proof, receiving, eof }
        let connection: NWConnection
        var link: SecureLink
        var stage: Stage = .connecting
        var generation = 0
        var eofReads = 0
        var timeoutTask: Task<Void, Never>?

        init(connection: NWConnection, link: SecureLink) {
            self.connection = connection
            self.link = link
        }
    }

    private let offer: RecordingLanOffer
    private let onChunk: (Data) throws -> Void
    private let onProgress: (Int64) -> Void
    private let onFinished: (Bool) -> Void
    private let monitors = [NWPathMonitor(), NWPathMonitor(requiredInterfaceType: .wifi),
                            NWPathMonitor(requiredInterfaceType: .other)]
    private var pendingPaths: Int
    private var tried = Set<String>()
    private var peers: [Peer] = []
    private var active: Peer?
    private var received: Int64 = 0
    private var closed = false
    private var finished = false

    init(offer: RecordingLanOffer,
         onChunk: @escaping (Data) throws -> Void,
         onProgress: @escaping (Int64) -> Void,
         onFinished: @escaping (Bool) -> Void) {
        self.offer = offer
        self.onChunk = onChunk
        self.onProgress = onProgress
        self.onFinished = onFinished
        pendingPaths = monitors.count
    }

    func start() {
        guard !finished, !closed, !offer.endpoints.isEmpty, offer.key.count == 32,
              offer.bytes > 0, offer.bytes <= 500_000_000 else {
            finish(false)
            return
        }
        for monitor in monitors {
            monitor.pathUpdateHandler = { [weak self, weak monitor] path in
                DispatchQueue.main.async {
                    guard let self, let monitor, monitor.pathUpdateHandler != nil, !self.closed else { return }
                    monitor.pathUpdateHandler = nil
                    monitor.cancel()
                    self.pendingPaths -= 1
                    self.open(on: path)
                }
            }
            monitor.start(queue: .main)
        }
    }

    func cancel() {
        guard !closed else { return }
        closed = true
        finished = true
        active = nil
        monitors.forEach { $0.cancel() }
        for peer in peers {
            peer.timeoutTask?.cancel()
            peer.connection.cancel()
        }
        peers.removeAll()
    }

    private func open(on path: NWPath) {
        guard !closed, !finished, active == nil else { return }
        for endpoint in offer.endpoints {
            guard RecordingLanOffer.isPrivateOrLinkLocalIPv4(endpoint.host),
                  let address = IPv4Address(endpoint.host),
                  let port = NWEndpoint.Port(rawValue: endpoint.port) else { continue }
            for interface in path.availableInterfaces
            where interface.type == .wifi || interface.name.hasPrefix("bridge") {
                guard Self.isOnLink(address, interface: interface.name) else { continue }
                let key = "\(endpoint.host):\(endpoint.port)%\(interface.name)"
                guard tried.insert(key).inserted else { continue }
                let parameters = NWParameters.tcp
                parameters.requiredInterface = interface
                let connection = NWConnection(host: .ipv4(address), port: port, using: parameters)
                guard let link = try? SecureLink(smsLanKey: offer.key) else {
                    connection.cancel()
                    continue
                }
                let peer = Peer(connection: connection, link: link)
                peers.append(peer)
                connection.stateUpdateHandler = { [weak self, weak peer] state in
                    DispatchQueue.main.async {
                        guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else {
                            return
                        }
                        switch state {
                        case .ready: self.beginProof(peer)
                        case .failed, .cancelled, .waiting:
                            // Once a transfer is active, the pending receive completion or timeout reports errors.
                            if self.active !== peer { self.fail(peer) }
                        default: break
                        }
                    }
                }
                armTimeout(peer, seconds: 12)
                connection.start(queue: .main)
            }
        }
        if peers.isEmpty && pendingPaths == 0 && !finished {
            finish(false)
        }
    }

    private func beginProof(_ peer: Peer) {
        guard !closed, !finished, peer.stage == .connecting else { return }
        peer.stage = .proof
        guard let sealed = try? peer.link.seal(Data()),
              let proof = try? RelayWire.frame(sealed) else { return fail(peer) }
        armTimeout(peer, seconds: 5)
        peer.connection.send(content: proof, completion: .contentProcessed { [weak self, weak peer] error in
            DispatchQueue.main.async {
                guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
                if error == nil { self.receiveLength(peer) } else { self.fail(peer) }
            }
        })
    }

    private func receiveLength(_ peer: Peer) {
        guard !closed, !finished else { return }
        peer.stage = .receiving
        armTimeout(peer, seconds: 20)
        peer.connection.receive(minimumIncompleteLength: 4, maximumLength: 4) {
            [weak self, weak peer] data, _, _, error in
            DispatchQueue.main.async {
                guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
                guard error == nil, let data, data.count == 4 else { return self.fail(peer) }
                let size = data.reduce(0) { ($0 << 8) | Int($1) }
                guard (25...RelayWire.limit).contains(size) else { return self.fail(peer) }
                self.receiveBody(peer, size: size)
            }
        }
    }

    private func receiveBody(_ peer: Peer, size: Int) {
        armTimeout(peer, seconds: 20)
        peer.connection.receive(minimumIncompleteLength: size, maximumLength: size) {
            [weak self, weak peer] data, _, _, error in
            DispatchQueue.main.async {
                guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
                guard error == nil, let data, data.count == size else { return self.fail(peer) }
                guard let plain = try? peer.link.open(data), !plain.isEmpty,
                      plain.count <= 16 * 1_024,
                      self.received + Int64(plain.count) <= self.offer.bytes else {
                    return self.fail(peer)
                }
                if self.active == nil {
                    self.active = peer
                    for other in self.peers where other !== peer {
                        other.connection.cancel()
                    }
                    self.peers = [peer]
                }
                do {
                    try self.onChunk(plain)
                } catch {
                    return self.fail(peer)
                }
                self.received += Int64(plain.count)
                self.onProgress(self.received)
                if self.received == self.offer.bytes {
                    self.verifyEOF(peer)
                } else {
                    self.receiveLength(peer)
                }
            }
        }
    }

    private func verifyEOF(_ peer: Peer) {
        peer.stage = .eof
        peer.eofReads = 0
        armTimeout(peer, seconds: 2)
        receiveEOF(peer)
    }

    private func receiveEOF(_ peer: Peer) {
        peer.eofReads += 1
        peer.connection.receive(minimumIncompleteLength: 1, maximumLength: 1) {
            [weak self, weak peer] data, _, isComplete, error in
            DispatchQueue.main.async {
                guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
                if let data, !data.isEmpty {
                    return self.fail(peer)
                }
                if isComplete {
                    self.finish(true)
                } else if error == nil && data == nil {
                    if peer.eofReads >= 16 { self.fail(peer) } else { self.receiveEOF(peer) }
                } else {
                    self.fail(peer)
                }
            }
        }
    }

    private func armTimeout(_ peer: Peer, seconds: TimeInterval) {
        peer.timeoutTask?.cancel()
        peer.generation += 1
        let generation = peer.generation
        peer.timeoutTask = Task { [weak self, weak peer] in
            do { try await Task.sleep(for: .seconds(max(0, seconds))) } catch { return }
            guard !Task.isCancelled, let self, let peer, !self.closed, !self.finished,
                  self.peers.contains(where: { $0 === peer }), peer.generation == generation else { return }
            self.fail(peer)
        }
    }

    private func fail(_ peer: Peer) {
        guard peers.contains(where: { $0 === peer }) else { return }
        peers.removeAll { $0 === peer }
        peer.timeoutTask?.cancel()
        peer.timeoutTask = nil
        peer.connection.cancel()
        if active === peer {
            active = nil
            finish(false)
            return
        }
        if active == nil && peers.isEmpty && pendingPaths == 0 && !finished {
            finish(false)
        }
    }

    private func finish(_ ok: Bool) {
        guard !finished else { return }
        finished = true
        closed = true
        active = nil
        monitors.forEach { $0.cancel() }
        for peer in peers {
            peer.timeoutTask?.cancel()
            peer.timeoutTask = nil
            peer.connection.cancel()
        }
        peers.removeAll()
        onFinished(ok)
    }

    private static func isOnLink(_ address: IPv4Address, interface: String) -> Bool {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let list else { return false }
        defer { freeifaddrs(list) }
        let remote = address.rawValue.withUnsafeBytes { $0.loadUnaligned(as: UInt32.self) }
        var entry: UnsafeMutablePointer<ifaddrs>? = list
        while let current = entry {
            let item = current.pointee
            entry = item.ifa_next
            guard String(cString: item.ifa_name) == interface,
                  let local = item.ifa_addr, local.pointee.sa_family == UInt8(AF_INET),
                  let netmask = item.ifa_netmask else { continue }
            let localIP = UnsafeRawPointer(local).load(as: sockaddr_in.self).sin_addr.s_addr
            let mask = UnsafeRawPointer(netmask).load(as: sockaddr_in.self).sin_addr.s_addr
            if mask != 0, localIP != remote, localIP & mask == remote & mask { return true }
        }
        return false
    }
}
