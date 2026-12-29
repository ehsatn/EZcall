package app.ezcall.receiver

import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import app.ezcall.android.PairKey
import app.ezcall.android.Wire
import app.ezcall.android.phoneClockContext
import com.google.android.material.R as M
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import app.ezcall.android.ModalSheetBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

internal class ConversationActivity : AppCompatActivity() {
    private val state get() = ReceiverState
    private var address: String? = null
    private var copiedFromAlert = false
    private var submittedScheduleBody: String? = null
    private var openedThread: String? = null
    private var seenThreadMessages = emptySet<String>()
    private var contactName: String? = null
    private var requestedMessage: String? = null
    private var searchQuery = ""
    private var searchIndex = 0
    private var highlightedMessage: String? = null
    private lateinit var searchBack: OnBackPressedCallback
    private lateinit var searchPanel: LinearLayout
    private lateinit var searchField: TextInputLayout
    private lateinit var searchPosition: TextView
    private lateinit var searchPrevious: MaterialButton
    private lateinit var searchNext: MaterialButton
    private lateinit var searchAction: MenuItem
    private lateinit var threadMenu: MenuItem
    private lateinit var toolbar: MaterialToolbar
    private lateinit var recipient: TextInputEditText
    private lateinit var recipientField: TextInputLayout
    private lateinit var recipientChoices: LinearLayout
    private lateinit var composer: TextInputEditText
    private lateinit var messageField: TextInputLayout
    private lateinit var send: MaterialButton
    private lateinit var simPicker: SimPicker
    private var lineChosen = false
    private var lineAddress: String? = null
    private var lineHistory: List<ReceivedSms>? = null
    private var replySim: Int? = null
    private lateinit var availabilityCard: MaterialCardView
    private lateinit var availability: TextView
    private lateinit var reconnect: MaterialButton
    private lateinit var scroll: ScrollView
    private lateinit var bubbles: LinearLayout
    private lateinit var empty: LinearLayout
    private var lastRows: List<Pair<ReceivedSms, String?>>? = null
    private var historyPage = 0
    private var lastRange: Pair<Int, Int>? = null
    private var lastContacts: List<ReceivedContact>? = null
    private var lastRecipientQuery: String? = null
    private var lastClock24Hour: Boolean? = null
    private var lastStars = emptySet<String>()
    private var lastGuardState: Any? = null
    private val selectedMessages = mutableSetOf<String>()
    private var selectingMessages = false
    private var renderedReactions = emptyMap<String, List<SmsReaction>>()
    private val threads = ConversationThreadIndex()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ReceiverService.current == null) {
            state.paired = PairKey(this).exists()
            if (state.paired) {
                if (ReceiverBluetooth.canScan(this)) ReceiverService.start(this)
                loadVaultInBackground()
            }
        }
        if (!state.paired) { finish(); return }
        address = savedInstanceState?.getString("address") ?: intent.getStringExtra("address")
        historyPage = savedInstanceState?.getInt("historyPage") ?: 0
        contactName = savedInstanceState?.getString("contactName") ?: intent.getStringExtra("name")
        requestedMessage = if (savedInstanceState == null) intent.getStringExtra("messageID")
            else savedInstanceState.getString("messageID")
        searchQuery = savedInstanceState?.getString("searchQuery").orEmpty()
        searchIndex = savedInstanceState?.getInt("searchIndex") ?: 0
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false
        val root = column().apply { setBackgroundColor(tone(M.attr.colorSurface)) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            val side = dp(((resources.configuration.screenWidthDp - 600) / 2).coerceAtLeast(0))
            view.setPadding(bars.left + side, bars.top, bars.right + side, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        toolbar = MaterialToolbar(this).apply {
            setNavigationIcon(R.drawable.receiver_back)
            setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
            setNavigationOnClickListener {
                when {
                    selectingMessages -> exitMessageSelection()
                    searchPanel.isVisible -> closeSearch()
                    else -> finish()
                }
            }
        }
        searchAction = toolbar.menu.add(R.string.sms_search_thread).setIcon(R.drawable.receiver_search).apply {
            iconTintList = ColorStateList.valueOf(tone(M.attr.colorOnSurface))
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { openSearch(); true }
        }
        threadMenu = toolbar.menu.add(R.string.sms_options).setOnMenuItemClickListener {
            if (selectingMessages) showSelectedMessageActions() else showThreadActions()
            true
        }
        root.addView(toolbar)
        searchPanel = column().apply {
            setPaddingRelative(dp(16), 0, dp(16), 0)
            searchField = directorySearch(R.string.sms_search_thread, searchQuery) {
                searchQuery = it
                searchIndex = 0
                render()
            }
            addView(searchField, LinearLayout.LayoutParams(-1, -2))
            addView(LinearLayout(this@ConversationActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                searchPosition = TextView(this@ConversationActivity).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
                    setTextColor(tone(M.attr.colorOnSurfaceVariant))
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    setPaddingRelative(dp(8), 0, 0, 0)
                }
                addView(searchPosition, LinearLayout.LayoutParams(0, -2, 1f))
                searchPrevious = searchStep(R.string.sms_search_previous, -1)
                searchNext = searchStep(R.string.sms_search_next, 1)
                addView(searchPrevious, LinearLayout.LayoutParams(dp(48), dp(48)))
                addView(searchNext, LinearLayout.LayoutParams(dp(48), dp(48)))
            }, LinearLayout.LayoutParams(-1, -2))
            isVisible = savedInstanceState?.getBoolean("searchOpen") == true
        }
        root.addView(searchPanel, LinearLayout.LayoutParams(-1, -2))
        searchBack = object : OnBackPressedCallback(searchPanel.isVisible) {
            override fun handleOnBackPressed() {
                if (selectingMessages) exitMessageSelection() else closeSearch()
            }
        }
        onBackPressedDispatcher.addCallback(this, searchBack)
        recipientField = TextInputLayout(this).apply {
            isHintEnabled = false
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
            boxBackgroundColor = tone(M.attr.colorSurfaceContainerHigh)
            boxStrokeWidth = 0
            boxStrokeWidthFocused = 0
            val corner = dp(26).toFloat()
            setBoxCornerRadii(corner, corner, corner, corner)
            setStartIconDrawable(R.drawable.ic_contacts)
            setStartIconTintList(ColorStateList.valueOf(tone(M.attr.colorOnSurfaceVariant)))
            endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
        }
        recipient = TextInputEditText(recipientField.context).apply {
            hint = getString(R.string.r_recipient)
            setHintTextColor(tone(M.attr.colorOnSurfaceVariant))
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME
            imeOptions = EditorInfo.IME_ACTION_NEXT
            minHeight = dp(56)
            background = null
            setPaddingRelative(dp(14), dp(12), dp(14), dp(12))
            setText(savedInstanceState?.getString("recipient"))
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_NEXT) false
                else {
                    val number = smsRecipient(text?.toString().orEmpty())
                    if (number == null) recipientField.error = getString(R.string.r_enter_number)
                    else selectRecipient(number)
                    true
                }
            }
        }
        recipientField.addView(recipient)
        root.addView(recipientField, margins(-1, -2).apply { topMargin = dp(8) })
        bubbles = column().apply {
            gravity = Gravity.BOTTOM
            setPaddingRelative(dp(16), dp(12), dp(16), dp(16))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        empty = column().apply {
            gravity = Gravity.CENTER
            setPaddingRelative(dp(24), dp(12), dp(24), dp(12))
            addView(TextView(this@ConversationActivity).apply {
                id = android.R.id.title
                setTextAppearance(R.style.TextAppearance_ezcall_TitleMedium)
                setTextColor(tone(M.attr.colorOnSurface))
                gravity = Gravity.CENTER
                ViewCompat.setAccessibilityHeading(this, true)
            })
            addView(TextView(this@ConversationActivity).apply {
                id = android.R.id.summary
                setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
                setTextColor(tone(M.attr.colorOnSurfaceVariant))
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        recipientChoices = column().apply {
            setPaddingRelative(dp(20), dp(20), dp(20), dp(12))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column().apply {
                gravity = Gravity.BOTTOM
                addView(recipientChoices, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(empty, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(bubbles, LinearLayout.LayoutParams(-1, -2))
            })
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        availability = TextView(this).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
            setTextColor(tone(M.attr.colorOnSurfaceVariant))
        }
        reconnect = MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.r_reconnect_now)
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { reconnectSender() }
        }
        availabilityCard = MaterialCardView(this).apply {
            setCardBackgroundColor(tone(M.attr.colorSurfaceContainerHigh))
            cardElevation = 0f
            radius = dp(16).toFloat()
            strokeWidth = 0
            addView(LinearLayout(this@ConversationActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(16), dp(4), dp(8), dp(4))
                minimumHeight = dp(56)
                addView(ImageView(this@ConversationActivity).apply {
                    setImageResource(R.drawable.ic_bluetooth)
                    imageTintList = ColorStateList.valueOf(tone(M.attr.colorOnSurfaceVariant))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
                addView(availability, LinearLayout.LayoutParams(0, -2, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
                addView(reconnect, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            })
        }
        root.addView(availabilityCard, margins(-1, -2).apply { bottomMargin = dp(4) })
        lineChosen = savedInstanceState?.getBoolean("lineChosen") == true
        lineAddress = savedInstanceState?.getString("lineAddress")
        simPicker = SimPicker(this, calls = false) { lineChosen = true; updateSend() }.apply {
            selected = savedInstanceState?.getInt("sim", -1)?.takeIf { it >= 0 }
            setIconResource(R.drawable.tools_sim)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        root.addView(simPicker, margins(-1, -2))
        val stacked = resources.configuration.fontScale >= 1.3f || resources.configuration.screenWidthDp < 360
        val bar = LinearLayout(this).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setPaddingRelative(dp(16), dp(8), dp(16), dp(12))
        }
        messageField = TextInputLayout(this).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
        }
        composer = TextInputEditText(messageField.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
            minHeight = dp(48)
            background = bubble(M.attr.colorSurfaceContainer)
            hint = getString(R.string.r_text_message)
            setHintTextColor(tone(M.attr.colorOnSurfaceVariant))
            setPaddingRelative(dp(16), dp(14), dp(16), dp(14))
            setText(savedInstanceState?.getString("draft") ?: intent.getStringExtra("draft").orEmpty())
            setSelection(length())
        }
        messageField.addView(composer)
        bar.addView(messageField, if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f))
        send = MaterialButton(this).apply {
            contentDescription = getString(R.string.r_send)
            tooltipText = contentDescription
            setIconResource(R.drawable.receiver_send)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            setPadding(0, 0, 0, 0)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(24)
            iconTint = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(tone(M.attr.colorOnSurfaceVariant), tone(M.attr.colorOnPrimary)))
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener { submit() }
        }
        bar.addView(send, LinearLayout.LayoutParams(dp(52), dp(52)).apply {
            if (stacked) topMargin = dp(4) else marginStart = dp(8)
        })
        root.addView(bar)
        setContentView(root)
        composer.doAfterTextChanged { messageField.error = null; updateSend() }
        recipient.doAfterTextChanged {
            recipientField.error = null
            if (address == null) renderRecipientChoices()
            updateSend()
        }
        val savedScroll = savedInstanceState?.getInt("historyScroll")?.takeIf { requestedMessage == null }
        render()
        if (savedScroll != null) scroll.post { scroll.scrollTo(0, savedScroll) }
    }

    private fun loadVaultInBackground() {
        val context = applicationContext
        ReceiverDiskIo.load(context) { data ->
            // The service publishes its own copy once it runs; never replace newer live state.
            if (data != null && ReceiverService.current == null) {
                state.data = data
                state.changed()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (::send.isInitialized) {
            state.listeners.add(::render)
            render()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || copiedFromAlert || !intent.getBooleanExtra("copySmsCode", false)) return
        val id = intent.getStringExtra("messageID")
        // The saved data may still be loading in the background; try again on the next focus change.
        val sms = state.data.messages.firstOrNull { it.id == id } ?: return
        copiedFromAlert = true
        if (conversationKey(sms.address, state.data.country) in state.data.smsLocal.blocked) return
        smsCopyCode(sms.body)?.let { copySms(it, sensitive = true) }
    }

    override fun onStop() {
        state.listeners.remove(::render)
        seenThreadMessages = emptySet()
        super.onStop()
    }

    override fun onPostResume() {
        super.onPostResume()
        presentRingingCall()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::composer.isInitialized) return
        outState.putString("address", address)
        outState.putString("contactName", contactName)
        outState.putString("recipient", recipient.text.toString())
        outState.putString("draft", composer.text?.toString().orEmpty())
        outState.putString("messageID", requestedMessage)
        outState.putBoolean("searchOpen", searchPanel.isVisible)
        outState.putString("searchQuery", searchQuery)
        outState.putInt("searchIndex", searchIndex)
        outState.putInt("historyScroll", scroll.scrollY)
        outState.putInt("historyPage", historyPage)
        outState.putBoolean("lineChosen", lineChosen)
        outState.putString("lineAddress", lineAddress)
        simPicker.selected?.let { outState.putInt("sim", it) }
    }

    private fun searchStep(title: Int, step: Int) = MaterialButton(this, null, M.attr.materialIconButtonStyle).apply {
        // Widget.Material3.Button.IconButton supplies the enabled and disabled icon colors.
        setIconResource(R.drawable.receiver_search_up)
        if (step > 0) rotation = 180f
        contentDescription = getString(title)
        tooltipText = contentDescription
        setOnClickListener { searchIndex += step; render() }
    }

    private fun reconnectSender() {
        val service = ReceiverService.current
        when {
            !ReceiverBluetooth.canScan(this) -> startActivity(android.content.Intent(this, ReceiverActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            service == null -> runCatching { ReceiverService.start(this) }.onFailure {
                android.widget.Toast.makeText(this, R.string.r_start_failed, android.widget.Toast.LENGTH_LONG).show()
            }
            else -> service.reconnectNow()
        }
    }

    private fun openSearch() {
        searchPanel.isVisible = true
        searchBack.isEnabled = true
        searchField.editText?.let { input ->
            input.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        render()
    }

    private fun closeSearch() {
        searchPanel.isVisible = false
        searchBack.isEnabled = false
        searchField.editText?.let { input ->
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
            input.text?.clear()
        }
        render()
    }

    private fun selectRecipient(number: String, name: String? = null) {
        address = number
        contactName = name?.takeIf(String::isNotBlank)
        recipient.setText(number)
        recipientField.error = null
        render()
        composer.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(composer, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun renderRecipientChoices() {
        val query = recipient.text?.toString().orEmpty().trim()
        val contacts = state.data.directory
        if (lastContacts === contacts && lastRecipientQuery == query) return
        lastContacts = contacts
        lastRecipientQuery = query
        val candidates = contacts.asSequence().flatMap { contact ->
            val matchesName = contact.name.contains(query, ignoreCase = true)
            contact.numbers.asSequence().filter { smsRecipient(it) != null && (matchesName || it.matchesReceiverNumber(query)) }
                .map { contact.name to it }
        }.take(12).toList()
        val number = smsRecipient(query)
        val manual = number?.takeUnless { value -> candidates.any { smsRecipient(it.second) == value } }
        recipientChoices.removeAllViews()
        if (manual != null) recipientChoices.addView(recipientRow(getString(R.string.r_use_recipient_number), manual, manual = true) {
            selectRecipient(manual)
        })
        if (candidates.isNotEmpty()) {
            recipientChoices.addView(TextView(this).apply {
                text = getString(R.string.ez_contacts)
                setTextAppearance(R.style.TextAppearance_ezcall_TitleSmall)
                setTextColor(tone(M.attr.colorOnSurfaceVariant))
                setPaddingRelative(dp(8), dp(if (manual == null) 0 else 12), dp(8), dp(6))
                isAccessibilityHeading = true
            })
            recipientChoices.addView(column().apply {
                background = bubble(M.attr.colorSurfaceContainerLow)
                clipToOutline = true
                candidates.forEach { (name, value) ->
                    addView(recipientRow(name, value) { selectRecipient(value, name) })
                }
            })
        } else if (manual == null) {
            recipientChoices.addView(column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPaddingRelative(dp(12), dp(32), dp(12), dp(16))
                addView(ImageView(this@ConversationActivity).apply {
                    setImageResource(R.drawable.receiver_compose)
                    imageTintList = ColorStateList.valueOf(tone(M.attr.colorOnPrimaryContainer))
                    background = bubble(M.attr.colorPrimaryContainer)
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(56), dp(56)))
                addView(TextView(this@ConversationActivity).apply {
                    setText(if (query.isBlank()) R.string.r_compose_empty else R.string.r_contact_no_matches)
                    setTextAppearance(R.style.TextAppearance_ezcall_TitleLarge)
                    setTextColor(tone(M.attr.colorOnSurface))
                    gravity = Gravity.CENTER
                    setPaddingRelative(0, dp(12), 0, 0)
                    isAccessibilityHeading = true
                })
                addView(TextView(this@ConversationActivity).apply {
                    setText(R.string.r_compose_empty_detail)
                    setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
                    setTextColor(tone(M.attr.colorOnSurfaceVariant))
                    gravity = Gravity.CENTER
                    setPaddingRelative(0, dp(6), 0, 0)
                })
            })
        }
        scroll.scrollTo(0, 0)
    }

    private fun recipientRow(name: String, number: String, manual: Boolean = false, action: () -> Unit) =
        LinearLayout(this).apply {
            minimumHeight = dp(62)
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            val mask = bubble(M.attr.colorSurface).apply { setColor(Color.WHITE) }
            background = RippleDrawable(ColorStateList.valueOf(
                androidx.core.graphics.ColorUtils.setAlphaComponent(tone(M.attr.colorOnSurface), 30)
            ), if (manual) bubble(M.attr.colorSurfaceContainerLow) else null, mask)
            setOnClickListener { action() }
            isFocusable = true
            isScreenReaderFocusable = true
            addView(ImageView(this@ConversationActivity).apply {
                setImageResource(if (manual) R.drawable.ic_sms else R.drawable.ic_contacts)
                imageTintList = ColorStateList.valueOf(tone(M.attr.colorOnPrimaryContainer))
                background = bubble(M.attr.colorPrimaryContainer)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
            addView(column().apply {
                if (name.isNotBlank()) addView(TextView(this@ConversationActivity).apply {
                    text = name
                    setTextAppearance(R.style.TextAppearance_ezcall_TitleSmall)
                    setTextColor(tone(M.attr.colorOnSurface))
                    ellipsize = TextUtils.TruncateAt.END
                    maxLines = 1
                })
                addView(TextView(this@ConversationActivity).apply {
                    text = receiverNumberDisplay(number)
                    setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
                    setTextColor(tone(M.attr.colorOnSurfaceVariant))
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    private fun chooseSmsAction(title: Int, actions: List<Pair<Int, () -> Unit>>) {
        if (actions.isEmpty()) return
        ModalSheetBuilder(this).setTitle(title)
            .setItems(actions.map { getString(it.first) }.toTypedArray()) { _, index -> actions[index].second() }
            .show()
    }

    private fun showThreadActions() {
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        address?.let { destination ->
            receiverDialNumber(destination)?.let { number ->
                actions += R.string.r_call to { startActivity(ReceiverActivity.dialIntent(this, number, contactName)) }
            }
            val key = conversationKey(destination, state.data.country)
            val local = state.data.smsLocal
            val ids = state.data.messages.filter { conversationKey(it.address, state.data.country) == key }
                .mapTo(mutableSetOf()) { it.id }
            val senderKey = local.senderKey(destination)
            if (senderKey.isNotEmpty() && !local.isGuardWhitelisted(destination)) {
                actions += R.string.sms_guard_allow_sender to {
                    changeSmsLocal { it.allowGuardSender(destination) }
                }
            }
            if (senderKey.isNotEmpty() && !local.isGuardBlacklisted(destination)) {
                actions += R.string.sms_guard_block_sender to {
                    changeSmsLocal { it.blockGuardSender(destination) }
                }
            }
            actions += R.string.sms_mark_read to { markSmsLocal(ids, true) }
            actions += R.string.sms_mark_unread to { markSmsLocal(ids, false) }
            actions += (if (key in local.muted) R.string.sms_unmute else R.string.sms_mute) to {
                changeSmsLocal { it.copy(muted = if (key in it.muted) it.muted - key else it.muted + key) }
            }
            actions += (if (key in local.blocked) R.string.sms_unblock else R.string.sms_block) to {
                if (key in local.blocked) changeSmsLocal { it.copy(blocked = it.blocked - key) }
                else ModalSheetBuilder(this).setMessage(R.string.sms_block_local)
                    .setNegativeButton(android.R.string.cancel, null).setDestructiveButton(R.string.sms_block) { _, _ ->
                        changeSmsLocal { it.copy(blocked = it.blocked + key) }
                    }.show()
            }
            actions += R.string.sms_folder to { chooseSmsFolder(key) }
        }
        if (state.canScheduleSms && !state.scheduleBusy) actions += R.string.sms_schedule to { chooseScheduleTime() }
        chooseSmsAction(R.string.sms_options, actions)
    }

    private fun showMessageActions(sms: ReceivedSms) {
        val local = state.data.smsLocal
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        actions += android.R.string.copy to { copySms(sms.body, sensitive = smsCopyCode(sms.body) != null) }
        actions += R.string.sms_forward to {
            startActivity(android.content.Intent(this, ConversationActivity::class.java).putExtra("draft", sms.body))
        }
        if (sms.direction == "in") actions += (if (local.unread(sms)) R.string.sms_mark_read else R.string.sms_mark_unread) to {
            markSmsLocal(setOf(sms.id), local.unread(sms))
        }
        if (sms.direction == "in" && local.isGuardSpam(sms)) {
            actions += R.string.sms_guard_move_inbox to {
                changeSmsLocal { it.copy(guardAllowed = it.guardAllowed + sms.id) }
            }
        }
        if (state.data.messages.any { it.id == sms.id }) {
            if (state.canSendSms && !state.pendingSms && smsRecipient(sms.address) != null) {
                actions += R.string.sms_react to { chooseReaction(sms) }
            }
            actions += R.string.sms_select to {
                if (searchPanel.isVisible) closeSearch()
                selectingMessages = true
                toggleMessage(sms.id)
            }
            actions += (if (sms.id in local.starred) R.string.sms_unstar else R.string.sms_star) to {
                changeSmsLocal { it.copy(starred = if (sms.id in it.starred) it.starred - sms.id else it.starred + sms.id) }
            }
            actions += R.string.sms_delete to { confirmSmsDeletion(setOf(sms.id)) }
        }
        chooseSmsAction(R.string.sms_options, actions.map { (label, action) ->
            label to { if (sms.id !in state.data.smsLocal.deleted) action() }
        })
    }

    private fun chooseReaction(sms: ReceivedSms) {
        val reactions = SmsReaction.entries
        val labels = reactions.map { "${it.emoji}  ${getString(it.label)}" }.toTypedArray()
        ModalSheetBuilder(this).setTitle(R.string.sms_react).setMessage(R.string.sms_reaction_sends_sms)
            .setItems(labels) { _, index ->
                if (ReceiverService.current?.sendSms(sms.address, reactions[index].message(sms.body), simPicker.request) != true) {
                    android.widget.Toast.makeText(this, R.string.sms_reaction_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    private fun toggleMessage(id: String) {
        if (!selectedMessages.add(id)) selectedMessages.remove(id)
        lastRows = null
        render()
    }

    private fun exitMessageSelection() {
        selectingMessages = false
        selectedMessages.clear()
        lastRows = null
        render()
    }

    private fun showSelectedMessageActions() {
        val ids = selectedMessages.toSet()
        val messages = state.data.messages.filter { it.id in ids }.sortedBy { it.date }
        val text = messages.joinToString("\n\n") { it.body }
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        if (messages.isNotEmpty()) {
            actions += android.R.string.copy to { copySms(text, messages.any { smsCopyCode(it.body) != null }); exitMessageSelection() }
            actions += R.string.sms_forward to {
                startActivity(android.content.Intent(this, ConversationActivity::class.java).putExtra("draft", text))
                exitMessageSelection()
            }
            actions += R.string.sms_mark_read to { markSmsLocal(ids, true); exitMessageSelection() }
            actions += R.string.sms_mark_unread to { markSmsLocal(ids, false); exitMessageSelection() }
            actions += R.string.sms_delete to { confirmSmsDeletion(ids, ::exitMessageSelection) }
        }
        actions += R.string.sms_done to ::exitMessageSelection
        chooseSmsAction(R.string.sms_manage_selected, actions.map { (label, action) ->
            label to { if (label == R.string.sms_done || ids.none { it in state.data.smsLocal.deleted }) action() }
        })
    }

    private fun chooseSmsFolder(key: String) {
        val local = state.data.smsLocal
        val folders = local.folders.values.distinct().sorted()
        val labels = listOf(getString(R.string.sms_inbox)) + folders + getString(R.string.sms_new_folder)
        ModalSheetBuilder(this).setTitle(R.string.sms_folder).setItems(labels.toTypedArray()) { _, index ->
            when (index) {
                0 -> changeSmsLocal { it.copy(folders = it.folders - key) }
                labels.lastIndex -> {
                    val field = TextInputEditText(this).apply { hint = getString(R.string.sms_folder); maxLines = 1 }
                    ModalSheetBuilder(this).setTitle(R.string.sms_new_folder).setView(field)
                        .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                            val name = field.text?.toString()?.trim()?.take(40).orEmpty()
                            if (name.isNotBlank()) {
                                changeSmsLocal { it.copy(folders = it.folders + (key to name)) }
                            }
                        }.show()
                }
                else -> changeSmsLocal { it.copy(folders = it.folders + (key to folders[index - 1])) }
            }
        }.show()
    }

    private fun chooseScheduleTime() {
        val number = smsRecipient(address ?: recipient.text.toString())
        val body = composer.text?.toString().orEmpty()
        if (number == null) { recipientField.error = getString(R.string.r_enter_number); return }
        if (!Wire.validSmsBody(body)) { messageField.error = getString(R.string.r_validation_max); return }
        if (conversationKey(number, state.data.country) in state.data.smsLocal.blocked || !simPicker.canUse) return
        val calendar = java.util.Calendar.getInstance().apply { add(java.util.Calendar.MINUTE, 10) }
        val date = android.widget.DatePicker(this).apply {
            minDate = System.currentTimeMillis()
            maxDate = minDate + 30L * 24 * 60 * 60 * 1000
            updateDate(calendar.get(java.util.Calendar.YEAR), calendar.get(java.util.Calendar.MONTH),
                calendar.get(java.util.Calendar.DAY_OF_MONTH))
        }
        val selectedLine = simPicker.request
        fun pickTime() {
            date.clearFocus()
            val time = android.widget.TimePicker(this).apply {
                setIs24HourView(DateFormat.is24HourFormat(phoneClockContext()))
                hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
                minute = calendar.get(java.util.Calendar.MINUTE)
            }
            ModalSheetBuilder(this).setTitle(R.string.sms_schedule).setView(time)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok) { _, _ ->
                    time.clearFocus()
                    calendar.clear()
                    calendar.set(date.year, date.month, date.dayOfMonth, time.hour, time.minute)
                    if (calendar.timeInMillis <= System.currentTimeMillis() + 5_000) {
                        messageField.error = getString(R.string.sms_future_time)
                    } else if (ReceiverService.current?.scheduleSms(number, body, calendar.timeInMillis, selectedLine) == true) {
                        submittedScheduleBody = body
                        messageField.error = null
                    } else messageField.error = getString(R.string.r_sms_unavailable)
                }.show()
        }
        ModalSheetBuilder(this).setTitle(R.string.sms_schedule).setMessage(R.string.sms_schedule_delay).setView(date)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.ez_continue) { _, _ -> pickTime() }
            .show()
    }

    private fun submit() {
        val number = smsRecipient(address ?: recipient.text.toString())
        val body = composer.text?.toString().orEmpty()
        when {
            number == null -> recipientField.error = getString(R.string.r_enter_number)
            !Wire.validSmsBody(body) -> messageField.error = getString(R.string.r_validation_max)
            simPicker.canUse && ReceiverService.current?.sendSms(number, body, simPicker.request) == true -> {
                address = number
                historyPage = 0
                composer.text?.clear()
                render()
                scroll.post { scroll.scrollTo(0, bubbles.height) }
            }
            else -> messageField.error = getString(R.string.r_sms_unavailable)
        }
    }

    private fun updateSend() {
        val number = smsRecipient(address ?: recipient.text.toString())
        if (lineAddress != number) lineChosen = false
        if (lineAddress != number || lineHistory !== state.data.messages) {
            lineAddress = number
            lineHistory = state.data.messages
            replySim = number?.let(state.data::replyLine)
        }
        if (!lineChosen) {
            val preferred = getSharedPreferences("receiver_call_settings", MODE_PRIVATE).getInt("sms_line", -1)
            // Surface a missing SIM instead of silently sending a reply from another line.
            simPicker.selected = replySim ?: preferred.takeIf { it >= 0 }
        }
        simPicker.render(state.connected && state.canSendSms && !state.pendingSms)
        send.isEnabled = state.connected && state.canSendSms && !state.awaitingCallSimStatus && !state.pendingSms && !composer.text.isNullOrBlank() &&
            simPicker.canUse && number != null && conversationKey(number, state.data.country) !in state.data.smsLocal.blocked
    }

    private fun render() {
        if (!state.paired) { finish(); return }
        val deleted = state.data.smsLocal.deleted
        if (requestedMessage in deleted) requestedMessage = null
        if (selectedMessages.removeAll(deleted) && selectedMessages.isEmpty()) selectingMessages = false
        submittedScheduleBody?.takeIf { !state.scheduleBusy }?.let { body ->
            val result = state.scheduleCreated
            if (result == true && composer.text?.toString() == body) composer.text?.clear()
            if (result == true) {
                android.widget.Toast.makeText(this, R.string.sms_schedule_saved, android.widget.Toast.LENGTH_SHORT).show()
            } else messageField.error = getString(if (result == false) R.string.sms_schedule_failed else R.string.sms_schedule_uncertain)
            submittedScheduleBody = null
        }
        presentRingingCall()
        val target = address
        searchAction.isVisible = target != null && !searchPanel.isVisible && !selectingMessages
        threadMenu.isVisible = target != null || state.canScheduleSms
        recipientField.visibility = if (target == null) View.VISIBLE else View.GONE
        recipientChoices.isVisible = target == null
        if (target == null) renderRecipientChoices()
        val sendLabel = if (target == null && resources.configuration.screenWidthDp >= 360 &&
            resources.configuration.fontScale < 1.3f) getString(R.string.r_send) else ""
        if (send.text.toString() != sendLabel) {
            send.text = sendLabel
            val labelled = sendLabel.isNotEmpty()
            send.setPaddingRelative(dp(if (labelled) 16 else 0), 0, dp(if (labelled) 16 else 0), 0)
            send.iconPadding = dp(if (labelled) 8 else 0)
            send.layoutParams = send.layoutParams.apply { width = if (labelled) -2 else dp(52) }
        }
        val name = target?.let { contactName ?: state.data.name(it, getString(R.string.r_unknown)) }
        toolbar.title = when {
            name == null -> getString(R.string.r_new_sms)
            name == target -> receiverNumberDisplay(name)
            else -> name
        }
        toolbar.subtitle = if (selectingMessages) getString(R.string.sms_selected_count, selectedMessages.size)
            else target?.let {
                if (it == name || it.isBlank()) getString(R.string.r_sms_via_sender)
                else "${receiverNumberDisplay(it)} · ${getString(R.string.r_sms_via_sender)}"
            }
        val reason = when {
            target != null && conversationKey(target, state.data.country) in state.data.smsLocal.blocked -> R.string.sms_blocked
            !state.connected -> R.string.r_sender_disconnected
            !state.canSendSms -> R.string.r_sms_needs_permission
            target != null && smsRecipient(target) == null -> R.string.r_read_only_sender
            state.pendingSms -> R.string.r_sending
            else -> state.smsReadIssue
        }
        availabilityCard.visibility = if (reason == 0) View.GONE else View.VISIBLE
        if (reason != 0 && availability.text != getString(reason)) availability.setText(reason)
        reconnect.isVisible = reason == R.string.r_sender_disconnected
        updateSend()
        val country = state.data.country
        val local = state.data.smsLocal
        val key = target?.let { threads.key(it, country) }
        if (openedThread != key) {
            openedThread = key
            seenThreadMessages = emptySet()
        }
        val conversation = threads.thread(state.data.messages, state.attempts, country, key, requestedMessage)
        if (key != null && key !in local.blocked) {
            val ids = conversation.incomingIDs
            if (ids !== seenThreadMessages) {
                val arrived = ids - seenThreadMessages
                seenThreadMessages = ids
                if (arrived.isNotEmpty()) composer.post {
                    if (::render in state.listeners && openedThread == key && key !in state.data.smsLocal.blocked) {
                        markSmsLocal(arrived, read = true, manual = false)
                    }
                }
            }
        }
        val storedIDs = conversation.storedIDs
        val reactionBadges = conversation.reactions
        val messages = conversation.messages
        searchBack.isEnabled = searchPanel.isVisible || selectingMessages
        if (selectingMessages) {
            threadMenu.isVisible = true
            threadMenu.title = getString(R.string.sms_manage_selected)
        } else threadMenu.title = getString(R.string.sms_options)
        val hits = if (searchPanel.isVisible && searchQuery.isNotBlank())
            messages.filter { it.body.contains(searchQuery, ignoreCase = true) } else emptyList()
        searchIndex = searchIndex.coerceIn(0, hits.lastIndex.coerceAtLeast(0))
        val hit = hits.getOrNull(searchIndex)?.id
        val changedHighlight = hit != highlightedMessage
        highlightedMessage = hit
        if (changedHighlight && hit != null) requestedMessage = hit
        searchPosition.text = when {
            searchQuery.isBlank() -> ""
            hits.isEmpty() -> getString(R.string.sms_search_empty)
            else -> getString(R.string.sms_search_position, searchIndex + 1, hits.size)
        }
        searchPrevious.isEnabled = searchIndex > 0
        searchNext.isEnabled = searchIndex < hits.lastIndex
        val lastPage = (messages.size - 1).coerceAtLeast(0) / 100
        val linkedRow = requestedMessage?.let { id -> messages.indexOfFirst { it.id == id } } ?: -1
        historyPage = if (linkedRow >= 0) linkedRow / 100 else historyPage.coerceIn(0, lastPage)
        val range = historyPage to lastPage
        val start = historyPage * 100
        val rows = messages.subList(start, minOf(start + 100, messages.size)).asReversed()
            .map { sms -> sms to state.attempts.find { it.sms.id == sms.id || it.syncedID == sms.id }?.detail }
        empty.findViewById<TextView>(android.R.id.title).setText(R.string.r_conversation_empty)
        empty.findViewById<TextView>(android.R.id.summary).setText(R.string.r_conversation_empty_detail)
        empty.isVisible = target != null && rows.isEmpty()
        val clockContext = phoneClockContext()
        val use24HourClock = DateFormat.is24HourFormat(clockContext)
        val guardState = Triple(local.guardAllowed, local.guardWhitelist, local.guardBlacklist)
        if (linkedRow < 0 && !changedHighlight && lastRows == rows && lastClock24Hour == use24HourClock &&
            lastRange == range && lastStars == local.starred && renderedReactions == reactionBadges &&
            lastGuardState == guardState) return
        renderedReactions = reactionBadges
        lastStars = local.starred
        lastGuardState = guardState
        lastClock24Hour = use24HourClock
        lastRange = range
        val atBottom = lastRows == null || !scroll.canScrollVertically(1)
        lastRows = rows
        bubbles.removeAllViews()
        if (historyPage < lastPage) addHistoryButton(R.string.ez_sms_older, 1)
        var requestedRow: View? = null
        var previous = 0L
        for ((sms, detail) in rows) {
            if (sms.date > 0 && (previous <= 0 || sms.date - previous >= 30 * DateUtils.MINUTE_IN_MILLIS)) {
                bubbles.addView(TextView(this).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_LabelMedium)
                    setTextColor(tone(M.attr.colorOnSurfaceVariant))
                    gravity = Gravity.CENTER
                    text = DateUtils.formatDateTime(clockContext, sms.date,
                        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
                    setPadding(0, dp(8), 0, dp(8))
                }, LinearLayout.LayoutParams(-1, -2))
            }
            previous = sms.date
            val outgoing = sms.direction == "out"
            val side = if (outgoing) Gravity.END else Gravity.START
            val box = column().apply {
                gravity = side
                setPaddingRelative(if (outgoing) dp(36) else 0, dp(6), if (outgoing) 0 else dp(36), dp(6))
            }
            val textBubble = TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_ezcall_BodyLarge)
                val highlighted = sms.id == highlightedMessage || sms.id in selectedMessages
                setTextColor(tone(when {
                    highlighted -> M.attr.colorOnPrimary
                    outgoing -> M.attr.colorOnPrimaryContainer
                    else -> M.attr.colorOnSurface
                }))
                background = bubble(when {
                    highlighted -> androidx.appcompat.R.attr.colorPrimary
                    outgoing -> M.attr.colorPrimaryContainer
                    else -> M.attr.colorSurfaceContainerHigh
                })
                setPadding(dp(14), dp(9), dp(14), dp(9))
                minHeight = dp(48)
                text = sms.body
                val time = if (sms.date > 0) DateUtils.formatDateTime(clockContext, sms.date,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) else ""
                contentDescription = getString(if (outgoing) R.string.sms_bubble_sent else R.string.sms_bubble_received, time, sms.body)
                val selectable = selectingMessages && sms.id in storedIDs
                if (selectable) {
                    isSelected = sms.id in selectedMessages
                    ViewCompat.setStateDescription(this, getString(
                        if (isSelected) R.string.sms_bubble_selected else R.string.sms_bubble_not_selected))
                    setOnClickListener { toggleMessage(sms.id) }
                    setOnLongClickListener { toggleMessage(sms.id); true }
                } else if (!selectingMessages) {
                    // Long-press opens the message's contextual actions, which also start multi-select.
                    setOnLongClickListener {
                        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        showMessageActions(sms)
                        true
                    }
                    ViewCompat.replaceAccessibilityAction(this,
                        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                        getString(R.string.sms_options), null)
                    ViewCompat.addAccessibilityAction(this, getString(R.string.sms_options)) { _, _ ->
                        showMessageActions(sms)
                        true
                    }
                }
            }
            box.addView(textBubble, LinearLayout.LayoutParams(-2, -2))
            if (sms.date > 0) box.addView(TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_ezcall_LabelMedium)
                setTextColor(tone(M.attr.colorOnSurfaceVariant))
                val clock = DateUtils.formatDateTime(clockContext, sms.date, DateUtils.FORMAT_SHOW_TIME)
                text = if (outgoing && sms.delivered != null) {
                    clock + " · " + getString(if (sms.delivered) R.string.sms_delivered else R.string.sms_undelivered)
                } else clock
                importantForAccessibility = if (sms.delivered == null) View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    else View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }, LinearLayout.LayoutParams(-2, -2))
            sms.guardBadgeText(local) { getString(it) }?.let { label ->
                val spammed = sms.direction == "in" && local.isGuardSpam(sms)
                box.addView(TextView(this).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_LabelMedium)
                    setTextColor(tone(if (spammed) androidx.appcompat.R.attr.colorError
                        else M.attr.colorOnSurfaceVariant))
                    background = bubble(M.attr.colorSurfaceContainerHigh)
                    text = label
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }, LinearLayout.LayoutParams(-2, -2))
            }
            reactionBadges[sms.id]?.let { badges ->
                box.addView(TextView(this).apply {
                    setTextAppearance(R.style.TextAppearance_ezcall_LabelMedium)
                    setTextColor(tone(M.attr.colorOnSurface))
                    background = bubble(M.attr.colorSurfaceContainerHigh)
                    text = badges.joinToString(" ") { it.emoji }
                    contentDescription = badges.joinToString(", ") { getString(it.label) }
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                }, LinearLayout.LayoutParams(-2, -2))
            }
            smsCopyCode(sms.body)?.takeIf { sms.direction == "in" && !selectingMessages }?.let { code ->
                box.addView(MaterialButton(this, null, M.attr.materialButtonOutlinedStyle).apply {
                    setText(R.string.sms_copy_code)
                    isAllCaps = false
                    minHeight = dp(48)
                    setOnClickListener { copySms(code, sensitive = true) }
                }, LinearLayout.LayoutParams(-2, -2))
            }
            if (sms.id in local.starred) box.addView(TextView(this).apply {
                setText(R.string.sms_starred)
                setTextAppearance(R.style.TextAppearance_ezcall_LabelSmall)
            }, LinearLayout.LayoutParams(-2, -2))
            if (detail != null) box.addView(TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_ezcall_LabelSmall)
                val normal = detail == "SMS sent." || detail == "Sending SMS…" || detail == SMS_CHECKING
                setTextColor(tone(if (normal) M.attr.colorOnSurfaceVariant else androidx.appcompat.R.attr.colorError))
                text = receiverNotice(detail)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = side; topMargin = dp(2) })
            bubbles.addView(box)
            if (sms.id == requestedMessage) requestedRow = box
        }
        if (historyPage > 0) addHistoryButton(R.string.ez_sms_newer, -1)
        if (requestedRow != null) {
            requestedMessage = null
            scroll.post { scroll.scrollTo(0, bubbles.top + requestedRow.top) }
        } else if (atBottom && target != null) scroll.post { scroll.scrollTo(0, bubbles.height) }
    }

    private fun addHistoryButton(title: Int, step: Int) {
        bubbles.addView(MaterialButton(this, null, M.attr.materialButtonOutlinedStyle).apply {
            setText(title)
            isAllCaps = false
            setOnClickListener {
                historyPage += step
                render()
                scroll.post { scroll.scrollTo(0, if (step == 1) bubbles.height else 0) }
            }
        })
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun tone(attr: Int) = MaterialColors.getColor(this, attr, 0)
    private fun bubble(attr: Int) = GradientDrawable().apply { setColor(tone(attr)); cornerRadius = dp(22).toFloat() }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun margins(width: Int, height: Int) = LinearLayout.LayoutParams(width, height).apply {
        marginStart = dp(16); marginEnd = dp(16)
    }
}
