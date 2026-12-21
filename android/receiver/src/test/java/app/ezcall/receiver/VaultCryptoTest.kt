package app.ezcall.receiver

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException

class VaultCryptoTest {
    @Test fun sealedPayloadRoundTripsAndDoesNotContainPlaintext() {
        val key = VaultCrypto.randomKey()
        val plain = """{"messages":[{"body":"private code 482013"}]}""".toByteArray()
        val sealed = VaultCrypto.seal(plain, key)
        assertTrue(VaultCrypto.isSealed(sealed))
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("private code"))
        assertArrayEquals(plain, VaultCrypto.open(sealed, key))
    }

    @Test fun randomNoncesMakeRepeatedSealsDifferent() {
        val key = VaultCrypto.randomKey()
        val plain = "same snapshot".toByteArray()
        val first = VaultCrypto.seal(plain, key)
        val second = VaultCrypto.seal(plain, key)
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plain, VaultCrypto.open(first, key))
        assertArrayEquals(plain, VaultCrypto.open(second, key))
    }

    @Test fun tamperingAndWrongKeysAreRejected() {
        val key = VaultCrypto.randomKey()
        val sealed = VaultCrypto.seal("secret".toByteArray(), key)
        val tampered = sealed.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        assertThrows(GeneralSecurityException::class.java) { VaultCrypto.open(tampered, key) }
        assertThrows(GeneralSecurityException::class.java) { VaultCrypto.open(sealed, VaultCrypto.randomKey()) }
        assertFalse(VaultCrypto.isSealed("plain legacy json".toByteArray()))
        assertThrows(IllegalArgumentException::class.java) { VaultCrypto.open("plain".toByteArray(), key) }
    }

    @Test fun largeVaultEncryptionStaysLinearAndFast() {
        val key = VaultCrypto.randomKey()
        val plain = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val started = System.nanoTime()
        val sealed = VaultCrypto.seal(plain, key)
        val opened = VaultCrypto.open(sealed, key)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertArrayEquals(plain, opened)
        // Generous JVM bound: catches accidental quadratic work without being hardware-flaky.
        assertTrue("4 MiB round-trip took ${elapsedMs}ms", elapsedMs < 2_000)
    }
}
