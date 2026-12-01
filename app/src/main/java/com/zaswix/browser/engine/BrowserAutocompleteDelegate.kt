package com.zaswix.browser.engine

import com.zaswix.browser.data.PasswordVaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.mozilla.geckoview.Autocomplete
import org.mozilla.geckoview.GeckoResult

/**
 * GeckoRuntime Autocomplete.StorageDelegate backed by PasswordVaultRepository (AES-GCM encrypted).
 * Supplies matching login entries when Gecko encounters login forms and persists user-approved saves
 * only when password saving is enabled and the session is not private.
 */
class BrowserAutocompleteDelegate(
    private val vault: PasswordVaultRepository,
    private val scope: CoroutineScope,
    private val isPasswordSavingEnabled: () -> Boolean,
    private val isActiveTabPrivate: () -> Boolean,
    private val onSaveFailed: () -> Unit = {},
) : Autocomplete.StorageDelegate {

    override fun onLoginFetch(domain: String): GeckoResult<Array<Autocomplete.LoginEntry>> {
        val result = GeckoResult<Array<Autocomplete.LoginEntry>>()
        scope.launch {
            val matches = vault.findMatchingLogins(domain)
            val entries = matches.map { saved ->
                Autocomplete.LoginEntry.Builder()
                    .guid(saved.id)
                    .origin(saved.origin)
                    .formActionOrigin(saved.formActionOrigin)
                    .httpRealm(saved.httpRealm)
                    .username(saved.username)
                    .password(saved.password)
                    .build()
            }.toTypedArray()
            result.complete(entries)
        }
        return result
    }

    override fun onLoginSave(login: Autocomplete.LoginEntry) {
        // Defense-in-depth: never persist logins from private tabs or when saving is disabled.
        if (isActiveTabPrivate() || !isPasswordSavingEnabled()) return
        val origin = login.origin.trim()
        val password = login.password
        if (origin.isEmpty() || password.isEmpty()) return

        scope.launch {
            val saveResult = vault.upsertLogin(
                id = login.guid,
                origin = origin,
                formActionOrigin = login.formActionOrigin,
                httpRealm = login.httpRealm,
                username = login.username,
                password = password,
            )
            // Surface persistence/unreadable-vault failures to the user without logging credentials.
            if (saveResult.isFailure) {
                onSaveFailed()
            }
        }
    }

    override fun onLoginUsed(login: Autocomplete.LoginEntry, usedFields: Int) {
        // No usage metadata is persisted to keep the encrypted vault minimal.
    }
}
