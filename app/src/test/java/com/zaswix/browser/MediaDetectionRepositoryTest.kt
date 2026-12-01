package com.zaswix.browser

import com.zaswix.browser.data.DetectedMediaType
import com.zaswix.browser.data.HlsPlaylistInfo
import com.zaswix.browser.data.MediaDetectionRepository
import com.zaswix.browser.engine.RawDetectedMedia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaDetectionRepositoryTest {

    @Test
    fun `content type and 150 KB filters drop non-media and tiny direct files`() {
        assertFalse(MediaDetectionRepository.isSupportedMediaContentType("text/html", "https://example.com/v.mp4"))
        assertFalse(MediaDetectionRepository.isSupportedMediaContentType("image/png", "https://example.com/poster.png"))
        assertTrue(MediaDetectionRepository.isSupportedMediaContentType("video/mp4", "https://example.com/stream"))
        assertTrue(MediaDetectionRepository.isSupportedMediaContentType("application/vnd.apple.mpegurl", "https://example.com/master.m3u8"))

        assertFalse(MediaDetectionRepository.isAcceptableDirectFileSize(50_000L))
        assertFalse(MediaDetectionRepository.isAcceptableDirectFileSize(153_599L))
        assertTrue(MediaDetectionRepository.isAcceptableDirectFileSize(153_600L))
        assertTrue(MediaDetectionRepository.isAcceptableDirectFileSize(-1L))
    }

    @Test
    fun `parses HLS master playlist variants sorted by bandwidth with resolution labels`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            low/prog.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x1080
            https://cdn.example.com/1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720
            720p/index.m3u8
        """.trimIndent()

        val parsed = MediaDetectionRepository.parseHlsPlaylist(master, "https://example.com/video/master.m3u8")
        assertTrue(parsed is HlsPlaylistInfo.Master)
        val masterInfo = parsed as HlsPlaylistInfo.Master
        assertEquals(3, masterInfo.variants.size)
        assertEquals("https://cdn.example.com/1080p/index.m3u8", masterInfo.variants[0].url)
        assertEquals("1920x1080", masterInfo.variants[0].resolution)
        assertEquals("https://example.com/video/720p/index.m3u8", masterInfo.variants[1].url)
        assertEquals("https://example.com/video/low/prog.m3u8", masterInfo.variants[2].url)
    }

    @Test
    fun `parses HLS media playlist total duration and detects SAMPLE-AES DRM`() {
        val mediaPlaylist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-KEY:METHOD=AES-128,URI="https://example.com/key.bin"
            #EXTINF:10.0,
            seg1.ts
            #EXTINF:8.5,
            seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val parsed = MediaDetectionRepository.parseHlsPlaylist(mediaPlaylist, "https://example.com/v/list.m3u8")
        assertTrue(parsed is HlsPlaylistInfo.Media)
        val mediaInfo = parsed as HlsPlaylistInfo.Media
        assertEquals(18.5, mediaInfo.totalDurationSeconds, 0.01)
        assertFalse(mediaInfo.hasUnsupportedDrm)

        val drmPlaylist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay"
            #EXTINF:6.0,
            seg1.ts
        """.trimIndent()
        val parsedDrm = MediaDetectionRepository.parseHlsPlaylist(drmPlaylist, "https://example.com/v/drm.m3u8") as HlsPlaylistInfo.Media
        assertTrue(parsedDrm.hasUnsupportedDrm)
    }

    @Test
    fun `drm candidates are capped at 30, deduplicated, and cleared per tab`() {
        val repo = MediaDetectionRepository()
        repeat(35) { index ->
            repo.onCandidateDetected(
                RawDetectedMedia(
                    tabId = "tab-1",
                    isPrivate = false,
                    url = "https://example.com/video_$index.mp4",
                    kind = "video",
                    title = "Video $index",
                    poster = "",
                    pageUrl = "https://example.com",
                    frameUrl = "https://example.com",
                    durationSeconds = 12.0,
                    drm = true,
                    playbackStarted = false,
                    userAgent = "UA",
                ),
            )
        }
        // Duplicate URL should not add another entry
        repo.onCandidateDetected(
            RawDetectedMedia(
                tabId = "tab-1",
                isPrivate = false,
                url = "https://example.com/video_0.mp4",
                kind = "video",
                title = "Video 0",
                poster = "",
                pageUrl = "https://example.com",
                frameUrl = "https://example.com",
                durationSeconds = 12.0,
                drm = true,
                playbackStarted = true,
                userAgent = "UA",
            ),
        )

        val list = repo.mediaByTab.value["tab-1"].orEmpty()
        assertEquals(MediaDetectionRepository.MAX_MEDIA_PER_TAB, list.size)
        assertEquals(DetectedMediaType.MP4, list.first().mediaType)
        assertTrue(list.first().drm)

        repo.clearTab("tab-1")
        assertTrue(repo.mediaByTab.value["tab-1"].isNullOrEmpty())
    }
}
