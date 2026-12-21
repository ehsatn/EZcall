@file:Suppress("DEPRECATION")

package app.ezcall.receiver

import android.app.Activity
import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.InlinePresentation
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.view.View
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.v1.InlineSuggestionUi
import app.ezcall.android.PairKey
import java.util.UUID

internal data class RelayOtp(val code: String, val domain: String?)

internal fun relayOtp(message: ReceivedSms, now: Long): RelayOtp? {
    if (message.direction != "in" || message.date !in (now - 179_999)..(now + 30_000)) return null
    val origin = message.body.smsCodeOriginLine() ?: return smsCode(message.body)?.let { RelayOtp(it, null) }
    // A code for an embedded sign-in has two origins and requires Copy Code.
    return parseDomainSmsCode(origin)?.takeUnless { it.embedded }?.let { RelayOtp(it.code, it.domain) }
}

private data class OtpField(val id: AutofillId, val position: Int, val focused: Boolean, val webHost: String?)
private data class OtpTarget(val packageName: String, val ids: List<AutofillId>, val webHost: String?)

private fun AssistStructure.otpTarget(focusedId: AutofillId? = null): OtpTarget? {
    val app = activityComponent?.packageName ?: return null
    for (index in 0 until windowNodeCount) {
        val fields = mutableListOf<OtpField>()
        val pending = ArrayDeque<Pair<AssistStructure.ViewNode, String?>>()
        pending.add(getWindowNodeAt(index).rootViewNode to null)
        while (pending.isNotEmpty()) {
            val (node, parentHost) = pending.removeLast()
            val host = node.webDomain?.lowercase() ?: parentHost
            val id = node.autofillId
            if (id != null && node.autofillType == View.AUTOFILL_TYPE_TEXT && node.isEnabled) {
                val focused = focusedId?.let { it == id } ?: node.isFocused
                val attributes = node.htmlInfo?.attributes?.associate { it.first.lowercase() to it.second }.orEmpty()
                val position = otpFieldPosition(node.autofillHints.orEmpty(), attributes, node.maxTextLength,
                    node.hint, node.idEntry)
                if (position != null) fields.add(OtpField(id, position, focused, host))
            }
            for (child in 0 until node.childCount) pending.add(node.getChildAt(child) to host)
        }
        val focused = fields.singleOrNull { it.focused } ?: continue
        if (focused.position == 0) return OtpTarget(app, listOf(focused.id), focused.webHost)
        val digits = fields.filter { it.position > 0 && it.webHost == focused.webHost }.sortedBy { it.position }
        if (digits.size >= 4 && digits.map { it.position } == (1..digits.size).toList()) {
            return OtpTarget(app, digits.map { it.id }, focused.webHost)
        }
    }
    return null
}

private val otpFieldLabels = setOf("otp", "otpcode", "smsotpcode", "smscode", "onetimecode",
    "verificationcode", "کدتایید", "کدتأیید", "کدورود", "رمزیکبارمصرف")
private val autocompleteSeparator = Regex("""\s+""")

internal fun otpFieldPosition(hints: Array<out String>, attributes: Map<String, String>,
                              maxLength: Int, hint: String?, id: String?): Int? {
    val otpHint = "smsOTPCode"
    val autocomplete = attributes["autocomplete"].orEmpty().split(autocompleteSeparator)
    if (otpHint in hints || autocomplete.any { it.equals("one-time-code", ignoreCase = true) }) return 0
    hints.firstNotNullOfOrNull { value ->
        if (value.startsWith(otpHint)) value.removePrefix(otpHint).toIntOrNull()?.takeIf { it in 1..8 } else null
    }?.let { return it }
    val htmlMaxLength = attributes["maxlength"]?.toIntOrNull() ?: -1
    if (maxLength in 0..3 || htmlMaxLength in 0..3) return null
    val labels = listOf(hint, id, attributes["id"], attributes["name"], attributes["placeholder"], attributes["aria-label"])
    return 0.takeIf { labels.filterNotNull().any { it.filter(Char::isLetterOrDigit).lowercase() in otpFieldLabels } }
}

internal fun otpDomainBinding(otp: RelayOtp, targetWebHost: String?, verified: Boolean): Boolean {
    val domain = otp.domain ?: return false
    return (targetWebHost == null || targetWebHost == domain) && verified
}

private fun Context.canFill(otp: RelayOtp, target: OtpTarget): Boolean {
    if (target.ids.size > 1 && otp.code.length != target.ids.size) return false
    // Unbound SMS codes must never be offered to arbitrary apps: a phishing app can show an OTP field.
    val domain = otp.domain ?: return false
    if (Build.VERSION.SDK_INT < 31) return false
    val state = runCatching {
        getSystemService(DomainVerificationManager::class.java).getDomainVerificationUserState(target.packageName)
    }.getOrNull()
    // A view's claimed web domain alone does not establish who owns it.
    val verified = state?.hostToStateMap?.get(domain) == DomainVerificationUserState.DOMAIN_STATE_VERIFIED
    return otpDomainBinding(otp, target.webHost, verified)
}

/** The live inbox while the service runs; otherwise null and the caller reads the vault in the background. */
private fun Context.liveInbox(): ReceiverData? =
    if (ReceiverService.current != null && PairKey(this).exists()) ReceiverState.data else null

/**
 * Suggestions offered by the latest fill request, kept in memory so the authentication activity can
 * resolve the chosen code without reading the vault on the main thread.
 */
internal object RecentOtpIndex {
    @Volatile private var entries: List<OtpSuggestion> = emptyList()

    fun remember(suggestions: List<OtpSuggestion>) {
        entries = suggestions
    }

    fun find(source: String?, now: Long): RelayOtp? = entries.asSequence()
        .filter { it.source == source }
        .mapNotNull { relayOtp(it.message, now) }
        .firstOrNull()

    fun clear() {
        entries = emptyList()
    }
}

internal data class OtpSuggestion(val message: ReceivedSms, val otp: RelayOtp, val source: String)

internal fun ReceiverData.recentOtpSuggestions(now: Long): Sequence<OtpSuggestion> =
    messages.asSequence().takeWhile { it.date > now - 180_000 }
        .sortedWith(compareByDescending<ReceivedSms> { it.date }.thenByDescending { it.row ?: 0L })
        .mapNotNull { message ->
            // AutoFill suggestions require an explicit SMS domain binding. Domainless codes stay
            // available through the conversation/copy UI but are never exposed through AutoFill.
            val otp = relayOtp(message, now)?.takeIf { it.domain != null } ?: return@mapNotNull null
            val sender = conversationKey(message.address, country)
            if (smsLocal.isDeleted(message) || smsLocal.isGuardSpam(message) || sender in smsLocal.blocked) return@mapNotNull null
            OtpSuggestion(message, otp, "domain:${otp.domain}")
        }.distinctBy { it.source }

private const val OTP_SOURCE = "app.ezcall.receiver.OTP_SOURCE"
private const val OTP_TARGET_APP = "app.ezcall.receiver.OTP_TARGET_APP"
private const val OTP_FOCUSED_ID = "app.ezcall.receiver.OTP_FOCUSED_ID"

class ReceiverAutofillService : AutofillService() {
    private val handler = Handler(Looper.getMainLooper())
    /** Data read from disk for the current request while the service is stopped. */
    private var offlineInbox: ReceiverData? = null

    private fun relayInbox(): ReceiverData? = liveInbox() ?: offlineInbox
    private var waiting: (() -> Unit)? = null
    private val endWait = Runnable { clearWait() }

    override fun onFillRequest(request: FillRequest, signal: CancellationSignal, callback: FillCallback) {
        clearWait()
        val context = request.fillContexts.lastOrNull()
        val focusedId = context?.focusedId
        val target = context?.structure?.otpTarget(focusedId)
        if (target == null || !PairKey(this).exists() || signal.isCanceled) {
            callback.onSuccess(null)
            return
        }
        if (ReceiverService.current != null) {
            offlineInbox = null
            respond(request, signal, callback, target, focusedId)
            return
        }
        // Read the vault off the main thread; the callback still answers this request exactly once.
        ReceiverDiskIo.load(this) { data ->
            if (signal.isCanceled) {
                runCatching { callback.onSuccess(null) }
                return@load
            }
            offlineInbox = data
            runCatching { respond(request, signal, callback, target, focusedId) }
                .onFailure { runCatching { callback.onSuccess(null) } }
        }
    }

    private fun respond(request: FillRequest, signal: CancellationSignal, callback: FillCallback,
                        target: OtpTarget, focusedId: AutofillId?) {
        val sender = if (Build.VERSION.SDK_INT >= 33) request.delayedFillIntentSender else null
        fun suggestions() = relayInbox()?.recentOtpSuggestions(System.currentTimeMillis())
            ?.filter { canFill(it.otp, target) }?.take(3)?.toList().orEmpty()
                .also(RecentOtpIndex::remember)
        val matches = suggestions()
        if (sender == null) {
            callback.onSuccess(response(request, target, focusedId, matches, delayFill = false))
            offlineInbox = null
            return
        }

        val listener: () -> Unit = listener@{
            if (signal.isCanceled) { clearWait(); return@listener }
            val updated = suggestions()
            // Same-source suggestions already resolve the latest code when selected.
            if (matches.map { it.source } == updated.map { it.source }) return@listener
            val delayed = response(request, target, focusedId, updated, delayFill = false) ?: return@listener
            clearWait()
            runCatching {
                sender.sendIntent(this, 0, Intent().putExtra(EXTRA_FILL_RESPONSE, delayed), null, null)
            }
        }
        waiting = listener
        ReceiverState.listeners.add(listener)
        handler.postDelayed(endWait, 90_000)
        signal.setOnCancelListener { handler.post { if (waiting === listener) clearWait() } }
        callback.onSuccess(response(request, target, focusedId, matches, delayFill = true))
        if (waiting == null) offlineInbox = null
    }

    private fun response(request: FillRequest, target: OtpTarget, focusedId: AutofillId?,
                         matches: List<OtpSuggestion>, delayFill: Boolean): FillResponse? {
        if (!delayFill && matches.isEmpty()) return null
        val data = relayInbox() ?: return null
        return FillResponse.Builder().apply {
            if (delayFill) setFlags(FillResponse.FLAG_DELAY_FILL)
            for ((index, suggestion) in matches.withIndex()) {
                val issuer = suggestion.otp.domain ?: data.name(suggestion.message.address, getString(R.string.r_unknown))
                val label = getString(R.string.r_sms_autofill_use, issuer)
                val menu = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                    setTextViewText(android.R.id.text1, label)
                }
                val builder = Dataset.Builder(menu)
                val inline = if (Build.VERSION.SDK_INT >= 30) inlinePresentation(request, index, label) else null
                for (id in target.ids) {
                    if (Build.VERSION.SDK_INT >= 30 && inline != null) builder.setValue(id, null, menu, inline)
                    else builder.setValue(id, null)
                }
                val intent = Intent(this@ReceiverAutofillService, ReceiverOtpFillActivity::class.java).apply {
                    identifier = UUID.randomUUID().toString()
                    putExtra(OTP_SOURCE, suggestion.source)
                    putExtra(OTP_TARGET_APP, target.packageName)
                    putExtra(OTP_FOCUSED_ID, focusedId)
                }
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_ONE_SHOT
                builder.setAuthentication(PendingIntent.getActivity(this@ReceiverAutofillService, 0, intent, flags).intentSender)
                addDataset(builder.build())
            }
        }.build()
    }

    @androidx.annotation.RequiresApi(30)
    private fun inlinePresentation(request: FillRequest, index: Int, label: String): InlinePresentation? {
        val inline = request.inlineSuggestionsRequest ?: return null
        if (index >= inline.maxSuggestionCount) return null
        val spec = inline.inlinePresentationSpecs.getOrNull(index) ?: inline.inlinePresentationSpecs.lastOrNull() ?: return null
        if (UiVersions.INLINE_UI_VERSION_1 !in UiVersions.getVersions(spec.style)) return null
        val attribution = PendingIntent.getActivity(this, 0, Intent(this, ReceiverActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val content: UiVersions.Content = InlineSuggestionUi.newContentBuilder(attribution).setTitle(label).build()
        return InlinePresentation(content.slice, spec, false)
    }

    private fun clearWait() {
        waiting?.let(ReceiverState.listeners::remove)
        waiting = null
        offlineInbox = null
        handler.removeCallbacks(endWait)
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) = callback.onSuccess()

    override fun onDestroy() {
        clearWait()
        RecentOtpIndex.clear()
        super.onDestroy()
    }
}

class ReceiverOtpFillActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A previously issued authentication PendingIntent must not resolve a cached code after
        // the pairing was forgotten or the sender removed this link.
        if (!PairKey(this).exists()) {
            finish()
            return
        }
        val structure = intent.getParcelableExtra<AssistStructure>(AutofillManager.EXTRA_ASSIST_STRUCTURE)
        val target = structure?.otpTarget(intent.getParcelableExtra<AutofillId>(OTP_FOCUSED_ID))
        val source = intent.getStringExtra(OTP_SOURCE)
        val now = System.currentTimeMillis()
        // Resolve from memory first: the live inbox while the service runs, otherwise the suggestions
        // the fill request just offered. Only a process restart reads the vault, and that read stays off
        // the main thread.
        val cached: RelayOtp? = liveInbox()?.recentOtpSuggestions(now)?.firstOrNull { it.source == source }?.otp
            ?: RecentOtpIndex.find(source, now).takeIf { ReceiverService.current == null }
        if (cached != null || target == null || ReceiverService.current != null) {
            deliver(target, cached)
            finish()
            return
        }
        val app = applicationContext
        ReceiverDiskIo.execute {
            val otp = runCatching { ReceiverVault(app).load(removeScratch = false) }.getOrNull()
                ?.recentOtpSuggestions(now)?.firstOrNull { it.source == source }?.otp
            ReceiverDiskIo.onMain {
                if (isFinishing || isDestroyed) return@onMain
                deliver(target, otp)
                finish()
            }
        }
    }

    private fun deliver(target: OtpTarget?, otp: RelayOtp?) {
        if (target == null || otp == null || target.packageName != intent.getStringExtra(OTP_TARGET_APP) ||
            !canFill(otp, target)) return
        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, getString(R.string.r_sms_autofill))
        }
        val result = Dataset.Builder(presentation).apply {
            for ((index, id) in target.ids.withIndex()) {
                val text = if (target.ids.size == 1) otp.code else otp.code[index].toString()
                setValue(id, AutofillValue.forText(text))
            }
        }.build()
        setResult(RESULT_OK, Intent().apply {
            putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, result)
            if (Build.VERSION.SDK_INT >= 31) {
                putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT_EPHEMERAL_DATASET, true)
            }
        })
    }
}
