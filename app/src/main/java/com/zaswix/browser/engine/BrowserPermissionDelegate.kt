package com.zaswix.browser.engine

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.zaswix.browser.data.AutoplayPolicy
import com.zaswix.browser.data.SitePermissionSetting
import com.zaswix.browser.data.SiteSettings
import com.zaswix.browser.model.OmniboxInputParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.Callback
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.MediaCallback
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.MediaSource

data class PendingAndroidPermissionsRequest(
    val permissions: List<String>,
    val callback: Callback,
)

enum class SitePermissionKind {
    CAMERA,
    MICROPHONE,
    CAMERA_AND_MICROPHONE,
    LOCATION,
    NOTIFICATIONS,
    STORAGE,
    AUTOPLAY,
    MEDIA_KEY_SYSTEM,
    GENERIC,
}

sealed interface PendingSitePermissionDialog {
    val originHost: String
    val kind: SitePermissionKind

    data class Content(
        override val originHost: String,
        override val kind: SitePermissionKind,
        val permission: ContentPermission,
        val result: GeckoResult<Int>,
    ) : PendingSitePermissionDialog

    data class Media(
        override val originHost: String,
        override val kind: SitePermissionKind,
        val videoSources: List<MediaSource>,
        val audioSources: List<MediaSource>,
        val callback: MediaCallback,
    ) : PendingSitePermissionDialog
}

/**
 * GeckoSession.PermissionDelegate bridging Android runtime permission requests
 * and web content/media site permission prompts to Jetpack Compose UI state.
 */
class BrowserPermissionDelegate(
    private val appContext: Context,
    private val siteSettingsProvider: (urlOrHost: String) -> SiteSettings = { SiteSettings(host = it) },
    private val autoplayPolicyProvider: () -> AutoplayPolicy = { AutoplayPolicy.BLOCK_AUDIBLE },
) : GeckoSession.PermissionDelegate {

    private val _pendingAndroidPermissions = MutableStateFlow<PendingAndroidPermissionsRequest?>(null)
    val pendingAndroidPermissions: StateFlow<PendingAndroidPermissionsRequest?> =
        _pendingAndroidPermissions.asStateFlow()

    private val _pendingSitePermission = MutableStateFlow<PendingSitePermissionDialog?>(null)
    val pendingSitePermission: StateFlow<PendingSitePermissionDialog?> =
        _pendingSitePermission.asStateFlow()

    override fun onAndroidPermissionsRequest(
        session: GeckoSession,
        permissions: Array<out String>?,
        callback: Callback,
    ) {
        val requested = permissions?.filter { it.isNotBlank() }.orEmpty()
        if (requested.isEmpty()) {
            callback.grant()
            return
        }

        val allGranted = requested.all { perm ->
            ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            callback.grant()
            return
        }

        _pendingAndroidPermissions.value?.callback?.reject()
        _pendingAndroidPermissions.value = PendingAndroidPermissionsRequest(
            permissions = requested,
            callback = callback,
        )
    }

    override fun onContentPermissionRequest(
        session: GeckoSession,
        perm: ContentPermission,
    ): GeckoResult<Int> {
        // Enforce user's global Autoplay policy without showing modal interruptions.
        if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ||
            perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE
        ) {
            return GeckoResult.fromValue(
                resolveAutoplayPermissionValue(autoplayPolicyProvider(), perm.permission),
            )
        }

        val host = OmniboxInputParser.extractDisplayHost(perm.uri).ifBlank { perm.uri }
        val kind = when (perm.permission) {
            GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> SitePermissionKind.LOCATION
            GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> SitePermissionKind.NOTIFICATIONS
            GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE,
            GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS,
            -> SitePermissionKind.STORAGE
            GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE,
            GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE,
            -> SitePermissionKind.AUTOPLAY
            GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> SitePermissionKind.MEDIA_KEY_SYSTEM
            else -> SitePermissionKind.GENERIC
        }

        // Apply saved per-host policy before interrupting the user with a runtime prompt.
        val siteSettings = siteSettingsProvider(perm.uri)
        val savedPolicy = when (kind) {
            SitePermissionKind.LOCATION -> siteSettings.location
            SitePermissionKind.NOTIFICATIONS -> siteSettings.notifications
            else -> SitePermissionSetting.ASK
        }
        when (savedPolicy) {
            SitePermissionSetting.ALLOW -> return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW)
            SitePermissionSetting.BLOCK -> return GeckoResult.fromValue(ContentPermission.VALUE_DENY)
            SitePermissionSetting.ASK -> Unit
        }

        rejectPendingSiteDialogIfAny()
        val result = GeckoResult<Int>()
        _pendingSitePermission.value = PendingSitePermissionDialog.Content(
            originHost = host,
            kind = kind,
            permission = perm,
            result = result,
        )
        return result
    }

    override fun onMediaPermissionRequest(
        session: GeckoSession,
        uri: String,
        video: Array<out MediaSource>?,
        audio: Array<out MediaSource>?,
        callback: MediaCallback,
    ) {
        val videoList = video?.toList().orEmpty()
        val audioList = audio?.toList().orEmpty()

        // Enforce per-host camera and microphone rules before prompting.
        val siteSettings = siteSettingsProvider(uri)
        val cameraBlocked = videoList.isNotEmpty() && siteSettings.camera == SitePermissionSetting.BLOCK
        val micBlocked = audioList.isNotEmpty() && siteSettings.microphone == SitePermissionSetting.BLOCK
        if (cameraBlocked || micBlocked) {
            callback.reject()
            return
        }
        val cameraAllowed = videoList.isEmpty() || siteSettings.camera == SitePermissionSetting.ALLOW
        val micAllowed = audioList.isEmpty() || siteSettings.microphone == SitePermissionSetting.ALLOW
        if ((videoList.isNotEmpty() || audioList.isNotEmpty()) && cameraAllowed && micAllowed) {
            callback.grant(videoList.firstOrNull(), audioList.firstOrNull())
            return
        }

        rejectPendingSiteDialogIfAny()
        val kind = when {
            videoList.isNotEmpty() && audioList.isNotEmpty() -> SitePermissionKind.CAMERA_AND_MICROPHONE
            videoList.isNotEmpty() -> SitePermissionKind.CAMERA
            audioList.isNotEmpty() -> SitePermissionKind.MICROPHONE
            else -> SitePermissionKind.GENERIC
        }

        val host = OmniboxInputParser.extractDisplayHost(uri).ifBlank { uri }
        _pendingSitePermission.value = PendingSitePermissionDialog.Media(
            originHost = host,
            kind = kind,
            videoSources = videoList,
            audioSources = audioList,
            callback = callback,
        )
    }

    fun onAndroidPermissionsResult(grantMap: Map<String, Boolean>) {
        val pending = _pendingAndroidPermissions.value ?: return
        _pendingAndroidPermissions.value = null
        val allGranted = pending.permissions.all { perm ->
            grantMap[perm] == true ||
                ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            pending.callback.grant()
        } else {
            pending.callback.reject()
        }
    }

    fun respondToSitePermission(allow: Boolean) {
        val pending = _pendingSitePermission.value ?: return
        _pendingSitePermission.value = null
        when (pending) {
            is PendingSitePermissionDialog.Content -> {
                pending.result.complete(
                    if (allow) ContentPermission.VALUE_ALLOW else ContentPermission.VALUE_DENY,
                )
            }
            is PendingSitePermissionDialog.Media -> {
                if (allow) {
                    val chosenVideo = pending.videoSources.firstOrNull()
                    val chosenAudio = pending.audioSources.firstOrNull()
                    pending.callback.grant(chosenVideo, chosenAudio)
                } else {
                    pending.callback.reject()
                }
            }
        }
    }

    fun rejectAllPending() {
        _pendingAndroidPermissions.value?.callback?.reject()
        _pendingAndroidPermissions.value = null
        rejectPendingSiteDialogIfAny()
    }

    private fun rejectPendingSiteDialogIfAny() {
        val pending = _pendingSitePermission.value ?: return
        _pendingSitePermission.value = null
        when (pending) {
            is PendingSitePermissionDialog.Content -> {
                pending.result.complete(ContentPermission.VALUE_DENY)
            }
            is PendingSitePermissionDialog.Media -> {
                pending.callback.reject()
            }
        }
    }

    companion object {
        internal fun resolveAutoplayPermissionValue(policy: AutoplayPolicy, permission: Int): Int {
            return when (permission) {
                GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE ->
                    if (policy == AutoplayPolicy.ALLOW_ALL) {
                        ContentPermission.VALUE_ALLOW
                    } else {
                        ContentPermission.VALUE_DENY
                    }
                GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE ->
                    if (policy == AutoplayPolicy.BLOCK_ALL) {
                        ContentPermission.VALUE_DENY
                    } else {
                        ContentPermission.VALUE_ALLOW
                    }
                else -> ContentPermission.VALUE_DENY
            }
        }
    }
}
