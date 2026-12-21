package app.ezcall.receiver

import app.ezcall.android.Opus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdaptiveSpeechPlaybackTest {
    private val payload = byteArrayOf(1)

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
        assertEquals(161L, number(buffer.next()))
        assertEquals(162L, number(buffer.next()))
        assertTrue(buffer.report().contains("trimmed=1"))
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

    private fun number(tick: SpeechTick?) = (tick as SpeechTick.Frame).number

    private fun sample(pcm: ByteArray, index: Int) =
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).getShort(index * 2).toInt()
}
