package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallActionTest {
    @Test fun notificationActionRequiresTheCurrentAlertAndNoPendingCallCommand() {
        assertTrue(isCurrentCallNotification("call-a", "call-a", pending = false))
        assertFalse(isCurrentCallNotification("call-a", "call-b", pending = false))
        assertFalse(isCurrentCallNotification("call-a", null, pending = false))
        assertFalse(isCurrentCallNotification(null, null, pending = false))
        assertFalse(isCurrentCallNotification("call-a", "call-a", pending = true))
    }

    @Test fun recoverySendsTheQueuedEndInsteadOfResumingTheSameCall() {
        val recovery = ReceiverCallRecovery("call-a", deadline = 100)
        assertEquals("call_resume", recovery.nextCommand(97))
        assertFalse(recovery.queueEnd("call-b", 97))
        assertTrue(recovery.queueEnd("call-a", 98))
        assertEquals("call_end", recovery.nextCommand(98))
        recovery.requested = true
        assertFalse(recovery.queueEnd("call-a", 99))
        assertNull(recovery.nextCommand(99))
        recovery.requested = false
        assertEquals("call_end", recovery.nextCommand(99))
        assertNull(recovery.nextCommand(100))
    }

    @Test fun quickEndHidesOnlyLateDialingUpdatesForTheCanceledCall() {
        val end = CallAction("outgoing", "call_end", 0, quickEnd = true)
        assertTrue(end.hides("outgoing", "dialing"))
        assertFalse(end.hides("outgoing", "active"))
        assertFalse(end.hides("other", "dialing"))
        assertTrue(end.accepts("outgoing", "ended"))
    }

    @Test fun persistentRecoveryContinuesWithoutReplayingAnExpiredEnd() {
        val recovery = ReceiverCallRecovery("call-a", deadline = 100, persistent = true)
        assertEquals("call_resume", recovery.nextCommand(101))
        assertTrue(recovery.queueEnd("call-a", 101))
        assertEquals("call_end", recovery.nextCommand(102))
        assertNull(recovery.nextCommand(101 + ReceiverCallRecovery.WINDOW_MS))
    }

    @Test fun onlyAnUnendedPersistentRecoveryPermitsWifiForTheSameCall() {
        val recovery = ReceiverCallRecovery("call-a", deadline = 100, persistent = true)
        assertTrue(recovery.permitsRetainedWifi("call-a"))
        assertFalse(recovery.permitsRetainedWifi("call-b"))
        assertFalse(ReceiverCallRecovery("call-a", deadline = 100).permitsRetainedWifi("call-a"))
        assertTrue(recovery.queueEnd("call-a", 101))
        assertFalse(recovery.permitsRetainedWifi("call-a"))
    }

    @Test fun dialingConfirmsTheOutgoingRequestButNotAnAnswerOrHangup() {
        assertTrue(CallAction("test", "call_dial", 0).accepts("test", "dialing"))
        assertFalse(CallAction("test", "call_answer", 0).accepts("test", "dialing"))
        assertFalse(CallAction("test", "call_end", 0).accepts("test", "dialing"))
    }

    @Test fun activeUpdatesConfirmAnswerButDoNotConfirmHangupForTheSameCall() {
        val answer = CallAction("test", "call_answer", 0)
        val end = CallAction("test", "call_end", 10_000)

        assertTrue(answer.accepts("test", "active"))
        assertFalse(end.accepts("test", "active"))
        assertFalse(end.accepts("other", "ended"))
        assertTrue(end.accepts("test", "ended"))
    }
}
