package app.ezcall.android

import android.Manifest.permission
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.BidiFormatter
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.R as MaterialR
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import java.util.concurrent.Executors

@Suppress("DEPRECATION")
internal class DesktopPairingActivity : AppCompatActivity() {
    private lateinit var content: LinearLayout
    private lateinit var pairedContainer: LinearLayout
    private lateinit var statusCard: MaterialCardView
    private lateinit var statusSpinner: CircularProgressIndicator
    private lateinit var statusText: MaterialTextView
    private lateinit var cancelButton: MaterialButton
    private lateinit var discoveryStatus: MaterialTextView
    private lateinit var discoveryList: LinearLayout
    private lateinit var manualToggle: MaterialButton
    private lateinit var manualContainer: LinearLayout
    private lateinit var manualLayout: TextInputLayout
    private lateinit var manualInput: TextInputEditText
    private lateinit var selectedTargetText: MaterialTextView
    private lateinit var codeLayout: TextInputLayout
    private lateinit var codeInput: TextInputEditText
    private lateinit var codeButton: MaterialButton
    private lateinit var qrLayout: TextInputLayout
    private lateinit var qrInput: TextInputEditText
    private lateinit var qrButton: MaterialButton
    private lateinit var scanButton: MaterialButton
    private lateinit var imageButton: MaterialButton

    private lateinit var coordinator: DesktopPairingCoordinator
    private val handler = Handler(Looper.getMainLooper())
    private val photoExecutor = Executors.newSingleThreadExecutor()
    private var localQrBusy = false
    private var localStatusError: String? = null
    private var lastCompletionSequence = 0L

    private val coordinatorListener = object : DesktopPairingCoordinator.Listener {
        override fun onCoordinatorChanged() {
            if (isDestroyed) return
            if (coordinator.completionSequence != lastCompletionSequence) {
                lastCompletionSequence = coordinator.completionSequence
                codeInput.setText("")
                qrInput.setText("")
                localStatusError = null
            }
            renderAll()
        }
    }

    private val pruneRunnable = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            coordinator.pruneDiscovered()
            renderDiscovery()
            handler.postDelayed(this, 1_000L)
        }
    }

    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        when (result.resultCode) {
            RESULT_OK -> {
                val secret = result.data?.getByteArrayExtra(DesktopPairingScannerActivity.EXTRA_SECRET)
                if (secret == null) setLocalError(getString(R.string.desktop_photo_decode_failed))
                else acceptQrSecret(secret)
            }
            DesktopPairingScannerActivity.CHOOSE_PHOTO -> chooseQrImage()
        }
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchScanner()
        } else {
            ModalSheetBuilder(this)
                .setMessage(R.string.desktop_camera_permission)
                .setPositiveButton(R.string.desktop_choose_qr_image) { _, _ -> chooseQrImage() }
                .setNeutralButton(R.string.ez_settings) { _, _ ->
                    runCatching {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private val qrImagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) decodeQrImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        coordinator = DesktopPairingRuntime.coordinator(applicationContext)
        lastCompletionSequence = coordinator.completionSequence
        coordinator.attach(coordinatorListener)
        buildLayout()
        if (coordinator.manualText.isNotEmpty() && manualInput.text.isNullOrEmpty()) {
            manualInput.setText(coordinator.manualText)
            manualInput.setSelection(manualInput.text?.length ?: 0)
        }
        renderAll()
    }

    private fun buildLayout() {
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(color(MaterialR.attr.colorSurface))
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            minimumHeight = dp(64)
            setContentInsetsRelative(dp(16), dp(12))
            setPaddingRelative(0, 0, dp(8), 0)
            contentInsetStartWithNavigation = dp(48)
            setTitle(R.string.desktop_pairing_title)
            setTitleTextAppearance(this@DesktopPairingActivity, R.style.TextAppearance_ezcall_TitleLarge)
            setNavigationIcon(R.drawable.ic_sender_back)
            setNavigationContentDescription(R.string.s_ui_back)
            setNavigationOnClickListener { finish() }
        }
        column.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        val scroll = ScrollView(this).apply { isFillViewport = true }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(16), dp(8), dp(16), dp(24))
        }
        scroll.addView(content)
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        screen.addView(column, LinearLayout.LayoutParams(-1, -1))
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, ime.bottom))
            val width = resources.displayMetrics.widthPixels - safe.left - safe.right
            val columnWidth = width.coerceAtMost(dp(600))
            val params = column.layoutParams
            if (params.width != columnWidth) {
                params.width = columnWidth
                column.layoutParams = params
            }
            WindowInsetsCompat.CONSUMED
        }
        setContentView(screen)
        ViewCompat.setAccessibilityPaneTitle(content, getString(R.string.desktop_pairing_title))
        buildContent()
    }

    private fun buildContent() {
        content.addView(body(getString(R.string.desktop_pairing_intro)), space())

        pairedContainer = stack()
        content.addView(pairedContainer, space(top = 12))

        statusCard = MaterialCardView(this, null, MaterialR.attr.materialCardViewFilledStyle).apply {
            radius = dp(16).toFloat()
            visibility = View.GONE
            addView(stack().apply {
                setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
                addView(row().apply {
                    minimumHeight = dp(56)
                    statusSpinner = CircularProgressIndicator(this@DesktopPairingActivity).apply {
                        indicatorSize = dp(24)
                        trackThickness = dp(3)
                        isIndeterminate = true
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(statusSpinner, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(12) })
                    statusText = body("").apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }
                    addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))
                })
                cancelButton = textButton(getString(R.string.desktop_cancel)) {
                    localStatusError = null
                    coordinator.cancelActivePairing()
                }
                addView(cancelButton, space(top = 4))
            })
        }
        content.addView(statusCard, space(top = 12))

        content.addView(sectionTitle(getString(R.string.desktop_link_section), R.style.TextAppearance_ezcall_TitleLarge),
            space(top = 20))
        content.addView(sectionTitle(getString(R.string.desktop_discovery_title), R.style.TextAppearance_ezcall_TitleMedium),
            space(top = 12))
        discoveryStatus = body("")
        content.addView(discoveryStatus, space(top = 4))
        discoveryList = stack()
        content.addView(discoveryList, space(top = 4))

        manualToggle = textButton(getString(R.string.desktop_manual_toggle_show)) {
            coordinator.toggleManualExpanded()
            renderManualVisibility()
        }
        content.addView(manualToggle, space(top = 8))
        manualContainer = stack()
        manualLayout = TextInputLayout(this).apply {
            hint = getString(R.string.desktop_manual_hint)
            helperText = getString(R.string.desktop_manual_helper)
            setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE)
        }
        manualInput = TextInputEditText(manualLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 1
            filters = arrayOf(InputFilter.LengthFilter(24))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            doAfterTextChanged { updateManualSelection() }
        }
        manualLayout.addView(manualInput)
        manualContainer.addView(manualLayout, space())
        content.addView(manualContainer, space(top = 4))

        selectedTargetText = body("")
        content.addView(selectedTargetText, space(top = 12))

        val codeCard = surfaceCard(stack().apply {
            setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
            addView(sectionTitle(getString(R.string.desktop_code_title), R.style.TextAppearance_ezcall_TitleMedium))
            addView(body(getString(R.string.desktop_code_body)), space(top = 4))
            codeLayout = TextInputLayout(this@DesktopPairingActivity).apply {
                hint = getString(R.string.desktop_code_hint)
                setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE)
                setErrorEnabled(true)
            }
            codeInput = TextInputEditText(codeLayout.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                maxLines = 1
                filters = arrayOf(InputFilter.LengthFilter(6))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        startCodePairing()
                        true
                    } else false
                }
                doAfterTextChanged { codeLayout.error = null }
            }
            codeLayout.addView(codeInput)
            addView(codeLayout, space(top = 12))
            codeButton = actionButton(getString(R.string.desktop_pair_code), ::startCodePairing)
            addView(codeButton, space(top = 12))
        })
        content.addView(codeCard, space(top = 16))

        val qrCard = surfaceCard(stack().apply {
            setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
            addView(sectionTitle(getString(R.string.desktop_qr_title), R.style.TextAppearance_ezcall_TitleMedium))
            addView(body(getString(R.string.desktop_qr_body)), space(top = 4))
            scanButton = tonalButton(getString(R.string.desktop_scan_qr), ::startCameraScan)
            addView(scanButton, space(top = 12))
            imageButton = outlineButton(getString(R.string.desktop_choose_qr_image), ::chooseQrImage)
            addView(imageButton, space(top = 8))
            qrLayout = TextInputLayout(this@DesktopPairingActivity).apply {
                hint = getString(R.string.desktop_qr_hint)
                helperText = getString(R.string.desktop_qr_helper)
                setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE)
                setErrorEnabled(true)
            }
            qrInput = TextInputEditText(qrLayout.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                maxLines = 2
                filters = arrayOf(InputFilter.LengthFilter(128))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                doAfterTextChanged { qrLayout.error = null }
            }
            qrLayout.addView(qrInput)
            addView(qrLayout, space(top = 12))
            qrButton = tonalButton(getString(R.string.desktop_pair_qr), ::pairWithPastedQr)
            addView(qrButton, space(top = 12))
        })
        content.addView(qrCard, space(top = 16))
    }

    private fun color(attribute: Int) = MaterialColors.getColor(this, attribute, javaClass.simpleName)

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun stack() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    private fun space(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun body(value: String) = MaterialTextView(this).apply {
        text = value
        setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
        setTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
    }

    private fun sectionTitle(value: String, appearance: Int) = MaterialTextView(this).apply {
        text = value
        setTextAppearance(appearance)
        setTextColor(color(MaterialR.attr.colorOnSurface))
        ViewCompat.setAccessibilityHeading(this, true)
    }

    private fun surfaceCard(content: View) = MaterialCardView(this, null, MaterialR.attr.materialCardViewFilledStyle).apply {
        radius = dp(20).toFloat()
        addView(content)
    }

    private fun button(view: MaterialButton, label: String, action: () -> Unit) = view.apply {
        text = label
        minHeight = dp(48)
        minimumHeight = dp(48)
        insetTop = 0
        insetBottom = 0
        isAllCaps = false
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setOnClickListener { action() }
    }

    private fun actionButton(label: String, action: () -> Unit) = button(MaterialButton(this), label, action)

    private fun tonalButton(label: String, action: () -> Unit) =
        button(MaterialButton(this, null, MaterialR.attr.materialButtonTonalStyle), label, action)

    private fun outlineButton(label: String, action: () -> Unit) =
        button(MaterialButton(this, null, MaterialR.attr.materialButtonOutlinedStyle), label, action)

    private fun textButton(label: String, action: () -> Unit) = button(
        MaterialButton(androidx.appcompat.view.ContextThemeWrapper(this, R.style.ThemeOverlay_ezcall_TextButton)),
        label, action
    )

    private fun iconTile(icon: Int): View = android.widget.ImageView(this).apply {
        setImageResource(icon)
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(color(MaterialR.attr.colorSecondaryContainer))
            cornerRadius = dp(22).toFloat()
        }
        setPadding(dp(10), dp(10), dp(10), dp(10))
        imageTintList = android.content.res.ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun friendly(name: String): CharSequence =
        BidiFormatter.getInstance(resources.configuration.locales[0]).unicodeWrap(name)

    private fun controlsEnabled() = !coordinator.pairingBusy && !coordinator.testBusy &&
        !coordinator.forgetBusy && !localQrBusy

    private fun peerName(): String = DesktopLan.sanitizePeerName(android.os.Build.MODEL, "Android Sender")

    private fun renderAll() {
        renderPairedCard()
        renderDiscovery()
        renderManualVisibility()
        renderSelectedTarget()
        renderStatus()
        renderControls()
    }

    private fun renderManualVisibility() {
        val expanded = coordinator.manualExpanded
        manualContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        manualToggle.text = getString(
            if (expanded) R.string.desktop_manual_toggle_hide else R.string.desktop_manual_toggle_show
        )
        manualToggle.isEnabled = controlsEnabled()
    }

    private fun renderControls() {
        val enabled = controlsEnabled()
        codeButton.isEnabled = enabled
        qrButton.isEnabled = enabled
        scanButton.isEnabled = enabled
        imageButton.isEnabled = enabled
        codeInput.isEnabled = enabled
        qrInput.isEnabled = enabled
        manualInput.isEnabled = enabled
        manualToggle.isEnabled = enabled
        for (index in 0 until discoveryList.childCount) {
            discoveryList.getChildAt(index).isEnabled = enabled
        }
    }

    private fun renderStatus() {
        val error = coordinator.lastError
        val notice = coordinator.notice
        val busy = coordinator.pairingBusy || localQrBusy
        val message = when {
            localStatusError != null -> localStatusError
            localQrBusy -> getString(R.string.desktop_reading_qr)
            coordinator.pairingBusy -> stageText(coordinator.stage ?: DesktopPairingStage.CONNECTING)
            error != null -> errorMessage(error)
            notice == DesktopPairingNotice.FORGOTTEN -> getString(R.string.desktop_forgotten)
            notice == DesktopPairingNotice.FORGET_FAILED -> getString(R.string.desktop_forget_failed)
            notice == DesktopPairingNotice.FORGET_KEY_CLEANUP_FAILED ->
                getString(R.string.desktop_key_cleanup_failed)
            notice == DesktopPairingNotice.CANCELLED -> getString(R.string.desktop_cancelled)
            else -> null
        }
        val isError = localStatusError != null || error != null ||
            notice == DesktopPairingNotice.FORGET_FAILED ||
            notice == DesktopPairingNotice.FORGET_KEY_CLEANUP_FAILED
        statusCard.visibility = if (message == null && !busy) View.GONE else View.VISIBLE
        statusSpinner.visibility = if (busy) View.VISIBLE else View.GONE
        cancelButton.visibility = if (coordinator.pairingBusy) View.VISIBLE else View.GONE
        cancelButton.isEnabled = coordinator.pairingBusy
        statusText.text = message.orEmpty()
        statusText.setTextColor(
            if (isError) color(androidx.appcompat.R.attr.colorError)
            else color(MaterialR.attr.colorOnSurfaceVariant)
        )
    }

    private fun renderSelectedTarget() {
        val target = coordinator.currentTarget()
        val beacon = coordinator.selectedBeacon
        val manual = coordinator.hasManualText()
        selectedTargetText.text = when {
            target != null && manual -> getString(
                R.string.desktop_selected_target,
                friendly(target.first.key).toString()
            )
            target != null && beacon != null -> getString(
                R.string.desktop_selected_target,
                friendly(beacon.name).toString() + " · " + friendly(beacon.endpoint.key).toString()
            )
            manual -> getString(
                R.string.desktop_selected_target,
                friendly(coordinator.manualText.trim()).toString()
            )
            else -> getString(R.string.desktop_selected_none)
        }
    }

    private fun renderDiscovery() {
        val items = coordinator.discoveredSnapshot()
        discoveryList.removeAllViews()
        val unavailable = coordinator.discoveryUnavailable
        discoveryStatus.visibility = if (items.isEmpty() || unavailable) View.VISIBLE else View.GONE
        discoveryStatus.text = getString(
            if (unavailable) R.string.desktop_discovery_unavailable else R.string.desktop_discovery_empty
        )
        val enabled = controlsEnabled()
        val manual = coordinator.hasManualText()
        for (item in items) {
            val beacon = item.beacon
            val selected = !manual && coordinator.selectedBeacon?.endpoint == beacon.endpoint
            val card = MaterialCardView(this).apply {
                radius = dp(16).toFloat()
                strokeWidth = dp(if (selected) 2 else 1)
                strokeColor = color(if (selected) androidx.appcompat.R.attr.colorPrimary else MaterialR.attr.colorOutlineVariant)
                setCardBackgroundColor(color(
                    if (selected) MaterialR.attr.colorSurfaceContainerHigh else MaterialR.attr.colorSurfaceContainerLow
                ))
                isCheckable = true
                isChecked = selected
                isClickable = true
                isFocusable = true
                isEnabled = enabled
                contentDescription = buildString {
                    append(friendly(beacon.name))
                    append(", ")
                    append(friendly(beacon.endpoint.key))
                    if (selected) {
                        append(", ")
                        append(getString(R.string.desktop_selected_indicator))
                    }
                }
                setOnClickListener {
                    if (!controlsEnabled()) return@setOnClickListener
                    localStatusError = null
                    coordinator.selectBeacon(beacon)
                    if (manualInput.text?.isNotEmpty() == true) manualInput.setText("")
                    manualLayout.error = null
                    renderAll()
                }
                addView(row().apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    minimumHeight = dp(64)
                    addView(iconTile(R.drawable.ic_devices), LinearLayout.LayoutParams(dp(44), dp(44)))
                    addView(stack().apply {
                        addView(MaterialTextView(context).apply {
                            text = friendly(beacon.name)
                            setTextAppearance(R.style.TextAppearance_ezcall_TitleMedium)
                            setTextColor(color(MaterialR.attr.colorOnSurface))
                        })
                        addView(MaterialTextView(context).apply {
                            text = friendly(beacon.endpoint.key)
                            setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
                            setTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
                        })
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
                    addView(MaterialRadioButton(context).apply {
                        isChecked = selected
                        isClickable = false
                        isFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(-2, -2))
                })
            }
            discoveryList.addView(card, space(top = 8))
        }
    }

    private fun renderPairedCard() {
        pairedContainer.removeAllViews()
        val active = coordinator.activeConnection()?.takeIf { it.isOpen() }
        val record = coordinator.pairedRecord
        val name = active?.desktopName ?: record?.name
        val endpoint = active?.endpoint ?: record?.endpoint
        if (name == null || endpoint == null) {
            pairedContainer.visibility = View.GONE
            return
        }
        pairedContainer.visibility = View.VISIBLE
        val card = surfaceCard(stack().apply {
            setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
            addView(row().apply {
                addView(iconTile(R.drawable.ic_link), LinearLayout.LayoutParams(dp(44), dp(44)))
                addView(stack().apply {
                    addView(sectionTitle(getString(R.string.desktop_paired_heading),
                        R.style.TextAppearance_ezcall_TitleLarge))
                    addView(body(getString(R.string.desktop_paired_endpoint, friendly(endpoint.key))), space(top = 2))
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            })
            addView(sectionTitle(friendly(name).toString(), R.style.TextAppearance_ezcall_TitleMedium), space(top = 12))
            val note = when {
                active != null && record == null -> getString(R.string.desktop_paired_session_only)
                active != null -> getString(R.string.desktop_paired_saved)
                else -> getString(R.string.desktop_paired_offline)
            }
            addView(body(note), space(top = 4))
            if (active == null && record != null) {
                addView(body(getString(R.string.desktop_paired_no_reconnect)), space(top = 4))
            }
            testResultText(coordinator.testResult)?.let {
                addView(body(it).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, space(top = 8))
            }
            if (coordinator.testBusy) {
                addView(body(getString(R.string.desktop_testing_link)).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, space(top = 8))
            }
            addView(row().apply {
                gravity = Gravity.START
                val test = tonalButton(getString(R.string.desktop_test_link), ::testDesktopLink).apply {
                    isEnabled = active != null && !coordinator.pairingBusy && !coordinator.testBusy &&
                        !coordinator.forgetBusy && !localQrBusy
                }
                addView(test, LinearLayout.LayoutParams(-2, -2))
                val forget = textButton(getString(R.string.desktop_forget), ::confirmForgetDesktop).apply {
                    isEnabled = !coordinator.pairingBusy && !coordinator.testBusy &&
                        !coordinator.forgetBusy && !localQrBusy
                }
                addView(forget, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            }, space(top = 12))
        })
        pairedContainer.addView(card)
    }

    private fun testResultText(result: DesktopPairingTestResult): String? = when (result) {
        DesktopPairingTestResult.NONE -> null
        DesktopPairingTestResult.OK -> getString(R.string.desktop_test_ok)
        DesktopPairingTestResult.FAILED -> getString(R.string.desktop_test_failed)
        DesktopPairingTestResult.OFFLINE -> getString(R.string.desktop_paired_offline)
    }

    private fun setLocalError(message: String) {
        localStatusError = message
        renderAll()
    }

    private fun stageText(stage: DesktopPairingStage): String = getString(
        when (stage) {
            DesktopPairingStage.CONNECTING -> R.string.desktop_status_connecting
            DesktopPairingStage.REQUESTING_NONCE -> R.string.desktop_status_nonce
            DesktopPairingStage.VERIFYING_CODE -> R.string.desktop_status_code
            DesktopPairingStage.SECURING_LINK -> R.string.desktop_status_secure
            DesktopPairingStage.EXCHANGING_READY -> R.string.desktop_status_ready
        }
    )

    private fun selectedEndpointOrError(): Pair<DesktopEndpoint, String>? {
        val target = coordinator.currentTarget()
        if (target != null) return target
        if (coordinator.hasManualText()) {
            manualLayout.error = getString(R.string.desktop_manual_invalid)
            setLocalError(getString(R.string.desktop_manual_invalid))
        } else {
            setLocalError(getString(R.string.desktop_error_no_endpoint))
        }
        return null
    }

    private fun startCodePairing() {
        if (!controlsEnabled()) return
        val code = DesktopLan.parseCode(codeInput.text?.toString().orEmpty())
        if (code == null) {
            codeLayout.error = getString(R.string.desktop_code_invalid)
            return
        }
        val codeText = DesktopLan.encodeCode(code)
        code.fill(0)
        val target = selectedEndpointOrError() ?: return
        val endpoint = target.first
        val desktopName = target.second
        val knownNonce = coordinator.currentKnownNonce()
        val peer = peerName()
        localStatusError = null
        val started = coordinator.startCodePairing(endpoint, codeText, knownNonce, desktopName, peer)
        knownNonce?.fill(0)
        if (!started) return
        renderAll()
    }

    private fun pairWithPastedQr() {
        if (!controlsEnabled()) return
        val text = qrInput.text?.toString()?.trim().orEmpty()
        val secret = DesktopLan.parseQr(text)
        if (secret == null) {
            qrLayout.error = getString(R.string.desktop_qr_invalid)
            return
        }
        acceptQrSecret(secret, clearInput = true)
    }

    private fun acceptQrSecret(secret: ByteArray, clearInput: Boolean = false) {
        if (!controlsEnabled()) {
            secret.fill(0)
            return
        }
        val target = selectedEndpointOrError()
        if (target == null) {
            secret.fill(0)
            return
        }
        if (clearInput) qrInput.setText("")
        val endpoint = target.first
        val desktopName = target.second
        val peer = peerName()
        localStatusError = null
        val started = coordinator.startQrPairing(endpoint, secret, desktopName, peer)
        if (!started) return
        renderAll()
    }

    private fun errorMessage(error: DesktopPairingException): String {
        val remaining = coordinator.limiter.remaining(coordinator.lastErrorEndpointKey)
        return when (error.error) {
            DesktopPairingError.CANCELLED -> getString(R.string.desktop_cancelled)
            DesktopPairingError.INVALID_ENDPOINT -> getString(R.string.desktop_error_invalid_endpoint)
            DesktopPairingError.INVALID_QR -> getString(R.string.desktop_qr_invalid)
            DesktopPairingError.INVALID_CODE -> getString(R.string.desktop_code_invalid)
            DesktopPairingError.WRONG_SECRET -> getString(R.string.desktop_error_wrong_secret)
            DesktopPairingError.WRONG_CODE -> when {
                remaining <= 0 -> getString(R.string.desktop_error_locked)
                remaining == 1 -> getString(R.string.desktop_error_wrong_code_one)
                else -> getString(R.string.desktop_error_wrong_code_other, remaining)
            }
            DesktopPairingError.LOCKED -> getString(R.string.desktop_error_locked)
            DesktopPairingError.TOO_MANY_ATTEMPTS -> getString(R.string.desktop_error_too_many)
            DesktopPairingError.EXPIRED -> getString(R.string.desktop_error_expired)
            DesktopPairingError.NOT_WAITING -> getString(R.string.desktop_error_not_waiting)
            DesktopPairingError.BUSY -> getString(R.string.desktop_error_busy)
            DesktopPairingError.REJECTED -> getString(R.string.desktop_error_rejected)
            DesktopPairingError.MALFORMED -> getString(R.string.desktop_error_malformed)
            DesktopPairingError.UNSUPPORTED -> getString(R.string.desktop_error_unsupported)
            DesktopPairingError.PROOF_MISMATCH -> getString(R.string.desktop_error_proof)
            DesktopPairingError.TIMEOUT -> getString(R.string.desktop_error_timeout)
            DesktopPairingError.CONNECT_FAILED, DesktopPairingError.IO_ERROR -> getString(R.string.desktop_error_connect)
            DesktopPairingError.INVALID_NONCE, DesktopPairingError.INVALID_PEER,
            DesktopPairingError.PING_FAILED -> getString(R.string.desktop_error_generic)
        }
    }

    private fun testDesktopLink() {
        localStatusError = null
        coordinator.testDesktopLink()
        renderAll()
    }

    private fun confirmForgetDesktop() {
        if (!controlsEnabled()) return
        ModalSheetBuilder(this)
            .setTitle(R.string.desktop_forget_title)
            .setMessage(R.string.desktop_forget_detail)
            .setNegativeButton(R.string.desktop_keep) { _, _ -> }
            .setDestructiveButton(R.string.desktop_forget_confirm) { _, _ -> forgetDesktop() }
            .show()
    }

    private fun forgetDesktop() {
        localStatusError = null
        coordinator.forgetDesktop()
        renderAll()
    }

    private fun startCameraScan() {
        if (!controlsEnabled()) return
        if (checkSelfPermission(permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchScanner()
        else cameraPermission.launch(permission.CAMERA)
    }

    private fun launchScanner() {
        runCatching { scanner.launch(Intent(this, DesktopPairingScannerActivity::class.java)) }
            .onFailure { setLocalError(getString(R.string.desktop_camera_unavailable)) }
    }

    private fun chooseQrImage() {
        if (!controlsEnabled()) return
        val opened = runCatching { qrImagePicker.launch("image/*") }.isSuccess
        if (!opened) setLocalError(getString(R.string.desktop_photo_picker_unavailable))
    }

    private fun decodeQrImage(uri: Uri) {
        if (!controlsEnabled()) return
        localQrBusy = true
        localStatusError = null
        renderAll()
        photoExecutor.execute {
            val secret = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                val options = BitmapFactory.Options().apply {
                    inSampleSize = Integer.highestOneBit(maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1_200))
                }
                val image = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                } ?: return@runCatching null
                try {
                    val pixels = IntArray(image.width * image.height)
                    image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                    decodeDesktopQrPixels(pixels, image.width, image.height)
                } finally {
                    image.recycle()
                }
            }.getOrNull()
            handler.post {
                if (isDestroyed) {
                    secret?.fill(0)
                    return@post
                }
                localQrBusy = false
                if (secret == null) {
                    setLocalError(getString(R.string.desktop_photo_decode_failed))
                } else {
                    localStatusError = null
                    renderAll()
                    acceptQrSecret(secret)
                }
            }
        }
    }

    private fun updateManualSelection() {
        val text = manualInput.text?.toString().orEmpty()
        manualLayout.error = null
        if (localStatusError != null) localStatusError = null
        coordinator.updateManualText(text)
        renderDiscovery()
        renderSelectedTarget()
    }

    private fun startDiscovery() {
        coordinator.startDiscovery()
        handler.removeCallbacks(pruneRunnable)
        handler.postDelayed(pruneRunnable, 1_000L)
        renderDiscovery()
    }

    private fun stopDiscovery() {
        handler.removeCallbacks(pruneRunnable)
        coordinator.onActivityStopping()
    }

    override fun onStart() {
        super.onStart()
        startDiscovery()
        renderAll()
    }

    override fun onStop() {
        stopDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        stopDiscovery()
        handler.removeCallbacks(pruneRunnable)
        handler.removeCallbacksAndMessages(null)
        coordinator.detach(coordinatorListener)
        if (isFinishing) coordinator.onActivityFinishing()
        photoExecutor.shutdownNow()
        super.onDestroy()
    }
}
