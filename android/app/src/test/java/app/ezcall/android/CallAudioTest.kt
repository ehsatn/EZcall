package app.ezcall.android

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class CallAudioTest {
    @Test fun redmiOceanDefaultsOnlyApplyToTheTestedLocalRoute() {
        val fw = SenderFirmware.profile("2303CRA44A", "OS2.0.215.0.VHZMIXM")
        val plan = CallAudioRoute.initial("id", false, "2303CRA44A", "OS2.0.215.0.VHZMIXM", false)
        assertTrue(plan.normal)
        assertEquals(CallMediaPreference.COC, fw.defaultMedia(null, false))
        assertEquals(CallMediaPreference.HYBRID, fw.defaultMedia(null, true))
        for (choice in CallMediaPreference.entries) assertEquals(choice, fw.defaultMedia(choice, false))
        assertEquals(HandsetMethod.LOW, plan.handsetMethod(fw, null, CallMedia.COC, false, false))
        assertEquals(HandsetMethod.DEFAULT, plan.handsetMethod(fw, null, CallMedia.GATT, false, false))
        assertEquals(HandsetMethod.DEFAULT, plan.handsetMethod(fw, null, CallMedia.COC, false, true))
        val saved = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE)
        assertEquals(HandsetMethod.MUTE, plan.handsetMethod(fw, saved, CallMedia.COC, false, false))
        assertEquals(8, AudioBridge.uplinkQueueFrames(false, 0, fw.normalBurstFrames))
        for (profile in SenderFirmware.entries) {
            assertEquals(profile == fw, profile.deferMonitor(false, false, SimPath.SYSTEM, HandsetMethod.LOW))
            assertFalse(profile.deferMonitor(true, false, SimPath.SYSTEM, HandsetMethod.LOW))
            assertFalse(profile.deferMonitor(false, true, SimPath.SYSTEM, HandsetMethod.LOW))
            if (profile != fw) assertEquals(CallMediaPreference.HYBRID, profile.defaultMedia(null, false))
        }
    }

    @Test fun nothingUsesTheVerifiedMethodWithoutOverridingSavedRoutesOrTests() {
        val firmware = SenderFirmware.profile("A142", "2612031127")
        val plan = CallAudioRoute.initial("call", false, "A142", "2612031127", rememberedNormal = false)
        assertTrue(plan.normal)
        for (media in CallMedia.entries) {
            assertEquals(HandsetMethod.LOW, plan.handsetMethod(firmware, null, media, false, false))
            assertEquals(HandsetMethod.DEFAULT, plan.handsetMethod(firmware, null, media, false, true))
            val saved = CallAudioCalibration.Route(true, media, HandsetMethod.MUTE, SimPath.TX)
            assertEquals(HandsetMethod.MUTE, plan.handsetMethod(firmware, saved, media, false, false))
            assertEquals(HandsetMethod.DEFAULT, plan.alternate()!!.handsetMethod(firmware, null, media, false, false))
        }
        val internet = CallAudioCalibration.Route(true, CallMedia.GATT, HandsetMethod.LOW, internet = true)
        assertEquals(HandsetMethod.DEFAULT, plan.handsetMethod(firmware, internet, CallMedia.GATT, false, false))
        assertEquals(HandsetMethod.LOW, plan.handsetMethod(firmware, internet, CallMedia.GATT, true, false))
        assertFalse(CallAudioRoute.initial("call", false, "A142", "2612031127", calibratedNormal = false).normal)
        assertFalse(CallAudioRoute.initial("call", false, "A142", "2612031127", manualNormal = false).normal)
        for (other in listOf(SenderFirmware.profile("A142", "2611121938"),
            SenderFirmware.profile("other", "2612031127"), SenderFirmware.profile("2303CRA44A", "other"))) {
            assertEquals(HandsetMethod.DEFAULT, plan.handsetMethod(other, null, CallMedia.COC, false, false))
        }
    }

    @Test fun a25CanDrainSixBluetoothFramesPerBurstWithoutDroppingSpeech() {
        val extra = SenderFirmware.profile("SM-A256E", "A256EXXSEFZK5").normalUplinkExtraFrames
        val capacity = AudioBridge.uplinkQueueFrames(false, extra)
        val queue = java.util.concurrent.ArrayBlockingQueue<AudioBridge.QueuedPcm>(capacity)
        val voice = AudioBridge.UplinkPcm(extra)
        repeat(10) { burst ->
            val now = 120L * burst
            repeat(6) { assertTrue(queue.offer(AudioBridge.QueuedPcm(byteArrayOf(it.toByte()), now))) }
            repeat(6) { assertArrayEquals(byteArrayOf(it.toByte()), voice.poll(queue, now + 20L * it)) }
        }
        assertEquals(0, voice.expiredFrames)
        assertEquals(9, AudioBridge.uplinkQueueFrames(true, extra))
    }

    @Test fun reportedAudioTrialsAreLimitedToMatchingBuilds() {
        for ((model, build, sdk) in listOf(Triple("Moto Z (2)", "10b08cba49", 35),
                Triple("CPH2339", "S.270b831-12af1", 34))) {
            val fw = SenderFirmware.profile(model, build)
            assertTrue(fw.supportsLiveTest)
            for (sim in listOf(SimPath.TX_16, SimPath.TX_8, SimPath.TX_48)) {
                assertTrue(fw.supportsPath(sim, sdk))
                assertFalse(fw.supportsPath(sim, sdk + 1))
                assertFalse(SenderFirmware.profile(model, build + "x").supportsPath(sim, sdk))
                assertFalse(sim.acceptsOutput(1, 23, 24, true))
                assertFalse(sim.acceptsOutput(1, 23, 23, false))
            }
        }
        val honor = SenderFirmware.profile("RMO-NX1", "7.1.0.337C185E7R2P4")
        assertTrue(honor.supportsAndroid13Tx(33))
        assertFalse(honor.supportsAndroid13Tx(34))
        assertFalse(honor.supportsPath(SimPath.TX_16, 33))
        val a31 = SenderFirmware.profile("SM-A315F", "A315FXXS5DXB1")
        assertTrue(a31.retryRecorderPort(31))
        assertFalse(a31.retryRecorderPort(32))
        assertFalse(SenderFirmware.STANDARD.retryRecorderPort(31))
        for ((model, build) in listOf("SM-A526B" to "A526BXXSCGYC1", "SM-A528B" to "A528BXXSBGYI3")) {
            val fw = SenderFirmware.profile(model, build)
            assertTrue(fw.supportsLiveTest && fw.prioritizeTx && fw.deferRedirect)
            assertFalse(SenderFirmware.profile(model, build + "x").supportsLiveTest)
        }
    }

    @Test fun a54AbsorbsBluetoothAndWifiBurstsWithoutIncreasingStartupReserve() {
        val fw = SenderFirmware.profile("SM-A546E", "A546EXXSPGZL1")
        assertEquals(0, SenderFirmware.profile("SM-A546E", "A546EXXSPGZL2").normalBurstFrames)
        assertEquals(0, SenderFirmware.profile("SM-A546B", "A546EXXSPGZL1").normalBurstFrames)
        for (wifi in listOf(false, true)) {
            val capacity = AudioBridge.uplinkQueueFrames(wifi, fw.normalUplinkExtraFrames, fw.normalBurstFrames)
            assertEquals(if (wifi) 12 else 8, capacity)
            val queue = java.util.concurrent.ArrayBlockingQueue<AudioBridge.QueuedPcm>(capacity)
            val voice = AudioBridge.UplinkPcm(fw.normalUplinkExtraFrames, burstFrames = fw.normalBurstFrames)
            fun push(index: Int, at: Long) = queue.add(AudioBridge.QueuedPcm(byteArrayOf(index.toByte()), at, wifi))
            val reserve = if (wifi) 5 else 3
            repeat(reserve - 1) { push(it, 0) }
            assertNull(voice.poll(queue, 0))
            push(reserve - 1, 0)
            assertArrayEquals(byteArrayOf(0), voice.poll(queue, 0))
            for (i in reserve..capacity) push(i, 20)
            for (i in 1..capacity) assertArrayEquals(byteArrayOf(i.toByte()), voice.poll(queue, i * 20L))
            assertEquals(0, voice.expiredFrames)
            push(42, 500)
            assertNull(voice.poll(queue, 500 + capacity * AudioBridge.FRAME_MS))
            assertEquals(1, voice.expiredFrames)
        }
    }

    @Test fun onlyTheVerifiedHanoferFirmwareEnablesTheModemMixer() {
        val rom = "alps/full_k37mv1_64_bsp/k37mv1_64_bsp:12/O11019/1721448493:user/test-keys"
        assertTrue(HanoferAudio.matchesFirmware(27, "hanofer 5300 4G", rom))
        assertFalse(HanoferAudio.matchesFirmware(27, "hanofer 5400 4G", rom))
        assertFalse(HanoferAudio.matchesFirmware(28, "hanofer 5300 4G", rom))
        assertFalse(HanoferAudio.matchesFirmware(27, "hanofer 5300 4G", rom + "-other"))
        assertFalse(HanoferAudio.matchesFirmware(27, null, null))
    }

    @Test fun rootHangupRejectsStaleOrChangedForegroundCalls() {
        assertTrue(AudioBridge.validEndRequest(1, 1, 0))
        assertTrue(AudioBridge.validEndRequest(2, 2, 750))
        assertFalse(AudioBridge.validEndRequest(1, 2, 50))
        assertFalse(AudioBridge.validEndRequest(2, 1, 50))
        assertFalse(AudioBridge.validEndRequest(0, 0, 10))
        assertFalse(AudioBridge.validEndRequest(2, 2, 751))
        assertFalse(AudioBridge.validEndRequest(2, 2, -1))
    }

    @Test fun aMinimumIsNotMuteAndUserChangesSurviveRestore() {
        assertEquals("minimum", AudioBridge.playbackState(false, 1, 1))
        assertEquals("minimum", AudioBridge.playbackState(false, 0, 0))
        assertEquals("muted", AudioBridge.playbackState(true, 4, 1))
        assertEquals("audible", AudioBridge.playbackState(false, 2, 1))
        assertEquals(6, AudioBridge.restoreCallVolume(6, 1, 1))
        assertNull(AudioBridge.restoreCallVolume(6, 3, 1))
        assertNull(AudioBridge.restoreCallVolume(1, 1, 1))
    }

    @Test fun libOpusUsesSingleFrameCocWithAnUpdatedReceiver() {
        assertTrue(NativeCallOpus.preferred(CallMedia.COC, receiverSupportsLibOpus = true, guided = false))
        assertFalse(NativeCallOpus.preferred(CallMedia.COC, receiverSupportsLibOpus = false, guided = false))
        assertFalse(NativeCallOpus.preferred(CallMedia.COC, receiverSupportsLibOpus = true, guided = true))
        for (media in listOf(CallMedia.GATT, CallMedia.WIFI)) {
            assertFalse(NativeCallOpus.preferred(media, receiverSupportsLibOpus = true, guided = false))
        }
        val downlink = CallAudio.DownlinkPackets(491, supportsPairs = false, CallMedia.COC)
        assertFalse(downlink.paired)
        assertEquals(25_600, Opus.bitRate(downlink.frameLimit))
    }

    @Test fun affectedA17UsesSingleFrameCocWithoutChangingOtherAudioRoutes() {
        for (build in listOf("A175FXXU7DZJ7", "A175FXXU7DZJ7_OXM7DZJ7")) {
            val firmware = SenderFirmware.profile("SM-A175F", build)
            assertFalse(CallAudio.DownlinkPackets(491, firmware.allowsPairedDownlink(CallMedia.COC), CallMedia.COC).paired)
            assertTrue(firmware.allowsPairedDownlink(CallMedia.GATT))
            assertTrue(firmware.allowsPairedDownlink(CallMedia.WIFI))
        }
        assertTrue(SenderFirmware.profile("SM-A175F", "A175FXXU8").allowsPairedDownlink(CallMedia.COC))
        assertTrue(SenderFirmware.profile("other", "A175FXXU7DZJ7").allowsPairedDownlink(CallMedia.COC))
    }

    @Test fun missingTelephonyOutputIsTerminalOnlyDuringANormalSimCallWithNoInterception() {
        val mode = AudioBridge.MODE_IN_CALL
        assertTrue(AudioBridge.telephonyAudioUnavailable(false, mode, false))
        assertFalse(AudioBridge.telephonyAudioUnavailable(false, AudioBridge.MODE_REDIRECT, false))
        assertFalse(AudioBridge.telephonyAudioUnavailable(false, null, false))
        assertFalse(AudioBridge.telephonyAudioUnavailable(false, mode, null))
        assertFalse(AudioBridge.telephonyAudioUnavailable(false, mode, true))
        assertFalse(AudioBridge.telephonyAudioUnavailable(true, mode, false))
        assertFalse(AudioBridge.telephonyAudioUnavailable(null, mode, false))

        val budget = RelayService.AudioRetryBudget(2)
        assertTrue(budget.start("unsupported"))
        budget.stop("unsupported")
        assertFalse(budget.start("unsupported"))
        assertFalse(budget.reserve("unsupported"))
        assertTrue(budget.start("next-call"))
    }

    @Test fun manualModeOverridesSavedModeButRespectsPlatformLimits() {
        fun route(normalOnly: Boolean = false) =
            CallAudioRoute.initial("call", normalOnly, "SM-A055F", "A055FXXUJDZJ1",
                calibratedNormal = true, manualNormal = false)

        assertFalse(route().normal)
        assertFalse(route().canSwitch)
        assertFalse(route().canRemember)
        assertTrue(route(normalOnly = true).normal)
    }

    @Test fun compatibilityRulesRequireBothTheModelAndAnExactFirmwareMatch() {
        val rules = mapOf(
            "SM-A055F" to (SenderFirmware.GALAXY_A05_NORMAL_AUDIO to listOf("A055FXXUJDZJ1")),
            "SM-A175F" to (SenderFirmware.GALAXY_A17_CALL_DISCOVERY to listOf("A175FXXU7DZJ7", "A175FXXU7DZJ7_OXM7DZJ7")),
            "SM-S908E" to (SenderFirmware.GALAXY_S22_ULTRA_ROUND_TRIP to listOf("S908EXXSEGZH4")),
            "SM-A217F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("8566166a23")),
            "SM-A325F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A325FXXSCDYB2")),
            "SM-A515F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A515FXXU8HWI1", "1786976434")),
            "SM-A037F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A037FXXS8CYE2")),
            "SM-A042F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A042FXXSIEZK6")),
            "SM-N770F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("N770FXXS9HXA3")),
            "SM-G988B" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("2df3ec3e8a")),
            "SM-S926B" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("S926BXXS8BYG1")),
            "SM-A045F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A045FXXS4CWK2")),
            "SM-A127F" to (SenderFirmware.SAMSUNG_PSTN_INTERCEPTION_CHECK to listOf("A127FXXU7CVL2"))
        )
        for ((model, rule) in rules) {
            val (profile, builds) = rule
            for (build in builds) {
                assertEquals(profile, SenderFirmware.profile(model, build))
                assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile(model, "${build}_other"))
                assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("unknown-model", build))
            }
        }
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A055F", "A055FXXS8CXL2"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A037F", "A037FXXS8CYE1"))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("Infinix X6962", "150001"))
        assertTrue(SenderFirmware.profile("SM-S908E", "S908EXXSEGZH4").retryDiagnosticPing)
        assertFalse(SenderFirmware.profile("SM-S908B", "S908EXXSEGZH4").retryDiagnosticPing)
        assertTrue(SenderFirmware.profile("SM-A325F", "A325FXXSCDYB2").checkPstnInterceptionInCall)
        assertFalse(SenderFirmware.profile("SM-A325F", "A515FXXU8HWI1").checkPstnInterceptionInCall)
    }

    @Test fun callStartCarriesHandsetIsolationIndependentlyOfFastCapture() {
        val normal = AudioBridge.MODE_IN_CALL
        val redirect = AudioBridge.MODE_REDIRECT
        for (mode in listOf(normal, redirect)) {
            for (fast in listOf(false, true)) {
                for (isolated in listOf(false, true)) {
                    val start = AudioBridge.CallStart(mode, fast, isolated)
                    assertEquals(start, AudioBridge.CallStart.decode(start.encode()))
                }
            }
        }
        assertEquals(AudioBridge.CallStart(normal, false, false), AudioBridge.CallStart.decode(byteArrayOf(normal.toByte())))
        assertNull(AudioBridge.CallStart.decode(byteArrayOf(normal.toByte(), 4)))
        assertNull(AudioBridge.CallStart.decode(byteArrayOf(-1)))
    }

    @Test fun onlyAReceiverPauseCanRequestHandsetSilence() {
        val hold = byteArrayOf(AudioBridge.SILENCE_HANDSET_ON_PAUSE)
        assertTrue(AudioBridge.pauseKeepsHandsetSilent(0, hold))
        assertFalse(AudioBridge.pauseKeepsHandsetSilent(0, byteArrayOf()))
        assertThrows(IllegalArgumentException::class.java) { AudioBridge.pauseKeepsHandsetSilent(1, hold) }
        assertThrows(IllegalArgumentException::class.java) { AudioBridge.pauseKeepsHandsetSilent(0, byteArrayOf(2)) }
    }

    @Test fun captureSilencingMustPersistInTheSameReadinessGeneration() {
        val silence = CaptureSilence()
        assertFalse(silence.failed(1, silenced = true, now = 100L))
        assertFalse(silence.failed(1, silenced = true, now = 849L))
        assertTrue(silence.failed(1, silenced = true, now = 850L))
        assertFalse(silence.failed(2, silenced = true, now = 900L))
        assertFalse(silence.failed(2, silenced = false, now = 1_600L))
        assertFalse(silence.failed(2, silenced = true, now = 1_700L))
        assertFalse(silence.failed(0, silenced = true, now = 2_500L))
        assertFalse(silence.failed(3, silenced = true, now = 3_000L))
        assertTrue(silence.failed(3, silenced = true, now = 3_750L))
    }

    @Test fun endingTheRelayKeepsHandsetSilenceUnlessExplicitlyRestored() {
        assertFalse(AudioBridge.stopRestoresHandset(byteArrayOf()))
        assertTrue(AudioBridge.stopRestoresHandset(byteArrayOf(AudioBridge.RESTORE_HANDSET)))
        assertThrows(IllegalArgumentException::class.java) {
            AudioBridge.stopRestoresHandset(byteArrayOf(2))
        }
    }

    @Test fun captureClockKeepsTheAgeOfQueuedSamplesInALongCall() {
        val timestamp = 12L * 60 * 1_000_000_000
        val captured = 12L * 60 * Opus.SAMPLE_RATE
        val queued = PcmCaptureClock.frameEndNanos(captured - 9_600, captured, timestamp, timestamp)
        assertEquals(200_000_000L, timestamp - queued)
        assertEquals(timestamp, PcmCaptureClock.frameEndNanos(captured, captured, timestamp, timestamp))
        assertEquals(timestamp, PcmCaptureClock.frameEndNanos(captured, captured, 0, timestamp))
        assertEquals(timestamp, PcmCaptureClock.frameEndNanos(captured, captured, timestamp - 2_000_000_000L, timestamp))
        val clock = PcmCaptureClock()
        assertTrue(clock.isStale(720_000L, 720_200L))
        assertFalse(clock.isStalled(720_699L))
        assertTrue(clock.isStale(720_300L, 720_700L))
        assertTrue(clock.isStalled(720_700L))
        assertFalse(clock.isStale(720_700L, 720_720L))
        assertFalse(clock.isStalled(720_720L))
    }

    @Test fun android12RootUsesOnlyTheTwoIsolatedModemPorts() {
        for (sdk in 31..32) {
            assertTrue(supportsPstnCallAudio(sdk))
        }
        assertTrue(supportsPstnCallAudio(30))
        val normal = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, false)
        val direct = checkNotNull(normal.android12Direct(0))
        assertEquals(SimPath.BOTH, direct.sim)
        assertTrue(direct.isolateHandset)
        assertEquals(HandsetMethod.MUTE, direct.method)
        assertEquals(direct, AudioBridge.CallStart.decode(direct.encode()))
        assertNull(normal.android12Direct(2000))
        assertNull(normal.android12Direct(10001))
        assertNull(normal.copy(micTrial = true).android12Direct(0))
        assertNull(normal.copy(mode = AudioBridge.MODE_REDIRECT).android12Direct(0))
        assertNull(normal.copy(method = HandsetMethod.LOW).android12Direct(0))
        assertNull(normal.copy(method = HandsetMethod.GAIN).android12Direct(0))
        assertNull(normal.copy(sim = SimPath.TX).android12Direct(0))
        assertTrue(direct.sim.canOpen(false, true, true, true, true))
        assertFalse(direct.sim.canOpen(false, true, false, true, true))
        assertFalse(direct.sim.canOpen(false, false, true, true, true))
        assertFalse(direct.sim.canOpen(false, true, true, false, true))
        assertFalse(direct.sim.canOpen(false, true, true, true, false))
        assertFalse(direct.sim.acceptsOutput(0, 7, null, false))
        assertFalse(direct.sim.acceptsOutput(1, 7, 9, true))
    }

    @Test fun recorderSourceIsLocalDiagnosticOnly() {
        val detail = "attempt=1 stage=ended route=normal received_ms=100 voiced_ms=10 sim_path=tx recorder_source=downlink"
        val attempt = checkNotNull(AudioDiagnostics.attempt(detail))
        assertEquals("downlink", attempt["recorder_source"])
        assertFalse(AudioDiagnostics.forUpload(attempt).containsKey("recorder_source"))
    }

    @Test fun recorderOnlyAllowsIsolatedNormalCallsOnLegacyDevices() {
        val request = AudioBridge.CallStart(AudioBridge.MODE_IN_CALL, false, false)
        for (sdk in 30..32) {
            val route = checkNotNull(request.recorderRoute(sdk, 2000))
            assertTrue(route.isolateHandset)
            assertEquals(HandsetMethod.MUTE, route.method)
            assertEquals(SimPath.TX, route.sim)
            assertNull(request.recorderRoute(sdk, 10001))
            assertNull(request.copy(micTrial = true).recorderRoute(sdk, 2000))
            assertNull(request.copy(method = HandsetMethod.LOW).recorderRoute(sdk, 2000))
            assertNull(request.copy(mode = AudioBridge.MODE_REDIRECT).recorderRoute(sdk, 2000))
        }
        assertNull(request.recorderRoute(31, 0))
        assertNull(request.recorderRoute(33, 2000))
        assertFalse(supportsPstnCallAudio(29))
        assertTrue(supportsPstnCallAudio(33))
    }

    @Test fun onlyAndroid14AndLaterAllowHandsetAudioIsolation() {
        assertFalse(supportsHandsetAudioIsolation(32))
        assertFalse(supportsHandsetAudioIsolation(33))
        assertTrue(supportsHandsetAudioIsolation(34))
        val android13 = CallAudioRoute.initial("call", normalOnly = !supportsHandsetAudioIsolation(33),
            "other", "other", rememberedNormal = false)
        assertTrue(android13.normal)
        assertNull(android13.alternate())
    }

    @Test fun galaxyA05AutomaticKeepsNormalOnTheReportedFirmware() {
        val automatic = CallAudioRoute.initial("call", false, "SM-A055F", "A055FXXUJDZJ1")
        assertTrue(automatic.normal)
        assertNull(automatic.alternate())
        assertTrue(CallAudioRoute.initial("call", false, "SM-A055F", "other").canSwitch)
        assertTrue(CallAudioRoute.initial("call", false, "SM-A175F", "A055FXXUJDZJ1").canSwitch)
    }

    @Test fun automaticStartsInNormalAndCanTryRedirectOnce() {
        val automatic = CallAudioRoute.initial("call", normalOnly = false, "other", "other")
        assertTrue(automatic.normal)
        val alternate = checkNotNull(automatic.alternate())
        assertEquals(automatic.callId, alternate.callId)
        assertFalse(alternate.normal)
        assertNull(alternate.alternate())
    }

    @Test fun onlyTheA05KeepsHandsetMicStateOutsideRedirects() {
        assertFalse(SenderFirmware.profile("SM-A576B", "A576BXXU1AZC2").keepsHandsetMicState(redirect = false))
        val a05 = SenderFirmware.profile("SM-A055F", "A055FXXUJDZJ1")
        assertTrue(a05.keepsHandsetMicState(redirect = false))
        assertFalse(a05.keepsHandsetMicState(redirect = true))
        assertEquals(3, a05.normalUplinkExtraFrames)
        assertEquals(0, SenderFirmware.STANDARD.normalUplinkExtraFrames)
    }

    @Test fun normalOnlyTakesPriorityOverSavedCalibration() {
        val saved = CallAudioRoute.initial("call", false, "other", "other",
            rememberedNormal = true, calibratedNormal = false)
        assertFalse(saved.normal)
        assertFalse(saved.canRemember)
        assertTrue(checkNotNull(saved.alternate()).normal)
        assertNull(saved.alternate()?.alternate())

        assertTrue(CallAudioRoute.initial("call", true, "other", "other", calibratedNormal = false).normal)
        assertTrue(CallAudioRoute.initial("call", false, "SM-A055F", "A055FXXUJDZJ1", calibratedNormal = false).normal)
    }

    @Test fun automaticReusesRedirectAndCanFallBackToNormalOnlyOnce() {
        val automatic = CallAudioRoute.initial("next", normalOnly = false, "other", "other",
            rememberedNormal = false)
        assertFalse(automatic.normal)
        assertTrue(automatic.canRemember)
        val alternate = checkNotNull(automatic.alternate())
        assertTrue(alternate.normal)
        assertTrue(alternate.canRemember)
        assertNull(alternate.alternate())
    }

    @Test fun rememberedRedirectDoesNotOverridePinnedNormalOrFirmwareWorkaround() {
        val manual = CallAudioRoute.initial("call", true, "other", "other", rememberedNormal = false)
        val workaround = CallAudioRoute.initial("call", false, "SM-A055F", "A055FXXUJDZJ1", rememberedNormal = false)
        listOf(manual, workaround).forEach {
            assertTrue(it.normal)
            assertFalse(it.canRemember)
            assertNull(it.alternate())
        }
    }

    @Test fun manualNormalNeverSwitchesModes() {
        val pinned = CallAudioRoute.initial("call", normalOnly = true, "other", "other")
        assertTrue(pinned.normal)
        assertNull(pinned.alternate())
    }

    @Test fun helperSeparatesAttemptAndReadinessFromTheMediaPayload() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val frame = AudioBridge.tagged(12, AudioBridge.tagged(3, pcm))
        val (attempt, payload) = checkNotNull(AudioBridge.untag(frame))
        val (readiness, result) = checkNotNull(AudioBridge.untag(payload))
        assertEquals(12, attempt)
        assertEquals(3, readiness)
        assertArrayEquals(pcm, result)
        assertNull(AudioBridge.untag(byteArrayOf(0, 0, 0)))
        assertNull(AudioBridge.untag(AudioBridge.tagged(-1)))
    }

    @Test fun onlyCarriedLinksCanReuseSavedMtu() {
        assertEquals(23, initialLinkMtu(negotiated = null, saved = 517, carried = false))
        assertEquals(517, initialLinkMtu(negotiated = null, saved = 517, carried = true))
        assertEquals(185, initialLinkMtu(negotiated = 185, saved = 517, carried = true))
        assertEquals(185, initialLinkMtu(negotiated = 185, saved = 517, carried = false))
    }

    @Test fun onlyAnEndedBleLinkInvalidatesTheMtu() {
        assertTrue(leLinkDisconnected(BluetoothDevice.TRANSPORT_LE) { true })
        assertFalse(leLinkDisconnected(BluetoothDevice.TRANSPORT_BREDR) { false })
        assertFalse(leLinkDisconnected(BluetoothDevice.TRANSPORT_AUTO) { true })
        assertTrue(leLinkDisconnected(BluetoothDevice.TRANSPORT_AUTO) { false })
    }

    @Test fun failedOrTimedOutSetupCanKeepRetryingOnlyForTheActiveRelayedCall() {
        val call = RelayService.Call("first", "", 0, "active")
        repeat(3) { assertTrue(call.canRetryAudio("first", "first", null)) }
        assertFalse(call.canRetryAudio("first", "first", "first"))
        assertFalse(call.canRetryAudio("first", null, null))
        assertFalse(call.canRetryAudio("previous", "first", null))
        assertFalse(call.copy(state = "held").canRetryAudio("first", "first", null))
        assertFalse(call.copy(state = "ended").canRetryAudio("first", "first", null))
    }

    private val key = hex("404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f")
    private val payload = hex("7863616c6c206f707573206672616d65")
    private val first = hex("05000000001eefac86eb7c9242798ae4954850fa8b7c654ca9f52c95227d93f866322808df")
    private val second = hex("0500000001a39088d16674cc65c144b33e7e4518ac09ac646485aad0fad543b9cd3b689a86")
    private val fromIphone = hex("05000000005e8e261bfd00994bd48e607b615f62fc17c9442abaf25a3752bf6a363eafc783")

    private fun android() = Wire.AudioSeal(key, Wire.AudioSeal.ANDROID_TO_IPHONE, Wire.AudioSeal.IPHONE_TO_ANDROID)
    private fun iphone() = Wire.AudioSeal(key, Wire.AudioSeal.IPHONE_TO_ANDROID, Wire.AudioSeal.ANDROID_TO_IPHONE)

    @Test fun audioPacketsMatchTheSharedFixture() {
        val sender = android()
        assertArrayEquals(first, sender.seal(payload))
        assertArrayEquals(second, sender.seal(payload))
        assertArrayEquals(payload, android().open(fromIphone))
    }

    @Test fun realCallDownlinkPairsFramesOnlyWhenNegotiatedAndResetsBetweenRoutes() {
        val downlink = CallAudio.DownlinkPackets(payloadLimit = 96, supportsPairs = true)
        assertTrue(downlink.paired)
        assertEquals(47, downlink.frameLimit)
        val firstFrame = ByteArray(downlink.frameLimit) { 1 }
        val secondFrame = ByteArray(downlink.frameLimit) { 2 }
        assertTrue(downlink.pack(listOf(secondFrame)).isEmpty())
        downlink.reset()
        assertTrue(downlink.pack(listOf(firstFrame)).isEmpty())
        val packet = downlink.pack(listOf(secondFrame)).single()
        assertEquals(96, packet.size)
        val (first, second) = checkNotNull(Wire.AudioSeal.splitPair(packet))
        assertArrayEquals(firstFrame, first)
        assertArrayEquals(secondFrame, second)

        for (fallback in listOf(CallAudio.DownlinkPackets(95, true), CallAudio.DownlinkPackets(96, false))) {
            assertFalse(fallback.paired)
            assertArrayEquals(firstFrame, fallback.pack(listOf(firstFrame)).single())
        }
    }

    @Test fun dtmfSixHasTheExpectedFrequenciesLevelAndInterDigitPause() {
        val pcm = AudioBridge.dtmfPcm('6')
        assertEquals(AudioBridge.FRAME_BYTES * 12, pcm.size)
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val toneSamples = AudioBridge.FRAME_SAMPLES * 8
        val peak = (0 until toneSamples).maxOf { abs(samples[it].toInt()) }
        assertTrue("DTMF peak was $peak", peak in 3_500..3_605)
        val bins = listOf(697, 770, 852, 941, 1209, 1336, 1477)
        val peaks = bins.sortedByDescending { frequency ->
            var real = 0.0
            var imaginary = 0.0
            for (index in 0 until toneSamples) {
                val phase = 2 * PI * frequency * index / AudioBridge.SAMPLE_RATE
                real += samples[index] * cos(phase)
                imaginary += samples[index] * sin(phase)
            }
            real * real + imaginary * imaginary
        }
        assertEquals(setOf(770, 1477), peaks.take(2).toSet())
        assertTrue((toneSamples until samples.limit()).all { samples[it] == 0.toShort() })
        assertThrows(IllegalArgumentException::class.java) { AudioBridge.dtmfPcm('A') }
    }

    @Test fun dtmfMixPreservesMicrophoneFramesAndKeepsHeadroom() {
        val tone = AudioBridge.dtmfPcm('6')
        val mixed = ByteArray(tone.size)
        val voice = ByteBuffer.wrap(mixed).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (index in 0 until voice.limit()) {
            voice.put(index, if (index % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE)
        }
        val original = mixed.copyOf()
        for (offset in mixed.indices step AudioBridge.FRAME_BYTES) {
            val end = offset + AudioBridge.FRAME_BYTES
            val silentFrame = ByteArray(AudioBridge.FRAME_BYTES)
            AudioBridge.mixDtmf(silentFrame, tone, offset)
            assertArrayEquals(tone.copyOfRange(offset, end), silentFrame)
            val voiceFrame = mixed.copyOfRange(offset, end)
            AudioBridge.mixDtmf(voiceFrame, tone, offset)
            voiceFrame.copyInto(mixed, offset)
        }
        assertEquals(Short.MAX_VALUE, voice[0])
        assertEquals(Short.MIN_VALUE, voice[AudioBridge.FRAME_SAMPLES * 8 - 1])
        assertTrue((0 until voice.limit()).all { (voice[it] >= 0) == (it % 2 == 0) })
        assertFalse(original.contentEquals(mixed))
        val pause = AudioBridge.FRAME_BYTES * 8
        assertArrayEquals(original.copyOfRange(pause, original.size), mixed.copyOfRange(pause, mixed.size))
    }

    @Test fun uplinkFillsMissingFramesAndFadesVoiceBackIn() {
        fun voicedFrame() = ByteArray(AudioBridge.FRAME_BYTES).also { pcm ->
            val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until samples.limit()) samples.put(i, -9_600)
        }
        fun sample(pcm: ByteArray, index: Int) =
            ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(index * 2).toInt()

        val uplink = AudioBridge.UplinkPcm()
        assertArrayEquals(voicedFrame(), uplink.frame(voicedFrame()))
        val gap = uplink.frame(null)
        assertEquals(AudioBridge.FRAME_BYTES, gap.size)
        assertTrue(sample(gap, 0) in -9_599..-1)
        assertEquals(0, sample(gap, AudioBridge.FRAME_SAMPLES - 1))
        assertTrue(uplink.frame(null).all { it == 0.toByte() })
        val resumed = uplink.frame(voicedFrame())
        assertTrue(sample(resumed, 0) in -9_599..-1)
        assertEquals(-9_600, sample(resumed, AudioBridge.FRAME_SAMPLES - 1))
        assertArrayEquals(voicedFrame(), uplink.frame(voicedFrame()))
    }

    @Test fun hanoferStartsAtTwoFreshFramesWithoutExtendingTheAgeLimit() {
        val uplink = AudioBridge.UplinkPcm(hanofer = true)
        val queue = ArrayDeque<AudioBridge.QueuedPcm>()
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(0), 0))
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(1), 100))
        assertNull(uplink.poll(queue, 100))
        assertEquals(1, uplink.expiredFrames)
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(2), 120))
        assertArrayEquals(byteArrayOf(1), uplink.poll(queue, 120))
        assertEquals(20L, uplink.queueMs)
        assertEquals(1, uplink.playedFrames)
        assertFalse(uplink.awaitingSpeech)
    }

    @Test fun uplinkReusesTheNextFrameAfterBriefGapsAndRefillsAfterAStall() {
        val uplink = AudioBridge.UplinkPcm()
        val queue = ArrayDeque<AudioBridge.QueuedPcm>()
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        val third = byteArrayOf(3)
        fun add(bytes: ByteArray) = queue.add(AudioBridge.QueuedPcm(bytes, 0))
        fun poll() = uplink.poll(queue, 0)

        add(first)
        add(second)
        assertNull(poll())
        add(third)
        assertArrayEquals(first, poll())
        assertArrayEquals(second, poll())
        assertArrayEquals(third, poll())
        assertNull(poll())
        add(first)
        assertArrayEquals(first, poll())

        repeat(2) { assertNull(poll()) }
        add(second)
        assertArrayEquals(second, poll())

        repeat(3) { assertNull(poll()) }
        add(first)
        add(second)
        assertNull(poll())
        add(third)
        assertArrayEquals(first, poll())
        assertArrayEquals(second, poll())
        assertArrayEquals(third, poll())
    }

    @Test fun expiredUplinkDoesNotPlayOrCountTowardTheReserve() {
        val uplink = AudioBridge.UplinkPcm()
        val now = 1_000L
        val oldestFresh = now - AudioBridge.LIVE_QUEUE_MS + 1
        val queue = ArrayDeque(listOf(
            AudioBridge.QueuedPcm(byteArrayOf(1), oldestFresh - 1),
            AudioBridge.QueuedPcm(byteArrayOf(2), oldestFresh),
            AudioBridge.QueuedPcm(byteArrayOf(3), now - 20)
        ))

        assertNull(uplink.poll(queue, now))
        assertEquals(1, uplink.expiredFrames)

        queue.add(AudioBridge.QueuedPcm(byteArrayOf(4), now))
        assertArrayEquals(byteArrayOf(2), uplink.poll(queue, now))
        assertArrayEquals(byteArrayOf(3), uplink.poll(queue, now))
        assertArrayEquals(byteArrayOf(4), uplink.poll(queue, now))
    }

    @Test fun batchedDecoderOutputFillsTheUplinkReserveByAudioDuration() {
        val decoderFrames = AudioBridge.UplinkFrames()
        val uplink = AudioBridge.UplinkPcm()
        val first = ByteArray(AudioBridge.FRAME_BYTES) { 1 }
        val second = ByteArray(AudioBridge.FRAME_BYTES) { 2 }
        val third = ByteArray(AudioBridge.FRAME_BYTES) { 3 }
        val half = AudioBridge.FRAME_BYTES / 2
        assertTrue(decoderFrames.append(first.copyOf(half), 980L, 980L).isEmpty())

        val batch = decoderFrames.append(first.copyOfRange(half, first.size) + second + third, 1_000L, 1_000L)
        val queue = ArrayDeque(batch.map { AudioBridge.QueuedPcm(it, 1_000L) })
        assertArrayEquals(first, uplink.poll(queue, 1_000L))
        assertArrayEquals(second, uplink.poll(queue, 1_020L))
        assertArrayEquals(third, uplink.poll(queue, 1_040L))
        assertTrue(queue.isEmpty())
    }

    @Test fun uplinkDoesNotMixAnExpiredOrClearedDecoderTailIntoNewAudio() {
        val decoderFrames = AudioBridge.UplinkFrames()
        val frame = ByteArray(AudioBridge.FRAME_BYTES) { 2 }
        val tail = ByteArray(AudioBridge.FRAME_BYTES / 2) { 1 }

        assertTrue(decoderFrames.append(tail, 1_000L, 1_000L).isEmpty())
        assertArrayEquals(frame, decoderFrames.append(frame, 1_100L, 1_100L).single())
        assertTrue(decoderFrames.append(tail, 1_120L, 1_120L).isEmpty())
        decoderFrames.clear()
        assertArrayEquals(frame, decoderFrames.append(frame, 1_140L, 1_140L).single())
    }

    @Test fun wifiUplinkPlaysBatchedFramesInOrderWithABoundedQueue() {
        val uplink = AudioBridge.UplinkPcm()
        val queue = java.util.concurrent.ArrayBlockingQueue<AudioBridge.QueuedPcm>(
            AudioBridge.uplinkQueueFrames(wifi = true, extraBluetoothFrames = 0))
        fun enqueue(index: Int, at: Long) =
            queue.offer(AudioBridge.QueuedPcm(byteArrayOf(index.toByte()), at, wifi = true))

        repeat(4) { assertTrue(enqueue(it, 1_000)) }
        assertNull(uplink.poll(queue, 1_000))
        repeat(2) { assertTrue(enqueue(4 + it, 1_000)) }
        repeat(5) { assertArrayEquals(byteArrayOf(it.toByte()), uplink.poll(queue, 1_000L + it * 20)) }
        repeat(6) { assertTrue(enqueue(6 + it, 1_100)) }
        repeat(7) { assertArrayEquals(byteArrayOf((5 + it).toByte()), uplink.poll(queue, 1_100L + it * 20)) }

        assertTrue(enqueue(12, 1_250))
        assertNull(uplink.poll(queue, 1_430))
        assertEquals(1, uplink.expiredFrames)
        assertEquals(5, AudioBridge.uplinkQueueFrames(wifi = false, extraBluetoothFrames = 0))
    }

    @Test fun largerUplinkReservePlaysThroughA100MsArrivalGapAndStillExpiresStaleAudio() {
        val uplink = AudioBridge.UplinkPcm(extraBufferFrames = 3)
        val queue = ArrayDeque<AudioBridge.QueuedPcm>()
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(0), 840))
        repeat(5) { index ->
            queue.add(AudioBridge.QueuedPcm(byteArrayOf((index + 1).toByte()), 900L + index * 20))
        }
        assertNull(uplink.poll(queue, 1_000))
        assertEquals(1, uplink.expiredFrames)
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(6), 1_000))
        repeat(5) { index ->
            assertArrayEquals(byteArrayOf((index + 1).toByte()), uplink.poll(queue, 1_000L + index * 20))
        }
        queue.add(AudioBridge.QueuedPcm(byteArrayOf(7), 1_100))
        assertArrayEquals(byteArrayOf(6), uplink.poll(queue, 1_100))
        assertArrayEquals(byteArrayOf(7), uplink.poll(queue, 1_120))
        assertEquals(1, uplink.expiredFrames)
    }

    @Test fun uplinkBoostsQuietVoiceWithHeadroomForPeaks() {
        fun sample(value: Short) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value).array()
        fun read(pcm: ByteArray) = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).short.toInt()

        val uplink = AudioBridge.UplinkPcm()
        assertEquals(4_000, read(uplink.frame(sample(2_000), boost = true)))
        assertEquals(0, read(uplink.frame(sample(0), boost = true)))
        assertEquals(-30_000, read(uplink.frame(sample(-20_000), boost = true)))
        assertEquals(Short.MIN_VALUE.toInt(), read(uplink.frame(sample(Short.MIN_VALUE), boost = true)))
        assertEquals(2_000, read(uplink.frame(sample(2_000))))
    }

    @Test fun audioAndSmsFragmentsAlternateWithoutDelayingCallControl() {
        assertTrue(audioBeforeControl(controlIsSms = true, afterAudio = false, queuedAudio = 1))
        assertFalse(audioBeforeControl(controlIsSms = true, afterAudio = true, queuedAudio = 1))
        assertTrue(audioBeforeControl(controlIsSms = true, afterAudio = true, queuedAudio = 2))
        assertFalse(audioBeforeControl(controlIsSms = false, afterAudio = false, queuedAudio = 2))
        assertTrue(audioBeforeControl(controlIsSms = null, afterAudio = true, queuedAudio = 1))
    }

    @Test fun returnedAudioUsesTheOppositeAuthenticatedDirection() {
        val phone = iphone()
        val relay = android()
        val uplink = phone.seal(payload)
        val echo = relay.seal(checkNotNull(relay.open(uplink)))
        assertArrayEquals(payload, phone.open(echo))
        assertNull(relay.open(uplink))
    }

    @Test fun downlinkAudioPairsCarryBothFramesAndRejectInvalidSizes() {
        val pair = Wire.AudioSeal.pair(hex("aabb"), hex("cc"))
        assertArrayEquals(hex("0002aabbcc"), iphone().open(android().seal(pair)))
        val (first, second) = checkNotNull(Wire.AudioSeal.splitPair(pair))
        assertArrayEquals(hex("aabb"), first)
        assertArrayEquals(hex("cc"), second)
        assertNull(Wire.AudioSeal.splitPair(hex("0002aabb")))
        assertThrows(IllegalArgumentException::class.java) { Wire.AudioSeal.pair(byteArrayOf(), payload) }
        assertThrows(IllegalArgumentException::class.java) { Wire.AudioSeal.pair(ByteArray(1_024), payload) }
    }

    @Test fun audioTestLogTimesEachEntryFromItsStart() {
        var now = 500L
        val log = AudioTestLog("Receiver") { now }
        now += 25
        log.add("Playback ready")
        now += 20
        assertEquals(45L, log.elapsedMs())
        log.add("Microphone capture started")
        assertEquals(
            "EasyCall audio test · Receiver\n+25 ms  Playback ready\n+45 ms  Microphone capture started",
            log.text()
        )
    }

    @Test fun audioTestLogShowsGapsBetweenQueuedAndPlayedPacketSequences() {
        val log = AudioTestLog("Receiver") { 0L }
        log.count(AudioTestMetric.UPLINK_QUEUED, 3)
        for (sequence in 0L..2L) log.track(AudioTestMetric.UPLINK_QUEUED, sequence)
        log.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, 2)
        log.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, 0)
        log.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, 0)
        log.track(AudioTestMetric.UPLINK_WRITE_SUBMITTED, Long.MAX_VALUE)

        assertTrue(log.text().contains("UPLINK_QUEUED=3"))
        assertTrue(log.text().contains("UPLINK_QUEUED (3): 0-2"))
        assertTrue(log.text().contains("UPLINK_WRITE_SUBMITTED (2): 0, 2"))
    }

    @Test fun audioAcceptsGapsButRejectsReplayTamperingAndDirection() {
        val receiver = iphone()
        assertArrayEquals(payload, receiver.open(second))
        assertNull(receiver.open(first))
        assertNull(receiver.open(second))
        val changed = second.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        assertNull(iphone().open(changed))
        assertNull(android().open(first))
        assertThrows(IllegalArgumentException::class.java) { Wire.AudioSeal(key, 1, 1) }
    }

    @Test fun audioSealReusesPacketStateAcrossDirectionsAndPayloadSizes() {
        val sender = android()
        val receiver = iphone()
        val longest = ByteArray(Wire.AudioSeal.MAX_AUDIO) { (it * 31 + 7).toByte() }
        repeat(300) { index ->
            val downlink = if (index % 3 == 0) longest else ByteArray((index % 160) + 1) { (it + index).toByte() }
            val packet = sender.seal(downlink)
            assertEquals(Wire.AudioSeal.OVERHEAD + downlink.size, packet.size)
            assertEquals(index.toLong(), Wire.AudioSeal.sequence(packet))
            assertArrayEquals(downlink, receiver.open(packet))
            assertNull(receiver.open(packet))
            val uplink = ByteArray((index % 97) + 1) { (it * 3 + index).toByte() }
            val sealed = receiver.seal(uplink)
            assertEquals(index.toLong(), Wire.AudioSeal.sequence(sealed))
            assertArrayEquals(uplink, sender.open(sealed))
        }
        val next = sender.seal(payload)
        val tampered = next.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        assertNull(receiver.open(tampered))
        assertArrayEquals(payload, receiver.open(next))
        assertNull(receiver.open(next))
    }

    @Test fun bridgeFramesRoundTripAndProofsAreDirectional() {
        val bytes = ByteArrayOutputStream()
        AudioBridge.write(DataOutputStream(bytes), AudioBridge.PCM, byteArrayOf(1, 2, 3))
        val (type, body) = AudioBridge.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
        assertEquals(AudioBridge.PCM, type)
        assertArrayEquals(byteArrayOf(1, 2, 3), body)
        val client = ByteArray(16) { 1 }
        val server = ByteArray(16) { 2 }
        assertFalse(AudioBridge.matches(AudioBridge.serverProof(key, client, server), AudioBridge.clientProof(key, client, server)))
        assertThrows(IllegalArgumentException::class.java) {
            AudioBridge.read(DataInputStream(ByteArrayInputStream(byteArrayOf(0x20, 0x7f, 0x7f))))
        }
    }

    @Test fun opusHeaderDescribesMono48k() {
        val head = Opus.head()
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8))
        assertEquals(1, head[9].toInt())
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xbb.toByte(), 0, 0), head.copyOfRange(12, 16))
    }

    @Test fun opusUsesMoreBandwidthWhenBluetoothCanCarryIt() {
        assertEquals(21_066, Opus.bitRate(100 - Wire.AudioSeal.OVERHEAD))
        assertEquals(42_400, Opus.bitRate(180 - Wire.AudioSeal.OVERHEAD))
        assertEquals(56_000, Opus.bitRate(512 - Wire.AudioSeal.OVERHEAD))
    }

    @Test fun dialNumbersAreNormalized() {
        assertEquals("+989121234567", RelayService.dialable(" +98 (912) 123-4567 "))
        assertEquals("09121234567", RelayService.dialable("۰۹۱۲۱۲۳۴۵۶۷"))
        assertEquals("*123#", RelayService.dialable("*123#"))
        assertNull(RelayService.dialable("12+3"))
        assertNull(RelayService.dialable("call me"))
        assertNull(RelayService.dialable(""))
    }

    @Test fun componentTokenParsesHexOnly() {
        assertArrayEquals(byteArrayOf(0, 15, -1), CallAudioServer.decodeHex("000fff"))
        assertNull(CallAudioServer.decodeHex("0g"))
        assertNull(CallAudioServer.decodeHex("123"))
    }

    @Test fun manualConnectionPortAcceptsLocalizedDigitsAndRejectsInvalidInput() {
        assertEquals(37811, LocalAdb.parseConnectPort(" ۳۷۸۱۱ "))
        assertEquals(1024, LocalAdb.parseConnectPort("1024"))
        assertEquals(65535, LocalAdb.parseConnectPort("65535"))
        for (value in listOf("", "1023", "65536", "-2000", "123456", "host:37811")) {
            assertNull(LocalAdb.parseConnectPort(value))
        }
    }

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
