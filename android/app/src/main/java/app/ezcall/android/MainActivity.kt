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
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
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
import android.widget.Toast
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
import app.ezcall.android.AudioSetupDiagnostics.ShizukuIssue
import java.text.DateFormat
import java.util.Date

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {
    private lateinit var appUpdates: UpdatePrompt
    private lateinit var support: Support
    private lateinit var screen: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var toolbarHome: View
    private lateinit var reportBadge: FrameLayout
    private lateinit var homeReportSlot: FrameLayout
    private lateinit var detailReportSlot: FrameLayout
    private lateinit var guideReportSlot: FrameLayout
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
    private var otherMethods = false
    // Background jobs live in SenderTasks so a recreated Activity keeps their progress and result.
    private val startingRoot get() = audioBusy && SenderTasks.audioSetupRun?.method == CallAudio.Setup.Method.ROOT
    private val rootGranted get() = SenderTasks.audioSetupRun?.rootGranted == true
    private val audioSetupFromGuide get() = audioSetupParent == Detail.GUIDE
    private var connectionPanel: LinearLayout? = null
    private var linkHealth: LinearLayout? = null
    private var healthRows: PezhvakPanel? = null
    private var linkResult: Pair<String?, List<Pezhvak>>? = null
    private var sharingPanel: LinearLayout? = null
    private var guideTestPanel: LinearLayout? = null
    private var guideAudioStatus: MaterialTextView? = null
    private var audioPanel: LinearLayout? = null
    private var settingsNotifications: SettingsRow? = null
    private var permissionStatus: MaterialTextView? = null
    private var routeRow: SettingsRow? = null
    private var settingsBattery: SettingsRow? = null
    private var shownAudio: AudioDisplay? = null
    private var shownGuideTest: GuideTestDisplay? = null
    private var calibrationPanel = false
    private var connectionIssue: Int? = null
    private var relayStarting = false
    private var relayBeforeStart: RelayState? = null
    private val recordingStore by lazy { RecordingStore.get(applicationContext) }
    private var recordingPlayer: MediaPlayer? = null
    private var recordingSource: MediaDataSource? = null
    private var playingRecordingId: String? = null
    private val recordingListener: () -> Unit = {
        if (RelayState.recordingAvailableCallId != null || RelayState.recordingCallId != null) stopRecordingPlayback()
        if (!isDestroyed && detail == null && page == Page.RECORDINGS) renderPage()
    }
    private val recordingStoreListener: () -> Unit = {
        runOnUiThread { recordingListener() }
    }
    private val startTimeout = Runnable {
        if (relayStarting) {
            relayStarting = false
            relayBeforeStart = null
            connectionIssue = R.string.s_relay_start_again
            renderLink(RelayState.current)
            renderGuideAudio()
        }
    }
    private val audioBusy get() = SenderTasks.audioSetup.running
    private val smsAccessGrantInFlight get() = SenderTasks.smsDeletion.running || SenderTasks.smsRead.running
    private val connectionReporting get() = SenderTasks.connectionReport.running
    private val taskListener: () -> Unit = {
        if (!isDestroyed) {
            showTaskOutcomes()
            renderSharing()
            renderLink(RelayState.current)
            renderAudio()
        }
    }
    private var connectionTestReceiver: String? = null
    private var pendingForgetReceiver: String? = null
    internal var uploadConnectionReport = ConnectionReport::upload
    private var cancelUsbSetup: (() -> Unit)? = null
    private val shizukuConnected = Shizuku.OnBinderReceivedListener { refreshShizuku() }
    private val shizukuDisconnected = Shizuku.OnBinderDeadListener { refreshShizuku() }

    private fun refreshShizuku() {
        if (isDestroyed || isFinishing || audioPanel == null) return
        shownAudio = null
        renderAudio()
    }

    private val shizukuPermission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == SHIZUKU_AUDIO && !isDestroyed) {
            if (result == PackageManager.PERMISSION_GRANTED) setupShizukuAudio()
            else {
                AudioSetupDiagnostics.shizukuAttempt(this, ShizukuIssue.DENIED)
                shizukuNotice(R.string.s_audio_shizuku_denied)
            }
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
    private var plainQr = false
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
        otherMethods = savedInstanceState?.getBoolean("otherMethods") == true
        calibrationPanel = savedInstanceState?.getBoolean("calibrationPanel") == true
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
        if (modem && savedInstanceState == null && !PairedReceivers.exists(this)) {
            page = Page.SHARING
            detail = null
        }
        audioSetupParent = savedInstanceState?.getString("audioSetupParent")?.let { saved ->
            Detail.entries.firstOrNull { it.name == saved }
        }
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
        reportBadge = FrameLayout(this)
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
            homeReportSlot = FrameLayout(this@MainActivity)
            addView(homeReportSlot, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(headerButton(R.drawable.ic_settings, getString(R.string.ez_settings)) {
                showDetail(Detail.SETTINGS)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        toolbar.addView(toolbarHome, Toolbar.LayoutParams(-1, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        guideHeader = FrameLayout(this).apply {
            minimumHeight = dp(64)
            addView(text(getString(R.string.s_guide), R.style.TextAppearance_ezcall_TitleMedium).apply {
                gravity = Gravity.CENTER
                ViewCompat.setAccessibilityHeading(this, true)
                setPaddingRelative(dp(62), dp(12), dp(116), dp(12))
            }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            addView(headerButton(R.drawable.ic_sender_back, "", action = ::navigateBack),
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
                    .apply { marginStart = dp(10) })
            guideReportSlot = FrameLayout(this@MainActivity)
            addView(guideReportSlot, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { marginEnd = dp(64) })
            guideHelp = headerButton(R.drawable.ic_sender_help, "") { step?.let(::showGuideHelp) }
            addView(guideHelp, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
                .apply { marginEnd = dp(16) })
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
        column.addView(row().apply {
            addView(toolbar, LinearLayout.LayoutParams(0, -2, 1f))
            detailReportSlot = FrameLayout(this@MainActivity)
            addView(detailReportSlot, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(16) })
        }, space())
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
            detail == null && page == Page.AUDIO && calibrationPanel && !RelayState.calibration.running &&
                RelayState.calibration.phase != CallAudioCalibration.Phase.WAITING -> closeTestPanel()
            pendingForgetReceiver != null -> showForgetReceiverConfirmation(null)
            detail == null && page == Page.CONNECTION && RelayState.current.qr != null -> cancelPairing()
            detail == Detail.WELCOME -> skipSetup()
            detail == Detail.AUDIO_SETUP || detail == Detail.NETWORK_SETUP -> {
                val parent = audioSetupParent
                audioSetupParent = null
                showDetail(parent)
            }
            detail in setOf(Detail.ADVANCED, Detail.SETTINGS_AUDIO, Detail.NOTIFICATIONS, Detail.BATTERY) -> showDetail(Detail.SETTINGS)
            detail == Detail.GUIDE && step == Step.AUDIO -> moveTo(Step.SHARING)
            detail == Detail.GUIDE && step == Step.CALL_TEST -> moveTo(Step.AUDIO)
            detail == Detail.GUIDE -> closeGuide()
            detail != null -> showDetail(null)
            else -> navigation.selectedItemId = Page.CONNECTION.menuId
        }
    }

    private fun showDetail(next: Detail?) {
        otherMethods = false
        detail = next
        renderPage()
    }

    private fun openAudioSetup() {
        audioSetupParent = detail
        // Root is only tried when the user picks it, so opening the chooser never triggers a superuser prompt.
        showDetail(Detail.AUDIO_SETUP)
    }

    private val shortScreen get() = resources.configuration.screenHeightDp < 480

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
        if (!shortScreen) content.addView(artwork(R.drawable.sender_welcome_art).apply {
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

    private fun renderRecordings() {
        screenHeading(R.string.s_recordings, R.string.s_recordings_detail)
        (RelayState.recordingCallId ?: RelayState.recordingAvailableCallId)?.let { id ->
            val active = RelayState.recordingCallId == id
            content.addView(textButton(getString(if (active) R.string.s_recording_finish else R.string.s_native_record)) {
                stopRecordingPlayback()
                changeRecording(this, id, active)
            }, space(top = 8))
        }
        RelayState.recordingMessage?.let { content.addView(body(it), space(top = 8)) }
        val permissions = PairedReceivers(this)
        for (device in pairedReceiverDevices(RelayState.current).filterNot { it.paused }) {
            val label = vpnDeviceLabel(device)
            val allowed = permissions.sharesRecordings(device.id)
            content.addView(surfaceCard(sharingToggle(getString(R.string.s_recording_grant, label),
                getString(R.string.s_recording_grant_detail), enabled = true, checked = allowed) { grant ->
                permissions.shareRecordings(device.id, grant)
                RelayService.recordingsPermissionChanged(device.id)
            }), space(top = 8))
        }
        val entries = recordingStore.list()
        if (entries.isEmpty()) {
            content.addView(body(getString(R.string.s_recordings_empty)), space(top = 8))
            return
        }
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        entries.forEach { meta ->
            val playing = playingRecordingId == meta.id
            val detail = listOf(
                dateFormat.format(Date(meta.startedAt)),
                formatRecordingDuration(meta.durationMs),
                android.text.format.Formatter.formatShortFileSize(this, meta.bytes),
                getString(if (playing) R.string.s_recording_playing else R.string.s_recording_tap_to_play),
            ).joinToString(" · ")
            val actions = row().apply {
                addView(textButton(getString(if (playing) R.string.s_recording_stop else R.string.s_recording_play)) {
                    toggleRecordingPlayback(meta)
                })
                addView(textButton(getString(R.string.s_recording_delete)) { confirmDeleteRecording(meta) })
            }
            val card = surfaceCard(stack().apply {
                addView(settingsRow(R.drawable.ic_recordings, meta.label(getString(R.string.s_native_unknown)), detail) { toggleRecordingPlayback(meta) }.view)
                addView(actions, space(top = 2))
            })
            content.addView(card, space(top = 12))
        }
    }

    private fun toggleRecordingPlayback(meta: RecordingMeta) {
        if (RelayState.recordingAvailableCallId != null || RelayState.recordingCallId != null) {
            stopRecordingPlayback()
            Toast.makeText(this, R.string.s_recording_wait, Toast.LENGTH_SHORT).show()
            return
        }
        if (playingRecordingId == meta.id) {
            stopRecordingPlayback()
            renderPage()
            return
        }
        stopRecordingPlayback()
        val player = MediaPlayer()
        val source = recordingStore.dataSource(meta.id)
        recordingPlayer = player
        recordingSource = source
        try {
            player.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            player.setDataSource(source)
            player.setOnPreparedListener {
                if (recordingPlayer === player) {
                    playingRecordingId = meta.id
                    runCatching { player.start() }
                    if (!isDestroyed) renderPage()
                }
            }
            player.setOnCompletionListener {
                if (recordingPlayer === player) {
                    stopRecordingPlayback()
                    if (!isDestroyed) renderPage()
                }
            }
            player.setOnErrorListener { _, _, _ ->
                if (recordingPlayer === player) {
                    stopRecordingPlayback()
                    if (!isDestroyed) {
                        Toast.makeText(this, R.string.s_recording_play_failed, Toast.LENGTH_SHORT).show()
                        renderPage()
                    }
                }
                true
            }
            player.prepareAsync()
        } catch (_: Throwable) {
            stopRecordingPlayback()
            Toast.makeText(this, R.string.s_recording_play_failed, Toast.LENGTH_SHORT).show()
            renderPage()
        }
    }

    private fun stopRecordingPlayback() {
        playingRecordingId = null
        val player = recordingPlayer
        recordingPlayer = null
        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
        val source = recordingSource
        recordingSource = null
        runCatching { source?.close() }
    }

    private fun confirmDeleteRecording(meta: RecordingMeta) {
        ModalSheetBuilder(this).setTitle(R.string.s_recording_delete_title)
            .setMessage(R.string.s_recording_delete_detail)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.s_recording_delete) { _, _ ->
                if (playingRecordingId == meta.id) stopRecordingPlayback()
                recordingStore.delete(meta.id)
                if (!isDestroyed) renderPage()
            }.show()
    }

    private fun formatRecordingDuration(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000).coerceAtLeast(1)
        val hours = totalSeconds / 3600
        val minutes = totalSeconds % 3600 / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(java.util.Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    private fun renderPage() {
        pendingForgetReceiver = null
        connectionPanel = null
        linkHealth = null
        healthRows = null
        sharingPanel = null
        guideTestPanel = null
        guideAudioStatus = null
        audioPanel = null
        settingsNotifications = null
        settingsBattery = null
        routeRow = null
        shownAudio = null
        shownGuideTest = null
        permissionStatus = null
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
        detailReportSlot.visibility = if (detail != null && !guide && !welcome) View.VISIBLE else View.GONE
        (reportBadge.parent as? android.view.ViewGroup)?.removeView(reportBadge)
        when {
            guide -> guideReportSlot.addView(reportBadge)
            detail == null -> homeReportSlot.addView(reportBadge)
            !welcome -> detailReportSlot.addView(reportBadge)
        }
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
            Detail.ADVANCED -> audioPanel = stack().also { content.addView(it, space()) }
            Detail.NOTIFICATIONS -> renderPermissionPage(R.drawable.ic_notifications, R.string.s_relay_notifications,
                R.string.s_notifications_in_status, ::openRelayNotifications)
            Detail.BATTERY -> renderBatteryPage()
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
                    sharingPanel = stack().also { content.addView(it, space(top = 8)) }
                }
                Page.AUDIO -> renderAudioPage()
                Page.RECORDINGS -> renderRecordings()
            }
        }
        scroll.scrollTo(0, 0)
        renderSharing()
        renderLink(RelayState.current)
        renderAudio()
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
        outState.putBoolean("otherMethods", otherMethods)
        outState.putBoolean("calibrationPanel", calibrationPanel)
        outState.putString("connectionTestReceiver", connectionTestReceiver)
        outState.putInt("page", page.ordinal)
        detail?.let { outState.putString("detail", it.name) }
        outState.putBoolean("guideFromSettings", guideFromSettings)
        audioSetupParent?.let { outState.putString("audioSetupParent", it.name) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (modem) guestVpn.watch(true)
        runCatching { SenderSmsOutbox(this).arm() }
        RelayState.listener = ::render
        RelayState.callAudioListeners.add(callAudioNavigation)
        RelayState.recordingListeners.add(recordingListener)
        RecordingStore.addListener(recordingStoreListener)
        SenderTasks.listeners.add(taskListener)
        Shizuku.addBinderReceivedListener(shizukuConnected)
        Shizuku.addBinderDeadListener(shizukuDisconnected)
        showTaskOutcomes()
        val state = RelayState.current
        render(state)
        if (!addingReceiver && !state.running && state.detail == null && PairedReceivers.exists(this) &&
            RelayService.hasBluetoothPermissions(this)) startRelay(restore = true)
    }

    private val requestPhoneRole = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        RelayState.refreshSharing?.invoke()
        renderSharing()
        if (SenderInCallService.roleHeld(this)) ensureCallAlerts()
    }

    private fun callNotificationsAllowed() = Build.VERSION.SDK_INT < 33 || hasPermission(permission.POST_NOTIFICATIONS)

    private fun fullScreenCallsAllowed() = Build.VERSION.SDK_INT < 34 ||
        getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    // As the phone app, EZcall shows incoming calls itself: it needs notifications and, from Android 14, full-screen access.
    private fun ensureCallAlerts() {
        if (!callNotificationsAllowed()) {
            val preferences = getPreferences(MODE_PRIVATE)
            if (!preferences.getBoolean("askedNotification", false) ||
                shouldShowRequestPermissionRationale(permission.POST_NOTIFICATIONS)) {
                preferences.edit().putBoolean("askedNotification", true).apply()
                requestPermissions(arrayOf(permission.POST_NOTIFICATIONS), CALL_NOTICE)
            } else {
                ModalSheetBuilder(this).setTitle(R.string.s_call_alerts_title)
                    .setMessage(R.string.s_call_notifications_needed)
                    .setNegativeButton(R.string.s_not_now, null)
                    .setPositiveButton(R.string.ez_settings) { _, _ ->
                        runCatching {
                            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                        }
                    }.show()
            }
            return
        }
        if (!fullScreenCallsAllowed()) {
            ModalSheetBuilder(this).setTitle(R.string.s_call_alerts_title)
                .setMessage(R.string.s_full_screen_calls_needed)
                .setNegativeButton(R.string.s_not_now, null)
                .setPositiveButton(R.string.ez_settings) { _, _ ->
                    val app = Uri.parse("package:$packageName")
                    if (runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)) }.isFailure) {
                        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)) }
                    }
                }.show()
        }
    }

    override fun onResume() {
        super.onResume()
        shownAudio = null
        // Android can grant a previously denied SMS permission from the app settings screen.
        if (sharingRequestFromGuide == null && sharingDenied && detail != Detail.GUIDE &&
            Feature.SEND_SMS in selectedSharing && hasPermission(permission.SEND_SMS)) {
            Feature.SEND_SMS.allow(this, true)
            selectedSharing.remove(Feature.SEND_SMS)
            sharingDenied = selectedSharing.isNotEmpty()
        }
        RelayState.refreshSharing?.invoke()
        renderSharing()
        lastState = null
        render(RelayState.current)
        RelayService.refreshLocalHotspotPermission()
        ensureLocalHotspotPermissionPrompt()
    }

    override fun onStop() {
        modelDownload?.dismiss()
        modelDownload = null
        stopReconnectSpin()
        if (RelayState.listener == ::render) RelayState.listener = null
        RelayState.callAudioListeners.remove(callAudioNavigation)
        RelayState.recordingListeners.remove(recordingListener)
        RecordingStore.removeListener(recordingStoreListener)
        stopRecordingPlayback()
        SenderTasks.listeners.remove(taskListener)
        Shizuku.removeBinderReceivedListener(shizukuConnected)
        Shizuku.removeBinderDeadListener(shizukuDisconnected)
        if (modem) guestVpn.watch(false)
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
        if (sharingPanel != null && lastState?.receivers != state.receivers) renderSharing()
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
        if (changed) renderLink(state)
        else updateLinkHealth(state)
        ensureLocalHotspotPermissionPrompt()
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
        if (reportBadge.childCount == 0 || reportBadge.tag != connectionReporting) {
            reportBadge.tag = connectionReporting
            reportBadge.removeAllViews()
            if (connectionReporting) {
                reportBadge.addView(spinner().apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    contentDescription = getString(R.string.s_connection_report_sending)
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            } else {
                reportBadge.addView(headerButton(R.drawable.ic_sender_bug, getString(R.string.s_connection_report),
                    action = ::sendConnectionReport), FrameLayout.LayoutParams(-1, -1))
            }
        }
        showPairingWindow(state.qr != null && connectionPanel != null)
        val panel = connectionPanel ?: return
        linkHealth = null
        healthRows = null
        val inGuide = detail == Detail.GUIDE
        val paired = PairedReceivers.exists(this)
        val qr = state.qr
        if (!inGuide) back.isEnabled = qr != null || pendingForgetReceiver != null
        if (qr == null) {
            plainQr = false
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
            bluetoothOff && state.detail == null -> R.string.s_waiting_receiver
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
                bluetoothOff && state.detail == null -> getString(R.string.s_bluetooth_local_reconnect)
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
        } else if (inGuide && !shortScreen) {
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
            if (paired) {
                val health = stack().apply { setPaddingRelative(dp(16), dp(16), dp(16), dp(16)) }
                linkHealth = health
                linkResult = null
                updateLinkHealth(state)
                panel.addView(surfaceCard(health), space(top = 12))
            }
            val guideLabel = if (step != null) R.string.s_ui_resume_guide else R.string.s_guide
            panel.addView(textButton(getString(guideLabel), ::openGuide), space(top = 16))
        }
    }

    private fun renderUnpairedConnection(panel: LinearLayout) {
        if (modem) {
            panel.addView(tonalButton(getString(R.string.guest_title)) { openSenderPage(Page.SHARING) }, space())
        }
        val card = stack().apply {
            if (!shortScreen) addView(artwork(R.drawable.sender_connection_art).apply {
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
        val local = state.localHotspot
        val detail = when (local.status) {
            LocalHotspotStatus.STARTING -> getString(R.string.s_local_hotspot_normal_preparing)
            LocalHotspotStatus.RETRYING -> getString(R.string.s_local_hotspot_status_retrying)
            LocalHotspotStatus.ACTIVE -> getString(R.string.s_local_hotspot_normal_ready)
            else -> getString(if (state.tested) R.string.ez_test_passed else R.string.s_redesign_connected_detail)
        }
        return relayStatusCard(R.drawable.ic_link, title, detail, accent = true)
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
            panel.addView(sectionTitle(getString(R.string.s_paired_devices), R.style.TextAppearance_ezcall_TitleMedium),
                space(top = 12))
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
                    receiver.needsRepair -> R.string.s_pair_repair
                    else -> R.string.s_device_offline
                }
                val controls = stack().apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    val result = if (connectionTestReceiver == receiver.id && !receiver.paused)
                        ConnectionCheck.detail(this@MainActivity) else null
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
                        // Pausing keeps the pairing but stops automatic reconnection until the user resumes it.
                        val linkLabel = when {
                            receiver.connected -> R.string.s_pause_device
                            receiver.paused -> R.string.s_resume_device
                            else -> R.string.s_reconnect
                        }
                        if (receiver.paused) {
                            addView(body(getString(R.string.s_resume_device_detail)).apply {
                                setPaddingRelative(dp(4), dp(4), dp(4), dp(4))
                            }, space())
                        }
                        val linkAction = textButton(getString(linkLabel)) {
                            when {
                                receiver.connected -> setReceiverPaused(receiver.id, true)
                                receiver.paused -> setReceiverPaused(receiver.id, false)
                                !state.running || bluetoothOff -> ensureBluetooth()
                                else -> android.widget.Toast.makeText(this@MainActivity, R.string.s_open_on_receiver,
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }.apply {
                            isEnabled = !relayStarting && state.detail != "Starting Bluetooth"
                            if (receiver.connected) tooltipText = getString(R.string.s_pause_device_detail)
                            contentDescription = when {
                                receiver.connected -> "${getString(R.string.s_pause_device)} · $label. ${getString(R.string.s_pause_device_detail)}"
                                receiver.paused -> "${getString(R.string.s_resume_device)} · $label"
                                else -> getString(R.string.s_reconnect_receiver, label)
                            }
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
        setBackgroundColor(if (accent) container else surface)
        setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
        ViewCompat.setScreenReaderFocusable(this, true)
        addView(artwork(icon).apply {
            background = rounded(if (accent) primary else color(MaterialR.attr.colorSurfaceContainerHigh), 16)
            imageTintList = ColorStateList.valueOf(
                color(if (accent) MaterialR.attr.colorOnPrimary else MaterialR.attr.colorOnSurfaceVariant)
            )
            setPadding(dp(12), dp(12), dp(12), dp(12))
            if (iconLabel != null) {
                contentDescription = iconLabel
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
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

    private var pairingWindow = false

    // The pairing code is a secret: keep it out of screenshots and recents, and make it easy to scan.
    private fun showPairingWindow(visible: Boolean) {
        if (pairingWindow == visible) return
        pairingWindow = visible
        if (visible) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        window.attributes = window.attributes.apply {
            screenBrightness = if (visible) android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
                else android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    private fun pairingCountdown(expiresAt: Long?, ink: Int) =
        text(getString(R.string.s_ui_guide_qr_expiry), R.style.TextAppearance_ezcall_LabelMedium, ink).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            if (expiresAt != null) post(object : Runnable {
                override fun run() {
                    if (!isAttachedToWindow) return
                    val remaining = expiresAt - SystemClock.elapsedRealtime()
                    val exact = ((remaining + 999) / 1000).coerceAtLeast(0)
                    // A screen reader announces each change of a live region, so it hears the time in 15-second steps.
                    val spoken = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                        ?.isTouchExplorationEnabled == true
                    val seconds = if (spoken) (exact + 14) / 15 * 15 else exact
                    val elapsed = BidiFormatter.getInstance(resources.configuration.locales[0])
                        .unicodeWrap(android.text.format.DateUtils.formatElapsedTime(seconds), TextDirectionHeuristicsCompat.LTR)
                    val next = getString(R.string.s_redesign_qr_countdown, elapsed)
                    if (text.toString() != next) text = next
                    if (exact > 0) postDelayed(this, 1000)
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
        if (modem && !inGuide) addGuestVpn(panel)
        val callsEnabled = Feature.CALLS.active(this) || Feature.CALLS in selectedSharing
        val sections = listOf(
            R.string.s_ui_calls_group to listOf(Feature.CALLS, Feature.CALLER, Feature.CALL_HISTORY, Feature.CONTROL),
            R.string.s_redesign_messages_contacts to (listOf(Feature.SMS, Feature.SEND_SMS, Feature.CONTACTS) +
                listOfNotNull(Feature.CONTACT_WRITE.takeIf { !inGuide && PairedReceivers.exists(this) }))
        )
        for ((heading, features) in sections) {
            panel.addView(groupLabel(heading), space(top = if (panel.childCount == 0) 0 else 20))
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
            if (!inGuide && Feature.SMS in features && Feature.SMS.active(this)) {
                val inbox = SenderSmsInbox(this)
                group.addView(divider(), space())
                group.addView(sharingToggle(getString(R.string.s_remote_sms_read),
                    getString(R.string.s_remote_sms_read_detail), visibleSummary = null,
                    enabled = !smsAccessGrantInFlight && sharingRequestFromGuide == null,
                    checked = inbox.canMirrorRead(), change = ::allowRemoteSmsRead), space())
                group.addView(divider(), space())
                group.addView(sharingToggle(getString(R.string.s_remote_sms_delete),
                    getString(R.string.s_remote_sms_delete_detail), visibleSummary = null,
                    enabled = !smsAccessGrantInFlight && sharingRequestFromGuide == null,
                    checked = inbox.canDelete(), change = ::allowRemoteSmsDeletion), space())
            }
            panel.addView(surfaceCard(group), space(top = 8))
            if (!inGuide && Feature.CALLS in features) addDialerOptions(panel)
        }
        if (!inGuide) {
            addPhoneTools(panel)
        }
        addDeviceSharingOptions(panel, inGuide)
        addSharingActions(panel, inGuide)
    }

    private fun addDialerOptions(panel: LinearLayout) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = getSystemService(android.app.role.RoleManager::class.java)
            if (roles?.isRoleAvailable(android.app.role.RoleManager.ROLE_DIALER) == true) {
                val held = SenderInCallService.roleHeld(this)
                val alertsReady = callNotificationsAllowed() && fullScreenCallsAllowed()
                panel.addView(surfaceCard(settingsRow(R.drawable.ic_call, getString(R.string.s_native_calls),
                    getString(when {
                        held && !alertsReady -> R.string.s_call_alerts_needed
                        held -> R.string.s_native_role_on
                        else -> R.string.s_phone_app_optional
                    })) {
                    if (held && !alertsReady) ensureCallAlerts()
                    else if (held) startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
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
    }

    private fun confirmSmsWrite(inbox: SenderSmsInbox, title: Int, message: Int, grant: (Boolean) -> Unit) {
        val root = CallAudio.Setup.offersRoot()
        val other = inbox.canTryWirelessAccess() || ShizukuAudioLauncher.authorized()
        if (!root && !other) {
            ModalSheetBuilder(this).setMessage(R.string.s_remote_sms_delete_setup)
                .setNegativeButton(R.string.ez_cancel, null)
                .setPositiveButton(R.string.s_pair_wireless) { _, _ -> showWirelessInstructions() }
                .show()
            renderSharing()
            return
        }
        val sheet = ModalSheetBuilder(this).setTitle(title).setMessage(message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> renderSharing() }
        if (other) {
            sheet.setPositiveButton(android.R.string.ok) { _, _ -> grant(false) }
            if (root) sheet.setNeutralButton(R.string.s_audio_root_name) { _, _ -> grant(true) }
        } else {
            sheet.setPositiveButton(R.string.s_audio_root_name) { _, _ -> grant(true) }
            sheet.setNeutralButton(R.string.s_pair_wireless) { _, _ -> showWirelessInstructions() }
        }
        sheet.show().setOnCancelListener { renderSharing() }
    }

    private fun allowRemoteSmsRead(enabled: Boolean) {
        if (smsAccessGrantInFlight) return
        if (!enabled) {
            SenderSmsInbox.allowReadState(this, false)
            refreshSharing()
            return
        }
        if (!hasPermission(permission.READ_SMS)) {
            renderSharing()
            requestPermissions(arrayOf(permission.READ_SMS), SMS_READ_FOR_MIRROR)
            return
        }
        val inbox = SenderSmsInbox(this)
        if (inbox.hasWriteAccess()) {
            SenderSmsInbox.allowReadState(this, true)
            refreshSharing()
            return
        }
        confirmSmsWrite(inbox, R.string.s_remote_sms_read, R.string.s_remote_sms_read_confirm) { root ->
            grantRemoteSmsRead(root = root)
        }
    }

    private fun grantRemoteSmsRead(port: Int? = null, root: Boolean = false) {
        if (smsAccessGrantInFlight || !Feature.SMS.active(this)) return
        val context = applicationContext
        SenderTasks.smsRead.start {
            val result = runCatching { SenderSmsInbox(context).requestWriteAccess(port, root) }.getOrDefault(SmsDeleteGrant.DENIED)
            if (result == SmsDeleteGrant.GRANTED) SenderSmsInbox.allowReadState(context, true)
            result
        }
        renderSharing()
    }

    private fun allowRemoteSmsDeletion(enabled: Boolean) {
        if (smsAccessGrantInFlight) return
        if (!enabled) {
            SenderSmsInbox.allowDeletion(this, false)
            refreshSharing()
            return
        }
        if (!hasPermission(permission.READ_SMS)) {
            renderSharing()
            requestPermissions(arrayOf(permission.READ_SMS), SMS_READ_FOR_DELETE)
            return
        }
        val inbox = SenderSmsInbox(this)
        if (inbox.hasDeleteAccess()) {
            SenderSmsInbox.allowDeletion(this, true)
            refreshSharing()
            return
        }
        confirmSmsWrite(inbox, R.string.s_remote_sms_delete, R.string.s_remote_sms_delete_confirm) { root ->
            grantRemoteSmsDeletion(root = root)
        }
    }

    private fun grantRemoteSmsDeletion(port: Int? = null, root: Boolean = false) {
        if (smsAccessGrantInFlight || !Feature.SMS.active(this)) return
        val context = applicationContext
        SenderTasks.smsDeletion.start {
            val result = runCatching { SenderSmsInbox(context).requestWriteAccess(port, root) }.getOrDefault(SmsDeleteGrant.DENIED)
            SenderSmsInbox.allowDeletion(context, result == SmsDeleteGrant.GRANTED)
            result
        }
        renderSharing()
    }

    private fun showTaskOutcomes() {
        SenderTasks.smsDeletion.takeOutcome()?.let { outcome ->
            when (outcome.getOrDefault(SmsDeleteGrant.DENIED)) {
                SmsDeleteGrant.GRANTED -> RelayState.refreshSharing?.invoke()
                SmsDeleteGrant.NEEDS_CONNECT_PORT -> showConnectPort { grantRemoteSmsDeletion(it) }
                SmsDeleteGrant.WIRELESS_UNAVAILABLE -> alert(getString(R.string.s_remote_sms_delete_connect_failed))
                SmsDeleteGrant.DENIED -> alert(getString(R.string.s_remote_sms_delete_unavailable))
            }
        }
        SenderTasks.smsRead.takeOutcome()?.let { outcome ->
            when (outcome.getOrDefault(SmsDeleteGrant.DENIED)) {
                SmsDeleteGrant.GRANTED -> RelayState.refreshSharing?.invoke()
                SmsDeleteGrant.NEEDS_CONNECT_PORT -> showConnectPort { grantRemoteSmsRead(it) }
                SmsDeleteGrant.WIRELESS_UNAVAILABLE -> alert(getString(R.string.s_remote_sms_delete_connect_failed))
                SmsDeleteGrant.DENIED -> alert(getString(R.string.s_remote_sms_read_unavailable))
            }
        }
        SenderTasks.connectionReport.takeOutcome()?.let { outcome ->
            val message = when (outcome.getOrNull()) {
                SenderTasks.ReportResult.SENT -> R.string.s_connection_report_sent
                SenderTasks.ReportResult.SENDER_ONLY -> R.string.s_shared_report_sent_sender_only
                SenderTasks.ReportResult.SAVED -> R.string.s_report_saved
                SenderTasks.ReportResult.SAVE_FAILED -> R.string.s_report_save_failed
                else -> if (reportCoolingDown(this)) return@let offerReportFile(limited = true)
                    else R.string.s_connection_report_send_failed
            }
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
        SenderTasks.audioSetup.takeOutcome()?.let { outcome ->
            val run = SenderTasks.audioSetupRun
            SenderTasks.audioSetupRun = null
            if (run?.canceled == true) return@let
            if (run?.method == CallAudio.Setup.Method.SHIZUKU) {
                AudioSetupDiagnostics.shizukuAttempt(this, outcome.exceptionOrNull()?.let(AudioSetupDiagnostics::launchIssue))
            }
            outcome.onSuccess { status ->
                setupAudioReady = status
                setupAudioError = null
            }.onFailure {
                setupAudioReady = null
                setupAudioError = when {
                    run?.usb == true -> R.string.s_audio_usb_failed
                    run?.method == CallAudio.Setup.Method.ROOT -> R.string.s_audio_root_failed
                    run?.method == CallAudio.Setup.Method.SHIZUKU -> when (it) {
                        is java.util.concurrent.TimeoutException -> R.string.s_shizuku_timeout
                        is SecurityException -> R.string.s_audio_shizuku_denied
                        else -> R.string.s_audio_shizuku_failed
                    }
                    else -> wirelessAudioSetupError(it, manualPort = run?.connectPort != null)
                }
                if (run?.method == CallAudio.Setup.Method.SHIZUKU && XiaomiBackground.applies()) {
                    shizukuNotice(checkNotNull(setupAudioError))
                }
            }
        }
    }

    private fun vpnDeviceLabel(device: ReceiverDevice): String {
        val suffix = deviceLabel(device.id.takeLast(6))
        return device.name?.let { getString(R.string.s_paired_device_named, deviceLabel(it), suffix) }
            ?: getString(R.string.s_paired_device_number, suffix)
    }

    private val modem = HotspotVpn.modem(Build.MODEL, Build.VERSION.SDK_INT)
    private val guestVpn by lazy {
        HotspotVpn(this) {
            renderSharing()
            updateLinkHealth(RelayState.current)
        }
    }

    private fun addGuestVpn(panel: LinearLayout) {
        val status = guestVpn.state
        panel.addView(groupLabel(R.string.guest_section), space())
        panel.addView(surfaceCard(stack().apply {
            addView(sharingToggle(getString(R.string.guest_title), getString(status.message),
                enabled = status.canChange, checked = status.requested) { enable ->
                renderSharing() // Only reflect the router's confirmed state, including after cancellation.
                ModalSheetBuilder(this@MainActivity)
                    .setTitle(if (enable) R.string.guest_start else R.string.guest_stop)
                    .setMessage(if (enable) R.string.guest_consent else R.string.guest_restore)
                    .setNegativeButton(R.string.ez_cancel, null)
                    .setPositiveButton(if (enable) R.string.guest_start else R.string.guest_stop) { _, _ ->
                        guestVpn.setEnabled(enable)
                    }.show()
            }, space())
            if (status.phase !in listOf("missing", "unverified", "checking")) {
                addView(divider(), space())
                addView(textButton(getString(R.string.guest_manage)) {
                    val intent = runCatching { guestVpn.open() }.getOrNull()
                    if (intent == null || runCatching { startActivity(intent) }.isFailure)
                        alert(getString(R.string.guest_unknown))
                }, space())
            }
        }), space(top = 8))
        panel.addView(body(getString(R.string.guest_help)), space(top = 8))
    }

    private fun changeVpnSharing(enabled: Boolean) {
        fun select(id: String?) {
            val paired = PairedReceivers(this)
            if (id == null || paired.records().any { it.id == id && !it.paused }) {
                paired.vpnReceiver = id
                RelayService.vpnPermissionChanged()
            }
            renderSharing()
        }
        if (!enabled) return select(null)
        val devices = pairedReceiverDevices(RelayState.current).filterNot { it.paused }
        when (devices.size) {
            0 -> { renderSharing(); alert(getString(R.string.vpn_required)) }
            1 -> select(devices.single().id)
            else -> {
                renderSharing()
                ModalSheetBuilder(this).setTitle(R.string.vpn_choose)
                    .setItems(devices.map(::vpnDeviceLabel).toTypedArray()) { _, index -> select(devices[index].id) }
                    .setNegativeButton(R.string.ez_cancel, null).show()
            }
        }
    }

    private fun addPhoneTools(panel: LinearLayout) {
        panel.addView(groupLabel(R.string.ez_section_tools), space(top = 20))
        val applying = sharingRequestFromGuide != null
        val toolsAllowed = SenderPhoneTools.allowed(this, SenderPhoneTools.PHONE)
        val radiosAllowed = SenderPhoneTools.allowed(this, SenderPhoneTools.RADIOS)
        panel.addView(surfaceCard(stack().apply {
            val saved = PairedReceivers(this@MainActivity).vpnReceiver
            val device = pairedReceiverDevices(RelayState.current).firstOrNull { it.id == saved }
            val help = device?.let { getString(R.string.vpn_granted, vpnDeviceLabel(it)) } ?: getString(R.string.vpn_help)
            addView(sharingToggle(getString(R.string.vpn_title), help, enabled = !applying,
                checked = saved != null, change = ::changeVpnSharing), space())
            addView(divider(), space())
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
    }

    private fun addDeviceSharingOptions(panel: LinearLayout, inGuide: Boolean) {
        val applying = sharingRequestFromGuide != null
        panel.addView(groupLabel(R.string.s_setup_device_permissions), space(top = 20))
        if (inGuide) {
            val tip = when {
                !setupPermissionEnabled(SetupPermission.NOTIFICATIONS) -> R.string.guide_notifications
                !batteryExempt() -> R.string.s_battery_help
                !callSharingReady() -> R.string.guide_calls
                else -> R.string.guide_ready
            }
            panel.addView(secondaryText(getString(tip)), space(top = 8))
            if (XiaomiBackground.applies()) addXiaomiSteps(panel)
            else if (!batteryExempt()) {
                val hint = when (Build.MANUFACTURER.lowercase()) {
                    "samsung" -> R.string.guide_samsung
                    "huawei", "honor" -> R.string.guide_huawei
                    "oppo", "realme", "oneplus", "vivo" -> R.string.guide_background
                    else -> null
                }
                if (hint != null) {
                    panel.addView(secondaryText(getString(hint)), space(top = 8))
                    panel.addView(textButton(getString(R.string.s_redesign_open_android_settings)) {
                        appSettings(getString(hint))
                    }, space(top = 4))
                }
            }
        }
        panel.addView(surfaceCard(stack().apply {
            for (setting in SetupPermission.entries) {
                if (setting == SetupPermission.SCREEN_OFF && batteryExempt() && setting !in setupChanges) continue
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
        if (inGuide) return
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
            val explanation = if (Feature.SEND_SMS in selectedSharing) R.string.s_send_sms_permission
                else R.string.s_permission_denied
            panel.addView(body(getString(explanation)).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, space(top = 8))
            panel.addView(textButton(getString(R.string.s_redesign_open_android_settings)) {
                appSettings(getString(explanation))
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
        // Outside the guide a switch is on only while the feature works. One still waiting for Android's permission
        // stays off, says so, and asks for the permission when tapped.
        val immediate = sharingRequestFromGuide == null && detail != Detail.GUIDE
        val pending = immediate && enabled && !active && (selected || feature.optedIn(this))
        val visibleSummary = when {
            !enabled && feature == Feature.CONTACT_WRITE && sharingRequestFromGuide == null -> getString(R.string.s_share_contacts_required)
            pending -> getString(R.string.s_permission_tap_to_allow)
            selected || feature.optedIn(this) && !active && enabled -> getString(R.string.s_permission_needed_short)
            feature == Feature.CONTACTS -> getString(R.string.contact_photo_sharing)
            else -> null
        }
        val summary = if (needsCallAlerts) getString(R.string.s_call_alerts_required) else visibleSummary
        return sharingToggle(title, summary, visibleSummary, enabled = enabled,
            checked = !pending && (selected || active && (enabled || sharingRequestFromGuide != null))) { checked ->
            if (checked) {
                if (feature.permissions.all { hasPermission(it) }) feature.allow(this, true)
                else {
                    if (immediate && feature == Feature.SEND_SMS && sharingDenied && selected &&
                        !shouldShowRequestPermissionRationale(permission.SEND_SMS)) {
                        renderSharing()
                        appSettings(getString(R.string.s_send_sms_permission))
                        return@sharingToggle
                    }
                    selectedSharing.add(feature)
                    if (immediate) {
                        sharingDenied = false
                        applySharing(fromGuide = false)
                        return@sharingToggle
                    }
                }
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
        saveStep(recommendedGuideStep(paired, callSharingReady(), supportsPstnCallAudio(),
            setupPermissionEnabled(SetupPermission.NOTIFICATIONS) && batteryExempt(),
            RelayState.current.connected && liveAudio() == CallAudio.Status.TWO_WAY))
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
        if (current == Step.CALL_TEST && supportsPstnCallAudio()) {
            guideTestPanel = stack().also { content.addView(it, space(top = 12)) }
            return
        }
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
        content.addView(secondaryText(getString(R.string.guide_device, Build.MODEL, Build.VERSION.RELEASE))
            .apply { gravity = Gravity.CENTER }, space(top = 8))
        if (current.needsPstnAudio && supportsPstnCallAudio()) {
            val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
            val hint = when {
                legacyRecorderSdk() -> R.string.s_recorder_test
                firmware.automaticNormalOnly -> R.string.guide_normal
                firmware.checkPstnInterceptionInCall -> R.string.guide_live_check
                firmware.compareCalibrationModesPerTransport || firmware.tryOtherCalibrationModeOnMissingUplink ->
                    R.string.guide_two_way
                firmware == SenderFirmware.GALAXY_A17_CALL_DISCOVERY -> R.string.guide_a17
                firmware == SenderFirmware.NOTHING_PHONE_2A_BLE ||
                    firmware == SenderFirmware.NOTHING_PHONE_2A_CALIBRATION -> R.string.guide_sync
                else -> null
            }
            if (hint != null) content.addView(secondaryText(getString(hint)), space(top = 10))
        }
        when (current) {
            Step.SHARING -> sharingPanel = stack().also { content.addView(it, space(top = 20)) }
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
            step == Step.CALL_TEST -> realAudioTestInstructions() + "\n\n" + getString(R.string.s_test_privacy)
            else -> getString(step.help)
        }
        ModalSheetBuilder(this).setTitle(title).setMessage(help)
            .setPositiveButton(R.string.s_ui_help_done, null).show()
    }

    private fun closeTestPanel() {
        calibrationPanel = false
        renderAudio()
        scroll.smoothScrollTo(0, 0)
    }

    private fun chooseTest() {
        if (detail != Detail.GUIDE) calibrationPanel = true
        RelayState.calibration.dismissResult()
        renderAudio()
        scroll.smoothScrollTo(0, 0)
    }

    private val guidedSteps = listOf(R.string.s_real_audio_dial, R.string.s_test_repeat, R.string.s_test_keypad,
        R.string.s_pezhvak_mic)

    private fun checkPezhvak() {
        val devices = pairedReceiverDevices(RelayState.current)
        if (devices.isEmpty()) {
            ModalSheetBuilder(this).setTitle(R.string.s_real_audio_title).setMessage(R.string.s_pezhvak_none)
                .setPositiveButton(R.string.s_connection) { _, _ -> openSenderPage(Page.CONNECTION) }.show()
            return
        }
        fun check(device: ReceiverDevice) {
            when {
                device.paused -> RelayState.reportPezhvak(device.id, listOf(Pezhvak.PAUSED))
                !RelayService.hasBluetoothPermissions(this) -> RelayState.reportPezhvak(device.id, listOf(Pezhvak.BT))
                !RelayState.current.running -> {
                    RelayState.reportPezhvak(device.id, listOf(Pezhvak.CONNECTING))
                    startRelay(restore = true)
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (RelayState.pezhvakReceiver == device.id && RelayState.pezhvak == listOf(Pezhvak.CONNECTING))
                            RelayService.checkPezhvak(device.id)
                    }, 2500)
                }
                else -> RelayService.checkPezhvak(device.id)
            }
        }
        if (devices.size == 1) return check(devices.single())
        val names = devices.map { device ->
            val suffix = device.id.takeLast(4)
            device.name?.let { getString(R.string.s_paired_device_named, deviceLabel(it), suffix) }
                ?: getString(R.string.s_paired_device_number, suffix)
        }
        ModalSheetBuilder(this).setTitle(R.string.s_calibration_choose_receiver)
            .setItems(names.toTypedArray()) { _, index -> check(devices[index]) }
            .setNegativeButton(R.string.ez_cancel, null).show()
    }

    private fun updateLinkHealth(state: RelayState) {
        val panel = linkHealth ?: return
        val result = RelayState.pezhvakReceiver to RelayState.pezhvak
        if (linkResult != result) {
            linkResult = result
            panel.removeAllViews()
            panel.addView(sectionTitle(getString(R.string.ez_health_title), R.style.TextAppearance_ezcall_TitleMedium))
            healthRows = PezhvakPanel(this).configure(listOf(R.string.ez_health_link, R.string.ez_health_control,
                R.string.ez_health_audio, R.string.ez_health_alerts, R.string.ez_health_vpn) +
                listOfNotNull(R.string.guest_label.takeIf { modem }),
                R.style.TextAppearance_ezcall_BodyMedium, color(MaterialR.attr.colorOnSurface))
            panel.addView(healthRows, space(top = 8))
            addDoctor(panel)
        }
        val selected = state.receivers.firstOrNull { it.id == result.first }
            ?: state.receivers.singleOrNull { it.connected } ?: state.receivers.singleOrNull()
        val attached = selected?.connected ?: state.connected
        val control = Feature.CALLS.active(this) && Feature.CONTROL.active(this) &&
            hasPermission(permission.ANSWER_PHONE_CALLS)
        with(healthRows ?: return) {
            show(R.string.ez_health_link, when {
                selected?.paused == true -> R.string.ez_health_paused
                attached && selected != null -> RelayService.linkHealth(selected.id)
                attached -> R.string.ez_health_connected
                state.reconnectingReceiver -> R.string.ez_health_recovering
                else -> R.string.ez_health_offline
            })
            show(R.string.ez_health_control, if (control) R.string.ez_health_on else R.string.ez_health_needs)
            show(R.string.ez_health_audio, if (attached) RelayService.audioHealth(selected?.id) else R.string.ez_health_unknown)
            show(R.string.ez_health_alerts, if (Pezhvak.notifications(this@MainActivity)) R.string.ez_health_on else R.string.ez_health_inactive)
            show(R.string.ez_health_vpn, RelayState.vpnStatus)
            if (modem) show(R.string.guest_label, guestVpn.state.message)
        }
    }

    private fun addDoctor(panel: LinearLayout) {
        val result = RelayState.pezhvak
        val main = result.firstOrNull()
        val running = main?.running == true
        panel.addView(actionButton(getString(R.string.s_pezhvak_check), ::checkPezhvak).apply {
            isEnabled = !running && !audioBusy
        }, space(top = 12))
        if (main == null) return
        val description = Pezhvak.describe(this, R.array.ez_pezhvak_states, result)
        val receiver = pairedReceiverDevices(RelayState.current).firstOrNull { it.id == RelayState.pezhvakReceiver }
        panel.addView(body(listOfNotNull(receiver?.name?.let(::deviceLabel), description).joinToString("\n")).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, space(top = 10))
        fun action(title: Int, run: () -> Unit) =
            panel.addView(textButton(getString(title), run), space(top = 6))
        when (main) {
            Pezhvak.CONTROL -> action(R.string.s_ui_sharing_tab) { openSenderPage(Page.SHARING) }
            Pezhvak.PAUSED, Pezhvak.OFFLINE, Pezhvak.BT -> action(R.string.s_connection) { openSenderPage(Page.CONNECTION) }
            Pezhvak.SETUP, Pezhvak.SHIZUKU, Pezhvak.WIRELESS -> action(R.string.s_setup_audio, ::openAudioSetup)
            else -> Unit
        }
        if (Pezhvak.POWER in result) action(R.string.s_pezhvak_background) { showDetail(Detail.BATTERY) }
        if (Pezhvak.SENDER_ALERTS in result) action(R.string.s_relay_notifications) { showDetail(Detail.NOTIFICATIONS) }
    }

    private fun guidedInstructions(waiting: Boolean) = surfaceCard(stack().apply {
        setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
        addView(row().apply {
            if (waiting) addView(spinner(), LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(12) })
            val title = if (waiting) R.string.s_calibration_waiting_call else R.string.s_test_duration
            addView(sectionTitle(getString(title), R.style.TextAppearance_ezcall_TitleMedium).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }, space())
        guidedSteps.forEachIndexed { index, step ->
            addView(row().apply {
                ViewCompat.setScreenReaderFocusable(this, true)
                addView(text(java.text.NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(index + 1),
                    R.style.TextAppearance_ezcall_LabelLarge, color(MaterialR.attr.colorOnPrimaryContainer)).apply {
                    gravity = Gravity.CENTER
                    minWidth = dp(32)
                    minHeight = dp(32)
                    background = rounded(color(MaterialR.attr.colorPrimaryContainer), 16)
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                addView(secondaryText(getString(step)), LinearLayout.LayoutParams(0, -2, 1f))
            }, space(top = 16))
        }
        addView(divider(0), space(top = 16))
        addView(body(getString(R.string.s_test_manual_detail)), space(top = 12))
    })

    // One screen for the Audio tab and setup guide, including in-call updates.
    private fun addCalibrationPanel(panel: LinearLayout, ready: Boolean, guide: Boolean = false) {
        val test = RelayState.calibration
        val phase = test.phase
        val waiting = phase == CallAudioCalibration.Phase.WAITING
        val active = test.running || waiting
        val choosing = phase == CallAudioCalibration.Phase.IDLE || phase == CallAudioCalibration.Phase.UPDATE_RECEIVER
        val title = when {
            test.liveConversation -> R.string.s_live_conversation
            !choosing && test.digital -> R.string.s_test_auto
            else -> R.string.s_real_audio_title
        }
        panel.addView(row().apply {
            addView(sectionTitle(getString(title), R.style.TextAppearance_ezcall_HeadlineSmall),
                LinearLayout.LayoutParams(0, -2, 1f))
            if (!guide && !active) addView(headerButton(R.drawable.ic_sender_close,
                getString(R.string.ez_close), action = ::closeTestPanel), LinearLayout.LayoutParams(dp(48), dp(48)))
        }, space())
        if (choosing) {
            addDoctor(panel)
            calibrationMessage(phase, ready)?.let {
                panel.addView(secondaryText(getString(it)), space(top = 8))
            }
            val canStart = ready && !removingModel && RelayState.pezhvak.firstOrNull()?.running != true
            val firmware = SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL)
            val samsungRecorder = Samsung13Recorder.selected(this)
            if (Build.VERSION.SDK_INT >= 33 && !samsungRecorder)
                panel.addView(secondaryText(getString(R.string.s_test_minimum_warning)), space(top = 12))
            if (samsungRecorder || ((supportsHandsetAudioIsolation() || firmware.supportsAndroid13Tx(Build.VERSION.SDK_INT)) && firmware.supportsLiveTest)) {
                panel.addView(actionButton(getString(R.string.s_live_conversation)) {
                    armAudioCalibration(liveConversation = true)
                }.apply { isEnabled = canStart }, space(top = 16))
                panel.addView(secondaryText(getString(if (samsungRecorder || firmware.supportsPath(SimPath.CALL_RX, Build.VERSION.SDK_INT))
                    R.string.s_live_mix_hint else R.string.s_live_hint)), space(top = 8))
                if (firmware.supportsLiveMinimumVolume) {
                    panel.addView(outlineButton(getString(R.string.s_live_low)) {
                        armAudioCalibration(liveConversation = true, minimumVolume = true)
                    }.apply { isEnabled = canStart }, space(top = 8))
                }
                if (firmware.supportsLiveMicTrial) {
                    panel.addView(outlineButton(getString(R.string.s_live_mic)) {
                        ModalSheetBuilder(this).setTitle(R.string.s_live_mic).setMessage(R.string.s_live_mic_warning)
                            .setNegativeButton(R.string.ez_cancel, null)
                            .setPositiveButton(R.string.s_test_start_manual) { _, _ ->
                                armAudioCalibration(liveConversation = true, micTrial = true)
                            }.show()
                    }.apply { isEnabled = canStart }, space(top = 8))
                }
                panel.addView(divider(0), space(top = 16))
            }
            panel.addView(guidedInstructions(waiting = false), space(top = 16))
            panel.addView(body(getString(R.string.s_test_privacy)), space(top = 12))
            panel.addView(tonalButton(getString(R.string.s_pezhvak_complete)) { armAudioCalibration() }
                .apply { isEnabled = canStart }, space(top = 16))
            if (supportsHandsetAudioIsolation()) {
                if (SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL) == SenderFirmware.GALAXY_S22_ULTRA_SILENT_UPLINK) {
                    panel.addView(outlineButton(getString(R.string.s_test_open_mic)) {
                        ModalSheetBuilder(this).setTitle(R.string.s_test_open_mic)
                            .setMessage(R.string.s_test_open_mic_warning)
                            .setNegativeButton(R.string.ez_cancel, null)
                            .setPositiveButton(R.string.s_test_start_manual) { _, _ ->
                                armAudioCalibration(micTrial = true)
                            }.show()
                    }.apply { isEnabled = canStart }, space(top = 8))
                }
                panel.addView(outlineButton(getString(R.string.s_test_minimum_volume)) {
                    armAudioCalibration(minimumVolume = true)
                }.apply { isEnabled = canStart }, space(top = 8))
            }
            if (PersianDigits.hasFiles(this)) {
                panel.addView(textButton(getString(R.string.digits_remove)) { removeDigitModel() }
                    .apply { isEnabled = !removingModel }, space(top = 8))
            }
            panel.addView(textButton(getString(R.string.s_report_save)) { offerReportFile() }
                .apply { isEnabled = !connectionReporting }, space(top = 8))
            return
        }
        if (waiting && test.guidedNumber) {
            if (!test.requireMic) panel.addView(body(getString(R.string.s_pezhvak_basic)), space(top = 12))
            panel.addView(guidedInstructions(waiting = true), space(top = 16))
            panel.addView(outlineButton(getString(R.string.s_real_audio_cancel)) {
                RelayService.cancelAudioCalibration()
            }, space(top = 16))
            return
        }
        val state = test.progress()
        val message = calibrationMessage(phase, ready)
        val card = stack().apply {
            setPaddingRelative(dp(20), dp(16), dp(20), dp(20))
            if (waiting) {
                addView(row().apply {
                    addView(spinner(), LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(12) })
                    addView(sectionTitle(getString(R.string.s_calibration_waiting_call),
                        R.style.TextAppearance_ezcall_TitleMedium), LinearLayout.LayoutParams(0, -2, 1f))
                }, space())
                addView(divider(0), space(top = 16))
                addView(secondaryText(getString(if (test.liveConversation) R.string.s_live_wait
                    else if (test.digital) R.string.s_test_auto_wait
                    else R.string.s_calibration_call_steps)), space(top = 16))
                if (test.digital && test.endAfterTest) addView(groupLabel(R.string.s_test_hangup_on), space(top = 12))
            } else {
                addTestProgress(this, state)
                if (test.route?.method == HandsetMethod.LOW)
                    addView(secondaryText(getString(R.string.s_live_low_warning)), space(top = 8))
                if (message != null) addView(secondaryText(calibrationText(message)).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, space(top = 8))
            }
        }
        panel.addView(surfaceCard(card), space(top = 16))
        if (active) {
            state?.liveStep?.takeUnless { test.micTrial }?.let { step ->
                fun choose(next: Boolean) {
                    if (!RelayService.selectLiveMethod(step, next)) {
                        Toast.makeText(this, R.string.s_method_changed, Toast.LENGTH_SHORT).show()
                    }
                }
                panel.addView(actionButton(getString(R.string.s_save_current_method)) { choose(false) }, space(top = 16))
                if (step.hasNext) panel.addView(tonalButton(getString(R.string.s_live_next)) { choose(true) }, space(top = 8))
            }
            state?.manualProbe?.let { probe ->
                panel.addView(actionButton(getString(R.string.s_save_current_method)) {
                    if (!RelayService.saveCurrentAudioMethod(probe)) {
                        Toast.makeText(this, R.string.s_method_changed, Toast.LENGTH_SHORT).show()
                    }
                }, space(top = 16))
            }
            panel.addView(outlineButton(getString(R.string.s_real_audio_cancel)) {
                RelayService.cancelAudioCalibration()
            }, space(top = 16))
        } else {
            panel.addView(tonalButton(getString(R.string.s_guide_audio_test_retry), ::chooseTest), space(top = 16))
            if (phase == CallAudioCalibration.Phase.FAILED || phase == CallAudioCalibration.Phase.AUDIO_UNAVAILABLE ||
                phase == CallAudioCalibration.Phase.SPEECH_UNAVAILABLE) {
                panel.addView(if (connectionReporting) reportUploadProgress()
                    else textButton(getString(R.string.s_connection_report), ::sendConnectionReport), space(top = 8))
            }
        }
        if (phase != CallAudioCalibration.Phase.PASSED || state?.finished?.size != 1) addTestHistory(panel, state)
    }

    private fun renderSettings() {
        screenHeading(R.string.ez_settings)
        val connection = settingsRow(R.drawable.ic_link, getString(R.string.s_connection),
            getString(R.string.s_paired_devices)) { openSenderPage(Page.CONNECTION) }
        val sharing = settingsRow(R.drawable.ic_devices, getString(R.string.s_ui_sharing_tab),
            getString(R.string.s_sharing_intro)) { openSenderPage(Page.SHARING) }
        val guide = settingsRow(R.drawable.ic_devices,
            getString(if (step == null) R.string.s_guide else R.string.s_ui_resume_guide),
            getString(R.string.s_reopen_guide), action = ::openGuide)
        val audio = settingsRow(R.drawable.ic_headset, getString(R.string.s_call_audio),
            getString(R.string.s_ui_settings_audio)) { showDetail(Detail.SETTINGS_AUDIO) }

        val notifications = settingsRow(R.drawable.ic_notifications, getString(R.string.s_relay_notifications), "") {
            showDetail(Detail.NOTIFICATIONS)
        }
        val battery = settingsRow(R.drawable.ic_battery, getString(R.string.s_battery_action), "") {
            showDetail(Detail.BATTERY)
        }
        settingsNotifications = notifications
        settingsBattery = battery
        val labels = resources.getStringArray(R.array.ez_internet_route)
        val route = settingsRow(R.drawable.ic_language, labels[0], labels[RelayService.internetState().label]) {
            internetOptions(R.array.ez_internet_route, { RelayService.internetState() },
                { RelayService.tryInternet() }, { RelayService.internetPath() })
        }
        routeRow = route
        route.view.watchRoute {
            val detail = labels[RelayService.internetState().label]
            if (route.detail.text != detail) route.detail.text = detail
        }
        val persian = resources.configuration.locales[0].language == "fa"
        val tools = settingsRow(R.drawable.ic_devices, if (persian) "ابزارهای اشتراک‌گذاری" else "Sharing tools",
            if (persian) "فایل، اعلان برنامه‌ها و صندوق صوتی" else "Files, app notifications and voicemail") {
            startActivity(Intent(this, CompanionActivity::class.java))
        }
        content.addView(settingsGroup(connection, route, sharing, tools, audio, notifications), space(top = 8))
        val advanced = settingsRow(R.drawable.ic_settings, getString(R.string.ez_section_advanced),
            getString(R.string.ez_section_troubleshooting)) { showDetail(Detail.ADVANCED) }
        val save = settingsRow(R.drawable.ic_sender_audio_report, getString(R.string.s_report_save),
            getString(R.string.s_report_file_notice)) { offerReportFile() }
        content.addView(settingsGroup(guide, advanced, save), space(top = 16))
        content.addView(surfaceCard(battery.view), space(top = 8))
        content.addView(groupLabel(R.string.s_ui_app_group), space(top = 20))
        val language = settingsRow(R.drawable.ic_language, getString(R.string.ez_language), languageName()) {
            showEzcallLanguage(getString(R.string.ez_language))
        }
        val appearanceOptions = R.array.ez_appearance_modes
        val appearance = settingsRow(R.drawable.ic_settings, getString(R.string.ez_appearance),
            appearanceName(appearanceOptions)) {
            showEzcallAppearance(R.string.ez_appearance, appearanceOptions, ::renderPage)
        }
        content.addView(settingsGroup(language, appearance), space(top = 8))
        content.addView(groupLabel(R.string.ez_section_about), space(top = 20))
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
        if (XiaomiBackground.applies()) addXiaomiSteps(content)
    }

    private fun addXiaomiSteps(panel: LinearLayout) {
        panel.addView(body(getString(R.string.s_xiaomi_background_help)), space(top = 16))
        panel.addView(actionButton(getString(R.string.s_xiaomi_autostart)) {
            openXiaomiSetting(XiaomiBackground.autostart())
        }, space(top = 12))
        panel.addView(actionButton(getString(R.string.s_xiaomi_battery_saver)) {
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
        routeRow?.detail?.text = resources.getStringArray(R.array.ez_internet_route)[RelayService.internetState().label]
        settingsNotifications?.detail?.text = notifications
        settingsBattery?.detail?.text = battery
        (settingsBattery?.view?.parent as? View)?.visibility = if (batteryExempt() && !XiaomiBackground.applies()) View.GONE else View.VISIBLE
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
        val guide = listOf(
            R.string.s_wireless_prepare to R.string.s_wireless_prepare_detail,
            R.string.s_wireless_open_code to R.string.s_wireless_open_code_detail,
            R.string.s_wireless_finish to R.string.s_wireless_finish_detail
        )
        val steps = stack().apply {
            guide.forEachIndexed { index, (title, detail) ->
                addView(groupLabel(0, getString(R.string.s_step_of, index + 1, guide.size)), space(top = if (index == 0) 0 else 16))
                addView(sectionTitle(getString(title), R.style.TextAppearance_ezcall_TitleMedium), space(top = 2))
                addView(body(getString(detail)), space(top = 4))
            }
        }
        ModalSheetBuilder(this).setTitle(R.string.s_pair_wireless)
            .setView(steps)
            .setNegativeButton(getString(R.string.ez_cancel), null)
            .setNeutralButton(R.string.s_wireless_manual) { _, _ -> showManualWirelessPairing() }
            .setPositiveButton(getString(R.string.s_open_dev)) { _, _ -> startWirelessPairing() }
            .show()
    }

    private fun liveAudio(): CallAudio.Status? = RelayState.audio?.takeUnless { it == CallAudio.Status.NONE }
        ?: setupAudioReady?.takeUnless { RelayState.current.running }

    private fun CallAudio.Status?.canTestAudio() = this == CallAudio.Status.TWO_WAY || this == CallAudio.Status.LISTEN

    private fun audioTitle(): String = when {
        audioBusy -> getString(R.string.s_starting_audio)
        !supportsPstnCallAudio() -> getString(R.string.s_ui_audio_unavailable)
        liveAudio() == CallAudio.Status.TWO_WAY -> getString(R.string.s_two_way)
        legacyRecorderSdk() && CallAudio.Setup.enabled(this) && liveAudio() == CallAudio.Status.LISTEN ->
            getString(if (android12Audio() && CallAudio.Setup.method(this) == CallAudio.Setup.Method.ROOT)
                R.string.s_audio_root_name else R.string.s_recorder_name)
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
        val reporting: Boolean,
        val calibrationPanel: Boolean,
        val calibrationPhase: CallAudioCalibration.Phase,
        val progress: CallAudioCalibration.Progress?,
        val normalCallMode: Boolean,
        val mediaPreference: CallMediaPreference,
        val calibratedReceiver: String?,
        val calibratedRoute: CallAudioCalibration.Route?,
        val audioOverrides: UplinkHealth.Overrides,
        val automaticIssue: ShizukuIssue? = RelayState.automaticSetupIssue,
        val doctor: List<Pezhvak> = RelayState.pezhvak,
        val doctorReceiver: String? = RelayState.pezhvakReceiver,
        val localHotspot: LocalHotspotSnapshot = RelayState.current.localHotspot
    ) {
        val shizuku get() = method == CallAudio.Setup.Method.SHIZUKU
    }

    private fun addLocalHotspotSection(panel: LinearLayout) {
        if (HotspotVpn.modem(Build.MODEL, Build.VERSION.SDK_INT)) return
        val options = getSharedPreferences("local_call_wifi", MODE_PRIVATE)
        val enabled = options.getBoolean("enabled", false)
        panel.addView(MaterialSwitch(this).apply {
            setText(R.string.s_local_hotspot_opt_in)
            isChecked = enabled
            minimumHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                options.edit().putBoolean("enabled", checked).apply()
                RelayService.changeLocalHotspotSetting()
                shownAudio = null
                renderAudio()
                if (checked) ensureLocalHotspotPermissionPrompt()
            }
        }, space(top = 16))
        if (!enabled) return
        val snapshot = RelayService.localHotspotStatus()
        val rows = mutableListOf<SettingsRow>()
        rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_active_transport),
            localHotspotActiveTransportText(), action = {})
        rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_title),
            localHotspotStatusText(snapshot), action = {})
        if (!SenderHotspotPermissions.granted(this)) {
            rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_allow),
                getString(R.string.s_local_hotspot_reason_permission)) {
                requestPermissions(SenderHotspotPermissions.required(), LOCAL_HOTSPOT_PERMISSION)
            }
        }
        if (SenderHotspotPermissions.locationServicesRequired() &&
            !SenderHotspotPermissions.locationEnabled(this)) {
            rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_open_location),
                getString(R.string.s_local_hotspot_reason_location)) {
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
        }
        rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_restart),
            getString(R.string.s_local_hotspot_auto_status)) { RelayService.restartLocalHotspot() }
        if (snapshot.status == LocalHotspotStatus.RETRYING || snapshot.status == LocalHotspotStatus.UNAVAILABLE ||
            snapshot.status == LocalHotspotStatus.PERMISSION_REQUIRED) {
            rows += settingsRow(R.drawable.ic_link, getString(R.string.s_local_hotspot_retry),
                getString(R.string.s_local_hotspot_auto_ready)) { RelayService.retryLocalHotspot() }
        }
        panel.addView(groupLabel(R.string.s_local_hotspot_title), space(top = 18))
        panel.addView(settingsGroup(*rows.toTypedArray()), space(top = 8))
    }

    private fun localHotspotActiveTransportText(): String {
        val state = RelayState.current
        return when {
            RelayService.localWifiAudioActive() -> getString(R.string.s_local_hotspot_transport_wifi)
            RelayService.internetAudioActive() -> getString(R.string.s_local_hotspot_transport_internet)
            state.connected -> getString(R.string.s_local_hotspot_transport_bluetooth)
            else -> getString(R.string.s_local_hotspot_status_off)
        }
    }

    private fun localHotspotStatusText(snapshot: LocalHotspotSnapshot): String = when (snapshot.status) {
        LocalHotspotStatus.OFF -> getString(R.string.s_local_hotspot_status_off)
        LocalHotspotStatus.STARTING -> getString(R.string.s_local_hotspot_status_starting)
        LocalHotspotStatus.ACTIVE -> getString(R.string.s_local_hotspot_status_active,
            snapshot.security?.uppercase(java.util.Locale.ROOT) ?: "Wi-Fi")
        LocalHotspotStatus.RETRYING -> localHotspotReasonText(snapshot.reason)
            ?: getString(R.string.s_local_hotspot_status_retrying)
        LocalHotspotStatus.PERMISSION_REQUIRED -> getString(R.string.s_local_hotspot_status_permission)
        LocalHotspotStatus.UNAVAILABLE -> localHotspotReasonText(snapshot.reason)
            ?: getString(R.string.s_local_hotspot_status_unavailable)
    }

    private fun localHotspotReasonText(reason: String?): String? = when (reason) {
        "wifi_off" -> getString(R.string.s_local_hotspot_reason_wifi_off)
        "permission" -> getString(R.string.s_local_hotspot_reason_permission)
        "incompatible" -> getString(R.string.s_local_hotspot_reason_incompatible)
        "no_channel" -> getString(R.string.s_local_hotspot_reason_no_channel)
        "disabled" -> getString(R.string.s_local_hotspot_reason_disabled)
        "stopped" -> getString(R.string.s_local_hotspot_reason_stopped)
        "location" -> getString(R.string.s_local_hotspot_reason_location)
        "restricted" -> getString(R.string.s_local_hotspot_reason_restricted)
        "failed", "timeout", "invalid", "unsupported" -> getString(R.string.s_local_hotspot_reason_failed)
        else -> null
    }

    private fun ensureLocalHotspotPermissionPrompt() {
        if (!getSharedPreferences("local_call_wifi", MODE_PRIVATE).getBoolean("enabled", false)) return
        if (SenderHotspotPermissions.granted(this)) return
        val configured = CallAudio.Setup.enabled(this) && supportsPstnCallAudio() &&
            Feature.CALLS.active(this) && Feature.CONTROL.active(this) &&
            CallAudio.Setup.mediaPreference(this).let { it == CallMediaPreference.HYBRID || it == CallMediaPreference.WIFI }
        if (isFinishing || isDestroyed) return
        if (!configured && !RelayService.localHotspotEnabled()) return
        val preferences = getPreferences(MODE_PRIVATE)
        if (preferences.getBoolean("askedLocalHotspot", false)) return
        preferences.edit().putBoolean("askedLocalHotspot", true).apply()
        ModalSheetBuilder(this).setTitle(R.string.s_local_hotspot_permission_title)
            .setMessage(R.string.s_local_hotspot_permission_message)
            .setNegativeButton(R.string.s_local_hotspot_not_now, null)
            .setPositiveButton(R.string.s_local_hotspot_allow) { _, _ ->
                requestPermissions(SenderHotspotPermissions.required(), LOCAL_HOTSPOT_PERMISSION)
            }.show()
    }

    private fun renderAudio() {
        renderGuideAudio()
        val panel = audioPanel ?: return
        val supportsPstn = supportsPstnCallAudio()
        val paired = WirelessPairing.isPaired(this)
        val configured = CallAudio.Setup.enabled(this)
        val active = liveAudio().takeUnless { legacyRecorderSdk() && !configured }
        val relay = RelayState.current
        val calibration = RelayState.calibration
        val calibrating = calibration.running || calibration.phase == CallAudioCalibration.Phase.WAITING
        val receivers = pairedReceiverDevices(relay)
        val receiverId = receivers.firstOrNull { it.id == calibration.waitingFor }?.id
            ?: (receivers.singleOrNull { it.connected } ?: receivers.singleOrNull())?.id
        if (calibrating) calibrationPanel = true
        val display = AudioDisplay(audioTitle(), active, configured, audioBusy, paired,
            relay.connected, incomingTestAllowed(),
            paired || (configured && LocalAdb.hasKey()),
            CallAudio.Setup.method(this),
            setupAudioError, rootGranted,
            connectionReporting, calibrating || calibrationPanel,
            calibration.phase, calibration.progress(), CallAudio.Setup.normalCallMode(this), CallAudio.Setup.mediaPreference(this),
            receiverId, receiverId?.let { UplinkHealth.calibration(this, it) },
            receiverId?.let { UplinkHealth.overrides(this, it) } ?: UplinkHealth.Overrides(),
            localHotspot = RelayState.current.localHotspot)
        if (shownAudio == display) return
        shownAudio = display
        if (detail == Detail.ADVANCED) {
            panel.removeAllViews()
            panel.addView(groupLabel(R.string.s_call_audio), space())
            if (display.calibratedRoute != null && display.calibratedReceiver != null) {
                val route = display.calibratedRoute
                val receiver = display.calibratedReceiver
                val normal = display.audioOverrides.mode?.let { it == CallAudioMode.NORMAL }
                    ?: (display.normalCallMode || route.normal)
                val path = display.audioOverrides.media ?: CallMediaPreference.only(route.media)
                panel.addView(surfaceCard(stack().apply {
                    setPaddingRelative(dp(16), dp(16), dp(16), dp(16))
                    addView(sectionTitle(getString(R.string.s_calibration_saved), R.style.TextAppearance_ezcall_TitleMedium))
                    methodLabel(route)?.let { addView(secondaryText(it), space(top = 4)) }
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
            if (display.calibratedRoute == null &&
                SenderFirmware.profile(Build.MODEL, Build.VERSION.INCREMENTAL).minimumVolumeByDefault)
                panel.addView(secondaryText(getString(R.string.s_default_low_notice)), space(top = 8))
            addLocalHotspotSection(panel)
            panel.addView(groupLabel(R.string.ez_section_troubleshooting), space(top = 18))
            panel.addView(settingsGroup(settingsRow(R.drawable.ic_link, getString(R.string.s_connection),
                getString(R.string.s_ui_bluetooth_off).takeIf { relay.waitingForBluetooth } ?: "Bluetooth") {
                runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                    .onFailure { alert(getString(R.string.s_permission_denied)) }
            }), space(top = 8))
            addConnectionReport(panel)
            return
        }
        val networkSetup = detail == Detail.NETWORK_SETUP
        val methods = detail == Detail.AUDIO_SETUP || networkSetup
        val twoWayAudio = supportsPstn && display.active == CallAudio.Status.TWO_WAY && !display.busy && display.error == null
        val canTest = supportsPstn && display.active.canTestAudio() && !display.busy && display.error == null &&
            display.connected && display.callSharing
        panel.removeAllViews()
        if (!methods && display.calibrationPanel) {
            addCalibrationPanel(panel, canTest)
            return
        }
        val ready = canTest && (twoWayAudio || display.calibratedRoute != null)
        val wirelessOff = supportsPstn && canResumeWirelessAudio(display.configured, display.paired,
            display.method, display.active, display.busy) && LocalAdb.wirelessEnabled(this) == false
        val info = when {
            display.busy && startingRoot && !display.rootGranted -> R.string.s_audio_root_request
            display.busy && startingRoot -> R.string.s_audio_root_starting
            display.busy -> null
            wirelessOff -> R.string.s_wireless_resume
            !supportsPstn -> R.string.s_audio_unsupported_short
            twoWayAudio && !display.connected -> R.string.s_audio_receiver_needed_detail
            twoWayAudio && !display.callSharing -> R.string.s_audio_sharing_needed_detail
            ready && display.calibratedRoute != null -> null
            ready -> R.string.s_ui_test_ready
            display.active == CallAudio.Status.LISTEN -> R.string.guide_live_check
            display.configured && !relay.running -> R.string.s_audio_resume_info
            display.configured && display.shizuku && display.active == null -> when (display.automaticIssue) {
                ShizukuIssue.INACTIVE -> R.string.s_audio_shizuku_start
                ShizukuIssue.DENIED -> R.string.s_audio_shizuku_denied
                ShizukuIssue.UNSUPPORTED -> R.string.s_audio_shizuku_unsupported
                ShizukuIssue.BIND_TIMEOUT -> R.string.s_shizuku_timeout
                ShizukuIssue.REQUEST_FAILED -> R.string.s_shizuku_request_failed
                else -> R.string.s_audio_shizuku_failed
            }
            legacyRecorderSdk() && !display.configured -> R.string.s_recorder_test
            !display.configured -> R.string.s_audio_setup_info
            else -> R.string.s_audio_two_way_required
        }
        val title = when {
            networkSetup -> getString(if (display.busy) R.string.s_sender_network_starting else R.string.s_sender_network_setup)
            wirelessOff -> display.title
            display.error == R.string.s_audio_port_help -> getString(R.string.s_audio_port_failed)
            display.error != null -> getString(R.string.s_audio_setup_failed)
            twoWayAudio && !display.connected -> getString(R.string.s_audio_receiver_needed)
            twoWayAudio && !display.callSharing -> getString(R.string.s_audio_sharing_needed)
            ready -> getString(R.string.s_audio_ready_for_calls)
            else -> display.title
        }
        val action = if (methods || display.busy) null else when {
            twoWayAudio || ready -> null
            !supportsPstn -> R.string.s_ui_ready_methods to ::openAudioSetup
            wirelessOff -> R.string.s_open_dev to ::resumeWirelessAudio
            display.configured && display.method != null -> R.string.s_audio_restart to { restartAudio(display.method) }
            else -> R.string.s_setup_audio to ::openAudioSetup
        }
        if (networkSetup && !display.busy && display.error == null) {
            panel.addView(body(getString(R.string.s_sender_network_setup_detail)), space())
        } else if (!methods && !calibrating || methods && (!supportsPstn || display.busy || display.error != null)) {
            val description = if (wirelessOff && !methods) info else
                display.error ?: if (networkSetup) R.string.s_sender_network_setup_detail else info
            val icon = if (networkSetup) R.drawable.ic_link else R.drawable.ic_headset
            if (!methods && !display.busy) {
                val controls = stack().apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    if (supportsPstn) addView(actionRow(
                        actionButton(getString(R.string.s_real_audio_title), ::chooseTest)
                    ), space())
                    action?.let { (label, run) ->
                        addView(actionButton(getString(label), run), space(top = 8))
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
            return
        }
        run {
            val rows = linkedMapOf<CallAudio.Setup.Method, SettingsRow>()
            if (!networkSetup && HanoferAudio.matchesDevice()) {
                val detailText = R.string.s_hanofer_test
                panel.addView(settingsGroup(settingsRow(R.drawable.ic_link, getString(R.string.s_audio_root_name),
                    getString(detailText), enabled = !display.busy) {
                    setupAudio(method = CallAudio.Setup.Method.ROOT)
                }), space(top = 12))
                return@run
            }
            val wireless = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            val rootAvailable = offersRoot && (networkSetup || supportsPstn)
            val xiaomi = XiaomiBackground.applies()
            val issue = ShizukuAudioLauncher.issue()
            val shizukuReady = issue == null || issue == ShizukuIssue.DENIED
            val shizukuDetail = shizukuSetupDetail(issue)
            val preferred = recommendedSetupMethod(display.method, wireless, rootAvailable, shizukuReady)
            if (rootAvailable) {
                rows[CallAudio.Setup.Method.ROOT] = settingsRow(R.drawable.ic_link, getString(R.string.s_audio_root_name),
                    getString(if (networkSetup) R.string.s_sender_network_setup_detail else if (android12Audio()) R.string.s_android12_root_test else R.string.s_audio_root_detail),
                    enabled = !display.busy) {
                    setupAudio(method = CallAudio.Setup.Method.ROOT)
                }
            }
            rows[CallAudio.Setup.Method.SHIZUKU] = settingsRow(R.drawable.ic_link, getString(if (display.shizuku) R.string.s_audio_shizuku_restart
                else R.string.s_audio_shizuku), getString(shizukuDetail),
                enabled = !display.busy, action = ::setupShizukuAudio)
            if (wireless) rows[CallAudio.Setup.Method.WIRELESS] = settingsRow(R.drawable.ic_settings,
                getString(R.string.s_ui_wireless_method),
                getString(if (display.paired) R.string.s_wireless_paired else R.string.s_ui_wireless_method_detail),
                enabled = !display.busy) {
                if (display.canStart) setupAudio() else showWirelessInstructions()
            }
            rows[CallAudio.Setup.Method.USB] = settingsRow(R.drawable.ic_devices, getString(R.string.s_ui_usb_method),
                getString(R.string.s_audio_usb_detail), enabled = !display.busy, action = ::setupUsbAudio)
            panel.addView(groupLabel(R.string.ez_section_recommended), space(top = 12))
            panel.addView(settingsGroup(rows.getValue(preferred)), space(top = 8))
            if (shizukuDetail == R.string.s_shizuku_allow) {
                panel.addView(textButton(getString(R.string.s_shizuku_no_prompt)) {
                    AudioSetupDiagnostics.shizukuAttempt(this, ShizukuIssue.NO_PROMPT)
                    shizukuNotice(R.string.s_audio_shizuku_denied, missingPrompt = true)
                }.apply { isEnabled = !display.busy }, space(top = 8))
            }
            if (!xiaomi && !otherMethods && display.error == null) {
                panel.addView(textButton(getString(R.string.ez_section_alternatives)) {
                    otherMethods = true
                    shownAudio = null
                    renderAudio()
                }, space(top = 8))
                return@run
            }
            panel.addView(groupLabel(R.string.ez_section_alternatives), space(top = 20))
            val alternatives = rows.filterKeys { it != preferred }.values.toMutableList()
            if (wireless && display.canStart) {
                alternatives.add(settingsRow(R.drawable.ic_link, getString(R.string.s_audio_enter_port),
                    getString(R.string.s_audio_port_help), enabled = !display.busy) { showConnectPort { setupAudio(it) } })
            }
            panel.addView(settingsGroup(*alternatives.toTypedArray()), space(top = 8))
            if (wireless && display.canStart) {
                panel.addView(textButton(getString(R.string.s_pair_wireless), ::showWirelessInstructions)
                    .apply { isEnabled = !display.busy }, space())
            }
        }
        if (networkSetup) return
        panel.addView(groupLabel(R.string.s_ui_call_controls_group), space(top = 20))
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
    }

    private fun openSenderPage(next: Page) {
        detail = null
        if (navigation.selectedItemId == next.menuId) renderPage() else navigation.selectedItemId = next.menuId
    }

    private val wirelessSettings = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        // Only resume the existing, paired method after the owner enables it in Android.
        if (canResumeWirelessAudio(CallAudio.Setup.enabled(this), WirelessPairing.isPaired(this),
                CallAudio.Setup.method(this), liveAudio(), audioBusy) && LocalAdb.wirelessEnabled(this) == true) setupAudio()
    }

    private fun resumeWirelessAudio() {
        runCatching { wirelessSettings.launch(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            .onFailure { alert(getString(R.string.s_wireless_open_help)) }
    }

    private fun restartAudio(method: CallAudio.Setup.Method) = when (method) {
        CallAudio.Setup.Method.SHIZUKU -> setupShizukuAudio()
        CallAudio.Setup.Method.USB -> setupUsbAudio()
        else -> setupAudio(method = method)
    }

    private data class GuideTestDisplay(
        val phase: CallAudioCalibration.Phase,
        val route: CallAudioCalibration.Route?,
        val progress: CallAudioCalibration.Progress?,
        val ready: Boolean,
        val reporting: Boolean,
        val doctor: List<Pezhvak> = RelayState.pezhvak,
        val doctorReceiver: String? = RelayState.pezhvakReceiver
    )

    private fun renderGuideAudio() {
        if (detail != Detail.GUIDE) return
        if (step?.needsPstnAudio == true && !supportsPstnCallAudio()) {
            setGuideAction(R.string.s_ui_finish_guide, action = ::finishGuide)
            return
        }
        if (step == Step.AUDIO) {
            guideAudioStatus?.text = setupAudioError?.let(::getString)?.takeUnless { audioBusy } ?: audioTitle()
            if (!audioBusy && liveAudio().canTestAudio()) {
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
        val ready = !audioBusy && RelayState.current.connected && liveAudio().canTestAudio() &&
            incomingTestAllowed()
        val display = GuideTestDisplay(phase, calibration.route, calibration.progress(), ready, connectionReporting)
        if (shownGuideTest == display) return
        shownGuideTest = display
        panel.removeAllViews()
        addCalibrationPanel(panel, ready, guide = true)
        guideAction.removeAllViews()
        if (calibration.running || phase == CallAudioCalibration.Phase.WAITING) {
            guideAction.visibility = View.GONE
        } else setGuideAction(R.string.s_ui_finish_guide, action = ::finishGuide)
    }

    private fun stepName(route: CallAudioCalibration.Route): String {
        val name = simLabel(route.sim) ?: if (route.method.reduced) methodLabel(route)!! else getString(audioModeLabel(route.normal))
        return "$name · ${route.media.name}"
    }

    private fun simLabel(sim: SimPath): String? = when (sim) {
        SimPath.SYSTEM -> null
        SimPath.RX -> "RX"
        SimPath.TX -> "TX"
        SimPath.BOTH -> "RX + TX"
        SimPath.TX_48 -> "TX 48 kHz"
        SimPath.TX_8 -> "TX 8 kHz"
        SimPath.TX_16 -> "TX 16 kHz"
        SimPath.CALL_RX -> "RX · VOICE_CALL"
    }

    private fun addTestProgress(panel: LinearLayout, state: CallAudioCalibration.Progress?) {
        if (state == null || state.total == 0) return
        val title = getString(if (state.current == null) R.string.s_test_tested else R.string.s_test_step,
            state.number, state.total)
        panel.addView(groupLabel(R.string.s_test_step, title), space())
        state.current?.let {
            panel.addView(sectionTitle(stepName(it), R.style.TextAppearance_ezcall_HeadlineSmall).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                contentDescription = "$title · ${stepName(it)}"
            }, space(top = 4))
        }
        panel.addView(LinearProgressIndicator(this).apply {
            max = state.total
            progress = if (RelayState.calibration.phase == CallAudioCalibration.Phase.PASSED) state.total else state.finished.size
            trackThickness = dp(6)
            trackCornerRadius = dp(3)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, space(top = 12))
    }

    private fun addTestHistory(panel: LinearLayout, state: CallAudioCalibration.Progress?) {
        if (state == null || state.finished.isEmpty()) return
        panel.addView(groupLabel(R.string.s_test_results), space(top = 20))
        val list = stack()
        state.finished.forEachIndexed { index, step ->
            val outcome = when (step.outcome) {
                CallAudioCalibration.Outcome.VERIFIED -> R.string.s_test_verified
                CallAudioCalibration.Outcome.MANUAL -> R.string.s_method_saved_manually
                CallAudioCalibration.Outcome.INTERNAL -> R.string.s_test_internal
                CallAudioCalibration.Outcome.NO_PLAYBACK -> R.string.s_test_no_playback
                CallAudioCalibration.Outcome.MIC_INACTIVE -> R.string.s_pezhvak_unconfirmed
                CallAudioCalibration.Outcome.MIC_SILENT -> R.string.s_pezhvak_silent
                CallAudioCalibration.Outcome.MIC_REPLY -> R.string.s_pezhvak_reply
                CallAudioCalibration.Outcome.MEDIA_GAP -> R.string.s_pezhvak_gap
                CallAudioCalibration.Outcome.INCONCLUSIVE -> R.string.s_test_inconclusive
            }
            if (index > 0) list.addView(divider(), space())
            list.addView(row().apply {
                ViewCompat.setScreenReaderFocusable(this, true)
                setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
                addView(text(java.text.NumberFormat.getIntegerInstance().format(index + 1),
                    R.style.TextAppearance_ezcall_LabelLarge, color(MaterialR.attr.colorOnSecondaryContainer)).apply {
                    gravity = Gravity.CENTER
                    minWidth = dp(36)
                    minHeight = dp(36)
                    background = rounded(color(MaterialR.attr.colorSecondaryContainer), 18)
                }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
                addView(stack().apply {
                    addView(text(stepName(step.route), R.style.TextAppearance_ezcall_TitleMedium))
                    addView(body(getString(outcome)), space(top = 2))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }, space())
        }
        panel.addView(surfaceCard(list), space(top = 8))
    }

    private fun methodLabel(route: CallAudioCalibration.Route): String? = when (route.method) {
        HandsetMethod.DEFAULT -> null
        HandsetMethod.MUTE -> getString(if (route.normal) R.string.s_method_mute else R.string.s_method_redirect) +
            simLabel(route.sim)?.let { " · $it" }.orEmpty()
        HandsetMethod.LOW -> getString(R.string.s_method_low)
        HandsetMethod.GAIN -> getString(R.string.s_method_gain)
    }

    private fun calibrationText(message: Int): String {
        val label = RelayState.calibration.route?.takeUnless { RelayState.calibration.running }?.let(::methodLabel)
        return listOfNotNull(label, getString(message)).joinToString("\n")
    }

    private fun calibrationMessage(phase: CallAudioCalibration.Phase, ready: Boolean) = when {
        RelayState.calibration.digital && phase == CallAudioCalibration.Phase.WAITING -> R.string.s_digital_steps
        phase == CallAudioCalibration.Phase.CONNECTING -> R.string.s_calibration_connecting
        RelayState.calibration.liveConversation && RelayState.calibration.micTrial && RelayState.calibration.running ->
            R.string.s_live_mic_active
        RelayState.calibration.liveConversation && RelayState.calibration.running -> R.string.s_live_speak
        RelayState.calibration.digital && RelayState.calibration.running && RelayState.calibration.downlinkPlayed ->
            R.string.s_test_playback
        RelayState.calibration.digital && RelayState.calibration.running -> R.string.s_digital_active
        RelayState.calibration.digital && phase == CallAudioCalibration.Phase.FAILED -> R.string.s_digital_failed
        RelayState.calibration.acoustic && phase == CallAudioCalibration.Phase.WAITING -> R.string.s_acoustic_steps
        RelayState.calibration.acoustic && RelayState.calibration.running -> R.string.s_acoustic_active
        RelayState.calibration.acoustic && phase == CallAudioCalibration.Phase.FAILED -> R.string.s_acoustic_failed
        else -> speechCalibrationMessage(phase, ready)
    }

    private fun speechCalibrationMessage(phase: CallAudioCalibration.Phase, ready: Boolean) = when (phase) {
        CallAudioCalibration.Phase.IDLE -> when {
            ready -> null
            !incomingTestAllowed() -> R.string.s_audio_sharing_needed_detail
            else -> R.string.s_real_audio_setup
        }
        CallAudioCalibration.Phase.WAITING -> R.string.s_real_audio_dial
        CallAudioCalibration.Phase.CONNECTING -> R.string.s_calibration_connecting
        CallAudioCalibration.Phase.LISTENING -> R.string.s_calibration_listen
        CallAudioCalibration.Phase.SPEAKING -> when {
            RelayState.calibration.number?.microphone?.accepted == true -> R.string.s_pezhvak_live
            RelayState.calibration.number?.microphone != null -> R.string.s_pezhvak_wait
            RelayState.calibration.number?.checkingSpeech == true -> R.string.s_test_checking
            else -> R.string.s_calibration_speak
        }
        CallAudioCalibration.Phase.INTERNAL -> R.string.s_digital_local
        CallAudioCalibration.Phase.PASSED -> if (RelayState.calibration.progress()?.finished?.lastOrNull()?.outcome ==
            CallAudioCalibration.Outcome.MANUAL) R.string.s_method_saved_manually
            else if (RelayState.calibration.passedMicTrial) R.string.s_mic_trial_passed
            else if (RelayState.calibration.micPassed) R.string.s_pezhvak_done else R.string.s_pezhvak_legacy
        CallAudioCalibration.Phase.FAILED -> when (RelayState.calibration.progress()?.finished?.lastOrNull()?.outcome) {
            CallAudioCalibration.Outcome.MIC_SILENT -> R.string.s_pezhvak_no_input
            CallAudioCalibration.Outcome.MIC_INACTIVE, CallAudioCalibration.Outcome.MIC_REPLY,
            CallAudioCalibration.Outcome.MEDIA_GAP -> R.string.s_pezhvak_inconclusive
            else -> R.string.s_calibration_failed
        }
        CallAudioCalibration.Phase.SPEECH_UNAVAILABLE -> R.string.s_calibration_speech_unavailable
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
        val modes = CallAudioMode.entries.filter { it == CallAudioMode.NORMAL || supportsHandsetAudioIsolation() }
        val current = UplinkHealth.overrides(this, receiver)
        choosePreferredAudioValue(R.string.s_audio_mode, audioModeLabel(preferredNormal), modes, current.mode,
            { audioModeLabel(it == CallAudioMode.NORMAL) }) { mode ->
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

    // Pezhvak uses an incoming call. Outbound dialing permission is independent.
    private fun incomingTestAllowed() = callSharingReady() && hasPermission(permission.ANSWER_PHONE_CALLS)

    private fun realAudioTestInstructions() = (guidedSteps + R.string.s_test_manual_detail)
        .joinToString("\n\n") { getString(it) }

    private fun openRealAudioTest() {
        RelayState.calibration.dismissResult()
        saveStep(Step.CALL_TEST)
        if (detail == Detail.GUIDE) renderPage() else showDetail(Detail.GUIDE)
    }

    private var modelDownload: ModalSheetDialog? = null
    private var removingModel = false

    private fun refreshDigitModel() {
        shownAudio = null
        shownGuideTest = null
        renderAudio()
    }

    private fun removeDigitModel() {
        ModalSheetBuilder(this).setTitle(R.string.digits_remove).setMessage(R.string.digits_remove_hint)
            .setNegativeButton(R.string.ez_cancel, null)
            .setDestructiveButton(R.string.digits_remove) { _, _ ->
                if (RelayState.calibration.running || RelayState.calibration.phase == CallAudioCalibration.Phase.WAITING)
                    return@setDestructiveButton
                removingModel = true
                refreshDigitModel()
                PersianDigits.remove(applicationContext) { success ->
                    runOnUiThread {
                        removingModel = false
                        if (!isDestroyed && !isFinishing) {
                            refreshDigitModel()
                            if (!success) alert(getString(R.string.digits_remove_failed))
                        }
                    }
                }
            }.show()
    }

    private fun downloadDigitModel(ready: () -> Unit) {
        if (modelDownload != null) return
        val bar = LinearProgressIndicator(this).apply { max = 100 }
        val label = body(getString(R.string.digits_start))
        val dialog = ModalSheetBuilder(this).setTitle(R.string.digits_title).setView(stack().apply {
            addView(label, space())
            addView(bar, space(top = 16))
        }).setNegativeButton(R.string.ez_cancel, null).create()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        modelDownload = dialog
        dialog.setOnDismissListener {
            cancelled.set(true)
            if (modelDownload === dialog) {
                modelDownload = null
                if (!isDestroyed && !isFinishing) refreshDigitModel()
            }
        }
        dialog.show()
        PersianDigits.install(applicationContext, progress = { percent ->
            runOnUiThread {
                if (dialog.isShowing && modelDownload === dialog) {
                    bar.progress = percent
                    label.text = if (percent == 100) getString(R.string.digits_check)
                        else getString(R.string.digits_progress, percent)
                }
            }
        }, cancelled = cancelled::get) { success ->
            runOnUiThread {
                if (modelDownload !== dialog || !dialog.isShowing || isFinishing || isDestroyed) return@runOnUiThread
                modelDownload = null
                dialog.dismiss()
                refreshDigitModel()
                if (success) ready()
                else ModalSheetBuilder(this).setTitle(R.string.digits_title).setMessage(R.string.digits_failed)
                    .setNegativeButton(R.string.ez_cancel, null)
                    .setPositiveButton(R.string.digits_retry) { _, _ -> downloadDigitModel(ready) }.show()
            }
        }
    }

    private fun armAudioCalibration(minimumVolume: Boolean = false, micTrial: Boolean = false,
                                    liveConversation: Boolean = false) {
        if (runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(true)) {
            ModalSheetBuilder(this).setTitle(R.string.s_real_audio_title)
                .setMessage(R.string.s_real_audio_end_first).setPositiveButton(android.R.string.ok, null).show()
            return
        }
        fun start(receiver: String?) {
            if (!liveConversation && receiver != null && !PersianDigits.installed(this)) {
                ModalSheetBuilder(this).setTitle(R.string.digits_title).setMessage(R.string.digits_hint)
                    .setNegativeButton(R.string.ez_cancel, null)
                    .setPositiveButton(R.string.digits_download) { _, _ ->
                        downloadDigitModel {
                            if (runCatching { getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(true)) {
                                alert(getString(R.string.s_real_audio_end_first))
                            } else if (!RelayState.calibration.running &&
                                RelayState.calibration.phase != CallAudioCalibration.Phase.WAITING) start(receiver)
                        }
                    }.show()
                return
            }
            RelayService.armAudioCalibration(receiver, micTrial = micTrial, minimumVolume = minimumVolume,
                liveConversation = liveConversation)
            scroll.smoothScrollTo(0, 0)
        }
        val receivers = RelayService.calibrationReceivers()
        if (RelayState.pezhvak.firstOrNull() in listOf(Pezhvak.READY, Pezhvak.REPAIRED)) {
            RelayState.pezhvakReceiver?.takeIf { it in receivers }?.let { start(it); return }
        }
        if (receivers.size <= 1) {
            start(receivers.singleOrNull())
            return
        }
        val devices = pairedReceiverDevices(RelayState.current).associateBy { it.id }
        val names = receivers.map { id ->
            val suffix = id.takeLast(4)
            devices[id]?.name?.let { getString(R.string.s_paired_device_named, deviceLabel(it), suffix) }
                ?: getString(R.string.s_paired_device_number, suffix)
        }
        ModalSheetBuilder(this).setTitle(R.string.s_calibration_choose_receiver)
            .setItems(names.toTypedArray()) { _, index -> start(receivers[index]) }
            .setNegativeButton(R.string.ez_cancel, null).show()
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
            bluetooth?.isEnabled != true && receiver?.legacy != false -> LinkIssue.BLUETOOTH_OFF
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

    private val saveReport = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) collectReport(uri) }

    private fun offerReportFile(limited: Boolean = false) {
        if (connectionReporting) return
        ModalSheetBuilder(this).setTitle(if (limited) R.string.s_connection_report_daily else R.string.s_report_save)
            .setMessage(R.string.s_report_file_notice)
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.s_report_save) { _, _ -> saveReport.launch(DeviceProfile.reportFileName(Build.MODEL.orEmpty())) }
            .show()
    }

    private fun sendConnectionReport() {
        if (connectionReporting) return
        if (reportCoolingDown(this)) return offerReportFile(limited = true)
        val preferences = getPreferences(Context.MODE_PRIVATE)
        if (preferences.getBoolean("shared_connection_report_upload_accepted", false)) {
            collectReport()
            return
        }
        ModalSheetBuilder(this).setTitle(R.string.s_connection_report)
            .setMessage(R.string.s_shared_report_notice)
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.s_connection_report_acknowledge) { _, _ ->
                preferences.edit().putBoolean("shared_connection_report_upload_accepted", true).apply()
                collectReport()
            }.show()
    }

    private fun collectReport(destination: android.net.Uri? = null) {
        if (connectionReporting) return
        val context = applicationContext
        val upload = uploadConnectionReport
        val main = android.os.Handler(mainLooper)
        SenderTasks.connectionReport.start {
            val collected = java.util.concurrent.CountDownLatch(1)
            var receivers = emptyList<JSONObject>()
            main.post {
                RelayService.collectDiagnosticReports {
                    receivers = it
                    collected.countDown()
                }
            }
            collected.await(10, java.util.concurrent.TimeUnit.SECONDS)
            val reports = receivers
            val test = ConnectionCheck.latestReport(context)?.let { JSONObject(it.toString()) }
            if (destination != null) {
                val saved = runCatching {
                    val data = DeviceProfile.cloudReport(context, test, reports, localFile = true).current
                    checkNotNull(context.contentResolver.openOutputStream(destination, "wt")).use { it.write(data) }
                }
                if (saved.isSuccess) SenderTasks.ReportResult.SAVED else SenderTasks.ReportResult.SAVE_FAILED
            } else if (!upload(context, test, reports)) SenderTasks.ReportResult.SEND_FAILED
            else if (reports.isEmpty()) SenderTasks.ReportResult.SENDER_ONLY else SenderTasks.ReportResult.SENT
        }
        renderLink(RelayState.current)
        renderAudio()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        renderAudio()
        if (detail == null && page == Page.CONNECTION && step == null && PairedReceivers.exists(this) &&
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

    private fun showManualWirelessPairing() {
        fun digits(secret: Boolean) = TextInputEditText(this).apply {
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩")
            setRawInputType(InputType.TYPE_CLASS_NUMBER or (if (secret) InputType.TYPE_NUMBER_VARIATION_PASSWORD else 0))
            if (secret) transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val code = digits(true)
        val port = digits(false)
        val codeField = TextInputLayout(this).apply {
            hint = getString(R.string.s_wireless_code)
            addView(code, space())
        }
        val portField = TextInputLayout(this).apply {
            hint = getString(R.string.s_wireless_pair_port)
            addView(port, space())
        }
        val dialog = ModalSheetBuilder(this).setTitle(R.string.s_wireless_manual)
            .setView(stack().apply {
                addView(body(getString(R.string.s_wireless_manual_help)), space())
                addView(codeField, space(top = 12))
                addView(portField, space(top = 8))
            })
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.ez_continue, null)
            .show()
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = code.text.toString()
            val entry = WirelessPairing.manualEntry(value, port.text.toString())
            codeField.error = null
            portField.error = null
            if (entry == null) {
                if (value.length != 6) codeField.error = getString(R.string.s_wireless_code)
                else portField.error = getString(R.string.s_audio_port_invalid)
                return@setOnClickListener
            }
            code.text?.clear()
            dialog.dismiss()
            android.widget.Toast.makeText(this, R.string.s_wireless_pairing, android.widget.Toast.LENGTH_SHORT).show()
            WirelessPairing().pairManually(this, entry) { result ->
                if (!isFinishing && !isDestroyed) {
                    renderAudio()
                    android.widget.Toast.makeText(this, result, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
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
                    val restricted = XiaomiBackground.applies() && detail != Detail.NETWORK_SETUP &&
                        supportsPstnCallAudio() && runCatching {
                            ShizukuAudioLauncher.restrictedAudio(Shizuku.getUid(), Shizuku::checkRemotePermission)
                        }.getOrDefault(false)
                    if (restricted) {
                        AudioSetupDiagnostics.shizukuAttempt(this, ShizukuIssue.LIMITED_AUDIO)
                        ModalSheetBuilder(this).setTitle(R.string.s_shizuku_limited)
                            .setMessage(R.string.s_shizuku_xiaomi_debug)
                            .setPositiveButton(R.string.s_open_dev) { _, _ -> openDeveloperOptions() }
                            .setNeutralButton(R.string.ez_continue) { _, _ ->
                                setupAudio(method = CallAudio.Setup.Method.SHIZUKU)
                            }
                            .setNegativeButton(R.string.ez_cancel, null).show()
                    } else setupAudio(method = CallAudio.Setup.Method.SHIZUKU)
                    null
                }
                Shizuku.shouldShowRequestPermissionRationale() -> R.string.s_audio_shizuku_denied
                else -> {
                    Shizuku.requestPermission(SHIZUKU_AUDIO)
                    null
                }
            }
        }.getOrElse {
            if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) R.string.s_shizuku_request_failed
            else R.string.s_audio_shizuku_start
        }
        if (error != null) {
            AudioSetupDiagnostics.shizukuAttempt(this, when (error) {
                R.string.s_audio_shizuku_start -> ShizukuIssue.INACTIVE
                R.string.s_audio_shizuku_unsupported -> ShizukuIssue.UNSUPPORTED
                R.string.s_audio_shizuku_denied -> ShizukuIssue.DENIED
                else -> ShizukuIssue.REQUEST_FAILED
            })
            shizukuNotice(error)
        }
    }

    private fun shizukuNotice(message: Int, missingPrompt: Boolean = false) {
        val title = if (missingPrompt) R.string.s_shizuku_no_prompt else when (message) {
            R.string.s_audio_shizuku_denied -> R.string.s_ui_shizuku_denied_title
            R.string.s_audio_shizuku_unsupported -> R.string.s_ui_shizuku_unsupported_title
            R.string.s_shizuku_request_failed, R.string.s_shizuku_timeout, R.string.s_audio_shizuku_failed -> R.string.s_audio_setup_failed
            else -> R.string.s_ui_shizuku_inactive_title
        }
        val sheet = ModalSheetBuilder(this).setTitle(title).setMessage(message)
        val manager = packageManager.getLaunchIntentForPackage(rikka.shizuku.ShizukuProvider.MANAGER_APPLICATION_ID)
        if (manager != null) {
            sheet.setPositiveButton(R.string.s_shizuku_open) { _, _ ->
                runCatching { startActivity(manager) }.onFailure { alert(getString(R.string.s_audio_shizuku_start)) }
            }.setNegativeButton(R.string.ez_cancel, null)
        } else sheet.setPositiveButton(R.string.s_ok, null)
        val hints = buildList {
            if (message == R.string.s_audio_shizuku_start) {
                add(R.string.s_shizuku_without_wifi)
                if (XiaomiBackground.applies()) add(R.string.s_shizuku_xiaomi_pair)
            } else if (message == R.string.s_audio_shizuku_failed && XiaomiBackground.applies() &&
                runCatching { ShizukuAudioLauncher.isShell(Shizuku.getUid()) }.getOrDefault(false)) {
                add(R.string.s_shizuku_xiaomi_debug)
            }
        }
        if (hints.isNotEmpty()) {
            sheet.setMessage((listOf(message) + hints).joinToString("\n\n") { getString(it) })
            sheet.setNeutralButton(R.string.s_open_dev) { _, _ -> openDeveloperOptions() }
        }
        sheet.show()
    }

    private fun setupAudio(connectPort: Int? = null, method: CallAudio.Setup.Method = CallAudio.Setup.Method.WIRELESS) {
        if (audioBusy) return
        if (method == CallAudio.Setup.Method.WIRELESS && !LocalAdb.hasKey()) {
            alert(getString(R.string.s_wireless_first))
            return
        }
        setupAudioError = null
        val context = applicationContext
        val enableAudio = detail != Detail.NETWORK_SETUP && supportsPstnCallAudio()
        val run = SenderTasks.AudioSetupRun(method, connectPort, usb = false)
        val main = android.os.Handler(mainLooper)
        SenderTasks.audioSetupRun = run
        SenderTasks.audioSetup.start {
            val onRootGranted: (() -> Unit)? = if (method != CallAudio.Setup.Method.ROOT) null else ({
                run.rootGranted = true
                main.post(SenderTasks::changed)
            })
            CallAudio.Setup.start(context, connectPort, method, enableAudio, onRootGranted)
                .also { main.post { RelayState.refreshAudio?.invoke() } }
        }
        renderAudio()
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
        val run = SenderTasks.AudioSetupRun(CallAudio.Setup.Method.USB, null, usb = true)
        cancelUsbSetup = {
            CallAudio.Setup.cancelUsb(request)
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            // A dismissed sheet cancels the wait; its failure is not an error to show.
            if (SenderTasks.audioSetupRun === run && SenderTasks.audioSetup.running) run.canceled = true
            CallAudio.Setup.cancelUsb(request)
            cancelUsbSetup = null
        }
        setupAudioError = null
        val context = applicationContext
        val enableAudio = detail != Detail.NETWORK_SETUP && supportsPstnCallAudio()
        val main = android.os.Handler(mainLooper)
        SenderTasks.audioSetupRun = run
        SenderTasks.audioSetup.start {
            try {
                CallAudio.Setup.awaitUsb(context, request, enableAudio).also { main.post { RelayState.refreshAudio?.invoke() } }
            } finally {
                main.post {
                    if (SenderTasks.audioSetupRun === run && !run.canceled) {
                        dialog.setOnDismissListener(null)
                        cancelUsbSetup = null
                        if (!isDestroyed && dialog.isShowing) dialog.dismiss()
                    }
                }
            }
        }
        renderAudio()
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
            !addingReceiver && !RelayState.current.running && adapter?.isEnabled != true &&
                PairedReceivers(this).records().any { !it.legacy && !it.paused } -> requestNotificationsThenStart()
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
            adapter == null -> {
                addingReceiver = false
                showLinkIssue(R.string.s_no_advertising)
            }
            RelayState.current.running && !addingReceiver -> {
                if (RelayState.current.bluetoothOff) RelayService.retryConnectionTest()
            }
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
        else showManualWirelessPairing()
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
                else if (permissions.any { !hasPermission(it) && shouldShowRequestPermissionRationale(it) }) {
                    // A first denial can still be answered in Android's own prompt; explain why before asking again.
                    val retryingAdd = addingReceiver
                    addingReceiver = false
                    showLinkIssue(R.string.s_nearby_pair)
                    ModalSheetBuilder(this).setTitle(R.string.s_nearby_rationale_title)
                        .setMessage(R.string.s_nearby_rationale)
                        .setNegativeButton(R.string.s_not_now, null)
                        .setPositiveButton(R.string.s_allow_permission) { _, _ ->
                            addingReceiver = retryingAdd
                            requestPermissions(SharingPermissions.nearby(Build.VERSION.SDK_INT), NEARBY)
                        }.show()
                } else {
                    addingReceiver = false
                    showLinkIssue(R.string.s_nearby_pair)
                    appSettings(getString(R.string.s_nearby_pair))
                }
            }
            NOTICE -> startRelay()
            CALL_NOTICE -> {
                renderSharing()
                if (callNotificationsAllowed()) ensureCallAlerts()
            }
            WIRELESS_NOTICE -> {
                if (hasPermission(permission.POST_NOTIFICATIONS)) startWirelessPairing()
                else showManualWirelessPairing()
            }
            SHARE -> if (sharingRequestFromGuide != null) finishSharingRequest()
            SMS_READ_FOR_DELETE, SMS_READ_FOR_MIRROR -> {
                renderSharing()
                if (!hasPermission(permission.READ_SMS)) appSettings(getString(R.string.s_read_sms_permission))
                else if (Feature.SMS.active(this)) {
                    if (requestCode == SMS_READ_FOR_DELETE) allowRemoteSmsDeletion(true) else allowRemoteSmsRead(true)
                }
            }
            SIM_PERMISSION -> if (hasPermission(permission.READ_PHONE_STATE)) chooseDefaultSim()
            TOOLS_PERMISSION -> {
                refreshPhoneToolsPermissions()
                if (missingPhoneToolsPermissions().isNotEmpty()) appSettings(getString(R.string.s_tools_permissions_detail))
            }
            LOCAL_HOTSPOT_PERMISSION -> {
                RelayService.refreshLocalHotspotPermission()
                lastState = null
                render(RelayState.current)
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

    private fun qrView(value: String) = stack().apply {
        val reveal = shortScreen && qrValue != value
        val image = pairingImage(value)
        addView(image, centered(top = 0))
        if (reveal) scroll.doOnNextLayout {
            if (!image.isAttachedToWindow) return@doOnNextLayout
            val bounds = android.graphics.Rect(0, 0, image.width, image.height)
            content.offsetDescendantRectToMyCoords(image, bounds)
            scroll.scrollTo(0, bounds.centerY() - scroll.height / 2)
        }
        if (!plainQr) addView(tonalButton(getString(R.string.s_qr_high_contrast)) {
            plainQr = true
            qrImage = null
            renderLink(RelayState.current)
        }, centered(top = 8))
    }

    private fun pairingImage(value: String) = ImageView(this).apply {
        contentDescription = getString(if (plainQr) R.string.s_qr_high_contrast else R.string.s_qr_label)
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
        val size = dp(if (shortScreen) 236 else 256)
        val code = if (plainQr) SenderPairingCode(value, size) else {
            val logo = BitmapFactory.decodeResource(resources, R.drawable.sender_header_brand)
            val brandPixels = IntArray(logo.width * logo.height)
            logo.getPixels(brandPixels, 0, logo.width, 0, 0, logo.width, logo.height)
            SenderPairingCode(value, size, brandPixels, logo.width)
        }
        return Bitmap.createBitmap(code.pixels, size, size, Bitmap.Config.ARGB_8888).also {
            it.density = resources.displayMetrics.densityDpi
            qrValue = value
            qrImage = it
        }
    }


    private enum class Page(val menuId: Int, val title: Int, val icon: Int) {
        CONNECTION(R.id.sender_nav_connection, R.string.s_connection, R.drawable.ic_link),
        SHARING(R.id.sender_nav_sharing, R.string.s_ui_sharing_tab, R.drawable.ic_devices),
        AUDIO(R.id.sender_nav_audio, R.string.s_ui_audio_tab, R.drawable.ic_headset),
        RECORDINGS(R.id.sender_nav_recordings, R.string.s_ui_recordings_tab, R.drawable.ic_recordings)
    }

    private enum class Detail(val title: Int) {
        WELCOME(R.string.s_ui_welcome_title),
        GUIDE(R.string.s_guide),
        SETTINGS(R.string.ez_settings),
        ADVANCED(R.string.ez_section_advanced),
        SETTINGS_AUDIO(R.string.s_call_audio),
        NOTIFICATIONS(R.string.s_relay_notifications),
        BATTERY(R.string.s_battery_action),
        NETWORK_SETUP(R.string.s_sender_network_setup),
        AUDIO_SETUP(R.string.s_ui_audio_setup_methods)
    }

    private fun row() = LinearLayout(this).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }

    private fun sectionTitle(value: String, appearance: Int) =
        text(value, appearance).apply { ViewCompat.setAccessibilityHeading(this, true) }

    // A Material list header that shows or hides the section below it.
    private fun groupLabel(label: Int, text: String = getString(label)) = sectionTitle(text, R.style.TextAppearance_ezcall_LabelLarge)
        .apply { setTextColor(color(MaterialR.attr.colorOnSurfaceVariant)) }

    private fun artwork(resource: Int) = ImageView(this).apply {
        setImageResource(resource)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun welcomeBrandLockup() = row().apply {
        addView(artwork(R.drawable.sender_welcome_brand), LinearLayout.LayoutParams(dp(52), dp(52)))
        addView(text(getString(R.string.ez_brand), R.style.TextAppearance_ezcall_SenderWordmark, Color.WHITE),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        addView(reportBadge, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    private fun toolbarSenderMark() = FrameLayout(this).apply {
        contentDescription = "${getString(R.string.ez_brand)} ${getString(R.string.s_sender)}"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(artwork(R.drawable.sender_header_brand), FrameLayout.LayoutParams(dp(38), dp(38), Gravity.START or Gravity.TOP))
        addView(text("S", R.style.TextAppearance_ezcall_LabelSmall, color(MaterialR.attr.colorOnPrimaryContainer)).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            background = rounded(color(MaterialR.attr.colorPrimaryContainer), 10).apply {
                setStroke(dp(1), color(MaterialR.attr.colorSurface))
            }
        }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.END or Gravity.BOTTOM))
    }

    private fun headerButton(icon: Int, label: String, action: () -> Unit) =
        MaterialButton(this, null, MaterialR.attr.materialIconButtonStyle).apply {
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
            radius = dp(16).toFloat()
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
            // Large text keeps the leading icon as a landmark, smaller, so the text keeps more of the width.
            val size = dp(when {
                tileIcon && largeText -> 32
                tileIcon -> 44
                largeText -> 20
                else -> 24
            })
            val leadingIcon = if (tileIcon) iconTile(icon, if (largeText) 32 else 44)
                else artwork(icon).apply { setImageDrawable(tinted(icon)) }
            addView(leadingIcon, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(if (largeText) 12 else 16) })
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
        const val CALL_NOTICE = 20
        const val SMS_READ_FOR_DELETE = 21
        const val SMS_READ_FOR_MIRROR = 22
        const val LOCAL_HOTSPOT_PERMISSION = 23
    }
}

internal fun recommendedGuideStep(paired: Boolean, calls: Boolean, supported: Boolean, backgroundReady: Boolean,
                                  audioReady: Boolean) = when {
    !paired -> MainActivity.Step.LINK
    !calls || !supported || !backgroundReady -> MainActivity.Step.SHARING
    !audioReady -> MainActivity.Step.AUDIO
    else -> MainActivity.Step.CALL_TEST
}

internal fun shizukuSetupDetail(issue: ShizukuIssue?) = when (issue) {
    null -> R.string.s_shizuku_ready
    ShizukuIssue.INACTIVE -> R.string.s_shizuku_check
    ShizukuIssue.UNSUPPORTED -> R.string.s_audio_shizuku_unsupported
    ShizukuIssue.DENIED -> R.string.s_shizuku_allow
    else -> R.string.s_shizuku_request_failed
}

internal fun recommendedSetupMethod(
    saved: CallAudio.Setup.Method?, wireless: Boolean, rootAvailable: Boolean, shizukuReady: Boolean
): CallAudio.Setup.Method = when {
    saved == CallAudio.Setup.Method.USB -> saved
    saved == CallAudio.Setup.Method.ROOT && rootAvailable -> saved
    saved == CallAudio.Setup.Method.WIRELESS && wireless -> saved
    shizukuReady -> CallAudio.Setup.Method.SHIZUKU
    wireless -> CallAudio.Setup.Method.WIRELESS
    else -> CallAudio.Setup.Method.USB
}

internal fun canResumeWirelessAudio(configured: Boolean, paired: Boolean, method: CallAudio.Setup.Method?,
                                    active: CallAudio.Status?, busy: Boolean) =
    configured && paired && method == CallAudio.Setup.Method.WIRELESS && active == null && !busy

internal fun wirelessAudioSetupError(error: Throwable, manualPort: Boolean): Int = when {
    error is LocalAdb.WirelessDisabled -> R.string.s_wireless_resume
    error is LocalAdb.PortNotFound -> R.string.s_audio_port_missing
    error is AdbIdentity.Unverified -> R.string.s_audio_unverified
    error is CallAudio.Setup.ComponentNotReady -> R.string.s_audio_component_failed
    manualPort && (error is LocalAdb.ConnectFailed || error is InterruptedException) -> R.string.s_audio_port_help
    else -> R.string.s_audio_failure
}
