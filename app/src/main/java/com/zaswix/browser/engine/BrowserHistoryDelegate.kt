package com.zaswix.browser.engine

import com.zaswix.browser.data.BrowserRepository
import com.zaswix.browser.model.OmniboxInputParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession

/**
 * GeckoSession.HistoryDelegate persisting top-level non-private visits and answering
 * Gecko's getVisited queries so :visited link styling works across sessions.
 */
class BrowserHistoryDelegate(
    private val repository: BrowserRepository,
    private val scope: CoroutineScope,
    private val isPrivateSession: () -> Boolean,
    private val currentTitleProvider: () -> String,
) : GeckoSession.HistoryDelegate {

    override fun onVisited(
        session: GeckoSession,
        url: String,
        lastVisitedURL: String?,
        flags: Int,
    ): GeckoResult<Boolean> {
        if (isPrivateSession()) {
            return GeckoResult.fromValue(false)
        }
        val isTopLevel = (flags and GeckoSession.HistoryDelegate.VISIT_TOP_LEVEL) != 0
        val isError = (flags and GeckoSession.HistoryDelegate.VISIT_UNRECOVERABLE_ERROR) != 0
        if (!isTopLevel || isError ||
            url.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true) ||
            OmniboxInputParser.isViewSourceUrl(url)
        ) {
            return GeckoResult.fromValue(false)
        }

        val title = currentTitleProvider().takeIf { it.isNotBlank() && it != "New Tab" } ?: url
        scope.launch {
            repository.recordHistory(title = title, url = url)
        }
        return GeckoResult.fromValue(true)
    }

    override fun getVisited(
        session: GeckoSession,
        urls: Array<String>,
    ): GeckoResult<BooleanArray> {
        if (isPrivateSession() || urls.isEmpty()) {
            return GeckoResult.fromValue(BooleanArray(urls.size))
        }
        return GeckoResult.fromValue(repository.getVisitedFlags(urls))
    }
}
