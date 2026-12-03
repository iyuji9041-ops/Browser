package com.zaswix.browser.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.zaswix.browser.model.SearchEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.browserPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "zaswix_browser_prefs",
)

enum class SitePermissionSetting {
    ASK,
    ALLOW,
    BLOCK,
}

enum class SiteTrackingProtectionLevel {
    STRICT,
    STANDARD,
    OFF,
}

enum class AutoplayPolicy(val id: String) {
    ALLOW_ALL("allow_all"),
    BLOCK_AUDIBLE("block_audible"),
    BLOCK_ALL("block_all"),
    ;

    companion object {
        fun fromId(raw: String?): AutoplayPolicy {
            return entries.firstOrNull { it.id == raw } ?: BLOCK_AUDIBLE
        }
    }
}

data class SiteSettings(
    val host: String = "",
    val camera: SitePermissionSetting = SitePermissionSetting.ASK,
    val microphone: SitePermissionSetting = SitePermissionSetting.ASK,
    val location: SitePermissionSetting = SitePermissionSetting.ASK,
    val notifications: SitePermissionSetting = SitePermissionSetting.ASK,
    // Popups are blocked by default unless explicitly allowed for a host.
    val popups: SitePermissionSetting = SitePermissionSetting.BLOCK,
    val desktopMode: Boolean? = null,
    val javascriptEnabled: Boolean = true,
    val trackingProtection: SiteTrackingProtectionLevel = SiteTrackingProtectionLevel.STRICT,
    val hideMediaDownloadButton: Boolean = false,
    val textSizePercent: Int? = null,
)

enum class DohMode(val id: String) {
    OFF("off"),
    FIRST("first"),
    ONLY("only"),
    ;

    companion object {
        fun fromId(raw: String?): DohMode? = entries.firstOrNull { it.id == raw }
    }
}

enum class DohProvider(
    val id: String,
    val displayName: String,
    val uri: String,
) {
    MULLVAD("mullvad", "Mullvad", "https://dns.mullvad.net/dns-query"),
    CLOUDFLARE("cloudflare", "Cloudflare", "https://mozilla.cloudflare-dns.com/dns-query"),
    QUAD9("quad9", "Quad9", "https://dns.quad9.net/dns-query"),
    ADGUARD("adguard", "AdGuard", "https://dns.adguard-dns.com/dns-query"),
    GOOGLE("google", "Google", "https://dns.google/dns-query"),
    CUSTOM("custom", "Custom", ""),
    ;

    companion object {
        fun fromId(raw: String?): DohProvider = entries.firstOrNull { it.id == raw } ?: MULLVAD
    }
}

data class PrivacyPreferences(
    val searchEngine: SearchEngine = SearchEngine.DUCKDUCKGO,
    val httpsOnlyEnabled: Boolean = true,
    val dohEnabled: Boolean = false,
    val dohMode: DohMode = DohMode.OFF,
    val dohProvider: DohProvider = DohProvider.MULLVAD,
    val dohCustomUrl: String = "",
    val darkReaderEnabled: Boolean = false,
    val searchSuggestionsEnabled: Boolean = true,
    val passwordSavingEnabled: Boolean = true,
    val mediaDownloadButtonEnabled: Boolean = true,
    val mediaButtonAfterPlaybackOnly: Boolean = false,
    val mediaButtonSnapRight: Boolean = true,
    val mediaButtonVerticalFraction: Float = 0.72f,
    val autoplayPolicy: AutoplayPolicy = AutoplayPolicy.BLOCK_AUDIBLE,
    val backgroundPlaybackEnabled: Boolean = true,
    val textSizePercent: Int = 100,
    val siteSettingsByHost: Map<String, SiteSettings> = emptyMap(),
) {
    fun siteSettingsFor(urlOrHost: String): SiteSettings {
        val normalized = BrowserPreferences.normalizeSiteHost(urlOrHost)
        if (normalized.isEmpty()) return SiteSettings()
        return siteSettingsByHost[normalized] ?: SiteSettings(host = normalized)
    }
}

class BrowserPreferences(context: Context) {
    private val dataStore = context.applicationContext.browserPreferencesDataStore

    private object Keys {
        val SEARCH_ENGINE = stringPreferencesKey("search_engine_id")
        val HTTPS_ONLY = booleanPreferencesKey("https_only_enabled")
        val DOH_ENABLED = booleanPreferencesKey("doh_enabled")
        val DOH_MODE = stringPreferencesKey("doh_mode")
        val DOH_PROVIDER = stringPreferencesKey("doh_provider")
        val DOH_CUSTOM_URL = stringPreferencesKey("doh_custom_url")
        val DARK_READER = booleanPreferencesKey("dark_reader_enabled")
        val SEARCH_SUGGESTIONS = booleanPreferencesKey("search_suggestions_enabled")
        val PASSWORD_SAVING = booleanPreferencesKey("password_saving_enabled")
        val MEDIA_BUTTON_ENABLED = booleanPreferencesKey("media_download_button_enabled")
        val MEDIA_BUTTON_AFTER_PLAYBACK = booleanPreferencesKey("media_button_after_playback_only")
        val MEDIA_BUTTON_SNAP_RIGHT = booleanPreferencesKey("media_button_snap_right")
        val MEDIA_BUTTON_Y_FRACTION = floatPreferencesKey("media_button_vertical_fraction")
        val AUTOPLAY_POLICY = stringPreferencesKey("media_autoplay_policy")
        val BACKGROUND_PLAYBACK = booleanPreferencesKey("media_background_playback")
        val TEXT_SIZE_PERCENT = androidx.datastore.preferences.core.intPreferencesKey("global_text_size_percent")
        val SITE_SETTINGS_JSON = stringPreferencesKey("site_settings_json")
    }

    val preferencesFlow: Flow<PrivacyPreferences> = dataStore.data.map { prefs ->
        // Default DoH to OFF (fast native system DNS) so slow mobile DoH endpoints never stall searches
        // unless the user explicitly enables DoH and picks a provider.
        val resolvedDohMode = DohMode.fromId(prefs[Keys.DOH_MODE])
            ?: DohMode.OFF
        val resolvedProvider = DohProvider.fromId(prefs[Keys.DOH_PROVIDER])
        val customUrl = prefs[Keys.DOH_CUSTOM_URL].orEmpty().trim()
        PrivacyPreferences(
            searchEngine = SearchEngine.fromId(prefs[Keys.SEARCH_ENGINE]),
            httpsOnlyEnabled = prefs[Keys.HTTPS_ONLY] ?: true,
            dohEnabled = resolvedDohMode != DohMode.OFF,
            dohMode = resolvedDohMode,
            dohProvider = resolvedProvider,
            dohCustomUrl = customUrl,
            darkReaderEnabled = prefs[Keys.DARK_READER] ?: false,
            searchSuggestionsEnabled = prefs[Keys.SEARCH_SUGGESTIONS] ?: true,
            passwordSavingEnabled = prefs[Keys.PASSWORD_SAVING] ?: true,
            mediaDownloadButtonEnabled = prefs[Keys.MEDIA_BUTTON_ENABLED] ?: true,
            mediaButtonAfterPlaybackOnly = prefs[Keys.MEDIA_BUTTON_AFTER_PLAYBACK] ?: false,
            mediaButtonSnapRight = prefs[Keys.MEDIA_BUTTON_SNAP_RIGHT] ?: true,
            mediaButtonVerticalFraction = (prefs[Keys.MEDIA_BUTTON_Y_FRACTION] ?: 0.72f).coerceIn(0.12f, 0.85f),
            autoplayPolicy = AutoplayPolicy.fromId(prefs[Keys.AUTOPLAY_POLICY]),
            backgroundPlaybackEnabled = prefs[Keys.BACKGROUND_PLAYBACK] ?: true,
            textSizePercent = (prefs[Keys.TEXT_SIZE_PERCENT] ?: 100).coerceIn(75, 200),
            siteSettingsByHost = parseSiteSettingsMap(prefs[Keys.SITE_SETTINGS_JSON]),
        )
    }

    suspend fun setSearchEngine(engine: SearchEngine) {
        dataStore.edit { prefs ->
            prefs[Keys.SEARCH_ENGINE] = engine.id
        }
    }

    suspend fun setHttpsOnlyEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.HTTPS_ONLY] = enabled
        }
    }

    suspend fun setDohEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.DOH_ENABLED] = enabled
            prefs[Keys.DOH_MODE] = if (enabled) DohMode.FIRST.id else DohMode.OFF.id
        }
    }

    suspend fun setDohConfig(mode: DohMode, provider: DohProvider, customUrl: String) {
        val cleanCustom = sanitizeDohUrl(customUrl)
        dataStore.edit { prefs ->
            prefs[Keys.DOH_MODE] = mode.id
            prefs[Keys.DOH_ENABLED] = mode != DohMode.OFF
            prefs[Keys.DOH_PROVIDER] = provider.id
            prefs[Keys.DOH_CUSTOM_URL] = cleanCustom
        }
    }

    suspend fun setDarkReaderEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.DARK_READER] = enabled
        }
    }

    suspend fun setSearchSuggestionsEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.SEARCH_SUGGESTIONS] = enabled
        }
    }

    suspend fun setPasswordSavingEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.PASSWORD_SAVING] = enabled
        }
    }

    suspend fun setAutoplayPolicy(policy: AutoplayPolicy) {
        dataStore.edit { prefs ->
            prefs[Keys.AUTOPLAY_POLICY] = policy.id
        }
    }

    suspend fun setBackgroundPlaybackEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.BACKGROUND_PLAYBACK] = enabled
        }
    }

    suspend fun setTextSizePercent(percent: Int) {
        dataStore.edit { prefs ->
            prefs[Keys.TEXT_SIZE_PERCENT] = percent.coerceIn(75, 200)
        }
    }

    suspend fun setMediaDownloadButtonEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.MEDIA_BUTTON_ENABLED] = enabled
        }
    }

    suspend fun setMediaButtonAfterPlaybackOnly(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.MEDIA_BUTTON_AFTER_PLAYBACK] = enabled
        }
    }

    suspend fun setMediaButtonPosition(snapRight: Boolean, verticalFraction: Float) {
        dataStore.edit { prefs ->
            prefs[Keys.MEDIA_BUTTON_SNAP_RIGHT] = snapRight
            prefs[Keys.MEDIA_BUTTON_Y_FRACTION] = verticalFraction.coerceIn(0.12f, 0.85f)
        }
    }

    suspend fun updateSiteSettings(
        urlOrHost: String,
        transform: (SiteSettings) -> SiteSettings,
    ) {
        val host = normalizeSiteHost(urlOrHost)
        if (host.isEmpty()) return
        dataStore.edit { prefs ->
            val currentMap = parseSiteSettingsMap(prefs[Keys.SITE_SETTINGS_JSON]).toMutableMap()
            val existing = currentMap[host] ?: SiteSettings(host = host)
            currentMap[host] = transform(existing).copy(host = host)
            prefs[Keys.SITE_SETTINGS_JSON] = encodeSiteSettingsMap(currentMap)
        }
    }

    suspend fun resetSiteSettings(urlOrHost: String) {
        val host = normalizeSiteHost(urlOrHost)
        if (host.isEmpty()) return
        dataStore.edit { prefs ->
            val currentMap = parseSiteSettingsMap(prefs[Keys.SITE_SETTINGS_JSON]).toMutableMap()
            currentMap.remove(host)
            prefs[Keys.SITE_SETTINGS_JSON] = encodeSiteSettingsMap(currentMap)
        }
    }

    internal suspend fun restoreFromBackup(restored: PrivacyPreferences) {
        dataStore.edit { prefs ->
            prefs[Keys.SEARCH_ENGINE] = restored.searchEngine.id
            prefs[Keys.HTTPS_ONLY] = restored.httpsOnlyEnabled
            prefs[Keys.DOH_ENABLED] = restored.dohMode != DohMode.OFF
            prefs[Keys.DOH_MODE] = restored.dohMode.id
            prefs[Keys.DOH_PROVIDER] = restored.dohProvider.id
            prefs[Keys.DOH_CUSTOM_URL] = sanitizeDohUrl(restored.dohCustomUrl)
            prefs[Keys.DARK_READER] = restored.darkReaderEnabled
            prefs[Keys.SEARCH_SUGGESTIONS] = restored.searchSuggestionsEnabled
            prefs[Keys.PASSWORD_SAVING] = restored.passwordSavingEnabled
            prefs[Keys.MEDIA_BUTTON_ENABLED] = restored.mediaDownloadButtonEnabled
            prefs[Keys.MEDIA_BUTTON_AFTER_PLAYBACK] = restored.mediaButtonAfterPlaybackOnly
            prefs[Keys.AUTOPLAY_POLICY] = restored.autoplayPolicy.id
            prefs[Keys.BACKGROUND_PLAYBACK] = restored.backgroundPlaybackEnabled
            prefs[Keys.TEXT_SIZE_PERCENT] = restored.textSizePercent.coerceIn(75, 200)
            val currentSiteMap = parseSiteSettingsMap(prefs[Keys.SITE_SETTINGS_JSON]).toMutableMap()
            restored.siteSettingsByHost.forEach { (host, settings) ->
                val cleanHost = normalizeSiteHost(host)
                if (cleanHost.isNotEmpty()) {
                    currentSiteMap[cleanHost] = settings.copy(host = cleanHost)
                }
            }
            prefs[Keys.SITE_SETTINGS_JSON] = encodeSiteSettingsMap(currentSiteMap)
        }
    }

    companion object {
        internal fun parseSiteSettingsMap(rawJson: String?): Map<String, SiteSettings> {
            if (rawJson.isNullOrBlank()) return emptyMap()
            return runCatching {
                val root = JSONObject(rawJson)
                buildMap {
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        val host = keys.next()
                        val obj = root.optJSONObject(host) ?: continue
                        put(
                            host,
                            SiteSettings(
                                host = host,
                                camera = parsePerm(obj.optString("camera"), SitePermissionSetting.ASK),
                                microphone = parsePerm(obj.optString("microphone"), SitePermissionSetting.ASK),
                                location = parsePerm(obj.optString("location"), SitePermissionSetting.ASK),
                                notifications = parsePerm(obj.optString("notifications"), SitePermissionSetting.ASK),
                                popups = parsePerm(obj.optString("popups"), SitePermissionSetting.BLOCK),
                                desktopMode = if (obj.has("desktopMode") && !obj.isNull("desktopMode")) {
                                    obj.optBoolean("desktopMode")
                                } else {
                                    null
                                },
                                javascriptEnabled = obj.optBoolean("javascriptEnabled", true),
                                trackingProtection = parseEtp(obj.optString("trackingProtection")),
                                hideMediaDownloadButton = obj.optBoolean("hideMediaDownloadButton", false),
                                textSizePercent = if (obj.has("textSizePercent") && !obj.isNull("textSizePercent")) {
                                    obj.optInt("textSizePercent").coerceIn(75, 200)
                                } else {
                                    null
                                },
                            ),
                        )
                    }
                }
            }.getOrDefault(emptyMap())
        }

        internal fun encodeSiteSettingsMap(map: Map<String, SiteSettings>): String {
            val root = JSONObject()
            map.forEach { (host, s) ->
                val obj = JSONObject()
                    .put("camera", s.camera.name)
                    .put("microphone", s.microphone.name)
                    .put("location", s.location.name)
                    .put("notifications", s.notifications.name)
                    .put("popups", s.popups.name)
                    .put("javascriptEnabled", s.javascriptEnabled)
                    .put("trackingProtection", s.trackingProtection.name)
                    .put("hideMediaDownloadButton", s.hideMediaDownloadButton)
                if (s.desktopMode != null) {
                    obj.put("desktopMode", s.desktopMode)
                }
                if (s.textSizePercent != null) {
                    obj.put("textSizePercent", s.textSizePercent.coerceIn(75, 200))
                }
                root.put(host, obj)
            }
            return root.toString()
        }

        private fun parsePerm(value: String?, fallback: SitePermissionSetting): SitePermissionSetting {
            if (value.isNullOrBlank()) return fallback
            return runCatching { SitePermissionSetting.valueOf(value) }.getOrDefault(fallback)
        }

        private fun parseEtp(value: String?): SiteTrackingProtectionLevel {
            if (value.isNullOrBlank()) return SiteTrackingProtectionLevel.STRICT
            return runCatching { SiteTrackingProtectionLevel.valueOf(value) }
                .getOrDefault(SiteTrackingProtectionLevel.STRICT)
        }

        fun sanitizeDohUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val parsed = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return ""
            return if (parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank()) {
                trimmed
            } else {
                ""
            }
        }

        fun resolveEffectiveDohUri(provider: DohProvider, customUrl: String): String {
            return if (provider == DohProvider.CUSTOM) {
                sanitizeDohUrl(customUrl).ifEmpty { DohProvider.MULLVAD.uri }
            } else {
                provider.uri
            }
        }

        fun normalizeSiteHost(urlOrHost: String): String {
            val trimmed = urlOrHost.trim()
            if (trimmed.isEmpty()) return ""
            val parsedHost = runCatching { Uri.parse(trimmed).host }.getOrNull()
            return (parsedHost?.takeIf { it.isNotBlank() } ?: trimmed)
                .lowercase()
                .removePrefix("www.")
        }
    }
}
