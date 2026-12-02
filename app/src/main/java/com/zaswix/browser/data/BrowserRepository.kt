package com.zaswix.browser.data

import android.content.Context
import androidx.core.util.AtomicFile
import com.zaswix.browser.engine.DownloadForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

data class HistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val visitedAt: Long = System.currentTimeMillis(),
)

enum class DownloadStatus {
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class DownloadRecord(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val url: String,
    val mimeType: String,
    val contentUri: String = "",
    // Local staging file path retained across pauses and app restarts for HTTP Range resume.
    val tempFilePath: String = "",
    val userAgent: String = "",
    val referer: String = "",
    // Validators from initial response so resume sends If-Range and restarts if the file changed.
    val etag: String = "",
    val lastModified: String = "",
    val systemDownloadId: Long = -1L,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val status: DownloadStatus = DownloadStatus.DOWNLOADING,
    val errorMessage: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    // Marks ephemeral in-memory private-tab downloads so UI can label them and storage never persists them.
    val isPrivate: Boolean = false,
    // Optional public Downloads subfolder (e.g. "Zaswix" for detected media -> Downloads/Zaswix).
    val relativeSubdir: String = "",
    // Empty for direct HTTP files, or "hls" / "dash" / "ytdlp" for segmented/extracted streams.
    val streamType: String = "",
    // Optional yt-dlp format selector and audio extraction target (e.g. "m4a", "mp3").
    val formatSelector: String = "",
    val audioFormat: String = "",
    // Optional explicit 0..100 progress reported when totalBytes is unknown (e.g. yt-dlp).
    val progressPercent: Int = -1,
)

/**
 * Zero-bloat local atomic file storage for browsing History and Download records.
 */
class BrowserRepository internal constructor(
    private val filesDir: File,
    private val isActiveDownload: (String) -> Boolean = { DownloadForegroundService.isDownloadActive(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        filesDir = context.applicationContext.filesDir,
    )

    private val historyFile = AtomicFile(File(filesDir, "zaswix_history.json"))
    private val downloadsFile = AtomicFile(File(filesDir, "zaswix_downloads.json"))

    private val mutex = Mutex()

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _downloads = MutableStateFlow<List<DownloadRecord>>(emptyList())
    val downloads: StateFlow<List<DownloadRecord>> = _downloads.asStateFlow()

    private var lastDownloadsPersistMs: Long = 0L
    private var downloadsDirty: Boolean = false

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            _history.value = readHistoryLocked()
            val (loadedDownloads, normalizedAny) = readDownloadsLocked()
            _downloads.value = loadedDownloads
            if (normalizedAny) {
                writeDownloadsLocked(loadedDownloads)
                lastDownloadsPersistMs = clockMs()
                downloadsDirty = false
            }
        }
    }

    suspend fun recordHistory(title: String, url: String) = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() ||
            cleanUrl.equals("about:blank", ignoreCase = true) ||
            cleanUrl.startsWith("view-source:", ignoreCase = true)
        ) {
            return@withContext
        }

        mutex.withLock {
            val current = _history.value
            val resolvedTitle = title.trim().ifEmpty { cleanUrl }
            val latest = current.firstOrNull()
            val next = if (latest != null && latest.url.equals(cleanUrl, ignoreCase = true)) {
                val updatedLatest = latest.copy(
                    title = if (resolvedTitle != cleanUrl) resolvedTitle else latest.title,
                    visitedAt = System.currentTimeMillis(),
                )
                listOf(updatedLatest) + current.drop(1)
            } else {
                val deduped = current.filterNot { it.url.equals(cleanUrl, ignoreCase = true) }
                (listOf(HistoryEntry(title = resolvedTitle, url = cleanUrl)) + deduped).take(MAX_HISTORY_ENTRIES)
            }
            _history.value = next
            writeHistoryLocked(next)
        }
    }

    suspend fun updateLatestHistoryTitle(url: String, title: String) = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return@withContext
        mutex.withLock {
            val current = _history.value
            val index = current.indexOfFirst { it.url.equals(url, ignoreCase = true) }
            if (index == -1) return@withLock
            if (current[index].title == cleanTitle) return@withLock
            val mutable = current.toMutableList()
            mutable[index] = mutable[index].copy(title = cleanTitle)
            _history.value = mutable
            writeHistoryLocked(mutable)
        }
    }

    suspend fun removeHistoryEntry(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = _history.value.filterNot { it.id == id }
            _history.value = next
            writeHistoryLocked(next)
        }
    }

    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        mutex.withLock {
            _history.value = emptyList()
            writeHistoryLocked(emptyList())
        }
    }

    fun getVisitedFlags(urls: Array<String>): BooleanArray {
        if (urls.isEmpty()) return BooleanArray(0)
        val visitedSet = _history.value.mapTo(HashSet()) { it.url }
        return BooleanArray(urls.size) { index ->
            visitedSet.contains(urls[index])
        }
    }

    suspend fun upsertDownload(
        record: DownloadRecord,
        persistImmediately: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        // Defense-in-depth: private-tab downloads must remain ephemeral in memory and never hit disk history.
        if (record.isPrivate) return@withContext
        mutex.withLock {
            val current = _downloads.value
            val index = current.indexOfFirst { it.id == record.id }
            val existing = if (index >= 0) current[index] else null
            val next = if (index >= 0) {
                current.toMutableList().apply { set(index, record) }
            } else {
                (listOf(record) + current).take(MAX_DOWNLOAD_ENTRIES)
            }
            // Publish immediately to the in-memory StateFlow so UI progress remains smooth.
            _downloads.value = next

            val now = clockMs()
            val stateChanged = existing == null ||
                existing.status != record.status ||
                record.status != DownloadStatus.DOWNLOADING ||
                existing.tempFilePath != record.tempFilePath ||
                existing.etag != record.etag ||
                existing.lastModified != record.lastModified ||
                existing.totalBytes != record.totalBytes
            // Throttle JSON writes during active byte streaming (at most once per 2s) unless
            // lifecycle state changed or an explicit flush was requested.
            if (persistImmediately || stateChanged || (now - lastDownloadsPersistMs >= DOWNLOAD_PERSIST_INTERVAL_MS)) {
                writeDownloadsLocked(next)
                lastDownloadsPersistMs = now
                downloadsDirty = false
            } else {
                downloadsDirty = true
            }
        }
    }

    /**
     * Flushes any pending throttled download progress updates to disk (used on pause, cancel, and onDestroy).
     */
    suspend fun flushDownloads() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!downloadsDirty) return@withLock
            writeDownloadsLocked(_downloads.value)
            lastDownloadsPersistMs = clockMs()
            downloadsDirty = false
        }
    }

    suspend fun updateSystemDownload(
        systemDownloadId: Long,
        status: DownloadStatus,
        bytesDownloaded: Long,
        totalBytes: Long,
        contentUri: String,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _downloads.value
            val index = current.indexOfFirst { it.systemDownloadId == systemDownloadId }
            if (index == -1) return@withLock
            val existing = current[index]
            val updated = existing.copy(
                status = status,
                bytesDownloaded = bytesDownloaded.coerceAtLeast(existing.bytesDownloaded),
                totalBytes = if (totalBytes > 0L) totalBytes else existing.totalBytes,
                contentUri = contentUri.ifBlank { existing.contentUri },
            )
            val mutable = current.toMutableList()
            mutable[index] = updated
            _downloads.value = mutable
            writeDownloadsLocked(mutable)
            lastDownloadsPersistMs = clockMs()
            downloadsDirty = false
        }
    }

    suspend fun removeDownload(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = _downloads.value.filterNot { it.id == id }
            _downloads.value = next
            writeDownloadsLocked(next)
            lastDownloadsPersistMs = clockMs()
            downloadsDirty = false
        }
    }

    suspend fun clearDownloads() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val activeOnly = _downloads.value.filter {
                it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PAUSED
            }
            _downloads.value = activeOnly
            writeDownloadsLocked(activeOnly)
            lastDownloadsPersistMs = clockMs()
            downloadsDirty = false
        }
    }

    private fun readHistoryLocked(): List<HistoryEntry> {
        val raw = readJsonArray(historyFile) ?: return emptyList()
        return buildList {
            for (i in 0 until raw.length()) {
                val obj = raw.optJSONObject(i) ?: continue
                val url = obj.optString("url")
                if (url.isBlank()) continue
                add(
                    HistoryEntry(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        title = obj.optString("title").ifBlank { url },
                        url = url,
                        visitedAt = obj.optLong("visitedAt", System.currentTimeMillis()),
                    ),
                )
            }
        }
    }

    private fun writeHistoryLocked(items: List<HistoryEntry>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("visitedAt", item.visitedAt),
            )
        }
        writeJsonArray(historyFile, array)
    }

    private fun readDownloadsLocked(): Pair<List<DownloadRecord>, Boolean> {
        val raw = readJsonArray(downloadsFile) ?: return emptyList<DownloadRecord>() to false
        var normalizedAny = false
        val records = buildList {
            for (i in 0 until raw.length()) {
                val obj = raw.optJSONObject(i) ?: continue
                val url = obj.optString("url")
                if (url.isBlank()) continue
                val id = obj.optString("id").ifBlank { UUID.randomUUID().toString() }
                val statusName = obj.optString("status", DownloadStatus.COMPLETED.name)
                val parsedStatus = runCatching { DownloadStatus.valueOf(statusName) }
                    .getOrDefault(DownloadStatus.FAILED)
                val systemId = obj.optLong("systemDownloadId", -1L)
                val tempPath = obj.optString("tempFilePath")
                val tempTarget = tempPath.takeIf { it.isNotBlank() }?.let { File(it) }
                val hasPartialFile = tempTarget?.exists() == true
                val bytesOnDisk = when {
                    tempTarget != null && tempTarget.isDirectory ->
                        tempTarget.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    hasPartialFile -> tempTarget?.length() ?: 0L
                    else -> obj.optLong("bytesDownloaded", 0L)
                }
                // Any in-app record still marked DOWNLOADING on app start without an active job
                // was interrupted by process death/crash and must be reset to PAUSED so it can resume.
                val normalizedStatus = if (parsedStatus == DownloadStatus.DOWNLOADING &&
                    systemId < 0L &&
                    !isActiveDownload(id)
                ) {
                    normalizedAny = true
                    DownloadStatus.PAUSED
                } else {
                    parsedStatus
                }
                add(
                    DownloadRecord(
                        id = id,
                        fileName = obj.optString("fileName").ifBlank { "download" },
                        url = url,
                        mimeType = obj.optString("mimeType", "application/octet-stream"),
                        contentUri = obj.optString("contentUri"),
                        tempFilePath = tempPath,
                        userAgent = obj.optString("userAgent"),
                        referer = obj.optString("referer"),
                        etag = obj.optString("etag"),
                        lastModified = obj.optString("lastModified"),
                        systemDownloadId = systemId,
                        bytesDownloaded = if (normalizedStatus == DownloadStatus.PAUSED && hasPartialFile) {
                            bytesOnDisk
                        } else {
                            obj.optLong("bytesDownloaded", 0L)
                        },
                        totalBytes = obj.optLong("totalBytes", -1L),
                        status = normalizedStatus,
                        errorMessage = obj.optString("errorMessage"),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        relativeSubdir = obj.optString("relativeSubdir"),
                        streamType = obj.optString("streamType"),
                        formatSelector = obj.optString("formatSelector"),
                        audioFormat = obj.optString("audioFormat"),
                        progressPercent = obj.optInt("progressPercent", -1),
                    ),
                )
            }
        }
        return records to normalizedAny
    }

    private fun writeDownloadsLocked(items: List<DownloadRecord>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("fileName", item.fileName)
                    .put("url", item.url)
                    .put("mimeType", item.mimeType)
                    .put("contentUri", item.contentUri)
                    .put("tempFilePath", item.tempFilePath)
                    .put("userAgent", item.userAgent)
                    .put("referer", item.referer)
                    .put("etag", item.etag)
                    .put("lastModified", item.lastModified)
                    .put("systemDownloadId", item.systemDownloadId)
                    .put("bytesDownloaded", item.bytesDownloaded)
                    .put("totalBytes", item.totalBytes)
                    .put("status", item.status.name)
                    .put("errorMessage", item.errorMessage)
                    .put("createdAt", item.createdAt)
                    .put("relativeSubdir", item.relativeSubdir)
                    .put("streamType", item.streamType)
                    .put("formatSelector", item.formatSelector)
                    .put("audioFormat", item.audioFormat)
                    .put("progressPercent", item.progressPercent),
            )
        }
        writeJsonArray(downloadsFile, array)
    }

    private fun readJsonArray(file: AtomicFile): JSONArray? {
        return runCatching {
            if (!file.baseFile.exists()) return null
            val bytes = file.readFully()
            if (bytes.isEmpty()) return null
            JSONArray(String(bytes, StandardCharsets.UTF_8))
        }.getOrNull()
    }

    private fun writeJsonArray(file: AtomicFile, array: JSONArray) {
        runCatching {
            val stream = file.startWrite()
            try {
                stream.write(array.toString().toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                file.finishWrite(stream)
            } catch (e: Throwable) {
                file.failWrite(stream)
                throw e
            }
        }
    }

    companion object {
        private const val MAX_HISTORY_ENTRIES = 500
        private const val MAX_DOWNLOAD_ENTRIES = 100
        private const val DOWNLOAD_PERSIST_INTERVAL_MS = 2_000L

        @Volatile
        private var sharedInstance: BrowserRepository? = null

        /**
         * Process-wide shared instance so BrowserViewModel and DownloadForegroundService always
         * synchronize against the exact same StateFlow and AtomicFile mutex.
         */
        fun getInstance(context: Context): BrowserRepository {
            sharedInstance?.let { return it }
            return synchronized(this) {
                sharedInstance ?: BrowserRepository(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }
}
