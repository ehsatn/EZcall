import AVFoundation
import Combine
import CryptoKit
import Darwin
import Foundation
import os

enum RecordingPlaybackError: Error {
    case format
    case codec
}

/// Bounded thread-safe PCM queue between the decrypt/decoder producer and the realtime audio render callback.
final class RecordingPCMBuffer: @unchecked Sendable {
    private struct State: Sendable {
        var samples: [Float] = []
        var head = 0
        var finished = false
        var cancelled = false
    }

    let maxBufferedSamples: Int
    private let state = OSAllocatedUnfairLock(initialState: State())

    init(maxBufferedSamples: Int = 48_000 * 3) {
        self.maxBufferedSamples = maxBufferedSamples
    }

    var isCancelled: Bool {
        state.withLockUnchecked { $0.cancelled }
    }

    var bufferedSampleCount: Int {
        state.withLockUnchecked { $0.samples.count - $0.head }
    }

    var drainedAndFinished: Bool {
        state.withLockUnchecked { $0.finished && ($0.samples.count - $0.head) == 0 }
    }

    func push(_ frames: [Float]) {
        guard !frames.isEmpty else { return }
        state.withLockUnchecked { current in
            guard !current.cancelled else { return }
            // Compact on the producer side so the render callback never shifts or frees storage.
            if current.head >= 48_000 {
                current.samples.removeFirst(current.head)
                current.head = 0
            }
            current.samples.append(contentsOf: frames)
        }
    }

    func finish() {
        state.withLockUnchecked { $0.finished = true }
    }

    func cancel() {
        state.withLockUnchecked { current in
            current.cancelled = true
            current.finished = true
            current.samples.removeAll(keepingCapacity: false)
            current.head = 0
        }
    }

    func pull(into output: UnsafeMutablePointer<Float>, count: Int) {
        guard count > 0 else { return }
        state.withLockUnchecked { current in
            if current.cancelled {
                output.update(repeating: 0, count: count)
                return
            }
            let available = current.samples.count - current.head
            let take = min(available, count)
            if take > 0 {
                let start = current.head
                current.samples.withUnsafeBufferPointer { values in
                    if let base = values.baseAddress {
                        output.update(from: base + start, count: take)
                    }
                }
                current.head += take
            }
            if count > take {
                output.advanced(by: take).update(repeating: 0, count: count - take)
            }
        }
    }
}

private final class RecordingOpusDecoder {
    #if EZCALL_LIBOPUS
    private let state: OpaquePointer

    init() throws {
        var error: Int32 = 0
        guard let state = opus_decoder_create(48_000, 1, &error) else { throw RecordingPlaybackError.codec }
        self.state = state
    }

    deinit { opus_decoder_destroy(state) }

    func decode(_ packet: Data) -> [Float]? {
        // Allow up to 120 ms per Ogg Opus packet; the Sender writes 20 ms frames but keep the decoder general.
        let capacity = 5_760
        var samples = [Float](repeating: 0, count: capacity)
        let count = samples.withUnsafeMutableBufferPointer { output -> Int32 in
            guard let base = output.baseAddress else { return -1 }
            return packet.withUnsafeBytes { bytes in
                opus_decode_float(state, bytes.bindMemory(to: UInt8.self).baseAddress,
                                  Int32(bytes.count), base, Int32(capacity), 0)
            }
        }
        guard count > 0 else { return nil }
        return Array(samples.prefix(Int(count)))
    }
    #else
    private let pcm: AVAudioFormat
    private let opus: AVAudioFormat
    private let converter: AVAudioConverter

    init() throws {
        guard let pcm = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48_000,
                                      channels: 1, interleaved: false) else {
            throw RecordingPlaybackError.format
        }
        var description = AudioStreamBasicDescription(
            mSampleRate: 48_000, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
            mFramesPerPacket: 960, mBytesPerFrame: 0, mChannelsPerFrame: 1,
            mBitsPerChannel: 0, mReserved: 0)
        guard let opus = AVAudioFormat(streamDescription: &description),
              let converter = AVAudioConverter(from: opus, to: pcm) else {
            throw RecordingPlaybackError.codec
        }
        self.pcm = pcm
        self.opus = opus
        self.converter = converter
    }

    func decode(_ packet: Data) -> [Float]? {
        let input = AVAudioCompressedBuffer(format: opus, packetCapacity: 1, maximumPacketSize: packet.count)
        packet.withUnsafeBytes { bytes in
            guard let base = bytes.baseAddress else { return }
            input.data.copyMemory(from: base, byteCount: packet.count)
        }
        input.byteLength = UInt32(packet.count)
        input.packetCount = 1
        input.packetDescriptions?.pointee = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count))
        guard let output = AVAudioPCMBuffer(pcmFormat: pcm, frameCapacity: 5_760) else { return nil }
        var supplied = false
        var error: NSError?
        let status = converter.convert(to: output, error: &error) { _, inputStatus in
            if supplied {
                inputStatus.pointee = .noDataNow
                return nil
            }
            supplied = true
            inputStatus.pointee = .haveData
            return input
        }
        guard status != .error, error == nil, output.frameLength > 0,
              let channel = output.floatChannelData?[0] else { return nil }
        return Array(UnsafeBufferPointer(start: channel, count: Int(output.frameLength)))
    }
    #endif
}

enum RecordingPlaybackProducer {
    /// Decrypts the local chunked file and decodes Ogg Opus in bounded memory. Never stores plaintext on disk.
    static func produce(id: String, buffer: RecordingPCMBuffer) -> Bool {
        do {
            let reader = try RecordingStore.shared.openReader(id)
            defer { reader.close() }
            let decoder = try RecordingOpusDecoder()
            var demuxer = RecordingOggDemuxer()
            var sawHead = false
            var sawTags = false
            var preSkip = 0
            while !buffer.isCancelled {
                guard let chunk = try reader.nextChunk() else { break }
                let packets = try demuxer.feed(chunk)
                for packet in packets {
                    if buffer.isCancelled { return false }
                    if !sawHead {
                        guard let head = RecordingOpusHead.parse(packet) else { return false }
                        preSkip = head.preSkip
                        sawHead = true
                        continue
                    }
                    if !sawTags {
                        guard packet.count >= 8, Data(packet.prefix(8)) == Data("OpusTags".utf8) else { return false }
                        sawTags = true
                        continue
                    }
                    guard !packet.isEmpty, packet.count <= 1_275, let decoded = decoder.decode(packet) else {
                        return false
                    }
                    var samples = decoded
                    if preSkip > 0 {
                        let drop = min(preSkip, samples.count)
                        if drop > 0 { samples.removeFirst(drop) }
                        preSkip -= drop
                    }
                    if !samples.isEmpty {
                        buffer.push(samples)
                        while !buffer.isCancelled && buffer.bufferedSampleCount > buffer.maxBufferedSamples {
                            Thread.sleep(forTimeInterval: 0.02)
                        }
                    }
                }
            }
            if buffer.isCancelled { return false }
            try demuxer.finish()
            guard sawHead, sawTags else { return false }
            buffer.finish()
            return true
        } catch {
            return false
        }
    }
}

@MainActor
final class RecordingPlaybackController: ObservableObject {
    @Published private(set) var playingID: String?
    @Published private(set) var playbackError: String?

    private var playbackToken: UUID?
    private var engine: AVAudioEngine?
    private var sourceNode: AVAudioSourceNode?
    private var buffer: RecordingPCMBuffer?
    private var completionTask: Task<Void, Never>?
    private var observers: [NSObjectProtocol] = []
    private var sessionActive = false

    func toggle(_ id: String) {
        if playingID == id {
            stop()
        } else {
            start(id)
        }
    }

    func stop(deactivateSession: Bool = true) {
        teardown(deactivateSession: deactivateSession)
    }

    func start(_ id: String) {
        teardown()
        playbackError = nil
        guard let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48_000,
                                         channels: 1, interleaved: false) else {
            playbackError = ezText("Could not play this recording.")
            return
        }
        let token = UUID()
        let buffer = RecordingPCMBuffer()
        let engine = AVAudioEngine()
        let source = AVAudioSourceNode(format: format) { [buffer] _, _, frameCount, audioBufferList in
            let buffers = UnsafeMutableAudioBufferListPointer(audioBufferList)
            guard let output = buffers.first?.mData?.assumingMemoryBound(to: Float.self) else { return noErr }
            buffer.pull(into: output, count: Int(frameCount))
            return noErr
        }
        engine.attach(source)
        engine.connect(source, to: engine.mainMixerNode, format: format)
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .spokenAudio, options: [])
            try session.setActive(true)
            sessionActive = true
            engine.prepare()
            try engine.start()
        } catch {
            engine.stop()
            engine.detach(source)
            if sessionActive {
                sessionActive = false
                try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            }
            playbackError = ezText("Could not play this recording.")
            return
        }
        playbackToken = token
        self.buffer = buffer
        self.engine = engine
        sourceNode = source
        playingID = id
        installObservers(engine: engine)
        let producer = Task.detached(priority: .userInitiated) { () -> Bool in
            RecordingPlaybackProducer.produce(id: id, buffer: buffer)
        }
        completionTask = Task { [weak self] in
            let success = await producer.value
            guard let self, !Task.isCancelled, self.playbackToken == token else { return }
            guard success else {
                self.finishPlayback(error: ezText("Could not play this recording."))
                return
            }
            while !Task.isCancelled {
                guard self.playbackToken == token, let current = self.buffer else { return }
                if current.drainedAndFinished {
                    self.finishPlayback(error: nil)
                    return
                }
                do { try await Task.sleep(for: .milliseconds(150)) }
                catch { return }
            }
        }
    }

    private func finishPlayback(error: String?) {
        teardown()
        if let error { playbackError = error }
    }

    private func teardown(deactivateSession: Bool = true) {
        playbackToken = nil
        playingID = nil
        completionTask?.cancel()
        completionTask = nil
        buffer?.cancel()
        buffer = nil
        if let engine {
            engine.stop()
            if let sourceNode { engine.detach(sourceNode) }
        }
        engine = nil
        sourceNode = nil
        removeObservers()
        if sessionActive {
            sessionActive = false
            if deactivateSession {
                try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            }
        }
    }

    private func installObservers(engine: AVAudioEngine) {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) {
            [weak self] notification in
            let raw = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            if raw.flatMap(AVAudioSession.InterruptionType.init(rawValue:)) == .began {
                Task { @MainActor in self?.stop(deactivateSession: false) }
            }
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) {
            [weak self] notification in
            let raw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            if raw.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:)) == .oldDeviceUnavailable {
                Task { @MainActor in self?.stop(deactivateSession: false) }
            }
        })
        observers.append(center.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) {
            [weak self] _ in
            Task { @MainActor in self?.stop(deactivateSession: false) }
        })
    }

    private func removeObservers() {
        let center = NotificationCenter.default
        for observer in observers { center.removeObserver(observer) }
        observers.removeAll()
    }
}
