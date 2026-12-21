package app.ezcall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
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

    @Test fun normalizationStripsBidiControlsSoftHyphensAndVariationSelectors() {
        assertEquals("کد تایید شما", SmsGuardText.normalize("کد\u202E تایید\u202C شما"))
        assertEquals("bit.ly/abc", SmsGuardText.normalize("bit\u00AD.ly\uFE0F/abc"))
        assertEquals("http://evil.invalid/x", SmsGuardText.normalize("http://evil.invalid\u202E/x"))
        val otp = guard.classify("1313", "کد\u202E تایید شما: \u202D۱۲۳۴۵\u202C")
        assertEquals(SmsDecision.HAM, otp.decision)
        assertEquals(SmsCategory.OTP, otp.category)
        assertTrue(SmsReason.OTP_DELIVERY in otp.reasons)
        val link = guard.classify("09350000000", "کلیک کنید http://bit\u00AD.ly\u202E/abc")
        assertEquals(listOf("http://bit.ly/abc"), link.links)
        assertEquals(SmsDecision.REVIEW, link.decision)
        assertEquals(SmsCategory.PHISHING, link.category)
    }

    @Test fun normalizationRespectsMaximumLengthWithoutThrowing() {
        val normalized = SmsGuardText.normalize("a".repeat(100_000), maxChars = 120)
        assertEquals(120, normalized.length)
        assertEquals("", SmsGuardText.normalize("x", maxChars = 0))
        assertEquals("", SmsGuardText.normalize("x", maxChars = -5))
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

    @Test fun extractsAttachedPersianLinksAndPreservesBalancedParentheses() {
        val attached = SmsGuardText.extractLinks(
            "لطفاhttps://Example.com/path(foo) و سایتwww.shop.test/a و بدhttps://bad.invalid/x،"
        )
        assertEquals(
            listOf("https://example.com/path(foo)", "www.shop.test/a", "https://bad.invalid/x"),
            attached
        )
        val punctuation = SmsGuardText.extractLinks("See (https://example.com/a) and https://example.com/b)")
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), punctuation)
        val bare = SmsGuardText.extractLinks("سایتevil.invalid/path ببین")
        assertEquals(listOf("evil.invalid/path"), bare)
    }

    @Test fun linkHostUsesLastUserinfoAndBracketedIpv6BeforePortSplit() {
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://safe.example@evil.invalid/x"))
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://user:pass@evil.invalid:8080/x"))
        assertEquals("[::1]", SmsGuardText.linkHost("http://[::1]:8080/x"))
        assertEquals("[2001:db8::1]", SmsGuardText.linkHost("http://user@[2001:db8::1]:443/x"))
        assertEquals("example.com", SmsGuardText.linkHost("https://www.example.com:443/a"))
        val ipv6 = SmsGuardLinks.analyze(listOf("http://[::1]:8080/login"))
        assertTrue(ipv6.rawIps.contains("[::1]"))
        val decoy = SmsGuardLinks.analyze(listOf("http://safe.example@evil.invalid/x"))
        assertTrue(decoy.suspiciousTld.contains("evil.invalid"))
    }

    @Test fun linkHostTreatsBackslashAsAuthorityEndAndRejectsMalformedBrackets() {
        assertEquals("evil.invalid", SmsGuardText.linkHost("http://evil.invalid\\@safe.com/x"))
        assertEquals("safe.com", SmsGuardText.linkHost("https://safe.com\\@evil.invalid/x"))
        val decoy = SmsGuardLinks.analyze(listOf("http://evil.invalid\\@safe.com/x"))
        assertTrue(decoy.suspiciousTld.contains("evil.invalid"))
        assertEquals("", SmsGuardText.linkHost("http://[::1/x"))
        assertEquals("", SmsGuardText.linkHost("http://[]/x"))
        assertEquals("", SmsGuardText.linkHost("http://[::1]evil.invalid/x"))
        assertEquals("", SmsGuardText.linkHost("http://[::1]:abc/x"))
        assertEquals("", SmsGuardText.linkHost("http://evil.invalid]/x"))
        assertEquals("[::1]", SmsGuardText.linkHost("http://[::1]:8080/x"))
    }

    @Test fun extractsBareLinksWithSuspiciousTldsAndShorteners() {
        assertEquals(listOf("evil.party"), SmsGuardText.extractLinks("کلیک evil.party"))
        assertEquals(listOf("track.racing/download"), SmsGuardText.extractLinks("سفارش track.racing/download"))
        assertEquals(listOf("rb.gy/abc"), SmsGuardText.extractLinks("link rb.gy/abc"))
        assertEquals(listOf("shorturl.at/xyz"), SmsGuardText.extractLinks("shorturl.at/xyz"))
        assertEquals(listOf("bc.vc/q"), SmsGuardText.extractLinks("برو به bc.vc/q"))
        val suspicious = SmsGuardLinks.analyze(SmsGuardText.extractLinks("کلیک evil.party"))
        assertTrue(suspicious.suspiciousTld.contains("evil.party"))
        val shortener = SmsGuardLinks.analyze(SmsGuardText.extractLinks("rb.gy/abc"))
        assertTrue(shortener.shorteners.contains("rb.gy"))
    }

    @Test(timeout = 5_000)
    fun trailingParenthesisTrimIsLinearAndPreservesBalancedClosers() {
        val huge = "https://example.com/" + ")".repeat(50_000)
        assertEquals(listOf("https://example.com/"), SmsGuardText.extractLinks(huge))
        assertEquals(listOf("https://example.com/(a)"), SmsGuardText.extractLinks("https://example.com/(a))"))
        assertEquals(listOf("https://example.com/a"), SmsGuardText.extractLinks("https://example.com/a)))"))
        assertEquals(listOf("https://example.com/path(foo)"),
            SmsGuardText.extractLinks("https://example.com/path(foo)"))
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

    @Test fun allowlistNumbersAndPrefixesMatchIranianNumberForms() {
        val entry = TrustedSenderEntry(
            id = "test-mobile",
            label = "Test Mobile",
            category = SmsCategory.BANKING,
            aliases = setOf("testbank"),
            numbers = setOf("+989121234567"),
            prefixes = setOf("+98912999"),
        )
        val index = SmsSenderAllowlistIndex(listOf(entry))
        for (form in listOf(
            "09121234567", "+989121234567", "+98 912 123 4567", "00989121234567",
            "989121234567", "۰۹۱۲۱۲۳۴۵۶۷", "٠٠٩٨٩١٢١٢٣٤٥٦٧", "۰۹۱۲ ۱۲۳ ۴۵۶۷",
        )) {
            assertEquals("Expected match for $form", entry, index.lookup(form))
        }
        for (form in listOf("09129991234", "00989129991234", "۰۹۱۲۹۹۹۱۲۳۴", "+989129991234")) {
            assertEquals("Expected prefix match for $form", entry, index.lookup(form))
        }
        assertNull(index.lookup("09121234568"))
        assertNull(index.lookup("0912999123"))
        assertEquals("gov-emergency", SmsSenderAllowlist.lookup("۱۱۰")?.id)
        assertEquals("gov-emergency", SmsSenderAllowlist.lookup("١١٥")?.id)
    }

    @Test fun invalidGuardConfigAndFeatureDimensionsAreRejectedAtConstruction() {
        val invalidConfigs = listOf<() -> Unit>(
            { SmsGuardConfig(maxAnalysisChars = -1) },
            { SmsGuardConfig(maxTokens = -1) },
            { SmsGuardConfig(spamThreshold = 101) },
            { SmsGuardConfig(reviewThreshold = -1) },
            { SmsGuardConfig(spamThreshold = 30, reviewThreshold = 40) },
            { SmsGuardConfig(trustedDiscount = -1) },
            { SmsGuardConfig(trustedDiscount = 101) },
        )
        for (create in invalidConfigs) {
            val failure = runCatching(create).exceptionOrNull()
            assertTrue("Expected IllegalArgumentException but got $failure", failure is IllegalArgumentException)
        }
        assertTrue(runCatching { SmsFeatureExtractor.extract("hello", emptyList(), dimension = 0) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { SmsFeatureExtractor.extract("hello", emptyList(), dimension = -1) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { SmsFeatureExtractor.bucketOf("x", 0) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { SmsLinearModel(dimension = 0) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { SmsLinearModel(bias = Double.NaN) }
            .exceptionOrNull() is IllegalArgumentException)
        val safe = SmsGuard(config = SmsGuardConfig(maxAnalysisChars = 0, maxTokens = 0))
            .classify("09350000000", "hello")
        assertEquals(SmsDecision.HAM, safe.decision)
        assertTrue(SmsReason.TRUNCATED_INPUT in safe.reasons)
        assertEquals("", safe.normalizedText)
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

    @Test fun mutablePolicyReplaceIsSynchronizedWithConcurrentMutations() {
        val store = MutableSmsGuardPolicyStore()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val blackKeys = List(8) { worker ->
                List(100) { index -> "0912" + (worker * 100 + index).toString().padStart(7, '0') }
            }
            val whiteKeys = List(8) { worker ->
                List(100) { index -> "0935" + (worker * 100 + index).toString().padStart(7, '0') }
            }
            val addTasks = blackKeys.map { keys -> Callable { keys.forEach(store::blacklist) } } +
                whiteKeys.map { keys -> Callable { keys.forEach(store::whitelist) } }
            pool.invokeAll(addTasks, 30, TimeUnit.SECONDS).forEach { it.get() }
            for (keys in blackKeys) for (key in keys) {
                assertTrue("Lost blacklist add for $key", store.isBlacklisted(SmsGuardText.normalizeSender(key)))
            }
            for (keys in whiteKeys) for (key in keys) {
                assertTrue("Lost whitelist add for $key", store.isWhitelisted(SmsGuardText.normalizeSender(key)))
            }

            val removeTasks = blackKeys.map { keys ->
                Callable { keys.filterIndexed { index, _ -> index % 2 == 0 }.forEach(store::removeBlacklist) }
            } + whiteKeys.map { keys ->
                Callable { keys.filterIndexed { index, _ -> index % 2 == 1 }.forEach(store::removeWhitelist) }
            }
            pool.invokeAll(removeTasks, 30, TimeUnit.SECONDS).forEach { it.get() }
            for (keys in blackKeys) for ((index, key) in keys.withIndex()) {
                assertEquals("Lost blacklist remove for $key",
                    index % 2 != 0, store.isBlacklisted(SmsGuardText.normalizeSender(key)))
            }
            for (keys in whiteKeys) for ((index, key) in keys.withIndex()) {
                assertEquals("Lost whitelist remove for $key",
                    index % 2 == 0, store.isWhitelisted(SmsGuardText.normalizeSender(key)))
            }

            val stableBlack = "09127777777"
            val stableWhite = "09357777777"
            val transientBlack = "09126666666"
            val transientWhite = "09356666666"
            val mixedTasks = listOf(
                Callable { repeat(400) { store.replace(listOf(stableBlack), listOf(stableWhite)) } },
                Callable { repeat(400) { store.replace(emptyList(), listOf("+989351234567")) } },
                Callable { repeat(400) {
                    store.blacklist(transientBlack); store.removeBlacklist(transientBlack)
                } },
                Callable { repeat(400) {
                    store.whitelist("۰۹۳۵۶۶۶۶۶۶۶"); store.removeWhitelist(transientWhite)
                } },
            )
            pool.invokeAll(mixedTasks, 30, TimeUnit.SECONDS).forEach { it.get() }
            val normalizedStableBlack = SmsGuardText.normalizeSender(stableBlack)
            val normalizedStableWhite = SmsGuardText.normalizeSender(stableWhite)
            val normalizedTransientBlack = SmsGuardText.normalizeSender(transientBlack)
            val normalizedTransientWhite = SmsGuardText.normalizeSender(transientWhite)
            val normalizedHelpWhite = SmsGuardText.normalizeSender("09351234567")
            assertFalse("Transient blacklist leaked after mixed phase",
                store.isBlacklisted(normalizedTransientBlack))
            assertFalse("Transient whitelist leaked after mixed phase",
                store.isWhitelisted(normalizedTransientWhite))
            for (keys in blackKeys) for ((index, key) in keys.withIndex()) {
                if (index % 2 != 0) {
                    assertFalse("Old blacklist entry survived replace",
                        store.isBlacklisted(SmsGuardText.normalizeSender(key)))
                }
            }
            for (keys in whiteKeys) for ((index, key) in keys.withIndex()) {
                if (index % 2 == 0) {
                    assertFalse("Old whitelist entry survived replace",
                        store.isWhitelisted(SmsGuardText.normalizeSender(key)))
                }
            }
            val replaySnapshot = store.isBlacklisted(normalizedStableBlack) &&
                store.isWhitelisted(normalizedStableWhite) &&
                !store.isWhitelisted(normalizedHelpWhite) &&
                !store.isWhitelisted(normalizedStableBlack) &&
                !store.isBlacklisted(normalizedStableWhite) &&
                !store.isBlacklisted(normalizedHelpWhite)
            val helpSnapshot = !store.isBlacklisted(normalizedStableBlack) &&
                !store.isWhitelisted(normalizedStableWhite) &&
                store.isWhitelisted(normalizedHelpWhite) &&
                !store.isWhitelisted(normalizedStableBlack) &&
                !store.isBlacklisted(normalizedStableWhite) &&
                !store.isBlacklisted(normalizedHelpWhite)
            assertTrue("Mixed-phase policy must equal one atomic replace snapshot",
                replaySnapshot || helpSnapshot)
            assertFalse("Mixed-phase policy mixed replace snapshots",
                replaySnapshot && helpSnapshot)

            store.replace(listOf(stableBlack), listOf(stableWhite))
            assertTrue(store.isBlacklisted(normalizedStableBlack))
            assertTrue(store.isWhitelisted(normalizedStableWhite))
            assertFalse(store.isWhitelisted(normalizedHelpWhite))
            store.replace(emptyList(), listOf("09351234567"))
            assertTrue(store.isWhitelisted(normalizedHelpWhite))
            assertFalse(store.isBlacklisted(normalizedStableBlack))
            assertFalse(store.isWhitelisted(normalizedStableWhite))
        } finally {
            pool.shutdownNow()
        }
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
        assertTrue(SmsReason.SHORTENER_URL in link.reasons)
        assertTrue(SmsReason.PHISHING_URL in link.reasons)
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

    @Test fun promoAndCtaSignalsBlockOtpEarlyReturn() {
        val promo = guard.classify("09350000000",
            "تخفیف ویژه ۵۰٪ حراج کد 12345 فقط امروز کلیک کنید http://shop.invalid/deal")
        assertEquals(SmsDecision.SPAM, promo.decision)
        assertEquals(SmsCategory.PHISHING, promo.category)
        assertFalse(SmsReason.OTP_DELIVERY in promo.reasons)
        assertTrue(SmsReason.PROMO_KEYWORD in promo.reasons)

        val promoCode = guard.classify("1313", "Promo code: 12345")
        assertEquals(SmsDecision.HAM, promoCode.decision)
        assertEquals(SmsCategory.PROMOTIONAL, promoCode.category)
        assertFalse(SmsReason.OTP_DELIVERY in promoCode.reasons)

        for (body in listOf("Use code 12345", "کد 12345", "رمز 12345", "password 12345")) {
            val result = guard.classify("1313", body)
            assertFalse("Unexpected OTP delivery for $body", SmsReason.OTP_DELIVERY in result.reasons)
            assertFalse("Unexpected OTP category for $body", result.category == SmsCategory.OTP)
        }
    }

    @Test fun suspiciousOtpLabelledMessagesAreReviewUnlessTrusted() {
        val untrusted = guard.classify("09350000000",
            "Verification code: 12345 click here http://evil.invalid/verify")
        assertEquals(SmsDecision.REVIEW, untrusted.decision)
        assertEquals(SmsCategory.PHISHING, untrusted.category)
        assertFalse(SmsReason.OTP_DELIVERY in untrusted.reasons)
        assertFalse(untrusted.isSpam)

        val trusted = guard.classify("Bank Melli",
            "کد تایید شما: 12345 است. کد را وارد کنید http://bit.ly/abc")
        assertEquals(SmsDecision.HAM, trusted.decision)
        assertEquals(SmsCategory.OTP, trusted.category)
        assertTrue(SmsReason.OTP_DELIVERY in trusted.reasons)
    }

    @Test fun deliveredOtpWithSuspiciousLinkAndActionIsNotPhishingSpam() {
        val untrusted = guard.classify("09350000000",
            "کد تایید شما: 12345 است. کد را وارد کنید http://bit.ly/abc")
        assertEquals(SmsDecision.REVIEW, untrusted.decision)
        assertEquals(SmsCategory.PHISHING, untrusted.category)
        assertFalse(SmsReason.OTP_DELIVERY in untrusted.reasons)
        assertFalse(untrusted.isSpam)

        val suspiciousTld = guard.classify("09350000000",
            "Verification code: 12345. Enter it at http://verify.invalid/login")
        assertEquals(SmsDecision.REVIEW, suspiciousTld.decision)
        assertFalse(suspiciousTld.isSpam)

        val warningOnly = guard.classify("09350000000",
            "Never share your code with anyone. Enter it at http://bit.ly/verify")
        assertEquals(SmsDecision.REVIEW, warningOnly.decision)
        assertFalse(SmsReason.OTP_SOLICITATION in warningOnly.reasons)
        assertFalse(warningOnly.isSpam)

        val trustedClick = guard.classify("Bank Melli",
            "کد تایید شما: 12345. برای ادامه کلیک کنید http://bit.ly/verify")
        assertEquals(SmsDecision.HAM, trustedClick.decision)
        assertEquals(SmsCategory.OTP, trustedClick.category)
        assertTrue(SmsReason.OTP_DELIVERY in trustedClick.reasons)
        assertFalse(trustedClick.isSpam)

        val activationPhrase = guard.classify("09350000000",
            "کد تایید فعال سازی حساب: 12345. برای ادامه کلیک کنید http://bit.ly/verify")
        assertEquals(SmsDecision.REVIEW, activationPhrase.decision)
        assertEquals(SmsCategory.PHISHING, activationPhrase.category)
        assertFalse(activationPhrase.isSpam)
    }

    @Test fun otpSolicitationIgnoresOptOutAndReadFromMessageCommands() {
        val negatives = listOf(
            "OTP 12345 reply STOP to opt out",
            "Code: 12345, reply STOP",
            "Your code is 12345. Reply STOP to opt out.",
            "کد را از پیامک بخوانید",
            "کد را از پیامک‌تان بخوانید",
            "کد را از پیامک شما بخوانید",
            "کد را از پیامک خود بخوانید",
            "کد را از پیامک‌های خود بخوانید",
            "کد را از این پیامک بخوانید",
            "کد تایید شما 12345 است. کد را از پیامک بخوانید",
            "کد تایید شما: 12345 است. کد را از پیامک خود بخوانید",
            "کد تایید شما: 12345 است. کد را از پیامک‌تان بخوانید",
        )
        for (body in negatives) {
            val result = guard.classify("09350000000", body)
            assertFalse("Unexpected solicitation for $body", SmsReason.OTP_SOLICITATION in result.reasons)
            assertFalse("Unexpected SPAM for $body", result.decision == SmsDecision.SPAM)
        }
        val optOut = guard.classify("09350000000", "OTP 12345 reply STOP to opt out")
        assertEquals(SmsDecision.HAM, optOut.decision)
        assertEquals(SmsCategory.OTP, optOut.category)
        assertFalse(SmsReason.OTP_SOLICITATION in optOut.reasons)
        val readFromMessage = guard.classify("09350000000",
            "کد تایید شما: 12345 است. کد را از پیامک خود بخوانید")
        assertEquals(SmsDecision.HAM, readFromMessage.decision)
        assertEquals(SmsCategory.OTP, readFromMessage.category)
        assertFalse(SmsReason.OTP_SOLICITATION in readFromMessage.reasons)
        val readAloud = guard.classify("09350000000", "کد را برای من بخوانید")
        assertTrue("Expected solicitation for read-aloud request",
            SmsReason.OTP_SOLICITATION in readAloud.reasons)
    }

    @Test fun codeFirstEnglishOtpSolicitationsArePhishingSpam() {
        val positives = listOf(
            "Code: 12345 send it to me",
            "OTP 12345 please send to me",
            "The code is 12345, send it to me",
            "OTP send",
        )
        for (body in positives) {
            val result = guard.classify("09350000000", body)
            assertTrue("Expected solicitation for $body", SmsReason.OTP_SOLICITATION in result.reasons)
            assertEquals("Expected SPAM for $body", SmsDecision.SPAM, result.decision)
            assertEquals("Expected PHISHING for $body", SmsCategory.PHISHING, result.category)
        }
        val warning = guard.classify("09350000000", "Code: 12345, do not share it")
        assertFalse(SmsReason.OTP_SOLICITATION in warning.reasons)
        val future = guard.classify("09350000000", "Your code is 12345, we will send it later")
        assertFalse(SmsReason.OTP_SOLICITATION in future.reasons)
    }

    @Test fun optOutStrippingDoesNotHideFollowingSolicitation() {
        val positives = listOf(
            "Reply STOP, کد را ارسال کنید",
            "Reply STOP کد را ارسال کنید",
            "Reply STOP to opt out, کد را ارسال کنید",
            "Reply STOP. کد را ارسال کنید",
            "کد را ارسال کنید، Reply STOP to opt out",
            "کد را ارسال کنید. Reply STOP",
            "Reply STOP, OTP 12345 send it to me",
        )
        for (body in positives) {
            val result = guard.classify("09350000000", body)
            assertTrue("Expected solicitation for $body", SmsReason.OTP_SOLICITATION in result.reasons)
            assertEquals("Expected SPAM for $body", SmsDecision.SPAM, result.decision)
            assertEquals("Expected PHISHING for $body", SmsCategory.PHISHING, result.category)
        }
    }

    @Test fun urgencyDoesNotInvalidateDeliveredOtpProtection() {
        val noLinkPersian = guard.classify("09350000000",
            "کد تایید شما: 12345 است. این کد فوری است و امروز expires می‌شود")
        assertEquals(SmsDecision.HAM, noLinkPersian.decision)
        assertEquals(SmsCategory.OTP, noLinkPersian.category)
        assertTrue(SmsReason.OTP_DELIVERY in noLinkPersian.reasons)

        val noLinkEnglish = guard.classify("1313",
            "Your verification code is 482913. This code expires in 10 minutes.")
        assertEquals(SmsDecision.HAM, noLinkEnglish.decision)
        assertEquals(SmsCategory.OTP, noLinkEnglish.category)
        assertTrue(SmsReason.OTP_DELIVERY in noLinkEnglish.reasons)

        val trusted = guard.classify("Bank Melli",
            "کد ورود شما: 12345 فوری. برای ادامه کلیک کنید http://bit.ly/verify expires soon")
        assertEquals(SmsDecision.HAM, trusted.decision)
        assertEquals(SmsCategory.OTP, trusted.category)
        assertTrue(SmsReason.OTP_DELIVERY in trusted.reasons)

        val untrustedBodies = listOf(
            "کد تایید شما: 12345 است. برای ادامه کلیک کنید http://verify.invalid/login expires in 5 minutes",
            "کد ورود شما 12345 فوری است. برای ادامه کلیک کنید http://bit.ly/verify",
            "Verification code: 12345 expires soon. click here http://bit.ly/verify",
        )
        for (body in untrustedBodies) {
            val untrusted = guard.classify("09350000000", body)
            assertEquals("Expected REVIEW for: $body", SmsDecision.REVIEW, untrusted.decision)
            assertFalse("Unexpected SPAM for: $body", untrusted.isSpam)
            assertTrue("Expected OTP delivery core for: $body", untrusted.score <= 64)
        }
    }

    @Test fun otpSolicitationRequiresImperativeOrRequestContext() {
        val negatives = listOf(
            "I will send you the code",
            "We will send the verification code shortly",
            "I'll send the code later",
            "کد را برای شما ارسال کنم",
            "کد را بفرستم",
            "کد را اعلام کنم",
        )
        for (body in negatives) {
            val result = guard.classify("09350000000", body)
            assertFalse("Unexpected solicitation for $body", SmsReason.OTP_SOLICITATION in result.reasons)
            assertEquals("Expected HAM for $body", SmsDecision.HAM, result.decision)
        }
        val positives = listOf(
            "Send me the code",
            "Please share your OTP with us",
            "Can you send me the verification code?",
            "کد تایید را ارسال کن",
            "کد را بفرست",
            "کد تایید را به این شماره ارسال کنید",
        )
        for (body in positives) {
            val result = guard.classify("09350000000", body)
            assertTrue("Expected solicitation for $body", SmsReason.OTP_SOLICITATION in result.reasons)
            assertEquals("Expected SPAM for $body", SmsDecision.SPAM, result.decision)
            assertEquals("Expected PHISHING for $body", SmsCategory.PHISHING, result.category)
        }
    }

    @Test fun otpDetectionUsesOriginalIndicesAfterLongUrlsAndManyTokens() {
        val longUrl = "https://example.com/" + "a".repeat(240)
        val afterUrl = guard.classify("1313", "$longUrl کد تایید شما: 12345")
        assertEquals(SmsDecision.HAM, afterUrl.decision)
        assertEquals(SmsCategory.OTP, afterUrl.category)
        assertTrue(SmsReason.OTP_DELIVERY in afterUrl.reasons)

        val manyTokens = "a1b2 ".repeat(2_000) + "کد تایید شما: 54321"
        val many = guard.classify("1313", manyTokens)
        assertEquals(SmsDecision.HAM, many.decision)
        assertEquals(SmsCategory.OTP, many.category)
        assertTrue(SmsReason.OTP_DELIVERY in many.reasons)

        val linkCode = guard.classify("1313", "http://example.com/123456 کد تایید شما: 654321")
        assertEquals(SmsDecision.HAM, linkCode.decision)
        assertEquals(SmsCategory.OTP, linkCode.category)
        assertTrue(SmsReason.OTP_DELIVERY in linkCode.reasons)
    }

    @Test fun discountCodeRequestsAreNotMistakenForOtpSolicitation() {
        val result = guard.classify("09350000000", "کد تخفیف را برای دوستان خود ارسال کنید")
        assertFalse(SmsReason.OTP_SOLICITATION in result.reasons)
        assertFalse(SmsReason.OTP_DELIVERY in result.reasons)
        assertEquals(SmsDecision.HAM, result.decision)
        assertEquals(SmsCategory.PROMOTIONAL, result.category)
    }

    @Test fun pharmacyAndOrderMentionsOfCodeDoNotTriggerOtp() {
        val result = guard.classify("09351112233", "سلام، کد رهگیری مرسوله رو داری؟")
        assertFalse(SmsReason.OTP_DELIVERY in result.reasons)
        assertEquals(SmsDecision.HAM, result.decision)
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
        assertEquals(SmsDecision.HAM, noNotice.decision)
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
        assertEquals(SmsDecision.HAM, court.decision)
        assertEquals(SmsCategory.GOVERNMENT, court.category)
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

    @Test fun serviceDiscountDoesNotHideSuspiciousShortenerLinks() {
        val cases = listOf(
            "بسته پستی شما ارسال شد، برای پیگیری http://bit.ly/abc",
            "قبض برق شما صادر شد، مبلغ 120000 ریال http://bit.ly/abc",
            "تراکنش واریز 250000 تومان به حساب شما انجام شد http://bit.ly/abc",
            "Your parcel delivery failed, track it at http://bit.ly/abc",
            "Your bill invoice amount 120000 IRR http://bit.ly/abc",
            "Bank transaction: deposit 250000 IRR to your account http://bit.ly/abc",
        )
        for (body in cases) {
            val result = guard.classify("09350000000", body)
            assertTrue("Service message with shortener must not be HAM: $body -> ${result.decision} (${result.score})",
                result.decision == SmsDecision.REVIEW || result.decision == SmsDecision.SPAM)
            assertFalse("Unexpected HAM for: $body", result.isHam)
        }
    }

    @Test fun trustedServiceShortenerWithCtaIsNotSignificantPhishing() {
        val trusted = guard.classify("Irancell",
            "بسته اینترنت شما فعال شد، برای جزئیات کلیک کنید http://bit.ly/abc")
        assertEquals(SmsDecision.HAM, trusted.decision)
        assertTrue(SmsReason.TRUSTED_SENDER in trusted.reasons)

        val untrusted = guard.classify("09350000000",
            "بسته اینترنت شما فعال شد، برای جزئیات کلیک کنید http://bit.ly/abc")
        assertEquals(SmsDecision.REVIEW, untrusted.decision)
        assertEquals(SmsCategory.PHISHING, untrusted.category)
        assertFalse(untrusted.isSpam)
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
        assertEquals(SmsDecision.SPAM, result.decision)
        assertEquals(SmsCategory.PROMOTIONAL, result.category)
        assertTrue(result.score >= 65)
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

    @Test fun weightsParserNormalizesDirectivesAndFeatureNamesWithRootLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val model = SmsLinearModel.parse(
                "DIMENSION 32\nBIAS -1\nFEATURE PROMO 0.8\nBUCKET 5 2.0\n"
            )
            assertEquals(32, model.dimension)
            assertEquals(-1.0, model.bias, 0.0)
            assertEquals(0.8, model.featureWeights["promo"]!!, 0.0)
            assertEquals(2.0, model.bucketWeights[5]!!, 0.0)
            val mixed = SmsLinearModel.parse("Feature PrOmO 1.0")
            assertEquals(1.0, mixed.featureWeights["promo"]!!, 0.0)
            val vector = SmsFeatureExtractor.extract("تخفیف ویژه", emptyList(), dimension = 32)
            assertTrue(model.probability(vector) > 0.0)
        } finally {
            Locale.setDefault(previous)
        }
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
        val long = "تخفیف ویژه! " + "a".repeat(90_000) + " \u0000\u0001"
        val result = guard.classify("09350000000", long)
        assertEquals(SmsDecision.HAM, result.decision)
        assertTrue(result.score in 0..100)
        assertTrue(result.confidence in 0..100)
        assertTrue(result.normalizedText.length <= 16_384)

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
            assertEquals("Unexpected decision for: $body", SmsDecision.HAM, result.decision)
        }
    }

    @Test fun classificationIsThreadSafeAndDeterministic() {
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
            val results = pool.invokeAll(tasks, 30, TimeUnit.SECONDS).map { it.get() }
            assertTrue(results.all { it == 0 })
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
