package app.ezcall.android

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * Records both directions of a relayed call on the Sending phone.
 *
 * Audio frames arrive from the call-audio threads and are only offered to bounded queues, so the
 * live call path never blocks or allocates a file operation. A low-priority worker mixes downlink
 * and Receiver uplink in 20 ms frames, encodes Opus at ~32 kbps, and writes the chunk-encrypted
 * Ogg/Opus recording on a background thread. If the worker falls behind, recording frames are
 * dropped and the call stays untouched.
 */
internal class CallRecorder(
    context: Context,
    private val store: RecordingStore = RecordingStore.get(context),
    private val encoderFactory: () -> Opus.CallEncoder? = {
        NativeCallOpus.openEncoderOrNull(RECORDING_PACKET_LIMIT)
            ?: runCatching { Opus.Encoder(RECORDING_PACKET_LIMIT) }.getOrNull()
    },
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
    private val onState: (Status) -> Unit = {},
) : CallAudio.PcmTap {
    sealed interface Status {
        data class Recording(val meta: RecordingMeta) : Status
        data class Finished(val meta: RecordingMeta?) : Status
        data class Failed(val message: String) : Status
    }

    private val lock = Any()
    private val halves = CallRecordingPcm.Halves()
    @Volatile private var session: Session? = null

    val activeCallId: String? get() = session?.takeIf { !it.stopping }?.callId
    val activeRecordingId: String? get() = session?.takeIf { !it.stopping }?.recordingId

    /** Starts recording [callId]. Returns false if a recording is already active or setup fails. */
    fun start(callId: String, number: String, name: String?, direction: String?, sim: Int?): RecordingMeta? {
        synchronized(lock) {
            if (session != null) return null
            val encoder = runCatching { encoderFactory() }.getOrNull() ?: return null
            val active = try {
                store.create(callId, number, name, direction, sim)
            } catch (error: Throwable) {
                runCatching { encoder.release() }
                return null
            }
            val current = Session(active, encoder)
            session = current
            halves.clear()
            current.thread.start()
            return current.active.meta
        }
    }

    fun stop(callId: String? = null, waitMs: Long = 0L): Boolean {
        val current: Session
        synchronized(lock) {
            val active = session ?: return false
            if (callId != null && active.callId != callId) return false
            if (active.stopping) return false
            active.stopping = true
            current = active
        }
        LockSupport.unpark(current.thread)
        if (waitMs > 0) {
            runCatching { current.thread.join(waitMs) }
        }
        return true
    }

    fun close() {
        stop(waitMs = 1_000L)
    }

    override fun downlink(pcm: ByteArray) {
        val current = session ?: return
        if (current.stopping) return
        val frame = when (pcm.size) {
            Opus.FRAME_BYTES -> pcm
            LanPcm.FRAME_BYTES -> halves.push(pcm) ?: return
            else -> return
        }
        if (!current.downlink.offer(frame)) current.droppedDownlink.incrementAndGet()
    }

    override fun uplink(pcm: ByteArray) {
        val current = session ?: return
        if (current.stopping || pcm.size != Opus.FRAME_BYTES) return
        if (!current.uplink.offer(pcm)) current.droppedUplink.incrementAndGet()
    }

    private inner class Session(
        val active: RecordingStore.ActiveRecording,
        val encoder: Opus.CallEncoder,
    ) : Runnable {
        val callId get() = active.meta.callId
        val recordingId get() = active.id
        val downlink = ArrayBlockingQueue<ByteArray>(QUEUE_FRAMES)
        val uplink = ArrayBlockingQueue<ByteArray>(QUEUE_FRAMES)
        val droppedDownlink = AtomicLong()
        val droppedUplink = AtomicLong()
        val mixed = ByteArray(CallRecordingPcm.FRAME_BYTES)
        @Volatile var stopping = false
        var encodedPackets = 0L
        val thread = Thread(this, "ezcall-recording").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }

        override fun run() {
            var failure: Throwable? = null
            try {
                var next = elapsed()
                while (!stopping) {
                    val now = elapsed()
                    val remaining = next - now
                    if (remaining > 0) {
                        LockSupport.parkNanos(remaining * 1_000_000L)
                        if (stopping) break
                        continue
                    }
                    if (now - next > MAX_LAG_MS) next = now
                    var caughtUp = 0
                    while (!stopping) {
                        val down = downlink.poll()
                        val up = uplink.poll()
                        if (down != null || up != null || !stopping) {
                            CallRecordingPcm.mix(down, up, mixed)
                            val packets = encoder.encode(mixed) ?: emptyList()
                            for (packet in packets) {
                                active.ogg.writePacket(packet)
                                encodedPackets++
                            }
                        }
                        next += FRAME_MS
                        caughtUp++
                        if (elapsed() < next || caughtUp >= MAX_CATCHUP_FRAMES) break
                    }
                }
            } catch (error: Throwable) {
                failure = error
            } finally {
                val meta = finalizeRecording(failure)
                synchronized(lock) { if (session === this) session = null }
                onState(if (failure != null && meta == null) Status.Failed("Recording failed") else Status.Finished(meta))
            }
        }

        private fun finalizeRecording(failure: Throwable?): RecordingMeta? {
            return try {
                if (failure != null) {
                    active.ogg.finish()
                    active.encrypted.close()
                    store.abort(active)
                    null
                } else if (encodedPackets == 0L) {
                    store.abort(active)
                    null
                } else {
                    store.finish(active, encodedPackets * FRAME_MS)
                }
            } catch (_: Throwable) {
                runCatching { store.abort(active) }
                null
            } finally {
                runCatching { encoder.release() }
                if (droppedDownlink.get() + droppedUplink.get() > 0) {
                    android.util.Log.i("EzcallRelay", "Recording dropped frames: down=${droppedDownlink.get()} up=${droppedUplink.get()}")
                }
            }
        }
    }

    companion object {
        private const val RECORDING_PACKET_LIMIT = 120 // ~32 kbps mono voice in the Opus encoder
        private const val FRAME_MS = 20L
        private const val QUEUE_FRAMES = 100
        private const val MAX_LAG_MS = 500L
        private const val MAX_CATCHUP_FRAMES = 5
    }
}
