package app.ezcall.android

import app.ezcall.android.SenderNetworkControl.HotspotStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture

class SenderNetworkControlTest {
    @Test fun directHotspotIsLimitedToTheVerifiedAndroid81Firmware() {
        val model = "hanofer 5300 4G"
        val build = "1721448493"
        assertTrue(SenderNetworkControl.supportsHotspotOnly(27, model, build))
        assertFalse(SenderNetworkControl.supportsHotspotOnly(26, model, build))
        assertFalse(SenderNetworkControl.supportsHotspotOnly(28, model, build))
        assertFalse(SenderNetworkControl.supportsHotspotOnly(27, model, "other"))
        assertFalse(SenderNetworkControl.supportsHotspotOnly(27, "other", build))
    }

    @Test fun hotspotOnlyNeverExposesOrAcceptsDataAndCombinedInternetControls() {
        val limited = SenderNetworkControl.Access.HOTSPOT_ONLY
        assertEquals(listOf(SenderNetwork.HOTSPOT), SenderNetwork.entries.filter(limited::permits))
        assertTrue(SenderNetwork.entries.all(SenderNetworkControl.Access.INTERNET::permits))
    }

    @Test fun hotspotReadsAndUnconfirmedChangesNeverStartTethering() {
        fun unexpectedChange(target: Boolean): Boolean = error("Unexpected change to $target")
        assertEquals(HotspotStatus(false), SenderNetworkControl.checkHotspot(null, { true }, { false }, ::unexpectedChange))
        assertEquals(HotspotStatus(null, false), SenderNetworkControl.checkHotspot(true, { false }, { false }, ::unexpectedChange))
        assertEquals(HotspotStatus(null, false), SenderNetworkControl.checkHotspot(true, { true }, { null }, ::unexpectedChange))
        for (target in listOf(true, false)) {
            assertEquals(HotspotStatus(target, true),
                SenderNetworkControl.checkHotspot(target, { true }, { target }, ::unexpectedChange))
        }
    }

    @Test fun hotspotConfirmationMustMatchTheFinalReportedState() {
        for (target in listOf(true, false)) {
            var enabled = !target
            assertEquals(HotspotStatus(!target, false),
                SenderNetworkControl.checkHotspot(target, { true }, { enabled }) { true })
            assertEquals(HotspotStatus(!target, false),
                SenderNetworkControl.checkHotspot(target, { true }, { enabled }) { throw SecurityException() })
            assertEquals(HotspotStatus(target, true),
                SenderNetworkControl.checkHotspot(target, { true }, { enabled }) { enabled = it; true })
        }
    }

    @Test fun onlyStableHotspotStatesExposeAControl() {
        assertEquals(false, SenderNetworkControl.hotspotEnabled(11))
        assertEquals(false, SenderNetworkControl.hotspotEnabled(14))
        assertEquals(true, SenderNetworkControl.hotspotEnabled(13))
        for (unknown in listOf(10, 12, 0, null)) {
            assertEquals(null, SenderNetworkControl.hotspotEnabled(unknown))
        }
    }

    @Test fun enablingStartsMobileDataBeforeHotspotAndDisablingReversesTheOrder() {
        for (enabled in listOf(true, false)) {
            val changes = mutableListOf<Pair<SenderNetwork, Boolean>>()
            var wifiChanged = false
            assertTrue(SenderNetworkControl.setInternet(enabled, ensureWifiOff = {
                assertEquals(listOf(SenderNetwork.MOBILE_DATA to true), changes)
                wifiChanged = true
                true
            }) { setting, value ->
                changes.add(setting to value)
            })
            val enableOrder = listOf(SenderNetwork.MOBILE_DATA, SenderNetwork.HOTSPOT)
            assertEquals((if (enabled) enableOrder else enableOrder.reversed()).map { it to enabled }, changes)
            assertEquals(enabled, wifiChanged)
        }
    }

    @Test fun disablingKeepsMobileDataOnIfHotspotCouldNotStop() {
        val changes = mutableListOf<SenderNetwork>()
        assertFalse(SenderNetworkControl.setInternet(false, ensureWifiOff = { error("Unexpected Wi-Fi change") }) { setting, _ ->
            changes.add(setting)
            false
        })
        assertEquals(listOf(SenderNetwork.HOTSPOT), changes)
    }

    @Test fun confirmsSlowHotspotEvenWhileCallbackIsPending() {
        val callback = CompletableFuture<Int>()
        var time = 0L

        assertTrue(SenderNetworkControl.waitForHotspotStart(callback, { time }, { time += it }) {
            time >= 15_000
        })
        assertEquals(15_000L, time)
        assertFalse(callback.isDone)
    }

    @Test fun reportsRejectionAsSoonAsAndroidReturnsIt() {
        val callback = CompletableFuture<Int>()
        var time = 0L

        assertThrows(IllegalStateException::class.java) {
            SenderNetworkControl.waitForHotspotStart(callback, { time }, {
                time += it
                if (time == 1_000L) callback.complete(5)
            }) { false }
        }
        assertEquals(1_000L, time)
    }

    @Test fun acceptedRequestStillNeedsTheHotspotToTurnOn() {
        var time = 0L
        val callback = CompletableFuture.completedFuture(0)

        assertFalse(SenderNetworkControl.waitForHotspotStart(callback, { time }, { time += it }) { false })
        assertEquals(16_000L, time)
    }
}
