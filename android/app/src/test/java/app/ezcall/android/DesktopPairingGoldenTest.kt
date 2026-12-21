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
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Fixed desktop-derived vectors; JVM loopback only, not device interop proof. */
class DesktopPairingGoldenTest {
    private val nonce = ByteArray(16) { 0x22 }
    private val code = "123456"
    private val msgA = hex("41b7a140cf1033d350300bdc7c78d534f45b78af78c0187b079cc57f942e48dd74")
    private val msgB = hex("42e0279d64405d97a9ccf58665d066ddc26fdfb77d629ca02d13f743f029838b1e")
    private val psk = hex("54c16c9ec82a689f3fb624b33375d0bf03d959ea98818fa4f27ffe5010e7f043")
    private val clientConfirm = hex("71818c5bbb4e5a98425f7decc3786d7e6e755df8acdff0691dce3a4809d3f3ff")
    private val serverConfirm = hex("280ec6e71e67efcba416104e8123c556e2d71d8cf0110334949ab86ac1baee52")
    private val wrongMsgA = hex("417ac76bb4af07eaf65c01ae52e12a464bfd807bfecefeb9817adf2c18a5e09162")
    private val scalarA: BigInteger = DesktopSpake2.scalarFromLittleEndian(ByteArray(32) { 0x11 })
    private val scalarB: BigInteger = DesktopSpake2.scalarFromLittleEndian(ByteArray(32) { 0x33 })
    private val qrSecret = ByteArray(32) { it.toByte() }
    private val clientPrivate = BigInteger.ONE
    private val androidPrivate = BigInteger.valueOf(2)
    private val clientHello = hex("01046b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
        "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
    private val androidHello = hex("02047cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978" +
        "07775510db8ed040293d9ac69f7430dbba7dade63ce982299e04b79d227873d1" +
        "10f2b51a786ea2b271c0bd5c74a155a7a56f3188790c211c2e2e015b0e9487d1")
    private val c2aKey = hex("ff44c3d4a9aa1d26216b787d87dd298cba91d80f2f83f5bef27c68f245636205")
    private val a2cKey = hex("a3d4ba3246ed10e73e6bcb118224df681c2fa723c347595f5d26024c429e31d9")
    private val nextKey = hex("2c94ca01f537dda2f59fc6b80ce5a10281a57eb97332c6675c48c3f627c668b8")
    private val c2aReady = hex("0300000000000000008a1245c8a8e7912ad2ccaa36dca4af117cff601fec7b37602d6e56b33b8e5a4d")
    private val a2cReady = hex("0300000000000000009d5d3baeb1ced15982fc23d3a9aea7862392c2082463e9660b4f9a8e67af5ef3")
    private val peerReady = hex("0300000000000000008a1245c8a8e7912ad2ccaa36dca4af4076d736fc1bb10423db68d3f2c284bf751cb72e19ea482fceeb1bcef4bb8161c723eb86ac")
    private val desktopReady = """{"type":"ready"}""".toByteArray()
    private val androidPing = hex("030000000000000001c3f64fc3deeb9d6fa0fda65fd66072eb0081d647783259aebedaaf33402d323c7ca4ca63034764da9a")
    private val desktopPong = hex("0300000000000000015a51acdeb3a73476cfad6dfb969eb5cf1f08d265580e50ada67a46fa5239436da1cde98977e1f10db5")
    private fun hex(value: String) = ByteArray(value.length / 2) {
        value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    @Test
    fun goldenBeaconAndInfoFrames() {
        val nonceText = DesktopLan.encodeNonce(nonce)
        val json = JSONObject().put("version", 1).put("name", "EZcall Desktop")
            .put("port", 45678).put("nonce", nonceText).toString()
        val payload = DesktopLan.parseBeaconPayload(json)
        assertNotNull(payload)
        assertEquals("EZcall Desktop", payload!!.name)
        assertEquals(45678, payload.port)
        assertArrayEquals(nonce, payload.nonce)
        assertEquals(22, nonceText.length)
    }

    @Test
    fun goldenWireHandshakeReadyAndPingMatchProtocolV1() {
        val central = Wire.CentralHello(clientPrivate)
        assertArrayEquals(clientHello, central.request)
        val (reply, desktopSession) = Wire.makeHello(qrSecret, central.request, androidPrivate)
        assertArrayEquals(androidHello, reply)
        val androidSession = central.accept(qrSecret, reply)
        assertArrayEquals(c2aReady, androidSession.seal(desktopReady))
        assertTrue(desktopReady.contentEquals(desktopSession.open(c2aReady)))
        assertArrayEquals(a2cReady, desktopSession.seal(desktopReady))
        assertTrue(desktopReady.contentEquals(androidSession.open(a2cReady)))
        val ping = "{\"type\":\"ping\",\"id\":\"p1\"}".toByteArray()
        assertArrayEquals(androidPing, androidSession.seal(ping))
        assertEquals(String(ping), String(desktopSession.open(androidPing)))
        val pong = "{\"type\":\"pong\",\"id\":\"p1\"}".toByteArray()
        assertArrayEquals(desktopPong, desktopSession.seal(pong))
        assertEquals(String(pong), String(androidSession.open(desktopPong)))
        val central2 = Wire.CentralHello(clientPrivate)
        val (reply2, _) = Wire.makeHello(qrSecret, central2.request, androidPrivate)
        val session2 = central2.accept(qrSecret, reply2)
        val readyPeer = "{\"type\":\"ready\",\"peer\":\"Pixel Test\"}".toByteArray()
        assertArrayEquals(peerReady, session2.seal(readyPeer))
    }

    @Test
    fun goldenSpakeFramesAndConfirmations() {
        val result = DesktopSpake2.deriveClientPskAndConfirmations(
            code.toByteArray(), nonce, msgB, scalarA
        )
        assertArrayEquals(msgA, result.clientMessage)
        assertArrayEquals(psk, result.psk)
        assertArrayEquals(clientConfirm, result.clientConfirm)
        assertArrayEquals(serverConfirm, result.expectedDesktopConfirm)
        val start = byteArrayOf(DESKTOP_TAG_PAKE_START) + msgA + "Pixel Test".toByteArray()
        assertEquals(0x20.toByte(), start[0])
        assertEquals(1 + 33 + 10, start.size)
        val finish = byteArrayOf(DESKTOP_TAG_PAKE_FINISH, 33) + msgA + clientConfirm
        assertEquals(67, finish.size)
        val accept = byteArrayOf(DESKTOP_TAG_PAKE_ACCEPT) + serverConfirm
        assertEquals(33, accept.size)
        val wrong = DesktopSpake2.start("000000".toByteArray(), nonce, scalarA)
        assertArrayEquals(wrongMsgA, wrong.clientMessage)
        result.wipe()
    }

    @Test(timeout = 10_000)
    fun wrongServerConfirmIsRejectedAndConsumesAttempt() {
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
            val start = peer.read()
            assertArrayEquals(msgA, start.copyOfRange(1, 34))
            peer.write(byteArrayOf(DESKTOP_TAG_PAKE_REPLY) + msgB)
            peer.read()
            val bad = serverConfirm.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            peer.write(byteArrayOf(DESKTOP_TAG_PAKE_ACCEPT) + bad)
        }, { endpoint, _ ->
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.WRONG_CODE, error.error)
            assertEquals(4, limiter.remaining(endpoint.key))
        })
    }

    @Test(timeout = 10_000)
    fun goldenErrorFramesMapToDesktopErrors() {
        val cases = listOf(
            "expired" to DesktopPairingError.EXPIRED,
            "not-waiting" to DesktopPairingError.NOT_WAITING,
            "busy" to DesktopPairingError.BUSY,
            "locked" to DesktopPairingError.LOCKED,
            "malformed" to DesktopPairingError.MALFORMED,
            "unsupported" to DesktopPairingError.UNSUPPORTED,
            "ready-rejected" to DesktopPairingError.REJECTED,
            "unknown-reason" to DesktopPairingError.REJECTED
        )
        for ((reason, expected) in cases) {
            withPeer({ peer ->
                assertArrayEquals(byteArrayOf(DESKTOP_TAG_INFO_REQUEST), peer.read())
                peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + reason.toByteArray())
            }, { endpoint, _ ->
                val limiter = DesktopAttemptLimiter()
                val error = assertThrows(DesktopPairingException::class.java) {
                    DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                        endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                    )
                }
                assertEquals(reason, expected, error.error)
                assertEquals(5, limiter.remaining(endpoint.key))
            })
        }
    }

    @Test(timeout = 10_000)
    fun malformedOversizedAndLockedBusyResponsesAreHandled() {
        // Oversized 0x7f reason (>128 bytes) maps to REJECTED.
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + ByteArray(129) { 'a'.code.toByte() })
        }, { endpoint, _ ->
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test"
                )
            }
            assertEquals(DesktopPairingError.REJECTED, error.error)
        })
        // Malformed 0x21 reply length.
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_PAKE_REPLY, 1, 2, 3))
        }, { endpoint, _ ->
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.MALFORMED, error.error)
            assertEquals(5, limiter.remaining(endpoint.key))
        })
    }

    @Test(timeout = 10_000)
    fun lockedBusyAndMalformedAcceptFrames() {
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + "locked".toByteArray())
        }, { endpoint, _ ->
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.LOCKED, error.error)
            assertTrue(limiter.locked(endpoint.key))
            assertEquals(0, limiter.remaining(endpoint.key))
        })
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_ERROR) + "busy".toByteArray())
        }, { endpoint, _ ->
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.BUSY, error.error)
            assertEquals(5, limiter.remaining(endpoint.key))
        })
        withPeer({ peer ->
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_INFO_REPLY) + nonce)
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_PAKE_REPLY) + msgB)
            peer.read()
            peer.write(byteArrayOf(DESKTOP_TAG_PAKE_ACCEPT, 1, 2))
        }, { endpoint, _ ->
            val limiter = DesktopAttemptLimiter()
            val error = assertThrows(DesktopPairingException::class.java) {
                DesktopPairingClient(allowLoopback = true, scalarOverride = scalarA).pairWithCode(
                    endpoint, code, null, "Test Desktop", "Pixel Test", limiter
                )
            }
            assertEquals(DesktopPairingError.MALFORMED, error.error)
            assertEquals(4, limiter.remaining(endpoint.key))
        })
    }

    @Test
    fun invalidAndSmallOrderSpakePointsAreRejected() {
        val identity = ByteArray(32).also { it[0] = 1 }
        val orderTwo = hex("ec" + "ff".repeat(30) + "7f")
        val allZero = ByteArray(32)
        val nonCanonical = ByteArray(32) { 0xff.toByte() }
        for (point in listOf(identity, orderTwo, allZero, nonCanonical)) {
            val client = DesktopSpake2.start(code.toByteArray(), nonce, scalarA)
            assertThrows(DesktopPairingException::class.java) {
                client.finish(byteArrayOf(0x42) + point)
            }
        }
        val valid = DesktopSpake2.start(code.toByteArray(), nonce, scalarA)
        assertArrayEquals(
            psk,
            DesktopSpake2.derivePairPsk(valid.finish(msgB), nonce)
        )
    }

    private fun withPeer(script: (TestPeer) -> Unit, body: (DesktopEndpoint, AtomicReference<Throwable?>) -> Unit) {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val error = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    script(TestPeer(socket))
                }
            } catch (e: Throwable) {
                error.set(e)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            body(endpoint, error)
            thread.join(3_000)
            assertNull(error.get())
        } finally {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    private class TestPeer(socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output = DataOutputStream(socket.getOutputStream())
        fun read(): ByteArray {
            val size = input.readInt()
            if (size !in 1..Wire.MAX_FRAME) throw IllegalStateException("bad frame $size")
            return ByteArray(size).also { input.readFully(it) }
        }
        fun write(body: ByteArray) {
            output.write(Wire.frame(body))
            output.flush()
        }
    }
}
