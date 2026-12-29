package app.ezcall.receiver

import app.ezcall.android.ReceiverJoinPhase
import app.ezcall.android.ReceiverHotspotSnapshot
import app.ezcall.android.InternetRoutes
import app.ezcall.android.RouteState
import app.ezcall.android.internetOptions
import app.ezcall.android.watchRoute

import android.Manifest.permission
import android.app.NotificationManager
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.Toolbar
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import androidx.core.text.buildSpannedString
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import app.ezcall.android.showCallKeypad
import app.ezcall.android.PairKey
import app.ezcall.android.Support
import app.ezcall.android.UpdatePrompt
import app.ezcall.android.UpdateRole
import app.ezcall.android.languageName
import app.ezcall.android.appearanceName
import app.ezcall.android.phoneClockContext
import app.ezcall.android.showEzcallAppearance
import app.ezcall.android.showEzcallLanguage
import com.google.android.material.R as MaterialR
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDragHandleView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import app.ezcall.android.ModalSheetBuilder
import app.ezcall.android.ConnectionCheck
import app.ezcall.android.Pezhvak
import app.ezcall.android.PezhvakPanel
import app.ezcall.android.LinkIssue
import app.ezcall.android.XiaomiBackground
import app.ezcall.android.ModalSheetDialog
import androidx.core.widget.NestedScrollView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.zxing.RGBLuminanceSource
import java.text.NumberFormat
import java.text.Collator
import java.util.Date
import kotlin.concurrent.thread

internal class IncomingCallActivity : ReceiverActivity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) intent.identifier?.let { ReceiverService.current?.ringPresented(it) }
    }
}

internal const val ANSWER_CALL_NOTIFICATION = "app.ezcall.receiver.ANSWER_CALL_NOTIFICATION"

internal fun Context.receiverCallScreen(id: String, address: String? = null, name: String? = null) =
    Intent(this, IncomingCallActivity::class.java).setIdentifier(id)
        .putExtra("address", address).putExtra("name", name)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

internal fun AppCompatActivity.presentRingingCall(beforeOpen: () -> Unit = {}) {
    val state = ReceiverState
    val call = state.inCall ?: return
    val relay = ReceiverService.current
    if (call.state != "ringing" || !state.paired || state.pendingCall || state.presentedCall == call.id ||
        relay?.awaitingSystemCall == call.id || relay?.systemCalls?.containsKey(call.id) == true ||
        !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
    state.presentedCall = call.id
    beforeOpen()
    startActivity(receiverCallScreen(call.id))
}

internal fun Context.receiverNumberDisplay(number: String) =
    BidiFormatter.getInstance(resources.configuration.locales[0]).unicodeWrap(number, TextDirectionHeuristicsCompat.LTR)

internal fun receiverTestIssue(paired: Boolean, nearby: Boolean, bluetooth: Boolean, location: Boolean) = when {
    !paired -> LinkIssue.NOT_PAIRED
    !nearby -> LinkIssue.PERMISSION_DENIED
    !bluetooth -> LinkIssue.BLUETOOTH_OFF
    !location -> LinkIssue.LOCATION_OFF
    else -> null
}

internal fun receiverConnectionAction(nearbyGranted: Boolean, bluetoothEnabled: Boolean, connected: Boolean, running: Boolean) = when {
    !nearbyGranted -> R.string.r_allow_nearby
    !bluetoothEnabled -> R.string.r_enable_bluetooth
    !connected && !running -> R.string.r_reconnect_now
    else -> 0
}

open class ReceiverActivity : AppCompatActivity() {
    private val appUpdates by lazy { UpdatePrompt(this, UpdateRole.RECEIVER) }
    private val state get() = ReceiverState
    private lateinit var support: Support
    private lateinit var pairKey: PairKey
    private lateinit var dashboard: LinearLayout
    private lateinit var dashboardScreen: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var toolbarSettings: ImageButton
    private lateinit var toolbarBrand: View
    private lateinit var settingsScreen: ScrollView
    private lateinit var settingsContent: LinearLayout
    private lateinit var alertsContent: LinearLayout
    private var alertsOpen = false
    private lateinit var settingsBack: OnBackPressedCallback
    private lateinit var settingsLinkTitle: TextView
    private lateinit var settingsLinkDetail: TextView
    private lateinit var settingsConnectionCard: MaterialCardView
    private lateinit var serverCheckCard: MaterialCardView
    private lateinit var settingsRecovery: SettingRow
    private lateinit var pairedSettings: LinearLayout
    private lateinit var forgetSettings: View
    private lateinit var lineSettings: LinearLayout
    private var displayedRoutes: app.ezcall.android.SimRoutes? = null
    private lateinit var syncSetting: SettingRow
    private lateinit var routeSetting: SettingRow
    private lateinit var testSetting: SettingRow
    private lateinit var pezhvakSetting: SettingRow
    private lateinit var healthPanel: PezhvakPanel
    private lateinit var healthTitle: TextView
    private var recheckDoctor = false
    private var doctorAfterNearby = false
    private var backgroundSetting: SettingRow? = null
    private lateinit var senderBattery: SettingRow
    private lateinit var networkNote: TextView
    private lateinit var vpnSetting: SettingRow
    private lateinit var enableInternet: SettingRow
    private lateinit var internetSwitch: MaterialSwitch
    private lateinit var notificationSetting: SettingRow
    private lateinit var callNotificationSetting: SettingRow
    private var lockScreenSetting: SettingRow? = null
    private lateinit var microphoneSetting: SettingRow
    private lateinit var pairingScreen: ScrollView
    private lateinit var pairingStatus: TextView
    private lateinit var pairingProgress: LinearProgressIndicator
    private lateinit var scanButton: MaterialButton
    private lateinit var photoButton: MaterialButton
    private lateinit var cancelButton: MaterialButton
    private lateinit var pairingRecovery: MaterialButton
    private lateinit var connection: MaterialCardView
    private lateinit var linkRow: LinearLayout
    private lateinit var linkBadge: ImageView
    private lateinit var linkTitle: TextView
    private lateinit var linkDetail: TextView
    private lateinit var linkAction: MaterialButton
    private lateinit var connectionSettingsButton: ImageButton
    private lateinit var nav: BottomNavigationView
    private lateinit var pairingArt: ImageView
    private lateinit var pairingStateArt: ImageView
    private lateinit var brandWordmark: TextView
    private lateinit var pairingTitle: TextView
    private lateinit var callPanel: MaterialCardView
    private lateinit var callFooter: LinearLayout
    private lateinit var sectionTitle: TextView
    private var smsFilter = ""
    private var smsQuery = ""
    private val inboxThreads = InboxThreads()
    private var selectingSms = false
    private val selectedSmsThreads = mutableSetOf<String>()
    private lateinit var contactTools: View
    private lateinit var messageTools: View
    private lateinit var contactAll: Chip
    private lateinit var contactFavorites: Chip
    private lateinit var messageInbox: Chip
    private lateinit var messageUnread: Chip
    private lateinit var messageStarred: Chip
    private lateinit var messageScope: Chip
    private lateinit var selectionBack: OnBackPressedCallback
    private var contactQuery = ""
    private var favoriteContactsOnly = false
    private lateinit var createAction: ExtendedFloatingActionButton
    private lateinit var list: ListView
    private lateinit var emptyPanel: LinearLayout
    private lateinit var emptyIcon: ImageView
    private lateinit var emptyTitle: TextView
    private lateinit var emptyDetail: TextView
    private lateinit var featureStatus: TextView
    private lateinit var adapter: Rows
    private val pairing by lazy { ViewModelProvider(this)[Pairing::class.java] }
    private var photoResult: ((String?) -> Unit)? = null
    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK && state.connected && state.vpnTunnel && state.vpnAllowed)
            ReceiverService.current?.requestVpnShare()
    }

    private fun startVpnTunnel() {
        ModalSheetBuilder(this).setTitle(R.string.vpn_title).setMessage(R.string.vpn_disclosure)
            .setNegativeButton(R.string.ez_cancel, null)
            .setPositiveButton(R.string.vpn_connect) { _, _ ->
                runCatching {
                    val request = android.net.VpnService.prepare(this)
                    if (request != null) vpnPermission.launch(request)
                    else ReceiverService.current?.requestVpnShare()
                }.onFailure { state.vpnError = true; state.changed() }
            }.show()
    }

    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val callback = photoResult
        photoResult = null
        if (uri != null && callback != null) {
            Thread {
                val encoded = runCatching {
                    val source = android.graphics.ImageDecoder.createSource(contentResolver, uri)
                    val bitmap = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val size = info.size
                        require(size.width > 0 && size.height > 0)
                        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize((maxOf(size.width, size.height) / 512).coerceAtLeast(1))
                    }
                    app.ezcall.android.ContactPhoto.jpeg(bitmap)?.let {
                        android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                    }
                }.getOrNull()
                runOnUiThread { if (!isDestroyed) callback(encoded) }
            }.start()
        }
    }

    internal fun choosePhoto(result: (String?) -> Unit) {
        photoResult = result
        photoPicker.launch("image/*")
    }

    private val scanner = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        when (result.resultCode) {
            RESULT_OK -> receiveQr(result.data?.getByteArrayExtra(PairingScannerActivity.CREDENTIAL))
            PairingScannerActivity.CHOOSE_PHOTO -> choosePhoto()
        }
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            openScanner()
        } else {
            ModalSheetBuilder(this).setMessage(R.string.r_scan_camera_permission)
                .setPositiveButton(R.string.r_choose_qr) { _, _ -> choosePhoto() }
                .setNeutralButton(R.string.ez_settings) { _, _ -> openAppSettings() }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }
    private var micAction: ((Boolean) -> Unit)? = null
    private lateinit var screenContent: FrameLayout
    private lateinit var dialBack: OnBackPressedCallback
    private var dialPage: View? = null
    private var dialUpdate: (() -> Unit)? = null
    private var dialDraft: (() -> Bundle)? = null
    private var activeTab = Destination.CALLS
    private var missedOnly = false
    private var reminderDestination: String? = null
    private lateinit var callFilters: View
    private lateinit var allCalls: Chip
    private lateinit var missedCalls: Chip
    private val scrollPositions = IntArray(Destination.entries.size)
    private val scrollOffsets = IntArray(Destination.entries.size)
    private var statusOverride: String? = null
    private var nearbyDenied = false
    private var notificationsDenied = false
    private var microphoneDenied = false
    private var awaitingPair = false
    private var setupAlerts = false
    private lateinit var finishSetupAlerts: MaterialButton
    private var openingQR = false
    private var listData: ReceiverData? = null
    private var callHistoryDetails: Pair<String, ModalSheetDialog>? = null
    private data class SenderContactSheet(val contact: ReceivedContact, val editing: Boolean)
    private val senderContactSheets = mutableMapOf<ModalSheetDialog, SenderContactSheet>()
    private var listAttempts: List<SmsAttempt>? = null
    private var renderedTab: Destination? = null
    private var callPanelContents: List<Any?>? = null
    private lateinit var callScreen: LinearLayout
    private lateinit var syncStatus: LinearLayout
    private lateinit var syncStatusText: TextView
    private lateinit var syncRetry: MaterialButton
    /** The call this incoming-call screen last showed, kept to explain why it closes. */
    private var shownIncomingCall: ReceivedCall? = null
    private var callEndShown = false
    private val closeEndedCall = Runnable { if (!isFinishing) finishAndRemoveTask() }
    private var keyguardRegistered = false
    private val keyguardChanges = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Unlocking or locking changes what the incoming-call screen may show.
            render()
        }
    }
    private val floatDashboardAction get() = resources.configuration.fontScale < 1.3f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (this is IncomingCallActivity) {
            callPanel = card(0)
            callFooter = column().apply {
                setPaddingRelative(dp(24), dp(8), dp(24), dp(16))
                visibility = View.GONE
            }
            toolbar = buildToolbar().apply {
                menu.clear()
                setNavigationIcon(R.drawable.receiver_back)
                setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
                setNavigationOnClickListener { finishAndRemoveTask() }
                visibility = View.GONE
            }
            callScreen = column().apply {
                setBackgroundColor(getColor(R.color.receiver_call_surface))
                addView(toolbar)
                addView(ScrollView(this@ReceiverActivity).apply {
                    isFillViewport = true
                    addView(callPanel)
                }, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(callFooter, fullWidth())
                applyScreenInsets(this)
            }
            setContentView(callScreen)
            render()
            return
        }
        support = Support(this)
        pairKey = PairKey(this)
        if (!BuildConfig.PLAY_DISTRIBUTION) {
            savedInstanceState?.getBundle("pendingUpdate")?.let { appUpdates.restorePending(it) }
        }
        activeTab = Destination.entries.getOrElse(savedInstanceState?.getInt("tab") ?: 0) { Destination.CALLS }
        missedOnly = savedInstanceState?.getBoolean("missedOnly") == true
        contactQuery = savedInstanceState?.getString("contactQuery").orEmpty()
        smsQuery = savedInstanceState?.getString("smsQuery").orEmpty()
        smsFilter = savedInstanceState?.getString("smsFilter").orEmpty()
        favoriteContactsOnly = savedInstanceState?.getBoolean("favoriteContactsOnly") == true
        awaitingPair = savedInstanceState?.getBoolean("awaitingPair") == true
        setupAlerts = savedInstanceState?.getBoolean("setupAlerts") == true
        nearbyDenied = savedInstanceState?.getBoolean("nearbyDenied") == true
        notificationsDenied = savedInstanceState?.getBoolean("notificationsDenied") == true
        microphoneDenied = savedInstanceState?.getBoolean("microphoneDenied") == true
        if (ReceiverService.current == null) {
            state.paired = pairKey.exists()
            val previous = state.data
            val paired = state.paired
            val app = applicationContext
            // Let the service own startup if it starts on resume. Offline readers never remove sync files.
            window.decorView.postDelayed({
                if (isDestroyed || isFinishing || ReceiverService.loadingOrRunning || state.data !== previous) return@postDelayed
                offlineReader.execute {
                    val data = if (paired) ReceiverVault(app).load(removeScratch = false)
                        else ReceiverData(deviceContacts = DeviceContactsStore(app).loadOrEmpty())
                    runOnUiThread {
                        if (!isDestroyed && !isFinishing && !ReceiverService.loadingOrRunning &&
                            state.data === previous && state.paired == paired && pairKey.exists() == paired) {
                            state.data = data
                            state.changed()
                        }
                    }
                }
            }, 200)
        }

        dashboardScreen = column()
        val root = dashboardScreen
        applyScreenInsets(root)
        toolbar = buildToolbar()
        root.addView(toolbar)

        val content = FrameLayout(this)
        screenContent = content
        pairingScreen = buildPairingScreen()
        dashboard = buildDashboard(savedInstanceState)
        alertsOpen = savedInstanceState?.getBoolean("alerts") == true
        settingsScreen = buildSettings()
        settingsBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (setupAlerts) {
                    showSettings(false)
                } else if (alertsOpen) {
                    alertsOpen = false
                    settingsScreen.scrollTo(0, 0)
                    render()
                } else showSettings(false)
            }
        }
        onBackPressedDispatcher.addCallback(this, settingsBack)
        selectionBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = endSmsSelection()
        }
        onBackPressedDispatcher.addCallback(this, selectionBack)
        dialBack = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = closeDial()
        }
        onBackPressedDispatcher.addCallback(this, dialBack)
        settingsBack.isEnabled = savedInstanceState?.getBoolean("settings") == true
        content.addView(pairingScreen, FrameLayout.LayoutParams(-1, -1))
        content.addView(dashboard, FrameLayout.LayoutParams(-1, -1))
        content.addView(settingsScreen, FrameLayout.LayoutParams(-1, -1))
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        render()
        val restoredDial = savedInstanceState?.getBundle("dialDraft")?.takeIf { state.paired || pairKey.exists() }
        restoredDial?.let {
            dial(it.getString("initial").orEmpty(), it.getString("contact"), it)
        }
        if (savedInstanceState == null) openDialRequest(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (this is IncomingCallActivity) {
            if (intent.action == ANSWER_CALL_NOTIFICATION &&
                ReceiverService.current?.canActOnCallNotification(intent.identifier) != true) return
            setIntent(intent)
            render()
            return
        }
        openDialRequest(intent)
    }

    private fun openDialRequest(intent: Intent) {
        if (intent.action == CallReminder.OPEN) {
            reminderDestination = intent.identifier
            closeDial()
            showSettings(false)
            nav.selectedItemId = Destination.CALLS.ordinal + 1
            filterCalls(true)
            return
        }
        if (!state.paired) return
        val pending = dialRequests.take(intent.getStringExtra(DIAL_REQUEST)) ?: return
        val number = receiverDialNumber(pending.first) ?: return
        closeDial()
        showSettings(false)
        dial(number, pending.second)
    }

    private fun applyScreenInsets(root: View) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            val side = dp(((resources.configuration.screenWidthDp - 600) / 2).coerceAtLeast(0))
            view.setPadding(bars.left + side, bars.top, bars.right + side, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun buildToolbar() = MaterialToolbar(this).apply {
        minimumHeight = dp(64)
        setContentInsetsRelative(dp(24), dp(16))
        contentInsetStartWithNavigation = dp(60)
        setPaddingRelative(0, 0, dp(20), 0)
        val brand = row().apply {
            addView(ImageView(this@ReceiverActivity).apply {
                setImageResource(R.drawable.receiver_header_brand)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
            brandWordmark = heading(getString(R.string.r_receiver_name), R.style.TextAppearance_ezcall_TitleLarge).apply {
                textSize = 24f
                typeface = Typeface.create(typeface, 500, false)
            }
            addView(brandWordmark)
            addView(label("R", R.style.TextAppearance_ezcall_LabelMedium,
                MaterialR.attr.colorOnPrimaryContainer).apply {
                contentDescription = getString(R.string.r_receiver)
                gravity = Gravity.CENTER
                minWidth = dp(28)
                minHeight = dp(28)
                setPaddingRelative(dp(7), dp(2), dp(7), dp(2))
                background = rounded(color(MaterialR.attr.colorPrimaryContainer), 9)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        toolbarBrand = brand
        addView(brand, Toolbar.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
        if (this@ReceiverActivity !is IncomingCallActivity) {
            toolbarSettings = iconButton(R.drawable.ic_settings, getString(R.string.ez_settings)) { showSettings(true) }.apply {
                layoutParams = ViewGroup.LayoutParams(dp(48), dp(48))
            }
            menu.add(0, SETTINGS, 0, R.string.ez_settings).apply {
                actionView = toolbarSettings
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            menu.add(DIRECTORY_MENU, 0, 0, androidx.appcompat.R.string.abc_action_menu_overflow_description).apply {
                actionView = iconButton(androidx.appcompat.R.drawable.abc_ic_menu_overflow_material,
                    getString(androidx.appcompat.R.string.abc_action_menu_overflow_description), ::showDirectoryActions).apply {
                    layoutParams = ViewGroup.LayoutParams(dp(48), dp(48))
                }
                setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            }
            menu.setGroupVisible(DIRECTORY_MENU, false)
        }
    }

    private fun showSettings(show: Boolean) {
        setupAlerts = false
        alertsOpen = false
        if (show) {
            closeDial()
            settingsScreen.scrollTo(0, 0)
        }
        settingsBack.isEnabled = show
        render()
    }

    private fun buildPairingScreen() = ScrollView(this).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        addView(column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(24), dp(16), dp(24), dp(24))
            pairingTitle = heading(getString(R.string.ez_pair_phones), R.style.TextAppearance_ezcall_HeadlineLarge).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }
            addView(pairingTitle, fullWidth())
            pairingStatus = label("", R.style.TextAppearance_ezcall_BodyLarge).apply {
                gravity = Gravity.CENTER
                letterSpacing = 0f
                setTextColor(getColor(R.color.receiver_pairing_body))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(pairingStatus, fullWidth(top = 12))
            pairingProgress = LinearProgressIndicator(this@ReceiverActivity).apply {
                isIndeterminate = true
                trackCornerRadius = dp(2)
                setIndicatorColor(Color.WHITE)
                trackColor = 0x52FFFFFF
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(pairingProgress, LinearLayout.LayoutParams(dp(160), dp(4)).apply { topMargin = dp(24) })

            scanButton = pairingButton(getString(R.string.r_scan_qr), click = ::camera)
            photoButton = pairingButton(getString(R.string.r_choose_qr), secondary = true, click = ::choosePhoto)
            cancelButton = pairingButton(getString(R.string.ez_cancel_pairing), secondary = true, click = ::cancelPairing)
            pairingRecovery = pairingButton("", click = ::recoverConnection)
            addView(scanButton, fullWidth(top = 20))
            addView(pairingRecovery, fullWidth(top = 20))
            addView(photoButton, fullWidth(top = 8))
            addView(cancelButton, fullWidth(top = 20))

            pairingArt = ImageView(this@ReceiverActivity).apply {
                setImageResource(R.drawable.receiver_pairing_home)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(pairingArt, LinearLayout.LayoutParams(-1, dp(264)).apply { topMargin = dp(24) })
            pairingStateArt = ImageView(this@ReceiverActivity).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(pairingStateArt, LinearLayout.LayoutParams(-1, dp(168)).apply { topMargin = dp(24) })
        })
    }

    private fun pairingButton(title: String, secondary: Boolean = false, click: () -> Unit) =
        button(title, 0, secondary, click = click).apply {
            minimumHeight = dp(52)
            backgroundTintList = ColorStateList.valueOf(if (secondary) 0x29FFFFFF else Color.WHITE)
            setTextColor(if (secondary) Color.WHITE else getColor(R.color.ezcall_pairing_hero))
            if (secondary) strokeColor = ColorStateList.valueOf(0xB3FFFFFF.toInt())
        }

    private fun buildDashboard(saved: Bundle?) = column().apply {
        val content = FrameLayout(this@ReceiverActivity)
        val header = column().apply { setPaddingRelative(dp(24), dp(8), dp(24), 0) }
        sectionTitle = heading("", R.style.TextAppearance_ezcall_HeadlineLarge)
        header.addView(sectionTitle, fullWidth(bottom = 4))
        allCalls = directoryChip(R.string.history_all) { filterCalls(false) }
        missedCalls = directoryChip(R.string.history_missed_calls) { filterCalls(true) }
        callFilters = HorizontalScrollView(this@ReceiverActivity).apply {
            isHorizontalScrollBarEnabled = false
            addView(row().apply { addView(allCalls); addView(missedCalls, chipSpacing()) })
        }
        header.addView(callFilters, fullWidth(bottom = 8))
        callPanel = card(24)
        header.addView(callPanel, fullWidth(bottom = 12))

        connection = card(20)
        val linkContent = column()
        linkRow = row()
        linkBadge = smallIcon(R.drawable.ic_bluetooth, color(MaterialR.attr.colorOnPrimaryContainer))
        linkRow.addView(linkBadge, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
        linkTitle = heading("", R.style.TextAppearance_ezcall_LabelLarge)
        linkDetail = label("", R.style.TextAppearance_ezcall_BodyMedium)
        linkRow.addView(column().apply {
            isScreenReaderFocusable = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(linkTitle)
            addView(linkDetail, fullWidth(top = 4))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        connectionSettingsButton = iconButton(R.drawable.receiver_forward, getString(R.string.r_settings_connection)) { showSettings(true) }
        linkRow.addView(connectionSettingsButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        linkContent.addView(linkRow, fullWidth())
        linkAction = button("", 0, click = ::recoverConnection)
        linkContent.addView(linkAction, fullWidth(bottom = 12).apply { marginStart = dp(16); marginEnd = dp(16) })
        connection.addView(linkContent)
        header.addView(connection, fullWidth(bottom = 12))

        featureStatus = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        header.addView(featureStatus, fullWidth(bottom = 8))
        syncStatusText = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        syncRetry = MaterialButton(this@ReceiverActivity, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.r_sync_retry)
            isAllCaps = false
            minimumHeight = dp(48)
            setOnClickListener { ReceiverService.current?.sync() }
        }
        syncStatus = row().apply {
            minimumHeight = dp(48)
            addView(syncStatusText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(syncRetry, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            visibility = View.GONE
        }
        header.addView(syncStatus, fullWidth(bottom = 8))
        contactTools = directoryTools(R.string.r_contact_search, contactQuery, { contactQuery = it }) {
            contactAll = directoryChip(R.string.r_contact_all) { favoriteContactsOnly = false; updateDirectoryFilters() }
            contactFavorites = directoryChip(R.string.r_contact_favorites) { favoriteContactsOnly = true; updateDirectoryFilters() }
            addView(contactAll)
            addView(contactFavorites, chipSpacing())
        }
        messageTools = directoryTools(R.string.sms_search, smsQuery, { smsQuery = it }) {
            messageInbox = directoryChip(R.string.sms_inbox) { setSmsFilter("") }
            messageUnread = directoryChip(R.string.sms_unread) { setSmsFilter("unread") }
            messageStarred = directoryChip(R.string.sms_starred) { setSmsFilter("starred") }
            messageScope = directoryChip(R.string.sms_options) { smsOptions() }
            addView(messageInbox)
            addView(messageUnread, chipSpacing())
            addView(messageStarred, chipSpacing())
            addView(messageScope, chipSpacing())
        }
        addView(contactTools, fullWidth())
        addView(messageTools, fullWidth())
        emptyPanel = buildEmptyPanel()
        adapter = Rows()
        list = ListView(this@ReceiverActivity).apply {
            clipToPadding = false
            itemsCanFocus = true
            isVerticalScrollBarEnabled = false
            divider = null
            addHeaderView(header, null, false)
            addFooterView(emptyPanel, null, false)
            adapter = this@ReceiverActivity.adapter
            setOnItemClickListener { parent, _, position, _ -> (parent.getItemAtPosition(position) as? Row)?.open?.invoke() }
            setOnItemLongClickListener { parent, _, position, _ ->
                val activate = (parent.getItemAtPosition(position) as? Row)?.longPress
                activate?.invoke()
                activate != null
            }
        }
        content.addView(list, FrameLayout.LayoutParams(-1, -1))

        createAction = ExtendedFloatingActionButton(this@ReceiverActivity).apply {
            backgroundTintList = ColorStateList.valueOf(color(MaterialR.attr.colorPrimaryContainer))
            setTextColor(color(MaterialR.attr.colorOnPrimaryContainer))
            iconTint = ColorStateList.valueOf(color(MaterialR.attr.colorOnPrimaryContainer))
            stateListAnimator = null
            elevation = 0f
            maxLines = 2
            minimumHeight = dp(56)
            setOnClickListener { newAction() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateListPadding() }
        }
        if (floatDashboardAction) {
            content.addView(createAction, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(20)
                bottomMargin = dp(16)
            })
        }
        addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!floatDashboardAction) {
            addView(createAction, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.END
                marginEnd = dp(20)
                marginStart = dp(20)
                topMargin = dp(4)
                bottomMargin = dp(8)
            })
        }

        nav = BottomNavigationView(this@ReceiverActivity).apply {
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            setLabelMaxLines(2)
            setItemActiveIndicatorColor(ColorStateList.valueOf(color(MaterialR.attr.colorPrimaryContainer)))
            itemTextColor = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(color(androidx.appcompat.R.attr.colorPrimary), color(MaterialR.attr.colorOnSurfaceVariant))
            )
            itemIconTintList = ColorStateList.valueOf(color(MaterialR.attr.colorOnSurface))
            Destination.entries.forEach { tab ->
                menu.add(0, tab.ordinal + 1, 0, tab.title).setIcon(tab.icon)
                    .setContentDescription(getString(tab.title))
            }
            selectedItemId = activeTab.ordinal + 1
            setOnItemSelectedListener { target ->
                storeScrollPosition()
                currentFocus?.let { focused ->
                    getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(focused.windowToken, 0)
                    focused.clearFocus()
                }
                selectingSms = false
                selectedSmsThreads.clear()
                activeTab = Destination.entries[target.itemId - 1]
                render()
                list.adapter = this@ReceiverActivity.adapter
                restoreScrollPosition()
                true
            }
            setOnItemReselectedListener { list.smoothScrollToPosition(0) }
        }
        addView(nav, LinearLayout.LayoutParams(-1, -2))
        saved?.getIntArray("scrollPositions")?.copyInto(scrollPositions)
        saved?.getIntArray("scrollOffsets")?.copyInto(scrollOffsets)
        if (saved != null) list.post { restoreScrollPosition() }
    }

    private fun buildEmptyPanel() = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(64), dp(24), dp(20))
        emptyIcon = smallIcon(activeTab.icon, color(MaterialR.attr.colorOnPrimaryContainer)).apply {
            background = rounded(color(MaterialR.attr.colorPrimaryContainer), 32)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        addView(emptyIcon, LinearLayout.LayoutParams(dp(64), dp(64)))
        emptyTitle = heading("", R.style.TextAppearance_ezcall_TitleLarge).apply { gravity = Gravity.CENTER }
        addView(emptyTitle, fullWidth(top = 12))
        emptyDetail = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant)
            .apply { gravity = Gravity.CENTER }
        addView(emptyDetail, fullWidth(top = 10))
    }

    private fun directoryTools(hint: Int, query: String, changed: (String) -> Unit, filters: LinearLayout.() -> Unit) =
        column().apply {
            setPaddingRelative(dp(20), 0, dp(20), dp(6))
            addView(directorySearch(hint, query) {
                changed(it)
                renderRows()
                list.setSelection(0)
            }, fullWidth())
            addView(HorizontalScrollView(this@ReceiverActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(row().apply(filters), FrameLayout.LayoutParams(-2, -2))
            }, fullWidth(top = 4))
        }

    private fun directoryChip(title: Int, click: () -> Unit) =
        Chip(this, null, MaterialR.attr.chipStyle).apply {
            setText(title)
            isCheckable = true
            isCheckedIconVisible = false
            setEnsureMinTouchTargetSize(true)
            val checked = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            chipBackgroundColor = ColorStateList(checked, intArrayOf(
                color(MaterialR.attr.colorSecondaryContainer), color(MaterialR.attr.colorSurface)
            ))
            setTextColor(ColorStateList(checked, intArrayOf(
                color(MaterialR.attr.colorOnSecondaryContainer), color(MaterialR.attr.colorOnSurfaceVariant)
            )))
            chipStrokeColor = ColorStateList(checked, intArrayOf(Color.TRANSPARENT, color(MaterialR.attr.colorOutlineVariant)))
            chipStrokeWidth = dp(1).toFloat()
            shapeAppearanceModel = shapeAppearanceModel.toBuilder().setAllCornerSizes(dp(18).toFloat()).build()
            setOnClickListener { click() }
        }

    private fun chipSpacing() = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }

    private fun setSmsFilter(value: String) {
        smsFilter = value
        updateDirectoryFilters()
    }

    private fun updateDirectoryFilters() {
        renderRows()
        list.setSelection(0)
    }

    private fun showDirectoryActions() {
        val messages = activeTab == Destination.MESSAGES
        val selected = messages && selectingSms
        val dialog = ModalSheetBuilder(this).setTitle(activeTab.title)
            .setNegativeButton(R.string.ez_close, null).create()
        val actions = column()
        fun action(title: Int, enabled: Boolean = true, run: () -> Unit) {
            actions.addView(dialog.menuButton(getString(title)) {
                dialog.dismiss()
                run()
            }.apply { isEnabled = enabled }, fullWidth())
        }
        if (state.connected && !selected) action(R.string.r_sync, !state.syncing) { ReceiverService.current?.sync() }
        if (messages) {
            action(if (selected) R.string.sms_manage_selected else R.string.sms_options, run = ::smsOptions)
            if (!selected) {
                action(R.string.sms_mark_all_read) {
                    val data = state.data
                    markSmsLocal(data.messages.filter { data.smsLocal.unread(it) &&
                        conversationKey(it.address, data.country) !in data.smsLocal.blocked }.mapTo(mutableSetOf()) { it.id }, true)
                }
                action(if (state.data.smsLocal.quarantineSpam) R.string.sms_guard_off else R.string.sms_guard_on,
                    enabled = state.paired) {
                    changeSmsLocal { it.copy(quarantineSpam = !it.quarantineSpam) }
                    render()
                }
                action(R.string.sms_archived) { setSmsFilter("archived") }
                action(R.string.sms_blocked) { setSmsFilter("blocked") }
            }
        }
        if (!selected) action(R.string.ez_settings) { showSettings(true) }
        dialog.setBody(actions)
        dialog.show()
    }

    private fun renderDirectoryTools() {
        val contacts = activeTab == Destination.CONTACTS
        val messages = activeTab == Destination.MESSAGES
        val open = !settingsBack.isEnabled && (contacts || messages)
        val selected = open && messages && selectingSms
        toolbarBrand.isVisible = !open
        toolbar.title = when {
            selected -> resources.getQuantityString(R.plurals.sms_selection_count, selectedSmsThreads.size, selectedSmsThreads.size)
            open -> getString(activeTab.title)
            else -> null
        }
        toolbar.menu.setGroupVisible(0, !selected && !settingsBack.isEnabled)
        toolbar.menu.setGroupVisible(DIRECTORY_MENU, open)
        selectionBack.isEnabled = selected
        if (selected) {
            toolbar.setNavigationIcon(R.drawable.ic_close)
            toolbar.setNavigationContentDescription(R.string.sms_done)
            toolbar.setNavigationOnClickListener { endSmsSelection() }
        } else if (!settingsBack.isEnabled) toolbar.navigationIcon = null
        sectionTitle.isVisible = !contacts && !messages
        callFilters.isVisible = activeTab == Destination.CALLS
        allCalls.isChecked = !missedOnly
        missedCalls.isChecked = missedOnly
        contactTools.isVisible = contacts
        messageTools.isVisible = messages && !selectingSms
        contactAll.isChecked = !favoriteContactsOnly
        contactFavorites.isChecked = favoriteContactsOnly
        messageInbox.isChecked = smsFilter.isEmpty()
        messageUnread.isChecked = smsFilter == "unread"
        messageStarred.isChecked = smsFilter == "starred"
        messageScope.isVisible = !messageInbox.isChecked && !messageUnread.isChecked && !messageStarred.isChecked
        messageScope.isChecked = messageScope.isVisible
        messageScope.text = when (smsFilter) {
            "blocked" -> getString(R.string.sms_blocked)
            "archived" -> getString(R.string.sms_archived)
            "spam" -> getString(R.string.sms_quarantine)
            else -> smsFilter.removePrefix("folder:")
        }
    }

    override fun onStart() {
        super.onStart()
        state.listeners.add(::render)
        if (this is IncomingCallActivity && !keyguardRegistered) {
            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            keyguardRegistered = runCatching {
                androidx.core.content.ContextCompat.registerReceiver(this, keyguardChanges, filter,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            }.isSuccess
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        ReceiverService.current?.refreshLocalHotspotPermissions()
        if (this is IncomingCallActivity) {
            render()
            return
        }
        if (pairing.hasPending) {
            beginPairing()
        } else if (doctorAfterNearby && pairKey.exists() && ReceiverBluetooth.canScan(this)) {
            runPezhvak()
        } else if (pairKey.exists() && ReceiverService.current == null && ReceiverBluetooth.canScan(this)) {
            startReceiver()
        }
        ReceiverService.current?.refreshLocale()
        if (recheckDoctor && microphoneAllowed()) {
            recheckDoctor = false
            runPezhvak()
        }
        ensureLocalHotspotPrompt()
        backgroundSetting?.let { row ->
            val status = runCatching {
                when {
                    getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted ->
                        R.string.r_background_restricted
                    !getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) ->
                        R.string.r_background_optimized
                    else -> R.string.r_background_status
                }
            }.getOrDefault(R.string.r_background_status)
            row.updateDetail(getString(status))
        }
        render()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (this is IncomingCallActivity) {
            if (hasWindowFocus()) answerFromNotification()
        } else renderCall()
    }

    private fun answerFromNotification() {
        if (intent.action != ANSWER_CALL_NOTIFICATION || isFinishing) return
        intent.action = null
        val id = intent.identifier
        if (id == null || ReceiverService.current?.canActOnCallNotification(id) != true) return
        microphone { allowed ->
            ReceiverService.current?.takeIf { it.canActOnCallNotification(id) }?.answer(id, allowed)
        }
    }

    override fun onStop() {
        state.listeners.remove(::render)
        if (keyguardRegistered) {
            runCatching { unregisterReceiver(keyguardChanges) }
            keyguardRegistered = false
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        ReceiverService.current?.retryDeferredMicrophone()
        if (this is IncomingCallActivity) {
            render()
            answerFromNotification()
            return
        }
        if (activeTab == Destination.CALLS && !settingsBack.isEnabled &&
            state.paired && state.inCall == null && !state.pendingCall) {
            support.remind(R.string.ez_support_prompt, R.string.ez_support_action, android.R.string.cancel, ::openSupport)
        }
    }

    override fun onPause() {
        if (this !is IncomingCallActivity) support.dismissReminder()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (this is IncomingCallActivity) return
        if (!BuildConfig.PLAY_DISTRIBUTION) {
            appUpdates.savePending()?.let { outState.putBundle("pendingUpdate", it) }
        }
        if (list.isLaidOut) storeScrollPosition()
        outState.putInt("tab", activeTab.ordinal)
        outState.putBoolean("missedOnly", missedOnly)
        outState.putString("contactQuery", contactQuery)
        outState.putString("smsQuery", smsQuery)
        outState.putString("smsFilter", smsFilter)
        dialDraft?.let { outState.putBundle("dialDraft", it()) }
        outState.putBoolean("favoriteContactsOnly", favoriteContactsOnly)
        outState.putIntArray("scrollPositions", scrollPositions)
        outState.putIntArray("scrollOffsets", scrollOffsets)
        outState.putBoolean("settings", settingsBack.isEnabled)
        outState.putBoolean("alerts", alertsOpen)
        outState.putBoolean("awaitingPair", awaitingPair)
        outState.putBoolean("setupAlerts", setupAlerts)
        outState.putBoolean("nearbyDenied", nearbyDenied)
        outState.putBoolean("notificationsDenied", notificationsDenied)
        outState.putBoolean("microphoneDenied", microphoneDenied)
    }

    private fun storeScrollPosition() {
        scrollPositions[activeTab.ordinal] = list.firstVisiblePosition
        scrollOffsets[activeTab.ordinal] = list.getChildAt(0)?.top ?: 0
    }

    private fun restoreScrollPosition() {
        val position = scrollPositions[activeTab.ordinal].coerceAtMost(list.count - 1)
        val offset = scrollOffsets[activeTab.ordinal]
        if (position > 0 || offset < 0) list.setSelectionFromTop(position, offset)
    }

    private fun updateListPadding() {
        val bottom = if (floatDashboardAction && createAction.isVisible) maxOf(createAction.height, dp(56)) + dp(36) else dp(16)
        if (list.paddingBottom != bottom) list.setPadding(0, 0, 0, bottom)
    }

    private fun render() {
        val contactWriteDenied = ReceiverService.current?.contactWriteDenied == true
        senderContactSheets.filterValues { (contact, editing) ->
            contact !in state.data.contacts || (editing && contactWriteDenied)
        }.keys.forEach { it.dismiss() }
        callHistoryDetails?.let { (id, dialog) ->
            if (state.data.recentCalls.none { it.id == id }) dialog.dismiss()
        }
        if (this is IncomingCallActivity) {
            val id = intent.identifier
            val call = state.call(id)
            if (state.paired && id != null && (call != null || ReceiverService.current?.isDialing(id) == true)) {
                if (callEndShown) {
                    callEndShown = false
                    callScreen.removeCallbacks(closeEndedCall)
                    callPanelContents = null
                }
                if (call != null) shownIncomingCall = call
                renderCall()
            } else {
                val last = shownIncomingCall
                if (state.paired && last != null && last.id == id) showCallEnded(last) else finishAndRemoveTask()
            }
            return
        }
        val paired = state.paired || pairKey.exists()
        if (!paired) closeDial()
        val settingsOpen = settingsBack.isEnabled
        if (state.inCall != null || state.pendingCall) support.dismissReminder()
        settingsScreen.visibility = visible(settingsOpen)
        pairingScreen.visibility = visible(!settingsOpen && !paired)
        dashboard.visibility = visible(!settingsOpen && paired && dialPage == null)
        val pairScreenVisible = !settingsOpen && !paired
        dashboardScreen.setBackgroundColor(if (pairScreenVisible) getColor(R.color.ezcall_pairing_hero)
            else color(android.R.attr.colorBackground))
        brandWordmark.setTextColor(if (pairScreenVisible) Color.WHITE else color(MaterialR.attr.colorOnSurface))
        toolbarSettings.apply {
            val surface = if (pairScreenVisible) getColor(R.color.receiver_pairing_settings)
                else color(MaterialR.attr.colorSurfaceContainerLow)
            val ink = if (pairScreenVisible) getColor(R.color.receiver_pairing_settings_ink) else color(MaterialR.attr.colorOnSurface)
            setColorFilter(ink)
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(surface, 24), null)
        }
        WindowCompat.getInsetsController(window, dashboardScreen).apply {
            val lightBars = !pairScreenVisible && resources.getBoolean(R.bool.ezcall_light_system_bars)
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }
        if (settingsOpen) {
            toolbar.setNavigationIcon(R.drawable.receiver_back)
            toolbar.setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            toolbar.setNavigationOnClickListener { settingsBack.handleOnBackPressed() }
        } else if (!settingsOpen) {
            toolbar.navigationIcon = null
        }
        if (awaitingPair && paired && state.connected) {
            awaitingPair = false
            if (activeTab != Destination.CALLS) nav.selectedItemId = Destination.CALLS.ordinal + 1
            setupAlerts = true
            settingsBack.isEnabled = true
            showAlerts()
            return
        }
        if (settingsOpen) renderSettings(paired)
        if (!paired) {
            toolbarBrand.isVisible = true
            toolbar.title = null
            toolbar.menu.setGroupVisible(0, !settingsOpen)
            toolbar.menu.setGroupVisible(DIRECTORY_MENU, false)
            selectionBack.isEnabled = false
            renderPairing()
            return
        }
        renderConnection()
        renderCall()
        ensureLocalHotspotPrompt()
        dialUpdate?.invoke()

        if (selectingSms && selectedSmsThreads.isNotEmpty()) {
            selectedSmsThreads.retainAll(state.visibleMessages().mapTo(mutableSetOf()) {
                conversationKey(it.address, state.data.country)
            })
            if (selectedSmsThreads.isEmpty()) selectingSms = false
        }
        renderDirectoryTools()
        val action = when (activeTab) {
            Destination.MESSAGES -> R.string.r_new_sms
            Destination.CALLS -> R.string.r_new_call
            Destination.CONTACTS -> if (state.canWriteContacts) R.string.r_contact_add else 0
        }
        val reason = when {
            action == 0 || !state.connected -> 0
            activeTab == Destination.CALLS && state.inCall != null -> R.string.r_finish_other_call
            activeTab == Destination.CALLS && state.pendingCall -> R.string.r_dialing
            activeTab == Destination.CALLS && !state.canDial -> R.string.r_call_control_needed
            activeTab == Destination.MESSAGES && state.pendingSms -> R.string.r_sending
            activeTab == Destination.MESSAGES && !state.canSendSms -> R.string.r_sms_needs_permission
            else -> 0
        }
        createAction.visibility = visible(action != 0 && state.connected && (activeTab != Destination.CALLS || state.inCall == null) &&
            (activeTab != Destination.MESSAGES || !selectingSms))
        createAction.isEnabled = action != 0 && (activeTab != Destination.CONTACTS || !state.contactPending)
        if (action != 0) {
            val iconOnly = activeTab == Destination.CONTACTS && floatDashboardAction
            createAction.contentDescription = getString(action)
            val label = getString(action)
            if (createAction.text != label || createAction.icon == null) {
                createAction.updateText(label)
                createAction.setIconResource(when (activeTab) {
                    Destination.CONTACTS -> R.drawable.receiver_plus
                    Destination.MESSAGES -> R.drawable.receiver_compose
                    Destination.CALLS -> activeTab.icon
                })
                if (iconOnly) createAction.shrink() else createAction.extend()
            }
        }
        updateListPadding()
        featureStatus.isVisible = createAction.isVisible && reason != 0
        if (featureStatus.isVisible) featureStatus.updateText(getString(reason))
        renderSyncStatus()
        emptyDetail.updateText(getString(when {
            activeTab == Destination.CALLS && missedOnly -> R.string.history_empty_detail
            activeTab == Destination.CONTACTS && (contactQuery.isNotEmpty() || favoriteContactsOnly) ->
                R.string.r_contact_no_matches_detail
            activeTab == Destination.MESSAGES && (smsFilter.isNotEmpty() || smsQuery.isNotEmpty()) -> R.string.sms_search_empty_detail
            state.syncing && activeTab != Destination.CALLS -> R.string.r_sync_progress
            else -> activeTab.emptyDetail
        }))

        if (listData === state.data && listAttempts === state.attempts && renderedTab == activeTab) return
        listData = state.data
        listAttempts = state.attempts
        renderedTab = activeTab
        renderRows()
    }

    private fun renderSyncStatus() {
        val directory = activeTab == Destination.MESSAGES || activeTab == Destination.CONTACTS
        val failed = state.syncFailed && state.connected && !state.syncing
        val last = state.lastSyncedAt
        val text = when {
            failed -> getString(R.string.r_sync_failed_short)
            last != null && !state.syncing -> getString(R.string.r_sync_last, DateUtils.getRelativeTimeSpanString(last,
                System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE))
            else -> ""
        }
        syncStatus.visibility = visible(directory && text.isNotEmpty())
        syncStatusText.updateText(text)
        syncStatusText.setTextColor(color(if (failed) androidx.appcompat.R.attr.colorError else MaterialR.attr.colorOnSurfaceVariant))
        syncRetry.visibility = visible(failed)
        syncRetry.isEnabled = failed && ReceiverService.current != null
    }

    private fun renderPairing() {
        val serviceRunning = ReceiverService.current != null
        if (pairing.hasPending && !serviceRunning && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            beginPairing()
        }
        val scanningRecovery = if (!pairing.hasPending) 0 else when {
            nearbyDenied && !ReceiverBluetooth.hasPermission(this) -> R.string.r_allow_nearby
            ReceiverBluetooth.hasPermission(this) && !ReceiverBluetooth.locationEnabled(this) -> R.string.r_enable_legacy_location
            else -> 0
        }
        val permissionNeeded = scanningRecovery != 0
        val waitingToStart = pairing.hasPending && serviceRunning && !permissionNeeded
        val enrolling = waitingToStart || awaitingPair && (serviceRunning || state.detail.isBlank())
        if (awaitingPair && !enrolling) awaitingPair = false
        val invalid = statusOverride == getString(R.string.r_no_code)
        val feedback = statusOverride ?: state.detail.takeIf(String::isNotBlank)?.let(::receiverNotice)
        val timedOut = !enrolling && feedback == getString(R.string.r_pair_timeout)
        val busy = openingQR || enrolling && statusOverride == null
        val hasPairingState = busy || permissionNeeded || invalid || timedOut
        pairingStateArt.isVisible = hasPairingState
        pairingArt.isVisible = !hasPairingState
        val drawable = when {
            permissionNeeded -> R.drawable.receiver_pairing_permission
            invalid -> R.drawable.receiver_pairing_invalid
            timedOut -> R.drawable.receiver_pairing_timeout
            else -> R.drawable.receiver_pairing_connecting
        }
        pairingStateArt.setImageResource(drawable)
        pairingTitle.setTextAppearance(if (hasPairingState) R.style.TextAppearance_ezcall_HeadlineLarge
            else R.style.TextAppearance_ezcall_DisplaySmall)
        pairingTitle.typeface = Typeface.create(pairingTitle.typeface, 500, false)
        pairingTitle.letterSpacing = 0f
        pairingTitle.setTextColor(Color.WHITE)
        pairingTitle.setText(when {
            enrolling -> R.string.r_pair_connecting
            permissionNeeded -> bluetoothPermissionTitle()
            invalid -> R.string.r_pair_invalid_code
            timedOut -> R.string.r_pair_timed_out
            else -> R.string.ez_pair_phones
        })
        pairingStatus.updateText(when {
            openingQR -> getString(R.string.r_reading_code)
            enrolling && connectionAction() == R.string.r_enable_bluetooth && feedback != null -> feedback
            enrolling -> getString(R.string.r_pair_keep_nearby)
            permissionNeeded && ReceiverBluetooth.needsLocation() -> getString(R.string.r_legacy_location_detail)
            invalid -> getString(R.string.r_pair_scan_sender)
            else -> feedback ?: getString(R.string.r_pair_instructions)
        })
        pairingProgress.isVisible = busy
        scanButton.isVisible = !enrolling && !permissionNeeded
        photoButton.isVisible = !enrolling
        scanButton.isEnabled = !openingQR
        photoButton.isEnabled = !openingQR
        scanButton.setText(if (invalid || timedOut) R.string.r_pair_scan_again else R.string.r_scan_qr)
        photoButton.setText(when {
            permissionNeeded -> R.string.ez_cancel
            timedOut -> R.string.r_pair_back
            else -> R.string.r_choose_qr
        })
        photoButton.setOnClickListener {
            if (permissionNeeded || timedOut) {
                pairing.clear()
                statusOverride = null
                state.detail = ""
                render()
            } else choosePhoto()
        }
        cancelButton.isVisible = enrolling
        cancelButton.isEnabled = ReceiverService.current != null
        val recovery = when {
            permissionNeeded -> scanningRecovery
            enrolling && connectionAction() == R.string.r_enable_bluetooth -> R.string.r_enable_bluetooth
            else -> 0
        }
        pairingRecovery.isVisible = recovery != 0
        if (recovery != 0) pairingRecovery.setText(recoveryLabel(recovery))
    }

    private fun renderConnection() {
        val recovery = connectionAction()
        val connected = state.connected && recovery == 0
        val compact = recovery == 0
        val title = when {
            recovery == R.string.r_allow_nearby -> bluetoothPermissionTitle()
            !compact -> R.string.r_connection_lost
            !connected -> R.string.r_connection_reconnecting
            state.syncing -> R.string.r_connection_syncing
            else -> R.string.r_sender_connected
        }
        val detail = when {
            !compact -> connectionDetail(recovery, connected)
            !connected -> getString(R.string.r_connection_stay_near)
            state.syncing -> getString(R.string.r_connection_syncing_detail)
            else -> ""
        }
        connection.isVisible = activeTab == Destination.CALLS || !connected || state.syncing
        connection.radius = dp(if (compact) 16 else 24).toFloat()
        connection.setCardBackgroundColor(color(when {
            !compact -> MaterialR.attr.colorErrorContainer
            connected -> MaterialR.attr.colorPrimaryContainer
            else -> MaterialR.attr.colorSurfaceContainerHigh
        }))
        val ink = when {
            !compact -> MaterialR.attr.colorOnErrorContainer
            connected -> MaterialR.attr.colorOnPrimaryContainer
            else -> MaterialR.attr.colorOnSurface
        }
        linkRow.minimumHeight = dp(56)
        val verticalInset = if (detail.isEmpty()) 4 else 12
        linkRow.setPaddingRelative(dp(16), dp(verticalInset), dp(8), dp(verticalInset))
        linkBadge.isVisible = compact
        linkBadge.imageTintList = ColorStateList.valueOf(color(ink))
        linkTitle.setTextAppearance(if (compact) R.style.TextAppearance_ezcall_TitleSmall else R.style.TextAppearance_ezcall_TitleLarge)
        linkTitle.setTextColor(color(ink))
        linkDetail.setTextColor(color(ink))
        linkTitle.updateText(getString(title))
        linkDetail.updateText(detail)
        linkDetail.visibility = visible(detail.isNotEmpty())
        connectionSettingsButton.isVisible = connected && !state.syncing
        linkAction.isVisible = !compact
        if (recovery != 0) linkAction.updateText(getString(recoveryLabel(recovery)))
    }

    private fun connectionDetail(recovery: Int, connected: Boolean) = when {
        recovery == R.string.r_enable_legacy_location -> getString(R.string.r_legacy_location_detail)
        recovery == R.string.r_allow_nearby && ReceiverBluetooth.needsLocation() -> getString(R.string.r_legacy_location_detail)
        recovery == R.string.r_allow_nearby -> getString(if (nearbyDenied) R.string.r_nearby_denied else R.string.r_connect_sender)
        recovery == R.string.r_enable_bluetooth -> getString(R.string.r_bt_off)
        recovery == R.string.r_reconnect_now -> statusOverride ?: state.detail.takeIf { it.isNotBlank() }?.let(::receiverNotice)
            ?: getString(R.string.r_reconnect_detail)
        state.syncing && connected -> getString(R.string.r_link_while_syncing)
        connected && state.inCall?.state in setOf("ringing", "active") &&
            state.localHotspot.phase == ReceiverJoinPhase.CONNECTING -> getString(R.string.r_local_hotspot_status_connecting)
        connected && state.inCall?.state in setOf("ringing", "active") &&
            state.localHotspot.phase == ReceiverJoinPhase.BACKOFF -> getString(R.string.r_local_hotspot_status_retrying)
        connected && (state.detail.isBlank() || state.detail == "Connected over Bluetooth.") -> getString(R.string.r_active_bt)
        state.detail.isNotBlank() -> receiverNotice(state.detail)
        else -> getString(R.string.r_searching)
    }

    private fun renderCall() {
        val call = if (this is IncomingCallActivity) {
            state.call(intent.identifier) ?: intent.identifier?.let {
                ReceivedCall(it, intent.getStringExtra("address").orEmpty(), 0, "dialing")
            }
        } else state.inCall
        val name = call?.let {
            val dialName = if (this is IncomingCallActivity) intent.getStringExtra("name") else null
            dialName ?: state.data.name(it.address, getString(R.string.r_unknown))
        }
        val canEnd = call?.let { ReceiverService.current?.canEnd(it.id) } == true
        val prompt = call?.let { ReceiverService.current?.microphonePrompt(it.id) }
        val canTone = prompt == null && call?.let { ReceiverService.current?.canSendTone(it.id) } == true
        val canReply = call?.let { ReceiverService.current?.canReplyToCall(it.id) } == true
        val ending = state.detail == "Ending the call…"
        val callDetail = prompt?.let {
            when {
                !state.microphoneLive -> getString(R.string.r_pezhvak_unmute)
                it is PezhvakTurn.Speak -> getString(R.string.r_pezhvak_say, it.digits.take(1), it.digits.takeLast(1))
                it === PezhvakTurn.Pending -> getString(R.string.r_pezhvak_ready)
                else -> getString(R.string.r_pezhvak_explain)
            }
        } ?: state.callError?.takeIf { it.first == call?.id }?.second?.let(::receiverNotice)
            ?: when {
                call == null -> ""
                state.pendingCall || !state.connected -> receiverNotice(state.detail)
                !canEnd && !state.canEndRealCalls && canOperate(call) -> getString(R.string.r_end_on_sender)
                call.state != "ringing" && !state.syncing -> receiverNotice(state.detail)
                    .takeUnless { it == getString(R.string.r_synced) }.orEmpty()
                else -> ""
            }
        val locked = this is IncomingCallActivity && getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val callContents = listOf(call, name, state.pendingCall, state.canControlCurrentCall, callDetail,
            state.microphoneOffered, state.microphoneAvailable, state.microphoneLive, locked,
            state.connected, state.canControl, state.callControls, state.managedCalls, state.inCall?.id,
            state.callTransport, canEnd, canTone, canReply, ending, prompt)
        if (this !is IncomingCallActivity) presentRingingCall { closeDial() }
        if (callPanelContents == callContents) return
        callPanelContents = callContents
        callPanel.removeAllViews()
        callPanel.visibility = visible(call != null)
        if (call == null) return

        val ringing = call.state == "ringing"
        if (this is IncomingCallActivity) {
            renderCallScreen(call, name.orEmpty(), callDetail, locked, canEnd, canTone, canReply, ending)
            return
        }
        callPanel.setCardBackgroundColor(color(MaterialR.attr.colorPrimaryContainer))
        val ink = MaterialR.attr.colorOnPrimaryContainer
        callPanel.addView(column().apply {
            setPadding(dp(16), dp(16), dp(16), dp(12))
            addView(row().apply {
                addView(badge(R.drawable.ic_call, MaterialR.attr.colorSurface, ink),
                    LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
                addView(column().apply {
                    addView(callStatusLabel(call, R.style.TextAppearance_ezcall_LabelMedium, ink))
                    addView(heading(if (name == call.address) receiverNumberDisplay(call.address) else name.orEmpty(),
                        R.style.TextAppearance_ezcall_TitleLarge, ink))
                    if (call.address.isNotBlank() && name != call.address) {
                        addView(label(receiverNumberDisplay(call.address), R.style.TextAppearance_ezcall_BodyMedium, ink))
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(iconButton(R.drawable.receiver_forward, getString(R.string.r_open_call_alert)) {
                    startActivity(receiverCallScreen(call.id))
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
            })
            if (callDetail.isNotBlank()) addView(label(callDetail, R.style.TextAppearance_ezcall_BodyMedium, ink).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, fullWidth(top = 8))
            pezhvakButton(call)?.let { addView(it, fullWidth(top = 8)) }
            if (state.canControlCurrentCall && canOperate(call)) addView(column().apply {
                if (ringing) addView(button(getString(R.string.r_answer), R.drawable.ic_call) {
                    microphone { ReceiverService.current?.answer(call.id, it) }
                }.apply { isEnabled = !state.pendingCall }, fullWidth())
                microphoneControl(call)?.let { addView(it, fullWidth(bottom = 4)) }
                if (canEnd) addView(button(if (ringing) getString(R.string.r_decline) else getString(R.string.r_end_call), R.drawable.receiver_end, danger = true) {
                    ReceiverService.current?.end(call.id)
                }.apply { isEnabled = !state.pendingCall }, fullWidth(top = if (ringing) 4 else 0))
                if (canReply) addDeclineWithSms(call)
            }, fullWidth(top = 12))
            else if (!ringing && canEnd) addView(button(getString(R.string.r_end_call), R.drawable.receiver_end, danger = true) {
                ReceiverService.current?.end(call.id)
            }, fullWidth(top = 12))
            if (canTone) addView(keypadControl(call, enabled = true), fullWidth(top = 8))
            addRemoteControls(call)
        })
    }

    /** Briefly explains why the incoming-call screen is closing instead of letting it vanish. */
    private fun showCallEnded(last: ReceivedCall) {
        if (callEndShown) return
        callEndShown = true
        val handledElsewhere = state.callError?.let { it.first == last.id && it.second == "This call is being handled on another device." } == true
        val answeredElsewhere = handledElsewhere || last.state == "ringing" && (last.controlOffered == false ||
            state.data.calls.firstOrNull { it.id == last.id }?.kind == CallKind.INCOMING)
        val title = getString(if (answeredElsewhere) R.string.r_call_answered_elsewhere else R.string.r_call_screen_ended)
        callPanelContents = null
        callFooter.visibility = View.GONE
        toolbar.visibility = View.GONE
        callScreen.setBackgroundColor(getColor(R.color.receiver_call_surface))
        callPanel.setCardBackgroundColor(getColor(R.color.receiver_call_surface))
        callPanel.visibility = View.VISIBLE
        callPanel.removeAllViews()
        ViewCompat.setAccessibilityPaneTitle(callScreen, title)
        val name = intent.getStringExtra("name") ?: state.data.name(last.address, getString(R.string.r_unknown))
        callPanel.addView(column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(24), dp(96), dp(24), dp(24))
            addView(badge(if (answeredElsewhere) R.drawable.ic_call else R.drawable.receiver_end,
                MaterialR.attr.colorSurfaceContainerHigh, MaterialR.attr.colorOnSurface),
                LinearLayout.LayoutParams(dp(64), dp(64)))
            addView(heading(title, R.style.TextAppearance_ezcall_HeadlineSmall).apply {
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, fullWidth(top = 16))
            if (last.address.isNotBlank() || name.isNotBlank()) {
                addView(label(if (name == last.address) receiverNumberDisplay(name) else name,
                    R.style.TextAppearance_ezcall_BodyLarge, MaterialR.attr.colorOnSurfaceVariant).apply {
                    gravity = Gravity.CENTER
                }, fullWidth(top = 8))
            }
        })
        callScreen.removeCallbacks(closeEndedCall)
        callScreen.postDelayed(closeEndedCall, 1_500)
    }

    private fun canOperate(call: ReceivedCall) = call.control?.owned != false || call.state == "ringing"

    private fun callStatus(call: ReceivedCall) = when {
        call.state == "dialing" -> R.string.r_calling
        call.state == "held" -> R.string.r_call_held
        call.state == "ringing" && state.managedCalls.values.any { it.state == "active" } -> R.string.r_call_waiting
        call.state == "ringing" -> R.string.r_call_incoming
        else -> R.string.r_call_active
    }

    private fun callStatusLabel(call: ReceivedCall, style: Int, ink: Int) =
        label(getString(callStatus(call)), style, ink).apply {
            if (call.state == "active" && state.inCall?.id == call.id) state.callTransport?.let { transport ->
                val icon = iconDrawable(transport.icon, ink).apply { setBounds(0, 0, dp(16), dp(16)) }
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = dp(6)
                contentDescription = "$text, ${getString(transport.label)}"
            }
        }

    private fun LinearLayout.addRemoteControls(call: ReceivedCall) {
        val control = call.control ?: return
        if (!state.connected || !state.canControl || !state.callControls) return
        fun command(label: Int, icon: Int, id: String, action: String) {
            addView(callTool(label, icon, enabled = !state.pendingCall) {
                if (action in setOf("take", "resume", "swap")) {
                    microphone { ReceiverService.current?.control(id, action, it) }
                } else ReceiverService.current?.control(id, action)
            }, fullWidth(top = 8))
        }
        if (control.take && !control.owned && call.state == "active") {
            command(R.string.r_call_take, R.drawable.ic_call, call.id, "take")
        }
        val ownActive = control.owned && call.state == "active"
        if (ownActive && control.hold) {
            command(R.string.r_call_hold, R.drawable.receiver_hold, call.id, "hold")
        }
        val held = state.managedCalls.values.firstOrNull {
            it.state == "held" && it.control?.let { control -> control.owned && control.hold } == true
        }
        if (held != null && call.state != "ringing") {
            val swap = state.managedCalls.values.any { it.state == "active" && it.control?.owned == true }
            if (swap) command(R.string.r_call_swap, R.drawable.receiver_sync, held.id, "swap")
            else command(R.string.r_call_resume, R.drawable.receiver_resume, held.id, "resume")
        }
        if (ownActive) command(R.string.r_call_handset, R.drawable.ic_call, call.id, "handset")
    }

    private fun renderCallScreen(
        call: ReceivedCall, name: String, detail: String, locked: Boolean, canEnd: Boolean,
        canTone: Boolean, canReply: Boolean, ending: Boolean,
    ) {
        val ringing = call.state == "ringing"
        val status = callStatus(call)
        val pending = state.pendingCall || ending
        toolbar.visibility = View.GONE
        callScreen.setBackgroundColor(getColor(R.color.receiver_call_surface))
        ViewCompat.setAccessibilityPaneTitle(callScreen, getString(status))
        ViewCompat.setAccessibilityPaneTitle(callPanel, null)
        callPanel.setCardBackgroundColor(getColor(R.color.receiver_call_surface))
        callPanel.addView(column().apply {
            setPaddingRelative(dp(24), dp(16), dp(24), dp(12))
            addView(row().apply {
                addView(ImageView(this@ReceiverActivity).apply {
                    setImageResource(R.drawable.receiver_header_brand)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(8) })
                addView(label(getString(R.string.r_call_brand), R.style.TextAppearance_ezcall_TitleSmall))
            }, fullWidth())
            addView(callIdentity(call, name, status, ringing && locked, detail, pending), fullWidth(top = 16))
            pezhvakButton(call)?.let { addView(it, fullWidth(top = 8)) }

            val tools = column().apply {
                val quick = listOfNotNull(
                    microphoneControl(call),
                    if (canTone || (pending && call.allowsTone(state.callControls, legacyAudioReady = false))) {
                        keypadControl(call, enabled = canTone && !pending)
                    } else null,
                )
                if (quick.size == 2 && !stackCallButtons) {
                    addView(row().apply {
                        gravity = Gravity.TOP
                        quick.forEachIndexed { index, control -> addView(control, actionWidth(spacing = index == 0)) }
                    }, fullWidth())
                } else quick.forEach { addView(it, fullWidth(bottom = 4)) }
                addRemoteControls(call)
                if (canReply) addDeclineWithSms(call)
            }
            if (tools.childCount > 0) {
                addView(View(this@ReceiverActivity), LinearLayout.LayoutParams(1, dp(16), 1f))
                addView(tools, fullWidth())
            }
        })
        updateCallFooter(call, canEnd, ending)
    }

    private fun callIdentity(call: ReceivedCall, name: String, status: Int, lockedIncoming: Boolean, detail: String,
                             pending: Boolean) = card(28).apply {
        val ink = MaterialR.attr.colorOnPrimaryContainer
        setCardBackgroundColor(color(MaterialR.attr.colorPrimaryContainer))
        addView(column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(20), dp(20), dp(20), dp(20))
            val known = name.isNotBlank() && name != call.address && call.address.isNotBlank()
            val photo = app.ezcall.android.ContactPhoto.decode(state.data.photo(call.address))
            val avatar = if (photo != null) {
                android.widget.ImageView(this@ReceiverActivity).apply {
                    background = rounded(color(MaterialR.attr.colorSurface), 32)
                    clipToOutline = true
                    setImageBitmap(photo)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            } else if (known) {
                label(initials(name).take(1), R.style.TextAppearance_ezcall_HeadlineMedium, ink).apply {
                    gravity = Gravity.CENTER
                    background = rounded(color(MaterialR.attr.colorSurface), 28)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
            } else badge(R.drawable.ic_call, MaterialR.attr.colorSurface, ink)
            addView(avatar, LinearLayout.LayoutParams(dp(64), dp(64)))
            val title = when {
                name.isNotBlank() && name != call.address -> name
                call.address.isNotBlank() -> receiverNumberDisplay(call.address)
                else -> getString(R.string.r_unknown)
            }
            addView(heading(title, R.style.TextAppearance_ezcall_HeadlineLarge, ink).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.create(typeface, 500, false)
            }, fullWidth(top = 12))
            if (known) addView(label(receiverNumberDisplay(call.address), R.style.TextAppearance_ezcall_BodyLarge, ink).apply {
                gravity = Gravity.CENTER
            }, fullWidth(top = 4))
            addView(label(getString(status), R.style.TextAppearance_ezcall_LabelLarge, ink).apply {
                gravity = Gravity.CENTER
                background = rounded(color(MaterialR.attr.colorSurface), 20)
                setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
            val transport = state.callTransport?.takeIf { state.inCall?.id == call.id && call.acceptsAudio() }
            if (transport != null) {
                addView(label(getString(transport.label), R.style.TextAppearance_ezcall_BodyMedium, ink).apply {
                    gravity = Gravity.CENTER
                    val icon = iconDrawable(transport.icon, ink).apply { setBounds(0, 0, dp(18), dp(18)) }
                    setCompoundDrawablesRelative(icon, null, null, null)
                    compoundDrawablePadding = dp(8)
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
            } else if (call.state == "active" && call.acceptsAudio()) {
                val local = localHotspotStatusText(state.localHotspot)
                if (state.localHotspot.phase == ReceiverJoinPhase.CONNECTING ||
                    state.localHotspot.phase == ReceiverJoinPhase.BACKOFF) {
                    addView(label(local, R.style.TextAppearance_ezcall_BodyMedium, ink).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
                }
            }
            val notice = when {
                detail.isNotBlank() -> detail
                pending -> getString(R.string.r_wait_sender)
                lockedIncoming -> getString(R.string.r_call_from_sender)
                call.state == "active" && call.control?.owned == false -> getString(R.string.r_audio_sender)
                else -> ""
            }
            if (notice.isNotBlank() && notice != getString(status)) {
                addView(label(notice, R.style.TextAppearance_ezcall_BodyMedium, ink).apply {
                    gravity = Gravity.CENTER
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }, fullWidth(top = 8))
            }
            if (pending || call.state == "dialing") addView(LinearProgressIndicator(this@ReceiverActivity).apply {
                isIndeterminate = true
                trackCornerRadius = dp(2)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(112), dp(4)).apply { topMargin = dp(12) })
        })
    }

    private val stackCallButtons get() = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 360

    private fun updateCallFooter(call: ReceivedCall, canEnd: Boolean, ending: Boolean) {
        val actions = receiverPrimaryCallActions(call.state, state.canControlCurrentCall && canOperate(call),
            canEnd, state.pendingCall, ending)
        callFooter.removeAllViews()
        callFooter.isVisible = actions.isNotEmpty()
        val horizontal = actions.size > 1 && !stackCallButtons
        val buttons = if (horizontal) row().apply { gravity = Gravity.BOTTOM } else callFooter
        actions.forEachIndexed { index, action ->
            val end = action.title != R.string.r_answer
            buttons.addView(button(getString(action.title), if (end) R.drawable.receiver_end else R.drawable.ic_call, danger = end) {
                if (end) ReceiverService.current?.end(call.id)
                else microphone { ReceiverService.current?.answer(call.id, it) }
            }.apply {
                minimumHeight = dp(60)
                cornerRadius = dp(28)
                isEnabled = action.enabled
            }, if (horizontal) actionWidth(spacing = index == 0) else fullWidth(top = if (index == 0) 0 else 8))
        }
        if (horizontal) callFooter.addView(buttons, fullWidth())
    }

    private fun callTool(title: Int, icon: Int, enabled: Boolean, click: () -> Unit) =
        button(getString(title), icon, tonal = true, click = click).apply {
            isEnabled = enabled
            minimumHeight = dp(56)
            cornerRadius = dp(20)
        }

    private fun pezhvakButton(call: ReceivedCall): MaterialButton? {
        val service = ReceiverService.current ?: return null
        if (service.microphonePrompt(call.id) !== PezhvakTurn.Invite) return null
        val session = service.numberSession(call.id) ?: return null
        return button(getString(R.string.r_pezhvak_accept), R.drawable.receiver_mic) {
            if (ReceiverService.current === service && service.numberSession(call.id) == session)
                service.acceptPezhvak(call.id)
        }.apply { isEnabled = state.microphoneLive }
    }

    private fun keypadControl(call: ReceivedCall, enabled: Boolean) =
        callTool(R.string.r_call_keypad, R.drawable.receiver_keypad, enabled) {
            val session = ReceiverService.current?.numberSession(call.id)
            val title = if (session != null) R.string.r_number_keypad else R.string.r_call_keypad
            ContextThemeWrapper(this, R.style.ThemeOverlay_ezcall_Receiver_CallKeypad)
                .showCallKeypad(title, numberTest = session != null) {
                    val service = ReceiverService.current
                    if (service != null && service.numberSession(call.id) == session) service.tone(call.id, it)
                }
        }

    private fun microphoneControl(call: ReceivedCall): MaterialButton? {
        if (state.inCall?.id != call.id || !state.microphoneOffered || !call.acceptsAudio() ||
            !state.canControlCurrentCall) return null
        val available = state.microphoneAvailable
        val muted = available && !state.microphoneLive
        val title = if (available) R.string.r_mute else R.string.r_enable_mic
        val icon = if (muted) R.drawable.receiver_mic_off else R.drawable.receiver_mic
        return callTool(title, icon, enabled = !state.pendingCall) {
            if (state.microphoneAvailable) ReceiverService.current?.mute()
            else microphone { ReceiverService.current?.enableMicrophone(call.id, it) }
        }.apply {
            isCheckable = available
            isToggleCheckedStateOnClick = false
            isChecked = muted
            if (muted && isEnabled) {
                backgroundTintList = ColorStateList.valueOf(color(androidx.appcompat.R.attr.colorPrimary))
                val ink = color(MaterialR.attr.colorOnPrimary)
                setTextColor(ink)
                iconTint = ColorStateList.valueOf(ink)
            }
        }
    }

    private fun LinearLayout.addDeclineWithSms(call: ReceivedCall) {
        addView(callTool(R.string.r_decline_with_sms, R.drawable.ic_sms, enabled = true) {
            val field = com.google.android.material.textfield.TextInputLayout(this@ReceiverActivity).apply {
                hint = getString(R.string.sms_reply)
            }
            val input = com.google.android.material.textfield.TextInputEditText(field.context).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
            }
            field.addView(input)
            ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.r_decline_with_sms).setView(field)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.r_decline_with_sms) { _, _ ->
                    if (ReceiverService.current?.declineWithSms(call.id, input.text.toString()) != true) {
                        android.widget.Toast.makeText(this@ReceiverActivity, R.string.r_decline_with_sms_failed,
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                }.show()
        }, fullWidth(top = 8))
    }

    private fun smsOptions() {
        val local = state.data.smsLocal
        if (selectingSms) {
            val ids = state.data.messages.filter { conversationKey(it.address, state.data.country) in selectedSmsThreads }
                .mapTo(mutableSetOf()) { it.id }
            val keys = selectedSmsThreads.toSet()
            val unarchive = keys.isNotEmpty() && keys.all { it in local.archived }
            val unpin = keys.isNotEmpty() && keys.all { it in local.pinned }
            val actions = if (ids.isEmpty()) listOf(R.string.sms_done) else listOf(
                if (unpin) R.string.sms_unpin else R.string.sms_pin,
                if (unarchive) R.string.sms_unarchive else R.string.sms_archive,
                R.string.sms_mark_read, R.string.sms_mark_unread, R.string.sms_delete, R.string.sms_done
            )
            ModalSheetBuilder(this).setTitle(R.string.sms_manage_selected)
                .setItems(actions.map(::getString).toTypedArray()) { _, index ->
                    when (actions[index]) {
                        R.string.sms_pin, R.string.sms_unpin -> {
                            saveSmsSelection { it.copy(pinned = if (unpin) it.pinned - keys else it.pinned + keys) }
                        }
                        R.string.sms_archive, R.string.sms_unarchive -> {
                            saveSmsSelection { it.copy(archived = if (unarchive) it.archived - keys else it.archived + keys) }
                        }
                        R.string.sms_mark_read -> { markSmsLocal(ids, true); endSmsSelection() }
                        R.string.sms_mark_unread -> { markSmsLocal(ids, false); endSmsSelection() }
                        R.string.sms_delete -> confirmSmsDeletion(ids, ::endSmsSelection)
                        else -> endSmsSelection()
                    }
                }.show()
            return
        }
        val choices = mutableListOf("" to getString(R.string.sms_inbox), "unread" to getString(R.string.sms_unread),
            "starred" to getString(R.string.sms_starred), "archived" to getString(R.string.sms_archived),
            "blocked" to getString(R.string.sms_blocked), "spam" to getString(R.string.sms_quarantine))
        choices += local.folders.values.distinct().sorted().map { ("folder:" + it) to it }
        choices += "#select" to getString(R.string.sms_select_conversations)
        if (state.canScheduleSms || state.schedules != null) choices += "#scheduled" to getString(R.string.sms_scheduled)
        ModalSheetBuilder(this).setTitle(R.string.sms_options)
            .setItems(choices.map { it.second }.toTypedArray()) { _, index ->
                when (val choice = choices[index].first) {
                    "#select" -> { selectingSms = true; render(); renderRows() }
                    "#scheduled" -> showSmsSchedules()
                    else -> setSmsFilter(choice)
                }
            }.show()
    }

    private fun endSmsSelection() {
        selectingSms = false
        selectedSmsThreads.clear()
        render()
        renderRows()
    }

    private fun saveSmsSelection(update: (SmsLocal) -> SmsLocal) {
        if (changeSmsLocal(update)) endSmsSelection()
        else android.widget.Toast.makeText(this, R.string.sms_changes_failed, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun scheduleDate(value: Long) = DateUtils.formatDateTime(phoneClockContext(), value,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR)

    private fun showSmsSchedules() {
        val service = ReceiverService.current ?: return
        service.requestSmsSchedules()
        val scheduleList = column()
        val dialog = ModalSheetBuilder(this).setTitle(R.string.sms_scheduled).setView(scheduleList)
            .setNegativeButton(android.R.string.cancel, null).create()
        val renderSchedules = {
            scheduleList.removeAllViews()
            val rows = state.schedules.orEmpty()
            if (rows.isEmpty()) {
                scheduleList.addView(label(getString(if (state.scheduleBusy) R.string.sms_schedule_loading
                    else if (state.schedules == null) R.string.r_sender_disconnected else R.string.sms_schedule_empty),
                    R.style.TextAppearance_ezcall_BodyMedium), fullWidth())
            }
            rows.forEach {
                val status = when (it.state) {
                    "scheduled" -> R.string.sms_scheduled
                    "sending" -> R.string.r_sending
                    "sent" -> R.string.r_sent
                    "failed" -> R.string.r_send_failed
                    "canceled" -> R.string.sms_schedule_canceled
                    else -> R.string.r_send_unconfirmed
                }
                val title = "${receiverNumberDisplay(it.address)} · ${scheduleDate(it.at)}\n${getString(status)}"
                val item = if (it.state == "scheduled") {
                    dialog.menuButton(title) {
                        ModalSheetBuilder(this).setMessage(R.string.sms_cancel_schedule)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(android.R.string.ok) { _, _ -> service.cancelSmsSchedule(it.id) }
                            .show()
                    }
                } else label(title, R.style.TextAppearance_ezcall_BodyMedium).apply {
                    setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
                    minimumHeight = dp(48)
                }
                scheduleList.addView(item, fullWidth())
            }
        }
        dialog.setOnDismissListener { state.listeners.remove(renderSchedules) }
        dialog.show()
        state.listeners.add(renderSchedules)
        renderSchedules()
    }

    private fun filterCalls(missed: Boolean) {
        missedOnly = missed
        renderRows()
        list.setSelection(0)
    }

    private fun renderRows() {
        sectionTitle.text = getString(activeTab.title)
        renderDirectoryTools()
        val rows = when (activeTab) {
            Destination.MESSAGES -> messageRows()
            Destination.CONTACTS -> contactRows()
            Destination.CALLS -> state.data.recentCalls.filter { !missedOnly || it.kind == CallKind.MISSED }.map { call ->
                val title = state.data.name(call.address, getString(R.string.r_unknown))
                val detail = call.address.takeUnless { it == title || it.isBlank() }?.let(::receiverNumberDisplay).orEmpty()
                val kind = when (call.kind) {
                    CallKind.OUTGOING -> getString(R.string.r_history_outgoing)
                    CallKind.INCOMING -> getString(R.string.r_history_incoming)
                    CallKind.MISSED -> getString(R.string.r_history_missed)
                    CallKind.REJECTED -> getString(R.string.r_history_declined)
                    CallKind.BLOCKED -> getString(R.string.r_history_blocked)
                    null -> ""
                }
                Row(if (title == call.address) receiverNumberDisplay(title) else title,
                    listOf(kind.ifBlank { detail }, date(call.date), call.duration?.takeIf { it > 0 }?.let {
                        android.text.format.DateUtils.formatElapsedTime(it.toLong())
                    }.orEmpty()).filter(String::isNotBlank).joinToString(" · "), "",
                    if (call.kind == CallKind.MISSED) R.drawable.ic_call_missed else R.drawable.ic_call,
                    day = call.date.takeIf { it > 0 }?.let(::day), missed = call.kind == CallKind.MISSED) {
                    if (call.address.isNotBlank()) numberActions(call.address, title.takeUnless { it == call.address }, call.id)
                }
            }
        }
        val filtersActive = activeTab == Destination.CONTACTS && (contactQuery.isNotEmpty() || favoriteContactsOnly)
        val smsFilterActive = activeTab == Destination.MESSAGES && (smsFilter.isNotEmpty() || smsQuery.isNotEmpty())
        emptyTitle.setText(when {
            activeTab == Destination.CALLS && missedOnly -> R.string.history_no_missed
            filtersActive -> R.string.r_contact_no_matches
            smsFilterActive -> if (smsQuery.isEmpty()) R.string.sms_no_match else R.string.sms_search_empty
            else -> activeTab.emptyTitle
        })
        if (smsFilterActive) emptyDetail.setText(R.string.sms_search_empty_detail)
        else emptyDetail.setText(when {
            activeTab == Destination.CALLS && missedOnly -> R.string.history_empty_detail
            filtersActive -> R.string.r_contact_no_matches_detail
            activeTab == Destination.CONTACTS && state.syncing -> R.string.r_sync_progress
            else -> activeTab.emptyDetail
        })
        emptyIcon.setImageResource(activeTab.icon)
        emptyPanel.visibility = visible(rows.isEmpty())
        adapter.update(rows)
        if (activeTab == Destination.CALLS && state.paired && reminderDestination != null) {
            val call = state.data.recentCalls.firstOrNull {
                it.kind == CallKind.MISSED && CallReminder.id(it.id) == reminderDestination
            }
            if (call != null && call.address.isNotBlank()) {
                reminderDestination = null
                list.post {
                    if (!isFinishing && !isDestroyed && activeTab == Destination.CALLS)
                        numberActions(call.address, state.data.name(call.address, "").takeUnless { it == call.address }, call.id)
                }
            }
        }
    }

    private fun contactRows(): List<Row> {
        val data = state.data
        val locale = resources.configuration.locales[0]
        val collator = Collator.getInstance(locale)
        return data.directory.asSequence().filter {
            (!favoriteContactsOnly || data.isFavorite(it)) && it.matches(contactQuery)
        }.sortedWith(compareByDescending<ReceivedContact> { data.isFavorite(it) }
            .thenBy(collator) { it.name.ifBlank { it.numbers.firstOrNull().orEmpty() } })
            .map { contact ->
                val favorite = data.isFavorite(contact)
                val letter = contact.name.trim().firstOrNull()?.takeIf(Char::isLetter)?.toString()?.uppercase(locale) ?: "#"
                Row(contactTitle(contact), contact.numbers.firstOrNull()?.let(::receiverNumberDisplay).orEmpty(), "",
                    R.drawable.ic_contacts, day = if (favorite) getString(R.string.r_contact_favorites) else letter,
                    avatar = contact.name, photo = contact.photo) { contactActions(contact) }
            }.toList()
    }

    private fun messageRows(): List<Row> {
        val data = state.data
        val local = data.smsLocal
        val threads = inboxThreads.group(data.messages, state.attempts, data.country)
        val spamFilter = smsFilter == "spam"
        return threads.entries.sortedByDescending { it.key in local.pinned }.mapNotNull { (key, messages) ->
            val visible = when {
                spamFilter -> messages.filter(local::isGuardSpam)
                smsFilter == "blocked" -> messages
                else -> messages.filterNot(local::quarantined)
            }
            if (visible.isEmpty()) return@mapNotNull null
            val unread = visible.any(local::unread)
            val allowed = when {
                smsFilter == "blocked" -> key in local.blocked
                key in local.blocked && !spamFilter -> false
                spamFilter -> true
                smsFilter == "archived" -> key in local.archived
                smsFilter == "starred" -> true
                key in local.archived -> smsQuery.isNotEmpty() && smsFilter.isEmpty()
                smsFilter == "unread" -> unread
                smsFilter.isEmpty() -> smsQuery.isNotEmpty() || key !in local.folders
                else -> local.folders[key] == smsFilter.removePrefix("folder:")
            }
            if (!allowed) return@mapNotNull null
            val candidates = if (smsFilter == "starred") visible.filter { it.id in local.starred } else visible
            val newest = candidates.firstOrNull() ?: return@mapNotNull null
            val title = data.name(newest.address, getString(R.string.r_unknown))
            val sms = if (smsQuery.isEmpty()) newest else matchingSms(candidates, title, smsQuery) ?: return@mapNotNull null
            val preview = sms.body.trim().replace('\n', ' ')
            val selected = key in selectedSmsThreads
            Row(if (title == sms.address) receiverNumberDisplay(title) else title,
                if (sms.direction == "out") getString(R.string.r_you_message, preview) else preview,
                date(sms.date), R.drawable.ic_sms, avatar = title.takeUnless { it == sms.address }.orEmpty(),
                unread = unread, pinned = key in local.pinned, selected = selected,
                badge = sms.guardBadgeText(local) { getString(it) },
                longPress = {
                    if (!selectingSms) { selectingSms = true; render() }
                    toggleSmsSelection(key)
                }) {
                if (selectingSms) toggleSmsSelection(key)
                else compose(sms.address, title.takeUnless { it == sms.address },
                    messageID = sms.id.takeIf { smsFilter == "starred" || smsQuery.isNotEmpty() })
            }
        }
    }

    private fun toggleSmsSelection(key: String) {
        if (!selectedSmsThreads.add(key)) selectedSmsThreads.remove(key)
        renderRows()
    }

    private fun buildSettings() = ScrollView(this).apply {
        ViewCompat.setAccessibilityPaneTitle(this, getString(R.string.ez_settings))
        settingsContent = column().apply {
            setPaddingRelative(dp(16), dp(8), dp(16), dp(24))
            addView(heading(getString(R.string.ez_settings), R.style.TextAppearance_ezcall_HeadlineMedium), fullWidth(bottom = 12))
            addView(column().apply {
                addView(settingsHeading(R.string.ez_section_connection), fullWidth(bottom = 8))
                settingsConnectionCard = card(16).apply {
                    setCardBackgroundColor(color(MaterialR.attr.colorPrimaryContainer))
                    addView(column().apply {
                    addView(row().apply {
                        minimumHeight = dp(56)
                        setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
                        if (!settingsLargeText) {
                            addView(smallIcon(R.drawable.ic_bluetooth, color(MaterialR.attr.colorOnPrimaryContainer)),
                                LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
                        }
                        settingsLinkTitle = label("", R.style.TextAppearance_ezcall_LabelLarge, MaterialR.attr.colorOnPrimaryContainer)
                        settingsLinkDetail = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnPrimaryContainer)
                        addView(column().apply {
                            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                            isScreenReaderFocusable = true
                            addView(settingsLinkTitle)
                            addView(settingsLinkDetail, fullWidth(top = 2))
                        }, LinearLayout.LayoutParams(0, -2, 1f))
                    })
                    settingsRecovery = SettingRow(R.drawable.ic_bluetooth, "", click = ::recoverConnection)
                    addView(settingsRecovery)
                    routeSetting = SettingRow(R.drawable.receiver_internet,
                        resources.getStringArray(R.array.ez_internet_route)[0], click = {
                            internetOptions(R.array.ez_internet_route,
                                { ReceiverService.current?.internetState() ?: RouteState.INACTIVE },
                                { ReceiverService.current?.tryInternet() ?: RouteState.INACTIVE },
                                { ReceiverService.current?.internetPath() },
                                { ReceiverService.current?.routePreferenceChanged() })
                        })
                    val routeLabels = resources.getStringArray(R.array.ez_internet_route)
                    routeSetting.watchRoute {
                        val route = ReceiverService.current?.internetState() ?: RouteState.INACTIVE
                        routeSetting.updateDetail(routeLabels[route.label])
                    }
                    addView(routeSetting)
                    })
                }
                addView(settingsConnectionCard, fullWidth(bottom = 14))
                // A server check only verifies this installation. It needs no pairing key.
                serverCheckCard = settingsGroup {
                    val labels = resources.getStringArray(R.array.ez_internet_route)
                    lateinit var check: SettingRow
                    fun refresh() = check.updateDetail(InternetRoutes.report(labels).ifBlank { labels[21] })
                    check = SettingRow(R.drawable.receiver_internet, labels[13]) {
                        InternetRoutes.check(this@ReceiverActivity)
                        refresh()
                    }
                    check.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    check.watchRoute(::refresh)
                    refresh()
                    addView(check)
                }
                addView(serverCheckCard, fullWidth(bottom = 14))
            })

            pairedSettings = column().apply {
                addView(settingsHeading(R.string.ez_section_notifications), fullWidth())
                addView(settingsGroup {
                    addView(SettingRow(R.drawable.ic_notifications, getString(R.string.r_calls_and_alerts),
                        opensPage = true, click = ::showAlerts).apply { updateDetail(getString(R.string.r_calls_and_alerts_detail)) })
                }, fullWidth(top = 8, bottom = 20))
                addView(settingsHeading(R.string.ez_tools_title), fullWidth())
                addView(settingsGroup {
                    senderBattery = SettingRow(R.drawable.ic_battery, getString(R.string.r_sender_battery), click = null)
                    addView(senderBattery)
                    internetSwitch = MaterialSwitch(this@ReceiverActivity).apply {
                        minimumWidth = dp(52)
                        minimumHeight = dp(48)
                        setOnClickListener {
                            val enabled = isChecked
                            isChecked = state.senderInternet == true
                            ModalSheetBuilder(this@ReceiverActivity)
                                .setTitle(R.string.r_enable_internet)
                                .setMessage(R.string.ez_tools_confirm_radio)
                                .setNegativeButton(R.string.ez_cancel, null)
                                .setPositiveButton(R.string.ez_continue) { _, _ ->
                                    ReceiverService.current?.setSenderInternet(enabled)
                                }.apply {
                                    if (enabled && state.senderInternetToggle == true) {
                                        setNeutralButton(R.string.r_turn_off_sender_hotspot) { _, _ ->
                                            ReceiverService.current?.setSenderInternet(false)
                                        }
                                    }
                                }.show()
                        }
                    }
                    enableInternet = SettingRow(
                        R.drawable.ic_status, getString(R.string.r_enable_internet), click = null
                    ).apply {
                        isScreenReaderFocusable = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        getChildAt(childCount - 1).importantForAccessibility =
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        setOnClickListener { internetSwitch.performClick() }
                        isFocusable = false
                        addView(internetSwitch, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                    }
                    addView(enableInternet)
                    vpnSetting = SettingRow(R.drawable.ic_status, getString(R.string.vpn_title), opensPage = true) {
                        val endpoint = state.vpnEndpoint
                        if (state.tunnel != TunnelState.OFF) {
                            ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.vpn_title)
                                .setMessage(if (state.tunnel == TunnelState.BLOCKED) R.string.ez_health_blocked_detail
                                    else R.string.vpn_disconnect)
                                .apply {
                                    if (ReceiverService.current?.canRepairVpn() == true && !state.repairingVpn)
                                        setNeutralButton(R.string.ez_health_retry) { _, _ -> ReceiverService.current?.retryBlockedVpn() }
                                }
                                .setPositiveButton(R.string.vpn_stop) { _, _ ->
                                    ReceiverService.current?.stopVpnShare() ?: ReceiverVpn.stop(this@ReceiverActivity)
                                }.setNegativeButton(R.string.ez_cancel, null).show()
                        } else if (state.vpnAllowed && state.vpnTunnel) startVpnTunnel()
                        else if (endpoint != null) {
                            ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.vpn_title)
                                .setMessage(getString(R.string.vpn_instructions, endpoint))
                                .setPositiveButton(R.string.r_join_hotspot) { _, _ ->
                                    openSystemSettings(Intent(Settings.ACTION_WIFI_SETTINGS))
                                }.setNeutralButton(R.string.vpn_stop) { _, _ ->
                                    ReceiverService.current?.stopVpnShare()
                                }.setNegativeButton(R.string.ez_cancel, null).show()
                        } else if (state.vpnAllowed) ReceiverService.current?.requestVpnShare()
                        else ModalSheetBuilder(this@ReceiverActivity).setMessage(R.string.vpn_enable)
                            .setPositiveButton(android.R.string.ok, null).show()
                    }
                    addView(vpnSetting)
                    addView(SettingRow(R.drawable.ic_status, getString(R.string.r_join_hotspot), opensPage = true) {
                        openSystemSettings(Intent(Settings.Panel.ACTION_WIFI))
                    })
                    addView(SettingRow(R.drawable.ic_status, getString(R.string.ez_tools_title), opensPage = true) {
                        startActivity(Intent(this@ReceiverActivity, PhoneToolsActivity::class.java))
                    })
                }, fullWidth(top = 8))
                networkNote = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                addView(networkNote, fullWidth(top = 8))

            }
            addView(settingsHeading(R.string.ez_section_sharing), fullWidth())
            addView(settingsGroup {
                syncSetting = SettingRow(R.drawable.receiver_sync, getString(R.string.r_sync), opensPage = true) {
                    ReceiverService.current?.sync()
                }.apply { updateDetail(getString(R.string.r_sync_detail)) }
                addView(syncSetting)
                addView(SettingRow(R.drawable.ic_contacts, getString(R.string.r_import_device_contacts),
                    opensPage = true, click = ::importDeviceContacts))
                addView(SettingRow(R.drawable.ic_sms, getString(R.string.r_sms_autofill),
                    opensPage = true, click = ::openAutofillSettings).apply {
                    updateDetail(getString(R.string.r_sms_autofill_detail))
                })
                val fa = resources.configuration.locales[0].language == "fa"
                addView(SettingRow(R.drawable.receiver_sync, if (fa) "ابزارهای اشتراک‌گذاری" else "Sharing tools", opensPage = true) {
                    startActivity(Intent(this@ReceiverActivity, CompanionActivity::class.java))
                }.apply { updateDetail(if (fa) "فایل و اعلان برنامه‌ها" else "Files and app notifications") })
                addView(SettingRow(R.drawable.ic_recordings, getString(R.string.r_recordings), opensPage = true) {
                    startActivity(Intent(this@ReceiverActivity, ReceiverRecordingsActivity::class.java))
                }.apply { updateDetail(getString(R.string.r_recordings_detail)) })
            }, fullWidth(top = 6, bottom = 18))
            addView(pairedSettings, fullWidth(bottom = 18))
            addView(settingsHeading(R.string.ez_section_advanced), fullWidth())
            addView(settingsGroup {
                addView(SettingRow(R.drawable.ic_language, getString(R.string.ez_language), opensPage = true) {
                    showEzcallLanguage(getString(R.string.ez_language))
                }.apply { updateDetail(languageName()) })
                val appearanceOptions = R.array.ez_appearance_modes
                lateinit var appearance: SettingRow
                appearance = SettingRow(R.drawable.ic_settings, getString(R.string.ez_appearance), opensPage = true) {
                    showEzcallAppearance(R.string.ez_appearance, appearanceOptions) {
                        appearance.updateDetail(appearanceName(appearanceOptions))
                    }
                }.apply { updateDetail(appearanceName(appearanceOptions)) }
                addView(appearance)
            }, fullWidth(top = 8, bottom = 20))
            addView(settingsHeading(R.string.ez_section_troubleshooting), fullWidth())
            addView(settingsGroup {
                healthTitle = heading(getString(R.string.ez_health_title), R.style.TextAppearance_ezcall_TitleMedium)
                    .apply { setPaddingRelative(dp(16), dp(16), dp(16), dp(4)) }
                addView(healthTitle, fullWidth())
                healthPanel = PezhvakPanel(this@ReceiverActivity).configure(listOf(R.string.ez_health_link, R.string.ez_health_control,
                    R.string.ez_health_audio, R.string.ez_health_mic, R.string.ez_health_alerts, R.string.ez_health_vpn),
                    R.style.TextAppearance_ezcall_BodyMedium, color(MaterialR.attr.colorOnSurface))
                    .apply { setPaddingRelative(dp(16), dp(4), dp(16), dp(4)) }
                addView(healthPanel, fullWidth())
                testSetting = SettingRow(R.drawable.receiver_check, getString(R.string.r_test)) { testConnection() }
                pezhvakSetting = SettingRow(R.drawable.receiver_mic, getString(R.string.r_pezhvak)) {
                    if (!microphoneAllowed() && Pezhvak.MIC in state.pezhvak) {
                        recheckDoctor = true
                        if (microphoneDenied && !shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)) openAppSettings()
                        else requestPermissions(arrayOf(permission.RECORD_AUDIO), MIC)
                    } else runPezhvak()
                }
                addView(pezhvakSetting)
                addView(testSetting)
                if (XiaomiBackground.applies()) {
                    addView(SettingRow(R.drawable.ic_battery, getString(R.string.r_background_access)) {
                        ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.r_background_access)
                            .setMessage(R.string.r_xiaomi_help)
                            .setPositiveButton(R.string.r_autostart) { _, _ ->
                                openSystemSettings(XiaomiBackground.autostart())
                            }
                            .setNeutralButton(R.string.r_battery_saver) { _, _ ->
                                openSystemSettings(XiaomiBackground.batterySaver(packageName, getString(R.string.r_receiver_name)))
                            }
                            .setNegativeButton(R.string.ez_close, null).show()
                    }.also { backgroundSetting = it })
                }
                addView(SettingRow(R.drawable.receiver_send, getString(R.string.r_share_call_audio_report),
                    opensPage = true, click = ::shareCallAudioReport))
            }, fullWidth(top = 8, bottom = 20))
            addView(settingsHeading(R.string.ez_section_about), fullWidth())
            addView(settingsGroup {
                if (!BuildConfig.PLAY_DISTRIBUTION) {
                    addView(SettingRow(R.drawable.receiver_sync, getString(R.string.ez_update_check), opensPage = true) {
                        appUpdates.check()
                    }.apply { updateDetail(getString(R.string.ez_update_detail)) })
                }
                addView(SettingRow(R.drawable.ic_support, getString(R.string.ez_support_title), opensPage = true,
                    click = ::openSupport).apply { updateDetail(getString(R.string.ez_support_optional)) })
            }, fullWidth(top = 8))
            forgetSettings = MaterialButton(androidx.appcompat.view.ContextThemeWrapper(
                this@ReceiverActivity, R.style.ThemeOverlay_ezcall_TextButton)).apply {
                setText(R.string.r_forget_sender)
                minimumHeight = dp(48)
                setOnClickListener { confirmForget() }
            }
            addView(forgetSettings, fullWidth(top = 8))
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            packageInfo.versionName?.let { version ->
                val installed = "$version (${PackageInfoCompat.getLongVersionCode(packageInfo)})"
                addView(label(getString(R.string.ez_installed_version, installed),
                    R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant).apply {
                    gravity = Gravity.CENTER
                }, fullWidth(top = 16))
            }
        }
        alertsContent = buildAlerts()
        addView(column().apply {
            addView(settingsContent, fullWidth())
            addView(alertsContent, fullWidth())
        })
    }

    private fun showAlerts() {
        alertsOpen = true
        settingsScreen.scrollTo(0, 0)
        render()
    }

    private fun buildAlerts() = column().apply {
        setPaddingRelative(dp(24), dp(8), dp(24), dp(24))
        addView(heading(getString(R.string.r_calls_and_alerts), R.style.TextAppearance_ezcall_HeadlineMedium),
            fullWidth(bottom = 16))
        addView(settingsHeading(R.string.r_settings_alerts), fullWidth(bottom = 8))
        addView(settingsGroup {
                    notificationSetting = SettingRow(R.drawable.ic_notifications, getString(R.string.r_manage_notifications),
                        opensPage = true, click = ::openNotifications)
                    addView(notificationSetting)
                    callNotificationSetting = SettingRow(R.drawable.ic_call, getString(R.string.r_channel_calls),
                        opensPage = true, click = ::openCallNotificationSettings)
                    addView(callNotificationSetting)
                    addView(SettingRow(R.drawable.ic_sms, getString(R.string.r_channel_messages), opensPage = true) {
                        openChannel("messages")
                    })
                    if (Build.VERSION.SDK_INT >= 34) {
                        lockScreenSetting = SettingRow(R.drawable.receiver_lock, getString(R.string.r_enable_call_screen), opensPage = true) {
                            val uri = Uri.fromParts("package", packageName, null)
                            openSystemSettings(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, uri))
                        }.also(::addView)
                    }
        }, fullWidth())
        addView(settingsHeading(R.string.r_calling_settings), fullWidth(top = 20, bottom = 8))
        addView(settingsGroup {
                    addView(SettingRow(R.drawable.ic_call, getString(R.string.r_phone_account), opensPage = true, click = ::openPhoneAccounts)
                        .apply { updateDetail(getString(R.string.r_phone_account_detail)) })
                    lineSettings = column()
                    addView(lineSettings, fullWidth())
                    addView(batterySetting())
                    addView(SettingRow(R.drawable.ic_call, getString(R.string.first_call_check), opensPage = true) {
                        ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.first_call_check)
                            .setMessage(getString(R.string.first_call_steps)).setPositiveButton(android.R.string.ok, null).show()
                    })
                    microphoneSetting = SettingRow(R.drawable.receiver_mic, getString(R.string.r_settings_microphone), opensPage = true) {
                        if (microphoneAllowed() || microphoneDenied && !shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)) {
                            openAppSettings()
                        } else requestPermissions(arrayOf(permission.RECORD_AUDIO), MIC)
                    }
                    addView(microphoneSetting)
        }, fullWidth())
        finishSetupAlerts = button(getString(R.string.ez_continue), R.drawable.receiver_forward) { showSettings(false) }
        addView(finishSetupAlerts, fullWidth(top = 16))
    }

    private fun settingsHeading(title: Int) = heading(getString(title), R.style.TextAppearance_ezcall_TitleSmall,
        androidx.appcompat.R.attr.colorPrimary)

    private val callSimPreferences get() = getSharedPreferences("receiver_call_settings", MODE_PRIVATE)
    private val alwaysAskForCallSim get() = callSimPreferences.getBoolean("always_ask_sim", false)

    private fun lineSetting(calls: Boolean): SettingRow {
        val key = if (calls) "call_line" else "sms_line"
        val title = if (calls) R.string.r_call_sim else R.string.sms_line_preference
        val choices = state.simRoutes?.available(calls).orEmpty()
        val ids = listOf(-1) + (if (calls) listOf(-2) else emptyList()) + choices.map { it.id }
        val labels = listOf(getString(R.string.ez_sim_default)) +
            (if (calls) listOf(getString(R.string.r_sim_always_ask)) else emptyList()) + choices.map { it.label }
        val current = if (calls && alwaysAskForCallSim) -2 else callSimPreferences.getInt(key, -1)
        return preferenceRow(title, labels, ids.indexOf(current).coerceAtLeast(0)) { index ->
            val editor = callSimPreferences.edit().putInt(key, ids[index])
            if (calls) editor.putBoolean("always_ask_sim", ids[index] == -2)
            editor.apply()
        }
    }

    private fun batterySetting(): SettingRow {
        val values = listOf(0, -1, 10, 15, 20, 25, 30, 40, 50)
        val labels = listOf("20% / 10%", getString(R.string.battery_disabled)) + values.drop(2).map { "$it%" }
        return preferenceRow(R.string.battery_level_setting, labels,
            values.indexOf(callSimPreferences.getInt("battery_threshold", 0)).coerceAtLeast(0)) {
            callSimPreferences.edit().putInt("battery_threshold", values[it]).apply()
        }
    }

    private fun preferenceRow(title: Int, labels: List<String>, initial: Int, save: (Int) -> Unit): SettingRow {
        var selected = initial
        lateinit var row: SettingRow
        row = SettingRow(if (title == R.string.battery_level_setting) R.drawable.ic_settings else R.drawable.tools_sim,
            getString(title), opensPage = true) {
            ModalSheetBuilder(this).setTitle(title)
                .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                    save(index)
                    selected = index
                    row.updateDetail(labels[index])
                    dialog.dismiss()
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
        row.updateDetail(labels[selected])
        return row
    }

    private fun openSupport() = support.open(R.layout.support_wallets, ReceiverSupportActivity::class.java)

    private val settingsLargeText get() = resources.configuration.fontScale >= 1.5f

    private fun settingsGroup(content: LinearLayout.() -> Unit) = card(16).apply {
        setCardBackgroundColor(color(MaterialR.attr.colorSurfaceContainerLow))
        clipToOutline = true
        addView(column().apply(content))
    }

    private inner class SettingRow(icon: Int, text: String, opensPage: Boolean = false,
                                  click: (() -> Unit)?) : LinearLayout(this@ReceiverActivity) {
        private val title = label(text, R.style.TextAppearance_ezcall_TitleMedium)
        private val detail = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
            if (click != null) {
                background = ripple(12)
                isFocusable = true
                setOnClickListener { click() }
            }
            isScreenReaderFocusable = true
            if (!settingsLargeText) {
                addView(smallIcon(icon, color(MaterialR.attr.colorOnSurfaceVariant)),
                    LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            }
            addView(column().apply {
                addView(title)
                addView(detail, fullWidth(top = 2))
                detail.visibility = View.GONE
            }, LayoutParams(0, -2, 1f))
            if (opensPage) addView(smallIcon(R.drawable.receiver_forward, color(MaterialR.attr.colorOnSurfaceVariant)),
                LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) })
        }

        override fun getAccessibilityClassName(): CharSequence =
            if (isClickable) android.widget.Button::class.java.name else super.getAccessibilityClassName()

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            alpha = if (enabled) 1f else .55f
        }

        fun updateTitle(value: String) = title.updateText(value)

        fun updateDetail(value: String) {
            detail.updateText(value)
            detail.isVisible = value.isNotBlank()
            minimumHeight = dp(if (value.isBlank()) 56 else 72)
        }
    }

    private fun renderSettings(paired: Boolean) {
        if (displayedRoutes != state.simRoutes || lineSettings.childCount == 0) {
            displayedRoutes = state.simRoutes
            lineSettings.removeAllViews()
            lineSettings.addView(lineSetting(true))
            lineSettings.addView(lineSetting(false))
        }
        if (!paired) alertsOpen = false
        settingsContent.isVisible = !alertsOpen
        alertsContent.isVisible = alertsOpen
        ViewCompat.setAccessibilityPaneTitle(settingsScreen,
            getString(if (alertsOpen) R.string.r_calls_and_alerts else R.string.ez_settings))
        pairedSettings.isVisible = paired
        forgetSettings.isVisible = paired
        settingsConnectionCard.isVisible = paired
        serverCheckCard.isVisible = !paired
        syncSetting.isVisible = paired
        testSetting.isEnabled = !ConnectionCheck.running && !state.syncing
        pezhvakSetting.isVisible = paired
        healthPanel.isVisible = paired
        healthTitle.isVisible = paired
        if (paired) updateHealth()
        pezhvakSetting.isEnabled = !ConnectionCheck.running && state.pezhvak.firstOrNull()?.running != true
        pezhvakSetting.updateDetail(when {
            state.pezhvak.isEmpty() -> ""
            !microphoneAllowed() && Pezhvak.MIC in state.pezhvak -> getString(R.string.r_pezhvak_permission)
            else -> Pezhvak.describe(this, R.array.ez_pezhvak_states, state.pezhvak)
        })
        testSetting.updateTitle(getString(if (paired) R.string.r_test else R.string.ez_pair_phones))
        testSetting.updateDetail(when {
            !paired -> ""
            !ReceiverBluetooth.hasPermission(this) -> getString(bluetoothPermissionTitle())
            else -> ConnectionCheck.detail(this).orEmpty()
        })
        if (!paired) return
        val recovery = connectionAction()
        val connected = state.connected && recovery == 0
        settingsConnectionCard.setCardBackgroundColor(color(if (connected) MaterialR.attr.colorPrimaryContainer
            else MaterialR.attr.colorSurfaceContainer))
        val title = when {
            recovery == R.string.r_allow_nearby -> bluetoothPermissionTitle()
            state.syncing && connected -> R.string.r_sync_active
            connected -> R.string.r_sender_connected
            recovery != 0 -> R.string.r_sender_disconnected
            else -> R.string.r_searching
        }
        val detail = when {
            recovery == R.string.r_enable_bluetooth -> ""
            state.syncing && connected -> receiverNotice(state.detail)
            else -> connectionDetail(recovery, connected)
        }.takeUnless {
            it == getString(title) || it == getString(R.string.r_connect_sender) ||
                it == getString(R.string.r_active_bt) || it == getString(R.string.r_sync_progress)
        }.orEmpty()
        val route = ReceiverService.current?.internetState() ?: RouteState.INACTIVE
        routeSetting.updateDetail(resources.getStringArray(R.array.ez_internet_route)[route.label])
        settingsLinkTitle.updateText(getString(title))
        settingsLinkDetail.updateText(detail)
        settingsLinkDetail.isVisible = detail.isNotEmpty()
        settingsRecovery.isVisible = recovery != 0
        if (recovery != 0) settingsRecovery.updateTitle(getString(recoveryLabel(recovery)))
        val idle = connected && !state.syncing && !ConnectionCheck.running
        syncSetting.isEnabled = idle && state.inCall?.state != "active"
        senderBattery.updateDetail(state.senderBattery?.let { NumberFormat.getPercentInstance().format(it / 100.0) }
            ?: getString(R.string.r_sender_unavailable))
        vpnSetting.updateDetail(state.vpnEndpoint ?: getString(when {
            state.tunnel == TunnelState.ONLINE -> R.string.vpn_connected
            state.tunnel == TunnelState.STARTING -> R.string.vpn_starting
            state.repairingVpn -> R.string.ez_health_repair
            state.tunnel == TunnelState.BLOCKED -> R.string.vpn_blocked
            state.vpnTunnel && !state.vpnAllowed -> R.string.vpn_waiting
            !state.vpnAllowed -> R.string.vpn_enable
            state.vpnError -> R.string.vpn_retry
            state.vpnTunnel -> R.string.vpn_connect
            else -> R.string.vpn_request
        }))
        val internetAvailable = state.senderInternet != null
        enableInternet.isEnabled = connected && !state.networkPending && internetAvailable &&
            (state.senderInternet == false || state.senderInternetToggle != null)
        internetSwitch.isEnabled = enableInternet.isEnabled
        internetSwitch.isChecked = state.senderInternet == true
        val internetDetail = when {
            !internetAvailable -> getString(R.string.r_sender_unavailable)
            state.senderInternet == false && state.senderInternetToggle == true -> getString(R.string.r_sender_hotspot_without_internet)
            else -> ""
        }
        enableInternet.updateDetail(internetDetail)
        internetSwitch.contentDescription = listOf(getString(R.string.r_enable_internet), internetDetail)
            .filter(String::isNotEmpty).joinToString(". ")
        val networkMessage = when {
            state.networkPending -> R.string.r_sender_network_pending
            state.networkFailed -> R.string.r_sender_network_failed
            state.senderNetworkAllowed == false -> R.string.r_sender_network_allow
            state.senderNetworkAllowed == true && state.senderInternet == null -> R.string.r_sender_network_setup
            else -> 0
        }
        networkNote.isVisible = networkMessage != 0
        if (networkMessage != 0) networkNote.updateText(getString(networkMessage))
        if (alertsOpen) renderAlerts()
    }

    private fun renderAlerts() {
        finishSetupAlerts.isVisible = setupAlerts
        val alerts = getSystemService(NotificationManager::class.java)
        val enabled = alerts.areNotificationsEnabled()
        notificationSetting.updateDetail(permissionStatus(enabled))
        val callChannel = alerts.getNotificationChannel(callNotificationChannelId(alerts))
        callNotificationSetting.updateDetail(if (enabled && callChannel == null) "" else
            permissionStatus(enabled && callChannel?.importance != NotificationManager.IMPORTANCE_NONE))
        if (Build.VERSION.SDK_INT >= 34) lockScreenSetting?.updateDetail(permissionStatus(alerts.canUseFullScreenIntent()))
        microphoneSetting.updateDetail(permissionStatus(microphoneAllowed()))
    }

    private fun updateHealth() = with(healthPanel) {
        show(R.string.ez_health_link, when {
            state.connected && ReceiverService.current?.internetConnected == true -> R.string.ez_health_internet
            state.connected -> R.string.ez_health_bluetooth
            state.inCall != null || state.pezhvak.firstOrNull() == Pezhvak.CONNECTING -> R.string.ez_health_recovering
            else -> R.string.ez_health_offline
        })
        show(R.string.ez_health_control, when {
            !state.connected -> R.string.ez_health_unknown
            state.canControl -> R.string.ez_health_on
            else -> R.string.ez_health_needs
        })
        show(R.string.ez_health_audio, when {
            state.microphoneLive -> R.string.ez_health_live
            !state.connected -> R.string.ez_health_unknown
            state.audioMode == "none" -> R.string.ez_health_setup
            state.audioPath == false -> R.string.ez_health_path
            state.audioMode == "two_way" -> R.string.ez_health_two_way
            else -> R.string.ez_health_listening
        })
        show(R.string.ez_health_mic, if (microphoneAllowed()) R.string.ez_health_on else R.string.ez_health_needs)
        show(R.string.ez_health_alerts, if (Pezhvak.notifications(this@ReceiverActivity)) R.string.ez_health_on else R.string.ez_health_inactive)
        show(R.string.ez_health_vpn, when {
            state.tunnel == TunnelState.ONLINE -> R.string.ez_health_connected
            state.tunnel == TunnelState.STARTING -> R.string.ez_health_starting
            state.repairingVpn -> R.string.ez_health_repair
            state.tunnel == TunnelState.BLOCKED -> R.string.ez_health_blocked
            !state.connected -> R.string.ez_health_unknown
            state.vpnEndpoint != null -> R.string.ez_health_proxy
            state.vpnAllowed -> R.string.ez_health_ready
            state.vpnTunnel -> R.string.ez_health_vpn_wait
            else -> R.string.ez_health_inactive
        })
    }

    private fun permissionStatus(allowed: Boolean) = getString(if (allowed) R.string.r_permission_on else R.string.r_permission_off)

    private fun shareCallAudioReport() {
        val report = lastCallAudioReport()
        if (report == null) {
            ModalSheetBuilder(this).setMessage(R.string.r_call_audio_report_empty)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.r_share_call_audio_report))
            .putExtra(Intent.EXTRA_TEXT, report)
        startActivity(Intent.createChooser(share, getString(R.string.r_share_call_audio_report)))
    }

    private fun openNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!notificationsDenied || shouldShowRequestPermissionRationale(permission.POST_NOTIFICATIONS))) {
            requestPermissions(arrayOf(permission.POST_NOTIFICATIONS), NOTIFICATIONS)
        } else {
            openSystemSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    private fun openCallNotificationSettings() {
        val alerts = getSystemService(NotificationManager::class.java)
        val base = callNotificationChannelId(alerts)
        val lines = state.simRoutes?.available(calls = true).orEmpty()
        if (lines.size < 2 || !alerts.areNotificationsEnabled() ||
            alerts.getNotificationChannel(base)?.importance == NotificationManager.IMPORTANCE_NONE) {
            openChannel(base)
            return
        }
        val choices = listOf(getString(R.string.ez_sim_default)) + lines.map { it.label }
        ModalSheetBuilder(this).setTitle(R.string.r_channel_calls)
            .setItems(choices.toTypedArray()) { _, index ->
                val line = lines.getOrNull(index - 1)
                if (line == null) openChannel(base) else {
                    val id = "incoming_sim_${line.id}"
                    val parent = alerts.getNotificationChannel(base) ?: return@setItems openChannel(base)
                    if (alerts.getNotificationChannel(id) == null) {
                        alerts.createNotificationChannel(android.app.NotificationChannel(id,
                            "${getString(R.string.r_channel_calls)} · ${line.label}", parent.importance).apply {
                            setSound(parent.sound, parent.audioAttributes)
                            enableVibration(parent.shouldVibrate())
                        })
                    }
                    openChannel(id)
                }
            }.show()
    }

    private fun openChannel(channelId: String) {
        val alerts = getSystemService(NotificationManager::class.java)
        if (!alerts.areNotificationsEnabled() || alerts.getNotificationChannel(channelId) == null) {
            openNotifications()
            return
        }
        openSystemSettings(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName).putExtra(Settings.EXTRA_CHANNEL_ID, channelId))
    }

    private fun openAutofillSettings() {
        val manager = getSystemService(android.view.autofill.AutofillManager::class.java)
        if (manager?.hasEnabledAutofillServices() == true) {
            openSystemSettings(Intent(Settings.ACTION_SETTINGS))
        } else {
            openSystemSettings(Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE, Uri.fromParts("package", packageName, null)))
        }
    }

    private fun importDeviceContacts() {
        if (checkSelfPermission(permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission.READ_CONTACTS), DEVICE_CONTACTS)
            return
        }
        Thread {
            val result = runCatching { devicePhoneContacts().sortedBy { it.name.lowercase() } }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess(::chooseDeviceContacts).onFailure {
                    Toast.makeText(this, R.string.r_contact_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun chooseDeviceContacts(contacts: List<ReceivedContact>) {
        if (contacts.isEmpty()) {
            Toast.makeText(this, R.string.r_no_device_contacts, Toast.LENGTH_SHORT).show()
            return
        }
        val selection = BooleanArray(contacts.size)
        fun updateButtons(dialog: androidx.appcompat.app.AlertDialog) {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = selection.any { it }
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setText(
                if (selection.all { it }) R.string.r_deselect_all_contacts else R.string.r_select_all_contacts)
        }
        val picker = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.r_import_device_contacts)
            .setMultiChoiceItems(contacts.map(::contactTitle).toTypedArray(), selection) { dialog, index, checked ->
                selection[index] = checked
                updateButtons(dialog as androidx.appcompat.app.AlertDialog)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.r_select_all_contacts, null)
            .setPositiveButton(R.string.r_import_contacts) { _, _ ->
                val selected = contacts.filterIndexed { index, _ -> selection[index] }
                runCatching { DeviceContactsStore(this).importContacts(selected) }
                    .onSuccess {
                        state.data = state.data.withDeviceContacts(it)
                        state.changed()
                        Toast.makeText(this, R.string.r_device_contacts_imported, Toast.LENGTH_SHORT).show()
                    }.onFailure { Toast.makeText(this, R.string.r_contact_failed, Toast.LENGTH_SHORT).show() }
            }.show()
        picker.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            selection.fill(!selection.all { it })
            selection.indices.forEach { index -> picker.listView.setItemChecked(index, selection[index]) }
            updateButtons(picker)
        }
        updateButtons(picker)
    }

    private fun openSystemSettings(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { openAppSettings() }
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }.onFailure {
            ModalSheetBuilder(this).setMessage(R.string.r_settings_unavailable)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun bluetoothPermissionTitle() =
        if (ReceiverBluetooth.needsLocation()) R.string.r_need_legacy_location else R.string.r_need_nearby

    private fun recoveryLabel(action: Int) =
        if (action == R.string.r_allow_nearby && ReceiverBluetooth.needsLocation()) R.string.r_allow_legacy_location
        else action

    private fun connectionAction(): Int {
        val nearby = ReceiverBluetooth.hasPermission(this)
        val bluetooth = nearby && getSystemService(BluetoothManager::class.java).adapter?.isEnabled != false
        if (nearby && !ReceiverBluetooth.locationEnabled(this)) return R.string.r_enable_legacy_location
        return receiverConnectionAction(nearby, bluetooth, state.connected, ReceiverService.current != null)
    }

    private fun recoverConnection() {
        when (connectionAction()) {
            R.string.r_allow_nearby -> if (nearbyDenied && ReceiverBluetooth.permissions().all { !shouldShowRequestPermissionRationale(it) }) {
                openAppSettings()
            } else requestNearby()
            R.string.r_enable_legacy_location -> openSystemSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            R.string.r_enable_bluetooth -> openSystemSettings(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            R.string.r_reconnect_now -> startReceiver()
        }
        render()
    }

    private fun runPezhvak() {
        val service = ReceiverService.current
        doctorAfterNearby = !state.connected && !ReceiverBluetooth.canScan(this)
        when {
            doctorAfterNearby -> recoverConnection()
            service != null -> service.checkPezhvak()
            else -> startReceiver(checkPezhvak = true)
        }
    }

    private fun testConnection() {
        val nearby = ReceiverBluetooth.hasPermission(this)
        val blocked = receiverTestIssue(state.paired, nearby,
            nearby && getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true,
            ReceiverBluetooth.locationEnabled(this))
        if (blocked == LinkIssue.NOT_PAIRED) {
            showSettings(false)
            return
        }
        if (blocked == null && ReceiverService.current == null) startReceiver()
        ConnectionCheck.start(applicationContext, "android_receiver", nearby, blocked,
            ping = { ReceiverService.current?.connectionTestPing(it) == true },
            reconnect = { ReceiverService.current?.retryConnectionTest() },
            retryPing = state.inCall == null,
            serviceRunning = { ReceiverService.current != null }, changed = ReceiverState::changed)
        if (blocked != null) recoverConnection()
    }

    private fun confirmForget() {
        ModalSheetBuilder(this).setTitle(R.string.r_forget_sender_title)
            .setMessage(R.string.r_remove_details)
            .setNegativeButton(R.string.ez_cancel, null).setDestructiveButton(R.string.ez_forget) { _, _ ->
                val running = ReceiverService.current
                if (running != null) {
                    running.forget { ok ->
                        if (isDestroyed) return@forget
                        if (ok) {
                            statusOverride = null
                            showSettings(false)
                        } else render()
                    }
                } else runCatching {
                    clearStoredReceiverData(ReceiverVault(this), pairKey)
                }.onSuccess {
                    ReceiverVpn.stop(this)
                    CallReminder.clear(this)
                    RelayConnectionService.unregister(this)
                    state.attempts = emptyList()
                    state.paired = false
                    ConnectionCheck.reset(this)
                    getSharedPreferences("paired_diagnostics", MODE_PRIVATE).edit().clear().apply()
                    getSharedPreferences("receiver_call_audio_report", MODE_PRIVATE).edit().clear().apply()
                    RecentOtpIndex.clear()
                    state.data = ReceiverData()
                    state.detail = getString(R.string.r_pair_removed)
                }.onFailure {
                    ModalSheetBuilder(this).setMessage(R.string.r_remove_failed)
                        .setPositiveButton(android.R.string.ok, null).show()
                }
                if (!state.paired && !pairKey.exists()) {
                    statusOverride = null
                    showSettings(false)
                } else render()
            }.show()
    }

    private fun openPhoneAccounts() {
        val opened = RelayConnectionService.register(this) && runCatching {
            startActivity(Intent(android.telecom.TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS))
        }.isSuccess
        if (!opened) ModalSheetBuilder(this).setMessage(R.string.r_phone_account_help)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun newAction() {
        when (activeTab) {
            Destination.CALLS -> dial()
            Destination.MESSAGES -> compose()
            Destination.CONTACTS -> editReceiverContact(null)
        }
    }

    private fun contactTitle(contact: ReceivedContact) =
        contact.name.ifBlank { contact.numbers.firstOrNull()?.let(::receiverNumberDisplay) ?: getString(R.string.r_unknown) }

    private fun ModalSheetDialog.watchSenderContact(contact: ReceivedContact, editing: Boolean = false) {
        if (contact.id.startsWith(DEVICE_CONTACT_PREFIX)) return
        if (contact !in state.data.contacts) {
            dismiss()
            return
        }
        senderContactSheets[this] = SenderContactSheet(contact, editing)
        setOnDismissListener { senderContactSheets.remove(this) }
    }

    private fun contactActions(contact: ReceivedContact) {
        if (contact !in state.data.directory) return
        val dialog = ModalSheetDialog(this)
        val phoneNumbers = contact.numbers.filter { receiverDialNumber(it) != null }
        val textNumbers = contact.numbers.filter { smsRecipient(it) != null }
        val name = contact.name.takeIf(String::isNotBlank)
        fun withNumber(title: Int, numbers: List<String>, action: (String) -> Unit) {
            if (numbers.size == 1) {
                dialog.dismiss()
                action(numbers.single())
            } else if (numbers.isNotEmpty()) {
                ModalSheetBuilder(this).setTitle(title).setItems(numbers.map(::receiverNumberDisplay).toTypedArray()) { _, index ->
                    dialog.dismiss()
                    action(numbers[index])
                }.setNegativeButton(android.R.string.cancel, null).show().watchSenderContact(contact)
            }
        }
        val content = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(24), 0, dp(24), dp(24))
            addView(BottomSheetDragHandleView(this@ReceiverActivity), fullWidth())
            addView(iconButton(androidx.appcompat.R.drawable.abc_ic_menu_overflow_material, getString(R.string.r_contact_options)) {
                val isFavorite = state.data.isFavorite(contact)
                val favorite = if (isFavorite) R.string.r_contact_unfavorite else R.string.r_contact_favorite
                val local = contact.id.startsWith(DEVICE_CONTACT_PREFIX)
                val actions = if (local) arrayOf(getString(favorite), getString(R.string.r_remove_device_contact))
                else if (state.canWriteContacts && contact.revision != null && !state.contactPending)
                    arrayOf(getString(favorite), getString(R.string.r_contact_edit)) else arrayOf(getString(favorite))
                ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.r_contact_options)
                    .setItems(actions) { _, index ->
                        if (index == 1) {
                            dialog.dismiss()
                            if (local) {
                                ModalSheetBuilder(this@ReceiverActivity).setTitle(R.string.r_remove_device_contact)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(android.R.string.ok) { _, _ ->
                                        runCatching { DeviceContactsStore(this@ReceiverActivity).remove(contact.id) }
                                            .onSuccess {
                                                val data = state.data
                                                state.data = data.copy(favoriteContacts = data.favoriteContacts - contact.id)
                                                    .withDeviceContacts(it)
                                                state.changed()
                                            }.onFailure {
                                                Toast.makeText(this@ReceiverActivity, R.string.r_contact_failed, Toast.LENGTH_SHORT).show()
                                            }
                                    }.show()
                            } else if (state.canWriteContacts && contact in state.data.contacts) {
                                editReceiverContact(contact).watchSenderContact(contact, editing = true)
                            }
                        } else if (local) {
                            runCatching { DeviceContactsStore(this@ReceiverActivity).setFavorite(contact.id, !isFavorite) }
                                .onSuccess {
                                    state.data = state.data.withDeviceContacts(it)
                                    dialog.dismiss()
                                    state.changed()
                                }.onFailure {
                                    Toast.makeText(this@ReceiverActivity, R.string.r_contact_failed, Toast.LENGTH_SHORT).show()
                                }
                        } else if (ReceiverService.current?.favoriteContact(contact) != true) {
                            ModalSheetBuilder(this@ReceiverActivity).setMessage(R.string.r_contact_failed)
                                .setPositiveButton(android.R.string.ok, null).show()
                        }
                    }.setNegativeButton(android.R.string.cancel, null).show().watchSenderContact(contact)
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { gravity = Gravity.END })
            addView(FrameLayout(this@ReceiverActivity).apply {
                background = rounded(color(MaterialR.attr.colorPrimaryContainer), 48)
                val letters = initials(contact.name)
                val picture = app.ezcall.android.ContactPhoto.decode(contact.photo)
                clipToOutline = true
                if (picture != null) addView(android.widget.ImageView(context).apply {
                    setImageBitmap(picture)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(-1, -1))
                else if (letters.isEmpty()) addView(smallIcon(R.drawable.ic_contacts, color(MaterialR.attr.colorOnPrimaryContainer)),
                    FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
                else addView(label(letters, R.style.TextAppearance_ezcall_HeadlineMedium, MaterialR.attr.colorOnPrimaryContainer)
                    .apply { gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                    FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(heading(contactTitle(contact), R.style.TextAppearance_ezcall_HeadlineSmall)
                .apply { gravity = Gravity.CENTER }, fullWidth(top = 12))
            if (phoneNumbers.isNotEmpty() || textNumbers.isNotEmpty()) addView(row().apply {
                addView(button(getString(R.string.r_call), R.drawable.ic_call) {
                    withNumber(R.string.r_call, phoneNumbers) { dial(it, name) }
                }.apply { isEnabled = phoneNumbers.isNotEmpty() }, actionWidth(true))
                addView(button(getString(R.string.r_messages), R.drawable.ic_sms, secondary = true) {
                    withNumber(R.string.r_messages, textNumbers) { compose(it, name) }
                }.apply { isEnabled = textNumbers.isNotEmpty() }, actionWidth())
            }, fullWidth(top = 16))
            if (contact.numbers.isNotEmpty()) addView(card(20).apply {
                setCardBackgroundColor(color(MaterialR.attr.colorSurfaceContainerLow))
                addView(column().apply {
                    setPaddingRelative(dp(16), dp(14), dp(8), dp(8))
                    addView(heading(getString(R.string.r_contact_numbers), R.style.TextAppearance_ezcall_TitleSmall), fullWidth())
                    contact.numbers.forEach { number ->
                        addView(row().apply {
                            minimumHeight = dp(52)
                            background = ripple(12)
                            setOnClickListener {
                                dialog.dismiss()
                                numberActions(number, name, sourceContact = contact)
                            }
                            addView(label(receiverNumberDisplay(number), R.style.TextAppearance_ezcall_BodyLarge),
                                LinearLayout.LayoutParams(0, -2, 1f))
                            addView(smallIcon(R.drawable.receiver_forward, color(MaterialR.attr.colorOnSurfaceVariant)),
                                LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
                        }, fullWidth())
                    }
                })
            }, fullWidth(top = 16))
        }
        dialog.setContentView(NestedScrollView(this).apply { addView(content) })
        dialog.show()
        dialog.watchSenderContact(contact)
    }

    private fun chooseCallReminder(callID: String, previous: Long) {
        if (!CallReminder.canNotify(this)) {
            ModalSheetBuilder(this).setMessage(R.string.reminder_permission)
                .setPositiveButton(android.R.string.ok) { _, _ -> openNotifications() }
                .setNegativeButton(R.string.ez_cancel, null).show()
            return
        }
        val zone = java.time.ZoneId.systemDefault()
        val initial = java.time.Instant.ofEpochMilli(previous.takeIf { it > System.currentTimeMillis() }
            ?: (System.currentTimeMillis() + 30 * 60_000L)).atZone(zone)
        val date = com.google.android.material.datepicker.MaterialDatePicker.Builder.datePicker()
            .setTitleText(R.string.reminder_action)
            .setSelection(initial.toLocalDate().toEpochDay() * 86_400_000L)
            .setCalendarConstraints(com.google.android.material.datepicker.CalendarConstraints.Builder()
                .setValidator(com.google.android.material.datepicker.DateValidatorPointForward.from(
                    java.time.LocalDate.now().toEpochDay() * 86_400_000L)).build())
            .build()
        date.addOnPositiveButtonClickListener { day ->
            val time = com.google.android.material.timepicker.MaterialTimePicker.Builder()
                .setTitleText(R.string.reminder_action)
                .setTimeFormat(if (android.text.format.DateFormat.is24HourFormat(phoneClockContext()))
                    com.google.android.material.timepicker.TimeFormat.CLOCK_24H else com.google.android.material.timepicker.TimeFormat.CLOCK_12H)
                .setHour(initial.hour).setMinute(initial.minute).build()
            time.addOnPositiveButtonClickListener {
                val at = java.time.LocalDate.ofEpochDay(day / 86_400_000L).atTime(time.hour, time.minute)
                    .atZone(zone).toInstant().toEpochMilli()
                val message = when {
                    at <= System.currentTimeMillis() -> getString(R.string.sms_future_time)
                    !state.paired || state.data.recentCalls.none { it.id == callID && it.kind == CallKind.MISSED } ->
                        getString(R.string.reminder_unavailable)
                    else -> {
                        CallReminder.schedule(this, callID, at)
                        getString(R.string.reminder_saved, scheduleDate(at))
                    }
                }
                android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
            }
            time.show(supportFragmentManager, "reminder-time")
        }
        date.show(supportFragmentManager, "reminder-date")
    }

    private fun numberActions(number: String, name: String?, callID: String? = null, sourceContact: ReceivedContact? = null) {
        if (callID != null && state.data.recentCalls.none { it.id == callID }) return
        val contactName = name?.takeIf(String::isNotBlank)
        val dialog = ModalSheetDialog(this)
        if (callID != null) {
            callHistoryDetails = callID to dialog
            dialog.setOnDismissListener { if (callHistoryDetails?.second === dialog) callHistoryDetails = null }
        }
        val content = column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPaddingRelative(dp(24), 0, dp(24), dp(20))
            addView(BottomSheetDragHandleView(this@ReceiverActivity), fullWidth())
            addView(badge(R.drawable.ic_contacts, MaterialR.attr.colorPrimaryContainer, MaterialR.attr.colorOnPrimaryContainer),
                LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(heading(contactName ?: receiverNumberDisplay(number), R.style.TextAppearance_ezcall_HeadlineSmall)
                .apply { gravity = Gravity.CENTER }, fullWidth(top = 12))
            if (contactName != null) addView(label(receiverNumberDisplay(number), R.style.TextAppearance_ezcall_BodyMedium,
                MaterialR.attr.colorOnSurfaceVariant).apply { gravity = Gravity.CENTER }, fullWidth(top = 4))
            if (!state.connected) addView(label(getString(R.string.r_sender_disconnected),
                R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant)
                .apply { gravity = Gravity.CENTER }, fullWidth(top = 8))
            addView(row().apply {
                addView(button(getString(R.string.r_call), R.drawable.ic_call, secondary = true) {
                    dialog.dismiss()
                    dial(number, contactName)
                }, actionWidth(true))
                addView(button(getString(R.string.r_messages), R.drawable.ic_sms, secondary = true) {
                    dialog.dismiss()
                    compose(number, contactName)
                }.apply { isEnabled = smsRecipient(number) != null }, actionWidth())
            }, fullWidth(top = 12))
            if (callID != null && state.data.recentCalls.any { it.id == callID && it.kind == CallKind.MISSED }) {
                val at = CallReminder.due(this@ReceiverActivity, callID)
                if (at > 0) addView(label(getString(R.string.reminder_saved, scheduleDate(at)),
                    R.style.TextAppearance_ezcall_BodyMedium).apply { gravity = Gravity.CENTER }, fullWidth(top = 12))
                addView(button(getString(if (at > 0) R.string.reminder_edit else R.string.reminder_action), 0, secondary = true) {
                    dialog.dismiss()
                    chooseCallReminder(callID, at)
                }, fullWidth(top = 8))
                if (at > 0) addView(button(getString(R.string.reminder_cancel), 0, secondary = true) {
                    CallReminder.schedule(this@ReceiverActivity, callID, 0)
                    dialog.dismiss()
                }, fullWidth(top = 4))
            }
            if (callID != null && state.canWriteContacts && smsRecipient(number) != null) {
                addView(button(getString(R.string.r_contact_add), R.drawable.ic_contacts, secondary = true) {
                    dialog.dismiss()
                    if (state.canWriteContacts) editReceiverContact(null, number)
                }, fullWidth(top = 8))
            }
        }
        dialog.setContentView(NestedScrollView(this).apply { addView(content) })
        dialog.show()
        sourceContact?.let { dialog.watchSenderContact(it) }
    }

    private fun closeDial() {
        val page = dialPage ?: return
        screenContent.removeView(page)
        dialPage = null
        dialUpdate = null
        dialDraft = null
        dialBack.isEnabled = false
        toolbar.isVisible = true
        dashboard.isVisible = !settingsBack.isEnabled && (state.paired || pairKey.exists())
    }

    private fun dial(initial: String = "", contact: String? = null, saved: Bundle? = null) {
        if (dialPage != null) return
        val page = column().apply { setBackgroundColor(color(MaterialR.attr.colorSurface)) }
        page.addView(MaterialToolbar(this).apply {
            setTitle(R.string.r_new_call)
            minimumHeight = dp(56)
            setNavigationIcon(R.drawable.receiver_back)
            setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            setNavigationOnClickListener { closeDial() }
        }, fullWidth())
        val pad = column().apply {
            gravity = Gravity.CENTER_VERTICAL
            val side = dp(((resources.configuration.screenWidthDp.coerceAtMost(600) - 420) / 2).coerceAtLeast(24))
            setPaddingRelative(side, dp(16), side, dp(24))
        }
        val title = heading("", R.style.TextAppearance_ezcall_TitleMedium).apply {
            gravity = Gravity.CENTER
        }
        pad.addView(title, fullWidth(bottom = 6))
        val input = AppCompatEditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            setSingleLine()
            showSoftInputOnFocus = false
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            hint = getString(R.string.r_phone_number)
            setTextAppearance(R.style.TextAppearance_ezcall_HeadlineMedium)
            setTextColor(color(MaterialR.attr.colorOnSurface))
            setHintTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
            background = null
            minHeight = dp(56)
            setPaddingRelative(dp(8), dp(8), dp(8), dp(8))
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
            setText(saved?.getString("input") ?: initial)
            setSelection((saved?.getInt("cursor") ?: length()).coerceIn(0, length()))
        }
        fun edit(key: String) {
            val start = minOf(input.selectionStart, input.selectionEnd).takeIf { it >= 0 } ?: input.length()
            val end = maxOf(input.selectionStart, input.selectionEnd).takeIf { it >= 0 } ?: input.length()
            val from = if (key.isEmpty() && start == end) (start - 1).coerceAtLeast(0) else start
            input.text?.replace(from, end, key)
        }
        val erase = iconButton(R.drawable.ic_backspace, getString(R.string.r_delete_digit)) { edit("") }.apply {
            setOnLongClickListener { input.text?.clear(); true }
        }
        pad.addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(color(MaterialR.attr.colorSurfaceContainerHigh), 24)
            setPaddingRelative(dp(8), dp(4), dp(8), dp(4))
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(erase, LinearLayout.LayoutParams(dp(48), dp(48)))
        }, fullWidth(bottom = 12))

        val suggestions = app.ezcall.android.DialSuggestions(input, R.string.dial_more_count, R.string.dial_more_accessibility)
        pad.addView(suggestions, fullWidth())
        val directory = state.data
        kotlin.concurrent.thread(name = "dial-directory") {
            val items = directory.directory.flatMap { entry ->
                entry.numbers.map { app.ezcall.android.DialEntry(entry.name, it, directory.isFavorite(entry)) }
            }
            runOnUiThread { if (input.isAttachedToWindow && !isDestroyed) suggestions.load(items) }
        }
        val legends = app.ezcall.android.DialEntry.labels(resources.configuration.locales[0].language == "fa")
        "123456789*0#".chunked(3).forEachIndexed { index, keys ->
            val keyRow = row().apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                isBaselineAligned = false
            }
            keys.forEachIndexed { col, digit ->
                val legend = legends[index * 3 + col]
                val key = MaterialButton(this, null, MaterialR.attr.materialButtonTonalStyle).apply {
                    isAllCaps = false
                    textSize = 28f
                    minimumHeight = dp(64)
                    includeFontPadding = false
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = dp(24)
                    backgroundTintList = ColorStateList.valueOf(color(if (digit.isDigit())
                        MaterialR.attr.colorSurfaceContainerHigh else MaterialR.attr.colorSecondaryContainer))
                    setTextColor(color(if (digit.isDigit()) MaterialR.attr.colorOnSurface else MaterialR.attr.colorOnSecondaryContainer))
                    text = buildSpannedString {
                        append(digit)
                        if (legend.isNotEmpty()) {
                            append('\n')
                            append(legend, RelativeSizeSpan(0.40f), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    textDirection = View.TEXT_DIRECTION_LTR
                    contentDescription = digit.toString()
                    setOnClickListener { edit(digit.toString()) }
                    if (digit == '0') {
                        contentDescription = getString(R.string.r_dial_zero)
                        setOnLongClickListener { edit("+"); true }
                    }
                }
                keyRow.addView(key, actionWidth(spacing = col < 2).apply { height = -1 })
            }
            pad.addView(keyRow, fullWidth(bottom = 8))
        }
        var request: String? = saved?.getString("request")
        var submitting = false
        var failure: String? = saved?.getString("failure")
        val dialStatus = label("", R.style.TextAppearance_ezcall_BodyMedium, MaterialR.attr.colorOnSurfaceVariant).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        lateinit var updateActions: () -> Unit
        val simPicker = SimPicker(this, calls = true) { updateActions() }.apply {
            selected = if (saved != null) saved.getInt("sim", -1).takeIf { it >= 0 }
                else callSimPreferences.getInt("call_line", -1).takeIf { it >= 0 }
            setIconResource(R.drawable.tools_sim)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        val call = button(getString(R.string.r_call), R.drawable.ic_call) {
            val typed = input.text.toString().trim()
            if (PhoneToolsActivity.isCarrierCode(typed)) {
                val explicitSim = simPicker.request
                val sim = explicitSim ?: state.simRoutes?.default(calls = true)
                closeDial()
                startActivity(Intent(this, PhoneToolsActivity::class.java).putExtra(PhoneToolsActivity.KEYPAD_CODE, typed)
                    .putExtra(PhoneToolsActivity.KEYPAD_SIM_EXPLICIT, explicitSim != null)
                    .apply { if (sim != null) putExtra(PhoneToolsActivity.KEYPAD_SIM, sim) })
                return@button
            }
            val number = receiverDialNumber(typed) ?: return@button
            fun submit(sim: Int?) {
                failure = null
                submitting = true
                updateActions()
                val place: (Boolean) -> Unit = { allowed ->
                    if (dialPage === page) {
                        submitting = false
                        val relay = ReceiverService.current
                        val audioIssue = relay?.outgoingAudioIssue(allowed)
                        if (audioIssue != null) {
                            failure = getString(audioIssue)
                            if (audioIssue == R.string.r_dial_microphone_needed && !shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)) {
                                ModalSheetBuilder(this).setMessage(audioIssue)
                                    .setPositiveButton(R.string.ez_settings) { _, _ -> openAppSettings() }
                                    .setNegativeButton(android.R.string.cancel, null).show()
                            }
                        } else {
                            request = relay?.dial(number, allowed, sim)
                            if (request == null) failure = getString(R.string.r_dial_failed)
                            else request?.let { startActivity(receiverCallScreen(it, number, contact?.takeIf { input.text.toString() == initial })) }
                        }
                        updateActions()
                    }
                }
                if (state.audioMode == "two_way") microphone(place) else place(false)
            }
            fun confirmCall(sim: Int?) {
                if (state.audioMode != "two_way" && !handsetCallAudioAcknowledged(this)) {
                    ModalSheetBuilder(this).setTitle(R.string.r_handset_audio_title)
                        .setMessage(R.string.r_handset_audio_warning)
                        .setPositiveButton(R.string.r_call) { _, _ ->
                            acknowledgeHandsetCallAudio(this)
                            submit(sim)
                        }
                        .setNegativeButton(android.R.string.cancel, null).show()
                } else submit(sim)
            }
            if (callSimChoiceRequired(state.simRoutes, alwaysAskForCallSim) &&
                (alwaysAskForCallSim || simPicker.request == null)) {
                val lines = state.simRoutes?.available(calls = true).orEmpty()
                if (lines.isNotEmpty()) ModalSheetBuilder(this).setTitle(R.string.ez_sim_choose)
                    .setItems(lines.map { it.label }.toTypedArray()) { _, index -> confirmCall(lines[index].id) }
                    .setNegativeButton(android.R.string.cancel, null).show()
            } else confirmCall(simPicker.request)
        }
        updateActions = update@{
            if (request != null && state.inCall?.id == request) {
                closeDial()
                return@update
            }
            if (request != null && !state.pendingCall) {
                request = null
                failure = receiverNotice(state.detail).ifBlank { getString(R.string.r_dial_failed) }
            }
            val typed = input.text?.toString().orEmpty()
            val carrier = PhoneToolsActivity.isCarrierCode(typed)
            val valid = carrier || receiverDialNumber(typed) != null
            val mustChooseSim = !carrier && callSimChoiceRequired(state.simRoutes, alwaysAskForCallSim) &&
                (alwaysAskForCallSim || simPicker.request == null)
            val canChooseSim = state.simRoutes?.available(calls = true)?.isNotEmpty() == true
            call.setText(if (carrier) R.string.ez_tools_ussd else R.string.r_call)
            val contactTitle = contact?.takeIf { typed == initial }.orEmpty()
            title.updateText(contactTitle)
            title.isVisible = contactTitle.isNotBlank()
            erase.isEnabled = typed.isNotEmpty()
            erase.alpha = if (erase.isEnabled) 1f else 0.42f
            val reason = when {
                !state.connected -> R.string.r_sender_disconnected
                request != null || submitting -> R.string.r_dialing
                state.inCall != null || state.pendingCall -> R.string.r_finish_other_call
                carrier && state.phoneTools?.optBoolean("phone_allowed") != true -> R.string.ez_tools_phone_opt_in
                !carrier && !state.canDial -> R.string.r_call_control_needed
                !carrier && state.awaitingCallSimStatus -> R.string.r_wait_sender
                else -> 0
            }
            val status = when {
                reason != 0 -> getString(reason)
                failure != null -> failure.orEmpty()
                typed.isNotBlank() && !valid -> getString(R.string.r_incomplete_number)
                !carrier && (state.simRoutes?.needsSystemCallSim == true || (mustChooseSim && !canChooseSim)) ->
                    getString(R.string.r_default_call_sim_hint)
                else -> ""
            }
            dialStatus.isVisible = status.isNotBlank()
            dialStatus.setTextColor(color(if (reason == 0 && failure != null) androidx.appcompat.R.attr.colorError
                else MaterialR.attr.colorOnSurfaceVariant))
            dialStatus.updateText(status)
            simPicker.render(reason == 0)
            if (mustChooseSim) simPicker.isVisible = false
            call.isEnabled = reason == 0 && valid && (carrier || if (mustChooseSim) canChooseSim else simPicker.canUse)
        }
        input.doAfterTextChanged { failure = null; updateActions() }
        pad.addView(dialStatus, fullWidth(top = 4))
        pad.addView(simPicker, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(6)
        })
        call.minWidth = dp(148)
        call.minimumHeight = dp(60)
        call.cornerRadius = dp(28)
        pad.addView(call, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
        })
        page.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(pad)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        dialPage = page
        dialUpdate = updateActions
        dialDraft = {
            Bundle().apply {
                putString("initial", initial)
                putString("contact", contact)
                putString("input", input.text?.toString())
                putInt("cursor", input.selectionEnd)
                putString("request", request)
                putString("failure", failure)
                simPicker.selected?.let { putInt("sim", it) }
            }
        }
        screenContent.addView(page, FrameLayout.LayoutParams(-1, -1))
        toolbar.isVisible = false
        dashboard.isVisible = false
        dialBack.isEnabled = true
        ViewCompat.setAccessibilityPaneTitle(page, getString(R.string.r_new_call))
        updateActions()
    }

    private fun compose(initial: String? = null, name: String? = null, messageID: String? = null) {
        startActivity(Intent(this, ConversationActivity::class.java).putExtra("address", initial).putExtra("name", name).putExtra("messageID", messageID))
    }

    private fun microphone(action: (Boolean) -> Unit) {
        val granted = microphoneAllowed()
        val needsMic = state.microphoneOffered || state.audioMode == "two_way"
        if (!needsMic || granted) action(needsMic && granted)
        else {
            micAction = action
            requestPermissions(arrayOf(permission.RECORD_AUDIO), MIC)
        }
    }

    private fun microphoneAllowed() = checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun camera() {
        statusOverride = null
        if (checkSelfPermission(permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openScanner()
        else cameraPermission.launch(permission.CAMERA)
    }

    private fun openScanner() = scanner.launch(Intent(this, PairingScannerActivity::class.java))

    private fun choosePhoto() {
        statusOverride = null
        val pickerOpened = Build.VERSION.SDK_INT >= 33 && runCatching {
            startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), PHOTO)
        }.isSuccess
        if (!pickerOpened && !runCatching {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), PHOTO)
        }.isSuccess) {
            statusOverride = getString(R.string.r_no_photo_picker)
            render()
        }
    }

    @Deprecated("Activity result for the image picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PHOTO || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        openingQR = true
        render()
        thread(name = "ezcall-qr") {
            val credential = runCatching { decode(uri) }.getOrNull()
            runOnUiThread {
                if (isDestroyed) {
                    credential?.fill(0)
                    return@runOnUiThread
                }
                openingQR = false
                receiveQr(credential)
            }
        }
    }

    private fun receiveQr(credential: ByteArray?) {
        if (credential == null) {
            statusOverride = getString(R.string.r_no_code)
        } else if (state.paired || pairKey.exists()) {
            credential.fill(0)
        } else {
            pairing.replace(credential)
            statusOverride = null
            when {
                ReceiverBluetooth.canScan(this) -> beginPairing()
                ReceiverBluetooth.hasPermission(this) -> openSystemSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                nearbyDenied && ReceiverBluetooth.permissions().all { !shouldShowRequestPermissionRationale(it) } -> openAppSettings()
                else -> requestNearby()
            }
        }
        render()
    }

    private fun decode(uri: Uri): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1_200))
        }
        val image = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        try {
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return decodePairingQr(RGBLuminanceSource(image.width, image.height, pixels))
        } finally {
            image.recycle()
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

    private fun ensureLocalHotspotPrompt() {
        if (!state.paired || isFinishing || isDestroyed) return
        if (ReceiverHotspotPermissions.granted(this)) return
        val snapshot = state.localHotspot
        if (!snapshot.hasOffer && snapshot.phase != ReceiverJoinPhase.WAITING_PERMISSION) return
        val preferences = getSharedPreferences("receiver_local_hotspot", MODE_PRIVATE)
        if (preferences.getBoolean("asked", false)) return
        preferences.edit().putBoolean("asked", true).apply()
        ModalSheetBuilder(this).setTitle(R.string.r_local_hotspot_permission_title)
            .setMessage(R.string.r_local_hotspot_permission_message)
            .setNegativeButton(R.string.r_local_hotspot_not_now, null)
            .setPositiveButton(R.string.r_local_hotspot_allow) { _, _ ->
                requestPermissions(ReceiverHotspotPermissions.required(), LOCAL_HOTSPOT)
            }.show()
    }

    private fun requestLocalHotspot() {
        if (ReceiverHotspotPermissions.granted(this)) {
            ReceiverService.current?.refreshLocalHotspotPermissions()
            ReceiverService.current?.retryLocalHotspot()
        } else {
            requestPermissions(ReceiverHotspotPermissions.required(), LOCAL_HOTSPOT)
        }
    }

    private fun requestNearby() {
        requestPermissions(ReceiverBluetooth.permissions(), NEARBY)
    }

    private fun beginPairing() {
        if (state.paired || pairKey.exists()) {
            pairing.clear()
            return
        }
        if (!ReceiverBluetooth.canScan(this)) return
        val pending = pairing.take(serviceRunning = ReceiverService.current != null) ?: return
        statusOverride = null
        state.detail = ""
        awaitingPair = true
        runCatching { ReceiverService.start(this, pending) }.onFailure {
            awaitingPair = false
            statusOverride = getString(R.string.r_start_failed)
        }
        // The start request has handed the Intent to Android's service manager.
        pending.fill(0)
    }

    private fun cancelPairing() {
        if (pairing.hasPending) {
            pairing.clear()
            statusOverride = null
            render()
        } else ReceiverService.current?.forget()
    }

    private fun startReceiver(checkPezhvak: Boolean = false) {
        statusOverride = null
        runCatching { ReceiverService.start(this, checkPezhvak = checkPezhvak) }.onFailure {
            statusOverride = getString(R.string.r_start_failed)
        }
    }

    override fun onDestroy() {
        closeDial()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        when (requestCode) {
            NEARBY -> {
                nearbyDenied = !ReceiverBluetooth.hasPermission(this)
                if (nearbyDenied) {
                    statusOverride = getString(if (ReceiverBluetooth.needsLocation()) R.string.r_legacy_location_detail else R.string.r_nearby_denied)
                } else if (!ReceiverBluetooth.locationEnabled(this)) {
                    openSystemSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } else if (pairing.hasPending) {
                    beginPairing()
                } else if (doctorAfterNearby && pairKey.exists()) {
                    runPezhvak()
                } else if (pairKey.exists() && ReceiverService.current == null) {
                    startReceiver()
                } else {
                    statusOverride = null
                }
            }
            LOCAL_HOTSPOT -> ReceiverService.current?.refreshLocalHotspotPermissions()
            NOTIFICATIONS -> notificationsDenied = results.firstOrNull() != PackageManager.PERMISSION_GRANTED
            DEVICE_CONTACTS -> {
                if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) importDeviceContacts()
                else Toast.makeText(this, R.string.r_device_contacts_permission, Toast.LENGTH_SHORT).show()
            }
            MIC -> {
                val action = micAction
                micAction = null
                microphoneDenied = results.firstOrNull() != PackageManager.PERMISSION_GRANTED
                if (!microphoneDenied && recheckDoctor) {
                    recheckDoctor = false
                    runPezhvak()
                }
                action?.invoke(!microphoneDenied)
            }
        }
        render()
    }


    private fun label(value: String, appearance: Int, tone: Int = MaterialR.attr.colorOnSurface) = TextView(this).apply {
        text = value
        setTextAppearance(appearance)
        setTextColor(color(tone))
    }

    private fun heading(value: String, appearance: Int, tone: Int = MaterialR.attr.colorOnSurface) =
        label(value, appearance, tone).apply { ViewCompat.setAccessibilityHeading(this, true) }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }

    private fun fullWidth(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    private fun actionWidth(spacing: Boolean = false) = LinearLayout.LayoutParams(0, -2, 1f).apply {
        if (spacing) marginEnd = dp(8)
    }

    private fun card(corner: Int) = MaterialCardView(this).apply {
        radius = dp(corner).toFloat()
        cardElevation = 0f
        strokeWidth = 0
    }

    private fun rounded(fill: Int, corner: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(corner).toFloat()
    }

    private fun ripple(corner: Int) = RippleDrawable(
        ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(color(MaterialR.attr.colorOnSurface), 31)),
        null, rounded(Color.WHITE, corner)
    )

    private fun badge(image: Int, surface: Int, ink: Int) = FrameLayout(this).apply {
        background = rounded(color(surface), 24)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(smallIcon(image, color(ink)), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
    }

    private fun smallIcon(image: Int, tint: Int) = ImageView(this).apply {
        setImageResource(image)
        imageTintList = ColorStateList.valueOf(tint)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun iconDrawable(image: Int, tone: Int) = requireNotNull(AppCompatResources.getDrawable(this, image)).mutate()
        .apply { setTint(color(tone)) }

    private fun iconButton(image: Int, text: String, click: () -> Unit) = ImageButton(this).apply {
        contentDescription = text
        tooltipText = text
        setImageDrawable(iconDrawable(image, MaterialR.attr.colorOnPrimaryContainer))
        background = ripple(24)
        setOnClickListener { click() }
    }

    private fun button(value: String, image: Int, secondary: Boolean = false, danger: Boolean = false,
                       tonal: Boolean = false, click: () -> Unit) =
        MaterialButton(this, null, when {
            tonal -> MaterialR.attr.materialButtonTonalStyle
            secondary -> MaterialR.attr.materialButtonOutlinedStyle
            else -> MaterialR.attr.materialButtonStyle
        }).apply {
            text = value
            isAllCaps = false
            minimumHeight = dp(54)
            maxLines = 3
            insetTop = dp(2)
            insetBottom = dp(2)
            if (image != 0) setIconResource(image)
            iconSize = dp(20)
            iconPadding = dp(8)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            if (danger) {
                val disabled = intArrayOf(-android.R.attr.state_enabled)
                val states = arrayOf(disabled, intArrayOf())
                backgroundTintList = ColorStateList(states,
                    intArrayOf(color(MaterialR.attr.colorSurfaceContainerHigh), getColor(R.color.receiver_call_end)))
                val foreground = ColorStateList(states,
                    intArrayOf(color(MaterialR.attr.colorOnSurfaceVariant), Color.WHITE))
                setTextColor(foreground)
                iconTint = foreground
            }
            setOnClickListener { click() }
        }

    private fun color(attribute: Int) = MaterialColors.getColor(this, attribute, 0)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun visible(show: Boolean) = if (show) View.VISIBLE else View.GONE
    private fun TextView.updateText(value: String) { if (text.toString() != value) text = value }

    private fun date(value: Long): String = when {
        value <= 0 -> ""
        DateUtils.isToday(value) -> android.text.format.DateFormat.getTimeFormat(phoneClockContext()).format(Date(value))
        else -> DateUtils.formatDateTime(this, value, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }

    private fun day(value: Long): String = DateUtils.getRelativeTimeSpanString(value, System.currentTimeMillis(),
        DateUtils.DAY_IN_MILLIS, DateUtils.FORMAT_ABBREV_MONTH).toString()

    private fun initials(name: String) = name.trim().split(Regex("\\s+"), limit = 2)
        .mapNotNull { it.firstOrNull()?.uppercase() }.joinToString("")

    private enum class Destination(val title: Int, val icon: Int, val emptyTitle: Int, val emptyDetail: Int) {
        CALLS(R.string.r_calls, R.drawable.ic_call, R.string.r_no_calls,
            R.string.r_no_calls_detail),
        MESSAGES(R.string.r_messages, R.drawable.ic_sms, R.string.r_no_messages,
            R.string.r_no_messages_detail),
        CONTACTS(R.string.ez_contacts, R.drawable.ic_contacts, R.string.r_no_contacts,
            R.string.r_no_contacts_detail)
    }

    private data class Row(val title: String, val subtitle: String, val time: String, val image: Int,
        val day: String? = null, val avatar: String? = null, val photo: String? = null, val unread: Boolean = false,
        val pinned: Boolean = false, val selected: Boolean = false, val missed: Boolean = false, val badge: String? = null,
        val longPress: (() -> Unit)? = null, val open: () -> Unit)

    private inner class Rows : BaseAdapter() {
        private var rows = emptyList<Row>()
        fun update(value: List<Row>) {
            rows = value
            notifyDataSetChanged()
        }
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, existing: View?, parent: ViewGroup): View =
            (existing as? EntryView ?: EntryView()).apply {
                val item = getItem(position)
                val first = position == 0 || item.day != getItem(position - 1).day
                val last = position == count - 1 || item.day != getItem(position + 1).day
                bind(item, first, last)
            }
    }

    private inner class EntryView : LinearLayout(this@ReceiverActivity) {
        private val accent = MaterialR.attr.colorOnPrimaryContainer
        private val symbol = smallIcon(R.drawable.ic_call, color(accent))
        private val monogram = label("", R.style.TextAppearance_ezcall_LabelLarge, accent).apply { gravity = Gravity.CENTER }
        private val picture = android.widget.ImageView(this@ReceiverActivity).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
        }
        private val portrait = FrameLayout(this@ReceiverActivity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            clipToOutline = true
            addView(picture, FrameLayout.LayoutParams(-1, -1))
            addView(symbol, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            addView(monogram, FrameLayout.LayoutParams(-1, -1))
        }
        private val dateTitle = heading("", R.style.TextAppearance_ezcall_LabelLarge, androidx.appcompat.R.attr.colorPrimary)
        private val title = label("", R.style.TextAppearance_ezcall_TitleMedium).singleLine()
        private val detail = label("", R.style.TextAppearance_ezcall_BodyMedium,
            MaterialR.attr.colorOnSurfaceVariant).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        private val time = label("", R.style.TextAppearance_ezcall_LabelMedium, MaterialR.attr.colorOnSurfaceVariant)
        private val pin = smallIcon(R.drawable.receiver_pin, color(MaterialR.attr.colorOnSurfaceVariant)).apply {
            contentDescription = getString(R.string.sms_pinned)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        private val unreadDot = View(this@ReceiverActivity).apply {
            background = rounded(color(androidx.appcompat.R.attr.colorPrimary), 4)
            contentDescription = getString(R.string.sms_unread)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        private val badge = label("", R.style.TextAppearance_ezcall_LabelSmall,
            MaterialR.attr.colorOnPrimaryContainer).apply {
            background = rounded(color(MaterialR.attr.colorPrimaryContainer), 8)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val indicators = row().apply {
            addView(badge, LayoutParams(-2, -2).apply { marginEnd = dp(4) })
            addView(pin, LayoutParams(dp(16), dp(16)))
            addView(unreadDot, LayoutParams(dp(8), dp(8)).apply { marginStart = dp(4) })
        }
        private val body = row()

        init {
            orientation = VERTICAL
            layoutParams = AbsListView.LayoutParams(-1, -2)
            isScreenReaderFocusable = true
            setPaddingRelative(dp(24), 0, dp(24), 0)
            addView(dateTitle, fullWidth(top = 8, bottom = 10))
            addView(body.apply {
                minimumHeight = dp(68)
                setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
                addView(portrait, LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) })
                addView(column().apply { addView(title); addView(detail, fullWidth(top = 2)) },
                    LayoutParams(0, -2, 1f))
                addView(column().apply {
                    gravity = Gravity.END
                    addView(time, LayoutParams(-2, -2))
                    addView(indicators, fullWidth(top = 4).apply { width = -2; gravity = Gravity.END })
                }, LayoutParams(-2, -2).apply { marginStart = dp(12) })
            }, fullWidth(bottom = 1))
        }

        fun bind(entry: Row, first: Boolean, last: Boolean) {
            val directory = entry.avatar != null
            val inset = dp(if (directory) 20 else 24)
            setPaddingRelative(inset, 0, inset, 0)
            val bodyInset = dp(if (directory) 4 else 12)
            body.setPaddingRelative(bodyInset, dp(10), bodyInset, dp(10))
            val avatarSize = dp(if (directory) 44 else 40)
            if (portrait.layoutParams.width != avatarSize) {
                portrait.layoutParams = portrait.layoutParams.apply { width = avatarSize; height = avatarSize }
            }
            val letters = entry.avatar?.let(::initials).orEmpty()
            val avatarColor = if (entry.avatar.orEmpty().hashCode() % 2 == 0) MaterialR.attr.colorPrimaryContainer
                else MaterialR.attr.colorSecondaryContainer
            portrait.background = rounded(color(when {
                entry.missed -> MaterialR.attr.colorErrorContainer
                directory -> avatarColor
                else -> MaterialR.attr.colorPrimaryContainer
            }), 24)
            symbol.imageTintList = ColorStateList.valueOf(color(if (entry.missed) MaterialR.attr.colorOnErrorContainer else accent))
            title.setTextColor(color(if (entry.missed) androidx.appcompat.R.attr.colorError else MaterialR.attr.colorOnSurface))
            symbol.setImageResource(if (entry.selected) R.drawable.receiver_check else entry.image)
            val photo = if (entry.selected) null else app.ezcall.android.ContactPhoto.decode(entry.photo)
            picture.setImageBitmap(photo)
            picture.isVisible = photo != null
            symbol.isVisible = photo == null && (letters.isEmpty() || entry.selected)
            monogram.isVisible = photo == null && !symbol.isVisible
            monogram.text = letters
            dateTitle.isVisible = first && entry.day != null
            dateTitle.text = entry.day.orEmpty()
            val top = if (first) dp(20).toFloat() else 0f
            val bottom = if (last) dp(20).toFloat() else 0f
            body.background = if (directory) {
                if (entry.selected) rounded(color(MaterialR.attr.colorPrimaryContainer), 16) else null
            } else GradientDrawable().apply {
                setColor(color(MaterialR.attr.colorSurfaceContainerLow))
                cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
            }
            body.minimumHeight = dp(if (directory) 64 else 68)
            title.text = entry.title
            title.typeface = Typeface.create(title.typeface, if (entry.unread) 700 else 500, false)
            detail.text = entry.subtitle
            detail.visibility = visible(entry.subtitle.isNotEmpty())
            time.text = entry.time
            time.visibility = visible(entry.time.isNotEmpty())
            indicators.isVisible = entry.pinned || entry.unread || !entry.badge.isNullOrEmpty()
            badge.isVisible = !entry.badge.isNullOrEmpty()
            badge.text = entry.badge.orEmpty()
            pin.isVisible = entry.pinned
            unreadDot.isVisible = entry.unread
            ViewCompat.setStateDescription(this, if (entry.selected) getString(R.string.sms_selected) else null)
        }
    }

    private fun TextView.singleLine() = apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }

    companion object {
        private const val DIAL_REQUEST = "app.ezcall.receiver.DIAL_REQUEST"
        private val dialRequests = DialRequests()
        private val offlineReader = java.util.concurrent.Executors.newSingleThreadExecutor()
        internal fun dialIntent(context: Context, number: String, contact: String?) =
            Intent(context, ReceiverActivity::class.java).putExtra(DIAL_REQUEST, dialRequests.offer(number, contact))

        private const val PHOTO = 102
        private const val NEARBY = 103
        private const val NOTIFICATIONS = 104
        private const val MIC = 105
        private const val DEVICE_CONTACTS = 114
        private const val LOCAL_HOTSPOT = 115
        private const val SETTINGS = 106
        private const val DIRECTORY_MENU = 1
    }
}
