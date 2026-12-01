package com.zaswix.browser.data

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

private val Context.bookmarksDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "zaswix_bookmarks_store",
)

data class BookmarkItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val folder: String = BookmarkRepository.DEFAULT_FOLDER,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Local Jetpack DataStore repository for bookmarks with offline JSON import and export.
 */
class BookmarkRepository(context: Context) {

    private val appContext = context.applicationContext
    private val dataStore = appContext.bookmarksDataStore

    private object Keys {
        val BOOKMARKS_JSON = stringPreferencesKey("bookmarks_json_v1")
    }

    val bookmarks: Flow<List<BookmarkItem>> = dataStore.data.map { prefs ->
        val raw = prefs[Keys.BOOKMARKS_JSON].orEmpty()
        if (raw.isBlank()) emptyList() else parseBookmarksJson(raw)
    }

    /**
     * Migrates legacy zaswix_bookmarks.json file into Jetpack DataStore once if present.
     */
    suspend fun migrateLegacyIfNeeded() = withContext(Dispatchers.IO) {
        val existingRaw = dataStore.data.first()[Keys.BOOKMARKS_JSON]
        if (!existingRaw.isNullOrBlank()) return@withContext

        val legacyFile = File(appContext.filesDir, "zaswix_bookmarks.json")
        if (!legacyFile.exists()) return@withContext

        val migrated = runCatching {
            val text = legacyFile.readText(StandardCharsets.UTF_8)
            parseBookmarksJson(text)
        }.getOrDefault(emptyList())

        if (migrated.isNotEmpty()) {
            saveBookmarks(migrated)
        }
        runCatching { legacyFile.delete() }
    }

    suspend fun toggleBookmark(
        title: String,
        url: String,
        folder: String = DEFAULT_FOLDER,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return@withContext false

        var added = false
        dataStore.edit { prefs ->
            val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
            val existing = current.firstOrNull { it.url.equals(cleanUrl, ignoreCase = true) }
            val next = if (existing != null) {
                added = false
                current.filterNot { it.id == existing.id }
            } else {
                added = true
                val normalizedFolder = folder.trim().ifEmpty { DEFAULT_FOLDER }
                val newItem = BookmarkItem(
                    title = title.trim().ifEmpty { cleanUrl },
                    url = cleanUrl,
                    folder = normalizedFolder,
                )
                listOf(newItem) + current
            }
            prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(next)
        }
        added
    }

    suspend fun removeBookmark(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
            val next = current.filterNot { it.id == id }
            prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(next)
        }
    }

    suspend fun exportToUri(destinationUri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val current = bookmarks.first()
            val payload = serializeBookmarksJson(current, prettyPrint = true)
            appContext.contentResolver.openOutputStream(destinationUri)?.use { stream ->
                stream.write(payload.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
            } ?: error("Unable to open export file for writing")
            current.size
        }
    }

    suspend fun importFromUri(sourceUri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val rawText = appContext.contentResolver.openInputStream(sourceUri)?.use { stream ->
                stream.bufferedReader(StandardCharsets.UTF_8).readText()
            } ?: error("Unable to read selected JSON file")

            val parsed = parseBookmarksJsonStrict(rawText)
            var importedCount = 0

            dataStore.edit { prefs ->
                val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
                val existingUrls = current.mapTo(HashSet()) { it.url.lowercase() }
                val additions = buildList {
                    for (candidate in parsed) {
                        val key = candidate.url.lowercase()
                        if (existingUrls.add(key)) {
                            add(candidate)
                        }
                    }
                }
                importedCount = additions.size
                if (additions.isNotEmpty()) {
                    val merged = additions + current
                    prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(merged)
                }
            }
            importedCount
        }
    }

    private suspend fun saveBookmarks(items: List<BookmarkItem>) {
        dataStore.edit { prefs ->
            prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(items)
        }
    }

    companion object {
        const val DEFAULT_FOLDER = "Bookmarks"
        const val DEFAULT_EXPORT_FILENAME = "zaswix-bookmarks.json"

        fun serializeBookmarksJson(
            items: List<BookmarkItem>,
            prettyPrint: Boolean = false,
        ): String {
            val array = JSONArray()
            items.forEach { item ->
                array.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("title", item.title)
                        .put("url", item.url)
                        .put("folder", item.folder.ifBlank { DEFAULT_FOLDER })
                        .put("createdAt", item.createdAt),
                )
            }
            val root = JSONObject()
                .put("version", 1)
                .put("exportedAt", System.currentTimeMillis())
                .put("bookmarks", array)
            return if (prettyPrint) root.toString(2) else root.toString()
        }

        fun parseBookmarksJson(rawJson: String): List<BookmarkItem> {
            return runCatching { parseBookmarksJsonStrict(rawJson) }.getOrDefault(emptyList())
        }

        fun parseBookmarksJsonStrict(rawJson: String): List<BookmarkItem> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return emptyList()

            val array: JSONArray = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("bookmarks")
                        ?: error("Missing bookmarks array in JSON object")
                }
                else -> error("Unsupported JSON format")
            }

            return buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    if (url.isEmpty()) continue
                    val title = obj.optString("title").trim().ifEmpty { url }
                    val folder = obj.optString("folder").trim().ifEmpty { DEFAULT_FOLDER }
                    val id = obj.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
                    val createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    add(
                        BookmarkItem(
                            id = id,
                            title = title,
                            url = url,
                            folder = folder,
                            createdAt = createdAt,
                        ),
                    )
                }
            }
        }
    }
}
