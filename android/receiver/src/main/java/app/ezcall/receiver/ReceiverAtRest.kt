package app.ezcall.receiver

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Versioned encrypted storage format: [MAGIC][12-byte nonce][AES-256-GCM ciphertext+tag].
 * The data key is random per installation and wrapped by an Android Keystore key, so bulk
 * reads/writes use hardware-accelerated AES-GCM without a Keystore call per file.
 */
internal object VaultCrypto {
    private val MAGIC = byteArrayOf('E'.code.toByte(), 'Z'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private val random = SecureRandom()

    fun hasMagic(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    fun isSealed(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size + NONCE_BYTES + TAG_BYTES && hasMagic(bytes)

    fun seal(plain: ByteArray, key: SecretKey, nonce: ByteArray = ByteArray(NONCE_BYTES).also(random::nextBytes)): ByteArray {
        require(nonce.size == NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plain)
        return ByteArray(MAGIC.size + NONCE_BYTES + ciphertext.size).also { output ->
            MAGIC.copyInto(output, 0)
            nonce.copyInto(output, MAGIC.size)
            ciphertext.copyInto(output, MAGIC.size + NONCE_BYTES)
        }
    }

    fun open(stored: ByteArray, key: SecretKey): ByteArray {
        require(isSealed(stored)) { "Not an encrypted receiver file" }
        val nonce = stored.copyOfRange(MAGIC.size, MAGIC.size + NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        return cipher.doFinal(stored, MAGIC.size + NONCE_BYTES, stored.size - MAGIC.size - NONCE_BYTES)
    }

    fun randomKey(): SecretKey = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
}

internal data class AtRestRead(val bytes: ByteArray, val sealed: Boolean)

internal class ReceiverAtRest(context: Context) {
    private val context = context
    private val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val cacheId get() = context.noBackupFilesDir.absolutePath

    private fun dataKey(): SecretKey {
        cachedKeys[cacheId]?.let { return it }
        synchronized(KEY_LOCK) {
            cachedKeys[cacheId]?.let { return it }
            val wrapped = preferences.getString(KEY_WRAPPED, null)
            val key = if (wrapped != null) {
                try {
                    SecretKeySpec(unwrap(wrapped), "AES")
                } catch (error: Exception) {
                    // A missing/rotated Keystore alias can only be replaced safely when no encrypted
                    // vault files exist. Otherwise preserve the files and fail read/write instead of
                    // overwriting them with a fresh key.
                    if (hasSealedFiles()) throw error
                    val generated = VaultCrypto.randomKey()
                    check(preferences.edit().putString(KEY_WRAPPED, wrap(generated.encoded)).commit())
                    generated
                }
            } else {
                if (hasSealedFiles()) error("Receiver vault key is missing for encrypted files")
                val generated = VaultCrypto.randomKey()
                check(preferences.edit().putString(KEY_WRAPPED, wrap(generated.encoded)).commit())
                generated
            }
            cachedKeys[cacheId] = key
            return key
        }
    }

    private fun hasSealedFiles(): Boolean {
        val files = context.noBackupFilesDir.listFiles() ?: return false
        for (file in files) {
            if (!file.isFile || file.length() < 32) continue
            val header = ByteArray(4)
            val count = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
            if (count == 4 && VaultCrypto.hasMagic(header)) return true
        }
        return false
    }

    fun encrypt(plain: ByteArray): ByteArray = VaultCrypto.seal(plain, dataKey())

    fun decrypt(stored: ByteArray): ByteArray = VaultCrypto.open(stored, dataKey())

    private val keystoreAlias get() = "$BASE_ALIAS-${context.noBackupFilesDir.name}"

    private fun keystoreKey(): SecretKey {
        (keyStore.getKey(keystoreAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keystoreAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }

    private fun wrap(raw: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(raw)
        return Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
    }

    private fun unwrap(encoded: String): ByteArray {
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        require(blob.size > 12 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    companion object {
        private const val PREFS = "receiver_at_rest"
        private const val KEY_WRAPPED = "wrapped_key"
        private const val BASE_ALIAS = "xcall-receiver-vault-v1"
        private val KEY_LOCK = Any()
        private val cachedKeys = ConcurrentHashMap<String, SecretKey>()

        private fun aliasFor(context: Context) = "$BASE_ALIAS-${context.noBackupFilesDir.name}"

        /** Deletes the key wrapping material after the encrypted files have been removed. */
        fun forget(context: Context) {
            synchronized(KEY_LOCK) {
                val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                cachedKeys.keys.removeIf { it == context.noBackupFilesDir.absolutePath }
                // Clear the wrapped key first. If this fails, the Keystore alias stays usable for
                // existing files; deleting the alias first would strand the wrapped key forever.
                check(preferences.edit().clear().commit())
                runCatching {
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(aliasFor(context))
                }
            }
        }
    }
}

/** Reads either a legacy plaintext file or an encrypted file and reports which one it was. */
internal fun AtomicFile.readAtRest(atRest: ReceiverAtRest): AtRestRead {
    val raw = readFully()
    val sealed = VaultCrypto.isSealed(raw)
    return AtRestRead(if (sealed) atRest.decrypt(raw) else raw, sealed)
}

internal fun AtomicFile.writeAtRest(atRest: ReceiverAtRest, plain: ByteArray) {
    val stream = startWrite()
    try {
        stream.write(atRest.encrypt(plain))
        finishWrite(stream)
    } catch (error: Exception) {
        failWrite(stream)
        throw error
    }
}

/** Removes legacy AtomicFile backups left by an interrupted pre-encryption write. */
internal fun AtomicFile.removeLegacyBackups() {
    val base = baseFile
    listOf(base.resolveSibling("${base.name}.bak"), base.resolveSibling("${base.name}.new"))
        .forEach { it.delete() }
}
