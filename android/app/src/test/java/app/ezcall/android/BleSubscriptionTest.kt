package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSubscriptionTest {
    @Test fun anOldSendCannotCompleteOrTimeOutTheNewLinksSend() {
        val slot = BleTransmitSlot<String>()
        val retired = slot.reserve("receiver")
        assertTrue(slot.release(retired))

        val replacement = slot.reserve("receiver")
        assertFalse(slot.release(retired))
        assertSame(replacement, slot.pending)
        assertTrue(slot.release(replacement))
        assertNull(slot.pending)
    }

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

    @Test fun longerLinkSupervisionIsRequestedOnlyForTheInvestigatedA17FirmwareWithAnIphone() {
        val affected = SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7")
        assertTrue(affected.requestsBalancedLink("iphone_receiver"))
        assertFalse(affected.requestsBalancedLink("android_receiver"))
        assertFalse(affected.requestsBalancedLink(null))
        assertFalse(SenderFirmware.profile("SM-A175F", "A175FXXU8").requestsBalancedLink("iphone_receiver"))
    }

    @Test fun a17WithIphoneGivesTheControllerDisconnectCallbackTimeBeforeRestartingGatt() {
        val affected = SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7")
        assertEquals(5_250L, affected.gattSendWatchdogDelayMs(5_000L, "iphone_receiver"))
        assertEquals(5_000L, affected.gattSendWatchdogDelayMs(5_000L, "android_receiver"))
        assertEquals(5_000L, affected.gattSendWatchdogDelayMs(5_000L, null))
        assertEquals(5_000L, SenderFirmware.STANDARD.gattSendWatchdogDelayMs(5_000L, "iphone_receiver"))
    }

    @Test fun onlyTheReportedNothingBuildDefersOtherPeersAndSkipsThePhyRequest() {
        val affected = SenderFirmware.profile("A142", "2611121938")
        val otherBuild = SenderFirmware.profile("A142", "2612031127")
        assertFalse(affected.requestFasterPhy)
        assertFalse(affected.allowsBulkSync(audioActive = true, audioPeer = false))
        assertTrue(affected.allowsBulkSync(audioActive = false, audioPeer = false))
        assertTrue(otherBuild.requestFasterPhy)
        assertTrue(otherBuild.allowsBulkSync(audioActive = true, audioPeer = false))
        assertFalse(otherBuild.allowsBulkSync(audioActive = true, audioPeer = true))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("other", "2611121938"))
    }

    @Test fun redmi14cOnlyPacesContinuingBulkIndicationsOutsideCallAudio() {
        val affected = SenderFirmware.profile("2409BRN2CY", "OS3.0.307.0.WGTMIXM")
        val otherBuild = SenderFirmware.profile("2409BRN2CY", "OS3.0.308.0.WGTMIXM")
        assertEquals(0L, affected.bulkIndicationDelayMs(900, 180, audioActive = false))
        assertEquals(15L, affected.bulkIndicationDelayMs(1_080, 180, audioActive = false))
        assertEquals(0L, affected.bulkIndicationDelayMs(1_260, 180, audioActive = false))
        assertEquals(15L, affected.bulkIndicationDelayMs(1_040, 20, audioActive = false))
        assertEquals(0L, affected.bulkIndicationDelayMs(1_080, 180, audioActive = true))
        assertEquals(0L, otherBuild.bulkIndicationDelayMs(1_080, 180, audioActive = false))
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
