package com.zaswix.browser.ui.components

import android.content.Context
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

private class GeckoSwipeRefreshLayout(context: Context) : SwipeRefreshLayout(context) {
    var canPullToRefresh: () -> Boolean = { false }

    // Only allow SwipeRefresh to intercept downward drags when GeckoView is actually at scrollY == 0
    // and not in blank/fullscreen/reading-mode states so normal page scrolling never hangs.
    override fun canChildScrollUp(): Boolean = !canPullToRefresh()
}

@Composable
fun GeckoWebView(
    session: GeckoSession?,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
    canPullToRefresh: () -> Boolean = { false },
    onRefresh: () -> Unit = {},
) {
    val context = LocalContext.current
    var pullRefreshActive by remember { mutableStateOf(false) }

    val geckoView = remember(context) {
        GeckoView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            isFocusable = true
            isFocusableInTouchMode = true
            coverUntilFirstPaint(0xFF0E0E10.toInt())
        }
    }

    val refreshLayout = remember(context, geckoView) {
        GeckoSwipeRefreshLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setColorSchemeColors(0xFFE4E4E7.toInt())
            setProgressBackgroundColorSchemeColor(0xFF1F1F24.toInt())
            addView(geckoView)
        }
    }

    DisposableEffect(geckoView) {
        onDispose {
            if (geckoView.session != null) {
                geckoView.releaseSession()
            }
        }
    }

    AndroidView(
        factory = { refreshLayout },
        update = { container ->
            container.canPullToRefresh = canPullToRefresh
            container.isEnabled = canPullToRefresh()
            container.setOnRefreshListener {
                if (canPullToRefresh()) {
                    pullRefreshActive = true
                    onRefresh()
                } else {
                    container.isRefreshing = false
                }
            }
            if (!isLoading && pullRefreshActive) {
                pullRefreshActive = false
            }
            container.isRefreshing = pullRefreshActive && isLoading

            if (geckoView.session !== session) {
                pullRefreshActive = false
                container.isRefreshing = false
                if (geckoView.session != null) {
                    runCatching { geckoView.releaseSession() }
                }
                if (session != null) {
                    runCatching { geckoView.setSession(session) }
                }
            }
        },
        modifier = modifier.testTag("gecko_web_view"),
    )
}
