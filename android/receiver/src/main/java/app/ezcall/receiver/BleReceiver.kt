package app.ezcall.receiver

import app.ezcall.android.InternetRoutes
import app.ezcall.android.LinkPreference
import app.ezcall.android.RouteState

import app.ezcall.android.ConnectionCheck
import app.ezcall.android.LinkIssue
import app.ezcall.android.LinkStage

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import app.ezcall.android.ezcallContext
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import app.ezcall.android.AudioTestLog
import app.ezcall.android.AudioTestMetric
import app.ezcall.android.BleAudioChannel
import app.ezcall.android.CallMedia
import app.ezcall.android.LanAudio
import app.ezcall.android.LocalHotspotProtocol
import app.ezcall.android.NativeCallOpus
import app.ezcall.android.Wire
import app.ezcall.android.bleWriteRetryDelay
import org.json.JSONObject

// Keep the normal 15 s deadline, but leave a short authentication window after slow discovery.
internal fun handshakeRemaining(elapsedMs: Long) = (15_000L - elapsedMs).coerceIn(5_000L, 15_000L)

internal fun scanWait(last: Long, now: Long) = (6_500L - (now - last)).coerceIn(0L, 6_500L)

/**
 * Limits how often one advertiser is retried. Unknown advertisers wait a fixed cooldown, while the
 * last authenticated Sender only backs off briefly (1 s, 2 s, 4 s… capped) so that a single failed
 * reconnect never consumes the whole call-recovery window.
 */
internal class ScanCooldown(
    private val cooldownMs: Long = 18_000,
    private val trustedBaseMs: Long = 1_000,
    private val trustedCapMs: Long = 8_000
) {
    private val blockedUntil = mutableMapOf<String, Long>()
    private var trustedFailures = 0
    var trusted: String? = null
        private set

    fun allows(address: String, now: Long): Boolean {
        blockedUntil.entries.removeAll { now >= it.value }
        return address !in blockedUntil
    }

    fun attempted(address: String, now: Long) {
        blockedUntil[address] = now + if (address == trusted) {
            (trustedBaseMs shl trustedFailures.coerceAtMost(16)).coerceAtMost(trustedCapMs).also {
                trustedFailures = (trustedFailures + 1).coerceAtMost(16)
            }
        } else cooldownMs
    }

    fun authenticated(address: String?) {
        if (address == null) return
        trusted = address
        trustedFailures = 0
        blockedUntil.remove(address)
    }

    fun clear(address: String?) {
        blockedUntil.remove(address ?: return)
    }
}

/** Control frames are sealed with a 25-byte header and tag and must fit one protocol frame. */
internal fun fitsControlFrame(plaintextBytes: Int) = plaintextBytes in 0..(Wire.MAX_FRAME - 25)

internal class BleAudioSubscription<T : Any>(private var pending: T?) {
    private var attempts = 0
    var inFlight = false
        private set
    val canRetry get() = pending != null && attempts == 1 && !inFlight

    fun start(attPayload: Int, subscribe: (T) -> Boolean): Boolean {
        val target = pending ?: return false
        if (attPayload < 100 || inFlight || attempts >= 2) return false
        attempts++
        inFlight = subscribe(target)
        return inFlight
    }

    fun complete(success: Boolean): Boolean {
        if (!inFlight) return false
        inFlight = false
        if (success) pending = null
        return true
    }
}

@SuppressLint("MissingPermission") // The service checks Nearby devices permission before starting.
internal class BleReceiver(
    private val context: Context,
    private val handler: Handler,
    private var secret: ByteArray,
    private var candidate: ByteArray?,
    /** Stores the key that worked and the next one. Returns false to keep the current key. */
    private val rekey: (used: ByteArray, next: ByteArray) -> Boolean,
    private val status: (String) -> Unit,
    private val message: (JSONObject) -> Unit,
    private val audio: (ByteArray) -> Unit,
    private val disconnected: () -> Unit,
    private val realCallLog: () -> AudioTestLog?,
    /** True during call recovery or while the user is looking at the app. */
    private val urgentScan: () -> Boolean = { false }
) {
    private data class Frame(val bytes: ByteArray, val queuedAt: Long, val pongId: String?)
    private data class MicrophonePacket(val bytes: ByteArray, val expiresAt: Long, val readyAt: Long)
    private var active = false
    private var saved = false
    private var online: app.ezcall.android.InternetLink? = null
    val internetConnected get() = online != null && ready && peer == null
    private var remoteOpened = false
    private var retryMs = 8000L
    private var lastInternetState = RouteState.IDLE
    fun internetPath() = if (internetConnected) online?.pathInfo() else null
    fun internetState() = when {
        !active || !saved -> RouteState.INACTIVE
        internetConnected -> RouteState.ONLINE
        ready -> RouteState.LOCAL
        InternetRoutes.retryAfterMs() > 0 -> RouteState.LIMITED
        else -> online?.state ?: lastInternetState
    }

    fun tryNow(): RouteState {
        if (!active || !saved || ready || InternetRoutes.retryAfterMs() > 0) return internetState()
        if (peer != null || remoteOpened || online?.state == RouteState.CONNECTING || !InternetRoutes.allowAttempt())
            return RouteState.BUSY
        if (online == null) {
            handler.removeCallbacks(tryInternet)
            startInternet()
        } else online?.networkRestored()
        return internetState()
    }
    private val tryInternet = Runnable { startInternet() }

    private fun scheduleInternet() {
        handler.removeCallbacks(tryInternet)
        if (active && saved && !ready && online == null)
            handler.postDelayed(tryInternet,retryMs + kotlin.random.Random.nextLong(1000))
    }

    private fun startInternet() {
        if (!active || !saved || ready || online != null) return
        if (peer != null) { scheduleInternet(); return }
        val keys = listOfNotNull(secret,candidate)
        val remote = app.ezcall.android.InternetLink(context,handler,keys,false,{
            check(active && !ready && peer == null)
            remoteOpened = true
            stopScan()
            handler.removeCallbacks(search)
            val h = Wire.CentralHello()
            hello = h
            check(online!!.send(Wire.receiverHello(h.request,keys)))
            handler.postDelayed(setupTimeout,15000)
        },{ receive(it,SystemClock.elapsedRealtime()) },{ if (ready) audio(it) },{
            lastInternetState = online?.state ?: RouteState.UNREACHABLE
            val quick = (online?.fastRelayRetry == true && retryMs >= 8000L) ||
                (online?.handoffRetry == true && LinkPreference.read(context) != LinkPreference.BLUETOOTH)
            online = null
            retryMs = if (quick) 1200L else (maxOf(4000L,retryMs)*2).coerceAtMost(120000)
            if (remoteOpened) retry("Looking for the sending phone…") else scheduleInternet()
        })
        online = remote
        remote.start()
    }
    private var scanner: BluetoothLeScanner? = null
    private var scan: ScanCallback? = null
    private var peer: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var audioRx: BluetoothGattCharacteristic? = null
    private var coc: BleAudioChannel? = null
    private var audioMedia: CallMedia? = null
    private var audioSubscription: BleAudioSubscription<BluetoothGattCharacteristic>? = null
    private var skipAudioOnce: BluetoothDevice? = null
    private var reader = Wire.Reader()
    private var hello: Wire.CentralHello? = null
    private var usesReceiverKeys = false
    private var session: Wire.Session? = null
    private var ready = false
    /** Set once the current link authenticated, so only real link losses notify [disconnected]. */
    private var linked = false
    private var discovering = false
    private var requestedPriority: Int? = null
    private var maxWrite = 20
    private var maxAudioWrite = 20
    private val frames = ArrayDeque<Frame>()
    private val microphonePackets = ArrayDeque<MicrophonePacket>()
    private var frameOffset = 0
    private var controlWriteRetries = 0
    private var controlRetryScheduled = false
    private val retryControlWrite = Runnable {
        controlRetryScheduled = false
        if (peer != null) guarded { pump() }
    }
    private var writing: BluetoothGattCharacteristic? = null
    private var writeStarted = 0L
    private var lastScan = -6_500L
    private var gattStartedAt = 0L
    private val tried = ScanCooldown()
    private val search = Runnable { startScan() }
    private val scanTimeout = Runnable {
        stopScan()
        startScan()
    }
    private val setupTimeout = Runnable {
        if (audioSubscription?.inFlight == true) retryAfterAudioSubscriptionTimeout()
        else {
            ConnectionCheck.signal(if (hello != null || session != null) LinkStage.AUTHENTICATION
                else if (discovering) LinkStage.SERVICES else LinkStage.GATT, LinkIssue.TIMEOUT)
            retry("The relay did not respond.")
        }
    }
    private val writeTimeout = Runnable {
        if (audioSubscription?.inFlight == true) {
            retryAfterAudioSubscriptionTimeout()
            return@Runnable
        }
        val channel = if (writing?.uuid == Wire.audioIn) "audio" else "control"
        frames.firstOrNull()?.pongId?.let {
            ConnectionCheck.pongInterrupted(it, timeout = true)
            Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_gatt_callback_timeout channel=$channel offset=$frameOffset")
        }
        val detail = "GATT $channel write timed out; queuedControl=${frames.size}"
        Log.w("EzcallReceiver", detail)
        realCallLog()?.add(detail)
        retry("The Bluetooth write timed out.", detail)
    }

    private val networkRecovery by lazy {
        app.ezcall.android.NetworkRecovery(context,handler) {
            if (active && saved && !ready && peer == null) {
                retryMs = 8000L
                handler.removeCallbacks(tryInternet)
                online?.networkRestored() ?: startInternet()
            }
        }
    }

    fun start(alreadyPaired: Boolean) {
        networkRecovery.start()
        active = true
        saved = alreadyPaired
        val preference = LinkPreference.read(context)
        retryMs = preference.delayMs
        scheduleInternet()
        if (saved && preference == LinkPreference.INTERNET) handler.postDelayed(search, 5500)
        else startScan()
    }

    fun routePreferenceChanged() {
        if (!active || !saved || ready || remoteOpened) return
        val preference = LinkPreference.read(context)
        if (!preference.allowsBluetooth(saved)) {
            handler.removeCallbacks(search)
            stopScan()
            if (peer != null) closePeer()
        }
        retryMs = preference.delayMs
        scheduleInternet()
        if (preference == LinkPreference.INTERNET) {
            handler.removeCallbacks(search)
            handler.postDelayed(search, 5500)
        } else startScan()
    }

    fun retryConnectionTest() {
        if (peer != null && !ready && hello == null && session == null) retry("Looking for the sending phone…")
    }

    /** Keep a recent scan alive if Reconnect is tapped repeatedly. */
    fun reconnectNow() {
        if (!active || ready) return
        tried.clear(tried.trusted)
        if (!LinkPreference.read(context).allowsBluetooth(saved)) {
            tryNow()
            return
        }
        if (peer != null || remoteOpened || scan != null && scanWait(lastScan, SystemClock.elapsedRealtime()) > 0) return
        handler.removeCallbacks(search)
        stopScan()
        startScan()
    }

    fun stop() {
        networkRecovery.stop()
        active = false
        handler.removeCallbacks(search)
        stopScan()
        closePeer()
        linked = false
        skipAudioOnce = null
    }

    fun radioOn(): Boolean = runCatching {
        context.getSystemService(BluetoothManager::class.java).adapter?.state == BluetoothAdapter.STATE_ON
    }.getOrDefault(false)

    fun send(body: JSONObject): Boolean {
        val pongId = if (body.optString("type") == "pong") body.opt("id") as? String else null
        if (!ready || frames.size >= 24) {
            pongId?.let {
                Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_queue_rejected ready=$ready ahead=${frames.size}")
            }
            return false
        }
        val plaintext = body.toString().toByteArray()
        if (!fitsControlFrame(plaintext.size)) {
            // An oversized request is a local problem; keep the link up and report the failure to the caller.
            Log.w("EzcallReceiver", "BLE TX rejected: ${plaintext.size} bytes exceed one control frame")
            pongId?.let { ConnectionCheck.pongInterrupted(it) }
            return false
        }
        return guarded {
            // Sealing failures are genuine session errors and still restart the link.
            enqueue(checkNotNull(session).seal(plaintext), pongId)
        }
    }

    fun sendAudio(packet: ByteArray, expiresAt: Long, readyAt: Long): Boolean {
        if (internetConnected) return expiresAt > SystemClock.elapsedRealtime() && online?.send(packet,true) == true
        if (audioMedia == CallMedia.COC) {
            val sent = coc?.send(packet, expiresAt) == true
            if (sent) {
                realCallLog()?.bleUplinkQueue?.record(SystemClock.elapsedRealtime() - readyAt)
            }
            return sent
        }
        if (audioMedia == CallMedia.WIFI) return false
        if (!ready || audioRx == null || packet.size > maxAudioWrite) return false
        // Keep up to 60 ms of speech across bursts of GATT write callbacks.
        if (microphonePackets.size == 3) {
            microphonePackets.removeFirst()
            realCallLog()?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED)
        }
        microphonePackets.addLast(MicrophonePacket(packet, expiresAt, readyAt))
        if (frames.isEmpty()) pump()
        return ready
    }

    fun clearMicrophonePackets() {
        coc?.clear()
        realCallLog()?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED, microphonePackets.size)
        microphonePackets.clear()
    }

    fun describeLink(log: AudioTestLog) {
        log.add("BLE link: ready=$ready ATT payload=$maxAudioWrite bytes controlChunk=$maxWrite bytes audioWrite=${audioRx != null} CoC=${coc?.ready == true} media=${audioMedia?.wire ?: "legacy"} inFlight=${writeChannel()}")
    }

    private fun writeChannel() = when (writing?.uuid) {
        Wire.audioIn -> "audio"
        Wire.receive -> "control"
        else -> "none"
    }

    fun setCallPriority(active: Boolean) {
        val gatt = peer ?: return
        val priority = if (active) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
        if (priority == requestedPriority) return
        val accepted = runCatching { gatt.requestConnectionPriority(priority) }.getOrDefault(false)
        if (accepted) {
            requestedPriority = priority
            Log.i("EzcallReceiver", if (active) "Requested low-latency Bluetooth for calls" else "Requested low-power Bluetooth")
        }
    }

    fun selectMedia(media: CallMedia?) {
        clearMicrophonePackets()
        audioMedia = media
    }

    private fun gattLimit() = if (audioRx != null) (maxAudioWrite - Wire.AudioSeal.OVERHEAD).coerceAtLeast(0) else 0

    fun switchToGatt(): Boolean {
        if (internetConnected || !ready || audioMedia != CallMedia.COC || gattLimit() < BleAudioChannel.MIN_SWITCH_UPLINK) return false
        selectMedia(CallMedia.GATT)
        return true
    }

    fun usesPinnedWifi() = audioMedia == CallMedia.WIFI

    fun usesGattAudio() = ready && !internetConnected && audioMedia == CallMedia.GATT && audioRx != null

    fun audioPayloadLimit() = if (internetConnected) 480 else when (audioMedia) {
        CallMedia.COC -> if (coc?.ready == true) {
            gattLimit().takeIf { it >= BleAudioChannel.MIN_SWITCH_UPLINK }?.coerceAtMost(BleAudioChannel.PAYLOAD_LIMIT)
                ?: BleAudioChannel.PAYLOAD_LIMIT
        } else 0
        CallMedia.WIFI -> BleAudioChannel.PAYLOAD_LIMIT
        else -> gattLimit()
    }

    private fun writeNextMicrophonePacket() {
        val now = SystemClock.elapsedRealtime()
        var expired = 0
        while (microphonePackets.firstOrNull()?.let { now >= it.expiresAt } == true) {
            microphonePackets.removeFirst()
            expired++
        }
        if (expired > 0) {
            val detail = "Dropped $expired expired microphone packet(s) before Bluetooth write"
            realCallLog()?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED, expired)
            realCallLog()?.add(detail)
            Log.d("EzcallReceiver", detail)
        }
        val pending = microphonePackets.firstOrNull() ?: return
        val packet = pending.bytes
        microphonePackets.removeFirst()
        val target = audioRx ?: return
        val gatt = peer ?: return
        val diagnostics = realCallLog()
        writeStarted = SystemClock.elapsedRealtime()
        val status = runCatching { write(gatt, target, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) }
            .getOrDefault(BluetoothStatusCodes.ERROR_UNKNOWN)
        if (status == BluetoothStatusCodes.SUCCESS) {
            diagnostics?.bleUplinkQueue?.record(writeStarted - pending.readyAt)
            writing = target
            if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_SUBMITTED) == 1) {
                diagnostics.add("BLE first microphone write submitted (${packet.size} bytes)")
            }
            handler.postDelayed(writeTimeout, 5_000)
        } else if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_FAILED) == 1) {
            diagnostics.add("BLE microphone write submit failed: status=$status")
        }
    }

    private fun startScan() {
        if (!active || remoteOpened || scan != null || peer != null) return
        if (!LinkPreference.read(context).allowsBluetooth(saved)) return
        handler.removeCallbacks(search)
        if (!ReceiverBluetooth.canScan(context)) {
            val permission = !ReceiverBluetooth.hasPermission(context)
            ConnectionCheck.signal(LinkStage.PREREQUISITES,
                if (permission) LinkIssue.PERMISSION_DENIED else LinkIssue.LOCATION_OFF)
            status(context.ezcallContext().getString(
                if (ReceiverBluetooth.needsLocation()) R.string.r_legacy_location_detail else R.string.r_nearby_denied))
            handler.postDelayed(search, 15_000)
            return
        }
        val delay = scanWait(lastScan, SystemClock.elapsedRealtime())
        if (delay > 0) {
            handler.postDelayed(search, delay)
            return
        }
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val current = runCatching { adapter?.bluetoothLeScanner }.getOrNull()
        if (current == null) {
            ConnectionCheck.signal(LinkStage.PREREQUISITES, LinkIssue.BLUETOOTH_OFF)
            status("Turn on Bluetooth to receive calls and messages.")
            handler.postDelayed(search, 6_500)
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (scan !== this || peer != null) return@post
                    val now = SystemClock.elapsedRealtime()
                    val address = runCatching { result.device.address }.getOrElse {
                        stopScan()
                        startScan()
                        return@post
                    }
                    if (!tried.allows(address, now)) return@post
                    tried.attempted(address, now)
                    connect(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (scan !== this) return@post
                    ConnectionCheck.signal(LinkStage.DISCOVERY, LinkIssue.SCAN_FAILED, errorCode)
                    retry("Bluetooth scan failed. Trying again.")
                }
            }
        }
        scanner = current
        scan = callback
        lastScan = SystemClock.elapsedRealtime()
        ConnectionCheck.signal(LinkStage.DISCOVERY)
        status("Looking for the sending phone…")
        val mode = if (runCatching(urgentScan).getOrDefault(false)) ScanSettings.SCAN_MODE_LOW_LATENCY
            else ScanSettings.SCAN_MODE_LOW_POWER
        guarded {
            current.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Wire.service)).build()),
                ScanSettings.Builder().setScanMode(mode).build(),
                callback
            )
            // A filtered low-power scan can stay registered while idle. Keep a watchdog for stuck stacks.
            handler.postDelayed(scanTimeout, if (saved && mode == ScanSettings.SCAN_MODE_LOW_POWER) 90_000L else 45_000L)
        }
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        scan?.let { runCatching { scanner?.stopScan(it) } }
        scanner = null
        scan = null
    }

    private fun connect(device: BluetoothDevice) {
        if (remoteOpened) return
        if (!LinkPreference.read(context).allowsBluetooth(saved)) {
            stopScan()
            return
        }
        online?.close()
        online = null
        handler.removeCallbacks(tryInternet)
        stopScan()
        ConnectionCheck.signal(LinkStage.GATT)
        status("Connecting to the sending phone…")
        guarded {
            peer = checkNotNull(device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE))
            gattStartedAt = SystemClock.uptimeMillis()
            handler.postDelayed(setupTimeout, 15_000)
        }
    }

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = dispatch(gatt) {
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                val stage = when {
                    ready -> LinkStage.ROUND_TRIP
                    hello != null || session != null -> LinkStage.AUTHENTICATION
                    discovering -> LinkStage.SERVICES
                    else -> LinkStage.GATT
                }
                ConnectionCheck.signal(stage, if (stage == LinkStage.GATT) LinkIssue.GATT_FAILED else LinkIssue.LINK_LOST, status)
                retry("Bluetooth disconnected. Reconnecting…")
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                setCallPriority(true)
                if (!gatt.requestMtu(517)) {
                    discover(gatt)
                } else {
                    handler.postDelayed({ if (peer === gatt) guarded { discover(gatt) } }, 2_000)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = dispatch(gatt) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                maxAudioWrite = Wire.AudioSeal.gattPayload(mtu)
                maxWrite = minOf(maxAudioWrite, 180)
            }
            discover(gatt)
            if (ready) pump()
        }

        override fun onServiceChanged(gatt: BluetoothGatt) = dispatch(gatt) {
            retry("Bluetooth disconnected. Reconnecting…", "The sending phone's GATT service changed.")
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = dispatch(gatt) {
            val service = gatt.getService(Wire.service)
            val input = service?.getCharacteristic(Wire.receive)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null || input == null) {
                ConnectionCheck.signal(LinkStage.SERVICES, LinkIssue.SERVICES_FAILED, status.takeIf { it != BluetoothGatt.GATT_SUCCESS })
                retry("Could not establish a secure Bluetooth link. Check the pairing code and try again.")
                return@dispatch
            }
            rx = input
            usesReceiverKeys = service.getCharacteristic(Wire.receiverKeys) != null
            val skipAudio = gatt.device == skipAudioOnce
            if (skipAudio) skipAudioOnce = null
            audioSubscription = BleAudioSubscription(service.getCharacteristic(Wire.audioOut).takeUnless { skipAudio })
            subscribeAudioThenControl(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = dispatch(gatt) {
            if (descriptor.characteristic.uuid == Wire.audioOut) {
                val subscribed = status == BluetoothGatt.GATT_SUCCESS
                if (audioSubscription?.complete(subscribed) != true) return@dispatch
                handler.removeCallbacks(writeTimeout)
                if (subscribed) audioRx = gatt.getService(Wire.service)?.getCharacteristic(Wire.audioIn)
                if (ready) pump() else if (subscribed) subscribeControl(gatt) else subscribeAudioThenControl(gatt)
            } else {
                if (status != BluetoothGatt.GATT_SUCCESS || descriptor.characteristic.uuid != Wire.transmit) {
                    ConnectionCheck.signal(LinkStage.SERVICES, LinkIssue.SERVICES_FAILED, status.takeIf { it != BluetoothGatt.GATT_SUCCESS })
                    retry("Could not establish a secure Bluetooth link. Check the pairing code and try again.")
                    return@dispatch
                }
                if (hello != null || session != null) return@dispatch
                ConnectionCheck.signal(LinkStage.AUTHENTICATION)
                this@BleReceiver.status("Securing the Bluetooth link…")
                // Slow MTU/service discovery must not consume the entire handshake window.
                handler.removeCallbacks(setupTimeout)
                handler.postDelayed(setupTimeout, handshakeRemaining(SystemClock.uptimeMillis() - gattStartedAt))
                val handshake = Wire.CentralHello()
                hello = handshake
                val request = if (usesReceiverKeys) Wire.receiverHello(handshake.request, listOfNotNull(secret, candidate))
                    else handshake.request
                enqueue(request)
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val callbackAt = SystemClock.elapsedRealtime()
            dispatch(gatt) {
                if (writing?.uuid != characteristic.uuid) return@dispatch
                handler.removeCallbacks(writeTimeout)
                writing = null
                val elapsed = callbackAt - writeStarted
                val handlerDelay = SystemClock.elapsedRealtime() - callbackAt
                val diagnostics = realCallLog()
                if (characteristic.uuid == Wire.audioIn && (elapsed >= 100 || handlerDelay >= 80 || status != BluetoothGatt.GATT_SUCCESS)) {
                    val detail = "Microphone BLE callback: status=$status gatt=${elapsed}ms handler=${handlerDelay}ms"
                    realCallLog()?.add(detail)
                    Log.d("EzcallReceiver", detail)
                }
                if (characteristic.uuid == Wire.receive) {
                    val frame = frames.first()
                    frame.pongId?.let {
                        val final = frameOffset == frame.bytes.size
                        ConnectionCheck.pongCallback(it, status, final)
                        Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_gatt_callback status=$status offset=$frameOffset/${frame.bytes.size} final=$final gatt_ms=$elapsed")
                    }
                    check(status == BluetoothGatt.GATT_SUCCESS) { "GATT control write callback status=$status" }
                    if (frameOffset == frame.bytes.size) {
                        frames.removeFirst()
                        frameOffset = 0
                    }
                } else if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_COMPLETED) == 1) {
                        diagnostics.add("BLE first microphone write callback: gatt=${elapsed}ms handler=${handlerDelay}ms")
                    }
                } else if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_FAILED) == 1) {
                    diagnostics.add("BLE microphone write callback failed: status=$status")
                }
                pump()
            }
        }

        @Deprecated("Required for Android 12")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.copyOf()?.let { onCharacteristicChanged(gatt, characteristic, it) }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val callbackAt = SystemClock.elapsedRealtime()
            dispatch(gatt) {
                when (characteristic.uuid) {
                    Wire.transmit -> reader.feed(value) { receive(it, callbackAt) }
                    Wire.audioOut -> if (ready && (audioMedia == null || audioMedia == CallMedia.GATT)) {
                        audio(value)
                    }
                }
            }
        }
    }

    private fun discover(gatt: BluetoothGatt) {
        if (discovering) return
        ConnectionCheck.signal(LinkStage.SERVICES)
        discovering = true
        check(gatt.discoverServices())
    }

    private fun dispatch(gatt: BluetoothGatt, action: () -> Unit) {
        handler.post { if (peer === gatt) guarded(action) }
    }

    private fun subscribeControl(gatt: BluetoothGatt) {
        val tx = checkNotNull(gatt.getService(Wire.service)?.getCharacteristic(Wire.transmit))
        check(subscribe(gatt, tx, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE))
    }

    private fun subscribeAudioThenControl(gatt: BluetoothGatt) {
        if (subscribeAudio(gatt)) return
        if (audioSubscription?.canRetry == true) {
            handler.postDelayed({ if (peer === gatt) guarded { subscribeAudioThenControl(gatt) } }, 150)
        } else {
            subscribeControl(gatt)
        }
    }

    private fun subscribeAudio(gatt: BluetoothGatt): Boolean {
        val started = audioSubscription?.start(maxAudioWrite) { output ->
            subscribe(gatt, output, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } == true
        if (started) {
            handler.postDelayed(writeTimeout, 5_000)
        }
        return started
    }

    @Suppress("DEPRECATION")
    private fun subscribe(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val descriptor = characteristic.getDescriptor(Wire.cccd) ?: return false
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        return if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    @Suppress("DEPRECATION")
    private fun write(gatt: BluetoothGatt, target: BluetoothGattCharacteristic, value: ByteArray, type: Int): Int =
        if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(target, value, type)
        } else {
            target.writeType = type
            target.value = value
            if (gatt.writeCharacteristic(target)) BluetoothStatusCodes.SUCCESS else BluetoothStatusCodes.ERROR_UNKNOWN
        }

    private fun enqueue(body: ByteArray, pongId: String? = null) {
        if (remoteOpened) {
            check(online?.send(body) == true)
            return
        }
        val frame = Frame(Wire.frame(body), SystemClock.elapsedRealtime(), pongId)
        val ahead = frames.size
        frames.addLast(frame)
        pongId?.let {
            Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_queued ahead=$ahead in_flight=${writeChannel()} audio_subscription=${audioSubscription?.inFlight == true}")
        }
        pump()
    }

    private fun pump() {
        if (writing != null || controlRetryScheduled || audioSubscription?.inFlight == true) return
        val gatt = peer ?: return
        if (ready && subscribeAudio(gatt)) return
        if (frames.isEmpty()) return writeNextMicrophonePacket()
        val frame = frames.first()
        val target = checkNotNull(rx)
        val end = minOf(frame.bytes.size, frameOffset + maxWrite)
        writeStarted = SystemClock.elapsedRealtime()
        val status = write(gatt, target, frame.bytes.copyOfRange(frameOffset, end), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        frame.pongId?.let {
            ConnectionCheck.pongSubmitted(it, status)
            Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_gatt_submit status=$status offset=$frameOffset..$end/${frame.bytes.size} queue_ms=${writeStarted - frame.queuedAt}")
        }
        val delay = bleWriteRetryDelay(status, Build.VERSION.SDK_INT < 33, controlWriteRetries)
        if (delay != null) {
            controlWriteRetries++
            controlRetryScheduled = handler.postDelayed(retryControlWrite, delay)
            if (controlRetryScheduled) return
        }
        check(status == BluetoothStatusCodes.SUCCESS) { "GATT control write submit status=$status" }
        controlWriteRetries = 0
        frameOffset = end
        writing = target
        handler.postDelayed(writeTimeout, 5_000)
    }

    private fun receive(body: ByteArray, callbackAt: Long) {
        val handlerDelay = SystemClock.elapsedRealtime() - callbackAt
        val handshake = hello
        if (handshake != null) {
            // Android may still use the old key if it missed the last `ready`, so try both.
            val (used, keys) = listOfNotNull(secret, candidate).firstNotNullOfOrNull { psk ->
                runCatching { psk to handshake.accept(psk, body) }.getOrNull()
            } ?: throw IllegalArgumentException("Android proof failed")
            hello = null
            session = keys
            val rotated = !remoteOpened && rekey(used, keys.next)
            if (rotated) {
                secret = used
                candidate = keys.next
            }
            val ready = JSONObject().put("type", "ready").put("unpair", "1").put("ping_reply", "1").put("sms_tombstones", "1")
                .put("diagnostics", "android_receiver")
                .put(BleAudioChannel.CAPABILITY, "1")
                .put("audio_pairs", "1").put("call_progress", "1").put("audio_route_v2", "1")
                .put("audio_calibration", "1")
                .put("handset_isolation", "1")
                .put("persistent_call", "1").put("call_end_ack", "1")
                .put("call_controls", "1").put("call_ownership", "1").put("device_name", Build.MODEL).put("lan_audio", "1")
                .put(LocalHotspotProtocol.CAPABILITY, "1")
                // Android Receiver negotiates Opus downlink only; do not advertise lan_pcm_10 here.
                .put(LanAudio.REFRESH_CAPABILITY, "1").put(LanAudio.PREPARE_CAPABILITY, "1")
                .put(LanAudio.DIAL_PREPARE_CAPABILITY, "1").put(LanAudio.KEEP_CAPABILITY, "1")
                .put(SmsLanSync.CAPABILITY, "1")
                .apply {
                    if (NativeCallOpus.available) put(NativeCallOpus.CAPABILITY, "1")
                    if (rotated) put("rekey", "1")
                }
            if (remoteOpened) {
                for (flag in listOf(BleAudioChannel.CAPABILITY, "lan_audio", SmsLanSync.CAPABILITY,
                    "audio_calibration", "audio_pairs", LocalHotspotProtocol.CAPABILITY)) ready.remove(flag)
            }
            enqueue(keys.seal(ready.toString().toByteArray()))
            return
        }
        val envelope = JSONObject(Wire.decode(checkNotNull(session).open(body)))
        if (!ready) {
            require(envelope.getString("type") == "ready")
            handler.removeCallbacks(setupTimeout)
            // A verified sender can reconnect quickly inside the call recovery window.
            tried.authenticated(peer?.device?.address)
            online?.authenticated()
            ready = true
            saved = true
            retryMs = 8000L
            linked = true
            ConnectionCheck.signal(LinkStage.ROUND_TRIP)
            pump()
        }
        if (envelope.optString("type") == BleAudioChannel.OFFER) {
            openCoC(envelope)
            return
        }
        message(envelope)
    }

    private fun openCoC(offer: JSONObject) {
        val device = peer?.device ?: return
        val id = offer.optString("id")
        val psm = offer.optInt("psm")
        if (id.length != 36 || psm !in 0x80..0xff || coc?.ready == true) return
        val encoded = offer.optString("token")
        if (encoded.length != 24) return
        val token = runCatching { Base64.decode(encoded, Base64.NO_WRAP) }.getOrNull()
            ?.takeIf { it.size == BleAudioChannel.TOKEN_BYTES } ?: return
        val socket = runCatching { device.createInsecureL2capChannel(psm) }.getOrNull()
        if (socket == null) {
            token.fill(0)
            return
        }
        coc?.close()
        val live = offer.optBoolean(BleAudioChannel.SWITCH)
        coc = BleAudioChannel(socket, handler, onReady = { channel ->
            if (coc === channel && !send(JSONObject().put("type", BleAudioChannel.BOUND).put("id", id).put(BleAudioChannel.SWITCH, "1"))) channel.close()
        }, onPacket = { channel, packet, _ ->
            if (coc === channel && ready && audioMedia == CallMedia.COC) {
                audio(packet)
            }
        }, onClosed = { channel ->
            if (coc === channel) {
                coc = null
                if (ready && live) send(JSONObject().put("type", BleAudioChannel.CLOSED)
                    .put("id", id).put("reason", channel.failure.wire))
            }
        }).also { it.start(token, initiator = true) }
    }

    private fun retry(detail: String, diagnostic: String = detail) {
        realCallLog()?.add("BLE reconnect: $diagnostic; inFlight=${writeChannel()} queuedControl=${frames.size}")
        stopScan()
        closePeer()
        // Failed attempts that never authenticated have nothing to tear down in the service.
        if (linked) {
            linked = false
            runCatching { disconnected() }.onFailure { Log.w("EzcallReceiver", "Link cleanup failed", it) }
        }
        status(detail)
        if (active) {
            if (retryMs == 8000L) retryMs = LinkPreference.read(context).delayMs
            scheduleInternet()
            handler.removeCallbacks(search)
            handler.postDelayed(search, maxOf(2_000L, lastScan + 6_500 - SystemClock.elapsedRealtime()))
        }
    }

    private fun retryAfterAudioSubscriptionTimeout() {
        // A missing descriptor completion can keep Android's GATT writer busy.
        skipAudioOnce = peer?.device
        tried.clear(skipAudioOnce?.address)
        retry("Bluetooth audio setup timed out. Reconnecting…", "GATT audio subscription timed out")
    }

    private fun closePeer() {
        handler.removeCallbacks(tryInternet)
        online?.close()
        online = null
        remoteOpened = false
        handler.removeCallbacks(setupTimeout)
        handler.removeCallbacks(writeTimeout)
        handler.removeCallbacks(retryControlWrite)
        controlRetryScheduled = false
        controlWriteRetries = 0
        val old = peer
        peer = null
        coc?.close()
        coc = null
        audioMedia = null
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
        rx = null
        audioRx = null
        audioSubscription = null
        reader = Wire.Reader()
        hello = null
        usesReceiverKeys = false
        session = null
        ready = false
        discovering = false
        requestedPriority = null
        maxWrite = 20
        maxAudioWrite = 20
        frames.forEach { frame ->
            frame.pongId?.let {
                ConnectionCheck.pongInterrupted(it)
                Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_abandoned reason=link_closed")
            }
        }
        frames.clear()
        clearMicrophonePackets()
        frameOffset = 0
        writing = null
    }

    private fun guarded(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (error: Exception) {
        if (hello != null || session != null) {
            ConnectionCheck.signal(if (ready) LinkStage.ROUND_TRIP else LinkStage.AUTHENTICATION,
                if (ready) LinkIssue.LINK_LOST else LinkIssue.AUTH_FAILED)
        }
        try {
            retry("Could not establish a secure Bluetooth link. Check the pairing code and try again.", error.javaClass.simpleName)
        } catch (cleanup: Exception) {
            // Never let link recovery crash the service; schedule a fresh scan instead.
            Log.w("EzcallReceiver", "Bluetooth link recovery failed", cleanup)
            if (active) {
                handler.removeCallbacks(search)
                handler.postDelayed(search, 2_000)
            }
        }
        false
    }
}
