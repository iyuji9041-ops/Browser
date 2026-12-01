package com.zaswix.browser.engine

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Periodically checks for updates for all user-installed WebExtensions via GeckoView's
 * WebExtensionController.update().
 *
 * When the browser UI is active, updates route through the live ExtensionManager so updates
 * requesting expanded permissions trigger the Material 3 update confirmation dialog.
 * When woken up in the background before GeckoRuntime has been created, it safely initializes
 * GeckoRuntime on the Main thread and defers permission-expanding updates (denying them silently
 * until the user checks in-app) rather than auto-approving new permissions without consent.
 */
class ExtensionUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val activeManager = ExtensionManager.activeInstance()
        if (activeManager != null && GeckoRuntimeProvider.getOrNull() != null) {
            return runCatching {
                activeManager.checkForUpdates(activeSession = null)
                Result.success()
            }.getOrElse { Result.retry() }
        }

        // GeckoView requires GeckoRuntime creation and WebExtensionController calls on the Main thread.
        val runtime = runCatching {
            withContext(Dispatchers.Main) {
                GeckoRuntimeProvider.getOrCreate(applicationContext)
            }
        }.getOrElse {
            return Result.retry()
        }

        // If ExtensionManager attached while GeckoRuntime was initializing, route through it directly.
        val managerAfterInit = ExtensionManager.activeInstance()
        if (managerAfterInit != null) {
            return runCatching {
                managerAfterInit.checkForUpdates(activeSession = null)
                Result.success()
            }.getOrElse { Result.retry() }
        }

        // Headless background run: install a temporary fail-closed prompt delegate only if none is
        // registered so updates with new permissions never silently auto-approve in the background.
        val temporaryPromptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onUpdatePrompt(
                extension: WebExtension,
                newPermissions: Array<String>,
                newOrigins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<AllowOrDeny> = GeckoResult.fromValue(AllowOrDeny.DENY)
        }

        var installedTemporaryDelegate = false
        try {
            val installedExtensions = withContext(Dispatchers.Main) {
                if (runtime.webExtensionController.promptDelegate == null) {
                    runtime.webExtensionController.promptDelegate = temporaryPromptDelegate
                    installedTemporaryDelegate = true
                }
                listUserExtensions(runtime.webExtensionController)
            }

            for (extension in installedExtensions) {
                withContext(Dispatchers.Main) {
                    updateSingleExtension(runtime.webExtensionController, extension)
                }
            }
            return Result.success()
        } catch (_: Throwable) {
            return Result.retry()
        } finally {
            if (installedTemporaryDelegate) {
                withContext(Dispatchers.Main) {
                    if (runtime.webExtensionController.promptDelegate === temporaryPromptDelegate) {
                        runtime.webExtensionController.promptDelegate = null
                    }
                }
            }
        }
    }

    private suspend fun listUserExtensions(
        controller: WebExtensionController,
    ): List<WebExtension> = suspendCancellableCoroutine { continuation ->
        controller.list().accept(
            { list ->
                if (continuation.isActive) {
                    // Never attempt remote AMO updates for the built-in zaswix-reader extension.
                    val userOnly = list.orEmpty()
                        .filterNot { it.id == ExtensionManager.INTERNAL_READER_EXTENSION_ID }
                    continuation.resume(userOnly)
                }
            },
            {
                if (continuation.isActive) {
                    continuation.resume(emptyList())
                }
            },
        )
    }

    private suspend fun updateSingleExtension(
        controller: WebExtensionController,
        extension: WebExtension,
    ): WebExtension? = suspendCancellableCoroutine { continuation ->
        controller.update(extension).accept(
            { updated ->
                if (continuation.isActive) continuation.resume(updated)
            },
            {
                // Denied permission prompts or transient host errors should not abort other extensions.
                if (continuation.isActive) continuation.resume(null)
            },
        )
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "zaswix_extension_auto_update"

        fun schedulePeriodicUpdates(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<ExtensionUpdateWorker>(
                repeatInterval = 24L,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()

            // KEEP preserves the existing 24-hour schedule across repeated app launches.
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
