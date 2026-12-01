package com.zaswix.browser

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import com.zaswix.browser.engine.ExtensionUpdateWorker
import com.zaswix.browser.ui.BrowserScreen
import com.zaswix.browser.ui.BrowserViewModel
import com.zaswix.browser.ui.components.LaunchSplashOverlay
import com.zaswix.browser.ui.theme.ZaswixBrowserTheme
import com.zaswix.browser.util.WebAppShortcutHelper

// FragmentActivity (a subclass of ComponentActivity) is required by AndroidX BiometricPrompt
// to gate password autofill behind biometric or device-credential authentication.
class MainActivity : FragmentActivity() {

    private val viewModel: BrowserViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Immediately hand off Android 12+ system splash into the animated Compose logo reveal
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                splashScreenView.remove()
            }
        }

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        // Schedule 24-hour network-constrained extension auto-updates via WorkManager.
        ExtensionUpdateWorker.schedulePeriodicUpdates(applicationContext)

        val launchedFromExternalLink = intent?.action == Intent.ACTION_VIEW && !intent.dataString.isNullOrBlank()
        handleIncomingIntent(intent)

        setContent {
            ZaswixBrowserTheme {
                var showLaunchSplash by rememberSaveable { mutableStateOf(!launchedFromExternalLink) }

                Box(modifier = Modifier.fillMaxSize()) {
                    BrowserScreen(viewModel = viewModel)
                    if (showLaunchSplash) {
                        LaunchSplashOverlay(
                            onFinished = { showLaunchSplash = false },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val incomingUrl = intent.dataString
            if (!incomingUrl.isNullOrBlank()) {
                val isWebApp = intent.getBooleanExtra(WebAppShortcutHelper.EXTRA_WEBAPP_MODE, false)
                val appTitle = intent.getStringExtra(WebAppShortcutHelper.EXTRA_WEBAPP_TITLE).orEmpty()
                viewModel.handleExternalUrl(
                    url = incomingUrl,
                    standaloneWebApp = isWebApp,
                    appTitle = appTitle,
                )
            }
        }
    }
}
