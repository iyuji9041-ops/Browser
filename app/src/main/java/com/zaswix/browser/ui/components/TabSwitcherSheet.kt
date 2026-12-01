package com.zaswix.browser.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.data.TabGroup
import com.zaswix.browser.data.TabGroupColor
import com.zaswix.browser.engine.BrowserTab
import com.zaswix.browser.model.OmniboxInputParser

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TabSwitcherSheet(
    tabs: List<BrowserTab>,
    groups: List<TabGroup> = emptyList(),
    activeTabId: String?,
    onDismiss: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onNewIncognitoTab: () -> Unit,
    onRequestShredData: () -> Unit,
    onCreateGroup: (name: String, color: Long, initialTabId: String?) -> Unit = { _, _, _ -> },
    onRenameGroup: (groupId: String, newName: String) -> Unit = { _, _ -> },
    onRecolorGroup: (groupId: String, newColor: Long) -> Unit = { _, _ -> },
    onDeleteGroup: (groupId: String) -> Unit = {},
    onToggleGroupCollapsed: (groupId: String) -> Unit = {},
    onMoveTabToGroup: (tabId: String, groupId: String?) -> Unit = { _, _ -> },
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var createGroupTargetTabId by remember { mutableStateOf<String?>(null) }
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var editingGroup by remember { mutableStateOf<TabGroup?>(null) }

    val validGroupIds = remember(groups) { groups.mapTo(HashSet()) { it.id } }
    val ungroupedTabs = remember(tabs, validGroupIds) {
        tabs.filter { it.isPrivate || it.groupId == null || !validGroupIds.contains(it.groupId) }
    }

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
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tabs_sheet_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Text(
                            text = tabs.size.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            createGroupTargetTabId = null
                            showCreateGroupDialog = true
                        },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("tabs_new_group_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CreateNewFolder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.tabs_new_group),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }

                    IconButton(
                        onClick = onRequestShredData,
                        modifier = Modifier.testTag("tabs_shred_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = stringResource(R.string.tabs_sheet_shred),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onNewTab,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tabs_new_tab_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.tabs_sheet_new_tab),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }

                OutlinedButton(
                    onClick = onNewIncognitoTab,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("tabs_new_incognito_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VisibilityOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.tabs_sheet_new_incognito),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .testTag("tab_switcher_list"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                groups.forEach { group ->
                    val memberTabs = tabs.filter { !it.isPrivate && it.groupId == group.id }
                    item(key = "group_header_${group.id}") {
                        TabGroupHeaderCard(
                            group = group,
                            tabCount = memberTabs.size,
                            onToggleCollapse = { onToggleGroupCollapsed(group.id) },
                            onEditGroup = { editingGroup = group },
                            onDeleteGroup = { onDeleteGroup(group.id) },
                        )
                    }
                    if (!group.collapsed) {
                        items(items = memberTabs, key = { it.id }) { tab ->
                            Box(modifier = Modifier.padding(start = 12.dp)) {
                                TabCard(
                                    tab = tab,
                                    isActive = tab.id == activeTabId,
                                    groups = groups,
                                    accentColor = Color(group.color),
                                    onSelect = { onSelectTab(tab.id) },
                                    onClose = { onCloseTab(tab.id) },
                                    onMoveToGroup = { targetGroupId ->
                                        onMoveTabToGroup(tab.id, targetGroupId)
                                    },
                                    onCreateNewGroupForTab = {
                                        createGroupTargetTabId = tab.id
                                        showCreateGroupDialog = true
                                    },
                                )
                            }
                        }
                    }
                }

                items(items = ungroupedTabs, key = { it.id }) { tab ->
                    TabCard(
                        tab = tab,
                        isActive = tab.id == activeTabId,
                        groups = groups,
                        accentColor = null,
                        onSelect = { onSelectTab(tab.id) },
                        onClose = { onCloseTab(tab.id) },
                        onMoveToGroup = { targetGroupId ->
                            onMoveTabToGroup(tab.id, targetGroupId)
                        },
                        onCreateNewGroupForTab = {
                            createGroupTargetTabId = tab.id
                            showCreateGroupDialog = true
                        },
                    )
                }
            }
        }
    }

    if (showCreateGroupDialog) {
        TabGroupEditorDialog(
            title = stringResource(R.string.tabs_group_create_title),
            confirmLabel = stringResource(R.string.tabs_group_create_cta),
            initialName = "",
            initialColor = TabGroupColor.BLUE.argbHex,
            onDismiss = {
                showCreateGroupDialog = false
                createGroupTargetTabId = null
            },
            onConfirm = { name, color ->
                onCreateGroup(name, color, createGroupTargetTabId)
                showCreateGroupDialog = false
                createGroupTargetTabId = null
            },
        )
    }

    val currentEditGroup = editingGroup
    if (currentEditGroup != null) {
        TabGroupEditorDialog(
            title = stringResource(R.string.tabs_group_edit_title),
            confirmLabel = stringResource(R.string.tabs_group_save_cta),
            initialName = currentEditGroup.name,
            initialColor = currentEditGroup.color,
            onDismiss = { editingGroup = null },
            onConfirm = { name, color ->
                onRenameGroup(currentEditGroup.id, name)
                onRecolorGroup(currentEditGroup.id, color)
                editingGroup = null
            },
        )
    }
}

@Composable
private fun TabGroupHeaderCard(
    group: TabGroup,
    tabCount: Int,
    onToggleCollapse: () -> Unit,
    onEditGroup: () -> Unit,
    onDeleteGroup: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    val groupColor = Color(group.color)

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, groupColor.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onToggleCollapse)
            .testTag("tab_group_header_${group.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(groupColor),
            )
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Text(
                    text = tabCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            IconButton(
                onClick = onToggleCollapse,
                modifier = Modifier.testTag("toggle_group_${group.id}"),
            ) {
                Icon(
                    imageVector = if (group.collapsed) {
                        Icons.Rounded.ExpandMore
                    } else {
                        Icons.Rounded.ExpandLess
                    },
                    contentDescription = stringResource(R.string.cd_toggle_group),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.testTag("group_options_${group.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.cd_group_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.tabs_group_rename)) },
                        onClick = {
                            showMenu = false
                            onEditGroup()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.tabs_group_recolor)) },
                        onClick = {
                            showMenu = false
                            onEditGroup()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = stringResource(R.string.tabs_group_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            showMenu = false
                            onDeleteGroup()
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabCard(
    tab: BrowserTab,
    isActive: Boolean,
    groups: List<TabGroup>,
    accentColor: Color?,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onMoveToGroup: (String?) -> Unit,
    onCreateNewGroupForTab: () -> Unit,
) {
    var showLongPressMenu by remember { mutableStateOf(false) }
    val defaultTitle = stringResource(
        if (tab.isPrivate) R.string.tab_incognito_title else R.string.tab_new_title,
    )
    val hostText = OmniboxInputParser.extractDisplayHost(tab.url).ifEmpty { defaultTitle }

    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (isActive) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
            border = BorderStroke(
                width = if (isActive) 1.5.dp else 1.dp,
                color = when {
                    isActive -> MaterialTheme.colorScheme.onSurface
                    accentColor != null -> accentColor.copy(alpha = 0.55f)
                    else -> MaterialTheme.colorScheme.outlineVariant
                },
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .combinedClickable(
                    onClick = onSelect,
                    onLongClick = { showLongPressMenu = true },
                )
                .testTag("tab_card_${tab.id}"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = tab.title.ifBlank { defaultTitle },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = hostText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TabBadge(
                            text = stringResource(
                                if (isActive && !tab.isHibernated) {
                                    R.string.tabs_status_active
                                } else {
                                    R.string.tabs_status_hibernated
                                },
                            ),
                            emphasized = isActive && !tab.isHibernated,
                        )
                        if (tab.isPrivate) {
                            TabBadge(
                                text = stringResource(R.string.tabs_badge_incognito),
                                emphasized = false,
                            )
                        }
                        if (tab.isDesktopMode) {
                            TabBadge(
                                text = stringResource(R.string.tabs_badge_desktop),
                                emphasized = false,
                            )
                        }
                        if (tab.isReadingMode) {
                            TabBadge(
                                text = stringResource(R.string.tabs_badge_reader),
                                emphasized = false,
                            )
                        }
                        if (tab.isViewSource) {
                            TabBadge(
                                text = stringResource(R.string.tabs_badge_source),
                                emphasized = false,
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_tab_${tab.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.cd_close_tab),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        DropdownMenu(
            expanded = showLongPressMenu,
            onDismissRequest = { showLongPressMenu = false },
        ) {
            if (!tab.isPrivate) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.tabs_move_to_new_group)) },
                    onClick = {
                        showLongPressMenu = false
                        onCreateNewGroupForTab()
                    },
                )
                groups.filter { it.id != tab.groupId }.forEach { targetGroup ->
                    DropdownMenuItem(
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(Color(targetGroup.color)),
                            )
                        },
                        text = {
                            Text(stringResource(R.string.tabs_move_to_group, targetGroup.name))
                        },
                        onClick = {
                            showLongPressMenu = false
                            onMoveToGroup(targetGroup.id)
                        },
                    )
                }
                if (tab.groupId != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.tabs_remove_from_group)) },
                        onClick = {
                            showLongPressMenu = false
                            onMoveToGroup(null)
                        },
                    )
                }
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.cd_close_tab)) },
                onClick = {
                    showLongPressMenu = false
                    onClose()
                },
            )
        }
    }
}

@Composable
private fun TabGroupEditorDialog(
    title: String,
    confirmLabel: String,
    initialName: String,
    initialColor: Long,
    onDismiss: () -> Unit,
    onConfirm: (name: String, color: Long) -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    var selectedColor by remember(initialColor) { mutableStateOf(initialColor) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(text = title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.tabs_group_name_label)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("tab_group_name_input"),
                )
                Text(
                    text = stringResource(R.string.tabs_group_color_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TabGroupColor.entries.forEach { preset ->
                        val isSelected = selectedColor == preset.argbHex
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(Color(preset.argbHex))
                                .then(
                                    if (isSelected) {
                                        Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    } else {
                                        Modifier
                                    },
                                )
                                .clickable { selectedColor = preset.argbHex },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = preset.displayName,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name.trim().ifEmpty { "Group" }, selectedColor) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("confirm_tab_group_button"),
            ) {
                Text(text = confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.dialog_cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun TabBadge(
    text: String,
    emphasized: Boolean,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = if (emphasized) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = if (emphasized) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (emphasized) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
