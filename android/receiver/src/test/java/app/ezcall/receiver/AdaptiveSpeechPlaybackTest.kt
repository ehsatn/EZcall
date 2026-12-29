package app.ezcall.receiver

import app.ezcall.android.Opus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdaptiveSpeechPlaybackTest {
    private val payload = byteArrayOf(1)

    @Test fun jitteryPairedPacketsDoNotWaitForAnOverflow() {
        val paired = AdaptiveSpeechPlayback(true)
        for (start in listOf(0L, 6L)) {
            val now = 1000L + start * 20L
            repeat(4) { index ->
                assertFalse(paired.offer(payload, start + index, if (index < 2) now else now + 55))
            }
            repeat(4) { assertEquals(start + it, number(paired.next(now = now + 55))) }
            repeat(2) { assertSame(SpeechTick.Missing, paired.next(now = now + 55)) }
            assertNull(paired.next(now = now + 55))
        }
        assertTrue(paired.report().contains("trimmed=0"))
    }

    @Test fun singleAndPairedPacketsPrimeAtDifferentDepths() {
        val single = AdaptiveSpeechPlayback(paired = false)
        val paired = AdaptiveSpeechPlayback(paired = true)
        for (buffer in listOf(single, paired)) {
            buffer.offer(payload, 0)
            assertNull(buffer.next())
            buffer.offer(payload, 1)
            assertNull(buffer.next())
            buffer.offer(payload, 2)
        }
        assertEquals(0L, number(single.next()))
        assertNull(paired.next())
        paired.offer(payload, 3)
        assertEquals(0L, number(paired.next()))
    }

    @Test fun oneMissingPairedNotificationConcealsTwoFramesAndDropsLateAudio() {
        val buffer = AdaptiveSpeechPlayback(paired = true)
        for (number in listOf(0L, 1L, 4L, 5L)) buffer.offer(payload, number)
        assertEquals(0L, number(buffer.next()))
        assertEquals(1L, number(buffer.next()))
        assertSame(SpeechTick.Missing, buffer.next())
        assertSame(SpeechTick.Missing, buffer.next())
        assertTrue(buffer.offer(payload, 2))
        assertEquals(4L, number(buffer.next()))
        assertEquals(5L, number(buffer.next()))
    }

    @Test fun missingFrameExposesTheFollowingPacketForInBandFec() {
        val single = AdaptiveSpeechPlayback(paired = false)
        val first = byteArrayOf(1)
        val third = byteArrayOf(3)
        single.offer(first, 0)
        single.offer(first, 1)
        single.offer(third, 3)
        assertEquals(0L, number(single.next()))
        assertEquals(1L, number(single.next()))
        assertSame(SpeechTick.Missing, single.next())
        assertSame(third, single.fecPacket())
        assertEquals(3L, number(single.next()))
        assertNull(single.fecPacket())

        val gap = AdaptiveSpeechPlayback(paired = false)
        val fourth = byteArrayOf(4)
        gap.offer(first, 0)
        gap.offer(first, 1)
        gap.offer(fourth, 4)
        assertEquals(0L, number(gap.next()))
        assertEquals(1L, number(gap.next()))
        assertSame(SpeechTick.Missing, gap.next())
        assertNull(gap.fecPacket())
        assertSame(SpeechTick.Missing, gap.next())
        assertSame(fourth, gap.fecPacket())
        assertEquals(4L, number(gap.next()))
    }

    @Test fun emptyBluetoothQueueCanWaitUntilThePlaybackDeadline() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        buffer.offer(payload, 0)
        buffer.offer(payload, 1)
        buffer.offer(payload, 2)
        repeat(3) { buffer.next(atDeadline = false) }
        assertSame(SpeechTick.Waiting, buffer.next(atDeadline = false))
        buffer.offer(payload, 3)
        assertEquals(3L, number(buffer.next(atDeadline = false)))
        assertSame(SpeechTick.Missing, buffer.next(atDeadline = true))
    }

    @Test fun stalledStreamRaisesTargetAndCleanPlaybackLowersItAgain() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        buffer.offer(payload, 0)
        buffer.offer(payload, 1)
        buffer.offer(payload, 2)
        repeat(3) { buffer.next() }
        repeat(2) { assertSame(SpeechTick.Missing, buffer.next()) }
        assertNull(buffer.next())
        assertTrue(buffer.report().contains("target=80ms"))
        buffer.offer(payload, 10)
        buffer.offer(payload, 11)
        buffer.offer(payload, 12)
        assertNull(buffer.next())
        buffer.offer(payload, 13)
        repeat(150) { index ->
            assertEquals(10L + index, number(buffer.next()))
            buffer.offer(payload, 14L + index)
        }
        assertTrue(buffer.report().contains("target=60ms"))
        // Reducing the target must not cut the next speech frame.
        assertEquals(160L, number(buffer.next()))
        assertEquals(161L, number(buffer.next()))
        assertTrue(buffer.report().contains("trimmed=0"))
    }

    @Test fun trimOnlyVerifiedSilenceWithAContinuousReserve() {
        val buffer = AdaptiveSpeechPlayback(false)
        val pcm = ByteArray(app.ezcall.android.Opus.FRAME_BYTES)
        repeat(4) { buffer.offer(payload, it.toLong(), receivedAt = it * 20L) }
        assertEquals(0L, number(buffer.next(now = 60)))
        pcm[pcm.lastIndex] = 1
        assertTrue(!buffer.trimQuiet(pcm, 60))
        pcm[pcm.lastIndex] = 0
        assertTrue(!buffer.trimQuiet(pcm, 59))
        assertTrue(buffer.trimQuiet(pcm, 60))
        assertTrue(!buffer.trimQuiet(pcm, 61))
        assertEquals(1L, number(buffer.next(now = 61)))
        assertTrue(!buffer.trimQuiet(pcm, 400))
        assertTrue(buffer.report().contains("quietTrims=1"))
    }

    @Test fun lateDeliveryProtectsReserveAndPairingIsNotJitter() {
        val buffer = AdaptiveSpeechPlayback(false)
        for ((i, ms) in listOf(0L, 20L, 40L, 90L).withIndex()) buffer.offer(payload, i.toLong(), ms)
        assertEquals(0L, number(buffer.next(now = 90)))
        assertFalse(buffer.trimQuiet(ByteArray(Opus.FRAME_BYTES), 90))
        assertTrue(buffer.report().contains("jitterMs=30"))
        val paired = AdaptiveSpeechPlayback(true)
        repeat(5) { paired.offer(payload, it.toLong(), receivedAt = (it / 2) * 40L) }
        assertEquals(0L, number(paired.next(now = 80)))
        assertTrue(paired.report().contains("jitterMs=0"))
        assertTrue(paired.trimQuiet(ByteArray(Opus.FRAME_BYTES), 80))
    }

    @Test fun backlogAndRoutePauseDiscardOldAudio() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        buffer.offer(payload, 0)
        buffer.offer(payload, 1)
        buffer.offer(payload, 2)
        assertEquals(0L, number(buffer.next()))
        for (number in 3L..8L) buffer.offer(payload, number)
        assertEquals(4L, number(buffer.next()))
        buffer.clear()
        assertNull(buffer.next())
        assertTrue(buffer.offer(payload, 8))
        buffer.offer(payload, 9)
        buffer.offer(payload, 10)
        buffer.offer(payload, 11)
        assertEquals(9L, number(buffer.next()))
    }

    @Test fun stalledPlaybackDropsOldSpeechAndReprimesFromFreshAudioAfterTwelveMinutes() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        val callFrames = 12L * 60 * 50
        repeat(3) { buffer.offer(payload, it.toLong(), receivedAt = it * 20L) }
        for (frame in 0 until callFrames) {
            val now = (frame + 2) * 20
            assertEquals(frame, number(buffer.next(now = now)))
            buffer.offer(payload, frame + 3, receivedAt = now + 20)
        }
        val recoveredAt = (callFrames + 50) * 20
        repeat(3) { buffer.offer(payload, callFrames + 3 + it, receivedAt = recoveredAt) }
        assertEquals(callFrames + 3, number(buffer.next(now = recoveredAt)))
        assertTrue(buffer.report().contains("expired=2"))
    }

    // Raw 10 ms playout is retained for future negotiation. The Android Receiver currently
    // negotiates Opus downlink only (BleReceiver.ready omits lan_pcm_10), so these checks keep
    // the dormant buffer honest without claiming it is active in Android diagnostics.
    @Test fun retainedUnnegotiatedRawQueueFitsPowerSaveBursts() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        repeat(16) { number ->
            assertFalse(buffer.offer(payload, number.toLong(), receivedAt = 0, raw = true))
        }
        assertTrue(buffer.offer(payload, 16, receivedAt = 0, raw = true))
        assertTrue(buffer.report().contains("trimmed=1"))
        assertEquals(1L, number(buffer.next(now = 0)))
        repeat(15) { index -> assertEquals(2L + index, number(buffer.next(now = 0))) }
    }

    @Test fun retainedUnnegotiatedRawBurstsRetainMoreThanOneHundredMillisecondsWithoutTrimming() {
        val buffer = AdaptiveSpeechPlayback(paired = false)
        repeat(12) { number ->
            assertFalse(buffer.offer(payload, number.toLong(), receivedAt = 0, raw = true))
        }
        assertTrue(buffer.report().contains("trimmed=0"))
        repeat(12) { index -> assertEquals(index.toLong(), number(buffer.next(now = 0))) }
        assertTrue(buffer.report().contains("target=20ms"))
    }

    @Test fun retainedUnnegotiatedRawJitterBufferUsesRawAgeAndGrowsToABoundedTarget() {
        val stale = AdaptiveSpeechPlayback(paired = false)
        stale.offer(payload, 0, receivedAt = 0, raw = true)
        stale.offer(payload, 1, receivedAt = 0, raw = true)
        assertNull(stale.next(now = 180))
        assertTrue(stale.report().contains("expired=2"))

        val buffer = AdaptiveSpeechPlayback(paired = false)
        var expectedTarget = 2
        var frame = 0L
        repeat(12) {
            repeat(expectedTarget) {
                assertFalse(buffer.offer(payload, frame++, receivedAt = 0, raw = true))
            }
            val first = frame - expectedTarget
            repeat(expectedTarget) { index ->
                assertEquals(first + index, number(buffer.next(now = 0)))
            }
            assertSame(SpeechTick.Missing, buffer.next(now = 0))
            assertSame(SpeechTick.Missing, buffer.next(now = 0))
            assertNull(buffer.next(now = 0))
            expectedTarget = minOf(12, expectedTarget + 1)
            assertTrue(buffer.report().contains("target=${expectedTarget * 10}ms"))
        }
        assertTrue(buffer.report().contains("target=120ms"))
    }

    @Test fun concealmentCrossfadesAndEndsAfterTwoFrames() {
        val concealment = SpeechConcealment()
        assertNull(concealment.gap())
        val voice = ByteArray(Opus.FRAME_BYTES).also {
            val samples = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (samples.hasRemaining()) samples.put(10_000.toShort())
        }
        concealment.audio(voice)
        val first = checkNotNull(concealment.gap()).copyOf()
        val second = checkNotNull(concealment.gap()).copyOf()
        assertEquals(Opus.FRAME_BYTES, first.size)
        assertTrue(sample(first, 0) in 9_000..10_000)
        assertTrue(sample(first, 959) > sample(second, 959))
        assertEquals(0, sample(second, 959))
        assertNull(concealment.gap())
        val resumed = concealment.audio(voice.copyOf())
        assertTrue(sample(resumed, 0) < sample(resumed, 200))
        concealment.reset()
        assertNull(concealment.gap())
    }

    @Test fun reserveOnlyGrowsOnVariableDelivery() {
        val stream = AdaptiveSpeechPlayback(false)
        listOf(10L, 30L, 70L).forEachIndexed { index, at -> stream.offer(payload, index.toLong(), at) }
        val fresh = AdaptiveSpeechPlayback(false)
        listOf(10L, 15L, 35L).forEachIndexed { index, at -> fresh.offer(payload, index.toLong(), at) }
        assertEquals(0L, number(stream.next(now = 70)))
        assertNull(fresh.next(now = 35))
        fresh.offer(payload, 3L, 55)
        assertEquals(0L, number(fresh.next(now = 55)))
    }

    @Test fun pitchContinuesAcrossAnUnrecoveredGap() {
        val audio = SpeechConcealment()
        val frame = ByteBuffer.allocate(Opus.FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(Opus.FRAME_SAMPLES) { frame.putShort((10000 * kotlin.math.sin(it * Math.PI / 100)).toInt().toShort()) }
        audio.audio(frame.array())
        val gap = checkNotNull(audio.gap())
        assertTrue(sample(gap, 290) > 9500)
        assertTrue(sample(gap, 390) < -9500)
    }

    private fun number(tick: SpeechTick?) = (tick as SpeechTick.Frame).number

    private fun sample(pcm: ByteArray, index: Int) =
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(index * 2).toInt()
}
