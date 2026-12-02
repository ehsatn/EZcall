package app.ezcall.receiver

import app.ezcall.android.SmsCursor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverContactsTest {
    @Test fun revocationClearsOnlyTheDeniedData() {
        val message = ReceivedSms("sms", "123", "test", 42, "in")
        val contact = ReceivedContact("42", "Contact", listOf("123"))
        val original = ReceiverData(
            calls = listOf(ReceivedCall("call", "123", 42, "ended", false)),
            messages = listOf(message), smsCursor = SmsCursor(42, 1),
            smsWorkflow = true, smsLocal = SmsLocal(mirrorRead = true, pending = setOf("sms")),
            contacts = listOf(contact), contactsVersion = "history", favoriteContacts = setOf("42")
        )
        val noTexts = original.retainSharedData(false, null)
        assertEquals(original.copy(messages = emptyList(), smsCursor = null, smsWorkflow = false, smsLocal = SmsLocal()), noTexts)
        assertEquals(original.copy(contacts = emptyList(), contactsVersion = null, favoriteContacts = emptySet()),
            original.retainSharedData(true, false))
        assertEquals(original, original.retainSharedData(null, null))
    }

    @Test fun findsFormattedNumbersAndKeepsLegacyContactIdentity() {
        val legacy = ReceivedContact("42", "آزمایشی", listOf("+98 (912) 1234567"))
        assertTrue(legacy.matches("آزمایشی"))
        assertTrue(legacy.matches("۹۱۲ ۱۲۳"))
        assertFalse(legacy.matches("wrong"))
        assertEquals("42", legacy.favoriteKey)
        val upgraded = legacy.copy(contactKey = "stable", revision = "first")
        assertEquals(upgraded.favoriteKey, upgraded.copy(name = "New name", revision = "second").favoriteKey)
        assertEquals(setOf("stable"), retainContactFavorites(listOf(legacy), listOf(upgraded), setOf("42")))
        assertTrue(retainContactFavorites(listOf(legacy), listOf(upgraded.copy(name = "A different contact")),
            setOf("42")).isEmpty())
    }
}
