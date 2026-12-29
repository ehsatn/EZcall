package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

class AudioRecoveryTest {
    @Test fun mi10TProOnlyProbesUntouchedStartupSilenceOnce() {
        val probe = SilentWriteProbe()
        val firmware = SenderFirmware.profile("M2007J3SG", "5b283f610a")
        fun attempt(fw: SenderFirmware = firmware, sim: SimPath = SimPath.SYSTEM, redirect: Boolean = false,
                    waiting: Boolean = true, offset: Int = 0, tone: Boolean = false) =
            probe.reserveStartup(fw, sim, redirect, waiting, offset, tone)
        assertFalse(attempt(SenderFirmware.STANDARD))
        assertFalse(attempt(sim = SimPath.TX))
        assertFalse(attempt(redirect = true))
        assertFalse(attempt(waiting = false))
        assertFalse(attempt(offset = 2))
        assertFalse(attempt(tone = true))
        assertTrue(attempt())
        assertFalse(attempt())
    }

    @Test fun onlyOneSilentProbeForACompletelyBlockedLiveFrame() {
        val probe = SilentWriteProbe()
        assertFalse(probe.reserve(2, false, false))
        assertFalse(probe.reserve(0, true, false))
        assertFalse(probe.reserve(0, false, true))
        assertTrue(probe.reserve(0, false, false))
        assertFalse(probe.reserve(0, false, false))
    }

    private val primary = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE)
    private val backup = primary.copy(sim = SimPath.BOTH)

    @Test fun comparisonKeepsOnlyVerifiedAndIsolatedBackups() {
        val c = CallAudioCalibration()
        c.arm("device", compare = true)
        c.bind("id", listOf(primary), testPorts = true)
        while (c.running && c.route != null) {
            val current = checkNotNull(c.route)
            c.active("id", 0)
            c.played("id", 5_000)
            c.speak("id")
            c.played("id", 14_000)
            assertFalse(c.verifiedCandidate())
            if (current.sim != SimPath.RX) {
                val direct = if (current.sim == SimPath.TX) DirectCallPaths.UNKNOWN else DirectCallPaths.NONE
                c.packet(true)
                if (current == backup) c.packet(false)
                c.reached("id", 15_000, direct)
                assertTrue(c.verifiedCandidate())
            }
            c.advance()
        }
        assertEquals(backup, c.backup())
        assertEquals(primary, c.confirm())
        assertNull(c.backup())
    }

    @Test fun backupMustMatchWinnerFirmwareAndTransport() {
        fun stored(route: CallAudioCalibration.Route) = "build|${primary.encode()}#${route.encode()}"
        assertEquals(backup, UplinkHealth.decodeBackup(stored(backup), "build", primary))
        assertNull(UplinkHealth.decodeBackup(stored(backup), "updated", primary))
        assertNull(UplinkHealth.decodeBackup(stored(backup), "build", primary.copy(sim = SimPath.TX)))
        for (invalid in listOf(primary, primary.copy(media = CallMedia.WIFI),
            primary.copy(method = HandsetMethod.GAIN), primary.copy(method = HandsetMethod.LOW))) {
            assertNull(UplinkHealth.decodeBackup(stored(invalid), "build", primary))
        }
    }

    @Test fun backupRespectsLockedModeAndDoesNotCycleToSystemWinner() {
        val manual = CallAudioRoute("id", true, false, false)
        val next = checkNotNull(manual.afterFailure(SimPath.SYSTEM, primary, backup))
        assertTrue(next.usingBackup)
        assertNull(next.afterFailure(SimPath.BOTH, primary, backup))
        assertNull(manual.afterFailure(SimPath.SYSTEM, primary, primary.copy(normal = false)))
        assertNull(manual.afterFailure(SimPath.SYSTEM, primary, backup.copy(media = CallMedia.WIFI)))
        assertNull(manual.afterFailure(SimPath.SYSTEM, backup, primary))
        val automatic = manual.copy(canSwitch = true)
        val alternate = checkNotNull(automatic.afterFailure(SimPath.SYSTEM, primary, primary.copy(normal = false)))
        assertFalse(alternate.normal)
        assertFalse(alternate.canSwitch)
        assertNull(alternate.afterFailure(SimPath.SYSTEM, primary, backup))
    }

    @Test fun twoPortFailuresHaveOnlyOneSystemRetryInLockedMode() {
        val plan = CallAudioRoute("id", true, false, false)
        val rx = primary.copy(sim = SimPath.RX)
        val next = checkNotNull(plan.afterFailure(SimPath.RX, rx, backup))
        assertTrue(next.usingBackup)
        val system = checkNotNull(next.afterFailure(SimPath.BOTH, rx, backup))
        assertTrue(system.useSystem)
        assertFalse(system.usingBackup)
        assertNull(system.afterFailure(SimPath.SYSTEM, rx, backup))
    }

    @Test fun allOutputPathsRejectMirroringAndLocalSinks() {
        for (path in SimPath.entries) {
            assertFalse(path.acceptsOutput(2, 1, 1, true))
            assertFalse(path.acceptsOutput(1, 1, 1, false))
            assertTrue(path.acceptsOutput(1, 1, 1, true))
            assertEquals(path == SimPath.SYSTEM, path.acceptsOutput(0, null, null, false))
            assertEquals(!path.tx, path.acceptsOutput(1, 1, 2, true))
        }
    }

    private fun samples(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it.toShort()) }
        }.array()

    @Test fun stereoHandlesSilentAndInvertedChannelsAndFullScale() {
        val decoder = StereoDownlink(4)
        val expected = samples(-32768, 32767)
        assertArrayEquals(expected, decoder.convert(samples(-32768, 0, 32767, 0)))
        assertArrayEquals(expected, decoder.convert(samples(0, -32768, 0, 32767)))
        assertArrayEquals(expected, decoder.convert(samples(-32768, 32767, 32767, -32768)))
        assertArrayEquals(expected, decoder.convert(samples(-32768, -32768, 32767, 32767)))
        assertArrayEquals(samples(1000, -2000), decoder.convert(samples(800, 1200, -2200, -1800)))
    }

    @Test fun stereoPreservesFrameDurationAcrossRatesAndTransports() {
        for (size in listOf(AudioBridge.FRAME_BYTES, LanPcm.FRAME_BYTES)) {
            for (rate in TelephonyPcm.rates) {
                val monoBytes = size * rate / AudioBridge.SAMPLE_RATE
                val mono = StereoDownlink(monoBytes).convert(ByteArray(monoBytes * 2))
                val wire = TelephonyPcm.converter(rate, true, size)?.convert(mono) ?: mono
                assertArrayEquals(ByteArray(size), wire)
            }
        }
    }

    @Test fun trimOnlyExcessSilenceAfterStartup() {
        val voice = AudioBridge.UplinkPcm()
        val silent = ByteArray(AudioBridge.FRAME_BYTES)
        val speech = silent.copyOf().apply { this[lastIndex] = 1 }
        val queue = ArrayDeque<AudioBridge.QueuedPcm>()
        fun add(bytes: ByteArray, time: Long) = queue.add(AudioBridge.QueuedPcm(bytes, time))
        add(silent, 0)
        add(silent, 20)
        repeat(3) { add(speech, 40L + it * 20) }
        assertSame(silent, voice.poll(queue, 80))
        assertEquals(0, voice.trimmedFrames)
        assertSame(speech, voice.poll(queue, 100))
        assertEquals(1, voice.trimmedFrames)
        assertEquals(2, queue.size)
        add(silent, 100)
        add(silent, 120)
        assertSame(speech, voice.poll(queue, 120))
        assertEquals(1, voice.trimmedFrames)
        assertEquals(0, voice.expiredFrames)
    }

    @Test fun wifiBurstAndExtraReserveArePreserved() {
        for (wifi in listOf(true, false)) {
            val voice = AudioBridge.UplinkPcm(extraBufferFrames = 2)
            val queue = ArrayDeque<AudioBridge.QueuedPcm>()
            repeat(7) { queue.add(AudioBridge.QueuedPcm(ByteArray(AudioBridge.FRAME_BYTES), 0, wifi)) }
            assertNotNull(voice.poll(queue, 0))
            assertNotNull(voice.poll(queue, 20))
            assertNotNull(voice.poll(queue, 100))
            assertEquals(0, voice.trimmedFrames)
        }
    }

    @Test fun onlyKnownChannelCountsEnterReports() {
        val prefix = "attempt=1 stage=ended route=normal voiced_ms=0 received_ms=0 rx_channels="
        for (count in 0..3) assertEquals(count.takeIf { it in 1..2 }, AudioDiagnostics.attempt(prefix + count)?.get("rx_channels"))
        assertTrue("rx_channels" in AudioDiagnostics.extendedFields)
    }
}
