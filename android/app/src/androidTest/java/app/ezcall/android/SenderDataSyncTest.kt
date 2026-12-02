package app.ezcall.android

import android.Manifest.permission
import android.content.ContentUris
import android.content.ContextWrapper
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

class SenderDataSyncTest {
    @Test fun snapshotResumesAtTheFirstFrameRejectedByAFullQueue() {
        val frames = List(11) { JSONObject().put("frame", it) }
        val sent = mutableListOf<JSONObject>()
        val next = enqueueSnapshotFrames(frames, 0) { batch ->
            if (sent.isNotEmpty()) false else sent.addAll(batch)
        }
        assertEquals(4, next)
        assertEquals(frames.size, enqueueSnapshotFrames(frames, next) { sent.addAll(it) })
        assertEquals(frames, sent)
    }

    @Test fun contactWriteUsesCurrentRevisionAndSyncUsesCurrentSharing() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(target.packageName, permission.READ_CONTACTS)
        instrumentation.uiAutomation.grantRuntimePermission(target.packageName, permission.WRITE_CONTACTS)
        val prefix = UUID.randomUUID().toString()
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("$prefix-$name", mode)
        }
        val number = "+155501" + ThreadLocalRandom.current().nextInt(1_000_000, 10_000_000)
        val packet = JSONObject().put("name", "Sender contact fixture").put("numbers", JSONArray(listOf(number)))
        val contacts = SenderContacts(context)
        val phoneData = PhoneData(context)
        fun allowed() = SenderContacts.allowed(context)
        fun sync(sharing: Boolean, version: String? = null) =
            phoneData.snapshot("fixture", SmsCursor.START, version, smsWorkflow = false, sharing = false to sharing)
        fun contact(): JSONObject = contacts.snapshot().single { it.getJSONArray("numbers").getString(0) == number }
        try {
            assertEquals("denied", contacts.save(packet, ::allowed))
            Feature.CONTACTS.allow(context, true)
            Feature.CONTACT_WRITE.allow(context, true)
            assertEquals("saved", contacts.save(packet, ::allowed))
            val original = contact()
            val first = sync(true)
            val version = first.last().getString("contactsVersion")
            assertFalse(sync(true, version).any { it.getString("type") == "contacts_batch" })
            assertFalse(sync(false).any { it.getString("type") == "contacts_batch" })

            val edit = packet.put("contactId", original.getString("id"))
                .put("revision", original.getString("revision")).put("name", "Revised sender contact fixture")
            var authorizationChecks = 0
            assertEquals("denied", contacts.save(edit) { ++authorizationChecks == 1 })
            assertEquals(original.getString("name"), contact().getString("name"))
            assertEquals("saved", contacts.save(edit, ::allowed))
            assertEquals("stale", contacts.save(edit, ::allowed))
            assertEquals("Revised sender contact fixture", contact().getString("name"))
        } finally {
            val resolver = context.contentResolver
            val rawIds = resolver.query(Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID),
                "${Data.MIMETYPE} = ? AND ${Data.DATA1} = ?", arrayOf(Phone.CONTENT_ITEM_TYPE, number), null)
                ?.use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }.orEmpty()
            rawIds.forEach { resolver.delete(ContentUris.withAppendedId(RawContacts.CONTENT_URI, it), null, null) }
            target.deleteSharedPreferences("$prefix-sharing")
        }
    }
}
