package app.ezcall.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Process
import android.os.SystemClock
import java.io.DataInputStream
import java.io.EOFException
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal enum class CallMedia(val wire: String) {
    GATT("gatt"), COC("coc"), WIFI("wifi");

    companion object {
        const val FIELD = "audio_media"
        fun read(value: String) = entries.firstOrNull { it.wire == value }
    }
}

internal enum class CallMediaPreference(val fixed: CallMedia? = null) {
    HYBRID, COC(CallMedia.COC), WIFI(CallMedia.WIFI), GATT(CallMedia.GATT);

    val usesCoC get() = this == HYBRID || this == COC

    fun select(coc: Boolean, gatt: Boolean, wifi: Boolean, pinned: CallMedia? = null): CallMedia? = pinned ?: when (this) {
        HYBRID -> when {
            coc -> CallMedia.COC
            gatt -> CallMedia.GATT
            else -> null
        }
        COC -> CallMedia.COC.takeIf { coc }
        WIFI -> CallMedia.WIFI.takeIf { wifi }
        GATT -> CallMedia.GATT.takeIf { gatt }
    }

    companion object {
        fun only(media: CallMedia) = entries.first { it.fixed == media }
    }
}

// Encrypted GATT supplies a one-use key. Each side proves possession before sending sealed audio.
@SuppressLint("MissingPermission")
internal class BleAudioChannel(
    private val socket: BluetoothSocket,
    private val handler: Handler,
    private val onReady: (BleAudioChannel) -> Unit,
    private val onPacket: (BleAudioChannel, ByteArray, Long) -> Unit,
    private val onClosed: (BleAudioChannel) -> Unit
) {
    private class Packet(val bytes: ByteArray, val expires: Long, val onWritten: (() -> Unit)?)
    private val queue = LinkedBlockingDeque<Packet>(3)
    private val receiveSlots = Semaphore(12)
    private val closed = AtomicBoolean()
    @Volatile private var opened = false
    @Volatile private var writer: Thread? = null
    @Volatile private var writing: Packet? = null
    val ready get() = opened && !closed.get()
    enum class Failure(val wire: String) {
        SETUP("setup_timeout"), BIND("binding"), FRAME("frame"), EOF("end"), READ("read"),
        WRITE("write"), BLOCKED("blocked"), WRITE_TIMEOUT("write_timeout"), STREAM("stream"), LOCAL("local")
    }
    @Volatile var failure = Failure.LOCAL
        private set
    private val setupTimeout = Runnable { close(Failure.SETUP) }

    fun start(token: ByteArray, initiator: Boolean) {
        handler.postDelayed(setupTimeout, 8_000)
        thread(name = "ezcall-coc-read", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                val localProof = bindingProof(token, initiator)
                val peerProof = bindingProof(token, !initiator)
                token.fill(0)
                if (initiator) socket.connect()
                val input = DataInputStream(socket.inputStream)
                val output = socket.outputStream
                if (initiator) output.write(localProof)
                val received = ByteArray(peerProof.size)
                input.readFully(received)
                if (!MessageDigest.isEqual(received, peerProof)) return@thread close(Failure.BIND)
                if (!initiator) output.write(localProof)
                handler.post {
                    if (closed.get()) return@post
                    handler.removeCallbacks(setupTimeout)
                    opened = true
                    writer = thread(start = false, name = "ezcall-coc-write", isDaemon = true) {
                        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                        try {
                            while (ready) {
                                val packet = queue.takeFirst()
                                if (SystemClock.elapsedRealtime() >= packet.expires) continue
                                writing = packet
                                val timeout = Runnable { if (writing === packet) close(Failure.WRITE_TIMEOUT) }
                                handler.postDelayed(timeout, WRITE_TIMEOUT_MS)
                                try {
                                    output.write(packet.bytes)
                                    if (SystemClock.elapsedRealtime() < packet.expires) packet.onWritten?.invoke()
                                } finally {
                                    writing = null
                                    handler.removeCallbacks(timeout)
                                }
                            }
                        } catch (_: Exception) {
                            close(Failure.WRITE)
                        }
                    }
                    writer?.start()
                    onReady(this)
                }
                while (!closed.get()) {
                    val size = input.readUnsignedShort()
                    if (size !in MIN_PACKET..MAX_PACKET) return@thread close(Failure.FRAME)
                    val packet = ByteArray(size)
                    input.readFully(packet)
                    val receivedAt = SystemClock.elapsedRealtime()
                    // Inbound audio callbacks in both apps update owner-thread audio/session state
                    // (AudioTrack/transport bookkeeping), so keep dispatch on the owning Handler.
                    if (receiveSlots.tryAcquire()) handler.post {
                        try {
                            if (ready) onPacket(this, packet, receivedAt)
                        } finally {
                            receiveSlots.release()
                        }
                    }
                }
            } catch (_: EOFException) {
                close(Failure.EOF)
            } catch (_: Exception) {
                close(Failure.READ)
            } finally {
                token.fill(0)
            }
        }
    }

    fun send(bytes: ByteArray, expires: Long, onWritten: (() -> Unit)? = null): Boolean {
        if (!ready || bytes.size !in MIN_PACKET..MAX_PACKET || SystemClock.elapsedRealtime() >= expires) return false
        val packet = Packet(frame(bytes), expires, onWritten)
        if (!queue.offerLast(packet)) {
            queue.pollFirst()
            return queue.offerLast(packet)
        }
        return true
    }

    fun clear() = queue.clear()

    fun close(reason: Failure = Failure.LOCAL) {
        if (!closed.compareAndSet(false, true)) return
        failure = reason
        handler.removeCallbacks(setupTimeout)
        clear()
        writer?.interrupt()
        runCatching { socket.close() }
        handler.post { onClosed(this) }
    }

    companion object {
        // Keep the live packet expiry short. This bounds socket stalls, not the playback queue.
        const val WRITE_TIMEOUT_MS = 1_200L
        const val SWITCH = "gatt_switch"
        const val SWITCH_REQUEST = "audio_gatt"
        const val SWITCH_ACK = "audio_gatt_ready"
        const val CLOSED = "audio_coc_closed"
        const val MIN_SWITCH_UPLINK = 160
        const val CAPABILITY = "audio_coc_v2"
        const val OFFER = "audio_coc_v2_offer"
        const val BOUND = "audio_coc_v2_ready"
        const val TOKEN_BYTES = 16
        const val MIN_PACKET = Wire.AudioSeal.OVERHEAD + 1
        const val MAX_PACKET = 512
        const val PAYLOAD_LIMIT = MAX_PACKET - Wire.AudioSeal.OVERHEAD

        fun bindingProof(token: ByteArray, initiator: Boolean): ByteArray {
            val role = if (initiator) "client" else "server"
            return Wire.hmac(token, "xcall/v2/audio-coc/$role".toByteArray())
        }

        fun frame(bytes: ByteArray): ByteArray {
            require(bytes.size in MIN_PACKET..MAX_PACKET)
            return byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
        }
    }
}
