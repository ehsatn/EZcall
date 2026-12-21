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
    runCatching { target.join(waitMs) }
}

/** Bounded timing for the single-use LAN recording transfer. */
internal data class RecordingLanTiming(
    val acceptIdleMs: Long = 45_000L,
    val writeStallMs: Long = 15_000L,
    val baseTransferMs: Long = 30_000L,
    val perMiBMs: Long = 2_000L,
    val maxTransferMs: Long = 15 * 60_000L,
    val pollMs: Long = 250L,
) {
    /** Generous base plus enough time for the recording at roughly one MiB every two seconds. */
    fun transferTimeoutMs(bytes: Long): Long {
        val extra = (bytes.coerceAtLeast(0L) / MIB) * perMiBMs
        return (baseTransferMs + extra).coerceAtMost(maxTransferMs)
    }

    fun transferExpired(startedAtNs: Long, lastProgressAtNs: Long, bytes: Long, nowNs: Long): Boolean =
        nowNs - startedAtNs >= transferTimeoutMs(bytes) * 1_000_000L ||
            nowNs - lastProgressAtNs >= writeStallMs * 1_000_000L

    private companion object {
        const val MIB = 1024L * 1024L
    }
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
            val key = runCatching { java.util.Base64.getDecoder().decode(packet.optString("key")) }.getOrNull()
                ?.takeIf { it.size == 32 } ?: return null
            val array = packet.optJSONArray("endpoints") ?: return null
            if (array.length() !in 1..4) return null
            val endpoints = (0 until array.length()).map { index ->
                val item = array.optJSONObject(index) ?: return null
                val host = (item.opt("host") as? String)?.let(LanAudio::parseAddress) ?: return null
                val port = (item.opt("port") as? Int)?.takeIf { it in 1024..65_535 } ?: return null
                InetSocketAddress(host, port)
            }.distinct()
            if (endpoints.isEmpty()) return null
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

    fun offer(id: String): RecordingLanOffer = RecordingLanOffer(id, bytes, key, endpoints)

    fun start(onDone: (Boolean) -> Unit) {
        check(worker == null) { "Recording transfer already started" }
        worker = thread(name = "ezcall-recording-lan", isDaemon = true) {
            val ok = runCatching { serve() }.getOrDefault(false)
            close()
            onDone(ok)
        }
    }

    private fun serve(): Boolean {
        val deadline = System.nanoTime() + timing.acceptIdleMs * 1_000_000L
        while (!closed.get() && selector.isOpen) {
            val remaining = deadline - System.nanoTime()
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
        val transferStartedAt = System.nanoTime()
        val lastProgressAt = AtomicLong(transferStartedAt)
        val finished = AtomicBoolean(false)
        var watchdog: Thread? = null
        try {
            channel.use { socket ->
                socket.configureBlocking(true)
                connection.soTimeout = 5_000
                val input = DataInputStream(BufferedInputStream(connection.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(connection.getOutputStream()))
                val session = Wire.smsLanSession(key)
                val proofSize = input.readInt()
                require(proofSize in 25..Wire.MAX_FRAME)
                val proof = ByteArray(proofSize).also(input::readFully)
                require(session.open(proof).isEmpty())
                connection.soTimeout = 20_000
                connection.sendBufferSize = 64 * 1024
                lastProgressAt.set(System.nanoTime())
                // Java sockets have no portable write timeout. Close the socket from a watchdog
                // when the overall or no-progress deadline passes, which unblocks a stalled write.
                watchdog = thread(name = "ezcall-recording-lan-watchdog", isDaemon = true) {
                    val pollNs = timing.pollMs.coerceAtLeast(1L) * 1_000_000L
                    while (!finished.get()) {
                        val now = System.nanoTime()
                        if (closed.get() ||
                            timing.transferExpired(transferStartedAt, lastProgressAt.get(), bytes, now)) {
                            runCatching { connection.close() }
                            return@thread
                        }
                        LockSupport.parkNanos(pollNs)
                    }
                }
                val buffer = ByteArray(CHUNK_BYTES)
                var offset = 0L
                while (!closed.get()) {
                    if (timing.transferExpired(transferStartedAt, lastProgressAt.get(), bytes, System.nanoTime())) {
                        throw IOException("Recording transfer timed out")
                    }
                    val remaining = bytes - offset
                    if (remaining <= 0) break
                    val count = source.readAt(offset, buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    require(count > 0) { "Recording stream ended early" }
                    val chunk = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                    output.write(Wire.frame(session.seal(chunk)))
                    offset += count
                    lastProgressAt.set(System.nanoTime())
                    if (offset % (256 * 1024) < CHUNK_BYTES) {
                        output.flush()
                        lastProgressAt.set(System.nanoTime())
                    }
                }
                output.flush()
                lastProgressAt.set(System.nanoTime())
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

/** Connects to a Sender's authenticated LAN recording transfer and delivers decrypted chunks. */
internal class RecordingLanClient(
    private val offer: RecordingLanOffer,
) : Closeable {
    private val closed = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    private var worker: Thread? = null

    fun start(context: Context, onChunk: (ByteArray) -> Unit, onFinished: (Boolean) -> Unit) {
        check(worker == null) { "Recording transfer already started" }
        worker = thread(name = "ezcall-receiver-recording-lan", isDaemon = true) {
            val ok = runCatching { receive(context, onChunk) }.getOrDefault(false)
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

    private fun receive(context: Context, onChunk: (ByteArray) -> Unit): Boolean {
        val connection = open(context) ?: return false
        connection.use {
            it.soTimeout = 20_000
            val output = DataOutputStream(BufferedOutputStream(it.getOutputStream()))
            val session = Wire.smsLanSession(offer.key, central = true)
            output.write(Wire.frame(session.seal(byteArrayOf())))
            output.flush()
            val input = DataInputStream(BufferedInputStream(it.getInputStream()))
            var total = 0L
            while (total < offer.bytes && !closed.get()) {
                val size = input.readInt()
                require(size in 25..Wire.MAX_FRAME)
                val sealed = ByteArray(size).also(input::readFully)
                val plain = session.open(sealed)
                require(plain.isNotEmpty() && total + plain.size <= offer.bytes)
                onChunk(plain)
                total += plain.size
            }
            return total == offer.bytes && !closed.get()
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
                val connected = runCatching {
                    candidate.soTimeout = 5_000
                    candidate.connect(endpoint, 1_500)
                }.isSuccess
                if (connected) return candidate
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
