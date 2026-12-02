package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsSendReceiptsTest {
    @Test fun schedulingHasABoundedFutureWindow() {
        val now = 1_800_000_000_000L
        val last = now + 30L * 24 * 60 * 60 * 1_000
        assertFalse(SenderSmsOutbox.validScheduleTime(now + 4_999, now))
        assertTrue(SenderSmsOutbox.validScheduleTime(now + 5_000, now))
        assertTrue(SenderSmsOutbox.validScheduleTime(last, now))
        assertFalse(SenderSmsOutbox.validScheduleTime(last + 1, now))
    }

    @Test fun lookupDistinguishesSuccessFailureAndMissingReceipt() {
        val receipts = SmsSendReceipts()
        receipts.record("original", null)
        receipts.record("other", "failed")
        assertEquals(SmsSendReceipts.Receipt(null), receipts["original"])
        assertEquals(SmsSendReceipts.Receipt(null), receipts["ORIGINAL"])
        assertEquals(SmsSendReceipts.Receipt("failed"), receipts["other"])
        assertNull(receipts["never-submitted"])
    }

    @Test fun multipartIgnoresDuplicateAndInvalidCallbacksAndKeepsAnyFailure() {
        val parts = SmsParts.waiting(3)
        assertTrue(parts.record(2, false))
        assertFalse(parts.record(2, true))
        assertFalse(parts.record(3, true))
        assertFalse(parts.record(-1, true))
        assertTrue(parts.record(0, true))
        assertEquals(2, parts.remaining)
        val resumed = SmsParts(parts.remaining, parts.failed)
        assertTrue(resumed.record(1, true))
        assertEquals(0, resumed.remaining)
        assertTrue(resumed.failed)
    }
}
