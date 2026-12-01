package com.zaswix.browser

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import com.zaswix.browser.model.SearchEngine
import com.zaswix.browser.util.IncomingIntentHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IncomingIntentHelperTest {

    private val ownPkg = "com.zaswix.browser"

    @Test
    fun `VIEW allows http, https, and own FileProvider content uri`() {
        val httpIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/page"))
        assertEquals(
            "https://example.com/page",
            IncomingIntentHelper.resolveIntent(httpIntent, SearchEngine.DUCKDUCKGO, ownPkg)?.url,
        )

        val ownContent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("content://com.zaswix.browser.fileprovider/downloads/test.html"),
        )
        assertEquals(
            "content://com.zaswix.browser.fileprovider/downloads/test.html",
            IncomingIntentHelper.resolveIntent(ownContent, SearchEngine.DUCKDUCKGO, ownPkg)?.url,
        )
    }

    @Test
    fun `VIEW rejects javascript, file, data, and external content uris`() {
        val jsIntent = Intent(Intent.ACTION_VIEW, Uri.parse("javascript:alert(1)"))
        assertNull(IncomingIntentHelper.resolveIntent(jsIntent, SearchEngine.DUCKDUCKGO, ownPkg))

        val fileIntent = Intent(Intent.ACTION_VIEW, Uri.parse("file:///sdcard/Download/index.html"))
        assertNull(IncomingIntentHelper.resolveIntent(fileIntent, SearchEngine.DUCKDUCKGO, ownPkg))

        val externalContent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("content://com.other.app.provider/secret.html"),
        )
        assertNull(IncomingIntentHelper.resolveIntent(externalContent, SearchEngine.DUCKDUCKGO, ownPkg))
    }

    @Test
    fun `ACTION_WEB_SEARCH resolves query via search engine and blocks unsafe schemes`() {
        val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, "geckoview android")
        }
        assertEquals(
            "https://duckduckgo.com/?q=geckoview+android&kae=d",
            IncomingIntentHelper.resolveIntent(searchIntent, SearchEngine.DUCKDUCKGO, ownPkg)?.url,
        )

        val unsafeQuery = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, "javascript:alert(document.cookie)")
        }
        assertNull(IncomingIntentHelper.resolveIntent(unsafeQuery, SearchEngine.DUCKDUCKGO, ownPkg))
    }

    @Test
    fun `ACTION_SEND opens urls, converts plain text to search, and rejects unsafe schemes`() {
        val urlShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "mozilla.org/en-US/")
        }
        assertEquals(
            "https://mozilla.org/en-US/",
            IncomingIntentHelper.resolveIntent(urlShare, SearchEngine.DUCKDUCKGO, ownPkg)?.url,
        )

        val textShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "kotlin compose tutorial")
        }
        assertEquals(
            "https://duckduckgo.com/?q=kotlin+compose+tutorial&kae=d",
            IncomingIntentHelper.resolveIntent(textShare, SearchEngine.DUCKDUCKGO, ownPkg)?.url,
        )

        val fileShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "file:///etc/passwd")
        }
        assertNull(IncomingIntentHelper.resolveIntent(fileShare, SearchEngine.DUCKDUCKGO, ownPkg))
    }
}
