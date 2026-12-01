package com.zaswix.browser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaswix.browser.R
import com.zaswix.browser.engine.PendingSitePermissionDialog
import com.zaswix.browser.engine.SitePermissionKind

@Composable
fun SitePermissionDialog(
    request: PendingSitePermissionDialog,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
) {
    val icon = when (request.kind) {
        SitePermissionKind.CAMERA,
        SitePermissionKind.CAMERA_AND_MICROPHONE,
        -> Icons.Rounded.Videocam
        SitePermissionKind.MICROPHONE -> Icons.Rounded.Mic
        SitePermissionKind.LOCATION -> Icons.Rounded.LocationOn
        SitePermissionKind.NOTIFICATIONS -> Icons.Rounded.Notifications
        SitePermissionKind.STORAGE -> Icons.Rounded.Storage
        SitePermissionKind.AUTOPLAY,
        SitePermissionKind.MEDIA_KEY_SYSTEM,
        -> Icons.Rounded.PlayCircleOutline
        SitePermissionKind.GENERIC -> Icons.Rounded.Security
    }

    val capabilityLabel = when (request.kind) {
        SitePermissionKind.CAMERA -> stringResource(R.string.permission_label_camera)
        SitePermissionKind.MICROPHONE -> stringResource(R.string.permission_label_microphone)
        SitePermissionKind.CAMERA_AND_MICROPHONE -> stringResource(R.string.permission_label_camera_mic)
        SitePermissionKind.LOCATION -> stringResource(R.string.permission_label_location)
        SitePermissionKind.NOTIFICATIONS -> stringResource(R.string.permission_label_notifications)
        SitePermissionKind.STORAGE -> stringResource(R.string.permission_label_storage)
        SitePermissionKind.AUTOPLAY -> stringResource(R.string.permission_label_autoplay)
        SitePermissionKind.MEDIA_KEY_SYSTEM -> stringResource(R.string.permission_label_media_key)
        SitePermissionKind.GENERIC -> stringResource(R.string.permission_label_generic)
    }

    AlertDialog(
        onDismissRequest = onDeny,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
                Text(text = stringResource(R.string.permission_dialog_title))
            }
        },
        text = {
            Text(
                text = stringResource(
                    R.string.permission_dialog_message,
                    request.originHost,
                    capabilityLabel,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onAllow,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.testTag("site_permission_allow_button"),
            ) {
                Text(text = stringResource(R.string.permission_allow))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDeny,
                modifier = Modifier.testTag("site_permission_deny_button"),
            ) {
                Text(
                    text = stringResource(R.string.permission_deny),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}
