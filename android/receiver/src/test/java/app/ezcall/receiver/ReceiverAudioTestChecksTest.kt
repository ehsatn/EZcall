package app.ezcall.receiver

import app.ezcall.android.AudioTestLog
import app.ezcall.android.AudioTestMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

class ReceiverAudioTestChecksTest {
    @Test fun muteInvalidatesInFlightReadsAndQueuedOutputAcrossRapidUnmute() {
        val mute = MicrophoneMute()
        val queuedBeforeMute = mute.state
        assertTrue(mute.accepts(queuedBeforeMute))

        mute.setMuted(true)
        val readWhileMuted = mute.state
        assertFalse(mute.accepts(queuedBeforeMute))
        assertFalse(mute.accepts(readWhileMuted))

        mute.setMuted(false)
        val freshCapture = mute.state
        mute.setMuted(false)
        assertFalse(mute.accepts(queuedBeforeMute))
        assertFalse(mute.accepts(readWhileMuted))
        assertTrue(mute.accepts(freshCapture))
    }

    @Test fun captureCanResumeAfterBriefSilenceButWaitingHasAFixedDeadline() {
        val interruption = MicrophoneInterruption()
        var pauses = 0
        assertTrue(interruption.waiting(silenced = true, now = 0) { pauses++ })
        assertTrue(interruption.waiting(silenced = true, now = 100) { pauses++ })
        assertFalse(interruption.waiting(silenced = false, now = 200) { pauses++ })
        assertEquals(1, pauses)

        assertTrue(interruption.waiting(silenced = true, now = 300) { pauses++ })
        assertTrue(interruption.waiting(silenced = true, now = 5_299) { pauses++ })
        assertThrows(IllegalStateException::class.java) {
            interruption.waiting(silenced = true, now = 5_300) { pauses++ }
        }
        assertEquals(2, pauses)
    }

    @Test
    fun downlinkGapsUseThePacketDurationWithinEachRouteAndFormat() {
        val reception = ReceiverDownlinkReception()
        val wifi = ReceiverCallTransport.WIFI
        val ble = ReceiverCallTransport.BLUETOOTH

        assertNull(reception.record(1, wifi, raw = true, paired = true))
        assertNull(reception.record(3, wifi, raw = true, paired = true))
        assertEquals("Wi-Fi PCM downlink RX: received=2 missingInSpan=1 missingAudioMs=10",
            reception.record(8, ble, raw = false, paired = false))

        assertNull(reception.record(10, ble, raw = false, paired = false))
        assertEquals("BLE downlink RX: received=2 missingInSpan=1 missingAudioMs=20",
            reception.record(15, ble, raw = false, paired = true))

        assertNull(reception.record(17, ble, raw = false, paired = true))
        assertEquals("BLE downlink RX: received=2 missingInSpan=1 missingAudioMs=40", reception.finish())
        assertNull(reception.finish())
    }

    @Test
    fun realCallReportSharesTimingAndCountersWithoutATestId() {
        var now = 10L
        val report = AudioTestLog("Receiver") { now }
        now += 620
        report.add("Microphone capture gap: 620ms")
        report.count(AudioTestMetric.UPLINK_QUEUE_DROPPED, 3)

        val output = report.text("ezcall Receiver real-call audio report")
        assertTrue(output.startsWith("ezcall Receiver real-call audio report\n"))
        assertTrue(output.contains("+620 ms  Microphone capture gap: 620ms"))
        assertTrue(output.contains("UPLINK_QUEUE_DROPPED=3"))
        assertFalse(output.contains("Test ID:"))
    }

    @Test
    fun playbackCountersSeparateConcealmentFromDecodedFrames() {
        val counters = PlaybackCounters()
        counters.decodedFrame()
        counters.failedDecode()
        counters.concealedFrame(fallbackGap = true)
        counters.concealedFrame(fallbackGap = false)
        assertEquals(
            "Live AudioTrack: decoded=1 concealed=2 empty=1 repaired=1 samples=960",
            counters.summary(960),
        )
        // Consecutive PLC stays bounded until a real decoded frame resets it.
        counters.concealedFrame(fallbackGap = false)
        assertEquals(2, counters.concealed)
        counters.decodedFrame()
        counters.concealedFrame(fallbackGap = false)
        assertEquals(3, counters.concealed)
        assertEquals(2, counters.decoded)
    }

    @Test
    fun livePlaybackBuffersTheStartupBurstWhileRoutingIsPending() {
        val routing = CompletableFuture<Unit>()
        val live = ReceiverAudio(routing, {}, {})
        val frame = byteArrayOf(1)
        try {
            repeat(5) { assertFalse(live.offer(frame, null, receivedAt = 0)) }
            assertTrue(live.offer(frame, null, receivedAt = 0))
        } finally {
            live.close()
            routing.complete(Unit)
        }
    }
}
