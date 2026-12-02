package com.zaswix.browser.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.data.DetectedMedia
import com.zaswix.browser.data.DetectedMediaType
import com.zaswix.browser.data.HlsVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Draggable edge-snapping floating media download button rendered over the GeckoView viewport.
 * Semi-transparent when idle; tap opens DetectedMediaSheet, long-press hides for the current site.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FloatingMediaDownloadButton(
    downloadableCount: Int,
    snapRight: Boolean,
    verticalFraction: Float,
    onPositionChanged: (snapRight: Boolean, verticalFraction: Float) -> Unit,
    onClick: () -> Unit,
    onLongPressHideForSite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val buttonSizeDp = 52.dp
    val edgeMarginDp = 12.dp

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val buttonSizePx = with(density) { buttonSizeDp.toPx() }
        val edgeMarginPx = with(density) { edgeMarginDp.toPx() }
        val bottomDockClearancePx = with(density) { 104.dp.toPx() }

        val minX = edgeMarginPx
        val maxX = (widthPx - buttonSizePx - edgeMarginPx).coerceAtLeast(minX)
        val minY = edgeMarginPx
        val maxY = (heightPx - buttonSizePx - bottomDockClearancePx).coerceAtLeast(minY)

        var isDragging by remember { mutableStateOf(false) }
        var dragX by remember { mutableFloatStateOf(if (snapRight) maxX else minX) }
        var dragY by remember { mutableFloatStateOf(minY + (maxY - minY) * verticalFraction.coerceIn(0f, 1f)) }

        LaunchedEffect(snapRight, verticalFraction, widthPx, heightPx) {
            if (!isDragging) {
                dragX = if (snapRight) maxX else minX
                dragY = minY + (maxY - minY) * verticalFraction.coerceIn(0f, 1f)
            }
        }

        val targetX = if (isDragging) dragX else if (snapRight) maxX else minX
        val animatedX by animateFloatAsState(targetValue = targetX, label = "media_fab_snap_x")
        val animatedY by animateFloatAsState(targetValue = dragY, label = "media_fab_snap_y")

        val idleAlpha = if (isDragging) 1f else 0.72f

        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = animatedX.roundToInt(),
                        y = animatedY.coerceIn(minY, maxY).roundToInt(),
                    )
                }
                .size(buttonSizeDp)
                .alpha(idleAlpha)
                .pointerInput(maxX, maxY) {
                    detectDragGestures(
                        onDragStart = { isDragging = true },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragX = (dragX + dragAmount.x).coerceIn(minX, maxX)
                            dragY = (dragY + dragAmount.y).coerceIn(minY, maxY)
                        },
                        onDragEnd = {
                            val centerX = dragX + buttonSizePx / 2f
                            val nextSnapRight = centerX >= widthPx / 2f
                            val nextFraction = if (maxY > minY) {
                                ((dragY - minY) / (maxY - minY)).coerceIn(0.12f, 0.85f)
                            } else {
                                0.72f
                            }
                            dragX = if (nextSnapRight) maxX else minX
                            isDragging = false
                            onPositionChanged(nextSnapRight, nextFraction)
                        },
                        onDragCancel = { isDragging = false },
                    )
                }
                .testTag("floating_media_download_button"),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .combinedClickable(
                        onClick = onClick,
                        onLongClick = onLongPressHideForSite,
                    ),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = stringResource(R.string.cd_floating_media_download),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            if (downloadableCount > 0) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(20.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (downloadableCount > 9) "9+" else downloadableCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetectedMediaSheet(
    items: List<DetectedMedia>,
    onDismiss: () -> Unit,
    onDownloadMedia: (DetectedMedia, HlsVariant?) -> Unit,
    onCopyLink: (String) -> Unit,
    onOpenInNewTab: (String) -> Unit,
    engineStatus: String = "yt-dlp (Python 3.12)",
    otaButtonLabel: String = "OTA Update",
    otaUpdateStatus: String? = null,
    isUpdatingExtractor: Boolean = false,
    onOtaUpdate: () -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val hasYtDlpMedia = remember(items) { items.any { it.mediaType == DetectedMediaType.YTDLP } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.detected_media_sheet_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            if (hasYtDlpMedia) {
                YtDlpOtaCard(
                    engineStatus = engineStatus,
                    otaButtonLabel = otaButtonLabel,
                    otaUpdateStatus = otaUpdateStatus,
                    isUpdatingExtractor = isUpdatingExtractor,
                    onOtaUpdate = onOtaUpdate,
                    compact = true,
                    testTagPrefix = "detected_media_ota",
                )
            }

            if (items.isEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.detected_media_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .testTag("detected_media_list"),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = items, key = { it.id }) { media ->
                        DetectedMediaRow(
                            media = media,
                            onDownload = { variant -> onDownloadMedia(media, variant) },
                            onCopyLink = { onCopyLink(media.url) },
                            onOpenInNewTab = { onOpenInNewTab(media.url) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DetectedMediaRow(
    media: DetectedMedia,
    onDownload: (HlsVariant?) -> Unit,
    onCopyLink: () -> Unit,
    onOpenInNewTab: () -> Unit,
) {
    val context = LocalContext.current
    var selectedVariant by remember(media.id, media.hlsVariants) {
        mutableStateOf(media.hlsVariants.firstOrNull())
    }
    var showQualityMenu by remember { mutableStateOf(false) }

    val metaLabel = remember(media.contentLength, media.durationSeconds) {
        val parts = mutableListOf<String>()
        if (media.contentLength > 0L) {
            parts.add(Formatter.formatShortFileSize(context, media.contentLength))
        }
        if (media.durationSeconds > 0.0) {
            parts.add(formatDurationSeconds(media.durationSeconds))
        }
        if (parts.isEmpty()) {
            context.getString(R.string.detected_media_size_unknown)
        } else {
            parts.joinToString("  •  ")
        }
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("detected_media_item_${media.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MediaPosterThumbnail(
                    posterUrl = media.poster,
                    isAudio = media.mediaType == DetectedMediaType.MP3 || media.mediaType == DetectedMediaType.AUDIO,
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = media.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = media.mediaType.chipLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = metaLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (media.drm) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.detected_media_protected),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            } else {
                if (media.hlsVariants.isNotEmpty()) {
                    if (media.isEnrichingFormats) {
                        Text(
                            text = stringResource(R.string.detected_media_loading_qualities),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else if (media.enrichmentError.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.detected_media_enrichment_hint, media.enrichmentError),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box {
                        OutlinedButton(
                            onClick = { showQualityMenu = true },
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "${stringResource(R.string.detected_media_quality_label)}: ${selectedVariant?.label.orEmpty()}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(
                                imageVector = Icons.Rounded.ArrowDropDown,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DropdownMenu(
                            expanded = showQualityMenu,
                            onDismissRequest = { showQualityMenu = false },
                        ) {
                            media.hlsVariants.forEach { variant ->
                                DropdownMenuItem(
                                    text = { Text(variant.label) },
                                    onClick = {
                                        selectedVariant = variant
                                        showQualityMenu = false
                                    },
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { onDownload(selectedVariant) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.detected_media_download),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }

                    OutlinedButton(
                        onClick = onCopyLink,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.detected_media_copy_link),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    OutlinedButton(
                        onClick = onOpenInNewTab,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInNew,
                            contentDescription = stringResource(R.string.detected_media_open_tab),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaPosterThumbnail(
    posterUrl: String,
    isAudio: Boolean,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = posterUrl) {
        value = if (posterUrl.startsWith("http://", ignoreCase = true) ||
            posterUrl.startsWith("https://", ignoreCase = true)
        ) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL(posterUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5_000
                        readTimeout = 5_000
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            conn.inputStream.use { stream ->
                                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                                BitmapFactory.decodeStream(stream, null, opts)
                            }
                        } else {
                            null
                        }
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                }.getOrNull()
            }
        } else {
            null
        }
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.size(56.dp),
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (isAudio) Icons.Rounded.AudioFile else Icons.Rounded.VideoFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

private fun formatDurationSeconds(seconds: Double): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    val hrs = total / 3600
    val mins = (total % 3600) / 60
    val secs = total % 60
    return if (hrs > 0) {
        String.format(java.util.Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(java.util.Locale.US, "%d:%02d", mins, secs)
    }
}
