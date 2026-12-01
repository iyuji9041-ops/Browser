package com.zaswix.browser.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Full-bleed dark monochromatic launch animation for the Zaswix Z logo:
 * 1. Precision spring pop-in with expanding concentric monochromatic pulse rings
 * 2. Diagonal metallic specular light sweep across the clipped squircle Z mark
 * 3. Smooth zoom-through dissolve into the main browser start page
 */
@Composable
fun LaunchSplashOverlay(
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val logoScale = remember { Animatable(0.76f) }
    val logoAlpha = remember { Animatable(0f) }
    val ringProgress = remember { Animatable(0f) }
    val sheenProgress = remember { Animatable(-0.6f) }
    val overlayAlpha = remember { Animatable(1f) }

    val ringColor = MaterialTheme.colorScheme.onSurface
    val sheenColor = MaterialTheme.colorScheme.onSurface
    val logoShape = remember { RoundedCornerShape(30.dp) }

    LaunchedEffect(Unit) {
        // Stage 1: Logo springs into focus while monochromatic pulse rings expand
        coroutineScope {
            launch {
                logoAlpha.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                )
            }
            launch {
                logoScale.animateTo(
                    targetValue = 1f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                )
            }
            launch {
                ringProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 680, easing = FastOutSlowInEasing),
                )
            }
            launch {
                // Stage 2: Diagonal metallic sheen sweeps across the Z emblem
                delay(240L)
                sheenProgress.animateTo(
                    targetValue = 1.6f,
                    animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
                )
            }
        }

        delay(90L)

        // Stage 3: Smooth zoom-through exit into the browser viewport
        coroutineScope {
            launch {
                logoScale.animateTo(
                    targetValue = 1.18f,
                    animationSpec = tween(durationMillis = 280, easing = FastOutLinearInEasing),
                )
            }
            launch {
                overlayAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
                )
            }
        }

        onFinished()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .alpha(overlayAlpha.value)
            .background(MaterialTheme.colorScheme.background)
            .testTag("launch_splash_overlay"),
        contentAlignment = Alignment.Center,
    ) {
        // Expanding concentric monochromatic rings behind the logo
        Canvas(modifier = Modifier.size(260.dp)) {
            val progress = ringProgress.value
            if (progress > 0f && progress < 1f) {
                val baseRadius = size.minDimension * 0.23f
                val maxRadius = size.minDimension * 0.49f

                val primaryRadius = baseRadius + (maxRadius - baseRadius) * progress
                val primaryAlpha = (1f - progress) * 0.24f
                drawCircle(
                    color = ringColor.copy(alpha = primaryAlpha),
                    radius = primaryRadius,
                    style = Stroke(width = 1.5.dp.toPx()),
                )

                val secondaryProgress = ((progress - 0.14f) / 0.86f).coerceIn(0f, 1f)
                if (secondaryProgress > 0f) {
                    val secondaryRadius = baseRadius + (maxRadius - baseRadius) * 0.78f * secondaryProgress
                    val secondaryAlpha = (1f - secondaryProgress) * 0.14f
                    drawCircle(
                        color = ringColor.copy(alpha = secondaryAlpha),
                        radius = secondaryRadius,
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            }
        }

        // Clipped squircle Zaswix app icon with diagonal titanium sheen sweep
        Surface(
            modifier = Modifier
                .size(116.dp)
                .graphicsLayer {
                    scaleX = logoScale.value
                    scaleY = logoScale.value
                    alpha = logoAlpha.value
                }
                .testTag("launch_splash_logo"),
            shape = logoShape,
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            shadowElevation = 12.dp,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
            ),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(logoShape),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.zaswix_app_icon),
                    contentDescription = stringResource(R.string.cd_zaswix_logo),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )

                // Metallic diagonal specular sweep over the Z emblem
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val sweep = sheenProgress.value
                    if (sweep > -0.55f && sweep < 1.55f) {
                        val bandWidth = size.width * 0.42f
                        val center = size.width * sweep
                        val brush = Brush.linearGradient(
                            colors = listOf(
                                Color.Transparent,
                                sheenColor.copy(alpha = 0.26f),
                                Color.Transparent,
                            ),
                            start = Offset(center - bandWidth, center - bandWidth),
                            end = Offset(center + bandWidth, center + bandWidth),
                        )
                        drawRect(brush = brush)
                    }
                }
            }
        }
    }
}
