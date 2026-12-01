package com.zaswix.browser

import com.zaswix.browser.model.OmniboxInputParser
import com.zaswix.browser.model.SearchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniboxInputParserTest {

    @Test
    fun `resolves bare domain to https url`() {
        assertEquals(
            "https://mozilla.org/en-US/",
            OmniboxInputParser.resolveInput("mozilla.org/en-US/", SearchEngine.DUCKDUCKGO),
        )
    }

    @Test
    fun `resolves search query using DuckDuckGo dark default template`() {
        assertEquals(
            "https://duckduckgo.com/?q=geckoview+android&kae=d",
            OmniboxInputParser.resolveInput("geckoview android", SearchEngine.DUCKDUCKGO),
        )
    }

    @Test
    fun `resolves search query using Brave Startpage and Google engines`() {
        assertEquals(
            "https://search.brave.com/search?q=kotlin",
            OmniboxInputParser.resolveInput("kotlin", SearchEngine.BRAVE),
        )
        assertEquals(
            "https://www.startpage.com/do/dsearch?query=kotlin",
            OmniboxInputParser.resolveInput("kotlin", SearchEngine.STARTPAGE),
        )
        assertEquals(
            "https://www.google.com/search?q=kotlin",
            OmniboxInputParser.resolveInput("kotlin", SearchEngine.GOOGLE),
        )
    }

    @Test
    fun `toggles view-source cleanly without duplicate prefix loops`() {
        val enabled = OmniboxInputParser.toggleViewSourceUrl("https://example.com")
        assertEquals("view-source:https://example.com" to true, enabled)

        val disabled = OmniboxInputParser.toggleViewSourceUrl("view-source:https://example.com")
        assertEquals("https://example.com" to false, disabled)

        val deduped = OmniboxInputParser.toggleViewSourceUrl("view-source:view-source:https://example.com")
        assertEquals("https://example.com" to false, deduped)

        assertNull(OmniboxInputParser.toggleViewSourceUrl(OmniboxInputParser.BLANK_URL))
    }

    @Test
    fun `detects localhost and ipv4 as valid urls`() {
        assertTrue(OmniboxInputParser.isLikelyUrl("localhost:8080/health"))
        assertTrue(OmniboxInputParser.isLikelyUrl("192.168.1.1"))
        assertFalse(OmniboxInputParser.isLikelyUrl("how to configure doh"))
    }
}
