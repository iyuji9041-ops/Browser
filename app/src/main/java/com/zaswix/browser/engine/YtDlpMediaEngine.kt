package com.zaswix.browser.engine

import android.content.Context
import android.webkit.MimeTypeMap
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.zaswix.browser.data.HlsVariant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale

data class YtDlpExtractedMetadata(
    val title: String,
    val posterUrl: String,
    val durationSeconds: Double,
    val variants: List<HlsVariant>,
)

data class YtDlpDownloadResult(
    val outputFile: File,
    val fileName: String,
    val mimeType: String,
    val totalBytes: Long,
)

enum class YtDlpUpdateOutcome {
    UPDATED,
    ALREADY_UP_TO_DATE,
    FAILED,
}

data class YtDlpUpdateResult(
    val outcome: YtDlpUpdateOutcome,
    val version: String? = null,
    val channel: String = "",
    val errorMessage: String = "",
)

/**
 * Lazy wrapper around junkfood02/youtubedl-android (yt-dlp + FFmpeg).
 * Never initializes Python/FFmpeg during cold start; initializes on first video extraction,
 * download, or user-initiated updater check. Supports private-mode (--no-cache-dir),
 * automatic NIGHTLY -> STABLE OTA updates when bundled binary is outdated, and clean
 * subprocess cancellation via destroyProcessById.
 */
object YtDlpMediaEngine {

    private val initMutex = Mutex()
    private val updateMutex = Mutex()

    private const val OTA_PREFS_NAME = "zaswix_ytdlp_ota"
    private const val KEY_LAST_OTA_CHECK_MS = "last_ota_check_ms"
    private const val AUTO_OTA_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val PROGRESS_EMIT_INTERVAL_MS = 1_000L

    @Volatile
    private var initialized: Boolean = false

    const val DEFAULT_VIDEO_SELECTOR =
        "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/best"

    private suspend fun ensureInitialized(context: Context) {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                // Discard any stale Python 3.8 environment directory left by older builds.
                cleanLegacyPythonEnvironment(appCtx)
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                initialized = true
            }
        }
    }

    private fun cleanLegacyPythonEnvironment(context: Context) {
        runCatching {
            val ytdlDir = File(context.noBackupFilesDir, "youtubedl-android")
            val legacyPython = File(ytdlDir, "packages/python/usr/lib/python3.8")
            if (legacyPython.exists()) {
                ytdlDir.deleteRecursively()
            }
        }
    }

    fun getInstalledVersion(context: Context): String? {
        val raw = runCatching {
            YoutubeDL.getInstance().version(context.applicationContext)
        }.getOrNull()?.trim()
        return raw?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    fun getEngineStatusLabel(context: Context): String {
        return formatEngineStatusLabel(getInstalledVersion(context))
    }

    internal fun formatEngineStatusLabel(version: String?): String {
        val clean = version?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        return if (clean != null) {
            "yt-dlp v$clean (Python 3.12)"
        } else {
            "yt-dlp (Bundled • Tap OTA Update)"
        }
    }

    fun isOtaUpdateDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (getInstalledVersion(context) == null) return true
        val prefs = context.applicationContext.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE)
        val lastCheckMs = prefs.getLong(KEY_LAST_OTA_CHECK_MS, 0L)
        return lastCheckMs <= 0L || (nowMs - lastCheckMs) >= AUTO_OTA_INTERVAL_MS
    }

    private fun recordOtaCheckTimestamp(context: Context, nowMs: Long = System.currentTimeMillis()) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_OTA_CHECK_MS, nowMs)
                .apply()
        }
    }

    /**
     * Canonicalizes watch URLs (stripping playlist/tracking parameters such as ?si=, &list=,
     * &index= on YouTube and tracking queries on social platforms) so yt-dlp resolves a single video fast.
     */
    fun sanitizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = parsed.scheme?.lowercase(Locale.US)?.takeIf { it == "http" || it == "https" } ?: return trimmed
        val host = parsed.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return trimmed
        val path = parsed.path.orEmpty()
        val rawQuery = parsed.rawQuery.orEmpty()

        return when {
            host == "youtu.be" -> {
                val id = path.trim('/').substringBefore('/')
                if (id.isNotEmpty()) "https://www.youtube.com/watch?v=$id" else trimmed
            }
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" -> {
                when {
                    path.startsWith("/shorts/") -> {
                        val id = path.removePrefix("/shorts/").substringBefore('/').substringBefore('?')
                        if (id.isNotEmpty()) "https://www.youtube.com/watch?v=$id" else trimmed
                    }
                    path.startsWith("/live/") -> {
                        val id = path.removePrefix("/live/").substringBefore('/').substringBefore('?')
                        if (id.isNotEmpty()) "https://www.youtube.com/watch?v=$id" else trimmed
                    }
                    else -> {
                        val vParam = rawQuery.split('&')
                            .firstOrNull { it.startsWith("v=") }
                            ?.substringAfter("v=")
                            ?.substringBefore('&')
                            .orEmpty()
                        if (vParam.isNotEmpty()) "https://www.youtube.com/watch?v=$vParam" else trimmed
                    }
                }
            }
            host == "x.com" || host == "twitter.com" || host == "mobile.twitter.com" -> {
                if (path.contains("/status/")) "$scheme://$host$path" else trimmed
            }
            else -> trimmed
        }
    }

    internal fun looksLikeRequestedFormatUnavailable(message: String?): Boolean {
        val lower = message?.lowercase(Locale.US).orEmpty()
        return lower.contains("requested format is not available") ||
            lower.contains("no video formats found")
    }

    internal fun looksLikeOutdatedExtractorError(message: String?): Boolean {
        val lower = message?.lowercase(Locale.US).orEmpty()
        if (lower.isBlank()) return false
        return lower.contains("older than") ||
            lower.contains("update yt-dlp") ||
            lower.contains("please update") ||
            lower.contains("unable to extract") ||
            lower.contains("n challenge") ||
            lower.contains("nsig") ||
            lower.contains("signature extraction") ||
            lower.contains("http error 403")
    }

    internal fun formatNetscapeCookieContents(pageUrl: String, rawCookie: String): String {
        val host = runCatching { URI(pageUrl).host?.trim().orEmpty() }.getOrDefault("")
        if (host.isEmpty() || rawCookie.isBlank()) return ""
        val domain = if (host.startsWith(".")) host else ".$host"
        val isHttps = pageUrl.startsWith("https://", ignoreCase = true)
        val secureFlag = if (isHttps) "TRUE" else "FALSE"

        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        var count = 0
        rawCookie.split(';').forEach { pair ->
            val trimmed = pair.trim()
            val eqIdx = trimmed.indexOf('=')
            if (eqIdx > 0) {
                val name = trimmed.substring(0, eqIdx).trim()
                val value = trimmed.substring(eqIdx + 1).trim()
                if (name.isNotEmpty() && !name.contains('\t') && !name.contains('\n')) {
                    sb.append(domain)
                        .append('\t')
                        .append("TRUE")
                        .append('\t')
                        .append('/')
                        .append('\t')
                        .append(secureFlag)
                        .append('\t')
                        .append("2147483647")
                        .append('\t')
                        .append(name)
                        .append('\t')
                        .append(value.replace("\r", "").replace("\n", ""))
                        .append('\n')
                    count++
                }
            }
        }
        return if (count > 0) sb.toString() else ""
    }

    private fun createTempCookieFile(context: Context, pageUrl: String, rawCookie: String?): File? {
        if (rawCookie.isNullOrBlank()) return null
        val content = formatNetscapeCookieContents(pageUrl, rawCookie)
        if (content.isEmpty()) return null
        return runCatching {
            val dir = File(context.applicationContext.cacheDir, "ytdlp_tmp").apply { mkdirs() }
            File.createTempFile("cookies_", ".txt", dir).apply {
                writeText(content)
            }
        }.getOrNull()
    }

    suspend fun fetchVideoMetadata(
        context: Context,
        pageUrl: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        isPrivate: Boolean,
    ): Result<YtDlpExtractedMetadata> = withContext(Dispatchers.IO) {
        val cleanUrl = sanitizeUrl(pageUrl)
        val firstAttempt = runMetadataFetch(
            context = context,
            cleanUrl = cleanUrl,
            userAgent = userAgent,
            cookie = cookie,
            referer = referer,
            isPrivate = isPrivate,
        )
        val firstError = firstAttempt.exceptionOrNull()
        if (firstError != null && looksLikeOutdatedExtractorError(firstError.message)) {
            // Auto-upgrade yt-dlp once on extractor/version failures and retry immediately.
            val updateRes = updateExtractorResult(context)
            if (updateRes.outcome == YtDlpUpdateOutcome.UPDATED) {
                return@withContext runMetadataFetch(
                    context = context,
                    cleanUrl = cleanUrl,
                    userAgent = userAgent,
                    cookie = cookie,
                    referer = referer,
                    isPrivate = isPrivate,
                )
            }
        }
        firstAttempt
    }

    private suspend fun runMetadataFetch(
        context: Context,
        cleanUrl: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        isPrivate: Boolean,
    ): Result<YtDlpExtractedMetadata> = runCatching {
        ensureInitialized(context)
        val cookieFile = createTempCookieFile(context, cleanUrl, cookie)
        try {
            val request = YoutubeDLRequest(cleanUrl).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--socket-timeout", "15")
                addOption("--retries", "3")
                addOption("--extractor-retries", "3")
                if (isPrivate) {
                    addOption("--no-cache-dir")
                }
                if (userAgent.isNotBlank()) {
                    addOption("--user-agent", userAgent)
                }
                if (referer.isNotBlank()) {
                    addOption("--referer", referer)
                }
                if (cookieFile != null && cookieFile.exists()) {
                    addOption("--cookies", cookieFile.absolutePath)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            val title = info.title?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val poster = info.thumbnail?.trim()?.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            }.orEmpty()
            val duration = info.duration.toDouble().let { if (it > 0.0) it else -1.0 }
            val variants = buildVariantsFromVideoFormats(cleanUrl, info.formats.orEmpty())
            YtDlpExtractedMetadata(
                title = title,
                posterUrl = poster,
                durationSeconds = duration,
                variants = variants,
            )
        } finally {
            runCatching { cookieFile?.delete() }
        }
    }

    suspend fun downloadWithYtDlp(
        context: Context,
        pageUrl: String,
        formatSelector: String,
        audioFormat: String,
        workDir: File,
        userAgent: String,
        cookie: String?,
        referer: String,
        isPrivate: Boolean,
        processId: String,
        onProgress: suspend (progressPercent: Int, stagingBytes: Long) -> Unit,
    ): YtDlpDownloadResult = withContext(Dispatchers.IO) {
        val cleanUrl = sanitizeUrl(pageUrl)
        // If yt-dlp has never been OTA-updated yet (bundled AAR binary), pull the latest extractor
        // before attempting download so YouTube doesn't reject/warn on an outdated binary.
        if (getInstalledVersion(context) == null) {
            runCatching { updateExtractorResult(context) }
        }
        try {
            executeYtDlpDownload(
                context = context,
                cleanUrl = cleanUrl,
                formatSelector = formatSelector,
                audioFormat = audioFormat,
                forceMergeMp4 = true,
                workDir = workDir,
                userAgent = userAgent,
                cookie = cookie,
                referer = referer,
                isPrivate = isPrivate,
                processId = processId,
                onProgress = onProgress,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            val cleanAudioExt = audioFormat.trim().lowercase(Locale.US)
            if (looksLikeRequestedFormatUnavailable(err.message) &&
                cleanAudioExt.isEmpty() &&
                formatSelector.trim() != "best"
            ) {
                // [generic] and single-stream HLS/MP4 sites often omit height metadata; retry with
                // plain "-f best" and without forcing --merge-output-format mp4.
                workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
                return@withContext executeYtDlpDownload(
                    context = context,
                    cleanUrl = cleanUrl,
                    formatSelector = "best",
                    audioFormat = audioFormat,
                    forceMergeMp4 = false,
                    workDir = workDir,
                    userAgent = userAgent,
                    cookie = cookie,
                    referer = referer,
                    isPrivate = isPrivate,
                    processId = processId,
                    onProgress = onProgress,
                )
            }
            if (looksLikeOutdatedExtractorError(err.message)) {
                val updateRes = runCatching { updateExtractorResult(context) }.getOrNull()
                if (updateRes?.outcome == YtDlpUpdateOutcome.UPDATED) {
                    workDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
                    return@withContext executeYtDlpDownload(
                        context = context,
                        cleanUrl = cleanUrl,
                        formatSelector = formatSelector,
                        audioFormat = audioFormat,
                        forceMergeMp4 = true,
                        workDir = workDir,
                        userAgent = userAgent,
                        cookie = cookie,
                        referer = referer,
                        isPrivate = isPrivate,
                        processId = processId,
                        onProgress = onProgress,
                    )
                }
            }
            throw err
        }
    }

    private suspend fun executeYtDlpDownload(
        context: Context,
        cleanUrl: String,
        formatSelector: String,
        audioFormat: String,
        forceMergeMp4: Boolean,
        workDir: File,
        userAgent: String,
        cookie: String?,
        referer: String,
        isPrivate: Boolean,
        processId: String,
        onProgress: suspend (progressPercent: Int, stagingBytes: Long) -> Unit,
    ): YtDlpDownloadResult {
        ensureInitialized(context)
        if (!workDir.exists()) {
            workDir.mkdirs()
        }

        val cleanAudioExt = audioFormat.trim().lowercase(Locale.US)
        val cookieFile = createTempCookieFile(context, cleanUrl, cookie)
        val request = YoutubeDLRequest(cleanUrl).apply {
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-mtime")
            addOption("--restrict-filenames")
            addOption("-N", "4")
            addOption("--retries", "8")
            addOption("--fragment-retries", "8")
            addOption("--extractor-retries", "3")
            addOption("--socket-timeout", "15")
            addOption("-o", "${workDir.absolutePath}/%(title).80s.%(ext)s")
            if (isPrivate) {
                addOption("--no-cache-dir")
            }
            if (userAgent.isNotBlank()) {
                addOption("--user-agent", userAgent)
            }
            if (referer.isNotBlank()) {
                addOption("--referer", referer)
            }
            if (cookieFile != null && cookieFile.exists()) {
                addOption("--cookies", cookieFile.absolutePath)
            }
            if (cleanAudioExt.isNotEmpty()) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", cleanAudioExt)
            } else {
                addOption("-f", formatSelector.ifBlank { DEFAULT_VIDEO_SELECTOR })
                if (forceMergeMp4) {
                    addOption("--merge-output-format", "mp4")
                }
            }
        }

        val progressChannel = Channel<Int>(Channel.CONFLATED)
        var lastEmitMs = 0L
        try {
            coroutineScope {
                val progressJob = launch(Dispatchers.IO) {
                    for (pct in progressChannel) {
                        val bytesOnDisk = workDir.walkTopDown()
                            .filter { it.isFile }
                            .sumOf { it.length() }
                        onProgress(pct, bytesOnDisk)
                    }
                }
                try {
                    YoutubeDL.getInstance().execute(request, processId) { progress, _, _ ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS || progress >= 99.5f) {
                            lastEmitMs = now
                            val pct = if (progress >= 0f) progress.toInt().coerceIn(0, 100) else -1
                            progressChannel.trySend(pct)
                        }
                    }
                } finally {
                    progressChannel.close()
                    progressJob.join()
                }
            }
        } catch (ce: CancellationException) {
            cancelProcess(processId)
            throw ce
        } catch (ie: InterruptedException) {
            cancelProcess(processId)
            throw CancellationException("Download cancelled", ie)
        } finally {
            progressChannel.close()
            runCatching { cookieFile?.delete() }
        }

        val outputFile = workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    !file.name.endsWith(".part", ignoreCase = true) &&
                    !file.name.endsWith(".ytdl", ignoreCase = true) &&
                    !file.name.endsWith(".temp", ignoreCase = true) &&
                    file.length() > 0L
            }
            ?.maxByOrNull { it.length() }
            ?: throw IOException("yt-dlp finished without a playable output file")

        val mime = detectOutputMimeType(outputFile.name)
        return YtDlpDownloadResult(
            outputFile = outputFile,
            fileName = outputFile.name,
            mimeType = mime,
            totalBytes = outputFile.length(),
        )
    }

    fun cancelProcess(processId: String) {
        if (!initialized || processId.isBlank()) return
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }
    }

    suspend fun updateExtractor(context: Context): YtDlpUpdateOutcome =
        updateExtractorResult(context).outcome

    /**
     * Checks Nightly first (daily YouTube extractor/cipher fixes) and falls back to Stable if
     * Nightly fails, returning the resolved outcome and installed yt-dlp version tag.
     */
    suspend fun updateExtractorResult(context: Context): YtDlpUpdateResult = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            val appCtx = context.applicationContext
            val initError = runCatching { ensureInitialized(appCtx) }.exceptionOrNull()
            if (initError != null) {
                return@withLock YtDlpUpdateResult(
                    outcome = YtDlpUpdateOutcome.FAILED,
                    version = getInstalledVersion(appCtx),
                    errorMessage = initError.localizedMessage ?: "Engine init failed",
                )
            }

            val channels = listOf(
                "NIGHTLY" to YoutubeDL.UpdateChannel.NIGHTLY,
                "STABLE" to YoutubeDL.UpdateChannel.STABLE,
            )
            var lastError = ""
            for ((channelName, channel) in channels) {
                val statusResult = runCatching {
                    YoutubeDL.getInstance().updateYoutubeDL(appCtx, channel)
                }
                if (statusResult.isSuccess) {
                    recordOtaCheckTimestamp(appCtx)
                    val version = getInstalledVersion(appCtx)
                    val outcome = when (statusResult.getOrNull()) {
                        YoutubeDL.UpdateStatus.DONE -> YtDlpUpdateOutcome.UPDATED
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> YtDlpUpdateOutcome.ALREADY_UP_TO_DATE
                        else -> YtDlpUpdateOutcome.ALREADY_UP_TO_DATE
                    }
                    return@withLock YtDlpUpdateResult(
                        outcome = outcome,
                        version = version,
                        channel = channelName,
                    )
                } else {
                    lastError = statusResult.exceptionOrNull()?.localizedMessage.orEmpty()
                }
            }
            YtDlpUpdateResult(
                outcome = YtDlpUpdateOutcome.FAILED,
                version = getInstalledVersion(appCtx),
                errorMessage = lastError.ifBlank { "Network or GitHub release check failed" },
            )
        }
    }

    fun defaultPresets(pageUrl: String): List<HlsVariant> {
        return listOf(
            HlsVariant(
                url = pageUrl,
                label = "Best Quality (MP4)",
                formatSelector = DEFAULT_VIDEO_SELECTOR,
            ),
            HlsVariant(
                url = pageUrl,
                label = "1080p Full HD",
                resolution = "1080p",
                formatSelector = videoSelectorForMaxHeight(1080),
            ),
            HlsVariant(
                url = pageUrl,
                label = "720p HD",
                resolution = "720p",
                formatSelector = videoSelectorForMaxHeight(720),
            ),
            HlsVariant(
                url = pageUrl,
                label = "480p SD",
                resolution = "480p",
                formatSelector = videoSelectorForMaxHeight(480),
            ),
            HlsVariant(
                url = pageUrl,
                label = "360p",
                resolution = "360p",
                formatSelector = videoSelectorForMaxHeight(360),
            ),
            HlsVariant(
                url = pageUrl,
                label = "Audio Only (M4A)",
                formatSelector = "bestaudio/best",
                audioFormat = "m4a",
            ),
            HlsVariant(
                url = pageUrl,
                label = "Audio Only (MP3)",
                formatSelector = "bestaudio/best",
                audioFormat = "mp3",
            ),
        )
    }

    internal data class YtDlpFormatSummary(
        val vcodec: String,
        val acodec: String,
        val height: Int,
        val sizeBytes: Long,
    )

    internal fun buildVariantsFromVideoFormats(
        pageUrl: String,
        formats: List<VideoFormat>,
    ): List<HlsVariant> {
        val summaries = formats.map { fmt ->
            val size = fmt.fileSize.takeIf { it > 0L }
                ?: fmt.fileSizeApproximate.takeIf { it > 0L }
                ?: 0L
            YtDlpFormatSummary(
                vcodec = fmt.vcodec.orEmpty(),
                acodec = fmt.acodec.orEmpty(),
                height = fmt.height,
                sizeBytes = size,
            )
        }
        return buildVariantsFromFormatSummaries(pageUrl, summaries)
    }

    internal fun buildVariantsFromFormatSummaries(
        pageUrl: String,
        formats: List<YtDlpFormatSummary>,
    ): List<HlsVariant> {
        var bestAudioSize = 0L
        val maxVideoSizeByHeight = linkedMapOf<Int, Long>()

        for (fmt in formats) {
            val vcodec = fmt.vcodec
            val acodec = fmt.acodec
            val size = fmt.sizeBytes

            val isAudioOnly = vcodec.equals("none", ignoreCase = true) && !acodec.equals("none", ignoreCase = true)
            if (isAudioOnly) {
                if (size > bestAudioSize) {
                    bestAudioSize = size
                }
                continue
            }

            val height = fmt.height
            if (height >= 144) {
                val prev = maxVideoSizeByHeight[height] ?: 0L
                val combinedSize = if (acodec.equals("none", ignoreCase = true) && size > 0L && bestAudioSize > 0L) {
                    size + bestAudioSize
                } else {
                    size
                }
                if (combinedSize >= prev) {
                    maxVideoSizeByHeight[height] = combinedSize
                }
            }
        }

        if (maxVideoSizeByHeight.isEmpty()) {
            return defaultPresets(pageUrl)
        }

        val sortedHeights = maxVideoSizeByHeight.keys
            .filter { it in 144..4320 }
            .sortedDescending()
            .take(8)

        val videoVariants = sortedHeights.map { h ->
            val approxBytes = maxVideoSizeByHeight[h] ?: 0L
            val approxLabel = formatApproxSize(approxBytes)
            val label = if (approxLabel.isNotEmpty()) "${h}p MP4 • $approxLabel" else "${h}p MP4"
            HlsVariant(
                url = pageUrl,
                resolution = "${h}p",
                label = label,
                formatSelector = videoSelectorForMaxHeight(h),
            )
        }

        val audioSizeLabel = formatApproxSize(bestAudioSize)
        val audioM4aLabel = if (audioSizeLabel.isNotEmpty()) "Audio Only (M4A) • $audioSizeLabel" else "Audio Only (M4A)"
        val audioMp3Label = "Audio Only (MP3)"

        return videoVariants + listOf(
            HlsVariant(
                url = pageUrl,
                label = audioM4aLabel,
                formatSelector = "bestaudio/best",
                audioFormat = "m4a",
            ),
            HlsVariant(
                url = pageUrl,
                label = audioMp3Label,
                formatSelector = "bestaudio/best",
                audioFormat = "mp3",
            ),
        )
    }

    internal fun videoSelectorForMaxHeight(height: Int): String {
        return "bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best[ext=mp4]/best"
    }

    internal fun formatApproxSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "~%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.US, "~%.1f MB", mb)
        }
    }

    /**
     * Recognizes watch/post URLs on major video platforms so the floating download button can
     * appear even on MSE / SPA watch routes before an HTML5 <video> fallback element mounts.
     */
    fun isKnownVideoPlatformUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return false
        val path = parsed.path?.lowercase(Locale.US).orEmpty()
        val query = parsed.query?.lowercase(Locale.US).orEmpty()

        return when {
            host == "youtu.be" -> path.length > 1
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" -> {
                (path == "/watch" && query.contains("v=")) ||
                    path.startsWith("/shorts/") ||
                    path.startsWith("/live/")
            }
            host == "vimeo.com" -> Regex("^/\\d+").containsMatchIn(path)
            host == "dailymotion.com" -> path.startsWith("/video/")
            host == "dai.ly" -> path.length > 1
            host == "twitch.tv" || host == "m.twitch.tv" -> {
                path.startsWith("/videos/") || path.contains("/clip/")
            }
            host == "tiktok.com" || host.endsWith(".tiktok.com") -> path.contains("/video/")
            host == "instagram.com" -> {
                path.startsWith("/reel/") || path.startsWith("/reels/") || path.startsWith("/p/") || path.startsWith("/tv/")
            }
            host == "facebook.com" || host == "m.facebook.com" || host == "fb.watch" -> {
                host == "fb.watch" || path.startsWith("/watch") || path.startsWith("/reel/") || path.contains("/videos/")
            }
            host == "x.com" || host == "twitter.com" || host == "mobile.twitter.com" -> path.contains("/status/")
            host == "reddit.com" || host == "old.reddit.com" -> path.contains("/comments/")
            host == "soundcloud.com" || host == "m.soundcloud.com" -> {
                path.count { it == '/' } >= 2 && !path.startsWith("/discover") && !path.startsWith("/search")
            }
            else -> false
        }
    }

    internal fun detectOutputMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val fromAndroid = runCatching {
            MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext)
        }.getOrNull()
        if (!fromAndroid.isNullOrBlank()) return fromAndroid
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "opus", "ogg" -> "audio/ogg"
            else -> "video/mp4"
        }
    }
}
