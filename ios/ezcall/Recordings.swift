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
/// Key bytes returned here, and copies made by Swift/Foundation/CryptoKit internals, are not necessarily
/// zeroized when released; `forget` deletes the Keychain item without claiming secure physical erasure.
enum RecordingVault {
    private static var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "app.xcall.relay.recordings",
            kSecAttrAccount as String: "vault-key"
        ]
    }
    private static let lock = NSLock()

    static func key() throws -> Data {
        lock.lock()
        defer { lock.unlock() }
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
        return files.contains {
            $0.hasSuffix(".ezrec") || $0.hasSuffix(".part") ||
                $0 == RecordingIndexStorage.fileName || $0.hasPrefix(RecordingIndexStorage.quarantinePrefix)
        }
    }
}

/// Local encrypted recording storage. Files use the same chunked AES-256-GCM format as the Sender,
/// with a separate installation key from the Keychain. Only finalized files appear in the encrypted index.
/// Every file-system operation runs on a private serial background queue; callers must not invoke the
/// synchronous `appendImport`, `finishImport`, `abortImport` or `openReader` helpers from the main thread.
final class RecordingStore: @unchecked Sendable {
    static let shared = RecordingStore()
    static let changedNotification = Notification.Name("app.xcall.relay.recordings.changed")

    enum Issue: Error, Equatable, Sendable {
        case corruptIndex
        case keyUnavailable
        case storageUnavailable
    }

    struct ListResult: Equatable, Sendable {
        let entries: [RecordingMeta]
        let issue: Issue?
    }

    /// Import state is mutable only while executing on the store's serial queue.
    final class Import: @unchecked Sendable {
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

    private enum IndexState {
        case absent
        case loaded([RecordingMeta], skipped: Int)
        case corrupt
        case unavailable
    }

    private let queue = DispatchQueue(label: "app.xcall.relay.recordings.store", qos: .userInitiated)

    private init() {}

    private func perform<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                do { continuation.resume(returning: try work()) }
                catch { continuation.resume(throwing: error) }
            }
        }
    }

    func list() async -> ListResult {
        (try? await perform { self.listOnQueue() }) ??
            ListResult(entries: [], issue: .storageUnavailable)
    }

    func delete(_ id: String) async -> Bool {
        guard RecordingMeta.validID(id) else { return false }
        return (try? await perform { self.deleteOnQueue(id) }) ?? false
    }

    func clearAll() async {
        try? await perform { self.clearAllOnQueue() }
    }

    /// Used by Forget and Delete Data: deletes encrypted files then the vault key in that order.
    func clearAllAndForgetVault() {
        queue.async {
            self.clearAllOnQueue()
            RecordingVault.forget()
        }
    }

    /// Schedules the startup sweep off the main thread. The app calls this during launch.
    func scheduleStartupCleanup() {
        queue.async { self.cleanupOrphansOnQueue() }
    }

    func beginImport(_ meta: RecordingMeta) async throws -> Import {
        try await perform { try self.beginImportOnQueue(meta) }
    }

    /// Must be called from a background queue (the LAN client's serial queue in the app).
    func appendImport(_ active: Import, plaintext: Data) throws {
        try queue.sync { try self.appendImportOnQueue(active, plaintext: plaintext) }
    }

    /// Must be called from a background queue (the LAN client's serial queue in the app).
    func finishImport(_ active: Import) throws -> RecordingMeta {
        try queue.sync { try self.finishImportOnQueue(active) }
    }

    func abortImport(_ active: Import) {
        queue.async { self.abortImportOnQueue(active) }
    }

    /// Must be called from a background queue (the playback producer task in the app).
    func openReader(_ id: String) throws -> RecordingStreamReader {
        try queue.sync { try self.openReaderOnQueue(id) }
    }

    private func listOnQueue() -> ListResult {
        guard let directory = try? RecordingFiles.directory(create: true) else {
            return ListResult(entries: [], issue: .storageUnavailable)
        }
        switch loadIndexOnQueue(directory: directory) {
        case .absent:
            let hasRecoverableFiles = RecordingIndexStorage.hasQuarantine(in: directory) ||
                hasFinalRecordingFiles(directory)
            return ListResult(entries: [], issue: hasRecoverableFiles ? .corruptIndex : nil)
        case .unavailable:
            return ListResult(entries: [], issue: .keyUnavailable)
        case .corrupt:
            return ListResult(entries: [], issue: .corruptIndex)
        case .loaded(let entries, let skipped):
            let existing = entries.filter { entry in
                guard RecordingMeta.validID(entry.id), let file = finalURL(directory, entry.id) else { return false }
                return FileManager.default.fileExists(atPath: file.path)
            }
            if existing.count != entries.count || skipped > 0 {
                try? writeIndexOnQueue(existing, directory: directory)
            }
            return ListResult(entries: existing.sorted { left, right in
                left.startedAt == right.startedAt ? left.id < right.id : left.startedAt > right.startedAt
            }, issue: nil)
        }
    }

    private func deleteOnQueue(_ id: String) -> Bool {
        var removed = false
        var changed = false
        guard let directory = try? RecordingFiles.directory(create: true) else { return false }
        if let final = finalURL(directory, id), FileManager.default.fileExists(atPath: final.path) {
            try? FileManager.default.removeItem(at: final)
            changed = true
        }
        let part = directory.appendingPathComponent("\(id).ezrec.part")
        if FileManager.default.fileExists(atPath: part.path) {
            try? FileManager.default.removeItem(at: part)
            changed = true
        }
        if case .loaded(let entries, _) = loadIndexOnQueue(directory: directory) {
            let remaining = entries.filter { $0.id != id }
            if remaining.count != entries.count {
                removed = true
                changed = true
                try? writeIndexOnQueue(remaining, directory: directory)
            }
        }
        if changed { notifyChanged() }
        return removed
    }

    private func clearAllOnQueue() {
        guard let directory = try? RecordingFiles.directory(create: true),
              let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        else { return }
        for file in files {
            let name = file.lastPathComponent
            if name.hasSuffix(".ezrec") || name.hasSuffix(".part") ||
                name == RecordingIndexStorage.fileName || name.hasPrefix(RecordingIndexStorage.quarantinePrefix) {
                try? FileManager.default.removeItem(at: file)
            }
        }
        notifyChanged()
    }

    private func beginImportOnQueue(_ meta: RecordingMeta) throws -> Import {
        guard RecordingMeta.validID(meta.id) else { throw RecordingFormatError.malformed }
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

    private func appendImportOnQueue(_ active: Import, plaintext: Data) throws {
        guard !active.closed, !plaintext.isEmpty, plaintext.count <= RecordingChunkCipher.chunkBytes else {
            throw RecordingFormatError.malformed
        }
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

    private func finishImportOnQueue(_ active: Import) throws -> RecordingMeta {
        var finished: RecordingMeta?
        var changed = false
        defer { if changed { notifyChanged() } }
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
            let rawEndedAt = active.meta.endedAt > 0 ? active.meta.endedAt
                : Int64(Date().timeIntervalSince1970 * 1_000)
            let endedAt = min(max(rawEndedAt, active.meta.startedAt), RecordingMeta.maxTimestampMs)
            let meta = active.meta.withLocalFile(bytes: size, endedAt: endedAt)
            let directory = try RecordingFiles.directory(create: true)
            var entries: [RecordingMeta]
            switch loadIndexOnQueue(directory: directory) {
            case .loaded(let loaded, _):
                entries = loaded
            case .absent, .corrupt, .unavailable:
                // A corrupt index has already been quarantined; a new import rebuilds a fresh index.
                entries = []
            }
            entries.removeAll { $0.id == meta.id }
            entries.append(meta)
            try writeIndexOnQueue(entries, directory: directory)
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

    private func abortImportOnQueue(_ active: Import) {
        if !active.closed {
            active.closed = true
            try? active.handle.close()
        }
        active.buffer.removeAll(keepingCapacity: false)
        if active.published {
            try? FileManager.default.removeItem(at: active.finalURL)
            if let directory = try? RecordingFiles.directory(create: true),
               case .loaded(let entries, _) = loadIndexOnQueue(directory: directory) {
                let remaining = entries.filter { $0.id != active.meta.id }
                if remaining.count != entries.count {
                    try? writeIndexOnQueue(remaining, directory: directory)
                }
            }
        }
        try? FileManager.default.removeItem(at: active.partURL)
    }

    private func openReaderOnQueue(_ id: String) throws -> RecordingStreamReader {
        guard RecordingMeta.validID(id) else { throw RecordingFormatError.malformed }
        let directory = try RecordingFiles.directory(create: true)
        let file = directory.appendingPathComponent("\(id).ezrec")
        guard FileManager.default.fileExists(atPath: file.path) else {
            throw RecordingFormatError.malformed
        }
        let key = SymmetricKey(data: try RecordingVault.key())
        return try RecordingStreamReader(url: file, key: key)
    }

    private func cleanupOrphansOnQueue() {
        guard let directory = try? RecordingFiles.directory(create: true),
              let files = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
        else { return }
        let fileManager = FileManager.default
        let state = loadIndexOnQueue(directory: directory)
        let quarantine = RecordingIndexStorage.hasQuarantine(in: directory)
        switch state {
        case .unavailable, .corrupt:
            // Never delete recordings when the index could not be read or decrypted.
            return
        case .absent:
            if quarantine {
                // Wait for a new import to rebuild the index; preserve every recording file.
                return
            }
            for file in files where file.lastPathComponent.hasSuffix(".part") {
                try? fileManager.removeItem(at: file)
            }
            // Do not delete unindexed .ezrec files when an index is absent: they may be recoverable.
            return
        case .loaded(let entries, let skipped):
            let existing = entries.filter { entry in
                guard RecordingMeta.validID(entry.id), let file = finalURL(directory, entry.id) else { return false }
                return fileManager.fileExists(atPath: file.path)
            }
            if existing.count != entries.count || skipped > 0 {
                try? writeIndexOnQueue(existing, directory: directory)
            }
            for file in files where file.lastPathComponent.hasSuffix(".part") {
                try? fileManager.removeItem(at: file)
            }
            if quarantine { return }
            let ids = Set(existing.map(\.id))
            for file in files where file.lastPathComponent.hasSuffix(".ezrec") {
                let name = file.lastPathComponent
                let id = String(name.dropLast(".ezrec".count))
                if !RecordingMeta.validID(id) || !ids.contains(id) {
                    try? fileManager.removeItem(at: file)
                }
            }
        }
    }

    private func loadIndexOnQueue(directory: URL) -> IndexState {
        let indexURL = directory.appendingPathComponent(RecordingIndexStorage.fileName)
        guard FileManager.default.fileExists(atPath: indexURL.path) else { return .absent }
        let key: SymmetricKey
        do {
            key = SymmetricKey(data: try RecordingVault.key())
        } catch {
            return .unavailable
        }
        switch RecordingIndexStorage.load(directory: directory, key: key) {
        case .absent:
            return .absent
        case .loaded(let entries, let skipped):
            return .loaded(entries, skipped: skipped)
        case .corrupt:
            return .corrupt
        }
    }

    private func writeIndexOnQueue(_ entries: [RecordingMeta], directory: URL) throws {
        let key = SymmetricKey(data: try RecordingVault.key())
        let plain = try JSONEncoder().encode(entries)
        let sealed = try RecordingIndexCipher.seal(plain, key: key)
        try sealed.write(to: directory.appendingPathComponent(RecordingIndexStorage.fileName),
                         options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private func finalURL(_ directory: URL, _ id: String) -> URL? {
        guard RecordingMeta.validID(id) else { return nil }
        return directory.appendingPathComponent("\(id).ezrec")
    }

    private func hasFinalRecordingFiles(_ directory: URL) -> Bool {
        guard let files = try? FileManager.default.contentsOfDirectory(atPath: directory.path) else { return false }
        return files.contains { $0.hasSuffix(".ezrec") }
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
/// On-demand TCP client for one `recording_lan` offer. Binds to an on-link Wi-Fi/bridge interface,
/// sends the authenticated empty proof frame, validates every bounded frame and the exact plaintext size,
/// and rejects trailing bytes after the last chunk. All socket state and callbacks run on one serial
/// background queue; `onChunk` performs the record import off the main actor and the UI callbacks hop
/// back to the main actor inside RelayController.
final class RecordingLanClient: @unchecked Sendable {
    private final class Peer: @unchecked Sendable {
        enum Stage { case connecting, proof, receiving, eof }
        let connection: NWConnection
        var link: SecureLink
        var stage: Stage = .connecting
        var timeoutGeneration: UInt64 = 0

        init(connection: NWConnection, link: SecureLink) {
            self.connection = connection
            self.link = link
        }
    }

    private let offer: RecordingLanOffer
    private let onChunk: @Sendable (Data) throws -> Void
    private let onProgress: @Sendable (Int64) -> Void
    private let onFinished: @Sendable (Bool) -> Void
    private let monitors = [NWPathMonitor(), NWPathMonitor(requiredInterfaceType: .wifi),
                            NWPathMonitor(requiredInterfaceType: .other)]
    private let queue = DispatchQueue(label: "app.xcall.relay.recording-lan", qos: .userInitiated)
    private var pendingPaths: Int
    private var tried = Set<String>()
    private var peers: [Peer] = []
    private var active: Peer?
    private var received: Int64 = 0
    private var lastProgressAt: UInt64 = 0
    private var closed = false
    private var finished = false

    init(offer: RecordingLanOffer,
         onChunk: @escaping @Sendable (Data) throws -> Void,
         onProgress: @escaping @Sendable (Int64) -> Void,
         onFinished: @escaping @Sendable (Bool) -> Void) {
        self.offer = offer
        self.onChunk = onChunk
        self.onProgress = onProgress
        self.onFinished = onFinished
        pendingPaths = monitors.count
    }

    deinit {
        monitors.forEach { $0.cancel() }
        for peer in peers { peer.connection.cancel() }
    }

    func start() {
        queue.async { [self] in startOnQueue() }
    }

    func cancel() {
        queue.async { [self] in cancelOnQueue() }
    }

    private func startOnQueue() {
        guard !finished, !closed, !offer.endpoints.isEmpty, offer.key.count == 32,
              offer.bytes > 0, offer.bytes <= 500_000_000 else {
            finish(false)
            return
        }
        for (index, monitor) in monitors.enumerated() {
            monitor.pathUpdateHandler = { [weak self] path in
                guard let self, !self.closed else { return }
                let monitor = self.monitors[index]
                guard monitor.pathUpdateHandler != nil else { return }
                monitor.pathUpdateHandler = nil
                monitor.cancel()
                self.pendingPaths -= 1
                self.open(on: path)
            }
            monitor.start(queue: queue)
        }
    }

    private func cancelOnQueue() {
        guard !closed else { return }
        closed = true
        finished = true
        active = nil
        for peer in peers {
            peer.connection.cancel()
        }
        peers.removeAll()
        for monitor in monitors {
            monitor.pathUpdateHandler = nil
            monitor.cancel()
        }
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
                    guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else {
                        return
                    }
                    switch state {
                    case .ready: self.beginProof(peer)
                    case .failed, .cancelled:
                        // Once a transfer is active, the pending receive completion or timeout reports errors.
                        if self.active !== peer { self.fail(peer) }
                    default: break
                    }
                }
                armTimeout(peer, seconds: 12)
                connection.start(queue: queue)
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
            guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
            if error == nil { self.receiveLength(peer) } else { self.fail(peer) }
        })
    }

    private func receiveLength(_ peer: Peer) {
        guard !closed, !finished else { return }
        peer.stage = .receiving
        armTimeout(peer, seconds: 20)
        peer.connection.receive(minimumIncompleteLength: 4, maximumLength: 4) {
            [weak self, weak peer] data, _, _, error in
            guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
            guard error == nil, let data, data.count == 4 else { return self.fail(peer) }
            let size = data.reduce(0) { ($0 << 8) | Int($1) }
            guard (25...RelayWire.limit).contains(size) else { return self.fail(peer) }
            self.receiveBody(peer, size: size)
        }
    }

    private func receiveBody(_ peer: Peer, size: Int) {
        armTimeout(peer, seconds: 20)
        peer.connection.receive(minimumIncompleteLength: size, maximumLength: size) {
            [weak self, weak peer] data, _, _, error in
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
            let now = DispatchTime.now().uptimeNanoseconds
            if self.received == self.offer.bytes || now &- self.lastProgressAt >= 50_000_000 {
                self.lastProgressAt = now
                self.onProgress(self.received)
            }
            if self.received == self.offer.bytes {
                self.verifyEOF(peer)
            } else {
                self.receiveLength(peer)
            }
        }
    }

    private func verifyEOF(_ peer: Peer, arm: Bool = true) {
        if arm {
            peer.stage = .eof
            armTimeout(peer, seconds: 2)
        }
        peer.connection.receive(minimumIncompleteLength: 1, maximumLength: 1) {
            [weak self, weak peer] data, _, isComplete, error in
            guard let self, let peer, self.peers.contains(where: { $0 === peer }), !self.closed else { return }
            if let data, !data.isEmpty {
                return self.fail(peer)
            }
            if isComplete {
                self.finish(true)
            } else if error == nil && data == nil {
                self.verifyEOF(peer, arm: false)
            } else {
                self.fail(peer)
            }
        }
    }

    private func armTimeout(_ peer: Peer, seconds: TimeInterval) {
        peer.timeoutGeneration &+= 1
        let generation = peer.timeoutGeneration
        queue.asyncAfter(deadline: .now() + max(0, seconds)) { [weak self, weak peer] in
            guard let self, let peer, !self.closed, !self.finished,
                  self.peers.contains(where: { $0 === peer }),
                  peer.timeoutGeneration == generation else { return }
            self.fail(peer)
        }
    }

    private func fail(_ peer: Peer) {
        guard peers.contains(where: { $0 === peer }) else { return }
        peers.removeAll { $0 === peer }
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
        for peer in peers {
            peer.connection.cancel()
        }
        peers.removeAll()
        for monitor in monitors {
            monitor.pathUpdateHandler = nil
            monitor.cancel()
        }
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
