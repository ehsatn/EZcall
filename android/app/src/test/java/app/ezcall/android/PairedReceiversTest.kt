package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PairedReceiversTest {
    @Test
    fun credentialLoadKeepsSuccessfulKeysAndReportsUnreadableRecords() {
        data class Entry(val id: String, val paused: Boolean)
        val records = listOf(Entry("ok", false), Entry("paused", true), Entry("broken", false))
        val failures = mutableListOf<String>()
        val loaded = loadPairedCredentials(records, paused = { it.paused }, decrypt = { entry ->
            if (entry.id == "broken") error("keystore unavailable")
            byteArrayOf(entry.id.length.toByte())
        }, failed = { entry, error -> failures += "${entry.id}:${error.message}" })

        assertEquals(1, loaded.size)
        assertEquals("ok", loaded.single().first.id)
        assertArrayEquals(byteArrayOf(2), loaded.single().second)
        assertEquals(listOf("broken:keystore unavailable"), failures)
    }

    @Test
    fun recordingLabelRequiresLocalizedUnknownFallback() {
        val meta = RecordingMeta("id", "call", "", null, null, null, 1, 2, 3, 4)
        assertEquals("Unknown caller", meta.label("Unknown caller"))
        assertEquals("ناشناس", meta.label("ناشناس"))
        assertEquals("123", meta.copy(number = "123").label("Unknown caller"))
        assertEquals("Name", meta.copy(name = "Name", number = "123").label("Unknown caller"))
    }

    @Test
    fun pairedDeviceDefaultsToNotNeedingRepair() {
        val device = ReceiverDevice("id", "Receiver", connected = false, paused = false)
        assertFalse(device.needsRepair)
    }
}
