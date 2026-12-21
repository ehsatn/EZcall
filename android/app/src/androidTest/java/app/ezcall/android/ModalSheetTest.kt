package app.ezcall.android

import android.app.Activity
import android.content.DialogInterface
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ModalSheetTest {
    @Test fun optionsFormsAndBackPreserveTheirActions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val launch = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        val ui = UiDevice.getInstance(instrumentation)
        ActivityScenario.launch<Activity>(launch).use { scenario ->
            lateinit var sheet: ModalSheetDialog
            var selected = -1
            scenario.onActivity { activity ->
                sheet = ModalSheetBuilder(activity).setTitle("Selection fixture")
                    .setSingleChoiceItems(arrayOf("First option", "Second option"), 1) { dialog, index ->
                        selected = index
                        dialog.dismiss()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
            val second = checkNotNull(ui.wait(Until.findObject(By.text("Second option")), 4_000))
            assertTrue(second.isChecked)
            checkNotNull(ui.wait(Until.findObject(By.text("First option")), 4_000)).click()
            instrumentation.waitForIdleSync()
            assertEquals(0, selected)
            assertFalse(sheet.isShowing)

            val canceled = CountDownLatch(1)
            scenario.onActivity { activity ->
                val field = EditText(activity).apply { showSoftInputOnFocus = false }
                sheet = ModalSheetBuilder(activity).setTitle("Form fixture").setView(field)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, null).show()
                sheet.setOnCancelListener { canceled.countDown() }
                sheet.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                    field.error = "Missing value"
                }
                sheet.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                assertEquals("Missing value", field.error.toString())
                assertTrue(sheet.isShowing)
            }
            assertTrue(ui.wait(Until.hasObject(By.text("Form fixture")), 4_000))
            ui.pressBack()
            assertTrue("Back did not cancel the sheet", canceled.await(4, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            assertFalse(sheet.isShowing)
        }
    }
}
