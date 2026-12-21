package app.ezcall.receiver

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverLanPcmTest {
    @Test
    fun explicitRawOfferIsOnlyAcceptedOnTheUnpinnedWifiPath() {
        assertFalse("Android Receiver must not advertise lan_pcm_10", ReceiverLanPcm.ADVERTISED)
        assertTrue(ReceiverLanPcm.acceptsExplicitOffer(offered = true, pinnedWifi = false))
        assertFalse("Pinned Wi-Fi uses Opus both ways and rejects raw", ReceiverLanPcm.acceptsExplicitOffer(
            offered = true, pinnedWifi = true))
        assertFalse(ReceiverLanPcm.acceptsExplicitOffer(offered = false, pinnedWifi = false))
        assertFalse(ReceiverLanPcm.acceptsExplicitOffer(offered = false, pinnedWifi = true))
    }
}
