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
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class DesktopPairingVaultTest {
    private class MemoryKeyValue : DesktopPairingKeyValueStore {
        val values = mutableMapOf<String, String>()
        var failPut = false
        var failRemove = false
        var puts = 0

        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String): Boolean {
            puts++
            if (failPut) return false
            values[key] = value
            return true
        }
        override fun remove(key: String): Boolean {
            if (failRemove) return false
            values.remove(key)
            return true
        }
    }

    private class FakeCipher : DesktopPairingCipher {
        private var key: SecretKey = newKey()
        var invalidated = false
        var failReset = false
        var failEncryptOnce = false
        var resets = 0
        var encrypts = 0

        private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): String {
            encrypts++
            if (failEncryptOnce) {
                failEncryptOnce = false
                invalidated = true
                throw IllegalStateException("key invalidated")
            }
            if (invalidated) throw IllegalStateException("key invalidated")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key)
                updateAAD(aad)
            }
            return java.util.Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plaintext))
        }

        override fun decrypt(encoded: String, aad: ByteArray): ByteArray {
            if (invalidated) throw IllegalStateException("key invalidated")
            val blob = java.util.Base64.getDecoder().decode(encoded)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
                updateAAD(aad)
            }
            return cipher.doFinal(blob, 12, blob.size - 12)
        }

        override fun resetKey() {
            resets++
            if (failReset) throw IllegalStateException("delete failed")
            key = newKey()
            invalidated = false
        }
    }

    private val endpoint = DesktopLan.parseEndpoint("192.168.1.20:45678")!!
    private val secret = ByteArray(32) { it.toByte() }

    @Test
    fun saveRoundTripsAndBindsCanonicalMetadataInAad() {
        val kv = MemoryKeyValue()
        val vault = DesktopPairingVault(kv, FakeCipher())
        val record = DesktopPairedRecord("EZcall Desktop", endpoint, 1234L, "Pixel 9")
        vault.save(record, secret)
        assertEquals(record, vault.load())
        assertFalse(kv.values.values.first().contains(String(secret)))

        // Tamper each AAD-bound field in the JSON document.
        for (field in listOf("version", "name", "endpoint", "peer")) {
            val copy = MemoryKeyValue()
            val cipher = FakeCipher()
            val v = DesktopPairingVault(copy, cipher)
            v.save(record, secret)
            val obj = JSONObject(copy.values["record"]!!)
            when (field) {
                "version" -> obj.put("version", 2)
                "name" -> obj.put("name", "Evil Desktop")
                "endpoint" -> obj.put("endpoint", "192.168.1.21:45678")
                "peer" -> obj.put("peer", "Evil Phone")
            }
            copy.values["record"] = obj.toString()
            assertNull(field, v.load())
            assertNull(field, copy.values["record"])
        }

        // Ciphertext tamper is rejected too.
        val copy = MemoryKeyValue()
        val v = DesktopPairingVault(copy, FakeCipher())
        v.save(record, secret)
        val obj = JSONObject(copy.values["record"]!!)
        val blob = java.util.Base64.getDecoder().decode(obj.getString("key"))
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        obj.put("key", java.util.Base64.getEncoder().encodeToString(blob))
        copy.values["record"] = obj.toString()
        assertNull(v.load())
    }

    @Test
    fun invalidatedAliasIsReplacedAndRetryLeavesUsableKey() {
        val kv = MemoryKeyValue()
        val cipher = FakeCipher()
        val vault = DesktopPairingVault(kv, cipher)
        val record = DesktopPairedRecord("EZcall Desktop", endpoint, 1234L, "Pixel 9")
        vault.save(record, secret)
        cipher.invalidated = true
        val oldResets = cipher.resets
        // Old ciphertext cannot be recovered after the key was replaced; the
        // record is removed and the fresh alias supports a new save.
        assertNull(vault.load())
        assertEquals(oldResets + 1, cipher.resets)
        assertNull(kv.values["record"])
        vault.save(record, secret)
        assertEquals(record, vault.load())
    }

    @Test
    fun encryptFailureResetsAliasAndRetriesOnce() {
        val kv = MemoryKeyValue()
        val cipher = FakeCipher()
        val vault = DesktopPairingVault(kv, cipher)
        cipher.failEncryptOnce = true
        val record = DesktopPairedRecord("EZcall Desktop", endpoint, 1234L, "Pixel 9")
        vault.save(record, secret)
        assertEquals(1, cipher.resets)
        assertEquals(record, vault.load())
    }

    @Test
    fun failedSaveKeepsPreviousRecordAndReportsFailure() {
        val kv = MemoryKeyValue()
        val cipher = FakeCipher()
        val vault = DesktopPairingVault(kv, cipher)
        val old = DesktopPairedRecord("EZcall Desktop", endpoint, 1234L, "Pixel 9")
        vault.save(old, secret)
        val previousDoc = kv.values["record"]
        kv.failPut = true
        assertThrows(IllegalStateException::class.java) {
            vault.save(DesktopPairedRecord("New Desktop", endpoint, 9999L, "Pixel 9"), ByteArray(32) { 7 })
        }
        assertEquals(previousDoc, kv.values["record"])
        kv.failPut = false
        assertEquals(old, vault.load())
    }

    @Test
    fun clearChecksCommitAndKeyDeletion() {
        val kv = MemoryKeyValue()
        val cipher = FakeCipher()
        val vault = DesktopPairingVault(kv, cipher)
        val record = DesktopPairedRecord("EZcall Desktop", endpoint, 1234L, "Pixel 9")
        vault.save(record, secret)
        kv.failRemove = true
        assertFalse(vault.clear())
        assertNotNull(kv.values["record"])
        kv.failRemove = false
        cipher.failReset = true
        assertFalse(vault.clear())
        assertNull(kv.values["record"])
        cipher.failReset = false
        vault.save(record, secret)
        assertTrue(vault.clear())
        assertNull(kv.values["record"])
        assertNull(vault.load())
    }

    @Test
    fun aadIsCanonicalAndLengthDelimited() {
        val a = DesktopPairingVault.associatedData(1, "ab", "c", "d")
        val b = DesktopPairingVault.associatedData(1, "a", "bc", "d")
        assertFalse(a.contentEquals(b))
        assertArrayEquals(
            DesktopPairingVault.associatedData(1, "ab", "c", "d"),
            DesktopPairingVault.associatedData(1, "ab", "c", "d")
        )
    }
}
