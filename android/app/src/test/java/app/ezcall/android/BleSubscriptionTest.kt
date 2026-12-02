package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleSubscriptionTest {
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
