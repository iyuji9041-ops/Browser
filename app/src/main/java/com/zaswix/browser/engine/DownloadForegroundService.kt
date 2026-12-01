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
                pausedIds.remove(id)
                cancelledIds.remove(id)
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

            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID) ?: return START_NOT_STICKY
                pausedIds.add(id)
                activeJobs.remove(id)?.cancel()
                serviceScope.launch {
                    val existing = repository.downloads.value.firstOrNull { it.id == id } ?: return@launch
                    if (existing.status == DownloadStatus.DOWNLOADING) {
                        repository.upsertDownload(
                            existing.copy(status = DownloadStatus.PAUSED, errorMessage = ""),
                        )
                    }
                    stopIfIdle()
                }
            }

            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID) ?: return START_NOT_STICKY
                cancelledIds.add(id)
                pausedIds.remove(id)
                activeJobs.remove(id)?.cancel()
                ephemeralCookies.remove(id)
                serviceScope.launch {
                    val existing = repository.downloads.value.firstOrNull { it.id == id }
                    if (existing != null) {
                        deleteStagingFile(existing.tempFilePath)
                        repository.upsertDownload(
                            existing.copy(
                                status = DownloadStatus.CANCELLED,
                                errorMessage = "",
                            ),
                        )
                    }
                    stopIfIdle()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun launchDownloadJob(downloadId: String) {
        if (activeJobs[downloadId]?.isActive == true) return

        val job = serviceScope.launch {
            val initialRecord = repository.downloads.value.firstOrNull { it.id == downloadId }
            if (initialRecord == null || initialRecord.isPrivate) {
                activeJobs.remove(downloadId)
                stopIfIdle()
                return@launch
            }

            val stagingDir = File(applicationContext.filesDir, STAGING_DIR).apply { mkdirs() }
            val partFile = if (initialRecord.tempFilePath.isNotBlank()) {
                File(initialRecord.tempFilePath)
            } else {
                File(stagingDir, "${initialRecord.id}.part")
            }

            var currentRecord = initialRecord.copy(
                tempFilePath = partFile.absolutePath,
                status = DownloadStatus.DOWNLOADING,
                errorMessage = "",
            )
            repository.upsertDownload(currentRecord)

            var connection: HttpURLConnection? = null
            try {
                checkSufficientStorage(stagingDir, remainingBytes = null)

                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val cookieHeader = ephemeralCookies[downloadId]

                val opened = openFollowingRedirects(
                    initialUrl = currentRecord.url,
                    existingBytes = existingBytes,
                    userAgent = currentRecord.userAgent,
                    cookie = cookieHeader,
                    referer = currentRecord.referer,
                )
                connection = opened.connection
                val responseCode = opened.responseCode

                if (responseCode == 416 && existingBytes > 0L &&
                    currentRecord.totalBytes > 0L && existingBytes >= currentRecord.totalBytes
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
                    repository.upsertDownload(done)
                    ephemeralCookies.remove(downloadId)
                    postCompletionNotification(done.fileName, success = true)
                    return@launch
                }

                if (responseCode !in 200..299) {
                    throw IOException("HTTP $responseCode")
                }

                val isResuming = responseCode == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                var downloadedBytes = if (isResuming) existingBytes else 0L

                val responseLength = connection.contentLengthLong
                val contentRangeTotal = parseTotalFromContentRange(connection.getHeaderField("Content-Range"))
                val totalBytes = when {
                    contentRangeTotal > 0L -> contentRangeTotal
                    isResuming && responseLength > 0L -> existingBytes + responseLength
                    responseLength > 0L -> responseLength
                    else -> currentRecord.totalBytes
                }

                val remaining = if (totalBytes > 0L) (totalBytes - downloadedBytes).coerceAtLeast(0L) else null
                checkSufficientStorage(stagingDir, remainingBytes = remaining)

                currentRecord = currentRecord.copy(
                    bytesDownloaded = downloadedBytes,
                    totalBytes = totalBytes,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = "",
                )
                repository.upsertDownload(currentRecord)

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

                // Publish completed file into public MediaStore Downloads (API 29+) or external downloads dir.
                val finalUri = publishCompletedFile(partFile, currentRecord.fileName, currentRecord.mimeType)
                val completedRecord = currentRecord.copy(
                    contentUri = finalUri.toString(),
                    tempFilePath = "",
                    bytesDownloaded = downloadedBytes,
                    totalBytes = if (totalBytes > 0L) totalBytes else downloadedBytes,
                    status = DownloadStatus.COMPLETED,
                    errorMessage = "",
                )
                repository.upsertDownload(completedRecord)
                ephemeralCookies.remove(downloadId)
                postCompletionNotification(completedRecord.fileName, success = true)
            } catch (e: CancellationException) {
                if (pausedIds.remove(downloadId)) {
                    repository.upsertDownload(
                        currentRecord.copy(
                            bytesDownloaded = if (partFile.exists()) partFile.length() else currentRecord.bytesDownloaded,
                            status = DownloadStatus.PAUSED,
                            errorMessage = "",
                        ),
                    )
                } else if (cancelledIds.remove(downloadId)) {
                    deleteStagingFile(partFile.absolutePath)
                    repository.upsertDownload(
                        currentRecord.copy(
                            tempFilePath = "",
                            status = DownloadStatus.CANCELLED,
                            errorMessage = "",
                        ),
                    )
                }
            } catch (error: Throwable) {
                val diagnostic = classifyDownloadError(error)
                val bytesOnDisk = if (partFile.exists()) partFile.length() else currentRecord.bytesDownloaded
                // Preserve partFile on network/storage error so the user can tap Retry/Resume later.
                repository.upsertDownload(
                    currentRecord.copy(
                        bytesDownloaded = bytesOnDisk,
                        status = DownloadStatus.FAILED,
                        errorMessage = diagnostic,
                    ),
                )
                postCompletionNotification("${currentRecord.fileName}: $diagnostic", success = false)
            } finally {
                runCatching { connection?.disconnect() }
                activeJobs.remove(downloadId)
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
    ): OpenedHttp {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                if (existingBytes > 0L) {
                    // Request remaining byte range so paused downloads resume without re-downloading.
                    setRequestProperty("Range", "bytes=$existingBytes-")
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

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash >= header.lastIndex) return -1L
        return header.substring(slash + 1).trim().toLongOrNull() ?: -1L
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
    ): Uri {
        val resolvedMime = mimeType.ifBlank { "application/octet-stream" }
        val finalUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, resolvedMime)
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
            val downloadsDir = applicationContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(applicationContext.filesDir, "downloads")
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
            runCatching { File(path).delete() }
        }
    }

    private fun stopIfIdle() {
        if (activeJobs.isEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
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

    private class LowStorageException(message: String) : IOException(message)

    companion object {
        private const val CHANNEL_ID = "zaswix_downloads_channel"
        private const val NOTIFICATION_ID_PROGRESS = 1042
        private const val STAGING_DIR = "active_downloads"
        private const val MAX_REDIRECTS = 6
        private const val UI_EMIT_INTERVAL_MS = 180L
        private const val NOTIF_EMIT_INTERVAL_MS = 500L
        private const val MIN_FREE_SPACE_BUFFER_BYTES = 8L * 1024L * 1024L

        private const val ACTION_START_OR_RESUME = "com.zaswix.browser.action.DOWNLOAD_START"
        private const val ACTION_PAUSE = "com.zaswix.browser.action.DOWNLOAD_PAUSE"
        private const val ACTION_CANCEL = "com.zaswix.browser.action.DOWNLOAD_CANCEL"
        private const val EXTRA_DOWNLOAD_ID = "extra_download_id"

        // Kept strictly in memory so session cookies are never written to disk in zaswix_downloads.json.
        private val ephemeralCookies = ConcurrentHashMap<String, String>()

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
