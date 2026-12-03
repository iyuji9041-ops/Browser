package com.zaswix.browser

import com.zaswix.browser.data.DetectedMediaType
import com.zaswix.browser.data.MediaDetectionRepository
import com.zaswix.browser.engine.RawDetectedMedia
import com.zaswix.browser.engine.YtDlpMediaEngine
import com.zaswix.browser.engine.YtDlpMediaEngine.YtDlpFormatSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YtDlpMediaEngineTest {

    @Test
    fun `recognizes watch URLs on YouTube and streaming sites while skipping home feeds`() {
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://m.youtube.com/watch?v=abc123"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://www.youtube.com/shorts/xyz987"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://youtu.be/dQw4w9WgXcQ"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://vimeo.com/123456789"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://www.instagram.com/reel/C9xyz/"))
        assertTrue(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://x.com/user/status/1234567890"))

        assertFalse(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://www.youtube.com/"))
        assertFalse(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://m.youtube.com/feed/subscriptions"))
        assertFalse(YtDlpMediaEngine.isKnownVideoPlatformUrl("https://www.google.com/search?q=cats"))
        assertFalse(YtDlpMediaEngine.isKnownVideoPlatformUrl("about:blank"))
    }

    @Test
    fun `builds resolution and audio variants from extracted VideoFormat list`() {
        val pageUrl = "https://www.youtube.com/watch?v=test"
        val audioFmt = YtDlpFormatSummary(
            vcodec = "none",
            acodec = "mp4a.40.2",
            height = 0,
            sizeBytes = 4L * 1024L * 1024L,
        )
        val video720 = YtDlpFormatSummary(
            vcodec = "avc1",
            acodec = "none",
            height = 720,
            sizeBytes = 20L * 1024L * 1024L,
        )
        val video1080 = YtDlpFormatSummary(
            vcodec = "avc1",
            acodec = "none",
            height = 1080,
            sizeBytes = 45L * 1024L * 1024L,
        )

        val variants = YtDlpMediaEngine.buildVariantsFromFormatSummaries(
            pageUrl = pageUrl,
            formats = listOf(audioFmt, video720, video1080),
        )

        assertTrue(variants.first().label.startsWith("1080p MP4"))
        assertEquals("720p", variants[1].resolution)
        assertTrue(variants.any { it.audioFormat == "m4a" })
        assertTrue(variants.any { it.audioFormat == "mp3" })
    }

    @Test
    fun `repository surfaces ytdlp candidates immediately without HEAD probe and updates SPA title`() {
        val repo = MediaDetectionRepository(scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val watchUrl = "https://m.youtube.com/watch?v=demo123"
        repo.onCandidateDetected(
            RawDetectedMedia(
                tabId = "tab-yt",
                isPrivate = false,
                url = watchUrl,
                kind = "ytdlp",
                title = "Loading...",
                poster = "",
                pageUrl = watchUrl,
                frameUrl = watchUrl,
                durationSeconds = -1.0,
                drm = false,
                playbackStarted = false,
                userAgent = "Mozilla/5.0",
            ),
        )

        val detected = repo.mediaByTab.value["tab-yt"].orEmpty()
        assertEquals(1, detected.size)
        assertEquals(DetectedMediaType.YTDLP, detected.first().mediaType)
        assertTrue(detected.first().hlsVariants.isNotEmpty())

        repo.updateTitleForPage("tab-yt", watchUrl, "My YouTube Video")
        assertEquals("My YouTube Video", repo.mediaByTab.value["tab-yt"]!!.first().title)
    }

    @Test
    fun `sanitizeUrl canonicalizes YouTube watch, shorts, and live links`() {
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            YtDlpMediaEngine.sanitizeUrl("https://youtu.be/dQw4w9WgXcQ?si=abc123"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=xyz987",
            YtDlpMediaEngine.sanitizeUrl("https://m.youtube.com/shorts/xyz987?feature=share"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=live123",
            YtDlpMediaEngine.sanitizeUrl("https://www.youtube.com/live/live123?pp=test"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=abc123",
            YtDlpMediaEngine.sanitizeUrl("https://m.youtube.com/watch?v=abc123&list=RDabc123&index=2"),
        )
    }

    @Test
    fun `detects outdated extractor errors and formats engine status cleanly`() {
        assertTrue(YtDlpMediaEngine.looksLikeOutdatedExtractorError("WARNING: Your yt-dlp version is older than 90 days"))
        assertTrue(YtDlpMediaEngine.looksLikeOutdatedExtractorError("ERROR: Unable to extract nsig function"))
        assertTrue(YtDlpMediaEngine.looksLikeOutdatedExtractorError("HTTP Error 403: Forbidden"))
        assertFalse(YtDlpMediaEngine.looksLikeOutdatedExtractorError("User cancelled download"))

        assertEquals(
            "yt-dlp v2026.12.02.020153 (Python 3.12)",
            YtDlpMediaEngine.formatEngineStatusLabel("2026.12.02.020153"),
        )
        assertEquals(
            "yt-dlp (Bundled • Tap OTA Update)",
            YtDlpMediaEngine.formatEngineStatusLabel(null),
        )
    }

    @Test
    fun `format selectors include best fallback and Netscape cookie export avoids deprecated header`() {
        assertTrue(YtDlpMediaEngine.DEFAULT_VIDEO_SELECTOR.endsWith("/best"))
        assertTrue(YtDlpMediaEngine.videoSelectorForMaxHeight(720).endsWith("/best"))
        assertTrue(
            YtDlpMediaEngine.looksLikeRequestedFormatUnavailable(
                "ERROR: [generic] clip: Requested format is not available. Use --list-formats",
            ),
        )

        val netscape = YtDlpMediaEngine.formatNetscapeCookieContents(
            pageUrl = "https://example.com/watch/123",
            rawCookie = "session_id=abc123; theme=dark",
        )
        assertTrue(netscape.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(netscape.contains(".example.com\tTRUE\t/\tTRUE\t2147483647\tsession_id\tabc123"))
        assertTrue(netscape.contains(".example.com\tTRUE\t/\tTRUE\t2147483647\ttheme\tdark"))
    }
}
