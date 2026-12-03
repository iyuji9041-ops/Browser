package com.zaswix.browser.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import kotlin.coroutines.resume

data class ExtensionUpdateSummary(
    val checkedCount: Int,
    val updatedCount: Int,
    val failedCount: Int,
)

/**
 * Curated add-on entry rendered in the ExtensionsSheet "Recommended" section.
 * Keeping this data-driven allows adding further one-tap add-ons by appending to RECOMMENDED_EXTENSIONS.
 */
data class RecommendedExtension(
    val id: String,
    val name: String,
    val summary: String,
    val downloadUrl: String,
)

sealed interface ExtensionPromptRequest {
    val extensionName: String
    val permissions: List<String>

    data class Install(
        override val extensionName: String,
        val version: String,
        override val permissions: List<String>,
        val result: GeckoResult<WebExtension.PermissionPromptResponse>,
    ) : ExtensionPromptRequest

    data class Update(
        override val extensionName: String,
        val currentVersion: String,
        val newVersion: String,
        override val permissions: List<String>,
        val result: GeckoResult<AllowOrDeny>,
    ) : ExtensionPromptRequest

    data class OptionalPermissions(
        override val extensionName: String,
        val version: String,
        override val permissions: List<String>,
        val result: GeckoResult<AllowOrDeny>,
    ) : ExtensionPromptRequest
}

data class ManagedExtension(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val optionsPageUrl: String?,
    val openOptionsPageInTab: Boolean,
    val allowedInPrivateBrowsing: Boolean = false,
    val isEnabled: Boolean = true,
    val extension: WebExtension,
    val actionState: ExtensionActionState = ExtensionActionState(),
) {
    val primaryAction: WebExtension.Action?
        get() = actionState.primaryAction

    val badgeText: String?
        get() = primaryAction?.badgeText?.trim()?.takeIf { it.isNotEmpty() }

    val actionTitle: String?
        get() = primaryAction?.title?.trim()?.takeIf { it.isNotEmpty() }

    val isActionEnabled: Boolean
        get() = primaryAction?.enabled != false
}

/**
 * Manages GeckoView WebExtensions, implements WebExtensionController.PromptDelegate
 * (install, update, and optional permission prompts), binds ActionDelegate and TabDelegate
 * on all installed extensions, and supports direct AMO (.xpi) and local .xpi installation.
 */
class ExtensionManager(
    private val runtimeProvider: () -> GeckoRuntime,
    private val scope: CoroutineScope,
    val actionDelegate: ExtensionActionDelegate,
    private val onExtensionRequestedNewTab: (uri: String) -> GeckoResult<GeckoSession>,
    private val activeSessionProvider: () -> GeckoSession? = { null },
) : WebExtensionController.PromptDelegate, WebExtensionController.DebuggerDelegate {

    @Volatile
    private var initialized: Boolean = false

    private val runtime: GeckoRuntime
        get() {
            val rt = runtimeProvider()
            if (!initialized) {
                initializeWithRuntime(rt)
            }
            return rt
        }

    private val rawExtensions = MutableStateFlow<List<WebExtension>>(emptyList())

    private val _pendingPrompt = MutableStateFlow<ExtensionPromptRequest?>(null)
    val pendingPrompt: StateFlow<ExtensionPromptRequest?> = _pendingPrompt.asStateFlow()

    val activePopup: StateFlow<ActiveExtensionPopup?> = actionDelegate.activePopup

    val installedExtensions: StateFlow<List<ManagedExtension>> = combine(
        rawExtensions,
        actionDelegate.actionsByExtensionId,
    ) { extensions, actionsMap ->
        extensions.map { ext ->
            val meta = ext.metaData
            ManagedExtension(
                id = ext.id,
                name = meta.name?.takeIf { it.isNotBlank() } ?: ext.id,
                version = meta.version.orEmpty(),
                description = meta.description.orEmpty(),
                optionsPageUrl = meta.optionsPageUrl?.takeIf { it.isNotBlank() },
                openOptionsPageInTab = meta.openOptionsPageInTab,
                allowedInPrivateBrowsing = meta.allowedInPrivateBrowsing,
                isEnabled = meta.enabled,
                extension = ext,
                actionState = actionsMap[ext.id] ?: ExtensionActionState(),
            )
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList(),
    )

    private val extensionTabDelegate = object : WebExtension.TabDelegate {
        override fun onNewTab(
            source: WebExtension,
            createDetails: WebExtension.CreateTabDetails,
        ): GeckoResult<GeckoSession> {
            actionDelegate.closeActivePopup()
            val targetUrl = createDetails.url?.takeIf { it.isNotBlank() } ?: "about:blank"
            return onExtensionRequestedNewTab(targetUrl)
        }
    }

    fun initialize() {
        if (!initialized) {
            initializeWithRuntime(runtimeProvider())
        }
    }

    private fun initializeWithRuntime(rt: GeckoRuntime) {
        if (initialized) return
        initialized = true
        rt.webExtensionController.promptDelegate = this
        // DebuggerDelegate delivers onExtensionListUpdated whenever Gecko installs, removes, or updates add-ons.
        rt.webExtensionController.setDebuggerDelegate(this)
        activeManagerRef = WeakReference(this)
    }

    override fun onExtensionListUpdated() {
        // Refresh the reactive extension list whenever Gecko mutates installed add-ons (e.g., after update()).
        scope.launch {
            refreshInstalledExtensions(activeSessionProvider())
        }
    }

    override fun onInstallPromptRequest(
        extension: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        dataCollectionPermissions: Array<String>,
    ): GeckoResult<WebExtension.PermissionPromptResponse> {
        dismissPendingPrompt()
        val result = GeckoResult<WebExtension.PermissionPromptResponse>()
        val combinedPermissions = combinePermissions(permissions, origins + dataCollectionPermissions)
        _pendingPrompt.value = ExtensionPromptRequest.Install(
            extensionName = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id,
            version = extension.metaData.version.orEmpty(),
            permissions = combinedPermissions,
            result = result,
        )
        return result
    }

    override fun onUpdatePrompt(
        extension: WebExtension,
        newPermissions: Array<String>,
        newOrigins: Array<String>,
        dataCollectionPermissions: Array<String>,
    ): GeckoResult<AllowOrDeny> {
        dismissPendingPrompt()
        val result = GeckoResult<AllowOrDeny>()
        val combinedPermissions = combinePermissions(newPermissions, newOrigins + dataCollectionPermissions)
        _pendingPrompt.value = ExtensionPromptRequest.Update(
            extensionName = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id,
            currentVersion = extension.metaData.version.orEmpty(),
            newVersion = extension.metaData.version.orEmpty(),
            permissions = combinedPermissions,
            result = result,
        )
        return result
    }

    override fun onOptionalPrompt(
        extension: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        dataCollectionPermissions: Array<String>,
    ): GeckoResult<AllowOrDeny> {
        dismissPendingPrompt()
        val result = GeckoResult<AllowOrDeny>()
        val combinedPermissions = combinePermissions(permissions, origins + dataCollectionPermissions)
        _pendingPrompt.value = ExtensionPromptRequest.OptionalPermissions(
            extensionName = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id,
            version = extension.metaData.version.orEmpty(),
            permissions = combinedPermissions,
            result = result,
        )
        return result
    }

    fun respondToPrompt(allow: Boolean) {
        val current = _pendingPrompt.value ?: return
        _pendingPrompt.value = null
        when (current) {
            is ExtensionPromptRequest.Install -> {
                // Keep private-browsing access OFF by default on install so extensions never silently
                // observe Incognito tabs; users must explicitly opt in per extension in ExtensionsSheet.
                current.result.complete(WebExtension.PermissionPromptResponse(allow, false, allow))
            }
            is ExtensionPromptRequest.Update -> {
                current.result.complete(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
            is ExtensionPromptRequest.OptionalPermissions -> {
                current.result.complete(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
            }
        }
    }

    fun dismissPendingPrompt() {
        respondToPrompt(allow = false)
    }

    fun attachDelegatesForSession(session: GeckoSession) {
        actionDelegate.setTrackedActiveSession(session)
        rawExtensions.value.forEach { ext ->
            attachExtensionDelegates(ext, session)
        }
    }

    fun detachDelegatesForSession(session: GeckoSession) {
        rawExtensions.value.forEach { ext ->
            runCatching {
                session.webExtensionController.setActionDelegate(ext, null)
            }
        }
        actionDelegate.setTrackedActiveSession(null)
    }

    suspend fun refreshInstalledExtensions(activeSession: GeckoSession?): List<ManagedExtension> {
        val extensions = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<List<WebExtension>> { continuation ->
                runtime.webExtensionController.list().accept(
                    { list ->
                        if (continuation.isActive) {
                            val filtered = list.orEmpty()
                                .filterNot { isBuiltInExtensionId(it.id) }
                            continuation.resume(filtered)
                        }
                    },
                    {
                        if (continuation.isActive) {
                            continuation.resume(emptyList())
                        }
                    },
                )
            }
        }

        withContext(Dispatchers.Main.immediate) {
            extensions.forEach { ext ->
                attachExtensionDelegates(ext, activeSession)
            }
            rawExtensions.value = extensions
        }

        return installedExtensions.value
    }

    suspend fun installFromUrl(
        uri: String,
        activeSession: GeckoSession?,
    ): Result<ManagedExtension> {
        // AMO "/downloads/latest/.../latest.xpi" endpoints respond with an HTTP 302 redirect to a
        // versioned .xpi on AMO/CDN. Resolving the redirect chain first prevents GeckoView install
        // failures when a direct versioned .xpi URL is expected.
        val resolvedUri = if (uri.startsWith("http://", ignoreCase = true) ||
            uri.startsWith("https://", ignoreCase = true)
        ) {
            withContext(Dispatchers.IO) { resolveFinalXpiUrl(uri) }
        } else {
            uri
        }

        val installResult = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Result<WebExtension>> { continuation ->
                runtime.webExtensionController.install(resolvedUri).accept(
                    { extension ->
                        if (continuation.isActive) {
                            if (extension != null) {
                                continuation.resume(Result.success(extension))
                            } else {
                                continuation.resume(
                                    Result.failure(IllegalStateException("Extension installation returned null")),
                                )
                            }
                        }
                    },
                    { error ->
                        if (continuation.isActive) {
                            continuation.resume(
                                Result.failure(
                                    error ?: IllegalStateException("Extension installation rejected"),
                                ),
                            )
                        }
                    },
                )
            }
        }

        return installResult.map { ext ->
            withContext(Dispatchers.Main.immediate) {
                attachExtensionDelegates(ext, activeSession)
            }
            refreshInstalledExtensions(activeSession)
            installedExtensions.value.firstOrNull { it.id == ext.id } ?: ManagedExtension(
                id = ext.id,
                name = ext.metaData.name?.takeIf { it.isNotBlank() } ?: ext.id,
                version = ext.metaData.version.orEmpty(),
                description = ext.metaData.description.orEmpty(),
                optionsPageUrl = ext.metaData.optionsPageUrl?.takeIf { it.isNotBlank() },
                openOptionsPageInTab = ext.metaData.openOptionsPageInTab,
                allowedInPrivateBrowsing = ext.metaData.allowedInPrivateBrowsing,
                extension = ext,
            )
        }
    }

    suspend fun installFromDocumentUri(
        context: Context,
        documentUri: Uri,
        activeSession: GeckoSession?,
    ): Result<ManagedExtension> {
        val stagedFile = withContext(Dispatchers.IO) {
            stageXpiToCache(context, documentUri)
        }.getOrElse { return Result.failure(it) }

        val fileUri = Uri.fromFile(stagedFile).toString()
        val result = installFromUrl(fileUri, activeSession)

        withContext(Dispatchers.IO) {
            runCatching { stagedFile.delete() }
        }
        return result
    }

    suspend fun uninstall(
        extension: WebExtension,
        activeSession: GeckoSession?,
    ): Result<Unit> {
        val uninstallResult = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Result<Unit>> { continuation ->
                runtime.webExtensionController.uninstall(extension).accept(
                    {
                        if (continuation.isActive) continuation.resume(Result.success(Unit))
                    },
                    { error ->
                        if (continuation.isActive) {
                            continuation.resume(
                                Result.failure(error ?: IllegalStateException("Uninstall failed")),
                            )
                        }
                    },
                )
            }
        }

        if (uninstallResult.isSuccess) {
            withContext(Dispatchers.Main.immediate) {
                actionDelegate.removeExtensionActions(extension.id)
            }
            refreshInstalledExtensions(activeSession)
        }
        return uninstallResult
    }

    /**
     * Enables or disables a user-installed WebExtension without uninstalling it (mirrors Firefox's
     * add-on toggle), updating toolbar action state and refreshing Gecko's persisted metadata.
     */
    suspend fun setExtensionEnabled(
        extension: WebExtension,
        enabled: Boolean,
        activeSession: GeckoSession?,
    ): Result<Unit> {
        val result = runExtensionMutation(
            errorMessage = "Failed to toggle extension state",
        ) {
            if (enabled) {
                runtime.webExtensionController.enable(extension, WebExtensionController.EnableSource.USER)
            } else {
                runtime.webExtensionController.disable(extension, WebExtensionController.EnableSource.USER)
            }
        }
        val updated = result.getOrNull()
        if (updated != null) {
            withContext(Dispatchers.Main.immediate) {
                if (enabled) {
                    attachExtensionDelegates(updated, activeSession)
                } else {
                    actionDelegate.removeExtensionActions(updated.id)
                }
            }
        } else if (!enabled && result.isSuccess) {
            withContext(Dispatchers.Main.immediate) {
                actionDelegate.removeExtensionActions(extension.id)
            }
        }
        refreshInstalledExtensions(activeSession)
        return result.map { Unit }
    }

    /**
     * Toggles whether a specific WebExtension is permitted to run in private browsing tabs via
     * GeckoView's WebExtensionController, then refreshes the installed list so UI reflects Gecko's
     * authoritative persisted metadata state.
     */
    suspend fun setAllowedInPrivateBrowsing(
        extension: WebExtension,
        allowed: Boolean,
        activeSession: GeckoSession?,
    ): Result<Unit> {
        val updateResult = runExtensionMutation(
            errorMessage = "Failed to update private browsing permission",
        ) {
            runtime.webExtensionController.setAllowedInPrivateBrowsing(extension, allowed)
        }

        // Refresh installed extensions regardless of whether Gecko returned a new instance so the
        // switch always reflects the real state stored by WebExtensionController.
        updateResult.getOrNull()?.let { updatedExt ->
            withContext(Dispatchers.Main.immediate) {
                if (updatedExt.metaData.enabled) {
                    attachExtensionDelegates(updatedExt, activeSession)
                }
            }
        }
        refreshInstalledExtensions(activeSession)
        return updateResult.map { Unit }
    }

    private suspend fun runExtensionMutation(
        errorMessage: String,
        call: () -> GeckoResult<WebExtension>,
    ): Result<WebExtension?> = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            call().accept(
                { updated ->
                    if (continuation.isActive) {
                        continuation.resume(Result.success(updated))
                    }
                },
                { error ->
                    if (continuation.isActive) {
                        continuation.resume(
                            Result.failure(error ?: IllegalStateException(errorMessage)),
                        )
                    }
                },
            )
        }
    }

    /**
     * Checks for updates for every user-installed extension (skipping built-in zaswix-reader)
     * through WebExtensionController.update(). When an update requires new permissions, GeckoView
     * invokes onUpdatePrompt on this manager automatically.
     */
    suspend fun checkForUpdates(activeSession: GeckoSession?): ExtensionUpdateSummary {
        val currentSession = activeSession ?: activeSessionProvider()
        val extensions = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<List<WebExtension>> { continuation ->
                runtime.webExtensionController.list().accept(
                    { list ->
                        if (continuation.isActive) {
                            continuation.resume(
                                list.orEmpty().filterNot { isBuiltInExtensionId(it.id) },
                            )
                        }
                    },
                    {
                        if (continuation.isActive) continuation.resume(emptyList())
                    },
                )
            }
        }

        if (extensions.isEmpty()) {
            return ExtensionUpdateSummary(checkedCount = 0, updatedCount = 0, failedCount = 0)
        }

        var updatedCount = 0
        var failedCount = 0

        for (ext in extensions) {
            val outcome = withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Result<WebExtension?>> { continuation ->
                    runtime.webExtensionController.update(ext).accept(
                        { updated ->
                            if (continuation.isActive) continuation.resume(Result.success(updated))
                        },
                        { error ->
                            if (continuation.isActive) {
                                continuation.resume(
                                    Result.failure(error ?: IllegalStateException("Extension update failed")),
                                )
                            }
                        },
                    )
                }
            }
            outcome.fold(
                onSuccess = { updatedExt ->
                    // Gecko returns a non-null WebExtension when an update was installed, or null if already latest.
                    if (updatedExt != null) {
                        updatedCount++
                        withContext(Dispatchers.Main.immediate) {
                            attachExtensionDelegates(updatedExt, currentSession)
                        }
                    }
                },
                onFailure = {
                    failedCount++
                },
            )
        }

        refreshInstalledExtensions(currentSession)
        return ExtensionUpdateSummary(
            checkedCount = extensions.size,
            updatedCount = updatedCount,
            failedCount = failedCount,
        )
    }

    fun triggerExtensionAction(managedExtension: ManagedExtension): Boolean {
        val action = managedExtension.primaryAction ?: return false
        action.click()
        return true
    }

    fun closeActivePopup() {
        actionDelegate.closeActivePopup()
    }

    fun release() {
        if (activeManagerRef.get() === this) {
            activeManagerRef.clear()
        }
        dismissPendingPrompt()
        actionDelegate.closeActivePopup()
        if (!initialized) return
        val rt = runtimeProvider()
        rt.webExtensionController.promptDelegate = null
        // setDebuggerDelegate requires a non-null parameter in GeckoView; attach a no-op stub on release
        // so this ExtensionManager instance is not retained after ViewModel clearance.
        rt.webExtensionController.setDebuggerDelegate(object : WebExtensionController.DebuggerDelegate {})
    }

    private fun attachExtensionDelegates(
        extension: WebExtension,
        activeSession: GeckoSession?,
    ) {
        extension.setActionDelegate(actionDelegate)
        extension.tabDelegate = extensionTabDelegate
        if (activeSession != null && activeSession.isOpen) {
            activeSession.webExtensionController.setActionDelegate(extension, actionDelegate)
        }
    }

    private fun combinePermissions(
        permissions: Array<String>?,
        origins: Array<String>?,
    ): List<String> = buildList {
        permissions?.filter { it.isNotBlank() }?.let { addAll(it) }
        origins?.filter { it.isNotBlank() }?.let { addAll(it) }
    }.distinct()

    private fun stageXpiToCache(context: Context, documentUri: Uri): Result<File> {
        return runCatching {
            val extDir = File(context.cacheDir, "extensions").apply { mkdirs() }
            val resolvedName = resolveFileName(context, documentUri)
                ?.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                ?.takeIf { it.isNotBlank() }
                ?: "extension_${System.currentTimeMillis()}.xpi"

            val finalName = if (resolvedName.endsWith(".xpi", ignoreCase = true)) {
                resolvedName
            } else {
                "$resolvedName.xpi"
            }

            val outputFile = File(extDir, finalName)
            context.contentResolver.openInputStream(documentUri)?.use { input ->
                outputFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: error("Unable to open selected .xpi file")

            if (outputFile.length() <= 0L) {
                outputFile.delete()
                error("Selected .xpi file is empty")
            }
            outputFile
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
        }.getOrNull()
    }

    private fun resolveFinalXpiUrl(initialUrl: String): String {
        return runCatching {
            var currentUrl = initialUrl
            repeat(MAX_REDIRECT_HOPS) {
                val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "HEAD"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile) Gecko/136.0 Firefox/136.0")
                }
                val code = try {
                    connection.connect()
                    connection.responseCode
                } finally {
                    connection.disconnect()
                }

                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")?.trim()
                    if (location.isNullOrEmpty()) return@runCatching currentUrl
                    currentUrl = URI(currentUrl).resolve(location).toString()
                } else {
                    return@runCatching currentUrl
                }
            }
            currentUrl
        }.getOrDefault(initialUrl)
    }

    companion object {
        const val AMO_ANDROID_HOME_URL = "https://addons.mozilla.org/en-US/android/"
        const val INTERNAL_READER_EXTENSION_ID = "zaswix-reader@zaswix.browser"
        const val INTERNAL_MEDIA_EXTENSION_ID = "zaswix-media@zaswix.browser"
        private val INTERNAL_EXTENSION_IDS = setOf(
            INTERNAL_READER_EXTENSION_ID,
            INTERNAL_MEDIA_EXTENSION_ID,
        )

        fun isBuiltInExtensionId(id: String): Boolean = id in INTERNAL_EXTENSION_IDS
        const val UBLOCK_ORIGIN_ID = "uBlock0@raymondhill.net"
        const val UBLOCK_ORIGIN_LATEST_XPI =
            "https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/latest.xpi"
        private const val MAX_REDIRECT_HOPS = 5

        val RECOMMENDED_EXTENSIONS: List<RecommendedExtension> = listOf(
            RecommendedExtension(
                id = UBLOCK_ORIGIN_ID,
                name = "uBlock Origin",
                summary = "Efficient wide-spectrum ad, tracker, and malware blocker",
                downloadUrl = UBLOCK_ORIGIN_LATEST_XPI,
            ),
        )

        @Volatile
        private var activeManagerRef: WeakReference<ExtensionManager> = WeakReference(null)

        fun activeInstance(): ExtensionManager? = activeManagerRef.get()

        fun isAmoXpiUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false
            // Use java.net.URI instead of android.net.Uri so validation enforces http/https schemes
            // strictly and runs deterministically in both Android runtime and pure JVM unit tests.
            val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
            val scheme = parsed.scheme?.lowercase().orEmpty()
            if (scheme != "https" && scheme != "http") return false
            val host = parsed.host?.lowercase().orEmpty()
            val path = parsed.path?.lowercase().orEmpty()
            val isAmoHost = host == "addons.mozilla.org" ||
                host.endsWith(".addons.mozilla.org") ||
                host == "addons.cdn.mozilla.net"
            return isAmoHost && path.endsWith(".xpi")
        }
    }
}
