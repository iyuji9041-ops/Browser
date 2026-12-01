package com.zaswix.browser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.engine.ExtensionPromptRequest

/**
 * Material 3 confirmation dialog for WebExtension install, update, and optional permission prompts.
 */
@Composable
fun ExtensionPromptDialog(
    prompt: ExtensionPromptRequest,
    onRespond: (allow: Boolean) -> Unit,
) {
    val dialogTitle = when (prompt) {
        is ExtensionPromptRequest.Install -> {
            "${stringResource(R.string.dialog_ext_install_title)}: ${prompt.extensionName}"
        }
        is ExtensionPromptRequest.Update -> {
            "${stringResource(R.string.dialog_ext_update_title)}: ${prompt.extensionName}"
        }
        is ExtensionPromptRequest.OptionalPermissions -> {
            "${stringResource(R.string.dialog_ext_optional_title)}: ${prompt.extensionName}"
        }
    }

    val versionSubtitle = when (prompt) {
        is ExtensionPromptRequest.Install -> prompt.version.takeIf { it.isNotEmpty() }?.let { "v$it" }
        is ExtensionPromptRequest.Update -> {
            val from = prompt.currentVersion.takeIf { it.isNotEmpty() }?.let { "v$it" }
            val to = prompt.newVersion.takeIf { it.isNotEmpty() }?.let { "v$it" }
            when {
                from != null && to != null -> "$from -> $to"
                to != null -> to
                else -> null
            }
        }
        is ExtensionPromptRequest.OptionalPermissions -> {
            prompt.version.takeIf { it.isNotEmpty() }?.let { "v$it" }
        }
    }

    val permissionsHeader = when (prompt) {
        is ExtensionPromptRequest.Update -> stringResource(R.string.dialog_ext_new_permissions_label)
        else -> stringResource(R.string.dialog_ext_permissions_label)
    }

    val confirmLabel = when (prompt) {
        is ExtensionPromptRequest.Install -> stringResource(R.string.dialog_ext_install_confirm)
        is ExtensionPromptRequest.Update -> stringResource(R.string.dialog_ext_update_confirm)
        is ExtensionPromptRequest.OptionalPermissions -> stringResource(R.string.dialog_ext_optional_confirm)
    }

    AlertDialog(
        onDismissRequest = { onRespond(false) },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(text = dialogTitle) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (versionSubtitle != null) {
                    Text(
                        text = versionSubtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (prompt.permissions.isEmpty()) {
                    Text(
                        text = stringResource(R.string.dialog_ext_no_permissions),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(
                        text = permissionsHeader,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    prompt.permissions.forEach { perm ->
                        Text(
                            text = "- $perm",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onRespond(true) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("confirm_extension_prompt_button"),
            ) {
                Text(text = confirmLabel)
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onRespond(false) },
                modifier = Modifier.testTag("deny_extension_prompt_button"),
            ) {
                Text(
                    text = stringResource(R.string.dialog_ext_install_deny),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}
