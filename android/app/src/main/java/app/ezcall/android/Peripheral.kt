package app.ezcall.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.ArrayDeque

internal fun audioBeforeControl(controlIsSms: Boolean?, afterAudio: Boolean, queuedAudio: Int) =
    controlIsSms == null || (controlIsSms && (!afterAudio || queuedAudio > 1))

internal fun initialLinkMtu(negotiated: Int?, saved: Int?, carried: Boolean) =
    negotiated ?: saved?.takeIf { carried } ?: 23

internal fun bleAudioAvailable(subscribed: Boolean, mtu: Int) =
    subscribed && Wire.AudioSeal.gattPayload(mtu) > Wire.AudioSeal.OVERHEAD

internal fun cccdSubscription(value: ByteArray, audio: Boolean, canEnable: Boolean): Boolean? = when {
    value.contentEquals(byteArrayOf(0, 0)) -> false
    canEnable && value.contentEquals(if (audio) byteArrayOf(1, 0) else byteArrayOf(2, 0)) -> true
    else -> null
}

private val unsafePeerNameChars = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]+")

internal fun bluetoothPeerLabel(name: String?): String? =
    name?.take(80)?.replace(unsafePeerNameChars, " ")?.trim()?.takeIf { it.isNotEmpty() }

internal fun leLinkDisconnected(transport: Int, gattConnected: () -> Boolean) = when (transport) {
    BluetoothDevice.TRANSPORT_LE -> true
    BluetoothDevice.TRANSPORT_BREDR -> false
    else -> !gattConnected()
}

@SuppressLint("MissingPermission")
internal class Peripheral(
    context: Context,
    private val handler: Handler,
    private val selectKey: (ByteArray) -> ReceiverCredential?,
    private val onReady: (ReceiverCredential, ReceiverLink, ByteArray?, String?) -> Boolean,
    private val onAudioAvailabilityChanged: (ReceiverLink) -> Unit,
    private val onRequest: (ReceiverLink, JSONObject) -> Unit,
    private val onAudio: (ByteArray) -> Unit,
    private val onDisconnect: (ReceiverLink) -> Unit,
    private val onAdvertising: () -> Unit,
    private val onError: (String) -> Unit,
    private val onUnsupported: () -> Unit,
    private val onAudioDelivery: (String) -> Unit,
    private val testLog: () -> AudioTestLog?
) {
    private val appContext = context.applicationContext
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val mtuStore = context.getSharedPreferences("ble_link", Context.MODE_PRIVATE)
    private val linkMtu = mutableMapOf<BluetoothDevice, Int>()
    private val carriedLinks = mutableSetOf<BluetoothDevice>()
    private val advertiser = manager.adapter?.bluetoothLeAdvertiser
    private var server: BluetoothGattServer? = null
    private var serviceAdded = false
    private var advertisement: AdvertiseCallback? = null
    private var clearingBulk = false
    private var openedAt = 0L
    private val peers = linkedMapOf<BluetoothDevice, Peer>()
    private val disconnecting = mutableMapOf<BluetoothDevice, Peer>()
    @Volatile private var outstanding: Transmission? = null
    @Volatile private var audioPeer: Peer? = null
    private var audioReceiver: String? = null
    @Volatile private var audioActive = false
    private var audioDelivery: AudioDelivery? = null
    private val audioWakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:call-audio")
    private val discoveryDeadline = Runnable {
        if (server != null) {
            if (!serviceAdded || peers.isEmpty()) {
                onError("Retrying Bluetooth discovery.")
            } else {
                stopAdvertising()
                advertise()
            }
        }
    }
    private val retryAdvertising = Runnable { advertise() }
    private val transmit = BluetoothGattCharacteristic(Wire.transmit, BluetoothGattCharacteristic.PROPERTY_INDICATE, 0)
    private val receive = BluetoothGattCharacteristic(
        Wire.receive, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE
    )
    // Live call audio uses unacknowledged notifications and writes, one sealed payload each.
    private val audioOut = BluetoothGattCharacteristic(Wire.audioOut, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
    private val audioIn = BluetoothGattCharacteristic(
        Wire.audioIn, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, BluetoothGattCharacteristic.PERMISSION_WRITE
    )

    private class AudioDelivery(private val mtu: Int?) {
        private var firstAt = 0L
        private var lastAt = 0L
        private var largestGap = 0L
        private var largestPacket = 0
        var offered = 0
            private set
        var sent = 0
        val delay = BleAudioQueueDelay()
        var submitted = 0
        var stale = 0
        var cancelled = 0
        var evicted = 0
        var failed = 0
        var controlRx = 0
        var controlTx = 0
        var controlTxBytes = 0
        var snapshotTx = 0
        var smsTx = 0
        var otherPeerTx = 0

        fun offer(bytes: Int) {
            val now = SystemClock.elapsedRealtime()
            if (offered++ == 0) firstAt = now
            else largestGap = maxOf(largestGap, now - lastAt)
            lastAt = now
            largestPacket = maxOf(largestPacket, bytes)
        }

        fun controlSummary() = "GATT traffic during audio: controlRx=$controlRx controlTx=$controlTx " +
            "controlTxBytes=$controlTxBytes snapshotTx=$snapshotTx smsTx=$smsTx otherPeerTx=$otherPeerTx"

        override fun toString() = "BLE downlink TX: mtu=$mtu offered=$offered submitted=$submitted gattCompleted=$sent " +
            "overflow=$evicted expired=$stale cancelled=$cancelled failed=$failed " +
            "spanMs=${lastAt - firstAt} maxOfferGapMs=$largestGap maxPacket=$largestPacket ${delay.report()}"
    }

    private data class PendingAudio(val packet: ByteArray, val expires: Long, val readyAt: Long)
    private data class ControlTrace(val log: AudioTestLog, val label: String, val queuedAt: Long)
    private data class ControlFrame(val bytes: ByteArray, val trace: ControlTrace?, val isSms: Boolean = false)
    private class Transmission(val peer: Peer)

    private class Peer(val device: BluetoothDevice, var mtu: Int) {
        val input = Wire.Reader()
        lateinit var setupDeadline: Runnable
        var controlStarted = false
        var subscribed = false
        var audioSubscribed = false
        val audioAvailable get() = bleAudioAvailable(audioSubscribed, mtu)
        val gattPayload get() = Wire.AudioSeal.gattPayload(mtu)
        val capacity get() = minOf(gattPayload, 180)
        var session: Wire.Session? = null
        var credential: ReceiverCredential? = null
        var link: ReceiverLink? = null
        @Volatile var ready = false
        @Volatile var closing = false
        var canForget = false
        var audioPairs = false
        var audioRouteV2 = false
        var lanAudio = false
        var lanPcm = false
        var callProgress = false
        var callControls = false
        var callOwnership = false
        val urgent = ArrayDeque<ControlFrame>()
        val normal = ArrayDeque<ControlFrame>()
        val audio = ArrayDeque<PendingAudio>()
        var queuedBytes = 0
        var output: ByteArray? = null
        var outputTrace: ControlTrace? = null
        var outputIsSms = false
        var outputIsSnapshot = false
        var submittedAt = 0L
        var offset = 0
        // Android allows one outstanding notification or indication, so audio and control share this slot.
        var audioInFlight = false
        var audioDeliveryInFlight: AudioDelivery? = null
        var audioTrace: AudioTestLog? = null
        var audioSequence = -1L
        var retryingSend = false
        var busyRetries = 0
        var endReason: String? = null
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (server == null) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    serviceAdded = true
                    advertise()
                } else onError("The Bluetooth service did not open.")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                val active = server ?: return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val sinceOpen = SystemClock.elapsedRealtime() - openedAt
                    val carried = device in carriedLinks || (advertisement == null && sinceOpen < CARRIED_LINK_MS)
                    // Connectable legacy advertising stops when a central connects.
                    if (advertisement != null) stopAdvertising()
                    advertise()
                    if (device in peers || device in disconnecting) return@post
                    if (peers.size >= MAX_LINKS) {
                        active.cancelConnection(device)
                        return@post
                    }
                    if (carried) {
                        // The Bluetooth link outlived the previous server (other services keep it up), so Android
                        // attaches it at once. The iPhone keeps its old session until it talks again over this link
                        // or the link drops; restarting the server would only attach it again.
                        trace("Existing Bluetooth link attached ${sinceOpen}ms after server open; waiting for the receiver")
                        return@post
                    }
                    adopt(device, "Gatt connected ${sinceOpen}ms after server open")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (runCatching {
                            manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
                        }.getOrDefault(false)) return@post
                    disconnecting.remove(device)
                    val connection = peers[device] ?: return@post
                    trace("Gatt closed by stack, status=$status")
                    testLog()?.add("BLE disconnected: status=$status")
                    connection.endReason = "Gatt closed by stack, status=$status"
                    remove(connection)
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post {
                if (server == null || mtu !in 23..517) return@post
                linkMtu[device] = mtu
                peers[device]?.let {
                    val wasAvailable = it.audioAvailable
                    it.mtu = mtu
                    if (it.ready) rememberMtu(it)
                    testLog()?.add("BLE MTU changed: mtu=${it.mtu} controlChunk=${it.capacity}")
                    publishAudioAvailability(it, wasAvailable)
                }
            }
        }

        override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            handler.post {
                if (device in peers) testLog()?.add("BLE PHY update: tx=$txPhy rx=$rxPhy status=$status")
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                             descriptor: BluetoothGattDescriptor) {
            handler.post {
                val connection = peers[device]
                val characteristic = descriptor.characteristic?.uuid
                val audio = characteristic == Wire.audioOut
                val value = when {
                    connection?.device == device && audio && connection.audioSubscribed -> byteArrayOf(1, 0)
                    connection?.device == device && !audio && connection.subscribed -> byteArrayOf(2, 0)
                    else -> byteArrayOf(0, 0)
                }
                val valid = (audio || characteristic == Wire.transmit) && descriptor.uuid == Wire.cccd && offset in 0..value.size
                server?.sendResponse(device, requestId,
                    if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    offset, if (valid) value.copyOfRange(offset, value.size) else null)
            }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray) {
            val input = value.copyOf()
            handler.post {
                val characteristic = descriptor.characteristic?.uuid
                val audio = characteristic == Wire.audioOut
                val existing = peers[device]
                val canAdopt = device !in disconnecting && peers.size < MAX_LINKS && serviceAdded
                // Core Bluetooth can reset a cached CCCD before this server has adopted the link.
                val enabled = if ((audio || characteristic == Wire.transmit) &&
                    !preparedWrite && offset == 0 && descriptor.uuid == Wire.cccd
                ) cccdSubscription(input, audio, canEnable = existing != null || canAdopt) else null
                val connection = existing ?: if (enabled == true) {
                    adopt(device, "Gatt subscription on an existing Bluetooth link")
                } else null
                val acknowledged = !responseNeeded || server?.sendResponse(device, requestId,
                    if (enabled != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null) == true
                if (connection != null && enabled != null) {
                    if (!acknowledged) {
                        if (audio) trace("Gatt audio subscription acknowledgement failed")
                        else disconnect(connection, "Gatt subscription acknowledgement failed")
                        return@post
                    }
                    if (audio) {
                        val wasAvailable = connection.audioAvailable
                        connection.audioSubscribed = enabled
                        if (!enabled) clearAudio(connection)
                        trace("Gatt audio subscription enabled=$enabled")
                        testLog()?.add("BLE audio subscription: enabled=$enabled")
                        publishAudioAvailability(connection, wasAvailable)
                        return@post
                    }
                    connection.subscribed = enabled
                    trace("Gatt subscription enabled=$enabled")
                    if (enabled && !connection.controlStarted) {
                        connection.controlStarted = true
                        handler.removeCallbacks(connection.setupDeadline)
                        handler.postDelayed(connection.setupDeadline, HANDSHAKE_TIMEOUT_MS)
                    }
                    if (!enabled && connection.session != null) disconnect(connection, "Peer unsubscribed")
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                                 characteristic: BluetoothGattCharacteristic) {
            handler.post {
                val valid = characteristic.uuid == Wire.receiverKeys && offset == 0
                server?.sendResponse(device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    offset, if (valid) byteArrayOf(1) else null)
            }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray) {
            val callbackAt = SystemClock.elapsedRealtime()
            val input = value.copyOf()
            if (characteristic.uuid == Wire.audioIn) {
                // Audio skips the main thread. Packets that arrive before authentication are ignored.
                val connection = audioPeer
                if (audioActive && connection?.device == device && connection.ready && !connection.closing &&
                    !preparedWrite && offset == 0) onAudio(input)
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                return
            }
            handler.post {
                val connection = peers[device]
                val valid = connection?.subscribed == true && !preparedWrite && responseNeeded &&
                    offset == 0 && characteristic.uuid == Wire.receive && input.size in 1..180
                if (!valid) {
                    if (connection != null && !connection.ready) {
                        trace("Gatt handshake write rejected, subscribed=${connection.subscribed}, prepared=$preparedWrite, bytes=${input.size}")
                    }
                    if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return@post
                }
                val acknowledged = server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (acknowledged != true) {
                    disconnect(connection, "Gatt write acknowledgement failed")
                    return@post
                }
                audioDelivery?.let { it.controlRx++ }
                try {
                    connection.input.feed(input) { body ->
                        require(peers[device] === connection)
                        receiveFrame(connection, body, callbackAt)
                    }
                } catch (error: Exception) {
                    disconnect(connection, "Incoming frame failed: ${error.javaClass.simpleName}")
                }
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            handler.post { server?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val callbackAt = SystemClock.elapsedRealtime()
            val submitted = outstanding
            handler.post {
                val connection = submitted?.takeIf { it.peer.device == device && it === outstanding }?.peer ?: return@post
                outstanding = null
                if (peers[device] !== connection) {
                    pumpAvailable(connection)
                    return@post
                }
                if (connection.audioInFlight) {
                    connection.audioInFlight = false
                    connection.audioDeliveryInFlight?.let {
                        if (status == BluetoothGatt.GATT_SUCCESS) it.sent++ else it.failed++
                    }
                    connection.audioDeliveryInFlight = null
                    val log = connection.audioTrace
                    connection.audioTrace = null
                    val metric = if (status == BluetoothGatt.GATT_SUCCESS) AudioTestMetric.DOWNLINK_NOTIFY_COMPLETED
                        else AudioTestMetric.DOWNLINK_NOTIFY_FAILED
                    log?.track(metric, connection.audioSequence)
                    if (log?.count(metric) == 1) {
                        log.add("BLE first audio notification callback: status=$status gatt=${callbackAt - connection.submittedAt}ms handler=${SystemClock.elapsedRealtime() - callbackAt}ms")
                    }
                    pumpAvailable(connection, afterAudio = true)
                    return@post
                }
                connection.outputTrace?.let { (log, label) ->
                    log.add("BLE TX $label indication callback: offset=${connection.offset}/${connection.output?.size} status=$status gatt=${callbackAt - connection.submittedAt}ms handler=${SystemClock.elapsedRealtime() - callbackAt}ms")
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (connection.offset == connection.output?.size) {
                        connection.output = null
                        connection.outputTrace = null
                    }
                    pumpAvailable(connection)
                } else disconnect(connection, "Gatt indication completion failed, status=$status")
            }
        }
    }

    fun start(context: Context) {
        check(advertiser != null)
        val service = BluetoothGattService(Wire.service, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        transmit.addDescriptor(BluetoothGattDescriptor(Wire.cccd,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        audioOut.addDescriptor(BluetoothGattDescriptor(Wire.cccd,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(receive)
        service.addCharacteristic(transmit)
        service.addCharacteristic(audioIn)
        service.addCharacteristic(audioOut)
        service.addCharacteristic(BluetoothGattCharacteristic(Wire.receiverKeys,
            BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        carriedLinks.addAll(runCatching { manager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList()))
        openedAt = SystemClock.elapsedRealtime()
        server = manager.openGattServer(context, callback)
        check(server?.addService(service) == true)
        handler.postDelayed(discoveryDeadline, DISCOVERY_TIMEOUT_MS)
    }

    fun stop() {
        stopAdvertising()
        setAudioActive(false, resumeDiscovery = false)
        val old = peers.keys.toList()
        peers.values.forEach {
            handler.removeCallbacks(it.setupDeadline)
            it.credential?.key?.fill(0)
        }
        peers.clear()
        disconnecting.clear()
        outstanding = null
        audioPeer = null
        old.forEach { runCatching { server?.cancelConnection(it) } }
        runCatching { server?.close() }
        server = null
        serviceAdded = false
    }

    fun onAclDisconnected(device: BluetoothDevice, transport: Int) {
        val disconnected = leLinkDisconnected(transport) {
            runCatching { manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED }
                .getOrDefault(true)
        }
        if (!disconnected) return
        carriedLinks.remove(device)
        linkMtu.remove(device)
        disconnecting.remove(device)
        peers[device]?.let {
            it.endReason = "Bluetooth link lost"
            remove(it)
        }
    }

    fun links(): List<ReceiverLink> = peers.values.mapNotNull { it.link?.takeIf { _ -> it.ready && !it.closing } }

    fun isCurrent(link: ReceiverLink) = link in links()

    private fun readyPeer(id: String?) = peers.values.firstOrNull { it.ready && !it.closing && it.link?.id == id }

    fun send(message: JSONObject, log: AudioTestLog? = testLog()): Boolean =
        links().map { sendTo(it.id, message, log) }.any { it }

    fun sendTo(id: String?, message: JSONObject, log: AudioTestLog? = testLog()): Boolean =
        enqueue(id, listOf(message), highPriority = true, log = log)

    fun sendToAudio(message: JSONObject, log: AudioTestLog? = testLog()) = sendTo(audioReceiver, message, log)

    fun describeTestLink(log: AudioTestLog) {
        val connection = audioPeer ?: run {
            log.add("BLE link: no peer")
            return
        }
        log.add("BLE link: ready=${connection.ready} MTU=${connection.mtu} controlChunk=${connection.capacity} bytes audioSubscribed=${connection.audioSubscribed} media=gatt queuedHigh=${connection.urgent.size} queuedBulk=${connection.normal.size}")
    }

    fun selectAudioReceiver(id: String?) {
        if (audioReceiver == id) return
        setAudioActive(false)
        audioReceiver = id
        audioPeer = readyPeer(id)
    }

    fun audioReady() = audioPeer?.let { it.ready && !it.closing && it.audioAvailable } == true
    fun audioReady(id: String) = readyPeer(id)?.audioAvailable == true

    private fun publishAudioAvailability(connection: Peer, wasAvailable: Boolean) {
        if (connection.ready && !connection.closing && connection.audioAvailable != wasAvailable) {
            connection.link?.let(onAudioAvailabilityChanged)
        }
    }
    fun supportsAudioPairs() = audioPeer?.audioPairs == true
    fun supportsAudioRouteV2() = audioPeer?.audioRouteV2 == true
    fun supportsLanAudio() = audioPeer?.lanAudio == true
    fun supportsLanPcm() = audioPeer?.lanPcm == true
    fun supportsCallProgress(id: String) = readyPeer(id)?.callProgress == true
    fun supportsCallOwnership(id: String) = readyPeer(id)?.callOwnership == true

    fun audioPayloadLimit() = audioPeer?.let { (it.gattPayload - Wire.AudioSeal.OVERHEAD).coerceAtLeast(0) } ?: 0

    fun supportsCallControls(id: String) = readyPeer(id)?.callControls == true

    fun disconnectReceiver(id: String) {
        peers.values.filter { (it.link?.id ?: it.credential?.id) == id }.forEach { disconnect(it, "Receiver disconnected") }
    }

    fun sendForget(id: String, message: JSONObject): Boolean {
        val connection = readyPeer(id)?.takeIf { it.canForget } ?: return false
        connection.closing = true
        // Finish the sealed frame already in progress, then send unpair ahead of any other data.
        connection.urgent.clear()
        connection.normal.clear()
        clearAudio(connection)
        val encoded = message.toString().toByteArray()
        connection.urgent.add(ControlFrame(encoded, null))
        connection.queuedBytes = encoded.size
        pump(connection)
        return peers[connection.device] === connection
    }

    fun snapshotPaused(id: String) = audioActive && readyPeer(id) === audioPeer && audioPeer != null

    fun clearBulk() {
        // The encrypted stream cannot skip a frame whose first fragment was already sent.
        clearingBulk = true
        try {
            peers.values.toList().forEach { connection ->
                if (connection.output != null && (connection.outputIsSms || connection.outputIsSnapshot)) {
                    disconnect(connection, "Sharing changed during a data frame")
                } else {
                    connection.queuedBytes -= connection.normal.sumOf { it.bytes.size }
                    connection.normal.clear()
                    connection.urgent.removeAll {
                        if (it.isSms) connection.queuedBytes -= it.bytes.size
                        it.isSms
                    }
                }
            }
        } finally {
            clearingBulk = false
        }
        pumpAvailable(null)
    }

    /** Queues one sealed audio packet. Stale packets are dropped rather than delayed. */
    fun sendAudio(packet: ByteArray, expires: Long = SystemClock.elapsedRealtime() + AudioBridge.LIVE_QUEUE_MS,
                  readyAt: Long = SystemClock.elapsedRealtime()): Boolean {
        if (!audioActive) return false
        val connection = audioPeer?.takeIf { it.ready && !it.closing && it.audioSubscribed } ?: return false
        audioDelivery?.offer(packet.size)
        if (SystemClock.elapsedRealtime() >= expires) {
            audioDelivery?.let { it.stale++ }
            return false
        }
        if (packet.size > connection.gattPayload) {
            audioDelivery?.let { it.failed++ }
            return false
        }
        while (connection.audio.size >= AudioBridge.LIVE_QUEUE_FRAMES) {
            connection.audio.pollFirst()
            audioDelivery?.let { it.evicted++ }
            testLog()?.count(AudioTestMetric.DOWNLINK_QUEUE_DROPPED)
        }
        connection.audio.addLast(PendingAudio(packet, expires, readyAt))
        pump(connection)
        return true
    }

    /** Holds back bulk sync frames while a call streams audio, since each indication blocks the shared slot. */
    @SuppressLint("WakelockTimeout")
    fun setAudioActive(active: Boolean, resumeDiscovery: Boolean = true) {
        if (active != audioActive) {
            if (!active) audioPeer?.let { connection -> audioDelivery?.cancelled = connection.audio.size }
            audioDelivery?.takeIf { it.offered > 0 }?.let {
                trace(it.toString())
                onAudioDelivery(it.toString())
                trace(it.controlSummary())
            }
            audioDelivery = if (active) AudioDelivery(audioPeer?.mtu) else null
            audioActive = active
            // Match the single-receiver release's radio behavior while audio is live.
            if (active) {
                stopAdvertising()
                trace("GATT discovery paused during call audio")
            } else if (resumeDiscovery) {
                advertise()
                trace("GATT discovery resumed after call audio")
            }
        }
        if (active && !audioWakeLock.isHeld) audioWakeLock.acquire()
        if (!active && audioWakeLock.isHeld) audioWakeLock.release()
        if (!active) audioPeer?.let(::clearAudio)
        pumpAvailable(null)
    }

    private fun clearAudio(connection: Peer) {
        testLog()?.count(AudioTestMetric.DOWNLINK_QUEUE_DROPPED, connection.audio.size)
        connection.audio.clear()
    }

    fun enqueue(id: String?, messages: List<JSONObject>, highPriority: Boolean = false, log: AudioTestLog? = null): Boolean {
        val encoded = messages.map { message ->
            val trace = log?.controlLabel(message)?.let { ControlTrace(log, it, SystemClock.elapsedRealtime()) }
            ControlFrame(message.toString().toByteArray(), trace, message.optString("type") == "sms")
        }
        val connection = readyPeer(id)
        if (connection == null) {
            encoded.forEach { it.trace?.let { (traceLog, label) -> traceLog.add("BLE TX $label rejected: no ready peer") } }
            return false
        }
        val bytes = encoded.sumOf { it.bytes.size }
        val queueLimit = if (highPriority) MAX_QUEUE else MAX_QUEUE - Wire.MAX_FRAME
        if (connection.queuedBytes + bytes > queueLimit || encoded.any { it.bytes.size > Wire.MAX_FRAME - 25 }) {
            encoded.forEach { it.trace?.let { (traceLog, label) -> traceLog.add("BLE TX $label rejected: frame or queue limit") } }
            return false
        }
        val queue = if (highPriority) connection.urgent else connection.normal
        if (!highPriority) trace("Queueing sync: ${encoded.size} frames, $bytes bytes")
        encoded.forEach { frame -> frame.trace?.let { (traceLog, label) ->
            val inFlight = when {
                connection.audioInFlight -> "audio"
                connection.output != null -> connection.outputTrace?.label ?: "other control"
                else -> "none"
            }
            traceLog.add("BLE TX $label queued: ahead=${queue.size} inFlight=$inFlight controlChunk=${connection.capacity}")
        } }
        queue.addAll(encoded)
        connection.queuedBytes += bytes
        pump(connection)
        return peers[connection.device] === connection
    }

    private fun receiveFrame(connection: Peer, body: ByteArray, callbackAt: Long) {
        val session = connection.session
        if (session == null) {
            trace("Received encrypted-link setup frame")
            val credential = requireNotNull(selectKey(body))
            connection.credential = credential
            val (reply, derived) = Wire.makeHello(credential.key, body.copyOf(66))
            connection.session = derived
            connection.output = Wire.frame(reply)
            connection.offset = 0
            pump(connection)
            return
        }

        val message = JSONObject(Wire.decode(session.open(body)))
        if (!connection.ready) {
            connection.canForget = message.optString("unpair") == "1"
            connection.audioPairs = message.optString("audio_pairs") == "1"
            connection.audioRouteV2 = message.optString("audio_route_v2") == "1"
            connection.lanAudio = message.optString("lan_audio") == "1"
            connection.lanPcm = message.optString(LanPcm.CAPABILITY) == "1"
            connection.callProgress = message.optString("call_progress") == "1"
            connection.callControls = message.optString("call_controls") == "1"
            connection.callOwnership = message.optString("call_ownership") == "1"
            val next = session.next.takeIf { message.optString("rekey") == "1" }
            require(message.optString("type") == "ready")
            val receiverName = bluetoothPeerLabel(message.opt("device_name") as? String)
                ?: bluetoothPeerLabel(runCatching { connection.device.name }.getOrNull())
            val credential = checkNotNull(connection.credential)
            require(readyPeer(credential.id) == null)
            val link = ReceiverLink(credential.id)
            try {
                require(onReady(credential, link, next, receiverName))
            } finally {
                credential.key.fill(0)
            }
            connection.link = link
            connection.credential = null
            connection.ready = true
            handler.removeCallbacks(connection.setupDeadline)
            if (audioReceiver == credential.id) audioPeer = connection
            rememberMtu(connection)
            trace("Secure link authenticated")
            journal(ConnectionJournal.Code.BLE_AUTHENTICATED,
                "mtu=${connection.mtu}, links=${peers.values.count { it.ready }}, audio=${connection.audioAvailable}")
            if (manager.adapter?.isLe2MPhySupported == true) {
                // A faster PHY reduces airtime for the same audio packet when both phones support it.
                runCatching {
                    server?.setPreferredPhy(connection.device, BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
            }
            check(sendTo(credential.id, JSONObject().put("type", "ready")))
            return
        }
        val log = testLog()
        log?.controlLabel(message)?.let {
            log.add("BLE RX $it authenticated: final-fragment handler/parse=${SystemClock.elapsedRealtime() - callbackAt}ms")
        }
        onRequest(checkNotNull(connection.link), message)
    }

    private fun adopt(device: BluetoothDevice, how: String): Peer {
        val connection = Peer(device, initialLinkMtu(linkMtu[device], savedMtu(device), device in carriedLinks))
        peers[device] = connection
        trace("$how, link MTU=${connection.mtu}")
        testLog()?.add("BLE GATT connected")
        journal(ConnectionJournal.Code.BLE_CONNECTED, "mtu=${connection.mtu}")
        connection.setupDeadline = Runnable {
            if (peers[device] === connection && !connection.ready) handshakeTimedOut(connection)
        }
        handler.postDelayed(connection.setupDeadline, HANDSHAKE_TIMEOUT_MS)
        return connection
    }

    private fun rememberMtu(connection: Peer) {
        // Only save negotiated MTUs from authenticated devices, for a link that survives the relay process.
        val mtu = linkMtu[connection.device] ?: return
        if (savedMtu(connection.device) != mtu) mtuStore.edit().putInt(connection.device.address, mtu).apply()
    }

    private fun savedMtu(device: BluetoothDevice) = mtuStore.getInt(device.address, 0).takeIf { it in 23..517 }

    private fun handshakeTimedOut(connection: Peer) {
        journal(ConnectionJournal.Code.BLE_HANDSHAKE_TIMEOUT,
            "subscribed=${connection.subscribed}, hello=${connection.session != null}")
        disconnect(connection, "Handshake timed out, subscribed=${connection.subscribed}, hello=${connection.session != null}")
    }

    private fun advertise() {
        if (advertisement != null || !serviceAdded || audioActive) return
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                handler.post {
                    if (advertisement !== this) return@post
                    handler.removeCallbacks(discoveryDeadline)
                    onAdvertising()
                }
            }

            override fun onStartFailure(errorCode: Int) {
                handler.post {
                    if (advertisement !== this) return@post
                    advertisement = null
                    journal(if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) ConnectionJournal.Code.BLE_UNSUPPORTED
                        else ConnectionJournal.Code.BLE_ADVERTISE_FAILED, "error=$errorCode")
                    if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                        handler.removeCallbacks(discoveryDeadline)
                        if (peers.isEmpty()) onUnsupported()
                    } else if (peers.isEmpty()) onError("Bluetooth discovery failed ($errorCode).")
                    else handler.postDelayed(retryAdvertising, 1_000)
                }
            }
        }
        advertisement = callback
        handler.removeCallbacks(discoveryDeadline)
        handler.postDelayed(discoveryDeadline, DISCOVERY_TIMEOUT_MS)
        try {
            advertiser?.startAdvertising(
                AdvertiseSettings.Builder().setConnectable(true)
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build(),
                AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(Wire.service)).build(),
                callback
            )
        } catch (_: SecurityException) {
            advertisement = null
            onError("Bluetooth permission is unavailable.")
        }
    }

    private fun stopAdvertising() {
        handler.removeCallbacks(discoveryDeadline)
        handler.removeCallbacks(retryAdvertising)
        val callback = advertisement ?: return
        advertisement = null
        runCatching { advertiser?.stopAdvertising(callback) }
    }

    private fun disconnect(connection: Peer, reason: String) {
        if (peers[connection.device] !== connection) return
        trace(reason)
        connection.endReason = reason
        (connection.outputTrace?.log ?: testLog())?.add("BLE reconnect: $reason")
        disconnecting[connection.device] = connection
        // Some stacks never report a disconnect after cancelling a GATT link.
        handler.postDelayed({
            if (disconnecting[connection.device] === connection) disconnecting.remove(connection.device)
        }, GATT_TIMEOUT_MS)
        runCatching { server?.cancelConnection(connection.device) }
        remove(connection)
    }

    private fun remove(connection: Peer) {
        peers.remove(connection.device)
        if (connection.ready) journal(ConnectionJournal.Code.BLE_DROPPED, connection.endReason ?: "unspecified")
        handler.removeCallbacks(connection.setupDeadline)
        connection.credential?.key?.fill(0)
        if (audioPeer === connection) {
            setAudioActive(false)
            audioPeer = null
        }
        clearAudio(connection)
        connection.link?.let(onDisconnect)
        pumpAvailable(null)
        advertise()
    }

    private fun pumpAvailable(last: Peer?, afterAudio: Boolean = false) {
        if (outstanding != null) return
        if (peers.size == 1) {
            val only = peers.values.first()
            pump(only, afterAudio = afterAudio && only === last)
            return
        }
        val order = peers.values.toList()
        val start = order.indexOf(last) + 1
        for (connection in order.drop(start) + order.take(start)) {
            pump(connection, afterAudio = afterAudio && connection === last)
            if (outstanding != null) return
        }
    }

    private fun pump(connection: Peer, retryAudio: Boolean = true, afterAudio: Boolean = false) {
        if (clearingBulk || peers[connection.device] !== connection || outstanding != null || connection.retryingSend) return
        val controlIsSms = if (connection.output != null) connection.outputIsSms else connection.urgent.peekFirst()?.isSms
        // Audio uses a separate characteristic and can go between SMS fragments.
        if (connection.audioSubscribed && audioBeforeControl(controlIsSms, afterAudio, connection.audio.size)) {
            while (true) {
                val audio = connection.audio.pollFirst() ?: break
                if (SystemClock.elapsedRealtime() >= audio.expires) {
                    audioDelivery?.let { it.stale++ }
                    testLog()?.count(AudioTestMetric.DOWNLINK_QUEUE_DROPPED)
                    continue
                }
                connection.submittedAt = SystemClock.elapsedRealtime()
                val status = submit(connection, audioOut, audio.packet, confirm = false)
                if (status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && retryAudio) {
                    connection.audio.addFirst(audio)
                    connection.retryingSend = true
                    handler.postDelayed({
                        connection.retryingSend = false
                        pump(connection, retryAudio = false)
                    }, 8)
                    return
                }
                if (status != BluetoothStatusCodes.SUCCESS) {
                    audioDelivery?.let { it.failed++ }
                    val log = testLog()
                    if (log?.count(AudioTestMetric.DOWNLINK_NOTIFY_FAILED) == 1) {
                        log.add("BLE audio notification submit failed: status=$status")
                    }
                    continue
                }
                connection.audioInFlight = true
                connection.audioDeliveryInFlight = audioDelivery
                audioDelivery?.let {
                    it.submitted++
                    it.delay.record(connection.submittedAt - audio.readyAt)
                }
                val log = testLog()
                connection.audioTrace = log
                if (log != null) {
                    connection.audioSequence = Wire.AudioSeal.sequence(audio.packet)
                    log.track(AudioTestMetric.DOWNLINK_NOTIFY_SUBMITTED, connection.audioSequence)
                }
                if (log?.count(AudioTestMetric.DOWNLINK_NOTIFY_SUBMITTED) == 1) {
                    log.add("BLE first audio notification submitted (${audio.packet.size} bytes)")
                }
                watch(connection, "Gatt audio notification timed out")
                return
            }
        }
        if (!connection.subscribed) return
        try {
            if (connection.output == null) {
                val urgent = connection.urgent.pollFirst()
                val next = urgent ?: (if (audioActive && connection === audioPeer) null else connection.normal.pollFirst())
                    ?: return
                connection.outputIsSnapshot = urgent == null
                connection.queuedBytes -= next.bytes.size
                connection.outputTrace = next.trace
                connection.outputIsSms = next.isSms
                connection.output = Wire.frame(checkNotNull(connection.session).seal(next.bytes))
                connection.offset = 0
            }
            val packet = checkNotNull(connection.output)
            val end = minOf(packet.size, connection.offset + connection.capacity)
            val payload = packet.copyOfRange(connection.offset, end)
            connection.submittedAt = SystemClock.elapsedRealtime()
            val status = submit(connection, transmit, payload, confirm = true)
            connection.outputTrace?.let { (log, label, queuedAt) ->
                log.add("BLE TX $label indication submit: offset=${connection.offset}..$end/${packet.size} status=$status queued=${connection.submittedAt - queuedAt}ms")
            }
            val delay = bleWriteRetryDelay(status, Build.VERSION.SDK_INT < 33, connection.busyRetries)
            if (delay != null) {
                connection.busyRetries++
                connection.retryingSend = true
                handler.postDelayed({
                    connection.retryingSend = false
                    pump(connection, afterAudio = afterAudio)
                }, delay)
                pumpAvailable(connection)
                return
            }
            if (status != BluetoothStatusCodes.SUCCESS) {
                disconnect(connection, "Gatt indication submit failed at offset ${connection.offset}")
                return
            }
            audioDelivery?.let { delivery ->
                delivery.controlTx++
                delivery.controlTxBytes += payload.size
                if (connection.outputIsSnapshot) delivery.snapshotTx++
                if (connection.outputIsSms) delivery.smsTx++
                if (connection !== audioPeer) delivery.otherPeerTx++
            }
            connection.busyRetries = 0
            connection.offset = end
            watch(connection, "Gatt indication timed out at offset $end")
        } catch (error: Exception) {
            disconnect(connection, "Outgoing frame failed: ${error.javaClass.simpleName}")
        }
    }

    private fun watch(connection: Peer, reason: String) {
        val submitted = outstanding
        handler.postDelayed({
            if (submitted != null && outstanding === submitted) {
                outstanding = null
                if (peers[connection.device] !== connection) {
                    pumpAvailable(connection)
                } else if (peers.size == 1) {
                    trace(reason)
                    // A fresh server fences callbacks from the stalled single link.
                    onError("Reconnecting Bluetooth.")
                } else {
                    disconnect(connection, reason)
                }
            }
        }, GATT_TIMEOUT_MS)
    }

    private fun submit(connection: Peer, characteristic: BluetoothGattCharacteristic, value: ByteArray,
                       confirm: Boolean): Int {
        outstanding = Transmission(connection)
        var submitted = false
        try {
            val status = notify(connection.device, characteristic, value, confirm)
            submitted = status == BluetoothStatusCodes.SUCCESS
            return status
        } finally {
            if (!submitted) outstanding = null
        }
    }

    @Suppress("DEPRECATION")
    private fun notify(device: BluetoothDevice, characteristic: BluetoothGattCharacteristic, value: ByteArray,
                       confirm: Boolean): Int {
        val active = server ?: return BluetoothStatusCodes.ERROR_UNKNOWN
        if (Build.VERSION.SDK_INT >= 33) {
            return active.notifyCharacteristicChanged(device, characteristic, confirm, value)
        }
        characteristic.value = value
        return if (active.notifyCharacteristicChanged(device, characteristic, confirm)) BluetoothStatusCodes.SUCCESS
        else BluetoothStatusCodes.ERROR_UNKNOWN
    }

    private fun journal(code: ConnectionJournal.Code, detail: String) = ConnectionJournal.record(appContext, code, detail)

    // Connection-level events only, so release builds log them too for audio reports and device diagnostics.
    private fun trace(message: String) {
        Log.i("EzcallRelay", message)
    }

    private companion object {
        const val MAX_LINKS = PairedReceivers.LIMIT + 2
        const val MAX_QUEUE = 5 * 1024 * 1024
        const val DISCOVERY_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        const val GATT_TIMEOUT_MS = 5_000L
        const val CARRIED_LINK_MS = 1_000L
    }
}
