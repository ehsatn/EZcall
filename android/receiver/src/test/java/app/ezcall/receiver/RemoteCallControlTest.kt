package app.ezcall.receiver

import org.junit.Assert.*
import org.junit.Test

class RemoteCallControlTest {
    private fun call(id: String, state: String, owner: String, take: Boolean = false) =
        ReceivedCall(id, "", 1, state, control = RemoteCallControl(owner, true, take, true), sim = 3)

    @Test fun callWaitingWinsWithoutDiscardingOwnedOrHeldCalls() {
        val held = call("held", "held", "receiver")
        val active = call("active", "active", "receiver")
        val waiting = call("waiting", "ringing", "sender")
        val handset = call("handset", "active", "sender", take = true)
        val otherReceiver = call("other", "active", "other")
        assertEquals(waiting, listOf(held, active, waiting, handset, otherReceiver).foregroundCall())
        assertEquals(active, listOf(held, active, handset, otherReceiver).foregroundCall())
        assertEquals(held, listOf(held, handset, otherReceiver).foregroundCall())
        assertEquals(handset, listOf(otherReceiver, handset).foregroundCall())
        assertNull(listOf(otherReceiver).foregroundCall())
    }

    @Test fun audioOffersOnlyBelongToAnActiveOrDialingControlledCall() {
        val active = call("call", "active", "receiver")
        assertTrue(active.acceptsAudio())
        assertTrue(active.copy(state = "dialing").acceptsAudio())
        assertFalse(active.copy(state = "held").acceptsAudio())
        assertFalse(active.copy(state = "ended").acceptsAudio())
        assertFalse(active.copy(state = "ringing").acceptsAudio())
        assertFalse(call("call", "active", "sender", take = true).acceptsAudio())
        assertFalse(call("call", "active", "other").acceptsAudio())
        assertTrue(active.copy(control = null).acceptsAudio())
        assertFalse(active.copy(control = null, controlOffered = false).acceptsAudio())
    }

    @Test fun earlyAudioIsHeldOnlyForAnIncomingCallBeingAnsweredHere() {
        val ringing = call("incoming", "ringing", "sender")
        assertTrue(ringing.waitsForAnswerAudio("call_answer"))
        assertFalse(ringing.acceptsAudio())
        assertFalse(ringing.waitsForAnswerAudio(null))
        assertFalse(ringing.waitsForAnswerAudio("call_end"))
        assertFalse(ringing.copy(controlOffered = false).waitsForAnswerAudio("call_answer"))
        assertFalse(call("incoming", "ringing", "other").waitsForAnswerAudio("call_answer"))
        val active = call("incoming", "active", "receiver")
        assertFalse(active.waitsForAnswerAudio("call_answer"))
        assertTrue(active.acceptsAudio())
    }
}
