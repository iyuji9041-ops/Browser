package com.zaswix.browser

import com.zaswix.browser.engine.DownloadExecutor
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

    @Test
    fun `resolveFileName preserves Unicode names, blocks traversal, truncates base to 70 chars keeping extension, and falls back when blank`() {
        val hindi = DownloadExecutor.resolveFileName(
            url = "https://example.com/file",
            contentDisposition = "attachment; filename=\"हिंदी_दस्तावेज़.pdf\"",
            mimeType = "application/pdf",
        )
        assertEquals("हिंदी_दस्तावेज़.pdf", hindi)

        val traversal = DownloadExecutor.resolveFileName(
            url = "https://example.com/file",
            contentDisposition = "attachment; filename=\"../../x.txt\"",
            mimeType = "text/plain",
        )
        assertFalse(traversal.contains(".."))
        assertFalse(traversal.contains("/"))
        assertFalse(traversal.contains("\\"))
        assertTrue(traversal.endsWith("x.txt"))

        val longAscii = "a".repeat(300) + ".mp4"
        val truncatedAscii = DownloadExecutor.resolveFileName(
            url = "https://example.com/video",
            contentDisposition = "attachment; filename=\"$longAscii\"",
            mimeType = "video/mp4",
        )
        assertEquals("a".repeat(70) + ".mp4", truncatedAscii)

        val longHindi = "अ".repeat(300) + ".pdf"
        val truncatedHindi = DownloadExecutor.resolveFileName(
            url = "https://example.com/doc",
            contentDisposition = "attachment; filename=\"$longHindi\"",
            mimeType = "application/pdf",
        )
        assertEquals("अ".repeat(70) + ".pdf", truncatedHindi)

        val blankFallback = DownloadExecutor.resolveFileName(
            url = "https://example.com/",
            contentDisposition = "attachment; filename=\"   .   \"",
            mimeType = "application/octet-stream",
        )
        assertTrue(blankFallback.startsWith("download_"))
    }
}
