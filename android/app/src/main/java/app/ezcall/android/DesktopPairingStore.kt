package app.ezcall.android

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class DesktopPairingClearResult {
    CLEARED,
    RECORD_REMOVAL_FAILED,
    KEY_CLEANUP_FAILED
}

internal interface DesktopPairingRecordStore {
    fun load(): DesktopPairedRecord?
    fun save(record: DesktopPairedRecord, psk: ByteArray)
    /** Distinguishes failed record removal from failed encryption-key cleanup. */
    fun clear(): DesktopPairingClearResult
}

internal interface DesktopPairingKeyValueStore {
    fun get(key: String): String?
    /** Returns true only when the write was committed. */
    fun put(key: String, value: String): Boolean
    /** Returns true only when the removal was committed. */
    fun remove(key: String): Boolean
}

internal interface DesktopPairingCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): String
    fun decrypt(encoded: String, aad: ByteArray): ByteArray
    /** Deletes the encryption alias. The next encrypt/decrypt creates a fresh key. */
    fun resetKey()
    /** True only when the failure proves the existing alias is permanently unusable. */
    fun isKeyInvalidated(error: Throwable): Boolean = false
}

/**
 * Pure storage logic (no Android APIs) so recovery and AAD binding can be tested
 * on the JVM with a fake key-value store and cipher.
 */
internal class DesktopPairingVault(
    private val keyValue: DesktopPairingKeyValueStore,
    private val cipher: DesktopPairingCipher
) {
    fun load(): DesktopPairedRecord? {
        val raw = keyValue.get(KEY_RECORD) ?: return null
        val parsed = parseMetadata(raw) ?: run {
            removeRecordConfirmed()
            return null
        }
        val secret = decryptOnce(parsed.ciphertext, parsed.aad) ?: run {
            removeRecordConfirmed()
            return null
        }
        val valid = secret.size == DESKTOP_SECRET_LEN
        secret.fill(0)
        if (!valid) {
            removeRecordConfirmed()
            return null
        }
        return parsed.record
    }

    fun save(record: DesktopPairedRecord, psk: ByteArray) {
        require(psk.size == DESKTOP_SECRET_LEN)
        val name = DesktopLan.sanitizePeerName(record.name, "EZcall Desktop")
        val endpoint = record.endpoint.key
        val peer = normalizePeer(record.peer)
        val aad = associatedData(VERSION, name, endpoint, peer, record.pairedAt)
        val encrypted = encryptOnce(psk, aad)
        val document = JSONObject()
            .put("version", VERSION)
            .put("name", name)
            .put("endpoint", endpoint)
            .put("peer", peer)
            .put("pairedAt", record.pairedAt)
            .put("key", encrypted)
            .toString()
        check(keyValue.put(KEY_RECORD, document)) { "Could not save desktop pairing" }
    }

    fun clear(): DesktopPairingClearResult {
        val recordRemoved = runCatching { keyValue.remove(KEY_RECORD) }.getOrDefault(false)
        if (!recordRemoved) return DesktopPairingClearResult.RECORD_REMOVAL_FAILED
        val keyRemoved = runCatching { cipher.resetKey() }.isSuccess
        return if (keyRemoved) DesktopPairingClearResult.CLEARED
        else DesktopPairingClearResult.KEY_CLEANUP_FAILED
    }

    private fun encryptOnce(plaintext: ByteArray, aad: ByteArray): String {
        return try {
            cipher.encrypt(plaintext, aad)
        } catch (first: Throwable) {
            if (!cipher.isKeyInvalidated(first)) throw first
            val reset = runCatching { cipher.resetKey() }
            if (reset.isFailure) {
                reset.exceptionOrNull()?.let { first.addSuppressed(it) }
                throw first
            }
            try {
                cipher.encrypt(plaintext, aad)
            } catch (second: Throwable) {
                second.addSuppressed(first)
                throw second
            }
        }
    }

    private fun decryptOnce(encoded: String, aad: ByteArray): ByteArray? {
        val first = runCatching { cipher.decrypt(encoded, aad) }
        if (first.isSuccess) return first.getOrThrow()
        // Key invalidation or a broken alias: delete/recreate the alias and retry once.
        // An old ciphertext under a replaced key still fails authentication and is
        // then removed; the fresh alias is ready for the next save.
        val reset = runCatching { cipher.resetKey() }
        if (reset.isFailure) return null
        val second = runCatching { cipher.decrypt(encoded, aad) }
        return second.getOrNull()
    }

    private fun removeRecordConfirmed(): Boolean = runCatching { keyValue.remove(KEY_RECORD) }.getOrDefault(false)

    private class Parsed(
        val record: DesktopPairedRecord,
        val ciphertext: String,
        val aad: ByteArray
    )

    private fun parseMetadata(raw: String): Parsed? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (obj.optInt("version") != VERSION) return null
        val name = DesktopLan.sanitizePeerName(obj.optString("name"), "EZcall Desktop")
        val endpoint = DesktopLan.parseEndpoint(obj.optString("endpoint")) ?: return null
        val peer = normalizePeer(obj.optString("peer"))
        val pairedAt = obj.optLong("pairedAt", 0L).takeIf { it > 0 } ?: return null
        val ciphertext = obj.optString("key").takeIf { it.isNotEmpty() } ?: return null
        val aad = associatedData(VERSION, name, endpoint.key, peer, pairedAt)
        return Parsed(DesktopPairedRecord(name, endpoint, pairedAt, peer), ciphertext, aad)
    }

    private fun normalizePeer(raw: String): String =
        if (raw.isEmpty()) "" else DesktopLan.sanitizePeerName(raw, "Android Sender")

    companion object {
        const val VERSION = 1
        const val KEY_RECORD = "record"
        private const val AAD_PREFIX = "xcall-desktop-pair"

        fun associatedData(version: Int, name: String, endpoint: String, peer: String, pairedAt: Long): ByteArray {
            val text = buildString {
                append(AAD_PREFIX).append('\n')
                append("version=").append(version).append('\n')
                append("name=").append(name.length).append(':').append(name).append('\n')
                append("endpoint=").append(endpoint.length).append(':').append(endpoint).append('\n')
                append("peer=").append(peer.length).append(':').append(peer).append('\n')
                append("pairedAt=").append(pairedAt)
            }
            return text.toByteArray(Charsets.UTF_8)
        }
    }
}

/**
 * Persists one desktop pairing record in private preferences with the 32-byte
 * PSK encrypted by a dedicated Android Keystore AES-GCM key bound to the
 * canonical record metadata through AAD. The PSK is never written in plaintext
 * or logged. Callers must invoke this off the main thread.
 */
internal class DesktopPairingStore(context: Context) : DesktopPairingRecordStore {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
    private val cipher = AndroidDesktopPairingCipher()
    private val vault by lazy {
        DesktopPairingVault(
            object : DesktopPairingKeyValueStore {
                override fun get(key: String): String? = preferences.getString(key, null)
                override fun put(key: String, value: String): Boolean =
                    preferences.edit().putString(key, value).commit()
                override fun remove(key: String): Boolean =
                    preferences.edit().remove(key).commit()
            },
            cipher
        )
    }

    override fun load(): DesktopPairedRecord? = vault.load()
    override fun save(record: DesktopPairedRecord, psk: ByteArray) = vault.save(record, psk)
    override fun clear(): DesktopPairingClearResult = vault.clear()

    private class AndroidDesktopPairingCipher : DesktopPairingCipher {
        private val lock = Any()
        private var keyStore: KeyStore? = null

        override fun isKeyInvalidated(error: Throwable): Boolean {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is android.security.keystore.KeyPermanentlyInvalidatedException) return true
                cause = cause.cause
            }
            return false
        }

        private fun store(): KeyStore = keyStore ?: KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
        }.also { keyStore = it }

        private fun key(): SecretKey = synchronized(lock) {
            (store().getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            ).apply {
                init(
                    KeyGenParameterSpec.Builder(
                        ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }.generateKey()
        }

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): String {
            val secretKey = key()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, secretKey)
                updateAAD(aad)
            }
            val blob = cipher.iv + cipher.doFinal(plaintext)
            return Base64.getEncoder().encodeToString(blob)
        }

        override fun decrypt(encoded: String, aad: ByteArray): ByteArray {
            val blob = Base64.getDecoder().decode(encoded)
            require(blob.size >= 12 + 16)
            val secretKey = (store().getKey(ALIAS, null) as? SecretKey)
                ?: throw IllegalStateException("Missing desktop pairing key")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, blob, 0, 12))
                updateAAD(aad)
            }
            return cipher.doFinal(blob, 12, blob.size - 12)
        }

        override fun resetKey() {
            synchronized(lock) {
                val ks = store()
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
                if (ks.containsAlias(ALIAS)) throw IllegalStateException("Could not delete key alias")
            }
        }
    }

    companion object {
        private const val PREFS = "desktop_pair"
        private const val KEY_RECORD = "record"
        private const val ALIAS = "xcall-desktop-pair-v1"
    }
}
