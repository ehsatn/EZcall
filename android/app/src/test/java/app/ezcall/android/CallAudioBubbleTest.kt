package app.ezcall.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioBubbleTest {
    @Test fun onlyANewRingShowsTheFullButtonAndAnOngoingCallReturnsDocked() {
        val session = CallAudioBubbleSession()
        assertFalse(session.shouldPrompt("outgoing", ringing = false))
        assertTrue(session.shouldPrompt("incoming", ringing = true))
        session.shown("incoming")

        assertFalse(session.shouldPrompt("incoming", ringing = true))
        assertFalse(session.shouldPrompt("incoming", ringing = false))
        assertTrue(session.shouldPrompt("next", ringing = true))
    }
}
