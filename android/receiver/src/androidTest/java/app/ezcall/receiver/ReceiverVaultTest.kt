package app.ezcall.receiver

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class ReceiverVaultTest {
    @Test fun legacyDeviceFavoritesSurviveUnpairAndCanBeChangedIndependently() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val directory = target.noBackupFilesDir.resolve(suffix).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$name-$suffix", mode)
        }
        val vault = ReceiverVault(context)
        val store = DeviceContactsStore(context)
        val local = ReceivedContact("device:local", "Local name", listOf("1234567"))
        val sender = ReceivedContact("1", "Old sender", listOf("7654321"))
        try {
            directory.resolve("device-contacts.json").writeText(
                """[{"id":"device:local","name":"Local name","numbers":["1234567"]}]"""
            )
            vault.save(ReceiverData(contacts = listOf(sender), favoriteContacts = setOf(local.id, sender.id)))
            assertTrue(directory.resolve("device-contacts.json").readText().startsWith("["))
            assertTrue(vault.load().let { it.isFavorite(it.deviceContacts.single()) })
            assertTrue(VaultCrypto.isSealed(directory.resolve("device-contacts.json").readBytes()))

            store.setFavorite(local.id, false)
            assertFalse(ReceiverVault(context).load().let { it.isFavorite(it.deviceContacts.single()) })

            // Forget can be the first operation on an upgraded vault.
            directory.resolve("device-contacts.json").writeText(
                """[{"id":"device:local","name":"Local name","numbers":["1234567"]}]"""
            )
            vault.clear()
            val afterForget = ReceiverVault(context).load()
            assertTrue(afterForget.isFavorite(afterForget.deviceContacts.single()))
            assertFalse(afterForget.isFavorite(sender))
            val renamed = store.importContacts(listOf(local.copy(name = "Renamed"))).single()
            assertEquals("Renamed", renamed.name)
            assertEquals(true, renamed.deviceFavorite)
        } finally {
            vault.clear()
            directory.resolve("device-contacts.json").delete()
            directory.delete()
            target.deleteSharedPreferences("receiver-requests-$suffix")
        }
    }

    @Test fun legacyPlaintextVaultAndJournalMigrateToEncryptedFiles() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val directory = target.noBackupFilesDir.resolve(suffix).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$name-$suffix", mode)
        }
        val vault = ReceiverVault(context)
        try {
            val plainRelay = """{"generation":"g1","country":"IR","smsWorkflow":true,"messages":[{"id":"m1","address":"123","body":"legacy secret","date":100,"direction":"in"}],"contacts":[],"calls":[],"importedCalls":[]}"""
            directory.resolve("relay.json").writeText(plainRelay)
            directory.resolve("relay-live-calls.json").writeText("""{"generation":"g1","calls":[]}""")
            val migrated = vault.load()
            assertEquals("legacy secret", migrated.messages.single().body)
            assertTrue(VaultCrypto.isSealed(directory.resolve("relay.json").readBytes()))
            assertTrue(VaultCrypto.isSealed(directory.resolve("relay-live-calls.json").readBytes()))
            assertFalse(directory.resolve("relay.json").readText().contains("legacy secret"))
        } finally {
            vault.clear()
            ReceiverAtRest.forget(context)
            directory.deleteRecursively()
            target.deleteSharedPreferences("receiver-requests-$suffix")
            target.deleteSharedPreferences("receiver_at_rest-$suffix")
        }
    }

    @Test fun corruptedCiphertextDoesNotOverwriteVaultAndClearStillWorks() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        val directory = target.noBackupFilesDir.resolve(suffix).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getNoBackupFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$name-$suffix", mode)
        }
        val vault = ReceiverVault(context)
        try {
            vault.save(ReceiverData(messages = listOf(ReceivedSms("m1", "123", "secret", 1, "in"))))
            val file = directory.resolve("relay.json")
            val tampered = file.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
            file.writeBytes(tampered)
            val unreadable = ReceiverVault(context)
            assertTrue(unreadable.load().messages.isEmpty())
            assertTrue(runCatching { unreadable.save(ReceiverData()) }.isFailure)
            assertTrue(tampered.contentEquals(file.readBytes()))
            unreadable.clear()
            assertFalse(file.exists())
        } finally {
            vault.clear()
            ReceiverAtRest.forget(context)
            directory.deleteRecursively()
            target.deleteSharedPreferences("receiver-requests-$suffix")
            target.deleteSharedPreferences("receiver_at_rest-$suffix")
        }
    }

    @Test fun pendingStatusAndLiveCallsSurviveReopeningAndAreClearedOnUnpair() {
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
            assertTrue("relay vault must be encrypted", VaultCrypto.isSealed(directory.resolve("relay.json").readBytes()))
            assertFalse(directory.resolve("relay.json").readText().contains("fixture"))
            vault.savePendingSms(request)
            val reopened = ReceiverVault(context)
            assertEquals(request, reopened.pendingSms())
            assertEquals(data, reopened.load())
            val base = directory.resolve("relay.json")
            val before = base.readText()
            val live = data.copy(calls = listOf(ReceivedCall("live", "123", 44, "ended")))
            reopened.saveLiveCalls(live)
            assertEquals(before, base.readText())
            assertEquals(live, ReceiverVault(context).load())
            val journal = directory.resolve("relay-live-calls.json")
            val stale = journal.readBytes()
            reopened.save(data)
            journal.writeBytes(stale)
            assertEquals(data, ReceiverVault(context).load())
            val page = data.copy(messages = data.messages + ReceivedSms("new", "123", "next", 46, "in"))
            val prepared = reopened.beginSyncSave()
            val previous = base.readText()
            reopened.prepareSyncSave(page, prepared)
            assertEquals(previous, base.readText())
            reopened.commitSyncSave(prepared)
            assertEquals(page, ReceiverVault(context).load())
            val cancelled = reopened.beginSyncSave()
            reopened.prepareSyncSave(data, cancelled)
            reopened.clear()
            assertTrue(runCatching { reopened.commitSyncSave(cancelled) }.isFailure)
            assertNull(ReceiverVault(context).pendingSms())
            assertEquals(ReceiverData(), ReceiverVault(context).load())
        } finally {
            vault.clear()
            directory.delete()
            target.deleteSharedPreferences("receiver-requests-$suffix")
        }
    }
}
