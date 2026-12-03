package com.zaswix.browser

import com.zaswix.browser.data.BookmarkItem
import com.zaswix.browser.data.BrowserPreferences
import com.zaswix.browser.data.DohMode
import com.zaswix.browser.data.DohProvider
import com.zaswix.browser.data.HistoryEntry
import com.zaswix.browser.data.PrivacyPreferences
import com.zaswix.browser.engine.SearchSuggestionProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase1FixesTest {

    @Test
    fun `doh defaults to OFF for fast native DNS and validates custom https endpoints`() {
        val defaults = PrivacyPreferences()
        assertFalse(defaults.dohEnabled)
        assertEquals(DohMode.OFF, defaults.dohMode)

        assertEquals(
            "https://dns.custom.net/dns-query",
            BrowserPreferences.sanitizeDohUrl("  https://dns.custom.net/dns-query "),
        )
        assertEquals("", BrowserPreferences.sanitizeDohUrl("http://insecure.example/dns-query"))
        assertEquals("", BrowserPreferences.sanitizeDohUrl("not a url"))

        assertEquals(
            DohProvider.MULLVAD.uri,
            BrowserPreferences.resolveEffectiveDohUri(DohProvider.CUSTOM, "http://bad"),
        )
        assertEquals(
            DohProvider.QUAD9.uri,
            BrowserPreferences.resolveEffectiveDohUri(DohProvider.QUAD9, ""),
        )
    }

    @Test
    fun `search suggestions return local bookmark and history matches from single character`() {
        val bookmarks = listOf(
            BookmarkItem(id = "b1", title = "GitHub", url = "https://github.com", createdAt = 1L),
        )
        val history = listOf(
            HistoryEntry(id = "h1", title = "Kotlin Docs", url = "https://kotlinlang.org", visitedAt = 2L),
        )

        val singleChar = SearchSuggestionProvider.buildLocalSuggestions("k", bookmarks, history)
        assertEquals(1, singleChar.size)
        assertEquals("Kotlin Docs", singleChar.first().title)

        val empty = SearchSuggestionProvider.buildLocalSuggestions("   ", bookmarks, history)
        assertTrue(empty.isEmpty())

        val parsed = SearchSuggestionProvider.parseOpenSearchJson(
            """["kotlin",["kotlin android","kotlin coroutines"]]""",
        )
        assertEquals(listOf("kotlin android", "kotlin coroutines"), parsed)
    }
}
