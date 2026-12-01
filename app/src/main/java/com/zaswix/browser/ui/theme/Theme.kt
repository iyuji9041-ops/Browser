package com.zaswix.browser.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val ZaswixDarkColorScheme = darkColorScheme(
    primary = MonochromePrimary,
    onPrimary = MonochromeOnPrimary,
    primaryContainer = MonochromePrimaryContainer,
    onPrimaryContainer = MonochromeOnPrimaryContainer,
    secondary = MonochromeSecondary,
    onSecondary = MonochromeOnSecondary,
    secondaryContainer = MonochromeSecondaryContainer,
    onSecondaryContainer = MonochromeOnSecondaryContainer,
    tertiary = MonochromeTertiary,
    onTertiary = MonochromeOnTertiary,
    tertiaryContainer = MonochromeTertiaryContainer,
    onTertiaryContainer = MonochromeOnTertiaryContainer,
    background = MonochromeBackground,
    onBackground = MonochromeOnSurface,
    surface = MonochromeSurface,
    onSurface = MonochromeOnSurface,
    surfaceVariant = MonochromeSurfaceContainerHigh,
    onSurfaceVariant = MonochromeOnSurfaceVariant,
    surfaceDim = MonochromeSurfaceDim,
    surfaceBright = MonochromeSurfaceBright,
    surfaceContainerLowest = MonochromeSurfaceContainerLowest,
    surfaceContainerLow = MonochromeSurfaceContainerLow,
    surfaceContainer = MonochromeSurfaceContainer,
    surfaceContainerHigh = MonochromeSurfaceContainerHigh,
    surfaceContainerHighest = MonochromeSurfaceContainerHighest,
    outline = MonochromeOutline,
    outlineVariant = MonochromeOutlineVariant,
    error = MonochromeError,
    onError = MonochromeOnError,
    errorContainer = MonochromeErrorContainer,
    onErrorContainer = MonochromeOnErrorContainer,
)

private val ZaswixShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

@Composable
fun ZaswixBrowserTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = ZaswixDarkColorScheme,
        typography = ZaswixTypography,
        shapes = ZaswixShapes,
        content = content,
    )
}
