package app.ezcall.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverCallOwnerTest {
    @Test fun receiverPlatformFollowsAuthenticatedRoleAndRecognizesLegacyDeviceNames() {
        assertEquals(ReceiverPlatform.ANDROID, ReceiverPlatform.detect("android_receiver", "iPhone"))
        assertEquals(ReceiverPlatform.IOS, ReceiverPlatform.detect("iphone_receiver", "Living room"))
        assertEquals(ReceiverPlatform.IOS, ReceiverPlatform.detect(null, "Maryam’s iPhone 15"))
        assertEquals(ReceiverPlatform.ANDROID, ReceiverPlatform.detect(null, "Android Receiver"))
        assertNull(ReceiverPlatform.detect(null, "Living room"))
    }

    @Test fun connectionTestTargetsOnlyTheSelectedReceiver() {
        val legacy = ReceiverLink("old")
        val updated = ReceiverLink("new", supportsPingReply = true)
        val other = ReceiverLink("other", supportsPingReply = true)
        assertNull(connectionTestTarget(emptyList(), updated.id))
        assertNull(connectionTestTarget(listOf(legacy, updated), legacy.id))
        assertEquals(updated, connectionTestTarget(listOf(legacy, other, updated), updated.id))
        assertNull(connectionTestTarget(listOf(other), updated.id))
    }

    @Test fun onlyAnOptedInConnectionGetsAudioRetryNotices() {
        val oldReceiver = ReceiverLink("iphone")
        val upgradedReceiver = ReceiverLink("android").apply { supportsAudioRetry = true }
        assertNull(oldReceiver.audioStateType(retrying = true))
        assertEquals("audio_stop", oldReceiver.audioStateType(retrying = false))
        assertEquals("audio_retry", upgradedReceiver.audioStateType(retrying = true))
        assertEquals("audio_stop", upgradedReceiver.audioStateType(retrying = false))
        assertNull(ReceiverLink(upgradedReceiver.id).audioStateType(retrying = true))
    }

    @Test fun firstEligibleActionWinsInEitherArrivalOrder() {
        for ((first, second) in listOf("iphone" to "android", "android" to "iphone")) {
            val owner = ReceiverCallOwner()
            assertTrue(owner.acquire("call", first))
            assertFalse(owner.acquire("call", second))
            assertFalse(owner.acquire("other-call", first))
            assertTrue(owner.owns("call", first))
            assertFalse(owner.owns("call", second))
        }
    }

    @Test fun reconnectKeepsOwnershipWithThePairedDeviceUntilTheCallEnds() {
        val owner = ReceiverCallOwner()
        val disconnected = ReceiverLink("first")
        val otherDevice = ReceiverLink("other")
        val reconnected = ReceiverLink("first")
        assertTrue(owner.acquire("call", disconnected.id))
        assertFalse(owner.owns("call", otherDevice.id))
        assertFalse(owner.acquire("call", otherDevice.id))
        assertTrue(owner.owns("call", reconnected.id))
        owner.release("unrelated-call")
        assertTrue(owner.owns("call", reconnected.id))
        owner.release("call")
        assertNull(owner.claim)
        assertTrue(owner.acquire("next-call", otherDevice.id))
    }
}
