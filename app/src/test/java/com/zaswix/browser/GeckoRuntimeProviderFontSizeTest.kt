package com.zaswix.browser

import com.zaswix.browser.engine.GeckoRuntimeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeckoRuntimeProviderFontSizeTest {

    @Test
    fun `applyFontSizePercent handles 100 percent without throwing when automatic adjustment is enabled`() {
        val settings = GeckoRuntimeSettings.Builder()
            .automaticFontSizeAdjustment(true)
            .build()

        // Must not throw IllegalStateException on cold launch default 100%.
        GeckoRuntimeProvider.applyFontSizePercent(settings, 100)
        assertTrue(settings.automaticFontSizeAdjustment)

        GeckoRuntimeProvider.applyFontSizePercent(settings, 130)
        assertFalse(settings.automaticFontSizeAdjustment)
        assertEquals(1.30f, settings.fontSizeFactor, 0.001f)

        GeckoRuntimeProvider.applyFontSizePercent(settings, 40)
        assertFalse(settings.automaticFontSizeAdjustment)
        assertEquals(0.75f, settings.fontSizeFactor, 0.001f)

        GeckoRuntimeProvider.applyFontSizePercent(settings, 260)
        assertFalse(settings.automaticFontSizeAdjustment)
        assertEquals(2.00f, settings.fontSizeFactor, 0.001f)

        GeckoRuntimeProvider.applyFontSizePercent(settings, 100)
        assertTrue(settings.automaticFontSizeAdjustment)
    }
}
