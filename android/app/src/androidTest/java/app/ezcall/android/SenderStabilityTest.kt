package app.ezcall.android

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderStabilityTest {
    @Test fun connectionReportNoticeRequiresAcknowledgmentOnce() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val chooser = Semaphore(0)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser.release()
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        val key = "connection_report_notice_accepted"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var report: String
                lateinit var notice: String
                var previous: Boolean? = null
                fun label(resource: Int) = By.text(instrumentation.targetContext.getString(resource))
                fun openReport() {
                    if (!device.hasObject(By.text(report))) {
                        UiScrollable(UiSelector().className(ScrollView::class.java).scrollable(true))
                            .scrollIntoView(UiSelector().text(report))
                    }
                    requireNotNull(device.wait(Until.findObject(By.text(report)), 5_000)).click()
                }

                scenario.onActivity { activity ->
                    val preferences = activity.getPreferences(Context.MODE_PRIVATE)
                    if (preferences.contains(key)) previous = preferences.getBoolean(key, false)
                    preferences.edit().remove(key).commit()
                    report = activity.getString(R.string.s_connection_report)
                    notice = activity.getString(R.string.s_connection_report_notice)
                }
                try {
                    device.wait(Until.findObject(label(R.string.s_ui_skip_setup)), 3_000)?.click()
                    openReport()
                    assertTrue(device.wait(Until.hasObject(By.text(notice)), 5_000))
                    requireNotNull(device.findObject(label(R.string.ez_cancel))).click()
                    assertTrue(device.wait(Until.gone(By.text(notice)), 5_000))
                    assertFalse(chooser.tryAcquire())
                    openReport()
                    requireNotNull(device.wait(Until.findObject(label(R.string.s_connection_report_acknowledge)), 5_000)).click()
                    assertTrue(chooser.tryAcquire(12, TimeUnit.SECONDS))
                    scenario.recreate()
                    openReport()
                    assertTrue(chooser.tryAcquire(12, TimeUnit.SECONDS))
                    assertFalse(device.hasObject(By.text(notice)))
                } finally {
                    scenario.onActivity { activity ->
                        val editor = activity.getPreferences(Context.MODE_PRIVATE).edit()
                        previous?.let { editor.putBoolean(key, it) } ?: editor.remove(key)
                        editor.commit()
                    }
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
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
                assertFalse(device.hasObject(label(R.string.s_reconnect)))
            } finally {
                scenario.onActivity { RelayState.set(previous) }
            }
        }
    }
}
