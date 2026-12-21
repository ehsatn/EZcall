package app.ezcall.android

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class DesktopPairingCancellation {
    private val cancelled = AtomicBoolean(false)
    private val lock = Any()
    private var socket: Socket? = null

    fun attach(target: Socket) {
        val closedNow = synchronized(lock) {
            if (cancelled.get()) true else {
                socket = target
                false
            }
        }
        if (closedNow) runCatching { target.close() }
    }

    fun detach(target: Socket) {
        synchronized(lock) {
            if (socket === target) socket = null
        }
    }

    fun cancel() {
        cancelled.set(true)
        val current = synchronized(lock) {
            val value = socket
            socket = null
            value
        }
        if (current != null) {
            // Socket close runs off the caller (often the main thread) so UI
            // callbacks never wait on socket teardown.
            DesktopCloseExecutor.scheduler.execute { runCatching { current.close() } }
        }
    }

    fun isCancelled(): Boolean = cancelled.get()

    fun throwIfCancelled() {
        if (cancelled.get()) throw DesktopPairingException(DesktopPairingError.CANCELLED)
    }
}

private object DesktopCloseExecutor {
    val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ezcall-pairing-close").apply { isDaemon = true }
    }
}

private object DesktopWriteWatchdog {
    val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(1) { runnable ->
        Thread(runnable, "ezcall-pairing-write-watchdog").apply { isDaemon = true }
    }
}

internal class FrameChannel(
    private val socket: Socket,
    private val scheduleWatchdog: (Runnable, Long) -> Future<*> = { task, delayMs ->
        DesktopWriteWatchdog.scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS)
    }
) : Closeable {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    private fun remainingMillis(deadlineNanos: Long): Int {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0L) throw DesktopPairingException(DesktopPairingError.TIMEOUT)
        return (remaining / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun readExact(buffer: ByteArray, offset: Int, length: Int, deadlineNanos: Long) {
        var read = 0
        while (read < length) {
            socket.soTimeout = remainingMillis(deadlineNanos)
            val count = try {
                input.read(buffer, offset + read, length - read)
            } catch (_: SocketTimeoutException) {
                throw DesktopPairingException(DesktopPairingError.TIMEOUT)
            } catch (error: IOException) {
                throw DesktopPairingException(DesktopPairingError.IO_ERROR, cause = error)
            }
            if (count < 0) throw DesktopPairingException(DesktopPairingError.IO_ERROR, "connection closed")
            read += count
        }
    }

    fun readFrame(deadlineNanos: Long, maxBody: Int): ByteArray {
        val limit = minOf(maxBody, Wire.MAX_FRAME)
        val header = ByteArray(4)
        readExact(header, 0, 4, deadlineNanos)
        val length = ((header[0].toInt() and 0xff) shl 24) or
            ((header[1].toInt() and 0xff) shl 16) or
            ((header[2].toInt() and 0xff) shl 8) or
            (header[3].toInt() and 0xff)
        if (length < 1 || length > limit) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED)
        }
        val body = ByteArray(length)
        readExact(body, 0, length, deadlineNanos)
        return body
    }

    fun writeFrame(body: ByteArray, deadlineNanos: Long) {
        val framed = try {
            Wire.frame(body)
        } catch (_: IllegalArgumentException) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED)
        }
        val timeoutMs = remainingMillis(deadlineNanos)
        val stateLock = Any()
        var completed = false
        var watchdogWon = false
        val watchdog = scheduleWatchdog({
            val shouldClose = synchronized(stateLock) {
                if (completed) false else {
                    watchdogWon = true
                    true
                }
            }
            if (shouldClose) runCatching { socket.close() }
        }, timeoutMs.toLong())
        var writeFailure: IOException? = null
        var finishedByWatchdog = false
        try {
            output.write(framed)
            output.flush()
        } catch (error: IOException) {
            writeFailure = error
        } finally {
            finishedByWatchdog = synchronized(stateLock) {
                completed = true
                watchdogWon
            }
            watchdog.cancel(false)
        }
        val failure = writeFailure
        if (failure != null) {
            if (finishedByWatchdog || System.nanoTime() >= deadlineNanos) {
                throw DesktopPairingException(DesktopPairingError.TIMEOUT, cause = failure)
            }
            throw DesktopPairingException(DesktopPairingError.IO_ERROR, cause = failure)
        }
        if (finishedByWatchdog || System.nanoTime() >= deadlineNanos) {
            throw DesktopPairingException(DesktopPairingError.TIMEOUT)
        }
        if (socket.isClosed) {
            throw DesktopPairingException(DesktopPairingError.IO_ERROR, "connection closed")
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }
}

internal class DesktopSessionConnection(
    private val channel: FrameChannel,
    private val session: Wire.Session,
    private val socket: Socket,
    val endpoint: DesktopEndpoint,
    val desktopName: String,
    private val pingTimeoutMs: Int = 5_000
) : Closeable {
    @Volatile
    private var closed = false
    private val stateLock = Any()
    private val pingLock = Any()

    fun ping(id: String = UUID.randomUUID().toString()): Boolean {
        if (closed) throw DesktopPairingException(DesktopPairingError.PING_FAILED)
        synchronized(pingLock) {
            if (closed) throw DesktopPairingException(DesktopPairingError.PING_FAILED)
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pingTimeoutMs.toLong())
            val request = JSONObject().put("type", "ping").put("id", id).toString().toByteArray(Charsets.UTF_8)
            try {
                val sealed = session.seal(request)
                channel.writeFrame(sealed, deadline)
                val body = channel.readFrame(deadline, DESKTOP_MAX_SESSION_BODY)
                if (body.firstOrNull() == DESKTOP_TAG_ERROR) throw DesktopPairingException(DesktopPairingError.PING_FAILED)
                val plaintext = session.open(body)
                if (plaintext.isEmpty() || plaintext.size > DESKTOP_MAX_CONTROL_JSON) {
                    throw DesktopPairingException(DesktopPairingError.PING_FAILED)
                }
                val text = DesktopLan.decodeUtf8Strict(plaintext) ?: throw DesktopPairingException(DesktopPairingError.PING_FAILED)
                val reply = DesktopLan.parseJsonObjectStrict(text) ?: throw DesktopPairingException(DesktopPairingError.PING_FAILED)
                if (reply.optString("type") != "pong" || reply.optString("id") != id) {
                    throw DesktopPairingException(DesktopPairingError.PING_FAILED)
                }
                return true
            } catch (error: Throwable) {
                close()
                if (error is DesktopPairingException && error.error == DesktopPairingError.PING_FAILED) throw error
                throw DesktopPairingException(DesktopPairingError.PING_FAILED, cause = error)
            }
        }
    }

    fun isOpen(): Boolean = !closed && !socket.isClosed

    override fun close() {
        val shouldClose = synchronized(stateLock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        runCatching { channel.close() }
        runCatching { socket.close() }
    }
}

internal class DesktopPairingResult(
    val desktopName: String,
    val endpoint: DesktopEndpoint,
    val psk: ByteArray,
    val connection: DesktopSessionConnection,
    val nonce: ByteArray? = null
) {
    fun wipePsk() {
        psk.fill(0)
    }
}

internal class DesktopPairingClient(
    private val connectTimeoutMs: Int = 4_000,
    private val handshakeTimeoutMs: Int = 5_000,
    private val sessionTimeoutMs: Int = 5_000,
    private val allowLoopback: Boolean = false,
    private val scalarOverride: BigInteger? = null,
    private val centralScalar: BigInteger? = null,
    private val onStage: (DesktopPairingStage) -> Unit = {}
) {
    private fun connect(
        endpoint: DesktopEndpoint,
        socket: Socket,
        cancellation: DesktopPairingCancellation?
    ) {
        if (!DesktopLan.isLanIpv4(endpoint.host, allowLoopback)) {
            throw DesktopPairingException(DesktopPairingError.INVALID_ENDPOINT)
        }
        cancellation?.throwIfCancelled()
        onStage(DesktopPairingStage.CONNECTING)
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
            cancellation?.throwIfCancelled()
        } catch (_: SocketTimeoutException) {
            if (cancellation?.isCancelled() == true) throw DesktopPairingException(DesktopPairingError.CANCELLED)
            throw DesktopPairingException(DesktopPairingError.TIMEOUT)
        } catch (error: IOException) {
            if (cancellation?.isCancelled() == true) throw DesktopPairingException(DesktopPairingError.CANCELLED)
            throw DesktopPairingException(DesktopPairingError.CONNECT_FAILED, cause = error)
        }
    }

    private fun deadline(): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeTimeoutMs.toLong())

    private fun errorReason(body: ByteArray): String? {
        if (body.firstOrNull() != DESKTOP_TAG_ERROR) return null
        if (body.size < 2 || body.size > 1 + 128) return ""
        val reason = DesktopLan.decodeUtf8Strict(body.copyOfRange(1, body.size)) ?: return ""
        return reason.takeIf { value ->
            value.isNotEmpty() && value.none { Character.getType(it) == Character.CONTROL.toInt() }
        } ?: ""
    }

    private fun mapErrorBody(body: ByteArray, codeFinish: Boolean = false): DesktopPairingException {
        val reason = errorReason(body)
        val error = when (reason) {
            "expired" -> DesktopPairingError.EXPIRED
            "locked" -> DesktopPairingError.LOCKED
            "not-waiting" -> DesktopPairingError.NOT_WAITING
            "busy" -> DesktopPairingError.BUSY
            "rejected" -> if (codeFinish) DesktopPairingError.WRONG_CODE else DesktopPairingError.REJECTED
            "malformed" -> DesktopPairingError.MALFORMED
            "unsupported" -> DesktopPairingError.UNSUPPORTED
            "ready-rejected" -> DesktopPairingError.REJECTED
            "repeated-info" -> DesktopPairingError.REJECTED
            else -> DesktopPairingError.REJECTED
        }
        return DesktopPairingException(error)
    }

    private fun requirePeer(peerName: String) {
        if (!DesktopLan.validatePeerId(peerName)) {
            throw DesktopPairingException(DesktopPairingError.INVALID_PEER)
        }
    }

    private fun finishLink(
        channel: FrameChannel,
        psk: ByteArray,
        peerName: String,
        deadline: Long
    ): Wire.Session {
        onStage(DesktopPairingStage.SECURING_LINK)
        val hello = Wire.CentralHello(centralScalar)
        val request = hello.request
        channel.writeFrame(request, deadline)
        val reply = channel.readFrame(deadline, DESKTOP_MAX_HANDSHAKE_BODY)
        if (reply.firstOrNull() == DESKTOP_TAG_ERROR) throw mapErrorBody(reply)
        if (reply.size != 98 || reply[0] != 2.toByte()) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED)
        }
        val client = request.copyOfRange(1, 66)
        val server = reply.copyOfRange(1, 66)
        val expected = Wire.hmac(psk, "xcall/v1/android".toByteArray(Charsets.UTF_8) + client + server)
        if (!constantTimeEquals(expected, reply.copyOfRange(66, 98))) {
            throw DesktopPairingException(DesktopPairingError.WRONG_SECRET)
        }
        val session = try {
            hello.accept(psk, reply)
        } catch (error: Throwable) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED, cause = error)
        }
        onStage(DesktopPairingStage.EXCHANGING_READY)
        val ready = JSONObject().put("type", "ready").put("peer", peerName).toString().toByteArray(Charsets.UTF_8)
        val sealedReady = try {
            session.seal(ready)
        } catch (error: Throwable) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED, cause = error)
        }
        channel.writeFrame(sealedReady, deadline)
        val readyBody = channel.readFrame(deadline, DESKTOP_MAX_SESSION_BODY)
        if (readyBody.firstOrNull() == DESKTOP_TAG_ERROR) throw mapErrorBody(readyBody)
        val plaintext = try {
            session.open(readyBody)
        } catch (error: Throwable) {
            throw DesktopPairingException(DesktopPairingError.PROOF_MISMATCH, cause = error)
        }
        if (plaintext.isEmpty() || plaintext.size > DESKTOP_MAX_CONTROL_JSON) {
            throw DesktopPairingException(DesktopPairingError.MALFORMED)
        }
        val text = DesktopLan.decodeUtf8Strict(plaintext)
            ?: throw DesktopPairingException(DesktopPairingError.MALFORMED)
        val value = DesktopLan.parseJsonObjectStrict(text)
            ?: throw DesktopPairingException(DesktopPairingError.MALFORMED)
        if (value.optString("type") != "ready") {
            throw DesktopPairingException(DesktopPairingError.MALFORMED)
        }
        return session
    }

    fun pairWithQr(
        endpoint: DesktopEndpoint,
        secret: ByteArray,
        desktopName: String,
        peerName: String,
        cancellation: DesktopPairingCancellation? = null
    ): DesktopPairingResult {
        if (secret.size != DESKTOP_SECRET_LEN) throw DesktopPairingException(DesktopPairingError.INVALID_QR)
        requirePeer(peerName)
        val socket = Socket()
        cancellation?.attach(socket)
        val deadline = deadline()
        var handedOff = false
        try {
            connect(endpoint, socket, cancellation)
            val channel = FrameChannel(socket)
            val session = finishLink(channel, secret, peerName, deadline)
            cancellation?.throwIfCancelled()
            val connection = DesktopSessionConnection(channel, session, socket, endpoint, desktopName, sessionTimeoutMs)
            handedOff = true
            return DesktopPairingResult(desktopName, endpoint, secret.copyOf(), connection)
        } catch (error: Throwable) {
            if (cancellation?.isCancelled() == true) throw DesktopPairingException(DesktopPairingError.CANCELLED)
            if (error is DesktopPairingException) throw error
            throw DesktopPairingException(DesktopPairingError.IO_ERROR, cause = error)
        } finally {
            cancellation?.detach(socket)
            if (!handedOff) runCatching { socket.close() }
        }
    }

    fun pairWithCode(
        endpoint: DesktopEndpoint,
        codeText: String,
        knownNonce: ByteArray?,
        desktopName: String,
        peerName: String,
        limiter: DesktopAttemptLimiter = DesktopAttemptLimiter(),
        cancellation: DesktopPairingCancellation? = null
    ): DesktopPairingResult {
        val code = DesktopLan.parseCode(codeText) ?: throw DesktopPairingException(DesktopPairingError.INVALID_CODE)
        if (knownNonce != null && knownNonce.size != DESKTOP_NONCE_LEN) {
            throw DesktopPairingException(DesktopPairingError.INVALID_NONCE)
        }
        requirePeer(peerName)
        val peerBytes = peerName.toByteArray(Charsets.UTF_8)
        val socket = Socket()
        cancellation?.attach(socket)
        val deadline = deadline()
        var handedOff = false
        var derivedPsk: ByteArray? = null
        try {
            connect(endpoint, socket, cancellation)
            val channel = FrameChannel(socket)
            val nonce = if (knownNonce != null) knownNonce.copyOf() else {
                onStage(DesktopPairingStage.REQUESTING_NONCE)
                channel.writeFrame(byteArrayOf(DESKTOP_TAG_INFO_REQUEST), deadline)
                val info = channel.readFrame(deadline, DESKTOP_MAX_HANDSHAKE_BODY)
                if (info.firstOrNull() == DESKTOP_TAG_ERROR) throw mapErrorBody(info)
                if (info.size != 1 + DESKTOP_NONCE_LEN || info[0] != DESKTOP_TAG_INFO_REPLY) {
                    throw DesktopPairingException(DesktopPairingError.MALFORMED)
                }
                info.copyOfRange(1, 1 + DESKTOP_NONCE_LEN)
            }
            val attemptKey = endpoint.key
            limiter.begin(attemptKey)
            if (limiter.locked(attemptKey)) throw DesktopPairingException(DesktopPairingError.TOO_MANY_ATTEMPTS)
            cancellation?.throwIfCancelled()

            onStage(DesktopPairingStage.VERIFYING_CODE)
            val client = try {
                DesktopSpake2.start(code, nonce, scalarOverride)
            } catch (error: DesktopPairingException) {
                throw error
            } catch (error: Throwable) {
                throw DesktopPairingException(DesktopPairingError.MALFORMED, cause = error)
            }
            val start = ByteArray(1 + DESKTOP_PAKE_MESSAGE_LEN + peerBytes.size)
            start[0] = DESKTOP_TAG_PAKE_START
            System.arraycopy(client.clientMessage, 0, start, 1, DESKTOP_PAKE_MESSAGE_LEN)
            System.arraycopy(peerBytes, 0, start, 1 + DESKTOP_PAKE_MESSAGE_LEN, peerBytes.size)
            channel.writeFrame(start, deadline)
            val reply = channel.readFrame(deadline, DESKTOP_MAX_HANDSHAKE_BODY)
            if (reply.firstOrNull() == DESKTOP_TAG_ERROR) {
                val error = mapErrorBody(reply)
                if (error.error == DesktopPairingError.LOCKED) limiter.markLocked(attemptKey)
                throw error
            }
            if (reply.size != 1 + DESKTOP_PAKE_MESSAGE_LEN || reply[0] != DESKTOP_TAG_PAKE_REPLY) {
                throw DesktopPairingException(DesktopPairingError.MALFORMED)
            }
            val serverMessage = reply.copyOfRange(1, 1 + DESKTOP_PAKE_MESSAGE_LEN)
            val spakeKey = try {
                client.finish(serverMessage)
            } catch (error: DesktopPairingException) {
                throw error
            } catch (error: Throwable) {
                throw DesktopPairingException(DesktopPairingError.MALFORMED, cause = error)
            }
            val psk = try {
                DesktopSpake2.derivePairPsk(spakeKey, nonce)
            } finally {
                spakeKey.fill(0)
            }
            derivedPsk = psk
            val confirm = DesktopSpake2.confirmationMac(psk, nonce, "android")
            val expectedDesktop = DesktopSpake2.confirmationMac(psk, nonce, "desktop")
            val finish = ByteArray(2 + DESKTOP_PAKE_MESSAGE_LEN + 32)
            finish[0] = DESKTOP_TAG_PAKE_FINISH
            finish[1] = DESKTOP_PAKE_MESSAGE_LEN.toByte()
            System.arraycopy(client.clientMessage, 0, finish, 2, DESKTOP_PAKE_MESSAGE_LEN)
            System.arraycopy(confirm, 0, finish, 2 + DESKTOP_PAKE_MESSAGE_LEN, 32)
            channel.writeFrame(finish, deadline)
            val accept = channel.readFrame(deadline, DESKTOP_MAX_HANDSHAKE_BODY)
            if (accept.firstOrNull() == DESKTOP_TAG_ERROR) {
                val error = mapErrorBody(accept, codeFinish = true)
                when (error.error) {
                    DesktopPairingError.WRONG_CODE, DesktopPairingError.LOCKED,
                    DesktopPairingError.REJECTED, DesktopPairingError.MALFORMED -> {
                        limiter.recordFailure(attemptKey)
                        if (error.error == DesktopPairingError.LOCKED) limiter.markLocked(attemptKey)
                    }
                    else -> Unit
                }
                throw error
            }
            if (accept.size != 1 + 32 || accept[0] != DESKTOP_TAG_PAKE_ACCEPT) {
                limiter.recordFailure(attemptKey)
                throw DesktopPairingException(DesktopPairingError.MALFORMED)
            }
            val serverConfirm = accept.copyOfRange(1, 1 + 32)
            if (!constantTimeEquals(expectedDesktop, serverConfirm)) {
                limiter.recordFailure(attemptKey)
                throw DesktopPairingException(DesktopPairingError.WRONG_CODE)
            }
            val session = try {
                finishLink(channel, psk, peerName, deadline)
            } catch (error: DesktopPairingException) {
                limiter.recordFailure(attemptKey)
                throw error
            } catch (error: Throwable) {
                limiter.recordFailure(attemptKey)
                throw DesktopPairingException(DesktopPairingError.IO_ERROR, cause = error)
            }
            cancellation?.throwIfCancelled()
            val connection = DesktopSessionConnection(channel, session, socket, endpoint, desktopName, sessionTimeoutMs)
            handedOff = true
            return DesktopPairingResult(desktopName, endpoint, psk, connection, nonce)
        } catch (error: Throwable) {
            if (cancellation?.isCancelled() == true) throw DesktopPairingException(DesktopPairingError.CANCELLED)
            if (error is DesktopPairingException) throw error
            throw DesktopPairingException(DesktopPairingError.IO_ERROR, cause = error)
        } finally {
            cancellation?.detach(socket)
            if (!handedOff) {
                derivedPsk?.fill(0)
                runCatching { socket.close() }
            }
        }
    }
}

internal class DesktopBeaconGate(
    private val perEndpointIntervalNanos: Long = TimeUnit.MILLISECONDS.toNanos(200),
    private val maxPerSecond: Int = 64
) {
    private val lastByEndpoint = mutableMapOf<String, Long>()
    private var windowStartNanos = 0L
    private var windowCount = 0

    @Synchronized
    fun allow(endpointKey: String, nowNanos: Long): Boolean {
        if (windowStartNanos == 0L || nowNanos - windowStartNanos >= TimeUnit.SECONDS.toNanos(1)) {
            windowStartNanos = nowNanos
            windowCount = 0
        }
        if (windowCount >= maxPerSecond) return false
        val previous = lastByEndpoint[endpointKey]
        if (previous != null && nowNanos - previous < perEndpointIntervalNanos) return false
        if (lastByEndpoint.size > 128) {
            lastByEndpoint.entries.removeAll { nowNanos - it.value > TimeUnit.SECONDS.toNanos(5) }
        }
        lastByEndpoint[endpointKey] = nowNanos
        windowCount++
        return true
    }
}

internal class DesktopDiscovery(
    private val port: Int = DESKTOP_DISCOVERY_PORT,
    private val allowLoopback: Boolean = false,
    private val onBeacon: (DesktopBeacon) -> Unit,
    private val onUnavailable: (Throwable?) -> Unit = {},
    private val beaconGate: DesktopBeaconGate = DesktopBeaconGate(),
    private val socketOpener: () -> DatagramSocket = { DatagramSocket(null) }
) : Closeable {
    private val lock = Any()
    @Volatile
    private var closed = false
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    val boundPort: Int get() = synchronized(lock) { socket?.localPort ?: -1 }

    fun start() {
        synchronized(lock) {
            if (closed || thread != null) return
            thread = Thread({ runLoop() }, "ezcall-desktop-discovery").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun runLoop() {
        val worker = Thread.currentThread()
        var opened: DatagramSocket? = null
        var failure: Throwable? = null
        try {
            val candidate = socketOpener()
            opened = candidate
            try {
                candidate.reuseAddress = true
                candidate.bind(InetSocketAddress(this@DesktopDiscovery.port))
                candidate.broadcast = true
                candidate.soTimeout = 300
            } catch (error: Exception) {
                failure = error
                return
            }
            val installed = synchronized(lock) {
                if (closed) false else {
                    socket = candidate
                    true
                }
            }
            if (!installed) return
            val buffer = ByteArray(DESKTOP_MAX_BEACON_BYTES)
            while (!closed && !candidate.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    candidate.receive(packet)
                    if (closed) break
                    val raw = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                    val beacon = DesktopLan.parseBeacon(raw, packet.address, allowLoopback) ?: continue
                    if (!beaconGate.allow(beacon.endpoint.key, System.nanoTime())) continue
                    if (!closed) onBeacon(beacon)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (error: IOException) {
                    if (!closed) failure = error
                    break
                } catch (_: RuntimeException) {
                    continue
                }
            }
        } catch (error: Throwable) {
            if (!closed) failure = error
        } finally {
            runCatching { opened?.close() }
            synchronized(lock) {
                if (socket === opened) socket = null
                if (thread === worker) thread = null
            }
            val report = failure
            if (report != null && !closed) runCatching { onUnavailable(report) }
        }
    }

    override fun close() {
        val current = synchronized(lock) {
            closed = true
            val s = socket
            socket = null
            thread = null
            s
        }
        runCatching { current?.close() }
    }

    /** Test/background helper: close and wait for the discovery thread to exit. */
    fun closeAndJoin(timeoutMs: Long = 600) {
        val current: DatagramSocket?
        val worker: Thread?
        synchronized(lock) {
            closed = true
            current = socket
            socket = null
            worker = thread
            thread = null
        }
        runCatching { current?.close() }
        if (worker != null && worker !== Thread.currentThread()) {
            runCatching { worker.join(timeoutMs) }
        }
    }
}

