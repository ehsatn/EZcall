package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverStartupTest {
    @Test
    fun foregroundFailureClassificationStopsOnlyForBackgroundRestriction() {
        assertEquals(ForegroundErrorKind.NOT_ALLOWED,
            classifyForegroundError(31, notAllowed = true, security = true, illegalState = true, illegalArgument = false))
        assertEquals(ForegroundErrorKind.RETRY_NARROWER,
            classifyForegroundError(35, notAllowed = false, security = true, illegalState = false, illegalArgument = false))
        assertEquals(ForegroundErrorKind.RETRY_NARROWER,
            classifyForegroundError(35, notAllowed = false, security = false, illegalState = true, illegalArgument = false))
        assertEquals(ForegroundErrorKind.RETRY_NARROWER,
            classifyForegroundError(29, notAllowed = false, security = false, illegalState = false, illegalArgument = true))
        assertEquals(ForegroundErrorKind.FATAL,
            classifyForegroundError(35, notAllowed = false, security = false, illegalState = false, illegalArgument = false))
    }

    @Test
    fun internalDialRequestsAreSingleUse() {
        val requests = DialRequests()
        assertNull(requests.take())
        requests.offer("09121234567", "Contact")
        assertEquals("09121234567" to "Contact", requests.take())
        assertNull(requests.take())
    }

    @Test
    fun relayStopNoticesAreMappedToLocalizedResources() {
        listOf(
            "Relay stopped because Android blocked it from starting in the background. Open Receiver to start it again.",
            "Relay stopped because Nearby devices permission is required.",
            "Relay stopped because location access is needed to scan for the sending phone.",
            "Relay stopped because its notification could not be shown. Check notification settings.",
            "Relay stopped because saved data could not be opened on this phone.",
        ).forEach { assertTrue(it, it in receiverNoticeResources) }
    }
}
