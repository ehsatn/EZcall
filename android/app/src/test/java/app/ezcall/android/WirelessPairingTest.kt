package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessPairingTest {
    @Test fun returningFromSettingsOnlyResumesAnIdlePairedWirelessSetup() {
        val wireless = CallAudio.Setup.Method.WIRELESS
        assertTrue(canResumeWirelessAudio(true, true, wireless, null, false))
        assertFalse(canResumeWirelessAudio(false, true, wireless, null, false))
        assertFalse(canResumeWirelessAudio(true, false, wireless, null, false))
        assertFalse(canResumeWirelessAudio(true, true, wireless, null, true))
        assertFalse(canResumeWirelessAudio(true, true, wireless, CallAudio.Status.TWO_WAY, false))
        assertFalse(canResumeWirelessAudio(true, true, CallAudio.Setup.Method.USB, null, false))
    }

    @Test fun manualEntryAcceptsLocalizedDigitsAndOnlyAPairingPort() {
        assertEquals("012345" to 37811, WirelessPairing.manualEntry("۰۱۲۳۴۵", "۳۷۸۱۱"))
        assertEquals("012345" to null, WirelessPairing.manualEntry("٠١٢٣٤٥", ""))
        assertNull(WirelessPairing.manualEntry("123456", "1023"))
        assertNull(WirelessPairing.manualEntry("123456", "65536"))
        assertNull(WirelessPairing.manualEntry("123456:1234", ""))
    }

    @Test fun timingOutFinishesTheBroadcastAndDiscardsALatePairingResult() {
        val events = mutableListOf<String>()
        val attempt = WirelessPairing.PairingAttempt(8_000) { events.add("finished") }
        assertTrue(attempt.isLive(7_999))
        assertFalse(attempt.isLive(8_000))
        attempt.finish { events.add("prompt") }
        assertFalse(attempt.isLive(7_999))
        attempt.finish { events.add("paired") }
        assertEquals(listOf("prompt", "finished"), events)
    }

    @Test fun refusedManualPortPointsToTheConnectionScreenAndKeepsIdentityErrorsDistinct() {
        val refused = LocalAdb.ConnectFailed()
        assertEquals(AudioSetupDiagnostics.Failure.WIRELESS_DISABLED,
            AudioSetupDiagnostics.classify(LocalAdb.WirelessDisabled()))
        assertEquals(R.string.s_wireless_resume, wirelessAudioSetupError(LocalAdb.WirelessDisabled(), false))
        assertEquals(R.string.s_audio_port_missing,
            wirelessAudioSetupError(LocalAdb.PortNotFound(), manualPort = false))
        assertEquals(R.string.s_audio_port_help, wirelessAudioSetupError(refused, manualPort = true))
        assertEquals(R.string.s_audio_failure, wirelessAudioSetupError(refused, manualPort = false))
        assertEquals(R.string.s_audio_unverified,
            wirelessAudioSetupError(AdbIdentity.Unverified(), manualPort = true))
    }

    @Test fun parsesOnlyPairingCodesAndOptionalPorts() {
        assertEquals("012345" to null, WirelessPairing.parse(" ۰۱۲۳۴۵ "))
        assertEquals("012345" to 37811, WirelessPairing.parse("012345:37811"))
        assertNull(WirelessPairing.parse("12345"))
        assertNull(WirelessPairing.parse("123456:65536"))
        assertNull(WirelessPairing.parse("123456:192.168.1.2:37811"))
    }
}
