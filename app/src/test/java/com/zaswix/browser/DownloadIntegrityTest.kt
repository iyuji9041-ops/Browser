package com.zaswix.browser

import com.zaswix.browser.engine.DownloadForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadIntegrityTest {

    @Test
    fun `isDownloadComplete rejects truncated or oversized part files when totalBytes is known`() {
        assertTrue(DownloadForegroundService.isDownloadComplete(partFileLength = 1024L, totalBytes = 1024L))
        assertFalse(DownloadForegroundService.isDownloadComplete(partFileLength = 512L, totalBytes = 1024L))
        assertFalse(DownloadForegroundService.isDownloadComplete(partFileLength = 0L, totalBytes = 1024L))
        assertFalse(DownloadForegroundService.isDownloadComplete(partFileLength = 2048L, totalBytes = 1024L))
    }

    @Test
    fun `isDownloadComplete accepts unknown totalBytes`() {
        assertTrue(DownloadForegroundService.isDownloadComplete(partFileLength = 4096L, totalBytes = -1L))
        assertTrue(DownloadForegroundService.isDownloadComplete(partFileLength = 0L, totalBytes = 0L))
    }

    @Test
    fun `parseTotalFromContentRange parses standard, suffix, wildcard, and invalid headers`() {
        assertEquals(1024L, DownloadForegroundService.parseTotalFromContentRange("bytes 0-511/1024"))
        assertEquals(1024L, DownloadForegroundService.parseTotalFromContentRange("bytes 512-1023/1024"))
        assertEquals(2048L, DownloadForegroundService.parseTotalFromContentRange("bytes */2048"))
        assertEquals(-1L, DownloadForegroundService.parseTotalFromContentRange("bytes 0-511/*"))
        assertEquals(-1L, DownloadForegroundService.parseTotalFromContentRange(null))
        assertEquals(-1L, DownloadForegroundService.parseTotalFromContentRange(""))
        assertEquals(-1L, DownloadForegroundService.parseTotalFromContentRange("invalid"))
        assertEquals(-1L, DownloadForegroundService.parseTotalFromContentRange("bytes 0-1/-5"))
    }

    @Test
    fun `resolveIfRangeHeader prefers ETag over Last-Modified and ignores blanks`() {
        assertEquals(
            "\"abc-123\"",
            DownloadForegroundService.resolveIfRangeHeader(
                etag = " \"abc-123\" ",
                lastModified = "Wed, 21 Oct 2015 07:28:00 GMT",
            ),
        )
        assertEquals(
            "Wed, 21 Oct 2015 07:28:00 GMT",
            DownloadForegroundService.resolveIfRangeHeader(
                etag = "   ",
                lastModified = " Wed, 21 Oct 2015 07:28:00 GMT ",
            ),
        )
        assertEquals(
            "\"only-etag\"",
            DownloadForegroundService.resolveIfRangeHeader(
                etag = "\"only-etag\"",
                lastModified = null,
            ),
        )
        assertNull(DownloadForegroundService.resolveIfRangeHeader(etag = null, lastModified = ""))
        assertNull(DownloadForegroundService.resolveIfRangeHeader(etag = " ", lastModified = "  "))
    }
}
