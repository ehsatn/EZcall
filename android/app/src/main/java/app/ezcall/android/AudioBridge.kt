package app.ezcall.android

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Queue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

// Loopback protocol between the relay and the call audio component that runs as the shell user.
// Both sides prove the shared token before any audio flows. Messages are type, 16-bit length, payload.
internal object AudioBridge {
    val VERSION = when {
        HanoferAudio.matchesDevice() -> 69
        legacyRecorderSdk() -> if (SenderFirmware.profile(android.os.Build.MODEL, android.os.Build.VERSION.INCREMENTAL)
            .retryRecorderPort(android.os.Build.VERSION.SDK_INT)) 86 else 77
        A22CallAudio.device() -> when (android.os.Build.MODEL) {
            "SM-N950F" -> 87
            "SM-A045F" -> 83
            else -> 82
        }
        A32CallAudio.device() -> 89
        else -> when (SenderFirmware.profile(android.os.Build.MODEL.orEmpty(), android.os.Build.VERSION.INCREMENTAL.orEmpty())) {
            SenderFirmware.GALAXY_A05_DZL1_AUDIO -> 79
            SenderFirmware.REDMI_OCEAN_AUDIO -> 84
            SenderFirmware.GALAXY_A54_AUDIO -> 81
            SenderFirmware.MOTO_Z2_AUDIO, SenderFirmware.OPPO_A77_AUDIO, SenderFirmware.HONOR_RMO_AUDIO -> 88
            SenderFirmware.NOKIA_61_PL2_AUDIO -> 75
            SenderFirmware.GALAXY_A14_AUDIO -> 74
            SenderFirmware.NOTHING_PHONE_2A_CALIBRATION -> 71
            // Earlier helpers must restart to open capture after minimum volume is applied.
            else -> 73
        }
    }
    const val HANDSET_ISOLATION_FAILED = "Android couldn't keep audio off the sending phone."
    const val TELEPHONY_AUDIO_UNAVAILABLE = "Android doesn't expose the call audio route on this phone."
    const val SAMPLE_RATE = Opus.SAMPLE_RATE
    const val FRAME_SAMPLES = Opus.FRAME_SAMPLES
    const val FRAME_BYTES = Opus.FRAME_BYTES
    const val LIVE_QUEUE_FRAMES = 5
    private const val WIFI_UPLINK_QUEUE_FRAMES = 9
    const val FRAME_MS = FRAME_SAMPLES * 1000L / SAMPLE_RATE
    const val LIVE_QUEUE_MS = LIVE_QUEUE_FRAMES * FRAME_MS

    const val HELLO = 0x01
    const val SERVER_HELLO = 0x02
    const val AUTH = 0x03
    const val START = 0x10
    const val STARTED = 0x11
    const val STOP = 0x12
    const val RESTORE_HANDSET: Byte = 1
    const val RECEIVER_READY = 0x13
    const val SILENCE_HANDSET_ON_PAUSE: Byte = 1
    const val ROUTE_ACTIVE = 0x16
    const val ROUTE_FAILED = 0x17
    const val START_CALIBRATION = 0x18
    const val START_ACOUSTIC = 0x19
    const val START_DIGITAL = 0x1a
    const val PCM = 0x20
    const val DTMF = 0x21
    const val WIFI_UPLINK_PCM = 0x22
    const val DTMF_DIGITS = "123456789*0#"
    const val ERROR = 0x30
    const val UPLINK_CHECK = 0x31
    const val AUDIO_EVIDENCE = 0x32
    const val SHUTDOWN = 0x40
    const val DIAGNOSE = 0x50
    const val DIAGNOSTICS = 0x51
    const val NETWORK = 0x52
    const val CALL_PROGRESS = 0x53
    const val RADIO = 0x54
    const val END_FOREGROUND = 0x55

    fun validEndRequest(expected: Int, actual: Int, ageMs: Long) =
        expected in 1..2 && expected == actual && ageMs in 0L..750L

    // SERVER_HELLO capability bits.
    const val CAN_INJECT = 1
    const val CAN_CONTROL_NETWORK = 2
    const val CAN_CONTROL_RADIO = 4
    // STARTED bits.
    const val DOWNLINK = 1
    const val UPLINK = 2
    // UPLINK_CHECK payload: result, audio mode, observed direct telephony paths.
    const val CHECK_REACHED = 1
    const val CHECK_ACOUSTIC = 4
    const val CHECK_DIGITAL_LOCAL = 5
    const val CHECK_DIGITAL_REMOTE = 6
    const val CHECK_UNKNOWN = 3 // 2 meant "not reached" before 0.1.26; uplink capture can't prove that.
    const val MODE_REDIRECT = 1
    const val MODE_IN_CALL = 2
    const val MAX_TEXT = 8_000

    private const val SERVER_LABEL = "xcall-audio/v1/server"
    private const val CLIENT_LABEL = "xcall-audio/v1/client"
    private const val MAX_PAYLOAD = 8_192
    private const val DTMF_TONE_SAMPLES = FRAME_SAMPLES * 8

    // A nonzero minimum is still audible. Only accept Android's mute flag for isolation.
    fun playbackState(muted: Boolean, volume: Int, minimum: Int) = when {
        muted -> "muted"
        volume == minimum -> "minimum"
        else -> "audible"
    }

    fun restoreCallVolume(saved: Int, current: Int, minimum: Int) =
        saved.takeIf { current == minimum && saved > minimum }

    fun stopRestoresHandset(payload: ByteArray): Boolean {
        val restore = payload.singleOrNull() == RESTORE_HANDSET
        require(payload.isEmpty() || restore)
        return restore
    }

    fun pauseKeepsHandsetSilent(readiness: Int, payload: ByteArray): Boolean {
        val keepSilent = readiness == 0 && payload.singleOrNull() == SILENCE_HANDSET_ON_PAUSE
        require(payload.isEmpty() || keepSilent)
        return keepSilent
    }
    private const val DTMF_COMPONENT_PEAK = 1_802
    private val random = SecureRandom()

    // Stream IDs fence replies from a previous helper attempt. Readiness IDs fence route reactivation.
    fun tagged(id: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(Int.SIZE_BYTES + payload.size).putInt(id).put(payload).array()

    fun untag(payload: ByteArray): Pair<Int, ByteArray>? {
        if (payload.size < Int.SIZE_BYTES) return null
        val buffer = ByteBuffer.wrap(payload)
        val id = buffer.int
        if (id < 0) return null
        return id to ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    internal fun telephonyAudioUnavailable(interceptable: Boolean?, mode: Int?, hasOutput: Boolean?) =
        interceptable == false && mode == MODE_IN_CALL && hasOutput == false

    internal data class CallStart(val mode: Int, val fastCapture: Boolean, val isolateHandset: Boolean,
                                  val micTrial: Boolean = false, val method: HandsetMethod = HandsetMethod.DEFAULT,
                                  val sim: SimPath = SimPath.SYSTEM, val monitorRate: Boolean = false) {
        // The Android 12 direct route requires root and full handset isolation.
        fun android12Direct(uid: Int): CallStart? {
            if (uid != 0 || mode != MODE_IN_CALL || sim != SimPath.SYSTEM || method.reduced || micTrial) return null
            return copy(isolateHandset = true, method = HandsetMethod.MUTE, sim = SimPath.BOTH)
        }

        // A recorder supplies only the downlink. The uplink must target a verified SIM port.
        fun recorderRoute(sdk: Int, uid: Int): CallStart? {
            if (!legacyRecorderSdk(sdk) || uid != 2000 && !(sdk == 30 && uid == 0)) return null
            if (mode != MODE_IN_CALL || sim != SimPath.SYSTEM || method.reduced || micTrial) return null
            return copy(isolateHandset = true, method = HandsetMethod.MUTE, sim = SimPath.TX)
        }

        fun allowsAcoustic(isolationSupported: Boolean) =
            isolationSupported && isolateHandset && !micTrial && method == HandsetMethod.MUTE

        fun allowsMicTrial(calibration: Boolean, isolationSupported: Boolean) =
            micTrial && calibration && isolationSupported && isolateHandset && mode == MODE_IN_CALL

        fun encode(): ByteArray {
            val flags = (if (fastCapture) 1 else 0) or (if (isolateHandset) 2 else 0) or (if (micTrial) 4 else 0) or
                (method.wire shl 3) or ((sim.wire and 3) shl 5) or (if (monitorRate) 128 else 0)
            // The original two bits are full. Keep bit 7 reserved for the rate monitor.
            if (sim.wire >= 4) return byteArrayOf(mode.toByte(), flags.toByte(), (sim.wire ushr 2).toByte())
            return if (flags == 0) byteArrayOf(mode.toByte()) else byteArrayOf(mode.toByte(), flags.toByte())
        }

        companion object {
            fun decode(payload: ByteArray): CallStart? {
                if (payload.size !in 1..3) return null
                val mode = payload[0].toInt()
                if (mode != MODE_IN_CALL && mode != MODE_REDIRECT) return null
                val flags = payload.getOrNull(1)?.toInt() ?: 0
                val high = if (payload.size == 3) payload[2].toInt().takeIf { it == 1 } ?: return null else 0
                val wire = (high shl 2) or (flags ushr 5 and 3)
                val sim = SimPath.entries.firstOrNull { it.wire == wire } ?: return null
                val method = HandsetMethod.entries.firstOrNull { it.wire == (flags ushr 3 and 3) } ?: return null
                if (!sim.allowed(mode == MODE_IN_CALL, method)) return null
                val isolate = flags and 2 != 0
                val trial = flags and 4 != 0
                if (trial && (!isolate || mode != MODE_IN_CALL || method != HandsetMethod.DEFAULT)) return null
                if (method != HandsetMethod.DEFAULT && !isolate || method.reduced && mode != MODE_IN_CALL) return null
                return CallStart(mode, flags and 1 != 0, isolate, trial, method, sim, flags and 128 != 0)
            }
        }
    }

    private fun dtmfEnvelope(sample: Int) =
        minOf(1.0, minOf(sample, DTMF_TONE_SAMPLES - 1 - sample) / (SAMPLE_RATE * 0.004))

    fun dtmfPcm(digit: Char): ByteArray {
        val index = DTMF_DIGITS.indexOf(digit)
        require(index >= 0)
        val low = intArrayOf(697, 770, 852, 941)[index / 3]
        val high = intArrayOf(1209, 1336, 1477)[index % 3]
        val pcm = ByteArray(FRAME_BYTES * 12)
        for (sample in 0 until DTMF_TONE_SAMPLES) {
            val phase = 2 * PI * sample / SAMPLE_RATE
            val value = (DTMF_COMPONENT_PEAK * dtmfEnvelope(sample) * (sin(low * phase) + sin(high * phase))).toInt()
            pcm[2 * sample] = value.toByte()
            pcm[2 * sample + 1] = (value shr 8).toByte()
        }
        return pcm
    }

    fun mixDtmf(pcm: ByteArray, tone: ByteArray, offset: Int) {
        val voice = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val signal = ByteBuffer.wrap(tone).order(ByteOrder.LITTLE_ENDIAN)
        val end = minOf(offset + pcm.size, DTMF_TONE_SAMPLES * 2)
        for (position in offset until end step 2) {
            // Fade in just enough microphone headroom to keep the tone from clipping.
            val gain = 1 - dtmfEnvelope(position / 2) * (2.0 * DTMF_COMPONENT_PEAK / Short.MAX_VALUE)
            val index = position - offset
            val mixed = (voice.getShort(index) * gain).toInt() + signal.getShort(position)
            voice.putShort(index, mixed.toShort())
        }
    }

    class QueuedPcm(val bytes: ByteArray, val queuedAt: Long, val wifi: Boolean = false)

    class UplinkFrames {
        private var tail: QueuedPcm? = null

        fun append(pcm: ByteArray, receivedAt: Long, now: Long): List<ByteArray> {
            val prefix = tail?.takeIf { now - it.queuedAt < LIVE_QUEUE_MS }
            val bytes = if (prefix == null) pcm else prefix.bytes + pcm
            val frames = bytes.size / FRAME_BYTES
            val used = frames * FRAME_BYTES
            tail = if (used == bytes.size) null else {
                val tailAt = if (used == 0) prefix?.queuedAt ?: receivedAt else receivedAt
                QueuedPcm(bytes.copyOfRange(used, bytes.size), tailAt)
            }
            if (bytes.size == FRAME_BYTES) return listOf(bytes)
            return List(frames) { index ->
                val start = index * FRAME_BYTES
                bytes.copyOfRange(start, start + FRAME_BYTES)
            }
        }

        fun clear() {
            tail = null
        }
    }

    fun uplinkQueueFrames(wifi: Boolean, extraBluetoothFrames: Int, burstFrames: Int = 0) =
        burstFrames + (if (wifi) WIFI_UPLINK_QUEUE_FRAMES else LIVE_QUEUE_FRAMES + extraBluetoothFrames)

    class UplinkPcm(private val extraBufferFrames: Int = 0, private val hanofer: Boolean = false,
                    private val burstFrames: Int = 0) {
        var queueMs = 0L
            private set
        var playedFrames = 0
            private set
        val awaitingSpeech get() = buffering
        private val gap = ByteArray(FRAME_BYTES)
        private val fade = SAMPLE_RATE / 250
        private var lastSample = 0
        private var fadeIn = fade
        private var buffering = true
        private var consecutiveMissing = 0
        private var gain = 2f
        var expiredFrames = 0
            private set
        var trimmedFrames = 0
            private set

        private fun nearSilence(frame: ByteArray): Boolean {
            if (frame.size != FRAME_BYTES) return false
            for (i in frame.indices step 2) {
                val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
                if (sample !in -32..32) return false
            }
            return true
        }

        fun poll(queue: Queue<QueuedPcm>, now: Long): ByteArray? {
            // Only fresh speech can count toward the startup reserve after a stall.
            while (true) {
                val head = queue.peek() ?: break
                if (now - head.queuedAt < uplinkQueueFrames(head.wifi, extraBufferFrames, burstFrames) * FRAME_MS) break
                if (queue.remove(head)) expiredFrames++
            }
            // Refill before playing so brief uneven arrivals do not immediately become silence.
            val reserveFrames = when {
                queue.peek()?.wifi == true -> BUFFER_FRAMES + 2
                hanofer -> 2
                else -> BUFFER_FRAMES + extraBufferFrames
            }
            if (buffering && queue.size < reserveFrames) return null
            // Recover at most one frame of accumulated delay without shrinking the jitter reserve.
            // A fresh Wi-Fi burst alone is not backlog. Never trim voiced or partial frames.
            if (!buffering && queue.size > reserveFrames) {
                val oldest = queue.peek()
                if (oldest != null && now - oldest.queuedAt >= reserveFrames * FRAME_MS &&
                    nearSilence(oldest.bytes) && queue.remove(oldest)) trimmedFrames++
            }
            val pcm = queue.poll()
            if (pcm != null) {
                if (hanofer) {
                    queueMs += (now - pcm.queuedAt).coerceAtLeast(0)
                    playedFrames++
                }
                consecutiveMissing = 0
                buffering = false
            } else if (++consecutiveMissing == BUFFER_FRAMES) {
                // Resume directly after a short gap. Refill the reserve only during a sustained gap.
                buffering = true
            }
            return pcm?.bytes
        }

        fun frame(pcm: ByteArray?, boost: Boolean = false): ByteArray {
            if (pcm == null) {
                // Keep the track fed and taper the last microphone sample into silence.
                gap.fill(0)
                if (lastSample != 0) {
                    val samples = ByteBuffer.wrap(gap).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    for (i in 0 until fade) samples.put(i, (lastSample * (fade - i - 1) / fade).toShort())
                }
                lastSample = 0
                fadeIn = 0
                return gap
            }
            val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            if (boost) {
                var peak = 1
                for (i in 0 until samples.limit()) peak = maxOf(peak, abs(samples[i].toInt()))
                // shortcut: cap gain at +6 dB, calibrate further only with real-call measurements.
                val peakLimitedGain = maxOf(1f, 30_000f / peak)
                gain = minOf(2f, peakLimitedGain, gain + 0.2f)
                for (i in 0 until samples.limit()) samples.put(i, (samples[i] * gain).toInt().toShort())
            }
            for (i in 0 until minOf(samples.limit(), fade - fadeIn)) {
                fadeIn++
                samples.put(i, (samples[i] * fadeIn / fade).toShort())
            }
            lastSample = samples[samples.limit() - 1].toInt()
            return pcm
        }

        private companion object {
            const val BUFFER_FRAMES = 3
        }
    }

    fun nonce(): ByteArray = ByteArray(16).also(random::nextBytes)

    fun serverProof(token: ByteArray, client: ByteArray, server: ByteArray) =
        Wire.hmac(token, SERVER_LABEL.toByteArray() + client + server)

    fun clientProof(token: ByteArray, client: ByteArray, server: ByteArray) =
        Wire.hmac(token, CLIENT_LABEL.toByteArray() + client + server)

    fun matches(expected: ByteArray, actual: ByteArray) = MessageDigest.isEqual(expected, actual)

    fun write(output: DataOutputStream, type: Int, payload: ByteArray = ByteArray(0)) {
        require(payload.size <= MAX_PAYLOAD)
        synchronized(output) {
            output.writeByte(type)
            output.writeShort(payload.size)
            output.write(payload)
            output.flush()
        }
    }

    fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val type = input.readUnsignedByte()
        val size = input.readUnsignedShort()
        require(size <= MAX_PAYLOAD)
        return type to ByteArray(size).also(input::readFully)
    }
}
