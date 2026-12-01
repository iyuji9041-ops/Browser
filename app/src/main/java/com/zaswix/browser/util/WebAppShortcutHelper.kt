package com.zaswix.browser.util

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.zaswix.browser.MainActivity
import com.zaswix.browser.model.OmniboxInputParser

/**
 * Pins any website to the Android launcher as a standalone Web App shortcut
 * that launches directly inside Zaswix Browser's immersive standalone mode.
 */
object WebAppShortcutHelper {
    const val EXTRA_WEBAPP_MODE = "com.zaswix.browser.EXTRA_WEBAPP_MODE"
    const val EXTRA_WEBAPP_TITLE = "com.zaswix.browser.EXTRA_WEBAPP_TITLE"

    fun pinWebsiteAsApp(
        context: Context,
        title: String,
        url: String,
    ): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return false
        }

        val cleanUrl = OmniboxInputParser.stripViewSourcePrefix(url).trim()
        if (cleanUrl.isEmpty() || cleanUrl.equals(OmniboxInputParser.BLANK_URL, ignoreCase = true)) {
            return false
        }

        val host = OmniboxInputParser.extractDisplayHost(cleanUrl)
        val appLabel = title.trim().ifEmpty { host.ifEmpty { "Web App" } }.take(28)
        val shortcutId = "webapp_${cleanUrl.hashCode()}_${System.currentTimeMillis()}"

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(cleanUrl)
            putExtra(EXTRA_WEBAPP_MODE, true)
            putExtra(EXTRA_WEBAPP_TITLE, appLabel)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val iconBitmap = createMonochromeBadgeBitmap(appLabel)

        val shortcutInfo = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(appLabel)
            .setLongLabel(appLabel)
            .setIcon(IconCompat.createWithAdaptiveBitmap(iconBitmap))
            .setIntent(launchIntent)
            .build()

        return ShortcutManagerCompat.requestPinShortcut(context, shortcutInfo, null)
    }

    private fun createMonochromeBadgeBitmap(label: String): Bitmap {
        val size = 192
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF141417.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF34343D.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        val inset = 28f
        canvas.drawRoundRect(
            RectF(inset, inset, size - inset, size - inset),
            28f,
            28f,
            borderPaint,
        )

        val initial = label.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "W"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF2F2F4.toInt()
            textSize = 72f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val fontMetrics = textPaint.fontMetrics
        val baseline = (size / 2f) - (fontMetrics.ascent + fontMetrics.descent) / 2f
        canvas.drawText(initial, size / 2f, baseline, textPaint)

        return bitmap
    }
}
