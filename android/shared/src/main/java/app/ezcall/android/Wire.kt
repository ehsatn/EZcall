package app.ezcall.android

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object Wire {
    val service: UUID = UUID.fromString("1c79ea10-64d7-4f93-94ee-881acb0d5e74")
    val receive: UUID = UUID.fromString("1c79ea11-64d7-4f93-94ee-881acb0d5e74")
    val transmit: UUID = UUID.fromString("1c79ea12-64d7-4f93-94ee-881acb0d5e74")
    val audioIn: UUID = UUID.fromString("1c79ea13-64d7-4f93-94ee-881acb0d5e74")
    val audioOut: UUID = UUID.fromString("1c79ea14-64d7-4f93-94ee-881acb0d5e74")
    val receiverKeys: UUID = UUID.fromString("1c79ea15-64d7-4f93-94ee-881acb0d5e74")
    val cccd: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val MAX_FRAME = 65_536

    fun validSmsBody(body: String) = body.isNotBlank() && body.toByteArray().size <= 1_024

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    fun smsLanSession(key: ByteArray, central: Boolean = false): Session {
        require(key.size == 32)
        val c2a = hmac(key, "xcall/v1/sms-lan/c2a".toByteArray())
        val a2c = hmac(key, "xcall/v1/sms-lan/a2c".toByteArray())
        return if (central) Session(a2c, c2a, byteArrayOf()) else Session(c2a, a2c, byteArrayOf())
    }

    fun derive(psk: ByteArray, shared: ByteArray, client: ByteArray, server: ByteArray, central: Boolean = false): Session {
        val salt = hmac(psk, "xcall/v1/kdf".toByteArray() + client + server)
        val prk = hmac(salt, shared)
        val c2a = hmac(prk, "xcall/v1/c2a".toByteArray() + 1.toByte())
        val a2c = hmac(prk, "xcall/v1/a2c".toByteArray() + 1.toByte())
        val next = hmac(prk, "xcall/v1/next".toByteArray() + 1.toByte())
        return if (central) Session(a2c, c2a, next) else Session(c2a, a2c, next)
    }

    fun makeHello(
        psk: ByteArray,
        incoming: ByteArray,
        localScalar: BigInteger? = null
    ): Pair<ByteArray, Session> {
        require(incoming.size == 66 && incoming[0] == 1.toByte())
        val client = incoming.copyOfRange(1, 66)
        val local = keyPair(localScalar)
        val server = publicBytes(local)
        val shared = exchange(local, client)
        val session = try {
            derive(psk, shared, client, server)
        } finally {
            shared.fill(0)
        }
        return (byteArrayOf(2) + server + proof(psk, client, server)) to session
    }

    fun receiverHello(request: ByteArray, keys: List<ByteArray>): ByteArray {
        require(keys.size in 1..2)
        return request + keys.fold(byteArrayOf()) { tags, key -> tags + receiverTag(key, request) }
    }

    fun matchesReceiverHello(secret: ByteArray, request: ByteArray): Boolean {
        require(request.size == 82 || request.size == 98)
        val tag = receiverTag(secret, request.copyOf(66))
        return (66 until request.size step 16).any { offset ->
            MessageDigest.isEqual(tag, request.copyOfRange(offset, offset + 16))
        }
    }

    private fun receiverTag(secret: ByteArray, request: ByteArray) =
        hmac(secret, "xcall/v1/receiver".toByteArray() + request).copyOf(16)

    class CentralHello(scalar: BigInteger? = null) {
        private val local = keyPair(scalar)
        private val client = publicBytes(local)
        val request: ByteArray get() = byteArrayOf(1) + client

        fun accept(psk: ByteArray, reply: ByteArray): Session {
            require(reply.size == 98 && reply[0] == 2.toByte())
            val server = reply.copyOfRange(1, 66)
            require(MessageDigest.isEqual(proof(psk, client, server), reply.copyOfRange(66, 98)))
            val shared = exchange(local, server)
            return try {
                derive(psk, shared, client, server, central = true)
            } finally {
                shared.fill(0)
            }
        }
    }

    private fun proof(psk: ByteArray, client: ByteArray, server: ByteArray) =
        hmac(psk, "xcall/v1/android".toByteArray() + client + server)

    private fun keyPair(scalar: BigInteger? = null): KeyPair {
        if (scalar == null) {
            return KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
        }
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val curve = params.curve
        val p = (curve.field as ECFieldFp).p
        val n = params.order
        require(scalar.signum() > 0 && scalar < n)
        val generator = params.generator
        var result: ECPoint? = null
        var addend = generator
        for (bit in 0 until scalar.bitLength()) {
            if (scalar.testBit(bit)) {
                result = if (result == null) addend else addEcPoints(result, addend, curve.a, p)
            }
            addend = addEcPoints(addend, addend, curve.a, p)
        }
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(result!!, params)
        ) as ECPublicKey
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(
            ECPrivateKeySpec(scalar, params)
        ) as ECPrivateKey
        return KeyPair(publicKey, privateKey)
    }

    private fun addEcPoints(first: ECPoint, second: ECPoint, a: BigInteger, p: BigInteger): ECPoint {
        if (first == ECPoint.POINT_INFINITY) return second
        if (second == ECPoint.POINT_INFINITY) return first
        val x1 = first.affineX
        val y1 = first.affineY
        val x2 = second.affineX
        val y2 = second.affineY
        if (x1 == x2) {
            if ((y1 + y2).mod(p).signum() == 0) return ECPoint.POINT_INFINITY
            val lambda = (x1.multiply(x1).multiply(BigInteger.valueOf(3)).add(a))
                .multiply(y1.multiply(BigInteger.valueOf(2)).modInverse(p)).mod(p)
            val x3 = (lambda.multiply(lambda).subtract(x1.shiftLeft(1))).mod(p)
            val y3 = (lambda.multiply(x1.subtract(x3)).subtract(y1)).mod(p)
            return ECPoint(x3, y3)
        }
        val lambda = (y2.subtract(y1)).multiply(x2.subtract(x1).modInverse(p)).mod(p)
        val x3 = (lambda.multiply(lambda).subtract(x1).subtract(x2)).mod(p)
        val y3 = (lambda.multiply(x1.subtract(x3)).subtract(y1)).mod(p)
        return ECPoint(x3, y3)
    }

    private fun publicBytes(pair: KeyPair): ByteArray {
        val key = pair.public as ECPublicKey
        return byteArrayOf(4) + coordinate(key.w.affineX) + coordinate(key.w.affineY)
    }

    private fun exchange(local: KeyPair, remoteBytes: ByteArray): ByteArray {
        val params = (local.public as ECPublicKey).params
        val remote = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(point(remoteBytes, params), params)
        )
        return KeyAgreement.getInstance("ECDH").run {
            init(local.private)
            doPhase(remote, true)
            generateSecret().also { require(it.size == 32) }
        }
    }

    private fun coordinate(value: BigInteger): ByteArray {
        val signed = value.toByteArray()
        val length = minOf(signed.size, 32)
        return ByteArray(32).also {
            signed.copyInto(it, 32 - length, signed.size - length)
        }
    }

    private fun point(bytes: ByteArray, params: ECParameterSpec): ECPoint {
        require(bytes.size == 65 && bytes[0] == 4.toByte())
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val curve = params.curve
        val p = (curve.field as ECFieldFp).p
        require(x < p && y < p)
        require(y.pow(2).mod(p) == (x.pow(3) + curve.a * x + curve.b).mod(p))
        return ECPoint(x, y)
    }

    fun frame(body: ByteArray): ByteArray {
        require(body.size in 1..MAX_FRAME)
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    fun decode(message: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(message)).toString()

    class Reader {
        private val header = ByteBuffer.allocate(4)
        private var payload: ByteBuffer? = null

        fun feed(bytes: ByteArray, deliver: (ByteArray) -> Unit) {
            var position = 0
            while (position < bytes.size) {
                val target = payload ?: header
                val count = minOf(target.remaining(), bytes.size - position)
                target.put(bytes, position, count)
                position += count
                if (target.hasRemaining()) continue
                if (payload == null) {
                    val size = header.getInt(0)
                    header.clear()
                    require(size in 1..MAX_FRAME)
                    payload = ByteBuffer.allocate(size)
                } else {
                    payload = null
                    deliver(target.array())
                }
            }
        }
    }

    // BLE indications and acknowledged writes keep each direction strictly ordered.
    // `next` replaces the pairing secret when the receiver opts in, so a copied QR stops working.
    class Session(receiveKey: ByteArray, sendKey: ByteArray, val next: ByteArray) {
        private val receive = SecretKeySpec(receiveKey, "AES")
        private val send = SecretKeySpec(sendKey, "AES")
        private var nextReceive = 0L
        private var nextSend = 0L

        fun open(body: ByteArray): ByteArray {
            require(body.size in 25..MAX_FRAME && body[0] == 3.toByte())
            require(nextReceive < Long.MAX_VALUE && ByteBuffer.wrap(body, 1, 8).long == nextReceive)
            val plaintext = cipher(Cipher.DECRYPT_MODE, receive, nextReceive, body.copyOfRange(0, 9))
                .doFinal(body, 9, body.size - 9)
            nextReceive++
            return plaintext
        }

        fun seal(plaintext: ByteArray): ByteArray {
            require(plaintext.size <= MAX_FRAME - 25 && nextSend < Long.MAX_VALUE)
            val aad = ByteBuffer.allocate(9).put(3.toByte()).putLong(nextSend).array()
            val ciphertext = cipher(Cipher.ENCRYPT_MODE, send, nextSend, aad).doFinal(plaintext)
            nextSend++
            return aad + ciphertext
        }

        private fun cipher(mode: Int, key: SecretKeySpec, counter: Long, aad: ByteArray): Cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                val nonce = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
                init(mode, key, GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }
    }

    // Live call audio travels as one sealed payload per BLE write or notification. Packets can be skipped
    // under congestion, so the receiver accepts any newer sequence number instead of the next one only.
    class AudioSeal(key: ByteArray, private val outgoing: Int, private val incoming: Int) {
        private val key = SecretKeySpec(key.copyOf(), "AES")
        private var nextSend = 0L
        private var lastReceived = -1L

        init {
            require(key.size == 32 && outgoing != incoming)
        }

        fun seal(payload: ByteArray): ByteArray {
            require(payload.size in 1..MAX_AUDIO && nextSend <= 0xFFFF_FFFFL)
            val header = ByteBuffer.allocate(5).put(AUDIO_PACKET).putInt(nextSend.toInt()).array()
            val sealed = cipher(Cipher.ENCRYPT_MODE, outgoing, nextSend, header).doFinal(payload)
            nextSend++
            return header + sealed
        }

        fun open(packet: ByteArray): ByteArray? {
            if (packet.size !in OVERHEAD + 1..MAX_AUDIO + OVERHEAD || packet[0] != AUDIO_PACKET) return null
            val sequence = sequence(packet)
            if (sequence <= lastReceived) return null
            val payload = runCatching {
                cipher(Cipher.DECRYPT_MODE, incoming, sequence, packet.copyOfRange(0, 5)).doFinal(packet, 5, packet.size - 5)
            }.getOrNull() ?: return null
            lastReceived = sequence
            return payload
        }

        private fun cipher(mode: Int, direction: Int, sequence: Long, aad: ByteArray): Cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                val nonce = ByteBuffer.allocate(12).putInt(direction).putInt(0).putInt(sequence.toInt()).array()
                init(mode, key, GCMParameterSpec(128, nonce))
                updateAAD(aad)
            }

        companion object {
            const val ANDROID_TO_IPHONE = 1
            const val IPHONE_TO_ANDROID = 2
            const val MAX_AUDIO = 1_024
            const val OVERHEAD = 21

            fun gattPayload(mtu: Int) = (mtu - 3).coerceIn(20, 512)
            private const val AUDIO_PACKET: Byte = 5

            // Callers read this only from locally sealed or successfully authenticated packets.
            fun sequence(packet: ByteArray): Long = ByteBuffer.wrap(packet, 1, 4).int.toLong() and 0xFFFF_FFFFL

            fun pair(first: ByteArray, second: ByteArray): ByteArray {
                val size = 2 + first.size + second.size
                require(first.isNotEmpty() && second.isNotEmpty() && size <= MAX_AUDIO)
                return ByteBuffer.allocate(size).putShort(first.size.toShort()).put(first).put(second).array()
            }

            fun splitPair(payload: ByteArray): Pair<ByteArray, ByteArray>? {
                if (payload.size !in 4..MAX_AUDIO) return null
                val firstSize = ByteBuffer.wrap(payload).short.toInt() and 0xffff
                val split = 2 + firstSize
                if (firstSize == 0 || split >= payload.size) return null
                return payload.copyOfRange(2, split) to payload.copyOfRange(split, payload.size)
            }
        }
    }
}
