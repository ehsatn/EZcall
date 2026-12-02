package app.ezcall.android

import android.content.pm.PackageManager
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import java.io.IOException
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val role = if (context.packageName == "app.ezcall.receiver") UpdateRole.RECEIVER else UpdateRole.SENDER

    @Test fun updateCheckIsDiscoverableWithoutPairing() {
        launch().use {
            if (role == UpdateRole.SENDER) {
                device.wait(Until.findObject(By.text("Skip setup")), 3_000)?.click()
            }
            val settings = requireNotNull(device.wait(Until.findObject(By.desc("Settings")), 8_000)) {
                "Open Settings from the unpaired app"
            }
            settings.click()
            assertTrue("Settings screen did not open", device.wait(Until.hasObject(By.text("Settings")), 8_000))
            val label = "Check for app updates"
            val update = By.text(label)
            if (!device.wait(Until.hasObject(update), 2_000) &&
                device.hasObject(By.clazz(ScrollView::class.java).scrollable(true))) {
                UiScrollable(UiSelector().className(ScrollView::class.java).scrollable(true))
                    .scrollIntoView(UiSelector().text(label))
            }
            assertTrue("Update check is missing from Settings", device.wait(Until.hasObject(update), 5_000))
        }
    }

    @Test fun aSyntheticReleaseCanBeDeclinedBeforeDownloading() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                UpdatePrompt(activity, role) { _, _ ->
                    ReleaseUpdate("99.0.0", URI("https://example.invalid"), 1, ByteArray(32))
                }.check()
            }
            assertTrue(device.wait(Until.hasObject(By.textStartsWith("Version 99.0.0 is available")), 8_000))
            assertTrue(device.hasObject(By.res("android:id/button1")))
            requireNotNull(device.findObject(By.res("android:id/button2"))).click()
            assertTrue(device.wait(Until.gone(By.text("App updates")), 5_000))
        }
    }

    @Test fun anOfflineCheckLeavesTheAppUsable() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                UpdatePrompt(activity, role) { _, _ -> throw IOException("Synthetic offline check") }.check()
            }
            assertTrue(device.wait(Until.hasObject(By.textStartsWith("Could not reach GitHub")), 8_000))
            requireNotNull(device.findObject(By.res("android:id/button1"))).click()
            assertTrue(device.wait(Until.gone(By.text("App updates")), 5_000))
        }
    }

    @Test fun androidChecksTheInstalledSignerAndRejectsADifferentSigner() {
        val packages = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val current = packages.getPackageInfo(context.packageName, flags)
        val archive = requireNotNull(packages.getPackageArchiveInfo(context.applicationInfo.sourceDir, flags))
        val nextVersion = "99.0.0"
        assertEquals(UpdateMessage.INVALID, assertThrows(UpdateProblem::class.java) {
            validateUpdateIdentity(archive, current, requireNotNull(current.versionName))
        }.reason)
        archive.versionName = nextVersion
        archive.setLongVersionCode(current.longVersionCode + 1)
        validateUpdateIdentity(archive, current, nextVersion)

        archive.signingInfo = packages.getPackageInfo("android", flags).signingInfo
        assertEquals(UpdateMessage.SIGNATURE, assertThrows(UpdateProblem::class.java) {
            validateUpdateIdentity(archive, current, nextVersion)
        }.reason)
    }

    private fun launch() = ActivityScenario.launch<AppCompatActivity>(
        requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
    )
}
