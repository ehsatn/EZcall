package app.ezcall.android

/** Local decision for an incoming SMS. HAM messages stay untouched in the normal inbox. */
enum class SmsDecision { HAM, SPAM, REVIEW }

/** Content category detected by the local guard. */
enum class SmsCategory {
    OTP,
    BANKING,
    PAYMENT,
    BILL,
    DELIVERY,
    OPERATOR,
    GOVERNMENT,
    PHISHING,
    PROMOTIONAL,
    TRANSACTIONAL,
    PERSONAL,
    UNKNOWN,
}

/** Machine-readable explanation attached to every guard result. */
enum class SmsReason(val code: String) {
    EMPTY_MESSAGE("empty_message"),
    OTP_DELIVERY("otp_delivery"),
    OTP_KEYWORD("otp_keyword"),
    NON_LOGIN_CODE("non_login_code"),
    OTP_SOLICITATION("otp_solicitation"),
    BLACKLISTED_SENDER("blacklisted_sender"),
    WHITELISTED_SENDER("whitelisted_sender"),
    TRUSTED_SENDER("trusted_sender"),
    UNKNOWN_SENDER("unknown_sender"),
    PHISHING_URL("phishing_url"),
    SHORTENER_URL("shortener_url"),
    SUSPICIOUS_TLD("suspicious_tld"),
    RAW_IP_URL("raw_ip_url"),
    CREDENTIAL_REQUEST("credential_request"),
    CARD_REQUEST("card_request"),
    PASSWORD_REQUEST("password_request"),
    ACCOUNT_THREAT("account_threat"),
    ACTION_REQUEST("action_request"),
    BANK_TRANSACTION("bank_transaction"),
    CARD_TO_CARD("card_to_card"),
    PAYMENT_NOTICE("payment_notice"),
    BILL_NOTICE("bill_notice"),
    DELIVERY_NOTICE("delivery_notice"),
    OPERATOR_NOTICE("operator_notice"),
    GOVERNMENT_NOTICE("government_notice"),
    PROMO_KEYWORD("promo_keyword"),
    PROMO_COMBINATION("promo_combination"),
    PROMO_URGENCY("promo_urgency"),
    PROMO_CTA("promo_cta"),
    PROMO_LINK("promo_link"),
    MONEY_AMOUNT("money_amount"),
    PERCENT_OFF("percent_off"),
    PHONE_NUMBER("phone_number"),
    MODEL_SPAM("model_spam"),
    MODEL_HAM("model_ham"),
    TRUNCATED_INPUT("truncated_input"),
    SPAM_THRESHOLD("spam_threshold"),
    REVIEW_BORDERLINE("review_borderline"),
    NORMAL_TEXT("normal_text"),
}

enum class SenderTrust { TRUSTED, NEUTRAL, UNTRUSTED }

/**
 * Structured result of local SMS classification. It contains no Android types. Only the
 * decision fields ([decision], [category], [score], [reasons], [senderTrust], [confidence],
 * [modelScore] and [trustedSenderId]) are safe to persist or serialize by a host app.
 *
 * [normalizedText], [links] and [phones] are transient diagnostic fields derived from the
 * message body and may contain sensitive content; do not persist, upload or log them.
 */
data class SmsGuardResult(
    val decision: SmsDecision,
    val category: SmsCategory,
    val score: Int,
    val reasons: List<SmsReason>,
    val senderTrust: SenderTrust,
    val confidence: Int,
    /** Transient normalized message body; contains user content and must not be persisted. */
    val normalizedText: String = "",
    /** Transient extracted links; contain message content and must not be persisted. */
    val links: List<String> = emptyList(),
    /** Transient extracted phone numbers; contain message content and must not be persisted. */
    val phones: List<String> = emptyList(),
    val modelScore: Int? = null,
    val trustedSenderId: String? = null,
) {
    val isHam: Boolean get() = decision == SmsDecision.HAM
    val isSpam: Boolean get() = decision == SmsDecision.SPAM
    val isReview: Boolean get() = decision == SmsDecision.REVIEW
}

/** Tuning knobs kept explicit so hosts and tests can pin deterministic thresholds. */
data class SmsGuardConfig(
    val spamThreshold: Int = 65,
    val reviewThreshold: Int = 35,
    val trustedDiscount: Int = 35,
    val maxAnalysisChars: Int = 16_384,
    val maxTokens: Int = 512,
) {
    init {
        require(spamThreshold in 0..100) { "spamThreshold must be in 0..100" }
        require(reviewThreshold in 0..100) { "reviewThreshold must be in 0..100" }
        require(reviewThreshold <= spamThreshold) { "reviewThreshold must not exceed spamThreshold" }
        require(trustedDiscount in 0..100) { "trustedDiscount must be in 0..100" }
        require(maxAnalysisChars >= 0) { "maxAnalysisChars must not be negative" }
        require(maxTokens >= 0) { "maxTokens must not be negative" }
    }
}
