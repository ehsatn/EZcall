package app.ezcall.receiver

import org.junit.Test
import org.junit.Assert.*

class CallPreferencesTest {
    @Test fun batteryStepsPreserveExistingDefaults() {
        assertEquals(0, batteryAlertStep(1, -1))
        assertEquals(1, batteryAlertStep(15, 0))
        assertEquals(2, batteryAlertStep(10, 0))
        assertEquals(listOf(0, 1, 1, 2, 3), listOf(26, 25, 21, 20, 15).map { batteryAlertStep(it, 25) })
    }

    @Test fun legacyPageKeepsKnownSubscription() {
        val known = ReceivedSms("m1", "12345678", "text", 20, "in", sim = 7)
        val old = known.copy(row = 2L, sim = null)
        assertEquals(7, mergeSms(listOf(old), listOf(known)).single().sim)
        assertEquals(7, mergeSms(listOf(known), listOf(old)).single().sim)
    }

    @Test fun latestIncomingLineWinsEvenAfterSending() {
        fun message(time: Long, line: Int, direction: String = "in") =
            ReceivedSms("$time", "12345678", "text", time, direction, sim = line)
        val data = ReceiverData(messages = listOf(message(3, 5, "out"), message(1, 5), message(2, 6)))
        assertEquals(6, data.replyLine("12345678"))
        assertNull(data.replyLine("98765432"))
    }
}
