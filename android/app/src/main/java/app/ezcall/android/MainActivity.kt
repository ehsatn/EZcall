package app.ezcall.android

import org.json.JSONObject

import android.Manifest.permission
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.Toolbar
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isNotEmpty
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import com.google.android.material.R as MaterialR
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import rikka.shizuku.Shizuku
import kotlin.math.abs

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {
    private lateinit var appUpdates: UpdatePrompt
    private lateinit var support: Support
    private lateinit var screen: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var toolbarHome: View
    private lateinit var toolbarHomeTitle: MaterialTextView
    private lateinit var guideHeader: FrameLayout
    private lateinit var guideHelp: MaterialButton
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var guideAction: LinearLayout
    private lateinit var navigation: BottomNavigationView
    private val reconnectSpin = ObjectAnimator.ofFloat(null, View.ROTATION, 0f, 360f).apply {
        duration = 1_200
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
    }
    private lateinit var back: OnBackPressedCallback
    private var page = Page.CONNECTION
    private var detail: Detail? = null
    private var guideFromSettings = false
    private var audioSetupParent: Detail? = null
    private val offersRoot by lazy(CallAudio.Setup::offersRoot)
    private var offeredRoot = false
    private var startingRoot = false
    private var rootGranted = false
    private var reportParent: Detail? = null
    private val audioSetupFromGuide get() = audioSetupParent == Detail.GUIDE
    private var connectionPanel: LinearLayout? = null
    private var sharingPanel: LinearLayout? = null
    private var guideTestPanel: LinearLayout? = null
    private var guideAudioStatus: MaterialTextView? = null
    private var audioPanel: LinearLayout? = null
    private var testPanel: LinearLayout? = null
    private var reportPanel: LinearLayout? = null
    private var settingsNotifications: SettingsRow? = null
    private var permissionStatus: MaterialTextView? = null
    private var settingsBattery: SettingsRow? = null
    private var shownAudio: AudioDisplay? = null
    private var shownTest: TestCallReport? = null
    private var shownGuideTest: GuideTestDisplay? = null
    private var shownReport: TestCallReport? = null
    private var audioTestPanel: AudioTestPanel? = null
    private var showTestRun = false
    private var connectionIssue: Int? = null
    private var relayStarting = false
    private var relayBeforeStart: RelayState? = null
    private val startTimeout = Runnable {
        if (relayStarting) {
            relayStarting = false
            relayBeforeStart = null
            connectionIssue = R.string.s_relay_start_again
            renderLink(RelayState.current)
            renderGuideAudio()
        }
    }
    private var audioBusy = false
    private var smsDeletionGrantInFlight = false
    private var connectionReporting = false
    private var connectionTestReceiver: String? = null
    private var pendingForgetReceiver: String? = null
    internal var uploadConnectionReport = ConnectionReport::upload
    private var cancelUsbSetup: (() -> Unit)? = null
    private val shizukuPermission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == SHIZUKU_AUDIO && !isDestroyed) {
            if (result == PackageManager.PERMISSION_GRANTED) setupShizukuAudio()
            else shizukuNotice(R.string.s_audio_shizuku_denied)
        }
    }
    private var setupAudioReady: CallAudio.Status? = null
    private var setupAudioError: Int? = null
    private val selectedSharing = linkedSetOf<Feature>()
    private val setupChanges = linkedMapOf<SetupPermission, Boolean>()
    private var setupSettingInFlight: SetupPermission? = null
    private var setupNotApplied = false
    private var sharingRequestFromGuide: Boolean? = null
    private var sharingDenied = false
    private var lastState: RelayState? = null
    private val callAudioNavigation = { renderLink(RelayState.current) }
    private var addingReceiver = false
    private var qrImage: Bitmap? = null
    private var qrValue: String? = null
    private enum class SetupPermission(val title: Int, val description: Int) {
        NOTIFICATIONS(R.string.s_relay_notifications, R.string.s_notifications_in_status),
        SCREEN_OFF(R.string.s_battery_action, R.string.s_battery_help)
    }

    internal enum class Step(val title: Int, val detail: Int, val help: Int) {
        LINK(R.string.ez_pair_phones, R.string.s_ui_connection_intro, R.string.s_ui_guide_help_pairing),
        SHARING(R.string.s_sharing, R.string.s_guide_choose_access, R.string.s_ui_guide_help_sharing),
        AUDIO(R.string.s_call_audio, R.string.s_audio_two_way_required, R.string.s_ui_guide_help_audio),
        CALL_TEST(R.string.s_real_audio_title, R.string.s_calibration_intro, R.string.s_calibration_intro);

        val needsPstnAudio get() = this == AUDIO || this == CALL_TEST

        companion object {
            fun first(paired: Boolean) = if (paired) SHARING else LINK

            fun resume(current: Step?, paired: Boolean) = when (current) {
                null, LINK, SHARING -> first(paired)
                else -> current
            }

            fun restore(saved: String?, legacy: String?, paired: Boolean): Step? {
                if (saved == "done") return null
                entries.firstOrNull { it.name == saved }?.let { return resume(it, paired) }
                return when (legacy) {
                    "WIRELESS", "AUDIO" -> AUDIO
                    "SHARING", "LINK" -> first(paired)
                    else -> if (paired) AUDIO else null
                }
            }
        }
    }
    private var step: Step? = null


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appUpdates = UpdatePrompt(this, UpdateRole.SENDER)
        savedInstanceState?.getBundle("pendingUpdate")?.let { appUpdates.restorePending(it) }
        Shizuku.addRequestPermissionResultListener(shizukuPermission)
        support = Support(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        savedInstanceState?.getStringArrayList("selectedSharing")?.mapTo(selectedSharing, Feature::valueOf)
        savedInstanceState?.getBundle("setupChanges")?.let { changes ->
            SetupPermission.entries.filter { changes.containsKey(it.name) }.forEach {
                setupChanges[it] = changes.getBoolean(it.name)
            }
        }
        setupSettingInFlight = savedInstanceState?.getString("setupSettingInFlight")?.let(SetupPermission::valueOf)
        setupNotApplied = savedInstanceState?.getBoolean("setupNotApplied") == true
        sharingRequestFromGuide = savedInstanceState?.takeIf { it.containsKey("sharingRequestFromGuide") }
            ?.getBoolean("sharingRequestFromGuide")
        sharingDenied = savedInstanceState?.getBoolean("sharingDenied") == true
        setupAudioReady = savedInstanceState?.getString("setupAudioReady")?.let(CallAudio.Status::valueOf)
        setupAudioError = savedInstanceState?.getInt("setupAudioError")?.takeIf { it != 0 }
        connectionIssue = savedInstanceState?.getInt("connectionIssue")?.takeIf { it != 0 }
        addingReceiver = savedInstanceState?.getBoolean("addingReceiver") == true
        audioTestPanel = savedInstanceState?.getString("audioTestPanel")
            ?.let { name -> AudioTestPanel.entries.firstOrNull { it.name == name } }
        showTestRun = savedInstanceState?.getBoolean("showTestRun") == true
        connectionTestReceiver = savedInstanceState?.getString("connectionTestReceiver")
        page = Page.entries.getOrElse(savedInstanceState?.getInt("page") ?: 0) { Page.CONNECTION }
        detail = savedInstanceState?.getString("detail")?.let { saved -> Detail.entries.firstOrNull { it.name == saved } }
            ?: Detail.SETTINGS.takeIf { savedInstanceState?.getBoolean("settingsOpen") == true }
        guideFromSettings = savedInstanceState?.getBoolean("guideFromSettings") == true
        with(getPreferences(MODE_PRIVATE)) {
            val saved = getString("senderGuideStep", null)
            val legacy = getString("setupStep", null)
            val paired = PairedReceivers.exists(this@MainActivity)
            step = Step.restore(saved, legacy, paired)
            if (savedInstanceState == null) {
                detail = when {
                    step != null && saved == null -> Detail.GUIDE
                    saved == null && legacy == null && !paired -> Detail.WELCOME
                    else -> null
                }
            }
        }
        audioSetupParent = savedInstanceState?.getString("audioSetupParent")?.let(Detail::valueOf)
        reportParent = savedInstanceState?.getString("reportParent")?.let(Detail::valueOf)
        if (detail == Detail.GUIDE && step == null) detail = null

        screen = stack()
        val column = stack()
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val main = detail == null
            view.setPadding(safe.left, safe.top, safe.right, if (main) 0 else safe.bottom)
            navigation.setPadding(0, 0, 0, if (main) safe.bottom else 0)
            val width = resources.displayMetrics.widthPixels - safe.left - safe.right
            val columnWidth = width.coerceAtMost(dp(600))
            val params = column.layoutParams
            if (params.width != columnWidth) {
                params.width = columnWidth
                column.layoutParams = params
            }
            WindowInsetsCompat.CONSUMED
        }
        toolbar = MaterialToolbar(this).apply {
            minimumHeight = dp(64)
            setContentInsetsRelative(dp(16), dp(12))
            setPaddingRelative(0, 0, dp(8), 0)
            contentInsetStartWithNavigation = dp(48)
            setTitleTextAppearance(this@MainActivity, R.style.TextAppearance_ezcall_TitleLarge)
            setNavigationOnClickListener { navigateBack() }
        }
        toolbarHome = row().apply {
            addView(toolbarSenderMark(), LinearLayout.LayoutParams(dp(48), dp(44)))
            toolbarHomeTitle = sectionTitle(getString(R.string.s_connection),
                R.style.TextAppearance_ezcall_TitleLarge).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(toolbarHomeTitle, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            })
            addView(headerButton(R.drawable.ic_settings, getString(R.string.ez_settings), filled = true) {
                showDetail(Detail.SETTINGS)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        toolbar.addView(toolbarHome, Toolbar.LayoutParams(-1, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        guideHeader = FrameLayout(this).apply {
            minimumHeight = dp(64)
            addView(text(getString(R.string.s_guide), R.style.TextAppearance_ezcall_TitleMedium).apply {
                gravity = Gravity.CENTER
                ViewCompat.setAccessibilityHeading(this, true)
                setPaddingRelative(dp(62), dp(12), dp(62), dp(12))
            }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            addView(headerButton(R.drawable.ic_sender_back, "", action = ::navigateBack),
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
                    .apply { marginStart = dp(10) })
            guideHelp = headerButton(R.drawable.ic_sender_help, "") { step?.let(::showGuideHelp) }
            addView(guideHelp, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { marginEnd = dp(22) })
        }
        content = stack()
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, space())
        }
        guideAction = stack().apply {
            setPaddingRelative(dp(24), dp(4), dp(24), dp(16))
        }
        navigation = BottomNavigationView(this).apply {
            for (destination in Page.entries) {
                menu.add(0, destination.menuId, 0, destination.title).setIcon(destination.icon)
                    .setContentDescription(getString(destination.title))
            }
            labelVisibilityMode = com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_LABELED
            setLabelMaxLines(2)
            setLabelFontScalingEnabled(true)
            setItemTextAppearanceInactive(R.style.TextAppearance_ezcall_LabelMedium)
            setItemTextAppearanceActive(R.style.TextAppearance_ezcall_LabelMedium)
            setItemTextAppearanceActiveBoldEnabled(false)
            isItemHorizontalTranslationEnabled = false
            selectedItemId = page.menuId
            setOnItemSelectedListener {
                page = Page.entries.first { destination -> destination.menuId == it.itemId }
                renderPage()
                true
            }
            setOnItemReselectedListener { scroll.smoothScrollTo(0, 0) }
        }
        column.addView(toolbar, space())
        column.addView(guideHeader, space())
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(guideAction, space())
        column.addView(navigation, space())
        screen.addView(column, space().apply { height = -1; gravity = Gravity.CENTER_HORIZONTAL })
        back = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = navigateBack()
        }
        onBackPressedDispatcher.addCallback(this, back)
        setContentView(screen)
        renderPage()
        savedInstanceState?.getInt("scrollY")?.takeIf { it > 0 }?.let { position ->
            val restoredStep = step
            scroll.doOnNextLayout { if (step == restoredStep) scroll.scrollTo(0, position) }
        }
    }

    private fun navigateBack() {
        when {
            pendingForgetReceiver != null -> showForgetReceiverConfirmation(null)
            detail == null && page == Page.CONNECTION && RelayState.current.qr != null -> cancelPairing()
            detail == Detail.WELCOME -> skipSetup()
            detail == Detail.AUDIO_SETUP || detail == Detail.NETWORK_SETUP -> {
                val parent = audioSetupParent
                audioSetupParent = null
                showDetail(parent)
            }
            detail == Detail.REPORT -> showDetail(reportParent)
            showTestRun && (detail == Detail.SETTINGS_AUDIO || detail == null && page == Page.AUDIO) -> closeTestRun()
            detail in setOf(Detail.SETTINGS_AUDIO, Detail.NOTIFICATIONS, Detail.BATTERY) -> showDetail(Detail.SETTINGS)
            detail == Detail.GUIDE && step == Step.AUDIO -> moveTo(Step.SHARING)
            detail == Detail.GUIDE && step == Step.CALL_TEST -> moveTo(Step.AUDIO)
            detail == Detail.GUIDE -> closeGuide()
            detail != null -> showDetail(null)
            else -> navigation.selectedItemId = Page.CONNECTION.menuId
        }
    }

    private fun showDetail(next: Detail?) {
        detail = next
        renderPage()
    }

    private fun openAudioSetup() {
        audioSetupParent = detail
        showDetail(Detail.AUDIO_SETUP)
        if (supportsPstnCallAudio() && offersRoot && !offeredRoot && !CallAudio.Setup.enabled(this)) {
            offeredRoot = true
            setupAudio(method = CallAudio.Setup.Method.ROOT)
        }
    }

    private fun openReport() {
        reportParent = detail
        showDetail(Detail.REPORT)
    }

    private fun renderWelcome() {
        val audioSupported = supportsPstnCallAudio()
        content.setPaddingRelative(dp(24), dp(28), dp(24), 0)
        content.addView(welcomeBrandLockup(), space())
        content.addView(sectionTitle(getString(R.string.s_ui_welcome_title), R.style.TextAppearance_ezcall_SenderWelcome)
            .apply { setTextColor(Color.WHITE) }, space(top = 24))
        content.addView(text(getString(R.string.s_ui_welcome_detail), R.style.TextAppearance_ezcall_BodyLarge,
            getColor(R.color.sender_welcome_description)).apply { translationZ = 1f }, space(top = 12))
        if (!audioSupported) {
            content.addView(relayStatusCard(R.drawable.ic_headset, getString(R.string.s_call_audio),
                getString(R.string.s_audio_requires_android_13)), space(top = 16))
        }
        content.addView(artwork(R.drawable.sender_welcome_art).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, space().apply {
            height = dp(420)
            if (audioSupported) topMargin = -dp(50)
            marginStart = -dp(24)
            marginEnd = -dp(24)
        })
        guideAction.visibility = View.VISIBLE
        guideAction.addView(actionButton(getString(R.string.s_ui_start_guide), ::openGuide).apply {
            minHeight = dp(56)
            minimumHeight = dp(56)
            cornerRadius = dp(28)
            backgroundTintList = ColorStateList.valueOf(Color.WHITE)
            setTextColor(getColor(R.color.sender_welcome_button_ink))
        }, space())
        guideAction.addView(textButton(getString(R.string.s_ui_skip_setup), ::skipSetup).apply {
            setTextColor(Color.WHITE)
        }, space(top = 8))
    }

    private fun screenHeading(title: Int, description: Int? = null) {
        toolbar.setTitle(title)
        description?.let { content.addView(body(getString(it)), space()) }
    }

    private fun renderAudioPage() {
        if (detail != null) screenHeading(R.string.s_call_audio)
        audioPanel = stack().also { content.addView(it, space()) }
    }

    private fun renderPage() {
        pendingForgetReceiver = null
        connectionPanel = null
        sharingPanel = null
        guideTestPanel = null
        guideAudioStatus = null
        audioPanel = null
        testPanel = null
        reportPanel = null
        settingsNotifications = null
        settingsBattery = null
        shownAudio = null
        shownTest = null
        shownGuideTest = null
        permissionStatus = null
        shownReport = null
        content.removeAllViews()
        guideAction.removeAllViews()
        guideAction.visibility = View.GONE
        navigation.visibility = if (detail == null) View.VISIBLE else View.GONE
        ViewCompat.requestApplyInsets(screen)
        val welcome = detail == Detail.WELCOME
        val guide = detail == Detail.GUIDE
        screen.setBackgroundColor(if (welcome) getColor(R.color.sender_welcome_background) else color(MaterialR.attr.colorSurface))
        WindowCompat.getInsetsController(window, screen).apply {
            val lightBars = !welcome && resources.getBoolean(R.bool.ezcall_light_system_bars)
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
        toolbar.visibility = if (welcome || guide) View.GONE else View.VISIBLE
        toolbarHome.visibility = if (detail == null) View.VISIBLE else View.GONE
        val pageTitle = if (page == Page.AUDIO) R.string.s_call_audio else page.title
        toolbarHomeTitle.setText(pageTitle)
        toolbar.title = detail?.let { getString(it.title) }
        guideHeader.visibility = if (guide) View.VISIBLE else View.GONE
        content.clipToPadding = !welcome
        toolbar.navigationIcon = detail?.let { tinted(R.drawable.ic_sender_back) }
        val backLabel = when {
            guide && step?.needsPstnAudio == true -> R.string.s_guide_back
            guide -> R.string.s_close_guide
            else -> R.string.s_ui_back
        }
        guideHeader.getChildAt(1).contentDescription = getString(backLabel)
        toolbar.setNavigationContentDescription(backLabel)
        val gutter = dp(if (welcome || guide) 24 else 16)
        content.setPaddingRelative(gutter, dp(if (guide) 0 else 12), gutter, dp(24))

        ViewCompat.setAccessibilityPaneTitle(content, getString(detail?.title ?: pageTitle))
        back.isEnabled = detail != null || page != Page.CONNECTION

        when (detail) {
            Detail.WELCOME -> renderWelcome()
            Detail.GUIDE -> renderGuide()
            Detail.SETTINGS -> renderSettings()
            Detail.SETTINGS_AUDIO -> renderAudioPage()
            Detail.NOTIFICATIONS -> renderPermissionPage(R.drawable.ic_notifications, R.string.s_relay_notifications,
                R.string.s_notifications_in_status, ::openRelayNotifications)
            Detail.BATTERY -> renderBatteryPage()
            Detail.REPORT -> {
                screenHeading(R.string.s_test_report)
                reportPanel = stack().also { content.addView(it, space(top = 12)) }
            }
            Detail.NETWORK_SETUP -> {
                screenHeading(R.string.s_sender_network_setup)
                audioPanel = stack().also { content.addView(it, space(top = 12)) }
            }
            Detail.AUDIO_SETUP -> {
                if (supportsPstnCallAudio()) screenHeading(R.string.s_ui_audio_setup_methods, R.string.s_audio_choose_method)
                else screenHeading(R.string.s_ui_ready_methods)
                audioPanel = stack().also { content.addView(it, space(top = 12)) }
            }
            null -> when (page) {
                Page.CONNECTION -> {
                    connectionPanel = stack().also { content.addView(it, space()) }
                }
                Page.SHARING -> {
                    content.addView(body(getString(R.string.s_sharing_intro)), space())
                    sharingPanel = stack().also { content.addView(it, space(top = 12)) }
                }
                Page.AUDIO -> renderAudioPage()
            }
        }
        scroll.scrollTo(0, 0)
        renderSharing()
        renderLink(RelayState.current)
        renderAudio()
        renderTest()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList("selectedSharing", ArrayList(selectedSharing.map { it.name }))
        outState.putBundle("setupChanges", Bundle().apply {
            setupChanges.forEach { (setting, enabled) -> putBoolean(setting.name, enabled) }
        })
        setupSettingInFlight?.let { outState.putString("setupSettingInFlight", it.name) }
        outState.putBoolean("setupNotApplied", setupNotApplied)
        sharingRequestFromGuide?.let { outState.putBoolean("sharingRequestFromGuide", it) }
        outState.putBoolean("sharingDenied", sharingDenied)
        setupAudioReady?.let { outState.putString("setupAudioReady", it.name) }
        setupAudioError?.let { outState.putInt("setupAudioError", it) }
        connectionIssue?.let { outState.putInt("connectionIssue", it) }
        outState.putBoolean("addingReceiver", addingReceiver)
        outState.putInt("scrollY", scroll.scrollY)
        appUpdates.savePending()?.let { outState.putBundle("pendingUpdate", it) }
        outState.putString("audioTestPanel", audioTestPanel?.name)
        outState.putBoolean("showTestRun", showTestRun)
        outState.putString("connectionTestReceiver", connectionTestReceiver)
        outState.putInt("page", page.ordinal)
        detail?.let { outState.putString("detail", it.name) }
        outState.putBoolean("guideFromSettings", guideFromSettings)
        audioSetupParent?.let { outState.putString("audioSetupParent", it.name) }
        reportParent?.let { outState.putString("reportParent", it.name) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        runCatching { SenderSmsOutbox(this).arm() }
        RelayState.listener = ::render
        RelayState.callAudioListeners.add(callAudioNavigation)
        val state = RelayState.current
        render(state)
        if (!addingReceiver && !state.running && state.detail == null && PairedReceivers.exists(this) &&
            RelayService.hasBluetoothPermissions(this)) startRelay(restore = true)
    }

    private val requestPhoneRole = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        RelayState.refreshSharing?.invoke()
        renderSharing()
    }

    override fun onResume() {
        super.onResume()
        shownAudio = null
        RelayState.refreshSharing?.invoke()
        renderSharing()
        lastState = null
        render(RelayState.current)
    }

    override fun onStop() {
        stopReconnectSpin()
        if (RelayState.listener == ::render) RelayState.listener = null
        RelayState.callAudioListeners.remove(callAudioNavigation)
        super.onStop()
    }

    override fun onPause() {
        support.dismissReminder()
        super.onPause()
    }

    override fun onDestroy() {
        cancelUsbSetup?.invoke()
        Shizuku.removeRequestPermissionResultListener(shizukuPermission)
        toolbar.removeCallbacks(startTimeout)
        super.onDestroy()
    }

    private fun render(state: RelayState) {
        if (relayStarting && state != relayBeforeStart) {
            relayStarting = false
            relayBeforeStart = null
            toolbar.removeCallbacks(startTimeout)
        }
        val changed = lastState != state
        lastState = state
        if (state.connected) {
            connectionIssue = null
        }
        if (state.connected && detail == Detail.GUIDE && step == Step.LINK) {
            moveTo(Step.SHARING)
            return
        }
        if (liveAudio() != null) setupAudioError = null
        renderSettingsStatus()
        renderAudio()
        renderTest()
        if (changed) renderLink(state)
    }


    private fun updateConnectionTab(reconnecting: Boolean) {
        val connectionTab = navigation.menu.findItem(Page.CONNECTION.menuId)
        val tabTitle = getString(if (reconnecting) R.string.s_connection_reconnecting else R.string.s_connection)
        if (connectionTab.title != tabTitle) {
            stopReconnectSpin()
            connectionTab.setIcon(if (reconnecting) R.drawable.ic_sender_update else Page.CONNECTION.icon)
            connectionTab.title = tabTitle
            connectionTab.contentDescription = tabTitle
        }
        if (reconnecting && navigation.isShown && ValueAnimator.areAnimatorsEnabled()) {
            val icon = navigation.findViewById<View>(Page.CONNECTION.menuId)
                ?.findViewById<ImageView>(MaterialR.id.navigation_bar_item_icon_view)
            if (icon != null && reconnectSpin.target !== icon) {
                stopReconnectSpin()
                reconnectSpin.target = icon
                reconnectSpin.start()
            }
        } else {
            stopReconnectSpin()
        }
    }

    private fun stopReconnectSpin() {
        val icon = reconnectSpin.target as? View ?: return
        reconnectSpin.cancel()
        icon.rotation = 0f
        reconnectSpin.target = null
    }

    private fun renderLink(state: RelayState) {
        updateConnectionTab(state.reconnectingReceiver)
        val panel = connectionPanel ?: return
        val inGuide = detail == Detail.GUIDE
        val paired = PairedReceivers.exists(this)
        val qr = state.qr
        if (!inGuide) back.isEnabled = qr != null || pendingForgetReceiver != null
        if (qr == null) {
            qrValue = null
            qrImage = null
        }
        panel.removeAllViews()
        if (qr != null) {
            if (inGuide) {
                renderGuidePairingCode(panel, qr, state.pairingExpiresAt)
                guideAction.removeAllViews()
                guideAction.visibility = View.VISIBLE
                guideAction.addView(textButton(getString(R.string.ez_cancel_pairing), ::cancelPairing), space())
            } else {
                renderReceivers(panel, state, showAdd = false)
                addInlinePairingCard(panel, qr, state.pairingExpiresAt)
            }
            return
        }

        if (!inGuide && !paired && !state.running && !relayStarting && state.detail == null && connectionIssue == null) {
            renderUnpairedConnection(panel)
            addConnectionReport(panel)
            return
        }

        val expired = state.detail == "Pairing code expired. Start pairing again."
        val bluetoothOff = state.waitingForBluetooth
        val issue = connectionIssue?.let(::getString) ?: state.detail?.let(::senderNotice)
            ?: getString(R.string.s_relay_nearby).takeIf { paired && !RelayService.hasBluetoothPermissions(this) }
        val starting = relayStarting || state.detail == "Starting Bluetooth"
        val showStatusCard = if (inGuide) paired || state.running || starting || issue != null
            else !state.reconnectingReceiver || issue != null || starting
        val title = when {
            starting -> R.string.s_relay_start_bt
            state.connected -> R.string.s_redesign_connected
            expired -> R.string.s_ui_qr_expired
            bluetoothOff -> R.string.s_relay_wait_bt
            state.running -> R.string.s_waiting_receiver
            paired -> R.string.s_receiver_disconnected
            else -> R.string.s_no_receiver
        }
        if (state.connected) {
            if (inGuide || state.receivers.none { it.connected }) panel.addView(connectedCard(state), space())
            if (!inGuide && RelayState.handsetAudioCallId != null) {
                panel.addView(outlineButton(getString(R.string.s_relay_open_call_audio)) {
                    if (RelayState.handsetAudioCallId != null) {
                        startActivity(Intent(this, SenderDialerActivity::class.java).setAction(SenderDialerActivity.SHOW_RELAY_CALL))
                    }
                }, space(top = 12))
            }
        } else if (showStatusCard) {
            val heading = getString(title)
            val description = when {
                starting -> getString(R.string.s_relay_starting_detail)
                bluetoothOff -> getString(R.string.s_ui_bluetooth_off)
                issue != null && issue != heading -> issue
                state.running -> getString(R.string.s_open_on_receiver)
                paired -> getString(R.string.s_reconnect_detail)
                else -> getString(R.string.s_start_link)
            }
            val hasError = issue != null && !state.running && !expired && !starting && !bluetoothOff
            val icon = if (paired && !state.running) R.drawable.ic_sender_update else R.drawable.ic_bluetooth
            val action = if (!inGuide && (bluetoothOff || !paired && !state.running && !starting)) {
                (if (bluetoothOff) R.string.s_turn_on_bluetooth else linkAction(paired, expired)) to ::ensureBluetooth
            } else null
            panel.addView(relayStatusCard(icon, heading, description, accent = !hasError, busy = starting,
                error = hasError, centered = inGuide, action = action), space())
        } else if (inGuide) {
            panel.addView(artwork(R.drawable.sender_connection_art).apply {
                background = rounded(getColor(R.color.ezcall_pairing_hero), 22)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }, space().apply { height = dp(200) })
        }

        if (inGuide) {
            if (state.running && !state.connected && !bluetoothOff) {
                guideAction.removeAllViews()
                guideAction.visibility = View.GONE
            } else {
                val action = when {
                    state.connected -> R.string.ez_continue
                    relayStarting -> R.string.s_relay_start_bt
                    bluetoothOff -> R.string.s_turn_on_bluetooth
                    else -> linkAction(paired, expired)
                }
                setGuideAction(action, canContinue = !relayStarting) {
                    if (state.connected) moveTo(Step.SHARING) else ensureBluetooth()
                }
            }
        } else {
            if (paired || state.running) renderReceivers(panel, state)
            val guideLabel = if (step != null) R.string.s_ui_resume_guide else R.string.s_guide
            panel.addView(textButton(getString(guideLabel), ::openGuide), space(top = 16))
            addConnectionReport(panel)
        }
    }

    private fun renderUnpairedConnection(panel: LinearLayout) {
        val card = stack().apply {
            addView(artwork(R.drawable.sender_connection_art).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }, space().apply { height = dp(200) })
            addView(stack().apply {
                setPaddingRelative(dp(20), dp(8), dp(20), dp(20))
                addView(sectionTitle(getString(R.string.ez_pair_phones), R.style.TextAppearance_ezcall_TitleLarge)
                    .apply { setTextColor(Color.WHITE) }, space())
                addView(body(getString(R.string.s_ui_connection_intro))
                    .apply { setTextColor(getColor(R.color.sender_welcome_description)) }, space(top = 4))
                addView(actionButton(getString(R.string.s_show_qr), ::ensureBluetooth).apply {
                    val ink = getColor(R.color.sender_welcome_button_ink)
                    backgroundTintList = ColorStateList.valueOf(Color.WHITE)
                    setTextColor(ink)
                    setIconResource(R.drawable.ic_qr)
                    iconTint = ColorStateList.valueOf(ink)
                    iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                    iconPadding = dp(8)
                }, space(top = 16))
            }, space())
        }
        panel.addView(surfaceCard(card).apply {
            setCardBackgroundColor(getColor(R.color.ezcall_pairing_hero))
            clipToOutline = true
        }, space())
        val guideLabel = if (step != null) R.string.s_ui_resume_guide else R.string.s_guide
        panel.addView(textButton(getString(guideLabel), ::openGuide), space(top = 8))
    }

    private fun connectedCard(state: RelayState): View {
        val connected = state.receivers.filter { it.connected }
        val receiverName = connected.singleOrNull()?.name?.let(::deviceLabel)
        val title = when {
            receiverName != null -> getString(R.string.s_redesign_connected_to, receiverName)
            connected.size > 1 -> getString(R.string.s_receivers_connected, connected.size)
            else -> getString(R.string.s_redesign_connected)
        }
        return relayStatusCard(R.drawable.ic_link, title,
            getString(if (state.tested) R.string.ez_test_passed else R.string.s_redesign_connected_detail), accent = true)
    }

    private fun relayStatusCard(icon: Int, title: String, description: String?, accent: Boolean = false,
                               busy: Boolean = false, error: Boolean = false, centered: Boolean = false,
                               action: Pair<Int, () -> Unit>? = null): View {
        val content = stack().apply {
            setPaddingRelative(dp(20), dp(16), dp(20), dp(16))
            minimumHeight = dp(88)
            gravity = Gravity.CENTER_VERTICAL
            addView(row().apply {
                val stacked = centered || largeText
                if (stacked) {
                    orientation = LinearLayout.VERTICAL
                    gravity = if (centered) Gravity.CENTER_HORIZONTAL else Gravity.START
                }
                val iconView = if (busy) FrameLayout(this@MainActivity).apply {
                    addView(spinner(), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                } else iconTile(icon)
                addView(iconView, LinearLayout.LayoutParams(dp(44), dp(44)))
                val ink = color(if (accent) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorOnSurface)
                val details = stack().apply {
                    addView(sectionTitle(title, R.style.TextAppearance_ezcall_TitleLarge).apply {
                        setTextColor(ink)
                        if (centered) gravity = Gravity.CENTER
                    }, space())
                    description?.let {
                        val detailInk = when {
                            error -> color(androidx.appcompat.R.attr.colorError)
                            accent -> ink
                            else -> color(MaterialR.attr.colorOnSurfaceVariant)
                        }
                        addView(body(it).apply {
                            setTextColor(detailInk)
                            if (centered) gravity = Gravity.CENTER
                        }, space(top = 4))
                    }
                }
                addView(details, if (stacked) space(top = 8) else
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            }, space())
            action?.let { (label, run) -> addView(actionButton(getString(label), run), space(top = 12)) }
        }
        return surfaceCard(content, accent = accent).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }

    private fun deviceLabel(name: String): String =
        BidiFormatter.getInstance(resources.configuration.locales[0]).unicodeWrap(name)

    private fun pairedReceiverDevices(state: RelayState) =
        if (state.running) state.receivers else runCatching {
            PairedReceivers(this).records().map { it.device() }
        }.getOrDefault(emptyList())

    private fun renderReceivers(panel: LinearLayout, state: RelayState, showAdd: Boolean = true) {
        val bluetoothOff = state.waitingForBluetooth
        val receivers = pairedReceiverDevices(state)
        if (receivers.isNotEmpty()) {
            panel.addView(sectionTitle(getString(R.string.s_paired_devices), R.style.TextAppearance_ezcall_TitleLarge),
                space(top = 20))
            val duplicateNames = receivers.groupingBy { it.name }.eachCount()
            for (receiver in receivers) {
                val suffix = deviceLabel(receiver.id.takeLast(6))
                val label = when {
                    receiver.name == null -> getString(R.string.s_paired_device_number, suffix)
                    duplicateNames[receiver.name] != 1 -> getString(R.string.s_paired_device_named, deviceLabel(receiver.name), suffix)
                    else -> deviceLabel(receiver.name)
                }
                val status = when {
                    receiver.connected -> R.string.s_redesign_connected
                    receiver.paused -> R.string.s_device_paused
                    else -> R.string.s_device_offline
                }
                val controls = stack().apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    val result = ConnectionCheck.detail(this@MainActivity).takeIf { connectionTestReceiver == receiver.id }
                    result?.let {
                        addView(body(it).apply {
                            setPaddingRelative(dp(4), dp(4), dp(4), dp(8))
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        }, space())
                    }
                    if (pendingForgetReceiver == receiver.id) {
                        addView(stack().apply {
                            setPaddingRelative(dp(4), dp(4), dp(4), 0)
                            addView(sectionTitle(getString(R.string.s_forget_device_title, label),
                                R.style.TextAppearance_ezcall_TitleSmall).apply {
                                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                            })
                            addView(secondaryText(getString(R.string.s_forget_device_detail)), space(top = 4))
                        }, space())
                        addView(actionRow(
                            textButton(getString(R.string.ez_cancel)) { showForgetReceiverConfirmation(null) },
                            forgetButton { forgetReceiver(receiver.id) }
                        ), space(top = 4))
                    } else {
                        val test = tonalButton(getString(R.string.s_receiver_test)) { testConnection(receiver.id) }.apply {
                            isEnabled = !ConnectionCheck.running && !receiver.paused
                            contentDescription = "${getString(R.string.s_receiver_test)} · $label"
                        }
                        val linkAction = textButton(getString(if (receiver.connected) R.string.s_disconnect_device else R.string.s_reconnect)) {
                            when {
                                receiver.connected -> setReceiverPaused(receiver.id, true)
                                receiver.paused -> setReceiverPaused(receiver.id, false)
                                !state.running || bluetoothOff -> ensureBluetooth()
                                else -> android.widget.Toast.makeText(this@MainActivity, R.string.s_open_on_receiver,
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }.apply {
                            isEnabled = !relayStarting && state.detail != "Starting Bluetooth"
                            if (!receiver.connected) contentDescription = getString(R.string.s_reconnect_receiver, label)
                        }
                        addView(actionRow(test, linkAction,
                            forgetButton { showForgetReceiverConfirmation(receiver.id) }), space())
                    }
                }
                panel.addView(sectionedCard(receiverCardHeader(receiver, label, status), controls), space(top = 8))
            }
        }
        if (showAdd && receivers.size < PairedReceivers.LIMIT) {
            val label = getString(R.string.s_add_receiver)
            val addReceiver: () -> Unit = {
                val add = RelayState.addReceiver
                if (add != null && !bluetoothOff) add() else {
                    addingReceiver = true
                    ensureBluetooth()
                }
            }
            val addDevice = if (receivers.isEmpty()) actionButton(label, addReceiver) else outlineButton(label, addReceiver)
            addDevice.isEnabled = !relayStarting
            panel.addView(addDevice, space(top = 12))
        }
    }

    private fun receiverCardHeader(receiver: ReceiverDevice, label: String, status: Int): View {
        val icon = when (receiver.platform) {
            ReceiverPlatform.IOS -> R.drawable.ic_receiver_iphone
            ReceiverPlatform.ANDROID -> R.drawable.ic_receiver_android
            null -> R.drawable.ic_devices
        }
        val platformLabel = receiver.platform?.takeUnless { it == ReceiverPlatform.detect(null, label) }?.label
        return sectionedCardHeader(icon, label, getString(status), receiver.connected,
            statusDot = true, iconLabel = platformLabel)
    }

    private fun sectionedCard(header: View, footer: View) = surfaceCard(stack().apply {
        addView(header, space())
        addView(footer, space())
    }).apply { clipToOutline = true }

    private fun sectionedCardHeader(icon: Int, title: String, description: String?, accent: Boolean,
                                    statusDot: Boolean = false, iconLabel: String? = null) = row().apply {
        val primary = color(androidx.appcompat.R.attr.colorPrimary)
        val container = color(MaterialR.attr.colorPrimaryContainer)
        val surface = color(MaterialR.attr.colorSurfaceContainer)
        val ink = color(if (accent) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorOnSurface)
        background = if (accent) {
            GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(container, MaterialColors.layer(surface, container, 0.45f)))
        } else rounded(surface, 0)
        setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
        ViewCompat.setScreenReaderFocusable(this, true)
        addView(artwork(icon).apply {
            background = rounded(if (accent) primary else color(MaterialR.attr.colorSurfaceContainerHigh), 18)
            imageTintList = ColorStateList.valueOf(
                color(if (accent) MaterialR.attr.colorOnPrimary else MaterialR.attr.colorOnSurfaceVariant)
            )
            setPadding(dp(13), dp(13), dp(13), dp(13))
            if (iconLabel != null) {
                contentDescription = iconLabel
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        }, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(12) })
        addView(stack().apply {
            addView(text(title, R.style.TextAppearance_ezcall_TitleLarge, ink), space())
            description?.let { label ->
                addView(row().apply {
                    if (statusDot) addView(View(this@MainActivity).apply {
                        background = rounded(if (accent) primary else color(MaterialR.attr.colorOutline), 4)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
                    addView(text(label, if (statusDot) R.style.TextAppearance_ezcall_LabelLarge
                        else R.style.TextAppearance_ezcall_BodyMedium,
                        if (accent) ink else color(MaterialR.attr.colorOnSurfaceVariant)),
                        LinearLayout.LayoutParams(0, -2, 1f))
                }, space(top = 4))
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun actionRow(vararg buttons: MaterialButton): LinearLayout {
        val vertical = largeText || (buttons.size > 2 && resources.configuration.screenWidthDp < 360)
        return (if (vertical) stack() else row()).apply {
            buttons.forEachIndexed { index, button ->
                val gap = if (index == 0) 0 else 8
                addView(button, if (vertical) space(top = gap) else LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { marginStart = dp(gap) })
            }
        }
    }

    private fun forgetButton(action: () -> Unit) = textButton(getString(R.string.ez_forget), action).apply {
        setTextColor(color(androidx.appcompat.R.attr.colorError))
    }

    private fun showForgetReceiverConfirmation(id: String?) {
        pendingForgetReceiver = id
        back.isEnabled = id != null || detail != null || page != Page.CONNECTION
        renderLink(RelayState.current)
    }

    private fun setReceiverPaused(id: String, paused: Boolean) {
        val update = RelayState.pauseReceiver
        if (update != null) update(id, paused)
        else if (runCatching { PairedReceivers(this).pause(id, paused) }.isSuccess) {
            renderLink(RelayState.current)
            if (!paused) ensureBluetooth()
        } else alert(getString(R.string.s_update_receiver_failed))
    }

    private fun forgetReceiver(id: String) {
        showForgetReceiverConfirmation(null)
        val forget = RelayState.forget
        if (forget != null) forget(id)
        else if (runCatching { PairedReceivers(this).forget(id) }.isSuccess) {
            runCatching { SenderSmsOutbox(this).forgetReceiver(id) }
            renderLink(RelayState.current)
        } else alert(getString(R.string.s_erase_failed))
    }

    private fun addInlinePairingCard(panel: LinearLayout, qr: String, expiresAt: Long?) {
        val card = stack().apply {
            setPaddingRelative(dp(16), dp(8), dp(16), dp(16))
            addView(row().apply {
                addView(sectionTitle(getString(R.string.s_pairing_scan_title), R.style.TextAppearance_ezcall_TitleMedium),
                    LinearLayout.LayoutParams(0, -2, 1f))
                addView(textButton(getString(R.string.ez_cancel), ::cancelPairing),
                    LinearLayout.LayoutParams(-2, -2))
            }, space())
            addView(body(getString(R.string.s_ui_guide_pairing)), space())
            addView(qrView(qr), centered(top = 12))
            addView(pairingCountdown(expiresAt, color(MaterialR.attr.colorOnSurfaceVariant)), centered(top = 8))
        }
        panel.addView(surfaceCard(card), space(top = 12))
    }

    private fun renderGuidePairingCode(panel: LinearLayout, qr: String, expiresAt: Long?) {
        panel.addView(body(getString(R.string.s_ui_guide_pairing)), space(top = 4))
        panel.addView(setupHero(R.drawable.sender_pairing_art).apply {
            setPaddingRelative(dp(20), dp(24), dp(20), dp(22))
            addView(qrView(qr), centered(top = 0))
            addView(pairingCountdown(expiresAt, Color.WHITE).apply {
                gravity = Gravity.CENTER
                background = rounded(0x28FFFFFF, 18)
                setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
            }, centered(top = 18))
        }, space(top = 12))
        panel.addView(body(getString(R.string.s_redesign_pairing_nearby)).apply { gravity = Gravity.CENTER }, space(top = 8))
    }

    private fun pairingCountdown(expiresAt: Long?, ink: Int) =
        text(getString(R.string.s_ui_guide_qr_expiry), R.style.TextAppearance_ezcall_LabelMedium, ink).apply {
            if (expiresAt != null) post(object : Runnable {
                override fun run() {
                    if (!isAttachedToWindow) return
                    val remaining = expiresAt - SystemClock.elapsedRealtime()
                    val seconds = ((remaining + 999) / 1000).coerceAtLeast(0)
                    val elapsed = BidiFormatter.getInstance(resources.configuration.locales[0])
                        .unicodeWrap(android.text.format.DateUtils.formatElapsedTime(seconds), TextDirectionHeuristicsCompat.LTR)
                    text = getString(R.string.s_redesign_qr_countdown, elapsed)
                    if (seconds > 0) postDelayed(this, 1000)
                }
            })
        }

    private fun cancelPairing() {
        RelayState.cancelPairing?.invoke()
    }

    private fun linkAction(paired: Boolean, expired: Boolean) = when {
        paired -> R.string.s_reconnect
        expired -> R.string.s_ui_new_qr
        else -> R.string.s_show_qr
    }

    private fun renderSharing() {
        val panel = sharingPanel ?: return
        panel.removeAllViews()
        val inGuide = detail == Detail.GUIDE
        val callsEnabled = Feature.CALLS.active(this) || Feature.CALLS in selectedSharing
        val sections = listOf(
            R.string.s_ui_calls_group to listOf(Feature.CALLS, Feature.CALLER, Feature.CALL_HISTORY, Feature.CONTROL),
            R.string.s_redesign_messages_contacts to (listOf(Feature.SMS, Feature.SEND_SMS, Feature.CONTACTS) +
                listOfNotNull(Feature.CONTACT_WRITE.takeIf { !inGuide && PairedReceivers.exists(this) }))
        )
        for ((heading, features) in sections) {
            panel.addView(groupLabel(heading), space(top = if (panel.childCount == 0) 0 else 18))
            if (heading == R.string.s_ui_calls_group && !callsEnabled) {
                panel.addView(body(getString(R.string.s_share_enable_call_options)), space(top = 4))
            }
            val group = stack()
            for (feature in features) {
                if (group.childCount > 0) group.addView(divider(), space())
                val enabled = sharingRequestFromGuide == null && (callsEnabled || !feature.needsCallAlerts) &&
                    (feature != Feature.CONTACT_WRITE || Feature.CONTACTS.active(this))
                group.addView(sharingRow(feature, enabled), space())
            }
            panel.addView(surfaceCard(group), space(top = 8))
        }
        if (!inGuide && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(android.app.role.RoleManager::class.java)
            if (roles?.isRoleAvailable(android.app.role.RoleManager.ROLE_DIALER) == true) {
                val held = SenderInCallService.roleHeld(this)
                panel.addView(surfaceCard(settingsRow(R.drawable.ic_call, getString(R.string.s_native_calls),
                    getString(if (held) R.string.s_native_role_on else R.string.s_phone_app_optional)) {
                    if (held) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                    else requestPhoneRole.launch(roles.createRequestRoleIntent(android.app.role.RoleManager.ROLE_DIALER))
                }.view), space(top = 12))
                if (held) panel.addView(surfaceCard(sharingToggle(
                    getString(R.string.s_receiver_rings_first), getString(R.string.s_receiver_rings_first_detail),
                    visibleSummary = null, enabled = true, checked = SenderInCallService.notificationOnlyWhenLinked(this)
                ) { SenderInCallService.setNotificationOnlyWhenLinked(this, it) }), space(top = 8))
                if (held) panel.addView(textButton(getString(R.string.s_native_open)) {
                    startActivity(Intent(this, SenderDialerActivity::class.java).setAction(Intent.ACTION_DIAL))
                }, space(top = 6))
            }
        }
        if (!inGuide && Feature.SMS.active(this)) {
            panel.addView(surfaceCard(sharingToggle(getString(R.string.s_remote_sms_delete),
                getString(R.string.s_remote_sms_delete_detail), visibleSummary = null,
                enabled = !smsDeletionGrantInFlight, checked = SenderSmsInbox(this).canDelete(), change = ::allowRemoteSmsDeletion)),
                space(top = 8))
        }
        if (!inGuide) addDeviceSharingOptions(panel)
        addSharingActions(panel, inGuide)
    }

    private fun allowRemoteSmsDeletion(enabled: Boolean) {
        if (smsDeletionGrantInFlight) return
        if (!enabled) {
            SenderSmsInbox.allowDeletion(this, false)
            renderSharing()
            return
        }
        val inbox = SenderSmsInbox(this)
        if (inbox.hasDeleteAccess()) {
            SenderSmsInbox.allowDeletion(this, true)
            renderSharing()
            return
        }
        if (!inbox.canTryWirelessDeletion() && !ShizukuAudioLauncher.authorized()) {
            android.widget.Toast.makeText(this, R.string.s_remote_sms_delete_setup, android.widget.Toast.LENGTH_LONG).show()
            renderSharing()
            return
        }
        ModalSheetBuilder(this).setTitle(R.string.s_remote_sms_delete)
            .setMessage(R.string.s_remote_sms_delete_confirm)
            .setNegativeButton(android.R.string.cancel) { _, _ -> renderSharing() }
            .setPositiveButton(android.R.string.ok) { _, _ -> grantRemoteSmsDeletion() }
            .show().setOnCancelListener { renderSharing() }
    }

    private fun grantRemoteSmsDeletion(port: Int? = null) {
        if (smsDeletionGrantInFlight || !Feature.SMS.active(this)) return
        smsDeletionGrantInFlight = true
        renderSharing()
        val context = applicationContext
        Thread {
            val result = runCatching { SenderSmsInbox(context).requestDeleteAccess(port) }.getOrDefault(SmsDeleteGrant.DENIED)
            SenderSmsInbox.allowDeletion(context, result == SmsDeleteGrant.GRANTED)
            runOnUiThread {
                smsDeletionGrantInFlight = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                renderSharing()
                renderAudio()
                when (result) {
                    SmsDeleteGrant.GRANTED -> Unit
                    SmsDeleteGrant.NEEDS_CONNECT_PORT -> showConnectPort(::grantRemoteSmsDeletion)
                    SmsDeleteGrant.WIRELESS_UNAVAILABLE -> alert(getString(R.string.s_remote_sms_delete_connect_failed))
                    SmsDeleteGrant.DENIED -> alert(getString(R.string.s_remote_sms_delete_unavailable))
                }
            }
        }.start()
    }

    private fun addDeviceSharingOptions(panel: LinearLayout) {
        val applying = sharingRequestFromGuide != null
        panel.addView(groupLabel(R.string.s_setup_device_permissions), space(top = 24))
        panel.addView(surfaceCard(stack().apply {
            for (setting in SetupPermission.entries) {
                if (childCount > 0) addView(divider(), space())
                val active = setupPermissionEnabled(setting)
                val summary = if (setupChanges[setting] == true) getString(R.string.s_permission_needed_short) else null
                addView(sharingToggle(getString(setting.title), summary ?: getString(setting.description), visibleSummary = summary,
                    enabled = !applying, checked = setupChanges[setting] ?: active) { checked ->
                    if (checked == active) setupChanges.remove(setting) else setupChanges[setting] = checked
                    renderSharing()
                }, space())
            }
        }), space(top = 8))
        panel.addView(groupLabel(R.string.s_sender_network_group), space(top = 24))
        val toolsAllowed = SenderPhoneTools.allowed(this, SenderPhoneTools.PHONE)
        val radiosAllowed = SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS)
        panel.addView(surfaceCard(stack().apply {
            val internetAllowed = SenderNetworkControl.allowed(this@MainActivity)
            addView(sharingToggle(getString(R.string.s_sender_network_allow), getString(R.string.s_sender_network_help),
                visibleSummary = null, enabled = !applying, checked = internetAllowed) {
                SenderNetworkControl.allow(this@MainActivity, it)
                refreshPhoneToolsPermissions()
            }, space())
            addView(divider(), space())
            addView(sharingToggle(getString(R.string.s_tools_allow), getString(R.string.s_tools_allow_detail),
                visibleSummary = null, enabled = !applying, checked = toolsAllowed) {
                SenderPhoneTools.allow(this@MainActivity, SenderPhoneTools.PHONE, it)
                refreshPhoneToolsPermissions()
            }, space())
            if (toolsAllowed) addPhoneToolsPermission(this, applying)
            if (toolsAllowed && !getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted) {
                addView(divider(), space())
                addView(settingsRow(R.drawable.ic_notifications, getString(R.string.s_tools_dnd),
                    getString(R.string.s_permission_needed_short), enabled = !applying) {
                    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
                        .onFailure { alert(getString(R.string.s_permission_denied)) }
                }.view)
            }
            addView(divider(), space())
            addView(sharingToggle(getString(R.string.s_radios_allow), getString(R.string.s_radios_allow_detail),
                visibleSummary = null, enabled = !applying, checked = radiosAllowed) {
                SenderPhoneTools.allow(this@MainActivity, SenderPhoneTools.RADIOS, it)
                refreshPhoneToolsPermissions()
            }, space())
            if (radiosAllowed && !toolsAllowed) addPhoneToolsPermission(this, applying)
            if (internetAllowed || radiosAllowed) {
                addView(divider(), space())
                addView(settingsRow(R.drawable.ic_link, getString(R.string.s_sender_network_setup),
                    getString(R.string.s_sender_network_setup_detail), enabled = !applying) {
                    audioSetupParent = detail
                    showDetail(Detail.NETWORK_SETUP)
                }.view, space())
            }
        }), space(top = 8))
        val sim = SenderSim(this)
        if (sim.routes.lines.size > 1 || sim.configured != null ||
            (!hasPermission(permission.READ_PHONE_STATE) && sim.hasMultipleModems())) {
            val detail = when {
                !hasPermission(permission.READ_PHONE_STATE) -> getString(R.string.s_permission_needed_short)
                sim.configured == null -> getString(R.string.ez_sim_system)
                else -> sim.routes.lines.firstOrNull { it.id == sim.configured }?.label
                    ?: getString(R.string.ez_sim_unavailable)
            }
            val smsOnly = sim.routes.needsSystemCallSim
            val title = if (smsOnly) R.string.s_default_sms_sim else R.string.ez_sim_default
            panel.addView(surfaceCard(stack().apply {
                addView(settingsRow(R.drawable.ic_call, getString(title), detail,
                    enabled = !applying, action = ::chooseDefaultSim).view, space())
                if (smsOnly) addView(body(getString(R.string.s_default_call_sim_system)), space())
            }), space(top = 8))
        }
    }

    private fun addPhoneToolsPermission(group: LinearLayout, applying: Boolean) {
        val missing = missingPhoneToolsPermissions()
        if (missing.isEmpty()) return
        group.addView(divider(), space())
        group.addView(settingsRow(R.drawable.ic_call, getString(R.string.s_tools_permissions),
            getString(R.string.s_permission_needed_short), enabled = !applying) { requestPermissions(missing, TOOLS_PERMISSION) }.view)
    }

    private fun addSharingActions(panel: LinearLayout, inGuide: Boolean) {
        val needsPermission = sharingPermissions().isNotEmpty() || setupChanges.isNotEmpty()
        if (sharingDenied) {
            panel.addView(body(getString(R.string.s_permission_denied)).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, space(top = 8))
            panel.addView(textButton(getString(R.string.s_redesign_open_android_settings)) {
                appSettings(getString(R.string.s_permission_denied))
            }, space())
        }
        if (setupNotApplied) panel.addView(body(getString(R.string.s_android_setting_unchanged)).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, space(top = 8))
        if (inGuide) {
            val label = if (needsPermission) R.string.s_sharing_permissions else R.string.ez_continue
            setGuideAction(label, canContinue = sharingRequestFromGuide == null) { applySharing(fromGuide = true) }
            if (sharingDenied && needsPermission && sharingRequestFromGuide == null) {
                guideAction.addView(textButton(getString(R.string.ez_continue)) {
                    selectedSharing.clear()
                    sharingDenied = false
                    continueAfterSharing()
                }, space(top = 8))
            }
        } else if (needsPermission || selectedSharing.isNotEmpty()) {
            setGuideAction(R.string.s_sharing_permissions, canContinue = sharingRequestFromGuide == null) {
                applySharing(fromGuide = false)
            }
        } else {
            guideAction.visibility = View.GONE
        }
    }

    private fun sharingRow(feature: Feature, enabled: Boolean): View {
        val title = getString(feature.title)
        val active = feature.active(this)
        val selected = feature in selectedSharing
        val needsCallAlerts = !enabled && feature.needsCallAlerts && sharingRequestFromGuide == null
        val visibleSummary = when {
            !enabled && feature == Feature.CONTACT_WRITE && sharingRequestFromGuide == null -> getString(R.string.s_share_contacts_required)
            selected || feature.optedIn(this) && !active && enabled -> getString(R.string.s_permission_needed_short)
            else -> null
        }
        val summary = if (needsCallAlerts) getString(R.string.s_call_alerts_required) else visibleSummary
        return sharingToggle(title, summary, visibleSummary, enabled = enabled,
            checked = selected || active && (enabled || sharingRequestFromGuide != null)) { checked ->
            if (checked) {
                if (feature.permissions.all { hasPermission(it) }) feature.allow(this, true)
                else selectedSharing.add(feature)
            } else {
                selectedSharing.remove(feature)
                if (feature == Feature.CALLS) selectedSharing.removeAll { it.needsCallAlerts }
                if (feature == Feature.CONTACTS) selectedSharing.remove(Feature.CONTACT_WRITE)
                feature.allow(this, false)
            }
            refreshSharing()
        }
    }

    private fun sharingToggle(title: String, summary: String?, visibleSummary: String? = summary,
                              enabled: Boolean, checked: Boolean, change: (Boolean) -> Unit): View {
        val toggle = MaterialSwitch(this).apply {
            contentDescription = summary?.let { getString(R.string.s_feature_summary, title, it) } ?: title
            isEnabled = enabled
            isChecked = checked
            minimumWidth = dp(52)
            minimumHeight = dp(48)
            setOnClickListener { change(isChecked) }
        }
        return row().apply {
            minimumHeight = dp(56)
            setPaddingRelative(dp(16), dp(4), dp(16), dp(4))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (enabled) {
                setBackgroundResource(selectableBackground())
                setOnClickListener { toggle.performClick() }
                isFocusable = false
            }
            addView(stack().apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                val ink = if (enabled) color(MaterialR.attr.colorOnSurface) else color(MaterialR.attr.colorOnSurfaceVariant)
                addView(text(title, R.style.TextAppearance_ezcall_TitleMedium, ink))
                visibleSummary?.let {
                    addView(text(it, R.style.TextAppearance_ezcall_BodySmall,
                        color(MaterialR.attr.colorOnSurfaceVariant)), space(top = 2))
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(toggle, LinearLayout.LayoutParams(-2, -2))
        }
    }

    private fun openGuide() {
        guideFromSettings = detail == Detail.SETTINGS
        val paired = PairedReceivers.exists(this)
        saveStep(Step.resume(step, paired))
        showDetail(Detail.GUIDE)
    }

    private fun skipSetup() {
        saveStep(null)
        showDetail(null)
    }

    private fun closeGuide() {
        if (step == Step.LINK && RelayState.current.qr != null) cancelPairing()
        val backTo = Detail.SETTINGS.takeIf { guideFromSettings }
        guideFromSettings = false
        showDetail(backTo)
    }

    private fun finishGuide() {
        saveStep(null)
        guideFromSettings = false
        page = Page.CONNECTION
        detail = null
        if (navigation.selectedItemId == Page.CONNECTION.menuId) renderPage()
        else navigation.selectedItemId = Page.CONNECTION.menuId
    }

    private fun saveStep(next: Step?) {
        step = next
        getPreferences(MODE_PRIVATE).edit().putString("senderGuideStep", step?.name ?: "done").apply()
    }

    private fun moveTo(next: Step) {
        saveStep(next)
        renderPage()
    }

    private fun renderGuide() {
        val current = checkNotNull(step)
        val title = getString(current.title)
        guideHelp.contentDescription = getString(R.string.s_ui_guide_help_for, title)
        guideHelp.tooltipText = guideHelp.contentDescription
        if (current != Step.CALL_TEST) content.addView(row().apply {
            gravity = Gravity.CENTER
            val steps = Step.CALL_TEST.ordinal
            addView(LinearProgressIndicator(this@MainActivity).apply {
                max = steps
                progress = current.ordinal + 1
                trackCornerRadius = dp(2)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(80), -2))
            addView(text(getString(R.string.s_ui_guide_progress, current.ordinal + 1, steps),
                R.style.TextAppearance_ezcall_LabelMedium, color(MaterialR.attr.colorOnSurfaceVariant)),
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        }, space(top = 2))
        val description = getString(if (current.needsPstnAudio && !supportsPstnCallAudio())
            R.string.s_audio_unsupported_short else current.detail)
        focusedHeading(title, description, top = 12)
        when (current) {
            Step.SHARING -> sharingPanel = stack().also { content.addView(it, space(top = 18)) }
            Step.LINK -> connectionPanel = stack().also { content.addView(it, space(top = 16)) }
            Step.AUDIO -> if (supportsPstnCallAudio()) {
                val status = statusRow(R.drawable.ic_headset, getString(R.string.s_ui_audio_tab), audioTitle())
                guideAudioStatus = status.detail.apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
                content.addView(surfaceCard(status.view), space(top = 16))
            }
            Step.CALL_TEST -> guideTestPanel = stack().also { content.addView(it, space(top = 16)) }
        }
    }

    private fun focusedHeading(title: String, description: String, top: Int = 0) {
        content.addView(sectionTitle(title, R.style.TextAppearance_ezcall_HeadlineLarge)
            .apply { gravity = Gravity.CENTER }, space(top))
        content.addView(secondaryText(description).apply { gravity = Gravity.CENTER }, space(top = 10))
    }

    private fun setupHero(art: Int) = stack().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        background = rounded(getColor(R.color.sender_hero_blue), 30)
        clipToOutline = true
        val graphic = AppCompatResources.getDrawable(this@MainActivity, art)
        if (graphic is android.graphics.drawable.BitmapDrawable) {
            background = android.graphics.drawable.LayerDrawable(arrayOf(background, graphic))
                .apply { setLayerGravity(1, Gravity.TOP or Gravity.CENTER_HORIZONTAL) }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(30).toFloat())
                }
            }
        }
    }

    private fun setGuideAction(label: Int, canContinue: Boolean = true, action: () -> Unit) =
        setGuideAction(getString(label), canContinue, action)

    private fun setGuideAction(label: String, canContinue: Boolean = true, action: () -> Unit) {
        guideAction.removeAllViews()
        guideAction.visibility = View.VISIBLE
        guideAction.addView(actionButton(label, action = action).apply { isEnabled = canContinue }, space())
    }

    private fun showGuideHelp(step: Step) {
        val title = when (step) {
            Step.SHARING -> R.string.s_ui_help_sharing_title
            Step.LINK -> R.string.s_ui_help_pairing_title
            Step.AUDIO -> R.string.s_ui_help_audio_title
            Step.CALL_TEST -> R.string.s_real_audio_title
        }
        val help = when {
            step.needsPstnAudio && !supportsPstnCallAudio() -> getString(R.string.s_audio_requires_android_13)
            step == Step.CALL_TEST -> realAudioTestInstructions()
            else -> getString(step.help)
        }
        ModalSheetBuilder(this).setTitle(title).setMessage(help)
            .setPositiveButton(R.string.s_ui_help_done, null).show()
    }

    private fun startAudioTest() {
        audioTestPanel = AudioTestPanel.SIMULATION
        if (detail == Detail.SETTINGS_AUDIO || detail == null && page == Page.AUDIO) renderAudio()
        else openSenderPage(Page.AUDIO)
    }

    private fun closeTestRun() {
        showTestRun = false
        renderPage()
    }

    private fun renderTest() {
        val test = RelayState.testCall
        testPanel?.let { panel ->
            if (shownTest != test) {
                shownTest = test
                panel.removeAllViews()
                val card = stack().apply { setPaddingRelative(dp(16), dp(16), dp(16), dp(16)) }
                if (test != null) {
                    panel.addView(groupLabel(R.string.s_simulate), space())
                    val waiting = test.stage == TestCallReport.Stage.STARTING || test.stage == TestCallReport.Stage.RINGING
                    card.addView(iconTile(R.drawable.ic_headset), LinearLayout.LayoutParams(dp(44), dp(44)))
                    val heading = when {
                        waiting -> R.string.s_test_waiting_receiver
                        test.verified -> R.string.ez_test_auto_passed
                        test.echoConfirmedManually -> R.string.s_test_manual_result
                        test.playbackConfirmedManually -> R.string.s_test_manual_playback
                        else -> test.stage.label
                    }
                    card.addView(sectionTitle(getString(heading), R.style.TextAppearance_ezcall_TitleLarge).apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }, space(top = 12))
                    if (test.inProgress) card.addView(body(getString(R.string.s_simulate_wait)), space(top = 8))
                    card.addManualEchoConfirmation(test)
                    panel.addView(surfaceCard(card, accent = test.verified), space(top = 8))
                    panel.addView(surfaceCard(settingsRow(R.drawable.ic_sender_check, getString(R.string.s_test_report),
                        getString(R.string.s_test_report_detail), action = ::openReport).view), space(top = 12))
                    panel.addView(textButton(getString(R.string.s_ui_back_to_audio), ::closeTestRun), space(top = 12))
                }
            }
        }
        val panel = reportPanel ?: return
        if (panel.childCount > 0 && shownReport == test) return
        shownReport = test
        panel.removeAllViews()
        if (test == null) {
            panel.addView(sectionTitle(getString(R.string.s_ui_no_test), R.style.TextAppearance_ezcall_TitleLarge))
            if (!RelayState.current.connected) {
                panel.addView(secondaryText(getString(R.string.s_ui_test_connect)), space(top = 6))
            }
            panel.addView(actionButton(getString(R.string.s_ui_back_to_audio), ::navigateBack), space(top = 16))
            return
        }
        val outcome = when {
            test.verified -> R.string.ez_test_auto_passed
            test.echoConfirmedManually -> R.string.s_test_manual_result
            test.playbackConfirmedManually -> R.string.s_test_manual_playback
            test.stage == TestCallReport.Stage.FINISHED -> R.string.ez_test_auto_incomplete
            else -> test.stage.label
        }
        val report = row().apply {
            minimumHeight = dp(108)
            setPaddingRelative(dp(18), dp(16), dp(18), dp(16))
            val ink = if (test.verified) Color.WHITE else color(MaterialR.attr.colorOnSurface)
            addView(iconTile(if (test.verified) R.drawable.ic_sender_check else R.drawable.ic_bluetooth, size = 48),
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })
            addView(stack().apply {
                addView(sectionTitle(getString(outcome), R.style.TextAppearance_ezcall_TitleLarge).apply {
                    setTextColor(ink)
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                val message = when {
                    test.playbackConfirmed -> R.string.ez_test_tone_played
                    test.inProgress -> R.string.s_simulate_wait
                    test.audioStarted -> R.string.s_test_playback_unconfirmed
                    else -> null
                }
                message?.let {
                    addView(text(getString(it), R.style.TextAppearance_ezcall_BodyMedium,
                        if (test.verified) Color.WHITE else color(MaterialR.attr.colorOnSurfaceVariant)), space(top = 4))
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel.addView(surfaceCard(report).apply {
            if (test.verified) setCardBackgroundColor(getColor(R.color.sender_hero_blue))
        }, space())
        panel.addManualEchoConfirmation(test)
        if (!test.audioStarted) return
        val live = test.stage == TestCallReport.Stage.AUDIO
        RelayState.testLog?.let { log ->
            val ink = color(androidx.appcompat.R.attr.colorPrimary)
            panel.addView(groupLabel(R.string.s_redesign_audio_signals), space(top = 20))
            panel.addView(surfaceCard(stack().apply {
                setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
                addView(sectionTitle(getString(R.string.ez_test_sent_tone_wave), R.style.TextAppearance_ezcall_TitleSmall))
                addView(AudioWaveformView(this@MainActivity, log.localWaveform, ink, live).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, space(top = 6).apply { height = dp(38) })
                addView(divider(0), space(top = 12))
                addView(sectionTitle(getString(R.string.ez_test_remote_mic_wave), R.style.TextAppearance_ezcall_TitleSmall), space(top = 12))
                addView(AudioWaveformView(this@MainActivity, log.remoteWaveform, ink, live).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, space(top = 6).apply { height = dp(38) })
            }), space(top = 8))
        }
        panel.addView(reportCheck(test.microphoneReceived, R.string.s_test_mic_received, R.string.s_test_mic_missing), space(top = 20))
        panel.addView(reportCheck(test.echoQueued, R.string.s_test_echo_queued, R.string.s_test_echo_missing), space(top = 8))
    }

    private fun reportCheck(passed: Boolean, positive: Int, negative: Int) = row().apply {
        val icon = if (passed) R.drawable.ic_sender_check else R.drawable.ic_sender_help
        addView(artwork(icon).apply { setImageDrawable(tinted(icon)) },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
        addView(body(getString(if (passed) positive else negative)), LinearLayout.LayoutParams(0, -2, 1f))
    }

    private enum class AudioTestPanel { CALIBRATION, SIMULATION }

    private fun addAudioTestPanel(panel: LinearLayout, selection: AudioTestPanel, ready: Boolean, calibrating: Boolean) {
        val automatic = selection == AudioTestPanel.CALIBRATION
        val phase = RelayState.calibration.phase
        val waiting = automatic && phase == CallAudioCalibration.Phase.WAITING
        if (!automatic && showTestRun && RelayState.testCall != null) {
            testPanel = stack().also { panel.addView(it, space(top = 12)) }
            shownTest = null
            renderTest()
            return
        }
        val card = stack().apply {
            setPaddingRelative(dp(16), dp(16), dp(16), dp(12))
            if (waiting) {
                addView(sectionTitle(getString(R.string.s_calibration_make_call), R.style.TextAppearance_ezcall_HeadlineSmall)
                    .apply { gravity = Gravity.CENTER }, space())
            } else {
                addView(row().apply {
                    val heading = if (automatic) R.string.s_ui_automatic_setup else R.string.s_simulate
                    addView(sectionTitle(getString(heading), R.style.TextAppearance_ezcall_TitleMedium),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    if (!calibrating) addView(headerButton(R.drawable.ic_sender_close, getString(R.string.ez_close)) {
                        audioTestPanel = null
                        renderAudio()
                        scroll.smoothScrollTo(0, 0)
                    }, LinearLayout.LayoutParams(dp(48), dp(48)))
                }, space())
            }
            if (automatic) {
                if (waiting) {
                    addView(calibrationCallWaiting(), space(top = 16))
                    addView(secondaryText(getString(R.string.s_calibration_call_steps)), space(top = 16))
                } else {
                    val message = calibrationMessage(phase, ready) ?: R.string.s_real_audio_third_phone
                    addView(secondaryText(getString(message)).apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    }, space(top = 4))
                }
                if (calibrating) {
                    addView(outlineButton(getString(R.string.s_real_audio_cancel)) {
                        audioTestPanel = null
                        RelayService.cancelAudioCalibration()
                    }, space(top = 12))
                } else if (phase == CallAudioCalibration.Phase.FAILED || phase == CallAudioCalibration.Phase.AUDIO_UNAVAILABLE) {
                    val report = if (connectionReporting) reportUploadProgress()
                        else textButton(getString(R.string.s_connection_report), ::sendConnectionReport)
                    addView(report, space(top = 4))
                }
            } else {
                val canSimulate = RelayState.current.connected && RelayState.simulateCall != null &&
                    RelayState.testCall?.inProgress != true
                val options = listOf(false, true).map { paired ->
                    val period = if (paired) 40 else 20
                    outlineButton("$period ms") {
                        if (RelayState.simulateCall?.invoke(paired) == true) {
                            showTestRun = true
                            renderPage()
                        } else alert(getString(R.string.s_simulate_retry))
                    }.apply {
                        isEnabled = canSimulate
                        contentDescription = "${getString(R.string.s_simulate)} · $period ms"
                    }
                }
                addView(actionRow(*options.toTypedArray()), space(top = 8))
            }
        }
        panel.addView(surfaceCard(card), space(top = if (panel.childCount == 0) 0 else 12))
    }

    private fun calibrationCallWaiting() = stack().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        val indicators = row()
        val dots = List(3) { index ->
            View(this@MainActivity).apply {
                background = rounded(color(androidx.appcompat.R.attr.colorPrimary), 6)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                indicators.addView(this, LinearLayout.LayoutParams(dp(12), dp(12)).apply {
                    if (index > 0) marginStart = dp(8)
                })
            }
        }
        addView(indicators, centered(0))
        addView(text(getString(R.string.s_calibration_waiting_call), R.style.TextAppearance_ezcall_LabelLarge,
            color(MaterialR.attr.colorOnSurfaceVariant)).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, space(top = 8))
        val pulse = ValueAnimator.ofFloat(0f, dots.size.toFloat()).apply {
            duration = 1_200
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                val position = animation.animatedValue as Float
                dots.forEachIndexed { index, dot ->
                    val distance = abs(position - index)
                    val brightness = 1f - minOf(distance, dots.size - distance, 1f)
                    dot.alpha = 0.5f + 0.5f * brightness
                }
            }
        }
        addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (ValueAnimator.areAnimatorsEnabled()) pulse.start()
            }

            override fun onViewDetachedFromWindow(view: View) = pulse.cancel()
        })
    }

    private fun renderSettings() {
        screenHeading(R.string.ez_settings)
        content.addView(groupLabel(R.string.s_ui_app_group), space(top = 18))
        val language = settingsRow(R.drawable.ic_language, getString(R.string.ez_language), languageName()) {
            showEzcallLanguage(getString(R.string.ez_language))
        }
        val appearanceOptions = R.array.ez_appearance_modes
        val appearance = settingsRow(R.drawable.ic_settings, getString(R.string.ez_appearance),
            appearanceName(appearanceOptions)) {
            showEzcallAppearance(R.string.ez_appearance, appearanceOptions, ::renderPage)
        }
        content.addView(settingsGroup(language, appearance), space(top = 8))
        content.addView(groupLabel(R.string.s_settings_setup_group), space(top = 18))
        val guide = settingsRow(R.drawable.ic_devices,
            getString(if (step == null) R.string.s_guide else R.string.s_ui_resume_guide),
            getString(R.string.s_reopen_guide), action = ::openGuide)
        val audio = settingsRow(R.drawable.ic_headset, getString(R.string.s_call_audio),
            getString(R.string.s_ui_settings_audio)) { showDetail(Detail.SETTINGS_AUDIO) }
        content.addView(settingsGroup(guide, audio), space(top = 8))
        content.addView(groupLabel(R.string.s_relay), space(top = 18))
        val notifications = settingsRow(R.drawable.ic_notifications, getString(R.string.s_relay_notifications), "") {
            showDetail(Detail.NOTIFICATIONS)
        }
        val battery = settingsRow(R.drawable.ic_battery, getString(R.string.s_battery_action), "") {
            showDetail(Detail.BATTERY)
        }
        settingsNotifications = notifications
        settingsBattery = battery
        content.addView(settingsGroup(notifications, battery), space(top = 8))
        content.addView(groupLabel(R.string.s_settings_support_group), space(top = 18))
        content.addView(settingsGroup(appUpdateRow(), settingsRow(R.drawable.ic_support, getString(R.string.ez_support_title),
            getString(R.string.ez_support_optional), action = ::openSupport)), space(top = 8))
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        packageInfo.versionName?.let { version ->
            val installed = "$version (${PackageInfoCompat.getLongVersionCode(packageInfo)})"
            content.addView(body(getString(R.string.ez_installed_version, installed)).apply {
                gravity = Gravity.CENTER
            }, space(top = 16))
        }
        renderSettingsStatus()
    }

    private fun appUpdateRow() = settingsRow(R.drawable.ic_sender_update, getString(R.string.ez_update_check),
        getString(R.string.ez_update_detail)) { appUpdates.check() }

    private fun renderPermissionPage(icon: Int, title: Int, description: Int, action: () -> Unit) {
        screenHeading(title, description)
        content.addView(surfaceCard(stack().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(16), dp(24), dp(16), dp(24))
            addView(artwork(icon).apply {
                background = rounded(color(MaterialR.attr.colorSurface), 55)
                setPadding(dp(33), dp(33), dp(33), dp(33))
                imageTintList = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
            }, LinearLayout.LayoutParams(dp(110), dp(110)))
            permissionStatus = text("", R.style.TextAppearance_ezcall_TitleMedium,
                color(MaterialR.attr.colorOnPrimaryContainer)).apply {
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(permissionStatus, space(top = 16))
        }, accent = true), space(top = 24))
        renderSettingsStatus()
        setGuideAction(R.string.s_redesign_open_android_settings, action = action)
    }

    private fun openSupport() = support.open(R.layout.sender_support, SenderSupportActivity::class.java)

    private fun renderBatteryPage() {
        renderPermissionPage(R.drawable.ic_battery, R.string.s_battery_action, R.string.s_battery_help, ::requestBatteryExemption)
        if (!XiaomiBackground.applies()) return
        content.addView(body(getString(R.string.s_xiaomi_background_help)), space(top = 16))
        content.addView(actionButton(getString(R.string.s_xiaomi_autostart)) {
            openXiaomiSetting(XiaomiBackground.autostart())
        }, space(top = 12))
        content.addView(actionButton(getString(R.string.s_xiaomi_battery_saver)) {
            openXiaomiSetting(XiaomiBackground.batterySaver(packageName, getString(R.string.ez_brand)))
        }, space(top = 8))
    }

    private fun openXiaomiSetting(intent: Intent) {
        if (runCatching { startActivity(intent) }.isSuccess) return
        ModalSheetBuilder(this).setMessage(R.string.s_xiaomi_open_manually)
            .setNegativeButton(R.string.ez_close, null)
            .setPositiveButton(R.string.ez_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }.show()
    }

    private fun renderSettingsStatus() {
        if (settingsNotifications == null && settingsBattery == null && permissionStatus == null) return
        val notifications = getString(if (relayNotificationsEnabled()) R.string.s_allowed else R.string.s_android_off)
        val battery = getString(if (batteryExempt()) R.string.s_battery_off else R.string.s_battery_may_pause)
        settingsNotifications?.detail?.text = notifications
        settingsBattery?.detail?.text = battery
        permissionStatus?.text = when (detail) {
            Detail.NOTIFICATIONS -> notifications
            Detail.BATTERY -> battery
            else -> null
        }
    }

    private fun notificationsEnabled() = getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun relayNotificationsEnabled() = notificationsEnabled() &&
        getSystemService(NotificationManager::class.java).getNotificationChannel(RelayService.NOTIFICATION_CHANNEL)
            ?.importance != NotificationManager.IMPORTANCE_NONE

    private fun relayNotificationSettings(enable: Boolean) =
        (if (enable && notificationsEnabled() && !relayNotificationsEnabled()) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_CHANNEL_ID, RelayService.NOTIFICATION_CHANNEL)
        } else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)

    private fun openRelayNotifications() {
        if (runCatching { startActivity(relayNotificationSettings(enable = true)) }.isFailure) {
            appSettings(getString(R.string.s_notifications_in_status))
        }
    }

    private fun batteryExempt() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun requestBatteryExemption() {
        if (batteryExempt()) {
            appSettings(getString(R.string.s_battery_already_off))
            return
        }
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(request) }.isFailure) {
            appSettings(getString(R.string.s_battery_help))
        }
    }

    private fun showWirelessInstructions() {
        val steps = stack().apply {
            addView(sectionTitle(getString(R.string.s_wireless_prepare), R.style.TextAppearance_ezcall_TitleMedium), space())
            addView(body(getString(R.string.s_wireless_prepare_detail)), space(top = 4))
            addView(sectionTitle(getString(R.string.s_wireless_open_code), R.style.TextAppearance_ezcall_TitleMedium), space(top = 12))
            addView(body(getString(R.string.s_wireless_open_code_detail)), space(top = 4))
            addView(sectionTitle(getString(R.string.s_wireless_finish), R.style.TextAppearance_ezcall_TitleMedium), space(top = 12))
            addView(body(getString(R.string.s_wireless_finish_detail)), space(top = 4))
        }
        ModalSheetBuilder(this).setTitle(R.string.s_pair_wireless)
            .setView(steps)
            .setNegativeButton(getString(R.string.ez_cancel), null)
            .setPositiveButton(getString(R.string.s_open_dev)) { _, _ -> startWirelessPairing() }
            .show()
    }

    private fun liveAudio(): CallAudio.Status? = RelayState.audio?.takeUnless { it == CallAudio.Status.NONE }
        ?: setupAudioReady?.takeUnless { RelayState.current.running }

    private fun audioTitle(): String = when {
        audioBusy -> getString(R.string.s_starting_audio)
        !supportsPstnCallAudio() -> getString(R.string.s_ui_audio_unavailable)
        liveAudio() == CallAudio.Status.TWO_WAY -> getString(R.string.s_two_way)
        liveAudio() == CallAudio.Status.LISTEN -> getString(R.string.s_audio_handset_only)
        CallAudio.Setup.enabled(this) && RelayState.current.running -> getString(R.string.s_audio_stopped)
        CallAudio.Setup.enabled(this) -> getString(R.string.s_audio_relay_start)
        else -> getString(R.string.s_audio_not_setup)
    }

    private data class AudioDisplay(
        val title: String,
        val active: CallAudio.Status?,
        val configured: Boolean,
        val busy: Boolean,
        val paired: Boolean,
        val connected: Boolean,
        val callSharing: Boolean,
        val canStart: Boolean,
        val method: CallAudio.Setup.Method?,
        val error: Int?,
        val rootGranted: Boolean,
        val hasTestReport: Boolean,
        val reporting: Boolean,
        val testPanel: AudioTestPanel?,
        val testRunning: Boolean,
        val calibrationPhase: CallAudioCalibration.Phase,
        val normalCallMode: Boolean,
        val mediaPreference: CallMediaPreference,
        val calibratedReceiver: String?,
        val calibratedRoute: CallAudioCalibration.Route?,
        val audioOverrides: UplinkHealth.Overrides
    ) {
        val shizuku get() = method == CallAudio.Setup.Method.SHIZUKU
    }

    private fun renderAudio() {
        renderGuideAudio()
        val panel = audioPanel ?: return
        val supportsPstn = supportsPstnCallAudio()
        val paired = WirelessPairing.isPaired(this)
        val configured = CallAudio.Setup.enabled(this)
        val active = liveAudio()
        val relay = RelayState.current
        val calibration = RelayState.calibration
        val calibrating = calibration.running || calibration.phase == CallAudioCalibration.Phase.WAITING
        val receivers = pairedReceiverDevices(relay)
        val receiverId = receivers.firstOrNull { it.id == calibration.waitingFor }?.id
            ?: (receivers.singleOrNull { it.connected } ?: receivers.singleOrNull())?.id
        val display = AudioDisplay(audioTitle(), active, configured, audioBusy, paired,
            relay.connected, callSharingReady() && hasPermission(permission.CALL_PHONE),
            paired || (configured && LocalAdb.hasKey()),
            CallAudio.Setup.method(this),
            setupAudioError, rootGranted,
            RelayState.testCall != null, connectionReporting, if (calibrating) AudioTestPanel.CALIBRATION else audioTestPanel,
            RelayState.testCall?.inProgress == true,
            calibration.phase, CallAudio.Setup.normalCallMode(this), CallAudio.Setup.mediaPreference(this),
            receiverId, receiverId?.let { UplinkHealth.calibration(this, it) },
            receiverId?.let { UplinkHealth.overrides(this, it) } ?: UplinkHealth.Overrides())
        if (shownAudio == display) return
        shownAudio = display
        val networkSetup = detail == Detail.NETWORK_SETUP
        val methods = detail == Detail.AUDIO_SETUP || networkSetup
        val twoWayAudio = supportsPstn && display.active == CallAudio.Status.TWO_WAY && !display.busy && display.error == null
        val ready = twoWayAudio && display.connected && display.callSharing
        val info = when {
            display.busy && startingRoot && !display.rootGranted -> R.string.s_audio_root_request
            display.busy && startingRoot -> R.string.s_audio_root_starting
            display.busy -> null
            !supportsPstn -> R.string.s_audio_unsupported_short
            twoWayAudio && !display.connected -> R.string.s_audio_receiver_needed_detail
            twoWayAudio && !display.callSharing -> R.string.s_audio_sharing_needed_detail
            ready && display.calibratedRoute != null -> null
            ready -> R.string.s_ui_test_ready
            display.active == CallAudio.Status.LISTEN -> R.string.s_audio_listen_info
            display.configured && !relay.running -> R.string.s_audio_resume_info
            !display.configured -> R.string.s_audio_setup_info
            else -> R.string.s_audio_two_way_required
        }
        testPanel = null
        panel.removeAllViews()
        val title = when {
            networkSetup -> getString(if (display.busy) R.string.s_sender_network_starting else R.string.s_sender_network_setup)
            display.error == R.string.s_audio_port_help -> getString(R.string.s_audio_port_failed)
            display.error != null -> getString(R.string.s_audio_setup_failed)
            twoWayAudio && !display.connected -> getString(R.string.s_audio_receiver_needed)
            twoWayAudio && !display.callSharing -> getString(R.string.s_audio_sharing_needed)
            ready -> getString(R.string.s_audio_ready_for_calls)
            else -> display.title
        }
        val action = if (methods || display.busy) null else when {
            twoWayAudio -> null
            !supportsPstn -> R.string.s_ui_ready_methods to ::openAudioSetup
            display.configured && display.method != null -> R.string.s_audio_restart to { restartAudio(display.method) }
            else -> R.string.s_setup_audio to ::openAudioSetup
        }
        if (networkSetup && !display.busy && display.error == null) {
            panel.addView(body(getString(R.string.s_sender_network_setup_detail)), space())
        } else if (!methods && !calibrating || methods && (!supportsPstn || display.busy || display.error != null)) {
            val description = display.error ?: if (networkSetup) R.string.s_sender_network_setup_detail else info
            val icon = if (networkSetup) R.drawable.ic_link else R.drawable.ic_headset
            if (!methods && !display.busy) {
                val controls = stack().apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    addView(actionRow(
                        actionButton(getString(R.string.s_ui_automatic_setup)) {
                            audioTestPanel = AudioTestPanel.CALIBRATION
                            showTestRun = false
                            armAudioCalibration()
                            renderAudio()
                        }.apply { isEnabled = ready && !display.testRunning },
                        tonalButton(getString(R.string.s_receiver_test), ::startAudioTest).apply {
                            isEnabled = display.connected && RelayState.simulateCall != null
                            contentDescription = getString(R.string.s_simulate)
                        }
                    ), space())
                    action?.let { (label, run) ->
                        addView(outlineButton(getString(label), run), space(top = 8))
                    }
                }
                panel.addView(sectionedCard(sectionedCardHeader(icon, title, description?.let(::getString),
                    accent = ready), controls), space())
            } else {
                panel.addView(relayStatusCard(icon, title, description?.let(::getString),
                    busy = display.busy, error = display.error != null, action = action), space())
            }
        }
        if (!methods) {
            display.testPanel?.let { addAudioTestPanel(panel, it, ready, calibrating) }
            if (supportsPstn && (twoWayAudio || display.configured && display.method != null)) {
                panel.addView(settingsGroup(settingsRow(R.drawable.ic_settings, getString(R.string.s_ui_ready_methods),
                    getString(R.string.s_ui_ready_methods_detail), enabled = !display.busy, action = ::openAudioSetup),
                    settingsRow(R.drawable.ic_headset, getString(R.string.s_floating_call_controls),
                        getString(if (Settings.canDrawOverlays(this)) R.string.s_floating_call_description
                            else R.string.s_floating_call_permission)) {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
                    }),
                    space(top = 12))
            }
            if (display.calibratedRoute != null && display.calibratedReceiver != null) {
                val route = display.calibratedRoute
                val receiver = display.calibratedReceiver
                val normal = display.audioOverrides.mode?.let { it == RealCallAudioTest.Mode.NORMAL }
                    ?: (display.normalCallMode || route.normal)
                val path = display.audioOverrides.media ?: CallMediaPreference.only(route.media)
                panel.addView(surfaceCard(stack().apply {
                    setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
                    addView(sectionTitle(getString(R.string.s_calibration_saved), R.style.TextAppearance_ezcall_TitleMedium))
                    addView(ChipGroup(this@MainActivity).apply {
                        chipSpacingHorizontal = dp(8)
                        chipSpacingVertical = dp(4)
                        addView(audioSettingChip(R.id.sender_preferred_audio_mode, R.drawable.ic_headset,
                            R.string.s_audio_mode, audioModeLabel(normal), !display.busy) {
                            chooseCalibratedMode(receiver, route.normal)
                        })
                        addView(audioSettingChip(R.id.sender_preferred_audio_connection, R.drawable.ic_link,
                            R.string.s_audio_media, mediaLabel(path), !display.busy) {
                            chooseCalibratedMedia(receiver, route.media)
                        })
                    }, space(top = 8))
                }), space(top = 12))
            } else if (supportsPstn) {
                val media = settingsRow(R.drawable.ic_link, getString(R.string.s_audio_media),
                    getString(mediaLabel(display.mediaPreference)), enabled = !display.busy, action = ::chooseCallMedia)
                panel.addView(surfaceCard(media.view), space(top = 12))
            }
            if (supportsHandsetAudioIsolation() && display.calibratedRoute == null) addAudioMode(panel, display)
            if (display.hasTestReport && testPanel == null) {
                panel.addView(textButton(getString(R.string.s_test_report), ::openReport), space(top = 8))
            }
            return
        }
        run {
            val rows = mutableListOf<SettingsRow>()
            if (offersRoot && (networkSetup || supportsPstn)) {
                rows.add(settingsRow(R.drawable.ic_link, getString(R.string.s_audio_root_name),
                    getString(if (networkSetup) R.string.s_sender_network_setup_detail else R.string.s_audio_root_detail),
                    enabled = !display.busy) {
                    setupAudio(method = CallAudio.Setup.Method.ROOT)
                })
            }
            rows.add(settingsRow(R.drawable.ic_link, getString(if (display.shizuku) R.string.s_audio_shizuku_restart
                else R.string.s_audio_shizuku), getString(R.string.s_audio_shizuku_detail),
                enabled = !display.busy, action = ::setupShizukuAudio))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) rows.add(settingsRow(R.drawable.ic_settings,
                getString(R.string.s_ui_wireless_method),
                getString(if (display.paired) R.string.s_wireless_paired else R.string.s_ui_wireless_method_detail),
                enabled = !display.busy) {
                if (display.canStart) setupAudio() else showWirelessInstructions()
            })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && display.canStart) {
                rows.add(settingsRow(R.drawable.ic_link, getString(R.string.s_audio_enter_port),
                    getString(R.string.s_audio_port_help), enabled = !display.busy) { showConnectPort { setupAudio(it) } })
            }
            rows.add(settingsRow(R.drawable.ic_devices, getString(R.string.s_ui_usb_method),
                getString(R.string.s_audio_usb_detail), enabled = !display.busy, action = ::setupUsbAudio))
            panel.addView(settingsGroup(*rows.toTypedArray()), space(top = if (panel.childCount == 0) 0 else 12))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && display.canStart) {
                panel.addView(textButton(getString(R.string.s_pair_wireless), ::showWirelessInstructions)
                    .apply { isEnabled = !display.busy }, space())
            }
        }
        if (networkSetup) return
        panel.addView(groupLabel(R.string.s_ui_call_controls_group), space(top = 18))
        panel.addView(settingsGroup(
            settingsRow(R.drawable.ic_answer, getString(R.string.s_call_control), getString(R.string.s_ui_call_control_detail)) {
                if (audioSetupFromGuide) {
                    audioSetupParent = null
                    detail = Detail.GUIDE
                    moveTo(Step.SHARING)
                } else {
                    openSenderPage(Page.SHARING)
                }
            }
        ), space(top = 8))
        panel.addView(textButton(getString(R.string.s_ui_audio_test), ::startAudioTest)
            .apply { isEnabled = !display.busy }, space(top = 8))
    }

    private fun openSenderPage(next: Page) {
        detail = null
        if (navigation.selectedItemId == next.menuId) renderPage() else navigation.selectedItemId = next.menuId
    }

    private fun restartAudio(method: CallAudio.Setup.Method) = when (method) {
        CallAudio.Setup.Method.SHIZUKU -> setupShizukuAudio()
        CallAudio.Setup.Method.USB -> setupUsbAudio()
        else -> setupAudio(method = method)
    }

    private data class GuideTestDisplay(
        val phase: CallAudioCalibration.Phase,
        val route: CallAudioCalibration.Route?,
        val ready: Boolean,
        val reporting: Boolean
    )

    private fun renderGuideAudio() {
        if (detail != Detail.GUIDE) return
        if (step?.needsPstnAudio == true && !supportsPstnCallAudio()) {
            setGuideAction(R.string.s_ui_finish_guide, action = ::finishGuide)
            return
        }
        if (step == Step.AUDIO) {
            guideAudioStatus?.text = setupAudioError?.let(::getString)?.takeUnless { audioBusy } ?: audioTitle()
            if (!audioBusy && liveAudio() == CallAudio.Status.TWO_WAY) {
                setGuideAction(R.string.s_real_audio_title, action = ::openRealAudioTest)
                guideAction.addView(textButton(getString(R.string.s_ui_finish_guide), ::finishGuide), space(top = 8))
            } else {
                setGuideAction(R.string.s_setup_audio, canContinue = !audioBusy, action = ::openAudioSetup)
                guideAction.addView(textButton(getString(R.string.s_guide_skip_audio), ::finishGuide), space(top = 8))
            }
            return
        }
        val panel = guideTestPanel ?: return
        val calibration = RelayState.calibration
        val phase = calibration.phase
        val ready = !audioBusy && RelayState.current.connected && liveAudio() == CallAudio.Status.TWO_WAY && callSharingReady()
        val display = GuideTestDisplay(phase, calibration.route, ready, connectionReporting)
        if (shownGuideTest == display) return
        shownGuideTest = display
        panel.removeAllViews()
        calibrationMessage(phase, ready)?.let {
            panel.addView(body(getString(it)).apply {
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, space())
        }
        when (phase) {
            CallAudioCalibration.Phase.IDLE, CallAudioCalibration.Phase.UPDATE_RECEIVER ->
                setGuideAction(R.string.s_calibration_start, ready, ::armAudioCalibration)
            CallAudioCalibration.Phase.PASSED -> {
                setGuideAction(R.string.s_ui_finish_guide, action = ::finishGuide)
                guideAction.addView(textButton(getString(R.string.s_guide_audio_test_retry), ::armAudioCalibration), space(top = 8))
            }
            CallAudioCalibration.Phase.FAILED, CallAudioCalibration.Phase.AUDIO_UNAVAILABLE -> {
                if (connectionReporting) {
                    guideAction.removeAllViews()
                    guideAction.addView(reportUploadProgress(), space())
                } else {
                    setGuideAction(R.string.s_connection_report, action = ::sendConnectionReport)
                }
                guideAction.addView(textButton(getString(R.string.s_guide_audio_test_retry), ::armAudioCalibration)
                    .apply { isEnabled = ready }, space(top = 8))
            }
            else -> setGuideAction(R.string.s_real_audio_cancel, action = RelayService.Companion::cancelAudioCalibration)
        }
    }

    private fun calibrationMessage(phase: CallAudioCalibration.Phase, ready: Boolean) = when (phase) {
        CallAudioCalibration.Phase.IDLE -> if (ready) null else R.string.s_real_audio_setup
        CallAudioCalibration.Phase.WAITING -> R.string.s_real_audio_dial
        CallAudioCalibration.Phase.CONNECTING -> R.string.s_calibration_connecting
        CallAudioCalibration.Phase.LISTENING -> R.string.s_calibration_listen
        CallAudioCalibration.Phase.SPEAKING -> R.string.s_calibration_speak
        CallAudioCalibration.Phase.PASSED -> R.string.s_calibration_passed
        CallAudioCalibration.Phase.FAILED -> R.string.s_calibration_failed
        CallAudioCalibration.Phase.AUDIO_UNAVAILABLE -> R.string.s_calibration_audio_unavailable
        CallAudioCalibration.Phase.UPDATE_RECEIVER -> R.string.s_calibration_update_receiver
    }

    private fun addAudioMode(panel: LinearLayout, display: AudioDisplay) {
        val current = getString(if (display.normalCallMode) R.string.s_audio_mode_normal else R.string.s_audio_mode_auto)
        val mode = row().apply {
            addView(settingsRow(R.drawable.ic_call, getString(R.string.s_audio_mode), current,
                enabled = !display.busy, action = ::chooseAudioMode).view, LinearLayout.LayoutParams(0, -2, 1f))
            addView(headerButton(R.drawable.ic_sender_help, getString(R.string.s_audio_mode_help_label)) {
                ModalSheetBuilder(this@MainActivity).setTitle(R.string.s_audio_mode)
                    .setMessage(R.string.s_audio_mode_help).setPositiveButton(R.string.s_ui_help_done, null).show()
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
        }
        val card = stack().apply {
            addView(mode, space())
            if (!display.normalCallMode) {
                val normal = getString(R.string.s_audio_mode_normal)
                addView(body(getString(R.string.s_audio_mode_retry_normal, normal)).apply {
                    setTextColor(color(MaterialR.attr.colorOnSurface))
                    setPaddingRelative(dp(16), 0, dp(16), dp(12))
                }, space())
            }
        }
        panel.addView(surfaceCard(card), space(top = if (panel.childCount == 0) 0 else 12))
    }

    private fun chooseAudioMode() {
        val normal = CallAudio.Setup.normalCallMode(this)
        ModalSheetBuilder(this).setTitle(R.string.s_audio_mode)
            .setSingleChoiceItems(arrayOf(getString(R.string.s_audio_mode_auto), getString(R.string.s_audio_mode_normal)),
                if (normal) 1 else 0) { dialog, which ->
                CallAudio.Setup.setNormalCallMode(this, which == 1)
                dialog.dismiss()
                renderAudio()
            }
            .setNegativeButton(R.string.ez_cancel, null)
            .show()
    }

    private fun mediaLabel(preference: CallMediaPreference) = when (preference) {
        CallMediaPreference.HYBRID -> R.string.s_audio_media_hybrid
        CallMediaPreference.COC -> R.string.s_audio_media_coc
        CallMediaPreference.WIFI -> R.string.s_audio_media_wifi
        CallMediaPreference.GATT -> R.string.s_calibration_gatt
    }

    private fun audioModeLabel(normal: Boolean) =
        if (normal) R.string.s_audio_mode_normal else R.string.s_real_audio_redirect

    private fun audioSettingChip(viewId: Int, icon: Int, field: Int, label: Int, enabled: Boolean, action: () -> Unit) =
        Chip(ContextThemeWrapper(this, R.style.ThemeOverlay_ezcall_SenderSettingChip)).apply {
            id = viewId
            text = getString(label)
            contentDescription = "${getString(field)} · ${getString(label)}"
            setChipIconResource(icon)
            chipIconTint = textColors
            setEnsureMinTouchTargetSize(true)
            isEnabled = enabled
            shapeAppearanceModel = shapeAppearanceModel.toBuilder().setAllCornerSizes(dp(24).toFloat()).build()
            setOnClickListener { action() }
        }

    private fun <T> choosePreferredAudioValue(title: Int, preferred: Int, values: List<T>, current: T?,
                                              label: (T) -> Int, save: (T?) -> Unit) {
        val options = listOf(null) + values
        val preferredLabel = "${getString(R.string.s_calibration_saved)} · ${getString(preferred)}"
        ModalSheetBuilder(this).setTitle(title)
            .setSingleChoiceItems(options.map { value -> value?.let { getString(label(it)) } ?: preferredLabel }.toTypedArray(),
                options.indexOf(current).coerceAtLeast(0)) { dialog, index ->
                save(options[index])
                dialog.dismiss()
                renderAudio()
            }
            .setNegativeButton(R.string.ez_cancel, null)
            .show()
    }

    private fun chooseCalibratedMode(receiver: String, preferredNormal: Boolean) {
        val modes = RealCallAudioTest.Mode.entries.filter { it == RealCallAudioTest.Mode.NORMAL || supportsHandsetAudioIsolation() }
        val current = UplinkHealth.overrides(this, receiver)
        choosePreferredAudioValue(R.string.s_audio_mode, audioModeLabel(preferredNormal), modes, current.mode,
            { audioModeLabel(it == RealCallAudioTest.Mode.NORMAL) }) { mode ->
            UplinkHealth.saveOverrides(this, receiver, current.copy(mode = mode))
        }
    }

    private fun chooseCalibratedMedia(receiver: String, preferredMedia: CallMedia) {
        val current = UplinkHealth.overrides(this, receiver)
        choosePreferredAudioValue(R.string.s_audio_media, mediaLabel(CallMediaPreference.only(preferredMedia)),
            CallMediaPreference.entries, current.media, ::mediaLabel) { media ->
            UplinkHealth.saveOverrides(this, receiver, current.copy(media = media))
            RelayService.callMediaPreferenceChanged(receiver)
        }
    }

    private fun chooseCallMedia() {
        val choices = CallMediaPreference.entries
        ModalSheetBuilder(this).setTitle(R.string.s_audio_media)
            .setSingleChoiceItems(choices.map { getString(mediaLabel(it)) }.toTypedArray(),
                CallAudio.Setup.mediaPreference(this).ordinal) { dialog, which ->
                val preference = choices[which]
                CallAudio.Setup.setMediaPreference(this, preference)
                RelayService.callMediaPreferenceChanged()
                dialog.dismiss()
                renderAudio()
            }
            .setNegativeButton(R.string.ez_cancel, null)
            .show()
    }

    private fun callSharingReady() = Feature.CALLS.active(this) && Feature.CONTROL.active(this)

    private fun realAudioTestInstructions() = getString(R.string.s_calibration_help, getString(R.string.s_real_audio_dial))

    private fun openRealAudioTest() {
        saveStep(Step.CALL_TEST)
        if (detail == Detail.GUIDE) renderPage() else showDetail(Detail.GUIDE)
    }

    private fun armAudioCalibration() {
        if (runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(true)) {
            ModalSheetBuilder(this).setTitle(R.string.s_real_audio_title)
                .setMessage(R.string.s_real_audio_end_first).setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val receivers = RelayService.calibrationReceivers()
        if (receivers.size <= 1) {
            RelayService.armAudioCalibration(receivers.singleOrNull())
            return
        }
        val devices = pairedReceiverDevices(RelayState.current).associateBy { it.id }
        val names = receivers.map { id ->
            val suffix = id.takeLast(4)
            devices[id]?.name?.let { getString(R.string.s_paired_device_named, deviceLabel(it), suffix) }
                ?: getString(R.string.s_paired_device_number, suffix)
        }
        ModalSheetBuilder(this).setTitle(R.string.s_calibration_choose_receiver)
            .setItems(names.toTypedArray()) { _, index -> RelayService.armAudioCalibration(receivers[index]) }
            .setNegativeButton(R.string.ez_cancel, null).show()
    }

    private fun LinearLayout.addManualEchoConfirmation(test: TestCallReport) {
        if (test.canConfirmEchoManually) {
            addView(textButton(getString(R.string.s_test_confirm_echo), RelayService.Companion::confirmTestEchoManually),
                space(top = 8))
        }
    }

    private fun addConnectionReport(panel: LinearLayout) {
        val card = if (connectionReporting) surfaceCard(reportUploadProgress())
            else settingsGroup(settingsRow(R.drawable.ic_sender_audio_report, getString(R.string.s_connection_report),
                getString(R.string.s_shared_report_hint), action = ::sendConnectionReport))
        panel.addView(card, space(top = 16))
    }

    private fun reportUploadProgress() = row().apply {
        minimumHeight = dp(72)
        setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
        addView(spinner().apply { indicatorInset = 0 },
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(16) })
        addView(text(getString(R.string.s_connection_report_sending), R.style.TextAppearance_ezcall_TitleMedium).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun testConnection(receiverId: String) {
        if (ConnectionCheck.running) return
        val nearby = RelayService.hasBluetoothPermissions(this)
        val bluetooth = getSystemService(BluetoothManager::class.java).adapter
        val receiver = PairedReceivers(this).records().firstOrNull { it.id == receiverId }
        val blocked = when {
            !nearby -> LinkIssue.PERMISSION_DENIED
            bluetooth?.isEnabled != true -> LinkIssue.BLUETOOTH_OFF
            receiver == null -> LinkIssue.NOT_PAIRED
            receiver.paused -> LinkIssue.PAUSED
            !RelayState.current.running -> LinkIssue.RELAY_OFF
            else -> null
        }
        connectionTestReceiver = receiverId
        val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
        ConnectionCheck.start(applicationContext, "sender", nearby, blocked, { RelayService.connectionTestPing(it, receiverId) },
            RelayService.Companion::retryConnectionTest, authenticatedOnly = {
                RelayService.connectionTestLinks().firstOrNull { it.id == receiverId }?.supportsPingReply == false
            }, retryPing = firmware.retryDiagnosticPing,
            serviceRunning = { RelayState.current.running }) { renderLink(RelayState.current) }
    }

    private fun sendConnectionReport() {
        if (connectionReporting) return
        val preferences = getPreferences(Context.MODE_PRIVATE)
        if (preferences.getBoolean("shared_connection_report_upload_accepted", false)) {
            uploadReport()
            return
        }
        ModalSheetBuilder(this).setTitle(R.string.s_connection_report)
            .setMessage(R.string.s_shared_report_notice)
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.s_connection_report_acknowledge) { _, _ ->
                preferences.edit().putBoolean("shared_connection_report_upload_accepted", true).apply()
                uploadReport()
            }.show()
    }

    private fun uploadReport() {
        if (connectionReporting) return
        connectionReporting = true
        renderLink(RelayState.current)
        renderAudio()
        val context = applicationContext
        RelayService.collectDiagnosticReports { receivers ->
            val test = ConnectionCheck.latestReport(context)?.let { JSONObject(it.toString()) }
            Thread {
                val sent = runCatching { uploadConnectionReport(context, test, receivers) }.getOrDefault(false)
                runOnUiThread {
                    connectionReporting = false
                    if (isDestroyed) return@runOnUiThread
                    renderLink(RelayState.current)
                    renderAudio()
                    val message = if (sent) {
                        if (receivers.isEmpty()) R.string.s_shared_report_sent_sender_only else R.string.s_connection_report_sent
                    } else R.string.s_connection_report_send_failed
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }.start()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        renderAudio()
        if (detail == null && page == Page.CONNECTION && step == null && PairedReceivers.exists(this) &&
            RelayState.testCall?.inProgress != true &&
            getSystemService(AudioManager::class.java).mode == AudioManager.MODE_NORMAL &&
            (!hasPermission(permission.READ_PHONE_STATE) ||
                runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrNull() == false)) {
            support.remind(R.string.ez_support_prompt, R.string.ez_support_action, android.R.string.cancel, ::openSupport)
        }
    }

    private fun setupPermissionEnabled(setting: SetupPermission) = when (setting) {
        SetupPermission.NOTIFICATIONS -> relayNotificationsEnabled()
        SetupPermission.SCREEN_OFF -> batteryExempt()
    }

    private fun sharingPermissions() = SharingPermissions.missing(
        selectedSharing, includeNearby = false,
        includeNotifications = setupChanges[SetupPermission.NOTIFICATIONS] == true && Build.VERSION.SDK_INT >= 33 &&
            (!getPreferences(MODE_PRIVATE).getBoolean("askedNotification", false) ||
                shouldShowRequestPermissionRationale(permission.POST_NOTIFICATIONS)),
        sdkInt = Build.VERSION.SDK_INT,
        hasPermission = ::hasPermission
    )

    private fun applySharing(fromGuide: Boolean) {
        if (sharingRequestFromGuide != null) return
        val missing = sharingPermissions()
        setupNotApplied = false
        if (missing.isEmpty() && setupChanges.isEmpty() && selectedSharing.isEmpty()) {
            if (fromGuide) continueAfterSharing()
            return
        }
        sharingRequestFromGuide = fromGuide
        if (missing.isEmpty()) {
            finishSharingRequest()
            return
        }
        if (permission.POST_NOTIFICATIONS in missing) {
            setupSettingInFlight = SetupPermission.NOTIFICATIONS
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotification", true).apply()
        }
        requestPermissions(missing, SHARE)
        renderSharing()
    }

    private fun finishSharingRequest() {
        if (!Feature.CONTACTS.active(this) || !PairedReceivers.exists(this)) selectedSharing.remove(Feature.CONTACT_WRITE)
        val granted = SharingPermissions.granted(selectedSharing, Feature.CALLS.active(this), ::hasPermission)
        granted.forEach { it.allow(this, true) }
        selectedSharing.removeAll(granted)
        sharingDenied = selectedSharing.isNotEmpty()
        finishSetupSetting()
        applyNextSetupPermission()
    }

    private fun finishSetupSetting() {
        val setting = setupSettingInFlight ?: return
        setupSettingInFlight = null
        val requested = setupChanges.remove(setting) ?: return
        if (requested != setupPermissionEnabled(setting)) setupNotApplied = true
    }

    @Suppress("DEPRECATION")
    private fun applyNextSetupPermission() {
        val app = Uri.parse("package:$packageName")
        for (setting in SetupPermission.entries) {
            val enabled = setupChanges[setting] ?: continue
            if (enabled == setupPermissionEnabled(setting)) {
                setupChanges.remove(setting)
                continue
            }
            val intent = when (setting) {
                SetupPermission.NOTIFICATIONS -> relayNotificationSettings(enable = enabled)
                SetupPermission.SCREEN_OFF -> if (enabled) {
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
                } else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            }
            setupSettingInFlight = setting
            renderSharing()
            if (runCatching { startActivityForResult(intent, SHARING_SETTINGS) }.isSuccess) return
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
            if (runCatching { startActivityForResult(fallback, SHARING_SETTINGS) }.isSuccess) return
            finishSetupSetting()
        }
        val continueGuide = sharingRequestFromGuide == true && !sharingDenied && !setupNotApplied &&
            detail == Detail.GUIDE && step == Step.SHARING
        sharingRequestFromGuide = null
        refreshSharing()
        if (continueGuide) continueAfterSharing()
    }

    private fun continueAfterSharing() {
        moveTo(if (PairedReceivers.exists(this)) Step.AUDIO else Step.LINK)
    }

    private fun showConnectPort(usePort: (Int) -> Unit) {
        val input = TextInputEditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            minimumHeight = dp(48)
        }
        val field = TextInputLayout(this).apply {
            hint = getString(R.string.s_audio_port)
            addView(input, space())
        }
        val dialog = ModalSheetBuilder(this).setTitle(R.string.s_audio_enter_port)
            .setMessage(R.string.s_audio_port_help)
            .setView(field)
            .setNegativeButton(R.string.ez_cancel, null)
            .setNeutralButton(R.string.s_open_dev) { _, _ -> openDeveloperOptions() }
            .setPositiveButton(R.string.ez_continue, null)
            .show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val port = LocalAdb.parseConnectPort(input.text ?: "")
            if (port == null) field.error = getString(R.string.s_audio_port_invalid)
            else {
                dialog.dismiss()
                usePort(port)
            }
        }
    }

    private fun setupShizukuAudio() {
        if (audioBusy) return
        val error = runCatching {
            when {
                !Shizuku.pingBinder() -> R.string.s_audio_shizuku_start
                !ShizukuAudioLauncher.supported() -> R.string.s_audio_shizuku_unsupported
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> {
                    setupAudio(method = CallAudio.Setup.Method.SHIZUKU)
                    null
                }
                Shizuku.shouldShowRequestPermissionRationale() -> R.string.s_audio_shizuku_denied
                else -> {
                    Shizuku.requestPermission(SHIZUKU_AUDIO)
                    null
                }
            }
        }.getOrElse { R.string.s_audio_shizuku_start }
        if (error != null) shizukuNotice(error)
    }

    private fun shizukuNotice(message: Int) {
        val title = when (message) {
            R.string.s_audio_shizuku_denied -> R.string.s_ui_shizuku_denied_title
            R.string.s_audio_shizuku_unsupported -> R.string.s_ui_shizuku_unsupported_title
            else -> R.string.s_ui_shizuku_inactive_title
        }
        ModalSheetBuilder(this).setTitle(title).setMessage(message).setPositiveButton(R.string.s_ok, null).show()
    }

    private fun setupAudio(connectPort: Int? = null, method: CallAudio.Setup.Method = CallAudio.Setup.Method.WIRELESS) {
        if (audioBusy) return
        if (method == CallAudio.Setup.Method.WIRELESS && !LocalAdb.hasKey()) {
            alert(getString(R.string.s_wireless_first))
            return
        }
        audioBusy = true
        startingRoot = method == CallAudio.Setup.Method.ROOT
        rootGranted = false
        setupAudioError = null
        renderAudio()
        val context = applicationContext
        val enableAudio = detail != Detail.NETWORK_SETUP && supportsPstnCallAudio()
        Thread {
            val onRootGranted: (() -> Unit)? = if (method != CallAudio.Setup.Method.ROOT) null else ({
                runOnUiThread {
                    if (!isDestroyed && startingRoot) {
                        rootGranted = true
                        renderAudio()
                    }
                }
            })
            val result = runCatching { CallAudio.Setup.start(context, connectPort, method, enableAudio, onRootGranted) }
            runOnUiThread {
                audioBusy = false
                startingRoot = false
                rootGranted = false
                if (result.isSuccess) RelayState.refreshAudio?.invoke()
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { status ->
                    setupAudioReady = status
                }.onFailure {
                    setupAudioReady = null
                    setupAudioError = when {
                        method == CallAudio.Setup.Method.ROOT -> R.string.s_audio_root_failed
                        method == CallAudio.Setup.Method.SHIZUKU -> R.string.s_audio_shizuku_failed
                        else -> wirelessAudioSetupError(it, manualPort = connectPort != null)
                    }
                }
                renderAudio()
            }
        }.start()
    }

    private fun setupUsbAudio() {
        if (audioBusy) return
        val command = "adb -d shell \"set -o pipefail; content read --user ${Process.myUid() / 100_000} " +
            "--uri content://$packageName${AdbIdentity.AUTHORITY_SUFFIX}/usb | sh\""
        val request = CallAudio.Setup.requestUsb()
        val commandForDisplay = BidiFormatter.getInstance(resources.configuration.locales[0])
            .unicodeWrap(command, TextDirectionHeuristicsCompat.LTR)
        val dialog = ModalSheetBuilder(this)
            .setTitle(R.string.s_audio_usb)
            .setMessage(getString(R.string.s_audio_usb_steps, commandForDisplay))
            .setPositiveButton(R.string.s_audio_usb_copy, null)
            .setNegativeButton(R.string.ez_cancel, null)
            .setNeutralButton(R.string.s_open_dev) { _, _ -> openDeveloperOptions() }
            .show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("ADB", command))
        }
        cancelUsbSetup = {
            CallAudio.Setup.cancelUsb(request)
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            CallAudio.Setup.cancelUsb(request)
            cancelUsbSetup = null
        }
        audioBusy = true
        setupAudioError = null
        renderAudio()
        val context = applicationContext
        val enableAudio = detail != Detail.NETWORK_SETUP && supportsPstnCallAudio()
        Thread {
            val result = runCatching { CallAudio.Setup.awaitUsb(context, request, enableAudio) }
            runOnUiThread {
                audioBusy = false
                if (result.isSuccess) RelayState.refreshAudio?.invoke()
                if (isDestroyed) return@runOnUiThread
                if (dialog.isShowing) {
                    dialog.dismiss()
                    result.onSuccess { setupAudioReady = it }.onFailure { setupAudioError = R.string.s_audio_usb_failed }
                }
                renderAudio()
            }
        }.start()
    }

    private fun refreshSharing() {
        RelayState.refreshSharing?.invoke()
        renderSharing()
        renderAudio()
    }

    private fun ensureBluetooth() {
        if (relayStarting) return
        connectionIssue = null
        val needed = SharingPermissions.nearby(Build.VERSION.SDK_INT)
        if (needed.any { !hasPermission(it) }) {
            requestPermissions(needed, NEARBY)
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        when {
            adapter?.isEnabled == false -> {
                @Suppress("DEPRECATION")
                val requested = runCatching {
                    startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH)
                }
                if (requested.isFailure) {
                    addingReceiver = false
                    showLinkIssue(R.string.s_ui_bluetooth_off)
                    runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                }
            }
            adapter == null || adapter.bluetoothLeAdvertiser == null -> {
                addingReceiver = false
                showLinkIssue(R.string.s_no_advertising)
            }
            RelayState.current.running && !addingReceiver -> Unit
            else -> if (detail == Detail.GUIDE) startRelay() else requestNotificationsThenStart()
        }
    }

    private fun requestNotificationsThenStart() {
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(permission.POST_NOTIFICATIONS) &&
            !getPreferences(MODE_PRIVATE).getBoolean("askedNotification", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotification", true).apply()
            requestPermissions(arrayOf(permission.POST_NOTIFICATIONS), NOTICE)
        } else startRelay()
    }

    private fun startWirelessPairing() {
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(permission.POST_NOTIFICATIONS)) {
            requestPermissions(arrayOf(permission.POST_NOTIFICATIONS), WIRELESS_NOTICE)
            return
        }
        if (WirelessPairing.begin(this)) openDeveloperOptions()
        else appSettings(getString(R.string.s_wireless_notice_help))
    }

    private fun openDeveloperOptions() {
        if (runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }.isFailure) {
            alert(getString(R.string.s_wireless_open_help))
        }
    }

    private fun startRelay(restore: Boolean = false) {
        if (relayStarting) return
        val action = when {
            restore -> null
            addingReceiver -> RelayService.ACTION_ADD_RECEIVER
            else -> RelayService.ACTION_START
        }
        if (!restore) addingReceiver = false
        if (runCatching { startForegroundService(Intent(this, RelayService::class.java).setAction(action)) }.isFailure) {
            showLinkIssue(R.string.s_relay_start_again)
        } else {
            if (RelayState.current.running) return
            relayStarting = true
            relayBeforeStart = RelayState.current
            toolbar.postDelayed(startTimeout, 8_000)
            renderLink(RelayState.current)
            renderGuideAudio()
        }
    }

    private fun showLinkIssue(message: Int) {
        connectionIssue = message
        renderLink(RelayState.current)
        renderGuideAudio()
    }

    @Deprecated("Deprecated in Android framework")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ENABLE_BLUETOOTH) {
            if (resultCode == RESULT_OK) ensureBluetooth()
            else {
                addingReceiver = false
                showLinkIssue(R.string.s_ui_bluetooth_off)
            }
        }
        if (requestCode == SHARING_SETTINGS && sharingRequestFromGuide != null) {
            finishSetupSetting()
            applyNextSetupPermission()
        }
    }

    private fun chooseDefaultSim() {
        if (!hasPermission(permission.READ_PHONE_STATE)) {
            requestPermissions(arrayOf(permission.READ_PHONE_STATE), SIM_PERMISSION)
            return
        }
        val sim = SenderSim(this)
        val lines = sim.routes.lines
        val choices = listOf(getString(R.string.ez_sim_system)) + lines.map(SimLine::label)
        val selected = if (sim.configured == null) 0 else lines.indexOfFirst { it.id == sim.configured }.let { if (it < 0) -1 else it + 1 }
        val title = if (sim.routes.needsSystemCallSim) R.string.s_default_sms_sim else R.string.ez_sim_default
        ModalSheetBuilder(this).setTitle(title)
            .setSingleChoiceItems(choices.toTypedArray(), selected) { dialog, which ->
                sim.setDefault(lines.getOrNull(which - 1)?.id)
                dialog.dismiss()
                renderSharing()
                RelayState.refreshSharing?.invoke()
            }.setNegativeButton(R.string.ez_cancel, null).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        when (requestCode) {
            NEARBY -> {
                if (permissions.isNotEmpty() && permissions.all { hasPermission(it) }) ensureBluetooth()
                else {
                    addingReceiver = false
                    showLinkIssue(R.string.s_nearby_pair)
                    appSettings(getString(R.string.s_nearby_pair))
                }
            }
            NOTICE -> startRelay()
            WIRELESS_NOTICE -> {
                if (hasPermission(permission.POST_NOTIFICATIONS)) startWirelessPairing()
                else appSettings(getString(R.string.s_wireless_allow_notice))
            }
            SHARE -> if (sharingRequestFromGuide != null) finishSharingRequest()
            SIM_PERMISSION -> if (hasPermission(permission.READ_PHONE_STATE)) chooseDefaultSim()
            TOOLS_PERMISSION -> {
                refreshPhoneToolsPermissions()
                if (missingPhoneToolsPermissions().isNotEmpty()) appSettings(getString(R.string.s_tools_permissions_detail))
            }
        }
    }

    private fun missingPhoneToolsPermissions() = buildList {
        add(permission.READ_PHONE_STATE)
        if (SenderPhoneTools.allowed(this@MainActivity, SenderPhoneTools.PHONE)) add(permission.CALL_PHONE)
    }.filterNot(::hasPermission).toTypedArray()

    private fun refreshPhoneToolsPermissions() {
        renderSharing()
        RelayState.refreshSharing?.invoke()
    }

    private fun alert(message: String) {
        ModalSheetBuilder(this).setMessage(message).setPositiveButton(getString(R.string.s_ok), null).show()
    }

    private fun appSettings(message: String) {
        ModalSheetBuilder(this).setMessage(message).setNegativeButton(getString(R.string.ez_close), null)
            .setPositiveButton(getString(R.string.ez_settings)) { _, _ ->
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }.show()
    }

    private fun qrView(value: String) = ImageView(this).apply {
        contentDescription = getString(R.string.s_qr_label)
        setImageBitmap(qrBitmap(value))
        adjustViewBounds = true
        maxWidth = dp(256)
        maxHeight = dp(256)
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = rounded(Color.WHITE, 22)
        clipToOutline = true
        foreground = rounded(Color.TRANSPARENT, 22).apply {
            setStroke(dp(1), getColor(R.color.sender_qr_border))
        }
    }

    private fun qrBitmap(value: String): Bitmap {
        if (value == qrValue) qrImage?.let { return it }
        val logo = BitmapFactory.decodeResource(resources, R.drawable.sender_header_brand)
        val brandPixels = IntArray(logo.width * logo.height)
        logo.getPixels(brandPixels, 0, logo.width, 0, 0, logo.width, logo.height)
        val size = dp(256)
        val code = SenderPairingCode(value, size, brandPixels, logo.width)
        return Bitmap.createBitmap(code.pixels, size, size, Bitmap.Config.ARGB_8888).also {
            it.density = resources.displayMetrics.densityDpi
            qrValue = value
            qrImage = it
        }
    }


    private enum class Page(val menuId: Int, val title: Int, val icon: Int) {
        CONNECTION(R.id.sender_nav_connection, R.string.s_connection, R.drawable.ic_link),
        SHARING(R.id.sender_nav_sharing, R.string.s_ui_sharing_tab, R.drawable.ic_devices),
        AUDIO(R.id.sender_nav_audio, R.string.s_ui_audio_tab, R.drawable.ic_headset)
    }

    private enum class Detail(val title: Int) {
        WELCOME(R.string.s_ui_welcome_title),
        GUIDE(R.string.s_guide),
        SETTINGS(R.string.ez_settings),
        SETTINGS_AUDIO(R.string.s_call_audio),
        NOTIFICATIONS(R.string.s_relay_notifications),
        BATTERY(R.string.s_battery_action),
        REPORT(R.string.s_test_report),
        NETWORK_SETUP(R.string.s_sender_network_setup),
        AUDIO_SETUP(R.string.s_ui_audio_setup_methods)
    }

    private val TestCallReport.inProgress get() = when (stage) {
        TestCallReport.Stage.STARTING, TestCallReport.Stage.RINGING, TestCallReport.Stage.AUDIO,
        TestCallReport.Stage.RECONNECTING -> true
        else -> false
    }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }

    private fun sectionTitle(value: String, appearance: Int) =
        text(value, appearance).apply { ViewCompat.setAccessibilityHeading(this, true) }

    private fun groupLabel(label: Int) = sectionTitle(getString(label), R.style.TextAppearance_ezcall_LabelLarge)
        .apply { setTextColor(color(MaterialR.attr.colorOnSurfaceVariant)) }

    private fun artwork(resource: Int) = ImageView(this).apply {
        setImageResource(resource)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun welcomeBrandLockup() = row().apply {
        addView(artwork(R.drawable.sender_welcome_brand), LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(text(getString(R.string.ez_brand), R.style.TextAppearance_ezcall_SenderWordmark, Color.WHITE),
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
    }

    private fun toolbarSenderMark() = FrameLayout(this).apply {
        contentDescription = "${getString(R.string.ez_brand)} ${getString(R.string.s_sender)}"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(artwork(R.drawable.sender_header_brand), FrameLayout.LayoutParams(dp(38), dp(38), Gravity.LEFT or Gravity.TOP))
        addView(text("S", R.style.TextAppearance_ezcall_LabelSmall, color(MaterialR.attr.colorOnPrimaryContainer)).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            background = rounded(color(MaterialR.attr.colorPrimaryContainer), 10).apply {
                setStroke(dp(1), color(MaterialR.attr.colorSurface))
            }
        }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.RIGHT or Gravity.BOTTOM))
    }

    private fun headerButton(icon: Int, label: String, filled: Boolean = false, action: () -> Unit) =
        MaterialButton(this, null, if (filled) MaterialR.attr.materialIconButtonFilledTonalStyle
            else MaterialR.attr.materialIconButtonStyle).apply {
            setIconResource(icon)
            contentDescription = label
            tooltipText = label
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setOnClickListener { action() }
        }

    private fun centered(top: Int) = LinearLayout.LayoutParams(-2, -2).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        topMargin = dp(top)
    }

    private fun secondaryText(value: String) = text(value, R.style.TextAppearance_ezcall_BodyLarge,
        color(MaterialR.attr.colorOnSurfaceVariant))

    private fun body(value: String) = text(value, R.style.TextAppearance_ezcall_BodyMedium,
        color(MaterialR.attr.colorOnSurfaceVariant))

    private fun surfaceCard(content: View, accent: Boolean = false) =
        MaterialCardView(this, null, MaterialR.attr.materialCardViewFilledStyle).apply {
            radius = dp(20).toFloat()
            if (accent) setCardBackgroundColor(color(MaterialR.attr.colorPrimaryContainer))
            addView(content)
        }

    private fun divider(inset: Int = 16) = MaterialDivider(this).apply {
        dividerColor = color(MaterialR.attr.colorOutlineVariant)
        dividerInsetStart = dp(inset)
        dividerInsetEnd = dp(inset)
    }

    private fun spinner() = CircularProgressIndicator(this).apply {
        indicatorSize = dp(28)
        trackThickness = dp(3)
        isIndeterminate = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun actionButton(label: String, action: () -> Unit) = button(MaterialButton(this), label, action)

    private fun outlineButton(label: String, action: () -> Unit) = button(
        MaterialButton(this, null, MaterialR.attr.materialButtonOutlinedStyle), label, action
    )

    private fun tonalButton(label: String, action: () -> Unit) = button(
        MaterialButton(this, null, MaterialR.attr.materialButtonTonalStyle), label, action
    )

    private fun textButton(label: String, action: () -> Unit) = button(
        MaterialButton(ContextThemeWrapper(this, R.style.ThemeOverlay_ezcall_TextButton)), label, action
    )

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

    private data class SettingsRow(val view: LinearLayout, val detail: MaterialTextView)

    private fun settingsRow(icon: Int, title: String, detail: String, enabled: Boolean = true, action: () -> Unit): SettingsRow =
        statusRow(icon, title, detail, tileIcon = false).apply {
            view.isEnabled = enabled
            view.isFocusable = true
            view.setBackgroundResource(selectableBackground())
            view.setOnClickListener { action() }
            view.addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_sender_chevron)
                imageTintList = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurfaceVariant))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        }

    private fun settingsGroup(vararg rows: SettingsRow) = surfaceCard(stack().apply {
        for (item in rows) {
            if (isNotEmpty()) addView(divider(), space())
            addView(item.view, space())
        }
    })

    private fun statusRow(icon: Int, title: String, detail: String, tileIcon: Boolean = true): SettingsRow {
        val description = body(detail)
        val view = row().apply {
            minimumHeight = dp(72)
            setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
            ViewCompat.setScreenReaderFocusable(this, true)
            if (!largeText) {
                val size = dp(if (tileIcon) 44 else 24)
                val leadingIcon = if (tileIcon) iconTile(icon) else artwork(icon).apply { setImageDrawable(tinted(icon)) }
                addView(leadingIcon, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(16) })
            }
            addView(stack().apply {
                addView(text(title, R.style.TextAppearance_ezcall_TitleMedium))
                addView(description, space(top = 2))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return SettingsRow(view, description)
    }

    private fun selectableBackground(attribute: Int = android.R.attr.selectableItemBackground): Int {
        val highlight = android.util.TypedValue()
        theme.resolveAttribute(attribute, highlight, true)
        return highlight.resourceId
    }

    private fun tinted(icon: Int) = AppCompatResources.getDrawable(this, icon)?.mutate()
        ?.apply { setTint(color(MaterialR.attr.colorOnSurfaceVariant)) }

    private fun stack() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun space(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun text(label: String, appearance: Int, ink: Int = color(MaterialR.attr.colorOnSurface)) =
        MaterialTextView(this).apply {
            text = label
            setTextAppearance(appearance)
            setTextColor(ink)
        }

    private fun color(attribute: Int) = MaterialColors.getColor(this, attribute, javaClass.simpleName)

    private fun rounded(fill: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }

    private fun iconTile(icon: Int, size: Int = 44) = ImageView(this).apply {
        val inset = dp((size - 22) / 2)
        setPadding(inset, inset, inset, inset)
        setImageResource(icon)
        background = rounded(color(MaterialR.attr.colorSecondaryContainer), size / 2)
        imageTintList = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val largeText get() = resources.configuration.fontScale >= 1.5f

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val NEARBY = 1
        const val NOTICE = 2
        const val SHARE = 3
        const val ENABLE_BLUETOOTH = 4
        const val WIRELESS_NOTICE = 5
        const val SHIZUKU_AUDIO = 6
        const val SHARING_SETTINGS = 7
        const val SIM_PERMISSION = 8
        const val TOOLS_PERMISSION = 19
    }
}

internal fun wirelessAudioSetupError(error: Throwable, manualPort: Boolean): Int = when {
    error is LocalAdb.PortNotFound -> R.string.s_audio_port_missing
    error is AdbIdentity.Unverified -> R.string.s_audio_unverified
    error is CallAudio.Setup.ComponentNotReady -> R.string.s_audio_component_failed
    manualPort && (error is LocalAdb.ConnectFailed || error is InterruptedException) -> R.string.s_audio_port_help
    else -> R.string.s_audio_failure
}
