package app.ezcall.android

import org.junit.Assert.*
import org.junit.Test

class DialSuggestionsTest {
    @Test fun bilingualLookup() {
        val entries = listOf(DialEntry("علی", "+98 912 222 3344", false), DialEntry("M Sara", "4567", true))
        assertEquals("علی", dialHits(entries, "۹۸۷").single().entry.name)
        assertEquals("علی", dialHits(entries, "0912").single().entry.name)
        assertEquals(2, dialHits(entries, "72").single().start)
        assertTrue(dialHits(entries, "*72#").isEmpty())
    }
}
