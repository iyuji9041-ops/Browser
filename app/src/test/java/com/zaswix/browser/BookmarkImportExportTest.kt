package com.zaswix.browser

import com.zaswix.browser.data.BookmarkItem
import com.zaswix.browser.data.BookmarkRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class BookmarkImportExportTest {

    @Test
    fun `netscape html export escapes special characters and preserves folders`() {
        val items = listOf(
            BookmarkItem(
                title = "Docs & <Guides> \"1\"",
                url = "https://example.com/search?a=1&b=2",
                folder = "Dev & Ops",
                createdAt = 1_700_000_000_000L,
            ),
            BookmarkItem(
                title = "Home",
                url = "https://mozilla.org/",
                folder = BookmarkRepository.DEFAULT_FOLDER,
                createdAt = 1_700_000_000_000L,
            ),
        )

        val html = BookmarkRepository.serializeBookmarksNetscapeHtml(items)
        assertTrue(html.contains("<!DOCTYPE NETSCAPE-Bookmark-file-1>"))
        assertTrue(html.contains("Dev &amp; Ops"))
        assertTrue(html.contains("Docs &amp; &lt;Guides&gt; &quot;1&quot;"))
        assertTrue(html.contains("HREF=\"https://example.com/search?a=1&amp;b=2\""))

        val parsed = BookmarkRepository.parseBookmarksNetscapeHtml(html)
        assertEquals(0, parsed.skippedCount)
        assertEquals(2, parsed.items.size)
        assertEquals("Dev & Ops", parsed.items[0].folder)
        assertEquals("Docs & <Guides> \"1\"", parsed.items[0].title)
        assertEquals("https://example.com/search?a=1&b=2", parsed.items[0].url)
        assertEquals(BookmarkRepository.DEFAULT_FOLDER, parsed.items[1].folder)
    }

    @Test
    fun `netscape html import rejects javascript and data urls and survives malformed html`() {
        val malformed = """
            <!DOCTYPE NETSCAPE-Bookmark-file-1>
            <DL><p>
                <DT><H3>Security
                <DL><p>
                    <DT><A HREF="javascript:alert(1)">XSS</A>
                    <DT><A HREF="  DaTa:text/html,<script>alert(1)</script>">Data</A>
                    <DT><A HREF="https://GOOD.example.com:443/">Good Site</A>
                </DL></DL></DL>
                <DT><A HREF='https://another.org/path?x=1&amp;y=2'>Another</A>
                <DT><A>Missing href</A>
        """.trimIndent()

        val parsed = BookmarkRepository.parseBookmarksNetscapeHtml(malformed)
        assertEquals(2, parsed.items.size)
        assertEquals(3, parsed.skippedCount)
        assertEquals("https://GOOD.example.com:443/", parsed.items[0].url)
        assertEquals("https://another.org/path?x=1&y=2", parsed.items[1].url)
    }

    @Test
    fun `normalizeBookmarkUrl matches case, default port, and root trailing slash`() {
        assertEquals(
            BookmarkRepository.normalizeBookmarkUrl("https://Example.COM:443/"),
            BookmarkRepository.normalizeBookmarkUrl("HTTPS://example.com"),
        )
        assertEquals(
            BookmarkRepository.normalizeBookmarkUrl("http://Example.org:80/docs"),
            BookmarkRepository.normalizeBookmarkUrl("http://example.org/docs"),
        )
        assertFalse(
            BookmarkRepository.normalizeBookmarkUrl("https://example.com/a") ==
                BookmarkRepository.normalizeBookmarkUrl("https://example.com/b"),
        )
    }

    @Test
    fun `readStreamUtf8Capped rejects payloads over 20 MB limit`() {
        val overLimit = ByteArray(1024) { 'a'.code.toByte() }
        assertThrows(BookmarkRepository.FileTooLargeException::class.java) {
            BookmarkRepository.readStreamUtf8Capped(ByteArrayInputStream(overLimit), maxBytes = 512L)
        }
    }
}
