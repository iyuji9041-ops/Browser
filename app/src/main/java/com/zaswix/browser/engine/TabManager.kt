package com.zaswix.browser.engine

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.zaswix.browser.data.BrowserRepository
import com.zaswix.browser.data.SitePermissionSetting
import com.zaswix.browser.data.SiteSettings
import com.zaswix.browser.data.SiteTrackingProtectionLevel
import com.zaswix.browser.data.TabGroup
import com.zaswix.browser.data.TabGroupColor
import com.zaswix.browser.data.TabStore
import com.zaswix.browser.model.OmniboxInputParser
import com.zaswix.browser.model.SearchEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New Tab",
    val url: String = OmniboxInputParser.BLANK_URL,
    val isDesktopMode: Boolean = false,
    val isViewSource: Boolean = false,
    val isPrivate: Boolean = false,
    val isReadingMode: Boolean = false,
    val isReadable: Boolean = false,
    val groupId: String? = null,
    val sessionState: GeckoSession.SessionState? = null,
    val isHibernated: Boolean = false,
    val crashState: TabCrashState = TabCrashState.NONE,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val isSecure: Boolean = false,
    val lastActiveAt: Long = System.currentTimeMillis(),
) {
    val isBlank: Boolean
        get() = url.isBlank() || url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true)
}

data class FindInPageState(
    val isVisible: Boolean = false,
    val query: String = "",
    val currentMatch: Int = 0,
    val totalMatches: Int = 0,
)

data class RawDetectedMedia(
    val tabId: String,
    val isPrivate: Boolean,
    val url: String,
    val kind: String,
    val title: String,
    val poster: String,
    val pageUrl: String,
    val frameUrl: String,
    val durationSeconds: Double,
    val drm: Boolean,
    val playbackStarted: Boolean,
    val userAgent: String,
)

data class TabsState(
    val tabs: List<BrowserTab> = emptyList(),
    val groups: List<TabGroup> = emptyList(),
    val activeTabId: String? = null,
    val activeSession: GeckoSession? = null,
    val findInPage: FindInPageState = FindInPageState(),
    val isFullScreen: Boolean = false,
) {
    val activeTab: BrowserTab?
        get() = tabs.firstOrNull { it.id == activeTabId }
}

/**
 * Low-RAM multi-tab engine with strict single-session hibernation, native Incognito mode,
 * built-in Dark Reader and Reading Mode messaging, Find in Page, AMO .xpi interception,
 * WebExtension session delegate binding, and complete GeckoView compatibility delegates.
 */
class TabManager(
    private val appContext: Context,
    private val runtimeProvider: () -> GeckoRuntime,
    private val repository: BrowserRepository,
    private val scope: CoroutineScope,
    private val promptDelegate: BrowserPromptDelegate,
    private val permissionDelegate: BrowserPermissionDelegate,
    private val onContextMenuRequested: (ContextMenuRequest) -> Unit = {},
    private val onDownloadRequested: (GeckoSession, WebResponse) -> Unit = { _, _ -> },
    private val onAmoExtensionInstallRequested: (uri: String) -> Unit = {},
    private val onSessionAttached: (GeckoSession) -> Unit = {},
    private val onSessionDetached: (GeckoSession) -> Unit = {},
    private val onLastPrivateTabClosed: () -> Unit = {},
    private val siteSettingsProvider: (urlOrHost: String) -> SiteSettings = { SiteSettings(host = it) },
    private val globalTextSizeProvider: () -> Int = { 100 },
    private val onMediaDetected: (RawDetectedMedia) -> Unit = {},
    private val onMediaPlaybackStarted: (tabId: String) -> Unit = {},
    private val onTabMediaCleared: (tabId: String) -> Unit = {},
    private val onMediaPageTitleUpdated: (tabId: String, url: String, title: String) -> Unit = { _, _, _ -> },
) {
    private val tabStore = TabStore(appContext)
    private val _state = MutableStateFlow(TabsState())
    val state: StateFlow<TabsState> = _state.asStateFlow()

    private var currentSession: GeckoSession? = null
    private var currentSessionTabId: String? = null
    private var activeMediaSessionDelegate: BrowserMediaSessionDelegate? = null
    private var builtInPageToolsExtension: WebExtension? = null
    private var builtInMediaExtension: WebExtension? = null
    private var activePageToolsPort: WebExtension.Port? = null
    private val pageToolsPortsByTab = ConcurrentHashMap<String, WebExtension.Port>()
    private var cookieBridgePort: WebExtension.Port? = null
    private val pendingCookieRequests = ConcurrentHashMap<String, (String) -> Unit>()
    private val cachedSessionUserAgents = ConcurrentHashMap<String, String>()
    private var darkReaderEnabled: Boolean = false
    @Volatile
    var isActiveTabScrolledToTop: Boolean = true
        private set
    @Volatile
    private var runtimeInitialized: Boolean = false
    private val runtime: GeckoRuntime
        get() = ensureRuntimeReady()

    // Tracks whether the most recent TARGET_WINDOW_NEW LoadRequest had a real user gesture so
    // unsolicited script popups reaching onNewSession can be blocked by default.
    @Volatile
    private var lastNewWindowGestureUri: String? = null

    @Volatile
    private var lastNewWindowGestureAtMs: Long = 0L

    init {
        // Defer GeckoRuntime & WebExtension initialization until warmEngine() after first frame
        // (or on-demand when an intent/navigation needs the engine immediately).
        restoreSavedTabsOrCreateDefault()
    }

    private fun restoreSavedTabsOrCreateDefault() {
        // Load persisted normal tabs & groups synchronously before MainActivity.onCreate processes
        // incoming intents so restored tabs are never clobbered by an initial external VIEW intent.
        val snapshot = tabStore.load()
        if (snapshot.tabs.isEmpty()) {
            val defaultTab = BrowserTab(isHibernated = true)
            _state.value = TabsState(
                tabs = listOf(defaultTab),
                activeTabId = defaultTab.id,
                activeSession = null,
            )
            return
        }
        val activeId = snapshot.activeTabId ?: snapshot.tabs.first().id
        val activeTab = snapshot.tabs.first { it.id == activeId }
        val expandedGroups = expandGroupForTab(snapshot.groups, activeTab)
        val restoredTabs = snapshot.tabs.map { tab ->
            if (tab.id == activeId) tab.copy(isHibernated = activeTab.isBlank) else tab.copy(isHibernated = true)
        }
        _state.value = TabsState(
            tabs = restoredTabs,
            groups = expandedGroups,
            activeTabId = activeId,
            activeSession = null,
        )
        if (expandedGroups != snapshot.groups) {
            persistTabsAsync()
        }
    }

    fun warmEngine() {
        ensureRuntimeReady()
        val activeTab = _state.value.activeTab ?: return
        if (!activeTab.isBlank && currentSession == null && activeTab.crashState == TabCrashState.NONE) {
            ensureActiveSession(activeTab)
        }
    }

    private fun ensureRuntimeReady(): GeckoRuntime {
        val rt = runtimeProvider()
        if (!runtimeInitialized) {
            runtimeInitialized = true
            ensureBuiltInPageToolsExtension(rt)
            ensureBuiltInMediaExtension(rt)
        }
        return rt
    }

    private fun persistTabsAsync() {
        val snapshot = _state.value
        scope.launch(Dispatchers.IO) {
            tabStore.save(
                tabs = snapshot.tabs,
                groups = snapshot.groups,
                activeTabId = snapshot.activeTabId,
            )
        }
    }

    private fun ensureBuiltInPageToolsExtension(rt: GeckoRuntime) {
        rt.webExtensionController.ensureBuiltIn(
            INTERNAL_READER_EXTENSION_URI,
            INTERNAL_READER_EXTENSION_ID,
        ).accept(
            { extension ->
                if (extension != null) {
                    builtInPageToolsExtension = extension
                    attachCookieBridgeMessageDelegate(extension)
                    val session = currentSession
                    val activeTabId = currentSessionTabId
                    if (session != null && activeTabId != null) {
                        attachPageToolsMessageDelegate(session, extension, activeTabId)
                    }
                }
            },
            {
                // Built-in extension unavailable in non-asset test contexts
            },
        )
    }

    private fun ensureBuiltInMediaExtension(rt: GeckoRuntime) {
        rt.webExtensionController.ensureBuiltIn(
            INTERNAL_MEDIA_EXTENSION_URI,
            INTERNAL_MEDIA_EXTENSION_ID,
        ).accept(
            { extension ->
                if (extension != null) {
                    builtInMediaExtension = extension
                    val session = currentSession
                    val tabId = currentSessionTabId
                    if (session != null && tabId != null) {
                        attachMediaDetectorMessageDelegate(session, extension, tabId)
                    }
                }
            },
            {
                // Built-in extension unavailable in non-asset test contexts
            },
        )
    }

    private fun attachCookieBridgeMessageDelegate(extension: WebExtension) {
        extension.setMessageDelegate(
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    cookieBridgePort = port
                    port.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val json = message as? JSONObject ?: return
                            val reqId = json.optString("requestId")
                            if (reqId.isNotEmpty()) {
                                val cookie = json.optString("cookie").orEmpty()
                                pendingCookieRequests.remove(reqId)?.invoke(cookie)
                            }
                        }

                        override fun onDisconnect(port: WebExtension.Port) {
                            if (cookieBridgePort === port) {
                                cookieBridgePort = null
                            }
                        }
                    })
                }
            },
            COOKIE_BRIDGE_APP_NAME,
        )
    }

    suspend fun queryCookiesForUrl(url: String, isPrivate: Boolean): String? {
        val port = cookieBridgePort ?: return null
        return withTimeoutOrNull(450L) {
            suspendCancellableCoroutine<String?> { continuation ->
                val requestId = UUID.randomUUID().toString()
                pendingCookieRequests[requestId] = { cookie ->
                    if (continuation.isActive) {
                        continuation.resume(cookie.takeIf { it.isNotBlank() })
                    }
                }
                continuation.invokeOnCancellation {
                    pendingCookieRequests.remove(requestId)
                }
                val payload = JSONObject()
                    .put("type", "GET_COOKIES")
                    .put("requestId", requestId)
                    .put("url", url)
                    .put("isPrivate", isPrivate)
                runCatching {
                    port.postMessage(payload)
                }.onFailure {
                    pendingCookieRequests.remove(requestId)
                    if (continuation.isActive) {
                        continuation.resume(null)
                    }
                }
            }
        }
    }

    fun setDarkReaderEnabled(enabled: Boolean) {
        darkReaderEnabled = enabled
        postPageToolsMessage(
            JSONObject()
                .put("type", "SET_DARK_READER")
                .put("enabled", enabled),
        )
    }

    fun toggleReadingMode(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        if (activeTab.isBlank || activeTab.isViewSource) return false
        val nextReadingMode = !activeTab.isReadingMode
        updateTab(activeTab.id) { it.copy(isReadingMode = nextReadingMode) }
        postPageToolsMessage(
            JSONObject()
                .put("type", "SET_READER_MODE")
                .put("enabled", nextReadingMode),
        )
        return true
    }

    fun createNewTab(
        initialUrl: String = OmniboxInputParser.BLANK_URL,
        isDesktopMode: Boolean = false,
        isPrivate: Boolean = false,
    ): String {
        hibernateCurrentSession()

        val newTab = BrowserTab(
            title = if (isPrivate) "Incognito Tab" else "New Tab",
            url = initialUrl,
            isDesktopMode = isDesktopMode,
            isViewSource = OmniboxInputParser.isViewSourceUrl(initialUrl),
            isPrivate = isPrivate,
            isReadingMode = false,
            isHibernated = false,
            crashState = TabCrashState.NONE,
            isSecure = OmniboxInputParser.isSecureUrl(initialUrl),
        )

        val session = openSessionForTab(newTab, restoreFromState = false)

        _state.update { current ->
            val updatedExisting = current.tabs.map { it.copy(isHibernated = true, isLoading = false) }
            current.copy(
                tabs = updatedExisting + newTab,
                activeTabId = newTab.id,
                activeSession = session,
                findInPage = FindInPageState(),
                isFullScreen = false,
            )
        }

        if (!newTab.isBlank) {
            session.loadUri(newTab.url)
        }
        if (!isPrivate) {
            persistTabsAsync()
        }

        return newTab.id
    }

    /**
     * Creates a new tab and returns an unopened GeckoSession wired with all delegates
     * for NavigationDelegate.onNewSession, WebExtension.TabDelegate.onNewTab, and extension popups.
     */
    fun openNewTabForExternalSession(uri: String): GeckoResult<GeckoSession> {
        val activeTab = _state.value.activeTab
        val activeDesktop = activeTab?.isDesktopMode ?: false
        val activePrivate = activeTab?.isPrivate ?: false

        val previousSession = currentSession
        val previousTabId = currentSessionTabId
        closeCurrentSession(detachOnly = true)
        if (previousTabId != null) {
            updateTab(previousTabId) { tab ->
                tab.copy(isHibernated = true, isLoading = false, progress = 0)
            }
        }
        if (previousSession != null && previousSession.isOpen) {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    if (previousSession.isOpen) {
                        previousSession.close()
                    }
                }
            }
        }

        val resolvedUri = uri.ifBlank { OmniboxInputParser.BLANK_URL }
        val newTab = BrowserTab(
            title = if (activePrivate) "Incognito Tab" else "New Tab",
            url = resolvedUri,
            isDesktopMode = activeDesktop,
            isViewSource = OmniboxInputParser.isViewSourceUrl(resolvedUri),
            isPrivate = activePrivate,
            isReadingMode = false,
            isHibernated = false,
            crashState = TabCrashState.NONE,
            isSecure = OmniboxInputParser.isSecureUrl(resolvedUri),
        )

        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(activePrivate)
            .useTrackingProtection(true)
            .userAgentMode(
                if (activeDesktop) {
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                },
            )
            .viewportMode(
                if (activeDesktop) {
                    GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                },
            )
            .build()

        val nextSession = GeckoSession(settings)
        attachAllDelegates(nextSession, newTab.id)
        builtInPageToolsExtension?.let { ext ->
            attachPageToolsMessageDelegate(nextSession, ext, newTab.id)
        }
        builtInMediaExtension?.let { ext ->
            attachMediaDetectorMessageDelegate(nextSession, ext, newTab.id)
        }
        currentSession = nextSession
        currentSessionTabId = newTab.id

        _state.update { current ->
            current.copy(
                tabs = current.tabs.map { it.copy(isHibernated = true, isLoading = false) } + newTab,
                activeTabId = newTab.id,
                activeSession = nextSession,
                findInPage = FindInPageState(),
                isFullScreen = false,
            )
        }

        // Bind session-level extension action delegates right after Gecko opens the returned session
        Handler(Looper.getMainLooper()).post {
            if (currentSession === nextSession && nextSession.isOpen) {
                onSessionAttached(nextSession)
            }
        }
        if (!activePrivate) {
            persistTabsAsync()
        }

        return GeckoResult.fromValue(nextSession)
    }

    fun selectTab(tabId: String) {
        val currentState = _state.value
        if (currentState.activeTabId == tabId && currentSession != null) {
            val currentTab = currentState.activeTab
            if (currentTab != null) {
                val expanded = expandGroupForTab(currentState.groups, currentTab)
                if (expanded != currentState.groups) {
                    _state.update { it.copy(groups = expanded) }
                    persistTabsAsync()
                }
            }
            return
        }
        val targetTab = currentState.tabs.firstOrNull { it.id == tabId } ?: return

        hibernateCurrentSession()

        val session = openSessionForTab(targetTab, restoreFromState = true)

        _state.update { stateNow ->
            stateNow.copy(
                tabs = stateNow.tabs.map { tab ->
                    if (tab.id == tabId) {
                        tab.copy(
                            isHibernated = false,
                            crashState = TabCrashState.NONE,
                            lastActiveAt = System.currentTimeMillis(),
                        )
                    } else {
                        tab.copy(isHibernated = true, isLoading = false)
                    }
                },
                // Automatically expand the target tab's collapsed group when it becomes active.
                groups = expandGroupForTab(stateNow.groups, targetTab),
                activeTabId = tabId,
                activeSession = session,
                findInPage = FindInPageState(),
                isFullScreen = false,
            )
        }
        persistTabsAsync()
    }

    fun createGroup(
        name: String,
        color: Long = TabGroupColor.BLUE.argbHex,
        initialTabId: String? = null,
    ): String? {
        val current = _state.value
        val targetTab = initialTabId?.let { id -> current.tabs.firstOrNull { it.id == id } }
        // Private tabs must never be placed in normal tab groups or persisted alongside them.
        if (targetTab != null && targetTab.isPrivate) {
            return null
        }

        val group = TabGroup(
            name = name.trim().ifEmpty { "Group" },
            color = color,
            collapsed = false,
        )
        _state.update { stateNow ->
            val updatedTabs = if (targetTab != null) {
                stateNow.tabs.map { tab ->
                    if (tab.id == targetTab.id && !tab.isPrivate) tab.copy(groupId = group.id) else tab
                }
            } else {
                stateNow.tabs
            }
            stateNow.copy(
                tabs = updatedTabs,
                groups = stateNow.groups + group,
            )
        }
        persistTabsAsync()
        return group.id
    }

    fun renameGroup(groupId: String, newName: String) {
        val cleanName = newName.trim()
        if (cleanName.isEmpty()) return
        _state.update { stateNow ->
            stateNow.copy(
                groups = stateNow.groups.map { group ->
                    if (group.id == groupId) group.copy(name = cleanName) else group
                },
            )
        }
        persistTabsAsync()
    }

    fun recolorGroup(groupId: String, newColor: Long) {
        _state.update { stateNow ->
            stateNow.copy(
                groups = stateNow.groups.map { group ->
                    if (group.id == groupId) group.copy(color = newColor) else group
                },
            )
        }
        persistTabsAsync()
    }

    fun deleteGroup(groupId: String) {
        _state.update { stateNow ->
            stateNow.copy(
                // Keep all member tabs open and ungrouped when their group is deleted.
                tabs = stateNow.tabs.map { tab ->
                    if (tab.groupId == groupId) tab.copy(groupId = null) else tab
                },
                groups = stateNow.groups.filterNot { it.id == groupId },
            )
        }
        persistTabsAsync()
    }

    fun toggleGroupCollapsed(groupId: String) {
        _state.update { stateNow ->
            stateNow.copy(
                groups = stateNow.groups.map { group ->
                    if (group.id == groupId) group.copy(collapsed = !group.collapsed) else group
                },
            )
        }
        persistTabsAsync()
    }

    fun moveTabToGroup(tabId: String, groupId: String?): Boolean {
        val current = _state.value
        val targetTab = current.tabs.firstOrNull { it.id == tabId } ?: return false
        // Enforce invariant: private tabs cannot join normal tab groups.
        if (targetTab.isPrivate && groupId != null) return false
        if (groupId != null && current.groups.none { it.id == groupId }) return false

        _state.update { stateNow ->
            val updatedTabs = stateNow.tabs.map { tab ->
                if (tab.id == tabId) tab.copy(groupId = groupId) else tab
            }
            val updatedTab = updatedTabs.firstOrNull { it.id == tabId }
            val updatedGroups = if (tabId == stateNow.activeTabId) {
                expandGroupForTab(stateNow.groups, updatedTab)
            } else {
                stateNow.groups
            }
            stateNow.copy(
                tabs = updatedTabs,
                groups = updatedGroups,
            )
        }
        persistTabsAsync()
        return true
    }

    fun closeTab(tabId: String) {
        val currentState = _state.value
        val closingIndex = currentState.tabs.indexOfFirst { it.id == tabId }
        if (closingIndex == -1) return
        onTabMediaCleared(tabId)
        pageToolsPortsByTab.remove(tabId)
        cachedSessionUserAgents.remove(tabId)

        val remaining = currentState.tabs.filterNot { it.id == tabId }
        val wasActive = currentState.activeTabId == tabId
        val closedLastPrivateTab = currentState.tabs.any { it.isPrivate } && remaining.none { it.isPrivate }

        if (wasActive) {
            closeCurrentSession(detachOnly = false)
        }

        if (remaining.isEmpty()) {
            _state.update {
                it.copy(
                    tabs = emptyList(),
                    activeTabId = null,
                    activeSession = null,
                    findInPage = FindInPageState(),
                    isFullScreen = false,
                )
            }
            if (closedLastPrivateTab) {
                // Wipe ephemeral private downloads once no private tabs remain open.
                onLastPrivateTabClosed()
            }
            createNewTab(initialUrl = OmniboxInputParser.BLANK_URL, isPrivate = false)
            return
        }

        if (wasActive) {
            val nextIndex = closingIndex.coerceAtMost(remaining.lastIndex)
            val nextTab = remaining[nextIndex]
            val session = openSessionForTab(nextTab, restoreFromState = true)
            _state.update { stateNow ->
                TabsState(
                    tabs = remaining.map { tab ->
                        if (tab.id == nextTab.id) {
                            tab.copy(isHibernated = false, crashState = TabCrashState.NONE)
                        } else {
                            tab.copy(isHibernated = true, isLoading = false)
                        }
                    },
                    groups = expandGroupForTab(stateNow.groups, nextTab),
                    activeTabId = nextTab.id,
                    activeSession = session,
                    findInPage = FindInPageState(),
                    isFullScreen = false,
                )
            }
        } else {
            _state.update { it.copy(tabs = remaining) }
        }
        persistTabsAsync()

        if (closedLastPrivateTab) {
            // Wipe ephemeral private downloads once no private tabs remain open.
            onLastPrivateTabClosed()
        }
    }

    fun recoverCrashedTab() {
        val activeTab = _state.value.activeTab ?: return
        // Always close the terminated GeckoSession and spin up a fresh content process so a
        // crashed/killed tab never stays stuck on a blank viewport.
        closeCurrentSession(detachOnly = false)
        updateTab(activeTab.id) {
            it.copy(
                crashState = TabCrashState.NONE,
                isLoading = !it.isBlank,
                progress = if (it.isBlank) 0 else 15,
            )
        }

        val updatedTab = _state.value.tabs.firstOrNull { it.id == activeTab.id } ?: return
        val hasRestorableState = !updatedTab.isBlank && updatedTab.sessionState != null
        val freshSession = openSessionForTab(updatedTab, restoreFromState = hasRestorableState)
        _state.update { it.copy(activeSession = freshSession) }
        if (!updatedTab.isBlank && !hasRestorableState) {
            freshSession.loadUri(updatedTab.url)
        }
    }

    fun exitFullScreen() {
        currentSession?.exitFullScreen()
        _state.update { it.copy(isFullScreen = false) }
    }

    fun loadInput(rawInput: String, searchEngine: SearchEngine) {
        val resolvedUrl = OmniboxInputParser.resolveInput(rawInput, searchEngine)
        loadUrl(resolvedUrl)
    }

    fun loadUrl(url: String) {
        val activeTab = _state.value.activeTab ?: return
        val session = ensureActiveSession(activeTab)
        val isSource = OmniboxInputParser.isViewSourceUrl(url)
        clearFindInPage()
        applySiteSettingsToSession(session, activeTab.id, url)
        updateTab(activeTab.id) { tab ->
            tab.copy(
                url = url,
                isViewSource = isSource,
                isReadingMode = false,
                isReadable = false,
                crashState = TabCrashState.NONE,
                isSecure = OmniboxInputParser.isSecureUrl(url),
                isLoading = !url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true),
                progress = if (url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true)) 0 else 10,
            )
        }
        session.loadUri(url)
        if (!activeTab.isPrivate) {
            persistTabsAsync()
        }
    }

    /**
     * Immediately applies updated per-site settings (JavaScript, Tracking Protection, Desktop mode)
     * to the active GeckoSession and reloads the page when requested so changes take effect right away.
     */
    fun applySiteSettingsForActiveTab(settings: SiteSettings, reload: Boolean) {
        val activeTab = _state.value.activeTab ?: return
        val session = currentSession ?: return
        applyResolvedSiteSettings(session, activeTab.id, settings)
        if (reload && !activeTab.isBlank) {
            session.reload()
        }
    }

    fun applyTextSizeForActiveTab() {
        val activeTab = _state.value.activeTab
        val settings = if (activeTab != null && !activeTab.isBlank) {
            siteSettingsProvider(activeTab.url)
        } else {
            SiteSettings()
        }
        val effectivePercent = settings.textSizePercent ?: globalTextSizeProvider()
        GeckoRuntimeProvider.updateFontSizePercent(effectivePercent)
    }

    suspend fun saveActivePageAsPdf(): Result<java.io.InputStream> {
        val session = currentSession ?: return Result.failure(IllegalStateException("No active tab"))
        val activeTab = _state.value.activeTab
        if (activeTab == null || activeTab.isBlank) {
            return Result.failure(IllegalStateException("Nothing to save on a blank tab"))
        }
        return suspendCancellableCoroutine { continuation ->
            session.saveAsPdf().accept(
                { stream ->
                    if (continuation.isActive) {
                        if (stream != null) {
                            continuation.resume(Result.success(stream))
                        } else {
                            continuation.resume(Result.failure(IllegalStateException("PDF unavailable")))
                        }
                    }
                },
                { error ->
                    if (continuation.isActive) {
                        continuation.resume(
                            Result.failure(error ?: IllegalStateException("Failed to generate PDF")),
                        )
                    }
                },
            )
        }
    }

    /**
     * Clears cookies, caches, and site storage exclusively for [host] via GeckoView StorageController.
     */
    suspend fun clearSiteDataForHost(host: String): Result<Unit> {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            return Result.failure(IllegalArgumentException("Empty host"))
        }
        return suspendCancellableCoroutine { continuation ->
            runtime.storageController.clearDataFromHost(cleanHost, StorageController.ClearFlags.ALL)
                .accept(
                    {
                        if (continuation.isActive) {
                            continuation.resume(Result.success(Unit))
                        }
                    },
                    { error ->
                        if (continuation.isActive) {
                            continuation.resume(
                                Result.failure(error ?: IllegalStateException("Site data clear failed")),
                            )
                        }
                    },
                )
        }
    }

    private fun applySiteSettingsToSession(
        session: GeckoSession,
        tabId: String,
        url: String,
    ) {
        if (url.isBlank() || url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true)) return
        val settings = siteSettingsProvider(url)
        applyResolvedSiteSettings(session, tabId, settings)
    }

    private fun applyResolvedSiteSettings(
        session: GeckoSession,
        tabId: String,
        siteSettings: SiteSettings,
    ) {
        session.settings.allowJavascript = siteSettings.javascriptEnabled
        session.settings.useTrackingProtection =
            siteSettings.trackingProtection != SiteTrackingProtectionLevel.OFF
        if (siteSettings.trackingProtection != SiteTrackingProtectionLevel.OFF) {
            val etpLevel = if (siteSettings.trackingProtection == SiteTrackingProtectionLevel.STANDARD) {
                ContentBlocking.EtpLevel.DEFAULT
            } else {
                ContentBlocking.EtpLevel.STRICT
            }
            runtime.settings.contentBlocking.setEnhancedTrackingProtectionLevel(etpLevel)
        }
        val desktopOverride = siteSettings.desktopMode
        if (desktopOverride != null) {
            session.settings.userAgentMode = if (desktopOverride) {
                GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            }
            session.settings.viewportMode = if (desktopOverride) {
                GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
            } else {
                GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            }
            updateTab(tabId) { it.copy(isDesktopMode = desktopOverride) }
        }
        val effectivePercent = siteSettings.textSizePercent ?: globalTextSizeProvider()
        GeckoRuntimeProvider.updateFontSizePercent(effectivePercent)
    }

    fun goBack(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        val session = currentSession ?: return false
        return if (activeTab.canGoBack) {
            session.goBack()
            true
        } else {
            false
        }
    }

    fun goForward(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        val session = currentSession ?: return false
        return if (activeTab.canGoForward) {
            session.goForward()
            true
        } else {
            false
        }
    }

    fun reloadOrStop() {
        val activeTab = _state.value.activeTab ?: return
        if (activeTab.crashState != TabCrashState.NONE) {
            recoverCrashedTab()
            return
        }
        val session = currentSession ?: return
        if (activeTab.isBlank) return
        if (activeTab.isLoading) {
            session.stop()
            updateTab(activeTab.id) { it.copy(isLoading = false, progress = 0) }
        } else {
            session.reload()
        }
    }

    fun toggleDesktopMode(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        val session = ensureActiveSession(activeTab)
        val nextDesktopMode = !activeTab.isDesktopMode

        session.settings.userAgentMode = if (nextDesktopMode) {
            GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
        } else {
            GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        }
        session.settings.viewportMode = if (nextDesktopMode) {
            GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
        } else {
            GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        }

        updateTab(activeTab.id) { it.copy(isDesktopMode = nextDesktopMode) }

        if (!activeTab.isBlank) {
            session.reload()
        }
        if (!activeTab.isPrivate) {
            persistTabsAsync()
        }
        return nextDesktopMode
    }

    fun toggleViewSource(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        val toggled = OmniboxInputParser.toggleViewSourceUrl(activeTab.url) ?: return false
        val (targetUrl, isNowSource) = toggled
        val session = ensureActiveSession(activeTab)

        updateTab(activeTab.id) {
            it.copy(
                url = targetUrl,
                isViewSource = isNowSource,
                isReadingMode = false,
                isSecure = OmniboxInputParser.isSecureUrl(targetUrl),
            )
        }
        session.loadUri(targetUrl)
        if (!activeTab.isPrivate) {
            persistTabsAsync()
        }
        return true
    }

    fun openFindInPage(): Boolean {
        val activeTab = _state.value.activeTab ?: return false
        if (activeTab.isBlank) return false
        currentSession?.finder?.displayFlags = GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL
        _state.update { it.copy(findInPage = it.findInPage.copy(isVisible = true)) }
        return true
    }

    fun findInPage(query: String, backwards: Boolean = false) {
        val session = currentSession ?: return
        _state.update {
            it.copy(findInPage = it.findInPage.copy(isVisible = true, query = query))
        }
        if (query.isEmpty()) {
            session.finder.clear()
            _state.update {
                it.copy(findInPage = it.findInPage.copy(currentMatch = 0, totalMatches = 0))
            }
            return
        }
        session.finder.displayFlags = GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL
        val flags = if (backwards) GeckoSession.FINDER_FIND_BACKWARDS else 0
        session.finder.find(query, flags).accept(
            { result ->
                _state.update { current ->
                    current.copy(
                        findInPage = current.findInPage.copy(
                            currentMatch = result?.current ?: 0,
                            totalMatches = result?.total ?: 0,
                        ),
                    )
                }
            },
            {
                _state.update { current ->
                    current.copy(
                        findInPage = current.findInPage.copy(currentMatch = 0, totalMatches = 0),
                    )
                }
            },
        )
    }

    fun findNextMatch(backwards: Boolean) {
        val currentQuery = _state.value.findInPage.query
        if (currentQuery.isEmpty()) return
        findInPage(currentQuery, backwards = backwards)
    }

    fun clearFindInPage() {
        runCatching { currentSession?.finder?.clear() }
        _state.update { it.copy(findInPage = FindInPageState()) }
    }

    suspend fun shredAllData(): Result<Unit> {
        withContext(Dispatchers.Main.immediate) {
            _state.value.tabs.forEach { onTabMediaCleared(it.id) }
            promptDelegate.dismissAll()
            permissionDelegate.rejectAllPending()
            closeCurrentSession(detachOnly = false)
            _state.update {
                TabsState(
                    tabs = emptyList(),
                    groups = emptyList(),
                    activeTabId = null,
                    activeSession = null,
                    findInPage = FindInPageState(),
                    isFullScreen = false,
                )
            }
            tabStore.clear()
            // Shred closes every tab including private sessions, so wipe private downloads too.
            onLastPrivateTabClosed()
        }

        val clearResult = suspendCancellableCoroutine<Result<Unit>> { continuation ->
            val clearFlags = StorageController.ClearFlags.ALL
            runtime.storageController.clearData(clearFlags).accept(
                {
                    if (continuation.isActive) {
                        continuation.resume(Result.success(Unit))
                    }
                },
                { error ->
                    if (continuation.isActive) {
                        continuation.resume(
                            Result.failure(error ?: IllegalStateException("Storage clear failed")),
                        )
                    }
                },
            )
        }

        withContext(Dispatchers.Main.immediate) {
            createNewTab(initialUrl = OmniboxInputParser.BLANK_URL, isPrivate = false)
        }
        return clearResult
    }

    fun pauseActiveMedia() {
        activeMediaSessionDelegate?.pause()
    }

    /**
     * Releases heavy per-tab SessionState snapshots from least-recently-used background tabs
     * under OS memory pressure while keeping the active tab alive.
     */
    fun trimMemory(level: Int) {
        cachedSessionUserAgents.keys.filter { it != currentSessionTabId }.forEach {
            cachedSessionUserAgents.remove(it)
        }
        val keepBackgroundCount = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> 0
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> 2
            else -> return
        }
        _state.update { current ->
            val trimmed = evictLruSessionStates(
                tabs = current.tabs,
                activeTabId = current.activeTabId,
                keepBackgroundCount = keepBackgroundCount,
            )
            if (trimmed === current.tabs) current else current.copy(tabs = trimmed)
        }
    }

    fun releaseActiveSession() {
        promptDelegate.dismissAll()
        permissionDelegate.rejectAllPending()
        hibernateCurrentSession()
        val snapshot = _state.value
        tabStore.save(
            tabs = snapshot.tabs,
            groups = snapshot.groups,
            activeTabId = snapshot.activeTabId,
        )
    }

    private fun ensureActiveSession(tab: BrowserTab): GeckoSession {
        val existing = currentSession
        if (existing != null && currentSessionTabId == tab.id && existing.isOpen) {
            return existing
        }
        val opened = openSessionForTab(tab, restoreFromState = true)
        _state.update { it.copy(activeSession = opened) }
        return opened
    }

    private fun hibernateCurrentSession() {
        val tabId = currentSessionTabId
        closeCurrentSession(detachOnly = false)
        if (tabId != null) {
            updateTab(tabId) { tab ->
                tab.copy(isHibernated = true, isLoading = false, progress = 0)
            }
        }
    }

    private fun closeCurrentSession(detachOnly: Boolean) {
        val session = currentSession ?: return
        activePageToolsPort = null
        isActiveTabScrolledToTop = true
        activeMediaSessionDelegate?.release()
        activeMediaSessionDelegate = null
        onSessionDetached(session)

        session.navigationDelegate = null
        session.progressDelegate = null
        session.contentDelegate = null
        session.promptDelegate = null
        session.permissionDelegate = null
        session.mediaSessionDelegate = null
        session.historyDelegate = null
        session.scrollDelegate = null

        if (!detachOnly && session.isOpen) {
            session.close()
        }
        currentSession = null
        currentSessionTabId = null
        _state.update { it.copy(activeSession = null, isFullScreen = false) }
    }

    private fun openSessionForTab(tab: BrowserTab, restoreFromState: Boolean): GeckoSession {
        val siteSettings = if (!tab.isBlank) siteSettingsProvider(tab.url) else SiteSettings()
        val effectiveDesktop = siteSettings.desktopMode ?: tab.isDesktopMode
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(tab.isPrivate)
            .useTrackingProtection(siteSettings.trackingProtection != SiteTrackingProtectionLevel.OFF)
            .allowJavascript(siteSettings.javascriptEnabled)
            .userAgentMode(
                if (effectiveDesktop) {
                    GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.USER_AGENT_MODE_MOBILE
                },
            )
            .viewportMode(
                if (effectiveDesktop) {
                    GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                } else {
                    GeckoSessionSettings.VIEWPORT_MODE_MOBILE
                },
            )
            .build()

        val session = GeckoSession(settings)
        attachAllDelegates(session, tab.id)
        builtInPageToolsExtension?.let { ext ->
            attachPageToolsMessageDelegate(session, ext, tab.id)
        }
        builtInMediaExtension?.let { ext ->
            attachMediaDetectorMessageDelegate(session, ext, tab.id)
        }
        GeckoRuntimeProvider.updateFontSizePercent(
            siteSettings.textSizePercent ?: globalTextSizeProvider(),
        )
        session.open(runtime)
        session.userAgent.accept({ ua ->
            if (!ua.isNullOrBlank()) {
                cachedSessionUserAgents[tab.id] = ua
            }
        }, {})
        currentSession = session
        currentSessionTabId = tab.id
        onSessionAttached(session)

        if (restoreFromState) {
            val savedState = tab.sessionState
            if (savedState != null) {
                session.restoreState(savedState)
            } else if (!tab.isBlank) {
                session.loadUri(tab.url)
            }
        }
        return session
    }

    private fun attachPageToolsMessageDelegate(
        session: GeckoSession,
        extension: WebExtension,
        tabId: String,
    ) {
        session.webExtensionController.setMessageDelegate(
            extension,
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    pageToolsPortsByTab[tabId] = port
                    if (_state.value.activeTabId == tabId) {
                        activePageToolsPort = port
                    }
                    port.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val json = message as? JSONObject
                            if (json?.optString("type") == "READABILITY") {
                                val readable = json.optBoolean("readable", false)
                                updateTab(tabId) { it.copy(isReadable = readable) }
                            } else {
                                syncTabPageToolsState(tabId, port)
                            }
                        }

                        override fun onDisconnect(port: WebExtension.Port) {
                            pageToolsPortsByTab.remove(tabId, port)
                            if (activePageToolsPort === port) {
                                activePageToolsPort = null
                            }
                        }
                    })
                    syncTabPageToolsState(tabId, port)
                }
            },
            NATIVE_APP_NAME,
        )
    }

    private fun attachMediaDetectorMessageDelegate(
        session: GeckoSession,
        extension: WebExtension,
        tabId: String,
    ) {
        session.webExtensionController.setMessageDelegate(
            extension,
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    port.setDelegate(object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val json = message as? JSONObject ?: return
                            when (json.optString("type")) {
                                "playback_started" -> onMediaPlaybackStarted(tabId)
                                "media" -> {
                                    val url = json.optString("url").trim()
                                    if (url.isEmpty()) return
                                    val tab = _state.value.tabs.firstOrNull { it.id == tabId }
                                    val isPrivate = tab?.isPrivate == true
                                    onMediaDetected(
                                        RawDetectedMedia(
                                            tabId = tabId,
                                            isPrivate = isPrivate,
                                            url = url,
                                            kind = json.optString("kind", "video"),
                                            title = json.optString("title"),
                                            poster = json.optString("poster"),
                                            pageUrl = json.optString("pageUrl").ifBlank { tab?.url.orEmpty() },
                                            frameUrl = json.optString("frameUrl"),
                                            durationSeconds = json.optDouble("duration", -1.0),
                                            drm = json.optBoolean("drm", false),
                                            playbackStarted = json.optBoolean("playbackStarted", false),
                                            userAgent = cachedSessionUserAgents[tabId].orEmpty(),
                                        ),
                                    )
                                }
                            }
                        }

                        override fun onDisconnect(port: WebExtension.Port) = Unit
                    })
                }
            },
            MEDIA_NATIVE_APP_NAME,
        )
    }

    private fun syncTabPageToolsState(tabId: String, port: WebExtension.Port) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId }
        val payload = JSONObject()
            .put("type", "APPLY_STATE")
            .put("darkReader", darkReaderEnabled)
            .put("readingMode", tab?.isReadingMode == true)
        runCatching { port.postMessage(payload) }
    }

    private fun postPageToolsMessage(payload: JSONObject) {
        val activeId = _state.value.activeTabId
        val port = (if (activeId != null) pageToolsPortsByTab[activeId] else null) ?: activePageToolsPort ?: return
        runCatching { port.postMessage(payload) }
    }

    private fun attachAllDelegates(session: GeckoSession, tabId: String) {
        val isPrivateProvider = {
            _state.value.tabs.firstOrNull { it.id == tabId }?.isPrivate == true
        }
        val titleProvider = {
            _state.value.tabs.firstOrNull { it.id == tabId }?.title.orEmpty()
        }

        // 1. Prompt & Permission Delegates
        session.promptDelegate = promptDelegate
        session.permissionDelegate = permissionDelegate

        // 2. Content Delegate (Titles, Fullscreen, ContextMenu, Crash/Kill, Downloads + AMO .xpi guard)
        session.contentDelegate = BrowserContentDelegate(
            tabId = tabId,
            onTitleUpdated = { id, cleanTitle ->
                val tabSnapshot = _state.value.tabs.firstOrNull { it.id == id }
                updateTab(id) { tab -> tab.copy(title = cleanTitle) }
                if (tabSnapshot != null) {
                    onMediaPageTitleUpdated(id, tabSnapshot.url, cleanTitle)
                }
                if (tabSnapshot != null && !tabSnapshot.isPrivate && !tabSnapshot.isBlank) {
                    scope.launch {
                        repository.updateLatestHistoryTitle(url = tabSnapshot.url, title = cleanTitle)
                    }
                    persistTabsAsync()
                }
            },
            onFullScreenChanged = { id, fullScreen ->
                if (_state.value.activeTabId == id) {
                    _state.update { it.copy(isFullScreen = fullScreen) }
                }
            },
            onContextMenuRequested = onContextMenuRequested,
            onProcessTerminated = { id, crashState ->
                if (currentSessionTabId == id) {
                    activeMediaSessionDelegate?.release()
                }
                updateTab(id) { tab ->
                    tab.copy(
                        crashState = crashState,
                        isLoading = false,
                        progress = 0,
                    )
                }
                if (_state.value.activeTabId == id) {
                    _state.update { it.copy(isFullScreen = false) }
                }
            },
            onDownloadRequested = { downloadSession, response ->
                val contentType = response.headers.entries
                    .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                    ?.value
                    .orEmpty()
                if (ExtensionManager.isAmoXpiUrl(response.uri) ||
                    contentType.contains("application/x-xpinstall", ignoreCase = true)
                ) {
                    onAmoExtensionInstallRequested(response.uri)
                } else {
                    onDownloadRequested(downloadSession, response)
                }
            },
        )

        // 3. MediaSession Delegate (Background audio + Android MediaSessionCompat notification)
        val mediaDelegate = BrowserMediaSessionDelegate(
            appContext = appContext,
            fallbackTitleProvider = titleProvider,
            isPrivateSession = isPrivateProvider,
        )
        activeMediaSessionDelegate = mediaDelegate
        session.mediaSessionDelegate = mediaDelegate

        // 4. History Delegate (onVisited + getVisited backed by local BrowserRepository)
        session.historyDelegate = BrowserHistoryDelegate(
            repository = repository,
            scope = scope,
            isPrivateSession = isPrivateProvider,
            currentTitleProvider = titleProvider,
        )

        // 5. Navigation Delegate (Direct AMO .xpi interception + onNewSession tab spawning)
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                val nextUrl = url ?: return
                val previousTab = _state.value.tabs.firstOrNull { it.id == tabId }
                val routeChanged = hasSignificantUrlChange(previousTab?.url.orEmpty(), nextUrl)
                if (routeChanged) {
                    // Clear stale detections on SPA route transitions (e.g. clicking another YouTube video).
                    onTabMediaCleared(tabId)
                }
                applySiteSettingsToSession(session, tabId, nextUrl)
                updateTab(tabId) { tab ->
                    tab.copy(
                        url = nextUrl,
                        isViewSource = OmniboxInputParser.isViewSourceUrl(nextUrl),
                        isReadingMode = false,
                        crashState = TabCrashState.NONE,
                        isSecure = OmniboxInputParser.isSecureUrl(nextUrl),
                    )
                }
                if (YtDlpMediaEngine.isKnownVideoPlatformUrl(nextUrl)) {
                    emitPlatformWatchCandidate(
                        tabId = tabId,
                        url = nextUrl,
                        title = previousTab?.title.orEmpty(),
                        isPrivate = isPrivateProvider(),
                    )
                }
                if (!isPrivateProvider()) {
                    persistTabsAsync()
                }
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                updateTab(tabId) { it.copy(canGoBack = canGoBack) }
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                updateTab(tabId) { it.copy(canGoForward = canGoForward) }
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny> {
                if (ExtensionManager.isAmoXpiUrl(request.uri)) {
                    onAmoExtensionInstallRequested(request.uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                    if (request.hasUserGesture) {
                        lastNewWindowGestureUri = request.uri
                        lastNewWindowGestureAtMs = System.currentTimeMillis()
                    } else {
                        lastNewWindowGestureUri = null
                        lastNewWindowGestureAtMs = 0L
                    }
                } else if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_CURRENT) {
                    applySiteSettingsToSession(session, tabId, request.uri)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String,
            ): GeckoResult<GeckoSession> {
                // Block unsolicited popups by default when onNewSession fires without a recent
                // user-gesture TARGET_WINDOW_NEW navigation, unless the current host allows popups.
                val now = System.currentTimeMillis()
                val gestureUri = lastNewWindowGestureUri
                val hasRecentUserGesture = gestureUri != null &&
                    (now - lastNewWindowGestureAtMs) <= 1_500L &&
                    (gestureUri == uri || uri.isBlank())
                lastNewWindowGestureUri = null
                lastNewWindowGestureAtMs = 0L

                val currentHostUrl = _state.value.tabs.firstOrNull { it.id == tabId }?.url.orEmpty()
                val popupsAllowed = siteSettingsProvider(currentHostUrl).popups == SitePermissionSetting.ALLOW

                if (!hasRecentUserGesture && !popupsAllowed) {
                    promptDelegate.notifyBlockedPopup(uri)
                    return GeckoResult.fromValue(null)
                }
                return openNewTabForExternalSession(uri)
            }
        }

        // 5b. Scroll Delegate (Tracks whether the active viewport is at top for pull-to-refresh
        // without mutating Compose TabsState on every scroll pixel)
        isActiveTabScrolledToTop = true
        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                if (session === currentSession) {
                    isActiveTabScrolledToTop = scrollY <= 2
                }
            }
        }

        // 6. Progress Delegate
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (session === currentSession) {
                    isActiveTabScrolledToTop = true
                }
                // Clear prior page's detected media on main-frame navigation.
                onTabMediaCleared(tabId)
                updateTab(tabId) { tab ->
                    tab.copy(
                        url = url,
                        isLoading = !url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true),
                        progress = 10,
                        crashState = TabCrashState.NONE,
                        isReadable = false,
                        isViewSource = OmniboxInputParser.isViewSourceUrl(url),
                        isSecure = OmniboxInputParser.isSecureUrl(url),
                    )
                }
                if (currentSession === session && session.isOpen) {
                    onSessionAttached(session)
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                updateTab(tabId) { tab ->
                    tab.copy(
                        isLoading = false,
                        progress = if (success) 100 else 0,
                    )
                }
                val tabSnapshot = _state.value.tabs.firstOrNull { it.id == tabId }
                if (success && tabSnapshot != null && YtDlpMediaEngine.isKnownVideoPlatformUrl(tabSnapshot.url)) {
                    emitPlatformWatchCandidate(
                        tabId = tabId,
                        url = tabSnapshot.url,
                        title = tabSnapshot.title,
                        isPrivate = isPrivateProvider(),
                    )
                }
                (pageToolsPortsByTab[tabId] ?: activePageToolsPort)?.let { syncTabPageToolsState(tabId, it) }
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                updateTab(tabId) { tab ->
                    tab.copy(
                        progress = progress.coerceIn(0, 100),
                        isLoading = progress in 1..99,
                    )
                }
            }

            override fun onSecurityChange(
                session: GeckoSession,
                securityInfo: GeckoSession.ProgressDelegate.SecurityInformation,
            ) {
                updateTab(tabId) { tab ->
                    tab.copy(isSecure = securityInfo.isSecure)
                }
            }

            override fun onSessionStateChange(
                session: GeckoSession,
                sessionState: GeckoSession.SessionState,
            ) {
                updateTab(tabId) { tab ->
                    tab.copy(sessionState = sessionState)
                }
                if (!isPrivateProvider()) {
                    persistTabsAsync()
                }
            }
        }
    }

    private fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        _state.update { current ->
            current.copy(
                tabs = current.tabs.map { tab ->
                    if (tab.id == tabId) transform(tab) else tab
                },
            )
        }
    }

    private fun emitPlatformWatchCandidate(
        tabId: String,
        url: String,
        title: String,
        isPrivate: Boolean,
    ) {
        onMediaDetected(
            RawDetectedMedia(
                tabId = tabId,
                isPrivate = isPrivate,
                url = url,
                kind = "ytdlp",
                title = title,
                poster = "",
                pageUrl = url,
                frameUrl = url,
                durationSeconds = -1.0,
                drm = false,
                playbackStarted = false,
                userAgent = cachedSessionUserAgents[tabId].orEmpty(),
            ),
        )
    }

    private fun hasSignificantUrlChange(oldUrl: String, newUrl: String): Boolean {
        val prev = oldUrl.substringBefore('#').trim()
        val next = newUrl.substringBefore('#').trim()
        return prev.isNotEmpty() && !prev.equals(next, ignoreCase = false)
    }

    companion object {
        private const val INTERNAL_READER_EXTENSION_ID = "zaswix-reader@zaswix.browser"
        private const val INTERNAL_READER_EXTENSION_URI =
            "resource://android/assets/extensions/zaswix-reader/"
        private const val INTERNAL_MEDIA_EXTENSION_ID = "zaswix-media@zaswix.browser"
        private const val INTERNAL_MEDIA_EXTENSION_URI =
            "resource://android/assets/extensions/zaswix-media/"
        private const val NATIVE_APP_NAME = "zaswix_page_tools"
        private const val MEDIA_NATIVE_APP_NAME = "zaswix_media"
        private const val COOKIE_BRIDGE_APP_NAME = "zaswix_cookies"

        /**
         * Ensures that whenever a tab belonging to a collapsed group becomes active,
         * that group automatically expands so the active tab remains visible in the switcher.
         */
        internal fun expandGroupForTab(
            groups: List<TabGroup>,
            tab: BrowserTab?,
        ): List<TabGroup> {
            val targetGroupId = tab?.takeIf { !it.isPrivate }?.groupId ?: return groups
            var changed = false
            val updated = groups.map { group ->
                if (group.id == targetGroupId && group.collapsed) {
                    changed = true
                    group.copy(collapsed = false)
                } else {
                    group
                }
            }
            return if (changed) updated else groups
        }

        internal fun selectRetainedBackgroundTabIds(
            tabs: List<BrowserTab>,
            activeTabId: String?,
            keepBackgroundCount: Int,
            requireNonNullState: Boolean = true,
        ): Set<String> {
            return tabs
                .asSequence()
                .filter { it.id != activeTabId && (!requireNonNullState || it.sessionState != null) }
                .sortedByDescending { it.lastActiveAt }
                .take(keepBackgroundCount.coerceAtLeast(0))
                .map { it.id }
                .toHashSet()
        }

        internal fun evictLruSessionStates(
            tabs: List<BrowserTab>,
            activeTabId: String?,
            keepBackgroundCount: Int,
        ): List<BrowserTab> {
            val retainedBackgroundIds = selectRetainedBackgroundTabIds(
                tabs = tabs,
                activeTabId = activeTabId,
                keepBackgroundCount = keepBackgroundCount,
                requireNonNullState = true,
            )

            var changed = false
            val updated = tabs.map { tab ->
                if (tab.id != activeTabId && tab.sessionState != null && tab.id !in retainedBackgroundIds) {
                    changed = true
                    tab.copy(sessionState = null, isHibernated = true, isLoading = false)
                } else {
                    tab
                }
            }
            return if (changed) updated else tabs
        }
    }
}
