package app.ezcall.receiver

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.R as M
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.AccessibilityDelegateCompat
import com.google.android.material.color.MaterialColors
import app.ezcall.android.ModalSheetBuilder
import app.ezcall.android.ReceiverJoinPhase
import app.ezcall.android.ReceiverHotspotSnapshot
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.shape.CornerFamily
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import org.json.JSONObject

internal class PhoneToolsActivity : AppCompatActivity() {
    private val state get() = ReceiverState
    private lateinit var content: LinearLayout
    private var rendered: List<Any?>? = null
    private var keypadEntryHandled = false
    private var keypadRequiresSelection = false
    private val keypadEntry get() = intent.getStringExtra(KEYPAD_CODE)
    private val busy get() = state.phoneToolsPending || state.networkPending

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keypadEntryHandled = savedInstanceState?.getBoolean("keypadEntryHandled") == true
        keypadRequiresSelection = savedInstanceState?.getBoolean("keypadRequiresSelection") == true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = column().apply { setBackgroundColor(tone(M.attr.colorSurface)) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val side = dp(((resources.configuration.screenWidthDp - 600) / 2).coerceAtLeast(0))
            view.setPadding(bars.left + side, bars.top, bars.right + side, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        title = getString(if (keypadEntry == null) R.string.ez_tools_title else R.string.ez_tools_ussd)
        val toolbar = MaterialToolbar(this).apply {
            setNavigationIcon(R.drawable.receiver_back)
            setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        content = column().apply { setPaddingRelative(dp(16), dp(4), dp(16), dp(24)) }
        root.addView(ScrollView(this).apply {
            addView(content)
            isFillViewport = true
            setOnScrollChangeListener { _, _, y, _, _ ->
                toolbar.title = if (y >= (content.getChildAt(0)?.bottom ?: Int.MAX_VALUE)) this@PhoneToolsActivity.title else ""
            }
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("keypadEntryHandled", keypadEntryHandled)
        outState.putBoolean("keypadRequiresSelection", keypadRequiresSelection)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        state.listeners.add(::render)
        render()
    }

    override fun onPostResume() {
        super.onPostResume()
        presentRingingCall()
    }

    override fun onStop() {
        state.listeners.remove(::render)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ReceiverService.current?.refreshLocalHotspotPermissions()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == LOCAL_HOTSPOT) {
            ReceiverService.current?.refreshLocalHotspotPermissions()
            rendered = null
            render()
        }
    }

    private fun render() {
        presentRingingCall()
        val status = state.phoneTools
        val signature = listOf(state.connected, state.senderStatusSeen, status?.toString(), state.phoneToolOutcome,
            state.carrierSession, state.carrierText, state.phoneToolsPending, state.wifiTools, state.senderWifi,
            state.wifiNetworks, state.senderNetworkAllowed, state.localHotspot, busy)
        if (signature == rendered) return
        rendered = signature
        content.removeAllViews()
        val connection = when {
            !state.connected -> R.string.ez_tools_connect
            status != null -> R.string.r_sender_connected
            state.senderStatusSeen -> R.string.ez_tools_update
            else -> R.string.ez_tools_working
        }
        overview(connection)
        if (state.phoneToolsPending) {
            if (connection != R.string.ez_tools_working) feedback()
        } else state.phoneToolOutcome?.let { feedback(it) }
        if (!state.connected) {
            content.addView(MaterialButton(this).apply {
                setText(R.string.r_reconnect_now)
                minimumHeight = dp(48)
                setOnClickListener {
                    startActivity(Intent(context, ReceiverActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            return
        }
        if (status == null) {
            if (keypadEntry == null) {
                showLocalHotspotSection()
                showWifiSection()
            }
            return
        }

        val lines = status.optJSONArray("lines").objects()
        if (keypadEntry == null) {
            if (status.optBoolean("radio_allowed")) simCards(status, lines)
            heading(R.string.ez_tools_link)
            group { mobileNetwork(status, lines) }
            heading(R.string.ez_tools_handset)
            group { handset(status) }
            showLocalHotspotSection()
            showWifiSection()
        }
        if (!status.optBoolean("phone_allowed")) {
            if (keypadEntry != null) group(top = 12) { note(R.drawable.ic_call, R.string.ez_tools_phone_opt_in) }
            return
        }
        val ussdLines = lines.filter { it.optBoolean("ussd") }
        val preferred = intent.getIntExtra(KEYPAD_SIM, -1)
        val preferredLine = ussdLines.firstOrNull { it.optInt("id") == preferred }
        if (!keypadEntryHandled && preferredLine == null && intent.getBooleanExtra(KEYPAD_SIM_EXPLICIT, false)) {
            keypadRequiresSelection = true
        }
        group(top = 12) { carrierSection(status, ussdLines) }
        val typed = keypadEntry?.let { normalizedCode(it, reply = false) }
        if (!keypadEntryHandled && !keypadRequiresSelection && !busy && typed != null && state.carrierSession == null) {
            val line = preferredLine ?: ussdLines.singleOrNull()
            if (line != null) sendCode(line, typed, line.optBoolean("menu"))
        }
    }

    private fun showLocalHotspotSection() {
        heading(R.string.r_local_hotspot_title)
        group { localHotspotSection() }
    }

    private fun LinearLayout.localHotspotSection() {
        val snapshot = state.localHotspot
        val transport = when {
            state.callTransport == ReceiverCallTransport.WIFI || snapshot.connected -> getString(R.string.r_local_hotspot_transport_wifi)
            state.connected -> getString(R.string.r_local_hotspot_transport_bt)
            else -> getString(R.string.r_local_hotspot_transport_other)
        }
        addRow(R.drawable.receiver_wifi, getString(R.string.r_local_hotspot_transport, transport), null, null)
        val status = localHotspotStatusText(snapshot)
        val detail = if (snapshot.attempts > 0 && (snapshot.phase == ReceiverJoinPhase.BACKOFF || snapshot.phase == ReceiverJoinPhase.CONNECTING)) {
            getString(R.string.r_local_hotspot_attempts, snapshot.attempts)
        } else null
        addRow(R.drawable.receiver_wifi, status, detail, null)
        if (!ReceiverHotspotPermissions.granted(this@PhoneToolsActivity)) {
            addRow(R.drawable.receiver_wifi, getString(R.string.r_local_hotspot_allow),
                getString(R.string.r_local_hotspot_status_permission)) {
                requestPermissions(ReceiverHotspotPermissions.required(), LOCAL_HOTSPOT)
            }
        }
        if (ReceiverHotspotPermissions.locationServicesRequired() &&
            !ReceiverHotspotPermissions.locationEnabled(this@PhoneToolsActivity)) {
            addRow(R.drawable.receiver_wifi, getString(R.string.r_local_hotspot_open_location),
                getString(R.string.r_local_hotspot_status_location)) {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
        }
        addRow(R.drawable.receiver_sync, getString(R.string.r_local_hotspot_retry), null) {
            if (ReceiverHotspotPermissions.granted(this@PhoneToolsActivity)) {
                ReceiverService.current?.refreshLocalHotspotPermissions()
                ReceiverService.current?.retryLocalHotspot()
            } else requestPermissions(ReceiverHotspotPermissions.required(), LOCAL_HOTSPOT)
        }
        if (snapshot.phase == ReceiverJoinPhase.BACKOFF || snapshot.phase == ReceiverJoinPhase.UNSUPPORTED ||
            snapshot.phase == ReceiverJoinPhase.WAITING_WIFI || snapshot.phase == ReceiverJoinPhase.UNAVAILABLE) {
            note(R.drawable.receiver_wifi, R.string.r_local_hotspot_guidance)
        }
        if (snapshot.phase == ReceiverJoinPhase.WAITING_LOCATION) {
            addRow(R.drawable.receiver_wifi, getString(R.string.r_local_hotspot_open_location), null) {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
        }
        if (snapshot.phase == ReceiverJoinPhase.UNSUPPORTED || snapshot.phase == ReceiverJoinPhase.WAITING_WIFI ||
            snapshot.phase == ReceiverJoinPhase.WAITING_PERMISSION) {
            addRow(R.drawable.receiver_wifi, getString(R.string.r_local_hotspot_open_wifi), null) {
                runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            }
        }
    }

    private fun localHotspotStatusText(snapshot: ReceiverHotspotSnapshot): String = when (snapshot.phase) {
        ReceiverJoinPhase.IDLE -> getString(R.string.r_local_hotspot_status_idle)
        ReceiverJoinPhase.WAITING_OFFER, ReceiverJoinPhase.WAITING_NEED -> getString(
            if (snapshot.hasOffer) R.string.r_local_hotspot_status_waiting else R.string.r_local_hotspot_status_waiting_need)
        ReceiverJoinPhase.WAITING_PERMISSION -> getString(R.string.r_local_hotspot_status_permission)
        ReceiverJoinPhase.WAITING_LOCATION -> getString(R.string.r_local_hotspot_status_location)
        ReceiverJoinPhase.WAITING_WIFI -> getString(R.string.r_local_hotspot_status_wifi_off)
        ReceiverJoinPhase.CONNECTING -> getString(R.string.r_local_hotspot_status_connecting)
        ReceiverJoinPhase.CONNECTED -> getString(R.string.r_local_hotspot_status_connected)
        ReceiverJoinPhase.BACKOFF -> getString(R.string.r_local_hotspot_status_retrying)
        ReceiverJoinPhase.UNSUPPORTED -> getString(R.string.r_local_hotspot_status_unsupported)
        ReceiverJoinPhase.UNAVAILABLE -> getString(R.string.r_local_hotspot_status_unavailable)
    }

    private fun showWifiSection() {
        heading(R.string.ez_tools_wifi_title)
        group { wifiSection() }
    }

    private fun LinearLayout.wifiSection() {
        if (!state.wifiTools || state.senderWifi == null) {
            note(R.drawable.receiver_wifi, if (state.senderNetworkAllowed == false) R.string.r_sender_network_allow
                else R.string.ez_tools_wifi_setup)
            return
        }
        switchRow(R.drawable.receiver_wifi, R.string.ez_tools_wifi, state.senderWifi, "wifi_set")
        if (state.senderWifi != true) return
        addRow(R.drawable.receiver_wifi, getString(R.string.ez_tools_wifi_scan), null) {
            command("wifi_scan", JSONObject())
        }
        state.wifiNetworks?.let { networks ->
            if (networks.isEmpty()) note(R.drawable.receiver_wifi, R.string.ez_tools_wifi_empty)
            for (network in networks) {
                val detail = when {
                    network.connected -> R.string.ez_tools_wifi_current
                    network.networkId != null -> R.string.ez_tools_wifi_saved
                    network.needsPassword -> R.string.ez_tools_wifi_password
                    else -> R.string.ez_tools_wifi_open
                }
                addRow(R.drawable.receiver_wifi, network.ssid, getString(detail),
                    if (network.connected) null else ({ selectWifi(network) }))
            }
        }
    }

    private fun selectWifi(network: ReceiverWifiNetwork) {
        fun join(password: String?) {
            command("wifi_join", JSONObject().put("ssid", network.ssid).put("security", network.security)
                .put("network_id", network.networkId).put("wifi_password", password))
        }
        if (!network.needsPassword) return join(null)
        val field = TextInputLayout(this, null, M.attr.textInputOutlinedStyle).apply {
            hint = getString(R.string.ez_tools_wifi_password)
        }
        val input = TextInputEditText(field.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(64))
            setSingleLine()
            isSaveEnabled = false
        }
        field.addView(input)
        val dialog = ModalSheetBuilder(this).setTitle(R.string.ez_tools_wifi_password)
            .setMessage(network.ssid).setView(field)
            .setNegativeButton(R.string.ez_cancel, null).setPositiveButton(R.string.ez_tools_wifi_join, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val password = input.text.toString()
            if (password.isEmpty()) field.error = getString(R.string.ez_tools_wifi_password)
            else {
                join(password)
                input.text?.clear()
                dialog.dismiss()
            }
        }
    }

    private fun LinearLayout.mobileNetwork(status: JSONObject, lines: List<JSONObject>) {
        if (!status.optBoolean("radio_allowed")) {
            note(R.drawable.tools_signal, R.string.ez_tools_radios_opt_in)
            return
        }
        if (!status.optBoolean("radio_ready") && !state.phoneToolsPending) {
            note(R.drawable.ic_settings, R.string.ez_tools_radio_setup)
        }
        val dataSim = (status.opt("data_sim") as? Int)
        val dataLabel = lines.firstOrNull { it.optInt("id") == dataSim }?.optString("label")
        addRow(R.drawable.tools_sim, getString(R.string.ez_tools_data_sim), dataLabel ?: getString(R.string.ez_tools_unknown),
            if (status.optBoolean("can_data_sim")) { {
                choose(R.string.ez_tools_data_sim, lines.map { it.optString("label") }) { index ->
                    val target = lines[index]
                    if (target.optInt("id") != dataSim) confirm(getString(R.string.ez_tools_data_sim),
                        "data_sim", JSONObject().put("sim", target.optInt("id")))
                }
            } } else null)
        switchRow(R.drawable.ic_bluetooth, R.string.ez_tools_bluetooth_tether, status.opt("bt_tether") as? Boolean, "bt_tether")
        switchRow(R.drawable.tools_airplane, R.string.ez_tools_airplane, status.opt("airplane") as? Boolean, "airplane")
    }

    private fun LinearLayout.handset(status: JSONObject) {
        if (!status.optBoolean("phone_allowed")) {
            note(R.drawable.ic_call, R.string.ez_tools_phone_opt_in)
            return
        }
        if (status.optBoolean("find")) {
            val finding = status.optBoolean("finding")
            addRow(if (finding) R.drawable.ic_close else R.drawable.tools_find,
                getString(if (finding) R.string.ez_tools_stop_find else R.string.ez_tools_find),
                getString(if (finding) R.string.ez_tools_finding else R.string.ez_tools_find_help)) {
                command("find", JSONObject().put("enabled", !finding))
            }
        }
        val modes = status.optJSONArray("ringer_modes").values().filterIsInstance<String>()
        addRow(R.drawable.ic_notifications, getString(R.string.ez_tools_ringer), status.optString("ringer").takeIf(String::isNotBlank)?.let(::modeLabel)
            ?: getString(R.string.ez_tools_unknown), if (modes.isNotEmpty()) { {
            choose(R.string.ez_tools_ringer, modes.map(::modeLabel)) { index ->
                command("ringer", JSONObject().put("mode", modes[index]))
            }
        } } else null)
    }

    private fun LinearLayout.carrierSection(status: JSONObject, ussdLines: List<JSONObject>) {
        if (keypadRequiresSelection && !keypadEntryHandled) {
            note(R.drawable.tools_sim, R.string.ez_sim_unavailable)
        }
        if (ussdLines.isEmpty()) note(R.drawable.tools_code, if (status.optBoolean("ussd_permission"))
            R.string.ez_tools_no_sims else R.string.ez_tools_permission)
        if (state.carrierSession == null && ussdLines.isNotEmpty()) {
            addRow(R.drawable.tools_code, getString(R.string.ez_tools_ussd), getString(R.string.ez_tools_ussd_help)) {
                choose(R.string.ez_tools_sim, ussdLines.map { it.optString("label") }) { index ->
                    val line = ussdLines[index]
                    val sendCode: (Boolean) -> Unit = { interactive ->
                        enterCode(if (interactive) R.string.ez_tools_menu else R.string.ez_tools_one_shot,
                            initial = keypadEntry.orEmpty()) { code -> sendCode(line, code, interactive) }
                    }
                    if (line.optBoolean("menu")) choose(R.string.ez_tools_ussd,
                        listOf(getString(R.string.ez_tools_one_shot), getString(R.string.ez_tools_menu))) { sendCode(it == 1) }
                    else sendCode(false)
                }
            }
            if (ussdLines.none { it.optBoolean("menu") }) note(R.drawable.ic_settings, R.string.ez_tools_menu_setup)
        }
        state.carrierText?.let { text ->
            listItem(R.drawable.ic_sms, getString(R.string.ez_tools_carrier_answer), text, selectable = true)
        }
        state.carrierSession?.let { session ->
            addRow(R.drawable.receiver_send, getString(R.string.ez_tools_reply), null) {
                enterCode(R.string.ez_tools_reply, reply = true) { text ->
                    command("ussd_reply", JSONObject().put("session", session).put("text", text))
                }
            }
            addRow(R.drawable.ic_close, getString(R.string.ez_tools_cancel_menu), null) {
                command("ussd_cancel", JSONObject().put("session", session))
            }
        }
    }

    private fun sendCode(line: JSONObject, code: String, interactive: Boolean) {
        val service = ReceiverService.current ?: return
        if (busy || !state.connected) return
        keypadEntryHandled = true
        service.usePhoneTool("ussd_send", JSONObject().put("sim", line.optInt("id"))
            .put("text", code).put("interactive", interactive))
    }

    private fun simCards(status: JSONObject, lines: List<JSONObject>) {
        val remaining = lines.toMutableList()
        val slots = (1..2).map { slot ->
            remaining.firstOrNull { slotNumber(it) == slot }?.also { remaining.remove(it) }
        }
        val cards = slots.mapIndexed { index, match ->
            val line = match ?: remaining.firstOrNull { slotNumber(it) == null }?.also { remaining.remove(it) }
            simCard(status, index + 1, line)
        } + remaining.map { simCard(status, slotNumber(it), it) }
        val config = resources.configuration
        val columns = if (config.screenWidthDp < 340 || config.fontScale > 1.3f) 1 else 2
        for (band in cards.chunked(columns)) {
            content.addView(LinearLayout(this).apply {
                isBaselineAligned = false
                band.forEachIndexed { index, card ->
                    addView(card, LinearLayout.LayoutParams(0, -1, 1f).apply {
                        if (index > 0) marginStart = dp(10)
                    })
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
    }

    private fun slotNumber(line: JSONObject) = line.optString("label").substringBefore(" · ")
        .takeLastWhile { it.isDigit() }.toIntOrNull()?.takeIf { it > 0 }

    private fun simCard(status: JSONObject, slot: Int?, line: JSONObject?): MaterialCardView {
        val id = line?.optInt("id")
        val selected = id != null && id == status.opt("data_sim")
        val ink = tone(if (selected) M.attr.colorOnPrimaryContainer else M.attr.colorOnSurface)
        val detailInk = tone(if (selected) M.attr.colorOnPrimaryContainer else M.attr.colorOnSurfaceVariant)
        val accent = tone(if (selected) M.attr.colorOnPrimaryContainer else androidx.appcompat.R.attr.colorPrimary)
        val simLabel = line?.optString("label").orEmpty()
        val recognized = line?.let(::slotNumber)
        val heading = if (slot != null) getString(R.string.ez_sim_slot, slot) else simLabel.substringBefore(" · ")
        val carrier = if (recognized == null && slot != null) simLabel else simLabel.substringAfter(" · ", "")
        val network = networkLabel(line?.optInt("network") ?: 0)
        val networkBadge = network != R.string.ez_tools_network_unknown && network != R.string.ez_tools_iwlan
        val level = (line?.opt("signal") as? Int)?.takeIf { it in 0..4 }
        val maximum = (line?.opt("maximum") as? Int)?.let { getString(R.string.ez_tools_maximum, it) }
        val choices = line?.optJSONArray("choices").values().filterIsInstance<Int>().filter { it in 2..5 }
        val surface = when {
            selected -> M.attr.colorPrimaryContainer
            line != null -> M.attr.colorSurfaceContainerHigh
            else -> M.attr.colorSurfaceContainerLow
        }
        return panel(surface, radius = 16).apply {
            preventCornerOverlap = false
            shapeAppearanceModel = shapeAppearanceModel.toBuilder().apply {
                if (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                    setTopLeftCorner(CornerFamily.CUT, dp(22).toFloat())
                } else setTopRightCorner(CornerFamily.CUT, dp(22).toFloat())
            }.build()
            if (line == null) {
                strokeWidth = dp(1)
                setStrokeColor(ColorStateList.valueOf(tone(M.attr.colorOutlineVariant)))
            }
            isScreenReaderFocusable = true
            val clickable = line != null && choices.size > 1 && !busy
            // Announce the SIM's network and data role, and its button role when it opens network choices.
            ViewCompat.setStateDescription(this, listOfNotNull(
                getString(network).takeIf { line != null },
                maximum,
                getString(R.string.ez_tools_data_sim).takeIf { selected },
            ).joinToString(", ").ifEmpty { null })
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (clickable) info.className = android.widget.Button::class.java.name
                }
            })
            if (clickable) {
                isFocusable = true
                ViewCompat.replaceAccessibilityAction(this, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                    getString(R.string.ez_tools_network_type), null)
                setOnClickListener {
                    choose(R.string.ez_tools_network_type, choices.map { getString(R.string.ez_tools_generation, it) }) { index ->
                        if (choices[index] != line.optInt("maximum")) confirm(getString(R.string.ez_tools_network_type),
                            "network_type", JSONObject().put("sim", id).put("value", choices[index]))
                    }
                }
            }
            addView(column().apply {
                minimumHeight = dp(130)
                setPaddingRelative(dp(14), dp(12), dp(14), dp(12))
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(icon(R.drawable.tools_sim_chip, if (line == null) detailInk else accent),
                        LinearLayout.LayoutParams(dp(32), dp(26)))
                    addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
                    if (networkBadge) {
                        addView(label(getString(network)).apply {
                            setTextAppearance(R.style.TextAppearance_ezcall_LabelMedium)
                            setTextColor(accent)
                            setPaddingRelative(dp(8), dp(3), dp(8), dp(3))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(12).toFloat()
                                setColor(tone(if (selected) M.attr.colorSurfaceContainerLow else M.attr.colorSecondaryContainer))
                            }
                        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                    }
                })
                addView(label(heading).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_TitleMedium)
                    setTextColor(ink)
                    setPaddingRelative(0, dp(6), 0, 0)
                })
                if (carrier.isNotBlank() || line == null) addView(label(carrier.ifBlank { getString(R.string.r_tools_sim_inactive) }).apply {
                    setTextColor(detailInk)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (line != null) {
                    addView(LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPaddingRelative(0, dp(6), 0, 0)
                        addView(LinearLayout(context).apply {
                            gravity = Gravity.BOTTOM
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            for (bar in 1..4) addView(View(context).apply {
                                background = GradientDrawable().apply {
                                    cornerRadius = dp(1).toFloat()
                                    setColor(accent)
                                }
                                if (bar > (level ?: 0)) alpha = 0.27f
                            }, LinearLayout.LayoutParams(dp(3), dp(4 + 3 * bar)).apply {
                                if (bar > 1) marginStart = dp(2)
                            })
                        }, LinearLayout.LayoutParams(-2, -2))
                        val signal = level?.let { getString(R.string.ez_tools_signal, it) }
                            ?: getString(R.string.ez_tools_signal_unknown)
                        addView(label(signal).apply {
                            setTextAppearance(R.style.TextAppearance_ezcall_BodySmall)
                            setTextColor(detailInk)
                        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
                        if (choices.size > 1) addView(icon(R.drawable.receiver_forward, detailInk).apply {
                            if (busy) alpha = 0.38f
                        }, LinearLayout.LayoutParams(dp(16), dp(16)))
                    })
                    if (!networkBadge) addView(simDetail(getString(network), detailInk))
                    if (maximum != null) addView(simDetail(maximum, detailInk))
                    if (selected) addView(simDetail(getString(R.string.ez_tools_data_sim), accent))
                }
            })
        }
    }

    private fun simDetail(text: String, ink: Int) = label(text).apply {
        setTextAppearance(R.style.TextAppearance_ezcall_BodySmall)
        setTextColor(ink)
        setPaddingRelative(0, dp(3), 0, 0)
    }

    private fun LinearLayout.switchRow(icon: Int, title: Int, enabled: Boolean?, action: String) {
        if (enabled == null) return addRow(icon, getString(title), getString(R.string.ez_tools_unknown), null)
        val control = MaterialSwitch(context).apply {
            isChecked = enabled
            isEnabled = !busy
            minimumHeight = dp(48)
            contentDescription = getString(title)
            setOnClickListener {
                isChecked = enabled
                confirm(getString(title), action, JSONObject().put("enabled", !enabled))
            }
        }
        listItem(icon, getString(title), null, control = control)
    }

    private fun confirm(title: String, action: String, args: JSONObject) {
        ModalSheetBuilder(this).setTitle(title).setMessage(
            if (action == "airplane" && args.optBoolean("enabled")) R.string.ez_tools_confirm_airplane
            else R.string.ez_tools_confirm_radio)
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.ez_continue) { _, _ -> command(action, args.put("confirmed", true)) }
            .show()
    }

    private fun command(action: String, args: JSONObject) {
        if (!busy) ReceiverService.current?.usePhoneTool(action, args)
    }

    private fun choose(title: Int, choices: List<String>, choose: (Int) -> Unit) {
        ModalSheetBuilder(this).setTitle(title).setItems(choices.toTypedArray()) { _, index -> choose(index) }
            .setNegativeButton(R.string.ez_cancel, null).show()
    }

    private fun enterCode(title: Int, reply: Boolean = false, initial: String = "", send: (String) -> Unit) {
        val field = TextInputLayout(this, null, M.attr.textInputOutlinedStyle).apply {
            hint = getString(if (reply) R.string.ez_tools_reply else R.string.ez_tools_ussd)
        }
        val input = TextInputEditText(field.context).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            textDirection = View.TEXT_DIRECTION_LTR
            filters = arrayOf(InputFilter.LengthFilter(32))
            setSingleLine()
            isSaveEnabled = false
            setText(initial)
            setSelection(text?.length ?: 0)
        }
        field.addView(input)
        val dialog = ModalSheetBuilder(this).setTitle(title)
            .setMessage(if (reply) R.string.ez_tools_reply_help else R.string.ez_tools_send_help)
            .setView(field)
            .setNegativeButton(R.string.ez_cancel, null).setPositiveButton(R.string.ez_tools_send, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = normalizedCode(input.text.toString(), reply)
            if (text == null) {
                field.error = getString(R.string.ez_tools_invalid)
            } else {
                send(text)
                dialog.dismiss()
            }
        }
    }

    private fun heading(title: Int) = content.addView(TextView(this).apply {
        setText(title)
        setTextAppearance(R.style.TextAppearance_ezcall_TitleMedium)
        setTextColor(tone(androidx.appcompat.R.attr.colorPrimary))
        setPaddingRelative(dp(8), dp(24), dp(8), dp(8))
        isAccessibilityHeading = true
    })

    private fun overview(connection: Int) {
        val ink = tone(M.attr.colorOnPrimaryContainer)
        val compact = resources.configuration.screenWidthDp < 360 || resources.configuration.fontScale > 1.3f
        content.addView(panel(M.attr.colorPrimaryContainer, radius = 28).apply {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(124)
                setPaddingRelative(dp(20), dp(18), dp(16), dp(18))
                addView(column().apply {
                    addView(label(this@PhoneToolsActivity.title.toString()).apply {
                        setTextAppearance(R.style.TextAppearance_ezcall_HeadlineMedium)
                        setTextColor(ink)
                        isAccessibilityHeading = true
                    })
                    addView(label(getString(connection)).apply {
                        setTextColor(ink)
                        setPaddingRelative(0, dp(6), 0, 0)
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                val artSize = dp(if (compact) 52 else 88)
                addView(icon(R.drawable.tools_overview, ink), LinearLayout.LayoutParams(artSize, artSize).apply {
                    marginStart = dp(12)
                })
            })
        })
    }

    private fun feedback(result: String? = null) {
        val error = result != null && result != "ok"
        val ink = tone(if (error) M.attr.colorOnErrorContainer else M.attr.colorOnSurface)
        val message = getString(result?.let(::outcome) ?: R.string.ez_tools_working)
        content.addView(panel(if (error) M.attr.colorErrorContainer else M.attr.colorSurfaceContainer, top = 12).apply {
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
                val mark = if (result == null) CircularProgressIndicator(context).apply {
                    trackThickness = dp(2)
                    indicatorSize = dp(20)
                    indicatorInset = 0
                    isIndeterminate = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                } else icon(if (error) R.drawable.tools_info else R.drawable.receiver_check, ink)
                addView(mark, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(label(message).apply {
                    setTextColor(ink)
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            })
        })
    }

    private fun LinearLayout.note(icon: Int, message: Int) = listItem(icon, null, getString(message))

    private fun LinearLayout.addRow(icon: Int, title: String, detail: String?, click: (() -> Unit)?) =
        listItem(icon, title, detail, click = click)

    private fun LinearLayout.listItem(
        symbol: Int, title: String?, detail: String?, control: MaterialSwitch? = null,
        selectable: Boolean = false, click: (() -> Unit)? = null,
    ) {
        if (childCount > 0) addView(MaterialDivider(context).apply {
            dividerColor = tone(M.attr.colorOutlineVariant)
            dividerInsetStart = dp(64)
            dividerInsetEnd = dp(16)
        }, LinearLayout.LayoutParams(-1, -2))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            val action = if (control?.isEnabled == true) ({ control.performClick(); Unit }) else click?.takeUnless { busy }
            if (action != null) {
                val ripple = MaterialColors.layer(tone(M.attr.colorSurfaceContainerLow), tone(M.attr.colorOnSurface), 0.13f)
                background = RippleDrawable(ColorStateList.valueOf(ripple), null, ColorDrawable(Color.WHITE))
                setOnClickListener { action() }
                isFocusable = control == null
            }
            if (control == null && !selectable) isScreenReaderFocusable = true
            if (control != null) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(icon(symbol, tone(M.attr.colorOnSecondaryContainer)).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(tone(M.attr.colorSecondaryContainer))
                }
                setPadding(dp(9), dp(9), dp(9), dp(9))
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(column().apply {
                if (control != null) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                if (title != null) addView(label(title).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_TitleSmall)
                    setTextColor(tone(M.attr.colorOnSurface))
                    if (selectable) isAccessibilityHeading = true
                })
                if (!detail.isNullOrBlank()) addView(label(detail).apply {
                    if (title != null) setPaddingRelative(0, dp(2), 0, 0)
                    if (selectable) {
                        setTextIsSelectable(true)
                        textDirection = View.TEXT_DIRECTION_FIRST_STRONG
                    }
                })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            if (control != null) addView(control, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            else if (click != null) addView(icon(R.drawable.receiver_forward, tone(M.attr.colorOnSurfaceVariant)).apply {
                if (busy) alpha = 0.38f
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        })
    }

    private fun group(top: Int = 0, rows: LinearLayout.() -> Unit) {
        content.addView(panel(M.attr.colorSurfaceContainerLow, top = top).apply {
            addView(column().apply {
                rows()
            })
        })
    }

    private fun panel(color: Int, top: Int = 0, radius: Int = 20) = MaterialCardView(this).apply {
        this.radius = dp(radius).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        clipToOutline = true
        setCardBackgroundColor(tone(color))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    }

    private fun icon(symbol: Int, ink: Int) = ImageView(this).apply {
        setImageResource(symbol)
        imageTintList = ColorStateList.valueOf(ink)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
        setTextColor(tone(M.attr.colorOnSurfaceVariant))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun tone(attr: Int) = MaterialColors.getColor(if (::content.isInitialized) content else window.decorView, attr)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun JSONArray?.values() = if (this == null) emptyList() else (0 until minOf(length(), 8)).map { opt(it) }
    private fun JSONArray?.objects() = values().filterIsInstance<JSONObject>()

    private fun modeLabel(mode: String) = getString(when (mode) {
        "normal" -> R.string.ez_tools_normal
        "vibrate" -> R.string.ez_tools_vibrate
        "silent" -> R.string.ez_tools_silent
        else -> R.string.ez_tools_unknown
    })

    private fun networkLabel(type: Int) = when (type) {
        1, 2, 4, 7, 11, 16 -> R.string.ez_tools_2g
        3, 5, 6, 8, 9, 10, 12, 14, 15, 17 -> R.string.ez_tools_3g
        13, 19 -> R.string.ez_tools_4g
        20 -> R.string.ez_tools_5g
        18 -> R.string.ez_tools_iwlan
        else -> R.string.ez_tools_network_unknown
    }

    private fun outcome(value: String) = when (value) {
        "ok" -> R.string.ez_tools_done
        "unsupported" -> R.string.ez_tools_unsupported
        "invalid" -> R.string.ez_tools_invalid
        "busy" -> R.string.ez_tools_busy
        "wifi_off" -> R.string.ez_tools_wifi_off
        "wifi_missing" -> R.string.ez_tools_wifi_missing
        "wifi_password" -> R.string.ez_tools_wifi_password_error
        "wifi_join_failed" -> R.string.ez_tools_wifi_join_failed
        "expired", "different_screen" -> R.string.ez_tools_expired
        "carrier_failed" -> R.string.ez_tools_carrier_failed
        "carrier_unavailable" -> R.string.ez_tools_carrier_unavailable
        "menu_setup" -> R.string.ez_tools_menu_setup
        "alarm_muted" -> R.string.ez_tools_alarm_muted
        "alarm_dnd" -> R.string.ez_tools_alarm_dnd
        else -> R.string.ez_tools_unconfirmed
    }
    companion object {
        private const val LOCAL_HOTSPOT = 201
        const val KEYPAD_CODE = "carrier_code"
        const val KEYPAD_SIM = "carrier_sim"
        const val KEYPAD_SIM_EXPLICIT = "carrier_sim_explicit"
        private val code = Regex("[*#][0-9*#]{1,30}#")
        private val replyCode = Regex("[0-9*#]{1,32}")

        fun isCarrierCode(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.endsWith('#') && (trimmed.startsWith('*') || trimmed.startsWith('#'))
        }

        private fun normalizedCode(input: String, reply: Boolean): String? {
            val normalized = input.trim().map { char ->
                char.digitToIntOrNull()?.digitToChar() ?: char
            }.joinToString("")
            return normalized.takeIf((if (reply) replyCode else code)::matches)
        }
    }

}
