package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CocFallbackRegressionTest {
    @Test fun a14KeepsSavedMinimumWhenGattReturnsBeforeCocOnTheNextCall() {
        val fw = SenderFirmware.profile("SM-A145P", "A145PXXSFDZK1")
        val plan = CallAudioRoute.initial("next", false, "SM-A145P", "A145PXXSFDZK1", manualNormal = true)
        val saved = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.LOW)
        val next = RelayService.CoCGattRecovery.selectForAttempt(CallMediaPreference.HYBRID, null,
            coc = false, gattPayloadLimit = 96, wifi = true, allowHybridRecovery = true, preferred = saved.media)
        assertEquals(CallMedia.GATT, next)
        assertEquals(HandsetMethod.LOW, plan.handsetMethod(fw, saved, next!!, false, false))
        assertEquals(HandsetMethod.LOW, plan.handsetMethod(fw, saved.copy(media = next), CallMedia.COC, false, false))
        assertTrue(fw.sharesBluetoothMinimum(saved, false, false))
        val packets = CallAudio.DownlinkPackets(BleAudioChannel.PAYLOAD_LIMIT,
            fw.allowsPairedDownlink(CallMedia.COC), CallMedia.COC)
        assertFalse(packets.paired)
        assertTrue(packets.maximumPayload <= 96)
    }

    @Test fun a14BluetoothMinimumDoesNotLeakAcrossModesNetworksOrFirmware() {
        val fw = SenderFirmware.GALAXY_A14_AUDIO
        val plan = CallAudioRoute("next", normal = true, canSwitch = true, canRemember = false)
        val saved = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.LOW)
        fun method(route: CallAudioCalibration.Route? = saved, firmware: SenderFirmware = fw,
                   media: CallMedia = CallMedia.GATT, internet: Boolean = false, testing: Boolean = false,
                   current: CallAudioRoute = plan) = current.handsetMethod(firmware, route, media, internet, testing)
        assertEquals(HandsetMethod.DEFAULT, method(null))
        assertEquals(HandsetMethod.DEFAULT, method(saved.copy(method = HandsetMethod.GAIN)))
        assertEquals(HandsetMethod.DEFAULT, method(saved.copy(method = HandsetMethod.MUTE)))
        assertEquals(HandsetMethod.DEFAULT, method(saved.copy(media = CallMedia.WIFI)))
        assertEquals(HandsetMethod.DEFAULT, method(saved.copy(media = CallMedia.GATT, internet = true)))
        assertEquals(HandsetMethod.DEFAULT, method(media = CallMedia.WIFI))
        assertEquals(HandsetMethod.DEFAULT, method(internet = true))
        assertEquals(HandsetMethod.DEFAULT, method(testing = true))
        assertEquals(HandsetMethod.DEFAULT, method(current = plan.alternate()!!))
        assertEquals(HandsetMethod.DEFAULT, method(current = plan.copy(usingBackup = true)))
        assertEquals(HandsetMethod.DEFAULT, method(firmware = SenderFirmware.profile("SM-A145P", "A145PXXSFDZK2")))
        assertEquals(HandsetMethod.DEFAULT, method(firmware = SenderFirmware.NOTHING_PHONE_2A_CALIBRATION))
    }

    @Test fun a25KeepsItsVerifiedSystemCocRouteWhenLanIsReady() {
        val firmware = SenderFirmware.profile("SM-A256E", "A256EXXSEFZK5")
        val saved = CallAudioCalibration.Route(true, CallMedia.COC)
        val hybrid = CallMediaPreference.HYBRID
        val select = RelayService.CoCGattRecovery.Companion
        val pref = select.attemptPreference(hybrid, saved, null, true, firmware)
        assertEquals(CallMediaPreference.COC, pref)
        assertFalse(select.switchesToWifi(pref, "call", null, null, true, true))
        assertEquals(CallMedia.COC, select.selectForAttempt(pref, null, true, 96, true, true,
            preferred = CallMedia.WIFI, wifiReady = true, prepareWifi = true))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved, null, false, firmware))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved, CallMedia.GATT, true, firmware))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved.copy(normal = false), null, true, firmware))
        assertEquals(CallMediaPreference.WIFI, select.attemptPreference(CallMediaPreference.WIFI, saved, null, true, firmware))
        assertEquals(SenderFirmware.STANDARD, SenderFirmware.profile("SM-A256E", "A256EXXSEFZK6"))
        assertEquals(AdaptiveLinkTiming.FAST_MS, firmware.initialIphoneLinkDelayMs)
    }

    @Test fun liveSwitchRequiresAnExactBoundPeerSessionAndReadiness() {
        val peer = ReceiverLink("iphone")
        val recovery = RelayService.CoCGattRecovery("call", peer, 5, 464_000L)
        assertFalse(recovery.accepts(peer, 5, 4, 5, 4, 456_010))
        assertFalse(recovery.requestLive(4, false, 300, 194))
        assertFalse(recovery.requestLive(0, true, 300, 194))
        assertFalse(recovery.requestLive(4, true, 300, 0))
        assertFalse(recovery.requestLive(4, true, 161, 194))
        assertTrue(recovery.requestLive(4, true, 161, 96))
        assertTrue(recovery.accepts(peer, 5, 4, 5, 4, 456_090))
        assertFalse(recovery.accepts(ReceiverLink("iphone"), 5, 4, 5, 4, 456_090))
        assertFalse(recovery.accepts(peer, 5, 4, 4, 4, 456_090))
        assertFalse(recovery.accepts(peer, 5, 4, 5, 3, 456_090))
        assertFalse(recovery.accepts(peer, 6, 4, 6, 4, 456_090))
        assertFalse(recovery.accepts(peer, 5, 5, 5, 5, 456_090))
        assertFalse(recovery.accepts(peer, 5, 4, 5, 4, 457_500))
        assertFalse(recovery.waitingOn(peer, 6, 4))
        assertFalse(recovery.waitingOn(peer, 5, 0))
        assertFalse(recovery.waitingOn(ReceiverLink("iphone"), 5, 4))
        assertTrue(recovery.waitingOn(peer, 5, 4))
    }

    @Test fun liveGattRequiresSpaceForTheNegotiatedOpusPackets() {
        for (paired in listOf(false, true)) {
            val packets = CallAudio.DownlinkPackets(BleAudioChannel.PAYLOAD_LIMIT, paired, CallMedia.COC)
            val frames = List(if (paired) 2 else 1) { ByteArray(packets.frameLimit) }
            assertEquals(packets.pack(frames).single().size, packets.maximumPayload)
            assertEquals(if (paired) 194 else 96, packets.maximumPayload)
        }
    }

    @Test fun a05TimingPreservesBidirectionalSequenceAcrossCarrierLoss() {
        val key = ByteArray(32) { it.toByte() }
        val sender = Wire.AudioSeal(key, 1, 2)
        val phone = Wire.AudioSeal(key, 2, 1)
        val pcm = ByteArray(96) { it.toByte() }
        // Advance the real counters through 7 min 36 s of 20 ms frames without sleeping.
        repeat(456 * 50) { sender.seal(pcm); phone.seal(pcm) }
        for ((tx, rx) in listOf(sender to phone, phone to sender)) {
            val late = tx.seal(pcm)
            val gatt = tx.seal(pcm)
            assertEquals(Wire.AudioSeal.sequence(late) + 1, Wire.AudioSeal.sequence(gatt))
            assertArrayEquals(pcm, rx.open(gatt))
            assertNull(rx.open(late))
            assertNull(rx.open(gatt))
        }
    }

    @Test fun gattHistoryRequiresTwoRecoveriesAndExpires() {
        val week = 7L * 24 * 60 * 60 * 1000
        val first = UplinkHealth.GattHistory(0, false).next(1000)
        assertFalse(first.preferred)
        val second = first.next(4000)
        assertTrue(second.preferred && second.valid(5000))
        assertFalse(second.valid(3999))
        assertFalse(second.valid(4000 + week))
        assertFalse(second.next(4000 + week).preferred)
    }

    @Test fun calibratedMediaIsPreferredAndAnExplicitLockStillWins() {
        val hybrid = CallMediaPreference.HYBRID
        val select = RelayService.CoCGattRecovery.Companion
        assertEquals(CallMedia.WIFI, select.selectForAttempt(hybrid, null, true, 100, true, true, CallMedia.WIFI))
        assertEquals(CallMedia.COC, select.selectForAttempt(hybrid, null, true, 100, false, true, CallMedia.WIFI))
        assertEquals(CallMedia.GATT, select.selectForAttempt(hybrid, CallMedia.COC, false, 100, false, true, CallMedia.COC))
        assertEquals(CallMedia.GATT, select.selectForAttempt(CallMediaPreference.GATT, null, true, 100, true, true, CallMedia.WIFI))
    }
    @Test fun savedA73DirectPortSurvivesWifiHistoryAndAReadyLanOnTheNextCall() {
        val select = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        for (port in listOf(SimPath.TX, SimPath.BOTH, SimPath.RX)) {
            for (media in listOf(CallMedia.COC, CallMedia.GATT)) {
                val route = CallAudioCalibration.Route(true, media, HandsetMethod.MUTE, port)
                val saved = CallAudioCalibration.decode(route.encode())!!
                val pref = select.attemptPreference(hybrid, saved, null, available = true)
                assertFalse(select.switchesToWifi(pref, "next", null, null, proven = true, wifi = true))
                val chosen = select.selectForAttempt(pref, null, true, 96, true, true,
                    preferred = CallMedia.WIFI, prepareWifi = true, wifiReady = true)!!
                assertEquals(media, chosen)
                assertEquals(port, saved.simFor(true, chosen))
                assertEquals(HandsetMethod.MUTE, saved.methodFor(true, chosen))
            }
        }
    }

    @Test fun directCalibrationStillHonorsManualMediaAndRecovery() {
        val select = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        val saved = CallAudioCalibration.Route(true, CallMedia.COC, HandsetMethod.MUTE, SimPath.TX)
        assertEquals(CallMediaPreference.WIFI, select.attemptPreference(CallMediaPreference.WIFI, saved, null, true))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved, CallMedia.GATT, true))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved.copy(sim = SimPath.SYSTEM), null, true))
        assertEquals(hybrid, select.attemptPreference(hybrid, saved.copy(media = CallMedia.WIFI), null, true))
        assertEquals(hybrid, select.attemptPreference(hybrid, null, null, true))
        val fallback = select.attemptPreference(hybrid, saved, null, false)
        assertTrue(select.switchesToWifi(fallback, "lost", "lost", null, proven = true, wifi = true))
        assertEquals(CallMedia.GATT, select.selectForAttempt(fallback, null, false, 96, false, true, saved.media))
        assertEquals(SimPath.SYSTEM, saved.simFor(true, CallMedia.GATT))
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

    @Test fun currentProbeOverridesWifiHistoryButDoesNotBlockRecovery() {
        val select = RelayService.CoCGattRecovery.Companion
        fun switch(dropped: String?, failed: String?) = select.switchesToWifi(
            CallMediaPreference.HYBRID, "new", dropped, failed, proven = true, wifi = true, probing = true)
        assertFalse(switch(null, null))
        assertFalse(switch("previous", null))
        assertTrue(switch("new", null))
        assertFalse(switch("new", "new"))
    }

    @Test fun repeatedBluetoothTimeoutsResumeBoundAudioWithoutWaitingForLan() {
        val select = RelayService.CoCGattRecovery.Companion
        val hybrid = CallMediaPreference.HYBRID
        for (history in listOf(false, true)) {
            for (failed in listOf(null, "call")) {
                assertFalse(select.switchesToWifi(hybrid, "call", "call", failed, history, true, bluetoothReady = true))
            }
        }
        assertFalse(select.switchesToWifi(hybrid, "call", "call", "call", false, true, bluetoothReady = false))
        assertTrue(select.switchesToWifi(hybrid, "call", "call", null, false, true, bluetoothReady = false))
        assertEquals(CallMedia.COC, select.selectForAttempt(hybrid, null, true, 96, true, true))
        assertEquals(CallMedia.GATT, select.selectForAttempt(hybrid, null, false, 96, true, true))
    }

    @Test fun hybridUsesWifiIfBluetoothIsUnavailableOrPreviouslyProvenBeforeDrop() {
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

    @Test fun interruptedFallbackDoesNotPinTheReconnectedChannelToGatt() {
        val peer = ReceiverLink("iphone")
        val recovery = RelayService.CoCGattRecovery("call", peer, 2, 8_000L)
        val pin = "call" to CallMedia.GATT
        assertTrue(recovery.invalidatesFallback(peer, pin))
        assertFalse(recovery.invalidatesFallback(ReceiverLink("iphone"), pin))
        assertFalse(recovery.invalidatesFallback(peer, "other" to CallMedia.GATT))
        assertFalse(recovery.invalidatesFallback(peer, "call" to CallMedia.WIFI))
        val next = pin.takeUnless { recovery.invalidatesFallback(peer, it) }?.second
        val select = RelayService.CoCGattRecovery.Companion
        assertEquals(CallMedia.COC, select.selectForAttempt(CallMediaPreference.HYBRID, next, true, 96, true, true))
        assertEquals(CallMedia.GATT, select.selectForAttempt(CallMediaPreference.HYBRID, next, false, 96, true, true))
        assertEquals(CallMedia.GATT, select.selectForAttempt(CallMediaPreference.GATT, next, true, 96, true, true))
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
