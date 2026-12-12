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
            assertTrue(vault.load().let { it.isFavorite(it.deviceContacts.single()) })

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
