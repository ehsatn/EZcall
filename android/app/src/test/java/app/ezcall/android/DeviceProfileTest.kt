package app.ezcall.android

import app.ezcall.android.DeviceProfile.Support
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {
    @Test fun relaySupportNeedsBluetoothOnToJudgeAdvertising() {
        assertEquals(Support.UNSUPPORTED, DeviceProfile.relaySupport(false, null, null).support)
        assertEquals(Support.UNKNOWN, DeviceProfile.relaySupport(true, false, null).support)
        assertEquals(Support.UNSUPPORTED, DeviceProfile.relaySupport(true, true, false).support)
        assertEquals(Support.READY, DeviceProfile.relaySupport(true, true, true).support)
    }

    @Test fun callAudioSupportSeparatesFirmwareLimitsFromSetup() {
        assertEquals(Support.UNSUPPORTED, DeviceProfile.callAudioSupport(36, false, "ROOT", true).support)
        assertEquals(Support.UNSUPPORTED, DeviceProfile.callAudioSupport(32, true, "ROOT", null).support)
        assertEquals(Support.UNSUPPORTED, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", false).support)
        assertEquals(Support.NEEDS_SETUP, DeviceProfile.callAudioSupport(34, true, null, null).support)
        assertEquals(Support.NEEDS_SETUP, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", null).support)
        assertEquals(Support.READY, DeviceProfile.callAudioSupport(34, true, "SHIZUKU", true).support)
    }

    @Test fun listsBackgroundRisks() {
        assertEquals(emptyList<String>(), DeviceProfile.backgroundRisks(true, false, 10, false, true))
        val risks = DeviceProfile.backgroundRisks(false, true, 45, true, false)
        assertEquals(5, risks.size)
        assertTrue(risks.first().startsWith("battery optimization"))
    }

    @Test fun readsInterceptableFromComponentDiagnostics() {
        assertEquals(true, DeviceProfile.interceptable("Device: x\nInterceptable: true mode=0 telephony tx=true rx=true"))
        assertEquals(false, DeviceProfile.interceptable("Interceptable: false mode=0"))
        assertNull(DeviceProfile.interceptable(null))
        assertNull(DeviceProfile.interceptable("no component line"))
    }

    @Test fun namesExitReasons() {
        assertEquals("low_memory", DeviceProfile.exitReason(3))
        assertEquals("user_requested", DeviceProfile.exitReason(10))
        assertEquals("package_updated", DeviceProfile.exitReason(16))
        assertEquals("reason_99", DeviceProfile.exitReason(99))
    }

    @Test fun writesJson() {
        val json = DeviceProfile.json(linkedMapOf(
            "text" to "a\"b\\c\nd", "n" to 3, "ok" to true, "none" to null,
            "list" to listOf(1L, "x"), "nested" to mapOf("k" to "v")
        ))
        assertEquals("""{"text":"a\"b\\c\nd","n":3,"ok":true,"none":null,"list":[1,"x"],"nested":{"k":"v"}}""", json)
    }
}
