package app.ezcall.android

import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayRecoveryTest {
    @Test fun pairedRedmiShowsBluetoothRecoveryUntilInternetConnectsOrRadioReturns() {
        val receiver = ReceiverDevice("receiver", "Phone", connected = false, paused = false)
        val off = RelayState(running = true, receivers = listOf(receiver), bluetoothOff = true)
        assertTrue(off.waitingForBluetooth)
        assertFalse(off.reconnectingReceiver)
        assertFalse(off.copy(connected = true).waitingForBluetooth)
        assertFalse(off.copy(receivers = listOf(receiver.copy(paused = true))).waitingForBluetooth)
        assertTrue(off.copy(bluetoothOff = false).reconnectingReceiver)
    }

    @Test fun onlyTheActiveRevisionCanRepeatItsAcknowledgementOnce() {
        val reply = RelayService.ActivationReply()
        assertFalse(reply.reserve(0, 0, true))
        assertFalse(reply.reserve(1, 2, true))
        assertFalse(reply.reserve(2, 2, false))
        assertTrue(reply.reserve(2, 2, true))
        assertFalse(reply.reserve(2, 2, true))
        reply.reset()
        assertFalse(reply.reserve(2, 3, true))
        assertTrue(reply.reserve(3, 3, true))
    }

    @Test fun savedModernPeersCanWaitForInternetWithBluetoothOff() {
        val legacy = ReceiverCredential("old", ByteArray(32), true)
        val modern = ReceiverCredential("new", ByteArray(32), false)
        assertTrue(needsBluetoothForLink(false, emptyList()))
        assertTrue(needsBluetoothForLink(false, listOf(legacy)))
        assertTrue(needsBluetoothForLink(true, listOf(modern)))
        assertFalse(needsBluetoothForLink(false, listOf(legacy, modern)))
    }

    @Test fun reconnectingRequiresAnUnpausedPairedReceiverAndAvailableTransport() {
        val receiver = ReceiverDevice("receiver", "iPhone", connected = false, paused = false)
        val waiting = RelayState(running = true, receivers = listOf(receiver))
        assertTrue(waiting.reconnectingReceiver)
        assertFalse(waiting.copy(connected = true).reconnectingReceiver)
        assertFalse(waiting.copy(running = false).reconnectingReceiver)
        assertFalse(waiting.copy(qr = "pairing").reconnectingReceiver)
        assertFalse(waiting.copy(detail = "Waiting for Bluetooth to turn on.").reconnectingReceiver)
        assertFalse(waiting.copy(receivers = listOf(receiver.copy(paused = true))).reconnectingReceiver)
        assertFalse(waiting.copy(receivers = emptyList()).reconnectingReceiver)
    }

    @Test fun endedCallReceiptOnlyReplaysToItsReceiverWithinTheRecoveryWindow() {
        val receipt = RelayService.LegacyEnd("ended", "iphone", 30_000L)
        assertTrue(receipt.matches("iphone", "ended", 29_999L))
        assertTrue(receipt.matches("iphone", null, 29_999L))
        assertFalse(receipt.matches("other", "ended", 29_999L))
        assertFalse(receipt.matches("iphone", "new", 29_999L))
        assertFalse(receipt.matches("iphone", "ended", 30_000L))
    }

    @Test fun handsetControlFollowsTheOwnedCallEvenBetweenAudioAttempts() {
        val active = RelayService.Call("call", "", 0, "active")
        assertTrue(active.canShowHandsetAudio("call", legacyRinging = false))
        assertFalse(active.canShowHandsetAudio("other", legacyRinging = false))
        assertFalse(active.canShowHandsetAudio(null, legacyRinging = true))
        assertFalse(active.copy(state = "ended").canShowHandsetAudio("call", legacyRinging = true))
        assertTrue(active.copy(state = "ringing").canShowHandsetAudio(null, legacyRinging = true))
    }

    @Test fun bluetoothPeerLabelKeepsNamesAndRemovesLayoutControls() {
        assertEquals("iPhone 15", bluetoothPeerLabel(" iPhone 15 "))
        assertEquals("گوشی‌ من", bluetoothPeerLabel("گوشی‌ من"))
        assertEquals("iPhone 15", bluetoothPeerLabel("iPhone\n\u202E15"))
        assertNull(bluetoothPeerLabel("\n\u202E "))
        assertNull(bluetoothPeerLabel(null))
    }

    @Test fun expiredDialCannotHangUpAnotherCall() {
        val dial = RelayService.Dial("dial", "1234567", 5_000)
        val incoming = RelayService.Call("incoming", "7654321", 1_000, "ringing")
        assertTrue(dial.canCancel("dial", null, 4_999))
        assertFalse(dial.canCancel("dial", null, 5_000))
        assertFalse(dial.canCancel("dial", incoming, 4_999))
        assertFalse(dial.canCancel("other", null, 4_999))
    }

    @Test fun legacyHangupRequiresTheMatchingSimToBeTheOnlyCall() {
        val active = RelayService.Call("call", "", 0, "active", sim = 4)
        val idle = TelephonyManager.CALL_STATE_IDLE
        val offHook = TelephonyManager.CALL_STATE_OFFHOOK
        val ringing = TelephonyManager.CALL_STATE_RINGING
        assertTrue(active.matchesLegacyForeground("call", mapOf(4 to offHook, 5 to idle)))
        assertFalse(active.matchesLegacyForeground("old-call", mapOf(4 to offHook)))
        assertFalse(active.matchesLegacyForeground("call", mapOf(5 to offHook)))
        assertFalse(active.matchesLegacyForeground("call", mapOf(4 to offHook, 5 to ringing)))
        assertFalse(active.matchesLegacyForeground("call", mapOf(4 to ringing)))
        assertTrue(active.copy(state = "ringing").matchesLegacyForeground("call", mapOf(4 to ringing)))
        assertFalse(active.copy(state = "ended").matchesLegacyForeground("call", mapOf(4 to offHook)))
    }

    @Test fun legacyIdleDoesNotEndAnActiveRelayWhileItsSimIsOffHook() {
        val active = RelayService.Call("call", "1234567", 0, "active", fromReceiver = true, sim = 4)
        assertTrue(active.contradictsLegacyIdle(4) { TelephonyManager.CALL_STATE_OFFHOOK })
        assertFalse(active.contradictsLegacyIdle(4) { TelephonyManager.CALL_STATE_IDLE })
        assertFalse(active.contradictsLegacyIdle(4) { TelephonyManager.CALL_STATE_RINGING })
        assertFalse(active.contradictsLegacyIdle(4) { null })
        assertFalse(active.contradictsLegacyIdle(5) { error("Do not poll another SIM") })
        assertFalse(active.copy(state = "ringing").contradictsLegacyIdle(4) { error("No active relay") })
    }

    @Test fun canceledDialHidesOnlyItsSnapshotWhileTelecomDisconnects() {
        val dial = RelayService.Dial("dial", "1234567", 5_000)
        val canceled = RelayService.CanceledDial(dial, "receiver")
        assertFalse(canceled.hides("dial", 4_999))
        canceled.disconnectRequested = true
        assertTrue(canceled.hides("dial", 4_999))
        assertFalse(canceled.hides("incoming", 4_999))
        assertFalse(canceled.hides("dial", 5_000))
    }

    @Test fun revokingCallerSharingHidesIncomingNumbersAndKeepsReceiverDialedNumbers() {
        val incoming = RelayService.Call("call", "1234567", 1_000, "active")
        assertEquals("", incoming.withCallerSharing(false).address)
        assertEquals(incoming, incoming.withCallerSharing(true))
        assertEquals(incoming.address, incoming.copy(fromReceiver = true).withCallerSharing(false).address)
    }

    @Test fun onlyTheSameActiveCallCanResumeWithinTheOriginalWindow() {
        val recovery = CallRecovery("active-call", disconnectedAt = 1_000L)
        assertTrue(recovery.accepts("active-call", now = 20_999L))
        assertFalse(recovery.accepts("different-call", now = 1_001L))
        assertFalse(recovery.accepts("active-call", now = 21_000L))
    }

    @Test fun persistentRecoveryWaitsForTheSameCallPastTheLegacyWindow() {
        val recovery = CallRecovery("active-call", disconnectedAt = 1_000L, persistent = true)
        assertTrue(recovery.accepts("active-call", now = 90_000L))
        assertFalse(recovery.accepts("different-call", now = 90_000L))
    }

    @Test fun wifiAudioCanOnlyBeRetainedForTheNegotiatedCallReceiverAndSession() {
        val offer = RelayService.AudioOffer("call", "iphone", 4, keepsWifi = true)
        assertTrue(offer.retainsWifi("call", "iphone", 4))
        assertFalse(offer.retainsWifi("other-call", "iphone", 4))
        assertFalse(offer.retainsWifi("call", "other-receiver", 4))
        assertFalse(offer.retainsWifi("call", "iphone", 5))
        assertFalse(offer.copy(keepsWifi = false).retainsWifi("call", "iphone", 4))
    }

    @Test fun theReceiversOutgoingCallIsRecoverableBeforeAndAfterTheAnswer() {
        val dialing = RelayService.Call("outgoing", "1234567", 0, "dialing", fromReceiver = true)
        assertTrue(dialing.isReceiverDialing)
        assertTrue(dialing.canRecoverCallLink)
        assertTrue(dialing.copy(state = "active").canRecoverCallLink)
        assertFalse(dialing.copy(fromReceiver = false).canRecoverCallLink)
        assertFalse(dialing.copy(state = "held").canRecoverCallLink)
        assertFalse(dialing.copy(state = "ended").canRecoverCallLink)
    }

    @Test fun smsOnlyAcceptsRegularPhoneNumbers() {
        assertEquals("+989121234567", RelayService.smsAddress("+98 (912) ۱۲۳-۴۵۶۷"))
        assertNull(RelayService.smsAddress("*123#"))
        assertNull(RelayService.smsAddress("12345"))
        assertNull(RelayService.smsAddress("+989121234567;1"))
    }

    @Test fun busyGattRetriesKeepTheFrameAndHaveABoundedDelay() {
        val busy = android.bluetooth.BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY
        val unknown = android.bluetooth.BluetoothStatusCodes.ERROR_UNKNOWN
        val delays = (0..8).map { bleWriteRetryDelay(busy, legacy = false, attempts = it) }
        assertEquals(listOf(40L, 80L, 160L, 320L, 320L, 320L, 320L, 320L, null), delays)
        assertEquals(40L, bleWriteRetryDelay(unknown, legacy = true, attempts = 0))
        assertNull(bleWriteRetryDelay(unknown, legacy = false, attempts = 0))
    }

    @Test fun authenticatedGattIndicationCanWaitForATransientDisconnectStatus() {
        val disconnected = GATT_SUBMIT_DEVICE_NOT_CONNECTED
        assertNull(bleWriteRetryDelay(disconnected, legacy = false, attempts = 0))
        assertEquals(listOf(40L, 80L, 160L, null), (0..3).map {
            bleWriteRetryDelay(disconnected, legacy = false, attempts = it, retryDisconnected = true)
        })
    }

    @Test fun retriesBackOffAndKeepTryingAtTheLimit() {
        val delays = generateSequence(1_000L, RelayService::nextRetryDelay).take(8).toList()
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L), delays)
    }

    @Test fun routesThatActivateButFailBeforeStableAudioStillExhaustTheBudget() {
        val budget = RelayService.AudioRetryBudget(maxRetries = 2)
        assertTrue(budget.reserve("call"))
        budget.routeActive("call", stableAt = 2_000)
        budget.downlink("call", now = 1_999)
        assertTrue(budget.reserve("call"))
        budget.routeActive("call", stableAt = 4_000)
        assertFalse(budget.reserve("call"))
        budget.routeActive("call", stableAt = 6_000)
        budget.downlink("call", now = 6_000)
        assertFalse(budget.start("call"))
        assertTrue(budget.start("next-call"))
        assertTrue(budget.reserve("next-call"))
    }

    @Test fun stableDownlinkAllowsRecoveryAgainAndHandsetFallbackStopsAutomaticRetries() {
        val budget = RelayService.AudioRetryBudget(maxRetries = 1)
        assertTrue(budget.reserve("call"))
        budget.routeActive("call", stableAt = 2_000)
        budget.downlink("call", now = 2_000)
        assertTrue(budget.reserve("call"))
        budget.stop("call")
        assertFalse(budget.start("call"))
        budget.reset()
        assertTrue(budget.start("call"))
    }
}
