package app.ezcall.android

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.telecom.Call
import android.telecom.PhoneAccountHandle
import android.telecom.PhoneAccountSuggestion
import android.telecom.TelecomManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.BundleCompat
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.MaterialColors

@SuppressLint("MissingPermission")
internal class SenderDialerActivity : AppCompatActivity() {
    private lateinit var screen: LinearLayout
    private var number = ""
    private var field: EditText? = null
    private val listener = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateLockScreen(intent)
        number = savedInstanceState?.getString("number") ?: incomingNumber(intent)
        val padding = (20 * resources.displayMetrics.density).toInt()
        screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(screen) })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateLockScreen(intent)
        field = null
        number = incomingNumber(intent)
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
        RelayState.callAudioListeners.add(listener)
        render()
    }

    override fun onStop() {
        SenderInCallService.listeners.remove(listener)
        RelayState.callAudioListeners.remove(listener)
        super.onStop()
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

    private fun render() {
        number = field?.text?.toString() ?: number
        field = null
        screen.removeAllViews()
        val calls = SenderInCallService.calls().keys.filter { it.stateCompat != Call.STATE_DISCONNECTED }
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
            text(getString(R.string.s_native_calls), heading = true)
            dialer()
        }
        if (calls.isNotEmpty()) {
            RelayState.handsetAudioCallId?.let(::handsetAudioButton)
            calls.sortedBy { it.stateCompat != Call.STATE_RINGING }.forEach(::showCall)
            if (intent.action == SenderInCallService.SHOW_CALL &&
                intent.getBooleanExtra(SenderInCallService.SHOW_DIALPAD, false)) {
                intent.removeExtra(SenderInCallService.SHOW_DIALPAD)
                calls.firstOrNull { it.stateCompat == Call.STATE_ACTIVE }?.let(::openKeypad)
            }
            SenderInCallService.current?.let { service ->
                val muted = service.callAudioState?.isMuted == true
                button(if (muted) R.string.s_native_unmute else R.string.s_native_mute) {
                    service.setMuted(!muted)
                    window.decorView.postDelayed({ if (!isFinishing) render() }, 300)
                }
                val route = service.callAudioState
                if (route != null && route.supportedRouteMask and android.telecom.CallAudioState.ROUTE_SPEAKER != 0) {
                    button(if (route.route == android.telecom.CallAudioState.ROUTE_SPEAKER) R.string.s_native_phone
                           else R.string.s_native_speaker) {
                        val destination = if (route.route == android.telecom.CallAudioState.ROUTE_SPEAKER)
                            android.telecom.CallAudioState.ROUTE_WIRED_OR_EARPIECE else android.telecom.CallAudioState.ROUTE_SPEAKER
                        service.setAudioRoute(destination)
                        window.decorView.postDelayed({ if (!isFinishing) render() }, 300)
                    }
                }
            }
        }
    }

    private fun dialer() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = getString(R.string.s_native_number)
            textDirection = View.TEXT_DIRECTION_LTR
            setText(number)
            setSelection(text.length)
        }
        field = input
        screen.addView(input)
        button(R.string.s_native_place, primary = true) {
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
        if (hasPermission(permission.READ_CALL_LOG)) button(R.string.s_native_recent) {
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
            val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.s_native_recent)
                .setNegativeButton(android.R.string.cancel, null)
            if (recent.isEmpty()) dialog.setMessage(R.string.s_native_no_recent)
            else dialog.setItems(recent.toTypedArray()) { _, index -> input.setText(recent[index]) }
            dialog.show()
        }
    }

    @Suppress("DEPRECATION")
    private fun showCall(call: Call) {
        val address = call.details.handle?.schemeSpecificPart.orEmpty()
        val display = call.details.callerDisplayName?.takeIf(String::isNotBlank) ?: address.ifBlank {
            getString(R.string.s_native_unknown)
        }
        text(android.text.BidiFormatter.getInstance().unicodeWrap(display), heading = true)
        text(getString(when (call.stateCompat) {
            Call.STATE_RINGING -> if (SenderInCallService.calls().keys.any { it.stateCompat == Call.STATE_ACTIVE })
                R.string.s_native_waiting else R.string.s_native_incoming
            Call.STATE_HOLDING -> R.string.s_native_held
            else -> R.string.s_native_ongoing
        }))
        when (call.stateCompat) {
            Call.STATE_RINGING -> {
                button(R.string.s_native_answer, primary = true) { call.answerAudio() }
                button(R.string.s_native_decline) { call.reject(false, null) }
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
                if (accounts.isNotEmpty()) button(R.string.s_native_sim) {
                    val sim = SenderSim(this)
                    val names = accounts.mapIndexed { index, account ->
                        sim.routes.lines.firstOrNull { sim.callAccount(it.id) == account }?.label
                            ?: runCatching { telecom.getPhoneAccount(account)?.label }.getOrNull()
                            ?: getString(R.string.ez_sim_slot, index + 1)
                    }
                    MaterialAlertDialogBuilder(this).setTitle(R.string.s_native_sim)
                        .setItems(names.toTypedArray()) { _, index ->
                            if (call.stateCompat == Call.STATE_SELECT_PHONE_ACCOUNT) {
                                call.phoneAccountSelected(accounts[index], false)
                            }
                        }.show()
                }
                button(R.string.s_native_end) { call.disconnect() }
            }
            else -> {
                if (call.details.can(Call.Details.CAPABILITY_HOLD)) {
                    if (call.stateCompat == Call.STATE_HOLDING) {
                        val active = SenderInCallService.calls().keys.any { it.stateCompat == Call.STATE_ACTIVE }
                        button(if (active) R.string.s_native_swap else R.string.s_native_resume) { call.unhold() }
                    }
                    if (call.stateCompat == Call.STATE_ACTIVE) button(R.string.s_native_hold) { call.hold() }
                }
                if (call.stateCompat == Call.STATE_ACTIVE) button(R.string.s_native_keypad) { openKeypad(call) }
                button(R.string.s_native_end) { call.disconnect() }
            }
        }
    }

    private fun openKeypad(call: Call) = showCallKeypad(R.string.s_native_keypad) { digit ->
        if (call.stateCompat == Call.STATE_ACTIVE) SenderInCallService.current?.tone(call, digit)
    }

    private fun text(value: String, heading: Boolean = false) {
        screen.addView(TextView(this).apply {
            setTextAppearance(if (heading) R.style.TextAppearance_ezcall_TitleMedium else R.style.TextAppearance_ezcall_BodyMedium)
            text = value
            ViewCompat.setAccessibilityHeading(this, heading)
        })
    }

    private fun handsetAudioButton(id: String) {
        val size = (48 * resources.displayMetrics.density).toInt()
        val label = getString(R.string.s_use_handset_audio)
        screen.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_headset)
            imageTintList = ColorStateList.valueOf(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            val backgroundAttribute = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, backgroundAttribute, true)
            setBackgroundResource(backgroundAttribute.resourceId)
            contentDescription = label
            tooltipText = label
            setOnClickListener { RelayState.useHandsetAudio?.invoke(id) }
        }, LinearLayout.LayoutParams(size, size).apply { gravity = Gravity.END })
    }

    private fun button(label: Int, primary: Boolean = false, action: () -> Unit) {
        val style = if (primary) com.google.android.material.R.attr.materialButtonStyle
            else com.google.android.material.R.attr.materialButtonOutlinedStyle
        screen.addView(MaterialButton(this, null, style).apply {
            setText(label)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            if (label == R.string.s_native_end || label == R.string.s_native_decline) {
                val error = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError)
                setTextColor(error)
                strokeColor = ColorStateList.valueOf(error)
            }
            setOnClickListener { action() }
        })
    }

    companion object {
        const val SHOW_RELAY_CALL = "app.ezcall.android.SHOW_RELAY_CALL"
    }
}
