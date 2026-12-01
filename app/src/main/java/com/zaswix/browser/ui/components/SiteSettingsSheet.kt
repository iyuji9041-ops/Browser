package com.zaswix.browser.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.data.SitePermissionSetting
import com.zaswix.browser.data.SiteSettings
import com.zaswix.browser.data.SiteTrackingProtectionLevel

/**
 * Per-host Site Settings sheet opened by tapping the address-bar security lock icon.
 * Allows fine-grained control over permissions, popups, desktop mode, JavaScript,
 * tracking protection, and clearing site storage for the active host only.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SiteSettingsSheet(
    host: String,
    isSecure: Boolean,
    settings: SiteSettings,
    globalTextSizePercent: Int = 100,
    effectiveDesktopMode: Boolean,
    onUpdateSettings: ((SiteSettings) -> SiteSettings) -> Unit,
    onClearSiteData: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Host header + TLS connection status
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (isSecure) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = stringResource(
                        if (isSecure) R.string.cd_secure_connection else R.string.cd_insecure_connection,
                    ),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = host.ifBlank { stringResource(R.string.site_settings_title) },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            if (isSecure) R.string.site_settings_secure_label else R.string.site_settings_insecure_label,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Permissions section (Camera, Mic, Location, Notifications, Popups)
            Text(
                text = stringResource(R.string.site_settings_section_permissions).uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SitePermissionSelectorRow(
                        label = stringResource(R.string.permission_label_camera),
                        selected = settings.camera,
                        includeAsk = true,
                        onSelect = { next -> onUpdateSettings { it.copy(camera = next) } },
                        testTagPrefix = "site_perm_camera",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    SitePermissionSelectorRow(
                        label = stringResource(R.string.permission_label_microphone),
                        selected = settings.microphone,
                        includeAsk = true,
                        onSelect = { next -> onUpdateSettings { it.copy(microphone = next) } },
                        testTagPrefix = "site_perm_mic",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    SitePermissionSelectorRow(
                        label = stringResource(R.string.permission_label_location),
                        selected = settings.location,
                        includeAsk = true,
                        onSelect = { next -> onUpdateSettings { it.copy(location = next) } },
                        testTagPrefix = "site_perm_location",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    SitePermissionSelectorRow(
                        label = stringResource(R.string.permission_label_notifications),
                        selected = settings.notifications,
                        includeAsk = true,
                        onSelect = { next -> onUpdateSettings { it.copy(notifications = next) } },
                        testTagPrefix = "site_perm_notifications",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    SitePermissionSelectorRow(
                        label = stringResource(R.string.site_settings_popups),
                        selected = settings.popups,
                        includeAsk = false,
                        onSelect = { next -> onUpdateSettings { it.copy(popups = next) } },
                        testTagPrefix = "site_perm_popups",
                    )
                }
            }

            // Content & Protection section
            Text(
                text = stringResource(R.string.site_settings_section_controls).uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SiteToggleRow(
                        title = stringResource(R.string.tools_desktop_site),
                        subtitle = stringResource(R.string.site_settings_desktop_desc),
                        checked = effectiveDesktopMode,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(desktopMode = enabled) }
                        },
                        testTag = "site_settings_desktop_switch",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    SiteToggleRow(
                        title = stringResource(R.string.site_settings_javascript),
                        subtitle = stringResource(R.string.site_settings_javascript_desc),
                        checked = settings.javascriptEnabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(javascriptEnabled = enabled) }
                        },
                        testTag = "site_settings_js_switch",
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    TrackingProtectionRow(
                        selected = settings.trackingProtection,
                        onSelect = { level ->
                            onUpdateSettings { it.copy(trackingProtection = level) }
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
                    val effectiveTextSize = settings.textSizePercent ?: globalTextSizePercent
                    TextSizeControlRow(
                        title = stringResource(R.string.site_settings_text_size_title),
                        subtitle = if (settings.textSizePercent == null) {
                            stringResource(R.string.site_settings_text_size_default, globalTextSizePercent)
                        } else {
                            null
                        },
                        currentPercent = effectiveTextSize,
                        canReset = settings.textSizePercent != null,
                        onChangePercent = { next ->
                            onUpdateSettings { it.copy(textSizePercent = next.coerceIn(75, 200)) }
                        },
                        onReset = {
                            onUpdateSettings { it.copy(textSizePercent = null) }
                        },
                    )
                }
            }

            // Clear site data for this host only
            OutlinedButton(
                onClick = onClearSiteData,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("site_settings_clear_data_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteSweep,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.site_settings_clear_data),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun SitePermissionSelectorRow(
    label: String,
    selected: SitePermissionSetting,
    includeAsk: Boolean,
    onSelect: (SitePermissionSetting) -> Unit,
    testTagPrefix: String,
) {
    val options = if (includeAsk) {
        listOf(SitePermissionSetting.ASK, SitePermissionSetting.ALLOW, SitePermissionSetting.BLOCK)
    } else {
        listOf(SitePermissionSetting.BLOCK, SitePermissionSetting.ALLOW)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { option ->
                val isSelected = selected == option
                val textRes = when (option) {
                    SitePermissionSetting.ASK -> R.string.site_perm_ask
                    SitePermissionSetting.ALLOW -> R.string.site_perm_allow
                    SitePermissionSetting.BLOCK -> R.string.site_perm_block
                }
                Surface(
                    onClick = { onSelect(option) },
                    shape = MaterialTheme.shapes.small,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 36.dp)
                        .testTag("${testTagPrefix}_${option.name.lowercase()}"),
                ) {
                    Text(
                        text = stringResource(textRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackingProtectionRow(
    selected: SiteTrackingProtectionLevel,
    onSelect: (SiteTrackingProtectionLevel) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.site_settings_tracking_protection),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SiteTrackingProtectionLevel.entries.forEach { level ->
                val isSelected = selected == level
                val labelRes = when (level) {
                    SiteTrackingProtectionLevel.STRICT -> R.string.site_etp_strict
                    SiteTrackingProtectionLevel.STANDARD -> R.string.site_etp_standard
                    SiteTrackingProtectionLevel.OFF -> R.string.site_etp_off
                }
                Surface(
                    onClick = { onSelect(level) },
                    shape = MaterialTheme.shapes.small,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 40.dp)
                        .testTag("site_etp_${level.name.lowercase()}"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 9.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SiteToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                uncheckedBorderColor = MaterialTheme.colorScheme.outline,
            ),
        )
    }
}

@Composable
internal fun TextSizeControlRow(
    title: String,
    subtitle: String?,
    currentPercent: Int,
    canReset: Boolean,
    onChangePercent: (Int) -> Unit,
    onReset: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (canReset) {
            TextButton(onClick = onReset) {
                Text(
                    text = stringResource(R.string.text_size_reset),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        IconButton(
            enabled = currentPercent > 75,
            onClick = { onChangePercent((currentPercent - 10).coerceAtLeast(75)) },
            modifier = Modifier
                .size(34.dp)
                .testTag("text_size_decrease_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Remove,
                contentDescription = stringResource(R.string.cd_text_size_decrease),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = "$currentPercent%",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        IconButton(
            enabled = currentPercent < 200,
            onClick = { onChangePercent((currentPercent + 10).coerceAtMost(200)) },
            modifier = Modifier
                .size(34.dp)
                .testTag("text_size_increase_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = stringResource(R.string.cd_text_size_increase),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
