package com.zaswix.browser

import com.zaswix.browser.data.MediaDetectionRepository
import com.zaswix.browser.engine.BrowserTab
import com.zaswix.browser.engine.RawDetectedMedia
import com.zaswix.browser.engine.TabManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMemoryStartupTest {

    @Test
    fun `LRU background retention keeps active tab separate and retains most recent N background tabs`() {
        val tabs = listOf(
            BrowserTab(id = "t-old", url = "https://old.example", lastActiveAt = 100L),
            BrowserTab(id = "t-mid", url = "https://mid.example", lastActiveAt = 200L),
            BrowserTab(id = "t-recent", url = "https://recent.example", lastActiveAt = 300L),
            BrowserTab(id = "t-active", url = "https://active.example", lastActiveAt = 400L),
        )

        val retainedModerate = TabManager.selectRetainedBackgroundTabIds(
            tabs = tabs,
            activeTabId = "t-active",
            keepBackgroundCount = 2,
            requireNonNullState = false,
        )
        assertEquals(setOf("t-recent", "t-mid"), retainedModerate)
        assertFalse(retainedModerate.contains("t-old"))
        assertFalse(retainedModerate.contains("t-active"))

        val retainedCritical = TabManager.selectRetainedBackgroundTabIds(
            tabs = tabs,
            activeTabId = "t-active",
            keepBackgroundCount = 0,
            requireNonNullState = false,
        )
        assertTrue(retainedCritical.isEmpty())
    }

    @Test
    fun `trimInactiveTabs clears background tab media while preserving active tab media`() {
        val repo = MediaDetectionRepository(scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        repo.onCandidateDetected(
            RawDetectedMedia(
                tabId = "tab-1",
                isPrivate = false,
                url = "https://example.com/drm1.m3u8",
                kind = "hls",
                title = "Active Video",
                poster = "",
                pageUrl = "https://example.com/1",
                frameUrl = "",
                durationSeconds = -1.0,
                drm = true,
                playbackStarted = true,
                userAgent = "UA",
            ),
        )
        repo.onCandidateDetected(
            RawDetectedMedia(
                tabId = "tab-2",
                isPrivate = false,
                url = "https://example.com/drm2.m3u8",
                kind = "hls",
                title = "Background Video",
                poster = "",
                pageUrl = "https://example.com/2",
                frameUrl = "",
                durationSeconds = -1.0,
                drm = true,
                playbackStarted = false,
                userAgent = "UA",
            ),
        )

        repo.trimInactiveTabs(activeTabId = "tab-1")
        assertTrue(repo.mediaByTab.value.containsKey("tab-1"))
        assertFalse(repo.mediaByTab.value.containsKey("tab-2"))
    }

    @Test
    fun `MemoryTrimDispatcher holds strong listener until unregistered`() {
        var receivedLevel = -1
        MemoryTrimDispatcher.register { level -> receivedLevel = level }
        MemoryTrimDispatcher.dispatch(80)
        assertEquals(80, receivedLevel)

        MemoryTrimDispatcher.unregister()
        receivedLevel = -1
        MemoryTrimDispatcher.dispatch(60)
        assertEquals(-1, receivedLevel)
    }
}
