package app.ezcall.android

import android.Manifest.permission
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderCallScreenTest {
    @Test
    fun managedCallsRetryRejectedPacketsAndEndAnAlreadyDeliveredCall() {
        val controls = SenderCallControls(ApplicationProvider.getApplicationContext())
        val active = SenderCallControls.Snapshot(RelayService.Call("first", "", 0, "active"),
            owner = "receiver", hold = true, incoming = false, sim = null)
        val waiting = active.copy(call = active.call.copy(id = "waiting"))
        val delivered = mutableListOf<Pair<String, String>>()
        controls.publish(listOf(active, waiting), false, "receiver", false) { packet ->
            if (packet.getString("id") == "waiting") false
            else delivered.add(packet.getString("id") to packet.getString("state"))
        }
        controls.publish(listOf(waiting), false, "receiver", false) { packet ->
            delivered.add(packet.getString("id") to packet.getString("state"))
        }
        assertEquals(listOf("first" to "active", "first" to "ended", "waiting" to "active"), delivered)
    }

    @Test
    @Suppress("DEPRECATION")
    fun senderRequestsNeitherMicrophoneNorGlobalOverlayPermission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = app.requestedPermissions.orEmpty()
        assertFalse(permission.RECORD_AUDIO in permissions)
        assertFalse(permission.FOREGROUND_SERVICE_MICROPHONE in permissions)
        assertFalse(permission.SYSTEM_ALERT_WINDOW in permissions)
    }

    @Test
    fun handsetAudioButtonIsScopedToTheCallScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val button = By.desc(context.getString(R.string.s_use_handset_audio))
        val launch = Intent(context, SenderDialerActivity::class.java).setAction(SenderDialerActivity.SHOW_RELAY_CALL)
        instrumentation.runOnMainSync { RelayState.handsetAudioCallId = "test-call" }
        try {
            ActivityScenario.launch<SenderDialerActivity>(launch).use {
                assertTrue(device.wait(Until.hasObject(button), 5_000))
                device.pressHome()
                assertTrue(device.wait(Until.gone(button), 5_000))
            }
        } finally {
            instrumentation.runOnMainSync { RelayState.handsetAudioCallId = null }
        }
    }
}
