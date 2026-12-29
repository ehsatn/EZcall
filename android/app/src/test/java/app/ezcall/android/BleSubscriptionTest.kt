package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BleSubscriptionTest {
    @Test fun onlyGuidedHybridOnReportedNothingBuildPrefersAvailableGatt() {
        val device = SenderFirmware.profile("A142", "2612031127")
        val paths = listOf(CallMedia.COC, CallMedia.GATT, CallMedia.WIFI)
        val hybrid = CallMediaPreference.HYBRID
        assertEquals(CallMedia.GATT, device.calibrationMedia(hybrid, paths, guided = true))
        assertEquals(CallMedia.COC, device.calibrationMedia(hybrid, paths - CallMedia.GATT, guided = true))
        assertEquals(CallMedia.COC, device.calibrationMedia(hybrid, paths, guided = false))
        assertEquals(CallMedia.COC, device.calibrationMedia(CallMediaPreference.COC, paths, guided = true))
        assertEquals(CallMedia.WIFI, device.calibrationMedia(CallMediaPreference.WIFI, paths, guided = true))
        for (other in listOf(SenderFirmware.profile("A142", "2611121938"), SenderFirmware.profile("A142", "2612031128"),
            SenderFirmware.profile("other", "2612031127"))) {
            assertEquals(CallMedia.COC, other.calibrationMedia(hybrid, paths, guided = true))
        }
    }

    @Test fun onlyValidatedA17FirmwareStartsWithEarlyIphoneLinkProtection() {
        assertEquals(400L, SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7").initialIphoneLinkDelayMs)
        assertEquals(6_000L, SenderFirmware.profile("SM-A175F", "other").initialIphoneLinkDelayMs)
        assertEquals(6_000L, SenderFirmware.STANDARD.initialIphoneLinkDelayMs)
    }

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

    @Test fun a17PausesBleDiscoveryDuringCallAudio() {
        assertTrue(SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7").pauseDiscoveryForAudio)
        assertTrue(SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7_OXM7DZJ7").pauseDiscoveryForAudio)
    }

    @Test fun phyIsLeftToTheIphoneAndRequestedForAndroidReceivers() {
        val a17 = SenderFirmware.profile("SM-A175F", "A175FXXU7DZJ7")
        assertFalse(a17.requestsFasterPhy("iphone_receiver"))
        assertTrue(a17.requestsFasterPhy("android_receiver"))
        assertTrue(SenderFirmware.STANDARD.requestsFasterPhy(null))
    }

    @Test fun bothReportedNothingBuildsDeferOtherPeersAndSkipThePhyRequest() {
        for (build in listOf("2611121938", "2612031127")) {
            val affected = SenderFirmware.profile("A142", build)
            assertFalse(affected.requestsFasterPhy("android_receiver"))
            assertFalse(affected.allowsBulkSync(audioActive = true, audioPeer = false))
            assertTrue(affected.allowsBulkSync(audioActive = false, audioPeer = false))
        }
        val device = SenderFirmware.profile("A142", "2612031127")
        assertEquals(15L, device.bulkIndicationDelayMs(1080, 180, false))
        assertEquals(0L, device.bulkIndicationDelayMs(1080, 180, true))
        val otherBuild = SenderFirmware.profile("A142", "2612031128")
        assertTrue(otherBuild.requestsFasterPhy("android_receiver"))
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
