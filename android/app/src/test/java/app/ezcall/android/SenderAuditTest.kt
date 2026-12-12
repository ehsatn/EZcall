package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class SenderAuditTest {
    @Test fun theFirstSubscriptionRetainsTheLegacyDigestAndOtherLinesGetStableVariants() {
        val legacy = "a".repeat(64)
        val second = smsSubscriptionID(legacy, sim = 2, primarySim = 1)
        assertEquals(legacy, smsSubscriptionID(legacy, sim = 1, primarySim = 1))
        assertTrue(second.matches(Regex("[a-f0-9]{64}")))
        assertNotEquals(legacy, second)
        assertNotEquals(second, smsSubscriptionID(legacy, sim = 3, primarySim = 1))
        assertEquals(second, smsSubscriptionID(legacy, sim = 2, primarySim = 1))
    }
}
