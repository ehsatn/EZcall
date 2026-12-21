package app.ezcall.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/** Joins [worker] briefly unless it is the current thread (joining self can stall the caller). */
internal fun joinUnlessCurrent(worker: Thread?, waitMs: Long) {
    if (waitMs <= 0) return
    val target = worker ?: return
    if (target === Thread.currentThread()) return
    try {
        target.join(waitMs)
    } catch (_: InterruptedException) {
        // Preserve the caller's interrupt rather than swallowing it with join.
        Thread.currentThread().interrupt()
    } catch (_: Throwable) {
    }
}

internal fun saturatingAdd(a: Long, b: Long): Long = try {
    Math.addExact(a, b)
} catch (_: ArithmeticException) {
    if (a >= 0) Long.MAX_VALUE else Long.MIN_VALUE
}

internal fun saturatingSub(a: Long, b: Long): Long = try {
    Math.subtractExact(a, b)
} catch (_: ArithmeticException) {
    if (a >= 0) Long.MAX_VALUE else Long.MIN_VALUE
}

internal fun saturatingMultiply(a: Long, b: Long): Long = try {
    Math.multiplyExact(a, b)
} catch (_: ArithmeticException) {
    if ((a < 0) != (b < 0)) Long.MIN_VALUE else Long.MAX_VALUE
}

/** Shared effective limits for the one-use LAN recording transfer and its Receiver download timer. */
internal object RecordingTransferPolicy {
    const val OFFER_WAIT_MS = 50_000L
    const val ACCEPT_IDLE_MS = 50_000L
    const val BASE_TRANSFER_MS = 50_000L
    const val PER_MIB_MS = 2_000L
    const val MAX_TRANSFER_MS = 15 * 60_000L
    const val IDLE_STALL_MS = 30_000L
    const val IDLE_POLL_MS = 250L
    const val PROOF_READ_TIMEOUT_MS = 5_000
    const val SOCKET_READ_TIMEOUT_MS = 30_000
    const val CONNECT_TIMEOUT_MS = 1_500
}

/** Bounded timing for the single-use LAN recording transfer. */
internal data class RecordingLanTiming(
    val acceptIdleMs: Long = RecordingTransferPolicy.ACCEPT_IDLE_MS,
    val writeStallMs: Long = RecordingTransferPolicy.IDLE_STALL_MS,
    val baseTransferMs: Long = RecordingTransferPolicy.BASE_TRANSFER_MS,
    val perMiBMs: Long = RecordingTransferPolicy.PER_MIB_MS,
    val maxTransferMs: Long = RecordingTransferPolicy.MAX_TRANSFER_MS,
    val pollMs: Long = RecordingTransferPolicy.IDLE_POLL_MS,
    val nanoClock: () -> Long = { System.nanoTime() },
    val parkNanos: (Long) -> Unit = { LockSupport.parkNanos(it) },
) {
    /** Generous base plus enough time for the recording at roughly one MiB every two seconds. */
    fun transferTimeoutMs(bytes: Long): Long {
        if (baseTransferMs >= maxTransferMs) return maxTransferMs
        val mib = bytes.coerceAtLeast(0L) / MIB
        if (perMiBMs <= 0L) return baseTransferMs
        val allowance = maxTransferMs - baseTransferMs
        if (mib > allowance / perMiBMs) return maxTransferMs
        return baseTransferMs + mib * perMiBMs
    }

    fun transferExpired(startedAtNs: Long, lastProgressAtNs: Long, bytes: Long, nowNs: Long): Boolean =
        saturatingSub(nowNs, startedAtNs) >= saturatingMultiply(transferTimeoutMs(bytes), 1_000_000L) ||
            saturatingSub(nowNs, lastProgressAtNs) >= saturatingMultiply(writeStallMs, 1_000_000L)

    private companion object {
        const val MIB = 1024L * 1024L
    }
}

internal data class RecordingLanClientTiming(
    val connectTimeoutMs: Int = RecordingTransferPolicy.CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = RecordingTransferPolicy.SOCKET_READ_TIMEOUT_MS,
    val nanoClock: () -> Long = { System.nanoTime() },
)

/** Applies the injected socket timeouts for one direct candidate connection. */
internal fun connectRecordingEndpoint(
    candidate: Socket,
    endpoint: InetSocketAddress,
    timing: RecordingLanClientTiming,
): Boolean = runCatching {
    candidate.soTimeout = timing.readTimeoutMs
    candidate.connect(endpoint, timing.connectTimeoutMs)
}.isSuccess

/** Validates a decoded one-use offer key and wipes it when the length is wrong. */
internal fun validRecordingLanKey(key: ByteArray): Boolean {
    if (key.size == 32) return true
    key.fill(0)
    return false
}

/** Wire offer for an authenticated LAN transfer of one recording. */
internal data class RecordingLanOffer(
    val recordingId: String,
    val bytes: Long,
    val key: ByteArray,
    val endpoints: List<InetSocketAddress>,
) {
    fun write(packet: JSONObject): JSONObject = packet
        .put("recording", recordingId)
        .put("bytes", bytes)
        .put("key", java.util.Base64.getEncoder().encodeToString(key))
        .put("endpoints", JSONArray().apply {
            endpoints.forEach { endpoint ->
                put(JSONObject().put("host", endpoint.address.hostAddress).put("port", endpoint.port))
            }
        })

    companion object {
        private val recordingIdPattern = Regex("[0-9a-fA-F-]{36}")

        fun read(packet: JSONObject): RecordingLanOffer? {
            val recordingId = (packet.opt("recording") as? String)?.takeIf(recordingIdPattern::matches) ?: return null
            val bytes = packet.optLong("bytes")
            if (bytes !in 1..500_000_000L) return null
            // Validate endpoints before decoding the one-use key so no key bytes exist to leak on
            // malformed offers.
            val array = packet.optJSONArray("endpoints") ?: return null
            if (array.length() !in 1..4) return null
            val endpoints = (0 until array.length()).map { index ->
                val item = array.optJSONObject(index) ?: return null
                val host = (item.opt("host") as? String)?.let(LanAudio::parseAddress) ?: return null
                val port = (item.opt("port") as? Int)?.takeIf { it in 1024..65_535 } ?: return null
                InetSocketAddress(host, port)
            }.distinct()
            if (endpoints.isEmpty()) return null
            val key = runCatching { java.util.Base64.getDecoder().decode(packet.optString("key")) }.getOrNull()
                ?: return null
            if (!validRecordingLanKey(key)) return null
            return RecordingLanOffer(recordingId, bytes, key, endpoints)
        }
    }
}

/** Streams decrypted Ogg/Opus bytes over a one-use authenticated LAN TCP connection. */
internal class RecordingLanServer private constructor(
    private val selector: Selector,
    private val listeners: List<ServerSocketChannel>,
    private val source: EncryptedRecordingFile,
    private val timing: RecordingLanTiming,
) : Closeable {
    val endpoints: List<InetSocketAddress> = listeners.map { it.localAddress as InetSocketAddress }
    val key = ByteArray(32).also(SecureRandom()::nextBytes)
    val bytes = source.size
    private val closed = AtomicBoolean(false)
    @Volatile private var client: SocketChannel? = null
    private var worker: Thread? = null

    fun offer(id: String): RecordingLanOffer = RecordingLanOffer(id, bytes, key.copyOf(), endpoints)

    fun start(onDone: (Boolean) -> Unit) {
        check(worker == null) { "Recording transfer already started" }
        worker = thread(name = "ezcall-recording-lan", isDaemon = true) {
            val ok = runCatching { serve() }.getOrDefault(false)
            close()
            onDone(ok)
        }
    }

    private fun serve(): Boolean {
        val deadline = saturatingAdd(timing.nanoClock(), saturatingMultiply(timing.acceptIdleMs, 1_000_000L))
        while (!closed.get() && selector.isOpen) {
            val remaining = saturatingSub(deadline, timing.nanoClock())
            if (remaining <= 0) return false
            val waitMs = minOf(500L, remaining / 1_000_000L + 1)
            if (waitMs <= 0 || selector.select(waitMs) == 0) continue
            val ready = selector.selectedKeys().iterator()
            while (ready.hasNext()) {
                val listener = ready.next().channel() as ServerSocketChannel
                ready.remove()
                val socket = listener.accept() ?: continue
                if (!track(socket)) {
                    runCatching { socket.close() }
                    continue
                }
                val ok = try {
                    runCatching { transfer(socket) }.getOrDefault(false)
                } finally {
                    track(null)
                }
                if (ok) return true
            }
        }
        return false
    }

    private fun transfer(channel: SocketChannel): Boolean {
        val connection = channel.socket()
        val transferStartedAt = timing.nanoClock()
        val lastProgressAt = AtomicLong(transferStartedAt)
        val finished = AtomicBoolean(false)
        var watchdog: Thread? = null
        try {
            channel.use { socket ->
                socket.configureBlocking(true)
                connection.soTimeout = RecordingTransferPolicy.PROOF_READ_TIMEOUT_MS
                val input = DataInputStream(BufferedInputStream(connection.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(connection.getOutputStream()))
                val session = Wire.smsLanSession(key)
                val proofSize = input.readInt()
                require(proofSize in 25..Wire.MAX_FRAME)
                val proof = ByteArray(proofSize).also(input::readFully)
                require(session.open(proof).isEmpty())
                connection.soTimeout = RecordingTransferPolicy.SOCKET_READ_TIMEOUT_MS
                connection.sendBufferSize = 64 * 1024
                lastProgressAt.set(timing.nanoClock())
                // Java sockets have no portable write timeout. Close the socket from a watchdog
                // when the overall or no-progress deadline passes, which unblocks a stalled write.
                watchdog = thread(name = "ezcall-recording-lan-watchdog", isDaemon = true) {
                    val pollNs = timing.pollMs.coerceAtLeast(1L) * 1_000_000L
                    while (!finished.get()) {
                        val now = timing.nanoClock()
                        if (closed.get() ||
                            timing.transferExpired(transferStartedAt, lastProgressAt.get(), bytes, now)) {
                            runCatching { connection.close() }
                            return@thread
                        }
                        timing.parkNanos(pollNs)
                    }
                }
                val buffer = ByteArray(CHUNK_BYTES)
                var offset = 0L
                while (!closed.get()) {
                    if (timing.transferExpired(transferStartedAt, lastProgressAt.get(), bytes, timing.nanoClock())) {
                        throw IOException("Recording transfer timed out")
                    }
                    val remaining = bytes - offset
                    if (remaining <= 0) break
                    val count = source.readAt(offset, buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    require(count > 0) { "Recording stream ended early" }
                    val chunk = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                    output.write(Wire.frame(session.seal(chunk)))
                    offset += count
                    lastProgressAt.set(timing.nanoClock())
                    if (offset % (256 * 1024) < CHUNK_BYTES) {
                        output.flush()
                        lastProgressAt.set(timing.nanoClock())
                    }
                }
                output.flush()
                lastProgressAt.set(timing.nanoClock())
                return offset == bytes && !closed.get()
            }
        } finally {
            finished.set(true)
            watchdog?.let {
                LockSupport.unpark(it)
                joinUnlessCurrent(it, 200L)
            }
        }
    }

    @Synchronized
    private fun track(channel: SocketChannel?): Boolean {
        if (closed.get()) return false
        client = channel
        return true
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { client?.close() }
        client = null
        listeners.forEach { runCatching { it.close() } }
        runCatching { selector.close() }
        runCatching { source.close() }
        // The transfer key is single-use; wipe the server's copy once the listener is closed.
        key.fill(0)
    }

    companion object {
        private const val CHUNK_BYTES = 16 * 1024

        fun listen(
            source: EncryptedRecordingFile,
            addresses: List<Inet4Address>,
            timing: RecordingLanTiming = RecordingLanTiming(),
        ): RecordingLanServer? {
            if (source.size <= 0) return null
            val selector = runCatching { Selector.open() }.getOrNull() ?: return null
            val listeners = addresses.asSequence().distinct().mapNotNull { address ->
                val listener = runCatching { ServerSocketChannel.open() }.getOrNull() ?: return@mapNotNull null
                runCatching {
                    listener.bind(InetSocketAddress(address, 0), 4).configureBlocking(false)
                    listener.register(selector, SelectionKey.OP_ACCEPT)
                    listener
                }.getOrElse {
                    runCatching { listener.close() }
                    null
                }
            }.take(4).toList()
            if (listeners.isNotEmpty()) return RecordingLanServer(selector, listeners, source, timing)
            runCatching { selector.close() }
            return null
        }
    }
}

/** Reads authenticated frame records until exactly [expectedBytes] and then requires clean EOF. */
internal fun readRecordingFrames(
    input: DataInputStream,
    session: Wire.Session,
    expectedBytes: Long,
    isClosed: () -> Boolean,
    onChunk: (ByteArray) -> Unit,
): Boolean {
    var total = 0L
    while (total < expectedBytes && !isClosed()) {
        val size = input.readInt()
        require(size in 25..Wire.MAX_FRAME)
        val sealed = ByteArray(size).also(input::readFully)
        val plain = session.open(sealed)
        require(plain.isNotEmpty() && plain.size.toLong() <= expectedBytes - total)
        onChunk(plain)
        total += plain.size
    }
    if (total != expectedBytes || isClosed()) return false
    // The declared bytes are the complete stream: a trailing frame or byte, or a peer that keeps
    // the socket open beyond the read timeout, fails the transfer instead of being ignored.
    return input.read() == -1
}

/** Connects to a Sender's authenticated LAN recording transfer and delivers decrypted chunks. */
internal class RecordingLanClient(
    private val offer: RecordingLanOffer,
    private val timing: RecordingLanClientTiming = RecordingLanClientTiming(),
) : Closeable {
    private val closed = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    private var worker: Thread? = null

    fun start(context: Context, onChunk: (ByteArray) -> Unit, onFinished: (Boolean) -> Unit) =
        startWith({ open(context) }, onChunk, onFinished)

    internal fun startForTest(opener: () -> Socket?, onChunk: (ByteArray) -> Unit, onFinished: (Boolean) -> Unit) =
        startWith(opener, onChunk, onFinished)

    private fun startWith(opener: () -> Socket?, onChunk: (ByteArray) -> Unit, onFinished: (Boolean) -> Unit) {
        check(worker == null) { "Recording transfer already started" }
        worker = thread(name = "ezcall-receiver-recording-lan", isDaemon = true) {
            val ok = runCatching {
                val connection = opener() ?: return@runCatching false
                if (!track(connection)) {
                    runCatching { connection.close() }
                    return@runCatching false
                }
                receiveOn(connection, onChunk)
            }.getOrDefault(false)
            close()
            onFinished(ok)
        }
    }

    /** Stops receiving and joins the worker briefly unless called from the worker itself. */
    fun cancel(waitMs: Long = 1_000L) {
        close()
        // onChunk runs on the worker; joining itself here would deadlock the abort path.
        joinUnlessCurrent(worker, waitMs)
    }

    private fun receiveOn(connection: Socket, onChunk: (ByteArray) -> Unit): Boolean {
        connection.use {
            it.soTimeout = timing.readTimeoutMs
            val output = DataOutputStream(BufferedOutputStream(it.getOutputStream()))
            val session = Wire.smsLanSession(offer.key, central = true)
            output.write(Wire.frame(session.seal(byteArrayOf())))
            output.flush()
            val input = DataInputStream(BufferedInputStream(it.getInputStream()))
            return readRecordingFrames(input, session, offer.bytes, { closed.get() }, onChunk)
        }
    }

    private fun open(context: Context): Socket? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val networks = manager.allNetworks.filter { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
        for (network in networks) {
            val local = manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            for (endpoint in offer.endpoints) {
                if (closed.get()) return null
                val remote = endpoint.address as Inet4Address
                if (local.none { address ->
                        val ip = address.address as? Inet4Address
                        ip != null && onLink(ip, address.prefixLength, remote)
                    }) continue
                val candidate = runCatching { network.socketFactory.createSocket() }.getOrNull() ?: continue
                if (!track(candidate)) {
                    runCatching { candidate.close() }
                    return null
                }
                if (connectRecordingEndpoint(candidate, endpoint, timing)) return candidate
                runCatching { candidate.close() }
                track(null)
            }
        }
        return null
    }

    @Synchronized
    private fun track(candidate: Socket?): Boolean {
        if (closed.get()) return false
        socket = candidate
        return true
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        socket = null
        // Wipe the parsed one-use transfer key; derived session keys are already independent.
        offer.key.fill(0)
    }

    private companion object {
        fun onLink(local: Inet4Address, prefix: Int, remote: Inet4Address): Boolean {
            if (prefix !in 1..31 || local == remote || !(remote.isSiteLocalAddress || remote.isLinkLocalAddress)) return false
            val hostMask = -1 ushr prefix
            val localIp = ByteBuffer.wrap(local.address).int
            val remoteIp = ByteBuffer.wrap(remote.address).int
            val host = remoteIp and hostMask
            return ((localIp xor remoteIp) and hostMask.inv()) == 0 && (prefix == 31 || host != 0 && host != hostMask)
        }
    }
}
