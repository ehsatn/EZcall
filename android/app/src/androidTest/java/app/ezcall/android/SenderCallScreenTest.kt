package app.ezcall.android

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.concurrent.atomic.AtomicReference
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
    fun senderDeclaresOptionalCallOverlayWithoutMicrophonePermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = app.requestedPermissions.orEmpty()
        assertFalse(permission.RECORD_AUDIO in permissions)
        assertFalse(permission.FOREGROUND_SERVICE_MICROPHONE in permissions)
        assertTrue(permission.SYSTEM_ALERT_WINDOW in permissions)
    }

    @Test
    fun handsetAudioButtonIsScopedToTheCallScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val button = By.desc(context.getString(R.string.s_use_handset_audio))
        val controls = By.text(context.getString(R.string.s_relay_open_call_audio))
        val handoff = AtomicReference<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            device.wait(Until.findObject(By.text(context.getString(R.string.s_ui_skip_setup))), 3_000)?.click()
            val previous = RelayState.current
            try {
                scenario.onActivity {
                    RelayState.set(RelayState(running = true, connected = true))
                    RelayState.useHandsetAudio = { handoff.set(it) }
                    RelayState.handsetAudioCallId = "test-call"
                }
                assertFalse(device.hasObject(button))
                requireNotNull(device.wait(Until.findObject(controls), 5_000)).click()
                requireNotNull(device.wait(Until.findObject(button), 5_000)).click()
                instrumentation.waitForIdleSync()
                assertEquals("test-call", handoff.get())
                device.pressHome()
                assertTrue(device.wait(Until.gone(button), 5_000))
            } finally {
                instrumentation.runOnMainSync {
                    RelayState.handsetAudioCallId = null
                    RelayState.useHandsetAudio = null
                    RelayState.set(previous)
                }
            }
        }
    }
}
