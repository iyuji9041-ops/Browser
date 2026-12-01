package com.zaswix.browser.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmarks
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FindInPage
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Storefront
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.engine.BrowserTab

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolsBottomSheet(
    activeTab: BrowserTab?,
    isCurrentPageBookmarked: Boolean,
    isDarkReaderEnabled: Boolean,
    extensionCount: Int,
    onDismiss: () -> Unit,
    onReloadOrStop: () -> Unit,
    onNewTab: () -> Unit,
    onNewIncognitoTab: () -> Unit,
    onToggleBookmark: () -> Unit,
    onCopyUrl: () -> Unit,
    onShareUrl: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenExtensions: () -> Unit,
    onBrowseAmo: () -> Unit,
    onOpenFindInPage: () -> Unit,
    onToggleDarkReader: () -> Unit,
    onToggleReadingMode: () -> Unit,
    onToggleDesktopMode: () -> Unit,
    onToggleViewSource: () -> Unit,
    onSaveAsPdf: () -> Unit = {},
    onInstallAsApp: () -> Unit,
    onInstallExtension: () -> Unit,
    onOpenSettings: () -> Unit,
    onRequestShredData: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val hasPage = activeTab != null && !activeTab.isBlank
    val isLoading = activeTab?.isLoading == true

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
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.tools_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            // Primary Quick Actions Row 1
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuickActionTile(
                    icon = if (isLoading) Icons.Rounded.Close else Icons.Rounded.Refresh,
                    label = stringResource(if (isLoading) R.string.tools_stop else R.string.tools_reload),
                    enabled = hasPage,
                    onClick = {
                        onReloadOrStop()
                        onDismiss()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_reload_stop"),
                )
                QuickActionTile(
                    icon = if (isCurrentPageBookmarked) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    label = stringResource(
                        if (isCurrentPageBookmarked) R.string.tools_bookmark_saved else R.string.tools_bookmark_add,
                    ),
                    enabled = hasPage,
                    onClick = {
                        onToggleBookmark()
                        onDismiss()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_toggle_bookmark"),
                )
                QuickActionTile(
                    icon = Icons.Rounded.Add,
                    label = stringResource(R.string.tools_new_tab),
                    enabled = true,
                    onClick = onNewTab,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_new_tab"),
                )
                QuickActionTile(
                    icon = Icons.Rounded.VisibilityOff,
                    label = stringResource(R.string.tools_incognito),
                    enabled = true,
                    onClick = onNewIncognitoTab,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_new_incognito"),
                )
            }

            // Library & Utility Row 2
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuickActionTile(
                    icon = Icons.Rounded.Bookmarks,
                    label = stringResource(R.string.tools_bookmarks),
                    enabled = true,
                    onClick = onOpenBookmarks,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_open_bookmarks"),
                )
                QuickActionTile(
                    icon = Icons.Rounded.History,
                    label = stringResource(R.string.tools_history),
                    enabled = true,
                    onClick = onOpenHistory,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_open_history"),
                )
                QuickActionTile(
                    icon = Icons.Rounded.Download,
                    label = stringResource(R.string.tools_downloads),
                    enabled = true,
                    onClick = onOpenDownloads,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_open_downloads"),
                )
                QuickActionTile(
                    icon = Icons.Rounded.Share,
                    label = stringResource(R.string.tools_share_url),
                    enabled = hasPage,
                    onClick = {
                        onShareUrl()
                        onDismiss()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tool_share_url"),
                )
            }

            // Display & Page Mode Switches
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ToolToggleRow(
                        icon = Icons.Rounded.DarkMode,
                        title = stringResource(R.string.tools_dark_reader),
                        subtitle = stringResource(R.string.tools_dark_reader_desc),
                        checked = isDarkReaderEnabled,
                        onCheckedChange = { onToggleDarkReader() },
                        testTag = "tool_dark_reader_toggle",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolToggleRow(
                        icon = Icons.Rounded.MenuBook,
                        title = stringResource(R.string.tools_reading_mode),
                        subtitle = stringResource(R.string.tools_reading_mode_desc),
                        checked = activeTab?.isReadingMode == true,
                        onCheckedChange = { onToggleReadingMode() },
                        testTag = "tool_reading_mode_toggle",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolToggleRow(
                        icon = Icons.Rounded.DesktopWindows,
                        title = stringResource(R.string.tools_desktop_site),
                        subtitle = stringResource(R.string.tools_desktop_site_desc),
                        checked = activeTab?.isDesktopMode == true,
                        onCheckedChange = { onToggleDesktopMode() },
                        testTag = "tool_desktop_toggle",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolToggleRow(
                        icon = Icons.Rounded.Code,
                        title = stringResource(R.string.tools_view_source),
                        subtitle = stringResource(R.string.tools_view_source_desc),
                        checked = activeTab?.isViewSource == true,
                        onCheckedChange = { onToggleViewSource() },
                        testTag = "tool_view_source_toggle",
                    )
                }
            }

            // Page & Power-User Actions
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ToolActionRow(
                        icon = Icons.Rounded.FindInPage,
                        title = stringResource(R.string.tools_find_in_page),
                        subtitle = stringResource(R.string.tools_find_in_page_desc),
                        onClick = onOpenFindInPage,
                        isDestructive = false,
                        testTag = "tool_find_in_page",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.PictureAsPdf,
                        title = stringResource(R.string.tools_save_as_pdf),
                        subtitle = stringResource(R.string.tools_save_as_pdf_desc),
                        onClick = onSaveAsPdf,
                        isDestructive = false,
                        testTag = "tool_save_as_pdf",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.InstallMobile,
                        title = stringResource(R.string.tools_install_webapp),
                        subtitle = stringResource(R.string.tools_install_webapp_desc),
                        onClick = onInstallAsApp,
                        isDestructive = false,
                        testTag = "tool_install_webapp",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.ContentCopy,
                        title = stringResource(R.string.tools_copy_url),
                        subtitle = activeTab?.url?.takeIf { !activeTab.isBlank } ?: stringResource(R.string.omnibox_placeholder),
                        onClick = {
                            onCopyUrl()
                            onDismiss()
                        },
                        isDestructive = false,
                        testTag = "tool_copy_url",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.Extension,
                        title = if (extensionCount > 0) {
                            "${stringResource(R.string.tools_extensions)} ($extensionCount)"
                        } else {
                            stringResource(R.string.tools_extensions)
                        },
                        subtitle = stringResource(R.string.tools_extensions_desc),
                        onClick = onOpenExtensions,
                        isDestructive = false,
                        testTag = "tool_open_extensions",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.Storefront,
                        title = stringResource(R.string.tools_browse_amo),
                        subtitle = stringResource(R.string.tools_browse_amo_desc),
                        onClick = onBrowseAmo,
                        isDestructive = false,
                        testTag = "tool_browse_amo",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.Add,
                        title = stringResource(R.string.tools_install_xpi),
                        subtitle = stringResource(R.string.tools_install_xpi_desc),
                        onClick = onInstallExtension,
                        isDestructive = false,
                        testTag = "tool_install_xpi",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(R.string.tools_settings),
                        subtitle = stringResource(R.string.tools_settings_desc),
                        onClick = onOpenSettings,
                        isDestructive = false,
                        testTag = "tool_open_settings",
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant,
                        thickness = 0.5.dp,
                    )
                    ToolActionRow(
                        icon = Icons.Rounded.DeleteSweep,
                        title = stringResource(R.string.tools_shred_data),
                        subtitle = stringResource(R.string.tools_shred_data_desc),
                        onClick = onRequestShredData,
                        isDestructive = true,
                        testTag = "tool_shred_data",
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun QuickActionTile(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                },
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ToolToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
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
private fun ToolActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    isDestructive: Boolean,
    testTag: String,
) {
    val contentColor = if (isDestructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = contentColor,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
