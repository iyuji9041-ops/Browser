package com.zaswix.browser.ui.components

import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

@Composable
fun GeckoWebView(
    session: GeckoSession?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val geckoView = remember(context) {
        GeckoView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            coverUntilFirstPaint(0xFF0E0E10.toInt())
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
        factory = { geckoView },
        update = { view ->
            if (view.session !== session) {
                if (view.session != null) {
                    runCatching { view.releaseSession() }
                }
                if (session != null) {
                    runCatching { view.setSession(session) }
                }
            }
        },
        modifier = modifier.testTag("gecko_web_view"),
    )
}
