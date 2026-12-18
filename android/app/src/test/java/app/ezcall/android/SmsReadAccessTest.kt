package app.ezcall.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsReadAccessTest {
    @Test fun defaultSmsAppMirrorsUnlessExplicitlyDisabled() {
        assertTrue(SenderSmsInbox.mirrorSmsRead(null, defaultSmsApp = true))
        assertFalse(SenderSmsInbox.mirrorSmsRead(false, defaultSmsApp = true))
    }

    @Test fun privilegedReadMirroringMustBeExplicitlyEnabled() {
        assertFalse(SenderSmsInbox.mirrorSmsRead(null, defaultSmsApp = false))
        assertTrue(SenderSmsInbox.mirrorSmsRead(true, defaultSmsApp = false))
        assertTrue(SenderSmsInbox.mirrorSmsRead(true, defaultSmsApp = true))
    }
}
