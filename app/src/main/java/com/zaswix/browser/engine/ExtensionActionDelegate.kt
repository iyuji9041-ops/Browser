package com.zaswix.browser.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension

data class ExtensionActionState(
    val defaultBrowserAction: WebExtension.Action? = null,
    val defaultPageAction: WebExtension.Action? = null,
    val sessionBrowserAction: WebExtension.Action? = null,
    val sessionPageAction: WebExtension.Action? = null,
) {
    val resolvedBrowserAction: WebExtension.Action?
        get() = mergeActions(defaultBrowserAction, sessionBrowserAction)

    val resolvedPageAction: WebExtension.Action?
        get() = mergeActions(defaultPageAction, sessionPageAction)

    val primaryAction: WebExtension.Action?
        get() = resolvedBrowserAction ?: resolvedPageAction

    private fun mergeActions(
        defaultAction: WebExtension.Action?,
        sessionAction: WebExtension.Action?,
    ): WebExtension.Action? = when {
        sessionAction != null && defaultAction != null -> sessionAction.withDefault(defaultAction)
        sessionAction != null -> sessionAction
        else -> defaultAction
    }
}

data class ActiveExtensionPopup(
    val extensionId: String,
    val extensionName: String,
    val optionsPageUrl: String?,
    val session: GeckoSession,
)

/**
 * Implements WebExtension.ActionDelegate to track browserAction/pageAction updates per session
 * and host interactive extension popups (e.g., uBlock Origin panel) in a live GeckoSession.
 */
class ExtensionActionDelegate(
    private val runtimeProvider: () -> GeckoRuntime,
    private val isActiveTabPrivate: () -> Boolean,
    private val onOpenNewTabFromPopup: (uri: String) -> GeckoResult<GeckoSession>,
    private val promptDelegate: BrowserPromptDelegate,
    private val permissionDelegate: BrowserPermissionDelegate,
) : WebExtension.ActionDelegate {

    private val _actionsByExtensionId = MutableStateFlow<Map<String, ExtensionActionState>>(emptyMap())
    val actionsByExtensionId: StateFlow<Map<String, ExtensionActionState>> =
        _actionsByExtensionId.asStateFlow()

    private val _activePopup = MutableStateFlow<ActiveExtensionPopup?>(null)
    val activePopup: StateFlow<ActiveExtensionPopup?> = _activePopup.asStateFlow()

    @Volatile
    private var trackedActiveSession: GeckoSession? = null

    fun setTrackedActiveSession(session: GeckoSession?) {
        trackedActiveSession = session
        _actionsByExtensionId.update { current ->
            current.mapValues { (_, state) ->
                state.copy(
                    sessionBrowserAction = null,
                    sessionPageAction = null,
                )
            }
        }
    }

    fun removeExtensionActions(extensionId: String) {
        _actionsByExtensionId.update { current -> current - extensionId }
        if (_activePopup.value?.extensionId == extensionId) {
            closeActivePopup()
        }
    }

    override fun onBrowserAction(
        extension: WebExtension,
        session: GeckoSession?,
        action: WebExtension.Action,
    ) {
        if (session != null && session !== trackedActiveSession) {
            return
        }
        _actionsByExtensionId.update { current ->
            val existing = current[extension.id] ?: ExtensionActionState()
            val updated = if (session == null) {
                existing.copy(defaultBrowserAction = action)
            } else {
                existing.copy(sessionBrowserAction = action)
            }
            current + (extension.id to updated)
        }
    }

    override fun onPageAction(
        extension: WebExtension,
        session: GeckoSession?,
        action: WebExtension.Action,
    ) {
        if (session != null && session !== trackedActiveSession) {
            return
        }
        _actionsByExtensionId.update { current ->
            val existing = current[extension.id] ?: ExtensionActionState()
            val updated = if (session == null) {
                existing.copy(defaultPageAction = action)
            } else {
                existing.copy(sessionPageAction = action)
            }
            current + (extension.id to updated)
        }
    }

    override fun onTogglePopup(
        extension: WebExtension,
        action: WebExtension.Action,
    ): GeckoResult<GeckoSession> {
        val currentPopup = _activePopup.value
        if (currentPopup != null && currentPopup.extensionId == extension.id) {
            closeActivePopup()
            return GeckoResult.fromValue(null)
        }
        return onOpenPopup(extension, action)
    }

    override fun onOpenPopup(
        extension: WebExtension,
        action: WebExtension.Action,
    ): GeckoResult<GeckoSession> {
        closeActivePopup()

        val popupSettings = GeckoSessionSettings.Builder()
            .usePrivateMode(isActiveTabPrivate())
            .useTrackingProtection(false)
            .build()

        val popupSession = GeckoSession(popupSettings)
        popupSession.promptDelegate = promptDelegate
        popupSession.permissionDelegate = permissionDelegate

        popupSession.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCloseRequest(session: GeckoSession) {
                if (_activePopup.value?.session === session) {
                    closeActivePopup()
                }
            }
        }

        popupSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                val isExtensionDocument = uri.startsWith("moz-extension://", ignoreCase = true) ||
                    uri.startsWith("about:", ignoreCase = true)
                return if (!isExtensionDocument && request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                    closeActivePopup()
                    onOpenNewTabFromPopup(uri)
                    GeckoResult.fromValue(AllowOrDeny.DENY)
                } else {
                    GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }
            }

            override fun onNewSession(
                session: GeckoSession,
                uri: String,
            ): GeckoResult<GeckoSession> {
                closeActivePopup()
                return onOpenNewTabFromPopup(uri)
            }
        }

        popupSession.open(runtimeProvider())

        val extensionName = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id
        val optionsUrl = extension.metaData.optionsPageUrl?.takeIf { it.isNotBlank() }

        _activePopup.value = ActiveExtensionPopup(
            extensionId = extension.id,
            extensionName = extensionName,
            optionsPageUrl = optionsUrl,
            session = popupSession,
        )

        return GeckoResult.fromValue(popupSession)
    }

    fun closeActivePopup() {
        val current = _activePopup.value ?: return
        _activePopup.value = null
        current.session.contentDelegate = null
        current.session.navigationDelegate = null
        current.session.promptDelegate = null
        current.session.permissionDelegate = null
        runCatching {
            if (current.session.isOpen) {
                current.session.close()
            }
        }
    }
}
