package com.zaswix.browser.engine

import com.zaswix.browser.data.BookmarkItem
import com.zaswix.browser.data.HistoryEntry
import com.zaswix.browser.model.OmniboxInputParser
import com.zaswix.browser.model.SearchEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

enum class SuggestionKind {
    BOOKMARK,
    HISTORY,
    WEB_SEARCH,
}

data class OmniboxSuggestion(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val actionValue: String,
    val insertText: String,
    val kind: SuggestionKind,
)

/**
 * Fetches free OpenSearch autocomplete suggestions from the selected SearchEngine
 * and combines them with local Bookmark and History matches.
 */
object SearchSuggestionProvider {

    private const val MAX_LOCAL_SUGGESTIONS = 3
    private const val MAX_REMOTE_SUGGESTIONS = 6
    private const val TIMEOUT_MS = 2_500

    fun buildLocalSuggestions(
        query: String,
        bookmarks: List<BookmarkItem>,
        history: List<HistoryEntry>,
    ): List<OmniboxSuggestion> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()

        val seenUrls = HashSet<String>()
        val results = ArrayList<OmniboxSuggestion>(MAX_LOCAL_SUGGESTIONS)

        for (bookmark in bookmarks) {
            if (results.size >= MAX_LOCAL_SUGGESTIONS) break
            if (bookmark.title.contains(clean, ignoreCase = true) ||
                bookmark.url.contains(clean, ignoreCase = true)
            ) {
                if (seenUrls.add(bookmark.url.lowercase())) {
                    results.add(
                        OmniboxSuggestion(
                            id = "bm_${bookmark.id}",
                            title = bookmark.title,
                            subtitle = OmniboxInputParser.extractDisplayHost(bookmark.url)
                                .ifEmpty { bookmark.url },
                            actionValue = bookmark.url,
                            insertText = bookmark.url,
                            kind = SuggestionKind.BOOKMARK,
                        ),
                    )
                }
            }
        }

        for (entry in history) {
            if (results.size >= MAX_LOCAL_SUGGESTIONS) break
            if (entry.title.contains(clean, ignoreCase = true) ||
                entry.url.contains(clean, ignoreCase = true)
            ) {
                if (seenUrls.add(entry.url.lowercase())) {
                    results.add(
                        OmniboxSuggestion(
                            id = "hist_${entry.id}",
                            title = entry.title,
                            subtitle = OmniboxInputParser.extractDisplayHost(entry.url)
                                .ifEmpty { entry.url },
                            actionValue = entry.url,
                            insertText = entry.url,
                            kind = SuggestionKind.HISTORY,
                        ),
                    )
                }
            }
        }

        return results
    }

    suspend fun fetchRemoteSuggestions(
        query: String,
        searchEngine: SearchEngine,
    ): List<OmniboxSuggestion> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.length < 2 || OmniboxInputParser.isLikelyUrl(clean)) {
            return@withContext emptyList()
        }

        val endpoint = searchEngine.buildSuggestUrl(clean)
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile; rv:136.0) Gecko/136.0 Firefox/136.0")
            }

            if (connection.responseCode !in 200..299) {
                return@withContext emptyList()
            }

            val body = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val phrases = parseOpenSearchJson(body)
            phrases.distinctBy { it.lowercase() }
                .filterNot { it.equals(clean, ignoreCase = true) }
                .take(MAX_REMOTE_SUGGESTIONS)
                .mapIndexed { index, suggestion ->
                    OmniboxSuggestion(
                        id = "web_${index}_${suggestion.hashCode()}",
                        title = suggestion,
                        subtitle = null,
                        actionValue = suggestion,
                        insertText = suggestion,
                        kind = SuggestionKind.WEB_SEARCH,
                    )
                }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            connection?.disconnect()
        }
    }

    fun parseOpenSearchJson(rawJson: String): List<String> {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("[")) return emptyList()

        return runCatching {
            val root = JSONArray(trimmed)
            if (root.length() == 0) return emptyList()

            // Standard OpenSearch format: ["query", ["suggestion1", "suggestion2", ...]]
            val second = root.optJSONArray(1)
            if (second != null) {
                buildList {
                    for (i in 0 until second.length()) {
                        val phrase = second.optString(i).trim()
                        if (phrase.isNotEmpty()) add(phrase)
                    }
                }
            } else {
                // Fallback object array format: [{"phrase": "suggestion1"}, ...]
                buildList {
                    for (i in 0 until root.length()) {
                        val obj = root.optJSONObject(i) ?: continue
                        val phrase = obj.optString("phrase").trim()
                        if (phrase.isNotEmpty()) add(phrase)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
