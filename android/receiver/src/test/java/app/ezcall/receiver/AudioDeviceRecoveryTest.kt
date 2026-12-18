package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioDeviceRecoveryTest {
    @Test fun repeatedStallsAreBoundedButIsolatedLossesInLongCallsRecover() {
        val repairs = DeviceRepairs()
        assertEquals(true, repairs.reserve(0))
        assertEquals(true, repairs.reserve(100))
        assertEquals(false, repairs.reserve(200))
        assertEquals(false, repairs.reserve(60_199))
        assertEquals(true, repairs.reserve(120_199))
        for (minute in 3..30) assertEquals(true, repairs.reserve(minute * 60_000L + 200))
    }

    @Test fun transientRouteLossReopensOnlyWhileActive() {
        var attempts = 0
        runAudioDevice({ true }, {}) {
            if (++attempts == 1) throw AudioDeviceLost("speaker")
        }
        assertEquals(2, attempts)
        var active = true
        runAudioDevice({ active }, { active = false }) {
            attempts++
            throw AudioDeviceLost("ended")
        }
        assertEquals(3, attempts)
    }

    @Test fun persistentLossIsBoundedAndOtherErrorsPropagate() {
        var attempts = 0
        assertThrows(AudioDeviceLost::class.java) {
            runAudioDevice({ true }, {}) { attempts++; throw AudioDeviceLost("lost") }
        }
        assertEquals(3, attempts)
        assertThrows(SecurityException::class.java) {
            runAudioDevice({ true }, {}) { attempts++; throw SecurityException() }
        }
        assertEquals(4, attempts)
    }
}
