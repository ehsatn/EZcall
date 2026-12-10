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
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.UUID
import kotlin.concurrent.thread

internal fun audioBeforeControl(controlIsSms: Boolean?, afterAudio: Boolean, queuedAudio: Int) =
    controlIsSms == null || (controlIsSms && (!afterAudio || queuedAudio > 1))

internal fun initialLinkMtu(negotiated: Int?, saved: Int?, carried: Boolean) =
    negotiated ?: saved?.takeIf { carried } ?: 23

internal fun bleAudioAvailable(subscribed: Boolean, mtu: Int) =
    subscribed && Wire.AudioSeal.gattPayload(mtu) > Wire.AudioSeal.OVERHEAD

internal fun restartGattOnDiscoveryTimeout(serviceAdded: Boolean, hasPeers: Boolean, advertisingRetried: Boolean) =
    !serviceAdded || (!hasPeers && advertisingRetried)

// A legacy scan response must also fit the 128-bit Service Data field and its two-byte marker.
internal fun fitsAccessoryAdvertisementName(name: String?) =
    name != null && name.toByteArray(Charsets.UTF_8).size in 1..9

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
    private val onCoCLost: (ReceiverLink) -> Unit,
    private val onRequest: (ReceiverLink, JSONObject) -> Unit,
    private val onAudio: (ByteArray, Long) -> Unit,
    private val onDisconnect: (ReceiverLink) -> Unit,
    private val onAdvertising: () -> Unit,
    private val onError: (String) -> Unit,
    private val onUnsupported: () -> Unit,
    private val onAudioDelivery: (String) -> Unit,
    private val onAudioSent: (CallMedia) -> Unit,
    private val testLog: () -> AudioTestLog?
) {
    private val appContext = context.applicationContext
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val mtuStore = context.getSharedPreferences("ble_link", Context.MODE_PRIVATE)
    private val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
    private val linkMtu = mutableMapOf<BluetoothDevice, Int>()
    private val carriedLinks = mutableSetOf<BluetoothDevice>()
    private val advertiser = manager.adapter?.bluetoothLeAdvertiser
    private var server: BluetoothGattServer? = null
    private var serviceAdded = false
    private var advertisement: AccessoryAdvertisement? = null
    private var retriedAdvertisingTimeout = false
    private var clearingBulk = false
    private var openedAt = 0L
    private val peers = linkedMapOf<BluetoothDevice, Peer>()
    private val accessoryBondAttempts = mutableSetOf<String>()
    private val disconnecting = mutableMapOf<BluetoothDevice, Peer>()
    private val transmitSlot = BleTransmitSlot<Peer>()
    @Volatile private var audioPeer: Peer? = null
    private var audioReceiver: String? = null
    @Volatile private var audioActive = false
    @Volatile private var audioMedia = CallMedia.GATT
    private var audioDelivery: AudioDelivery? = null
    private val audioWakeLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:call-audio")
    private val discoveryDeadline = Runnable {
        if (server != null) {
            if (restartGattOnDiscoveryTimeout(serviceAdded, peers.isNotEmpty(), retriedAdvertisingTimeout)) {
                ConnectionCheck.signal(if (serviceAdded) LinkStage.DISCOVERY else LinkStage.SERVICES, LinkIssue.TIMEOUT)
                onError("Retrying Bluetooth discovery.")
            } else {
                retriedAdvertisingTimeout = true
                stopAdvertising()
                advertise()
            }
        }
    }
    private val retryAdvertising = Runnable { advertise() }
    private val resumeAdvertising = Runnable {
        val current = advertisement
        val set = current?.set
        if (set != null && canAdvertise()) {
            handler.removeCallbacks(discoveryDeadline)
            handler.postDelayed(discoveryDeadline, DISCOVERY_TIMEOUT_MS)
            try {
                set.enableAdvertising(true, 0, 0)
            } catch (_: RuntimeException) {
                recreateAdvertisement()
            }
        }
    }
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
        var cocWriteCompleted = false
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
    private data class ControlFrame(val bytes: ByteArray, val trace: ControlTrace?, val isSms: Boolean = false,
                                    val pongId: String? = null)
    private class Peer(val device: BluetoothDevice, var mtu: Int) {
        val input = Wire.Reader()
        lateinit var setupDeadline: Runnable
        var controlStarted = false
        var subscribed = false
        var audioSubscribed = false
        val audioAvailable get() = bleAudioAvailable(audioSubscribed, mtu)
        var supportsCoC = false
        var libOpusDownlink = false
        var supportsPinnedMedia = false
        var cocListener: BluetoothServerSocket? = null
        var coc: BleAudioChannel? = null
        var cocOfferID: String? = null
        var cocBound = false
        val cocReady get() = cocBound && coc?.ready == true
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
        var lanAudioRefresh = false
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
        var outputPongId: String? = null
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
        var linkPriority: BleLinkPriority? = null
        var linkPriorityScheduled = false
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (server == null) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    serviceAdded = true
                    advertise()
                } else {
                    ConnectionCheck.signal(LinkStage.SERVICES, LinkIssue.SERVICES_FAILED, status)
                    onError("The Bluetooth service did not open.")
                }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                val active = server ?: return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val sinceOpen = SystemClock.elapsedRealtime() - openedAt
                    val carried = device in carriedLinks || (advertisement == null && sinceOpen < CARRIED_LINK_MS)
                    // Legacy advertising stops on connection. Keep its identity for the next scan.
                    refreshAdvertisingSet()
                    if (device in peers || device in disconnecting) return@post
                    if (retireDisconnectedTransmission(device)) pumpAvailable(null)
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
                    val released = retireDisconnectedTransmission(device)
                    val connection = peers[device]
                    if (connection == null) {
                        if (released) pumpAvailable(null)
                        if (peers.isEmpty()) refreshAdvertisingSet()
                        return@post
                    }
                    val stage = when {
                        connection.ready -> LinkStage.ROUND_TRIP
                        connection.controlStarted -> LinkStage.AUTHENTICATION
                        else -> LinkStage.GATT
                    }
                    ConnectionCheck.signal(stage, if (stage == LinkStage.GATT) LinkIssue.GATT_FAILED else LinkIssue.LINK_LOST, status)
                    trace("Gatt closed by stack, status=$status")
                    testLog()?.add("BLE disconnected: status=$status")
                    connection.endReason = "Gatt closed by stack, status=$status"
                    remove(connection)
                    if (peers.isEmpty()) refreshAdvertisingSet()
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
                        ConnectionCheck.signal(LinkStage.AUTHENTICATION)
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
                if (audioActive && audioMedia == CallMedia.GATT && connection?.device == device && connection.ready && !connection.closing &&
                    !preparedWrite && offset == 0) onAudio(input, callbackAt)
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
                    if (characteristic.uuid == Wire.receive) {
                        ConnectionCheck.pendingRequestId?.let {
                            Log.i(ConnectionCheck.PONG_LOG_TAG, "pending_attempt=$it gatt_control_write_rejected")
                        }
                    }
                    if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return@post
                }
                val acknowledged = server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (acknowledged != true) {
                    ConnectionCheck.pendingRequestId?.let {
                        Log.i(ConnectionCheck.PONG_LOG_TAG, "pending_attempt=$it gatt_control_ack_failed")
                    }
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
                    ConnectionCheck.pendingRequestId?.let {
                        Log.i(ConnectionCheck.PONG_LOG_TAG, "pending_attempt=$it gatt_control_frame_failed error=${error.javaClass.simpleName}")
                    }
                    if (!connection.ready) ConnectionCheck.signal(LinkStage.AUTHENTICATION, LinkIssue.AUTH_FAILED)
                    disconnect(connection, "Incoming frame failed: ${error.javaClass.simpleName}")
                }
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            handler.post { server?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val callbackAt = SystemClock.elapsedRealtime()
            val submitted = transmitSlot.pending
            handler.post {
                val connection = submitted?.peer?.takeIf { it.device == device } ?: return@post
                if (!transmitSlot.release(submitted)) return@post
                if (peers[device] !== connection) {
                    pumpAvailable(connection)
                    return@post
                }
                if (connection.audioInFlight) {
                    connection.audioInFlight = false
                    connection.audioDeliveryInFlight?.let {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            it.sent++
                            if (it === audioDelivery) onAudioSent(CallMedia.GATT)
                        } else it.failed++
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
                connection.outputPongId?.let {
                    ConnectionCheck.pongCallback(it, status, connection.offset == connection.output?.size)
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (connection.offset == connection.output?.size) {
                        connection.output = null
                        connection.outputTrace = null
                        connection.outputPongId = null
                    }
                    val gap = if (connection.outputIsSnapshot && connection.output != null)
                        firmware.bulkIndicationDelayMs(connection.offset, connection.capacity, audioActive) else 0L
                    if (gap > 0) deferControlSend(connection, gap) else pumpAvailable(connection)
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
            closeCoC(it)
            it.linkPriority?.close()
            handler.removeCallbacks(it.setupDeadline)
            it.credential?.key?.fill(0)
        }
        peers.clear()
        disconnecting.clear()
        transmitSlot.release(transmitSlot.pending)
        audioPeer = null
        old.forEach { runCatching { server?.cancelConnection(it) } }
        runCatching { server?.close() }
        server = null
        serviceAdded = false
    }

    fun onAclDisconnected(device: BluetoothDevice, transport: Int) {
        val gattConnected by lazy {
            runCatching { manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED }
                .getOrDefault(true)
        }
        if (!leLinkDisconnected(transport) { gattConnected }) return
        carriedLinks.remove(device)
        linkMtu.remove(device)
        disconnecting.remove(device)
        val released = !gattConnected && retireDisconnectedTransmission(device)
        val connection = peers[device]
        if (connection != null) {
            connection.endReason = "Bluetooth link lost"
            remove(connection)
        } else if (released) pumpAvailable(null)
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
        log.add("BLE link: ready=${connection.ready} MTU=${connection.mtu} controlChunk=${connection.capacity} bytes audioSubscribed=${connection.audioSubscribed} CoC=${coCReady()} media=${audioMedia.wire} queuedHigh=${connection.urgent.size} queuedBulk=${connection.normal.size}")
    }

    fun selectAudioReceiver(id: String?) {
        if (audioReceiver == id) return
        setAudioActive(false)
        audioReceiver = id
        audioPeer = readyPeer(id)
    }

    fun audioReady() = audioPeer?.let { it.ready && !it.closing && it.audioAvailable } == true
    fun audioReady(id: String, preference: CallMediaPreference) = readyPeer(id)?.let {
        preference.select(it.cocReady, it.audioAvailable, it.supportsPinnedMedia && it.audioRouteV2 && it.lanAudio) != null
    } == true

    fun coCReady() = audioPeer?.let { it.ready && !it.closing && it.cocReady } == true

    fun audioLink() = audioPeer?.takeIf { it.ready && !it.closing }?.link

    fun supportsPinnedMedia() = audioPeer?.supportsPinnedMedia == true

    fun offerCoC() {
        audioPeer?.let(::offerCoC)
    }

    fun prepareCoC() {
        peers.values.toList().forEach { connection ->
            connection.link?.cocRetryAfter = 0L
            offerCoC(connection)
        }
    }

    fun preparePreferredCallMedia(receiver: String?) {
        links().filter { (receiver == null || it.id == receiver) &&
            UplinkHealth.mediaPreference(appContext, it.id).usesCoC }.forEach { link ->
            readyPeer(link.id)?.let { connection ->
                link.cocRetryAfter = 0L
                offerCoC(connection)
            }
        }
    }

    fun selectMedia(media: CallMedia) {
        if (audioMedia != media) audioPeer?.let(::clearAudio)
        audioMedia = media
    }

    private fun publishAudioAvailability(connection: Peer, wasAvailable: Boolean) {
        if (connection.ready && !connection.closing && connection.audioAvailable != wasAvailable) {
            connection.link?.let(onAudioAvailabilityChanged)
        }
    }
    fun supportsAudioPairs() = audioPeer?.audioPairs == true
    fun supportsLibOpusDownlink() = audioPeer?.libOpusDownlink == true
    fun supportsAudioRouteV2() = audioPeer?.audioRouteV2 == true
    fun supportsLanAudio() = audioPeer?.lanAudio == true
    fun supportsLanAudioRefresh(id: String? = audioReceiver) = id?.let(::readyPeer)?.lanAudioRefresh == true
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

    fun callAudioActive() = audioActive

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
        val connection = audioPeer?.takeIf { it.ready && !it.closing } ?: return false
        if (audioMedia == CallMedia.COC) {
            val channel = connection.coc?.takeIf { coCReady() } ?: return false
            val delivery = audioDelivery
            val onWritten: (() -> Unit)? = if (delivery != null && !delivery.cocWriteCompleted) {
                {
                    handler.post {
                        if (audioDelivery === delivery && audioMedia == CallMedia.COC && audioPeer === connection &&
                            connection.coc === channel && !delivery.cocWriteCompleted) {
                            delivery.cocWriteCompleted = true
                            onAudioSent(CallMedia.COC)
                        }
                    }
                }
            } else null
            return channel.send(packet, expires, onWritten)
        }
        if (audioMedia != CallMedia.GATT || !connection.audioSubscribed) return false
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
            if (!active && resumeDiscovery) audioPeer?.let(::scheduleBalancedLink)
            // Avoid toggling advertising at the call boundary on the affected A17 firmware.
            if (active && firmware.pauseDiscoveryForAudio) {
                pauseAdvertisingSet()
                trace("GATT discovery paused during call audio")
            } else if (active) {
                trace("GATT discovery stays active during call audio")
            } else if (resumeDiscovery && firmware.pauseDiscoveryForAudio) {
                if (advertisement == null) advertise() else handler.post(resumeAdvertising)
                trace("GATT discovery resumed after call audio")
            }
        }
        if (active && !audioWakeLock.isHeld) audioWakeLock.acquire()
        if (!active && audioWakeLock.isHeld) audioWakeLock.release()
        if (!active) audioPeer?.let(::clearAudio)
        pumpAvailable(null)
    }

    private fun clearAudio(connection: Peer) {
        connection.coc?.clear()
        testLog()?.count(AudioTestMetric.DOWNLINK_QUEUE_DROPPED, connection.audio.size)
        connection.audio.clear()
    }

    fun enqueue(id: String?, messages: List<JSONObject>, highPriority: Boolean = false, log: AudioTestLog? = null): Boolean {
        val encoded = messages.map { message ->
            val trace = log?.controlLabel(message)?.let { ControlTrace(log, it, SystemClock.elapsedRealtime()) }
            val type = message.optString("type")
            ControlFrame(message.toString().toByteArray(), trace, type == "sms",
                message.optString("id").takeIf { type == "pong" })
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
            require(message.optString("type") == "ready")
            // The compact iOS ready message stands for this set of capabilities on an existing pairing.
            val compact = message.optString("rc") == "1"
            fun readyFlag(name: String) = compact || message.optString(name) == "1"
            connection.canForget = readyFlag("unpair")
            connection.audioPairs = readyFlag("audio_pairs")
            connection.audioRouteV2 = readyFlag("audio_route_v2")
            connection.lanAudio = readyFlag("lan_audio")
            connection.lanAudioRefresh = message.optString(LanAudio.REFRESH_CAPABILITY) == "1"
            connection.lanPcm = readyFlag(LanPcm.CAPABILITY)
            connection.callProgress = readyFlag("call_progress")
            connection.callControls = readyFlag("call_controls")
            connection.callOwnership = readyFlag("call_ownership")
            connection.supportsCoC = readyFlag(BleAudioChannel.CAPABILITY)
            connection.libOpusDownlink = message.optString(NativeCallOpus.CAPABILITY) == "1"
            connection.supportsPinnedMedia = connection.supportsCoC || message.optString("audio_coc_v1") == "1"
            val next = session.next.takeIf { message.optString("rekey") == "1" }
            val receiverName = if (compact) null else bluetoothPeerLabel(message.opt("device_name") as? String)
                ?: bluetoothPeerLabel(runCatching { connection.device.name }.getOrNull())
            val credential = checkNotNull(connection.credential)
            require(readyPeer(credential.id) == null)
            val link = ReceiverLink(credential.id, supportsPingReply = readyFlag("ping_reply"),
                supportsSmsTombstones = readyFlag("sms_tombstones"),
                supportsSmsLan = readyFlag(LanSmsSync.CAPABILITY),
                supportsCalibration = connection.audioRouteV2 && readyFlag("audio_calibration"),
                supportsEndReceipt = readyFlag("call_end_ack"),
                persistentCall = message.optString("persistent_call") == "1",
                diagnosticRole = (message.opt("diagnostics") as? String)
                    ?.takeIf { it == "android_receiver" || it == "iphone_receiver" })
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
            trace(if (compact) "Secure link authenticated with compact ready" else "Secure link authenticated")
            journal(ConnectionJournal.Code.BLE_AUTHENTICATED,
                "mtu=${connection.mtu}, links=${peers.values.count { it.ready }}, audio=${connection.audioAvailable}")
            scheduleBalancedLink(connection)
            if (firmware.requestFasterPhy && manager.adapter?.isLe2MPhySupported == true) {
                // A faster PHY reduces airtime for the same audio packet when both phones support it.
                runCatching {
                    server?.setPreferredPhy(connection.device, BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
            }
            check(sendTo(credential.id, JSONObject().put("type", "ready")))
            if (message.optString("accessory_bond") == "1") {
                handler.postDelayed({
                    if (peers[connection.device] === connection && connection.ready && !connection.closing && !audioActive) {
                        runCatching {
                            if (connection.device.bondState == BluetoothDevice.BOND_NONE &&
                                accessoryBondAttempts.add(credential.id)) {
                                trace("Accessory BLE bond requested: ${connection.device.createBond()}")
                            }
                        }.onFailure { trace("Accessory BLE bond request failed: ${it.javaClass.simpleName}") }
                    }
                }, 1_000)
            }
            if (UplinkHealth.mediaPreference(appContext, link.id).usesCoC) offerCoC(connection)
            return
        }
        if (message.optString("type") == BleAudioChannel.BOUND) {
            if (!connection.cocBound && connection.coc != null && !connection.closing &&
                message.optString("id") == connection.cocOfferID) {
                connection.cocBound = true
                trace("L2CAP audio channel bound")
                if (connection.coc?.ready == true) connection.link?.let(onAudioAvailabilityChanged)
            }
            return
        }
        val log = testLog()
        log?.controlLabel(message)?.let {
            log.add("BLE RX $it authenticated: final-fragment handler/parse=${SystemClock.elapsedRealtime() - callbackAt}ms")
        }
        onRequest(checkNotNull(connection.link), message)
    }

    private fun offerCoC(connection: Peer) {
        if (Build.VERSION.SDK_INT < 29 || !connection.supportsCoC || !connection.ready || connection.closing ||
            connection.cocListener != null || connection.coc != null) return
        val link = connection.link ?: return
        if (SystemClock.elapsedRealtime() < link.cocRetryAfter) return
        // QR pairs the apps without an OS bond. CoC authenticates with the GATT-issued key instead.
        val listener = runCatching { manager.adapter?.listenUsingInsecureL2capChannel() }.getOrNull() ?: return
        connection.cocListener = listener
        val offerID = UUID.randomUUID().toString()
        connection.cocOfferID = offerID
        val token = ByteArray(BleAudioChannel.TOKEN_BYTES).also(SecureRandom()::nextBytes)
        val offer = JSONObject().put("type", BleAudioChannel.OFFER).put("id", offerID).put("psm", listener.psm)
            .put("token", Base64.encodeToString(token, Base64.NO_WRAP))
        if (!sendTo(link.id, offer)) {
            connection.cocListener = null
            connection.cocOfferID = null
            runCatching { listener.close() }
            token.fill(0)
            return
        }
        thread(name = "ezcall-coc-listen", isDaemon = true) {
            val socket = runCatching { listener.accept(8_000) }.getOrNull()
            runCatching { listener.close() }
            handler.post {
                if (connection.cocListener !== listener || peers[connection.device] !== connection || connection.closing) {
                    runCatching { socket?.close() }
                    token.fill(0)
                    return@post
                }
                connection.cocListener = null
                if (socket == null) {
                    deferCoC(connection)
                    connection.cocOfferID = null
                    token.fill(0)
                    return@post
                }
                connection.coc = BleAudioChannel(socket, handler, onReady = { channel ->
                    // The authenticated GATT acknowledgment can arrive before the channel callback.
                    if (connection.coc === channel && connection.cocBound && !connection.closing) {
                        connection.link?.let(onAudioAvailabilityChanged)
                    }
                }, onPacket = { channel, packet, receivedAt ->
                    if (connection.coc === channel && connection.cocBound && audioPeer === connection &&
                        audioActive && audioMedia == CallMedia.COC && !connection.closing) onAudio(packet, receivedAt)
                }, onClosed = { channel ->
                    if (connection.coc === channel) {
                        val wasBound = connection.cocBound
                        if (!wasBound) deferCoC(connection)
                        connection.coc = null
                        connection.cocOfferID = null
                        connection.cocBound = false
                        if (wasBound && audioPeer === connection && audioMedia == CallMedia.COC &&
                            !connection.closing) connection.link?.let(onCoCLost)
                        if (wasBound && !connection.closing) connection.link?.let(onAudioAvailabilityChanged)
                    }
                }).also { it.start(token, initiator = false) }
            }
        }
    }

    private fun scheduleBalancedLink(connection: Peer) {
        if (!firmware.requestsBalancedLink(connection.link?.diagnosticRole) ||
            connection.linkPriority != null || connection.linkPriorityScheduled) return
        connection.linkPriorityScheduled = true
        handler.postDelayed({
            connection.linkPriorityScheduled = false
            if (peers[connection.device] === connection && !connection.closing && !audioActive) {
                connection.linkPriority = BleLinkPriority(appContext, connection.device)
            }
        }, 6_000L)
    }

    private fun closeCoC(connection: Peer) {
        runCatching { connection.cocListener?.close() }
        connection.cocListener = null
        val channel = connection.coc
        connection.coc = null
        connection.cocOfferID = null
        connection.cocBound = false
        channel?.close()
    }

    private fun deferCoC(connection: Peer) {
        // A failed offer on the old GATT link must not delay audio on a new authenticated link.
        connection.link?.cocRetryAfter = SystemClock.elapsedRealtime() + 60_000L
    }

    private fun adopt(device: BluetoothDevice, how: String): Peer {
        ConnectionCheck.signal(LinkStage.GATT)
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
        ConnectionCheck.signal(LinkStage.AUTHENTICATION, LinkIssue.TIMEOUT)
        journal(ConnectionJournal.Code.BLE_HANDSHAKE_TIMEOUT,
            "subscribed=${connection.subscribed}, hello=${connection.session != null}")
        disconnect(connection, "Handshake timed out, subscribed=${connection.subscribed}, hello=${connection.session != null}")
    }

    private fun canAdvertise() = serviceAdded && !(audioActive && firmware.pauseDiscoveryForAudio)

    private inner class AccessoryAdvertisement(private val includeName: Boolean) : AdvertisingSetCallback() {
        var set: AdvertisingSet? = null

        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            handler.post {
                if (advertisement !== this) return@post
                if (status == ADVERTISE_SUCCESS && set != null) {
                    this.set = set
                    if (canAdvertise()) advertisingAvailable() else pauseAdvertisingSet()
                } else {
                    advertisement = null
                    if (includeName && status == ADVERTISE_FAILED_DATA_TOO_LARGE) advertise(includeName = false)
                    else advertisingFailed(status)
                }
            }
        }

        override fun onAdvertisingEnabled(set: AdvertisingSet, enabled: Boolean, status: Int) {
            handler.post {
                if (advertisement !== this) return@post
                if (status != ADVERTISE_SUCCESS) recreateAdvertisement()
                else if (enabled && canAdvertise()) advertisingAvailable()
                else if (enabled) pauseAdvertisingSet()
            }
        }
    }

    private fun advertisingAvailable() {
        handler.removeCallbacks(discoveryDeadline)
        retriedAdvertisingTimeout = false
        onAdvertising()
        if (peers.isEmpty()) ConnectionCheck.signal(LinkStage.DISCOVERY)
    }

    private fun advertisingFailed(status: Int) {
        if (peers.isEmpty()) ConnectionCheck.signal(LinkStage.DISCOVERY, LinkIssue.SCAN_FAILED, status)
        journal(if (status == AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED) ConnectionJournal.Code.BLE_UNSUPPORTED
            else ConnectionJournal.Code.BLE_ADVERTISE_FAILED, "error=$status")
        if (status == AdvertisingSetCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
            handler.removeCallbacks(discoveryDeadline)
            if (peers.isEmpty()) onUnsupported()
        } else if (peers.isEmpty()) onError("Bluetooth discovery failed ($status).")
        else handler.postDelayed(retryAdvertising, 1_000)
    }

    private fun advertise(includeName: Boolean = fitsAccessoryAdvertisementName(
        runCatching { manager.adapter?.name }.getOrNull()
    )) {
        if (advertisement != null || !canAdvertise()) return
        val callback = AccessoryAdvertisement(includeName)
        advertisement = callback
        handler.removeCallbacks(discoveryDeadline)
        handler.postDelayed(discoveryDeadline, DISCOVERY_TIMEOUT_MS)
        val service = ParcelUuid(Wire.service)
        try {
            advertiser?.startAdvertisingSet(
                AdvertisingSetParameters.Builder().setLegacyMode(true).setConnectable(true).setScannable(true)
                    .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                    .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM).build(),
                AdvertiseData.Builder().addServiceUuid(service).build(),
                AdvertiseData.Builder().addServiceData(service, "EZ".toByteArray(Charsets.US_ASCII))
                    .setIncludeDeviceName(includeName).build(),
                null, null, callback
            )
        } catch (_: IllegalArgumentException) {
            advertisement = null
            if (includeName) advertise(includeName = false)
            else advertisingFailed(AdvertisingSetCallback.ADVERTISE_FAILED_DATA_TOO_LARGE)
        } catch (_: SecurityException) {
            advertisement = null
            onError("Bluetooth permission is unavailable.")
        }
    }

    private fun pauseAdvertisingSet() {
        handler.removeCallbacks(resumeAdvertising)
        val set = advertisement?.set ?: return
        handler.removeCallbacks(discoveryDeadline)
        try {
            set.enableAdvertising(false, 0, 0)
        } catch (_: RuntimeException) {
            stopAdvertising()
        }
    }

    private fun refreshAdvertisingSet() {
        if (!canAdvertise()) return
        if (advertisement?.set == null) {
            advertise()
        } else {
            pauseAdvertisingSet()
            if (advertisement == null) advertise() else handler.postDelayed(resumeAdvertising, 150)
        }
    }

    private fun recreateAdvertisement() {
        stopAdvertising()
        advertise()
    }

    private fun stopAdvertising() {
        handler.removeCallbacks(discoveryDeadline)
        handler.removeCallbacks(retryAdvertising)
        handler.removeCallbacks(resumeAdvertising)
        val callback = advertisement ?: return
        advertisement = null
        runCatching { advertiser?.stopAdvertisingSet(callback) }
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
        connection.outputPongId?.let { ConnectionCheck.pongInterrupted(it) }
        connection.urgent.forEach { it.pongId?.let { id -> ConnectionCheck.pongInterrupted(id) } }
        peers.remove(connection.device)
        connection.linkPriority?.close()
        closeCoC(connection)
        if (connection.ready || connection.endReason != null) {
            val reason = connection.endReason ?: "unspecified"
            journalLinkEnd(if (connection.ready) ConnectionJournal.Code.BLE_DROPPED else ConnectionJournal.Code.BLE_LINK_ENDED, reason)
        }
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

    private fun retireDisconnectedTransmission(device: BluetoothDevice): Boolean {
        val ticket = transmitSlot.pending?.takeIf { it.peer.device == device } ?: return false
        // Once the stack removes this connection, its completion may never reach the app.
        if (!transmitSlot.release(ticket)) return false
        trace("Released GATT send after confirmed disconnect")
        return true
    }

    private fun pumpAvailable(last: Peer?, afterAudio: Boolean = false) {
        if (transmitSlot.pending != null) return
        if (peers.size == 1) {
            val only = peers.values.first()
            pump(only, afterAudio = afterAudio && only === last)
            return
        }
        val order = peers.values.toList()
        val start = order.indexOf(last) + 1
        for (connection in order.drop(start) + order.take(start)) {
            pump(connection, afterAudio = afterAudio && connection === last)
            if (transmitSlot.pending != null) return
        }
    }

    private fun pump(connection: Peer, retryAudio: Boolean = true, afterAudio: Boolean = false) {
        if (clearingBulk || peers[connection.device] !== connection || transmitSlot.pending != null || connection.retryingSend) return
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
                val next = urgent ?: (if (firmware.allowsBulkSync(audioActive, connection === audioPeer))
                    connection.normal.pollFirst() else null)
                    ?: return
                connection.outputIsSnapshot = urgent == null
                connection.queuedBytes -= next.bytes.size
                connection.outputTrace = next.trace
                connection.outputPongId = next.pongId
                connection.outputIsSms = next.isSms
                connection.output = Wire.frame(checkNotNull(connection.session).seal(next.bytes))
                connection.offset = 0
            }
            val packet = checkNotNull(connection.output)
            val end = minOf(packet.size, connection.offset + connection.capacity)
            val payload = packet.copyOfRange(connection.offset, end)
            connection.submittedAt = SystemClock.elapsedRealtime()
            val status = submit(connection, transmit, payload, confirm = true)
            connection.outputPongId?.let { ConnectionCheck.pongSubmitted(it, status) }
            connection.outputTrace?.let { (log, label, queuedAt) ->
                log.add("BLE TX $label indication submit: offset=${connection.offset}..$end/${packet.size} status=$status queued=${connection.submittedAt - queuedAt}ms")
            }
            // Only retry a rejected submission. An error in the later callback leaves fragment delivery ambiguous.
            val delay = bleWriteRetryDelay(status, Build.VERSION.SDK_INT < 33, connection.busyRetries,
                retryDisconnected = connection.ready)
            if (delay != null) {
                connection.busyRetries++
                deferControlSend(connection, delay, afterAudio)
                return
            }
            if (status != BluetoothStatusCodes.SUCCESS) {
                disconnect(connection, "Gatt indication submit failed, status=$status, offset=${connection.offset}")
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
            watch(connection, "Gatt indication timed out at offset $end, bulk=${connection.outputIsSnapshot}")
        } catch (error: Exception) {
            disconnect(connection, "Outgoing frame failed: ${error.javaClass.simpleName}")
        }
    }

    private fun deferControlSend(connection: Peer, delay: Long, afterAudio: Boolean = false) {
        connection.retryingSend = true
        handler.postDelayed({
            connection.retryingSend = false
            pump(connection, afterAudio = afterAudio)
        }, delay)
        pumpAvailable(connection)
    }

    private fun watch(connection: Peer, reason: String) {
        val submitted = transmitSlot.pending
        // On this A17 link, the five-second controller timeout can race the app watchdog.
        val delay = firmware.gattSendWatchdogDelayMs(GATT_TIMEOUT_MS, connection.link?.diagnosticRole)
        handler.postDelayed({
            if (transmitSlot.release(submitted)) {
                connection.outputPongId?.takeUnless { connection.audioInFlight }?.let {
                    ConnectionCheck.pongInterrupted(it, timeout = true)
                }
                if (peers[connection.device] !== connection) {
                    pumpAvailable(connection)
                } else if (peers.size == 1) {
                    trace(reason)
                    journalLinkEnd(ConnectionJournal.Code.BLE_LINK_ENDED, reason)
                    // A fresh server fences callbacks from the stalled single link.
                    onError("Reconnecting Bluetooth.")
                } else {
                    disconnect(connection, reason)
                }
            }
        }, delay)
    }

    private fun submit(connection: Peer, characteristic: BluetoothGattCharacteristic, value: ByteArray,
                       confirm: Boolean): Int {
        val ticket = transmitSlot.reserve(connection)
        var submitted = false
        try {
            val status = notify(connection.device, characteristic, value, confirm)
            submitted = status == BluetoothStatusCodes.SUCCESS
            return status
        } finally {
            if (!submitted) transmitSlot.release(ticket)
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

    private fun journalLinkEnd(code: ConnectionJournal.Code, reason: String) {
        val interactive = appContext.getSystemService(PowerManager::class.java).isInteractive
        journal(code, "$reason, screen_on=$interactive, relay_running=${RelayState.current.running}")
    }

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
