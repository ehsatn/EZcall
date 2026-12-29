package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class GuidedNumberTest {
    private val bank = ByteArray(GuidedNumber.BANK_BYTES) { index ->
        val sample = index / 2
        val clip = sample / 38400
        val level = if (clip < 6) 100 else (clip - 5) * 500
        (if (index % 2 == 0) level else level shr 8).toByte()
    }

    private fun emit(pair: Int): GuidedNumber {
        val probe = GuidedNumber(bank, 0, pair)
        assertTrue(probe.outgoing(700).all { it == 0.toByte() })
        repeat(320) { frame ->
            val pcm = probe.outgoing(900L + frame * 20L)
            assertEquals(AudioBridge.FRAME_BYTES, pcm.size)
            val sample = (pcm[480].toInt() and 255) or (pcm[481].toInt() shl 8)
            val expected = when {
                frame < 240 -> 100
                frame < 280 -> (pair / 10 + 1) * 500
                else -> (pair % 10 + 1) * 500
            }
            assertEquals(expected.toDouble(), sample.toDouble(), 2.0)
        }
        return probe
    }

    @Test fun leadingZeroAndDuplicateDigitsKeepOrderAndRequireReturnedPlayback() {
        for (pair in listOf(7, 77, 90, 0)) {
            val probe = emit(pair)
            probe.played(7400)
            assertFalse(probe.playback)
            assertEquals(GuidedNumber.Answer.IGNORED, probe.key('7', 7400))
            probe.played(8500)
            assertEquals(GuidedNumber.Answer.PENDING, probe.spoken(pair, true, 8600))
            assertEquals(GuidedNumber.Answer.IGNORED, probe.key('#', 8600))
            assertEquals(GuidedNumber.Answer.FIRST, probe.key('0' + pair / 10, 8800))
            assertEquals(GuidedNumber.Answer.CORRECT, probe.key('0' + pair % 10, 8980))
            assertEquals(GuidedNumber.Answer.IGNORED, probe.key('7', 9000))
        }
    }

    @Test fun guessesCannotBeRetriedOrEnteredAfterDeadline() {
        val wrong = emit(19)
        wrong.played(9000)
        wrong.spoken(19, true, 9050)
        assertEquals(GuidedNumber.Answer.FIRST, wrong.key('9', 9100))
        assertEquals(GuidedNumber.Answer.WRONG, wrong.key('1', 9300))
        assertEquals(GuidedNumber.Answer.IGNORED, wrong.key('1', 9600))
        val late = emit(12)
        late.played(8100)
        assertEquals(GuidedNumber.Answer.IGNORED, late.key('1', GuidedNumber.TIMEOUT_MS))
    }

    @Test fun dedicatedMinimumVolumeNeedsVerifiedSpeechOnTheExactRoute() {
        val c = CallAudioCalibration()
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), false, true)
        c.arm("receiver", guidedNumber = true, minimumVolume = true)
        c.bind("call", routes, testPorts = true)
        val low = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.LOW)
        assertEquals(low, c.route)
        assertEquals(2, c.progress()!!.total)
        val probe = emit(32)
        c.active("call", 0, probe)
        c.played("call", 8200)
        c.answerNumber("call", probe, '3', 9300)
        c.answerNumber("call", probe, '2', 9400)
        assertNull(c.confirm())
        assertEquals(GuidedNumber.Answer.CORRECT, c.spokenNumber("call", probe, 32, true, 13000))
        assertEquals(low, c.confirm())
        assertEquals(HandsetMethod.DEFAULT, low.methodFor(true, CallMedia.GATT))
        assertEquals(HandsetMethod.DEFAULT, low.methodFor(false, CallMedia.COC))
        c.arm("receiver", guidedNumber = true)
        c.bind("next", routes)
        assertEquals(HandsetMethod.DEFAULT, c.route!!.method)
    }

    @Test fun verifiedSpeechStopsAtFirstSuccessIncludingAutomaticMinimum() {
        val route = CallAudioCalibration.Route(true, CallMedia.COC)
        for (failFirst in listOf(false, true)) {
            val c = CallAudioCalibration()
            c.arm("receiver", guidedNumber = true)
            c.bind("call", listOf(route), testPorts = true, autoMinimum = true)
            if (failFirst) {
                c.active("call", 0, emit(19))
                c.retryNumberOnce()
                c.advance()
            }
            val probe = emit(32)
            c.active("call", 0, probe)
            c.played("call", 8200)
            c.answerNumber("call", probe, '3', 9300)
            c.answerNumber("call", probe, '2', 9400)
            assertEquals(GuidedNumber.Answer.CORRECT, c.spokenNumber("call", probe, 32, true, 13000))
            assertEquals(if (failFirst) route.copy(method = HandsetMethod.LOW) else route, c.confirm())
            assertFalse(c.running)
            assertFalse(c.minimumNext)
        }
    }

    @Test fun internetAndBluetoothCannotShareMinimumVolumeRoute() {
        val c = CallAudioCalibration()
        c.arm("receiver", guidedNumber = true, minimumVolume = true)
        c.bind("call", listOf(CallAudioCalibration.Route(true, CallMedia.GATT)), internet = true)
        val saved = checkNotNull(CallAudioCalibration.decode(c.route!!.encode()))
        assertEquals(HandsetMethod.LOW, saved.methodFor(true, CallMedia.GATT, viaInternet = true))
        assertEquals(HandsetMethod.DEFAULT, saved.methodFor(true, CallMedia.GATT))
        assertEquals(HandsetMethod.DEFAULT, saved.copy(internet = false).methodFor(true, CallMedia.GATT, true))
        assertNull(CallAudioCalibration.decode(saved.copy(media = CallMedia.COC).encode()))
    }

    @Test fun manualSaveKeepsFirstTxRouteAndStopsPendingGuidedRetries() {
        val c = CallAudioCalibration()
        c.arm("receiver", guidedNumber = true, requireMic = true)
        c.bind("call", CallAudioCalibration.candidates(listOf(CallMedia.COC, CallMedia.GATT), true, true),
            testPorts = true, prioritizeTx = true)
        val first = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE, SimPath.TX)
        val probe = emit(12)
        assertNull(c.progress()?.manualProbe)
        c.active("call", 0, probe)
        c.retryNumberOnce()
        assertSame(probe, c.progress()?.manualProbe)
        assertEquals(first, c.saveManually(probe))
        assertEquals(first, CallAudioCalibration.decode(c.route!!.encode()))
        assertEquals(CallAudioCalibration.Phase.PASSED, c.phase)
        assertEquals(CallAudioCalibration.Outcome.MANUAL, c.progress()!!.finished.single().outcome)
        assertFalse(c.running || c.micPassed || c.directionsVerified)
        assertNull(c.callId)
        assertNull(c.saveManually(probe))
        assertEquals(GuidedNumber.Answer.IGNORED, c.spokenNumber("call", probe, 12, true, 11000))
    }

    @Test fun manualSaveRejectsStalePromptsAndTemporaryMicrophoneOrVolumeModes() {
        val c = guided()
        val old = emit(42)
        c.active("call", 0, old)
        val current = emit(37)
        c.active("call", 100, current)
        assertNull(c.saveManually(old))
        assertTrue(c.running)
        c.cancel()
        assertNull(c.saveManually(current))
        for (mic in listOf(true, false)) {
            c.arm("receiver", micTrial = mic, guidedNumber = true, minimumVolume = !mic)
            c.bind("call", listOf(CallAudioCalibration.Route(true, CallMedia.COC)))
            c.active("call", 0, current)
            assertNull(c.progress()?.manualProbe)
            assertNull(c.saveManually(current))
        }
    }

    @Test fun onlyCurrentActivationCanSaveThePath() {
        val c = CallAudioCalibration()
        c.arm("receiver", guidedNumber = true, endAfterTest = true)
        assertFalse(c.endAfterTest || c.digital || c.comparing)
        assertFalse(c.accepts("receiver", false))
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC), true, true)
        c.bind("call", routes)
        val old = emit(91)
        c.active("call", 0, old)
        c.speak("call")
        assertFalse(c.reached("call", 14000))
        assertFalse(c.played("call", 8600))
        assertNull(c.confirm())
        c.answerNumber("call", old, '9', 9000)
        val current = emit(32)
        c.active("call", 0, current)
        assertFalse(c.downlinkPlayed)
        c.played("call", 8200)
        assertEquals(GuidedNumber.Answer.IGNORED, c.answerNumber("call", old, '1', 9100))
        assertEquals(GuidedNumber.Answer.IGNORED, c.answerNumber("other", current, '2', 9200))
        assertEquals(GuidedNumber.Answer.FIRST, c.answerNumber("call", current, '3', 9300))
        assertNull(c.confirm())
        assertEquals(GuidedNumber.Answer.PENDING, c.answerNumber("call", current, '2', 9400))
        assertNull(c.confirm())
        assertTrue(c.progress()!!.checkingSpeech)
        assertEquals(GuidedNumber.Answer.IGNORED, c.spokenNumber("call", old, 91, true, 11000))
        assertEquals(GuidedNumber.Answer.CORRECT, c.spokenNumber("call", current, 32, true, 13000))
        assertFalse(c.progress()!!.checkingSpeech)
        assertEquals(routes.first(), c.confirm())
        assertNull(c.number)
        assertEquals(CallAudioCalibration.Phase.PASSED, c.phase)
    }

    @Test fun matchingKeysCannotOverrideWrongUnclearOrMissingSpeech() {
        for ((value, answer) in listOf(53 to GuidedNumber.Answer.SPOKEN_WRONG,
            null to GuidedNumber.Answer.UNCLEAR, null to GuidedNumber.Answer.UNAVAILABLE)) {
            val probe = emit(35)
            assertEquals(GuidedNumber.Answer.IGNORED, probe.spoken(35, true, 7200))
            probe.played(8300)
            probe.key('3', 8900)
            assertEquals(GuidedNumber.Answer.PENDING, probe.key('5', 9500))
            assertEquals(answer, probe.spoken(value, answer != GuidedNumber.Answer.UNAVAILABLE, 13000))
            assertEquals(GuidedNumber.Answer.IGNORED, probe.spoken(35, true, 13200))
        }
    }

    @Test fun briefPromptIsPerCallAndRetryIsBounded() {
        val c = CallAudioCalibration()
        c.arm("receiver", guidedNumber = true)
        val routes = CallAudioCalibration.candidates(listOf(CallMedia.COC), true, true)
        c.bind("call", routes)
        val session = checkNotNull(c.guidedCall)
        val short = ByteArray(GuidedNumber.RETRY_BYTES)
        val first = session.next(bank, short, 0)
        repeat(320) { first.outgoing(900L + it * 20L) }
        assertTrue(session.introduced)
        c.retryNumberOnce()
        c.advance()
        assertEquals(routes.first(), c.route)
        val second = session.next(bank, short, 0)
        repeat(230) { second.outgoing(900L + it * 20L) }
        assertTrue(second.listening(5900))
        c.retryNumberOnce()
        c.advance()
        assertNotEquals(routes.first(), c.route)
        assertFalse(GuidedCall().introduced)
    }

    @Test fun feedbackDoesNotLeakIntoNormalAudio() {
        val feedback = GuidedFeedback(ByteArray(1920) { 5 }, 0)
        val frame = ByteArray(1920)
        val half = ByteArray(960)
        assertTrue(feedback.play(frame, true, 0))
        assertTrue(feedback.play(half, false, 0))
        assertTrue(feedback.play(half, false, 10))
        assertFalse(feedback.play(half, false, 20))
        frame.fill(7)
        assertFalse(feedback.play(frame, true, 20))
        assertTrue(frame.all { it == 7.toByte() })
        assertFalse(GuidedFeedback(frame, 0).play(half, true, 5000))
    }

    @Test fun acceptsOnlyClearPersianDigits() {
        assertEquals(0, PersianDigits.digit("صفر", 0.9, 0.4))
        assertEquals(1, PersianDigits.digit("یه", 0.91, 0.3))
        assertNull(PersianDigits.digit("سه", 0.6, 0.4))
        assertNull(PersianDigits.digit("دو", 1.0, 0.01))
        assertNull(PersianDigits.digit("[unk]", 1.0, 0.3))
        assertNull(PersianDigits.digit("یک", Double.NaN, 0.2))
    }

    @Test fun simReplyCollectedOnceAndDiscardedOnCancellation() {
        val probe = emit(16)
        val half = ByteArray(AudioBridge.FRAME_BYTES / 2) { 7 }
        repeat(519) { assertNull(probe.capture(half)) }
        assertTrue(probe.capture(half)!!.all { it == 7.toByte() })
        assertNull(probe.capture(half))
        val cancelled = emit(28)
        cancelled.discard()
        repeat(520) { assertNull(cancelled.capture(half)) }
    }

    private fun guided(): CallAudioCalibration = CallAudioCalibration().apply {
        arm("receiver", guidedNumber = true)
        bind("call", listOf(CallAudioCalibration.Route(true, CallMedia.COC)))
    }

    @Test fun delayedPlaybackKeepsKeysButStillRequiresAllThreeSignals() {
        for (events in listOf("PKS", "PSK", "KPS", "KSP", "SKP", "SPK")) {
            val c = guided()
            val n = emit(7)
            c.active("call", 0, n)
            events.forEachIndexed { index, event ->
                val now = 8300L + 500 * index
                val complete = when (event) {
                    'P' -> c.played("call", now)
                    'K' -> {
                        assertEquals(GuidedNumber.Answer.FIRST, c.answerNumber("call", n, '0', now))
                        c.answerNumber("call", n, '7', now + 50) == GuidedNumber.Answer.CORRECT
                    }
                    else -> c.spokenNumber("call", n, 7, true, now) == GuidedNumber.Answer.CORRECT
                }
                assertEquals(events, index == 2, complete)
                if (index < 2) assertNull(c.confirm())
            }
            assertNotNull(c.confirm())
        }
    }

    @Test fun ackBetweenDigitsAndStaleOrMissingAck() {
        val c = guided()
        val n = emit(12)
        c.active("call", 0, n)
        assertEquals(GuidedNumber.Answer.FIRST, c.answerNumber("call", n, '1', 8850))
        assertFalse(c.played("call", 8900))
        assertEquals(GuidedNumber.Answer.PENDING, c.answerNumber("call", n, '2', 9200))
        assertEquals(GuidedNumber.Answer.CORRECT, c.spokenNumber("call", n, 12, true, 13000))
        val next = emit(33)
        c.active("call", 0, next)
        c.answerNumber("call", next, '3', 8900)
        c.answerNumber("call", next, '3', 9200)
        assertEquals(GuidedNumber.Answer.PENDING, c.spokenNumber("call", next, 33, true, 13000))
        assertFalse(c.played("other", 14000))
        assertFalse(c.played("call", GuidedNumber.TIMEOUT_MS))
        assertNull(c.confirm())
    }

    @Test fun independentClockPlaysPromptAndClosingClipWithoutMicrophonePackets() {
        val probe = GuidedNumber(bank, 0, 7)
        var time = 0L
        var clip: GuidedFeedback? = null
        var voiced = 0
        var closing = 0
        probe.playToSim({ time }, { time += it }, { time < 15000 }, { clip }) { frame ->
            if (clip != null) {
                assertTrue(frame.all { it == 9.toByte() })
                closing++
            } else if (frame.any { it != 0.toByte() }) voiced++
            if (time == 8000L) {
                assertTrue(probe.listening(time))
                clip = GuidedFeedback(ByteArray(240 * AudioBridge.FRAME_BYTES) { 9 }, time)
            }
        }
        assertEquals(320, voiced)
        assertEquals(240, closing)
        assertTrue(time < 15000)
    }

    @Test fun cancelledClockNeverSendsStaleFramesOrBurstsAfterDelay() {
        var time = 0L
        val sent = mutableListOf<Long>()
        GuidedNumber(bank, 0, 7).playToSim({ time }, { time += it }, { time < 1000 }, { null }) {
            sent.add(time)
            if (time == 20L) time += 845L
        }
        assertEquals(listOf(0L, 20L, 865L, 885L), sent.take(4))
        assertTrue(sent.last() < 1000)
    }

    @Test fun failedAndEmptyTestsReleaseKeypadAndAllTransientState() {
        val c = guided()
        c.active("call", 0, emit(12))
        assertTrue(c.handlesNumberKeys("call"))
        assertFalse(c.handlesNumberKeys("other"))
        c.advance()
        assertEquals(CallAudioCalibration.Phase.FAILED, c.phase)
        assertFalse(c.handlesNumberKeys("call"))
        assertNull(c.callId)
        assertNull(c.guidedCall)
        assertNull(c.waitingFor)
        assertEquals(1, c.progress()!!.finished.size)
        c.arm("receiver", guidedNumber = true)
        c.bind("next", emptyList())
        assertFalse(c.handlesNumberKeys("next"))
        assertNull(c.callId)
    }

    @Test fun recognizerFailureHasItsOwnStatusAndCannotSave() {
        val c = guided()
        val probe = emit(15)
        c.active("call", 0, probe)
        assertEquals(GuidedNumber.Answer.UNAVAILABLE, c.spokenNumber("call", probe, null, false, 13000))
        c.speechUnavailable("other")
        assertTrue(c.running)
        c.speechUnavailable("call")
        assertEquals(CallAudioCalibration.Phase.SPEECH_UNAVAILABLE, c.phase)
        assertFalse(c.handlesNumberKeys("call"))
        assertNull(c.confirm())
    }
}
