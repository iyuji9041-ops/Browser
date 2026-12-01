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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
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

data class BookmarkHtmlImportResult(
    val imported: Int,
    val skipped: Int,
)

/**
 * Local Jetpack DataStore repository for bookmarks with offline JSON ("Zaswix backup")
 * and Netscape HTML import and export.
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

    suspend fun exportHtmlToUri(destinationUri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val current = bookmarks.first()
            val payload = serializeBookmarksNetscapeHtml(current)
            appContext.contentResolver.openOutputStream(destinationUri)?.use { stream ->
                stream.write(payload.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
            } ?: error("Unable to open HTML export file for writing")
            current.size
        }
    }

    suspend fun importFromUri(sourceUri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val rawText = readUriTextCapped(sourceUri, MAX_IMPORT_FILE_BYTES)
            val parsed = parseBookmarksJsonStrict(rawText)
            var importedCount = 0

            dataStore.edit { prefs ->
                val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
                val existingUrls = current.mapTo(HashSet()) { normalizeBookmarkUrl(it.url) }
                val additions = buildList {
                    for (candidate in parsed) {
                        val key = normalizeBookmarkUrl(candidate.url)
                        if (key.isNotEmpty() && existingUrls.add(key)) {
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

    suspend fun importHtmlFromUri(sourceUri: Uri): Result<BookmarkHtmlImportResult> = withContext(Dispatchers.IO) {
        runCatching {
            val rawHtml = readUriTextCapped(sourceUri, MAX_IMPORT_FILE_BYTES)
            val parsed = parseBookmarksNetscapeHtml(rawHtml)

            var importedCount = 0
            var skippedCount = parsed.skippedCount

            dataStore.edit { prefs ->
                val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
                val existingUrls = current.mapTo(HashSet()) { normalizeBookmarkUrl(it.url) }
                val additions = buildList {
                    for (candidate in parsed.items) {
                        val key = normalizeBookmarkUrl(candidate.url)
                        if (key.isEmpty() || !existingUrls.add(key)) {
                            skippedCount++
                        } else {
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
            BookmarkHtmlImportResult(imported = importedCount, skipped = skippedCount)
        }
    }

    suspend fun snapshotBookmarks(): List<BookmarkItem> = withContext(Dispatchers.IO) {
        val raw = dataStore.data.first()[Keys.BOOKMARKS_JSON].orEmpty()
        if (raw.isBlank()) emptyList() else parseBookmarksJson(raw)
    }

    suspend fun mergeBookmarks(candidates: List<BookmarkItem>): Int = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext 0
        var importedCount = 0
        dataStore.edit { prefs ->
            val current = parseBookmarksJson(prefs[Keys.BOOKMARKS_JSON].orEmpty())
            val existingUrls = current.mapTo(HashSet()) { normalizeBookmarkUrl(it.url) }
            val additions = buildList {
                for (candidate in candidates) {
                    val key = normalizeBookmarkUrl(candidate.url)
                    if (key.isNotEmpty() && existingUrls.add(key)) {
                        add(candidate)
                    }
                }
            }
            importedCount = additions.size
            if (additions.isNotEmpty()) {
                prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(additions + current)
            }
        }
        importedCount
    }

    private fun readUriTextCapped(sourceUri: Uri, maxBytes: Long): String {
        val reportedSize = runCatching {
            appContext.contentResolver.openAssetFileDescriptor(sourceUri, "r")?.use { it.length }
        }.getOrNull() ?: -1L
        if (reportedSize > maxBytes) {
            throw FileTooLargeException("File exceeds ${maxBytes / (1024 * 1024)} MB limit")
        }

        return appContext.contentResolver.openInputStream(sourceUri)?.use { stream ->
            readStreamUtf8Capped(stream, maxBytes)
        } ?: error("Unable to read selected bookmark file")
    }

    private suspend fun saveBookmarks(items: List<BookmarkItem>) {
        dataStore.edit { prefs ->
            prefs[Keys.BOOKMARKS_JSON] = serializeBookmarksJson(items)
        }
    }

    class FileTooLargeException(message: String) : IllegalArgumentException(message)

    internal data class ParsedNetscapeHtml(
        val items: List<BookmarkItem>,
        val skippedCount: Int,
    )

    companion object {
        const val DEFAULT_FOLDER = "Bookmarks"
        const val DEFAULT_EXPORT_FILENAME = "zaswix-bookmarks.json"
        const val DEFAULT_HTML_EXPORT_FILENAME = "zaswix-bookmarks.html"
        internal const val MAX_IMPORT_FILE_BYTES = 20L * 1024L * 1024L

        fun readStreamUtf8Capped(stream: InputStream, maxBytes: Long): String {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw FileTooLargeException("Bookmark file exceeds 20 MB limit")
                }
                out.write(buffer, 0, read)
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        fun escapeHtml(text: String): String {
            if (text.isEmpty()) return ""
            val sb = StringBuilder(text.length + 16)
            for (ch in text) {
                when (ch) {
                    '&' -> sb.append("&amp;")
                    '<' -> sb.append("&lt;")
                    '>' -> sb.append("&gt;")
                    '"' -> sb.append("&quot;")
                    '\'' -> sb.append("&#39;")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun unescapeHtml(text: String): String {
            if (!text.contains('&')) return text
            val entityRegex = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
            return entityRegex.replace(text) { match ->
                val token = match.groupValues[1]
                when {
                    token.equals("amp", ignoreCase = true) -> "&"
                    token.equals("lt", ignoreCase = true) -> "<"
                    token.equals("gt", ignoreCase = true) -> ">"
                    token.equals("quot", ignoreCase = true) -> "\""
                    token.equals("apos", ignoreCase = true) -> "'"
                    token.equals("nbsp", ignoreCase = true) -> " "
                    token.startsWith("#x", ignoreCase = true) -> {
                        val code = token.substring(2).toIntOrNull(16)
                        if (code != null && code in 1..0x10FFFF) {
                            String(Character.toChars(code))
                        } else {
                            match.value
                        }
                    }
                    token.startsWith("#") -> {
                        val code = token.substring(1).toIntOrNull()
                        if (code != null && code in 1..0x10FFFF) {
                            String(Character.toChars(code))
                        } else {
                            match.value
                        }
                    }
                    else -> match.value
                }
            }
        }

        fun isDisallowedBookmarkUrl(rawUrl: String): Boolean {
            val cleaned = rawUrl.trim().replace(Regex("[\\u0000-\\u0020]"), "")
            if (cleaned.isEmpty()) return true
            val lower = cleaned.lowercase()
            return lower.startsWith("javascript:") || lower.startsWith("data:")
        }

        /**
         * Normalizes a bookmark URL so duplicates differing only in host casing, default port,
         * or a trailing slash on the root path are recognized reliably during merge imports.
         */
        fun normalizeBookmarkUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            return runCatching {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase() ?: return@runCatching trimmed.lowercase()
                val host = uri.rawAuthority?.lowercase()
                val port = uri.port
                val normalizedAuthority = if (host != null &&
                    ((scheme == "http" && port == 80) || (scheme == "https" && port == 443))
                ) {
                    host.substringBeforeLast(":$port")
                } else {
                    host
                }
                val rawPath = uri.rawPath.orEmpty()
                val normalizedPath = when {
                    rawPath == "/" && uri.rawQuery == null && uri.rawFragment == null -> ""
                    else -> rawPath
                }
                buildString {
                    append(scheme)
                    append(":")
                    if (normalizedAuthority != null) {
                        append("//")
                        append(normalizedAuthority)
                    }
                    append(normalizedPath)
                    uri.rawQuery?.let { append("?").append(it) }
                    uri.rawFragment?.let { append("#").append(it) }
                }
            }.getOrElse { trimmed.lowercase().trimEnd('/') }
        }

        fun serializeBookmarksNetscapeHtml(items: List<BookmarkItem>): String {
            val sb = StringBuilder()
            sb.append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n")
            sb.append("<!-- This is an automatically generated file.\n")
            sb.append("     It will be read and overwritten.\n")
            sb.append("     DO NOT EDIT! -->\n")
            sb.append("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
            sb.append("<TITLE>Bookmarks</TITLE>\n")
            sb.append("<H1>Bookmarks</H1>\n")
            sb.append("<DL><p>\n")

            val rootItems = mutableListOf<BookmarkItem>()
            val folders = linkedMapOf<String, MutableList<BookmarkItem>>()
            items.forEach { item ->
                val folder = item.folder.trim()
                if (folder.isEmpty() || folder.equals(DEFAULT_FOLDER, ignoreCase = true)) {
                    rootItems.add(item)
                } else {
                    folders.getOrPut(folder) { mutableListOf() }.add(item)
                }
            }

            fun appendBookmarkLine(indent: String, item: BookmarkItem) {
                val addDateSeconds = (item.createdAt / 1000L).coerceAtLeast(0L)
                val safeHref = escapeHtml(item.url)
                val safeTitle = escapeHtml(item.title.ifBlank { item.url })
                sb.append(indent)
                    .append("<DT><A HREF=\"")
                    .append(safeHref)
                    .append("\" ADD_DATE=\"")
                    .append(addDateSeconds)
                    .append("\">")
                    .append(safeTitle)
                    .append("</A>\n")
            }

            folders.forEach { (folderName, folderItems) ->
                val newestSec = ((folderItems.maxOfOrNull { it.createdAt } ?: System.currentTimeMillis()) / 1000L)
                    .coerceAtLeast(0L)
                sb.append("    <DT><H3 ADD_DATE=\"")
                    .append(newestSec)
                    .append("\" LAST_MODIFIED=\"")
                    .append(newestSec)
                    .append("\">")
                    .append(escapeHtml(folderName))
                    .append("</H3>\n")
                sb.append("    <DL><p>\n")
                folderItems.forEach { appendBookmarkLine("        ", it) }
                sb.append("    </DL><p>\n")
            }

            rootItems.forEach { appendBookmarkLine("    ", it) }
            sb.append("</DL><p>\n")
            return sb.toString()
        }

        /**
         * Fault-tolerant scanner for Netscape Bookmark HTML files: tolerates unclosed <p>/<DT> tags,
         * unescaped entities, and malformed nesting without throwing, while preserving folder names
         * and rejecting javascript:/data: URLs.
         */
        internal fun parseBookmarksNetscapeHtml(rawHtml: String): ParsedNetscapeHtml {
            if (rawHtml.isBlank()) return ParsedNetscapeHtml(emptyList(), 0)

            // Linear tag scanner (respecting quoted attributes so '>' inside data: URLs never
            // splits a tag prematurely) and closing unclosed <H3>/<A> tags gracefully.
            val tagRegex = Regex("(?is)<(/?)(dl|h3|a)\\b((?:[^\"'>]|\"[^\"]*\"|'[^']*')*)>")
            val hrefRegex = Regex("(?is)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
            val addDateRegex = Regex("(?is)\\badd_date\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
            val stripTagsRegex = Regex("<[^>]+>")

            val folderStack = ArrayDeque<String>()
            var pendingFolder: String? = null
            var rootDlSeen = false
            var openH3Start = -1
            var openAnchorAttrs: String? = null
            var openAnchorTextStart = -1
            val items = mutableListOf<BookmarkItem>()
            var skipped = 0

            fun finalizeOpenH3(endOffset: Int) {
                if (openH3Start in 0..endOffset) {
                    val titleText = unescapeHtml(
                        rawHtml.substring(openH3Start, endOffset).replace(stripTagsRegex, "").trim(),
                    )
                    if (titleText.isNotEmpty()) {
                        pendingFolder = titleText
                    }
                }
                openH3Start = -1
            }

            fun finalizeOpenAnchor(endOffset: Int) {
                val attrs = openAnchorAttrs ?: return
                openAnchorAttrs = null
                val innerRaw = if (openAnchorTextStart in 0..endOffset) {
                    rawHtml.substring(openAnchorTextStart, endOffset)
                } else {
                    ""
                }
                openAnchorTextStart = -1

                val hrefMatch = hrefRegex.find(attrs)
                val rawHref = hrefMatch?.let { m ->
                    m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
                }.orEmpty()
                val decodedUrl = unescapeHtml(rawHref).trim()
                if (isDisallowedBookmarkUrl(decodedUrl)) {
                    skipped++
                    return
                }

                val rawTitle = unescapeHtml(innerRaw.replace(stripTagsRegex, "").trim())
                val addDateRaw = addDateRegex.find(attrs)?.let { m ->
                    m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
                }?.toLongOrNull()
                val createdAt = when {
                    addDateRaw == null || addDateRaw <= 0L -> System.currentTimeMillis()
                    addDateRaw < 10_000_000_000L -> addDateRaw * 1000L
                    else -> addDateRaw
                }
                val folder = folderStack.lastOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_FOLDER
                items.add(
                    BookmarkItem(
                        title = rawTitle.ifBlank { decodedUrl },
                        url = decodedUrl,
                        folder = folder,
                        createdAt = createdAt,
                    ),
                )
            }

            for (match in tagRegex.findAll(rawHtml)) {
                val isClosing = match.groupValues[1] == "/"
                val tag = match.groupValues[2].lowercase()
                val attrs = match.groupValues[3]
                val tagStart = match.range.first
                val contentStart = match.range.last + 1

                when (tag) {
                    "dl" -> {
                        finalizeOpenH3(tagStart)
                        finalizeOpenAnchor(tagStart)
                        if (!isClosing) {
                            if (!rootDlSeen) {
                                rootDlSeen = true
                                folderStack.addLast(DEFAULT_FOLDER)
                            } else {
                                val nextFolder = pendingFolder?.takeIf { it.isNotBlank() }
                                    ?: folderStack.lastOrNull()
                                    ?: DEFAULT_FOLDER
                                folderStack.addLast(nextFolder)
                            }
                            pendingFolder = null
                        } else if (folderStack.isNotEmpty()) {
                            folderStack.removeLast()
                            pendingFolder = null
                        }
                    }

                    "h3" -> {
                        finalizeOpenAnchor(tagStart)
                        if (!isClosing) {
                            finalizeOpenH3(tagStart)
                            openH3Start = contentStart
                        } else {
                            finalizeOpenH3(tagStart)
                        }
                    }

                    "a" -> {
                        finalizeOpenH3(tagStart)
                        if (!isClosing) {
                            finalizeOpenAnchor(tagStart)
                            openAnchorAttrs = attrs
                            openAnchorTextStart = contentStart
                        } else {
                            finalizeOpenAnchor(tagStart)
                        }
                    }
                }
            }
            finalizeOpenH3(rawHtml.length)
            finalizeOpenAnchor(rawHtml.length)
            return ParsedNetscapeHtml(items = items, skippedCount = skipped)
        }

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
