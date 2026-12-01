package com.zaswix.browser

import com.zaswix.browser.data.TabGroup
import com.zaswix.browser.data.TabGroupColor
import com.zaswix.browser.data.TabStore
import com.zaswix.browser.engine.BrowserTab
import com.zaswix.browser.engine.TabManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TabGroupsPersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persisted tabs and groups roundtrip and private tabs are never persisted`() {
        val dir = tempFolder.newFolder("tabs_roundtrip")
        val store = TabStore(filesDir = dir)
        val group = TabGroup(
            id = "g-work",
            name = "Work",
            color = TabGroupColor.TEAL.argbHex,
            collapsed = true,
        )
        val tabs = listOf(
            BrowserTab(
                id = "t-1",
                title = "Docs",
                url = "https://example.com/docs",
                groupId = "g-work",
            ),
            BrowserTab(
                id = "t-2",
                title = "Home",
                url = "https://mozilla.org",
                groupId = null,
            ),
            BrowserTab(
                id = "t-private",
                title = "Secret",
                url = "https://private.example.com",
                isPrivate = true,
                groupId = "g-work",
            ),
        )

        store.save(tabs = tabs, groups = listOf(group), activeTabId = "t-1")
        val restored = store.load()

        assertEquals(1, restored.groups.size)
        assertEquals("Work", restored.groups.first().name)
        assertEquals(TabGroupColor.TEAL.argbHex, restored.groups.first().color)
        assertTrue(restored.groups.first().collapsed)

        assertEquals(2, restored.tabs.size)
        assertTrue(restored.tabs.none { it.id == "t-private" || it.isPrivate })
        assertEquals("g-work", restored.tabs.first { it.id == "t-1" }.groupId)
        assertNull(restored.tabs.first { it.id == "t-2" }.groupId)
        assertEquals("t-1", restored.activeTabId)
    }

    @Test
    fun `migrates legacy tab array without groupId or groups safely`() {
        val legacyJson = """
            [
              { "id": "old-1", "title": "Legacy", "url": "https://example.org" },
              { "id": "old-priv", "title": "Priv", "url": "https://secret.org", "isPrivate": true }
            ]
        """.trimIndent()

        val restored = TabStore.parseTabsJson(legacyJson)
        assertTrue(restored.groups.isEmpty())
        assertEquals(1, restored.tabs.size)
        assertEquals("old-1", restored.tabs.first().id)
        assertNull(restored.tabs.first().groupId)
        assertEquals("old-1", restored.activeTabId)
    }

    @Test
    fun `dangling groupId migrates to ungrouped without crashing`() {
        val jsonWithDanglingGroup = """
            {
              "version": 2,
              "activeTabId": "t-1",
              "groups": [],
              "tabs": [
                { "id": "t-1", "title": "Orphan", "url": "https://example.com", "groupId": "missing-group" }
              ]
            }
        """.trimIndent()

        val restored = TabStore.parseTabsJson(jsonWithDanglingGroup)
        assertEquals(1, restored.tabs.size)
        assertNull(restored.tabs.first().groupId)
    }

    @Test
    fun `expandGroupForTab expands collapsed group when its normal tab becomes active`() {
        val groups = listOf(
            TabGroup(id = "g1", name = "One", collapsed = true),
            TabGroup(id = "g2", name = "Two", collapsed = true),
        )
        val tabInG1 = BrowserTab(id = "t1", groupId = "g1", isPrivate = false)
        val expanded = TabManager.expandGroupForTab(groups, tabInG1)

        assertFalse(expanded.first { it.id == "g1" }.collapsed)
        assertTrue(expanded.first { it.id == "g2" }.collapsed)
    }
}
