package app.ezcall.android

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stateless, deterministic local SMS guard. Instances are safe to share between threads; all
 * mutable policy lives behind [SmsGuardPolicyStore].
 *
 * Precedence: local blacklist > local whitelist > deterministic rules/content classifier.
 * HAM is never deleted, and SPAM is only a local quarantine decision that the host can undo.
 */
class SmsGuard(
    private val policy: SmsGuardPolicyStore = SmsGuardPolicyStore.EMPTY,
    private val classifier: SmsFeatureClassifier? = SmsFeatureClassifier.default(),
    private val config: SmsGuardConfig = SmsGuardConfig(),
) {
    fun classify(sender: String, body: String, policyOverride: SmsGuardPolicyStore? = null): SmsGuardResult {
        val effectivePolicy = policyOverride ?: policy
        val senderKey = SmsGuardText.normalizeSender(sender)
        val limitedBody = if (body.length > config.maxAnalysisChars) body.take(config.maxAnalysisChars) else body
        val truncated = body.length > config.maxAnalysisChars
        val normalized = SmsGuardText.normalize(limitedBody, config.maxAnalysisChars)
        val links = SmsGuardText.extractLinks(normalized)
        val phones = SmsGuardText.extractPhones(normalized)

        if (senderKey.isNotEmpty()) {
            if (effectivePolicy.isBlacklisted(senderKey)) {
                return SmsGuardResult(
                    decision = SmsDecision.SPAM,
                    category = SmsCategory.UNKNOWN,
                    score = 100,
                    reasons = listOf(SmsReason.BLACKLISTED_SENDER),
                    senderTrust = SenderTrust.UNTRUSTED,
                    confidence = 100,
                    normalizedText = normalized,
                    links = links,
                    phones = phones,
                )
            }
            if (effectivePolicy.isWhitelisted(senderKey)) {
                return SmsGuardResult(
                    decision = SmsDecision.HAM,
                    category = SmsCategory.UNKNOWN,
                    score = 0,
                    reasons = listOf(SmsReason.WHITELISTED_SENDER),
                    senderTrust = SenderTrust.TRUSTED,
                    confidence = 100,
                    normalizedText = normalized,
                    links = links,
                    phones = phones,
                )
            }
        }
        if (normalized.isEmpty()) {
            val trusted = SmsSenderAllowlist.lookup(senderKey)
            return SmsGuardResult(
                decision = SmsDecision.HAM,
                category = SmsCategory.UNKNOWN,
                score = 0,
                reasons = if (truncated) listOf(SmsReason.EMPTY_MESSAGE, SmsReason.TRUNCATED_INPUT)
                else listOf(SmsReason.EMPTY_MESSAGE),
                senderTrust = if (trusted != null) SenderTrust.TRUSTED else SenderTrust.NEUTRAL,
                confidence = 100,
                normalizedText = normalized,
                links = emptyList(),
                phones = emptyList(),
                trustedSenderId = trusted?.id,
            )
        }

        val trusted = SmsSenderAllowlist.lookup(senderKey)
        val senderTrust = if (trusted != null) SenderTrust.TRUSTED else SenderTrust.NEUTRAL
        val linkAnalysis = SmsGuardLinks.analyze(links)

        val otpStrong = SmsGuardLexicon.hits(SmsGuardLexicon.otpStrong, normalized)
        val otpGeneric = SmsGuardLexicon.hits(SmsGuardLexicon.otpGeneric, normalized)
        val nonLogin = SmsGuardLexicon.hits(SmsGuardLexicon.nonLoginCode, normalized)
        val loneCodeLabel = loneCodeLabelRegex.findAll(normalized).map { it.range }.toList()
        val keywordRanges = ArrayList<IntRange>()
        if (otpStrong.count > 0) otpStrongFind(otpStrongRegex, normalized, keywordRanges)
        keywordRanges.addAll(loneCodeLabel)
        if (otpGeneric.count > 0) otpGenericFind(otpGenericRegex, normalized, keywordRanges)
        val codeTokens = codeTokenRanges(normalized, keywordRanges.sortedBy { it.first })
        val hasCodeToken = codeTokens.isNotEmpty()
        val hasCodeTokenNearKeyword = hasCodeToken
        val hasOtpKeyword = keywordRanges.isNotEmpty()
        val warningStrippedText = stripOtpWarnings(normalized)
        val hasOtpWarning = warningStrippedText != normalized
        val solicitationText = stripOtpOptOut(warningStrippedText)
        val otpSendAway = SmsGuardLexicon.matches(SmsGuardLexicon.otpSendAway, solicitationText) ||
            hasOtpReadAloudSolicitation(solicitationText)
        val enterCode = SmsGuardLexicon.matches(SmsGuardLexicon.enterCodeAction, normalized)
        val suspiciousLink = linkAnalysis.hasSuspicious
        val otpContext = !(nonLogin.count > 0 && otpStrong.count == 0)
        val hasDeliveredCode = hasOtpKeyword && hasCodeToken && hasCodeTokenNearKeyword
        val solicitationFromLink = hasOtpKeyword && suspiciousLink && enterCode &&
            !hasDeliveredCode && !hasOtpWarning
        val otpSolicitation = otpContext && (otpSendAway || solicitationFromLink)

        val reasons = LinkedHashSet<SmsReason>()
        if (truncated) reasons.add(SmsReason.TRUNCATED_INPUT)
        if (nonLogin.count > 0 && otpStrong.count == 0) reasons.add(SmsReason.NON_LOGIN_CODE)

        val passwordHits = SmsGuardLexicon.hits(SmsGuardLexicon.passwordTerms, normalized)
        val cardHits = SmsGuardLexicon.hits(SmsGuardLexicon.cardTerms, normalized)
        val credentialVerbs = SmsGuardLexicon.hits(SmsGuardLexicon.credentialVerbs, normalized)
        val passwordRequest = passwordHits.count > 0 &&
            (credentialVerbs.count > 0 || selfDetailRegex.containsMatchIn(normalized))
        val cardRequest = cardHits.count > 0 &&
            (credentialVerbs.count > 0 || selfDetailRegex.containsMatchIn(normalized))
        val credentialRequest = passwordRequest || cardRequest || otpSolicitation

        val action = SmsGuardLexicon.matches(SmsGuardLexicon.actionRequest, normalized)
        val bank = SmsGuardLexicon.hits(SmsGuardLexicon.bank, normalized)
        val bankCore = SmsGuardLexicon.hits(SmsGuardLexicon.bankCore, normalized)
        val payment = SmsGuardLexicon.hits(SmsGuardLexicon.payment, normalized)
        val bill = SmsGuardLexicon.hits(SmsGuardLexicon.bill, normalized)
        val delivery = SmsGuardLexicon.hits(SmsGuardLexicon.delivery, normalized)
        val operator = SmsGuardLexicon.hits(SmsGuardLexicon.operator, normalized)
        val government = SmsGuardLexicon.hits(SmsGuardLexicon.government, normalized)
        val urgency = SmsGuardLexicon.hits(SmsGuardLexicon.urgency, normalized)
        val promoHigh = SmsGuardLexicon.hits(SmsGuardLexicon.promoHigh, normalized)
        val promoGeneric = SmsGuardLexicon.hits(SmsGuardLexicon.promoGeneric, normalized)
        val cta = SmsGuardLexicon.hits(SmsGuardLexicon.cta, normalized)
        val cardToCard = cardToCardRegex.containsMatchIn(normalized)
        val strongTransaction = SmsGuardLexicon.matches(SmsGuardLexicon.strongTransaction, normalized)
        val maskedCard = SmsGuardLexicon.matches(SmsGuardLexicon.maskedCard, normalized)
        val moneyAmount = SmsGuardLexicon.matches(SmsGuardLexicon.moneyAmount, normalized)
        val trackingNumber = trackingNumberRegex.containsMatchIn(normalized)
        val percentOff = SmsGuardLexicon.percentOff.findAll(normalized).count()
        val accountThreat = SmsGuardLexicon.matches(SmsGuardLexicon.accountThreat, normalized)

        // Urgency words ("expires", "فوری") are common in genuine OTP delivery messages and do
        // not by themselves make a delivered code promotional. Generic promo evidence also needs
        // a CTA and a promo term distinct from the CTA wording itself.
        val ctaRanges = SmsGuardLexicon.cta.findAll(normalized).map { it.range }.toList()
        val genericPromoWithCta = ctaRanges.isNotEmpty() &&
            SmsGuardLexicon.promoGeneric.findAll(normalized).any { match ->
                val hit = match.range
                ctaRanges.none { range -> hit.first <= range.last && hit.last >= range.first }
            }
        val hasPromoSignal = promoHigh.count > 0 || percentOff > 0 || genericPromoWithCta
        val strongOtpContext = otpStrong.count > 0 || loneCodeLabel.isNotEmpty() ||
            genericCodeLabelRegex.containsMatchIn(normalized)
        val nonLoginFallback = nonLogin.count > 0 && otpStrong.count == 0
        val otpDeliveryCore = strongOtpContext && hasDeliveredCode && !otpSolicitation &&
            !nonLoginFallback && !credentialRequest && !hasPromoSignal
        val otpReviewOnly = otpDeliveryCore && suspiciousLink && trusted == null
        val isOtpDelivery = otpDeliveryCore &&
            (trusted != null || (!suspiciousLink && cta.count == 0))
        if (isOtpDelivery) {
            val earlyReasons = ArrayList<SmsReason>()
            earlyReasons.add(SmsReason.OTP_DELIVERY)
            if (otpStrong.count > 0) earlyReasons.add(SmsReason.OTP_KEYWORD)
            if (trusted != null) earlyReasons.add(SmsReason.TRUSTED_SENDER)
            if (truncated) earlyReasons.add(SmsReason.TRUNCATED_INPUT)
            return SmsGuardResult(
                decision = SmsDecision.HAM,
                category = SmsCategory.OTP,
                score = 0,
                reasons = earlyReasons,
                senderTrust = senderTrust,
                confidence = 99,
                normalizedText = normalized,
                links = links,
                phones = phones,
                trustedSenderId = trusted?.id,
            )
        }

        val phishingReasons = ArrayList<SmsReason>()
        var phishingScore = 0
        if (linkAnalysis.hasSuspicious) {
            phishingReasons.add(SmsReason.PHISHING_URL)
        }
        if (linkAnalysis.suspiciousTld.isNotEmpty()) {
            phishingScore += 45
            phishingReasons.add(SmsReason.SUSPICIOUS_TLD)
        }
        if (linkAnalysis.shorteners.isNotEmpty()) {
            phishingScore += 35
            phishingReasons.add(SmsReason.SHORTENER_URL)
        }
        if (linkAnalysis.rawIps.isNotEmpty()) {
            phishingScore += 40
            phishingReasons.add(SmsReason.RAW_IP_URL)
        }
        if (passwordRequest) {
            phishingScore += 45
            phishingReasons.add(SmsReason.CREDENTIAL_REQUEST)
            phishingReasons.add(SmsReason.PASSWORD_REQUEST)
        }
        if (cardRequest) {
            phishingScore += 45
            phishingReasons.add(SmsReason.CREDENTIAL_REQUEST)
            phishingReasons.add(SmsReason.CARD_REQUEST)
        }
        if (otpSolicitation) {
            phishingScore += 60
            phishingReasons.add(SmsReason.CREDENTIAL_REQUEST)
            phishingReasons.add(SmsReason.OTP_SOLICITATION)
        }
        if (accountThreat) {
            phishingScore += 15
            phishingReasons.add(SmsReason.ACCOUNT_THREAT)
        }
        val serviceContext = delivery.count > 0 || bill.count > 0 || government.count > 0 ||
            bank.count > 0 || payment.count > 0
        if (linkAnalysis.hasSuspicious && action) {
            phishingScore += 15
            phishingReasons.add(SmsReason.ACTION_REQUEST)
        }
        if (linkAnalysis.hasSuspicious && serviceContext) {
            phishingScore += 10
        }
        if (linkAnalysis.hasSuspicious && urgency.count > 0) {
            phishingScore += 8
            phishingReasons.add(SmsReason.PROMO_URGENCY)
        }

        // Deterministic categories backed by factual transaction/notification evidence.
        var serviceCategory: SmsCategory? = null
        var serviceReason: SmsReason? = null
        val bankFactual = bankCore.distinct >= 1 &&
            ((bank.distinct >= 2 && (strongTransaction || maskedCard || moneyAmount)) ||
                (strongTransaction && (maskedCard || moneyAmount)) ||
                (trusted?.category == SmsCategory.BANKING && !credentialRequest))
        val paymentFactual = cardToCard || (payment.count > 0 && (strongTransaction || maskedCard || moneyAmount || trusted?.category == SmsCategory.PAYMENT))
        val billFactual = bill.count > 0 && (trusted?.category == SmsCategory.BILL || bill.distinct >= 2 ||
            moneyAmount || strongTransaction)
        val deliveryFactual = delivery.count > 0 && (trusted?.category == SmsCategory.DELIVERY ||
            delivery.distinct >= 2 || trackingNumber || fullTrackingCodeRegex.containsMatchIn(normalized))
        val operatorFactual = operator.count > 0 && (trusted?.category == SmsCategory.OPERATOR ||
            operator.distinct >= 2 || operatorNotificationRegex.containsMatchIn(normalized))
        val governmentFactual = government.count > 0 && (trusted?.category == SmsCategory.GOVERNMENT ||
            government.distinct >= 2 || governmentNoticeRegex.containsMatchIn(normalized))

        if (!credentialRequest) {
            serviceCategory = when {
                paymentFactual -> SmsCategory.PAYMENT
                bankFactual -> SmsCategory.BANKING
                billFactual -> SmsCategory.BILL
                deliveryFactual -> SmsCategory.DELIVERY
                operatorFactual -> SmsCategory.OPERATOR
                governmentFactual -> trusted?.category ?: SmsCategory.GOVERNMENT
                else -> null
            }
            serviceReason = when (serviceCategory) {
                SmsCategory.PAYMENT -> if (cardToCard) SmsReason.CARD_TO_CARD else SmsReason.PAYMENT_NOTICE
                SmsCategory.BANKING -> SmsReason.BANK_TRANSACTION
                SmsCategory.BILL -> SmsReason.BILL_NOTICE
                SmsCategory.DELIVERY -> SmsReason.DELIVERY_NOTICE
                SmsCategory.OPERATOR -> SmsReason.OPERATOR_NOTICE
                SmsCategory.GOVERNMENT -> SmsReason.GOVERNMENT_NOTICE
                else -> null
            }
        }

        // Promotional combination scoring.
        var promoScore = 0
        val promoReasons = ArrayList<SmsReason>()
        if (promoHigh.count > 0) {
            promoScore += min(promoHigh.distinct, 5) * 12
            promoReasons.add(SmsReason.PROMO_KEYWORD)
            if (promoHigh.distinct >= 2) {
                promoScore += 8
                promoReasons.add(SmsReason.PROMO_COMBINATION)
            }
        }
        if (promoGeneric.count > 0) {
            promoScore += min(promoGeneric.distinct, 4) * 4
            if (promoHigh.count == 0 && promoGeneric.distinct >= 2) promoReasons.add(SmsReason.PROMO_KEYWORD)
        }
        if (urgency.count > 0 && (promoHigh.count > 0 || promoGeneric.count > 0 || cta.count > 0)) {
            promoScore += min(urgency.count, 2) * 8
            promoReasons.add(SmsReason.PROMO_URGENCY)
        }
        if (cta.count > 0 && (promoHigh.count > 0 || promoGeneric.count > 0 || links.isNotEmpty())) {
            promoScore += min(cta.count, 2) * 7
            promoReasons.add(SmsReason.PROMO_CTA)
        }
        if (links.isNotEmpty() && (promoHigh.count > 0 || promoGeneric.count > 0 || urgency.count > 0)) {
            promoScore += 6
            promoReasons.add(SmsReason.PROMO_LINK)
        }
        if (percentOff > 0 && (promoHigh.count > 0 || promoGeneric.count > 0)) {
            promoScore += min(percentOff, 2) * 8
            promoReasons.add(SmsReason.PERCENT_OFF)
        }
        if (moneyAmount && promoHigh.count > 0) {
            promoScore += 5
            promoReasons.add(SmsReason.MONEY_AMOUNT)
        }
        if (phones.isNotEmpty() && promoHigh.count > 0) {
            promoScore += 4
            promoReasons.add(SmsReason.PHONE_NUMBER)
        }
        if (promoHigh.distinct == 1 && promoGeneric.count == 0 && urgency.count == 0 && cta.count == 0 &&
            links.isEmpty() && percentOff == 0) {
            promoScore = min(promoScore, 18)
        }

        val modelScore = classifier?.predict(normalized, links, config)
        val modelRisk = when {
            modelScore == null || modelScore < 60 -> 0
            else -> (modelScore * 0.9).roundToInt()
        }

        var risk = maxOf(phishingScore, promoScore, modelRisk)
        if (phishingScore > 0) reasons.addAll(phishingReasons)
        if (promoScore > 0) reasons.addAll(promoReasons)
        if (modelScore != null && modelScore >= 70) reasons.add(SmsReason.MODEL_SPAM)
        if (serviceReason != null) reasons.add(serviceReason)

        // Unexpected links/actions alone are not strong phishing evidence. Require credential or
        // OTP solicitation, an account threat, or multiple corroborating high-risk signals. A
        // delivered OTP code (without a credential request) is never strong phishing by itself.
        val strongPhishingSignals = credentialRequest || otpSolicitation ||
            (!otpDeliveryCore && ((accountThreat && suspiciousLink) || phishingScore >= 70))
        val significantPhishing = phishingScore >= 60 && strongPhishingSignals
        if (trusted != null && !significantPhishing) {
            reasons.add(SmsReason.TRUSTED_SENDER)
            risk = (risk - config.trustedDiscount).coerceAtLeast(0)
        } else if (trusted == null && risk >= config.reviewThreshold) {
            reasons.add(SmsReason.UNKNOWN_SENDER)
        }
        val strongService = serviceCategory != null && !significantPhishing && phishingScore == 0 &&
            !linkAnalysis.hasSuspicious
        if (strongService && promoHigh.count == 0) {
            risk = (risk - 15).coerceAtLeast(0)
        }
        if (otpReviewOnly) {
            val ceiling = maxOf(config.reviewThreshold, config.spamThreshold - 1)
            risk = minOf(maxOf(risk, config.reviewThreshold), ceiling)
        }

        val decision = when {
            significantPhishing -> SmsDecision.SPAM
            otpReviewOnly -> SmsDecision.REVIEW
            risk >= config.spamThreshold -> SmsDecision.SPAM
            risk >= config.reviewThreshold -> SmsDecision.REVIEW
            else -> SmsDecision.HAM
        }
        if (decision == SmsDecision.SPAM) {
            reasons.add(SmsReason.SPAM_THRESHOLD)
        } else if (decision == SmsDecision.REVIEW) {
            reasons.add(SmsReason.REVIEW_BORDERLINE)
        } else if (reasons.isEmpty()) {
            reasons.add(SmsReason.NORMAL_TEXT)
        }

        val category = when {
            otpReviewOnly || significantPhishing ||
                (decision != SmsDecision.HAM && phishingScore >= config.reviewThreshold) ->
                SmsCategory.PHISHING
            decision != SmsDecision.HAM && promoScore >= 25 -> SmsCategory.PROMOTIONAL
            serviceCategory != null -> serviceCategory
            promoHigh.count > 0 || promoGeneric.count > 0 -> SmsCategory.PROMOTIONAL
            decision != SmsDecision.HAM -> SmsCategory.PROMOTIONAL
            SmsGuardLexicon.hits(SmsGuardLexicon.greeting, normalized).count > 0 -> SmsCategory.PERSONAL
            else -> SmsCategory.UNKNOWN
        }
        val confidence = when (decision) {
            SmsDecision.SPAM -> (78 + (risk - config.spamThreshold).coerceAtLeast(0) / 2 +
                min(10, reasons.size * 2)).coerceIn(60, 99)
            SmsDecision.REVIEW -> (52 + min(14, reasons.size * 2) +
                min(14, (risk - config.reviewThreshold).coerceAtLeast(0) / 2)).coerceIn(45, 88)
            SmsDecision.HAM -> (84 - min(30, risk) + if (trusted != null) 10 else 0).coerceIn(50, 99)
        }
        if (modelScore != null && modelScore <= 20 && reasons.size == 1 && reasons.contains(SmsReason.NORMAL_TEXT)) {
            reasons.add(SmsReason.MODEL_HAM)
        }

        return SmsGuardResult(
            decision = decision,
            category = category,
            score = risk.coerceIn(0, 100),
            reasons = reasons.toList(),
            senderTrust = senderTrust,
            confidence = confidence,
            normalizedText = normalized,
            links = links,
            phones = phones,
            modelScore = modelScore,
            trustedSenderId = trusted?.id,
        )
    }

    /** Removes standard "do not share this code" warnings before looking for requests to share it. */
    private fun stripOtpWarnings(normalized: String): String {
        var text = normalized
        for (regex in otpWarningRegexes) text = regex.replace(text, " ")
        return text
    }

    /**
     * Removes standard opt-out instructions such as "reply STOP to opt out" without consuming
     * a following comma/semicolon clause that may contain a separate solicitation.
     */
    private fun stripOtpOptOut(normalized: String): String {
        var text = normalized
        for (regex in otpOptOutRegexes) text = regex.replace(text, " ")
        return text
    }

    /**
     * Returns true when a code/OTP is followed by a read-aloud request such as
     * "کد را برای من بخوانید", excluding requests to read it from the received message
     * (including possessive forms such as "از پیامک تان بخوانید").
     */
    private fun hasOtpReadAloudSolicitation(text: String): Boolean {
        for (match in otpReadAloudRegex.findAll(text)) {
            val verb = match.groups[1] ?: continue
            val before = text.substring(maxOf(0, verb.range.first - READ_SOURCE_WINDOW), verb.range.first)
            if (!messageSourceBeforeReadRegex.containsMatchIn(before)) return true
        }
        return false
    }

    private fun otpStrongFind(regex: Regex, text: String, target: MutableList<IntRange>) {
        for (match in regex.findAll(text)) target.add(match.range)
    }

    private fun otpGenericFind(regex: Regex, text: String, target: MutableList<IntRange>) {
        for (match in regex.findAll(text)) target.add(match.range)
    }

    private fun codeTokenRanges(normalized: String, keywordRanges: List<IntRange>): List<IntRange> {
        if (keywordRanges.isEmpty()) return emptyList()
        val linkRanges = ArrayList<IntRange>()
        for (match in linkRegex.findAll(normalized)) linkRanges.add(match.range)
        val result = ArrayList<IntRange>()
        var linkIndex = 0
        var keywordIndex = 0
        for (match in codeTokenRegex.findAll(normalized)) {
            val range = match.range
            while (linkIndex < linkRanges.size && linkRanges[linkIndex].last < range.first) linkIndex++
            if (linkIndex < linkRanges.size && linkRanges[linkIndex].first <= range.last) continue
            while (keywordIndex < keywordRanges.size &&
                keywordRanges[keywordIndex].last < range.first - OTP_KEYWORD_WINDOW) keywordIndex++
            val nearKeyword = keywordIndex < keywordRanges.size &&
                keywordRanges[keywordIndex].first <= range.last + OTP_KEYWORD_WINDOW
            if (!nearKeyword) continue
            val afterStart = skipWhitespaceForward(normalized, range.last + 1, SPACE_SCAN_LIMIT)
            val amountFollows = afterStart < normalized.length &&
                currencyAfterRegex.containsMatchIn(
                    normalized.substring(afterStart, minOf(normalized.length, afterStart + CURRENCY_WINDOW))
                )
            val beforeIndex = skipWhitespaceBackward(normalized, range.first - 1, SPACE_SCAN_LIMIT)
            val currencyBefore = beforeIndex >= 0 && normalized[beforeIndex] in "$€£₪¥"
            if (!amountFollows && !currencyBefore) {
                result.add(range)
                if (result.size >= MAX_CODE_TOKEN_CANDIDATES) break
            }
        }
        return result
    }

    private fun skipWhitespaceForward(text: String, from: Int, max: Int): Int {
        var index = from
        val end = minOf(text.length, from + max)
        while (index < end && text[index].isWhitespace()) index++
        return index
    }

    private fun skipWhitespaceBackward(text: String, from: Int, max: Int): Int {
        var index = from
        val end = maxOf(-1, from - max)
        while (index > end && text[index].isWhitespace()) index--
        return index
    }

    companion object {
        private const val OTP_KEYWORD_WINDOW = 80
        private const val MAX_CODE_TOKEN_CANDIDATES = 256
        private const val SPACE_SCAN_LIMIT = 32
        private const val CURRENCY_WINDOW = 16
        private const val READ_SOURCE_WINDOW = 80
        private val otpStrongRegex = SmsGuardLexicon.otpStrong
        private val otpGenericRegex = SmsGuardLexicon.otpGeneric
        private val loneCodeLabelRegex = Regex("(?:^|\\s)(?:کد|رمز|otp|code|pin)\\s*:")
        private val genericCodeLabelRegex = Regex(
            "(?:^|\\s)(?:کد|رمز|otp|code|pin)(?:\\s+[\\p{L}\\p{M}]+){0,2}\\s*:"
        )
        private val currencyAfterRegex = Regex("^(?:ریال|تومان|rial|irr|toman|درصد|percent|%)")
        private val otpWarningRegexes = listOf(
            Regex("(?:کد|رمز|otp|code|password|pin)[^.!?\\n]{0,90}?" +
                "(?:قرار ندهید|به اشتراک نگذارید|نگذارید|ارسال نکنید|اعلام نکنید|بازگو نکنید|نگویید|نفرستید|نکنید|ندهید|مکنید)"),
            Regex("(?i)(?:never|do not|don't|won't|will not|no one|anybody|anyone)\\s+" +
                "(?:share|send|give|tell|provide|reveal|disclose|forward|text)[^.!?\\n]{0,60}(?:code|otp|password|pin)"),
            Regex("(?i)(?:code|otp|password|pin)[^.!?\\n]{0,60}" +
                "(?:do not|don't|never|should not|must not)\\s+(?:share|send|give|tell|provide|reveal)"),
            Regex("(?i)(?:we\\s+)?(?:will\\s+never|never|do not|don't)\\s+" +
                "(?:ask|request|contact|message)[^.!?\\n]{0,80}(?:code|otp|password|pin)"),
        )
        private val otpOptOutRegexes = listOf(
            Regex(
                "(?i)\\b(?:reply|text|send|call)\\s+(?:stop|unsubscribe|cancel|end|quit)\\b" +
                    "(?:\\s+(?:to\\s+(?:opt[\\s-]*out|unsubscribe|cancel|end|stop)|for\\s+help))?"
            ),
            Regex("(?i)\\b(?:to\\s+)?opt[\\s-]*out\\b"),
            Regex("(?i)\\bunsubscribe\\b"),
            Regex("(?i)\\bstop\\s+to\\s+(?:opt[\\s-]*out|unsubscribe|cancel|end)\\b"),
        )
        private val otpReadAloudRegex = Regex(
            "(?<![\\p{L}\\p{M}])(?:کد|رمز)(?![\\p{L}\\p{M}])[^.!?\\n]{0,90}?" +
                "(بخوانید|بخوان|بخون)(?![\\p{L}\\p{M}])"
        )
        private val readMessagePossessive =
            "(?:تان|تون|شما|خود|خودتان|خودتون|خودم|خودمان|من|ما|وی|ایشان|دریافتی|اخیر|جدید|قبلی)"
        private val messageSourceBeforeReadRegex = Regex(
            "(?:^|\\s)(?:از|در|داخل)\\s+(?:این\\s+|آن\\s+|همین\\s+)?" +
                "(?:پیامک|پیام|اس\\s*ام\\s*اس|sms)" +
                "(?:\\s+(?:های|ها)(?:$readMessagePossessive)?)?(?:\\s+$readMessagePossessive)?\\s*$"
        )
        private val codeTokenRegex = Regex(
            "(?<![\\p{L}\\p{M}\\p{N}+])([0-9]{4,8}|(?=[A-Za-z0-9]*[0-9])(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,10})(?![\\p{L}\\p{M}\\p{N}])"
        )
        private val linkRegex = Regex("(?i)(?:https?://|www\\.)\\S+")
        private val selfDetailRegex = Regex(
            "(?:(?:رمز|password|شماره کارت|card number|card details)[^.!?\\n]{0,40}(?:خود|خودتان|خود را|your))",
            RegexOption.IGNORE_CASE
        )
        private val cardToCardRegex = Regex("(?:(?:کارت به کارت|card to card))", RegexOption.IGNORE_CASE)
        private val trackingNumberRegex = Regex(
            "(?:(?:کد رهگیری|کد پیگیری|شماره رهگیری|شماره مرسوله|tracking (?:code|number)))",
            RegexOption.IGNORE_CASE
        )
        private val fullTrackingCodeRegex = Regex("(?:(?:رهگیری|پیگیری|مرسوله)[^.!?\\n]{0,25}[0-9]{6,})")
        private val operatorNotificationRegex = Regex(
            "(?:(?:بسته اینترنت|بسته ترافیک|اعتبار|شارژ|سیم کارت|اینترنت)[^.!?\\n]{0,35}" +
                "(?:فعال|تمدید|شارژ|پایان|تمام|مصرف|باقی|افزایش|هدیه|رایگان شد)|" +
                "(?:data package|recharge|top up|internet package)[^.!?\\n]{0,35}(?:activated|renewed|expired|added))",
            RegexOption.IGNORE_CASE
        )
        private val governmentNoticeRegex = Regex(
            "(?:(?:ابلاغیه|قوه قضاییه|ثنا|یارانه|نظام وظیفه|جریمه|خلافی|ثبت احوال|گذرنامه|مالیات)[^.!?\\n]{0,40}" +
                "(?:شما|صادر|ارسال|واریز|ثبت|ابلاغ)|" +
                "(?:court notice|subsidy|traffic fine|tax|passport)[^.!?\\n]{0,40}(?:issued|paid|registered|notice))",
            RegexOption.IGNORE_CASE
        )
    }
}
