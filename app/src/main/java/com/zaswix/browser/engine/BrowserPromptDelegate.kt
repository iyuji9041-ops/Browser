package com.zaswix.browser.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.Autocomplete
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AlertPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AuthPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AutocompleteRequest
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ButtonPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ChoicePrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.FilePrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PopupPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse
import org.mozilla.geckoview.GeckoSession.PromptDelegate.TextPrompt

sealed interface ActivePromptRequest {
    data class Alert(
        val title: String?,
        val message: String?,
        val prompt: AlertPrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest

    data class Confirm(
        val title: String?,
        val message: String?,
        val prompt: ButtonPrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest

    data class TextInput(
        val title: String?,
        val message: String?,
        val defaultValue: String,
        val prompt: TextPrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest

    data class Auth(
        val title: String?,
        val message: String?,
        val initialUsername: String,
        val initialPassword: String,
        val passwordOnly: Boolean,
        val prompt: AuthPrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest

    data class Choice(
        val title: String?,
        val message: String?,
        val isMultiple: Boolean,
        val choices: List<ChoiceOption>,
        val prompt: ChoicePrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest

    data class FilePicker(
        val title: String?,
        val isMultiple: Boolean,
        val mimeTypes: List<String>,
        val prompt: FilePrompt,
        val result: GeckoResult<PromptResponse>,
    ) : ActivePromptRequest
}

data class ChoiceOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val disabled: Boolean,
    val isGroupHeader: Boolean,
)

data class PendingPopupRequest(
    val targetUri: String?,
    val prompt: PopupPrompt? = null,
    val result: GeckoResult<PromptResponse>? = null,
)

data class PendingLoginSavePrompt(
    val origin: String,
    val username: String,
    val password: String,
    val isUpdate: Boolean,
    val originalOption: Autocomplete.LoginSaveOption,
    val request: AutocompleteRequest<Autocomplete.LoginSaveOption>,
    val result: GeckoResult<PromptResponse>,
)

data class PendingLoginSelectPrompt(
    val options: List<Autocomplete.LoginSelectOption>,
    val request: AutocompleteRequest<Autocomplete.LoginSelectOption>,
    val result: GeckoResult<PromptResponse>,
)

/**
 * Complete GeckoSession.PromptDelegate bridging JavaScript dialogs, HTTP Auth,
 * HTML select dropdowns, file upload pickers, login save/autofill prompts,
 * and popup blocking to Compose state.
 */
class BrowserPromptDelegate(
    private val isPasswordSavingEnabled: () -> Boolean = { true },
    private val isPopupAllowedForCurrentSite: () -> Boolean = { false },
    private val onAllowBlockedPopupUrl: (String) -> Unit = {},
) : GeckoSession.PromptDelegate {

    private val _activePrompt = MutableStateFlow<ActivePromptRequest?>(null)
    val activePrompt: StateFlow<ActivePromptRequest?> = _activePrompt.asStateFlow()

    private val _pendingPopup = MutableStateFlow<PendingPopupRequest?>(null)
    val pendingPopup: StateFlow<PendingPopupRequest?> = _pendingPopup.asStateFlow()

    private val _pendingLoginSave = MutableStateFlow<PendingLoginSavePrompt?>(null)
    val pendingLoginSave: StateFlow<PendingLoginSavePrompt?> = _pendingLoginSave.asStateFlow()

    private val _pendingLoginSelect = MutableStateFlow<PendingLoginSelectPrompt?>(null)
    val pendingLoginSelect: StateFlow<PendingLoginSelectPrompt?> = _pendingLoginSelect.asStateFlow()

    override fun onAlertPrompt(
        session: GeckoSession,
        prompt: AlertPrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        _activePrompt.value = ActivePromptRequest.Alert(
            title = prompt.title,
            message = prompt.message,
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onButtonPrompt(
        session: GeckoSession,
        prompt: ButtonPrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        _activePrompt.value = ActivePromptRequest.Confirm(
            title = prompt.title,
            message = prompt.message,
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onTextPrompt(
        session: GeckoSession,
        prompt: TextPrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        _activePrompt.value = ActivePromptRequest.TextInput(
            title = prompt.title,
            message = prompt.message,
            defaultValue = prompt.defaultValue.orEmpty(),
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onAuthPrompt(
        session: GeckoSession,
        prompt: AuthPrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        val authOptions = prompt.authOptions
        val passwordOnly = (authOptions.flags and AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0
        _activePrompt.value = ActivePromptRequest.Auth(
            title = prompt.title,
            message = prompt.message,
            initialUsername = authOptions.username.orEmpty(),
            initialPassword = authOptions.password.orEmpty(),
            passwordOnly = passwordOnly,
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onChoicePrompt(
        session: GeckoSession,
        prompt: ChoicePrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        val flattened = flattenChoices(prompt.choices)
        _activePrompt.value = ActivePromptRequest.Choice(
            title = prompt.title,
            message = prompt.message,
            isMultiple = prompt.type == ChoicePrompt.Type.MULTIPLE,
            choices = flattened,
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onFilePrompt(
        session: GeckoSession,
        prompt: FilePrompt,
    ): GeckoResult<PromptResponse> {
        dismissCurrentPromptIfPending()
        val result = GeckoResult<PromptResponse>()
        val normalizedMimes = prompt.mimeTypes
            ?.filter { !it.isNullOrBlank() }
            ?.map { it.trim() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf("*/*")

        _activePrompt.value = ActivePromptRequest.FilePicker(
            title = prompt.title,
            isMultiple = prompt.type == FilePrompt.Type.MULTIPLE,
            mimeTypes = normalizedMimes,
            prompt = prompt,
            result = result,
        )
        return result
    }

    override fun onPopupPrompt(
        session: GeckoSession,
        prompt: PopupPrompt,
    ): GeckoResult<PromptResponse> {
        // Respect per-site "Allow popups" override without interrupting the user.
        if (isPopupAllowedForCurrentSite()) {
            return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
        }
        dismissCurrentPopupIfPending()
        val result = GeckoResult<PromptResponse>()
        _pendingPopup.value = PendingPopupRequest(
            targetUri = prompt.targetUri,
            prompt = prompt,
            result = result,
        )
        return result
    }

    /**
     * Surfaces a popup that TabManager blocked in NavigationDelegate.onNewSession because it
     * lacked a user gesture, letting the user allow and open it via the "Popup Blocked" bar.
     */
    fun notifyBlockedPopup(targetUri: String?) {
        dismissCurrentPopupIfPending()
        _pendingPopup.value = PendingPopupRequest(
            targetUri = targetUri,
            prompt = null,
            result = null,
        )
    }

    override fun onLoginSave(
        session: GeckoSession,
        request: AutocompleteRequest<Autocomplete.LoginSaveOption>,
    ): GeckoResult<PromptResponse> {
        // Privacy guarantee: never offer to save or persist logins from private tabs or when
        // the user has disabled password saving in Settings.
        if (session.settings.usePrivateMode || !isPasswordSavingEnabled()) {
            return GeckoResult.fromValue(request.dismiss())
        }
        val firstOption = request.options.firstOrNull()
            ?: return GeckoResult.fromValue(request.dismiss())
        val entry = firstOption.value
        if (entry.origin.isBlank() || entry.password.isBlank()) {
            return GeckoResult.fromValue(request.dismiss())
        }

        dismissLoginSave()
        val result = GeckoResult<PromptResponse>()
        _pendingLoginSave.value = PendingLoginSavePrompt(
            origin = entry.origin,
            username = entry.username,
            password = entry.password,
            isUpdate = !entry.guid.isNullOrBlank(),
            originalOption = firstOption,
            request = request,
            result = result,
        )
        return result
    }

    override fun onLoginSelect(
        session: GeckoSession,
        request: AutocompleteRequest<Autocomplete.LoginSelectOption>,
    ): GeckoResult<PromptResponse> {
        val options = request.options.toList()
        if (options.isEmpty()) {
            return GeckoResult.fromValue(request.dismiss())
        }
        dismissLoginSelect()
        val result = GeckoResult<PromptResponse>()
        _pendingLoginSelect.value = PendingLoginSelectPrompt(
            options = options,
            request = request,
            result = result,
        )
        return result
    }

    fun confirmAlert() {
        val current = _activePrompt.value as? ActivePromptRequest.Alert ?: return
        _activePrompt.value = null
        current.result.complete(current.prompt.dismiss())
    }

    fun confirmButton(positive: Boolean) {
        val current = _activePrompt.value as? ActivePromptRequest.Confirm ?: return
        _activePrompt.value = null
        val response = if (positive) {
            current.prompt.confirm(ButtonPrompt.Type.POSITIVE)
        } else {
            current.prompt.confirm(ButtonPrompt.Type.NEGATIVE)
        }
        current.result.complete(response)
    }

    fun confirmText(value: String) {
        val current = _activePrompt.value as? ActivePromptRequest.TextInput ?: return
        _activePrompt.value = null
        current.result.complete(current.prompt.confirm(value))
    }

    fun confirmAuth(username: String, password: String) {
        val current = _activePrompt.value as? ActivePromptRequest.Auth ?: return
        _activePrompt.value = null
        val response = if (current.passwordOnly) {
            current.prompt.confirm(password)
        } else {
            current.prompt.confirm(username, password)
        }
        current.result.complete(response)
    }

    fun confirmChoice(selectedIds: List<String>) {
        val current = _activePrompt.value as? ActivePromptRequest.Choice ?: return
        _activePrompt.value = null
        val response = if (current.isMultiple) {
            current.prompt.confirm(selectedIds.toTypedArray())
        } else {
            val firstId = selectedIds.firstOrNull()
            if (firstId != null) {
                current.prompt.confirm(firstId)
            } else {
                current.prompt.dismiss()
            }
        }
        current.result.complete(response)
    }

    fun confirmFiles(context: Context, uris: List<Uri>) {
        val current = _activePrompt.value as? ActivePromptRequest.FilePicker ?: return
        _activePrompt.value = null
        if (uris.isEmpty()) {
            current.result.complete(current.prompt.dismiss())
        } else if (uris.size == 1 && !current.isMultiple) {
            current.result.complete(current.prompt.confirm(context, uris.first()))
        } else {
            current.result.complete(current.prompt.confirm(context, uris.toTypedArray()))
        }
    }

    fun confirmPopup(allow: Boolean) {
        val current = _pendingPopup.value ?: return
        _pendingPopup.value = null
        val geckoPrompt = current.prompt
        val geckoResult = current.result
        if (geckoPrompt != null && geckoResult != null) {
            val decision = if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY
            geckoResult.complete(geckoPrompt.confirm(decision))
        } else if (allow && !current.targetUri.isNullOrBlank()) {
            onAllowBlockedPopupUrl(current.targetUri)
        }
    }

    fun confirmLoginSave(username: String, password: String) {
        val current = _pendingLoginSave.value ?: return
        _pendingLoginSave.value = null
        val base = current.originalOption.value
        val updatedEntry = Autocomplete.LoginEntry.Builder()
            .guid(base.guid)
            .origin(base.origin)
            .formActionOrigin(base.formActionOrigin)
            .httpRealm(base.httpRealm)
            .username(username.trim())
            .password(password)
            .build()
        val updatedOption = Autocomplete.LoginSaveOption(updatedEntry)
        current.result.complete(current.request.confirm(updatedOption))
    }

    fun dismissLoginSave() {
        val current = _pendingLoginSave.value ?: return
        _pendingLoginSave.value = null
        current.result.complete(current.request.dismiss())
    }

    fun confirmLoginSelect(option: Autocomplete.LoginSelectOption) {
        val current = _pendingLoginSelect.value ?: return
        _pendingLoginSelect.value = null
        current.result.complete(current.request.confirm(option))
    }

    fun dismissLoginSelect() {
        val current = _pendingLoginSelect.value ?: return
        _pendingLoginSelect.value = null
        current.result.complete(current.request.dismiss())
    }

    fun dismissActivePrompt() {
        dismissCurrentPromptIfPending()
    }

    fun dismissAll() {
        dismissCurrentPromptIfPending()
        dismissCurrentPopupIfPending()
        dismissLoginSave()
        dismissLoginSelect()
    }

    private fun dismissCurrentPromptIfPending() {
        val current = _activePrompt.value ?: return
        _activePrompt.value = null
        when (current) {
            is ActivePromptRequest.Alert -> current.result.complete(current.prompt.dismiss())
            is ActivePromptRequest.Confirm -> current.result.complete(current.prompt.dismiss())
            is ActivePromptRequest.TextInput -> current.result.complete(current.prompt.dismiss())
            is ActivePromptRequest.Auth -> current.result.complete(current.prompt.dismiss())
            is ActivePromptRequest.Choice -> current.result.complete(current.prompt.dismiss())
            is ActivePromptRequest.FilePicker -> current.result.complete(current.prompt.dismiss())
        }
    }

    private fun dismissCurrentPopupIfPending() {
        val current = _pendingPopup.value ?: return
        _pendingPopup.value = null
        val geckoPrompt = current.prompt
        val geckoResult = current.result
        if (geckoPrompt != null && geckoResult != null) {
            geckoResult.complete(geckoPrompt.confirm(AllowOrDeny.DENY))
        }
    }

    private fun flattenChoices(
        choices: Array<ChoicePrompt.Choice>?,
    ): List<ChoiceOption> {
        if (choices.isNullOrEmpty()) return emptyList()
        return buildList {
            for (choice in choices) {
                val subItems = choice.items
                if (!subItems.isNullOrEmpty()) {
                    add(
                        ChoiceOption(
                            id = choice.id,
                            label = choice.label.orEmpty(),
                            selected = false,
                            disabled = true,
                            isGroupHeader = true,
                        ),
                    )
                    for (child in subItems) {
                        add(
                            ChoiceOption(
                                id = child.id,
                                label = child.label.orEmpty(),
                                selected = child.selected,
                                disabled = child.disabled || choice.disabled,
                                isGroupHeader = false,
                            ),
                        )
                    }
                } else {
                    add(
                        ChoiceOption(
                            id = choice.id,
                            label = choice.label.orEmpty(),
                            selected = choice.selected,
                            disabled = choice.disabled,
                            isGroupHeader = choice.separator,
                        ),
                    )
                }
            }
        }
    }
}
