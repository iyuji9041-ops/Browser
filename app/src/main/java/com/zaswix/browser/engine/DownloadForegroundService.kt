package com.zaswix.browser.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.zaswix.browser.MainActivity
import com.zaswix.browser.R
import com.zaswix.browser.data.BrowserRepository
import com.zaswix.browser.data.DownloadRecord
import com.zaswix.browser.data.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * In-app foreground download service for normal (non-private) tabs.
 * Replaces Android's system DownloadManager so downloads support true HTTP Range pause/resume,
 * cancel, retry, foreground progress notifications, cookie/User-Agent/Referer forwarding,
 * and clear storage/network error diagnostics.
 *
 * Private tabs NEVER invoke this service — they stream directly to filesDir/private_downloads
 * inside DownloadExecutor without notifications or disk history.
 */
class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val timeoutPausedIds = ConcurrentHashMap.newKeySet<String>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()

    private lateinit var repository: BrowserRepository
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        repository = BrowserRepository.getInstance(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_OR_RESUME -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID) ?: return START_NOT_STICKY
                startOrResumeId(id)
            }

            ACTION_RESUME_TIMED_OUT -> {
                val ids = intent.getStringArrayExtra(EXTRA_DOWNLOAD_IDS)?.toList().orEmpty()
                notificationManager.cancel(NOTIFICATION_ID_TIMEOUT)
                if (ids.isEmpty()) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                ids.forEach { startOrResumeId(it) }
            }

            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID) ?: return START_NOT_STICKY
                pausedIds.add(id)
                timeoutPausedIds.remove(id)
                YtDlpMediaEngine.cancelProcess(id)
                activeJobs.remove(id)?.cancel()
                activeDownloadIds.remove(id)
                serviceScope.launch {
                    val existing = repository.downloads.value.firstOrNull { it.id == id }
                    if (existing != null && existing.status == DownloadStatus.DOWNLOADING) {
                        val bytesOnDisk = existing.tempFilePath
                            .takeIf { it.isNotBlank() }
                            ?.let { File(it) }
                            ?.takeIf { it.exists() }
                            ?.length()
                            ?: existing.bytesDownloaded
                        repository.upsertDownload(
                            existing.copy(
                                bytesDownloaded = bytesOnDisk,
                                status = DownloadStatus.PAUSED,
                                errorMessage = "",
                            ),
                            persistImmediately = true,
                        )
                    }
                    repository.flushDownloads()
                    stopIfIdle()
                }
            }

            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID) ?: return START_NOT_STICKY
                cancelledIds.add(id)
                pausedIds.remove(id)
                timeoutPausedIds.remove(id)
                YtDlpMediaEngine.cancelProcess(id)
                activeJobs.remove(id)?.cancel()
                activeDownloadIds.remove(id)
                ephemeralCookies.remove(id)
                serviceScope.launch {
                    val existing = repository.downloads.value.firstOrNull { it.id == id }
                    if (existing != null) {
                        deleteStagingFile(existing.tempFilePath)
                        repository.upsertDownload(
                            existing.copy(
                                tempFilePath = "",
                                status = DownloadStatus.CANCELLED,
                                errorMessage = "",
                            ),
                            persistImmediately = true,
                        )
                    }
                    repository.flushDownloads()
                    stopIfIdle()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startOrResumeId(id: String) {
        pausedIds.remove(id)
        timeoutPausedIds.remove(id)
        cancelledIds.remove(id)
        notificationManager.cancel(NOTIFICATION_ID_TIMEOUT)
        promoteToForeground(
            buildProgressNotification(
                title = repository.downloads.value.firstOrNull { it.id == id }?.fileName
                    ?: getString(R.string.downloads_title),
                progressPercent = -1,
                activeCount = (activeJobs.size + 1).coerceAtLeast(1),
            ),
        )
        launchDownloadJob(id)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            super.onTimeout(startId, fgsType)
        }
        // Android 15 enforces a dataSync foreground service execution limit; pause all active
        // downloads cleanly, notify with a Resume action, and stopSelf() to avoid a system crash.
        handleSystemTimeout()
    }

    private fun handleSystemTimeout() {
        val activeFromJobs = activeJobs.keys.toList()
        val activeFromRepo = repository.downloads.value
            .filter { it.status == DownloadStatus.DOWNLOADING && it.systemDownloadId < 0L && !it.isPrivate }
            .map { it.id }
        val timedOutIds = (activeFromJobs + activeFromRepo).distinct()

        timedOutIds.forEach { id ->
            pausedIds.remove(id)
            cancelledIds.remove(id)
            timeoutPausedIds.add(id)
            activeJobs.remove(id)?.cancel()
            activeDownloadIds.remove(id)
        }

        val timeoutMessage = getString(R.string.download_paused_system_limit)
        val pausedNames = mutableListOf<String>()

        runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1_500L) {
                    timedOutIds.forEach { id ->
                        val record = repository.downloads.value.firstOrNull { it.id == id } ?: return@forEach
                        pausedNames.add(record.fileName)
                        val bytesOnDisk = record.tempFilePath
                            .takeIf { it.isNotBlank() }
                            ?.let { stagingLength(File(it)) }
                            ?.takeIf { it > 0L }
                            ?: record.bytesDownloaded
                        repository.upsertDownload(
                            record.copy(
                                bytesDownloaded = bytesOnDisk,
                                status = DownloadStatus.PAUSED,
                                errorMessage = timeoutMessage,
                            ),
                            persistImmediately = true,
                        )
                    }
                    repository.flushDownloads()
                }
            }
        }

        if (timedOutIds.isNotEmpty()) {
            postTimeoutNotification(timedOutIds, pausedNames, timeoutMessage)
        }
        stopForegroundCompat()
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeJobs.keys.forEach { activeDownloadIds.remove(it) }
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        // Flush any throttled in-memory progress before tearing down the service scope.
        runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(800L) {
                    repository.flushDownloads()
                }
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun launchDownloadJob(downloadId: String) {
        if (activeJobs[downloadId]?.isActive == true) return
        activeDownloadIds.add(downloadId)

        val job = serviceScope.launch {
            val initialRecord = repository.downloads.value.firstOrNull { it.id == downloadId }
            if (initialRecord == null || initialRecord.isPrivate) {
                activeJobs.remove(downloadId)
                activeDownloadIds.remove(downloadId)
                stopIfIdle()
                return@launch
            }

            val stagingDir = File(applicationContext.filesDir, STAGING_DIR).apply { mkdirs() }
            val isHls = initialRecord.streamType == "hls"
            val isYtDlp = initialRecord.streamType == "ytdlp"
            val partFile = if (initialRecord.tempFilePath.isNotBlank()) {
                File(initialRecord.tempFilePath)
            } else if (isHls) {
                File(stagingDir, "hls_${initialRecord.id}")
            } else if (isYtDlp) {
                File(stagingDir, "ytdlp_${initialRecord.id}")
            } else {
                File(stagingDir, "${initialRecord.id}.part")
            }

            var currentRecord = initialRecord.copy(
                tempFilePath = partFile.absolutePath,
                status = DownloadStatus.DOWNLOADING,
                errorMessage = "",
            )
            repository.upsertDownload(currentRecord, persistImmediately = true)

            var connection: HttpURLConnection? = null
            try {
                checkSufficientStorage(stagingDir, remainingBytes = null)

                var cookieHeader = ephemeralCookies[downloadId]
                if (cookieHeader.isNullOrBlank()) {
                    // Cookies live strictly in memory; after a process restart try the live cookie
                    // bridge before giving up on authenticated downloads.
                    cookieHeader = runCatching { cookieBridgeFetcher?.invoke(currentRecord.url) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                    if (!cookieHeader.isNullOrBlank()) {
                        ephemeralCookies[downloadId] = cookieHeader
                    }
                }

                if (isHls) {
                    var lastUiEmitMs = 0L
                    var lastNotifMs = 0L
                    val hlsResult = HlsMediaDownloader.downloadHlsStream(
                        playlistUrl = currentRecord.url,
                        workDir = partFile,
                        userAgent = currentRecord.userAgent,
                        cookie = cookieHeader,
                        referer = currentRecord.referer,
                        onProgress = { downloadedBytes, estimatedTotal ->
                            val now = System.currentTimeMillis()
                            if (now - lastUiEmitMs >= UI_EMIT_INTERVAL_MS) {
                                lastUiEmitMs = now
                                currentRecord = currentRecord.copy(
                                    bytesDownloaded = downloadedBytes,
                                    totalBytes = estimatedTotal,
                                )
                                repository.upsertDownload(currentRecord)
                            }
                            if (now - lastNotifMs >= NOTIF_EMIT_INTERVAL_MS) {
                                lastNotifMs = now
                                val percent = if (estimatedTotal > 0L) {
                                    ((downloadedBytes * 100L) / estimatedTotal).toInt().coerceIn(0, 100)
                                } else {
                                    -1
                                }
                                notificationManager.notify(
                                    NOTIFICATION_ID_PROGRESS,
                                    buildProgressNotification(
                                        title = currentRecord.fileName,
                                        progressPercent = percent,
                                        activeCount = activeJobs.size.coerceAtLeast(1),
                                    ),
                                )
                            }
                        },
                    )
                    val finalFileName = replaceFileExtension(currentRecord.fileName, hlsResult.extension)
                    val finalUri = publishCompletedFile(
                        partFile = hlsResult.outputFile,
                        fileName = finalFileName,
                        mimeType = hlsResult.mimeType,
                        relativeSubdir = currentRecord.relativeSubdir,
                    )
                    deleteStagingFile(partFile.absolutePath)
                    val completedRecord = currentRecord.copy(
                        fileName = finalFileName,
                        mimeType = hlsResult.mimeType,
                        contentUri = finalUri.toString(),
                        tempFilePath = "",
                        bytesDownloaded = hlsResult.totalBytes,
                        totalBytes = hlsResult.totalBytes,
                        status = DownloadStatus.COMPLETED,
                        errorMessage = "",
                    )
                    repository.upsertDownload(completedRecord, persistImmediately = true)
                    ephemeralCookies.remove(downloadId)
                    postCompletionNotification(completedRecord.fileName, success = true)
                    return@launch
                }

                if (isYtDlp) {
                    var lastUiEmitMs = 0L
                    var lastNotifMs = 0L
                    val ytdlpResult = YtDlpMediaEngine.downloadWithYtDlp(
                        context = applicationContext,
                        pageUrl = currentRecord.url,
                        formatSelector = currentRecord.formatSelector,
                        audioFormat = currentRecord.audioFormat,
                        workDir = partFile,
                        userAgent = currentRecord.userAgent,
                        cookie = cookieHeader,
                        referer = currentRecord.referer,
                        isPrivate = false,
                        processId = downloadId,
                        onProgress = { percent, stagingBytes ->
                            val now = System.currentTimeMillis()
                            if (now - lastUiEmitMs >= UI_EMIT_INTERVAL_MS) {
                                lastUiEmitMs = now
                                currentRecord = currentRecord.copy(
                                    bytesDownloaded = stagingBytes,
                                    progressPercent = percent,
                                )
                                repository.upsertDownload(currentRecord)
                            }
                            if (now - lastNotifMs >= NOTIF_EMIT_INTERVAL_MS) {
                                lastNotifMs = now
                                notificationManager.notify(
                                    NOTIFICATION_ID_PROGRESS,
                                    buildProgressNotification(
                                        title = currentRecord.fileName,
                                        progressPercent = percent,
                                        activeCount = activeJobs.size.coerceAtLeast(1),
                                    ),
                                )
                            }
                        },
                    )
                    val finalUri = publishCompletedFile(
                        partFile = ytdlpResult.outputFile,
                        fileName = ytdlpResult.fileName,
                        mimeType = ytdlpResult.mimeType,
                        relativeSubdir = currentRecord.relativeSubdir,
                    )
                    deleteStagingFile(partFile.absolutePath)
                    val completedRecord = currentRecord.copy(
                        fileName = ytdlpResult.fileName,
                        mimeType = ytdlpResult.mimeType,
                        contentUri = finalUri.toString(),
                        tempFilePath = "",
                        bytesDownloaded = ytdlpResult.totalBytes,
                        totalBytes = ytdlpResult.totalBytes,
                        progressPercent = 100,
                        status = DownloadStatus.COMPLETED,
                        errorMessage = "",
                    )
                    repository.upsertDownload(completedRecord, persistImmediately = true)
                    ephemeralCookies.remove(downloadId)
                    postCompletionNotification(completedRecord.fileName, success = true)
                    return@launch
                }

                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val opened = openFollowingRedirects(
                    initialUrl = currentRecord.url,
                    existingBytes = existingBytes,
                    userAgent = currentRecord.userAgent,
                    cookie = cookieHeader,
                    referer = currentRecord.referer,
                    etag = currentRecord.etag,
                    lastModified = currentRecord.lastModified,
                )
                connection = opened.connection
                val responseCode = opened.responseCode

                if (responseCode == 416 && existingBytes > 0L &&
                    currentRecord.totalBytes > 0L &&
                    isDownloadComplete(existingBytes, currentRecord.totalBytes)
                ) {
                    // Server reports range not satisfiable because we already have the complete file.
                    val finalUri = publishCompletedFile(partFile, currentRecord.fileName, currentRecord.mimeType)
                    val done = currentRecord.copy(
                        contentUri = finalUri.toString(),
                        tempFilePath = "",
                        bytesDownloaded = existingBytes,
                        totalBytes = existingBytes,
                        status = DownloadStatus.COMPLETED,
                        errorMessage = "",
                    )
                    repository.upsertDownload(done, persistImmediately = true)
                    ephemeralCookies.remove(downloadId)
                    postCompletionNotification(done.fileName, success = true)
                    return@launch
                }

                if ((responseCode == HttpURLConnection.HTTP_UNAUTHORIZED ||
                        responseCode == HttpURLConnection.HTTP_FORBIDDEN) &&
                    cookieHeader.isNullOrBlank()
                ) {
                    throw SignInRequiredException(getString(R.string.download_error_sign_in_needed))
                }

                if (responseCode !in 200..299) {
                    throw IOException("HTTP $responseCode")
                }

                val isResuming = responseCode == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                if (existingBytes > 0L && responseCode == HttpURLConnection.HTTP_OK) {
                    // Server answered 200 instead of 206 (Range unsupported or If-Range mismatch):
                    // truncate any partial file on disk and restart cleanly from byte 0.
                    FileOutputStream(partFile, false).close()
                }
                var downloadedBytes = if (isResuming) existingBytes else 0L

                val responseEtag = connection.getHeaderField("ETag")?.trim().orEmpty()
                val responseLastModified = connection.getHeaderField("Last-Modified")?.trim().orEmpty()
                val updatedEtag = if (isResuming) responseEtag.ifBlank { currentRecord.etag } else responseEtag
                val updatedLastModified = if (isResuming) {
                    responseLastModified.ifBlank { currentRecord.lastModified }
                } else {
                    responseLastModified
                }

                val responseLength = connection.contentLengthLong
                val contentRangeTotal = parseTotalFromContentRange(connection.getHeaderField("Content-Range"))
                val totalBytes = when {
                    contentRangeTotal > 0L -> contentRangeTotal
                    isResuming && responseLength > 0L -> existingBytes + responseLength
                    responseLength > 0L -> responseLength
                    !isResuming -> -1L
                    else -> currentRecord.totalBytes
                }

                val remaining = if (totalBytes > 0L) (totalBytes - downloadedBytes).coerceAtLeast(0L) else null
                checkSufficientStorage(stagingDir, remainingBytes = remaining)

                currentRecord = currentRecord.copy(
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    etag = updatedEtag,
                    lastModified = updatedLastModified,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = "",
                )
                repository.upsertDownload(currentRecord, persistImmediately = true)

                var lastUiEmitMs = 0L
                var lastNotifMs = 0L

                connection.inputStream.use { input ->
                    FileOutputStream(partFile, isResuming).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloadedBytes += read

                            val now = System.currentTimeMillis()
                            if (now - lastUiEmitMs >= UI_EMIT_INTERVAL_MS) {
                                lastUiEmitMs = now
                                currentRecord = currentRecord.copy(
                                    bytesDownloaded = downloadedBytes,
                                    totalBytes = totalBytes,
                                )
                                // Live StateFlow ticks are throttled at the repository layer (<= 1 write / 2s).
                                repository.upsertDownload(currentRecord)
                            }
                            if (now - lastNotifMs >= NOTIF_EMIT_INTERVAL_MS) {
                                lastNotifMs = now
                                val percent = if (totalBytes > 0L) {
                                    ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                } else {
                                    -1
                                }
                                notificationManager.notify(
                                    NOTIFICATION_ID_PROGRESS,
                                    buildProgressNotification(
                                        title = currentRecord.fileName,
                                        progressPercent = percent,
                                        activeCount = activeJobs.size.coerceAtLeast(1),
                                    ),
                                )
                            }
                        }
                        output.flush()
                    }
                }

                val actualPartLength = if (partFile.exists()) partFile.length() else downloadedBytes
                if (!isDownloadComplete(actualPartLength, totalBytes)) {
                    // Never publish a truncated transfer; keep partFile so the user can tap Resume.
                    val message = getString(R.string.download_error_connection_lost_resume)
                    val failedRecord = currentRecord.copy(
                        bytesDownloaded = actualPartLength,
                        totalBytes = totalBytes,
                        status = DownloadStatus.FAILED,
                        errorMessage = message,
                    )
                    repository.upsertDownload(failedRecord, persistImmediately = true)
                    postCompletionNotification("${currentRecord.fileName}: $message", success = false)
                    return@launch
                }

                // Publish completed file into public MediaStore Downloads (API 29+) or external downloads dir.
                val finalUri = publishCompletedFile(
                    partFile = partFile,
                    fileName = currentRecord.fileName,
                    mimeType = currentRecord.mimeType,
                    relativeSubdir = currentRecord.relativeSubdir,
                )
                val completedRecord = currentRecord.copy(
                    contentUri = finalUri.toString(),
                    tempFilePath = "",
                    bytesDownloaded = actualPartLength,
                    totalBytes = if (totalBytes > 0L) totalBytes else actualPartLength,
                    status = DownloadStatus.COMPLETED,
                    errorMessage = "",
                )
                repository.upsertDownload(completedRecord, persistImmediately = true)
                ephemeralCookies.remove(downloadId)
                postCompletionNotification(completedRecord.fileName, success = true)
            } catch (e: CancellationException) {
                if (timeoutPausedIds.remove(downloadId)) {
                    // Already persisted PAUSED with the system-timeout message in handleSystemTimeout().
                } else if (pausedIds.remove(downloadId)) {
                    repository.upsertDownload(
                        currentRecord.copy(
                            bytesDownloaded = stagingLength(partFile).takeIf { it > 0L } ?: currentRecord.bytesDownloaded,
                            status = DownloadStatus.PAUSED,
                            errorMessage = "",
                        ),
                        persistImmediately = true,
                    )
                } else if (cancelledIds.remove(downloadId)) {
                    deleteStagingFile(partFile.absolutePath)
                    repository.upsertDownload(
                        currentRecord.copy(
                            tempFilePath = "",
                            status = DownloadStatus.CANCELLED,
                            errorMessage = "",
                        ),
                        persistImmediately = true,
                    )
                }
            } catch (error: Throwable) {
                val diagnostic = classifyDownloadError(error)
                val bytesOnDisk = stagingLength(partFile).takeIf { it > 0L } ?: currentRecord.bytesDownloaded
                // Preserve partFile on network/storage error so the user can tap Retry/Resume later.
                repository.upsertDownload(
                    currentRecord.copy(
                        bytesDownloaded = bytesOnDisk,
                        status = DownloadStatus.FAILED,
                        errorMessage = diagnostic,
                    ),
                    persistImmediately = true,
                )
                postCompletionNotification("${currentRecord.fileName}: $diagnostic", success = false)
            } finally {
                runCatching { connection?.disconnect() }
                activeJobs.remove(downloadId)
                activeDownloadIds.remove(downloadId)
                stopIfIdle()
            }
        }

        activeJobs[downloadId] = job
    }

    private data class OpenedHttp(
        val connection: HttpURLConnection,
        val responseCode: Int,
    )

    private fun openFollowingRedirects(
        initialUrl: String,
        existingBytes: Long,
        userAgent: String,
        cookie: String?,
        referer: String,
        etag: String,
        lastModified: String,
    ): OpenedHttp {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                // Force identity encoding so HttpURLConnection does not request gzip and strip
                // Content-Length or misalign byte offsets during Range resumes.
                setRequestProperty("Accept-Encoding", "identity")
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                if (existingBytes > 0L) {
                    // Request remaining byte range so paused downloads resume without re-downloading.
                    setRequestProperty("Range", "bytes=$existingBytes-")
                    resolveIfRangeHeader(etag, lastModified)?.let { validator ->
                        setRequestProperty("If-Range", validator)
                    }
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")?.trim()
                conn.disconnect()
                if (location.isNullOrEmpty()) return OpenedHttp(conn, code)
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return OpenedHttp(conn, code)
            }
        }
        throw IOException("Too many redirects")
    }

    private fun checkSufficientStorage(dir: File, remainingBytes: Long?) {
        val available = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        val required = (remainingBytes ?: 0L) + MIN_FREE_SPACE_BUFFER_BYTES
        if (available < required) {
            throw LowStorageException("Not enough storage space")
        }
    }

    private fun classifyDownloadError(error: Throwable): String {
        val msg = error.message.orEmpty()
        return when {
            error is SignInRequiredException ->
                msg.ifBlank { getString(R.string.download_error_sign_in_needed) }

            error is LowStorageException ||
                msg.contains("ENOSPC", ignoreCase = true) ||
                msg.contains("No space left", ignoreCase = true) ->
                getString(R.string.download_error_low_storage)

            error is UnknownHostException ||
                error is ConnectException ||
                error is SocketTimeoutException ||
                error is SocketException ||
                error is EOFException ->
                getString(R.string.download_error_network_lost)

            else -> msg.ifBlank { getString(R.string.download_error_generic) }
        }
    }

    private fun publishCompletedFile(
        partFile: File,
        fileName: String,
        mimeType: String,
        relativeSubdir: String = "",
    ): Uri {
        val resolvedMime = mimeType.ifBlank { "application/octet-stream" }
        val cleanSubdir = relativeSubdir.trim().trim('/')
        val finalUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
                if (cleanSubdir.isNotEmpty()) {
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/$cleanSubdir",
                    )
                }
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = applicationContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw LowStorageException("Unable to create MediaStore download entry")
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    partFile.inputStream().use { input ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                    output.flush()
                } ?: throw IOException("Unable to open MediaStore output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                uri
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val baseDownloadsDir = applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(applicationContext.filesDir, "downloads")
            val downloadsDir = if (cleanSubdir.isNotEmpty()) File(baseDownloadsDir, cleanSubdir) else baseDownloadsDir
            downloadsDir.mkdirs()
            val target = uniqueFile(downloadsDir, fileName)
            partFile.inputStream().use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
            FileProvider.getUriForFile(
                applicationContext,
                "${applicationContext.packageName}.fileprovider",
                target,
            )
        }
        runCatching { partFile.delete() }
        return finalUri
    }

    private fun uniqueFile(dir: File, originalName: String): File {
        var candidate = File(dir, originalName)
        if (!candidate.exists()) return candidate
        val dot = originalName.lastIndexOf('.')
        val base = if (dot > 0) originalName.substring(0, dot) else originalName
        val ext = if (dot > 0) originalName.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun deleteStagingFile(path: String) {
        if (path.isNotBlank()) {
            runCatching { File(path).deleteRecursively() }
        }
    }

    private fun stagingLength(target: File): Long {
        if (!target.exists()) return 0L
        return if (target.isDirectory) {
            target.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            target.length()
        }
    }

    private fun replaceFileExtension(fileName: String, newExt: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        return "$base.$newExt"
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun stopIfIdle() {
        if (activeJobs.isEmpty()) {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun promoteToForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID_PROGRESS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID_PROGRESS, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.download_channel_desc)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildProgressNotification(
        title: String,
        progressPercent: Int,
        activeCount: Int,
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val subtitle = if (activeCount > 1) {
            getString(R.string.download_notif_multiple, activeCount)
        } else if (progressPercent >= 0) {
            "$progressPercent%"
        } else {
            getString(R.string.downloads_status_running)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .setProgress(100, progressPercent.coerceAtLeast(0), progressPercent < 0)
            .build()
    }

    private fun postTimeoutNotification(
        timedOutIds: List<String>,
        fileNames: List<String>,
        timeoutMessage: String,
    ) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val resumeServiceIntent = Intent(this, DownloadForegroundService::class.java).apply {
            if (timedOutIds.size == 1) {
                action = ACTION_START_OR_RESUME
                putExtra(EXTRA_DOWNLOAD_ID, timedOutIds.first())
            } else {
                action = ACTION_RESUME_TIMED_OUT
                putExtra(EXTRA_DOWNLOAD_IDS, timedOutIds.toTypedArray())
            }
        }
        val resumePendingIntent = PendingIntent.getForegroundService(
            this,
            NOTIFICATION_ID_TIMEOUT,
            resumeServiceIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (fileNames.size == 1) {
            fileNames.first()
        } else {
            getString(R.string.download_notif_paused_timeout)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(timeoutMessage)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .addAction(
                android.R.drawable.ic_media_play,
                getString(R.string.download_action_resume),
                resumePendingIntent,
            )
            .build()
        notificationManager.notify(NOTIFICATION_ID_TIMEOUT, notification)
    }

    private fun postCompletionNotification(message: String, success: Boolean) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error,
            )
            .setContentTitle(
                getString(
                    if (success) R.string.download_notif_complete else R.string.download_notif_failed,
                ),
            )
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
        notificationManager.notify((System.currentTimeMillis() and 0x7FFF).toInt() + 2000, notification)
    }

    private class SignInRequiredException(message: String) : IOException(message)

    companion object {
        private const val CHANNEL_ID = "zaswix_downloads_channel"
        private const val NOTIFICATION_ID_PROGRESS = 1042
        private const val NOTIFICATION_ID_TIMEOUT = 1043
        private const val STAGING_DIR = "active_downloads"
        private const val MAX_REDIRECTS = 6
        private const val UI_EMIT_INTERVAL_MS = 180L
        private const val NOTIF_EMIT_INTERVAL_MS = 500L
        private const val MIN_FREE_SPACE_BUFFER_BYTES = 8L * 1024L * 1024L

        private const val ACTION_START_OR_RESUME = "com.zaswix.browser.action.DOWNLOAD_START"
        private const val ACTION_RESUME_TIMED_OUT = "com.zaswix.browser.action.DOWNLOAD_RESUME_TIMED_OUT"
        private const val ACTION_PAUSE = "com.zaswix.browser.action.DOWNLOAD_PAUSE"
        private const val ACTION_CANCEL = "com.zaswix.browser.action.DOWNLOAD_CANCEL"
        private const val EXTRA_DOWNLOAD_ID = "extra_download_id"
        private const val EXTRA_DOWNLOAD_IDS = "extra_download_ids"

        // Kept strictly in memory so session cookies are never written to disk in zaswix_downloads.json.
        private val ephemeralCookies = ConcurrentHashMap<String, String>()
        private val activeDownloadIds = ConcurrentHashMap.newKeySet<String>()

        @Volatile
        private var cookieBridgeFetcher: (suspend (String) -> String?)? = null

        fun registerCookieBridge(fetcher: suspend (String) -> String?) {
            cookieBridgeFetcher = fetcher
        }

        fun isDownloadActive(id: String): Boolean = activeDownloadIds.contains(id)

        /**
         * Verifies staged part file integrity before publishing: if the server supplied a positive
         * total length, the staged file must match it byte-for-byte.
         */
        internal fun isDownloadComplete(partFileLength: Long, totalBytes: Long): Boolean {
            return totalBytes <= 0L || partFileLength == totalBytes
        }

        internal fun parseTotalFromContentRange(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val slash = header.lastIndexOf('/')
            if (slash < 0 || slash >= header.lastIndex) return -1L
            val total = header.substring(slash + 1).trim().toLongOrNull() ?: return -1L
            return if (total >= 0L) total else -1L
        }

        /**
         * Chooses the If-Range validator for resume requests, preferring ETag over Last-Modified.
         */
        internal fun resolveIfRangeHeader(etag: String?, lastModified: String?): String? {
            val cleanEtag = etag?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanEtag != null) return cleanEtag
            return lastModified?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun startOrResume(
            context: Context,
            downloadId: String,
            cookie: String? = null,
        ) {
            if (!cookie.isNullOrBlank()) {
                ephemeralCookies[downloadId] = cookie
            }
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_START_OR_RESUME
                putExtra(EXTRA_DOWNLOAD_ID, downloadId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun pause(context: Context, downloadId: String) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_PAUSE
                putExtra(EXTRA_DOWNLOAD_ID, downloadId)
            }
            runCatching { context.startService(intent) }
        }

        fun cancel(context: Context, downloadId: String) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_DOWNLOAD_ID, downloadId)
            }
            runCatching { context.startService(intent) }
        }
    }
}
