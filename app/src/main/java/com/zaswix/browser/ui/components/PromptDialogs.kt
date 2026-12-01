package com.zaswix.browser.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.engine.ActivePromptRequest
import com.zaswix.browser.engine.PendingPopupRequest
import com.zaswix.browser.model.OmniboxInputParser

@Composable
fun WebPromptOverlay(
    prompt: ActivePromptRequest?,
    onConfirmAlert: () -> Unit,
    onConfirmButton: (Boolean) -> Unit,
    onConfirmText: (String) -> Unit,
    onConfirmAuth: (String, String) -> Unit,
    onConfirmChoice: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    when (prompt) {
        is ActivePromptRequest.Alert -> {
            AlertDialog(
                onDismissRequest = onConfirmAlert,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
                textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = {
                    Text(
                        text = prompt.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.prompt_alert_title),
                    )
                },
                text = {
                    if (!prompt.message.isNullOrBlank()) {
                        Text(
                            text = prompt.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = onConfirmAlert,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.testTag("prompt_alert_ok_button"),
                    ) {
                        Text(text = stringResource(R.string.prompt_ok))
                    }
                },
            )
        }

        is ActivePromptRequest.Confirm -> {
            AlertDialog(
                onDismissRequest = { onConfirmButton(false) },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
                textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = {
                    Text(
                        text = prompt.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.prompt_confirm_title),
                    )
                },
                text = {
                    if (!prompt.message.isNullOrBlank()) {
                        Text(
                            text = prompt.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onConfirmButton(true) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.testTag("prompt_confirm_ok_button"),
                    ) {
                        Text(text = stringResource(R.string.prompt_confirm))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { onConfirmButton(false) },
                        modifier = Modifier.testTag("prompt_confirm_cancel_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.dialog_cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        }

        is ActivePromptRequest.TextInput -> {
            var inputText by remember(prompt) { mutableStateOf(prompt.defaultValue) }
            AlertDialog(
                onDismissRequest = onDismiss,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
                textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = {
                    Text(
                        text = prompt.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.prompt_text_title),
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!prompt.message.isNullOrBlank()) {
                            Text(
                                text = prompt.message,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            singleLine = true,
                            placeholder = {
                                Text(text = stringResource(R.string.prompt_input_hint))
                            },
                            colors = monochromeTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("prompt_text_field"),
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onConfirmText(inputText) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.testTag("prompt_text_ok_button"),
                    ) {
                        Text(text = stringResource(R.string.prompt_ok))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("prompt_text_cancel_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.dialog_cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        }

        is ActivePromptRequest.Auth -> {
            var username by remember(prompt) { mutableStateOf(prompt.initialUsername) }
            var password by remember(prompt) { mutableStateOf(prompt.initialPassword) }
            AlertDialog(
                onDismissRequest = onDismiss,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                titleContentColor = MaterialTheme.colorScheme.onSurface,
                textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = {
                    Text(
                        text = prompt.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.prompt_auth_title),
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!prompt.message.isNullOrBlank()) {
                            Text(
                                text = prompt.message,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (!prompt.passwordOnly) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                singleLine = true,
                                label = { Text(text = stringResource(R.string.prompt_username)) },
                                colors = monochromeTextFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("prompt_auth_username"),
                            )
                        }
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            singleLine = true,
                            label = { Text(text = stringResource(R.string.prompt_password)) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            colors = monochromeTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("prompt_auth_password"),
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onConfirmAuth(username, password) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.testTag("prompt_auth_submit_button"),
                    ) {
                        Text(text = stringResource(R.string.prompt_sign_in))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("prompt_auth_cancel_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.dialog_cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        }

        is ActivePromptRequest.Choice -> {
            ChoicePromptSheet(
                prompt = prompt,
                onConfirm = onConfirmChoice,
                onDismiss = onDismiss,
            )
        }

        is ActivePromptRequest.FilePicker, null -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoicePromptSheet(
    prompt: ActivePromptRequest.Choice,
    onConfirm: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val selectedIds = remember(prompt) {
        mutableStateListOf<String>().apply {
            addAll(prompt.choices.filter { it.selected && !it.isGroupHeader }.map { it.id })
        }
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
                Text(
                    text = prompt.title?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.prompt_choice_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (prompt.isMultiple) {
                    Button(
                        onClick = { onConfirm(selectedIds.toList()) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("choice_prompt_confirm_button"),
                    ) {
                        Text(text = stringResource(R.string.prompt_ok))
                    }
                }
            }

            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .testTag("choice_prompt_list"),
                ) {
                    items(items = prompt.choices, key = { "${it.id}_${it.isGroupHeader}" }) { option ->
                        if (option.isGroupHeader) {
                            if (option.label.isNotBlank()) {
                                Text(
                                    text = option.label.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                            } else {
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    thickness = 0.5.dp,
                                )
                            }
                        } else {
                            val isSelected = selectedIds.contains(option.id)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !option.disabled) {
                                        if (prompt.isMultiple) {
                                            if (isSelected) selectedIds.remove(option.id)
                                            else selectedIds.add(option.id)
                                        } else {
                                            onConfirm(listOf(option.id))
                                        }
                                    }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (prompt.isMultiple) {
                                    Checkbox(
                                        checked = isSelected,
                                        enabled = !option.disabled,
                                        onCheckedChange = { checked ->
                                            if (checked) {
                                                if (!selectedIds.contains(option.id)) selectedIds.add(option.id)
                                            } else {
                                                selectedIds.remove(option.id)
                                            }
                                        },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = MaterialTheme.colorScheme.primary,
                                            checkmarkColor = MaterialTheme.colorScheme.onPrimary,
                                            uncheckedColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        ),
                                    )
                                } else {
                                    RadioButton(
                                        selected = isSelected,
                                        enabled = !option.disabled,
                                        onClick = { onConfirm(listOf(option.id)) },
                                        colors = RadioButtonDefaults.colors(
                                            selectedColor = MaterialTheme.colorScheme.primary,
                                            unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        ),
                                    )
                                }
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (option.disabled) {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 0.5.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PopupBlockedBanner(
    request: PendingPopupRequest,
    onAllow: () -> Unit,
    onBlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostLabel = request.targetUri
        ?.let { OmniboxInputParser.extractDisplayHost(it) }
        ?.takeIf { it.isNotBlank() }
        ?: request.targetUri.orEmpty().ifBlank { "this page" }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .widthIn(max = 680.dp)
            .fillMaxWidth()
            .testTag("popup_blocked_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.popup_banner_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.popup_banner_message, hostLabel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onBlock,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .testTag("popup_block_button"),
                ) {
                    Text(
                        text = stringResource(R.string.popup_block),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = onAllow,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("popup_allow_button"),
                ) {
                    Text(
                        text = stringResource(R.string.popup_allow),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun monochromeTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
    focusedTextColor = MaterialTheme.colorScheme.onSurface,
    unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    cursorColor = MaterialTheme.colorScheme.onSurface,
)
