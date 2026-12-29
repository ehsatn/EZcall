package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.CallLog
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.PhoneAccountHandle
import android.telecom.PhoneAccountSuggestion
import android.telecom.TelecomManager
import android.text.InputType
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.Chronometer
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.os.BundleCompat
import androidx.core.text.buildSpannedString
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

@SuppressLint("MissingPermission")
internal class SenderDialerActivity : AppCompatActivity() {
    private lateinit var screen: LinearLayout
    private var number = ""
    private var field: EditText? = null
    private val listener = { render() }
    // The structure last drawn. Callbacks that leave it unchanged update views in place, so TalkBack keeps its focus.
    private var shownLayout: String? = null
    private var focusedTag: Any? = null
    private var muteToggle: MaterialButton? = null
    private var speakerToggle: MaterialButton? = null
    private val proximityLock by lazy {
        getSystemService(PowerManager::class.java)
            ?.takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "$packageName:in-call-proximity")
            ?.apply { setReferenceCounted(false) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateLockScreen(intent)
        number = savedInstanceState?.getString("number") ?: incomingNumber(intent)
        val padding = dp(16)
        screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(padding, padding, padding, padding)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onRequestSendAccessibilityEvent(host: android.view.ViewGroup, child: View,
                                                             event: AccessibilityEvent): Boolean {
                    if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) focusedTag = child.tag
                    return super.onRequestSendAccessibilityEvent(host, child, event)
                }
            }
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            isFillViewport = true
            addView(screen)
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateLockScreen(intent)
        field = null
        number = incomingNumber(intent)
        shownLayout = null
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("number", field?.text?.toString() ?: number)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (!SenderInCallService.roleHeld(this) && intent.action != SHOW_RELAY_CALL) { finish(); return }
        SenderInCallService.listeners.add(listener)
        SenderInCallService.audioListeners.add(listener)
        RelayState.callAudioListeners.add(listener)
        render()
    }

    override fun onStop() {
        SenderInCallService.listeners.remove(listener)
        SenderInCallService.audioListeners.remove(listener)
        RelayState.callAudioListeners.remove(listener)
        holdProximity(false)
        super.onStop()
    }

    // Turns the screen off at the ear during a call on the earpiece, like the system phone app.
    private fun holdProximity(hold: Boolean) {
        val lock = proximityLock ?: return
        // Re-armed on each call update; the timeout only guards against a lock left behind.
        if (hold && !lock.isHeld) lock.acquire(PROXIMITY_TIMEOUT_MS)
        else if (!hold && lock.isHeld) lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }

    private fun updateLockScreen(intent: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return
        val inCallIntent = intent.action == SenderInCallService.SHOW_CALL &&
            intent.component?.className == SenderDialerActivity::class.java.name
        setShowWhenLocked(inCallIntent)
        setTurnScreenOn(inCallIntent)
    }

    private fun incomingNumber(intent: Intent) = intent.data?.takeIf { it.scheme == "tel" }
        ?.schemeSpecificPart?.let(RelayService::dialable).orEmpty()

    @Suppress("DEPRECATION")
    private fun render() {
        val live = SenderInCallService.calls().filterKeys { it.stateCompat != Call.STATE_DISCONNECTED }
        val calls = live.keys
        val service = SenderInCallService.current
        val route = service?.callAudioState
        val earpiece = route == null || route.route == CallAudioState.ROUTE_EARPIECE
        holdProximity(earpiece && calls.isNotEmpty() && calls.none {
            it.stateCompat == Call.STATE_RINGING || it.stateCompat == Call.STATE_SELECT_PHONE_ACCOUNT
        })
        val anyActive = calls.any { it.stateCompat == Call.STATE_ACTIVE }
        val layout = if (calls.isEmpty()) "idle:${intent.action}:${RelayState.handsetAudioCallId}" else buildString {
            append("calls:").append(RelayState.handsetAudioCallId).append(':').append(service != null)
            append(':').append(route?.let { it.supportedRouteMask and CallAudioState.ROUTE_SPEAKER != 0 })
            append(':').append(anyActive)
            append(":${RelayState.recordingCallId}:${RelayState.recordingAvailableCallId}:${RelayState.recordingMessage}")
            live.entries.sortedBy { it.key.stateCompat != Call.STATE_RINGING }.forEach { (call, id) ->
                append('|').append(id).append(':').append(call.stateCompat)
                append(':').append(call.details.can(Call.Details.CAPABILITY_HOLD))
                append(':').append(SenderInCallService.callerName(this@SenderDialerActivity, call))
                append(':').append(call.details.connectTimeMillis)
            }
        }
        if (layout == shownLayout) {
            updateToggles()
            return
        }
        shownLayout = layout
        number = field?.text?.toString() ?: number
        field = null
        muteToggle = null
        speakerToggle = null
        val restoreFocus = focusedTag
        screen.removeAllViews()
        if (calls.isEmpty()) {
            if (intent.action == SenderInCallService.SHOW_CALL) {
                finish()
                return
            }
            if (intent.action == SHOW_RELAY_CALL) {
                val id = RelayState.handsetAudioCallId
                if (id == null) {
                    finish()
                } else {
                    text(getString(R.string.s_native_ongoing), heading = true)
                    handsetAudioButton(id)
                }
                return
            }
            dialer()
        }
        if (calls.isNotEmpty()) {
            RelayState.handsetAudioCallId?.let(::handsetAudioButton)
            live.entries.sortedBy { it.key.stateCompat != Call.STATE_RINGING }.forEach { (call, id) -> showCall(call, id) }
            if (intent.action == SenderInCallService.SHOW_CALL &&
                intent.getBooleanExtra(SenderInCallService.SHOW_DIALPAD, false)) {
                intent.removeExtra(SenderInCallService.SHOW_DIALPAD)
                calls.firstOrNull { it.stateCompat == Call.STATE_ACTIVE }?.let(::openKeypad)
            }
            if (service != null) {
                muteToggle = toggle(R.string.s_native_mute, "mute") {
                    service.setMuted(service.callAudioState?.isMuted != true)
                    window.decorView.postDelayed({ if (!isFinishing) render() }, 300)
                }
                if (route != null && route.supportedRouteMask and CallAudioState.ROUTE_SPEAKER != 0) {
                    speakerToggle = toggle(R.string.s_native_speaker, "speaker") {
                        val speaker = service.callAudioState?.route == CallAudioState.ROUTE_SPEAKER
                        service.setAudioRoute(if (speaker) CallAudioState.ROUTE_WIRED_OR_EARPIECE else CallAudioState.ROUTE_SPEAKER)
                        window.decorView.postDelayed({ if (!isFinishing) render() }, 300)
                    }
                }
                updateToggles()
            }
        }
        // A changed call rebuilds the controls; give TalkBack focus back to the control it was on, not a new one.
        restoreFocus?.let { tag ->
            screen.findViewWithTag<View>(tag)?.let { view -> view.post { restoreAccessibilityFocus(view) } }
        }
    }

    @SuppressLint("AccessibilityFocus")
    private fun restoreAccessibilityFocus(view: View) {
        view.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    @Suppress("DEPRECATION")
    private fun updateToggles() {
        val state = SenderInCallService.current?.callAudioState
        muteToggle?.let { setToggle(it, state?.isMuted == true) }
        speakerToggle?.let { setToggle(it, state?.route == CallAudioState.ROUTE_SPEAKER) }
    }

    private fun setToggle(button: MaterialButton, checked: Boolean) {
        button.isChecked = checked
        ViewCompat.setStateDescription(button, getString(if (checked) R.string.s_toggle_on else R.string.s_toggle_off))
    }

    private fun dialer() {
        screen.addView(MaterialTextView(this).apply {
            text = getString(R.string.s_native_calls)
            gravity = Gravity.CENTER
            setTextAppearance(R.style.TextAppearance_ezcall_HeadlineMedium)
            ViewCompat.setAccessibilityHeading(this, true)
        }, dialerRow(16))
        screen.addView(View(this), LinearLayout.LayoutParams(1, dp(12), 1f))
        val input = AppCompatEditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            setSingleLine()
            showSoftInputOnFocus = false
            hint = getString(R.string.s_native_number)
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            setTextAppearance(R.style.TextAppearance_ezcall_HeadlineMedium)
            setHintTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant))
            background = null
            minHeight = dp(64)
            setPadding(0, 0, 0, 0)
            setText(number)
            setSelection(length())
        }
        field = input
        fun edit(key: String) {
            val start = minOf(input.selectionStart, input.selectionEnd).takeIf { it >= 0 } ?: input.length()
            val end = maxOf(input.selectionStart, input.selectionEnd).takeIf { it >= 0 } ?: input.length()
            val from = if (key.isEmpty() && start == end) (start - 1).coerceAtLeast(0) else start
            input.text?.replace(from, end, key)
        }
        val erase = MaterialButton(this, null, MaterialR.attr.materialIconButtonStyle).apply {
            setIconResource(R.drawable.ic_sender_backspace)
            contentDescription = getString(R.string.s_native_delete_digit)
            tooltipText = contentDescription
            setOnClickListener { edit("") }
            setOnLongClickListener { input.text?.clear(); true }
        }
        screen.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            val surface = MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerLow)
            background = GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(surface)
            }
            addView(View(this@SenderDialerActivity), LinearLayout.LayoutParams(dp(48), 1))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(erase, LinearLayout.LayoutParams(dp(48), dp(48)))
        }, dialerRow(16))

        val suggestions = DialSuggestions(input, R.string.dial_more_count, R.string.dial_more_accessibility)
        screen.addView(suggestions, dialerRow())
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            kotlin.concurrent.thread(name = "dial-directory") {
                val items = runCatching { SenderContacts(applicationContext).dialEntries() }.getOrDefault(emptyList())
                runOnUiThread { if (field === input && !isDestroyed) suggestions.load(items) }
            }
        }
        val legends = app.ezcall.android.DialEntry.labels(resources.configuration.locales[0].language == "fa")
        "123456789*0#".chunked(3).forEachIndexed { index, keys ->
            val row = LinearLayout(this).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                isBaselineAligned = false
            }
            keys.forEachIndexed { column, digit ->
                val legend = legends[index * 3 + column]
                val key = MaterialButton(this, null, MaterialR.attr.materialButtonTonalStyle).apply {
                    isAllCaps = false
                    setTextAppearance(R.style.TextAppearance_ezcall_HeadlineMedium)
                    includeFontPadding = false
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    insetTop = 0
                    insetBottom = 0
                    minimumHeight = dp(64)
                    cornerRadius = dp(26)
                    backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerHigh))
                    setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurface))
                    text = buildSpannedString {
                        append(digit)
                        append('\n')
                        append(legend.ifEmpty { "\u00A0" }, RelativeSizeSpan(.42f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    textDirection = View.TEXT_DIRECTION_LTR
                    contentDescription = digit.toString()
                    setOnClickListener { edit(digit.toString()) }
                    if (digit == '0') {
                        contentDescription = getString(R.string.s_native_dial_zero)
                        setOnLongClickListener { edit("+"); true }
                    }
                }
                row.addView(key, LinearLayout.LayoutParams(0, -1, 1f).apply {
                    if (column < 2) marginEnd = dp(8)
                })
            }
            screen.addView(row, dialerRow(8))
        }

        val call = MaterialButton(this).apply {
            setText(R.string.s_native_place)
            setIconResource(R.drawable.ic_call)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            minimumHeight = dp(60)
            setOnClickListener { placeCall(input) }
        }
        screen.addView(call, dialerRow(4).apply { topMargin = dp(8) })
        fun updateButtons() {
            val hasNumber = !input.text.isNullOrBlank()
            call.isEnabled = hasNumber
            erase.isEnabled = input.length() > 0
        }
        input.doAfterTextChanged { updateButtons() }
        updateButtons()
        if (hasPermission(permission.READ_CALL_LOG)) {
            val context = ContextThemeWrapper(this, R.style.ThemeOverlay_ezcall_TextButton)
            screen.addView(MaterialButton(context).apply {
                setText(R.string.s_native_recent)
                minimumHeight = dp(48)
                setOnClickListener { showRecentNumbers(input) }
            }, dialerRow())
        }
        screen.addView(View(this), LinearLayout.LayoutParams(1, dp(8), .45f))
    }

    private fun placeCall(input: EditText) {
        val value = RelayService.dialable(input.text.toString())
        if (value == null) {
            input.error = getString(R.string.s_native_invalid)
        } else {
            val placed = runCatching { getSystemService(TelecomManager::class.java).placeCall(
                Uri.fromParts("tel", value, null), Bundle()) }.isSuccess
            if (!placed) input.error = getString(R.string.s_native_failed)
            else setIntent(Intent(this, SenderDialerActivity::class.java))
        }
    }

    private fun showRecentNumbers(input: EditText) {
        val recent = runCatching {
            contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER), null, null,
                CallLog.Calls.DEFAULT_SORT_ORDER)?.use { cursor ->
                buildList {
                    while (size < 20 && cursor.moveToNext()) {
                        cursor.getString(0)?.let(RelayService::dialable)?.let(::add)
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList()).distinct()
        val dialog = ModalSheetBuilder(this).setTitle(R.string.s_native_recent)
            .setNegativeButton(android.R.string.cancel, null)
        if (recent.isEmpty()) dialog.setMessage(R.string.s_native_no_recent)
        else dialog.setItems(recent.toTypedArray()) { _, index ->
            input.setText(recent[index])
            input.setSelection(input.length())
        }
        dialog.show()
    }

    private fun dialerRow(bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = dp(bottom)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun showCall(call: Call, id: String) {
        val display = SenderInCallService.callerName(this, call)
        text(android.text.BidiFormatter.getInstance().unicodeWrap(display), heading = true)
        text(getString(when (call.stateCompat) {
            Call.STATE_RINGING -> if (SenderInCallService.calls().keys.any { it.stateCompat == Call.STATE_ACTIVE })
                R.string.s_native_waiting else R.string.s_native_incoming
            Call.STATE_HOLDING -> R.string.s_native_held
            else -> R.string.s_native_ongoing
        }))
        val connectedAt = call.details.connectTimeMillis
        if (connectedAt > 0 && (call.stateCompat == Call.STATE_ACTIVE || call.stateCompat == Call.STATE_HOLDING)) {
            screen.addView(Chronometer(this).apply {
                base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - connectedAt).coerceAtLeast(0)
                setTextAppearance(R.style.TextAppearance_ezcall_TitleMedium)
                textDirection = View.TEXT_DIRECTION_LTR
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                start()
            })
        }
        RelayState.recordingMessage?.takeIf { it.isNotBlank() }?.let { message ->
            text(message)
        }
        when (call.stateCompat) {
            Call.STATE_RINGING -> {
                button(R.string.s_native_answer, primary = true, tag = "answer:$id") { call.answerAudio() }
                button(R.string.s_native_decline, tag = "decline:$id") { call.reject(false, null) }
            }
            Call.STATE_SELECT_PHONE_ACCOUNT -> {
                val telecom = getSystemService(TelecomManager::class.java)
                val accounts = call.details.extras?.let { extras ->
                    val suggested = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        BundleCompat.getParcelableArrayList(extras, Call.EXTRA_SUGGESTED_PHONE_ACCOUNTS,
                            PhoneAccountSuggestion::class.java)?.map { it.phoneAccountHandle }
                    } else null
                    suggested ?: BundleCompat.getParcelableArrayList(extras, Call.AVAILABLE_PHONE_ACCOUNTS,
                        PhoneAccountHandle::class.java)
                } ?: runCatching { telecom.callCapablePhoneAccounts }.getOrDefault(emptyList())
                if (accounts.isNotEmpty()) button(R.string.s_native_sim, tag = "sim:$id") {
                    val sim = SenderSim(this)
                    val names = accounts.mapIndexed { index, account ->
                        sim.routes.lines.firstOrNull { sim.callAccount(it.id) == account }?.label
                            ?: runCatching { telecom.getPhoneAccount(account)?.label }.getOrNull()
                            ?: getString(R.string.ez_sim_slot, index + 1)
                    }
                    ModalSheetBuilder(this).setTitle(R.string.s_native_sim)
                        .setItems(names.toTypedArray()) { _, index ->
                            if (call.stateCompat == Call.STATE_SELECT_PHONE_ACCOUNT) {
                                call.phoneAccountSelected(accounts[index], false)
                            }
                        }.show()
                }
                button(R.string.s_native_end, tag = "end:$id") { call.disconnect() }
            }
            else -> {
                if (call.details.can(Call.Details.CAPABILITY_HOLD)) {
                    val holding = call.stateCompat == Call.STATE_HOLDING
                    val active = SenderInCallService.calls().keys.any { it.stateCompat == Call.STATE_ACTIVE }
                    if (holding && active) button(R.string.s_native_swap, tag = "swap:$id") { call.unhold() }
                    else if (holding || call.stateCompat == Call.STATE_ACTIVE) {
                        setToggle(toggle(R.string.s_native_hold, "hold:$id") {
                            if (call.stateCompat == Call.STATE_HOLDING) call.unhold() else call.hold()
                        }, holding)
                    }
                }
                if (call.stateCompat == Call.STATE_ACTIVE) button(R.string.s_native_keypad, tag = "keypad:$id") { openKeypad(call) }
                if (call.stateCompat == Call.STATE_ACTIVE &&
                    (RelayState.recordingCallId == id || RelayState.recordingAvailableCallId == id)) {
                    val address = call.details.handle?.takeIf { it.scheme == "tel" }?.schemeSpecificPart.orEmpty()
                    val name = SenderInCallService.callerName(this, call)
                    val active = RelayState.recordingCallId == id
                    val record = toggle(if (active) R.string.s_recording_finish else R.string.s_native_record, "record:$id") {
                        changeRecording(this@SenderDialerActivity, id, active, address, name)
                    }
                    setToggle(record, RelayState.recordingCallId == id)
                }
                button(R.string.s_native_end, tag = "end:$id") { call.disconnect() }
            }
        }
    }

    private fun openKeypad(call: Call) = showCallKeypad(R.string.s_native_keypad) { digit ->
        if (call.stateCompat == Call.STATE_ACTIVE) SenderInCallService.current?.tone(call, digit)
    }

    private fun text(value: String, heading: Boolean = false) {
        screen.addView(MaterialTextView(this).apply {
            setTextAppearance(if (heading) R.style.TextAppearance_ezcall_HeadlineSmall else R.style.TextAppearance_ezcall_BodyMedium)
            if (!heading) setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant))
            text = value
            ViewCompat.setAccessibilityHeading(this, heading)
        })
    }

    private fun handsetAudioButton(id: String) {
        val label = getString(R.string.s_use_handset_audio)
        screen.addView(MaterialButton(this, null, MaterialR.attr.materialIconButtonFilledTonalStyle).apply {
            tag = "handset:$id"
            setIconResource(R.drawable.ic_headset)
            contentDescription = label
            tooltipText = label
            setOnClickListener { RelayState.useHandsetAudio?.invoke(id) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { gravity = Gravity.END })
    }

    // An on/off call control. Its label stays the same and its checked state says whether it is on.
    private fun toggle(label: Int, tag: String, action: () -> Unit): MaterialButton =
        button(label, tag = tag, action = action).apply {
            isCheckable = true
            val on = MaterialColors.getColor(this, MaterialR.attr.colorSecondaryContainer)
            val onInk = MaterialColors.getColor(this, MaterialR.attr.colorOnSecondaryContainer)
            val offInk = MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant)
            val checked = intArrayOf(android.R.attr.state_checked)
            backgroundTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(on, android.graphics.Color.TRANSPARENT))
            setTextColor(ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(onInk, offInk)))
        }

    private fun button(label: Int, primary: Boolean = false, tag: String? = null, action: () -> Unit): MaterialButton {
        val style = if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle
        return MaterialButton(this, null, style).apply {
            this.tag = tag
            setText(label)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            if (label == R.string.s_native_end || label == R.string.s_native_decline) {
                val error = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError)
                setTextColor(error)
                strokeColor = ColorStateList.valueOf(error)
            }
            setOnClickListener { action() }
        }.also(screen::addView)
    }

    companion object {
        const val SHOW_RELAY_CALL = "app.ezcall.android.SHOW_RELAY_CALL"
        private const val PROXIMITY_TIMEOUT_MS = 4 * 60 * 60 * 1_000L
    }
}

internal fun changeRecording(activity: android.app.Activity, id: String, active: Boolean, address: String = "", name: String? = null) {
    if (active) {
        RelayService.setCallRecording(id, false)
        return
    }
    ModalSheetBuilder(activity).setTitle(R.string.s_native_record)
        .setMessage(R.string.s_recording_consent)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.s_native_record) { _, _ ->
            RelayService.setCallRecording(id, true, address, name)
        }.show()
}
