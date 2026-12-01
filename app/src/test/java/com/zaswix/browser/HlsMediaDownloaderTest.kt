package com.zaswix.browser

import com.zaswix.browser.engine.DownloadExecutor
import com.zaswix.browser.engine.HlsMediaDownloader
import com.zaswix.browser.engine.SimpleDashResult
import com.zaswix.browser.engine.UnsupportedMediaStreamException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HlsMediaDownloaderTest {

    @Test
    fun `parses media playlist segments with AES-128 key, sequence IV, and relative URLs`() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA-SEQUENCE:42
            #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key"
            #EXTINF:4.0,
            seg_0.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:5.0,
            https://cdn.example.com/seg_1.ts
        """.trimIndent()

        val parsed = HlsMediaDownloader.parseMediaPlaylist(playlist, "https://example.com/vod/index.m3u8")
        assertEquals(42L, parsed.mediaSequence)
        assertEquals(2, parsed.segments.size)
        assertEquals("https://example.com/vod/seg_0.ts", parsed.segments[0].url)
        assertEquals(42L, parsed.segments[0].sequenceNumber)
        assertNotNull(parsed.segments[0].key)
        assertEquals("https://example.com/vod/keys/enc.key", parsed.segments[0].key?.uri)
        assertEquals("https://cdn.example.com/seg_1.ts", parsed.segments[1].url)
        assertNull(parsed.segments[1].key)
    }

    @Test(expected = UnsupportedMediaStreamException::class)
    fun `refuses SAMPLE-AES DRM playlist cleanly`() {
        val drmPlaylist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://fairplay"
            #EXTINF:4.0,
            seg0.ts
        """.trimIndent()

        HlsMediaDownloader.parseMediaPlaylist(drmPlaylist, "https://example.com/drm.m3u8")
    }

    @Test
    fun `decrypts AES-128 CBC segment using RFC 8216 sequence IV`() {
        val key = ByteArray(16) { (it + 1).toByte() }
        val iv = HlsMediaDownloader.resolveSegmentIv(null, 500L)
        assertEquals(16, iv.size)

        val plain = "test-mpeg-ts-payload-1234567890".toByteArray()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encrypted = cipher.doFinal(plain)

        val decrypted = HlsMediaDownloader.decryptAes128Cbc(encrypted, key, iv)
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun `parses simple single BaseURL DASH MPD and rejects segmented or DRM MPD`() {
        val simpleMpd = """
            <MPD>
              <Period>
                <AdaptationSet mimeType="video/mp4">
                  <Representation id="1">
                    <BaseURL>video_1080p.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val res = HlsMediaDownloader.parseSimpleDashMpd(simpleMpd, "https://cdn.example.com/stream/manifest.mpd")
        assertTrue(res is SimpleDashResult.DirectUrl)
        assertEquals("https://cdn.example.com/stream/video_1080p.mp4", (res as SimpleDashResult.DirectUrl).url)

        val segmentedMpd = """
            <MPD><Period><AdaptationSet><SegmentTemplate media="seg_${'$'}Number${'$'}.m4s"/></AdaptationSet></Period></MPD>
        """.trimIndent()
        val unsup = HlsMediaDownloader.parseSimpleDashMpd(segmentedMpd, "https://cdn.example.com/manifest.mpd")
        assertTrue(unsup is SimpleDashResult.Unsupported)
        assertEquals("Not supported yet", (unsup as SimpleDashResult.Unsupported).reason)

        val drmMpd = """
            <MPD><Period><AdaptationSet><ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/><BaseURL>a.mp4</BaseURL></AdaptationSet></Period></MPD>
        """.trimIndent()
        assertTrue(HlsMediaDownloader.parseSimpleDashMpd(drmMpd, "https://cdn.example.com/manifest.mpd") is SimpleDashResult.DrmProtected)
    }

    @Test
    fun `resolveDetectedMediaFileName uses title and container extension instead of playlist ext`() {
        assertEquals(
            "My.Sample.Video.mp4",
            DownloadExecutor.resolveDetectedMediaFileName(
                title = "My.Sample.Video",
                url = "https://cdn.example.com/master.m3u8",
                mimeType = "video/mp4",
            ),
        )
        assertEquals(
            "Podcast Episode.mp3",
            DownloadExecutor.resolveDetectedMediaFileName(
                title = "Podcast Episode.mp3",
                url = "https://cdn.example.com/audio.mp3?token=1",
                mimeType = "audio/mpeg",
            ),
        )
    }
}
