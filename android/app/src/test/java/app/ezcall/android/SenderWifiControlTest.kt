package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderWifiControlTest {
    @Test fun onlySupportedNearbySecurityModesAreOffered() {
        assertEquals("open", SenderWifiControl.scanSecurity("[WPS][ESS]", supportsSae = true))
        assertEquals("wpa2", SenderWifiControl.scanSecurity("[WPA2-PSK+SAE-CCMP][ESS]", supportsSae = true))
        assertEquals("wpa3", SenderWifiControl.scanSecurity("[RSN-SAE-CCMP][ESS]", supportsSae = true))
        assertNull(SenderWifiControl.scanSecurity("[RSN-SAE-CCMP][ESS]", supportsSae = false))
        assertNull(SenderWifiControl.scanSecurity("[RSN-EAP-CCMP][ESS]", supportsSae = true))
        assertNull(SenderWifiControl.scanSecurity("[OWE_TRANSITION][ESS]", supportsSae = true))
    }

    @Test fun networkNamesAreBoundedInOctets() {
        assertTrue(SenderWifiControl.validSsid("é".repeat(16)))
        assertFalse(SenderWifiControl.validSsid("é".repeat(17)))
        assertFalse(SenderWifiControl.validSsid("name\nline"))
        assertFalse(SenderWifiControl.validSsid(" "))
    }
}
