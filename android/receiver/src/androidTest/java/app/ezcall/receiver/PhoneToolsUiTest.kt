package app.ezcall.receiver

import android.app.LocaleManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.LocaleList
import android.view.View
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiScrollable
import androidx.test.uiautomator.UiSelector
import androidx.test.uiautomator.Until
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import app.ezcall.shared.R as SharedR

class PhoneToolsUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Test fun wifiListAndPasswordSheetInPersianAndEnglish() {
        val state = ReceiverState
        val applicationLocales = if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
        } else AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val connected = state.connected
        val wifiTools = state.wifiTools
        val wifi = state.senderWifi
        val networks = state.wifiNetworks
        try {
            instrumentation.runOnMainSync {
                state.connected = true
                state.wifiTools = true
                state.senderWifi = true
                state.wifiNetworks = listOf(
                    ReceiverWifiNetwork("Test Open", "open", null, false),
                    ReceiverWifiNetwork("Test Secure", "wpa2", null, false),
                )
            }
            for ((language, nightMode) in listOf(
                "fa" to AppCompatDelegate.MODE_NIGHT_YES, "en" to AppCompatDelegate.MODE_NIGHT_NO
            )) {
                setLocale(language)
                ActivityScenario.launch<PhoneToolsActivity>(Intent(context, PhoneToolsActivity::class.java)).use { screen ->
                    screen.onActivity { it.delegate.localNightMode = nightMode }
                    var joinLabel = ""
                    var openLabel = ""
                    screen.onActivity {
                        val direction = if (language == "fa") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                        assertEquals(direction, it.resources.configuration.layoutDirection)
                        joinLabel = it.getString(R.string.ez_tools_wifi_join)
                        openLabel = it.getString(R.string.ez_tools_wifi_open)
                    }
                    if (!device.wait(Until.hasObject(By.text("Test Secure")), 3_000)) {
                        UiScrollable(UiSelector().scrollable(true)).scrollIntoView(UiSelector().text("Test Secure"))
                    }
                    assertTrue(device.wait(Until.hasObject(By.text(openLabel)), 5_000))
                    capture("wifi-$language")
                    requireNotNull(device.findObject(By.text("Test Secure"))).click()
                    assertTrue(device.wait(Until.hasObject(By.text(joinLabel)), 5_000))
                    assertTrue(device.hasObject(By.clazz("android.widget.EditText")))
                    capture("wifi-password-$language")
                    device.pressBack()
                }
            }
        } finally {
            setLocale(applicationLocales)
            instrumentation.runOnMainSync {
                state.connected = connected
                state.wifiTools = wifiTools
                state.senderWifi = wifi
                state.wifiNetworks = networks
            }
        }
    }

    private fun setLocale(tags: String) = instrumentation.runOnMainSync {
        if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tags)
        } else AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags))
    }

    @Test fun connectionStateAndRadioConfirmation() {
        val state = ReceiverState
        val connected = state.connected
        val tools = state.phoneTools
        instrumentation.runOnMainSync {
            state.connected = false
            state.phoneTools = null
        }
        try {
            ActivityScenario.launch<PhoneToolsActivity>(Intent(context, PhoneToolsActivity::class.java)).use { screen ->
                screen.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_NO }
                see(SharedR.string.ez_tools_connect)
                see(R.string.r_reconnect_now)
                assertFalse(device.hasObject(By.text(context.getString(SharedR.string.ez_tools_link))))
                capture("disconnected")

                screen.onActivity {
                    state.connected = true
                    state.phoneTools = JSONObject("""{
                        "phone_allowed":true,"radio_allowed":true,"radio_ready":true,
                        "airplane":false,"bt_tether":true,"data_sim":1,"can_data_sim":true,
                        "find":true,"ringer":"normal","ringer_modes":["normal","vibrate","silent"],
                        "lines":[{"id":1,"label":"SIM 2 · Test Operator","signal":3,"network":13,"maximum":5,"choices":[4,5],"ussd":true,"menu":true}]
                    }""")
                    state.changed()
                }
                see(R.string.r_tools_sim_inactive)
                see(SharedR.string.ez_tools_link)
                assertFalse(device.hasObject(By.text(context.getString(R.string.r_reconnect_now))))
                capture("light")
                val carrier = requireNotNull(device.findObject(By.text("Test Operator")))
                carrier.click()
                see(SharedR.string.ez_tools_network_type)
                device.pressBack()

                val airplane = context.getString(SharedR.string.ez_tools_airplane)
                if (!device.hasObject(By.desc(airplane))) {
                    UiScrollable(UiSelector().scrollable(true)).scrollIntoView(UiSelector().description(airplane))
                }
                requireNotNull(device.findObject(By.desc(airplane))).click()
                see(SharedR.string.ez_tools_confirm_airplane)
                device.pressBack()
                assertFalse(requireNotNull(device.findObject(By.desc(airplane))).isChecked)

                screen.onActivity { it.delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES }
                see(R.string.r_sender_connected)
                capture("dark")

                screen.onActivity {
                    state.phoneTools!!.getJSONArray("lines").put(JSONObject(
                        """{"id":2,"label":"SIM 1 · Second Network","signal":2,"network":20}"""
                    ))
                    state.changed()
                }
                assertTrue(device.wait(Until.hasObject(By.text("Second Network")), 5_000))
                assertFalse(device.hasObject(By.text(context.getString(R.string.r_tools_sim_inactive))))
                capture("dual")
            }
        } finally {
            instrumentation.runOnMainSync {
                state.connected = connected
                state.phoneTools = tools
            }
        }
    }

    @Test fun unavailableKeypadSimRequiresChoiceAndKeepsCode() {
        val connected = ReceiverState.connected
        val tools = ReceiverState.phoneTools
        val code = "*123#"
        instrumentation.runOnMainSync {
            ReceiverState.connected = true
            ReceiverState.phoneTools = JSONObject("""{
                "phone_allowed":true,"ussd_permission":true,
                "lines":[{"id":2,"label":"Test SIM 2","ussd":true}]
            }""")
        }
        val launch = Intent(context, PhoneToolsActivity::class.java)
            .putExtra(PhoneToolsActivity.KEYPAD_CODE, code)
            .putExtra(PhoneToolsActivity.KEYPAD_SIM, 1)
            .putExtra(PhoneToolsActivity.KEYPAD_SIM_EXPLICIT, true)
        try {
            ActivityScenario.launch<PhoneToolsActivity>(launch).use { screen ->
                see(SharedR.string.ez_sim_unavailable)
                screen.recreate()
                see(SharedR.string.ez_sim_unavailable)
                screen.onActivity {
                    ReceiverState.phoneTools!!.getJSONArray("lines").put(
                        JSONObject("""{"id":1,"label":"Test SIM 1","ussd":true}""")
                    )
                    ReceiverState.changed()
                }
                see(SharedR.string.ez_sim_unavailable)
                val carrierRow = By.text(context.getString(SharedR.string.ez_tools_ussd_help))
                requireNotNull(device.wait(Until.findObject(carrierRow), 5_000)).click()
                requireNotNull(device.wait(Until.findObject(By.text("Test SIM 2")), 5_000)).click()
                assertTrue(device.wait(Until.hasObject(By.clazz("android.widget.EditText").text(code)), 5_000))
                device.pressBack()
            }
        } finally {
            instrumentation.runOnMainSync {
                ReceiverState.connected = connected
                ReceiverState.phoneTools = tools
            }
        }
    }

    private fun see(string: Int) {
        val text = context.getString(string)
        assertTrue(text, device.wait(Until.hasObject(By.text(text)), 5_000))
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("capturePhoneTools") != "true") return
        device.waitForIdle()
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, "phone-tools-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
