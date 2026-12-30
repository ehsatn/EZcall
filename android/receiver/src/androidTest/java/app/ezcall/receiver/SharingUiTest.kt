package app.ezcall.receiver

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

class SharingUiTest {
    @Test fun sharingSectionsAndTouchTargets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<CompanionActivity>(Intent(context, CompanionActivity::class.java)).use { screen ->
            screen.onActivity { activity ->
                val labels = mutableListOf<String>()
                fun inspect(view: View) {
                    if (view is TextView && ViewCompat.isAccessibilityHeading(view)) labels.add(view.text.toString())
                    if (view is android.widget.CompoundButton) {
                        assertTrue(view.minimumHeight >= (48 * view.resources.displayMetrics.density).toInt())
                    }
                    if (view is ViewGroup) repeat(view.childCount) { inspect(view.getChildAt(it)) }
                }
                inspect(activity.findViewById(android.R.id.content))
                assertTrue("Sharing headings: $labels", labels.any { it == "Photos and files" || it == "عکس و فایل" })
                assertTrue(labels.any { it == "App notifications" || it == "اعلان برنامه‌ها" })
            }
        }
    }
}
