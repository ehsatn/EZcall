package app.ezcall.receiver

import app.ezcall.android.ConnectionCheck
import app.ezcall.android.LinkIssue
import app.ezcall.android.LinkStage

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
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
import app.ezcall.android.NativeCallOpus
import app.ezcall.android.Wire
import app.ezcall.android.bleWriteRetryDelay
import org.json.JSONObject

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
    private val testLog: () -> AudioTestLog?,
    private val realCallLog: () -> AudioTestLog?
) {
    private data class Frame(val bytes: ByteArray, val diagnostic: String?, val queuedAt: Long, val pongId: String?)
    private data class MicrophonePacket(val bytes: ByteArray, val expiresAt: Long, val readyAt: Long)
    private var active = false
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
    private var microphoneSequence = -1L
    private var lastScan = -6_500L
    private val tried = mutableMapOf<String, Long>()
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
        val detail = "GATT $channel write timed out; frame=${frames.firstOrNull()?.diagnostic ?: "other"}, queuedControl=${frames.size}"
        Log.w("EzcallReceiver", detail)
        realCallLog()?.add(detail)
        retry("The Bluetooth write timed out.", detail)
    }

    fun start() {
        active = true
        startScan()
    }

    fun retryConnectionTest() {
        if (peer != null && !ready) retry("Looking for the sending phone…")
    }

    fun stop() {
        active = false
        handler.removeCallbacks(search)
        stopScan()
        closePeer()
        skipAudioOnce = null
    }

    fun send(body: JSONObject): Boolean {
        val log = testLog()
        val label = log?.controlLabel(body)
        val pongId = if (body.optString("type") == "pong") body.opt("id") as? String else null
        if (!ready || frames.size >= 24) {
            pongId?.let {
                Log.i(ConnectionCheck.PONG_LOG_TAG, "attempt=$it pong_queue_rejected ready=$ready ahead=${frames.size}")
            }
            label?.let { log?.add("BLE TX $it rejected: ready=$ready queuedControl=${frames.size}") }
            return false
        }
        label?.let { log?.add("BLE TX $it queued: ahead=${frames.size} inFlight=${writeChannel()} controlChunk=$maxWrite") }
        return guarded {
            enqueue(checkNotNull(session).seal(body.toString().toByteArray()), label, pongId)
        }
    }

    fun sendAudio(packet: ByteArray, expiresAt: Long, readyAt: Long): Boolean {
        if (audioMedia == CallMedia.COC) {
            val sent = coc?.send(packet, expiresAt) == true
            if (sent) {
                val log = testLog() ?: realCallLog()
                log?.bleUplinkQueue?.record(SystemClock.elapsedRealtime() - readyAt)
                log?.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, Wire.AudioSeal.sequence(packet))
            }
            return sent
        }
        if (audioMedia == CallMedia.WIFI) return false
        if (!ready || audioRx == null || packet.size > maxAudioWrite) return false
        // Keep up to 60 ms of speech across bursts of GATT write callbacks.
        if (microphonePackets.size == 3) {
            microphonePackets.removeFirst()
            (testLog() ?: realCallLog())?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED)
        }
        microphonePackets.addLast(MicrophonePacket(packet, expiresAt, readyAt))
        if (frames.isEmpty()) pump()
        return ready
    }

    fun clearMicrophonePackets() {
        coc?.clear()
        val log = testLog() ?: realCallLog()
        log?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED, microphonePackets.size)
        microphonePackets.clear()
    }

    fun describeTestLink(log: AudioTestLog) {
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
        testLog()?.add("BLE connection priority: requested=${if (active) "high" else "low-power"} accepted=$accepted")
        if (accepted) {
            requestedPriority = priority
            Log.i("EzcallReceiver", if (active) "Requested low-latency Bluetooth for calls" else "Requested low-power Bluetooth")
        }
    }

    fun selectMedia(media: CallMedia?) {
        clearMicrophonePackets()
        audioMedia = media
    }

    fun usesPinnedWifi() = audioMedia == CallMedia.WIFI

    fun audioPayloadLimit() = when (audioMedia) {
        CallMedia.COC -> if (coc?.ready == true) BleAudioChannel.PAYLOAD_LIMIT else 0
        CallMedia.WIFI -> BleAudioChannel.PAYLOAD_LIMIT
        else -> if (audioRx != null) (maxAudioWrite - Wire.AudioSeal.OVERHEAD).coerceAtLeast(0) else 0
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
            (testLog() ?: realCallLog())?.count(AudioTestMetric.UPLINK_QUEUE_DROPPED, expired)
            realCallLog()?.add(detail)
            Log.d("EzcallReceiver", detail)
        }
        val pending = microphonePackets.firstOrNull() ?: return
        val packet = pending.bytes
        microphonePackets.removeFirst()
        val target = audioRx ?: return
        val gatt = peer ?: return
        val log = testLog()
        val diagnostics = log ?: realCallLog()
        writeStarted = SystemClock.elapsedRealtime()
        val status = runCatching { write(gatt, target, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) }
            .getOrDefault(BluetoothStatusCodes.ERROR_UNKNOWN)
        if (status == BluetoothStatusCodes.SUCCESS) {
            diagnostics?.bleUplinkQueue?.record(writeStarted - pending.readyAt)
            writing = target
            microphoneSequence = if (log != null) Wire.AudioSeal.sequence(packet) else -1L
            log?.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, microphoneSequence)
            if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_SUBMITTED) == 1) {
                diagnostics.add("BLE first microphone write submitted (${packet.size} bytes)")
            }
            handler.postDelayed(writeTimeout, 5_000)
        } else if (diagnostics?.count(AudioTestMetric.UPLINK_WRITE_FAILED) == 1) {
            diagnostics.add("BLE microphone write submit failed: status=$status")
        }
    }

    private fun startScan() {
        if (!active) return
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
                    tried.entries.removeAll { now - it.value >= 18_000 }
                    if (result.device.address in tried) return@post
                    tried[result.device.address] = now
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
        guarded {
            current.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Wire.service)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(),
                callback
            )
            handler.postDelayed(scanTimeout, 45_000)
        }
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        scan?.let { runCatching { scanner?.stopScan(it) } }
        scanner = null
        scan = null
    }

    private fun connect(device: BluetoothDevice) {
        stopScan()
        ConnectionCheck.signal(LinkStage.GATT)
        status("Connecting to the sending phone…")
        guarded {
            peer = checkNotNull(device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE))
            handler.postDelayed(setupTimeout, 15_000)
        }
    }

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = dispatch(gatt) {
            testLog()?.add("BLE connection callback: state=$newState status=$status")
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
            testLog()?.add("BLE MTU callback: mtu=$mtu status=$status")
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
                ConnectionCheck.signal(LinkStage.AUTHENTICATION)
                this@BleReceiver.status("Securing the Bluetooth link…")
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
                val log = testLog()
                val diagnostics = log ?: realCallLog()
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
                    frame.diagnostic?.let {
                        log?.add("BLE TX $it write callback: offset=$frameOffset/${frame.bytes.size} status=$status gatt=${elapsed}ms handler=${handlerDelay}ms")
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS && frame.diagnostic == null) {
                        log?.add("BLE untracked control write callback failed: status=$status")
                    }
                    check(status == BluetoothGatt.GATT_SUCCESS) { "GATT control write callback status=$status" }
                    if (frameOffset == frame.bytes.size) {
                        frames.removeFirst()
                        frameOffset = 0
                    }
                } else if (status == BluetoothGatt.GATT_SUCCESS) {
                    log?.track(AudioTestMetric.UPLINK_WRITE_COMPLETED, microphoneSequence)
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
                        val log = testLog()
                        if (log?.count(AudioTestMetric.DOWNLINK_RECEIVED) == 1) {
                            log.add("BLE first audio notification: bytes=${value.size} handler=${SystemClock.elapsedRealtime() - callbackAt}ms")
                        }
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

    private fun enqueue(body: ByteArray, diagnostic: String? = null, pongId: String? = null) {
        val frame = Frame(Wire.frame(body), diagnostic, SystemClock.elapsedRealtime(), pongId)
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
        frame.diagnostic?.let {
            testLog()?.add("BLE TX $it write submit: offset=$frameOffset..$end/${frame.bytes.size} status=$status queued=${writeStarted - frame.queuedAt}ms")
        }
        if (status != BluetoothStatusCodes.SUCCESS && frame.diagnostic == null) {
            testLog()?.add("BLE untracked control write submit failed: status=$status")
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
            val rotated = rekey(used, keys.next)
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
                .put("persistent_call", "1")
                .put("call_controls", "1").put("call_ownership", "1").put("device_name", Build.MODEL).put("lan_audio", "1")
                .put(LanAudio.REFRESH_CAPABILITY, "1")
                .put(SmsLanSync.CAPABILITY, "1")
                .apply {
                    if (NativeCallOpus.available) put(NativeCallOpus.CAPABILITY, "1")
                    if (rotated) put("rekey", "1")
                }
            enqueue(keys.seal(ready.toString().toByteArray()))
            return
        }
        val envelope = JSONObject(Wire.decode(checkNotNull(session).open(body)))
        if (!ready) {
            require(envelope.getString("type") == "ready")
            handler.removeCallbacks(setupTimeout)
            // A verified sender can reconnect immediately inside the call recovery window.
            tried.remove(peer?.device?.address)
            ready = true
            ConnectionCheck.signal(LinkStage.ROUND_TRIP)
            pump()
        }
        if (envelope.optString("type") == BleAudioChannel.OFFER) {
            openCoC(envelope)
            return
        }
        val log = testLog()
        val label = log?.controlLabel(envelope)
        if (label != null) log?.add("BLE RX $label authenticated: final-fragment handler=${handlerDelay}ms")
        message(envelope)
        if (label == null) testLog()?.let { newLog ->
            if (newLog.controlLabel(envelope) == "call/ringing") {
                newLog.add("BLE RX call/ringing authenticated: final-fragment handler=${handlerDelay}ms")
            }
        }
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
        coc = BleAudioChannel(socket, handler, onReady = { channel ->
            if (coc === channel && !send(JSONObject().put("type", BleAudioChannel.BOUND).put("id", id))) channel.close()
        }, onPacket = { channel, packet, _ ->
            if (coc === channel && ready && audioMedia == CallMedia.COC) {
                testLog()?.count(AudioTestMetric.DOWNLINK_RECEIVED)
                audio(packet)
            }
        }, onClosed = { channel ->
            if (coc === channel) coc = null
        }).also { it.start(token, initiator = true) }
    }

    private fun retry(detail: String, diagnostic: String = detail) {
        testLog()?.add("BLE reconnect: $diagnostic; inFlight=${writeChannel()} queuedControl=${frames.size}")
        stopScan()
        closePeer()
        disconnected()
        status(detail)
        if (active) {
            handler.removeCallbacks(search)
            handler.postDelayed(search, maxOf(2_000L, lastScan + 6_500 - SystemClock.elapsedRealtime()))
        }
    }

    private fun retryAfterAudioSubscriptionTimeout() {
        // A missing descriptor completion can keep Android's GATT writer busy.
        skipAudioOnce = peer?.device
        tried.remove(skipAudioOnce?.address)
        retry("Bluetooth audio setup timed out. Reconnecting…", "GATT audio subscription timed out")
    }

    private fun closePeer() {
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
        retry("Could not establish a secure Bluetooth link. Check the pairing code and try again.", error.javaClass.simpleName)
        false
    }
}
