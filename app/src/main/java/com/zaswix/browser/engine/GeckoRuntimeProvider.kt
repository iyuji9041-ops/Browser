package com.zaswix.browser.engine

import android.content.Context
import com.zaswix.browser.data.BrowserPreferences
import com.zaswix.browser.data.DohMode
import com.zaswix.browser.data.DohProvider
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

/**
 * Thread-safe process-wide singleton managing the single GeckoRuntime instance.
 * Configures Strict Enhanced Tracking Protection, HTTPS-Only mode, and DNS-over-HTTPS (DoH).
 */
object GeckoRuntimeProvider {

    const val DEFAULT_DOH_URI = "https://mozilla.cloudflare-dns.com/dns-query"

    @Volatile
    private var runtimeInstance: GeckoRuntime? = null

    /**
     * Returns the active GeckoRuntime without creating one, allowing background workers to
     * determine whether the browser UI has already initialized Gecko.
     */
    fun getOrNull(): GeckoRuntime? = runtimeInstance

    fun getOrCreate(context: Context): GeckoRuntime {
        runtimeInstance?.let { return it }
        return synchronized(this) {
            runtimeInstance ?: createRuntime(context.applicationContext).also {
                runtimeInstance = it
            }
        }
    }

    private fun createRuntime(appContext: Context): GeckoRuntime {
        val contentBlockingSettings = ContentBlocking.Settings.Builder()
            .antiTracking(ContentBlocking.AntiTracking.STRICT)
            .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.STRICT)
            .strictSocialTrackingProtection(true)
            .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS)
            .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
            .build()

        val runtimeSettings = GeckoRuntimeSettings.Builder()
            .contentBlocking(contentBlockingSettings)
            .allowInsecureConnections(GeckoRuntimeSettings.HTTPS_ONLY)
            .trustedRecursiveResolverMode(GeckoRuntimeSettings.TRR_MODE_OFF)
            .trustedRecursiveResolverUri(DohProvider.MULLVAD.uri)
            .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
            .automaticFontSizeAdjustment(true)
            .aboutConfigEnabled(false)
            .consoleOutput(false)
            .javaScriptEnabled(true)
            .webFontsEnabled(true)
            // Enable Gecko login form detection so Autocomplete.StorageDelegate and PromptDelegate
            // receive save/autofill callbacks (saving itself is gated by user settings and private mode).
            .loginAutofillEnabled(true)
            .build()

        return GeckoRuntime.create(appContext, runtimeSettings)
    }

    fun updateHttpsOnly(context: Context, enabled: Boolean) {
        val runtime = getOrNull() ?: return
        runtime.settings.setAllowInsecureConnections(
            if (enabled) {
                GeckoRuntimeSettings.HTTPS_ONLY
            } else {
                GeckoRuntimeSettings.ALLOW_ALL
            },
        )
    }

    fun updateDnsOverHttps(
        context: Context,
        mode: DohMode,
        provider: DohProvider,
        customUrl: String,
    ) {
        val runtime = getOrNull() ?: return
        if (mode == DohMode.OFF) {
            runtime.settings.setTrustedRecursiveResolverMode(GeckoRuntimeSettings.TRR_MODE_OFF)
        } else {
            val resolvedUri = BrowserPreferences.resolveEffectiveDohUri(provider, customUrl)
            runtime.settings.setTrustedRecursiveResolverUri(resolvedUri)
            runtime.settings.setTrustedRecursiveResolverMode(
                when (mode) {
                    DohMode.ONLY -> GeckoRuntimeSettings.TRR_MODE_ONLY
                    DohMode.FIRST -> GeckoRuntimeSettings.TRR_MODE_FIRST
                    DohMode.OFF -> GeckoRuntimeSettings.TRR_MODE_OFF
                },
            )
        }
    }

    fun updateFontSizePercent(percent: Int) {
        val runtime = getOrNull() ?: return
        applyFontSizePercent(runtime.settings, percent)
    }

    internal fun applyFontSizePercent(settings: GeckoRuntimeSettings, percent: Int) {
        val clamped = percent.coerceIn(75, 200)
        if (clamped == 100) {
            // GeckoView throws IllegalStateException if setFontSizeFactor(...) is called while
            // automaticFontSizeAdjustment is enabled; enabling automatic adjustment handles 100%.
            settings.setAutomaticFontSizeAdjustment(true)
        } else {
            settings.setAutomaticFontSizeAdjustment(false)
            settings.setFontSizeFactor(clamped / 100f)
        }
    }
}
