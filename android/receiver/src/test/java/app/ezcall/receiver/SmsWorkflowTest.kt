package app.ezcall.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsWorkflowTest {
    @Test fun inboxReusesGroupingUntilHistoryCountryOrSendAttemptsChange() {
        var normalized = 0
        val groups = InboxThreads { address, country -> normalized++; "$country:$address" }
        val messages = List(5000) { ReceivedSms("m$it", "123", "body", 5000L - it, "in") }
        val first = groups.group(messages, emptyList(), "IR")
        assertEquals(5000, first["IR:123"]?.size)
        repeat(30) { assertTrue(groups.group(messages, emptyList(), "IR") === first) }
        assertEquals(1, normalized)
        val pending = SmsAttempt(messages.first().copy(id = "pending", date = 6000, direction = "out"), "Sending")
        assertEquals("pending", groups.group(messages, listOf(pending), "IR")["IR:123"]?.first()?.id)
        assertEquals(5000, groups.group(messages, listOf(pending.copy(syncedID = "m0")), "IR")["IR:123"]?.size)
        assertEquals(5000, groups.group(messages, emptyList(), "US")["US:123"]?.size)
        assertTrue(groups.group(emptyList(), emptyList(), "US").isEmpty())
    }

    @Test fun inboxSearchFindsOlderTextAndLocalizedPhoneNumbers() {
        val latest = ReceivedSms("latest", "+1 (202) 555-0101", "See you soon", 200, "in")
        val older = latest.copy(id = "older", body = "Bring the project deck", date = 100)
        val thread = listOf(latest, older)
        assertEquals(older, matchingSms(thread, "Layla Rahimi", "PROJECT DECK"))
        assertEquals(latest, matchingSms(thread, "Layla Rahimi", "۲۰۲۵۵۵"))
        assertEquals(latest, matchingSms(thread, "Layla Rahimi", "rahimi"))
        assertNull(matchingSms(thread, "Layla Rahimi", "call 202"))
    }

    @Test fun offlineReadQueueExpiresOnRevocationButSurvivesOrdinaryReconnect() {
        val local = SmsLocal(mirrorRead = true, pending = setOf("id"), read = mapOf("id" to true))
        assertEquals(local, local.withReadAccess(true, null))
        assertTrue(local.withReadAccess(false, null).pending.isEmpty())
        val renewed = local.withReadAccess(true, "new")
        assertTrue(renewed.pending.isEmpty())
        assertEquals(local.read, renewed.read)
        assertEquals("new", renewed.readGeneration)
        assertEquals(renewed, SmsLocal.decode(renewed.encode()))
    }

    @Test fun archiveAndPinRoundTripAndDefaultToEmptyForOldData() {
        val updated = SmsLocal(pinned = setOf("+12025550101"), archived = setOf("+12025550102"))
        assertEquals(updated, SmsLocal.decode(updated.encode()))
        assertEquals(SmsLocal(), SmsLocal.decode(org.json.JSONObject()))
    }

    @Test fun codesRequireContextAndOneUnambiguousNumber() {
        assertEquals("482013", smsCode("Verification code: 482013"))
        assertEquals("482013", smsCode("کد ورود: ۴۸۲۰۱۳"))
        assertNull(smsCode("Order 482013"))
        assertNull(smsCode("Code 482013 or 182401"))
        assertNull(smsCode("Verification code: ABC482013"))
        assertEquals("482913", smsCode("OTP:482913"))
        assertEquals("482913", smsCode("PIN:482913"))
        assertEquals("482913", smsCode("کد:۴۸۲۹۱۳"))
        assertEquals("482913", smsCode("رمز:٤٨٢٩١٣"))
        assertNull(smsCode("Your postcode is 482913"))
        assertNull(smsCode("Your shipping number is 482913"))
        assertNull(smsCode("Your verification code is +482913"))
        assertNull(smsCode("Code costs $ 482913"))
        assertNull(smsCode("Loved “OTP:482913”"))
    }

    @Test fun reactionsUseTheSameQuotedSmsFormatAsIPhone() {
        val message = "Line 1\nسلام"
        assertEquals("Liked “Line 1\nسلام”", SmsReaction.LIKE.message(message))
        for (reaction in SmsReaction.entries) assertEquals(reaction to message, SmsReaction.parse(reaction.message(message)))
        assertNull(SmsReaction.parse("Liked “hello” later"))
    }

    @Test fun autofillUsesOnlyFreshIncomingCodesAndKeepsDomainBinding() {
        val now = 1_000_000L
        val sms = ReceivedSms("otp", "1313", "Code 482013\n@Example.com #482013", now, "in")
        assertEquals(RelayOtp("482013", "example.com"), relayOtp(sms, now))
        assertEquals(RelayOtp("482013", null), relayOtp(sms.copy(body = "کد ورود: ۴۸۲۰۱۳"), now))
        assertNull(relayOtp(sms.copy(date = now - 180_000), now))
        assertNull(relayOtp(sms.copy(direction = "out"), now))
        assertNull(relayOtp(sms.copy(body = sms.body + " %other.example"), now))
    }

    @Test fun copySupportsDomainAndAlphanumericCodesWithoutBroadeningAutofill() {
        val now = 1_000_000L
        val body = "@Example.com #AB12C"
        val sms = ReceivedSms("otp", "1313", body, now, "in")
        assertEquals("AB12C", smsCopyCode(body))
        assertEquals(RelayOtp("AB12C", "example.com"), relayOtp(sms, now))
        assertEquals("AB12C", smsCopyCode("$body %other.example"))
        assertNull(relayOtp(sms.copy(body = "$body %other.example"), now))
        assertEquals("AB12C", smsCopyCode("Your verification code is AB12C"))
        assertNull(relayOtp(sms.copy(body = "Your verification code is AB12C"), now))
        assertEquals("482013", smsCopyCode("کد ورود: ۴۸۲۰۱۳"))
        assertNull(smsCopyCode("OTP: ABC123 or 482013"))
        assertNull(smsCopyCode("@!invalid #AB12C"))
        assertNull(smsCopyCode("Loved “OTP: ABC123”"))
    }

    @Test fun persianServiceCodesWorkForCopyAndAutofill() {
        val now = 1_000_000L
        val fixture = ReceivedSms("otp", "Shop", "", now, "in")
        for (body in listOf(
            "Snapp!\n04829",
            "۰۴۸۲۹\nدیجی‌کالا",
            "دیجی‌کالا\nکد تأیید ورود شما به دیجی‌کالا: \u200F۰۴۸۲۹\nاعتبار کد: ۱۲۰ ثانیه",
            "رمز یک‌بارمصرف: ۰۴۸۲۹\nشناسه درخواست: ۹۸۷۶۵"
        )) {
            assertEquals("04829", smsCopyCode(body))
            assertEquals(RelayOtp("04829", null), relayOtp(fixture.copy(body = body), now))
        }
        val tracking = "کد پیگیری: ۰۴۸۲۹"
        assertNull(smsCopyCode(tracking))
        assertNull(relayOtp(fixture.copy(body = tracking), now))
        assertEquals("04829", smsCopyCode("کد ورود: ۰۴۸۲۹\n@example.com #۰۴۸۲۹"))
        assertNull(relayOtp(fixture.copy(body = "OTP: 04829\n@bad"), now))
    }

    @Test fun syncTombstonesValidateAndRemoveLocalMessageStateBeforeMerging() {
        val id = "a".repeat(64)
        val valid = org.json.JSONArray(listOf(id))
        val packet = org.json.JSONObject().put("ids", valid)
        assertEquals(setOf(id), packet.smsDeletionIDs())
        assertNull(org.json.JSONObject().smsDeletionIDs())
        assertNull(packet.put("ids", org.json.JSONArray(listOf(id.uppercase()))).smsDeletionIDs())
        assertNull(packet.put("ids", org.json.JSONArray(List(101) { id })).smsDeletionIDs())
        val now = 1_000_000L
        val sms = ReceivedSms(id, "1313", "Code 482013", now, "in", row = 10)
        val kept = sms.copy(id = "kept", body = "Fixture")
        val local = SmsLocal(read = mapOf(id to false), pending = setOf(id), starred = setOf(id))
        val after = ReceiverData(messages = listOf(sms, kept), smsLocal = local).deletingSms(setOf(id))
            .mergeSmsPage(listOf(sms), app.ezcall.android.SmsCursor(5, 5))
        assertEquals(listOf(kept), after.messages)
        assertEquals(SmsLocal(deleted = setOf(id)), after.smsLocal)
        assertTrue(after.recentOtpSuggestions(now).none())
    }

    @Test fun rowReceiptsDeleteOnlyTheIntendedSimAcrossCacheReloadAndReplay() {
        val legacy = "a".repeat(64)
        val variant = "b".repeat(64)
        val cached = ReceivedSms(legacy, "Shop", "Fixture", 100, "in", row = 10)
        val primary = cached.copy(row = 11)
        val secondary = cached.copy(id = variant)
        val local = SmsLocal(read = mapOf(legacy to true), pending = setOf(legacy), starred = setOf(legacy))
        val before = ReceiverData(messages = listOf(cached), smsLocal = local)
        val wire = org.json.JSONObject("""{"rows":[{"id":"$variant","row":10,"legacy":"$legacy"}]}""")
        val receipt = checkNotNull(wire.smsDeletionReceipts(1)).single()
        assertTrue(receipt.matches(cached))
        assertFalse(receipt.matches(primary))
        val deletedSecondary = before.deletingSms(setOf(variant), listOf(receipt))
        assertTrue(deletedSecondary.messages.isEmpty())
        val restored = deletedSecondary.copy(smsLocal = SmsLocal.decode(deletedSecondary.smsLocal.encode()))
        assertEquals(listOf(primary), restored.mergeSmsPage(listOf(secondary, cached, primary), null).messages)

        val deletedPrimary = before.deletingSms(setOf(legacy), listOf(SmsDeletionReceipt(legacy, 11, legacy)))
        assertEquals(listOf(cached), deletedPrimary.messages)
        assertEquals(listOf(cached), deletedPrimary.deletingSms(setOf(legacy)).messages)
        val refreshed = deletedPrimary.mergeSmsPage(listOf(primary, secondary), null)
        assertEquals(listOf(secondary), refreshed.messages)
        assertEquals(setOf(variant), refreshed.smsLocal.pending)
        assertEquals(mapOf(variant to true), refreshed.smsLocal.read)
        assertEquals(setOf(variant), refreshed.smsLocal.starred)
    }

    @Test fun autofillSelectionUsesTheLatestCodeFromTheChosenSource() {
        val now = 1_000_000L
        val old = ReceivedSms("old", "1313", "Code 482013", now - 1_000, "in", row = 10)
        val new = old.copy(id = "new", body = "Code 937518", row = 11)
        val bound = old.copy(id = "bound", body = "@example.com #232323", date = now)
        val other = old.copy(id = "other", address = "1414", body = "Code 123456")
        val initial = ReceiverData(messages = listOf(old))
        val unbound = initial.recentOtpSuggestions(now).toList()
        val updated = initial.copy(messages = listOf(bound, old, other, new)).recentOtpSuggestions(now).toList()

        assertTrue(unbound.isEmpty())
        assertEquals(listOf("bound"), updated.map { it.message.id })
        assertEquals("232323", updated.single().otp.code)
        assertEquals("domain:example.com", updated.single().source)
    }

    @Test fun domainlessAutofillCodesStayOutOfRecentSuggestions() {
        val now = 1_000_000L
        val plain = ReceivedSms("plain", "1313", "Your verification code is 482013", now, "in")
        val bound = ReceivedSms("bound", "1313", "Your code is 937518\n@example.com #937518", now, "in")
        val suggestions = ReceiverData(messages = listOf(plain, bound)).recentOtpSuggestions(now).toList()
        assertEquals(listOf("bound"), suggestions.map { it.message.id })
        assertEquals("example.com", suggestions.single().otp.domain)
    }

    @Test fun autofillRequiresVerifiedDomainAndRejectsMismatches() {
        val bound = RelayOtp("482013", "example.com")
        val plain = RelayOtp("482013", null)
        assertFalse(otpDomainBinding(plain, null, verified = true))
        assertFalse(otpDomainBinding(bound, "example.com", verified = false))
        assertFalse(otpDomainBinding(bound, "bank.example", verified = true))
        assertTrue(otpDomainBinding(bound, "example.com", verified = true))
        assertTrue(otpDomainBinding(bound, null, verified = true))
    }

    @Test fun autofillRecognizesExplicitOtpFieldsWithoutGuessingGenericInputs() {
        assertEquals(0, otpFieldPosition(emptyArray(), mapOf("autocomplete" to "section-login\tone-time-code webauthn"),
            -1, null, null))
        assertEquals(0, otpFieldPosition(emptyArray(), emptyMap(), 6, "کد تأیید", null))
        assertEquals(0, otpFieldPosition(emptyArray(), mapOf("name" to "verification_code"), -1, null, null))
        assertEquals(2, otpFieldPosition(arrayOf("smsOTPCode2"), emptyMap(), 1, null, null))
        assertNull(otpFieldPosition(emptyArray(), mapOf("name" to "otp", "maxlength" to "1"), -1, null, null))
        assertNull(otpFieldPosition(emptyArray(), emptyMap(), 6, "Code", "postal_code"))
    }

    @Test fun deviceContactsStayInDirectoryWhenSenderRevokesSharing() {
        val local = ReceivedContact("device:local", "Local person", listOf("1234567"))
        val sender = ReceivedContact("sender", "Sender person", listOf("7654321"))
        val data = ReceiverData(contacts = listOf(sender), deviceContacts = listOf(local),
            favoriteContacts = setOf(local.favoriteKey, sender.favoriteKey))
        val revoked = data.retainSharedData(texts = null, contacts = false)
        assertEquals(listOf(local), revoked.directory)
        assertEquals("Local person", revoked.name("1234567", "Unknown"))
        assertEquals(setOf(local.favoriteKey), revoked.favoriteContacts)
    }

    @Test fun localDeletionSurvivesLegacyAndPagedSync() {
        val old = ReceivedSms("old", "1234567", "old text", 1, "in")
        val kept = old.copy(id = "kept", date = 2)
        val local = SmsLocal(read = mapOf(old.id to false), pending = setOf(old.id), starred = setOf(old.id))
        val afterDeletion = local.deleting(setOf(old.id))
        val data = ReceiverData(messages = listOf(kept), smsLocal = afterDeletion)
        assertEquals(listOf(kept), data.mergeSmsPage(listOf(old), null).messages)
        assertEquals(listOf(kept), data.mergeSmsPage(listOf(old), app.ezcall.android.SmsCursor(1, 2)).messages)
        assertFalse(afterDeletion.pending.contains(old.id))
        assertFalse(afterDeletion.starred.contains(old.id))
    }

    @Test fun providerAndOfflineReadStatesRetainTheirPriority() {
        val sms = ReceivedSms("row", "1234567", "text", 1, "in", row = 10, read = false)
        assertTrue(SmsLocal().unread(sms))
        assertFalse(SmsLocal(read = mapOf(sms.id to true)).unread(sms))
        assertFalse(SmsLocal().unread(sms.copy(read = null)))
    }

    @Test fun partialReadAcknowledgementKeepsLocalChangesAndLaterToggles() {
        val original = ReceivedSms("accepted", "1234567", "text", 1, "in", row = 10, read = false)
        val rejected = original.copy(id = "rejected", row = 11)
        val toggled = original.copy(id = "toggled", row = 12)
        val ids = setOf(original.id, rejected.id, toggled.id)
        val local = SmsLocal(read = mapOf(original.id to true, rejected.id to true, toggled.id to false), pending = ids)
        val request = SmsReadRequest("request", read = true, ids)
        val (after, partial) = request.applyTo(ReceiverData(messages = listOf(original, rejected, toggled), smsLocal = local),
            setOf(original.id, toggled.id, "unrelated"))
        assertTrue(partial)
        assertEquals(listOf(original.copy(read = true), rejected, toggled), after.messages)
        assertEquals(mapOf(rejected.id to true, toggled.id to false), after.smsLocal.read)
        assertEquals(setOf(toggled.id), after.smsLocal.pending)
    }

    @Test fun syncAlertsOnlyForFreshUnreadMessagesMissedByLiveDelivery() {
        val now = 1_000_000L
        val recent = ReceivedSms("recent", "Shop", "Fixture", now - 30_000, "in", read = false)
        val known = recent.copy(id = "live")
        val old = recent.copy(id = "old", date = now - 180_001)
        val read = recent.copy(id = "read", read = true)
        val deleted = recent.copy(id = "deleted")
        val outgoing = recent.copy(id = "sent", direction = "out")
        val page = listOf(recent, known, old, read, deleted, outgoing)
        val previous = ReceiverData(messages = listOf(known), smsImportComplete = true,
            smsLocal = SmsLocal(deleted = setOf(deleted.id)))
        val synced = previous.mergeSmsPage(page, app.ezcall.android.SmsCursor.START)
        assertEquals(listOf(recent), synced.newSyncedSmsAlerts(previous, page, now))
        assertTrue(synced.newSyncedSmsAlerts(previous.copy(smsImportComplete = false), page, now).isEmpty())
        val importing = previous.copy(smsImportComplete = false)
        val beforeImport = recent.copy(id = "history", date = now - 90_000)
        val importPage = page + beforeImport
        val duringImport = importing.mergeSmsPage(importPage, app.ezcall.android.SmsCursor.START)
        assertEquals(listOf(recent), duringImport.newSyncedSmsAlerts(importing, importPage, now, now - 60_000))
        assertTrue(duringImport.newSyncedSmsAlerts(duringImport, importPage, now, now - 60_000).isEmpty())
    }
}
