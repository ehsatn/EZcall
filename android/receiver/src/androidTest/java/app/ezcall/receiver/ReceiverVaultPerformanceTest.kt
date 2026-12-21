package app.ezcall.receiver

import android.content.ContextWrapper
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class ReceiverVaultPerformanceTest {
    @Test fun encryptedLargeVaultRoundTripStaysFast() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val directory = target.noBackupFilesDir.resolve(suffix).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$name-$suffix", mode)
        }
        val vault = ReceiverVault(context)
        val body = "Your verification code is 482013. ".repeat(8)
        val data = ReceiverData(
            messages = List(5_000) { ReceivedSms("m$it", "+989121234567", body, 1_800_000_000_000L - it, "in") },
            contacts = List(1_000) { ReceivedContact("c$it", "Contact $it", listOf("+98912%07d".format(it))) }
        )
        try {
            vault.save(data) // warm up Keystore wrapping and key cache
            val saveSamples = LongArray(5)
            val loadSamples = LongArray(5)
            repeat(5) { index ->
                val saveStart = System.nanoTime()
                vault.save(data)
                saveSamples[index] = (System.nanoTime() - saveStart) / 1_000_000
                val loadStart = System.nanoTime()
                val loaded = ReceiverVault(context).load()
                loadSamples[index] = (System.nanoTime() - loadStart) / 1_000_000
                assertTrue(loaded.messages.size == 5_000 && loaded.contacts.size == 1_000)
            }
            saveSamples.sort()
            loadSamples.sort()
            val saveMedian = saveSamples[2]
            val loadMedian = loadSamples[2]
            Log.i("EzcallVaultBench", "encrypted 5000 SMS + 1000 contacts: save=${saveMedian}ms load=${loadMedian}ms")
            // Generous device bound; records the actual cost on the test device for the PR.
            assertTrue("save took ${saveMedian}ms", saveMedian < 30_000)
            assertTrue("load took ${loadMedian}ms", loadMedian < 30_000)
            assertTrue(VaultCrypto.isSealed(directory.resolve("relay.json").readBytes()))
        } finally {
            vault.clear()
            ReceiverAtRest.forget(context)
            directory.deleteRecursively()
            target.deleteSharedPreferences("receiver-requests-$suffix")
            target.deleteSharedPreferences("receiver_at_rest-$suffix")
        }
    }
}
