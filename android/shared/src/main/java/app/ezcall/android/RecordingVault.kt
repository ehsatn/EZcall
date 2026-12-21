package app.ezcall.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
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
 * Android Keystore-wrapped installation key for recording files and their metadata index.
 * The random data key is wrapped once by a hardware-backed Keystore key; bulk chunk encryption
 * uses the unwrapped key directly with AES-GCM.
 */
internal class RecordingVault(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val cacheKey get() = appContext.noBackupFilesDir.absolutePath

    private fun dataKey(): SecretKey {
        cachedKeys[cacheKey]?.let { return it }
        synchronized(KEY_LOCK) {
            cachedKeys[cacheKey]?.let { return it }
            val wrapped = preferences.getString(KEY_WRAPPED, null)
            val key = if (wrapped != null) {
                try {
                    SecretKeySpec(unwrap(wrapped), "AES")
                } catch (error: Exception) {
                    if (hasRecordingFiles()) throw error
                    val generated = VaultCryptoKey.random()
                    check(preferences.edit().putString(KEY_WRAPPED, wrap(generated.encoded)).commit())
                    generated
                }
            } else {
                if (hasRecordingFiles()) error("Recording vault key is missing for encrypted recordings")
                val generated = VaultCryptoKey.random()
                check(preferences.edit().putString(KEY_WRAPPED, wrap(generated.encoded)).commit())
                generated
            }
            cachedKeys[cacheKey] = key
            return key
        }
    }

    private fun hasRecordingFiles(): Boolean =
        (appContext.noBackupFilesDir.resolve(DIR).listFiles()?.any { it.isFile && it.name.endsWith(".ezrec") } == true)

    fun key(): SecretKey = dataKey()

    private val keystoreAlias get() = "$BASE_ALIAS-${appContext.noBackupFilesDir.name}"

    private fun keystoreKey(): SecretKey {
        (keyStore.getKey(keystoreAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(keystoreAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
        }.generateKey()
    }

    private fun wrap(raw: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val encrypted = cipher.doFinal(raw)
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun unwrap(encoded: String): ByteArray {
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        require(blob.size > 12 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    companion object {
        const val DIR = "recordings"
        private const val PREFS = "recording_at_rest"
        private const val KEY_WRAPPED = "wrapped_key"
        private const val BASE_ALIAS = "xcall-recording-vault-v1"
        private val KEY_LOCK = Any()
        private val cachedKeys = ConcurrentHashMap<String, SecretKey>()

        /** Deletes the installation key wrapper after encrypted recording files were removed. */
        fun forget(context: Context) {
            val app = context.applicationContext
            synchronized(KEY_LOCK) {
                cachedKeys.remove(app.noBackupFilesDir.absolutePath)
                runCatching { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit() }
                runCatching {
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        .deleteEntry("$BASE_ALIAS-${app.noBackupFilesDir.name}")
                }
            }
        }
    }
}

internal object VaultCryptoKey {
    private val random = SecureRandom()
    fun random(): SecretKey = SecretKeySpec(ByteArray(32).also(random::nextBytes), "AES")
}
