package app.ezcall.android

import android.content.Context
import android.os.Handler
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object InternetSignal {
    fun room(secret: ByteArray) = Wire.hmac(secret, "ezcall/v1/room".toByteArray()).toHexString()

    fun encrypt(secret: ByteArray, id: String, role: String, data: ByteArray): ByteArray {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        return iv + cipher(Cipher.ENCRYPT_MODE, secret, id, role, iv).doFinal(data)
    }

    fun decrypt(secret: ByteArray, id: String, role: String, data: ByteArray): ByteArray {
        require(data.size in 29..36000)
        return cipher(Cipher.DECRYPT_MODE, secret, id, role, data.copyOf(12)).doFinal(data, 12, data.size-12)
    }

    private fun cipher(mode: Int, secret: ByteArray, id: String, role: String, iv: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            val key = Wire.hmac(secret, "ezcall/v1/sdp/$id/$role".toByteArray())
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        }
}

// Only an authenticated path lost after a default-network change gets a fast reconnect.
internal fun lostOnHandoff(authenticated: Boolean, initial: Long, current: Long) =
    authenticated && initial != 0L && current != 0L && initial != current

// One negotiation per instance. The relay never sees the SDP, control frames or audio.
internal class InternetLink(
    context: Context, private val handler: Handler, keys: List<ByteArray>, private val sender: Boolean,
    private val opened: () -> Unit, private val packet: (ByteArray) -> Unit,
    private val media: (ByteArray) -> Unit, private val ended: () -> Unit
) : PeerConnection.Observer {
    private val app = context.applicationContext
    private val secrets = keys.associate { InternetSignal.room(it) to it.copyOf() }
    private var socket: WebSocket? = null
    private var peer: PeerConnection? = null
    private var control: DataChannel? = null
    private var audio: DataChannel? = null
    private lateinit var key: ByteArray
    private lateinit var id: String
    private var sent = false
    private var received = false
    private var stopped = false
    private var connected = false
    private val timeout = Runnable {
        android.util.Log.i("EzcallInternet", "Negotiation timed out sent=$sent received=$received")
        fail()
    }
    private val publish = Runnable { runChecked { publishDescription(deadline = true) } }
    private var waitingForNetwork = false
    private val recheckCandidates = Runnable {
        runChecked {
            if (peer?.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE)
                publishDescription(deadline = true)
        }
    }
    private val disconnect = Runnable { fail() }
    private var awaitingIce = false
    var handoffRetry = false
        private set

    // The sender also listens on the legacy hubs. The receiver visits one at a time
    // so only one matching hub can start a negotiation.
    private val waiting = mutableMapOf<Int, WebSocket>()
    private val retry = Array(InternetRoutes.hosts.size) { index -> Runnable { runChecked { listen(index) } } }
    private val delays = LongArray(InternetRoutes.hosts.size) { 3000L }
    private var receiverIndex = 0
    private var firstVisit = true
    private fun networkId() = app.getSystemService(ConnectivityManager::class.java)?.activeNetwork?.networkHandle ?: 0L
    private var network = 0L
    private var matchedRoom: String? = null
    private var authenticated = false
    private val useRelay get() = secrets.keys.any { hints.prefer(it, network, android.os.SystemClock.elapsedRealtime()) }
    private var lastRoute = "unknown"
    private val inspectRoute = Runnable { observeRoute() }
    private val setupLimit = Runnable { if (!connected && !relayOffered) fail() }
    val fastRelayRetry get() = sent && received && !relayOffered && !authenticated
    private var relayOffered = false
    private var ticketPending = false
    private var generation = 0
    private var ticket: String? = null
    private val usedHubs = mutableSetOf<Int>()
    private var failedHubs = 0
    private val openHubs = mutableSetOf<Int>()
    private var lastFailure = RouteState.CONNECTING
    val state: RouteState get() = when {
        stopped -> lastFailure
        socket != null -> RouteState.CONNECTING
        openHubs.isNotEmpty() -> RouteState.WAITING
        InternetRoutes.retryAfterMs() > 0 -> RouteState.LIMITED
        else -> lastFailure
    }
    private val switchHub = Runnable {
        runChecked {
            if (socket == null) {
                val previous = waiting.remove(receiverIndex)
                if (!openHubs.remove(receiverIndex) && previous != null)
                    InternetRoutes.rotate(receiverIndex, previous.request().url.host)
                previous?.cancel()
                receiverIndex = (receiverIndex + 1) % retry.size
                listen(receiverIndex)
            }
        }
    }

    fun start() {
        network = networkId()
        val first = if (useRelay) 0 else InternetRoutes.preferred()
        failedHubs = 0
        lastFailure = RouteState.CONNECTING
        authorize(first, initial = true)
    }

    private val authorization get() = "EZ " + (if (sender) "s" else "r") + " " + secrets.keys.joinToString(" ")

    private fun authorize(index: Int, initial: Boolean = false) {
        if (ticketPending || stopped || socket != null) return
        ticketPending = true
        val current = generation
        val auth = authorization
        proofExecutor.execute {
            val result = runCatching { RelayProof.issue(app, auth).getString("ticket") }.getOrNull()
            post {
                if (current != generation || socket != null) return@post
                ticketPending = false
                if (result == null) {
                    lastFailure = RouteState.UNREACHABLE
                    if (waiting.isEmpty()) fail()
                    else handler.postDelayed(retry[index], 30000)
                    return@post
                }
                ticket = result
                usedHubs.clear()
                ticketDeadline = android.os.SystemClock.elapsedRealtime() + 100_000L
                listen(index)
                if (sender && (initial || waiting.isNotEmpty())) for (step in 1 until retry.size) {
                    val other = (index + step) % retry.size
                    if (other !in waiting) {
                        handler.removeCallbacks(retry[other])
                        handler.postDelayed(retry[other], step * 1500L)
                    }
                }
            }
        }
    }

    private var ticketDeadline = 0L
    fun authenticated() {
        if (stopped || authenticated) return
        authenticated = true
        handler.postDelayed(inspectRoute, 1000)
    }

    private var path = CallPath.Info()
    private var inspectedAt = -5000L
    fun pathInfo(): CallPath.Info {
        val now = android.os.SystemClock.elapsedRealtime()
        if (authenticated && now - inspectedAt >= 5000) {
            inspectedAt = now
            observeRoute(refreshOnly = true)
        }
        return path
    }

    fun sampleCall(event: String) = observeRoute(event)
    private fun observeRoute(event: String? = null, refreshOnly: Boolean = false) {
        val pc = peer ?: return
        if (!connected || stopped) return
        pc.getStats { report ->
            val info = CallPath.inspect(report.statsMap.mapValues { it.value.members })
            val route = info.route
            if (event != null && sender) proofExecutor.execute {
                runCatching { RelayProof.issue(app, "sample $event $route") }
            }
            post {
                if (authenticated) path = info
                if (authenticated && route != "unknown") {
                    matchedRoom?.let { hints.remember(it, networkId(), android.os.SystemClock.elapsedRealtime(), route) }
                    if (route != lastRoute) android.util.Log.i("EzcallInternet","Selected ICE path=$route")
                    lastRoute = route
                }
                if (relayOffered && event == null && !refreshOnly) handler.postDelayed(inspectRoute, 45000L)
            }
        }
    }

    fun handshakeFailed() {
        if (fastRelayRetry) matchedRoom?.let { hints.remember(it, network, android.os.SystemClock.elapsedRealtime(), "failed") }
    }

    private fun listen(index: Int) {
        if (stopped || socket != null || index in waiting) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (blockedUntil[index] > now) {
            if (sender) handler.postDelayed(retry[index], blockedUntil[index] - now)
            else if (blockedUntil.min() <= now) listen((index + 1) % retry.size)
            else handler.postDelayed(retry[index], blockedUntil.min() - now)
            return
        }
        if (index in usedHubs || now >= ticketDeadline) { authorize(index); return }
        usedHubs.add(index)
        val request = Request.Builder().url("wss://${InternetRoutes.host(index)}/v1/link")
            .header("Authorization", authorization).header("X-EZ-Ticket", checkNotNull(ticket))
            .apply { if (index == 0) header("X-EZ-Turn", "1") }
            .apply { if (useRelay) header("X-EZ-Relay", "retry") }.build()
        if (!sender) {
            receiverIndex = index
            handler.removeCallbacks(switchHub)
            handler.postDelayed(switchHub, if (firstVisit) 5000 else 60000)
            firstVisit = false
        }
        waiting[index] = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = post {
                if (waiting[index] === webSocket) {
                    InternetRoutes.opened(index, android.os.SystemClock.elapsedRealtime() - now)
                    openHubs.add(index)
                    failedHubs = 0
                    delays[index] = 3000L
                    android.util.Log.i("EzcallInternet", "Signaling ready hub=$index")
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = post {
                if (socket == null && waiting[index] === webSocket) {
                    socket = webSocket
                    waiting.remove(index)
                    cancelWaiting()
                    android.util.Log.i("EzcallInternet", "Selected hub=$index")
                    create(JSONObject(text), index)
                } else if (socket === webSocket) {
                    require(!received && text.length <= 48000)
                    received = true
                    val bytes = InternetSignal.decrypt(key, id, if (sender) "r" else "s", Base64.decode(text, Base64.NO_WRAP))
                    val type = if (sender) SessionDescription.Type.ANSWER else SessionDescription.Type.OFFER
                    val description = Wire.decode(bytes)
                    logCandidates("remote", description)
                    if (sender && !relayOffered) handler.postDelayed(setupLimit, 9500L)
                    peer!!.setRemoteDescription(observer { if (!sender) createDescription() },
                        SessionDescription(type, description))
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                post { unavailable(index, webSocket, null) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post {
                unavailable(index, webSocket, response)
            }
        })
    }

    private fun unavailable(index: Int, webSocket: WebSocket, response: Response?) {
        if (socket === webSocket) {
            if (!received || !sent) fail()
            return
        }
        if (waiting[index] !== webSocket) return
        waiting.remove(index)
        openHubs.remove(index)
        lastFailure = RouteState.UNREACHABLE
        if (response?.code != 429) InternetRoutes.rotate(index, webSocket.request().url.host)
        if (response?.code == 429) {
            val seconds = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1,86400) ?: 60L
            blockedUntil[index] = android.os.SystemClock.elapsedRealtime() + seconds * 1000
        }
        android.util.Log.i("EzcallInternet","Signaling unavailable hub=$index http=${response?.code}")
        if (sender) {
            handler.postDelayed(retry[index], delays[index] + kotlin.random.Random.nextLong(800))
            delays[index] = (2 * delays[index]).coerceAtMost(120000)
        } else {
            handler.removeCallbacks(switchHub)
            if (++failedHubs < InternetRoutes.hosts.sumOf { it.size } && InternetRoutes.retryAfterMs() == 0L)
                listen((index + 1) % retry.size) else fail()
        }
    }

    private fun cancelWaiting() {
        generation++
        ticketPending = false
        ticket = null
        ticketDeadline = 0L
        handler.removeCallbacks(switchHub)
        retry.forEach { handler.removeCallbacks(it) }
        waiting.values.forEach { it.cancel() }
        waiting.clear()
        openHubs.clear()
    }

    fun networkRestored() {
        if (stopped || connected || peer != null || socket != null) return
        cancelWaiting()
        delays.fill(3000L)
        firstVisit = true
        start()
    }

    private fun create(config: JSONObject, index: Int) {
        android.util.Log.i("EzcallInternet", "Signaling matched, relay offered=" + config.has("username"))
        id = config.getString("id")
        require(id.matches(Regex("[a-f0-9-]{36}")))
        val room = config.getString("key")
        key = requireNotNull(secrets[room])
        matchedRoom = room
        val servers = mutableListOf(PeerConnection.IceServer.builder(
            listOf("stun:turn.nian.trade:3478", "stun:stun.cloudflare.com:3478")).createIceServer())
        val independent = index == 0 && config.optString("provider") != "cloudflare"
        relayOffered = config.has("username")
        if (relayOffered) {
            val host = if (independent) "turn.nian.trade" else "turn.cloudflare.com"
            val fallback = if (independent) "turn:$host:3478?transport=tcp" else "turns:$host:443?transport=tcp"
            servers += PeerConnection.IceServer.builder(listOf("turn:$host:3478?transport=udp",
                "turns:$host:5349?transport=tcp", fallback))
                .setUsername(config.getString("username")).setPassword(config.getString("credential")).createIceServer()
            if (independent) config.optJSONArray("relays")?.let { relays ->
                for (i in 0 until minOf(3, relays.length())) {
                    val relay = relays.optJSONObject(i) ?: continue
                    val ip = relay.optString("ip")
                    val parts = ip.split('.')
                    if (parts.size != 4 || parts.any { it.toUByteOrNull()?.toString() != it }) continue
                    val password = relay.optString("credential")
                    if (!password.matches(Regex("[A-Za-z0-9+/]{27}="))) continue
                    servers += PeerConnection.IceServer.builder(listOf("turn:$ip:3478?transport=udp",
                        "turn:$ip:3478?transport=tcp")).setUsername(config.getString("username"))
                        .setPassword(password).createIceServer()
                }
            }
        }
        val rtc = PeerConnection.RTCConfiguration(servers)
        // Prefer the app's active VPN without binding sockets to a physical network.
        // Leave ordinary ICE candidates eligible when the OS permits them.
        if (InternetRoutes.preferVpn(useRelay, InternetRoutes.vpnAvailable(app))) {
            rtc.networkPreference = PeerConnection.AdapterType.VPN
        }
        // Keep direct pairs eligible when TURN was needed initially. ICE can
        // change the selected pair without breaking the existing data channels.
        if (relayOffered) rtc.iceBackupCandidatePairPingInterval = 5000
        peer = checkNotNull(factory(app).createPeerConnection(rtc, this))
        control = channel(false)
        audio = channel(true)
        handler.postDelayed(timeout, 35000)
        if (sender) createDescription()
    }

    private fun channel(voice: Boolean): DataChannel {
        val options = DataChannel.Init().apply {
            negotiated = true
            id = if (voice) 2 else 0
            if (voice) { ordered = false; maxRetransmits = 0 }
        }
        val channel = peer!!.createDataChannel(if (voice) "voice" else "control", options)
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = post {
                when (channel.state()) {
                    DataChannel.State.OPEN -> if (!voice && !connected) {
                        connected = true
                        handler.removeCallbacks(setupLimit)
                        handler.removeCallbacks(timeout)
                        opened()
                    }
                    DataChannel.State.CLOSING, DataChannel.State.CLOSED -> fail()
                    else -> Unit
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (!buffer.binary || buffer.data.remaining() !in 1..(if (voice) 1100 else Wire.MAX_FRAME)) {
                    post { fail() }
                    return
                }
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                post { if (voice) media(bytes) else packet(bytes) }
            }
        })
        return channel
    }

    private fun observer(done: () -> Unit): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) = post {
            peer!!.setLocalDescription(observer { handler.postDelayed(publish, 8500) }, sdp)
        }
        override fun onSetSuccess() = post(done)
        override fun onCreateFailure(reason: String) = post { fail() }
        override fun onSetFailure(reason: String) = post { fail() }
    }

    private fun createDescription() {
        if (sender) peer!!.createOffer(observer {}, MediaConstraints())
        else peer!!.createAnswer(observer {}, MediaConstraints())
    }

    private fun logCandidates(side: String, description: String) {
        // Only aggregate counts. Never log the SDP, credentials, addresses or ports.
        val rows = description.lineSequence().filter { it.startsWith("a=candidate:") }.toList()
        val udp = rows.filter { it.contains(" udp ", ignoreCase = true) }
        val host = udp.count { it.contains(" typ host") }
        val mapped = udp.count { it.contains(" typ srflx") }
        val relay = udp.count { it.contains(" typ relay") }
        android.util.Log.i("EzcallInternet", "$side candidates total=${rows.size} udpHost=$host mapped=$mapped relay=$relay")
    }

    private fun publishDescription(deadline: Boolean = false) {
        if (sent) return
        val description = peer?.localDescription?.description ?: return
        // Some Android VPNs report COMPLETE before the initial network callbacks.
        // Our signaling protocol forwards only one SDP. Give late interfaces a short
        // grace period, retaining the normal 8.5 s cap if gathering resumes.
        if (InternetRoutes.waitForNetwork(description, deadline)) {
            if (!waitingForNetwork) {
                waitingForNetwork = true
                handler.postDelayed(recheckCandidates, 1200)
            }
            return
        }
        handler.removeCallbacks(recheckCandidates)
        handler.removeCallbacks(publish)
        logCandidates("local", description)
        val sdp = description.toByteArray()
        val sealed = InternetSignal.encrypt(key,id,if (sender) "s" else "r",sdp)
        check(socket!!.send(Base64.encodeToString(sealed, Base64.NO_WRAP)))
        sent = true
    }

    fun queued() = control?.bufferedAmount() ?: Long.MAX_VALUE
    fun send(bytes: ByteArray, voice: Boolean = false): Boolean {
        val channel = (if (voice) audio else control) ?: return false
        if (!connected || channel.state() != DataChannel.State.OPEN) return false
        if (voice && channel.bufferedAmount() > 4096) return false
        val accepted = channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes),true))
        if (!accepted && !voice) post { fail() }
        return accepted
    }

    private fun post(action: () -> Unit) { handler.post { runChecked(action) } }
    private fun runChecked(action: () -> Unit) {
        if (!stopped) try { action() } catch (_: Exception) { fail() } catch (_: LinkageError) { fail() }
    }
    private fun fail() {
        if (stopped) return
        handoffRetry = authenticated && InternetRoutes.retryAfterMs() == 0L &&
            lostOnHandoff(authenticated, network, runCatching { networkId() }.getOrDefault(0L))
        if (socket != null && !authenticated) {
            lastFailure = RouteState.ICE_FAILED
            handshakeFailed()
        }
        if (InternetRoutes.retryAfterMs() > 0) lastFailure = RouteState.LIMITED
        close()
        ended()
    }
    fun close() {
        if (stopped) return
        stopped = true
        connected = false
        listOf(timeout,publish,recheckCandidates,disconnect,inspectRoute,setupLimit).forEach { handler.removeCallbacks(it) }
        cancelWaiting()
        socket?.cancel()
        for (c in listOfNotNull(control,audio)) { c.unregisterObserver(); c.dispose() }
        control = null
        audio = null
        peer?.dispose()
        peer = null
        secrets.values.forEach { it.fill(0) }
    }
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = post {
        if (state == PeerConnection.IceGatheringState.COMPLETE) publishDescription()
    }
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = post {
        android.util.Log.i("EzcallInternet", "ICE state=$state")
        when (state) {
            PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> fail()
            PeerConnection.IceConnectionState.DISCONNECTED -> if (!awaitingIce) {
                awaitingIce = true
                handler.postDelayed(disconnect, 6000)
            }
            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                awaitingIce = false
                handler.removeCallbacks(disconnect)
            }
            else -> Unit // CHECKING is not proof of recovery.
        }
    }
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onRenegotiationNeeded() = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) = post { channel.dispose(); fail() }

    companion object {
        private val hints = RelayHints()
        private val proofExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        private val blockedUntil = InternetRoutes.blockedUntil
        private val client by lazy { OkHttpClient.Builder().followRedirects(false).connectTimeout(6, TimeUnit.SECONDS)
            .pingInterval(45, TimeUnit.SECONDS).build() }
        private var shared: PeerConnectionFactory? = null
        @Synchronized private fun factory(app: Context): PeerConnectionFactory {
            shared?.let { return it }
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                .setEnableInternalTracer(false).createInitializationOptions())
            return PeerConnectionFactory.builder().createPeerConnectionFactory().also { shared = it }
        }
    }
}


// The first validated network is startup, not a reconnect. Ignore capability
// churn on the same network and stale onLost callbacks after a handoff.
internal class NetworkRecovery(context: Context, private val handler: Handler, restored: () -> Unit) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private var running = false
    private var seen = false
    private var current: Network? = null
    private var validated = false
    private val resume = Runnable { if (running && validated) restored() }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (current != network) {
                current = network
                validated = false
                handler.removeCallbacks(resume)
            }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!running || current != network) return
            val usable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
            if (usable && !validated && seen) {
                handler.removeCallbacks(resume)
                handler.postDelayed(resume, 400)
            }
            if (!usable) handler.removeCallbacks(resume)
            validated = usable
            seen = true
        }
        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            validated = false
            seen = true
            handler.removeCallbacks(resume)
        }
    }

    fun start() {
        if (running) return
        val cm = manager ?: return
        current = null
        validated = false
        seen = runCatching { cm.activeNetwork == null }.getOrDefault(false)
        running = runCatching { cm.registerDefaultNetworkCallback(callback, handler) }.isSuccess
    }
    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(resume)
        runCatching { manager?.unregisterNetworkCallback(callback) }
    }
}
