package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSubscriptionTest {
    @Test fun accessoryScanResponseKeepsTheMarkerWhenTheNameDoesNotFit() {
        assertTrue(fitsAccessoryAdvertisementName("123456789"))
        assertFalse(fitsAccessoryAdvertisementName("1234567890"))
        assertTrue(fitsAccessoryAdvertisementName("اندر"))
        assertFalse(fitsAccessoryAdvertisementName("اندرو"))
        assertFalse(fitsAccessoryAdvertisementName(null))
    }

    @Test fun missingAdvertisementCallbackRetriesBeforeRestartingGatt() {
        assertTrue(restartGattOnDiscoveryTimeout(serviceAdded = false, hasPeers = false, advertisingRetried = false))
        assertFalse(restartGattOnDiscoveryTimeout(serviceAdded = true, hasPeers = false, advertisingRetried = false))
        assertTrue(restartGattOnDiscoveryTimeout(serviceAdded = true, hasPeers = false, advertisingRetried = true))
        assertFalse(restartGattOnDiscoveryTimeout(serviceAdded = true, hasPeers = true, advertisingRetried = true))
    }

    @Test fun affectedA17FirmwareKeepsBleDiscoveryDuringCallAudio() {
        assertFalse(SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7").pauseDiscoveryForAudio)
        assertFalse(SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7_OXM7DZJ7").pauseDiscoveryForAudio)
        assertTrue(SenderFirmware.profile("SM-A175F", "A175FXXU8").pauseDiscoveryForAudio)
        assertTrue(SenderFirmware.profile("SM-A055F", "A175FXXU7DZJ7").pauseDiscoveryForAudio)
    }

    @Test fun audioRequiresBothSubscriptionAndAUsableMtu() {
        assertFalse(bleAudioAvailable(subscribed = true, mtu = 23))
        assertFalse(bleAudioAvailable(subscribed = false, mtu = 293))
        assertTrue(bleAudioAvailable(subscribed = true, mtu = 293))
    }

    @Test fun cachedSubscriptionsCanBeResetBeforeTheSenderAdoptsTheLink() {
        assertEquals(false, cccdSubscription(byteArrayOf(0, 0), audio = false, canEnable = false))
        assertEquals(false, cccdSubscription(byteArrayOf(0, 0), audio = true, canEnable = false))
        assertNull(cccdSubscription(byteArrayOf(2, 0), audio = false, canEnable = false))
        assertNull(cccdSubscription(byteArrayOf(1, 0), audio = true, canEnable = false))
    }

    @Test fun onlyTheCharacteristicSpecificCccdCanEnableStreaming() {
        assertEquals(true, cccdSubscription(byteArrayOf(2, 0), audio = false, canEnable = true))
        assertEquals(true, cccdSubscription(byteArrayOf(1, 0), audio = true, canEnable = true))
        assertNull(cccdSubscription(byteArrayOf(1, 0), audio = false, canEnable = true))
        assertNull(cccdSubscription(byteArrayOf(2, 0), audio = true, canEnable = true))
        assertNull(cccdSubscription(byteArrayOf(0), audio = false, canEnable = true))
    }
}
