package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class CallOwnershipTest {
    @Test fun losingAReceiverCanRetainOnlyItsRecoverableCall() {
        val calls = CallOwnership()
        calls.claim("active", "receiver-a")
        calls.claim("held", "receiver-a")
        calls.claim("waiting", "receiver-b")

        assertTrue(calls.releaseReceiver("receiver-a", except = "active"))
        assertEquals("receiver-a", calls.receiver("active"))
        assertNull(calls.receiver("held"))
        assertEquals("receiver-b", calls.receiver("waiting"))
        assertFalse(calls.releaseReceiver("receiver-a", except = "active"))
        assertTrue(calls.releaseReceiver("receiver-a"))
        assertNull(calls.receiver("active"))
    }

    @Test fun onlyOwnerCanReleaseAndCallsAreIndependent() {
        val calls = CallOwnership()
        assertNull(calls.receiver("active"))
        assertTrue(calls.claim("active", "receiver-a"))
        assertTrue(calls.claim("active", "receiver-a"))
        assertFalse(calls.claim("active", "receiver-b"))
        assertFalse(calls.release("active", "receiver-b"))
        assertTrue(calls.claim("waiting", "receiver-b"))
        assertTrue(calls.release("active", "receiver-a"))
        assertTrue(calls.claim("active", "receiver-b"))
        calls.end("active")
        assertNull(calls.receiver("active"))
        assertEquals("receiver-b", calls.receiver("waiting"))
    }
}
