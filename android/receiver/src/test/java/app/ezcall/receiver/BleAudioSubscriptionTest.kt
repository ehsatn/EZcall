package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAudioSubscriptionTest {
    @Test fun defaultMtuKeepsTheSubscriptionAvailableForLateNegotiation() {
        val subscription = BleAudioSubscription("audio")
        val attempts = mutableListOf<String>()
        val submit: (String) -> Boolean = { attempts += it; true }

        assertFalse(subscription.start(20, submit))
        assertTrue(attempts.isEmpty())
        assertTrue(subscription.start(290, submit))
        assertTrue(subscription.inFlight)
        assertFalse(subscription.start(290, submit))
        assertTrue(subscription.complete())
        assertFalse(subscription.complete())
        assertFalse(subscription.start(290, submit))
        assertEquals(listOf("audio"), attempts)
    }

    @Test fun rejectedAudioWriteLeavesTheGattQueueAvailable() {
        val subscription = BleAudioSubscription("audio")
        assertFalse(subscription.start(290) { false })
        assertFalse(subscription.inFlight)
        assertFalse(subscription.start(290) { error("Repeated descriptor attempt") })
    }
}
