import Foundation
import PhotosUI
import CryptoKit
import CoreTransferable
import LocalAuthentication
import UIKit
import SwiftUI
import UniformTypeIdentifiers
import UserNotifications

private enum CompanionPrivacy {
    static let lock = "easycall.requireDeviceAuthentication"
    static let alerts = "easycall.showSenderNotifications"
    static var fa: Bool { EzcallLanguage.current == .fa }

    static func verify(_ context: LAContext) async -> Bool {
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return false }
        let reason = fa ? "برای دسترسی به ایزی‌کال هویت خود را تأیید کنید." : "Authenticate to access EasyCall."
        return (try? await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)) == true
    }
}

private struct WindowUnlockKey: EnvironmentKey {
    static let defaultValue = Binding.constant(false)
}

private extension EnvironmentValues {
    var windowUnlocked: Binding<Bool> {
        get { self[WindowUnlockKey.self] }
        set { self[WindowUnlockKey.self] = newValue }
    }
}

// Cover the whole window, including any presented sheet, before the system takes
// the app-switcher snapshot. This view has no effect on a system CallKit window.
private struct PrivacyCurtain: UIViewRepresentable {
    func makeUIView(context: Context) -> Observer { Observer() }
    func updateUIView(_ uiView: Observer, context: Context) {}

    final class Observer: UIView {
        private let cover = UIView()
        override func didMoveToWindow() {
            super.didMoveToWindow()
            let center = NotificationCenter.default
            center.removeObserver(self)
            cover.removeFromSuperview()
            guard let scene = window?.windowScene else { return }
            center.addObserver(self, selector: #selector(hideContents), name: UIScene.willDeactivateNotification, object: scene)
            center.addObserver(self, selector: #selector(showContents), name: UIScene.didActivateNotification, object: scene)
            if scene.activationState != .foregroundActive { hideContents() }
        }

        @objc private func hideContents() {
            guard let window else { return }
            cover.frame = window.bounds
            cover.backgroundColor = .systemBackground
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            window.addSubview(cover)
        }
        @objc private func showContents() { cover.removeFromSuperview() }
    }
}

/// A fresh authentication belongs to one window and one trip to the foreground.
/// CallKit and the connection service live outside this view.
struct ProtectedWindow<Content: View>: View {
    @AppStorage(CompanionPrivacy.lock) private var enabled = false
    @Environment(\.scenePhase) private var phase
    @State private var unlocked = false
    @State private var context: LAContext?
    @State private var failed = false
    let content: () -> Content

    var body: some View {
        Group {
            if enabled && !unlocked {
                VStack(spacing: 18) {
                    Image(systemName: "lock.fill").font(.largeTitle).accessibilityHidden(true)
                    Text(CompanionPrivacy.fa ? "ایزی‌کال قفل است" : "EasyCall is locked").font(.title2)
                    Button(CompanionPrivacy.fa ? "باز کردن قفل" : "Unlock", action: unlock)
                        .buttonStyle(.borderedProminent).disabled(context != nil)
                    if failed {
                        Text(CompanionPrivacy.fa ? "با رمز دستگاه دوباره امتحان کنید." : "Try again with your device passcode.")
                            .foregroundStyle(.secondary)
                    }
                }
                .padding()
                .task { if phase == .active { unlock() } }
            } else {
                content().privacySensitive(enabled).environment(\.windowUnlocked, $unlocked)
            }
        }
        .background { if enabled { PrivacyCurtain().allowsHitTesting(false) } }
        .onChange(of: phase) { value in
            if value == .background {
                context?.invalidate()
                context = nil
                unlocked = false
                failed = false
            } else if value == .active && !failed { unlock() }
        }
        .onChange(of: enabled) { on in
            if !on { unlocked = false; failed = false }
        }
    }

    private func unlock() {
        guard enabled, !unlocked, context == nil, phase == .active else { return }
        let auth = LAContext()
        context = auth
        failed = false
        Task { @MainActor in
            let ok = await CompanionPrivacy.verify(auth)
            guard context === auth, phase != .background else { return }
            context = nil
            unlocked = ok
            failed = !ok
        }
    }
}

struct AppLockSetting: View {
    @Environment(\.windowUnlocked) private var windowUnlocked
    @AppStorage(CompanionPrivacy.lock) private var enabled = false
    @State private var checking = false
    @State private var failed = false
    @Environment(\.scenePhase) private var phase

    var body: some View {
        Toggle(CompanionPrivacy.fa ? "قفل برنامه با بیومتریک یا رمز دستگاه" : "Require Face ID, Touch ID or passcode",
               isOn: Binding(get: { enabled }, set: { desired in
            guard !checking else { return }
            checking = true
            let auth = LAContext()
            Task { @MainActor in
                let ok = await CompanionPrivacy.verify(auth)
                checking = false
                if ok && phase != .background {
                    windowUnlocked.wrappedValue = desired
                    if desired { CompanionSession.clearNotices() }
                    enabled = desired
                } else { failed = true }
            }
        }))
        .disabled(checking)
        .alert(CompanionPrivacy.fa ? "تأیید هویت انجام نشد" : "Authentication failed", isPresented: $failed) {
            Button(CompanionPrivacy.fa ? "باشه" : "OK", role: .cancel) {}
        } message: {
            Text(CompanionPrivacy.fa ? "رمز دستگاه را بررسی کنید و دوباره امتحان کنید." : "Check your device passcode and try again.")
        }
        Text(CompanionPrivacy.fa ? "قفل پس از رفتن برنامه به پس‌زمینه فعال می‌شود. تماس‌های سیستمی، اعلان‌ها، ویجت‌ها و تکمیل خودکار مستقل هستند." :
            "Locks when EasyCall goes into the background. System calls, notifications, widgets and AutoFill remain available.")
            .font(.footnote).foregroundStyle(.secondary)
    }
}

enum CompanionNotifications {
    static var replyCategory: UNNotificationCategory {
        let reply = UNTextInputNotificationAction(identifier: "easycall-app-reply", title: ezText("Reply"),
            options: [.authenticationRequired], textInputButtonTitle: ezText("Send"), textInputPlaceholder: ezText("Reply"))
        return UNNotificationCategory(identifier: "easycall-mirror", actions: [reply], intentIdentifiers: [], options: [])
    }

    static func reportFailure() {
        let content = UNMutableNotificationContent()
        content.body = CompanionPrivacy.fa ? "پاسخ ارسال نشد. برنامهٔ مبدأ را بررسی کنید." : "Couldn't reply. Check the source app."
        let request = UNNotificationRequest(identifier: "easycall-mirror-failed", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
    }
}

struct FilePacket: Encodable {
    let type: String
    let id: String
    var name: String?
    var bytes: Int?
    var parts: Int?
    var offset: Int?
    var sha256: String?
    var alerts: Bool?
    var body: String?
}

// Only a single negotiated block is in memory. The file is private until the user exports it.
final class NearbyDocument: Sendable {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    init() throws {
        guard FileManager.default.createFile(atPath: url.path, contents: nil,
                attributes: [.protectionKey: FileProtectionType.complete]) else { throw CocoaError(.fileWriteUnknown) }
    }
    deinit { try? FileManager.default.removeItem(at: url) }

    func read(offset: Int, count: Int) throws -> Data {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        try handle.seek(toOffset: UInt64(offset))
        guard let block = try handle.read(upToCount: count), block.count == count else { throw CocoaError(.fileReadCorruptFile) }
        return block
    }

    func store(_ block: Data, offset: Int, total: Int, hash: String?) throws -> Data? {
        let handle = try FileHandle(forWritingTo: url)
        defer { try? handle.close() }
        try handle.seek(toOffset: UInt64(offset))
        try handle.write(contentsOf: block)
        guard offset + block.count == total else { return nil }
        let bytes = try Data(contentsOf: url, options: .alwaysMapped)
        guard bytes.count == total, hash == nil || SHA256.hash(data: bytes).hexString == hash else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return bytes
    }
}

private extension SHA256.Digest {
    var hexString: String { map { String(format: "%02x", $0) }.joined() }
}

private struct StagedPhoto: Transferable {
    let document: NearbyDocument
    let name: String
    let size: Int
    let hash: String

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { try stage($0.file) }
    }

    static func stage(_ url: URL) throws -> StagedPhoto {
        let file = try NearbyDocument()
        let input = try FileHandle(forReadingFrom: url)
        defer { try? input.close() }
        let output = try FileHandle(forWritingTo: file.url)
        defer { try? output.close() }
        var hash = SHA256()
        var size = 0
        while let block = try input.read(upToCount: 65_536), !block.isEmpty {
            size += block.count
            guard size <= CompanionSession.limit else { throw CocoaError(.fileReadTooLarge) }
            hash.update(data: block)
            try output.write(contentsOf: block)
        }
        guard size > 0 else { throw CocoaError(.fileReadCorruptFile) }
        return StagedPhoto(document: file, name: url.lastPathComponent, size: size, hash: hash.finalize().hexString)
    }
}

private final class FileBuffer: @unchecked Sendable {
    // All writes and the final snapshot run on RecordingLanClient's serial queue.
    var data = Data()
}

@MainActor
final class CompanionSession: ObservableObject {
    nonisolated static let limit = 256 * 1024 * 1024
    private static let block = 2 * 1024 * 1024
    private static let legacyLimit = 8 * 1024 * 1024
    private var generation = 0
    private var receipt: FilePacket?
    @Published private(set) var waiting = false
    struct Item {
        let id: String
        let name: String
        let bytes: Int
        let upload: NearbyDocument?
        let hash: String?
        var destination: NearbyDocument?
        var offset = 0
        var modern = true
        var accepted = false
    }
    @Published var ready = false
    @Published private(set) var item: Item?
    @Published private(set) var received: Data?
    @Published var result: Bool?
    var visible = false
    private var timeout: Task<Void, Never>?
    private var client: RecordingLanClient?
    private let sendPacket: (FilePacket) -> Bool

    init(send: @escaping (FilePacket) -> Bool) {
        sendPacket = send
    }

    func reply(id: String, text: String) {
        guard ready, UUID(uuidString: id)?.uuidString.lowercased() == id,
              UserDefaults.standard.bool(forKey: CompanionPrivacy.alerts),
              !UserDefaults.standard.bool(forKey: CompanionPrivacy.lock),
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, text.utf16.count <= 1_000,
              sendPacket(FilePacket(type: "notice_reply", id: id, body: text)) else {
            CompanionNotifications.reportFailure()
            return
        }
    }

    func advertiseTools() {
        ready = sendPacket(FilePacket(type: "tools_ready", id: UUID().uuidString.lowercased(),
                                      alerts: UserDefaults.standard.bool(forKey: CompanionPrivacy.alerts)))
    }

    func disconnect() {
        ready = false
        interrupt()
    }

    func forget() {
        disconnect()
        finish(false)
        UserDefaults.standard.removeObject(forKey: CompanionPrivacy.alerts)
        receipt = nil
        Self.clearNotices()
    }

    static func clearNotices() {
        let center = UNUserNotificationCenter.current()
        center.getDeliveredNotifications { list in
            center.removeDeliveredNotifications(withIdentifiers: list.map(\.request.identifier).filter { $0.hasPrefix("easycall-mirror-") })
        }
    }

    func interrupt() {
        guard let item, received == nil else { return }
        guard item.modern, item.accepted else { finish(false); return }
        generation += 1
        client?.cancel()
        client = nil
        waiting = true
        if item.offset == item.bytes { awaitReceipt(item) }
        else { deadline(120) }
    }

    private func deadline(_ seconds: Int) {
        timeout?.cancel()
        timeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
            if !Task.isCancelled { self?.cancel() }
        }
    }

    private func begin(_ item: Item) {
        waiting = false
        result = nil
        self.item = item
        deadline(90)
    }

    fileprivate func offer(_ file: StagedPhoto) {
        guard ready, visible, item == nil else { result = false; return }
        let id = UUID().uuidString.lowercased()
        let safe = Self.clean(file.name)
        begin(Item(id: id, name: safe, bytes: file.size, upload: file.document, hash: file.hash))
        if !sendPacket(FilePacket(type: "file_invite", id: id, name: safe, bytes: file.size,
                                  parts: 2, sha256: file.hash)) { finish(false) }
    }

    func accept() {
        guard let entry = item, !entry.accepted, entry.upload == nil else { return }
        guard let file = try? NearbyDocument() else { cancel(); return }
        item?.destination = file
        item?.accepted = true
        if !sendPacket(FilePacket(type: "file_accept", id: entry.id, parts: entry.modern ? 2 : nil)) { finish(false) }
    }

    func cancel() {
        if let item, received == nil { _ = sendPacket(FilePacket(type: "file_cancel", id: item.id)) }
        finish(false)
    }

    func finish(_ ok: Bool) {
        generation += 1
        waiting = false
        timeout?.cancel()
        timeout = nil
        client?.cancel()
        client = nil
        item = nil
        received = nil
        result = ok
    }

    private static func clean(_ name: String) -> String {
        var excluded = CharacterSet.controlCharacters
        excluded.formUnion(CharacterSet(charactersIn: "/\\:"))
        let value = name.components(separatedBy: excluded).joined()
            .trimmingCharacters(in: CharacterSet(charactersIn: ". "))
        return value.isEmpty ? "file" : String(value.prefix(100))
    }

    func receive(_ packet: [String: Any]) {
        guard let type = packet["type"] as? String, let id = packet["id"] as? String,
              UUID(uuidString: id)?.uuidString.lowercased() == id else { return }
        if type == "notice_result" {
            if packet["ok"] as? Bool != true { CompanionNotifications.reportFailure() }
            return
        }
        if type == "app_notice" {
            guard UserDefaults.standard.bool(forKey: CompanionPrivacy.alerts),
                  let app = packet["app"] as? String, let title = packet["title"] as? String,
                  let body = packet["body"] as? String else { return }
            let content = UNMutableNotificationContent()
            content.title = String(app.prefix(64))
            if UserDefaults.standard.bool(forKey: CompanionPrivacy.lock) {
                content.body = CompanionPrivacy.fa ? "اعلان جدید از فرستنده" : "New notification from Sender"
            } else {
                if packet["canReply"] as? Bool == true { content.categoryIdentifier = "easycall-mirror" }
                content.body = [String(title.prefix(128)), String(body.prefix(420))].filter { !$0.isEmpty }.joined(separator: "\n")
            }
            content.threadIdentifier = "easycall-mirror"
            let request = UNNotificationRequest(identifier: "easycall-mirror-" + id, content: content, trigger: nil)
            UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
            return
        }
        let modern = RecordingMeta.jsonInt64(packet["parts"]) == 2
        if modern, type == "file_lan", let receipt, receipt.id == id {
            _ = sendPacket(receipt)
            return
        }
        if modern, type == "file_done", let item, item.id == id, item.upload != nil,
           item.offset == item.bytes, RecordingMeta.jsonInt64(packet["offset"]) == Int64(item.bytes) {
            finish(true)
            return
        }
        if type == "file_invite" {
            if item?.id == id { return }
            let hash = packet["sha256"] as? String
            guard visible, item == nil, let value = RecordingMeta.jsonInt64(packet["bytes"]),
                  let bytes = Int(exactly: value), (1...(modern ? Self.limit : Self.legacyLimit)).contains(bytes),
                  !modern || (hash?.utf8.count == 64 && hash?.allSatisfy({ "0123456789abcdef".contains($0) }) == true),
                  let name = packet["name"] as? String else {
                _ = sendPacket(FilePacket(type: "file_cancel", id: id))
                return
            }
            begin(Item(id: id, name: Self.clean(name), bytes: bytes, upload: nil,
                       hash: modern ? hash : nil, modern: modern))
            return
        }
        guard var entry = item, entry.id == id else { return }
        if type == "file_cancel" && received == nil { finish(false); return }
        guard type == "file_lan", visible, ready, client == nil, entry.accepted || entry.upload != nil else { return }
        if !entry.accepted && !modern && entry.bytes <= Self.legacyLimit { entry.modern = false }
        var start = entry.offset
        if modern, let previous = RecordingMeta.jsonInt64(packet["offset"]), previous >= 0,
           previous < start, previous == max(0, ((start - 1) / Self.block) * Self.block) {
            guard entry.upload != nil else { acknowledge(entry); return }
            // The host can lose a block after network completion but before its disk commit.
            start = Int(previous)
            entry.offset = start
        }
        let count = min(entry.bytes - start, modern ? Self.block : Self.legacyLimit)
        guard entry.modern == modern, received == nil, count > 0,
              !modern || RecordingMeta.jsonInt64(packet["offset"]) == Int64(start),
              let offer = RecordingLanOffer.parse(packet), offer.recordingId == id,
              offer.bytes == Int64(count) else { return }
        entry.accepted = true
        item = entry
        generation += 1
        let attempt = generation
        deadline(120)
        let upload: Data?
        do { upload = try entry.upload?.read(offset: start, count: count) }
        catch { cancel(); return }
        let blockStart = start
        let destination = entry.destination
        let hash = entry.hash
        let total = entry.bytes
        let buffer = FileBuffer()
        let transfer = RecordingLanClient(offer: offer, upload: upload,
            onChunk: { buffer.data.append($0) }, onProgress: { _ in }, onFinished: { [weak self] ok in
                let saved = Result { () -> Data? in
                    guard ok, let destination else { return nil }
                    guard buffer.data.count == count else { throw CocoaError(.fileReadCorruptFile) }
                    return try destination.store(buffer.data, offset: blockStart, total: total, hash: hash)
                }
                Task { @MainActor in
                    guard let self, self.generation == attempt, var current = self.item, current.id == id else { return }
                    self.client = nil
                    guard ok else { self.interrupt(); return }
                    guard case .success(let data) = saved else { self.cancel(); return }
                    current.offset += count
                    self.item = current
                    self.waiting = false
                    self.acknowledge(current)
                    if current.offset == total {
                        self.timeout?.cancel()
                        if current.upload != nil && current.modern { self.awaitReceipt(current) }
                        else if current.upload != nil { self.finish(true) }
                        else { self.received = data }
                    } else { self.deadline(120) }
                }
            })
        client = transfer
        transfer.start()
    }

    private func awaitReceipt(_ entry: Item) {
        timeout?.cancel()
        timeout = Task { [weak self] in
            for _ in 0..<15 {
                do { try await Task.sleep(for: .seconds(4)) } catch { return }
                guard !Task.isCancelled, self?.item?.id == entry.id else { return }
                self?.acknowledge(entry)
            }
            self?.cancel()
        }
    }

    private func acknowledge(_ item: Item) {
        let response = FilePacket(type: "file_done", id: item.id, parts: item.modern ? 2 : nil,
                                  offset: item.modern ? item.offset : nil)
        if item.modern && item.upload == nil && item.offset == item.bytes { receipt = response }
        _ = sendPacket(response)
    }
}

private struct TransferDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws { throw CocoaError(.fileReadUnsupportedScheme) }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

struct CompanionView: View {
    @ObservedObject var session: CompanionSession
    @AppStorage(CompanionPrivacy.alerts) private var alerts = false
    @Environment(\.scenePhase) private var phase
    @State private var picking = false
    @State private var photo: PhotosPickerItem?
    @State private var saving = false
    @State private var loading = false
    @State private var fileError = false
    @State private var denied = false
    private var fa: Bool { CompanionPrivacy.fa }

    var body: some View {
        Form {
            Section {
                Toggle(fa ? "دریافت اعلان برنامه‌ها" : "Receive app notifications", isOn: Binding(get: { alerts }, set: { value in
                    if !value { alerts = false; return }
                    Task { @MainActor in
                        let granted = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
                        alerts = granted == true && session.ready
                        denied = !alerts
                    }
                })).disabled(!session.ready && !alerts)
            } footer: {
                Text(fa ? "برنامه‌ها را روی فرستنده انتخاب کنید. اعلان‌ها ممکن است حاوی اطلاعات خصوصی باشند." :
                    "Choose apps on the Sender. Notifications may contain private information.")
            }
            Section {
                if let item = session.item {
                    Text(item.name).lineLimit(3)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(item.bytes), countStyle: .file))
                    if session.received != nil {
                        Button(fa ? "ذخیرهٔ فایل" : "Save file") { saving = true }
                    } else if item.accepted {
                        ProgressView(value: Double(item.offset), total: Double(item.bytes)) {
                            if session.waiting { Text(fa ? "منتظر ادامهٔ انتقال…" : "Waiting to resume…") }
                            else { Text(fa ? "در حال انتقال…" : "Transferring…") }
                        } currentValueLabel: {
                            Text(Double(item.offset) / Double(item.bytes), format: .percent.precision(.fractionLength(0)))
                        }
                    } else if item.upload == nil {
                        Button(fa ? "پذیرش فایل" : "Accept file") { session.accept() }
                    } else {
                        Text(fa ? "منتظر تأیید…" : "Waiting for approval…")
                    }
                    Button(fa ? "لغو" : "Cancel", role: .cancel) { session.cancel() }
                } else {
                    PhotosPicker(selection: $photo, matching: .images, preferredItemEncoding: .current) {
                        Label(fa ? "ارسال عکس به فرستنده" : "Send photo to Sender", systemImage: "photo")
                    }
                    .disabled(!session.ready || loading)
                    Button(fa ? "ارسال فایل به فرستنده" : "Send file to Sender") { picking = true }
                        .disabled(!session.ready || loading)
                    if loading { ProgressView(fa ? "در حال خواندن فایل…" : "Reading file…") }
                    if !session.ready { Text(fa ? "اتصال و نسخهٔ فرستنده را بررسی کنید." : "Check your connection and update the Sender.") }
                    if let ok = session.result {
                        if ok { Text(fa ? "انتقال کامل شد" : "Transfer complete") }
                        else { Text(fa ? "انتقال متوقف شد. هر دو گوشی و وای‌فای را بررسی کنید." : "Transfer stopped. Check both phones and Wi-Fi.") }
                    }
                }
            } footer: {
                Text(fa ? "این صفحه را روی هر دو گوشی در یک وای‌فای باز نگه دارید. دریافت فایل تا ۲۵۶ مگابایت نیاز به تأیید دارد. با نسخه‌های جدید، انتقال پس از قطعی کوتاه ادامه می‌یابد." :
                    "Keep Sharing tools open on both phones on the same Wi-Fi. Files up to 256 MB require approval. Updated apps resume after brief interruptions.")
            }
        }
        .navigationTitle(fa ? "ابزارهای اشتراک‌گذاری" : "Sharing tools")
        .onChange(of: alerts) { allowed in
            if !allowed { CompanionSession.clearNotices() }
            if session.ready { session.advertiseTools() }
        }
        .onAppear { session.visible = phase == .active }
        .onChange(of: phase) { value in
            session.visible = value == .active
            if value == .background { session.interrupt() }
        }
        .onDisappear {
            session.visible = false
            if session.item != nil { session.cancel() }
        }
        .alert(fa ? "دریافت اعلان فعال نشد" : "Notifications unavailable", isPresented: $denied) {
            Button(fa ? "باشه" : "OK", role: .cancel) {}
        } message: {
            Text(fa ? "اتصال را بررسی کنید و در تنظیمات آیفون به برنامه اجازهٔ اعلان بدهید." :
                "Check the connection and allow notifications in iPhone Settings.")
        }
        .alert(fa ? "فایل خوانده نشد" : "Couldn’t read file", isPresented: $fileError) {
            Button(fa ? "باشه" : "OK", role: .cancel) {}
        } message: {
            Text(fa ? "یک فایل در دسترس و غیرخالی تا ۲۵۶ مگابایت انتخاب کنید." :
                "Choose a readable, nonempty file up to 256 MB.")
        }
        .onChange(of: photo) { selected in
            guard let selected else { return }
            loading = true
            Task { @MainActor in
                defer { loading = false; photo = nil }
                if let file = try? await selected.loadTransferable(type: StagedPhoto.self) { session.offer(file) }
                else { fileError = true }
            }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.data]) { selection in
            guard let url = try? selection.get() else { return }
            session.result = nil
            loading = true
            Task { @MainActor in
                let file = await Task.detached(priority: .userInitiated) {
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    return try? StagedPhoto.stage(url)
                }.value
                loading = false
                if let file { session.offer(file) }
                else { fileError = true }
            }
        }
        .fileExporter(isPresented: $saving, document: session.received.map { TransferDocument($0) },
                      contentType: .data, defaultFilename: session.item?.name) { result in
            if case .success = result { session.finish(true) }
        }
    }
}
