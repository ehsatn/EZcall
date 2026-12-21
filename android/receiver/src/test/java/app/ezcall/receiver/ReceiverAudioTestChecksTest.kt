package app.ezcall.receiver

import android.content.ContextWrapper
import android.content.pm.PackageManager
import app.ezcall.android.AudioTestLog
import app.ezcall.android.AudioTestMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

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
    fun downlinkGapsUseThePacketDurationWithinEachRouteAndRetainedFormat() {
        // The raw Wi-Fi PCM format reporting is retained even though the Android Receiver
        // currently negotiates Opus downlink only and never advertises lan_pcm_10.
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
    fun playbackCountersCountSyntheticGapFramesAsBothConcealedAndRepaired() {
        val counters = PlaybackCounters()
        counters.decodedFrame()
        counters.failedDecode()
        counters.concealedFrame()
        counters.concealedFrame()
        assertEquals(
            "Live AudioTrack: decoded=1 concealed=2 empty=1 repaired=2 samples=960",
            counters.summary(960),
        )
        // There is no separate native PLC path: synthetic gap frames stay bounded and both
        // counters advance together until a real decoded frame resets the gap.
        counters.concealedFrame()
        assertEquals(2, counters.concealed)
        assertEquals(2, counters.repaired)
        counters.decodedFrame()
        counters.concealedFrame()
        assertEquals(3, counters.concealed)
        assertEquals(3, counters.repaired)
        assertEquals(2, counters.decoded)
    }


    @Test
    fun audioTestLogSerializesConcurrentAddsCountsTextAndDeviceDescription() {
        val log = AudioTestLog("Receiver") { 0L }
        val start = CountDownLatch(1)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val context = object : ContextWrapper(null) {
            override fun getPackageName(): String = "app.ezcall.receiver"
            override fun getPackageManager(): PackageManager = throw UnsupportedOperationException("unavailable")
        }
        val workers = mutableListOf<Thread>()
        val done = CountDownLatch(7)
        for (writer in 0 until 4) {
            workers += thread(name = "test-log-writer-$writer") {
                try {
                    start.await()
                    repeat(50) { index ->
                        log.add("entry $writer-$index")
                        log.count(AudioTestMetric.UPLINK_QUEUED)
                    }
                } catch (error: Throwable) {
                    errors += error
                } finally {
                    done.countDown()
                }
            }
        }
        repeat(2) { reader ->
            workers += thread(name = "test-log-reader-$reader") {
                try {
                    start.await()
                    repeat(100) { log.text() }
                } catch (error: Throwable) {
                    errors += error
                } finally {
                    done.countDown()
                }
            }
        }
        workers += thread(name = "test-log-device") {
            try {
                start.await()
                repeat(50) { log.describeDevice(context) }
            } catch (error: Throwable) {
                errors += error
            } finally {
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        workers.forEach { it.join(5_000) }
        assertTrue("Concurrent AudioTestLog access threw: $errors", errors.isEmpty())
        val output = log.text()
        assertTrue(output.contains("UPLINK_QUEUED=200"))
        assertTrue(output.contains(", Android "))
        assertTrue(output.contains("app "))
        assertFalse(output.contains("Test ID:"))
        val entryCount = output.lines().count { it.startsWith("+") }
        assertTrue(entryCount in 1..160)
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
