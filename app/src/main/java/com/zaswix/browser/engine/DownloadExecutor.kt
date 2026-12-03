package com.zaswix.browser.engine

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.zaswix.browser.data.BrowserRepository
import com.zaswix.browser.data.DownloadRecord
import com.zaswix.browser.data.DownloadStatus
import com.zaswix.browser.model.OmniboxInputParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Handles external downloads intercepted via ContentDelegate.onExternalResponse.
 * - Private tabs stream Gecko's already-authenticated response body directly into an app-private
 *   directory (filesDir/private_downloads) with zero system notifications, zero public storage,
 *   zero cookie export, and zero BrowserRepository persistence.
 * - Normal tabs route HTTP/HTTPS downloads through DownloadForegroundService (HttpURLConnection
 *   with HTTP Range resume, User-Agent/Cookie/Referer headers, and foreground progress notification)
 *   so users can pause, resume, cancel, and retry transfers; non-HTTP responses (blob:/data:)
 *   stream directly from WebResponse.body into MediaStore Downloads.
 */
object DownloadExecutor {

    private const val PRIVATE_DOWNLOADS_DIR = "private_downloads"
    private const val DETECTED_MEDIA_SUBDIR = "Zaswix"
    private const val PROGRESS_EMIT_INTERVAL_MS = 120L

    suspend fun enqueueExternalResponse(
        context: Context,
        session: GeckoSession,
        response: WebResponse,
        repository: BrowserRepository,
        cookieProvider: suspend (url: String, isPrivate: Boolean) -> String?,
        onPrivateProgress: (DownloadRecord) -> Unit = {},
    ): Result<DownloadRecord> {
        val url = response.uri
        val headers = response.headers
        val contentDisposition = headerIgnoreCase(headers, "Content-Disposition")
        val contentTypeHeader = headerIgnoreCase(headers, "Content-Type")
        val contentLength = headerIgnoreCase(headers, "Content-Length")?.toLongOrNull() ?: -1L

        val mimeType = contentTypeHeader
            ?.substringBefore(";")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: guessMimeTypeFromUrl(url)

        val fileName = resolveFileName(url, contentDisposition, mimeType)

        // Private sessions must never hand off URLs, filenames, or cookies to Android's system
        // DownloadManager (which posts system notifications and writes to public Downloads).
        // Stream Gecko's in-process response body directly into app-private storage instead.
        if (session.settings.usePrivateMode) {
            return streamWebResponseBody(
                context = context,
                response = response,
                fileName = fileName,
                mimeType = mimeType,
                contentLength = contentLength,
                repository = null,
                isPrivate = true,
                onProgressUpdate = onPrivateProgress,
            )
        }

        val parsedUri = runCatching { Uri.parse(url) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase()

        if (parsedUri != null && (scheme == "http" || scheme == "https")) {
            // Close the unused Gecko response body stream so our resumable foreground service
            // manages the HTTP transfer with Range support and pause/resume controls.
            withContext(Dispatchers.IO) {
                runCatching { response.body?.close() }
            }

            val userAgent = resolveSessionUserAgent(session)
                ?: headerIgnoreCase(headers, "User-Agent").orEmpty()
            val runtimeCookie = cookieProvider(url, false)
                ?.takeIf { it.isNotBlank() }
                ?: headerIgnoreCase(headers, "Cookie")?.takeIf { it.isNotBlank() }
            val referer = headerIgnoreCase(headers, "Referer")?.takeIf { it.isNotBlank() }.orEmpty()

            return runCatching {
                val record = DownloadRecord(
                    id = UUID.randomUUID().toString(),
                    fileName = fileName,
                    url = url,
                    mimeType = mimeType,
                    userAgent = userAgent,
                    referer = referer,
                    totalBytes = contentLength,
                    status = DownloadStatus.DOWNLOADING,
                    isPrivate = false,
                )
                repository.upsertDownload(record)
                DownloadForegroundService.startOrResume(
                    context = context.applicationContext,
                    downloadId = record.id,
                    cookie = runtimeCookie,
                )
                record
            }
        }

        // Non-HTTP response (e.g. blob: or data:): stream directly from WebResponse.body
        return streamWebResponseBody(
            context = context,
            response = response,
            fileName = fileName,
            mimeType = mimeType,
            contentLength = contentLength,
            repository = repository,
            isPrivate = false,
        )
    }

    /**
     * Wipes all files in filesDir/private_downloads.
     * Invoked on app start (clearing leftovers after a crash/process kill) and when the last
     * private tab closes so private files never outlive the private browsing session.
     */
    suspend fun clearPrivateDownloads(context: Context) = withContext(Dispatchers.IO) {
        runCatching {
            val privateDir = File(context.applicationContext.filesDir, PRIVATE_DOWNLOADS_DIR)
            if (privateDir.exists()) {
                privateDir.listFiles()?.forEach { child ->
                    child.deleteRecursively()
                }
            }
        }
    }

    /**
     * Deletes a single file from filesDir/private_downloads when manually dismissed in-app.
     */
    suspend fun deletePrivateDownloadFile(context: Context, fileName: String) = withContext(Dispatchers.IO) {
        runCatching {
            val privateDir = File(context.applicationContext.filesDir, PRIVATE_DOWNLOADS_DIR)
            val safeName = File(fileName).name
            val target = File(privateDir, safeName)
            if (target.exists() && target.canonicalPath.startsWith(privateDir.canonicalPath)) {
                target.delete()
            }
        }
    }

    /**
     * Synchronizes active system DownloadManager entries with the local DownloadRecord list.
     */
    suspend fun syncSystemDownloads(
        context: Context,
        repository: BrowserRepository,
    ) = withContext(Dispatchers.IO) {
        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return@withContext
        val tracked = repository.downloads.value.filter { it.systemDownloadId >= 0L }
        if (tracked.isEmpty()) return@withContext

        val ids = tracked.map { it.systemDownloadId }.toLongArray()
        val query = DownloadManager.Query().setFilterById(*ids)

        runCatching {
            downloadManager.query(query)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val soFarIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)

                while (cursor.moveToNext()) {
                    if (idIdx < 0 || statusIdx < 0) continue
                    val systemId = cursor.getLong(idIdx)
                    val dmStatus = cursor.getInt(statusIdx)
                    val soFar = if (soFarIdx >= 0) cursor.getLong(soFarIdx) else 0L
                    val total = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L
                    val localUri = if (uriIdx >= 0) cursor.getString(uriIdx).orEmpty() else ""

                    val mappedStatus = when (dmStatus) {
                        DownloadManager.STATUS_SUCCESSFUL -> DownloadStatus.COMPLETED
                        DownloadManager.STATUS_FAILED -> DownloadStatus.FAILED
                        else -> DownloadStatus.DOWNLOADING
                    }
                    val resolvedUri = if (mappedStatus == DownloadStatus.COMPLETED) {
                        runCatching {
                            downloadManager.getUriForDownloadedFile(systemId)?.toString()
                        }.getOrNull().orEmpty().ifBlank { localUri }
                    } else {
                        localUri
                    }

                    repository.updateSystemDownload(
                        systemDownloadId = systemId,
                        status = mappedStatus,
                        bytesDownloaded = soFar,
                        totalBytes = total,
                        contentUri = resolvedUri,
                    )
                }
            }
        }
    }

    fun openDownloadedFile(context: Context, record: DownloadRecord): Boolean {
        val resolvedUri = resolveContentUri(context, record) ?: return false
        return runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(resolvedUri, record.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(viewIntent)
            true
        }.getOrDefault(false)
    }

    fun shareDownloadedFile(context: Context, record: DownloadRecord): Boolean {
        val resolvedUri = resolveContentUri(context, record) ?: return false
        return runCatching {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = record.mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, resolvedUri)
                putExtra(Intent.EXTRA_SUBJECT, record.fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, record.fileName).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    private fun resolveContentUri(context: Context, record: DownloadRecord): Uri? {
        return when {
            record.systemDownloadId >= 0L -> {
                val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                runCatching { dm?.getUriForDownloadedFile(record.systemDownloadId) }.getOrNull()
                    ?: record.contentUri.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            }
            record.contentUri.isNotBlank() -> Uri.parse(record.contentUri)
            else -> null
        }
    }

    suspend fun enqueueImageDownload(
        context: Context,
        imageUrl: String,
        repository: BrowserRepository,
        cookie: String? = null,
        referer: String = "",
        isPrivate: Boolean = false,
        onPrivateProgress: (DownloadRecord) -> Unit = {},
    ): Result<String> {
        return runCatching {
            val parsedUri = Uri.parse(imageUrl)
            val scheme = parsedUri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Unsupported image URL scheme"
            }

            val mimeType = guessMimeTypeFromUrl(imageUrl).let {
                if (it == "application/octet-stream") "image/jpeg" else it
            }
            val fileName = resolveFileName(
                url = imageUrl,
                contentDisposition = null,
                mimeType = mimeType,
            )

            if (isPrivate) {
                // Keep private-tab image downloads strictly inside app-private storage with zero
                // system notifications or BrowserRepository history entries.
                return@runCatching streamPrivateHttpFile(
                    context = context,
                    url = imageUrl,
                    fileName = fileName,
                    mimeType = mimeType,
                    userAgent = "",
                    cookie = cookie,
                    referer = referer,
                    onPrivateProgress = onPrivateProgress,
                )
            }

            val record = DownloadRecord(
                id = UUID.randomUUID().toString(),
                fileName = fileName,
                url = imageUrl,
                mimeType = mimeType,
                referer = referer,
                status = DownloadStatus.DOWNLOADING,
                isPrivate = false,
            )
            repository.upsertDownload(record)
            DownloadForegroundService.startOrResume(
                context = context.applicationContext,
                downloadId = record.id,
                cookie = cookie,
            )
            fileName
        }
    }

    suspend fun enqueueDetectedMediaDownload(
        context: Context,
        media: com.zaswix.browser.data.DetectedMedia,
        targetUrl: String,
        repository: BrowserRepository,
        cookie: String? = null,
        selectedVariant: com.zaswix.browser.data.HlsVariant? = null,
        onPrivateProgress: (DownloadRecord) -> Unit = {},
    ): Result<String> {
        return runCatching {
            if (media.drm) {
                throw UnsupportedMediaStreamException("Protected content, cannot be downloaded")
            }

            if (media.mediaType == com.zaswix.browser.data.DetectedMediaType.YTDLP) {
                val chosenFormat = selectedVariant?.formatSelector.orEmpty()
                val chosenAudio = selectedVariant?.audioFormat.orEmpty()
                val baseMime = if (chosenAudio == "mp3") {
                    "audio/mpeg"
                } else if (chosenAudio.isNotEmpty()) {
                    "audio/mp4"
                } else {
                    "video/mp4"
                }
                val fileName = resolveDetectedMediaFileName(media.title, media.url, baseMime)
                if (media.isPrivate) {
                    return@runCatching withContext(Dispatchers.IO) {
                        val downloadId = UUID.randomUUID().toString()
                        val workDir = File(context.filesDir, "$PRIVATE_DOWNLOADS_DIR/.ytdlp_$downloadId")
                        var record = DownloadRecord(
                            id = downloadId,
                            fileName = fileName,
                            url = media.url,
                            mimeType = baseMime,
                            status = DownloadStatus.DOWNLOADING,
                            isPrivate = true,
                            streamType = "ytdlp",
                        )
                        onPrivateProgress(record)
                        try {
                            val result = YtDlpMediaEngine.downloadWithYtDlp(
                                context = context,
                                pageUrl = media.url,
                                formatSelector = chosenFormat,
                                audioFormat = chosenAudio,
                                workDir = workDir,
                                userAgent = media.userAgent,
                                cookie = cookie,
                                referer = media.referer,
                                isPrivate = true,
                                processId = downloadId,
                                onProgress = { pct, stagingBytes ->
                                    record = record.copy(
                                        bytesDownloaded = stagingBytes,
                                        progressPercent = pct,
                                    )
                                    onPrivateProgress(record)
                                },
                            )
                            val (uri, outStream, targetFile) = openPrivateDestinationStream(context, result.fileName)
                            result.outputFile.inputStream().use { input ->
                                outStream.use { output ->
                                    input.copyTo(output, bufferSize = 32 * 1024)
                                    output.flush()
                                }
                            }
                            record = record.copy(
                                fileName = targetFile.name,
                                mimeType = result.mimeType,
                                contentUri = uri.toString(),
                                bytesDownloaded = result.totalBytes,
                                totalBytes = result.totalBytes,
                                progressPercent = 100,
                                status = DownloadStatus.COMPLETED,
                            )
                            onPrivateProgress(record)
                            targetFile.name
                        } catch (e: Throwable) {
                            YtDlpMediaEngine.cancelProcess(downloadId)
                            if (e !is CancellationException) {
                                onPrivateProgress(
                                    record.copy(
                                        status = DownloadStatus.FAILED,
                                        errorMessage = e.localizedMessage ?: "Download failed",
                                    ),
                                )
                            }
                            throw e
                        } finally {
                            runCatching { workDir.deleteRecursively() }
                        }
                    }
                }

                val record = DownloadRecord(
                    id = UUID.randomUUID().toString(),
                    fileName = fileName,
                    url = media.url,
                    mimeType = baseMime,
                    userAgent = media.userAgent,
                    referer = media.referer,
                    status = DownloadStatus.DOWNLOADING,
                    isPrivate = false,
                    relativeSubdir = DETECTED_MEDIA_SUBDIR,
                    streamType = "ytdlp",
                    formatSelector = chosenFormat,
                    audioFormat = chosenAudio,
                )
                repository.upsertDownload(record, persistImmediately = true)
                DownloadForegroundService.startOrResume(
                    context = context.applicationContext,
                    downloadId = record.id,
                    cookie = cookie,
                )
                return@runCatching fileName
            }

            var resolvedUrl = targetUrl
            var resolvedType = media.mediaType
            var resolvedMime = media.contentType.ifBlank { defaultMimeForMediaType(resolvedType) }

            if (resolvedType == com.zaswix.browser.data.DetectedMediaType.DASH) {
                val mpdBytes = HlsMediaDownloader.fetchBytesWithRetry(
                    url = resolvedUrl,
                    userAgent = media.userAgent,
                    cookie = cookie,
                    referer = media.referer,
                    maxBytes = 2L * 1024L * 1024L,
                )
                val mpdText = String(mpdBytes, StandardCharsets.UTF_8)
                when (val dash = HlsMediaDownloader.parseSimpleDashMpd(mpdText, resolvedUrl)) {
                    is SimpleDashResult.DrmProtected -> throw UnsupportedMediaStreamException(dash.reason)
                    is SimpleDashResult.Unsupported -> throw UnsupportedMediaStreamException(dash.reason)
                    is SimpleDashResult.DirectUrl -> {
                        resolvedUrl = dash.url
                        resolvedMime = dash.mimeType
                        resolvedType = com.zaswix.browser.data.DetectedMediaType.MP4
                    }
                }
            }

            if (resolvedType == com.zaswix.browser.data.DetectedMediaType.HLS) {
                val hlsFileName = resolveDetectedMediaFileName(media.title, resolvedUrl, "video/mp4")
                if (media.isPrivate) {
                    return@runCatching withContext(Dispatchers.IO) {
                        val downloadId = UUID.randomUUID().toString()
                        val workDir = File(context.filesDir, "$PRIVATE_DOWNLOADS_DIR/.hls_$downloadId")
                        var record = DownloadRecord(
                            id = downloadId,
                            fileName = hlsFileName,
                            url = resolvedUrl,
                            mimeType = "video/mp4",
                            status = DownloadStatus.DOWNLOADING,
                            isPrivate = true,
                        )
                        onPrivateProgress(record)
                        try {
                            val result = HlsMediaDownloader.downloadHlsStream(
                                playlistUrl = resolvedUrl,
                                workDir = workDir,
                                userAgent = media.userAgent,
                                cookie = cookie,
                                referer = media.referer,
                                onProgress = { done, estTotal ->
                                    record = record.copy(
                                        bytesDownloaded = done,
                                        totalBytes = estTotal,
                                    )
                                    onPrivateProgress(record)
                                },
                            )
                            val dot = hlsFileName.lastIndexOf('.')
                            val base = if (dot > 0) hlsFileName.substring(0, dot) else hlsFileName
                            val finalPrivateName = "$base.${result.extension}"
                            val (uri, outStream, targetFile) = openPrivateDestinationStream(context, finalPrivateName)
                            result.outputFile.inputStream().use { input ->
                                outStream.use { output ->
                                    input.copyTo(output, bufferSize = 32 * 1024)
                                    output.flush()
                                }
                            }
                            record = record.copy(
                                fileName = targetFile.name,
                                mimeType = result.mimeType,
                                contentUri = uri.toString(),
                                bytesDownloaded = result.totalBytes,
                                totalBytes = result.totalBytes,
                                status = DownloadStatus.COMPLETED,
                            )
                            onPrivateProgress(record)
                            targetFile.name
                        } catch (e: Throwable) {
                            if (e !is CancellationException) {
                                onPrivateProgress(
                                    record.copy(
                                        status = DownloadStatus.FAILED,
                                        errorMessage = e.localizedMessage ?: "Download failed",
                                    ),
                                )
                            }
                            throw e
                        } finally {
                            runCatching { workDir.deleteRecursively() }
                        }
                    }
                }

                val record = DownloadRecord(
                    id = UUID.randomUUID().toString(),
                    fileName = hlsFileName,
                    url = resolvedUrl,
                    mimeType = "video/mp4",
                    userAgent = media.userAgent,
                    referer = media.referer,
                    status = DownloadStatus.DOWNLOADING,
                    isPrivate = false,
                    relativeSubdir = DETECTED_MEDIA_SUBDIR,
                    streamType = "hls",
                )
                repository.upsertDownload(record, persistImmediately = true)
                DownloadForegroundService.startOrResume(
                    context = context.applicationContext,
                    downloadId = record.id,
                    cookie = cookie,
                )
                return@runCatching hlsFileName
            }

            val fileName = resolveDetectedMediaFileName(media.title, resolvedUrl, resolvedMime)
            if (media.isPrivate) {
                return@runCatching streamPrivateHttpFile(
                    context = context,
                    url = resolvedUrl,
                    fileName = fileName,
                    mimeType = resolvedMime,
                    userAgent = media.userAgent,
                    cookie = cookie,
                    referer = media.referer,
                    expectedTotalBytes = media.contentLength,
                    onPrivateProgress = onPrivateProgress,
                )
            }

            val record = DownloadRecord(
                id = UUID.randomUUID().toString(),
                fileName = fileName,
                url = resolvedUrl,
                mimeType = resolvedMime,
                userAgent = media.userAgent,
                referer = media.referer,
                totalBytes = media.contentLength,
                status = DownloadStatus.DOWNLOADING,
                isPrivate = false,
                relativeSubdir = DETECTED_MEDIA_SUBDIR,
            )
            repository.upsertDownload(record, persistImmediately = true)
            DownloadForegroundService.startOrResume(
                context = context.applicationContext,
                downloadId = record.id,
                cookie = cookie,
            )
            fileName
        }
    }

    suspend fun savePdfStream(
        context: Context,
        title: String,
        pageUrl: String,
        pdfStream: InputStream,
        isPrivate: Boolean,
        repository: BrowserRepository,
        onPrivateProgress: (DownloadRecord) -> Unit = {},
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val fileName = resolveDetectedMediaFileName(
                title = title.ifBlank { "page" },
                url = pageUrl,
                mimeType = "application/pdf",
            )
            val (uri, outputStream, actualName) = if (isPrivate) {
                val (u, stream, targetFile) = openPrivateDestinationStream(context, fileName)
                Triple(u, stream, targetFile.name)
            } else {
                val (u, stream) = openDestinationStream(context, fileName, "application/pdf")
                Triple(u, stream, fileName)
            }

            var copied = 0L
            try {
                pdfStream.use { input ->
                    outputStream.use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n == -1) break
                            output.write(buf, 0, n)
                            copied += n
                        }
                        output.flush()
                    }
                }
            } catch (e: Throwable) {
                if (!isPrivate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { context.applicationContext.contentResolver.delete(uri, null, null) }
                }
                throw e
            }

            if (!isPrivate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                context.applicationContext.contentResolver.update(uri, doneValues, null, null)
            }

            val record = DownloadRecord(
                id = UUID.randomUUID().toString(),
                fileName = actualName,
                url = pageUrl,
                mimeType = "application/pdf",
                contentUri = uri.toString(),
                bytesDownloaded = copied,
                totalBytes = copied,
                status = DownloadStatus.COMPLETED,
                isPrivate = isPrivate,
            )
            if (isPrivate) {
                onPrivateProgress(record)
            } else {
                repository.upsertDownload(record, persistImmediately = true)
            }
            actualName
        }
    }

    private suspend fun streamPrivateHttpFile(
        context: Context,
        url: String,
        fileName: String,
        mimeType: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        expectedTotalBytes: Long = -1L,
        onPrivateProgress: (DownloadRecord) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val downloadId = UUID.randomUUID().toString()
        var record = DownloadRecord(
            id = downloadId,
            fileName = fileName,
            url = url,
            mimeType = mimeType,
            totalBytes = expectedTotalBytes,
            status = DownloadStatus.DOWNLOADING,
            isPrivate = true,
        )
        onPrivateProgress(record)
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept-Encoding", "identity")
            if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            if (referer.isNotBlank()) setRequestProperty("Referer", referer)
        }
        try {
            val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: expectedTotalBytes
            val (uri, outStream, targetFile) = openPrivateDestinationStream(context, fileName)
            var copied = 0L
            var lastEmitMs = 0L
            conn.inputStream.use { input ->
                outStream.use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        copied += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmitMs = now
                            onPrivateProgress(
                                record.copy(
                                    bytesDownloaded = copied,
                                    totalBytes = contentLength,
                                ),
                            )
                        }
                    }
                    output.flush()
                }
            }
            record = record.copy(
                fileName = targetFile.name,
                contentUri = uri.toString(),
                bytesDownloaded = copied,
                totalBytes = copied,
                status = DownloadStatus.COMPLETED,
            )
            onPrivateProgress(record)
            targetFile.name
        } catch (e: Throwable) {
            if (e !is CancellationException) {
                onPrivateProgress(
                    record.copy(
                        status = DownloadStatus.FAILED,
                        errorMessage = e.localizedMessage ?: "Download failed",
                    ),
                )
            }
            throw e
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    internal fun resolveDetectedMediaFileName(
        title: String,
        url: String,
        mimeType: String,
    ): String {
        val ext = extensionForMimeType(mimeType)?.takeUnless { it == "m3u8" || it == "mpd" } ?: "mp4"
        val strippedTitle = title
            .replace(Regex("\\.(m3u8|mpd|mp4|webm|m4v|mov|mp3|m4a|aac|ogg|opus|flac|wav|ts)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[^a-zA-Z0-9._ -]"), "_")
            .replace(Regex("\\.{2,}"), "_")
            .trim('.', ' ')
            .take(80)
        if (strippedTitle.isNotBlank()) {
            return "$strippedTitle.$ext"
        }
        val fromUrl = resolveFileName(url = url, contentDisposition = null, mimeType = mimeType)
        val urlBase = fromUrl
            .replace(Regex("\\.(m3u8|mpd)$", RegexOption.IGNORE_CASE), "")
            .substringBeforeLast('.', fromUrl)
            .ifBlank { "media_${System.currentTimeMillis()}" }
        return "$urlBase.$ext"
    }

    private fun defaultMimeForMediaType(type: com.zaswix.browser.data.DetectedMediaType): String {
        return when (type) {
            com.zaswix.browser.data.DetectedMediaType.MP4,
            com.zaswix.browser.data.DetectedMediaType.HLS,
            com.zaswix.browser.data.DetectedMediaType.VIDEO,
            com.zaswix.browser.data.DetectedMediaType.YTDLP -> "video/mp4"
            com.zaswix.browser.data.DetectedMediaType.MP3 -> "audio/mpeg"
            com.zaswix.browser.data.DetectedMediaType.AUDIO -> "audio/mp4"
            com.zaswix.browser.data.DetectedMediaType.DASH -> "application/dash+xml"
        }
    }

    private suspend fun resolveSessionUserAgent(session: GeckoSession): String? {
        return withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(400L) {
                suspendCancellableCoroutine<String?> { continuation ->
                    runCatching {
                        session.userAgent.accept(
                            { ua ->
                                if (continuation.isActive) {
                                    continuation.resume(ua?.takeIf { it.isNotBlank() })
                                }
                            },
                            {
                                if (continuation.isActive) {
                                    continuation.resume(null)
                                }
                            },
                        )
                    }.onFailure {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                }
            }
        }
    }

    private suspend fun streamWebResponseBody(
        context: Context,
        response: WebResponse,
        fileName: String,
        mimeType: String,
        contentLength: Long,
        repository: BrowserRepository?,
        isPrivate: Boolean,
        onProgressUpdate: (DownloadRecord) -> Unit = {},
    ): Result<DownloadRecord> = withContext(Dispatchers.IO) {
        val downloadId = UUID.randomUUID().toString()
        var currentRecord = DownloadRecord(
            id = downloadId,
            fileName = fileName,
            url = response.uri,
            mimeType = mimeType,
            totalBytes = contentLength,
            status = DownloadStatus.DOWNLOADING,
            isPrivate = isPrivate,
        )
        if (isPrivate) {
            onProgressUpdate(currentRecord)
        } else {
            repository?.upsertDownload(currentRecord)
        }

        var privateTargetFile: File? = null
        try {
            // Fail closed if Gecko provided no stream; never fall back to DownloadManager for private tabs.
            val inputStream: InputStream = response.body
                ?: error(
                    if (isPrivate) {
                        "No response stream available for private download"
                    } else {
                        "No response stream available for non-HTTP download"
                    },
                )

            val (outputUri, outputStream, actualFileName) = if (isPrivate) {
                val (uri, stream, targetFile) = openPrivateDestinationStream(context, fileName)
                privateTargetFile = targetFile
                Triple(uri, stream, targetFile.name)
            } else {
                val (uri, stream) = openDestinationStream(context, fileName, mimeType)
                Triple(uri, stream, fileName)
            }

            if (actualFileName != currentRecord.fileName) {
                currentRecord = currentRecord.copy(fileName = actualFileName)
                if (isPrivate) {
                    onProgressUpdate(currentRecord)
                } else {
                    repository?.upsertDownload(currentRecord)
                }
            }

            var downloadedBytes = 0L
            var lastEmitTimeMs = 0L

            inputStream.use { input ->
                outputStream.use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        // Stop streaming promptly if the private session closed mid-transfer.
                        ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read

                        val now = System.currentTimeMillis()
                        if (now - lastEmitTimeMs >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmitTimeMs = now
                            currentRecord = currentRecord.copy(bytesDownloaded = downloadedBytes)
                            if (isPrivate) {
                                onProgressUpdate(currentRecord)
                            } else {
                                repository?.upsertDownload(currentRecord)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (!isPrivate) {
                finalizeMediaStoreEntry(context, outputUri)
            }

            val completed = currentRecord.copy(
                contentUri = outputUri.toString(),
                bytesDownloaded = downloadedBytes,
                totalBytes = if (contentLength > 0L) contentLength else downloadedBytes,
                status = DownloadStatus.COMPLETED,
            )
            if (isPrivate) {
                onProgressUpdate(completed)
            } else {
                repository?.upsertDownload(completed)
            }
            Result.success(completed)
        } catch (error: Throwable) {
            // Remove any partial private file so cancelled or failed transfers leave zero residue.
            if (isPrivate) {
                runCatching { privateTargetFile?.delete() }
                // Do not repopulate in-memory private list when cancelled by closing the last private tab.
                if (error !is CancellationException) {
                    onProgressUpdate(currentRecord.copy(status = DownloadStatus.FAILED))
                }
            } else {
                repository?.upsertDownload(currentRecord.copy(status = DownloadStatus.FAILED))
            }
            Result.failure(error)
        }
    }

    /**
     * Opens an output stream exclusively inside context.filesDir/private_downloads so private files
     * remain invisible to MediaStore, Android DownloadManager, and the shared public Downloads folder.
     */
    private fun openPrivateDestinationStream(
        context: Context,
        fileName: String,
    ): Triple<Uri, OutputStream, File> {
        val privateDir = File(context.applicationContext.filesDir, PRIVATE_DOWNLOADS_DIR)
        privateDir.mkdirs()

        val targetFile = uniqueFile(privateDir, fileName)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile,
        )
        return Triple(uri, targetFile.outputStream(), targetFile)
    }

    private fun openDestinationStream(
        context: Context,
        fileName: String,
        mimeType: String,
    ): Pair<Uri, OutputStream> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Unable to create download entry")
            val stream = resolver.openOutputStream(uri)
                ?: error("Unable to open download output stream")
            return uri to stream
        }

        val downloadsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.cacheDir, "downloads")
        downloadsDir.mkdirs()

        val targetFile = uniqueFile(downloadsDir, fileName)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile,
        )
        return uri to targetFile.outputStream()
    }

    private fun finalizeMediaStoreEntry(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, values, null, null)
            }
        }
    }

    private fun uniqueFile(dir: File, originalName: String): File {
        var candidate = File(dir, originalName)
        if (!candidate.exists()) return candidate
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val ext = if (dotIndex > 0) originalName.substring(dotIndex) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun headerIgnoreCase(headers: Map<String, String>, key: String): String? {
        return headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
    }

    fun resolveFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String,
    ): String {
        val fromDisposition = contentDisposition?.let { header ->
            val utf8Match = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
                .find(header)?.groupValues?.getOrNull(1)
            val plainMatch = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
                .find(header)?.groupValues?.getOrNull(1)
            (utf8Match ?: plainMatch)?.let { raw ->
                runCatching { URLDecoder.decode(raw.trim(), StandardCharsets.UTF_8.name()) }
                    .getOrDefault(raw.trim())
            }
        }

        // Fall back to java.net.URI when android.net.Uri is unavailable (e.g. local JVM unit tests).
        val fromUrl = runCatching {
            Uri.parse(url)?.lastPathSegment?.substringBefore("?")?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: runCatching {
            val path = URI(url).path?.trimEnd('/') ?: ""
            path.substringAfterLast('/').takeIf { it.isNotBlank() }
        }.getOrNull()

        val rawName = fromDisposition?.takeIf { it.isNotBlank() }
            ?: fromUrl?.takeIf { it.isNotBlank() }
            ?: "download_${System.currentTimeMillis()}"

        // Allow Unicode (e.g. Hindi) characters while stripping only filesystem-illegal & control chars.
        val sanitized = rawName
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\.{2,}"), "_")
            .trim('.', ' ')
            .ifBlank { "download_${System.currentTimeMillis()}" }

        val dotIndex = sanitized.lastIndexOf('.')
        val baseName: String
        val extension: String?
        if (dotIndex > 0 && dotIndex < sanitized.length - 1) {
            baseName = sanitized.substring(0, dotIndex).trimEnd('.', ' ')
            extension = sanitized.substring(dotIndex + 1).trim('.', ' ')
        } else {
            baseName = sanitized
            extension = extensionForMimeType(mimeType)
        }

        // Truncate base name to 70 chars (up to ~210 UTF-8 bytes) while keeping extension intact.
        val truncatedBase = baseName
            .take(MAX_FILE_BASE_CHARS)
            .trimEnd('.', ' ')
            .ifBlank { "download_${System.currentTimeMillis()}" }

        return if (!extension.isNullOrBlank()) "$truncatedBase.$extension" else truncatedBase
    }

    private const val MAX_FILE_BASE_CHARS = 70

    private fun extensionForMimeType(mimeType: String): String? {
        val normalized = mimeType.substringBefore(';').trim().lowercase()
        val fromAndroid = runCatching {
            MimeTypeMap.getSingleton()?.getExtensionFromMimeType(normalized)
        }.getOrNull()
        if (!fromAndroid.isNullOrBlank()) return fromAndroid
        return FALLBACK_MIME_EXTENSIONS[normalized]
    }

    private fun guessMimeTypeFromUrl(url: String): String {
        val ext = MimeTypeMap.getFileExtensionFromUrl(url)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext?.lowercase())
            ?: "application/octet-stream"
    }

    private val FALLBACK_MIME_EXTENSIONS = mapOf(
        "application/pdf" to "pdf",
        "application/zip" to "zip",
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "text/plain" to "txt",
        "text/html" to "html",
        "application/json" to "json",
        "audio/mpeg" to "mp3",
        "audio/mp4" to "m4a",
        "audio/aac" to "aac",
        "audio/ogg" to "ogg",
        "audio/opus" to "opus",
        "audio/flac" to "flac",
        "audio/wav" to "wav",
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "video/mp2t" to "ts",
    )
}
