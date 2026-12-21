import AVFoundation
import Combine
import Darwin
import Foundation

enum RecordingPlaybackError: Error {
    case format
    case codec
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
    /// Decrypts the local chunked file and decodes Ogg Opus in bounded memory. Never stores plaintext on disk,
    /// though decrypted chunks, decoded samples and Opus internal state are not zeroized on release.
    /// Supports the Sender's mono 48 kHz Ogg/Opus format: OpusHead pre-skip is applied, while Ogg granule
    /// positions and EOS-granule end trimming are intentionally not interpreted (full packets are played).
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
    private var callBlocksPlayback = false

    /// RecordingsView calls this from relay.phoneCall, relay.activeCall and relay.callAudioActive changes.
    func updateCallState(active: Bool) {
        callBlocksPlayback = active
        if active { stop() }
    }

    func toggle(_ id: String) {
        if playingID == id {
            stop()
        } else {
            start(id)
        }
    }

    func stop() {
        teardown()
    }

    func start(_ id: String) {
        teardown()
        playbackError = nil
        guard !callBlocksPlayback else { return }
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
            deactivateSessionIfOwned()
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

    private func teardown() {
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
        deactivateSessionIfOwned()
    }

    /// Never deactivates the shared AVAudioSession while a relay call owns call audio.
    private func deactivateSessionIfOwned() {
        guard sessionActive else { return }
        sessionActive = false
        guard !callBlocksPlayback else { return }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func installObservers(engine: AVAudioEngine) {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) {
            [weak self] notification in
            let raw = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            if raw.flatMap(AVAudioSession.InterruptionType.init(rawValue:)) == .began {
                Task { @MainActor in self?.stop() }
            }
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) {
            [weak self] notification in
            let raw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            if raw.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:)) == .oldDeviceUnavailable {
                Task { @MainActor in self?.stop() }
            }
        })
        observers.append(center.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) {
            [weak self] _ in
            Task { @MainActor in self?.stop() }
        })
    }

    private func removeObservers() {
        let center = NotificationCenter.default
        for observer in observers { center.removeObserver(observer) }
        observers.removeAll()
    }
}
