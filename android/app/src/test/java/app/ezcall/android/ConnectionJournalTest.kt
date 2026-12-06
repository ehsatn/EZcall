package app.ezcall.android

import app.ezcall.android.ConnectionJournal.Code
import app.ezcall.android.ConnectionJournal.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionJournalTest {
    @Test fun encodesAndDecodesEntries() {
        val entry = Entry(1_700_000_000_000, Code.BLE_DROPPED, "Gatt closed by stack, status=8")
        assertEquals(entry, ConnectionJournal.decode(ConnectionJournal.encode(entry)))
        assertNull(ConnectionJournal.decode("not a line"))
        assertNull(ConnectionJournal.decode("12\tNO_SUCH_CODE\tx"))
    }

    @Test fun cleanKeepsShortPlainDetails() {
        assertEquals("route=normal, downlink=40ms", ConnectionJournal.clean("route=normal, downlink=40ms"))
        assertEquals("tabnewline", ConnectionJournal.clean("tab\tnew\nline"))
        assertEquals(96, ConnectionJournal.clean("x".repeat(200)).length)
    }

    @Test fun summarizesDropsAgainstConnectedTime() {
        val hour = 3_600_000L
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.RELAY_START),
            Entry(0, Code.BLE_AUTHENTICATED),
            Entry(hour, Code.BLE_DROPPED, "Gatt closed by stack, status=8"),
            Entry(hour + 1_000, Code.BLE_HANDSHAKE_TIMEOUT),
            Entry(hour + 2_000, Code.BLE_AUTHENTICATED),
            Entry(2 * hour + 2_000, Code.BLE_DROPPED, "Gatt closed by stack, status=19"),
            Entry(2 * hour + 3_000, Code.RELAY_UNCLEAN_RESTART, "process ended"),
            Entry(2 * hour + 4_000, Code.RELAY_UNCLEAN_RESTART, "after reboot")
        ))
        assertEquals(2, summary.drops)
        assertEquals(2 * hour, summary.connectedMs)
        assertEquals(1.0, summary.dropsPerHour!!, 0.001)
        assertEquals(1, summary.handshakeTimeouts)
        assertEquals(1, summary.uncleanRestarts)
        assertEquals(1, summary.reboots)
        assertEquals(listOf("Gatt closed by stack" to 2), summary.dropReasons)
    }

    @Test fun keepsConnectedTimeWhileAnyReceiverStaysLinked() {
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.BLE_AUTHENTICATED),
            Entry(1_000, Code.BLE_AUTHENTICATED),
            Entry(2_000, Code.BLE_DROPPED, "Bluetooth link lost"),
            Entry(120_000, Code.BLE_SERVER_RESTART, "Reconnecting Bluetooth.")
        ))
        assertEquals(120_000, summary.connectedMs)
        assertEquals(1, summary.serverRestarts)
    }

    @Test fun countsAudioOutcomes() {
        val summary = ConnectionJournal.summarize(listOf(
            Entry(0, Code.AUDIO_OFFERED), Entry(1, Code.AUDIO_FAILED, "Android route failed, routeFailed=true"),
            Entry(2, Code.AUDIO_ROUTE_SWITCH, "to=normal"), Entry(3, Code.AUDIO_OFFERED), Entry(4, Code.AUDIO_ACTIVE)
        ))
        assertEquals(2, summary.audioOffered)
        assertEquals(1, summary.audioActive)
        assertEquals(1, summary.routeSwitches)
        assertEquals(listOf("Android route failed" to 1), summary.audioFailures)
        assertNull(summary.dropsPerHour)
    }
}
