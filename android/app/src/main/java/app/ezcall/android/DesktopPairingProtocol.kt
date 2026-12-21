package app.ezcall.android

import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val DESKTOP_DISCOVERY_PORT = 8765
internal const val DESKTOP_MAX_BEACON_BYTES = 1_024
internal const val DESKTOP_MAX_BEACON_NAME_BYTES = 64
internal const val DESKTOP_MAX_PEER_ID_BYTES = 128
internal const val DESKTOP_MAX_HANDSHAKE_BODY = 256
internal const val DESKTOP_MAX_CONTROL_JSON = 4_096
internal const val DESKTOP_MAX_SESSION_BODY = DESKTOP_MAX_CONTROL_JSON + 25
internal const val DESKTOP_PAKE_MESSAGE_LEN = 33
internal const val DESKTOP_NONCE_LEN = 16
internal const val DESKTOP_SECRET_LEN = 32
internal const val DESKTOP_MAX_CODE_ATTEMPTS = 5

internal const val DESKTOP_TAG_INFO_REQUEST: Byte = 0x10
internal const val DESKTOP_TAG_INFO_REPLY: Byte = 0x11
internal const val DESKTOP_TAG_PAKE_START: Byte = 0x20
internal const val DESKTOP_TAG_PAKE_REPLY: Byte = 0x21
internal const val DESKTOP_TAG_PAKE_FINISH: Byte = 0x22
internal const val DESKTOP_TAG_PAKE_ACCEPT: Byte = 0x23
internal const val DESKTOP_TAG_ERROR: Byte = 0x7f

internal enum class DesktopPairingError {
    CANCELLED,
    INVALID_ENDPOINT,
    INVALID_QR,
    INVALID_CODE,
    INVALID_NONCE,
    INVALID_PEER,
    CONNECT_FAILED,
    TIMEOUT,
    IO_ERROR,
    WRONG_SECRET,
    WRONG_CODE,
    LOCKED,
    EXPIRED,
    NOT_WAITING,
    BUSY,
    REJECTED,
    MALFORMED,
    UNSUPPORTED,
    PROOF_MISMATCH,
    TOO_MANY_ATTEMPTS,
    PING_FAILED
}

internal class DesktopPairingException(
    val error: DesktopPairingError,
    val detail: String? = null,
    cause: Throwable? = null
) : Exception(error.name, cause)

internal enum class DesktopPairingStage {
    CONNECTING,
    REQUESTING_NONCE,
    VERIFYING_CODE,
    SECURING_LINK,
    EXCHANGING_READY
}

internal class DesktopEndpoint(val host: Inet4Address, val port: Int) {
    init {
        require(port in 1..65535) { "port out of range" }
    }

    val key: String get() = "${host.hostAddress}:$port"

    override fun equals(other: Any?): Boolean =
        other is DesktopEndpoint && host.address.contentEquals(other.host.address) && port == other.port

    override fun hashCode(): Int = 31 * host.address.contentHashCode() + port

    override fun toString(): String = key
}

internal class DesktopBeaconPayload(val name: String, val port: Int, val nonce: ByteArray) {
    init {
        require(port in 1..65535 && nonce.size == DESKTOP_NONCE_LEN)
    }
}

internal class DesktopBeacon(val name: String, val endpoint: DesktopEndpoint, val nonce: ByteArray) {
    init {
        require(nonce.size == DESKTOP_NONCE_LEN)
    }

    override fun toString(): String = "DesktopBeacon(name=$name, endpoint=$endpoint)"
}

internal data class DesktopPairedRecord(
    val name: String,
    val endpoint: DesktopEndpoint,
    val pairedAt: Long,
    val peer: String = ""
)

internal object DesktopLan {
    private val nonceAlphabet = Regex("[A-Za-z0-9_-]{22}")

    /**
     * Private (RFC 1918) or link-local (169.254/16) IPv4, matching the desktop
     * listener's `isSiteLocalAddress || isLinkLocalAddress` rule. Loopback is
     * accepted only when explicitly enabled for loopback tests.
     */
    fun isLanIpv4(address: InetAddress?, allowLoopback: Boolean = false): Boolean {
        if (address !is Inet4Address) return false
        if (allowLoopback && address.isLoopbackAddress) return true
        return address.isSiteLocalAddress || address.isLinkLocalAddress
    }

    fun parseIpv4(host: String, allowLoopback: Boolean = false): Inet4Address? {
        if (host.length !in 7..15) return null
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = ByteArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            if (!part.all { it in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[index] = value.toByte()
        }
        val address = runCatching { InetAddress.getByAddress(octets) as? Inet4Address }.getOrNull() ?: return null
        return address.takeIf { isLanIpv4(it, allowLoopback) }
    }

    /** Strict `IP:port` parser for a private or link-local IPv4 endpoint. */
    fun parseEndpoint(text: String, allowLoopback: Boolean = false): DesktopEndpoint? {
        val value = text.trim()
        if (value.isEmpty() || value.length > 21) return null
        val colon = value.indexOf(':')
        if (colon <= 0 || value.indexOf(':', colon + 1) >= 0) return null
        val host = parseIpv4(value.substring(0, colon), allowLoopback) ?: return null
        val portText = value.substring(colon + 1)
        if (portText.isEmpty() || portText.length > 5 || !portText.all { it in '0'..'9' }) return null
        if (portText.length > 1 && portText[0] == '0') return null
        val port = portText.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return DesktopEndpoint(host, port)
    }

    fun encodeNonce(nonce: ByteArray): String {
        require(nonce.size == DESKTOP_NONCE_LEN)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce)
    }

    fun decodeNonce(value: String): ByteArray? {
        if (!nonceAlphabet.matches(value)) return null
        val decoded = runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull() ?: return null
        if (decoded.size != DESKTOP_NONCE_LEN) return null
        if (encodeNonce(decoded) != value) return null
        return decoded
    }

    private fun exactInt(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    }

    fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    fun parseJsonObjectStrict(text: String): JSONObject? {
        return try {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            if (value !is JSONObject) return null
            if (tokener.nextClean() != '\u0000') return null
            value
        } catch (_: Exception) {
            null
        }
    }

    fun parseBeaconPayload(json: String): DesktopBeaconPayload? {
        if (json.isEmpty() || json.toByteArray(Charsets.UTF_8).size > DESKTOP_MAX_BEACON_BYTES) return null
        val objectValue = parseJsonObjectStrict(json) ?: return null
        val version = exactInt(objectValue.opt("version")) ?: return null
        if (version != 1) return null
        val name = objectValue.opt("name") as? String ?: return null
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        if (nameBytes.isEmpty() || nameBytes.size > DESKTOP_MAX_BEACON_NAME_BYTES) return null
        val port = exactInt(objectValue.opt("port")) ?: return null
        if (port !in 1..65535) return null
        val nonceText = objectValue.opt("nonce") as? String ?: return null
        val nonce = decodeNonce(nonceText) ?: return null
        return DesktopBeaconPayload(name, port, nonce)
    }

    fun parseBeacon(raw: ByteArray, source: InetAddress?, allowLoopback: Boolean = false): DesktopBeacon? {
        if (raw.isEmpty() || raw.size > DESKTOP_MAX_BEACON_BYTES) return null
        if (source !is Inet4Address || !isLanIpv4(source, allowLoopback)) return null
        val json = decodeUtf8Strict(raw) ?: return null
        val payload = parseBeaconPayload(json) ?: return null
        val name = sanitizePeerName(payload.name, "EZcall Desktop")
        return DesktopBeacon(name, DesktopEndpoint(source, payload.port), payload.nonce)
    }

    fun encodeQr(secret: ByteArray): String {
        require(secret.size == DESKTOP_SECRET_LEN)
        return "xcall:v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
    }

    fun parseQr(value: String): ByteArray? = PairKey.parseQr(value)

    /** Normalize Persian/Arabic-Indic digits to ASCII before strict 6-digit parsing. */
    fun parseCode(value: String): ByteArray? {
        val text = value.trim()
        if (text.length != 6) return null
        val out = ByteArray(6)
        for ((index, char) in text.withIndex()) {
            val ascii = when (char) {
                in '\u06F0'..'\u06F9' -> '0' + (char - '\u06F0')
                in '\u0660'..'\u0669' -> '0' + (char - '\u0660')
                in '0'..'9' -> char
                else -> return null
            }
            out[index] = ascii.code.toByte()
        }
        return out
    }

    fun encodeCode(code: ByteArray): String {
        require(code.size == 6 && code.all { it in '0'.code.toByte()..'9'.code.toByte() })
        return String(code, Charsets.US_ASCII)
    }

    internal fun isUnsafeDisplayCodePoint(cp: Int): Boolean {
        if (cp in 0xD800..0xDFFF) return true
        val type = Character.getType(cp)
        return type == Character.CONTROL.toInt() ||
            type == Character.FORMAT.toInt() ||
            type == Character.SURROGATE.toInt() ||
            type == Character.LINE_SEPARATOR.toInt() ||
            type == Character.PARAGRAPH_SEPARATOR.toInt()
    }

    fun validatePeerId(value: String): Boolean {
        if (value.isEmpty()) return false
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > DESKTOP_MAX_PEER_ID_BYTES) return false
        var index = 0
        while (index < value.length) {
            val cp = value.codePointAt(index)
            if (isUnsafeDisplayCodePoint(cp)) return false
            index += Character.charCount(cp)
        }
        return true
    }

    /** Build a desktop-compatible 1..128 UTF-8 byte peer id from a phone model name. */
    fun sanitizePeerName(raw: String?, fallback: String = "Android Sender"): String {
        fun clean(input: String?): String {
            if (input == null) return ""
            val out = StringBuilder()
            var bytes = 0
            var index = 0
            while (index < input.length) {
                val cp = input.codePointAt(index)
                val width = Character.charCount(cp)
                index += width
                val reject = isUnsafeDisplayCodePoint(cp)
                val text = if (reject) " " else String(Character.toChars(cp))
                val size = text.toByteArray(Charsets.UTF_8).size
                if (bytes + size > DESKTOP_MAX_PEER_ID_BYTES) break
                out.append(text)
                bytes += size
            }
            return out.toString().trim()
        }
        return clean(raw).ifEmpty { clean(fallback).ifEmpty { "Android Sender" } }
    }
}

/**
 * Client-side UX throttle, keyed by desktop endpoint (host:port). Rotating the
 * discovery/PAKE nonce does not reset a budget. This is not the security
 * boundary: the desktop pairing window enforces the real five-attempt lockout.
 * The coordinator resets one endpoint after a successful pairing and clears all
 * budgets when forgetting the desktop; a new desktop code/window does not
 * automatically reset the local budget.
 */
internal class DesktopAttemptLimiter(
    private val maxAttempts: Int = DESKTOP_MAX_CODE_ATTEMPTS,
    private val maxTrackedEndpoints: Int = 128
) {
    init {
        require(maxTrackedEndpoints >= 1)
    }

    private val failuresByEndpoint = object : LinkedHashMap<String, Int>(16, 0.75f, true) {}

    private var lastEndpoint: String? = null

    val max: Int get() = maxAttempts

    private fun track(endpointKey: String) {
        if (failuresByEndpoint.containsKey(endpointKey)) {
            // Access-order touch keeps recently used endpoints in the bounded map.
            failuresByEndpoint[endpointKey]
            return
        }
        if (failuresByEndpoint.size >= maxTrackedEndpoints) {
            // Prefer evicting an untouched/new endpoint over one with consumed budget.
            val zeroKey = failuresByEndpoint.entries.firstOrNull { it.value == 0 }?.key
            val evict = zeroKey ?: failuresByEndpoint.entries.firstOrNull()?.key
            if (evict != null) failuresByEndpoint.remove(evict)
        }
        failuresByEndpoint[endpointKey] = 0
    }

    @Synchronized
    fun begin(endpointKey: String) {
        lastEndpoint = endpointKey
        track(endpointKey)
    }

    @Synchronized
    fun remaining(endpointKey: String? = null): Int {
        val key = endpointKey ?: lastEndpoint ?: return maxAttempts
        return (maxAttempts - (failuresByEndpoint[key] ?: 0)).coerceAtLeast(0)
    }

    @Synchronized
    fun locked(endpointKey: String? = null): Boolean {
        val key = endpointKey ?: lastEndpoint ?: return false
        return (failuresByEndpoint[key] ?: 0) >= maxAttempts
    }

    @Synchronized
    fun recordFailure(endpointKey: String? = null): Int {
        val key = endpointKey ?: lastEndpoint ?: return maxAttempts
        track(key)
        val next = ((failuresByEndpoint[key] ?: 0) + 1).coerceAtMost(maxAttempts)
        failuresByEndpoint[key] = next
        return (maxAttempts - next).coerceAtLeast(0)
    }

    @Synchronized
    fun markLocked(endpointKey: String? = null) {
        val key = endpointKey ?: lastEndpoint ?: return
        track(key)
        failuresByEndpoint[key] = maxAttempts
    }

    /** Explicit local reset for one desktop after a successful pairing or clear. */
    @Synchronized
    fun reset(endpointKey: String) {
        failuresByEndpoint.remove(endpointKey)
        if (lastEndpoint == endpointKey) lastEndpoint = null
    }

    /** Explicit local forget/reset of all desktop budgets. */
    @Synchronized
    fun clear() {
        failuresByEndpoint.clear()
        lastEndpoint = null
    }
}

/**
 * Pure Kotlin SPAKE2 client matching the desktop's `spake2` 0.4 Ed25519
 * group (A side), including its role-prefixed 33-byte message format and
 * transcript. Prototype-only: BigInteger arithmetic is not constant-time.
 */
internal object DesktopSpake2 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1: BigInteger = BigInteger.ONE.shiftLeft(1)
        .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val ZERO: BigInteger = BigInteger.ZERO
    private val ONE: BigInteger = BigInteger.ONE
    private val TWO: BigInteger = BigInteger.valueOf(2)

    private val identity = Point(ZERO, ONE, ONE, ZERO)
    private val basePoint = requireNotNull(decompress(hex("5866666666666666666666666666666666666666666666666666666666666666")))
    private val mPoint = requireNotNull(decompress(hex("15cfd18e385952982b6a8f8c7854963b58e34388c8e6dae891db756481a02312")))
    private val nPoint = requireNotNull(decompress(hex("f04f2e7eb734b2a8f8b472eaf9c3c632576ac64aea650b496a8a20ff00e583c3")))

    private val idA: ByteArray = "xcall/v1/desktop/android".toByteArray(Charsets.UTF_8)
    private const val ID_B_PREFIX = "xcall/v1/desktop/"
    private const val LABEL_PAIR = "xcall/v1/desktop-pair"
    private const val LABEL_CONFIRM = "xcall/v1/desktop-confirm"
    private val roleAndroid = "android".toByteArray(Charsets.UTF_8)
    private val roleDesktop = "desktop".toByteArray(Charsets.UTF_8)
    private val IDENTITY_MESSAGE = ByteArray(32).also { it[0] = 1 }
    private val random = SecureRandom()

    private data class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

    private fun toLittleEndian(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(length)
        for (index in 0 until length) {
            val source = raw.size - 1 - index
            out[index] = if (source >= 0) raw[source] else 0
        }
        return out
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val reversed = ByteArray(bytes.size) { index -> bytes[bytes.size - 1 - index] }
        return BigInteger(1, reversed)
    }

    private fun inv(value: BigInteger): BigInteger = value.mod(P).modInverse(P)

    private fun add(a: Point, b: Point): Point {
        val v1 = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(P)
        val v2 = a.y.add(a.x).multiply(b.y.add(b.x)).mod(P)
        val v3 = TWO.multiply(D).multiply(a.t).multiply(b.t).mod(P)
        val v4 = TWO.multiply(a.z).multiply(b.z).mod(P)
        val e = v2.subtract(v1).mod(P)
        val f = v4.subtract(v3).mod(P)
        val g = v4.add(v3).mod(P)
        val h = v2.add(v1).mod(P)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun doublePoint(a: Point): Point {
        val a2 = a.x.multiply(a.x).mod(P)
        val b2 = a.y.multiply(a.y).mod(P)
        val c = TWO.multiply(a.z).multiply(a.z).mod(P)
        val d = a2.negate().mod(P)
        val e = a.x.add(a.y).pow(2).subtract(a2).subtract(b2).mod(P)
        val g = d.add(b2).mod(P)
        val f = g.subtract(c).mod(P)
        val h = d.subtract(b2).mod(P)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun scalarMultRaw(point: Point, scalar: BigInteger): Point {
        var result = identity
        var addend = point
        val bits = scalar.abs()
        for (index in 0..bits.bitLength()) {
            if (bits.testBit(index)) result = add(result, addend)
            addend = doublePoint(addend)
        }
        return result
    }

    private fun scalarMult(point: Point, scalar: BigInteger): Point =
        scalarMultRaw(point, scalar.mod(L))

    private fun isIdentity(point: Point): Boolean = compress(point).contentEquals(IDENTITY_MESSAGE)

    /** Reject the identity, low-order torsion and mixed-order points. */
    private fun isAcceptablePeerPoint(point: Point): Boolean {
        if (isIdentity(point)) return false
        if (isIdentity(scalarMultRaw(point, BigInteger.valueOf(8)))) return false
        return isIdentity(scalarMultRaw(point, L))
    }

    private fun compress(point: Point): ByteArray {
        val zInv = inv(point.z)
        val x = point.x.multiply(zInv).mod(P)
        val y = point.y.multiply(zInv).mod(P)
        val out = toLittleEndian(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decompress(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val copy = bytes.copyOf()
        val xSign = (copy[31].toInt() and 0x80) != 0
        copy[31] = (copy[31].toInt() and 0x7f).toByte()
        val y = fromLittleEndian(copy)
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(ONE).mod(P)
        val v = D.multiply(y2).add(ONE).mod(P)
        val x2 = u.multiply(inv(v)).mod(P)
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).mod(P) != x2) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).mod(P) != x2) return null
        if (x.testBit(0) != xSign) x = P.subtract(x).mod(P)
        if (x.signum() == 0 && xSign) return null
        return Point(x, y, ONE, x.multiply(y).mod(P))
    }

    fun scalarFromLittleEndian(bytes: ByteArray): BigInteger = fromLittleEndian(bytes).mod(L)

    private fun randomScalar(): BigInteger {
        val bytes = ByteArray(64)
        random.nextBytes(bytes)
        val value = BigInteger(1, bytes).mod(L)
        return if (value.signum() == 0) ONE else value
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val safeKey = if (key.isEmpty()) ByteArray(32) else key
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(safeKey, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32))
        val prk = hmacSha256(salt, ikm)
        var previous = ByteArray(0)
        val out = ByteArray(length)
        var offset = 0
        var counter = 1
        try {
            while (offset < length) {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(previous)
                mac.update(info)
                mac.update(counter.toByte())
                previous = mac.doFinal()
                val take = minOf(previous.size, length - offset)
                System.arraycopy(previous, 0, out, offset, take)
                offset += take
                counter++
            }
        } finally {
            prk.fill(0)
            if (previous.isNotEmpty()) previous.fill(0)
        }
        return out
    }

    private fun hashToScalar(password: ByteArray): BigInteger {
        val okm = hkdfSha256(ByteArray(0), password, "SPAKE2 pw".toByteArray(Charsets.UTF_8), 48)
        val scalar = try {
            BigInteger(1, okm).mod(L)
        } finally {
            okm.fill(0)
        }
        return scalar
    }

    private fun identityB(nonce: ByteArray): ByteArray =
        (ID_B_PREFIX + DesktopLan.encodeNonce(nonce)).toByteArray(Charsets.UTF_8)

    fun derivePairPsk(spakeKey: ByteArray, nonce: ByteArray): ByteArray {
        require(spakeKey.isNotEmpty() && nonce.size == DESKTOP_NONCE_LEN)
        return hkdfSha256(nonce, spakeKey, LABEL_PAIR.toByteArray(Charsets.UTF_8), 32)
    }

    fun confirmationMac(psk: ByteArray, nonce: ByteArray, role: String): ByteArray {
        val roleBytes = when (role) {
            "android" -> roleAndroid
            "desktop" -> roleDesktop
            else -> error("unknown desktop PAKE role")
        }
        val data = ByteArray(LABEL_CONFIRM.length + roleBytes.size + nonce.size)
        var offset = 0
        for (part in listOf(LABEL_CONFIRM.toByteArray(Charsets.UTF_8), roleBytes, nonce)) {
            System.arraycopy(part, 0, data, offset, part.size)
            offset += part.size
        }
        return hmacSha256(psk, data)
    }

    class Client internal constructor(
        private val password: ByteArray,
        private val idB: ByteArray,
        private val clientX: BigInteger,
        private val passwordScalar: BigInteger,
        val clientMessage: ByteArray
    ) {
        /**
         * Finish SPAKE2 against a 33-byte desktop message (`0x42 || Y`) and
         * return the 32-byte SPAKE2 key (before HKDF expansion to the PSK).
         */
        fun finish(serverMessage: ByteArray): ByteArray {
            if (serverMessage.size != 33 || serverMessage[0] != 0x42.toByte()) {
                throw DesktopPairingException(DesktopPairingError.MALFORMED)
            }
            val y = decompress(serverMessage.copyOfRange(1, 33))
                ?: throw DesktopPairingException(DesktopPairingError.MALFORMED)
            if (!isAcceptablePeerPoint(y)) {
                throw DesktopPairingException(DesktopPairingError.MALFORMED)
            }
            val unblinding = scaled(nPoint, passwordScalar.negate().mod(L))
            val keyPoint = scalarMult(add(y, unblinding), clientX)
            val keyBytes = compress(keyPoint)
            val transcript = ByteArray(192)
            val pwHash = sha256(password)
            val idAHash = sha256(idA)
            val idBHash = sha256(idB)
            System.arraycopy(pwHash, 0, transcript, 0, 32)
            System.arraycopy(idAHash, 0, transcript, 32, 32)
            System.arraycopy(idBHash, 0, transcript, 64, 32)
            System.arraycopy(clientMessage, 1, transcript, 96, 32)
            System.arraycopy(serverMessage, 1, transcript, 128, 32)
            System.arraycopy(keyBytes, 0, transcript, 160, 32)
            val key = sha256(transcript)
            pwHash.fill(0)
            idAHash.fill(0)
            idBHash.fill(0)
            transcript.fill(0)
            return key
        }
    }

    private fun scaled(point: Point, scalar: BigInteger): Point = scalarMult(point, scalar)

    fun start(
        code: ByteArray,
        nonce: ByteArray,
        scalarOverride: BigInteger? = null
    ): Client {
        if (code.size != 6 || !code.all { it in '0'.code.toByte()..'9'.code.toByte() }) {
            throw DesktopPairingException(DesktopPairingError.INVALID_CODE)
        }
        if (nonce.size != DESKTOP_NONCE_LEN) {
            throw DesktopPairingException(DesktopPairingError.INVALID_NONCE)
        }
        val x = scalarOverride?.mod(L)?.takeIf { it.signum() != 0 } ?: randomScalar()
        val pwScalar = hashToScalar(code)
        val point = add(scaled(basePoint, x), scaled(mPoint, pwScalar))
        val compressed = compress(point)
        val message = ByteArray(33)
        message[0] = 0x41
        System.arraycopy(compressed, 0, message, 1, 32)
        return Client(code.copyOf(), identityB(nonce), x, pwScalar, message)
    }

    fun deriveClientPskAndConfirmations(
        code: ByteArray,
        nonce: ByteArray,
        serverMessage: ByteArray,
        scalarOverride: BigInteger? = null
    ): ClientResult {
        val client = start(code, nonce, scalarOverride)
        val spoon = client.finish(serverMessage)
        val psk = try {
            derivePairPsk(spoon, nonce)
        } finally {
            spoon.fill(0)
        }
        val confirm = confirmationMac(psk, nonce, "android")
        val expected = confirmationMac(psk, nonce, "desktop")
        return ClientResult(client.clientMessage, psk, confirm, expected)
    }

    class ClientResult(
        val clientMessage: ByteArray,
        val psk: ByteArray,
        val clientConfirm: ByteArray,
        val expectedDesktopConfirm: ByteArray
    ) {
        fun wipe() {
            psk.fill(0)
            clientConfirm.fill(0)
            expectedDesktopConfirm.fill(0)
        }
    }
}

internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
    a.size == b.size && MessageDigest.isEqual(a, b)
