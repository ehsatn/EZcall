package app.ezcall.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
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

internal fun audioBeforeControl(controlIsSms: Boolean?, afterAudio: Boolean, queuedAudio: Int,
                                snapshotInProgress: Boolean = false, urgentWaiting: Boolean = false): Boolean {
    // When an urgent command is stuck behind an encrypted frame, alternate its
    // remaining fragments with audio so a busy stream cannot starve the command.
    if (snapshotInProgress) return !urgentWaiting || !afterAudio
    return controlIsSms == null || (controlIsSms && (!afterAudio || queuedAudio > 1))
}

// Keep a sealed data frame short enough to yield to control messages on a slow link.
// A single larger item is still sent intact, and LAN transfers retain their larger batches.
internal fun snapshotBatchBytes(capacity: Int, wantsLan: Boolean): Int =
    if (wantsLan) 12_000 else (capacity * 8).coerceIn(512, 1_440)

internal fun initialLinkMtu(negotiated: Int?, saved: Int?, carried: Boolean) =
    negotiated ?: saved?.takeIf { carried } ?: 23

internal fun bleAudioAvailable(subscribed: Boolean, mtu: Int) =
    subscribed && Wire.AudioSeal.gattPayload(mtu) > Wire.AudioSeal.OVERHEAD

internal fun restartGattOnDiscoveryTimeout(serviceAdded: Boolean, hasPeers: Boolean, advertisingRetried: Boolean) =
    !serviceAdded || (!hasPeers && advertisingRetried)

// A legacy scan response must also fit the 128-bit Service Data field and its two-byte marker.
internal fun fitsAccessoryAdvertisementName(name: String?) =
    name != null && name.toByteArray(Charsets.UTF_8).size in 1..9

// Most recent first. Rotating private addresses would otherwise grow the saved MTU list forever.
internal fun recentLinkAddresses(recent: List<String>, address: String, limit: Int): List<String> =
    (listOf(address) + recent.filter { it != address }).take(limit)

// Links that have not authenticated share a few slots. A new one may replace the oldest that never subscribed;
// authenticated links are never replaced.
internal fun <T> pendingLinkToReplace(pending: List<T>, subscribed: (T) -> Boolean, limit: Int): T? =
    if (pending.size < limit) null else pending.firstOrNull { !subscribed(it) }

internal fun admitsPendingLink(pendingCount: Int, unsubscribedPending: Int, limit: Int) =
    pendingCount < limit || unsubscribedPending > 0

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
    private val linkTiming: AdaptiveLinkTiming,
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
    private val onAudioSent: (CallMedia) -> Unit
) {
    private val appContext = context.applicationContext
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val mtuStore = context.getSharedPreferences("ble_link", Context.MODE_PRIVATE)
    private val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
    private val linkMtu = mutableMapOf<BluetoothDevice, Int>()
    private val carriedLinks = mutableSetOf<BluetoothDevice>()
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    val bluetoothRunning get() = server != null
    private var server: BluetoothGattServer? = null
    private var serviceAdded = false
    private var advertisement: AccessoryAdvertisement? = null
    private var retriedAdvertisingTimeout = false
    // The Bluetooth name identifies the owner nearby; it is only needed while a pairing code is shown.
    private var pairingVisible = false
    private var clearingBulk = false
    private var openedAt = 0L
    private val peers = linkedMapOf<BluetoothDevice, Peer>()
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
    private data class ControlFrame(val bytes: ByteArray, val isSms: Boolean = false,
                                    val pongId: String? = null, val stillNeeded: (() -> Boolean)? = null)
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
        var cocFailures = 0
        var retryRevision = 0
        var coc: BleAudioChannel? = null
        var cocOfferID: String? = null
        var cocBound = false
        var liveGatt = false
        var lastClosedOffer: String? = null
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
        var lanAudioPrepare = false
        var lanAudioDial = false
        var lanAudioKeep = false
        var lanPcm = false
        var linkClient: BluetoothGatt? = null
        var timing: AdaptiveLinkTiming.Session? = null
        var callProgress = false
        var callControls = false
        var callOwnership = false
        val urgent = ArrayDeque<ControlFrame>()
        val normal = ArrayDeque<ControlFrame>()
        val audio = ArrayDeque<PendingAudio>()
        var queuedBytes = 0
        var output: ByteArray? = null
        var outputPongId: String? = null
        var outputIsSms = false
        var outputIsSnapshot = false
        var submittedAt = 0L
        var offset = 0
        // Android allows one outstanding notification or indication, so audio and control share this slot.
        var audioInFlight = false
        var audioDeliveryInFlight: AudioDelivery? = null
        var retryingSend = false
        var busyRetries = 0
        var endReason: String? = null
    }

    @Volatile private var callback: GattCallbacks? = null
    private inner class GattCallbacks : BluetoothGattServerCallback() {
        // A callback queued by the previous server must not touch the next radio session.
        private fun post(action: () -> Unit) {
            handler.post { if (callback === this) action() }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            post {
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
            post {
                val active = server ?: return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    val sinceOpen = SystemClock.elapsedRealtime() - openedAt
                    val carried = device in carriedLinks || (advertisement == null && sinceOpen < CARRIED_LINK_MS)
                    // Legacy advertising stops on connection. Keep its identity for the next scan.
                    refreshAdvertisingSet()
                    if (device in peers || device in disconnecting) return@post
                    if (retireDisconnectedTransmission(device)) pumpAvailable(null)
                    if (!canAdmit()) {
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
                    connection.endReason = "Gatt closed by stack, status=$status"
                    // A clean remote disconnect is not a radio timeout. Do not tune the
                    // next iPhone connection from an intentional close.
                    remove(connection, linkLost = status != BluetoothGatt.GATT_SUCCESS)
                    if (peers.isEmpty()) refreshAdvertisingSet()
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            post {
                if (server == null || mtu !in 23..517) return@post
                linkMtu[device] = mtu
                peers[device]?.let {
                    val wasAvailable = it.audioAvailable
                    it.mtu = mtu
                    if (it.ready) rememberMtu(it)
                    publishAudioAvailability(it, wasAvailable)
                }
            }
        }

        override fun onPhyUpdate(device: BluetoothDevice, txPhy: Int, rxPhy: Int, status: Int) {
            post {
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                             descriptor: BluetoothGattDescriptor) {
            post {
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
            post {
                val characteristic = descriptor.characteristic?.uuid
                val audio = characteristic == Wire.audioOut
                val existing = peers[device]
                val canAdopt = device !in disconnecting && canAdmit() && serviceAdded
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
            post {
                val valid = characteristic.uuid == Wire.receiverKeys && offset == 0
                server?.sendResponse(device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                    offset, if (valid) byteArrayOf(1) else null)
            }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean,
                offset: Int, value: ByteArray) {
            if (callback !== this) return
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
            post {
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
                        receiveFrame(connection, body)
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
            post { server?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val submitted = transmitSlot.pending
            post {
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
                    pumpAvailable(connection, afterAudio = true)
                    return@post
                }
                connection.outputPongId?.let {
                    ConnectionCheck.pongCallback(it, status, connection.offset == connection.output?.size)
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (connection.offset == connection.output?.size) {
                        connection.output = null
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
        if (bluetoothRunning) return
        advertiser = checkNotNull(manager.adapter?.bluetoothLeAdvertiser)
        val service = BluetoothGattService(Wire.service, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        if (transmit.descriptors.isEmpty()) transmit.addDescriptor(BluetoothGattDescriptor(Wire.cccd,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        if (audioOut.descriptors.isEmpty()) audioOut.addDescriptor(BluetoothGattDescriptor(Wire.cccd,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(receive)
        service.addCharacteristic(transmit)
        service.addCharacteristic(audioIn)
        service.addCharacteristic(audioOut)
        service.addCharacteristic(BluetoothGattCharacteristic(Wire.receiverKeys,
            BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        carriedLinks.addAll(runCatching { manager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList()))
        openedAt = SystemClock.elapsedRealtime()
        server = manager.openGattServer(context, GattCallbacks().also { callback = it })
        check(server?.addService(service) == true)
        handler.postDelayed(discoveryDeadline, DISCOVERY_TIMEOUT_MS)
    }

    private val internet = mutableMapOf<String, Remote>()
    private var allowed = emptyList<ReceiverCredential>()
    private var stoppedInternet = false
    private val checkInternet = Runnable { checkRemote() }

    fun internetPath() = internet.values.singleOrNull { it.link != null }?.rtc?.pathInfo()

    fun internetState(): RouteState {
        val active = internet.values.count { it.link != null }
        val bluetooth = links().size > active
        return when {
            active > 0 -> if (bluetooth) RouteState.MIXED else RouteState.ONLINE
            bluetooth -> RouteState.LOCAL
            allowed.none { !it.legacy } -> RouteState.INACTIVE
            InternetRoutes.retryAfterMs() > 0 -> RouteState.LIMITED
            else -> internet.values.firstOrNull()?.rtc?.state ?: RouteState.IDLE
        }
    }

    fun internetCredentials(current: List<ReceiverCredential>, urgent: Boolean = false) {
        allowed = current
        // Pair changes and unpair notifications complete on the relay handler first.
        scheduleInternet(quick = urgent)
    }

    private val retries = mutableMapOf<String, Pair<Long, Long>>()

    private fun scheduleInternet(quick: Boolean = false) {
        if (stoppedInternet) return
        handler.removeCallbacks(checkInternet)
        val delay = when (LinkPreference.read(appContext)) {
            LinkPreference.AUTO -> 6000L
            LinkPreference.BLUETOOTH -> 12000L
            LinkPreference.INTERNET, LinkPreference.INTERNET_ONLY -> 500L
        }
        val now = SystemClock.elapsedRealtime()
        val next = allowed.asSequence().filter { !it.legacy && readyPeer(it.id) == null && it.id !in internet }
            .minOfOrNull { retries[it.id]?.first ?: now } ?: now
        if (internet.values.any { old -> allowed.none { it.id == old.id && it.key.contentEquals(old.key) } }) {
            handler.post(checkInternet)
            return
        }
        handler.postDelayed(checkInternet, maxOf(if (quick) 500L else delay, next - now))
    }

    fun internetRestored() {
        if (stoppedInternet) return
        retries.clear()
        handler.removeCallbacks(checkInternet)
        internet.values.toList().forEach { it.rtc.networkRestored() }
        checkRemote()
    }

    private fun checkRemote() {
        if (stoppedInternet) return
        internet.values.toList().forEach { old ->
            if (allowed.none { it.id == old.id && it.key.contentEquals(old.key) } || readyPeer(old.id) != null)
                old.close()
        }
        for (c in allowed) if (!c.legacy && readyPeer(c.id) == null && c.id !in internet) {
            if ((retries[c.id]?.first ?: 0L) > SystemClock.elapsedRealtime()) {
                scheduleInternet()
                continue
            }
            val remote = Remote(c.id,c.key.copyOf())
            internet[c.id] = remote
            remote.rtc.start()
        }
    }

    private inner class Remote(val id: String, val key: ByteArray) {
        var link: ReceiverLink? = null
        var session: Wire.Session? = null
        private val deadline = Runnable { if (link == null) close() }
        val rtc = InternetLink(appContext, handler, listOf(key), true,
            { handler.postDelayed(deadline,10000) }, ::receive,
            { if (link != null && id == audioReceiver && audioActive) onAudio(it,SystemClock.elapsedRealtime()) },
            ::close)

        fun close() {
            if (internet[id] !== this) return
            internet.remove(id)
            val quick = if (link == null) rtc.fastRelayRetry && id !in retries
                else rtc.handoffRetry && LinkPreference.read(appContext) != LinkPreference.BLUETOOTH
            if (link == null && !stoppedInternet && readyPeer(id) == null) {
                rtc.handshakeFailed()
                val delay = if (quick) 700L else ((retries[id]?.second ?: 3000L).coerceAtLeast(3000L) * 2).coerceAtMost(180000L)
                retries[id] = (SystemClock.elapsedRealtime() + delay + kotlin.random.Random.nextLong(1500)) to delay
            }
            handler.removeCallbacks(deadline)
            rtc.close()
            key.fill(0)
            link?.let { if (audioReceiver == id) setAudioActive(false); onDisconnect(it) }
            scheduleInternet(quick)
        }

        private fun receive(body: ByteArray) {
            val secure = session
            if (secure == null) {
                require(Wire.matchesReceiverHello(key,body))
                val (response,derived) = Wire.makeHello(key,body.copyOf(66))
                session = derived
                check(rtc.send(response))
                return
            }
            val message = JSONObject(Wire.decode(secure.open(body)))
            link?.let { onRequest(it,message); return }
            require(message.optString("type") == "ready" && readyPeer(id) == null)
            val role = message.getString("diagnostics")
            require(role in setOf("iphone_receiver","android_receiver"))
            val newLink = ReceiverLink(id,supportsPingReply=true,supportsSmsTombstones=true,
                supportsEndReceipt=message.optString("call_end_ack") == "1",diagnosticRole=role,persistentCall=true,
                supportsLanHotspot=message.optString(LocalHotspotProtocol.CAPABILITY) == "1")
            require(onReady(ReceiverCredential(id,key,false),newLink,null,null))
            handler.removeCallbacks(deadline)
            retries.remove(id)
            rtc.authenticated()
            trace("WebRTC secure link authenticated")
            link = newLink
            check(send(JSONObject().put("type","ready")))
        }

        fun send(message: JSONObject): Boolean {
            val secure = session ?: return false
            if (link == null) return false
            return rtc.send(secure.seal(message.toString().toByteArray()))
        }
    }

    private fun remote(id: String?) = internet[id]?.takeIf { it.link != null }
    fun internetConnected(id: String) = remote(id) != null
    fun internetAudio() = remoteAudio() != null
    fun sampleCallPath(event: String) { remoteAudio()?.rtc?.sampleCall(event) }
    fun needsRemoteWake(link: ReceiverLink) = link.diagnosticRole == "iphone_receiver" && remote(link.id) != null
    private fun remoteAudio() = remote(audioReceiver)

    fun stop() {
        stoppedInternet = true
        handler.removeCallbacks(checkInternet)
        internet.values.toList().forEach { it.close() }
        stopBluetooth()
    }

    fun stopBluetooth() {
        callback = null
        stopAdvertising()
        advertiser = null
        serviceAdded = false
        retriedAdvertisingTimeout = false
        carriedLinks.clear()
        linkMtu.clear()
        val dropped = peers.values.mapNotNull { it.link }
        if (!internetAudio()) setAudioActive(false, resumeDiscovery = false)
        val old = peers.keys.toList()
        peers.values.forEach {
            it.linkClient?.close()
            closeCoC(it)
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
        if (!stoppedInternet) {
            dropped.forEach(onDisconnect)
            scheduleInternet(quick = true)
        }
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
            remove(connection, linkLost = true)
        } else if (released) pumpAvailable(null)
    }

    fun links(): List<ReceiverLink> = peers.values.mapNotNull { it.link?.takeIf { _ -> it.ready && !it.closing } } +
        internet.values.mapNotNull { it.link }

    fun isCurrent(link: ReceiverLink) = link in links()

    private fun readyPeer(id: String?) = peers.values.firstOrNull { it.ready && !it.closing && it.link?.id == id }

    fun send(message: JSONObject): Boolean = links().map { sendTo(it.id, message) }.any { it }

    fun sendTo(id: String?, message: JSONObject): Boolean = enqueue(id, listOf(message), highPriority = true)

    fun sendToAudio(message: JSONObject) = sendTo(audioReceiver, message)

    fun selectAudioReceiver(id: String?) {
        if (audioReceiver == id) return
        setAudioActive(false)
        audioReceiver = id
        audioPeer = readyPeer(id)
    }

    fun audioReady() = remoteAudio() != null || audioPeer?.let { it.ready && !it.closing && it.audioAvailable } == true
    fun audioReady(id: String, preference: CallMediaPreference) = remote(id) != null || readyPeer(id)?.let {
        preference.select(it.cocReady, it.audioAvailable, it.supportsPinnedMedia && it.audioRouteV2 && it.lanAudio) != null
    } == true

    fun coCReady() = audioPeer?.let { it.ready && !it.closing && it.cocReady } == true

    fun audioLink() = remoteAudio()?.link ?: audioPeer?.takeIf { it.ready && !it.closing }?.link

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
    fun supportsAudioRouteV2() = remoteAudio() != null || audioPeer?.audioRouteV2 == true
    fun supportsLanAudio() = audioPeer?.lanAudio == true
    fun supportsLanAudioPrepare(id: String, outgoing: Boolean = false) = readyPeer(id)?.let {
        it.lanAudioPrepare && (!outgoing || it.lanAudioDial) && it.lanAudio && it.audioRouteV2 && it.supportsPinnedMedia
    } == true

    fun supportsLanAudioKeep(id: String) = readyPeer(id)?.let {
        it.lanAudioKeep && it.lanAudio && it.audioRouteV2 && it.supportsPinnedMedia && it.link?.persistentCall == true
    } == true

    fun supportsLanAudioRefresh(id: String? = audioReceiver) = id?.let(::readyPeer)?.lanAudioRefresh == true
    fun supportsLanPcm() = audioPeer?.lanPcm == true
    fun supportsCallProgress(id: String) = remote(id) != null || readyPeer(id)?.callProgress == true
    fun supportsCallOwnership(id: String) = remote(id) != null || readyPeer(id)?.callOwnership == true

    fun audioPayloadLimit() = if (remoteAudio() != null) 480 else audioPeer?.let { (it.gattPayload - Wire.AudioSeal.OVERHEAD).coerceAtLeast(0) } ?: 0

    fun supportsCallControls(id: String) = remote(id) != null || readyPeer(id)?.callControls == true

    /** A preflight may recycle one idle BLE link, never a remote connection or queued control write. */
    fun stalledAudioLink(link: ReceiverLink) = readyPeer(link.id)?.let {
        it.link === link && it.audioSubscribed && it.mtu <= 23 && !it.cocReady
    } == true

    fun retryIdleAudioLink(link: ReceiverLink): Boolean {
        val peer = readyPeer(link.id) ?: return false
        if (peer.link !== link || audioActive || remote(link.id) != null || peer.audioAvailable || peer.cocReady ||
            peer.output != null || peer.urgent.isNotEmpty() || peer.normal.isNotEmpty() ||
            peer.audio.isNotEmpty() || transmitSlot.pending?.peer === peer) return false
        disconnect(peer, "Pezhvak retry for unavailable audio")
        return true
    }

    fun disconnectReceiver(id: String) {
        internet[id]?.close()
        peers.values.filter { (it.link?.id ?: it.credential?.id) == id }.forEach { disconnect(it, "Receiver disconnected") }
    }

    fun sendForget(id: String, message: JSONObject): Boolean {
        remote(id)?.let { return it.send(message) }
        val connection = readyPeer(id)?.takeIf { it.canForget } ?: return false
        connection.closing = true
        // Finish the sealed frame already in progress, then send unpair ahead of any other data.
        connection.urgent.clear()
        connection.normal.clear()
        clearAudio(connection)
        val encoded = message.toString().toByteArray()
        connection.urgent.add(ControlFrame(encoded))
        connection.queuedBytes = encoded.size
        pump(connection)
        return peers[connection.device] === connection
    }

    fun snapshotPaused(id: String): Boolean {
        remote(id)?.let { return audioActive || it.rtc.queued() > 32768 }
        val peer = readyPeer(id) ?: return false
        return !firmware.allowsBulkSync(audioActive, peer === audioPeer)
    }

    fun snapshotCapacity(id: String) = if (remote(id) != null) 1440 else readyPeer(id)?.capacity ?: 20

    fun gattLosses(): Int = audioDelivery?.let { it.stale + it.evicted + it.failed } ?: 0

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
        remoteAudio()?.let {
            if (expires < SystemClock.elapsedRealtime()) return false
            val sent = it.rtc.send(packet,true)
            if (sent) onAudioSent(CallMedia.GATT)
            return sent
        }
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
        connection.audio.clear()
    }

    fun enqueue(id: String?, messages: List<JSONObject>, highPriority: Boolean = false,
                stillNeeded: (() -> Boolean)? = null): Boolean {
        remote(id)?.let { target ->
            if (stillNeeded?.invoke() == false) return true
            if (!highPriority && target.rtc.queued() > 65536) return false
            return messages.all { target.send(it) }
        }
        val encoded = messages.map { message ->
            val type = message.optString("type")
            ControlFrame(message.toString().toByteArray(), type == "sms",
                message.optString("id").takeIf { type == "pong" }, stillNeeded)
        }
        val connection = readyPeer(id)
        if (connection == null) return false
        val bytes = encoded.sumOf { it.bytes.size }
        val queueLimit = if (highPriority) MAX_QUEUE else MAX_QUEUE - Wire.MAX_FRAME
        if (connection.queuedBytes + bytes > queueLimit || encoded.any { it.bytes.size > Wire.MAX_FRAME - 25 }) {
            return false
        }
        val queue = if (highPriority) connection.urgent else connection.normal
        if (!highPriority) trace("Queueing sync: ${encoded.size} frames, $bytes bytes")
        if (stillNeeded != null && !highPriority) encoded.asReversed().forEach(queue::addFirst)
        else queue.addAll(encoded)
        connection.queuedBytes += bytes
        pump(connection)
        return peers[connection.device] === connection
    }

    private fun receiveFrame(connection: Peer, body: ByteArray) {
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
            connection.lanAudioDial = message.optString(LanAudio.DIAL_PREPARE_CAPABILITY) == "1"
            connection.lanAudioPrepare = message.optString(LanAudio.PREPARE_CAPABILITY) == "1"
            connection.lanAudioKeep = message.optString(LanAudio.KEEP_CAPABILITY) == "1"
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
            // Do not tear down an active remote call when Bluetooth briefly returns.
            require(remote(credential.id) == null || audioReceiver != credential.id || !audioActive)
            internet[credential.id]?.close()
            val link = ReceiverLink(credential.id, supportsPingReply = readyFlag("ping_reply"),
                supportsSmsTombstones = readyFlag("sms_tombstones"),
                supportsSmsLan = readyFlag(LanSmsSync.CAPABILITY),
                supportsCalibration = connection.audioRouteV2 && readyFlag("audio_calibration"),
                supportsEndReceipt = readyFlag("call_end_ack"),
                persistentCall = message.optString("persistent_call") == "1",
                diagnosticRole = (message.opt("diagnostics") as? String)
                    ?.takeIf { it == "android_receiver" || it == "iphone_receiver" },
                supportsLanHotspot = message.optString(LocalHotspotProtocol.CAPABILITY) == "1")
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
            if (firmware.requestsFasterPhy(link.diagnosticRole) && manager.adapter?.isLe2MPhySupported == true) {
                // A faster PHY reduces airtime for the same audio packet when both phones support it.
                runCatching {
                    server?.setPreferredPhy(connection.device, BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
            }
            check(sendTo(credential.id, JSONObject().put("type", "ready")))
            if (link.diagnosticRole == "iphone_receiver") {
                val timing = linkTiming.connected(link.id, firmware.initialIphoneLinkDelayMs, SystemClock.elapsedRealtime())
                connection.timing = timing
                trace("BLE priority scheduled after ${timing.delayMs}ms")
                handler.postDelayed({ requestLongerLinkTimeout(connection) }, timing.delayMs)
            }
            if (UplinkHealth.mediaPreference(appContext, link.id).usesCoC) offerCoC(connection)
            return
        }
        if (message.optString("type") == BleAudioChannel.BOUND) {
            if (!connection.cocBound && connection.coc != null && !connection.closing &&
                message.optString("id") == connection.cocOfferID) {
                connection.cocBound = true
                connection.cocFailures = 0
                connection.liveGatt = message.optString(BleAudioChannel.SWITCH) == "1"
                trace("L2CAP audio channel bound")
                if (connection.coc?.ready == true) connection.link?.let(onAudioAvailabilityChanged)
            }
            return
        }
        if (message.optString("type") == BleAudioChannel.CLOSED) {
            val offer = message.optString("id")
            if (offer == connection.lastClosedOffer || offer == connection.cocOfferID) {
                val reason = BleAudioChannel.Failure.entries.firstOrNull { it.wire == message.optString("reason") } ?: return
                recordChannelClose(reason, "peer")
                // A half-open socket may not deliver EOF promptly. Never close a newer offer.
                if (offer == connection.cocOfferID && connection.cocBound) connection.coc?.close()
            }
            return
        }
        onRequest(checkNotNull(connection.link), message)
    }

    fun supportsLiveGatt() = audioPeer?.liveGatt == true && audioReady()

    private fun recordChannelClose(reason: BleAudioChannel.Failure, source: String) {
        ConnectionJournal.record(appContext, ConnectionJournal.Code.AUDIO_TRANSPORT,
            "path=bluetooth, media=coc, coc_close=${reason.wire}, source=$source")
    }

    private fun offerCoC(connection: Peer) {
        // The extra socket only carries SIM call audio. Keep control and SMS on GATT.
        if (Build.VERSION.SDK_INT < 29 || !supportsPstnCallAudio() ||
            !connection.supportsCoC || !connection.ready || connection.closing ||
            connection.cocListener != null || connection.coc != null) return
        val link = connection.link ?: return
        if (SystemClock.elapsedRealtime() < link.cocRetryAfter) return
        // QR pairs the apps without an OS bond. CoC authenticates with the GATT-issued key instead.
        val listener = runCatching { manager.adapter?.listenUsingInsecureL2capChannel() }.getOrNull() ?: return deferCoC(connection)
        connection.retryRevision++
        connection.cocListener = listener
        val offerID = UUID.randomUUID().toString()
        connection.cocOfferID = offerID
        val token = ByteArray(BleAudioChannel.TOKEN_BYTES).also(SecureRandom()::nextBytes)
        val offer = JSONObject().put(BleAudioChannel.SWITCH, true).put("type", BleAudioChannel.OFFER).put("id", offerID).put("psm", listener.psm)
            .put("token", Base64.encodeToString(token, Base64.NO_WRAP))
        if (!sendTo(link.id, offer)) {
            connection.cocListener = null
            connection.cocOfferID = null
            deferCoC(connection)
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
                        connection.lastClosedOffer = connection.cocOfferID
                        recordChannelClose(channel.failure, "sender")
                        if (!connection.closing) deferCoC(connection)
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

    private fun closeCoC(connection: Peer) {
        connection.retryRevision++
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
        val link = connection.link ?: return
        val revision = ++connection.retryRevision
        val wait = cocDelay(connection.cocFailures)
        connection.cocFailures = minOf(5, connection.cocFailures + 1)
        link.cocRetryAfter = SystemClock.elapsedRealtime() + wait
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (connection.retryRevision != revision || connection.link !== link ||
                    peers[connection.device] !== connection || connection.closing || !connection.ready ||
                    !UplinkHealth.mediaPreference(appContext, link.id).usesCoC) return
                // Never renegotiate a working GATT call in the background.
                if (audioActive) handler.postDelayed(this, 5_000) else offerCoC(connection)
            }
        }, wait)
    }

    private fun canAdmit(): Boolean {
        val pending = peers.values.filter { !it.ready }
        return peers.size < MAX_LINKS &&
            admitsPendingLink(pending.size, pending.count { !it.controlStarted }, MAX_PENDING_LINKS)
    }

    private fun adopt(device: BluetoothDevice, how: String): Peer {
        pendingLinkToReplace(peers.values.filter { !it.ready }, { it.controlStarted }, MAX_PENDING_LINKS)?.let {
            disconnect(it, "Unauthenticated link replaced by a new connection")
        }
        ConnectionCheck.signal(LinkStage.GATT)
        val connection = Peer(device, initialLinkMtu(linkMtu[device], savedMtu(device), device in carriedLinks))
        peers[device] = connection
        trace("$how, link MTU=${connection.mtu}")
        journal(ConnectionJournal.Code.BLE_CONNECTED, "mtu=${connection.mtu}")
        connection.setupDeadline = Runnable {
            if (peers[device] === connection && !connection.ready) handshakeTimedOut(connection)
        }
        // A link must subscribe soon; the full handshake window starts once it does.
        handler.postDelayed(connection.setupDeadline, if (connection.controlStarted) HANDSHAKE_TIMEOUT_MS else SUBSCRIBE_TIMEOUT_MS)
        return connection
    }

    private fun rememberMtu(connection: Peer) {
        // Only save negotiated MTUs from authenticated devices, for a link that survives the relay process.
        val mtu = linkMtu[connection.device] ?: return
        val address = connection.device.address
        val recent = mtuStore.getString(RECENT_MTU_KEY, null)?.split(',')?.filter(String::isNotEmpty).orEmpty()
        if (savedMtu(connection.device) == mtu && recent.firstOrNull() == address) return
        val keep = recentLinkAddresses(recent, address, MTU_HISTORY)
        mtuStore.edit().apply {
            mtuStore.all.keys.filter { it != RECENT_MTU_KEY && it !in keep }.forEach(::remove)
            putInt(address, mtu)
            putString(RECENT_MTU_KEY, keep.joinToString(","))
        }.apply()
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

    fun setPairingVisible(visible: Boolean) {
        if (pairingVisible == visible) return
        pairingVisible = visible
        if (advertisement != null) recreateAdvertisement()
    }

    private fun advertise(includeName: Boolean = pairingVisible && fitsAccessoryAdvertisementName(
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
        disconnecting[connection.device] = connection
        // Some stacks never report a disconnect after cancelling a GATT link.
        handler.postDelayed({
            if (disconnecting[connection.device] === connection) disconnecting.remove(connection.device)
        }, GATT_TIMEOUT_MS)
        runCatching { server?.cancelConnection(connection.device) }
        remove(connection)
    }

    // iOS settles on a 720 ms supervision timeout, which the A17 radio misses many times a minute (HCI 0x08, iOS 708).
    // A GATT client on the same link lets Android ask for a 5 s timeout, which iOS accepts. The DCK priority asks for no
    // peripheral latency: with balanced latency 5 the A17 skipped link updates and dropped with HCI 0x28 (Instant Passed).
    // The client stays open until the link ends: closing it earlier makes Android drop the link (HCI 0x13).
    private fun requestLongerLinkTimeout(connection: Peer, retry: Boolean = false) {
        if (peers[connection.device] !== connection || !connection.ready || connection.closing || connection.linkClient != null) return
        connection.linkClient = runCatching {
            connection.device.connectGatt(appContext, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (connection.linkClient !== gatt || peers[connection.device] !== connection) return
                    if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                        requestLinkPriority(connection, gatt, retry)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connection.linkClient = null
                        gatt.close()
                        if (!retry) retryLinkTimeout(connection)
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
        }.onFailure { trace("Longer BLE link timeout unavailable: ${it.javaClass.simpleName}") }.getOrNull()
        if (!retry && connection.linkClient == null) retryLinkTimeout(connection)
    }

    private fun retryLinkTimeout(connection: Peer) {
        handler.postDelayed({ requestLongerLinkTimeout(connection, retry = true) }, 6_000L)
    }

    private fun requestLinkPriority(connection: Peer, gatt: BluetoothGatt, retry: Boolean) {
        if (peers[connection.device] !== connection || connection.linkClient !== gatt || connection.closing) return
        val requested = runCatching {
            gatt.requestConnectionPriority(if (Build.VERSION.SDK_INT >= 33) BluetoothGatt.CONNECTION_PRIORITY_DCK
                else BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        }.getOrDefault(false)
        connection.timing?.requested(SystemClock.elapsedRealtime(), requested)
        trace("Longer BLE link timeout requested: $requested, retry=$retry")
        if (!requested && !retry) {
            // Keep the live client attached. Closing it can tear down the shared physical link.
            handler.postDelayed({ requestLinkPriority(connection, gatt, retry = true) }, 6_000L)
        }
    }

    private fun remove(connection: Peer, linkLost: Boolean = false) {
        if (linkLost && !connection.closing) connection.timing?.lost(SystemClock.elapsedRealtime())
        connection.linkClient?.close()
        connection.outputPongId?.let { ConnectionCheck.pongInterrupted(it) }
        connection.urgent.forEach { it.pongId?.let { id -> ConnectionCheck.pongInterrupted(id) } }
        peers.remove(connection.device)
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
        scheduleInternet()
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
        // The outstanding GATT slot is shared across receivers. Drain a backlog before
        // another receiver starts a long indication, retaining round robin at normal load.
        val speaker = audioPeer
        if (speaker != null && speaker.audio.size > 1 && !(afterAudio && speaker === last)) {
            pump(speaker)
            if (transmitSlot.pending != null) return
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
        // Only audio can interleave with a partially sent encrypted snapshot. Resume
        // at the acknowledged offset when the audio queue drains, never reseal it.
        val snapshotInProgress = connection.output != null && connection.outputIsSnapshot
        if (connection.audioSubscribed && audioBeforeControl(controlIsSms, afterAudio, connection.audio.size,
                snapshotInProgress, connection.urgent.isNotEmpty())) {
            while (true) {
                val audio = connection.audio.pollFirst() ?: break
                if (SystemClock.elapsedRealtime() >= audio.expires) {
                    audioDelivery?.let { it.stale++ }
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
                    continue
                }
                connection.audioInFlight = true
                connection.audioDeliveryInFlight = audioDelivery
                audioDelivery?.let {
                    it.submitted++
                    it.delay.record(connection.submittedAt - audio.readyAt)
                }
                watch(connection, "Gatt audio notification timed out")
                return
            }
        }
        if (!connection.subscribed) return
        try {
            if (connection.output == null) {
                val urgent = connection.urgent.pollFirst()
                while (connection.normal.peekFirst()?.stillNeeded?.invoke() == false) {
                    connection.queuedBytes -= connection.normal.removeFirst().bytes.size
                }
                val next = urgent ?: connection.normal.peekFirst()?.takeIf {
                    it.stillNeeded != null || firmware.allowsBulkSync(audioActive, connection === audioPeer)
                }?.let { connection.normal.removeFirst() } ?: return
                connection.outputIsSnapshot = urgent == null && next.stillNeeded == null
                connection.queuedBytes -= next.bytes.size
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
        }, GATT_TIMEOUT_MS)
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
        const val MAX_PENDING_LINKS = 3
        // Every paired receiver, one joining with a pairing code, and the unauthenticated slots.
        const val MAX_LINKS = PairedReceivers.LIMIT + 1 + MAX_PENDING_LINKS
        const val SUBSCRIBE_TIMEOUT_MS = 8_000L
        const val MTU_HISTORY = 32
        const val RECENT_MTU_KEY = "@recent"
        const val MAX_QUEUE = 5 * 1024 * 1024
        const val DISCOVERY_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        const val GATT_TIMEOUT_MS = 5_000L
        // After iOS's own post-discovery update (1-4 s after connecting), which would replace an earlier request.
        const val CARRIED_LINK_MS = 1_000L
    }
}

internal fun cocDelay(failures: Int): Long = when (failures) {
    0 -> 1000L
    1 -> 2000L
    2 -> 5000L
    3 -> 10000L
    4 -> 30000L
    else -> 60000L
}
