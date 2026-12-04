package app.ezcall.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread

/** Audio remains on BLE until the paired phones prove a bidirectional Wi-Fi route. */
internal class LanAudio private constructor(
    private val channels: List<DatagramChannel>,
    private val selector: Selector,
    private val targets: List<InetSocketAddress>,
    private val proof: LanAudioProof,
    private val onAudio: (LanAudio, ByteArray) -> Unit,
    private val onFallback: (LanAudio, ByteArray, Long) -> Unit
) : Closeable {
    private data class Peer(val channel: DatagramChannel, val address: InetSocketAddress)
    private data class Route(val peer: Peer, val expires: Long, val provedAt: Long = SystemClock.elapsedRealtime())
    private data class Packet(val bytes: ByteArray, val expires: Long)
    private data class Binding(val address: Inet4Address?, val network: Network?)
    private data class Challenge(val first: Long, val last: Long)

    private val sender = targets.isEmpty()
    private val pending = ArrayBlockingQueue<Packet>(5)
    @Volatile private var closed = false
    @Volatile private var route: Route? = null
    private val challenges = LinkedHashMap<Peer, Challenge>()
    private var echo = 0L
    private var firstProbe = 0L
    private var lastProbe = 0L
    private val localAddresses = channels.map { it.localAddress as InetSocketAddress }

    fun offer(message: JSONObject) {
        message.put("lan_port", localAddresses.first().port)
            .put("lan_hosts", JSONArray(localAddresses.map { it.address.hostAddress }))
    }

    fun ready(): Boolean {
        val now = SystemClock.elapsedRealtime()
        return !closed && route?.let { it.expires > now && now - it.provedAt >= 300 } == true
    }

    fun send(bytes: ByteArray, expires: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (closed || expires <= now || route?.expires?.let { it > now } != true) return false
        val packet = Packet(bytes, expires)
        if (!pending.offer(packet)) {
            pending.poll()
            if (!pending.offer(packet)) return false
        }
        runCatching { selector.wakeup() }
        return true
    }

    fun discardPending() = pending.clear()

    private fun run() {
        val buffer = ByteBuffer.allocate(Wire.AudioSeal.MAX_AUDIO + Wire.AudioSeal.OVERHEAD + 1)
        var nextProbe = 0L
        var targetOffset = 0
        try {
            while (!closed) {
                val now = SystemClock.elapsedRealtime()
                if (route?.let { it.expires <= now } == true) {
                    useRoute(null)
                    echo = 0
                }
                if (!sender && now >= nextProbe) {
                    if (firstProbe == 0L) firstProbe = now
                    lastProbe = now
                    val peer = route?.peer
                    if (peer == null) {
                        for (i in targets.indices) {
                            val target = targets[(targetOffset + i) % targets.size]
                            write(proof.packet(now, 0), Peer(channels.first(), target))
                        }
                        targetOffset = (targetOffset + 1) % targets.size
                    } else write(proof.packet(now, echo), peer)
                    nextProbe = now + LanAudioProof.INTERVAL_MS
                }
                repeat(5) {
                    val packet = pending.poll() ?: return@repeat
                    val at = SystemClock.elapsedRealtime()
                    if (packet.expires <= at) return@repeat
                    val active = route?.takeIf { it.expires > at }
                    if (active == null || !write(packet.bytes, active.peer)) {
                        useRoute(null)
                        if (!closed) onFallback(this, packet.bytes, packet.expires)
                    }
                }
                selector.select(LanAudioProof.INTERVAL_MS)
                val ready = selector.selectedKeys().iterator()
                while (ready.hasNext()) {
                    val channel = ready.next().channel() as DatagramChannel
                    ready.remove()
                    // Bound each read burst so incoming traffic cannot starve the outgoing voice queue.
                    for (i in 0 until 16) {
                        buffer.clear()
                        val address = channel.receive(buffer) as? InetSocketAddress ?: break
                        if (buffer.position() == buffer.capacity()) continue
                        receive(buffer.array().copyOf(buffer.position()), Peer(channel, address))
                    }
                }
            }
        } catch (_: IOException) {
            // A lost Wi-Fi socket leaves the BLE media path available.
        } finally {
            useRoute(null)
            if (!closed) {
                while (true) {
                    val packet = pending.poll() ?: break
                    onFallback(this, packet.bytes, packet.expires)
                }
            }
            channels.forEach { runCatching { it.close() } }
            runCatching { selector.close() }
        }
    }

    private fun receive(bytes: ByteArray, peer: Peer) {
        if (closed || !localAddress(peer.address.address) || (!sender && peer.address !in targets)) return
        val now = SystemClock.elapsedRealtime()
        if (bytes.firstOrNull() == LanAudioProof.TYPE) {
            if (route?.let { it.expires > now && it.peer != peer } == true) return
            val ping = proof.read(bytes) ?: return
            if (sender) {
                val previous = challenges.remove(peer)?.takeIf { LanAudioProof.fresh(it.last, now) }
                if (previous != null && ping.echo in previous.first..previous.last && LanAudioProof.fresh(ping.echo, now)) {
                    useRoute(Route(peer, ping.echo + LanAudioProof.TIMEOUT_MS))
                }
                if (challenges.size == MAX_HOSTS) challenges.remove(challenges.keys.first())
                challenges[peer] = Challenge(previous?.first ?: now, now)
                write(proof.packet(now, ping.time), peer)
            } else if (ping.echo in firstProbe..lastProbe && LanAudioProof.fresh(ping.echo, now)) {
                echo = ping.time
                useRoute(Route(peer, ping.echo + LanAudioProof.TIMEOUT_MS))
            }
        } else if (bytes.firstOrNull() == 5.toByte() && bytes.size > Wire.AudioSeal.OVERHEAD &&
            (route?.let { it.peer == peer && it.expires > now } == true ||
                sender && challenges[peer]?.let { LanAudioProof.fresh(it.last, now) } == true)) {
            onAudio(this, bytes)
        }
    }

    private fun write(bytes: ByteArray, peer: Peer): Boolean = try {
        peer.channel.send(ByteBuffer.wrap(bytes), peer.address) == bytes.size
    } catch (_: IOException) {
        false
    }

    private fun useRoute(next: Route?) {
        if (!closed && (route == null) != (next == null)) {
            Log.i("EzcallLanAudio", if (next == null) "Call audio using Bluetooth" else "Call audio using direct Wi-Fi")
        }
        val previous = route
        route = if (next != null && previous?.peer == next.peer) next.copy(provedAt = previous.provedAt) else next
    }

    override fun close() {
        closed = true
        pending.clear()
        // The worker owns socket cleanup. Wake it even when the network is idle.
        runCatching { selector.wakeup() }
    }

    companion object {
        private const val MAX_HOSTS = 4

        fun listen(context: Context, key: ByteArray, onAudio: (LanAudio, ByteArray) -> Unit,
                   onFallback: (LanAudio, ByteArray, Long) -> Unit): LanAudio? = runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val wifi = manager.wifiBindings()
            // The hotspot interface is owned by tethering, outside ConnectivityManager's Wi-Fi client networks.
            val hotspot = NetworkInterface.getNetworkInterfaces().toList().asSequence()
                .filter { it.isUp && isWifiInterface(it.name) }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>().filter(::localAddress).map { Binding(it, null) }.toList()
            // Tethering can expose the same IP as a managed Wi-Fi Network. Keep the address-only
            // option in case Android refuses to attach an app socket to that Network.
            val bindings = (wifi + hotspot).distinct()
            if (bindings.isEmpty()) return null
            open(emptyList(), bindings, key, onAudio, onFallback)
        }.getOrNull()

        fun connect(context: Context, message: JSONObject, key: ByteArray, onAudio: (LanAudio, ByteArray) -> Unit,
                    onFallback: (LanAudio, ByteArray, Long) -> Unit): LanAudio? = runCatching {
            val port = message.optInt("lan_port")
            val hosts = message.optJSONArray("lan_hosts") ?: return null
            if (port !in 1024..65535 || hosts.length() !in 1..MAX_HOSTS) return null
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val wifi = manager.allNetworks.firstOrNull { network ->
                manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: return null
            val targets = (0 until hosts.length()).mapNotNull { parseAddress(hosts.optString(it)) }
                .distinct().map { InetSocketAddress(it, port) }
            if (targets.isEmpty()) return null
            open(targets, listOf(Binding(null, wifi)), key, onAudio, onFallback)
        }.getOrNull()

        private fun open(targets: List<InetSocketAddress>, bindings: List<Binding>, key: ByteArray,
                         onAudio: (LanAudio, ByteArray) -> Unit, onFallback: (LanAudio, ByteArray, Long) -> Unit): LanAudio {
            val selector = Selector.open()
            val channels = mutableListOf<DatagramChannel>()
            var port = 0
            try {
                for (binding in bindings) {
                    if (channels.size == MAX_HOSTS) break
                    if (channels.any { (it.localAddress as InetSocketAddress).address == binding.address }) continue
                    val channel = DatagramChannel.open()
                    try {
                        binding.network?.bindSocket(channel.socket())
                        channel.bind(InetSocketAddress(binding.address, port))
                        channel.configureBlocking(false)
                        channel.register(selector, SelectionKey.OP_READ)
                        port = (channel.localAddress as InetSocketAddress).port
                        channels.add(channel)
                    } catch (_: Exception) {
                        channel.close()
                    }
                }
                if (channels.isEmpty()) throw IOException("No Wi-Fi socket could be opened")
                return LanAudio(channels, selector, targets, LanAudioProof(key, targets.isEmpty()),
                    onAudio, onFallback).also { thread(name = "ezcall-wifi-audio", isDaemon = true) { it.run() } }
            } catch (error: Exception) {
                channels.forEach { runCatching { it.close() } }
                selector.close()
                throw error
            }
        }

        private fun ConnectivityManager.wifiBindings(): List<Binding> = allNetworks.flatMap { network ->
            if (getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
                    .filterIsInstance<Inet4Address>().filter(::localAddress)
                    .map { Binding(it, network) }
            } else emptyList()
        }

        private fun isWifiInterface(name: String) =
            name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") ||
                name.startsWith("softap") || name.startsWith("wifi")

        internal fun parseAddress(host: String): Inet4Address? {
            if (host.length !in 7..15) return null
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = parts.map { part ->
                val value = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                if (value.toString() != part) return null
                value.toByte()
            }
            return (InetAddress.getByAddress(octets.toByteArray()) as? Inet4Address)?.takeIf(::localAddress)
        }

        private fun localAddress(address: InetAddress) =
            address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress)
    }
}

internal class LanAudioProof(key: ByteArray, sender: Boolean) {
    data class Ping(val time: Long, val echo: Long)

    // Audio uses nonce directions 1 and 2. Probes use 3 and 4 with independent counters.
    private val seal = Wire.AudioSeal(key, if (sender) 3 else 4, if (sender) 4 else 3)

    fun packet(time: Long, echo: Long): ByteArray =
        byteArrayOf(TYPE) + seal.seal(ByteBuffer.allocate(16).putLong(time).putLong(echo).array())

    fun read(bytes: ByteArray): Ping? {
        if (bytes.size != 1 + Wire.AudioSeal.OVERHEAD + 16 || bytes[0] != TYPE) return null
        val payload = seal.open(bytes.copyOfRange(1, bytes.size)) ?: return null
        val buffer = ByteBuffer.wrap(payload)
        val time = buffer.long
        val echo = buffer.long
        return if (time > 0 && echo >= 0) Ping(time, echo) else null
    }

    companion object {
        const val TYPE: Byte = 6
        const val INTERVAL_MS = 150L
        const val TIMEOUT_MS = 650L
        fun fresh(time: Long, now: Long) = time > 0 && now - time in 0 until TIMEOUT_MS
    }
}
