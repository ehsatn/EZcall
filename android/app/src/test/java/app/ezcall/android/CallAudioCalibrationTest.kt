package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioCalibrationTest {
    @Test fun a05Dzl1KeepsNormalAndTestsIsolatedModemOutputsOnlyOnTheReportedBuild() {
        val model = "SM-A055F"
        val build = "A055FXXSKDZL1"
        val fw = SenderFirmware.profile(model, build)
        assertEquals(SenderFirmware.GALAXY_A05_DZL1_AUDIO, fw)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile(model, "${build}_other"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A057F", build))
        assertFalse(SenderFirmware.profile(model, "A055FXXUJDZJ1").supportsAndroid15Tx(35))
        assertTrue(fw.supportsLiveTest)
        assertFalse(fw.supportsLiveMicTrial)
        assertFalse(fw.keepsHandsetMicState(redirect = false))
        assertFalse(fw.minimumVolumeByDefault)
        assertEquals(3, fw.normalUplinkExtraFrames)
        assertFalse(fw.allowsPairedDownlink(CallMedia.COC))
        assertTrue(fw.allowsPairedDownlink(CallMedia.GATT))
        val plan = CallAudioRoute.initial("call", false, model, build, rememberedNormal = false)
        assertTrue(plan.normal)
        assertFalse(plan.canSwitch)
        assertFalse(CallAudioRoute.initial("call", false, model, build, manualNormal = false).normal)
        val rates = listOf(SimPath.TX_16, SimPath.TX_8, SimPath.TX_48)
        for (rate in rates) {
            assertTrue(fw.supportsPath(rate, 35))
            assertFalse(fw.supportsPath(rate, 34))
            assertFalse(fw.supportsPath(rate, 36))
        }
        val media = listOf(CallMedia.COC, CallMedia.GATT)
        val candidates = CallAudioCalibration.candidates(media, false, !fw.automaticNormalOnly)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", liveConversation = live, guidedNumber = !live)
            test.bind("call", candidates, testPorts = true, autoMinimum = true, android15Tx = fw.supportsAndroid15Tx(35))
            for (link in media) {
                val base = CallAudioCalibration.Route(true, link)
                val direct = rates.map { base.copy(method = HandsetMethod.MUTE, sim = it) }
                for (route in listOf(direct[0], base.copy(method = HandsetMethod.LOW), direct[1], direct[2], base)) {
                    assertEquals(route, test.route)
                    assertEquals(route, CallAudioCalibration.decode(route.encode()))
                    test.advance()
                }
            }
            assertFalse(test.running)
        }
    }

    @Test fun pl2TargetsOnlyTheReportedRomAndKeepsSystemCaptureAtEachTxRate() {
        val fw = SenderFirmware.profile("Nokia 6.1", "bb9b385075")
        assertEquals(SenderFirmware.NOKIA_61_PL2_AUDIO, fw)
        assertTrue(fw.supportsLiveTest)
        assertTrue(fw.supportsLiveMicTrial)
        assertFalse(fw.minimumVolumeByDefault)
        assertFalse(fw.supportsPath(SimPath.CALL_RX, 35))
        assertFalse(SenderFirmware.profile("Nokia 6.1", "bb9b385076").supportsAndroid15Tx(35))
        assertFalse(SenderFirmware.profile("Nokia 6.1 Plus", "bb9b385075").supportsAndroid15Tx(35))
        val tx = listOf(SimPath.TX_16, SimPath.TX_8, SimPath.TX_48)
        for (path in tx) {
            assertTrue(fw.supportsPath(path, 35))
            assertFalse(fw.supportsPath(path, 34))
            assertFalse(fw.supportsPath(path, 36))
            assertFalse(path.rx)
            assertTrue(path.tx)
        }
        val media = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        val routes = CallAudioCalibration.candidates(media, false, true)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", liveConversation = live, guidedNumber = !live)
            test.bind("call", routes, testPorts = true, autoMinimum = true, android15Tx = fw.supportsAndroid15Tx(35))
            for (link in media) {
                val base = CallAudioCalibration.Route(true, link)
                val direct = tx.map { base.copy(method = HandsetMethod.MUTE, sim = it) }
                val expected = listOf(direct[0], base.copy(method = HandsetMethod.LOW)) +
                    direct.drop(1) + routes.filter { it.media == link }
                for (route in expected) {
                    assertEquals(route, test.route)
                    if (route.sim == SimPath.TX_16) test.retryNumberOnce()
                    test.advance()
                }
            }
            assertFalse(test.running)
        }
    }

    @Test fun pl2SavesOnlyTheSelectedRateAndNeverPersistsAnOpenMicTrial() {
        val test = CallAudioCalibration()
        val base = CallAudioCalibration.Route(true, CallMedia.GATT)
        fun bind() = test.bind("call", listOf(base), testPorts = true, autoMinimum = true, android15Tx = true)
        test.arm("receiver", liveConversation = true)
        bind()
        test.advance()
        test.advance()
        test.active("call", 0, attempt = 3, readiness = 1)
        val saved = test.saveLive(test.liveStep!!)!!
        assertEquals(base.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_8), saved)
        assertEquals(saved, CallAudioCalibration.decode(saved.encode()))
        assertEquals(SimPath.SYSTEM, saved.simFor(true, CallMedia.WIFI))
        test.arm("receiver", liveConversation = true, micTrial = true)
        bind()
        assertEquals(base, test.route)
        test.active("call", 0, attempt = 1, readiness = 1)
        assertFalse(test.liveStep!!.hasNext)
        assertNull(test.saveLive(test.liveStep!!))
        test.arm("receiver", guidedNumber = true, minimumVolume = true)
        bind()
        assertEquals(base.copy(method = HandsetMethod.LOW), test.route)
        test.advance()
        assertFalse(test.running)
    }

    @Test fun oceanTriesMinimumThenEachNarrowerRateOnTheSameLink() {
        val fw = SenderFirmware.profile("2303CRA44A", "OS2.0.215.0.VHZMIXM")
        assertTrue(fw.supportsLiveMinimumVolume)
        assertEquals(16000, SimPath.TX_16.fixedTxHz)
        for (sim in listOf(SimPath.TX_16, SimPath.TX_8, SimPath.CALL_RX)) {
            assertTrue(fw.supportsPath(sim, 35))
            assertFalse(fw.supportsPath(sim, 33))
            assertFalse(SenderFirmware.STANDARD.supportsPath(sim, 35))
        }
        val paths = listOf(CallMedia.COC, CallMedia.GATT)
        val routes = CallAudioCalibration.candidates(paths, false, true)
        for (live in listOf(true, false)) {
            val test = CallAudioCalibration()
            test.arm("receiver", liveConversation = live, guidedNumber = !live)
            test.bind("call", routes, testPorts = true, liveCallSource = fw.supportsPath(SimPath.CALL_RX, 35),
                autoMinimum = true, redmiTx = fw.supportsPath(SimPath.TX_16, 35))
            val attempts = mutableListOf<CallAudioCalibration.Route>()
            while (test.running) {
                attempts.add(test.route!!)
                test.advance()
            }
            if (!live) assertFalse(attempts.any { it.sim == SimPath.CALL_RX })
            for (path in paths) {
                val link = attempts.filter { it.media == path }
                val lowFirst = live && path == CallMedia.COC
                assertEquals(if (live) SimPath.CALL_RX else SimPath.SYSTEM, link[if (lowFirst) 1 else 0].sim)
                assertEquals(1, link.count { it.method == HandsetMethod.LOW })
                val low = CallAudioCalibration.Route(true, path, HandsetMethod.LOW)
                assertEquals(low, link[if (lowFirst) 0 else 1])
                assertEquals(low.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_16), link[2])
                assertEquals(low.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_8), link[3])
            }
        }
    }

    @Test fun minimumPrecedesNumberRetryAndCannotBypassSpokenVerification() {
        val test = CallAudioCalibration()
        val route = CallAudioCalibration.Route(true, CallMedia.GATT)
        test.arm("receiver", guidedNumber = true)
        test.bind("call", listOf(route), internet = true, autoMinimum = true)
        assertEquals(route, test.route)
        assertTrue(test.minimumNext)
        test.retryNumberOnce()
        test.advance()
        val low = route.copy(method = HandsetMethod.LOW, internet = true)
        assertEquals(low, test.route)
        assertEquals(HandsetMethod.DEFAULT, low.methodFor(true, CallMedia.GATT))
        assertEquals(low, CallAudioCalibration.decode(low.encode()))
        val probe = GuidedNumber(ByteArray(GuidedNumber.BANK_BYTES), 0, 7)
        test.active("call", 0, probe)
        assertNull(test.manualProbe)
        assertNull(test.saveManually(probe))
        assertNull(test.confirm())
        test.advance()
        assertFalse(test.running)
    }

    @Test fun liveMinimumUsesCurrentStepOnlyAndDoesNotExtendDedicatedTests() {
        val test = CallAudioCalibration()
        val route = CallAudioCalibration.Route(true, CallMedia.COC)
        val low = route.copy(method = HandsetMethod.LOW)
        fun start(mic: Boolean = false, minimum: Boolean = false) {
            test.arm("receiver", liveConversation = true, micTrial = mic, minimumVolume = minimum)
            test.bind("call", listOf(route), android13Tx = true, autoMinimum = true)
            test.active("call", 0, attempt = 1, readiness = 1)
        }
        start()
        val first = test.liveStep!!
        assertEquals(SimPath.TX_48, test.route?.sim)
        test.advance()
        test.active("call", 1, attempt = 2, readiness = 2)
        assertNull(test.saveLive(first))
        assertEquals(low, test.saveLive(test.liveStep!!))
        assertFalse(test.running)
        start(minimum = true)
        assertEquals(low, test.route)
        assertFalse(test.liveStep!!.hasNext)
        start(mic = true)
        assertEquals(route, test.route)
        assertFalse(test.liveStep!!.hasNext)
    }

    @Test fun a71Dxb1PinsEachDirectRateThenTriesTheIsolatedSystemTrack() {
        val firmware = SenderFirmware.profile("SM-A715F", "A715FXXSBDXB1")
        assertEquals(SenderFirmware.GALAXY_A71_AUDIO, firmware)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A715F", "A715FXXSBDXB2"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A715W", "A715FXXSBDXB1"))
        assertTrue(firmware.supportsAndroid13Tx(33))
        assertFalse(firmware.supportsAndroid13Tx(32))
        assertFalse(firmware.supportsAndroid13Tx(34))
        assertFalse(SenderFirmware.STANDARD.supportsAndroid13Tx(33))
        assertFalse(supportsHandsetAudioIsolation(33))
        assertEquals(listOf(8000, 16000, 48000), firmware.systemUplinkRates(SimPath.SYSTEM))
        assertFalse(firmware.allowsPairedDownlink(CallMedia.COC))
        assertTrue(firmware.supportsLiveTest)
        assertFalse(firmware.supportsLiveMicTrial)
        assertTrue(firmware.supportsPath(SimPath.TX_48, 33))
        assertFalse(firmware.supportsPath(SimPath.CALL_RX, 33))
        assertFalse(SenderFirmware.STANDARD.supportsPath(SimPath.TX_8, 33))
        assertEquals(48000, SimPath.TX_48.fixedTxHz)
        assertEquals(8000, SimPath.TX_8.fixedTxHz)
        assertEquals(listOf(48000, 16000, 8000), SenderFirmware.STANDARD.systemUplinkRates(SimPath.SYSTEM))

        val paths = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        val candidates = CallAudioCalibration.candidates(paths, normalFirst = false, redirect = false)
        val test = CallAudioCalibration()
        test.arm("receiver", guidedNumber = true)
        test.bind("call", candidates, android13Tx = firmware.supportsAndroid13Tx(33))
        for (path in paths) for (sim in listOf(SimPath.TX_48, SimPath.TX_8, SimPath.SYSTEM)) {
            val tx = CallAudioCalibration.Route(true, path, HandsetMethod.MUTE, sim)
            assertEquals(tx, test.route)
            val saved = CallAudioCalibration.decode(tx.encode())!!
            assertEquals(tx, saved)
            assertEquals(sim, saved.simFor(true, path))
            assertEquals(SimPath.SYSTEM, saved.simFor(false, path))
            assertNull(test.confirm())
            test.advance()
        }
        assertEquals(CallAudioCalibration.Phase.FAILED, test.phase)
        assertNull(test.route)
    }

    @Test fun a71LiveSelectionPreservesRateAndTransport() {
        val test = CallAudioCalibration()
        val route = CallAudioCalibration.Route(true, CallMedia.WIFI)
        test.arm("receiver")
        test.bind("call", listOf(route), android13Tx = true)
        assertEquals(route, test.route)
        test.advance()
        assertNull(test.route)
        test.arm("receiver", liveConversation = true)
        test.bind("call", listOf(route), android13Tx = true)
        assertEquals(SimPath.TX_48, test.route?.sim)
        test.advance()
        test.active("call", 0, attempt = 2, readiness = 1)
        val saved = test.saveLive(test.liveStep!!)!!
        assertEquals(route.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_8), saved)
        assertEquals(saved, CallAudioCalibration.decode(saved.encode()))
    }

    @Test fun nothingMixedCaptureIsLimitedToIsolatedLiveTestingAndManualSelection() {
        val firmware = SenderFirmware.profile("A142", "2612031127")
        assertTrue(firmware.supportsPath(SimPath.CALL_RX, 37))
        assertFalse(firmware.supportsPath(SimPath.TX_48, 37))
        assertFalse(SenderFirmware.STANDARD.supportsPath(SimPath.CALL_RX, 37))
        val test = CallAudioCalibration()
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.GATT), true, true)
        test.arm("receiver", liveConversation = true)
        test.bind("call", routes, testPorts = true, liveCallSource = true)
        val mixed = routes.first().copy(method = HandsetMethod.MUTE, sim = SimPath.CALL_RX)
        assertEquals(mixed, test.route)
        assertNull(test.confirm())
        test.active("call", 0, attempt = 1, readiness = 1)
        assertEquals(mixed, test.saveLive(test.liveStep!!))
        assertEquals(mixed, CallAudioCalibration.decode(mixed.encode()))
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, testPorts = true, liveCallSource = true)
        while (test.running) {
            assertFalse(test.route?.sim == SimPath.CALL_RX)
            test.advance()
        }
        test.arm("receiver", liveConversation = true, minimumVolume = true)
        test.bind("call", routes, testPorts = true, liveCallSource = true)
        assertEquals(routes.first().copy(method = HandsetMethod.LOW), test.route)
    }

    @Test fun nothingAvoidsRepeatedWaitsForAnUnreachableWifiPeer() {
        val firmware = SenderFirmware.profile("A142", "2612031127")
        val paths = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        for (live in listOf(false, true)) {
            assertEquals(listOf(CallMedia.GATT, CallMedia.COC),
                firmware.calibrationPaths(CallMediaPreference.HYBRID, paths, live, !live))
        }
        val selected = firmware.calibrationPaths(CallMediaPreference.WIFI, paths, true, false)
        assertEquals(CallMedia.WIFI, selected.first())
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true)
        test.bind("call", CallAudioCalibration.candidates(selected, true, true), testPorts = true, liveCallSource = true)
        test.skipUnreadyWifi("different")
        test.advance()
        assertEquals(CallMedia.WIFI, test.route?.media)
        test.skipUnreadyWifi("call")
        test.advance()
        assertEquals(CallMedia.COC, test.route?.media)
    }

    @Test fun redmiOceanCanCheckLiveBluetoothBeforeSavingAndStillSelectWifiManually() {
        val fw = SenderFirmware.profile("2303CRA44A", "OS2.0.215.0.VHZMIXM")
        assertTrue(fw.supportsLiveTest)
        assertFalse(fw.supportsLiveMicTrial)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("2303CRA44A", "OS2.0.216.0.VHZMIXM"))
        val bt = listOf(CallMedia.COC, CallMedia.GATT)
        val all = bt + CallMedia.WIFI
        val hybrid = CallMediaPreference.HYBRID
        assertEquals(bt, fw.calibrationPaths(hybrid, all, live = false, guided = true))
        assertEquals(all, fw.calibrationPaths(hybrid, all, live = false, guided = false))
        assertEquals(listOf(CallMedia.WIFI), fw.calibrationPaths(hybrid, listOf(CallMedia.WIFI), true, false))
        assertEquals(CallMedia.WIFI, fw.calibrationPaths(CallMediaPreference.WIFI, all, true, false).first())
        val paths = fw.calibrationPaths(hybrid, all, live = true, guided = false)
        assertEquals(bt, paths)
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true)
        test.bind("call", CallAudioCalibration.candidates(paths, true, true), testPorts = true)
        assertNull(test.confirm())
        test.active("call", 0, attempt = 1, readiness = 1)
        assertEquals(CallAudioCalibration.Route(true, CallMedia.COC), test.saveLive(test.liveStep!!))
    }

    @Test fun a14Dzk1KeepsGuidedTxButChecksMixedCaptureFirstInLiveCalls() {
        val firmware = SenderFirmware.profile("SM-A145P", "A145PXXSFDZK1")
        assertTrue(firmware.supportsLiveTest)
        assertFalse(firmware.supportsLiveMicTrial)
        assertTrue(firmware.supportsLiveMinimumVolume)
        assertFalse(SenderFirmware.STANDARD.supportsLiveMinimumVolume)
        assertTrue(firmware.supportsPath(SimPath.CALL_RX, 35))
        assertFalse(firmware.supportsPath(SimPath.CALL_RX, 33))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A145P", "A145PXXSFDZK2"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A145F", "A145PXXSFDZK1"))
        assertDirectTransmitFirst(firmware)
        val test = CallAudioCalibration()
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI), false, true)
        fun bind() = test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
            liveCallSource = firmware.supportsPath(SimPath.CALL_RX, 35))
        val normal = CallAudioCalibration.Route(true, CallMedia.COC)
        val mixed = normal.copy(method = HandsetMethod.MUTE, sim = SimPath.CALL_RX)
        test.arm("receiver", liveConversation = true)
        bind()
        assertEquals(mixed, test.route)
        test.active("call", 0, attempt = 1, readiness = 1)
        val saved = test.saveLive(test.liveStep!!)!!
        assertEquals(mixed, saved)
        assertEquals(saved, CallAudioCalibration.decode(saved.encode()))
        test.arm("receiver", liveConversation = true)
        bind()
        test.advance()
        assertEquals(normal, test.route)
        test.arm("receiver", liveConversation = true, minimumVolume = true)
        bind()
        assertEquals(normal.copy(method = HandsetMethod.LOW), test.route)
        test.arm("receiver", guidedNumber = true)
        bind()
        assertEquals(SimPath.TX, test.route?.sim)
        while (test.running) {
            assertFalse(test.route?.sim == SimPath.CALL_RX)
            test.advance()
        }
    }

    @Test fun liveMicTrialIsLimitedToOptInDiagnosticBuilds() {
        assertTrue(SenderFirmware.profile("M2007J3SG", "5b283f610a").supportsLiveMicTrial)
        assertTrue(SenderFirmware.profile("A142", "2612031127").supportsLiveMicTrial)
        assertFalse(SenderFirmware.profile("M2007J3SG", "5b283f610b").supportsLiveMicTrial)
        assertFalse(SenderFirmware.profile("SM-A736B", "A736BXXSCGZL5").supportsLiveMicTrial)
    }

    @Test fun nothingLiveMicIsOneTemporarySystemRouteAndCannotBeSaved() {
        val test = CallAudioCalibration()
        val paths = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), false, true)
        test.arm("receiver", liveConversation = true, micTrial = true)
        test.bind("call", paths, testPorts = true)
        assertTrue(test.micTrial)
        assertEquals(CallAudioCalibration.Route(true, CallMedia.GATT), test.route)
        test.active("call", 0, attempt = 1, readiness = 1)
        val step = test.liveStep!!
        assertFalse(step.hasNext)
        assertNull(test.saveLive(step))
        test.advance()
        assertFalse(test.running || test.micTrial)
        assertNull(test.route)
        test.arm("receiver", liveConversation = true)
        test.bind("next", paths, testPorts = true)
        assertFalse(test.micTrial)
        assertEquals(HandsetMethod.DEFAULT, test.route?.method)
    }

    @Test fun consentedLiveMinimumVolumeIsBoundToTestedTransport() {
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true, minimumVolume = true)
        test.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), false, true),
            testPorts = true)
        assertFalse(test.micTrial || test.guidedNumber)
        test.active("call", 0, attempt = 1, readiness = 1)
        val chosen = test.saveLive(test.liveStep!!)!!
        assertEquals(HandsetMethod.LOW, chosen.methodFor(true, CallMedia.GATT))
        assertEquals(HandsetMethod.DEFAULT, chosen.methodFor(true, CallMedia.COC))
        assertEquals(HandsetMethod.DEFAULT, chosen.methodFor(true, CallMedia.GATT, true))
        assertEquals(chosen, CallAudioCalibration.decode(chosen.encode()))
    }

    @Test fun nothingRxTriesNarrowerSystemInjectionWithFallbackOnlyOnReportedFirmware() {
        val device = SenderFirmware.profile("A142", "2612031127")
        assertEquals(listOf(16000, 48000, 8000), device.systemUplinkRates(SimPath.RX))
        assertEquals(TelephonyPcm.rates, device.systemUplinkRates(SimPath.SYSTEM))
        assertEquals(TelephonyPcm.rates, SenderFirmware.profile("A142", "2611121938").systemUplinkRates(SimPath.RX))
    }

    @Test fun liveConversationUsesRealAudioUntilTheCurrentMethodIsSaved() {
        val test = CallAudioCalibration()
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.COC), true, true)
        test.arm("receiver", liveConversation = true, guidedNumber = true, requireMic = true)
        assertTrue(test.accepts("receiver", true))
        assertFalse(test.accepts("other", true))
        assertFalse(test.accepts("receiver", false))
        test.bind("call", routes, testPorts = true)
        assertFalse(test.guidedNumber || test.requireMic || test.tonesOnly || test.micTrial)
        assertNull(test.guidedCall)
        assertNull(test.liveStep)
        test.active("call", 0, attempt = 1, readiness = 1)
        val first = test.progress()!!.liveStep!!
        assertTrue(first.hasNext)
        test.speak("call")
        assertFalse(test.played("call", 130_000))
        assertFalse(test.reached("call", 130_000))
        assertNull(test.confirm())
        assertEquals(routes.first(), test.route)
        test.advance()
        assertNull(test.saveLive(first))
        test.active("call", 140_000, attempt = 2, readiness = 1)
        val stale = test.liveStep!!
        test.active("call", 141_000, attempt = 2, readiness = 2)
        assertNull(test.saveLive(stale))
        val current = test.liveStep!!
        val rx = routes.first().copy(method = HandsetMethod.MUTE, sim = SimPath.RX)
        assertEquals(rx, test.saveLive(current))
        assertEquals(rx, CallAudioCalibration.decode(test.route!!.encode()))
        assertEquals(CallAudioCalibration.Outcome.MANUAL, test.progress()!!.finished.last().outcome)
        assertFalse(test.running || test.liveConversation || test.directionsVerified)
        assertNull(test.saveLive(current))
    }

    @Test fun nothingLiveModeHonorsCancellationAndDoesNotCarryIntoGuidedCalls() {
        assertTrue(SenderFirmware.profile("A142", "2612031127").supportsLiveTest)
        assertFalse(SenderFirmware.profile("SM-S908E", "S908EXXSEGZK5").supportsLiveTest)
        val test = CallAudioCalibration()
        test.arm("receiver", liveConversation = true)
        test.bind("call", listOf(CallAudioCalibration.Route(true, CallMedia.GATT)))
        test.active("call", 0, attempt = 1, readiness = 1)
        val step = test.liveStep!!
        assertFalse(step.hasNext)
        test.cancel()
        assertNull(test.saveLive(step))
        test.arm("receiver", guidedNumber = true)
        assertTrue(test.guidedNumber)
        assertFalse(test.liveConversation)
    }

    @Test fun a52sKeepsNormalCaptureAndTriesDirectTxBeforeRedirectOnReportedBuildOnly() {
        val firmware = SenderFirmware.profile("SM-A528B", "A528BXXSBGYI3")
        assertEquals(SenderFirmware.GALAXY_A52S_AUDIO, firmware)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A528B", "A528BXXSBGYI4"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A525F", "A528BXXSBGYI3"))
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.WIFI), false, true)
        val test = CallAudioCalibration()
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
            deferRedirect = firmware.deferRedirect)
        val attempts = generateSequence { test.route?.also { test.advance() } }.toList()
        assertEquals(CallAudioCalibration.Route(true, CallMedia.GATT, HandsetMethod.MUTE, SimPath.TX), attempts.first())
        assertEquals(SimPath.BOTH, attempts[1].sim)
        assertEquals(10, attempts.distinct().size)
        assertTrue(attempts.dropLast(2).all { it.normal })
        assertEquals(routes.filterNot { it.normal }, attempts.takeLast(2))
    }

    @Test fun a73Gzl5UsesDirectTxFirstInGuidedAndLiveTests() {
        val firmware = SenderFirmware.profile("SM-A736B", "A736BXXSCGZL5")
        assertTrue(firmware.supportsLiveTest)
        assertEquals(SenderFirmware.UPLINK_CALIBRATION, SenderFirmware.profile("SM-A736B", "A736BXXSCGZH1"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A736B", "A736BXXSCGZL6"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A736U", "A736BXXSCGZL5"))
        val media = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        val routes = CallAudioCalibration.candidates(media, normalFirst = false, redirect = true)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", guidedNumber = !live, liveConversation = live)
            test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
                deferRedirect = firmware.deferRedirect)
            val attempts = generateSequence { test.route?.also { test.advance() } }.toList()
            assertEquals(CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE, SimPath.TX), attempts.first())
            assertEquals(attempts.first().copy(sim = SimPath.BOTH), attempts[1])
            assertEquals(15, attempts.distinct().size)
            assertTrue(attempts.dropLast(3).all { it.normal })
            assertEquals(routes.filterNot { it.normal }, attempts.takeLast(3))
        }
    }

    @Test fun mi10TProTriesDirectTransmitOnlyOnReportedFirmware() {
        val firmware = SenderFirmware.profile("M2007J3SG", "5b283f610a")
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("M2007J3SG", "V14.0.4.0.SJDMIXM"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("M2007J3SY", "5b283f610a"))
        assertTrue(firmware.supportsLiveTest)
        assertEquals(listOf(16000, 48000, 8000), firmware.systemUplinkRates(SimPath.RX))
        assertEquals(TelephonyPcm.rates, firmware.systemUplinkRates(SimPath.SYSTEM))
        assertEquals(TelephonyPcm.rates, SenderFirmware.STANDARD.systemUplinkRates(SimPath.RX))
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), true, true,
            firmware.compareCalibrationModesPerTransport)
        for (live in listOf(false, true)) {
            val test = CallAudioCalibration()
            test.arm("receiver", guidedNumber = !live, liveConversation = live)
            test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx,
                earlyRx = firmware == SenderFirmware.XIAOMI_MI_10T_PRO_AUDIO)
            for (port in listOf(SimPath.TX, SimPath.RX, SimPath.BOTH)) {
                assertEquals(routes.first().copy(method = HandsetMethod.MUTE, sim = port), test.route)
                if (live && port == SimPath.RX) {
                    test.active("call", 0, attempt = 2, readiness = 1)
                    val saved = test.saveLive(test.liveStep!!)!!
                    assertEquals(SimPath.RX, CallAudioCalibration.decode(saved.encode())!!.sim)
                    break
                }
                test.advance()
            }
            if (!live) {
                assertEquals(routes.first(), test.route)
                test.advance()
                assertEquals(routes.first().copy(normal = false), test.route)
            }
        }
    }

    @Test fun silentS22TriesDirectTransmitBeforeTransportChangesWithSystemFallback() {
        val firmware = SenderFirmware.profile("SM-S908E", "S908EXXSEGZK5")
        assertEquals(SenderFirmware.GALAXY_S22_ULTRA_SILENT_UPLINK, firmware)
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-S908B", "S908EXXSEGZK5"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-S908E", "S908EXXSEGZK6"))
        assertDirectTransmitFirst(firmware)
    }

    private fun assertDirectTransmitFirst(firmware: SenderFirmware) {
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), true, true)
        val test = CallAudioCalibration()
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, testPorts = true, prioritizeTx = firmware.prioritizeTx)
        for (port in listOf(SimPath.TX, SimPath.BOTH)) {
            assertEquals(routes.first().copy(method = HandsetMethod.MUTE, sim = port), test.route)
            test.advance()
        }
        assertEquals(routes.first(), test.route)
        test.arm("receiver", guidedNumber = true)
        test.bind("call", routes, prioritizeTx = firmware.prioritizeTx)
        assertEquals(routes.first(), test.route)
    }

    @Test fun guidedMicTrialNeverRetriesOrSwitchesToAnotherPort() {
        val test = CallAudioCalibration()
        test.arm("receiver", micTrial = true, guidedNumber = true)
        test.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), false, true),
            testPorts = true, prioritizeTx = true)
        assertTrue(test.guidedNumber)
        assertTrue(test.micTrial)
        assertEquals(CallAudioCalibration.Route(true, CallMedia.COC), test.route)
        test.retryNumberOnce()
        test.advance()
        assertNull(test.route)
        assertFalse(test.micTrial)
    }

    @Test fun microphoneTrialIsLimitedToOneNormalAttemptAndRequiresFreshConsent() {
        val test = CallAudioCalibration()
        val normal = CallAudioCalibration.Route(true, CallMedia.COC)
        val routes = listOf(normal.copy(normal = false), normal, first)
        test.arm("receiver", micTrial = true)
        test.bind("call", routes)
        assertEquals(normal, test.route)
        test.active("call", 0)
        test.played("call", 5_000)
        test.speak("call")
        test.played("call", 13_000)
        test.reached("call", 14_000)
        assertEquals(normal, test.confirm())
        assertTrue(test.passedMicTrial)
        assertFalse(test.micTrial)
        test.arm("receiver")
        assertFalse(test.micTrial)
        assertFalse(test.passedMicTrial)
        test.bind("next", routes)
        assertEquals(routes.first(), test.route)
        test.cancel()
        test.arm("receiver", micTrial = true)
        test.bind("failed", routes)
        test.advance()
        assertNull(test.route)
    }

    @Test fun microphoneTrialRequiresExplicitFlagCalibrationAndSupportedIsolation() {
        val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, true, micTrial = true)
        assertEquals(request, AudioBridge.CallStart.decode(request.encode()))
        assertTrue(request.allowsMicTrial(true, isolationSupported = true))
        assertFalse(request.allowsMicTrial(false, isolationSupported = true))
        assertFalse(request.allowsMicTrial(true, isolationSupported = false))
        assertFalse(request.copy(micTrial = false).allowsMicTrial(true, isolationSupported = true))
        assertFalse(request.copy(isolateHandset = false).allowsMicTrial(true, isolationSupported = true))
        assertNull(AudioBridge.CallStart.decode(request.copy(mode = AudioBridge.MODE_REDIRECT).encode()))
    }

    @Test fun liveCheckOfferEndsOnCancellationFailureOrUnsupportedRoute() {
        val test = CallAudioCalibration()
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        assertTrue(test.offersTestTo("a"))
        assertFalse(test.offersTestTo("b"))
        test.bind("one", listOf(first))
        assertTrue(test.offersTestTo("a"))
        test.fail("one", audioUnavailable = true)
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        test.cancel()
        assertFalse(test.offersTestTo("a"))
        test.arm("a")
        test.bind("two", emptyList())
        assertFalse(test.offersTestTo("a"))
    }

    @Test fun armedCalibrationAcceptsOnlyAnIncomingCallFromTheSelectedReceiver() {
        val calibration = CallAudioCalibration()
        calibration.arm("receiver-a")
        assertTrue(calibration.accepts("receiver-a", incoming = true))
        assertFalse(calibration.accepts("receiver-b", incoming = true))
        assertFalse(calibration.accepts("receiver-a", incoming = false))
        calibration.cancel()
        assertFalse(calibration.accepts("receiver-a", incoming = true))
    }
    private val first = CallAudioCalibration.Route(true, CallMedia.GATT)
    private val second = CallAudioCalibration.Route(false, CallMedia.WIFI)

    @Test fun savesOnlyWhenTheCurrentCandidateHasEarlyAndLatePlaybackAndOutgoingVoice() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, second))
        test.active("call", 1_000)
        assertFalse(test.played("wrong-call", 7_000))
        assertFalse(test.played("call", 4_999))
        assertFalse(test.played("call", 5_000))
        test.speak("call")
        assertFalse(test.reached("call", 12_999))
        assertFalse(test.reached("call", 13_000))
        assertNull(test.confirm())
        assertTrue(test.played("call", 14_000))
        assertEquals(first, test.confirm())
        assertEquals(CallAudioCalibration.Phase.PASSED, test.phase)
        assertNull(test.callId)
    }

    @Test fun earlyAudioAloneDoesNotCarryOverToTheNextPath() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, first, second))
        test.active("call", 0)
        test.played("call", 5_000)
        test.advance()
        assertEquals(second, test.route)
        test.active("call", 40_000)
        test.speak("call")
        assertFalse(test.played("call", 53_000))
        assertFalse(test.reached("call", 54_000))
        assertNull(test.confirm())
        test.advance()
        assertEquals(CallAudioCalibration.Phase.FAILED, test.phase)
        assertNull(test.route)
    }

    @Test fun unsupportedRedirectIsOmittedAndEachTransportRoundTripsInTheStoredProfile() {
        val media = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        assertEquals(media.map { CallAudioCalibration.Route(true, it) },
            CallAudioCalibration.candidates(media, normalFirst = false, redirect = false))
        val routes = CallAudioCalibration.candidates(media, normalFirst = false, redirect = true)
        assertEquals(6, routes.size)
        assertEquals(CallAudioCalibration.Route(false, CallMedia.COC), routes.first())
        routes.forEach { assertEquals(it, CallAudioCalibration.decode(it.encode())) }
        assertNull(CallAudioCalibration.decode("redirect|unknown"))
    }

    @Test fun redmiNote9ProComparesBothModesBeforeChangingTransport() {
        val firmware = SenderFirmware.profile("Redmi Note 9 Pro", "1796278719")
        val modes = CallAudioCalibration.candidates(listOf(CallMedia.GATT, CallMedia.WIFI),
            normalFirst = true, redirect = true, compareModesPerTransport = firmware.compareCalibrationModesPerTransport)
        assertEquals(listOf(first, first.copy(normal = false), second.copy(normal = true), second), modes)
        assertFalse(SenderFirmware.profile("Redmi Note 9 Pro", "other").compareCalibrationModesPerTransport)
    }

    @Test fun unisocStallProfileComparesBothModesOnEachAvailableTransportOnTheAffectedBuild() {
        val affectedBuild = "A15.0.33.0.VGWMIXM"
        val media = listOf(CallMedia.GATT, CallMedia.WIFI)
        val expected = listOf(first, first.copy(normal = false), second.copy(normal = true), second)
        for (model in listOf("25028RN03A", "25028PC03G")) {
            val firmware = SenderFirmware.profile(model, affectedBuild)
            assertEquals(SenderFirmware.UNISOC_UPLINK_STALL_CALIBRATION, firmware)
            assertEquals(expected, CallAudioCalibration.candidates(media, normalFirst = true, redirect = true,
                compareModesPerTransport = firmware.compareCalibrationModesPerTransport))
            assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile(model, "A15.0.31.0.VGWMIXM"))
        }
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("25028PC03F", affectedBuild))
    }

    @Test fun uplinkProfilesKeepTheTransportForTheNextTrialOnlyWhenUplinkIsMissing() {
        val alternate = first.copy(normal = false)
        val otherTransport = second.copy(normal = true)
        val candidates = listOf(first, otherTransport, alternate, second)
        val affectedBuilds = listOf(
            "SM-S908E" to "S908EXXSEGZH4",
            "SM-S918B" to "S918BXXUAGZIF", "SM-A566B" to "A566BXXSFDZK1",
            "SM-A736B" to "A736BXXSCGZH1", "SM-F926B" to "F926BXXSJJZH3",
            "23129RAA4G" to "OS2.0.213.0.VNGMIXM"
        )
        for ((model, build) in affectedBuilds) {
            val firmware = SenderFirmware.profile(model, build)
            assertTrue(firmware.tryOtherCalibrationModeOnMissingUplink)
            assertFalse(SenderFirmware.profile(model, "other").tryOtherCalibrationModeOnMissingUplink)
            assertFalse(SenderFirmware.profile("other", build).tryOtherCalibrationModeOnMissingUplink)
            for (playbackObserved in listOf(false, true)) {
                val test = CallAudioCalibration()
                test.arm()
                test.bind("call", candidates)
                test.active("call", 0)
                test.speak("call")
                if (playbackObserved) test.played("call", CallAudioCalibration.SPEAK_AT_MS)
                test.advance()
                assertEquals(if (playbackObserved) alternate else otherTransport, test.route)
                if (playbackObserved) {
                    test.active("call", 0)
                    test.speak("call")
                    test.played("call", CallAudioCalibration.SPEAK_AT_MS)
                    test.advance()
                    assertEquals(otherTransport, test.route)
                }
            }
        }
    }

    @Test fun shortCallOnlyPromotesAnEligibleAlternateForTheSameReceiver() {
        val normal = CallAudioCalibration.Route(true, CallMedia.COC)
        val redirect = normal.copy(normal = false)
        val routes = listOf(normal, first, redirect)
        fun retry(receiver: String, available: List<CallAudioCalibration.Route>, played: Boolean = true): CallAudioCalibration.Route? {
            val test = CallAudioCalibration()
            test.arm("a")
            test.bind("one", routes)
            test.active("one", 0)
            test.speak("one")
            if (played) test.played("one", 16_000)
            test.fail("one")
            assertEquals(CallAudioCalibration.Phase.FAILED, test.phase)
            test.dismissResult()
            test.arm(receiver)
            test.bind("two", available)
            assertFalse(test.directionsVerified)
            return test.route
        }
        assertEquals(redirect, retry("a", routes))
        assertEquals(normal, retry("b", routes))
        assertEquals(normal, retry("a", listOf(normal, first)))
        assertEquals(normal, retry("a", routes, played = false))
    }

    @Test fun unavailableTelephonyAudioStopsThisTestAndAllowsAUserRetry() {
        val test = CallAudioCalibration()
        test.arm()
        test.bind("call", listOf(first, second))
        test.fail("call", audioUnavailable = true)
        assertEquals(CallAudioCalibration.Phase.AUDIO_UNAVAILABLE, test.phase)
        assertNull(test.route)
        assertFalse(test.running)
        test.arm()
        test.bind("next-call", listOf(first, second))
        assertEquals(first, test.route)
    }
}
