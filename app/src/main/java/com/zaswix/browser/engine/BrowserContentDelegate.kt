package com.zaswix.browser.engine

import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.ContentDelegate.ContextElement
import org.mozilla.geckoview.WebResponse

enum class TabCrashState {
    NONE,
    CRASHED,
    KILLED,
}

data class ContextMenuRequest(
    val linkUri: String?,
    val imageUri: String?,
    val title: String?,
    val altText: String?,
) {
    val hasLink: Boolean
        get() = !linkUri.isNullOrBlank()

    val hasImage: Boolean
        get() = !imageUri.isNullOrBlank()

    val primaryUrl: String
        get() = linkUri?.takeIf { it.isNotBlank() } ?: imageUri.orEmpty()
}

/**
 * GeckoSession.ContentDelegate handling page titles, downloads, fullscreen video mode,
 * link/image long-press context menus, and content process crash/kill recovery.
 */
class BrowserContentDelegate(
    private val tabId: String,
    private val onTitleUpdated: (tabId: String, title: String) -> Unit,
    private val onFullScreenChanged: (tabId: String, fullScreen: Boolean) -> Unit,
    private val onContextMenuRequested: (ContextMenuRequest) -> Unit,
    private val onProcessTerminated: (tabId: String, crashState: TabCrashState) -> Unit,
    private val onDownloadRequested: (GeckoSession, WebResponse) -> Unit,
) : GeckoSession.ContentDelegate {

    override fun onTitleChange(session: GeckoSession, title: String?) {
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: return
        onTitleUpdated(tabId, cleanTitle)
    }

    override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
        onFullScreenChanged(tabId, fullScreen)
    }

    override fun onContextMenu(
        session: GeckoSession,
        screenX: Int,
        screenY: Int,
        element: ContextElement,
    ) {
        val linkUri = element.linkUri?.trim()?.takeIf { it.isNotEmpty() }
        val isImageOrMedia = element.type == ContextElement.TYPE_IMAGE ||
            element.type == ContextElement.TYPE_VIDEO ||
            element.type == ContextElement.TYPE_AUDIO
        val imageUri = if (isImageOrMedia) {
            element.srcUri?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        if (linkUri == null && imageUri == null) {
            return
        }

        onContextMenuRequested(
            ContextMenuRequest(
                linkUri = linkUri,
                imageUri = imageUri,
                title = element.title?.trim()?.takeIf { it.isNotEmpty() },
                altText = element.altText?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }

    override fun onCrash(session: GeckoSession) {
        onProcessTerminated(tabId, TabCrashState.CRASHED)
    }

    override fun onKill(session: GeckoSession) {
        onProcessTerminated(tabId, TabCrashState.KILLED)
    }

    override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
        onDownloadRequested(session, response)
    }
}
