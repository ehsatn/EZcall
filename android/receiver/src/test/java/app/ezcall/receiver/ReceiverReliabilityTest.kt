package app.ezcall.receiver

import android.content.pm.ServiceInfo
import app.ezcall.android.Wire
import app.ezcall.android.LinkIssue
import app.ezcall.android.LinkSignal
import app.ezcall.android.LinkStage
import app.ezcall.android.recoveryHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverReliabilityTest {
    @Test fun connectionAdviceMatchesTheObservedFailure() {
        val reply = LinkSignal(LinkStage.ROUND_TRIP)
        assertNull(reply.recoveryHint(true))
        assertEquals("ez_link_check_reply", reply.copy(issue = LinkIssue.TIMEOUT).recoveryHint(false))
        assertEquals("ez_link_check_restricted", reply.copy(issue = LinkIssue.TIMEOUT).recoveryHint(true))
        assertEquals("ez_link_check_allow", LinkSignal(LinkStage.PREREQUISITES, LinkIssue.PERMISSION_DENIED).recoveryHint(true))
        assertEquals("ez_link_check_pair", LinkSignal(LinkStage.AUTHENTICATION, LinkIssue.AUTH_FAILED).recoveryHint(false))
    }

    @Test fun reconnectTapsShareTheOriginalScanDeadline() {
        assertEquals(0L, scanWait(-6500L, 0L))
        assertEquals(6000L, scanWait(100L, 600L))
        assertEquals(1L, scanWait(100L, 6599L))
        assertEquals(0L, scanWait(100L, 6600L))
    }

    @Test fun repeatReadinessOnlyForAnUnconfirmedLiveAudioPath() {
        assertTrue(awaitingActivation(1, false, false, true, true, true))
        assertFalse(awaitingActivation(0, false, false, true, true, true))
        assertFalse(awaitingActivation(1, true, false, true, true, true))
        assertFalse(awaitingActivation(1, false, true, true, true, true))
        assertFalse(awaitingActivation(1, false, false, false, true, true))
        assertFalse(awaitingActivation(1, false, false, true, false, true))
        assertFalse(awaitingActivation(1, false, false, true, true, false))
    }

    @Test fun onlySlowDiscoveryExtendsTheGattDeadline() {
        assertEquals(15_000L, handshakeRemaining(0))
        assertEquals(13_000L, handshakeRemaining(2_000))
        assertEquals(5_000L, handshakeRemaining(14_950))
    }

    @Test fun linkOnlyFallbackDefersCaptureOnAndroidElevenAndLater() {
        val link = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        assertTrue(microphoneForegroundAllowed(29, link))
        assertFalse(microphoneForegroundAllowed(30, link))
        assertFalse(microphoneForegroundAllowed(35, null))
        assertTrue(microphoneForegroundAllowed(35, link or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE))
    }

    @Test fun trustedSenderBacksOffBrieflyWhileUnknownAdvertisersWaitTheFullCooldown() {
        val cooldown = ScanCooldown()
        cooldown.attempted("unknown", 0)
        assertFalse(cooldown.allows("unknown", 17_999))
        assertTrue(cooldown.allows("unknown", 18_000))

        cooldown.authenticated("sender")
        assertTrue(cooldown.allows("sender", 0))
        var now = 0L
        for (wait in listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L)) {
            cooldown.attempted("sender", now)
            assertFalse(cooldown.allows("sender", now + wait - 1))
            assertTrue(cooldown.allows("sender", now + wait))
            now += wait
        }
        // Authentication resets the backoff, and a single failure stays far inside the 18 s recovery window.
        cooldown.authenticated("sender")
        cooldown.attempted("sender", now)
        assertTrue(cooldown.allows("sender", now + 1_000))
        assertTrue(1_000 < ReceiverCallRecovery.WINDOW_MS)
    }

    @Test fun clearingAnAddressAllowsAnImmediateRetry() {
        val cooldown = ScanCooldown()
        cooldown.attempted("peer", 0)
        cooldown.clear("peer")
        assertTrue(cooldown.allows("peer", 1))
        cooldown.clear(null)
    }

    @Test fun oversizedControlBodiesAreRejectedBeforeSealing() {
        assertTrue(fitsControlFrame(0))
        assertTrue(fitsControlFrame(Wire.MAX_FRAME - 25))
        assertFalse(fitsControlFrame(Wire.MAX_FRAME - 24))
    }

    @Test fun persistQueueWritesOnlyTheLatestSnapshotAndKeepsFullSaves() {
        val queue = ReceiverPersistQueue()
        val first = ReceiverData(country = "US")
        val second = ReceiverData(country = "CA")
        val third = ReceiverData(country = "GB")
        var saved = 0
        assertTrue(queue.offer(first, full = true) { saved++ })
        assertFalse(queue.offer(second, full = false))
        assertFalse(queue.offer(third, full = false) { saved++ })
        val writes = mutableListOf<Pair<ReceiverData, Boolean>>()
        queue.drain(write = { data, full -> writes += data to full }, failed = { throw it })
        assertEquals(listOf(third to true), writes)
        assertEquals(2, saved)
        // A drained queue must be scheduled again by the next offer.
        assertTrue(queue.offer(first, full = false))
    }

    @Test fun persistQueueSkipsCallbacksAfterAFailedWriteAndCanBeCleared() {
        val queue = ReceiverPersistQueue()
        var saved = false
        var failures = 0
        queue.offer(ReceiverData(), full = true) { saved = true }
        queue.drain(write = { _, _ -> error("disk full") }, failed = { failures++ })
        assertFalse(saved)
        assertEquals(1, failures)

        queue.offer(ReceiverData(), full = true) { saved = true }
        queue.clear()
        var wrote = false
        queue.drain(write = { _, _ -> wrote = true }, failed = { throw it })
        assertFalse(wrote)
        assertFalse(saved)
    }

    @Test fun conversationIndexNormalizesEachAddressOnceAndReusesUnchangedThreads() {
        var lookups = 0
        val index = ConversationThreadIndex { address, _ -> lookups++; address.filter(Char::isDigit) }
        val messages = listOf(
            ReceivedSms("3", "+1 202", "Liked “Hi”", 30, "out"),
            ReceivedSms("2", "1202", "Hi", 20, "in"),
            ReceivedSms("1", "999", "Other", 10, "in"),
        )
        val attempts = emptyList<SmsAttempt>()
        val key = index.key("+1 (202)", "US")
        val thread = index.thread(messages, attempts, "US", key, pinned = null)
        assertEquals(listOf("2"), thread.messages.map { it.id })
        assertEquals(setOf("3", "2"), thread.storedIDs)
        assertEquals(setOf("2"), thread.incomingIDs)
        assertEquals(mapOf("2" to listOf(SmsReaction.LIKE)), thread.reactions)
        val afterFirst = lookups

        // Unrelated state changes reuse the cached thread without normalizing numbers again.
        assertSame(thread, index.thread(messages, attempts, "US", key, pinned = null))
        assertEquals(1, index.rebuilds)
        assertEquals(afterFirst, lookups)

        // A new message list rebuilds, but known addresses are not normalized again.
        val more = listOf(ReceivedSms("4", "1202", "New", 40, "in")) + messages
        val updated = index.thread(more, attempts, "US", key, pinned = null)
        assertEquals(listOf("4", "2"), updated.messages.map { it.id })
        assertEquals(afterFirst, lookups)

        // A linked reaction stays visible as a normal message.
        assertEquals(listOf("4", "3", "2"), index.thread(more, attempts, "US", key, pinned = "3").messages.map { it.id })
    }

    @Test fun conversationIndexIncludesUnsyncedAttempts() {
        val index = ConversationThreadIndex { address, _ -> address }
        val stored = listOf(ReceivedSms("1", "555", "Hi", 10, "in"))
        val pending = SmsAttempt(ReceivedSms("req", "555", "Sending", 20, "out"), "Sending SMS…")
        val thread = index.thread(stored, listOf(pending), "", "555", pinned = null)
        assertEquals(listOf("req", "1"), thread.messages.map { it.id })
        assertEquals(setOf("1"), thread.storedIDs)
    }

    @Test fun senderTextIsLocalizedWhenKnownAndOtherwiseMarkedForAPrefix() {
        assertEquals("The call is no longer ringing.", senderNotice("The call is no longer ringing."))
        assertEquals("This call is being handled on another device.",
            senderNotice("This call is being handled on another device."))
        assertEquals("", senderNotice(""))
        val unknown = senderNotice("Something new from a newer Sender")
        assertTrue(unknown.endsWith("Something new from a newer Sender"))
        assertFalse(unknown == "Something new from a newer Sender")
        listOf("Bluetooth audio setup timed out. Reconnecting…", "Syncing the latest changes…",
            "Could not save the sharing change on this phone.", "Could not save this SMS request on this phone.",
            SMS_NOT_SENT).forEach { assertTrue(it, it in receiverNoticeResources) }
    }

    @Test fun syncOutcomeSeparatesSuccessFailureAndProgress() {
        assertEquals(true, syncOutcome("Messages and contacts are up to date."))
        assertNull(syncOutcome("Syncing messages and contacts…"))
        assertNull(syncOutcome("Syncing the latest changes…"))
        assertEquals(false, syncOutcome("Sync failed. Try again."))
        assertEquals(false, syncOutcome(senderNotice("Sender storage is busy.")))
    }

    @Test fun foregroundTypesDropTheMicrophoneBeforeGivingUp() {
        val link = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val mic = link or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        assertEquals(listOf(mic, link), foregroundTypeFallbacks(mic, link))
        val location = link or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        assertEquals(listOf(location or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, location, link),
            foregroundTypeFallbacks(location or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, location))
    }
}
