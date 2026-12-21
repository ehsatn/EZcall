package app.ezcall.android

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class DesktopPairingTest {
    private val nonce = ByteArray(16) { 0x22 }
    private val code = "123456"
    private val msgA = hex("41b7a140cf1033d350300bdc7c78d534f45b78af78c0187b079cc57f942e48dd74")
    private val msgB = hex("42e0279d64405d97a9ccf58665d066ddc26fdfb77d629ca02d13f743f029838b1e")
    private val psk = hex("54c16c9ec82a689f3fb624b33375d0bf03d959ea98818fa4f27ffe5010e7f043")
    private val clientConfirm = hex("71818c5bbb4e5a98425f7decc3786d7e6e755df8acdff0691dce3a4809d3f3ff")
    private val serverConfirm = hex("280ec6e71e67efcba416104e8123c556e2d71d8cf0110334949ab86ac1baee52")
    private val wrongMsgA = hex("417ac76bb4af07eaf65c01ae52e12a464bfd807bfecefeb9817adf2c18a5e09162")
    private val scalarA: java.math.BigInteger = DesktopSpake2.scalarFromLittleEndian(ByteArray(32) { 0x11 })
    private val scalarB: java.math.BigInteger = DesktopSpake2.scalarFromLittleEndian(ByteArray(32) { 0x33 })

    private fun hex(value: String) = ByteArray(value.length / 2) {
        value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    @Test
    fun spake2ClientMatchesDesktopVectors() {
        val result = DesktopSpake2.deriveClientPskAndConfirmations(code.toByteArray(), nonce, msgB, scalarA)
        assertArrayEquals(msgA, result.clientMessage)
        assertArrayEquals(psk, result.psk)
        assertArrayEquals(clientConfirm, result.clientConfirm)
        assertArrayEquals(serverConfirm, result.expectedDesktopConfirm)
        result.wipe()
        assertTrue(result.psk.all { it.toInt() == 0 })

        val wrong = DesktopSpake2.start("000000".toByteArray(), nonce, scalarA)
        assertArrayEquals(wrongMsgA, wrong.clientMessage)
        val key = DesktopSpake2.start(code.toByteArray(), nonce, scalarA)
        assertArrayEquals(msgA, key.clientMessage)
        assertArrayEquals(
            psk,
            DesktopSpake2.derivePairPsk(hex("8479ff9ee5eecad9a62dfda68440077fd256dadf9221d0f97e5335eaad6d2f9f"), nonce)
        )

        assertThrows(DesktopPairingException::class.java) {
            DesktopSpake2.start("12345".toByteArray(), nonce)
        }
        assertThrows(DesktopPairingException::class.java) {
            DesktopSpake2.start(code.toByteArray(), ByteArray(15))
        }
        val client = DesktopSpake2.start(code.toByteArray(), nonce, scalarA)
        assertArrayEquals(hex("8479ff9ee5eecad9a62dfda68440077fd256dadf9221d0f97e5335eaad6d2f9f"), client.finish(msgB))
        val invalid = DesktopSpake2.start(code.toByteArray(), nonce, scalarA)
        assertThrows(DesktopPairingException::class.java) { invalid.finish(ByteArray(33)) }
        assertThrows(DesktopPairingException::class.java) {
            invalid.finish(msgB.copyOf().apply { this[0] = 0x41 })
        }
        assertThrows(DesktopPairingException::class.java) { invalid.finish(ByteArray(32)) }
    }

    @Test
    fun attemptLimiterIsKeyedByEndpointAndSurvivesNonceAndRecreation() {
        val limiter = DesktopAttemptLimiter()
        val first = "192.168.1.20:45678"
        val second = "192.168.1.21:45678"
        limiter.begin(first)
        assertEquals(5, limiter.remaining(first))
        repeat(4) { assertEquals(4 - it, limiter.recordFailure(first)) }
        assertFalse(limiter.locked(first))
        assertEquals(0, limiter.recordFailure(first))
        assertTrue(limiter.locked(first))
        // Same endpoint after the desktop rotates its nonce/beacon: budget stays.
        limiter.begin(first)
        assertTrue(limiter.locked(first))
        assertEquals(0, limiter.remaining(first))
        // A second desktop has an independent budget.
        limiter.begin(second)
        assertEquals(5, limiter.remaining(second))
        assertFalse(limiter.locked(second))
        // Only an explicit reset (fresh desktop code/window) clears one endpoint.
        limiter.reset(first)
        assertEquals(5, limiter.remaining(first))
        assertFalse(limiter.locked(first))
        limiter.markLocked(second)
        assertTrue(limiter.locked(second))
        limiter.clear()
        assertEquals(5, limiter.remaining(second))
        assertFalse(limiter.locked(second))
    }

    @Test
    fun attemptLimiterIsBoundedAndPreservesTrackedBudgets() {
        val limiter = DesktopAttemptLimiter(maxAttempts = 5, maxTrackedEndpoints = 3)
        limiter.begin("a")
        limiter.recordFailure("a")
        limiter.recordFailure("a")
        limiter.begin("b")
        limiter.recordFailure("b")
        limiter.begin("c") // zero-budget entry
        // Adding a fourth endpoint evicts the tracked zero-budget entry, not used budgets.
        limiter.begin("d")
        assertEquals(3, limiter.remaining("a"))
        assertEquals(4, limiter.remaining("b"))
        assertEquals(5, limiter.remaining("c"))
        assertEquals(5, limiter.remaining("d"))

        limiter.markLocked("b")
        repeat(20) { index ->
            limiter.begin("extra-$index")
            assertTrue(limiter.locked("b"))
            assertEquals(3, limiter.remaining("a"))
        }
        // A locked endpoint's state is keyed and preserved while zero entries cycle.
        assertEquals(0, limiter.remaining("b"))
    }

    @Test
    fun scannerResultGateReopensAfterDiscardAndStaysClosedAfterDelivery() {
        val gate = DesktopScanResultGate()
        assertFalse(gate.isClaimed())
        assertTrue(gate.tryClaim())
        assertFalse(gate.tryClaim())
        gate.release()
        assertFalse(gate.isClaimed())
        assertTrue(gate.tryClaim())
        gate.close()
        assertTrue(gate.isClaimed())
        assertFalse(gate.tryClaim())
    }

    @Test
    fun beaconJsonValidationMatchesDesktopBounds() {
        val json = JSONObject()
            .put("version", 1)
            .put("name", "EZcall Desktop")
            .put("port", 8765)
            .put("nonce", DesktopLan.encodeNonce(nonce))
            .toString()
        val parsed = DesktopLan.parseBeaconPayload(json)
        assertNotNull(parsed)
        assertEquals("EZcall Desktop", parsed!!.name)
        assertEquals(8765, parsed.port)
        assertArrayEquals(nonce, parsed.nonce)

        val maxName = "a".repeat(64)
        assertNotNull(DesktopLan.parseBeaconPayload(JSONObject()
            .put("version", 1).put("name", maxName).put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString()))
        val persian = "دسکتاپ EZcall"
        assertNotNull(DesktopLan.parseBeaconPayload(JSONObject()
            .put("version", 1).put("name", persian).put("port", 65535)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString()))

        fun reject(json: String) {
            assertNull(json, DesktopLan.parseBeaconPayload(json))
        }
        reject(JSONObject().put("version", 2).put("name", "x").put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject("""{"version":1.0,"name":"x","port":1,"nonce":"${DesktopLan.encodeNonce(nonce)}"}""")
        reject(JSONObject().put("version", 1).put("name", "x").put("port", 0)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "x").put("port", 65536)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "x").put("port", "80")
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "").put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "a".repeat(65)).put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "€".repeat(22)).put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString())
        reject(JSONObject().put("version", 1).put("name", "x").put("port", 1)
            .put("nonce", "bad").toString())
        reject(JSONObject().put("version", 1).put("name", "x").put("port", 1)
            .put("nonce", DesktopLan.encodeNonce(nonce).dropLast(1)).toString())
        reject("not json")
        reject("{}")
        reject(json + " trailing")
        assertFalse(json.contains("xcall:v1:"))
    }

    @Test
    fun beaconSourceMustBeOnTheLocalLan() {
        val raw = JSONObject().put("version", 1).put("name", "Desktop").put("port", 45678)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString().toByteArray()
        val private = InetAddress.getByName("192.168.1.20")
        val linkLocal = InetAddress.getByName("169.254.10.20")
        val public = InetAddress.getByName("8.8.8.8")
        val loopback = InetAddress.getByName("127.0.0.1")
        val good = DesktopLan.parseBeacon(raw, private)
        assertNotNull(good)
        assertEquals("192.168.1.20:45678", good!!.endpoint.key)
        assertNotNull(DesktopLan.parseBeacon(raw, linkLocal))
        assertNull(DesktopLan.parseBeacon(raw, public))
        assertNull(DesktopLan.parseBeacon(raw, null))
        assertNull(DesktopLan.parseBeacon(raw, loopback))
        assertNotNull(DesktopLan.parseBeacon(raw, loopback, allowLoopback = true))
        assertNull(DesktopLan.parseBeacon(ByteArray(0), private))
        assertNull(DesktopLan.parseBeacon(ByteArray(2048), private))
        assertNull(DesktopLan.parseBeacon("not-json".toByteArray(), private))
    }

    @Test
    fun endpointsRequirePrivateOrLinkLocalIpv4AndCanonicalPort() {
        for (good in listOf("192.168.1.20:45678", "10.0.0.5:1", "172.16.0.1:65535",
            "172.31.255.254:1234", "169.254.10.20:8765")) {
            assertEquals(good, DesktopLan.parseEndpoint(good)?.key)
        }
        for (bad in listOf("8.8.8.8:80", "127.0.0.1:80", "0.0.0.0:80", "192.168.01.1:80",
            "192.168.1.256:80", "192.168.1.20", "192.168.1.20:0", "192.168.1.20:65536",
            "192.168.1.20:080", "192.168.1.20:80:90", "ezcall.local:80", "::1:80",
            "192.168.1.20: 80", " 192.168.1.20:80 x")) {
            assertNull(bad, DesktopLan.parseEndpoint(bad))
        }
        assertEquals("127.0.0.1:45678", DesktopLan.parseEndpoint("127.0.0.1:45678", allowLoopback = true)?.key)
        assertNull(DesktopLan.parseEndpoint("8.8.8.8:45678", allowLoopback = true))
    }

    @Test
    fun qrAndCodeParsingIsStrictAndNormalizesPersianDigits() {
        val secret = ByteArray(32) { it.toByte() }
        val payload = DesktopLan.encodeQr(secret)
        assertArrayEquals(secret, DesktopLan.parseQr(payload))
        assertNull(DesktopLan.parseQr(payload + "B"))
        assertNull(DesktopLan.parseQr(payload.dropLast(1) + "="))
        assertNull(DesktopLan.parseQr("other:" + payload))

        assertArrayEquals("123456".toByteArray(), DesktopLan.parseCode("123456"))
        assertArrayEquals("123456".toByteArray(), DesktopLan.parseCode("۱۲۳۴۵۶"))
        assertArrayEquals("123456".toByteArray(), DesktopLan.parseCode("١٢٣٤٥٦"))
        assertNull(DesktopLan.parseCode("12345"))
        assertNull(DesktopLan.parseCode("12345a"))
        assertNull(DesktopLan.parseCode("12 456"))
    }

    @Test
    fun qrImageDecoderReadsDesktopPayload() {
        val secret = ByteArray(32) { 0x5a }
        val payload = DesktopLan.encodeQr(secret)
        val pixels = SenderPairingCode(payload, 256).pixels
        assertArrayEquals(secret, decodeDesktopQrPixels(pixels, 256, 256))
        assertNull(decodeDesktopQrPixels(pixels, 0, 256))
        assertNull(decodeDesktopQrPixels(IntArray(16), 4, 4))
    }

    @Test
    fun peerNameIsBoundedPrintableAndNeverBreaksUtf8() {
        val cleaned = DesktopLan.sanitizePeerName("\nPixel\t9\u0000", "fallback")
        assertFalse(cleaned.any { Character.getType(it) == Character.CONTROL.toInt() })
        assertEquals("Pixel 9", cleaned.replace(Regex(" +"), " ").trim())
        assertTrue(DesktopLan.validatePeerId(cleaned))
        val long = DesktopLan.sanitizePeerName("ن".repeat(200), "fallback")
        assertTrue(long.toByteArray().size <= 128)
        assertTrue(DesktopLan.validatePeerId(long))
        assertEquals("Android Sender", DesktopLan.sanitizePeerName("\n\t", "Android Sender"))
        assertFalse(DesktopLan.validatePeerId(""))
        assertFalse(DesktopLan.validatePeerId("bad\nname"))
        assertFalse(DesktopLan.validatePeerId("a".repeat(129)))
        assertTrue(DesktopLan.validatePeerId("دسکتاپ"))
    }

    @Test
    fun frameChannelRejectsZeroAndOversizedFrames() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = Socket(InetAddress.getByName("127.0.0.1"), server.localPort)
            client.use {
                val accepted = server.accept()
                accepted.use {
                    val out = DataOutputStream(accepted.getOutputStream())
                    out.writeInt(0)
                    out.flush()
                    assertThrows(DesktopPairingException::class.java) {
                        FrameChannel(client).readFrame(System.nanoTime() + 2_000_000_000L, 256)
                    }
                    out.writeInt(300)
                    out.flush()
                    val error = assertThrows(DesktopPairingException::class.java) {
                        FrameChannel(client).readFrame(System.nanoTime() + 2_000_000_000L, 256)
                    }
                    assertEquals(DesktopPairingError.MALFORMED, error.error)
                    val valid = byteArrayOf(1, 2, 3)
                    out.writeInt(valid.size)
                    out.write(valid)
                    out.flush()
                    val channel = FrameChannel(client)
                    val read = channel.readFrame(System.nanoTime() + 2_000_000_000L, 256)
                    assertArrayEquals(valid, read)
                    channel.writeFrame(byteArrayOf(4, 5), System.nanoTime() + 2_000_000_000L)
                    val input = DataInputStream(accepted.getInputStream())
                    assertEquals(2, input.readInt())
                    val echoed = ByteArray(2)
                    input.readFully(echoed)
                    assertArrayEquals(byteArrayOf(4, 5), echoed)
                }
            }
        }
    }

    @Test(timeout = 8_000)
    fun discoveryReceivesLanBeaconAndIgnoresMalformedPackets() {
        val received = mutableListOf<DesktopBeacon>()
        val latch = CountDownLatch(1)
        val discovery = DesktopDiscovery(port = 0, allowLoopback = true, onBeacon = {
            received.add(it)
            latch.countDown()
        })
        try {
            discovery.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (discovery.boundPort !in 1..65535 && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(discovery.boundPort in 1..65535)
            DatagramSocket().use { sender ->
                val target = java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), discovery.boundPort)
                val malformed = "not-json".toByteArray()
                sender.send(DatagramPacket(malformed, malformed.size, target))
                val raw = JSONObject().put("version", 1).put("name", "Desk").put("port", 45678)
                    .put("nonce", DesktopLan.encodeNonce(nonce)).toString().toByteArray()
                sender.send(DatagramPacket(raw, raw.size, target))
                assertTrue(latch.await(3, TimeUnit.SECONDS))
            }
            assertEquals(1, received.size)
            assertEquals("Desk", received[0].name)
            assertEquals("127.0.0.1:45678", received[0].endpoint.key)
            assertArrayEquals(nonce, received[0].nonce)
        } finally {
            discovery.close()
        }
    }

    @Test(timeout = 10_000)
    fun loopbackQrPairingAndEncryptedPingMatchDesktopResponder() {
        val secret = ByteArray(32) { 0x11 }
        val peerName = "Pixel Test"
        val observed = AtomicReference<String?>()
        val serverError = AtomicReference<Throwable?>()
        val pingSeen = AtomicInteger()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    val hello = peer.read()
                    assertEquals(66, hello.size)
                    val (reply, session) = Wire.makeHello(secret, hello)
                    peer.write(reply)
                    peer.write(session.seal("""{"type":"ready"}""".toByteArray()))
                    val ready = session.open(peer.read())
                    val readyJson = JSONObject(String(ready, Charsets.UTF_8))
                    assertEquals("ready", readyJson.getString("type"))
                    observed.set(readyJson.getString("peer"))
                    val ping = session.open(peer.read())
                    val pingJson = JSONObject(String(ping, Charsets.UTF_8))
                    assertEquals("ping", pingJson.getString("type"))
                    pingSeen.incrementAndGet()
                    peer.write(session.seal(JSONObject()
                        .put("type", "pong").put("id", pingJson.getString("id")).toString().toByteArray()))
                    // Wait for the client to close.
                    runCatching { peer.read() }
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val client = DesktopPairingClient(allowLoopback = true)
            val result = client.pairWithQr(endpoint, secret.copyOf(), "Test Desktop", peerName)
            assertEquals("Test Desktop", result.desktopName)
            assertEquals(endpoint, result.endpoint)
            assertArrayEquals(secret, result.psk)
            assertTrue(result.connection.ping("p1"))
            result.connection.close()
            result.wipePsk()
            thread.join(3_000)
            assertNull(serverError.get())
            assertEquals(peerName, observed.get())
            assertEquals(1, pingSeen.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun loopbackWrongQrSecretIsRejectedWithoutPairing() {
        val clientSecret = ByteArray(32) { 0x11 }
        val serverSecret = ByteArray(32) { 0x22 }
        val serverError = AtomicReference<Throwable?>()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    val hello = peer.read()
                    val (reply, session) = Wire.makeHello(serverSecret, hello)
                    peer.write(reply)
                    peer.write(session.seal("""{"type":"ready"}""".toByteArray()))
                    runCatching { peer.read() }
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val client = DesktopPairingClient(allowLoopback = true)
            val error = assertThrows(DesktopPairingException::class.java) {
                client.pairWithQr(endpoint, clientSecret, "Test Desktop", "Pixel Test")
            }
            assertEquals(DesktopPairingError.WRONG_SECRET, error.error)
            thread.join(3_000)
            assertNull(serverError.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun loopbackShortCodeManualNonceAndEncryptedPingMatchDesktopResponder() {
        runShortCodeLoopback(expectInfo = true)
    }

    @Test(timeout = 10_000)
    fun loopbackShortCodeUsesDiscoveryNonceWithoutInfoRequest() {
        runShortCodeLoopback(expectInfo = false)
    }

    private fun runShortCodeLoopback(expectInfo: Boolean) {
        val peerName = "Pixel Manual"
        val observedPeer = AtomicReference<String?>()
        val serverError = AtomicReference<Throwable?>()
        val infoCount = AtomicInteger()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    if (expectInfo) {
                        val info = peer.read()
                        assertArrayEquals(byteArrayOf(DESKTOP_TAG_INFO_REQUEST), info)
                        infoCount.incrementAndGet()
                        peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
                    }
                    val start = peer.read()
                    assertTrue(start.size > 1 + 33)
                    assertEquals(DESKTOP_TAG_PAKE_START, start[0])
                    assertArrayEquals(msgA, start.copyOfRange(1, 34))
                    assertEquals(peerName, String(start.copyOfRange(34, start.size), Charsets.UTF_8))
                    peer.write(byteArrayOf(DESKTOP_TAG_PAKE_REPLY) + msgB)
                    val finish = peer.read()
                    assertEquals(67, finish.size)
                    assertEquals(DESKTOP_TAG_PAKE_FINISH, finish[0])
                    assertEquals(33, finish[1].toInt())
                    assertArrayEquals(msgA, finish.copyOfRange(2, 35))
                    assertArrayEquals(clientConfirm, finish.copyOfRange(35, 67))
                    peer.write(byteArrayOf(DESKTOP_TAG_PAKE_ACCEPT) + serverConfirm)
                    val hello = peer.read()
                    assertEquals(66, hello.size)
                    val (reply, session) = Wire.makeHello(psk, hello)
                    peer.write(reply)
                    peer.write(session.seal("""{"type":"ready"}""".toByteArray()))
                    val ready = session.open(peer.read())
                    val readyJson = JSONObject(String(ready, Charsets.UTF_8))
                    assertEquals("ready", readyJson.getString("type"))
                    observedPeer.set(readyJson.getString("peer"))
                    val ping = session.open(peer.read())
                    val pingJson = JSONObject(String(ping, Charsets.UTF_8))
                    assertEquals("ping", pingJson.getString("type"))
                    peer.write(session.seal(JSONObject()
                        .put("type", "pong").put("id", pingJson.getString("id")).toString().toByteArray()))
                    runCatching { peer.read() }
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val limiter = DesktopAttemptLimiter()
            val result = DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                endpoint = endpoint,
                codeText = code,
                knownNonce = if (expectInfo) null else nonce.copyOf(),
                desktopName = "Test Desktop",
                peerName = peerName,
                limiter = limiter
            )
            assertArrayEquals(psk, result.psk)
            assertEquals(endpoint, result.endpoint)
            assertEquals(if (expectInfo) 1 else 0, infoCount.get())
            assertTrue(result.connection.ping("manual"))
            result.connection.close()
            result.wipePsk()
            thread.join(3_000)
            assertNull(serverError.get())
            assertEquals(peerName, observedPeer.get())
            assertEquals(5, limiter.remaining())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun loopbackWrongShortCodeReportsErrorAndConsumesOneAttempt() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverError = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    val start = peer.read()
                    assertEquals(DESKTOP_TAG_PAKE_START, start[0])
                    assertArrayEquals(wrongMsgA, start.copyOfRange(1, 34))
                    peer.write(byteArrayOf(DESKTOP_TAG_PAKE_REPLY) + msgB)
                    val finish = peer.read()
                    assertEquals(DESKTOP_TAG_PAKE_FINISH, finish[0])
                    assertArrayEquals(wrongMsgA, finish.copyOfRange(2, 35))
                    peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + "rejected".toByteArray())
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, "000000", nonce.copyOf(), "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.WRONG_CODE, error.error)
            assertEquals(4, limiter.remaining())
            thread.join(3_000)
            assertNull(serverError.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun loopbackErrorFrameExpiredIsMappedAndDoesNotConsumeCodeAttempt() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverError = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    val info = peer.read()
                    assertArrayEquals(byteArrayOf(DESKTOP_TAG_INFO_REQUEST), info)
                    peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + "expired".toByteArray())
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.EXPIRED, error.error)
            assertEquals(5, limiter.remaining())
            thread.join(3_000)
            assertNull(serverError.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 8_000)
    fun loopbackTimeoutIsBounded() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            runCatching {
                server.accept().use { socket ->
                    Thread.sleep(700)
                }
            }
            runCatching { server.close() }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val client = DesktopPairingClient(allowLoopback = true, handshakeTimeoutMs = 150)
            val error = assertThrows(DesktopPairingException::class.java) {
                client.pairWithQr(endpoint, ByteArray(32) { 1 }, "Test Desktop", "Pixel Test")
            }
            assertEquals(DesktopPairingError.TIMEOUT, error.error)
            thread.join(3_000)
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }


    @Test
    fun peerValidationRejectsFormatBidiAndUnpairedSurrogates() {
        for (bad in listOf("bad\u202Ename", "bad\u2066name", "bad\u200Fname", "bad\u0000name",
            "bad\uD800name", "bad\uDC00name", "line\u2028break")) {
            assertFalse(bad, DesktopLan.validatePeerId(bad))
        }
        val cleaned = DesktopLan.sanitizePeerName("Desk\u202Et\u2066op\uD800", "Fallback")
        assertFalse(cleaned.any { Character.getType(it) == Character.FORMAT.toInt() })
        assertFalse(cleaned.any { Character.getType(it) == Character.SURROGATE.toInt() })
        assertTrue(DesktopLan.validatePeerId(cleaned))
        // Beacon names are sanitized before they can reach UI or persistence.
        val raw = JSONObject().put("version", 1).put("name", "Desk\u202Etop").put("port", 45678)
            .put("nonce", DesktopLan.encodeNonce(nonce)).toString().toByteArray()
        val beacon = DesktopLan.parseBeacon(raw, InetAddress.getByName("192.168.1.20"))
        assertNotNull(beacon)
        assertFalse(beacon!!.name.any { Character.getType(it) == Character.FORMAT.toInt() })
        assertTrue(DesktopLan.validatePeerId(beacon.name))
    }

    private class ScriptedWriteSocket(
        private val flushStarted: CountDownLatch? = null,
        private val releaseFlush: CountDownLatch? = null,
        private val blockFlush: Boolean = false
    ) : Socket() {
        private val output = object : OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
            override fun flush() {
                if (blockFlush) {
                    flushStarted?.countDown()
                    releaseFlush?.await(5, TimeUnit.SECONDS)
                }
            }
        }

        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getOutputStream(): OutputStream = output
        override fun setSoTimeout(timeout: Int) {}
        override fun getSoTimeout(): Int = 0
    }

    @Test(timeout = 10_000)
    fun writeWatchdogDoesNotCloseSocketAfterSuccessfulWrite() {
        val flushStarted = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val socket = ScriptedWriteSocket(flushStarted, releaseFlush, blockFlush = true)
        val scheduled = AtomicReference<Runnable?>()
        val channel = FrameChannel(socket) { task, _ ->
            scheduled.set(task)
            CompletableFuture<Void>()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val result = AtomicReference<Result<Unit>?>()
        val writer = Thread {
            result.set(runCatching { channel.writeFrame(byteArrayOf(1, 2, 3), deadline) })
        }.apply { isDaemon = true; start() }
        assertTrue(flushStarted.await(2, TimeUnit.SECONDS))
        releaseFlush.countDown()
        writer.join(3_000)
        assertFalse(writer.isAlive)
        assertTrue(result.get()?.isSuccess == true)
        val watchdog = scheduled.get()
        assertNotNull(watchdog)
        val closeThread = Thread { watchdog!!.run() }.apply { isDaemon = true; start() }
        closeThread.join(2_000)
        assertFalse(socket.isClosed)
        channel.close()
        assertTrue(socket.isClosed)
    }

    @Test(timeout = 10_000)
    fun writeWatchdogWinningBeforeCompletionClosesSocketAndTimesOut() {
        val flushStarted = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val socket = ScriptedWriteSocket(flushStarted, releaseFlush, blockFlush = true)
        val scheduled = AtomicReference<Runnable?>()
        val channel = FrameChannel(socket) { task, _ ->
            scheduled.set(task)
            CompletableFuture<Void>()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val result = AtomicReference<Result<Unit>?>()
        val writer = Thread {
            result.set(runCatching { channel.writeFrame(byteArrayOf(1, 2, 3), deadline) })
        }.apply { isDaemon = true; start() }
        assertTrue(flushStarted.await(2, TimeUnit.SECONDS))
        val watchdog = scheduled.get()
        assertNotNull(watchdog)
        val watchdogThread = Thread { watchdog!!.run() }.apply { isDaemon = true; start() }
        watchdogThread.join(2_000)
        assertTrue(socket.isClosed)
        releaseFlush.countDown()
        writer.join(3_000)
        assertFalse(writer.isAlive)
        val failure = result.get()?.exceptionOrNull()
        assertTrue(failure is DesktopPairingException)
        assertEquals(DesktopPairingError.TIMEOUT, (failure as DesktopPairingException).error)
    }

    @Test(timeout = 15_000)
    fun writeWatchdogRaceNeverReturnsSuccessWithClosedSocket() {
        repeat(80) {
            val flushStarted = CountDownLatch(1)
            val releaseFlush = CountDownLatch(1)
            val socket = ScriptedWriteSocket(flushStarted, releaseFlush, blockFlush = true)
            val scheduled = AtomicReference<Runnable?>()
            val channel = FrameChannel(socket) { task, _ ->
                scheduled.set(task)
                CompletableFuture<Void>()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val result = AtomicReference<Result<Unit>?>()
            val writer = Thread {
                result.set(runCatching { channel.writeFrame(byteArrayOf(1, 2, 3), deadline) })
            }.apply { isDaemon = true; start() }
            assertTrue(flushStarted.await(2, TimeUnit.SECONDS))
            val watchdog = Thread { scheduled.get()?.run() }.apply { isDaemon = true; start() }
            releaseFlush.countDown()
            watchdog.join(2_000)
            writer.join(3_000)
            assertFalse(writer.isAlive)
            if (result.get()?.isSuccess == true) {
                assertFalse("successful write must leave socket open", socket.isClosed)
            }
            channel.close()
        }
    }

    private class ScriptedDatagramSocket(
        private val bindError: SocketException? = null,
        private val receiveError: IOException? = null,
        private val sleepOnReceiveMs: Long = 0L
    ) : DatagramSocket(null as SocketAddress?) {
        @Volatile var closedByOwner = false

        override fun bind(bindaddr: SocketAddress?) {
            if (bindError != null) throw bindError
        }

        override fun getLocalPort(): Int = 45678

        override fun receive(p: DatagramPacket) {
            if (receiveError != null) throw receiveError
            if (sleepOnReceiveMs > 0L) Thread.sleep(sleepOnReceiveMs)
        }

        override fun setBroadcast(on: Boolean) {}
        override fun setSoTimeout(timeout: Int) {}
        override fun setReuseAddress(on: Boolean) {}

        override fun close() {
            closedByOwner = true
            super.close()
        }
    }

    @Test(timeout = 8_000)
    fun discoverySocketSetupAndReceiveErrorsCloseSocketAndReportUnavailable() {
        val bindFailure = SocketException("bind failed")
        val bindSocket = ScriptedDatagramSocket(bindError = bindFailure)
        val bindReported = AtomicReference<Throwable?>()
        val bindLatch = CountDownLatch(1)
        val bindDiscovery = DesktopDiscovery(
            port = 0,
            allowLoopback = true,
            onBeacon = {},
            onUnavailable = {
                bindReported.set(it)
                bindLatch.countDown()
            },
            socketOpener = { bindSocket }
        )
        bindDiscovery.start()
        assertTrue(bindLatch.await(2, TimeUnit.SECONDS))
        assertEquals(bindFailure, bindReported.get())
        assertTrue(bindSocket.closedByOwner)
        assertEquals(-1, bindDiscovery.boundPort)
        bindDiscovery.closeAndJoin(500)

        val receiveFailure = IOException("receive failed")
        val receiveSocket = ScriptedDatagramSocket(receiveError = receiveFailure)
        val receiveReported = AtomicReference<Throwable?>()
        val receiveLatch = CountDownLatch(1)
        val receiveDiscovery = DesktopDiscovery(
            port = 0,
            allowLoopback = true,
            onBeacon = {},
            onUnavailable = {
                receiveReported.set(it)
                receiveLatch.countDown()
            },
            socketOpener = { receiveSocket }
        )
        receiveDiscovery.start()
        assertTrue(receiveLatch.await(2, TimeUnit.SECONDS))
        assertEquals(receiveFailure, receiveReported.get())
        assertTrue(receiveSocket.closedByOwner)
        assertEquals(-1, receiveDiscovery.boundPort)
        receiveDiscovery.closeAndJoin(500)
    }

    @Test(timeout = 8_000)
    fun discoveryCloseAndJoinClearsThreadFieldEvenWhenJoinTimesOut() {
        val socket = ScriptedDatagramSocket(sleepOnReceiveMs = 1_000L)
        val discovery = DesktopDiscovery(
            port = 0,
            allowLoopback = true,
            onBeacon = {},
            socketOpener = { socket }
        )
        discovery.start()
        val boundDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (discovery.boundPort !in 1..65535 && System.nanoTime() < boundDeadline) Thread.sleep(10)
        assertTrue(discovery.boundPort in 1..65535)
        val started = System.nanoTime()
        discovery.closeAndJoin(50)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 800)
        assertEquals(-1, discovery.boundPort)
        val field = DesktopDiscovery::class.java.getDeclaredField("thread").apply { isAccessible = true }
        assertNull(field.get(discovery))
        assertTrue(socket.closedByOwner)
    }

    @Test(timeout = 10_000)
    fun stalledReceiverWriteTimesOutAndClosesBounds() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = Socket()
            client.sendBufferSize = 1024
            client.connect(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), server.localPort), 2_000)
            client.use {
                val accepted = server.accept()
                accepted.use {
                    accepted.receiveBufferSize = 1024
                    val channel = FrameChannel(client)
                    val started = System.nanoTime()
                    val payload = ByteArray(60_000) { 0x5a }
                    var timeout: DesktopPairingException? = null
                    repeat(80) {
                        if (timeout != null) return@repeat
                        try {
                            channel.writeFrame(payload, System.nanoTime() + 250_000_000L)
                        } catch (error: DesktopPairingException) {
                            timeout = error
                        }
                    }
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertEquals(DesktopPairingError.TIMEOUT, timeout?.error)
                    assertTrue("write took $elapsedMs ms", elapsedMs < 5_000)
                    assertTrue(client.isClosed || runCatching { client.getOutputStream().write(1) }.isFailure)
                }
            }
        }
    }

    @Test(timeout = 10_000)
    fun cancellationClosesInFlightSocketAndReportsCancelled() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val acceptedLatch = CountDownLatch(1)
        val serverError = AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                server.accept().use {
                    acceptedLatch.countDown()
                    val input = it.getInputStream()
                    while (input.read() >= 0) Unit
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val cancellation = DesktopPairingCancellation()
            val errorRef = AtomicReference<Throwable?>()
            val started = System.nanoTime()
            val worker = Thread {
                try {
                    DesktopPairingClient(allowLoopback = true, handshakeTimeoutMs = 5_000).pairWithQr(
                        endpoint, ByteArray(32) { 1 }, "Test Desktop", "Pixel Test", cancellation
                    )
                } catch (error: Throwable) {
                    errorRef.set(error)
                }
            }.apply { isDaemon = true; start() }
            assertTrue(acceptedLatch.await(2, TimeUnit.SECONDS))
            Thread.sleep(80)
            cancellation.cancel()
            worker.join(2_000)
            assertFalse(worker.isAlive)
            val error = errorRef.get()
            assertTrue(error is DesktopPairingException)
            assertEquals(DesktopPairingError.CANCELLED, (error as DesktopPairingException).error)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
            serverThread.join(2_000)
            assertNull(serverError.get())
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun closeDoesNotWaitForBlockingPing() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverError = AtomicReference<Throwable?>()
        val ready = CountDownLatch(1)
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    val peer = TestPeer(socket)
                    val hello = peer.read()
                    val (reply, session) = Wire.makeHello(ByteArray(32) { 0x11 }, hello)
                    peer.write(reply)
                    peer.write(session.seal("{\"type\":\"ready\"}".toByteArray()))
                    session.open(peer.read())
                    // Read the ping but never answer it.
                    peer.read()
                    ready.countDown()
                    runCatching { Thread.sleep(2_000) }
                }
            } catch (error: Throwable) {
                serverError.set(error)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val result = DesktopPairingClient(allowLoopback = true).pairWithQr(
                endpoint, ByteArray(32) { 0x11 }, "Test Desktop", "Pixel Test"
            )
            val pingThread = Thread {
                runCatching { result.connection.ping("stalled") }
            }.apply { isDaemon = true; start() }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            Thread.sleep(80)
            val started = System.nanoTime()
            result.connection.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("close blocked $closeMs ms", closeMs < 500)
            pingThread.join(2_000)
            assertFalse(pingThread.isAlive)
            assertFalse(result.connection.isOpen())
            result.wipePsk()
            runCatching { server.close() }
            thread.join(2_000)
            assertNull(serverError.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test
    fun discoveryFailedBindCleansUpAndBeaconGateThrottlesFlood() {
        val failed = CountDownLatch(1)
        val discovery = DesktopDiscovery(port = -1, allowLoopback = true, onBeacon = {}, onUnavailable = { failed.countDown() })
        discovery.start()
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(-1, discovery.boundPort)
        discovery.closeAndJoin(500)
        assertEquals(-1, discovery.boundPort)

        val gate = DesktopBeaconGate(perEndpointIntervalNanos = 200_000_000L, maxPerSecond = 2)
        val start = 1_000_000_000L
        assertTrue(gate.allow("192.168.1.2:1", start))
        assertFalse(gate.allow("192.168.1.2:1", start + 100_000_000L))
        assertTrue(gate.allow("192.168.1.2:1", start + 250_000_000L))
        // Global per-second cap limits many distinct endpoints.
        assertFalse(gate.allow("192.168.1.3:1", start + 250_000_000L))
        assertTrue(gate.allow("192.168.1.3:1", start + 1_250_000_000L))
    }

    @Test(timeout = 8_000)
    fun discoveryFloodIsRateLimited() {
        val received = AtomicInteger()
        val discovery = DesktopDiscovery(
            port = 0,
            allowLoopback = true,
            onBeacon = { received.incrementAndGet() },
            beaconGate = DesktopBeaconGate(perEndpointIntervalNanos = 0L, maxPerSecond = 3)
        )
        try {
            discovery.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (discovery.boundPort !in 1..65535 && System.nanoTime() < deadline) Thread.sleep(10)
            val port = discovery.boundPort
            assertTrue(port in 1..65535)
            val raw = JSONObject().put("version", 1).put("name", "Desk").put("port", 45678)
                .put("nonce", DesktopLan.encodeNonce(nonce)).toString().toByteArray()
            DatagramSocket().use { sender ->
                val target = java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
                repeat(25) { sender.send(DatagramPacket(raw, raw.size, target)) }
            }
            Thread.sleep(400)
            assertTrue("received ${received.get()}", received.get() in 1..3)
        } finally {
            discovery.closeAndJoin(600)
        }
        assertEquals(-1, discovery.boundPort)
    }

    @Test
    fun qrLumaDecoderHandlesRowStrideAndScannerSecurityChecklist() {
        val secret = ByteArray(32) { 0x5a }
        val payload = DesktopLan.encodeQr(secret)
        val pixels = SenderPairingCode(payload, 256).pixels
        val stride = 256 + 32
        val luma = ByteArray(stride * 256)
        for (y in 0 until 256) {
            for (x in 0 until 256) {
                val pixel = pixels[y * 256 + x]
                val r = (pixel shr 16) and 0xff
                val g = (pixel shr 8) and 0xff
                val b = pixel and 0xff
                luma[y * stride + x] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
            }
        }
        assertArrayEquals(secret, decodeDesktopQrLuma(java.nio.ByteBuffer.wrap(luma), 256, 256, stride))
        assertNull(decodeDesktopQrLuma(java.nio.ByteBuffer.wrap(ByteArray(4)), 4, 4, 2))
        assertNull(decodeDesktopQrLuma(java.nio.ByteBuffer.wrap(ByteArray(16)), 4, 4, 4))

        fun source(relative: String) = sequenceOf(java.io.File(relative), java.io.File("android/app/$relative"))
            .firstOrNull { it.isFile }?.readText()
        val manifest = source("src/main/AndroidManifest.xml")
        assertNotNull(manifest)
        assertTrue(manifest!!.contains("android.permission.CAMERA"))
        val scannerLine = manifest.lines().first { it.contains("DesktopPairingScannerActivity") }
        assertTrue(scannerLine.contains("exported=\"false\""))
        val scanner = source("src/main/java/app/ezcall/android/DesktopPairingScannerActivity.kt")
        assertNotNull(scanner)
        assertTrue(scanner!!.contains("FLAG_SECURE"))
        assertTrue(scanner.contains("DesktopScanResultGate"))
        assertTrue(scanner.contains("resultGate.release()"))
        assertTrue(scanner.contains("R.string.s_ui_back"))
        val activity = source("src/main/java/app/ezcall/android/DesktopPairingActivity.kt")
        assertNotNull(activity)
        assertTrue(activity!!.contains("WindowInsetsCompat.Type.ime()"))
    }

    private class TestPeer(private val socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output = DataOutputStream(socket.getOutputStream())

        fun read(): ByteArray {
            try {
                val size = input.readInt()
                if (size !in 1..Wire.MAX_FRAME) throw IllegalStateException("bad frame size $size")
                val body = ByteArray(size)
                input.readFully(body)
                return body
            } catch (error: EOFException) {
                throw error
            }
        }

        fun write(body: ByteArray) {
            val framed = Wire.frame(body)
            output.write(framed)
            output.flush()
        }
    }
}
