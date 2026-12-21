package app.ezcall.receiver

import app.ezcall.android.SmsCategory
import app.ezcall.android.SmsDecision
import app.ezcall.android.SmsGuard
import app.ezcall.android.SmsGuardPolicyStore
import app.ezcall.android.SmsGuardResult
import app.ezcall.android.SmsGuardText
import app.ezcall.android.SnapshotSmsGuardPolicyStore

/**
 * Thin receiver-side adapter around the pure Kotlin guard. Locally stored sender lists are passed
 * as an immutable snapshot so classification is deterministic and safe on background sync threads.
 */
internal object ReceiverSmsGuard {
    private val guard = SmsGuard()

    fun policy(local: SmsLocal): SmsGuardPolicyStore =
        SnapshotSmsGuardPolicyStore(local.guardBlacklist, local.guardWhitelist)

    fun classify(sender: String, body: String, local: SmsLocal): SmsGuardResult =
        guard.classify(sender, body, policy(local))

    fun classifyIncoming(sms: ReceivedSms, local: SmsLocal): ReceivedSms {
        if (sms.direction != "in" || sms.guardDecision != null) return sms
        val result = classify(sms.address, sms.body, local)
        return sms.copy(
            guardDecision = result.decision.name,
            guardCategory = result.category.name,
            guardScore = result.score,
            guardReasons = result.reasons.joinToString(",") { it.code }.take(256),
        )
    }
}

internal fun SmsLocal.senderKey(address: String): String = SmsGuardText.normalizeSender(address)

private fun Set<String>.containsSenderKey(key: String): Boolean =
    key in this || any { SmsGuardText.normalizeSender(it) == key }

internal fun SmsLocal.isGuardWhitelisted(address: String): Boolean {
    val key = senderKey(address)
    return key.isNotEmpty() && guardWhitelist.containsSenderKey(key)
}

internal fun SmsLocal.isGuardBlacklisted(address: String): Boolean {
    val key = senderKey(address)
    return key.isNotEmpty() && guardBlacklist.containsSenderKey(key)
}

/** Adds [address] to one sender list and removes any normalized duplicates from the other. */
internal fun SmsLocal.policyWithSender(address: String, whitelist: Boolean): SmsLocal {
    val key = senderKey(address)
    if (key.isEmpty()) return this
    fun Set<String>.withoutKey() = filterTo(mutableSetOf()) { SmsGuardText.normalizeSender(it) != key }
    val allowed = guardWhitelist.withoutKey()
    val blocked = guardBlacklist.withoutKey()
    return copy(
        guardWhitelist = if (whitelist) allowed + key else allowed,
        guardBlacklist = if (whitelist) blocked else blocked + key,
    )
}

/**
 * A message is quarantined locally only when it is incoming and either its sender is locally
 * blacklisted (which wins over the whitelist), its sender is whitelisted (which clears guard
 * spam), or the guard marked it SPAM and the user has not moved it back to the inbox.
 */
internal fun SmsLocal.isGuardSpam(sms: ReceivedSms): Boolean {
    if (sms.direction != "in") return false
    if (guardBlacklist.isNotEmpty() || guardWhitelist.isNotEmpty()) {
        val key = senderKey(sms.address)
        if (key.isNotEmpty() && guardBlacklist.containsSenderKey(key)) return true
        if (key.isNotEmpty() && guardWhitelist.containsSenderKey(key)) return false
    }
    if (sms.id in guardAllowed) return false
    return sms.guardDecision == SmsDecision.SPAM.name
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
