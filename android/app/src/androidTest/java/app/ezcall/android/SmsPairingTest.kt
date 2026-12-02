package app.ezcall.android

import android.Manifest.permission
import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsPairingTest {
    @Test fun expiredInFlightScheduleBecomesUnconfirmedWithoutReplaying() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pairings = PairedReceivers(context)
        val queue = SenderSmsOutbox(context)
        val owner = UUID.randomUUID().toString()
        val request = UUID.randomUUID().toString()
        val id = smsReceiptID(owner, request)
        try {
            pairings.save(null, owner, null, false, PairKey.random())
            val now = System.currentTimeMillis()
            val item = JSONObject().put("receiver", owner).put("at", now - 60_000)
                .put("state", "sending").put("deadline", now - 1).put("remaining", 1)
            assertTrue(senderSmsStore(context).reserve(owner, request, JSONObject().put(id, item)))

            queue.dispatch()
            assertEquals("unconfirmed", queue.list(owner).getJSONObject(0).getString("state"))
            assertFalse(queue.reserve(owner, request))
            queue.dispatch()
            assertEquals("unconfirmed", queue.list(owner).getJSONObject(0).getString("state"))
        } finally {
            pairings.forget(owner)
            queue.forgetReceiver(owner)
        }
    }

    @Test fun receiptsWorkWithModernPairingsAndAreRemovedPerReceiver() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pairings = PairedReceivers(context)
        val queue = SenderSmsOutbox(context)
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val request = UUID.randomUUID().toString()
        try {
            assertFalse(PairKey(context).exists())
            pairings.save(null, first, "First fixture", false, PairKey.random())
            pairings.save(null, second, "Second fixture", false, PairKey.random())
            assertTrue(queue.reserve(first, request))
            assertNull(queue.receipt(second, request))
            assertTrue(queue.reserve(second, request))
            assertFalse(queue.reserve(first, request.uppercase()))
            queue.confirm(second, request)

            pairings.forget(first)
            queue.forgetReceiver(first)
            assertNull(queue.receipt(first, request))
            assertEquals("sent", queue.receipt(second, request))
        } finally {
            pairings.forget(first)
            pairings.forget(second)
            queue.forgetReceiver(first)
            queue.forgetReceiver(second)
        }
    }

    @Test fun schedulesAreIsolatedAndPermissionOptOutCancelsPendingWork() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission.SEND_SMS)
        val paired = PairedReceivers(context)
        val queue = SenderSmsOutbox(context)
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val request = UUID.randomUUID().toString()
        val scheduleID = smsReceiptID(first, request)
        val optedIn = Feature.SEND_SMS.optedIn(context)
        try {
            paired.save(null, first, null, false, PairKey.random())
            paired.save(null, second, null, false, PairKey.random())
            Feature.SEND_SMS.allow(context, true)
            val at = System.currentTimeMillis() + 300_000
            assertTrue(queue.schedule(first, request, "+15555550100", "fixture", at, null))
            assertTrue(queue.schedule(first, request.uppercase(), "+15555550100", "fixture", at, null))
            assertEquals(1, queue.list(first).length())
            assertEquals(0, queue.list(second).length())
            assertFalse(queue.cancel(second, scheduleID))
            Feature.SEND_SMS.allow(context, false)
            assertEquals("canceled", queue.list(first).getJSONObject(0).getString("state"))
            Feature.SEND_SMS.allow(context, true)
            assertFalse(queue.schedule(first, request, "+15555550100", "fixture", at, null))
        } finally {
            paired.forget(first)
            paired.forget(second)
            queue.forgetReceiver(first)
            queue.forgetReceiver(second)
            Feature.SEND_SMS.allow(context, optedIn)
        }
    }

    @Test fun oldFullLedgerMigratesAndKeepsExactReplayProtectionAfterReopen() = withFixture { context ->
        val key = PairKey(context)
        val pairings = PairedReceivers(context)
        key.save(PairKey.random())
        val owner = pairings.records().single().id
        val foreign = UUID.randomUUID().toString()
        val raw = UUID.randomUUID().toString()
        val scoped = UUID.randomUUID().toString()
        val old = JSONObject().put(raw, JSONObject().put("state", "sent"))
            .put(smsReceiptID(owner, scoped), JSONObject().put("state", "unconfirmed"))
        repeat(19_998) { old.put(UUID(0L, it.toLong()).toString(), JSONObject().put("state", "sent")) }
        key.savePrivate("smsOutbox", old.toString().toByteArray())

        val newSms = UUID.randomUUID().toString()
        val newSchedule = UUID.randomUUID().toString()
        SenderSmsStore(context).use { store ->
            assertEquals("sent", store.receipt(owner, raw.uppercase())?.state)
            assertEquals("unconfirmed", store.receipt(owner, scoped)?.state)
            assertNull(store.receipt(foreign, raw))
            assertFalse(store.reserve(owner, raw))
            assertTrue(store.reserve(owner, newSms))
            val id = smsReceiptID(owner, newSchedule)
            val schedules = JSONObject().put(id, schedule().put("receiver", owner))
            assertTrue(store.reserve(owner, newSchedule, schedules))
            assertEquals(owner, store.schedules().getJSONObject(id).getString("receiver"))
            store.saveSchedules(JSONObject())
            assertNull(key.loadPrivate("smsOutbox"))
        }
        SenderSmsStore(context).use { store ->
            assertFalse(store.reserve(owner, raw))
            assertFalse(store.reserve(owner, newSms))
            assertFalse(store.reserve(owner, newSchedule))
            assertEquals("unconfirmed", store.receipt(owner, newSms)?.state)
        }
    }

    @Test fun migrationKeepsActiveAndRecentSchedulesPerOwner() = withFixture { context ->
        val key = PairKey(context)
        key.save(PairKey.random())
        val owner = PairedReceivers(context).records().single().id
        val active = UUID.randomUUID().toString()
        val old = JSONObject().put(active, schedule().put("state", "sending").put("remaining", 2))
        repeat(51) { old.put(UUID(0L, it.toLong()).toString(), schedule(at = it.toLong()).put("state", "sent")) }
        key.savePrivate("smsOutbox", old.toString().toByteArray())

        SenderSmsStore(context).use { store ->
            val schedules = store.schedules()
            assertEquals(51, schedules.length())
            assertEquals(owner, schedules.getJSONObject(active).getString("receiver"))
            assertEquals(2, schedules.getJSONObject(active).getInt("remaining"))
            assertFalse(schedules.has(UUID(0L, 0).toString()))
            assertFalse(store.reserve(owner, UUID(0L, 0).toString()))
        }
    }

    @Test fun ambiguousLegacyDataOnlyBlocksReplayAndKeepsOwnedSchedulesPrivate() = withFixture { context ->
        val key = PairKey(context)
        key.save(PairKey.random())
        val pairings = PairedReceivers(context)
        val first = pairings.records().single().id
        val second = UUID.randomUUID().toString()
        pairings.save(null, second, null, false, PairKey.random())
        val raw = UUID.randomUUID().toString()
        val owned = UUID.randomUUID().toString()
        val scoped = smsReceiptID(second, owned)
        val old = JSONObject().put(raw, schedule().put("state", "sent"))
            .put(scoped, schedule().put("receiver", second))
        key.savePrivate("smsOutbox", old.toString().toByteArray())

        SenderSmsStore(context).use { store ->
            assertFalse(store.schedules().has(raw))
            assertEquals("unconfirmed", store.receipt(first, raw)?.state)
            assertEquals("unconfirmed", store.receipt(second, raw)?.state)
            assertFalse(store.reserve(first, raw))
            assertNull(store.receipt(first, owned))
            assertEquals(scoped, store.receipt(second, owned)?.id)
            assertEquals(second, store.schedules().getJSONObject(scoped).getString("receiver"))
        }
    }

    private fun schedule(at: Long = System.currentTimeMillis() + 60_000) = JSONObject()
        .put("state", "scheduled").put("at", at).put("address", "+15555550100").put("body", "fixture")

    private fun withFixture(test: (Context) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = UUID.randomUUID().toString()
        val fixture = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name", mode)

            override fun getDatabasePath(name: String) = super.getDatabasePath("$prefix-$name")

            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                              errorHandler: DatabaseErrorHandler?) =
                super.openOrCreateDatabase("$prefix-$name", mode, factory, errorHandler)
        }
        try {
            test(fixture)
        } finally {
            context.deleteDatabase("$prefix-sms-requests.db")
            context.deleteSharedPreferences("$prefix-pair")
        }
    }
}
