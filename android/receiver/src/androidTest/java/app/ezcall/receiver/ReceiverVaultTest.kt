package app.ezcall.receiver

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.UUID

class ReceiverVaultTest {
    @Test fun pendingStatusSurvivesReopeningAndIsClearedOnUnpair() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val directory = target.noBackupFilesDir.resolve(suffix).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$name-$suffix", mode)
        }
        val vault = ReceiverVault(context)
        try {
            val request = UUID.randomUUID().toString()
            val data = ReceiverData(messages = listOf(ReceivedSms("sms", "123", "fixture", 42, "in")))
            vault.save(data)
            vault.savePendingSms(request)
            val reopened = ReceiverVault(context)
            assertEquals(request, reopened.pendingSms())
            assertEquals(data, reopened.load())
            reopened.clear()
            assertNull(ReceiverVault(context).pendingSms())
            assertEquals(ReceiverData(), ReceiverVault(context).load())
        } finally {
            vault.clear()
            directory.delete()
            target.deleteSharedPreferences("receiver-requests-$suffix")
        }
    }
}
