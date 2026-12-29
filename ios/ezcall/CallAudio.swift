import AVFoundation
import Darwin
import Foundation
import os

#if EZCALL_LIBOPUS
private final class LibOpusDecoder {
    private let state: OpaquePointer
    // Reused between frames; the consumer copies into the jitter buffer before the next decode.
    private var scratch = [Float](repeating: 0, count: CallAudio.frameLength)

    init() throws {
        var error: Int32 = 0
        guard let state = opus_decoder_create(48_000, 1, &error) else { throw CallAudioError.codec }
        self.state = state
    }

    deinit { opus_decoder_destroy(state) }

    func decode(_ packet: Data, fec: Bool = false, _ consume: (UnsafeBufferPointer<Float>) -> Void) -> Bool {
        scratch.withUnsafeMutableBufferPointer { output -> Bool in
            guard let base = output.baseAddress else { return false }
            let capacity = Int32(output.count)
            let count = packet.withUnsafeBytes { bytes in
                opus_decode_float(state, bytes.bindMemory(to: UInt8.self).baseAddress, Int32(bytes.count),
                                  base, capacity, fec ? 1 : 0)
            }
            guard count == capacity else { return false }
            consume(UnsafeBufferPointer(start: base, count: output.count))
            return true
        }
    }

    // Opus packet-loss concealment continues the decoder's pitch/LPC history instead of inserting digital silence.
    func conceal(_ consume: (UnsafeBufferPointer<Float>) -> Void) -> Bool {
        scratch.withUnsafeMutableBufferPointer { output -> Bool in
            guard let base = output.baseAddress else { return false }
            let capacity = Int32(output.count)
            let count = opus_decode_float(state, nil, 0, base, capacity, 0)
            guard count == capacity else { return false }
            consume(UnsafeBufferPointer(start: base, count: output.count))
            return true
        }
    }
}
#endif

#if os(iOS)
enum RelayMicrophonePermission {
    case undetermined, denied, granted

    static var current: Self {
        if #available(iOS 17, *) {
            switch AVAudioApplication.shared.recordPermission {
            case .undetermined: return .undetermined
            case .granted: return .granted
            default: return .denied
            }
        }
        switch AVAudioSession.sharedInstance().recordPermission {
        case .undetermined: return .undetermined
        case .granted: return .granted
        default: return .denied
        }
    }

    static func request(_ completion: @escaping @Sendable (Bool) -> Void) {
        if #available(iOS 17, *) {
            AVAudioApplication.requestRecordPermission(completionHandler: completion)
        } else {
            AVAudioSession.sharedInstance().requestRecordPermission(completion)
        }
    }
}
#endif

enum CallAudioError: Error {
    case format, codec, microphone
}

/// Live audio for one call answered or placed from this iPhone. CallKit activates capture and playback.
final class CallAudio: @unchecked Sendable {
    static let sampleRate = 48_000.0
    static let frameLength = 960
    static let microphoneBudget: Duration = .milliseconds(160)
    // libopus encoding of 20 ms of zero PCM at 48 kHz mono.
    private static let opusSilence = Data([0xf8, 0xff, 0xfe])
    private static let logger = Logger(subsystem: "app.xcall.relay", category: "CallAudio")

    let uplink: Bool
    let senderDtmf: Bool
    let calibrating: Bool
    let downlinkCodec: String
    private let engine = AVAudioEngine()
    private let pcm: AVAudioFormat
    private let opus: AVAudioFormat
    private let decoder: AVAudioConverter?
    #if EZCALL_LIBOPUS
    private let libOpusDecoder: LibOpusDecoder?
    #endif
    private let encoder: AVAudioConverter?
    private let maxPacket: Int
    private let payloadLimit: Int
    private let pairFrames: Bool
    let lanPCM: Bool
    private let playback: OSAllocatedUnfairLock<Jitter>
    private let tones = OSAllocatedUnfairLock(initialState: ArraySlice<Float>())
    private let mute = OSAllocatedUnfairLock(initialState: false)
    private let captureActivation = OSAllocatedUnfairLock(initialState: Optional<UUID>.none)
    private let source: AVAudioSourceNode
    private let routeChanged: @Sendable (UUID) -> Void
    private let microphoneEvent: (@Sendable (Int?, ContinuousClock.Instant) -> Void)?
    private let send: @Sendable (Data, UUID, ContinuousClock.Instant) -> Void
    private var receiver: AudioSeal
    // Accessed under captureActivation by the microphone tap and muted CoC writes.
    private var sender: AudioSeal
    private var resampler: AVAudioConverter?
    private var lastMicrophoneTap: ContinuousClock.Instant?
    private var lastDownlinkSequence: UInt32?
    private var rawHistory: (sequence: UInt32, samples: [Float])?
    private var pending = [Float]()
    private var attached = false
    private var running = false
    private var observer: NSObjectProtocol?

    var muted: Bool {
        get { mute.withLockUnchecked { $0 } }
        set {
            mute.withLockUnchecked { $0 = newValue }
            if newValue {
                captureActivation.withLockUnchecked { _ in pending.removeAll(keepingCapacity: true) }
                tones.withLockUnchecked { $0 = [] }
            }
        }
    }

    func mutedCoCPacket() -> Data? {
        captureActivation.withLockUnchecked { activation in
            guard activation != nil, muted else { return nil }
            return try? sender.seal(Self.opusSilence)
        }
    }

    init(key: Data, uplink: Bool, payloadLimit: Int, pairFrames: Bool, lanPCM: Bool, senderDtmf: Bool, coc: Bool,
         directOpus: Bool = false,
         routeChanged: @escaping @Sendable (UUID) -> Void,
         calibrating: Bool = false,
         playbackSpeech: (@Sendable () -> Void)? = nil,
         microphoneEvent: (@Sendable (Int?, ContinuousClock.Instant) -> Void)? = nil,
         send: @escaping @Sendable (Data, UUID, ContinuousClock.Instant) -> Void) throws {
        guard let pcm = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: Self.sampleRate,
                                      channels: 1, interleaved: false) else { throw CallAudioError.format }
        var description = AudioStreamBasicDescription(
            mSampleRate: Self.sampleRate, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
            mFramesPerPacket: UInt32(Self.frameLength), mBytesPerFrame: 0, mChannelsPerFrame: 1,
            mBitsPerChannel: 0, mReserved: 0)
        guard let opus = AVAudioFormat(streamDescription: &description) else { throw CallAudioError.codec }
        #if EZCALL_LIBOPUS
        let nativeDecoder = directOpus && coc && !pairFrames ? try? LibOpusDecoder() : nil
        libOpusDecoder = nativeDecoder
        let usesLibOpus = nativeDecoder != nil
        #else
        let usesLibOpus = false
        #endif
        if usesLibOpus {
            decoder = nil
        } else {
            guard let converter = AVAudioConverter(from: opus, to: pcm) else { throw CallAudioError.codec }
            decoder = converter
        }
        downlinkCodec = usesLibOpus ? "libopus" : "system"
        var encoder: AVAudioConverter?
        if uplink {
            guard let made = AVAudioConverter(from: pcm, to: opus) else { throw CallAudioError.codec }
            // Leave room for variable-size frames within one encrypted Bluetooth write.
            let target = min(56_000, payloadLimit * 400 * 2 / 3)
            let rates = made.applicableEncodeBitRates?.map(\.intValue) ?? []
            made.bitRate = rates.filter { $0 <= target }.max() ?? target
            encoder = made
        }
        let playback = OSAllocatedUnfairLock(uncheckedState: Jitter(coc: coc))
        self.pcm = pcm
        self.opus = opus
        self.encoder = encoder
        self.maxPacket = max(encoder?.maximumOutputPacketSize ?? 0, 1_500)
        self.payloadLimit = payloadLimit
        self.pairFrames = pairFrames
        self.lanPCM = lanPCM
        self.uplink = uplink
        self.senderDtmf = senderDtmf
        self.calibrating = calibrating
        self.playback = playback
        self.routeChanged = routeChanged
        self.microphoneEvent = microphoneEvent
        self.send = send
        receiver = try AudioSeal(key: key)
        sender = try AudioSeal(key: key)
        let lastSpeechReport = OSAllocatedUnfairLock(initialState: Optional<ContinuousClock.Instant>.none)
        source = AVAudioSourceNode(format: pcm) { _, _, frameCount, bufferList in
            let buffers = UnsafeMutableAudioBufferListPointer(bufferList)
            guard let output = buffers.first?.mData?.assumingMemoryBound(to: Float.self) else { return noErr }
            playback.withLockUnchecked { $0.pull(output, Int(frameCount)) }
            if let playbackSpeech, frameCount > 0 {
                let now = ContinuousClock.now
                let shouldReport = lastSpeechReport.withLockUnchecked { last in
                    if let last, last.duration(to: now) < .seconds(1) { return false }
                    var energy: Float = 0
                    for index in 0..<Int(frameCount) { energy += output[index] * output[index] }
                    guard energy >= Float(frameCount) * 0.000054 else { return false }
                    last = now
                    return true
                }
                if shouldReport { playbackSpeech() }
            }
            return noErr
        }
    }

    /// Starts playback and capture. CallKit calls this once it activates the audio session.
    func start(activation: UUID, onMicrophoneReady: @escaping @Sendable () -> Void) throws {
        guard !running else { return }
        if uplink {
            let input = engine.inputNode
            if !input.isVoiceProcessingEnabled {
                // Some routes supply a usable mic even when the voice-processing unit cannot open.
                try? input.setVoiceProcessingEnabled(true)
            }
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else { throw CallAudioError.microphone }
            if format == pcm {
                resampler = nil
            } else {
                guard let converter = AVAudioConverter(from: format, to: pcm) else { throw CallAudioError.microphone }
                converter.primeMethod = .none
                resampler = converter
            }
            let firstTap = OSAllocatedUnfairLock(initialState: true)
            captureActivation.withLockUnchecked {
                pending.removeAll(keepingCapacity: true)
                lastMicrophoneTap = nil
                $0 = activation
            }
            input.installTap(onBus: 0, bufferSize: 480, format: format) { [weak self] buffer, time in
                guard let self, buffer.frameLength > 0 else { return }
                self.captureActivation.withLockUnchecked { current in
                    guard current == activation else { return }
                    self.capture(buffer, time: time, activation: activation) {
                        let first = firstTap.withLock {
                            let wasFirst = $0
                            $0 = false
                            return wasFirst
                        }
                        if first { onMicrophoneReady() }
                    }
                }
            }
        }
        if !attached {
            engine.attach(source)
            attached = true
        }
        engine.connect(source, to: engine.mainMixerNode, format: pcm)
        engine.prepare()
        do {
            try engine.start()
        } catch {
            if uplink { stopCapture() }
            throw error
        }
        running = true
        // Route changes stop the engine and can change the microphone format.
        observer = NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange,
                                                          object: engine, queue: nil) { [routeChanged] _ in
            routeChanged(activation)
        }
    }

    deinit { stop() }

    func stop() {
        tones.withLockUnchecked { $0 = [] }
        lastDownlinkSequence = nil
        rawHistory = nil
        guard running else { return }
        running = false
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        if uplink { stopCapture() }
        engine.stop()
        let (underruns, trims, quiet) = playback.withLockUnchecked { buffer in
            let stats = (buffer.underruns, buffer.trims, buffer.quietTrims)
            buffer.reset()
            return stats
        }
        if underruns > 0 || trims > 0 {
            Self.logger.info("Call playback underruns=\(underruns) buffer trims=\(trims) quiet trims=\(quiet)")
        }
    }

    private func stopCapture() {
        captureActivation.withLockUnchecked { $0 = nil }
        engine.inputNode.removeTap(onBus: 0)
    }

    /// Opens one authenticated packet from Android and queues its audio on the main thread.
    func receive(_ packet: Data, wifi: Bool) -> UInt32? {
        let raw = lanPCM && wifi
        if raw && packet.count != LANPCM.frameBytes + AudioSeal.overhead { return nil }
        guard let payload = receiver.open(packet) else { return nil }
        let sequence: UInt32 = packet.withUnsafeBytes { rawBytes in
            let bytes = rawBytes.bindMemory(to: UInt8.self)
            return (UInt32(bytes[1]) << 24) | (UInt32(bytes[2]) << 16) |
                (UInt32(bytes[3]) << 8) | UInt32(bytes[4])
        }
        if raw {
            guard var samples = LANPCM.decode(payload) else { return nil }
            lastDownlinkSequence = nil
            // Synthesize at most one lost 10 ms frame, outside the render lock.
            let previous = rawHistory
            rawHistory = (sequence, samples)
            var repairedNext = samples
            let repair = previous.flatMap { sequence == ($0.sequence &+ 2) ? LANPCM.bridge($0.samples, into: &repairedNext) : nil }
            playback.withLockUnchecked { buffer in
                buffer.setLowLatency(true)
                if let repair, buffer.canRepairPCM {
                    repair.withUnsafeBufferPointer { buffer.push($0, recovered: true) }
                    samples = repairedNext
                }
                samples.withUnsafeBufferPointer { buffer.push($0) }
            }
            return sequence
        }
        rawHistory = nil
        let missing = lastDownlinkSequence.map { last in
            sequence > last ? Int(min(sequence - last - 1, 2)) : 0
        } ?? 0
        let arrival = DispatchTime.now().uptimeNanoseconds / 1_000_000
        playback.withLockUnchecked { buffer in
            buffer.setLowLatency(false)
            buffer.observeArrival(ms: arrival, paired: pairFrames, lost: missing > 0)
        }
        if pairFrames {
            guard let (first, second) = AudioSeal.splitPair(payload) else { return nil }
            if missing > 0 { conceal(missing * 2) }
            let firstDecoded = decode(first)
            guard decode(second) || firstDecoded else { return nil }
            lastDownlinkSequence = sequence
        } else {
            if missing > 0 {
                if missing > 1 { conceal(missing - 1) }
                if !recover(payload) { conceal(1) }
            }
            guard decode(payload) else { return nil }
            lastDownlinkSequence = sequence
        }
        return sequence
    }

    private func recover(_ payload: Data) -> Bool {
        #if EZCALL_LIBOPUS
        guard let libOpusDecoder else { return false }
        return libOpusDecoder.decode(payload, fec: true) { samples in
            playback.withLockUnchecked { buffer in
                buffer.setLowLatency(false)
                buffer.push(samples, recovered: true)
            }
        }
        #else
        return false
        #endif
    }

    private func conceal(_ frames: Int) {
        #if EZCALL_LIBOPUS
        guard frames > 0, let libOpusDecoder else { return }
        for _ in 0..<frames {
            let pushed = libOpusDecoder.conceal { samples in
                playback.withLockUnchecked { buffer in
                    buffer.setLowLatency(false)
                    buffer.push(samples, recovered: true)
                }
            }
            if !pushed { break }
        }
        #endif
    }

    var playbackCounters: (underruns: Int, trims: Int) {
        playback.withLockUnchecked { ($0.underruns, $0.trims) }
    }

    private func decode(_ payload: Data) -> Bool {
        #if EZCALL_LIBOPUS
        if let libOpusDecoder {
            return libOpusDecoder.decode(payload) { frames in
                playback.withLockUnchecked { buffer in
                    buffer.setLowLatency(false)
                    buffer.push(frames)
                }
            }
        }
        #endif
        guard let decoder else { return false }
        let input = AVAudioCompressedBuffer(format: opus, packetCapacity: 1, maximumPacketSize: payload.count)
        payload.withUnsafeBytes { bytes in
            guard let base = bytes.baseAddress else { return }
            input.data.copyMemory(from: base, byteCount: payload.count)
        }
        input.byteLength = UInt32(payload.count)
        input.packetCount = 1
        input.packetDescriptions?.pointee = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(payload.count))
        guard let output = AVAudioPCMBuffer(pcmFormat: pcm, frameCapacity: AVAudioFrameCount(Self.frameLength * 6))
        else { return false }
        guard Self.convert(decoder, input, into: output), output.frameLength > 0,
              let channel = output.floatChannelData?[0] else { return false }
        let frames = UnsafeBufferPointer(start: channel, count: Int(output.frameLength))
        playback.withLockUnchecked { buffer in
            buffer.setLowLatency(false)
            buffer.push(frames)
        }
        return true
    }

    private func capture(_ buffer: AVAudioPCMBuffer, time: AVAudioTime, activation: UUID, onValidInput: () -> Void) {
        let now = ContinuousClock.now
        let samplesDuration = Double(buffer.frameLength) / buffer.format.sampleRate
        let age = time.isHostTimeValid && time.hostTime != 0
            ? Self.captureAge(now: AVAudioTime.seconds(forHostTime: mach_absolute_time()),
                              firstSample: AVAudioTime.seconds(forHostTime: time.hostTime), duration: samplesDuration)
            : .zero
        guard age < Self.microphoneBudget else {
            pending.removeAll(keepingCapacity: true)
            return
        }
        if let microphoneEvent {
            if let lastMicrophoneTap {
                let gap = lastMicrophoneTap.duration(to: now) - .seconds(samplesDuration)
                if gap >= .milliseconds(60) {
                    microphoneEvent(CallAudioReport.milliseconds(gap), now)
                }
            } else {
                microphoneEvent(nil, now)
            }
            lastMicrophoneTap = now
        }
        let samples: AVAudioPCMBuffer
        if let resampler {
            let capacity = AVAudioFrameCount(Double(buffer.frameLength) * Self.sampleRate / buffer.format.sampleRate) + 64
            guard let converted = AVAudioPCMBuffer(pcmFormat: pcm, frameCapacity: capacity),
                  Self.convert(resampler, buffer, into: converted) else { return }
            samples = converted
        } else {
            samples = buffer
        }
        guard samples.frameLength > 0, let channel = samples.floatChannelData?[0] else { return }
        onValidInput()
        guard !muted else {
            pending.removeAll(keepingCapacity: true)
            return
        }
        let frameLength = Self.frameLength
        pending.append(contentsOf: UnsafeBufferPointer(start: channel, count: Int(samples.frameLength)))
        var offset = 0
        while !muted && pending.count - offset >= frameLength {
            let end = offset + frameLength
            let frame = pending[offset..<end]
            if let packet = encode(frame), let sealed = try? sender.seal(packet) {
                send(sealed, activation, now.advanced(by: .zero - age))
            }
            offset = end
        }
        pending.removeFirst(offset)
    }

    static func captureAge(now: Double, firstSample: Double, duration: Double) -> Duration {
        .seconds(max(0, now - firstSample - duration))
    }

    func enqueueTone(_ digit: Character) -> Bool {
        guard running, uplink, !muted, let tone = Self.toneSamples(digit) else { return false }
        return tones.withLockUnchecked { queue in
            guard queue.count + tone.count <= tone.count * 12 else { return false }
            queue.append(contentsOf: tone)
            return true
        }
    }

    static func frequencies(_ digit: Character) -> (Double, Double)? {
        let keys = Array("123456789*0#")
        guard let index = keys.firstIndex(of: digit) else { return nil }
        return ([697.0, 770.0, 852.0, 941.0][index / 3], [1209.0, 1336.0, 1477.0][index % 3])
    }

    static func toneSamples(_ digit: Character) -> [Float]? {
        guard let (low, high) = frequencies(digit) else { return nil }
        let count = frameLength * 8
        var samples = [Float](repeating: 0, count: count + frameLength * 4)
        for i in 0..<count {
            let phase = 2 * Double.pi * Double(i) / sampleRate
            let fade = min(1, Double(min(i, count - 1 - i)) / 192)
            samples[i] = Float(0.055 * fade * (sin(low * phase) + sin(high * phase)))
        }
        return samples
    }

    private func encode(_ samples: ArraySlice<Float>) -> Data? {
        guard let encoder,
              let input = AVAudioPCMBuffer(pcmFormat: pcm, frameCapacity: AVAudioFrameCount(Self.frameLength)),
              let channel = input.floatChannelData?[0] else { return nil }
        input.frameLength = AVAudioFrameCount(Self.frameLength)
        samples.withUnsafeBufferPointer { values in
            guard let base = values.baseAddress else { return }
            channel.update(from: base, count: Self.frameLength)
        }
        mixTone(into: UnsafeMutableBufferPointer(start: channel, count: Self.frameLength))
        let output = AVAudioCompressedBuffer(format: opus, packetCapacity: 1, maximumPacketSize: maxPacket)
        guard Self.convert(encoder, input, into: output), output.packetCount > 0 else { return nil }
        let description = output.packetDescriptions?.pointee
        let size = description.map { Int($0.mDataByteSize) } ?? Int(output.byteLength)
        let start = Int(description?.mStartOffset ?? 0)
        guard size > 0, size <= payloadLimit, start >= 0, start <= Int(output.byteLength) - size else { return nil }
        return Data(bytes: output.data.advanced(by: start), count: size)
    }

    private func mixTone(into channel: UnsafeMutableBufferPointer<Float>) {
        tones.withLockUnchecked { queue in
            let count = min(channel.count, queue.count)
            guard count > 0, let destination = channel.baseAddress else { return }
            queue.withUnsafeBufferPointer { destination.update(from: $0.baseAddress!, count: count) }
            queue = count == queue.count ? [] : queue.dropFirst(count)
        }
    }

    // Feeds one buffer and leaves the converter ready for the next, which keeps codec and resampler state.
    private static func convert(_ converter: AVAudioConverter, _ input: AVAudioBuffer, into output: AVAudioBuffer) -> Bool {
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
        return status != .error && error == nil
    }
}

enum LANPCM {
    static let frameSamples = CallAudio.frameLength / 2
    static let frameBytes = frameSamples * 2
    static func bridge(_ previous: [Float], into next: inout [Float]) -> [Float]? {
        guard previous.count == frameSamples, next.count == frameSamples else { return nil }
        var best: Float = 0.75
        var period = 0
        for lag in stride(from: 120, through: frameSamples - 144, by: 2) {
            var xy: Float = 0, xx: Float = 0, yy: Float = 0
            for index in stride(from: frameSamples - 144, to: frameSamples, by: 4) {
                let x = previous[index], y = previous[index - lag]
                xy += x * y
                xx += x * x
                yy += y * y
            }
            guard xy > 0, min(xx, yy) > 0.001 else { continue }
            let score = xy * xy / (xx * yy)
            if score > best { best = score; period = lag }
        }
        guard period > 0 else { return nil }
        let start = frameSamples - period
        var output = [Float](repeating: 0, count: frameSamples)
        for index in output.indices {
            output[index] = previous[start + index % period] * (1 - 0.35 * Float(index) / Float(frameSamples))
        }
        for index in 0..<96 {
            let blend = Float(index + 1) / 96
            next[index] = next[index] * blend + previous[start + (frameSamples + index) % period] * 0.65 * (1 - blend)
        }
        return output
    }

    static func decode(_ data: Data) -> [Float]? {
        guard data.count == frameBytes else { return nil }
        return data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
            stride(from: 0, to: bytes.count, by: 2).map { offset in
                let bits = UInt16(bytes[offset]) | (UInt16(bytes[offset + 1]) << 8)
                return Float(Int16(bitPattern: bits)) / 32_768
            }
        }
    }
}

struct MicrophoneReadiness {
    private var activation: UUID?
    private var deadline: ContinuousClock.Instant?

    mutating func arm(_ activation: UUID, now: ContinuousClock.Instant = .now) -> ContinuousClock.Instant {
        self.activation = activation
        let next = deadline ?? now.advanced(by: .milliseconds(750))
        deadline = next
        return next
    }

    mutating func expire(_ activation: UUID, now: ContinuousClock.Instant = .now) -> Bool {
        guard self.activation == activation, let deadline, now >= deadline else { return false }
        self.deadline = nil
        return true
    }

    mutating func verify(_ activation: UUID) -> Bool {
        guard self.activation == activation else { return false }
        cancel(keepingDeadline: false)
        return true
    }

    mutating func cancel(keepingDeadline: Bool) {
        activation = nil
        if !keepingDeadline { deadline = nil }
    }
}

struct CallAudioReport {
    enum Event: String {
        case microphoneTapStarted = "microphone_tap_started"
        case microphoneTapLate = "microphone_tap_late"
        case microphoneMuted = "microphone_muted"
        case engineStarted = "engine_started"
        case engineStartFailed = "engine_start_failed"
        case microphoneInputTimedOut = "microphone_input_timeout"
        case sessionPaused = "session_paused"
        case routeChanged = "route_changed"
        case linkRecovering = "link_recovering"
        case audioResumed = "audio_resumed"
        case senderAudioActive = "sender_audio_active"
        case audioSetup = "audio_setup"
        case bluetoothWritePaused = "bluetooth_write_paused"
        case playout = "playout"
        case downlink = "downlink"
        case streamClosed = "stream_closed"
    }

    enum Transport: String {
        case gatt, l2cap, wifi, wifiPCM = "wifi_pcm"
    }

    private let timestamp: Date
    private let started: ContinuousClock.Instant
    private var events: [[String: Any]] = []
    private var bluetoothBlockedAt: ContinuousClock.Instant?
    private var queueBuckets = Array(repeating: 0, count: 201)
    private var queueCount = 0
    private var queueMaximum = 0
    private var lastSequence: UInt32?
    private var lastDownlinkArrival: ContinuousClock.Instant?
    private var downlinkSegment: (transport: Transport, packetMs: Int)?
    private var recoveryStartedAt: ContinuousClock.Instant?
    private var maxDownlinkGap = 0
    private var downlinkReceived = 0
    private var downlinkMissing = 0
    var encoded = 0
    var submitted = 0
    var expired = 0
    var overflow = 0
    var oversized = 0

    init(timestamp: Date = .now, started: ContinuousClock.Instant = .now) {
        self.timestamp = timestamp
        self.started = started
    }

    mutating func add(_ code: Event, at time: ContinuousClock.Instant = .now, details: [String: Any] = [:]) {
        if events.count == 50 { events.removeFirst() }
        var entry = details
        entry["code"] = code.rawValue
        entry["elapsed_ms"] = max(0, Self.milliseconds(started.duration(to: time)))
        events.append(entry)
    }

    mutating func bluetoothBlocked(at time: ContinuousClock.Instant) {
        if bluetoothBlockedAt == nil { bluetoothBlockedAt = time }
    }

    mutating func bluetoothWritable(at time: ContinuousClock.Instant = .now) {
        guard let blockedAt = bluetoothBlockedAt else { return }
        bluetoothBlockedAt = nil
        let gap = Self.milliseconds(blockedAt.duration(to: time))
        if gap >= 60 { add(.bluetoothWritePaused, at: time, details: ["duration_ms": gap]) }
    }

    mutating func recordUplinkQueue(from readyAt: ContinuousClock.Instant, to submittedAt: ContinuousClock.Instant) {
        let age = max(0, Self.milliseconds(readyAt.duration(to: submittedAt)))
        queueBuckets[min(age, queueBuckets.count - 1)] += 1
        queueCount += 1
        queueMaximum = max(queueMaximum, age)
    }

    mutating func beginRecovery(at now: ContinuousClock.Instant = .now) {
        guard recoveryStartedAt == nil else { return }
        finishDownlink(at: now)
        recoveryStartedAt = now
        add(.linkRecovering, at: now)
    }

    mutating func recordDownlink(_ sequence: UInt32, transport: Transport, packetMs: Int,
                                 at now: ContinuousClock.Instant = .now) {
        if let started = recoveryStartedAt {
            recoveryStartedAt = nil
            add(.audioResumed, at: now, details: ["transport": transport.rawValue,
                "duration_ms": Self.milliseconds(started.duration(to: now))])
        }
        if downlinkSegment?.transport != transport || downlinkSegment?.packetMs != packetMs {
            finishDownlink(at: now)
            downlinkSegment = (transport, packetMs)
        }
        if let lastSequence, sequence > lastSequence {
            downlinkMissing += Int(sequence - lastSequence - 1)
        }
        lastSequence = sequence
        if let lastDownlinkArrival {
            maxDownlinkGap = max(maxDownlinkGap, Self.milliseconds(lastDownlinkArrival.duration(to: now)))
        }
        lastDownlinkArrival = now
        downlinkReceived += 1
    }

    mutating func finishDownlink(at now: ContinuousClock.Instant = .now) {
        guard let (transport, packetMs) = downlinkSegment else { return }
        add(.downlink, at: now, details: ["transport": transport.rawValue, "packet_ms": packetMs,
                                "received": downlinkReceived, "missing": downlinkMissing,
                                "missing_audio_ms": downlinkMissing * packetMs, "max_arrival_gap_ms": maxDownlinkGap])
        downlinkReceived = 0
        downlinkMissing = 0
        downlinkSegment = nil
        lastSequence = nil
        lastDownlinkArrival = nil
        maxDownlinkGap = 0
    }

    private var uplinkQueueP95: Int {
        guard queueCount > 0 else { return 0 }
        let rank = (queueCount * 95 + 99) / 100
        var accumulated = 0
        return queueBuckets.firstIndex {
            accumulated += $0
            return accumulated >= rank
        } ?? queueBuckets.count - 1
    }

    var diagnostics: [String: Any] {
        let p95 = uplinkQueueP95
        return [
            "started_at_ms": Int64(timestamp.timeIntervalSince1970 * 1000),
            "events": events.sorted { ($0["elapsed_ms"] as? Int ?? 0) < ($1["elapsed_ms"] as? Int ?? 0) },
            "uplink": ["encoded": encoded, "submitted": submitted, "expired": expired,
                       "overflow": overflow, "oversized": oversized, "queue_samples": queueCount,
                       "queue_p95_ms": p95, "queue_p95_capped": p95 == queueBuckets.count - 1,
                       "queue_max_ms": queueMaximum] as [String: Any]
        ]
    }

    static func milliseconds(_ duration: Duration) -> Int {
        let (seconds, attoseconds) = duration.components
        return Int(seconds * 1_000 + attoseconds / 1_000_000_000_000_000)
    }
}

// Jitter buffer between network arrivals and the audio render thread.
struct Jitter {
    private static let fadeLength = 240
    private static let stableLength = CallAudio.frameLength * 150
    // Keep Bluetooth bursts from delaying live speech after the link recovers.
    private static let cocStartFrames = 4
    private static let cocMaxFrames = 7

    private var samples = [Float]()
    private var head = 0
    private var lowLatency = false
    private var sinceQuietTrim = 0
    private var lastArrival: UInt64?
    private(set) var jitterMs = 0
    private let coc: Bool
    private var start: Int
    private var primed = false
    private var stable = 0
    private var needsFade = false
    private var lastSample: Float = 0
    private var fadeFrom: Float = 0
    private var fadeRemaining = 0
    private(set) var underruns = 0
    private(set) var trims = 0
    private(set) var quietTrims = 0

    init(coc: Bool = false) {
        self.coc = coc
        start = CallAudio.frameLength * (coc ? Self.cocStartFrames : 3)
    }

    private var count: Int { samples.count - head }
    var canRepairPCM: Bool { lowLatency && count > 0 && count + 2 * frameLength <= limit }
    private var frameLength: Int { lowLatency ? LANPCM.frameSamples : CallAudio.frameLength }
    // Wi-Fi power saving delivers 10 ms PCM frames in bursts of up to about 100 ms; a 60 ms ceiling dropped audio
    // several times a minute on a real call (underruns and trims), so Wi-Fi keeps up to 120 ms.
    private var minimum: Int { frameLength * (lowLatency ? 4 : coc ? Self.cocStartFrames : 3) }
    private var maximum: Int { frameLength * (lowLatency ? 12 : coc ? Self.cocMaxFrames : 6) }
    private var limit: Int { frameLength * (lowLatency ? 16 : 9) }

    mutating func reset() { self = Jitter(coc: coc) }

    mutating func setLowLatency(_ enabled: Bool) {
        guard enabled != lowLatency else { return }
        lowLatency = enabled
        sinceQuietTrim = 0
        lastArrival = nil
        jitterMs = 0
        samples.removeAll(keepingCapacity: true)
        head = 0
        start = minimum
        primed = false
        stable = 0
    }

    // A paired delivery has one timestamp, even though it produces two decoded frames.
    // Hold on to the extra reserve during a burst, then decay the peak as packets recover.
    mutating func observeArrival(ms: UInt64, paired: Bool, lost: Bool) {
        defer { lastArrival = ms }
        guard let lastArrival, ms >= lastArrival else { return }
        let interval = paired ? 40 : 20
        let deviation = abs(Int(min(ms - lastArrival, 120)) - interval)
        jitterMs = lost ? 80 : max(jitterMs * 7 / 8, min(80, deviation))
        if lost { sinceQuietTrim = 0 }
    }

    mutating func push(_ frames: UnsafeBufferPointer<Float>, recovered: Bool = false) {
        if head >= 48_000 {
            samples.removeFirst(head)
            head = 0
        }
        // Recover 20 ms of drift during a pause, at most once per 300 ms of
        // playback. Keep a complete reserve, even on a burst of paired packets.
        if primed && !lowLatency && !recovered && jitterMs <= 12 && frames.count == frameLength && count >= start &&
            sinceQuietTrim >= 15 * frameLength && frames.allSatisfy({ abs($0) <= 0.003 }) {
            sinceQuietTrim = 0
            quietTrims += 1
            trims += 1
            return
        }
        samples.append(contentsOf: frames)
        // A burst after a Bluetooth stall or clock drift would otherwise grow the delay.
        if count > limit {
            head = samples.count - start
            needsFade = true
            trims += 1
        }
    }

    mutating func pull(_ output: UnsafeMutablePointer<Float>, _ frames: Int) {
        guard frames > 0 else { return }
        // Reserve an extra packet on a jittery link only while priming.
        let reserve = !lowLatency && jitterMs > 12 ? min(maximum, start + frameLength) : start
        let playing = primed || count >= reserve
        var written = 0
        if playing {
            if !primed || needsFade { beginFade() }
            needsFade = false
            written = min(frames, count)
            if written > 0 {
                samples.withUnsafeBufferPointer { values in
                    if let base = values.baseAddress { output.update(from: base + head, count: written) }
                }
                head += written
                applyFade(to: output, count: written)
            }
        }
        if written < frames {
            let tail = output + written
            let remaining = frames - written
            tail.update(repeating: 0, count: remaining)
            if playing {
                start = min(start + frameLength, maximum)
                stable = 0
                underruns += 1
                sinceQuietTrim = 0
                beginFade()
            }
            applyFade(to: tail, count: remaining)
        } else {
            sinceQuietTrim = min(15 * frameLength, sinceQuietTrim + written)
            stable += written
            if stable >= Self.stableLength {
                stable = 0
                start = max(minimum, start - frameLength)
                if lowLatency && count > start + frameLength {
                    head = samples.count - start
                    needsFade = true
                    trims += 1
                }
            }
        }
        primed = playing && written == frames
    }

    private mutating func beginFade() {
        fadeFrom = lastSample
        fadeRemaining = Self.fadeLength
    }

    private mutating func applyFade(to output: UnsafeMutablePointer<Float>, count: Int) {
        for index in 0..<min(count, fadeRemaining) {
            fadeRemaining -= 1
            let weight = Float(fadeRemaining) / Float(Self.fadeLength)
            output[index] += (fadeFrom - output[index]) * weight
        }
        lastSample = output[count - 1]
    }
}
