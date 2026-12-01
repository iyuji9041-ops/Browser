package com.zaswix.browser.data

import android.content.Context
import androidx.core.util.AtomicFile
import com.zaswix.browser.engine.BrowserTab
import com.zaswix.browser.engine.TabCrashState
import com.zaswix.browser.model.OmniboxInputParser
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class TabGroupColor(val argbHex: Long, val displayName: String) {
    BLUE(0xFF4C8BF5L, "Blue"),
    TEAL(0xFF26A69AL, "Teal"),
    GREEN(0xFF66BB6AL, "Green"),
    AMBER(0xFFFFCA28L, "Amber"),
    CORAL(0xFFEF5350L, "Coral"),
    PURPLE(0xFFAB47BCL, "Purple"),
}

data class TabGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val color: Long = TabGroupColor.BLUE.argbHex,
    val collapsed: Boolean = false,
)

data class RestoredTabsSnapshot(
    val tabs: List<BrowserTab>,
    val groups: List<TabGroup>,
    val activeTabId: String?,
)

/**
 * Atomic JSON persistence for normal (non-private) tabs and tab groups.
 * Private tabs are strictly excluded so Incognito sessions never hit disk, and legacy
 * tab snapshots missing `groups` or `groupId` migrate cleanly as ungrouped tabs.
 */
class TabStore internal constructor(
    filesDir: File,
    private val sessionStateDecoder: (String) -> GeckoSession.SessionState? = { raw ->
        runCatching { GeckoSession.SessionState.fromString(raw) }.getOrNull()
    },
) {
    constructor(context: Context) : this(context.applicationContext.filesDir)

    private val tabsFile = AtomicFile(File(filesDir, TABS_FILE_NAME))
    private val lock = Any()

    fun load(): RestoredTabsSnapshot = synchronized(lock) {
        if (!tabsFile.baseFile.exists()) {
            return@synchronized RestoredTabsSnapshot(emptyList(), emptyList(), null)
        }
        return@synchronized runCatching {
            val raw = String(tabsFile.readFully(), StandardCharsets.UTF_8)
            parseTabsJson(raw, sessionStateDecoder)
        }.getOrElse {
            RestoredTabsSnapshot(emptyList(), emptyList(), null)
        }
    }

    fun save(
        tabs: List<BrowserTab>,
        groups: List<TabGroup>,
        activeTabId: String?,
    ) = synchronized(lock) {
        val payload = serializeTabsJson(tabs, groups, activeTabId)
        runCatching {
            val stream = tabsFile.startWrite()
            try {
                stream.write(payload.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                tabsFile.finishWrite(stream)
            } catch (e: Throwable) {
                tabsFile.failWrite(stream)
                throw e
            }
        }
    }

    fun clear() = synchronized(lock) {
        runCatching { tabsFile.delete() }
    }

    companion object {
        internal const val TABS_FILE_NAME = "zaswix_tabs.json"
        private const val SCHEMA_VERSION = 2

        internal fun serializeTabsJson(
            tabs: List<BrowserTab>,
            groups: List<TabGroup>,
            activeTabId: String?,
        ): String {
            // Never persist private/Incognito tabs or allow them inside groups.
            val normalTabs = tabs.filter { !it.isPrivate }
            val validGroupIds = groups.mapTo(HashSet()) { it.id }

            val groupsArray = JSONArray()
            groups.forEach { group ->
                groupsArray.put(
                    JSONObject()
                        .put("id", group.id)
                        .put("name", group.name)
                        .put("color", group.color)
                        .put("collapsed", group.collapsed),
                )
            }

            val tabsArray = JSONArray()
            normalTabs.forEach { tab ->
                val cleanGroupId = tab.groupId?.takeIf { validGroupIds.contains(it) }
                tabsArray.put(
                    JSONObject()
                        .put("id", tab.id)
                        .put("title", tab.title)
                        .put("url", tab.url)
                        .put("isDesktopMode", tab.isDesktopMode)
                        .put("isViewSource", tab.isViewSource)
                        .put("isReadingMode", tab.isReadingMode)
                        .put("groupId", cleanGroupId ?: JSONObject.NULL)
                        .put("sessionState", tab.sessionState?.toString() ?: JSONObject.NULL),
                )
            }

            val resolvedActiveId = activeTabId?.takeIf { id -> normalTabs.any { it.id == id } }
                ?: normalTabs.firstOrNull()?.id

            return JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("activeTabId", resolvedActiveId ?: JSONObject.NULL)
                .put("groups", groupsArray)
                .put("tabs", tabsArray)
                .toString()
        }

        internal fun parseTabsJson(
            rawJson: String,
            sessionStateDecoder: (String) -> GeckoSession.SessionState? = { null },
        ): RestoredTabsSnapshot {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) {
                return RestoredTabsSnapshot(emptyList(), emptyList(), null)
            }

            // Support both modern object schema and legacy plain-array tab snapshots.
            val rootObj: JSONObject?
            val tabsArray: JSONArray
            when {
                trimmed.startsWith("[") -> {
                    rootObj = null
                    tabsArray = JSONArray(trimmed)
                }
                trimmed.startsWith("{") -> {
                    rootObj = JSONObject(trimmed)
                    tabsArray = rootObj.optJSONArray("tabs") ?: JSONArray()
                }
                else -> return RestoredTabsSnapshot(emptyList(), emptyList(), null)
            }

            val groups = buildList {
                val groupsArray = rootObj?.optJSONArray("groups") ?: JSONArray()
                val seenIds = HashSet<String>()
                for (i in 0 until groupsArray.length()) {
                    val obj = groupsArray.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isEmpty() || !seenIds.add(id)) continue
                    val name = obj.optString("name").trim().ifEmpty { "Group" }
                    val color = obj.optLong("color", TabGroupColor.BLUE.argbHex)
                    val collapsed = obj.optBoolean("collapsed", false)
                    add(TabGroup(id = id, name = name, color = color, collapsed = collapsed))
                }
            }
            val validGroupIds = groups.mapTo(HashSet()) { it.id }

            val tabs = buildList {
                val seenTabIds = HashSet<String>()
                for (i in 0 until tabsArray.length()) {
                    val obj = tabsArray.optJSONObject(i) ?: continue
                    // Defense-in-depth: skip any private tab if an older snapshot contained one.
                    if (obj.optBoolean("isPrivate", false)) continue
                    val id = obj.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
                    if (!seenTabIds.add(id)) continue
                    val url = obj.optString("url").trim().ifEmpty { OmniboxInputParser.BLANK_URL }
                    val title = obj.optString("title").trim().ifEmpty { "New Tab" }
                    // Migrate missing or dangling groupId cleanly to ungrouped (null).
                    val rawGroupId = if (obj.isNull("groupId")) {
                        null
                    } else {
                        obj.optString("groupId").trim().takeIf { it.isNotEmpty() && validGroupIds.contains(it) }
                    }
                    val rawSessionState = if (obj.isNull("sessionState")) {
                        null
                    } else {
                        obj.optString("sessionState").takeIf { it.isNotBlank() }
                    }
                    val restoredState = rawSessionState?.let { sessionStateDecoder(it) }
                    add(
                        BrowserTab(
                            id = id,
                            title = title,
                            url = url,
                            isDesktopMode = obj.optBoolean("isDesktopMode", false),
                            isViewSource = obj.optBoolean("isViewSource", OmniboxInputParser.isViewSourceUrl(url)),
                            isPrivate = false,
                            isReadingMode = obj.optBoolean("isReadingMode", false),
                            groupId = rawGroupId,
                            sessionState = restoredState,
                            isHibernated = true,
                            crashState = TabCrashState.NONE,
                            isSecure = OmniboxInputParser.isSecureUrl(url),
                        ),
                    )
                }
            }

            val rawActiveId = rootObj?.takeIf { !it.isNull("activeTabId") }
                ?.optString("activeTabId")
                ?.trim()
                ?.takeIf { candidate -> tabs.any { it.id == candidate } }
                ?: tabs.firstOrNull()?.id

            return RestoredTabsSnapshot(
                tabs = tabs,
                groups = groups,
                activeTabId = rawActiveId,
            )
        }
    }
}
