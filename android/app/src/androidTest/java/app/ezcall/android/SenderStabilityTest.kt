package app.ezcall.android

import android.content.Context
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import app.ezcall.shared.R as SharedR

class SenderStabilityTest {
    @Test fun connectionReportNoticeRequiresAcknowledgmentOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val uploads = LinkedBlockingQueue<JSONObject>()
        val finishUpload = Semaphore(0)
        fun upload(context: Context, test: JSONObject?, receivers: List<JSONObject>): Boolean {
            uploads.add(JSONObject(DeviceProfile.cloudReport(context, test, receivers).current.toString(Charsets.UTF_8)))
            return finishUpload.tryAcquire(12, TimeUnit.SECONDS)
        }
        val key = "shared_connection_report_upload_accepted"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var notice: String
            var previous: Boolean? = null
            fun label(resource: Int) = By.text(instrumentation.targetContext.getString(resource))
            fun reportControl(resource: Int): androidx.test.uiautomator.UiObject2 {
                val text = instrumentation.targetContext.getString(resource)
                if (!device.hasObject(By.text(text))) {
                    UiScrollable(UiSelector().className(ScrollView::class.java).scrollable(true))
                        .scrollIntoView(UiSelector().text(text))
                }
                return requireNotNull(device.wait(Until.findObject(By.text(text)), 5_000)) { text }
            }

            scenario.onActivity { activity ->
                val preferences = activity.getPreferences(Context.MODE_PRIVATE)
                if (preferences.contains(key)) previous = preferences.getBoolean(key, false)
                preferences.edit().remove(key).commit()
                activity.uploadConnectionReport = ::upload
                notice = activity.getString(R.string.s_shared_report_notice)
            }
            try {
                device.wait(Until.findObject(label(R.string.s_ui_skip_setup)), 3_000)?.click()
                val badge = By.desc(instrumentation.targetContext.getString(R.string.s_connection_report))
                for (tab in listOf("sender_nav_sharing", "sender_nav_audio", "sender_nav_connection")) {
                    val item = By.res(instrumentation.targetContext.packageName, tab)
                    requireNotNull(device.wait(Until.findObject(item), 5_000)).click()
                    assertTrue(device.wait(Until.hasObject(badge), 5_000))
                    if (tab == "sender_nav_sharing") {
                        val scroll = UiScrollable(UiSelector().className(ScrollView::class.java).scrollable(true))
                        for (title in listOf(R.string.s_sender_network_allow, SharedR.string.s_tools_allow, SharedR.string.s_radios_allow)) {
                            val prefix = instrumentation.targetContext.getString(title) + "."
                            if (!device.hasObject(By.descStartsWith(prefix))) {
                                scroll.scrollIntoView(UiSelector().descriptionStartsWith(prefix))
                            }
                            assertTrue(device.hasObject(By.descStartsWith(prefix)))
                        }
                        reportControl(R.string.s_setup_device_permissions)
                    }
                }
                requireNotNull(device.wait(Until.findObject(badge), 5_000)).click()
                assertTrue(device.wait(Until.hasObject(By.text(notice)), 5_000))
                requireNotNull(device.findObject(label(SharedR.string.ez_cancel))).click()
                assertTrue(device.wait(Until.gone(By.text(notice)), 5_000))
                assertTrue(uploads.isEmpty())
                val settings = By.desc(instrumentation.targetContext.getString(SharedR.string.ez_settings))
                requireNotNull(device.wait(Until.findObject(settings), 5_000)).click()
                assertTrue(device.wait(Until.hasObject(badge), 5_000))
                reportControl(SharedR.string.ez_section_advanced).click()
                requireNotNull(device.wait(Until.findObject(badge), 5_000)).click()
                requireNotNull(device.wait(Until.findObject(label(R.string.s_connection_report_acknowledge)), 5_000)).click()
                val payload = requireNotNull(uploads.poll(12, TimeUnit.SECONDS))
                reportControl(R.string.s_connection_report_sending)
                finishUpload.release()
                assertTrue(device.wait(Until.gone(label(R.string.s_connection_report_sending)), 5_000))
                assertEquals(1, payload.getInt("schema"))
                assertFalse(payload.getJSONObject("profile").getJSONObject("device").has("fingerprint"))
                assertFalse(payload.getJSONObject("profile").has("recent_exits"))
                scenario.recreate()
                scenario.onActivity { it.uploadConnectionReport = ::upload }
                reportControl(R.string.s_connection_report).click()
                requireNotNull(uploads.poll(12, TimeUnit.SECONDS))
                reportControl(R.string.s_connection_report_sending)
                finishUpload.release()
                assertFalse(device.hasObject(By.text(notice)))
            } finally {
                finishUpload.release()
                scenario.onActivity { activity ->
                    val editor = activity.getPreferences(Context.MODE_PRIVATE).edit()
                    previous?.let { editor.putBoolean(key, it) } ?: editor.remove(key)
                    editor.commit()
                }
            }
        }
    }

    @Test fun pausedBluetoothShowsTheSenderActionAfterRecreation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        fun label(resource: Int) = By.text(instrumentation.targetContext.getString(resource))

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            device.wait(Until.findObject(label(R.string.s_ui_skip_setup)), 3_000)?.click()
            var previous = RelayState()
            try {
                scenario.onActivity {
                    previous = RelayState.current
                    RelayState.set(RelayState(running = true, detail = "Waiting for Bluetooth to turn on.",
                        receivers = listOf(ReceiverDevice("test-receiver", "Receiver fixture", false, false))))
                }
                assertTrue(device.wait(Until.hasObject(label(R.string.s_turn_on_bluetooth)), 5_000))
                scenario.recreate()
                assertTrue(device.wait(Until.hasObject(label(R.string.s_turn_on_bluetooth)), 5_000))
                val receiverAction = instrumentation.targetContext.getString(R.string.s_reconnect_receiver, "Receiver fixture")
                assertTrue(device.wait(Until.hasObject(By.desc(receiverAction)), 5_000))
            } finally {
                scenario.onActivity { RelayState.set(previous) }
            }
        }
    }
}
