package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Test

class BleAudioMetricsTest {
    @Test fun queueP95UsesOnlySubmittedPackets() {
        val delay = BleAudioQueueDelay()
        assertEquals("queueSamples=0", delay.report())
        repeat(19) { delay.record(3) }
        delay.record(76)
        assertEquals("queueSamples=20 queueP95Ms=3 queueMaxMs=76", delay.report())
    }

    @Test fun sequenceGapsExcludeTheFirstAndLastEdgesAndNormalizeByPacketSize() {
        val reception = BleAudioReception()
        listOf(5L, 6L, 6L, 8L, 10L).forEach(reception::record)
        assertEquals("received=4 missingInSpan=2 missingAudioMs=40", reception.report(20))
        assertEquals("received=4 missingInSpan=2 missingAudioMs=80", reception.report(40))
    }
}
