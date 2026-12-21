package app.ezcall.receiver

import app.ezcall.android.SmsCategory
import app.ezcall.android.SmsDecision
import app.ezcall.android.SmsGuardText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsGuardReceiverTest {
    private fun classified(
        id: String = "m1",
        address: String = "09350000000",
        body: String = "تخفیف ویژه! ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/deal",
        direction: String = "in",
        decision: String? = "SPAM",
        category: String? = "PROMOTIONAL",
    ) = ReceivedSms(id, address, body, 1000L, direction, guardDecision = decision,
        guardCategory = category, guardScore = 80, guardReasons = "promo_keyword,promo_cta")

    @Test fun classifyIncomingStoresDecisionOnlyForIncomingUnclassifiedMessages() {
        val local = SmsLocal()
        val incoming = ReceivedSms("m1", "09350000000",
            "تخفیف ویژه! ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/deal", 1000L, "in")
        val result = ReceiverSmsGuard.classifyIncoming(incoming, local)
        assertEquals("SPAM", result.guardDecision)
        assertTrue(result.guardCategory == "PROMOTIONAL" || result.guardCategory == "PHISHING")
        assertNotNull(result.guardScore)
        assertTrue(result.guardScore!! in 0..100)
        assertNotNull(result.guardReasons)

        val otp = ReceiverSmsGuard.classifyIncoming(
            ReceivedSms("m2", "1313", "کد تایید شما: ۱۲۳۴۵", 1000L, "in"), local)
        assertEquals(SmsDecision.HAM.name, otp.guardDecision)
        assertEquals(SmsCategory.OTP.name, otp.guardCategory)

        val outgoing = ReceivedSms("m3", "09350000000", "تخفیف ویژه حراج", 1000L, "out")
        assertEquals(outgoing, ReceiverSmsGuard.classifyIncoming(outgoing, local))

        val already = incoming.copy(guardDecision = "REVIEW", guardCategory = "UNKNOWN", guardScore = 40,
            guardReasons = "review_borderline")
        assertEquals(already, ReceiverSmsGuard.classifyIncoming(already, local))
    }

    @Test fun classifyIncomingUsesLocalBlacklistAndWhitelistPrecedence() {
        val spamBody = "تخفیف ویژه! ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/deal"
        val blacklisted = SmsLocal(guardBlacklist = setOf("+989121234567"), guardWhitelist = setOf("+989121234567"))
        val blocked = ReceiverSmsGuard.classifyIncoming(
            ReceivedSms("m1", "۰۹۱۲۱۲۳۴۵۶۷", "کد تایید شما: ۱۲۳۴۵", 1000L, "in"), blacklisted)
        assertEquals("SPAM", blocked.guardDecision)
        assertEquals("blacklisted_sender", blocked.guardReasons)

        val whitelisted = SmsLocal(guardWhitelist = setOf("+989121234567"))
        val allowed = ReceiverSmsGuard.classifyIncoming(
            ReceivedSms("m2", "09121234567", spamBody, 1000L, "in"), whitelisted)
        assertEquals("HAM", allowed.guardDecision)
        assertTrue(allowed.guardReasons?.contains("whitelisted_sender") == true)
    }

    @Test fun quarantineHelperRespectsBlacklistOverWhitelistAndManualMoveToInbox() {
        val sms = classified()
        assertTrue(SmsLocal().isGuardSpam(sms))
        assertFalse(SmsLocal(guardAllowed = setOf(sms.id)).isGuardSpam(sms))
        val normalizedSender = SmsGuardText.normalizeSender("09350000000")
        assertFalse(SmsLocal(guardWhitelist = setOf(normalizedSender)).isGuardSpam(sms))
        assertTrue(SmsLocal(guardBlacklist = setOf(normalizedSender), guardWhitelist = setOf(normalizedSender)).isGuardSpam(sms))
        assertFalse(SmsLocal(guardBlacklist = setOf(normalizedSender), guardAllowed = setOf(sms.id)).isGuardSpam(sms))
        assertFalse(SmsLocal().isGuardSpam(sms.copy(direction = "out")))
        assertFalse(SmsLocal().isGuardSpam(sms.copy(guardDecision = "HAM")))
        assertFalse(SmsLocal().isGuardSpam(sms.copy(guardDecision = null, guardCategory = null)))

        val normalizedWhitelist = SmsLocal(guardWhitelist = setOf(normalizedSender))
        assertFalse(normalizedWhitelist.isGuardSpam(sms.copy(address = "۰۹۳۵۰۰۰۰۰۰۰")))
    }

    @Test fun liveClassificationSpamSuppressesAlertFromMergedMessage() {
        val raw = ReceivedSms("live-1", "09350000000",
            "تخفیف ویژه! ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/deal", 1000L, "in", read = false)
        val local = SmsLocal()
        val classified = ReceiverSmsGuard.classifyIncoming(raw, local)
        assertEquals(SmsDecision.SPAM.name, classified.guardDecision)
        // The pre-classification copy would have alerted; the merged classified copy must not.
        assertTrue(local.shouldAlertForSms(raw, "IR"))
        val merged = ReceiverData(messages = listOf(classified))
        val target = resolveSmsAlertTarget(raw, merged.messages)
        assertEquals(classified, target)
        assertFalse(local.shouldAlertForSms(target, "IR"))

        val otp = ReceiverSmsGuard.classifyIncoming(
            raw.copy(id = "live-2", body = "کد تایید شما: ۱۲۳۴۵"), local)
        assertTrue(local.shouldAlertForSms(resolveSmsAlertTarget(otp, listOf(otp)), "IR"))
        assertFalse(local.copy(muted = setOf(conversationKey("09350000000", "IR"))).shouldAlertForSms(otp, "IR"))
    }

    @Test fun suppressedAlertIdsCoverNewMuteBlockAndGuardBlacklist() {
        val messages = listOf(
            ReceivedSms("m1", "09121234567", "one", 1L, "in"),
            ReceivedSms("m2", "09351234567", "two", 2L, "in"),
            ReceivedSms("m3", "09901234567", "three", 3L, "in"),
        )
        val previous = SmsLocal(muted = setOf("+989121234567"), guardBlacklist = setOf("+989351234567"))
        val updated = previous.copy(
            muted = previous.muted + "+989901234567",
            blocked = setOf("+989121234567"),
            guardBlacklist = previous.guardBlacklist + "۰۹۱۲۱۲۳۴۵۶۷",
        )
        assertEquals(setOf("m1", "m3"), updated.suppressedSmsAlertIds(previous, messages, "IR"))
        // Already muted/blacklisted conversations are not returned again.
        assertEquals(emptySet<String>(), updated.suppressedSmsAlertIds(updated, messages, "IR"))
        assertEquals(emptySet<String>(), previous.suppressedSmsAlertIds(previous, messages, "IR"))
        val blockedOnly = SmsLocal(blocked = setOf("+989351234567"))
        assertEquals(setOf("m2"), blockedOnly.suppressedSmsAlertIds(SmsLocal(), messages, "IR"))
    }

    @Test fun batchClassificationUsesOnePolicySnapshotAndPreservesGuardMetadata() {
        val sender = "09121234567"
        val local = SmsLocal(guardBlacklist = setOf("+989121234567"))
        val page = listOf(
            ReceivedSms("m1", sender, "سلام", 1L, "in"),
            ReceivedSms("m2", "09350000000", "تخفیف ویژه! ۵۰٪ حراج فقط امروز کلیک کنید http://shop.invalid/deal", 2L, "in"),
            ReceivedSms("m3", "09350000000", "سلام", 3L, "out"),
        )
        val classified = ReceiverSmsGuard.classifyIncomingBatch(page, local)
        assertEquals("SPAM", classified[0].guardDecision)
        assertEquals("blacklisted_sender", classified[0].guardReasons)
        assertEquals("SPAM", classified[1].guardDecision)
        assertEquals("out", classified[2].direction)
        assertNull(classified[2].guardDecision)
    }

    @Test fun legacyGuardListsNormalizeAndAllowActionClearsNormalizedBlacklist() {
        val legacyJson = JSONObject()
            .put("guardBlacklist", org.json.JSONArray(listOf("۰۹۱۲۱۲۳۴۵۶۷", "09121234567", "  ")))
            .put("guardWhitelist", org.json.JSONArray(listOf("Bank Melli")))
        val decoded = SmsLocal.decode(legacyJson)
        assertEquals(setOf("+989121234567"), decoded.guardBlacklist)
        assertEquals(setOf("bankmelli"), decoded.guardWhitelist)
        val normalized = SmsLocal(guardBlacklist = setOf("09121234567", "۰۹۱۲۱۲۳۴۵۶۷"))
            .normalizedThreads("IR")
        assertEquals(setOf("+989121234567"), normalized.guardBlacklist)

        val allowed = decoded.allowGuardSender("09121234567")
        assertTrue(allowed.guardBlacklist.isEmpty())
        assertTrue("+989121234567" in allowed.guardWhitelist)
        assertFalse(allowed.isGuardBlacklisted("۰۹۱۲۱۲۳۴۵۶۷"))
        assertTrue(allowed.isGuardWhitelisted("09121234567"))
        val rawAllowed = SmsLocal(guardBlacklist = setOf("09121234567", "09120000000"))
            .allowGuardSender("۰۹۱۲۱۲۳۴۵۶۷")
        assertEquals(setOf("09120000000"), rawAllowed.guardBlacklist)
        assertFalse(rawAllowed.isGuardBlacklisted("+989121234567"))
        val blocked = allowed.blockGuardSender("۰۹۱۲۱۲۳۴۵۶۷")
        assertEquals(setOf("bankmelli"), blocked.guardWhitelist)
        assertTrue("+989121234567" in blocked.guardBlacklist)
        assertTrue(blocked.isGuardBlacklisted("09121234567"))
        val rawBlocked = SmsLocal(guardWhitelist = setOf("۰۹۱۲۱۲۳۴۵۶۷", "09121234567", "bankmelli"))
            .blockGuardSender("09121234567")
        assertEquals(setOf("bankmelli"), rawBlocked.guardWhitelist)
        assertEquals(setOf("+989121234567"), rawBlocked.guardBlacklist)
    }

    @Test fun guardAllowedMovesToAliasAndIsRemovedOnDeletion() {
        val old = ReceivedSms("old", "09350000000", "body", 1000L, "in", row = 7L, guardDecision = "SPAM")
        val data = ReceiverData(
            messages = listOf(old),
            smsLocal = SmsLocal(deletedRows = mapOf("old" to setOf(7L)), guardAllowed = setOf("old")),
        )
        val replacement = ReceivedSms("new", "09350000000", "body", 1000L, "in", row = 7L)
        val merged = data.mergeSmsPage(listOf(replacement), null)
        assertTrue("new" in merged.smsLocal.guardAllowed)
        assertFalse("old" in merged.smsLocal.guardAllowed)
        val newSms = merged.messages.single { it.id == "new" }
        assertEquals("SPAM", newSms.guardDecision)
        assertFalse(merged.smsLocal.isGuardSpam(newSms))

        val deleted = data.deletingSms(setOf("old"))
        assertFalse("old" in deleted.smsLocal.guardAllowed)
        assertTrue(deleted.messages.isEmpty())
        assertFalse("old" in SmsLocal(guardAllowed = setOf("old")).deleting(setOf("old")).guardAllowed)
    }

    @Test fun trimmingUnpagedPagePrunesStaleGuardAllowedAndKeepsRowAliases() {
        val messages = (0..100).map { index ->
            ReceivedSms("m$index", "09350000000", "body", index.toLong(), "in")
        }
        val data = ReceiverData(
            messages = messages,
            smsLocal = SmsLocal(guardAllowed = setOf("m0", "m100")),
        )
        val trimmed = data.mergeSmsPage(emptyList(), null)
        assertEquals(100, trimmed.messages.size)
        assertEquals(setOf("m100"), trimmed.smsLocal.guardAllowed)

        val retained = ReceivedSms("new", "09350000000", "body", 1000L, "in", row = 7L)
        val fillers = (0 until 100).map { index ->
            ReceivedSms("f$index", "09350000000", "body", index.toLong(), "in")
        }
        val aliased = ReceiverData(
            messages = listOf(retained) + fillers,
            smsLocal = SmsLocal(deletedRows = mapOf("old" to setOf(7L)), guardAllowed = setOf("old", "gone")),
        )
        val pruned = aliased.mergeSmsPage(emptyList(), null)
        assertEquals(100, pruned.messages.size)
        assertEquals(setOf("new"), pruned.smsLocal.guardAllowed)
        assertFalse(pruned.smsLocal.isGuardSpam(pruned.messages.single { it.id == "new" }
            .copy(guardDecision = "SPAM")))
    }

    @Test fun guardBadgeUsesCategoryAndSpamMarker() {
        val local = SmsLocal()
        val labels = mapOf(
            R.string.sms_guard_cat_promotional to "Promo",
            R.string.sms_quarantine to "Spam",
            R.string.sms_guard_spam_badge to "Spam · %1\$s",
            R.string.sms_guard_cat_otp to "OTP",
        )
        val spam = classified()
        assertEquals("Spam · Promo", spam.guardBadgeText(local) { labels.getValue(it) })
        assertEquals("Promo", spam.guardBadgeText(local.copy(guardAllowed = setOf(spam.id))) {
            labels.getValue(it)
        })
        assertEquals("Spam", spam.copy(guardCategory = null).guardBadgeText(local) { labels.getValue(it) })
        assertEquals("OTP", spam.copy(guardDecision = "HAM", guardCategory = "OTP").guardBadgeText(local) {
            labels.getValue(it)
        })
        assertNull(spam.copy(direction = "out").guardBadgeText(local) { labels.getValue(it) })
        assertNull(spam.copy(guardDecision = "HAM", guardCategory = "PERSONAL").guardBadgeText(local) {
            labels.getValue(it)
        })
    }

    @Test fun guardCategoryAndDecisionParsingRejectsUnknownValues() {
        val sms = classified()
        assertEquals(SmsCategory.PROMOTIONAL, sms.guardCategoryOrNull())
        assertEquals(SmsDecision.SPAM, sms.guardDecisionOrNull())
        assertNull(sms.copy(guardCategory = "NOT_A_CATEGORY").guardCategoryOrNull())
        assertNull(sms.copy(guardDecision = "MAYBE").guardDecisionOrNull())
        assertNotNull(SmsCategory.BANKING.guardLabelRes())
        assertNull(SmsCategory.UNKNOWN.guardLabelRes())
        assertNull(SmsCategory.PERSONAL.guardLabelRes())
    }

    @Test fun receivedSmsJsonRoundTripPreservesOptionalGuardFieldsAndOldRowsStillLoad() {
        val sms = classified()
        val row = JSONObject()
            .put("id", sms.id).put("address", sms.address).put("body", sms.body).put("date", sms.date)
            .put("direction", sms.direction).put("guardDecision", sms.guardDecision)
            .put("guardCategory", sms.guardCategory).put("guardScore", sms.guardScore)
            .put("guardReasons", sms.guardReasons)
        val parsed = checkNotNull(row.sms())
        assertEquals(sms.guardDecision, parsed.guardDecision)
        assertEquals(sms.guardCategory, parsed.guardCategory)
        assertEquals(sms.guardScore, parsed.guardScore)
        assertEquals(sms.guardReasons, parsed.guardReasons)

        val old = JSONObject("""{"id":"old","address":"123","body":"hi","date":1,"direction":"in"}""")
        val legacy = checkNotNull(old.sms())
        assertNull(legacy.guardDecision)
        assertNull(legacy.guardCategory)
        assertNull(legacy.guardScore)
        assertNull(legacy.guardReasons)

        val invalid = JSONObject()
            .put("id", "bad").put("address", "123").put("body", "hi").put("date", 1).put("direction", "in")
            .put("guardDecision", "DELETE").put("guardScore", 500).put("guardReasons", "x".repeat(500))
        val rejected = checkNotNull(invalid.sms())
        assertNull(rejected.guardDecision)
        assertNull(rejected.guardScore)
        assertEquals(256, rejected.guardReasons?.length)
    }

    @Test fun mergedAndPaginatedMessagesKeepGuardMetadata() {
        val plain = ReceivedSms("m1", "09350000000", "تخفیف ویژه", 1000L, "in")
        val withGuard = plain.copy(guardDecision = "SPAM", guardCategory = "PROMOTIONAL", guardScore = 75,
            guardReasons = "promo_keyword")
        assertEquals(listOf(withGuard), mergeSms(listOf(plain), listOf(withGuard)))
        assertEquals(listOf(withGuard), mergeSms(listOf(withGuard), listOf(plain)))

        val data = ReceiverData().mergeSmsPage(listOf(withGuard), null)
        assertEquals(withGuard, data.messages.single())
        val preserved = data.mergeSmsPage(listOf(plain.copy(read = true)), null)
        assertEquals(withGuard.copy(read = true), preserved.messages.single())
    }

    @Test fun smsLocalGuardSetsRoundTripAndOldJsonDefaultsAreEmpty() {
        val local = SmsLocal(
            guardBlacklist = setOf("+989121234567"),
            guardWhitelist = setOf("bankmelli"),
            guardAllowed = setOf("message-1"),
        )
        val restored = SmsLocal.decode(JSONObject(local.encode().toString()))
        assertEquals(local.guardBlacklist, restored.guardBlacklist)
        assertEquals(local.guardWhitelist, restored.guardWhitelist)
        assertEquals(local.guardAllowed, restored.guardAllowed)
        assertEquals(SmsLocal(), SmsLocal.decode(JSONObject()))
        val normalized = local.normalizedThreads("IR")
        assertEquals(local.guardBlacklist, normalized.guardBlacklist)
        assertEquals(local.guardWhitelist, normalized.guardWhitelist)
        assertEquals(local.guardAllowed, normalized.guardAllowed)
    }

    @Test fun policySnapshotNormalizesSenderListsForBackgroundClassification() {
        val local = SmsLocal(guardBlacklist = setOf("۰۹۱۲۱۲۳۴۵۶۷"), guardWhitelist = setOf("Bank Melli"))
        val policy = ReceiverSmsGuard.policy(local)
        assertTrue(policy.isBlacklisted("+989121234567"))
        assertTrue(policy.isWhitelisted(SmsGuardText.normalizeSender("bank_melli")))
        assertFalse(policy.isWhitelisted("+989121234567"))
        val result = ReceiverSmsGuard.classify("+989121234567", "سلام", local)
        assertEquals(SmsDecision.SPAM, result.decision)
        assertTrue(local.isGuardBlacklisted("09121234567"))
        assertFalse(local.isGuardWhitelisted("09121234567"))
    }
}
