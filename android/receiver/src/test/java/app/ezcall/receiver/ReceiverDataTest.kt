package app.ezcall.receiver

import app.ezcall.android.SenderNetwork
import app.ezcall.android.SimLine
import app.ezcall.android.SimRoutes
import app.ezcall.android.SmsCursor
import app.ezcall.android.Wire
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverDataTest {
    @Test fun revokedDataIsFilteredWithoutRemovingLocalContactsOrOtherAllowedData() {
        val sender = ReceivedContact("sender", "Sender", listOf("1234567"))
        val local = ReceivedContact("local", "Local", listOf("7654321"))
        val sms = ReceivedSms("sms", "1234567", "Test", 1, "in")
        val call = ReceivedCall("history", "1234567", 1, "ended")
        val data = ReceiverData(messages = listOf(sms), contacts = listOf(sender), deviceContacts = listOf(local),
            smsCursor = SmsCursor(1, 1), importedCalls = listOf(call), callHistoryVersion = "history")

        val contacts = data.withoutRevokedData(REVOKE_CONTACTS)
        assertEquals(listOf(local), contacts.directory)
        assertEquals(listOf(sms), contacts.messages)
        assertEquals(listOf(call), contacts.importedCalls)

        val messagesAndHistory = data.withoutRevokedData(REVOKE_SMS or REVOKE_CALL_HISTORY)
        assertTrue(messagesAndHistory.messages.isEmpty())
        assertEquals(null, messagesAndHistory.smsCursor)
        assertTrue(messagesAndHistory.importedCalls.isEmpty())
        assertEquals(null, messagesAndHistory.callHistoryVersion)
    }

    @Test fun incrementalPagesRetainOlderHistoryAndKeepTheLastCompleteCursor() {
        val cached = (101..200).map { ReceivedSms("$it", "1234567", "recent", it.toLong(), "in") }
        val older = (1..100).map { ReceivedSms("$it", "1234567", "older", it.toLong(), "in") }
        val first = ReceiverData(messages = cached).mergeSmsPage(older, SmsCursor(100, 100))
        assertEquals(200, first.messages.size)
        assertEquals("100:100", first.smsCursor?.encode())
        assertEquals(SmsCursor(100, 100), SmsCursor.decode("100:100"))
        assertTrue(checkNotNull(SmsCursor.decode("100:101")) > checkNotNull(first.smsCursor))
        assertEquals(null, SmsCursor.decode("100:-1"))
        val updated = cached.last().copy(body = "updated")
        val next = first.mergeSmsPage(listOf(updated), SmsCursor(200, 200))
        assertEquals(200, next.messages.size)
        assertEquals(updated, next.messages.first())
        assertEquals("200:200", next.smsCursor?.encode())
    }

    @Test fun preferredSimOverridesTheSystemDefaultsAndDataOnlyLinesArentOfferedForCalls() {
        val work = SimLine(1, "Work", true)
        val personal = SimLine(2, "Personal", false)
        val system = SimRoutes(listOf(work, personal), callDefault = 1, smsDefault = 2, configured = null)
        assertEquals(listOf(work), system.available(calls = true))
        assertEquals(listOf(work, personal), system.available(calls = false))
        assertEquals(2, system.default(calls = false))
        assertEquals(1, system.copy(configured = 1).default(calls = false))
        assertEquals(1, system.copy(configured = 2).default(calls = true))
        assertEquals(null, SimRoutes.subscriptionID("1"))
        val unmapped = system.copy(configured = 2, callDefault = null, lines = listOf(work.copy(calls = false), personal))
        assertTrue(unmapped.needsSystemCallSim)
        assertEquals(null, unmapped.default(calls = true))
        assertEquals(2, unmapped.default(calls = false))
    }

    @Test fun declinedAndBlockedHistoryHaveDistinctKinds() {
        val row = JSONObject().put("id", "history:42").put("state", "ended").put("direction", "in")
        assertEquals(CallKind.INCOMING, row.call()?.kind)
        assertEquals(CallKind.REJECTED, row.put("disposition", "rejected").call()?.kind)
        assertEquals(CallKind.BLOCKED, row.put("disposition", "blocked").call()?.kind)
        assertEquals(CallKind.BLOCKED, row.put("kind", "BLOCKED").call(saved = true)?.kind)
    }

    @Test fun callSimChoiceRespectsSenderSystemDefaultAndReceiverPreference() {
        val work = SimLine(1, "Work", true)
        val personal = SimLine(2, "Personal", true)
        val routes = SimRoutes(listOf(work, personal), callDefault = null, smsDefault = null, configured = null)
        assertTrue(callSimChoiceRequired(routes, alwaysAsk = false))
        val systemDefault = routes.copy(callSelectionRequired = false)
        assertFalse(callSimChoiceRequired(systemDefault, alwaysAsk = false))
        assertTrue(callSimChoiceRequired(systemDefault, alwaysAsk = true))
        assertFalse(callSimChoiceRequired(systemDefault.copy(lines = listOf(work)), alwaysAsk = true))
        assertTrue(callSimChoiceRequired(routes.copy(lines = listOf(work, personal.copy(calls = false)),
            callSelectionRequired = true), alwaysAsk = false))
        assertFalse(callSimChoiceRequired(null, alwaysAsk = true))
    }

    @Test fun explicitPhoneDispositionsWinAndReconnectClosesStaleCalls() {
        val ringing = ReceivedCall("ringing", "1234567", 1, "ringing")
        val active = ringing.copy(id = "active", state = "active")
        val ended = ringing.copy(state = "ended", kind = CallKind.INCOMING)
        assertEquals(CallKind.MISSED, ended.historyKind(ringing, null))
        assertEquals(CallKind.REJECTED, ended.copy(kind = CallKind.REJECTED).historyKind(ringing, null))
        assertEquals(CallKind.BLOCKED, ended.copy(kind = CallKind.BLOCKED).historyKind(ringing, null))
        val history = ReceiverData(calls = listOf(active, ringing))
        assertEquals(listOf(active, ringing.copy(state = "ended")), history.closeCallHistory("active").calls)
        assertTrue(history.closeCallHistory("").calls.all { it.state == "ended" })
    }

    @Test fun callTonesRespectLegacyReadinessAndManagedOwnership() {
        val active = ReceivedCall("active", "1234567", 1, "active", controlOffered = true)
        assertTrue(active.allowsTone(managedControls = false, legacyAudioReady = true))
        assertFalse(active.allowsTone(managedControls = false, legacyAudioReady = false))
        assertFalse(active.copy(controlOffered = false).allowsTone(false, true))
        val managed = active.copy(control = RemoteCallControl("receiver", hold = true, take = false, incoming = false))
        assertTrue(managed.allowsTone(managedControls = true, legacyAudioReady = false))
        assertFalse(managed.copy(control = managed.control?.copy(owner = "other")).allowsTone(true, true))
        assertFalse(managed.copy(state = "held").allowsTone(true, true))
    }

    @Test fun senderSignalAcceptsZeroThroughFourAndHidesMissingOrInvalidLevels() {
        assertEquals(0, SenderNetwork.cellularSignalLevel(0))
        assertEquals(4, SenderNetwork.cellularSignalLevel(4))
        for (invalid in listOf(null, -1, 5, "3", 3.5)) {
            assertEquals(null, SenderNetwork.cellularSignalLevel(invalid))
        }
    }

    @Test fun dialerValidatesInternationalInputAndPreservesLocalShortCodes() {
        assertEquals(null, receiverDialNumber("+1 202 55"))
        assertEquals(null, receiverDialNumber("123phone"))
        assertEquals(null, receiverDialNumber("##"))
        assertEquals("+989123456789", receiverDialNumber("+۹۸ (۹۱۲) ۳۴۵-۶۷۸۹"))
        assertEquals("123", receiverDialNumber("123"))
        assertEquals("*123#", receiverDialNumber("*123#"))
    }

    @Test fun nativePhoneOnlyAcceptsTheCurrentControllableRingingCall() {
        val state = ReceiverState
        try {
            state.paired = true
            state.connected = true
            state.inCall = ReceivedCall("new", "", 0, "ringing")
            assertFalse(state.canPresentIncoming("new"))
            state.canControl = true
            assertTrue(state.canPresentIncoming("new"))
            assertFalse(state.canPresentIncoming("old"))
            state.inCall = state.inCall?.copy(state = "active")
            assertFalse(state.canPresentIncoming("new"))
            state.inCall = null
            assertFalse(state.canPresentIncoming(null))
        } finally {
            state.paired = false
            state.connected = false
            state.canControl = false
            state.inCall = null
        }
    }

    @Test fun contactAndConversationUseTheSameRecipientAcrossPersianDigitsAndFormatting() {
        val number = "+۹۸ (۹۱۲) ۳۴۵-۶۷۸۹"
        val contact = ReceivedContact("1", "مریم", listOf(number))
        val data = ReceiverData(contacts = listOf(contact))
        assertEquals("+989123456789", conversationKey(number))
        assertEquals("مریم", data.name("+989123456789", "?"))
        assertEquals("Bank123", conversationKey("Bank123"))
        assertEquals(null, smsRecipient("Bank123"))
        assertEquals(null, smsRecipient("123"))
        assertEquals("?", data.name("", "?"))
    }

    @Test fun repeatedOutgoingTextsMatchOnlyNewOutgoingCopiesOnce() {
        val old = ReceivedSms("old", "09123456789", "Hello", 1, "out")
        val failed = SmsAttempt(old.copy(id = "failed"), "The sending phone could not send this SMS.")
        val first = SmsAttempt(old.copy(id = "a"), "SMS sent.")
        val second = SmsAttempt(old.copy(id = "b"), "Sending SMS…")
        val incoming = old.copy(id = "incoming", direction = "in")
        val saved = old.copy(id = "provider", address = "۰۹۱۲ ۳۴۵ ۶۷۸۹", date = 2)
        val attempts = reconcileAttempts(listOf(failed, first, second), listOf(old), listOf(saved, incoming, old))
        assertEquals(listOf(null, saved.id, null), attempts.map { it.syncedID })
        val state = ReceiverState
        try {
            state.data = ReceiverData(messages = listOf(saved, incoming, old))
            state.attempts = attempts
            assertEquals(setOf("provider", "incoming", "old", "failed", "b"), state.visibleMessages().map { it.id }.toSet())
        } finally {
            state.attempts = emptyList()
            state.data = ReceiverData()
        }
    }

    @Test fun liveSmsWinsOverAnOlderSnapshotAndKeepsTheNewestHundred() {
        val snapshot = (1..100).map { ReceivedSms(it.toString(), "1234567", "SMS", it.toLong(), "in") }
        val changed = snapshot.first().copy(date = 101)
        val newest = changed.copy(id = "101", date = 102)
        val merged = mergeSms(listOf(changed, newest), snapshot)
        assertEquals(listOf(newest, changed), merged.take(2))
        assertEquals(100, merged.size)
        assertFalse(merged.any { it.id == "2" })
    }

    @Test fun confirmedSmsSurvivesWithoutAProviderRowAndDeletionSurvivesWhenItAppears() {
        val sent = ReceivedSms("provider", "1234567", "Hello", 5_000, "out")
        val data = ReceiverData().mergeSmsPage(listOf(sent), null)
        assertEquals(listOf(sent), data.messages)
        val fallback = sent.copy(id = "sent:request")
        assertEquals(listOf(fallback), ReceiverData().mergeSmsPage(listOf(fallback), null).messages)
        val provider = sent.copy(date = 5_200, row = 10)
        assertEquals(listOf(provider), data.mergeSmsPage(listOf(provider), null).messages)
        val deleted = data.copy(messages = emptyList(), smsLocal = data.smsLocal.deleting(setOf(sent.id)))
        val separate = provider.copy(id = "separate", row = 11)
        val synced = deleted.mergeSmsPage(listOf(provider, separate), null)
        assertEquals(listOf(separate), synced.messages)
        assertTrue(provider.id in synced.smsLocal.deleted)
    }

    @Test fun identicalSendReceiptsClaimDifferentProviderRowsAcrossPages() {
        val first = ReceivedSms("sent:first", "1234567", "Hello", 5_000, "out")
        val second = first.copy(id = "sent:second", date = 5_200)
        val fixed = first.copy(id = "exact", row = 10, confirmedRequest = "exact-request")
        val fixture = ReceiverData(messages = listOf(second, fixed, first), smsLocal = SmsLocal(starred = setOf(first.id)))
        val provider1 = first.copy(id = "one", date = 5_100, row = 11)
        val provider2 = provider1.copy(id = "two", date = 5_300, row = 12)
        val firstPage = fixture.mergeSmsPage(listOf(provider1), SmsCursor(5_100, 11))
        assertEquals("first", firstPage.messages.single { it.id == provider1.id }.confirmedRequest)
        assertTrue(firstPage.messages.any { it.id == second.id })
        assertEquals(setOf(provider1.id), firstPage.smsLocal.starred)
        val secondPage = firstPage.mergeSmsPage(listOf(provider1, provider2), SmsCursor(5_300, 12))
        assertEquals(mapOf("two" to "second", "one" to "first", "exact" to "exact-request"),
            secondPage.messages.associate { it.id to it.confirmedRequest })
    }

    @Test fun lateLiveSmsKeepsItsProviderRowAndReadStatus() {
        val row = ReceivedSms("id", "1234567", "Hello", 5_000, "in", row = 10, read = true)
        val live = row.copy(date = 5_200, row = null, read = false)
        assertEquals(listOf(row), ReceiverData(messages = listOf(row)).mergeSmsPage(listOf(live), null).messages)
        assertEquals(listOf(row.copy(read = false)), ReceiverData(messages = listOf(row))
            .mergeSmsPage(listOf(row.copy(read = false)), null).messages)
    }

    @Test fun importedHistoryMatchesOneLiveCallAndKeepsItsDuration() {
        val live = ReceivedCall("live", "1234567", 20_000, "ended", kind = CallKind.OUTGOING)
        val history = live.copy(id = "history:42", date = 19_000, duration = 60)
        val other = live.copy(id = "other", date = 60_000)
        val data = ReceiverData(calls = listOf(live, other), importedCalls = listOf(history))
        assertEquals(listOf(other, history), data.recentCalls)
    }

    @Test fun closingAnInterruptedCallLetsImportedHistoryReplaceIt() {
        val interrupted = ReceivedCall("interrupted", "1234567", 20_000, "active", kind = CallKind.OUTGOING)
        val other = interrupted.copy(id = "other", date = 50_000)
        val imported = interrupted.copy(id = "history:42", state = "ended", duration = 60)
        val data = ReceiverData(calls = listOf(interrupted, other), importedCalls = listOf(imported))

        assertEquals(listOf(other, imported), data.closeCallHistory(matching = interrupted.id).recentCalls)
    }

    @Test fun smsSizeUsesTheSendersUtf8ByteLimit() {
        assertTrue(Wire.validSmsBody("س".repeat(512)))
        assertFalse(Wire.validSmsBody("س".repeat(513)))
        assertTrue(Wire.validSmsBody("a".repeat(1024)))
        assertFalse(Wire.validSmsBody("   "))
    }

    @Test fun simulatedCallsFromOlderSendersAreIgnored() {
        val ringing = org.json.JSONObject().put("type", "call").put("id", "test").put("state", "ringing")
        assertEquals("test", ringing.call()?.id)
        org.junit.Assert.assertNull(ringing.put("simulated", true).call())
    }
}
