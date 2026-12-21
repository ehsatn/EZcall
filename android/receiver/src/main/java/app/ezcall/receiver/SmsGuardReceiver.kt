package app.ezcall.receiver

import android.content.Context
import app.ezcall.android.SmsCategory
import app.ezcall.android.SmsDecision
import app.ezcall.android.SmsGuard
import app.ezcall.android.SmsGuardPolicyStore
import app.ezcall.android.SmsGuardResult
import app.ezcall.android.SmsGuardText

/**
 * Thin receiver-side adapter around the pure Kotlin guard. Locally stored sender lists are passed
 * as an immutable snapshot so classification is deterministic and safe on background sync threads.
 */
internal object ReceiverSmsGuard {
    private val guard = SmsGuard()

    fun policy(local: SmsLocal): SmsGuardPolicyStore = local.guardPolicy()

    fun classify(sender: String, body: String, local: SmsLocal): SmsGuardResult =
        guard.classify(sender, body, policy(local))

    fun classifyIncoming(sms: ReceivedSms, local: SmsLocal): ReceivedSms =
        classifyIncoming(sms, local.guardPolicy())

    /** Classifies a sync page with one normalized policy snapshot instead of rebuilding it per message. */
    fun classifyIncomingBatch(messages: Collection<ReceivedSms>, local: SmsLocal): List<ReceivedSms> {
        val snapshot = local.guardPolicy()
        return messages.map { classifyIncoming(it, snapshot) }
    }

    private fun classifyIncoming(sms: ReceivedSms, policy: SmsGuardPolicyStore): ReceivedSms {
        if (sms.direction != "in" || sms.guardDecision != null) return sms
        val result = guard.classify(sms.address, sms.body, policy)
        return sms.copy(
            guardDecision = result.decision.name,
            guardCategory = result.category.name,
            guardScore = result.score,
            guardReasons = result.reasons.joinToString(",") { it.code }.take(256),
        )
    }
}

internal fun SmsLocal.senderKey(address: String): String = SmsGuardText.normalizeSender(address)

internal const val SMS_ALERT_NOTIFICATION_ID = 22

/**
 * Returns the IDs of messages whose SMS notifications should be dismissed after [this] replaced
 * [previous]: conversations that were newly muted or blocked, and senders newly added to the local
 * guard blacklist. Existing suppressed conversations are not returned again.
 */
internal fun SmsLocal.suppressedSmsAlertIds(
    previous: SmsLocal,
    messages: Collection<ReceivedSms>,
    country: String,
): Set<String> {
    val addedMuted = muted - previous.muted
    val addedBlocked = blocked - previous.blocked
    val previousBlacklist = previous.guardBlacklist.mapNotNullTo(mutableSetOf()) {
        SmsGuardText.normalizeSender(it).takeIf(String::isNotEmpty)
    }
    val addedBlacklist = guardBlacklist.mapNotNullTo(mutableSetOf()) {
        SmsGuardText.normalizeSender(it).takeIf(String::isNotEmpty)
    } - previousBlacklist
    if (addedMuted.isEmpty() && addedBlocked.isEmpty() && addedBlacklist.isEmpty()) return emptySet()
    return messages.filterTo(mutableSetOf()) { sms ->
        val thread = conversationKey(sms.address, country)
        if (thread in addedMuted || thread in addedBlocked) {
            true
        } else {
            val key = senderKey(sms.address)
            key.isNotEmpty() && key in addedBlacklist
        }
    }.mapTo(mutableSetOf()) { it.id }
}

internal fun Context.cancelSmsAlerts(ids: Collection<String>) {
    if (ids.isEmpty()) return
    val manager = getSystemService(android.app.NotificationManager::class.java) ?: return
    for (id in ids) manager.cancel("sms:$id", SMS_ALERT_NOTIFICATION_ID)
}

internal fun SmsLocal.isGuardWhitelisted(address: String): Boolean {
    val key = senderKey(address)
    return key.isNotEmpty() && guardPolicy().isWhitelisted(key)
}

internal fun SmsLocal.isGuardBlacklisted(address: String): Boolean {
    val key = senderKey(address)
    return key.isNotEmpty() && guardPolicy().isBlacklisted(key)
}

/**
 * A message is quarantined locally only when it is incoming and the guard marked it SPAM, unless
 * the user moved that message to the inbox, the sender is locally blacklisted (which wins over the
 * whitelist), or the sender is locally whitelisted (which clears guard spam).
 * Precedence: per-message allow > local blacklist > local whitelist > guard decision.
 */
internal fun SmsLocal.isGuardSpam(sms: ReceivedSms): Boolean {
    if (sms.direction != "in") return false
    if (sms.id in guardAllowed) return false
    val key = senderKey(sms.address)
    if (key.isNotEmpty()) {
        val policy = guardPolicy()
        if (policy.isBlacklisted(key)) return true
        if (policy.isWhitelisted(key)) return false
    }
    return sms.guardDecision == SmsDecision.SPAM.name
}

/** Picks the classified/merged copy of a message for alert decisions. */
internal fun resolveSmsAlertTarget(sms: ReceivedSms, merged: List<ReceivedSms>): ReceivedSms =
    merged.firstOrNull { it.id == sms.id } ?: sms

/** Whether [sms] should post an SMS notification for local state [this]. */
internal fun SmsLocal.shouldAlertForSms(sms: ReceivedSms, country: String): Boolean {
    if (sms.direction != "in" || !unread(sms)) return false
    val thread = conversationKey(sms.address, country)
    if (thread in muted || thread in blocked) return false
    return !isGuardSpam(sms)
}

internal fun ReceivedSms.guardCategoryOrNull(): SmsCategory? =
    guardCategory?.let { name -> SmsCategory.entries.firstOrNull { it.name == name } }

internal fun ReceivedSms.guardDecisionOrNull(): SmsDecision? =
    guardDecision?.let { name -> SmsDecision.entries.firstOrNull { it.name == name } }

internal fun SmsCategory.guardLabelRes(): Int? = when (this) {
    SmsCategory.OTP -> R.string.sms_guard_cat_otp
    SmsCategory.BANKING -> R.string.sms_guard_cat_banking
    SmsCategory.PAYMENT -> R.string.sms_guard_cat_payment
    SmsCategory.BILL -> R.string.sms_guard_cat_bill
    SmsCategory.DELIVERY -> R.string.sms_guard_cat_delivery
    SmsCategory.OPERATOR -> R.string.sms_guard_cat_operator
    SmsCategory.GOVERNMENT -> R.string.sms_guard_cat_government
    SmsCategory.PHISHING -> R.string.sms_guard_cat_phishing
    SmsCategory.PROMOTIONAL -> R.string.sms_guard_cat_promotional
    SmsCategory.TRANSACTIONAL -> R.string.sms_guard_cat_transactional
    SmsCategory.UNKNOWN, SmsCategory.PERSONAL -> null
}

internal fun ReceivedSms.guardBadgeText(local: SmsLocal, label: (Int) -> String): String? {
    if (direction != "in") return null
    val categoryLabel = guardCategoryOrNull()?.guardLabelRes()?.let(label)
    val spammed = local.isGuardSpam(this)
    return when {
        spammed && categoryLabel != null -> label(R.string.sms_guard_spam_badge).replace("%1\$s", categoryLabel)
        spammed -> label(R.string.sms_quarantine)
        else -> categoryLabel
    }
}
