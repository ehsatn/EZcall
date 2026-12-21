package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SmsGuardTest {
    private val guard = SmsGuard()

    // --- Normalization -------------------------------------------------------

    @Test fun normalizesPersianAndArabicDigitsAndVariants() {
        assertEquals("1234567890", SmsGuardText.digitsToAscii("۱۲۳۴۵۶۷۸۹۰"))
        assertEquals("1234567890", SmsGuardText.digitsToAscii("١٢٣٤٥٦٧٨٩٠"))
        assertEquals("ک ک ی ی", SmsGuardText.normalize("ك ك ي ي"))
        assertEquals("بانک ملی", SmsGuardText.normalize("بانك ملي"))
        assertEquals("تایید", SmsGuardText.normalize("تأیید"))
        assertEquals("تایید", SmsGuardText.normalize("تائید"))
        assertEquals("حساب شما", SmsGuardText.normalize("حساب\u200Cشما"))
        assertEquals("یک بار مصرف", SmsGuardText.normalize("یک‌بار‌مصرف"))
        assertEquals("سلام دنیا", SmsGuardText.normalize("  سلام\u200F\u200E\u200B   دنیا  "))
        assertEquals("hello world", SmsGuardText.normalize("HELLO\tWORLD"))
        assertEquals("سلام", SmsGuardText.normalize("سَلام"))
        assertEquals("", SmsGuardText.normalize(""))
        assertEquals("", SmsGuardText.normalize("   \u200C\u200F  "))
        assertEquals("", SmsGuardText.normalize("\u0640\u0640"))
    }

    @Test fun normalizationRespectsMaximumLengthWithoutThrowing() {
        val normalized = SmsGuardText.normalize("a".repeat(100_000), maxChars = 120)
        assertEquals(120, normalized.length)
        assertEquals("", SmsGuardText.normalize("x", maxChars = 0))
    }

    @Test fun tokenizesMixedPersianEnglishAndDigits() {
        val tokens = SmsGuardText.tokenize(SmsGuardText.normalize("سلام Hello 123 کد: ۴۸۲۹"))
        assertEquals(listOf("سلام", "hello", "123", "کد", "4829"), tokens)
        assertEquals(2, SmsGuardText.tokenize("one two three", limit = 2).size)
        assertTrue(SmsGuardText.tokenize("", limit = 10).isEmpty())
    }

    @Test fun extractsLinksWithDifferentFormsAndStripsPunctuation() {
        val links = SmsGuardText.extractLinks(
            "Visit https://Example.com/Sale. Or www.shop.test/a, and bit.ly/abc). Also bare evil.invalid/path!"
        )
        assertEquals(
            listOf("https://example.com/sale", "www.shop.test/a", "bit.ly/abc", "evil.invalid/path"),
            links
        )
        assertEquals("bit.ly", SmsGuardText.linkHost("https://bit.ly/xyz"))
        assertEquals("sub.example.com", SmsGuardText.linkHost("http://www.sub.example.com:8080/a?b=1"))
        assertTrue(SmsGuardText.extractLinks("no links here 12345").isEmpty())
        assertTrue(SmsGuardText.extractLinks("").isEmpty())
    }

    @Test fun extractsIranianMobileAndLandlineNumbersButNotOtpOrAmounts() {
        val text = SmsGuardText.normalize(
            "تماس با ۰۹۱۲۱۲۳۴۵۶۷ یا +989121234568 یا 00989121234569 یا ۰۲۱-۸۸۷۷۶۶۵۵ کد ۱۲۳۴ مبلغ ۲۵۰۰۰۰"
        )
        val phones = SmsGuardText.extractPhones(text)
        assertTrue("09121234567" in phones)
        assertTrue("+989121234568" in phones)
        assertTrue("00989121234569" in phones)
        assertTrue(phones.any { it.startsWith("021-") })
        assertFalse("1234" in phones)
        assertFalse("250000" in phones)
        assertTrue(SmsGuardText.extractPhones("").isEmpty())
    }

    @Test fun normalizesSenderKeysAcrossIranianMobileFormsAndAliases() {
        assertEquals("+989121234567", SmsGuardText.normalizeSender("09121234567"))
        assertEquals("+989121234567", SmsGuardText.normalizeSender("+98 912 123 4567"))
        assertEquals("+989121234567", SmsGuardText.normalizeSender("00989121234567"))
        assertEquals("+989121234567", SmsGuardText.normalizeSender("۹۸۹۱۲۱۲۳۴۵۶۷"))
        assertEquals("110", SmsGuardText.normalizeSender("۱۱۰"))
        assertEquals("bankmelli", SmsGuardText.normalizeSender("Bank_Melli"))
        assertEquals("بانکملی", SmsGuardText.normalizeSender("بانك ملي"))
        assertEquals("", SmsGuardText.normalizeSender("  "))
    }

    // --- Trusted sender allowlist -------------------------------------------

    @Test fun allowlistMatchesPublicSendersInPersianAndEnglish() {
        assertEquals(SmsCategory.BANKING, SmsSenderAllowlist.lookup("Bank Melli")?.category)
        assertEquals(SmsCategory.BANKING, SmsSenderAllowlist.lookup("بانك ملي")?.category)
        assertEquals(SmsCategory.OPERATOR, SmsSenderAllowlist.lookup("IRANCELL")?.category)
        assertEquals(SmsCategory.OPERATOR, SmsSenderAllowlist.lookup("همراه اول")?.category)
        assertEquals(SmsCategory.PAYMENT, SmsSenderAllowlist.lookup("Shaparak")?.category)
        assertEquals(SmsCategory.DELIVERY, SmsSenderAllowlist.lookup("Tipax")?.category)
        assertEquals(SmsCategory.GOVERNMENT, SmsSenderAllowlist.lookup("110")?.category)
        assertEquals(SmsCategory.BILL, SmsSenderAllowlist.lookup("سازمان امور مالیاتی")?.category)
        assertNull(SmsSenderAllowlist.lookup("Random Friend"))
        assertNull(SmsSenderAllowlist.lookup(""))
        assertTrue(SmsSenderAllowlist.isTrusted("پست ایران"))
    }

    @Test fun allowlistSeedIsMaintainableAndHasUniqueIds() {
        val ids = SmsSenderAllowlist.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(SmsSenderAllowlist.entries.size >= 40)
        assertTrue(SmsSenderAllowlist.entries.any { it.category == SmsCategory.BANKING })
        assertTrue(SmsSenderAllowlist.entries.any { it.category == SmsCategory.BILL })
        assertTrue(SmsSenderAllowlist.entries.all { it.aliases.isNotEmpty() })
    }

    // --- Local policy precedence --------------------------------------------

    @Test fun policyPrecedenceIsBlacklistThenWhitelistThenGuardBypass() {
        val both = MutableSmsGuardPolicyStore(blacklist = listOf("09121234567"), whitelist = listOf("+989121234567"))
        val blocked = guard.classify("09121234567", "کد تایید شما: ۱۲۳۴۵", both)
        assertEquals(SmsDecision.SPAM, blocked.decision)
        assertEquals(SenderTrust.UNTRUSTED, blocked.senderTrust)
        assertTrue(SmsReason.BLACKLISTED_SENDER in blocked.reasons)

        val allowed = guard.classify("۰۹۱۲۱۲۳۴۵۶۷", "تخفیف ویژه حراج فقط امروز کلیک کنید http://bit.ly/x",
            MutableSmsGuardPolicyStore(whitelist = listOf("+98 912 123 4567")))
        assertEquals(SmsDecision.HAM, allowed.decision)
        assertEquals(SenderTrust.TRUSTED, allowed.senderTrust)
        assertEquals(listOf(SmsReason.WHITELISTED_SENDER), allowed.reasons)
        assertEquals(0, allowed.score)
    }

    @Test fun mutablePolicyStoreUpdatesAtomicallyAndNormalizesKeys() {
        val store = MutableSmsGuardPolicyStore()
        store.blacklist("09121234567")
        assertTrue(store.isBlacklisted("+989121234567"))
        store.whitelist("۰۹۱۲۱۲۳۴۵۶۷")
        assertTrue(store.isBlacklisted("+989121234567"))
        assertTrue(store.isWhitelisted("+989121234567"))
        store.removeBlacklist("+98 912 123 4567")
        assertFalse(store.isBlacklisted("+989121234567"))
        assertTrue(store.isWhitelisted("+989121234567"))
        store.removeWhitelist("+989121234567")
        assertFalse(store.isWhitelisted("+989121234567"))
        store.blacklist("   ")
        assertFalse(store.isBlacklisted(""))
    }

    @Test fun blacklistedSenderOverridesTrustedAllowlistAndWhitelistOverridesSpamContent() {
        val blockedBank = guard.classify("Bank Melli", "موجودی حساب شما ۱۰۰۰۰۰۰ ریال است",
            MutableSmsGuardPolicyStore(blacklist = listOf("bankmelli")))
        assertEquals(SmsDecision.SPAM, blockedBank.decision)
        assertTrue(SmsReason.BLACKLISTED_SENDER in blockedBank.reasons)

        val allowedSpam = guard.classify("+989121234567", "وام فوری بدون ضامن http://bit.ly/loan",
            MutableSmsGuardPolicyStore(whitelist = listOf("09121234567")))
        assertEquals(SmsDecision.HAM, allowedSpam.decision)
        assertTrue(SmsReason.WHITELISTED_SENDER in allowedSpam.reasons)
    }

    // --- OTP guard -----------------------------------------------------------

    @Test fun otpDeliveryMessagesAreHamAcrossPersianEnglishAndArabic() {
        val bodies = listOf(
            "کد تایید شما: ۱۲۳۴۵",
            "کد ورود شما به اپلیکیشن: ۴۸۲۹۱۳",
            "رمز یک‌بارمصرف: 04829",
            "کد فعال‌سازی حساب شما 123456 است",
            "كُد تأیيد شما: ٤٨٢٩١٣",
            "Verification code: 482913",
            "Your login code is 482913",
            "OTP: 482913",
            "Your one-time password is AB12C",
            "کد: ۴۸۲۹۱۳",
        )
        for (body in bodies) {
            val result = guard.classify("1313", body)
            assertEquals("Expected OTP HAM for: $body", SmsDecision.HAM, result.decision)
            assertEquals("Expected OTP category for: $body", SmsCategory.OTP, result.category)
            assertTrue("Expected OTP reason for: $body", SmsReason.OTP_DELIVERY in result.reasons)
            assertTrue(result.score <= 5)
            assertTrue(result.confidence >= 90)
        }
    }

    @Test fun trustedBankOtpIsHamNotPromotionalSpam() {
        val result = guard.classify("Bank Melli", "کد تایید تراکنش شما: ۸۸۲۹۱ مبلغ ۲۵۰۰۰۰ تومان")
        assertEquals(SmsDecision.HAM, result.decision)
        assertEquals(SmsCategory.OTP, result.category)
        assertEquals(SenderTrust.TRUSTED, result.senderTrust)
        assertTrue(SmsReason.TRUSTED_SENDER in result.reasons)
    }

    @Test fun nonLoginTrackingAndDiscountCodesAreNotTreatedAsOtp() {
        val tracking = guard.classify("1313", "کد پیگیری سفارش شما: ۱۲۳۴۵۶۷۸")
        assertFalse(SmsCategory.OTP == tracking.category)
        assertFalse(SmsReason.OTP_DELIVERY in tracking.reasons)

        val postal = guard.classify("1313", "کد پستی: ۱۲۳۴۵۶۷۸۹۰")
        assertFalse(SmsReason.OTP_DELIVERY in postal.reasons)

        val discount = guard.classify("1313", "کد تخفیف: 12345")
        assertFalse(SmsReason.OTP_DELIVERY in discount.reasons)
        assertTrue(SmsReason.NON_LOGIN_CODE in discount.reasons)

        val orderCode = guard.classify("1313", "Your order code is 482913")
        assertFalse(SmsReason.OTP_DELIVERY in orderCode.reasons)
    }

    @Test fun otpSolicitationAndCodeRequestsArePhishingSpam() {
        val persian = guard.classify("09350000000", "کد تایید را به این شماره ارسال کنید")
        assertEquals(SmsDecision.SPAM, persian.decision)
        assertEquals(SmsCategory.PHISHING, persian.category)
        assertTrue(SmsReason.OTP_SOLICITATION in persian.reasons)

        val english = guard.classify("09350000000", "Please share your OTP with us to verify the transfer")
        assertEquals(SmsDecision.SPAM, english.decision)
        assertEquals(SmsCategory.PHISHING, english.category)

        val link = guard.classify("09350000000", "برای فعال سازی حساب کد تایید را وارد کنید http://bit.ly/verify")
        assertEquals(SmsDecision.SPAM, link.decision)
        assertEquals(SmsCategory.PHISHING, link.category)
        assertTrue(SmsReason.OTP_SOLICITATION in link.reasons)
        assertTrue(SmsReason.PROMO_LINK !in link.reasons || SmsReason.SHORTENER_URL in link.reasons)
    }

    @Test fun otpDeliveryWarningsDoNotLookLikeSolicitation() {
        val persianWarning = guard.classify("Bank Melli",
            "کد ورود شما: ۱۲۳۴۵. کد را در اختیار دیگران قرار ندهید.")
        assertEquals(SmsDecision.HAM, persianWarning.decision)
        assertEquals(SmsCategory.OTP, persianWarning.category)

        val englishWarning = guard.classify("1313",
            "Verification code: 482913. Never share your code with anyone.")
        assertEquals(SmsDecision.HAM, englishWarning.decision)
        assertEquals(SmsCategory.OTP, englishWarning.category)

        val dontTell = guard.classify("1313",
            "کد تایید شما 1234 است، لطفا آن را به کسی اعلام نکنید")
        assertEquals(SmsDecision.HAM, dontTell.decision)
        assertEquals(SmsCategory.OTP, dontTell.category)

        val mixed = guard.classify("09350000000",
            "کد تایید را به کسی نگویید، برای ادامه کد را به این شماره ارسال کنید")
        assertEquals(SmsDecision.SPAM, mixed.decision)
        assertEquals(SmsCategory.PHISHING, mixed.category)
        assertTrue(SmsReason.OTP_SOLICITATION in mixed.reasons)
    }

    @Test fun discountCodeRequestsAreNotMistakenForOtpSolicitation() {
        val result = guard.classify("09350000000", "کد تخفیف را برای دوستان خود ارسال کنید")
        assertFalse(SmsReason.OTP_SOLICITATION in result.reasons)
        assertFalse(SmsReason.OTP_DELIVERY in result.reasons)
        assertTrue(result.decision != SmsDecision.SPAM)
    }

    @Test fun pharmacyAndOrderMentionsOfCodeDoNotTriggerOtp() {
        val result = guard.classify("09351112233", "سلام، کد رهگیری مرسوله رو داری؟")
        assertFalse(SmsReason.OTP_DELIVERY in result.reasons)
        assertFalse(result.decision == SmsDecision.SPAM)
    }

    // --- Bank / payment / bill / delivery / operator / government -----------

    @Test fun legitimateBankTransactionBalanceAndCardMessagesAreHam() {
        val bank = guard.classify("Bank Melli", "بانک ملی: مبلغ ۲۵۰,۰۰۰ ریال از حساب شما برداشت شد. موجودی: ۱,۲۰۰,۰۰۰ ریال")
        assertEquals(SmsDecision.HAM, bank.decision)
        assertEquals(SmsCategory.BANKING, bank.category)
        assertEquals(SenderTrust.TRUSTED, bank.senderTrust)
        assertTrue(SmsReason.BANK_TRANSACTION in bank.reasons)

        val card = guard.classify("09121234567", "خرید با کارت *1234 مبلغ 250000 تومان انجام شد")
        assertEquals(SmsDecision.HAM, card.decision)
        assertEquals(SmsCategory.BANKING, card.category)

        val cardToCard = guard.classify("Bank Mellat", "کارت به کارت: مبلغ ۱,۵۰۰,۰۰۰ ریال به حساب شما واریز شد")
        assertEquals(SmsDecision.HAM, cardToCard.decision)
        assertEquals(SmsCategory.PAYMENT, cardToCard.category)
        assertTrue(SmsReason.CARD_TO_CARD in cardToCard.reasons)

        val payment = guard.classify("Shaparak", "پرداخت موفق: مبلغ ۱۲۰,۰۰۰ ریال درگاه پرداخت")
        assertEquals(SmsDecision.HAM, payment.decision)
        assertEquals(SmsCategory.PAYMENT, payment.category)

        val english = guard.classify("Bank Parsian", "Payment successful. Amount 2,500,000 IRR debited from your account.")
        assertEquals(SmsDecision.HAM, english.decision)
        assertTrue(english.category == SmsCategory.PAYMENT || english.category == SmsCategory.BANKING)
    }

    @Test fun bankMessagesNeverBecomePromotionalSpamForRoutinePurchases() {
        val result = guard.classify("Bank Saderat",
            "تراکنش خرید اینترنتی: مبلغ 450,000 ریال از کارت 6037****1234 کسر شد. مانده: 9,000,000 ریال")
        assertEquals(SmsDecision.HAM, result.decision)
        assertEquals(SmsCategory.BANKING, result.category)
        assertFalse(SmsReason.PROMO_KEYWORD in result.reasons)
    }

    @Test fun billUtilityAndTaxMessagesAreCategorizedAndHam() {
        val bill = guard.classify("قبض", "قبض برق شما صادر شد. مبلغ قابل پرداخت ۱,۲۰۰,۰۰۰ ریال است")
        assertEquals(SmsDecision.HAM, bill.decision)
        assertEquals(SmsCategory.BILL, bill.category)
        assertTrue(SmsReason.BILL_NOTICE in bill.reasons)

        val tax = guard.classify("Tax", "سازمان امور مالیاتی: مالیات بر ارزش افزوده مبلغ ۵,۰۰۰,۰۰۰ ریال")
        assertEquals(SmsDecision.HAM, tax.decision)
        assertEquals(SmsCategory.BILL, tax.category)

        val unknownUtility = guard.classify("09350000000", "صورتحساب آب و فاضلاب شما: مبلغ ۸۵۰,۰۰۰ ریال")
        assertEquals(SmsDecision.HAM, unknownUtility.decision)
        assertEquals(SmsCategory.BILL, unknownUtility.category)
    }

    @Test fun deliveryParcelMessagesAreHamAndCategorized() {
        val tracked = guard.classify("Tipax", "مرسوله شما با کد رهگیری ۱۲۳۴۵۶۷۸ تحویل داده شد")
        assertEquals(SmsDecision.HAM, tracked.decision)
        assertEquals(SmsCategory.DELIVERY, tracked.category)
        assertTrue(SmsReason.DELIVERY_NOTICE in tracked.reasons)

        val unknown = guard.classify("09350000000", "بسته پستی شما ارسال شد. کد پیگیری 654321")
        assertEquals(SmsDecision.HAM, unknown.decision)
        assertEquals(SmsCategory.DELIVERY, unknown.category)

        val noNotice = guard.classify("09350000000", "سلام، بسته رو گرفتم ممنون")
        assertFalse(noNotice.decision == SmsDecision.SPAM)
    }

    @Test fun operatorMessagesAreHamAndCategorized() {
        val operator = guard.classify("Irancell", "بسته اینترنت ۱۰ گیگ شما فعال شد")
        assertEquals(SmsDecision.HAM, operator.decision)
        assertEquals(SmsCategory.OPERATOR, operator.category)
        assertTrue(SmsReason.OPERATOR_NOTICE in operator.reasons)

        val credit = guard.classify("همراه اول", "اعتبار سیم کارت شما شارژ شد")
        assertEquals(SmsDecision.HAM, credit.decision)
        assertEquals(SmsCategory.OPERATOR, credit.category)

        val report = guard.classify("MCI", "حجم باقی‌مانده بسته ترافیک شما ۲ گیگابایت است")
        assertEquals(SmsDecision.HAM, report.decision)
        assertEquals(SmsCategory.OPERATOR, report.category)
    }

    @Test fun governmentAndEmergencyMessagesAreHamAndCategorized() {
        val police = guard.classify("110", "پلیس راهور: جریمه شما ثبت شد")
        assertEquals(SmsDecision.HAM, police.decision)
        assertEquals(SmsCategory.GOVERNMENT, police.category)

        val subsidy = guard.classify("Subsidy", "یارانه شما واریز شد")
        assertEquals(SmsDecision.HAM, subsidy.decision)
        assertTrue(subsidy.category == SmsCategory.GOVERNMENT || subsidy.category == SmsCategory.BANKING)

        val court = guard.classify("09350000000", "ابلاغیه قضایی برای شما صادر شد، برای مشاهده وارد سامانه ثنا شوید")
        assertFalse(court.decision == SmsDecision.SPAM)
        assertTrue(court.senderTrust == SenderTrust.TRUSTED || court.category == SmsCategory.GOVERNMENT)
    }

    // --- Phishing / smishing ------------------------------------------------

    @Test fun suspiciousTldPlusCredentialRequestIsPhishingSpam() {
        val result = guard.classify("09350000000",
            "حساب شما مسدود شد. برای فعال‌سازی شماره کارت و رمز عبور خود را وارد کنید http://secure-login.invalid/verify")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(SmsReason.SUSPICIOUS_TLD in result.reasons)
        assertTrue(SmsReason.CREDENTIAL_REQUEST in result.reasons)
        assertTrue(SmsReason.PHISHING_URL in result.reasons)
        assertTrue(result.score >= 65)
        assertTrue(result.confidence in 60..99)
    }

    @Test fun shortenerPlusCardDetailsIsPhishingSpam() {
        val result = guard.classify("09350000000",
            "To verify your card, enter your card number and CVV2 at https://bit.ly/3xYz")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(SmsReason.SHORTENER_URL in result.reasons)
        assertTrue(SmsReason.CARD_REQUEST in result.reasons)
    }

    @Test fun rawIpPlusPasswordRequestIsPhishingSpam() {
        val result = guard.classify("09350000000",
            "Please confirm your online password at http://192.168.10.20/login")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(SmsReason.RAW_IP_URL in result.reasons)
        assertTrue(SmsReason.PASSWORD_REQUEST in result.reasons)
    }

    @Test fun fakeParcelWithSuspiciousLinkIsPhishingSpam() {
        val result = guard.classify("09350000000",
            "بسته پستی شما به دلیل نقص آدرس برگشت خورد، برای پیگیری کلیک کنید: http://post-track.invalid/parcel")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(SmsReason.PHISHING_URL in result.reasons)
        assertTrue(SmsReason.ACTION_REQUEST in result.reasons)
    }

    @Test fun suspiciousLinkAloneIsReviewNotSilentlySpam() {
        val result = guard.classify("09350000000", "لطفا این لینک را ببینید http://some.xyz/page")
        assertEquals(SmsDecision.REVIEW, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(result.score in 35..64)
    }

    @Test fun trustedSenderDoesNotSuppressStrongPhishingSignals() {
        val result = guard.classify("Bank Melli",
            "Your account is blocked, confirm card number and password at http://bank-verify.invalid/login")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
        assertTrue(SmsReason.PHISHING_URL in result.reasons)
    }

    @Test fun accountThreatWithLinkIsSpamEvenWithoutCredentialWords() {
        val result = guard.classify("09350000000",
            "حساب شما مسدود خواهد شد، همین حالا کلیک کنید http://pay-update.xyz")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PHISHING, result.category)
    }

    // --- Promotional --------------------------------------------------------

    @Test fun clearPromotionalSpamIsSpamWithPromotionalCategory() {
        val result = guard.classify("09350000000",
            "تخفیف ویژه! ۵۰٪ حراج فقط امروز، همین حالا کلیک کنید http://shop.invalid/deal")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertTrue(result.category == SmsCategory.PROMOTIONAL || result.category == SmsCategory.PHISHING)
        assertTrue(SmsReason.PROMO_KEYWORD in result.reasons)
        assertTrue(SmsReason.PROMO_COMBINATION in result.reasons)
        assertTrue(SmsReason.PROMO_CTA in result.reasons)
        assertTrue(result.score >= 65)
    }

    @Test fun loanPromoWithContactAndUrgencyIsSpamOrReview() {
        val result = guard.classify("09350000000",
            "وام فوری بدون ضامن! سود تضمینی، همین حالا تماس بگیرید ۰۹۱۲۱۲۳۴۵۶۷")
        assertTrue(result.decision == SmsDecision.SPAM || result.decision == SmsDecision.REVIEW)
        assertTrue(result.score >= 35)
        assertTrue(SmsReason.PROMO_KEYWORD in result.reasons)
        assertTrue(SmsReason.PHONE_NUMBER in result.reasons)
    }

    @Test fun singleMildPromoMentionStaysHam() {
        val result = guard.classify("09350000000", "تخفیف ویژه پایان فصل")
        assertEquals(SmsDecision.HAM, result.decision)
        assertTrue(result.category == SmsCategory.PROMOTIONAL || result.category == SmsCategory.UNKNOWN)
        assertTrue(result.score < 35)
    }

    @Test fun greetingAndPersonalConversationStaysHam() {
        val greeting = guard.classify("09350000000", "سلام خوبی؟")
        assertEquals(SmsDecision.HAM, greeting.decision)
        assertEquals(SmsCategory.PERSONAL, greeting.category)
        assertTrue(greeting.score < 35)

        val personal = guard.classify("09350000000", "فردا ساعت ۵ می‌بینمت، یادت باشه")
        assertEquals(SmsDecision.HAM, personal.decision)
        assertFalse(SmsReason.PROMO_KEYWORD in personal.reasons)
    }

    // --- Model / classifier -------------------------------------------------

    @Test fun defaultFeatureClassifierIsConservativeForBenignText() {
        val classifier = SmsFeatureClassifier.default()
        val normalized = SmsGuardText.normalize("سلام خوبی؟ فردا می‌بینمت")
        assertTrue(classifier.predict(normalized) < 25)
    }

    @Test fun linearWeightsParseAndApplyExplicitAndHashedFeatures() {
        val model = SmsLinearModel.parse(
            """
            dimension 64
            bias -1.0
            feature promo 0.8
            bucket 5 2.0
            """.trimIndent()
        )
        assertEquals(-1.0, model.bias, 0.0)
        assertEquals(64, model.dimension)
        assertEquals(0.8, model.featureWeights["promo"]!!, 0.0)
        assertEquals(2.0, model.bucketWeights[5]!!, 0.0)

        val positive = SmsLinearModel.parse("bias 6.0\nfeature promo 1.0")
        val classifier = SmsFeatureClassifier.fromWeights("bias 6.0\nfeature promo 1.0")
        val result = SmsGuard(classifier = classifier).classify("09350000000", "تخفیف ویژه حراج")
        assertEquals(SmsDecision.SPAM, result.decision)
        assertTrue(SmsReason.MODEL_SPAM in result.reasons)
        assertNotNull(result.modelScore)
        assertTrue(result.modelScore!! >= 90)
        assertTrue(positive.predict("تخفیف", emptyList()) >= 90)
    }

    @Test fun linearModelRejectsMalformedWeightsAndAcceptsComments() {
        assertNull(SmsLinearModel.parseOrNull(""))
        assertNull(SmsLinearModel.parseOrNull("unknown 1"))
        assertNull(SmsLinearModel.parseOrNull("dimension 0"))
        assertNull(SmsLinearModel.parseOrNull("dimension 100000"))
        assertNull(SmsLinearModel.parseOrNull("dimension 8\nbucket 8 1.0"))
        assertNull(SmsLinearModel.parseOrNull("bias NaN"))
        assertNull(SmsLinearModel.parseOrNull("bias Infinity"))
        assertNull(SmsLinearModel.parseOrNull("feature bad name 1.0"))
        assertNull(SmsLinearModel.parseOrNull("dimension 8\nbucket -1 1.0"))
        assertNull(SmsLinearModel.parseOrNull("bias"))
        val parsed = SmsLinearModel.parse("# comment\n  # another\nbias 0.5 # inline\nfeature promo 1.5\n")
        assertEquals(0.5, parsed.bias, 0.0)
        assertEquals(1.5, parsed.featureWeights["promo"]!!, 0.0)
    }

    @Test fun featureHashIsDeterministicAcrossCalls() {
        val first = SmsFeatureExtractor.bucketOf("t:hello", 1024)
        val second = SmsFeatureExtractor.bucketOf("t:hello", 1024)
        assertEquals(first, second)
        assertTrue(first in 0..1023)
        assertTrue(SmsFeatureExtractor.bucketOf("t:other", 1024) in 0..1023)
        val vector = SmsFeatureExtractor.extract("سلام hello", emptyList(), dimension = 32)
        assertTrue(vector.hashed.keys.all { it in 0 until 32 })
        assertTrue(vector.explicit.containsKey("promo"))
    }

    @Test fun linkHostRejectsUserInfoSpoofingAndHandlesIpv6() {
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://bankmelli.com@evil.invalid/path"))
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://user:pass@evil.invalid:8080/x"))
        assertEquals("[::1]", SmsGuardText.linkHost("http://[::1]/"))
        assertEquals("[::1]", SmsGuardText.linkHost("http://[::1]:8080/x"))
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://[::1]@evil.invalid/"))
    }

    @Test fun otpWithSuspiciousLinkAndStandardWarningsAreHandled() {
        val phishing = guard.classify("1313", "Verification code 482913 http://bit.ly/x")
        assertFalse(phishing.decision == SmsDecision.HAM)
        assertTrue(SmsReason.PHISHING_URL in phishing.reasons)

        val warning = guard.classify("1313",
            "Your verification code is 482913 and should never be shared with anyone.")
        assertEquals(SmsDecision.HAM, warning.decision)
        assertEquals(SmsCategory.OTP, warning.category)

        val beforeLink = guard.classify("1313", "http://example.com/x کد تایید شما: ۱۲۳۴۵")
        assertTrue(SmsReason.OTP_DELIVERY in beforeLink.reasons)
    }

    @Test fun disablingClassifierStillWorksWithRules() {
        val rulesOnly = SmsGuard(classifier = null)
        val result = rulesOnly.classify("09350000000", "کد تایید شما: ۱۲۳۴۵")
        assertEquals(SmsDecision.HAM, result.decision)
        assertEquals(SmsCategory.OTP, result.category)
        assertNull(result.modelScore)
    }

    // --- Robustness, adversarial and concurrency ----------------------------

    @Test fun emptyBlankAndWhitespaceOnlyInputsAreHam() {
        for (body in listOf("", "   ", "\u200F\u200E", "\u200C", "\n\t\r")) {
            val result = guard.classify("09350000000", body)
            assertEquals(SmsDecision.HAM, result.decision)
            assertEquals(SmsCategory.UNKNOWN, result.category)
            assertEquals(0, result.score)
            assertTrue(result.reasons.isNotEmpty())
            assertEquals("", result.normalizedText)
        }
    }

    @Test fun longMalformedAndEmojiHeavyInputsDoNotCrash() {
        val start = System.nanoTime()
        val long = "تخفیف ویژه! " + "a".repeat(90_000) + " \u0000\u0001"
        val result = guard.classify("09350000000", long)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(result.decision == SmsDecision.HAM || result.decision == SmsDecision.REVIEW ||
            result.decision == SmsDecision.SPAM)
        assertTrue(result.score in 0..100)
        assertTrue(result.confidence in 0..100)
        assertTrue(result.normalizedText.length <= 16_384)
        assertTrue("long input took ${elapsedMs}ms", elapsedMs < 2_000)

        val emoji = guard.classify("09350000000", "🎉🎁🔥 " + "😀".repeat(500))
        assertTrue(emoji.score in 0..100)
        assertEquals(emoji.decision, guard.classify("09350000000", "🎉🎁🔥 " + "😀".repeat(500)).decision)
    }

    @Test fun adversarialHardNegativesStayHam() {
        val cases = listOf(
            "سلام، رمز وای فای خونه رو یادت رفت بگی",
            "کد پستی محل کارم 1234567890 است",
            "قبض گاز پرداخت شد، ممنون",
            "تراکنش ناموفق بود، دوباره تلاش کن",
            "کد تایید را در اپلیکیشن وارد کنید: 482913",
            "Your invoice number is 482913 and total is 2,500,000 IRR",
            "شماره کارت من ****1234 است، پول واریز شد",
            "Please call me at 09121234567 when you arrive",
            "بسته اینترنت شبانه‌ام تمام شد",
        )
        for (body in cases) {
            val result = guard.classify("09350000000", body)
            assertFalse("False spam for: $body", result.decision == SmsDecision.SPAM)
        }
    }

    @Test fun classificationIsThreadSafeAndFast() {
        val samples = listOf(
            Triple("Bank Melli", "موجودی حساب شما ۱۰۰۰۰۰ ریال است", SmsDecision.HAM),
            Triple("09350000000", "کد تایید شما: ۱۲۳۴۵", SmsDecision.HAM),
            Triple("09350000000", "کارت خود را با CVV2 در http://evil.invalid وارد کنید", SmsDecision.SPAM),
            Triple("09350000000", "تخفیف ویژه ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/x", SmsDecision.SPAM),
            Triple("09350000000", "سلام خوبی؟", SmsDecision.HAM),
        )
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = List(8) { index ->
                Callable {
                    var mismatches = 0
                    repeat(250) { iteration ->
                        val (sender, body, expected) = samples[(index + iteration) % samples.size]
                        val result = guard.classify(sender, body)
                        if (result.decision != expected) mismatches++
                    }
                    mismatches
                }
            }
            val start = System.nanoTime()
            val results = pool.invokeAll(tasks, 30, TimeUnit.SECONDS).map { it.get() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(results.all { it == 0 })
            assertTrue("parallel classification took ${elapsedMs}ms", elapsedMs < 5_000)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun resultScoreConfidenceAndReasonsAreAlwaysBoundedAndDeterministic() {
        val bodies = listOf(
            "", "سلام", "کد ورود: ۱۲۳۴۵", "وام فوری http://bit.ly/a",
            "کد تایید را ارسال کنید http://evil.invalid", "قبض برق ۱۲۳۴۵۶ ریال",
        )
        for (body in bodies) {
            val first = guard.classify("09350000000", body)
            val second = guard.classify("09350000000", body)
            assertEquals(first, second)
            assertTrue(first.score in 0..100)
            assertTrue(first.confidence in 0..100)
            assertTrue(first.reasons.isNotEmpty())
            assertEquals(first.reasons.size, first.reasons.distinct().size)
            assertEquals(first.normalizedText, SmsGuardText.normalize(body))
        }
    }
}
