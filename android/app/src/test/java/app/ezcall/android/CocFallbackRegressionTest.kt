package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CocFallbackRegressionTest {
    @Test fun calibratedMediaIsPreferredAndAnExplicitLockStillWins() {
        val hybrid = CallMediaPreference.HYBRID
        val select = RelayService.CoCGattRecovery.Companion
        assertEquals(CallMedia.WIFI, select.selectForAttempt(hybrid, null, true, 100, true, true, CallMedia.WIFI))
        assertEquals(CallMedia.COC, select.selectForAttempt(hybrid, null, true, 100, false, true, CallMedia.WIFI))
        assertEquals(CallMedia.GATT, select.selectForAttempt(hybrid, CallMedia.COC, false, 100, false, true, CallMedia.COC))
        assertEquals(CallMedia.GATT, select.selectForAttempt(CallMediaPreference.GATT, null, true, 100, true, true, CallMedia.WIFI))
    }
    @Test fun ringingWifiIsUsedOnceProvenWithoutWaitingForProof() {
        val hybrid = CallMediaPreference.HYBRID
        val select = RelayService.CoCGattRecovery.Companion
        assertEquals(CallMedia.COC, select.selectForAttempt(hybrid, null, true, 96, true, true,
            preferred = CallMedia.WIFI, prepareWifi = true))
        assertEquals(CallMedia.GATT, select.selectForAttempt(hybrid, null, false, 96, true, true,
            preferred = CallMedia.WIFI, prepareWifi = true))
        assertEquals(CallMedia.WIFI, select.selectForAttempt(hybrid, null, true, 96, true, true,
            prepareWifi = true, wifiReady = true))
        assertEquals(CallMedia.WIFI, select.selectForAttempt(hybrid, null, false, 0, true, true,
            prepareWifi = true, wifiReady = true))
        assertNull(select.selectForAttempt(hybrid, null, false, 0, true, true,
            prepareWifi = true))
        assertEquals(CallMedia.WIFI, select.selectForAttempt(CallMediaPreference.WIFI, null, true, 96, true, true,
            prepareWifi = true))
    }

    @Test fun hybridCallUsesWifiAfterADropOrOnceProvenUntilItFails() {
        val select = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        assertTrue(select.switchesToWifi(hybrid, "call", "call", null, proven = false, wifi = true))
        assertTrue(select.switchesToWifi(hybrid, "call", null, null, proven = true, wifi = true))
        assertFalse(select.switchesToWifi(hybrid, "call", null, null, proven = false, wifi = true))
        assertFalse(select.switchesToWifi(hybrid, "call", "call", "call", proven = true, wifi = true))
        assertFalse(select.switchesToWifi(hybrid, "call", "call", null, proven = true, wifi = false))
        assertFalse(select.switchesToWifi(CallMediaPreference.GATT, "call", "call", null, proven = true, wifi = true))
        assertEquals(CallMedia.WIFI, select.selectForAttempt(hybrid, null, true, 96, true, true, CallMedia.WIFI))
    }

    @Test fun failedCoCOfferDoesNotDelayNewLinkForTheSameReceiver() {
        val lost = ReceiverLink("receiver").apply { cocRetryAfter = 60_000L }
        val reconnected = ReceiverLink(lost.id)
        assertTrue(lost.cocRetryAfter > 1_000L)
        assertTrue(reconnected.cocRetryAfter <= 1_000L)
    }

    @Test fun coCPairsDownlinkFramesWhenTheReceiverSupportsIt() {
        val first = byteArrayOf(42)
        val second = byteArrayOf(43)
        val coc = CallAudio.DownlinkPackets(BleAudioChannel.PAYLOAD_LIMIT, supportsPairs = true, media = CallMedia.COC)
        assertTrue(coc.paired)
        assertEquals(96, coc.frameLimit)
        assertTrue(coc.pack(listOf(first)).isEmpty())
        assertArrayEquals(Wire.AudioSeal.pair(first, second), coc.pack(listOf(second)).single())
        val legacy = CallAudio.DownlinkPackets(BleAudioChannel.PAYLOAD_LIMIT, supportsPairs = false, media = CallMedia.COC)
        assertArrayEquals(first, legacy.pack(listOf(first)).single())
        assertTrue(CallAudio.DownlinkPackets(96, supportsPairs = true, media = CallMedia.GATT).paired)
    }

    @Test fun mediaReadinessOnlyWakesTheOwningCallAndNeverBypassesRouteFailureBackoff() {
        var ready = false
        var attempts = 0
        val action = Runnable { attempts++ }
        val waiting = RelayService.ScheduledAudioRetry("call", action, mediaReady = { ready })
        val failed = RelayService.ScheduledAudioRetry("call", action, mediaReady = null)
        assertNull(waiting.whenMediaReady(ownsCall = true))
        ready = true
        assertNull(waiting.whenMediaReady(ownsCall = false))
        assertNull(failed.whenMediaReady(ownsCall = true))
        waiting.whenMediaReady(ownsCall = true)?.run()
        assertEquals(1, attempts)
    }

    @Test fun liveCoCLossOnlyAllowsGattForHybridWithUsablePayload() {
        val allowed = RelayService.CoCGattRecovery.Companion::allowed
        assertTrue(allowed(CallMediaPreference.HYBRID, 96, true))
        assertFalse(allowed(CallMediaPreference.HYBRID, 96, false))
        assertFalse(allowed(CallMediaPreference.HYBRID, 0, true))
        assertFalse(allowed(CallMediaPreference.COC, 96, true))
        assertFalse(allowed(CallMediaPreference.WIFI, 96, true))
    }

    @Test fun fallbackOnlyStartsFromTheStoppedAttemptOnTheSameAuthenticatedLink() {
        val peer = ReceiverLink("receiver")
        val recovery = RelayService.CoCGattRecovery("call", peer, sourceAttempt = 12, deadline = 100L)
        assertTrue(recovery.canStart(peer, stoppedAttempt = 12, now = 99L))
        assertFalse(recovery.canStart(peer, stoppedAttempt = 13, now = 99L))
        assertFalse(recovery.canStart(peer, stoppedAttempt = 12, now = 100L))
        assertFalse(recovery.canStart(ReceiverLink("receiver"), stoppedAttempt = 12, now = 99L))
        assertFalse(recovery.canStart(null, stoppedAttempt = 12, now = 99L))
    }

    @Test fun replacementKeyRejectsOldAudioInBothDirectionsAndAllowsASequenceRestart() {
        val cocKey = ByteArray(32) { 1 }
        val gattKey = ByteArray(32) { 2 }
        val payload = byteArrayOf(42)
        val downlink = Wire.AudioSeal.ANDROID_TO_IPHONE
        val uplink = Wire.AudioSeal.IPHONE_TO_ANDROID
        for ((outgoing, incoming) in listOf(downlink to uplink, uplink to downlink)) {
            val coc = Wire.AudioSeal(cocKey, outgoing, incoming)
            val gatt = Wire.AudioSeal(gattKey, outgoing, incoming)
            val receiver = Wire.AudioSeal(gattKey, incoming, outgoing)
            val first = gatt.seal(payload)
            assertNull(receiver.open(coc.seal(payload)))
            assertEquals(0L, Wire.AudioSeal.sequence(first))
            assertArrayEquals(payload, receiver.open(first))
            assertNull(receiver.open(first))
            assertNull(receiver.open(Wire.AudioSeal(gattKey, incoming, outgoing).seal(payload)))
            assertArrayEquals(payload, receiver.open(gatt.seal(payload)))
        }
    }

    @Test fun reconnectCanDowngradeAnOldCoCPinWhenGattReturnsFirst() {
        val media = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        assertEquals(CallMedia.COC, media.selectForAttempt(hybrid, CallMedia.COC, false, 0, false, true))
        val resumed = media.selectForAttempt(hybrid, CallMedia.COC, false, 96, false, true)
        assertEquals(CallMedia.GATT, resumed)
        assertEquals(CallMedia.GATT, media.selectForAttempt(hybrid, resumed, true, 96, false, true))
        assertEquals(CallMedia.COC, media.selectForAttempt(hybrid, CallMedia.COC, true, 96, false, true))
    }

    @Test fun forcedGattIgnoresAStaleCoCPinAndWaitsForGatt() {
        val media = RelayService.CoCGattRecovery.Companion
        val gatt = CallMediaPreference.only(CallMedia.GATT)
        assertEquals(CallMedia.GATT, media.selectForAttempt(gatt, CallMedia.COC, true, 96, true, true))
        assertNull(media.selectForAttempt(gatt, CallMedia.COC, true, 0, true, true))
    }

    @Test fun aCoCCloseDuringStreamTeardownCanDowngradeAtTheNextAttempt() {
        val media = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        val stopping = media.selectForAttempt(hybrid, null, true, 96, false, true)
        assertEquals(CallMedia.COC, stopping)
        assertEquals(CallMedia.GATT, media.selectForAttempt(hybrid, stopping, false, 96, false, true))
        assertEquals(CallMedia.COC, media.selectForAttempt(hybrid, stopping, false, 96, false, false))
        assertEquals(CallMedia.COC, media.selectForAttempt(CallMediaPreference.COC, stopping, false, 96, true, true))
        assertEquals(CallMedia.WIFI, media.selectForAttempt(CallMediaPreference.WIFI, stopping, false, 96, true, true))
    }

    @Test fun stoppingOnEitherSideOfCallResumeLeavesTheNewControlLinkIndependent() {
        val oldPeer = ReceiverLink("receiver")
        val reconnectedPeer = ReceiverLink("receiver")
        val recovery = RelayService.CoCGattRecovery("call", oldPeer, sourceAttempt = 12, deadline = 100L)
        val callLink = RelayService.CoCGattRecovery.AfterStop.CALL_LINK
        assertEquals(callLink, recovery.afterStop(null, ownerMatches = true, 12, 90L, eligible = false))
        assertEquals(callLink, recovery.afterStop(reconnectedPeer, ownerMatches = true, 12, 90L, eligible = true))
        assertEquals(callLink, recovery.afterStop(oldPeer, ownerMatches = false, 12, 90L, eligible = true))
        assertEquals(RelayService.CoCGattRecovery.AfterStop.TRY_GATT,
            recovery.afterStop(oldPeer, ownerMatches = true, 12, 90L, eligible = true))
        assertEquals(RelayService.CoCGattRecovery.AfterStop.HANDSET,
            recovery.afterStop(oldPeer, ownerMatches = true, 13, 90L, eligible = true))
    }

    @Test fun coCBindingMatchesIosAndSeparatesTheTwoRoles() {
        val token = ByteArray(16) { it.toByte() }
        fun expected(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected("c228d197db9ab9f49c1c486a1b7c11d4b2f6d261446ff39d13aa543b41930283"),
            BleAudioChannel.bindingProof(token, initiator = true))
        assertArrayEquals(expected("6f824a92284240844bb89454e35d54b507301dc5e918388acc829099638ce6fc"),
            BleAudioChannel.bindingProof(token, initiator = false))
    }

    @Test fun hybridChoosesGattOnlyBeforeMediaIsPinned() {
        val preference = CallMediaPreference.HYBRID
        assertEquals(CallMedia.COC, preference.select(coc = true, gatt = true, wifi = false))
        assertEquals(CallMedia.GATT, preference.select(coc = false, gatt = true, wifi = false))
        assertEquals(CallMedia.COC, preference.select(coc = false, gatt = true, wifi = true, pinned = CallMedia.COC))
        assertEquals(CallMedia.GATT, preference.select(coc = true, gatt = true, wifi = true, pinned = CallMedia.GATT))
        assertNull(preference.select(coc = false, gatt = false, wifi = false))
        assertNull(CallMediaPreference.COC.select(coc = false, gatt = true, wifi = true))
        assertNull(CallMediaPreference.WIFI.select(coc = true, gatt = true, wifi = false))
    }

    @Test fun cocFrameUsesTwoBigEndianLengthBytesWithoutChangingTheSealedPacket() {
        val packet = ByteArray(BleAudioChannel.MAX_PACKET) { (it % 251).toByte() }
        val frame = BleAudioChannel.frame(packet)
        assertArrayEquals(byteArrayOf(2, 0), frame.copyOfRange(0, 2))
        assertArrayEquals(packet, frame.copyOfRange(2, frame.size))
        assertThrows(IllegalArgumentException::class.java) {
            BleAudioChannel.frame(ByteArray(BleAudioChannel.MIN_PACKET - 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BleAudioChannel.frame(ByteArray(BleAudioChannel.MAX_PACKET + 1))
        }
    }
}
