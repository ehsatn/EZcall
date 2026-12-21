package app.ezcall.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Process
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
    initialOffer: LanAudioOffer?,
    private val proof: LanAudioProof,
    private val currentBindings: (() -> List<Binding>)?,
    private val onAudio: (LanAudio, ByteArray) -> Unit,
    private val onFallback: (LanAudio, ByteArray, Long) -> Unit,
    private val onFirstAudioSent: ((LanAudio) -> Unit)? = null,
    private val onOfferChanged: ((LanAudio) -> Unit)? = null
) : Closeable {
    private data class Peer(val channel: DatagramChannel, val address: InetSocketAddress)
    private data class Route(val peer: Peer, val path: LanAudioPath, val expires: Long, val mediaAt: Long)
    private data class Packet(val bytes: ByteArray, val expires: Long)
    private data class Binding(val address: Inet4Address?, val network: Network?)
    private data class Challenge(val first: Long, val last: Long)

    private val sender = initialOffer == null
    private val selector = Selector.open()
    private val channels = linkedMapOf<Binding, DatagramChannel>()
    private var listenPort = 0
    private val pending = ArrayBlockingQueue<Packet>(5)
    private val stability = LanAudioStability()
    @Volatile private var closed = false
    @Volatile private var route: Route? = null
    @Volatile var offer = initialOffer ?: LanAudioOffer(0, emptyList())
        private set
    @Volatile private var receivedProof = false
    private val challenges = LinkedHashMap<Peer, Challenge>()
    private var echo = 0L
    private var firstProbe = 0L
    private var lastProbe = 0L
    private var sentAudio = false
    private var reportedWifi = false

    fun updateOffer(message: JSONObject) {
        if (sender || closed) return
        val next = LanAudioOffer.read(message) ?: return
        if (!offer.acceptsRefresh(next)) return
        offer = next
        runCatching { selector.wakeup() }
    }

    fun probePhase() = when {
        closed -> "closed"
        ready() -> "ready"
        activeRoute(SystemClock.elapsedRealtime()) != null -> "stabilizing"
        receivedProof -> "no_current_round_trip"
        else -> "no_authenticated_probe"
    }

    fun ready(): Boolean = !closed && mediaRoute(SystemClock.elapsedRealtime()) != null

    fun send(bytes: ByteArray, expires: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (closed || expires <= now || mediaRoute(now) == null) return false
        val packet = Packet(bytes, expires)
        if (!pending.offer(packet)) {
            pending.poll()
            if (!pending.offer(packet)) return false
        }
        runCatching { selector.wakeup() }
        return true
    }

    // send() is safe from capture/encode threads: bounded ArrayBlockingQueue, volatile route/closed
    // state, and Selector.wakeup(). The worker owns all socket reads and writes.

    fun discardPending() = pending.clear()

    private fun activeRoute(now: Long) = route?.takeIf {
        it.expires > now && (sender || offer.allows(it.peer.address))
    }

    private fun mediaRoute(now: Long) = activeRoute(now)?.takeIf { now >= it.mediaAt }

    private fun run() {
        val buffer = ByteBuffer.allocate(Wire.AudioSeal.MAX_AUDIO + Wire.AudioSeal.OVERHEAD + 1)
        val bindings = currentBindings
        var nextBindingCheck = 0L
        var nextProbe = 0L
        var targetOffset = 0
        var probeRevision = offer.revision
        try {
            while (!closed) {
                val now = SystemClock.elapsedRealtime()
                expireRoute(now)
                if (bindings != null && now >= nextBindingCheck) {
                    runCatching { bindings() }.getOrNull()?.let(::refreshChannels)
                    if (sender) {
                        val next = offer.replacingTargets(listenTargets())
                        if (next != offer) {
                            offer = next
                            onOfferChanged?.invoke(this)
                        }
                    }
                    nextBindingCheck = now + BINDING_CHECK_MS
                }
                reportMediaRoute(now)
                val destination = offer
                if (!sender && probeRevision != destination.revision) {
                    probeRevision = destination.revision
                    if (activeRoute(now) == null) {
                        firstProbe = 0L
                        lastProbe = 0L
                        nextProbe = 0L
                    }
                }
                val targets = destination.targets
                if (!sender && targets.isNotEmpty() && channels.isNotEmpty() && now >= nextProbe) {
                    if (firstProbe == 0L) firstProbe = now
                    lastProbe = now
                    val peer = activeRoute(now)?.peer
                    if (peer == null) {
                        for (i in targets.indices) {
                            val target = targets[(targetOffset + i) % targets.size]
                            proof.probeEach(now, channels.values) { channel, packet ->
                                write(packet, Peer(channel, target))
                            }
                        }
                        targetOffset = (targetOffset + 1) % targets.size
                    } else write(proof.packet(now, echo), peer)
                    nextProbe = now + LanAudioProof.INTERVAL_MS
                }
                repeat(5) {
                    val packet = pending.poll() ?: return@repeat
                    val at = SystemClock.elapsedRealtime()
                    if (packet.expires <= at) return@repeat
                    val active = mediaRoute(at)
                    if (active != null && write(packet.bytes, active.peer)) {
                        stability.packetSent()
                        if (!sentAudio) {
                            sentAudio = true
                            onFirstAudioSent?.invoke(this)
                        }
                    } else {
                        if (active != null && stability.sendFailed()) clearRoute(at, "repeated UDP send failures")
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
                        val address = try {
                            channel.receive(buffer) as? InetSocketAddress ?: break
                        } catch (error: IOException) {
                            if (bindings == null) throw error
                            channels.values.remove(channel)
                            closeChannel(channel)
                            break
                        }
                        if (buffer.position() == buffer.capacity()) continue
                        receive(buffer.array().copyOf(buffer.position()), Peer(channel, address))
                    }
                }
            }
        } catch (_: IOException) {
            // A lost Wi-Fi socket leaves the BLE media path available.
        } finally {
            clearRoute(SystemClock.elapsedRealtime(), "Wi-Fi worker stopped")
            if (!closed) {
                while (true) {
                    val packet = pending.poll() ?: break
                    onFallback(this, packet.bytes, packet.expires)
                }
            }
            channels.values.forEach { runCatching { it.close() } }
            runCatching { selector.close() }
        }
    }

    private fun refreshChannels(bindings: List<Binding>) {
        // The socket can change while the call's proof and its sequence counters stay live.
        val iterator = channels.iterator()
        while (iterator.hasNext()) {
            val (binding, channel) = iterator.next()
            if (binding in bindings) continue
            iterator.remove()
            closeChannel(channel)
        }
        for (binding in bindings) {
            if (channels.size == MAX_HOSTS) break
            if (binding in channels || sender && channels.keys.any { it.address == binding.address }) continue
            val channel = openChannel(selector, binding, listenPort)
                ?: (if (sender && channels.isEmpty() && listenPort != 0) openChannel(selector, binding, 0) else null)
                ?: continue
            channels[binding] = channel
            if (sender) listenPort = (channel.localAddress as InetSocketAddress).port
        }
    }

    private fun listenTargets() = channels.values.map { it.localAddress as InetSocketAddress }
        .sortedBy { it.address.hostAddress }

    private fun closeChannel(channel: DatagramChannel) {
        if (route?.peer?.channel === channel) clearRoute(SystemClock.elapsedRealtime(), "local Wi-Fi socket closed")
        challenges.keys.removeAll { it.channel === channel }
        runCatching { channel.close() }
    }

    private fun receive(bytes: ByteArray, peer: Peer) {
        if (closed || !localAddress(peer.address.address) || (!sender && !offer.allows(peer.address))) return
        val now = SystemClock.elapsedRealtime()
        expireRoute(now)
        if (bytes.firstOrNull() == LanAudioProof.TYPE) {
            if (activeRoute(now)?.let { it.peer != peer } == true) return
            val ping = proof.read(bytes) ?: return
            receivedProof = true
            if (sender) {
                val previous = challenges.remove(peer)?.takeIf { LanAudioProof.fresh(it.last, now) }
                if (previous != null && ping.echo in previous.first..previous.last && LanAudioProof.fresh(ping.echo, now)) {
                    confirmRoute(peer, now, ping.echo + LanAudioProof.TIMEOUT_MS)
                }
                if (challenges.size == MAX_HOSTS) challenges.remove(challenges.keys.first())
                challenges[peer] = Challenge(previous?.first ?: now, now)
                write(proof.packet(now, ping.time), peer)
            } else if (ping.echo in firstProbe..lastProbe && LanAudioProof.fresh(ping.echo, now)) {
                echo = ping.time
                confirmRoute(peer, now, ping.echo + LanAudioProof.TIMEOUT_MS)
            }
        } else if (bytes.firstOrNull() == 5.toByte() && bytes.size > Wire.AudioSeal.OVERHEAD &&
            (activeRoute(now)?.peer == peer ||
                sender && challenges[peer]?.let { LanAudioProof.fresh(it.last, now) } == true)) {
            onAudio(this, bytes)
        }
    }

    private fun write(bytes: ByteArray, peer: Peer): Boolean = try {
        peer.channel.send(ByteBuffer.wrap(bytes), peer.address) == bytes.size
    } catch (_: IOException) {
        false
    }

    private fun confirmRoute(peer: Peer, now: Long, expires: Long) {
        val current = route?.takeIf { it.peer == peer }
        if (current != null) {
            route = current.copy(expires = expires)
        } else {
            val local = (peer.channel.localAddress as InetSocketAddress).address
            val path = LanAudioPath(local, peer.address.address)
            route = Route(peer, path, expires, stability.mediaAt(now, path))
        }
    }

    private fun expireRoute(now: Long) {
        val current = route ?: return
        if (now >= current.expires) clearRoute(now, "round trip expired")
        else if (!sender && !offer.allows(current.peer.address)) clearRoute(now, "sender endpoint changed")
    }

    private fun clearRoute(now: Long, reason: String) {
        val previous = route ?: return
        route = null
        echo = 0
        val heldForCall = stability.routeLost(now, previous.mediaAt, previous.path)
        reportMediaRoute(now, if (heldForCall) "$reason, Wi-Fi path unstable" else reason)
    }

    private fun reportMediaRoute(now: Long, reason: String? = null) {
        val usingWifi = mediaRoute(now) != null
        if (!closed && usingWifi != reportedWifi) {
            val transport = if (usingWifi) "direct Wi-Fi" else "Bluetooth"
            Log.i("EzcallLanAudio", "Call audio using $transport" + if (reason != null) " ($reason)" else "")
        }
        reportedWifi = usingWifi
    }

    override fun close() {
        closed = true
        pending.clear()
        // The worker owns socket cleanup. Wake it even when the network is idle.
        runCatching { selector.wakeup() }
    }

    private fun start(bindings: List<Binding> = emptyList()): LanAudio {
        try {
            if (sender) {
                refreshChannels(bindings)
                if (channels.isEmpty() && onOfferChanged == null) throw IOException("No Wi-Fi socket could be opened")
                offer = LanAudioOffer(if (onOfferChanged == null) 0 else 1, listenTargets())
            }
            thread(name = "ezcall-wifi-audio", isDaemon = true) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                run()
            }
            return this
        } catch (error: Exception) {
            channels.values.forEach { runCatching { it.close() } }
            selector.close()
            throw error
        }
    }

    companion object {
        const val DIAL_PREPARE_CAPABILITY = "lan_audio_dial"
        const val PREPARE_CAPABILITY = "lan_audio_prepare"
        const val PREPARE_MESSAGE = "audio_prepare"
        const val PREPARED_FIELD = "lan_prepared"
        const val PREPARE_TIMEOUT_MS = 60_000L
        const val KEEP_CAPABILITY = "lan_audio_keep"
        const val REFRESH_CAPABILITY = "lan_audio_refresh"
        const val REFRESH_MESSAGE = "audio_lan"
        internal const val MAX_HOSTS = 4
        private const val BINDING_CHECK_MS = 1_000L

        fun listen(context: Context, key: ByteArray, onAudio: (LanAudio, ByteArray) -> Unit,
                   onFallback: (LanAudio, ByteArray, Long) -> Unit,
                   onFirstAudioSent: (LanAudio) -> Unit,
                   onOfferChanged: ((LanAudio) -> Unit)? = null): LanAudio? = runCatching {
            val bindings = if (onOfferChanged == null) localBindings(context)
                else runCatching { localBindings(context) }.getOrDefault(emptyList())
            val refresh = onOfferChanged?.let { { localBindings(context) } }
            LanAudio(null, LanAudioProof(key, sender = true), refresh, onAudio, onFallback,
                onFirstAudioSent, onOfferChanged).start(bindings)
        }.getOrNull()

        fun wifiAddresses(context: Context): List<Inet4Address> =
            localBindings(context).mapNotNull { it.address }.distinct()

        private fun localBindings(context: Context): List<Binding> {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val wifi = manager.wifiBindings()
            // The hotspot interface is owned by tethering, outside ConnectivityManager's Wi-Fi client networks.
            val hotspot = NetworkInterface.getNetworkInterfaces().toList().asSequence()
                .filter { it.isUp && isWifiInterface(it.name) }
                .flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>().filter(::localAddress).map { Binding(it, null) }.toList()
            // Tethering can expose the same IP as a managed Wi-Fi Network. Keep the address-only
            // option in case Android refuses to attach an app socket to that Network.
            return (wifi + hotspot).distinct()
        }

        fun connect(context: Context, message: JSONObject, key: ByteArray, onAudio: (LanAudio, ByteArray) -> Unit,
                    onFallback: (LanAudio, ByteArray, Long) -> Unit): LanAudio? = runCatching {
            val offer = LanAudioOffer.read(message) ?: return null
            val manager = context.getSystemService(ConnectivityManager::class.java)
            LanAudio(offer, LanAudioProof(key, sender = false), { manager.wifiBindings() }, onAudio, onFallback).start()
        }.getOrNull()

        private fun openChannel(selector: Selector, binding: Binding, port: Int): DatagramChannel? {
            val channel = try {
                DatagramChannel.open()
            } catch (_: IOException) {
                return null
            }
            return try {
                binding.network?.bindSocket(channel.socket())
                channel.bind(InetSocketAddress(binding.address, port))
                channel.configureBlocking(false)
                channel.register(selector, SelectionKey.OP_READ)
                channel
            } catch (_: Exception) {
                runCatching { channel.close() }
                null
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

internal data class LanAudioPath(val local: InetAddress, val remote: InetAddress)

/** Egress waits for a stable proof after fallback. Incoming media can still use a proved path. */
internal class LanAudioStability {
    private val shortLosses = linkedMapOf<LanAudioPath, Int>()
    private var recovering = false
    private var failedWrites = 0

    fun mediaAt(now: Long, path: LanAudioPath): Long = when (shortLosses[path]) {
        null -> now + if (recovering) 1_200 else 300
        1 -> now + 2_400
        else -> Long.MAX_VALUE
    }

    fun packetSent() {
        failedWrites = 0
    }

    fun sendFailed() = ++failedWrites >= 3

    fun routeLost(now: Long, mediaAt: Long, path: LanAudioPath): Boolean {
        failedWrites = 0
        if (now < mediaAt) return false
        recovering = true
        if (now - mediaAt >= 15_000) {
            shortLosses.remove(path)
            return false
        }
        // A new socket port can be a retry on the same failing pair of IP addresses.
        val losses = (shortLosses[path] ?: 0) + 1
        if (path !in shortLosses && shortLosses.size == 16) shortLosses.remove(shortLosses.keys.first())
        shortLosses[path] = losses
        return losses >= 2
    }
}

internal data class LanAudioOffer(val revision: Int, val targets: List<InetSocketAddress>) {
    fun allows(address: InetSocketAddress) = address in targets

    fun acceptsRefresh(next: LanAudioOffer) = revision > 0 && next.revision > revision

    fun replacingTargets(next: List<InetSocketAddress>) =
        if (targets == next) this else LanAudioOffer(revision + 1, next)

    fun write(message: JSONObject): JSONObject = message.apply {
        if (revision > 0) put("lan_revision", revision)
        if (targets.isNotEmpty()) put("lan_port", targets.first().port)
        put("lan_hosts", JSONArray(targets.map { it.address.hostAddress }))
    }

    companion object {
        fun read(message: JSONObject): LanAudioOffer? {
            val revision = if (message.has("lan_revision")) {
                (message.opt("lan_revision") as? Int)?.takeIf { it > 0 } ?: return null
            } else 0
            val hosts = message.optJSONArray("lan_hosts") ?: return null
            if (hosts.length() == 0) {
                return if (revision > 0 && !message.has("lan_port")) LanAudioOffer(revision, emptyList()) else null
            }
            val port = message.optInt("lan_port")
            if (port !in 1024..65535 || hosts.length() > LanAudio.MAX_HOSTS) return null
            val targets = (0 until hosts.length()).mapNotNull { LanAudio.parseAddress(hosts.optString(it)) }
                .distinct().map { InetSocketAddress(it, port) }
            return targets.takeIf { it.isNotEmpty() }?.let { LanAudioOffer(revision, it) }
        }
    }
}

internal class LanAudioProof(key: ByteArray, sender: Boolean) {
    data class Ping(val time: Long, val echo: Long)

    // Audio uses nonce directions 1 and 2. Probes use 3 and 4 with independent counters.
    private val seal = Wire.AudioSeal(key, if (sender) 3 else 4, if (sender) 4 else 3)

    fun packet(time: Long, echo: Long): ByteArray =
        byteArrayOf(TYPE) + seal.seal(ByteBuffer.allocate(16).putLong(time).putLong(echo).array())

    fun <T> probeEach(time: Long, candidates: Iterable<T>, send: (T, ByteArray) -> Unit) {
        candidates.forEach { send(it, packet(time, 0)) }
    }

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
