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
 * live call path performs no file I/O or storage waits; it still performs bounded in-memory tap,
 * copy and queue operations. A low-priority worker mixes downlink and Receiver uplink in 20 ms
 * frames, encodes Opus at ~32 kbps, and writes the chunk-encrypted Ogg/Opus recording on a
 * background thread. If the worker falls behind, recording frames are dropped and the call stays
 * untouched.
 */
internal class CallRecorder(
    context: Context? = null,
    private val store: RecordingStore = RecordingStore.get(checkNotNull(context) { "RecordingStore requires a Context" }),
    private val encoderFactory: () -> Opus.CallEncoder? = {
        NativeCallOpus.openEncoderOrNull(RECORDING_PACKET_LIMIT)
            ?: runCatching { Opus.Encoder(RECORDING_PACKET_LIMIT) }.getOrNull()
    },
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
    private val threadFactory: (Runnable) -> Thread = { runnable ->
        Thread(runnable, "ezcall-recording").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    },
    private val onState: (Status) -> Unit = {},
) : CallAudio.PcmTap {
    sealed interface Status {
        data class Recording(val meta: RecordingMeta) : Status
        data class Finished(val callId: String, val recordingId: String, val meta: RecordingMeta?) : Status
        data class Failed(val callId: String, val recordingId: String, val message: String) : Status
    }

    sealed interface StartResult {
        data class Started(val meta: RecordingMeta) : StartResult
        object Busy : StartResult
        object Failed : StartResult
    }

    private sealed interface Finalization {
        data class Completed(val meta: RecordingMeta) : Finalization
        object Empty : Finalization
        data class Failed(val message: String) : Finalization
    }

    private val lock = Any()
    private val halves = CallRecordingPcm.Halves()
    @Volatile private var session: Session? = null

    /** True while a session exists, including one that is still draining and finalizing. */
    val busy: Boolean get() = session != null
    val activeCallId: String? get() = session?.takeIf { !it.stopping }?.callId
    val activeRecordingId: String? get() = session?.takeIf { !it.stopping }?.recordingId

    /** Starts recording [callId]. Returns a distinct busy result if a session still exists. */
    fun start(callId: String, number: String, name: String?, direction: String?, sim: Int?): StartResult {
        synchronized(lock) {
            if (session != null) return StartResult.Busy
            val encoder = runCatching { encoderFactory() }.getOrNull() ?: return StartResult.Failed
            val active = try {
                store.create(callId, number, name, direction, sim)
            } catch (error: Throwable) {
                runCatching { encoder.release() }
                return StartResult.Failed
            }
            val current = try {
                Session(active, encoder)
            } catch (error: Throwable) {
                runCatching { encoder.release() }
                runCatching { store.abort(active) }
                return StartResult.Failed
            }
            session = current
            halves.clear()
            try {
                current.thread.start()
            } catch (error: Throwable) {
                session = null
                runCatching { encoder.release() }
                runCatching { store.abort(active) }
                return StartResult.Failed
            }
            return StartResult.Started(current.active.meta)
        }
    }

    fun stop(callId: String? = null, waitMs: Long = 0L): Boolean {
        val current: Session
        val startedStopping: Boolean
        synchronized(lock) {
            val active = session ?: return false
            if (callId != null && active.callId != callId) return false
            startedStopping = !active.stopping
            active.stopping = true
            current = active
        }
        LockSupport.unpark(current.thread)
        if (waitMs > 0) {
            runCatching { current.thread.join(waitMs) }
        }
        return startedStopping
    }

    fun close() {
        stop(waitMs = 1_500L)
    }

    override fun downlink(pcm: ByteArray) {
        val current = session ?: return
        if (current.stopping) return
        val frame = when (pcm.size) {
            Opus.FRAME_BYTES -> pcm
            LanPcm.FRAME_BYTES -> halves.push(pcm) ?: return
            else -> return
        }
        if (!offerFrame(current.downlink, frame)) current.droppedDownlink.incrementAndGet()
    }

    override fun uplink(pcm: ByteArray) {
        val current = session ?: return
        if (current.stopping || pcm.size != Opus.FRAME_BYTES) return
        if (!offerFrame(current.uplink, pcm)) current.droppedUplink.incrementAndGet()
    }

    /** Keeps the newest frame; a full queue drops its oldest frame instead of falling behind. */
    private fun offerFrame(queue: ArrayBlockingQueue<ByteArray>, frame: ByteArray): Boolean {
        if (queue.offer(frame)) return true
        queue.poll()
        return queue.offer(frame)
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
        val thread = threadFactory(this)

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
                    if (now - next > MAX_LAG_MS) {
                        // A worker stall must not turn into a permanent delayed stream: discard old
                        // buffered frames and resync to the live call clock.
                        dropBuffered(downlink, droppedDownlink)
                        dropBuffered(uplink, droppedUplink)
                        next = now
                    }
                    var caughtUp = 0
                    while (!stopping) {
                        val down = downlink.poll()
                        val up = uplink.poll()
                        if (down != null || up != null || !stopping) encodeFrame(down, up)
                        next += FRAME_MS
                        caughtUp++
                        if (elapsed() < next || caughtUp >= MAX_CATCHUP_FRAMES) break
                    }
                }
                // Encode frames already queued before stop so a clean stop keeps the final words.
                while (true) {
                    val down = downlink.poll()
                    val up = uplink.poll()
                    if (down == null && up == null) break
                    encodeFrame(down, up)
                }
            } catch (error: Throwable) {
                failure = error
            } finally {
                val outcome = finalizeRecording(failure)
                synchronized(lock) { if (session === this) session = null }
                val status = when (outcome) {
                    is Finalization.Completed -> Status.Finished(callId, recordingId, outcome.meta)
                    Finalization.Empty -> Status.Finished(callId, recordingId, null)
                    is Finalization.Failed -> Status.Failed(callId, recordingId, outcome.message)
                }
                onState(status)
            }
        }

        private fun encodeFrame(down: ByteArray?, up: ByteArray?) {
            CallRecordingPcm.mix(down, up, mixed)
            val packets = encoder.encode(mixed) ?: emptyList()
            for (packet in packets) {
                active.ogg.writePacket(packet)
                encodedPackets++
            }
        }

        private fun dropBuffered(queue: ArrayBlockingQueue<ByteArray>, dropped: AtomicLong) {
            while (queue.poll() != null) dropped.incrementAndGet()
        }

        private fun finalizeRecording(failure: Throwable?): Finalization {
            return try {
                when {
                    failure != null -> {
                        runCatching { active.ogg.finish() }
                        runCatching { active.encrypted.close() }
                        runCatching { store.abort(active) }
                        Finalization.Failed("Recording failed")
                    }
                    encodedPackets == 0L -> {
                        runCatching { store.abort(active) }
                        Finalization.Empty
                    }
                    else -> {
                        val meta = runCatching { store.finish(active, encodedPackets * FRAME_MS) }.getOrNull()
                        if (meta == null) {
                            runCatching { store.abort(active) }
                            Finalization.Failed("Recording failed")
                        } else {
                            Finalization.Completed(meta)
                        }
                    }
                }
            } catch (_: Throwable) {
                runCatching { store.abort(active) }
                Finalization.Failed("Recording failed")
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
