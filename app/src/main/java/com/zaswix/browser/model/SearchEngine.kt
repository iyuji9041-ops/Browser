package com.zaswix.browser.model

import android.net.Uri
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

enum class SearchEngine(
    val id: String,
    val displayName: String,
    val hostLabel: String,
    val searchUrlTemplate: String,
    val suggestUrlTemplate: String,
) {
    DUCKDUCKGO(
        id = "duckduckgo",
        displayName = "DuckDuckGo",
        hostLabel = "duckduckgo.com",
        searchUrlTemplate = "https://duckduckgo.com/?q=%s&kae=d",
        suggestUrlTemplate = "https://duckduckgo.com/ac/?q=%s&type=list",
    ),
    BRAVE(
        id = "brave",
        displayName = "Brave Search",
        hostLabel = "search.brave.com",
        searchUrlTemplate = "https://search.brave.com/search?q=%s",
        suggestUrlTemplate = "https://search.brave.com/api/suggest?q=%s",
    ),
    STARTPAGE(
        id = "startpage",
        displayName = "Startpage",
        hostLabel = "startpage.com",
        searchUrlTemplate = "https://www.startpage.com/do/dsearch?query=%s",
        suggestUrlTemplate = "https://www.startpage.com/osuggestions?q=%s",
    ),
    GOOGLE(
        id = "google",
        displayName = "Google",
        hostLabel = "google.com",
        searchUrlTemplate = "https://www.google.com/search?q=%s",
        suggestUrlTemplate = "https://suggestqueries.google.com/complete/search?client=firefox&q=%s",
    );

    fun buildSearchUrl(query: String): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return searchUrlTemplate.replace("%s", encoded)
    }

    fun buildSuggestUrl(query: String): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return suggestUrlTemplate.replace("%s", encoded)
    }

    companion object {
        fun fromId(id: String?): SearchEngine {
            return entries.firstOrNull { it.id == id } ?: DUCKDUCKGO
        }
    }
}

object OmniboxInputParser {
    const val BLANK_URL = "about:blank"
    private const val VIEW_SOURCE_PREFIX = "view-source:"

    private val EXPLICIT_SCHEME_REGEX = Regex(
        pattern = "^(https?|about|view-source|file|data|javascript):.*",
        option = RegexOption.IGNORE_CASE,
    )

    private val IPV4_REGEX = Regex(
        pattern = "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)(:\\d{1,5})?(/.*)?$",
    )

    private val LOCALHOST_REGEX = Regex(
        pattern = "^localhost(:\\d{1,5})?(/.*)?$",
        option = RegexOption.IGNORE_CASE,
    )

    private val DOMAIN_REGEX = Regex(
        pattern = "^([a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,63}(:\\d{1,5})?([/?#].*)?$",
    )

    fun resolveInput(rawInput: String, searchEngine: SearchEngine): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return BLANK_URL

        if (EXPLICIT_SCHEME_REGEX.matches(trimmed)) {
            return trimmed
        }

        if (!trimmed.contains(" ") && isLikelyUrl(trimmed)) {
            return "https://$trimmed"
        }

        return searchEngine.buildSearchUrl(trimmed)
    }

    fun isLikelyUrl(input: String): Boolean {
        val candidate = input.trim()
        if (candidate.isEmpty() || candidate.any { it.isWhitespace() }) return false
        return EXPLICIT_SCHEME_REGEX.matches(candidate) ||
            LOCALHOST_REGEX.matches(candidate) ||
            IPV4_REGEX.matches(candidate) ||
            DOMAIN_REGEX.matches(candidate)
    }

    fun isViewSourceUrl(url: String): Boolean {
        return url.startsWith(VIEW_SOURCE_PREFIX, ignoreCase = true)
    }

    fun stripViewSourcePrefix(url: String): String {
        var cleaned = url.trim()
        while (cleaned.startsWith(VIEW_SOURCE_PREFIX, ignoreCase = true)) {
            cleaned = cleaned.substring(VIEW_SOURCE_PREFIX.length)
        }
        return cleaned
    }

    fun toggleViewSourceUrl(currentUrl: String): Pair<String, Boolean>? {
        val trimmed = currentUrl.trim()
        if (trimmed.isEmpty() || trimmed.equals(BLANK_URL, ignoreCase = true)) {
            return null
        }
        return if (isViewSourceUrl(trimmed)) {
            val cleanTarget = stripViewSourcePrefix(trimmed)
            if (cleanTarget.isEmpty()) null else cleanTarget to false
        } else {
            val cleanBase = stripViewSourcePrefix(trimmed)
            if (cleanBase.isEmpty()) null else "$VIEW_SOURCE_PREFIX$cleanBase" to true
        }
    }

    fun extractDisplayHost(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.equals(BLANK_URL, ignoreCase = true)) {
            return ""
        }
        val isSource = isViewSourceUrl(trimmed)
        val innerUrl = if (isSource) stripViewSourcePrefix(trimmed) else trimmed
        val host = runCatching { Uri.parse(innerUrl).host }.getOrNull()
            ?.removePrefix("www.")
            ?.takeIf { it.isNotBlank() }
            ?: innerUrl

        return if (isSource) "source://$host" else host
    }

    fun isSecureUrl(url: String): Boolean {
        val inner = stripViewSourcePrefix(url)
        return inner.startsWith("https://", ignoreCase = true)
    }
}
