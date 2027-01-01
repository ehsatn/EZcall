package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class SenderAudioRegressionTest {
    @Test fun wirelessShellProbesAreLimitedToReportedBuilds() {
        for ((sdk, model, build) in listOf(
            Triple(33, "SM-A325F", "A325FXXSCDYB2"),
            Triple(33, "SM-A013G", "eng.hyper.20221229.021052"),
            Triple(34, "SM-A045F", "A045FXXSGEZH2")
        )) {
            assertTrue(A22CallAudio.wireless(sdk, model, build))
            assertFalse(A22CallAudio.wireless(sdk, model, build + "x"))
            assertFalse(A22CallAudio.wireless(sdk + 1, model, build))
        }
        assertFalse(A22CallAudio.wireless(33, "SM-A226B", "A226BXXSBDZC3"))
        assertFalse(Samsung13Recorder.canProbe(true, 1, 0, false))
        assertFalse(SimPath.TX.acceptsOutput(1, 7, 7, false))
    }

    @Test fun legacyRecorderFallbacksDoNotCrossFirmware() {
        val galaxy = SenderFirmware.profile("SM-A307FN", "A307FNXXS4CWH1")
        val note = SenderFirmware.profile("Redmi Note 9S", "V14.0.3.0.SJWMIXM")
        assertTrue(galaxy.retryRecorderPort(30))
        assertFalse(galaxy.retryRecorderPort(31))
        assertTrue(note.pinLegacyInput(31))
        assertFalse(note.pinLegacyInput(30))
        assertFalse(note.retryRecorderPort(31))
    }

    @Test fun keepSecondRecorderOutOfOrdinaryCallsOnly() {
        for (fw in SenderFirmware.entries) {
            assertFalse(fw.skipPassiveMonitor(true))
            assertEquals(fw in listOf(SenderFirmware.POCO_X6_AUDIO, SenderFirmware.REALME_3636_AUDIO),
                fw.skipPassiveMonitor(false))
        }
    }

    @Test fun edgeTriesGattWithoutOverridingManualPreference() {
        val edge = SenderFirmware.profile("motorola edge 40 neo", "4aaeba-0525d")
        val paths = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        assertEquals(CallMedia.GATT, edge.calibrationPaths(CallMediaPreference.HYBRID, paths, false, false).first())
        assertEquals(CallMedia.COC, edge.calibrationPaths(CallMediaPreference.COC, paths, false, false).first())
        assertEquals(listOf(CallMedia.WIFI), edge.calibrationPaths(CallMediaPreference.HYBRID,
            listOf(CallMedia.WIFI), false, false))
    }

    @Test fun alternateRoutesAreLimitedToTheirOwnBuilds() {
        val note = SenderFirmware.profile("2502FRA65G", "OS4.0.1.0.XFOMIXM")
        assertTrue(note.supportsLiveTest && note.supportsPath(SimPath.CALL_RX, 37))
        val eleven = SenderFirmware.profile("2201117SY", "V816.0.9.0.TKEMIXM")
        assertTrue(eleven.supportsLiveTest && eleven.supportsAndroid13Tx(33))
        assertFalse(eleven.supportsAndroid13Tx(34))
        val moto = SenderFirmware.profile("Moto Z (2)", "10b08cba49")
        assertEquals(listOf(16000, 8000, 48000), moto.systemUplinkRates(SimPath.SYSTEM))
        assertEquals(TelephonyPcm.rates, moto.systemUplinkRates(SimPath.TX))
    }
}
