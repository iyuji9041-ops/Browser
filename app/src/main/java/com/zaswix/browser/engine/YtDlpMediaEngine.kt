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

/**
 * Lazy wrapper around junkfood02/youtubedl-android (yt-dlp + FFmpeg).
 * Never initializes Python/FFmpeg during cold start; initializes on first video extraction,
 * download, or user-initiated updater check. Supports private-mode (--no-cache-dir) and
 * clean subprocess cancellation via destroyProcessById.
 */
object YtDlpMediaEngine {

    private val initMutex = Mutex()

    @Volatile
    private var initialized: Boolean = false

    const val DEFAULT_VIDEO_SELECTOR =
        "bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"

    private suspend fun ensureInitialized(context: Context) {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(Dispatchers.IO) {
                val appCtx = context.applicationContext
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                initialized = true
            }
        }
    }

    suspend fun fetchVideoMetadata(
        context: Context,
        pageUrl: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        isPrivate: Boolean,
    ): Result<YtDlpExtractedMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            ensureInitialized(context)
            val request = YoutubeDLRequest(pageUrl).apply {
                addOption("--no-playlist")
                if (isPrivate) {
                    addOption("--no-cache-dir")
                }
                if (userAgent.isNotBlank()) {
                    addOption("--user-agent", userAgent)
                }
                if (referer.isNotBlank()) {
                    addOption("--referer", referer)
                }
                if (!cookie.isNullOrBlank()) {
                    addOption("--add-header", "Cookie:$cookie")
                }
            }
            val info = YoutubeDL.getInstance().getInfo(request)
            val title = info.title?.trim()?.takeIf { it.isNotEmpty() }.orEmpty()
            val poster = info.thumbnail?.trim()?.takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            }.orEmpty()
            val duration = info.duration.toDouble().let { if (it > 0.0) it else -1.0 }
            val variants = buildVariantsFromVideoFormats(pageUrl, info.formats.orEmpty())
            YtDlpExtractedMetadata(
                title = title,
                posterUrl = poster,
                durationSeconds = duration,
                variants = variants,
            )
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
        ensureInitialized(context)
        if (!workDir.exists()) {
            workDir.mkdirs()
        }

        val cleanAudioExt = audioFormat.trim().lowercase(Locale.US)
        val request = YoutubeDLRequest(pageUrl).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--restrict-filenames")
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
            if (!cookie.isNullOrBlank()) {
                addOption("--add-header", "Cookie:$cookie")
            }
            if (cleanAudioExt.isNotEmpty()) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", cleanAudioExt)
            } else {
                addOption("-f", formatSelector.ifBlank { DEFAULT_VIDEO_SELECTOR })
                addOption("--merge-output-format", "mp4")
            }
        }

        var lastEmitMs = 0L
        try {
            YoutubeDL.getInstance().execute(request, processId) { progress, _, _ ->
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 250L || progress >= 99.5f) {
                    lastEmitMs = now
                    val pct = if (progress >= 0f) progress.toInt().coerceIn(0, 100) else -1
                    val bytesOnDisk = workDir.walkTopDown()
                        .filter { it.isFile }
                        .sumOf { it.length() }
                    kotlinx.coroutines.runBlocking {
                        onProgress(pct, bytesOnDisk)
                    }
                }
            }
        } catch (ce: CancellationException) {
            cancelProcess(processId)
            throw ce
        } catch (ie: InterruptedException) {
            cancelProcess(processId)
            throw CancellationException("Download cancelled", ie)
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
        YtDlpDownloadResult(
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

    suspend fun updateExtractor(context: Context): YtDlpUpdateOutcome = withContext(Dispatchers.IO) {
        runCatching {
            ensureInitialized(context)
            when (YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext, YoutubeDL.UpdateChannel.STABLE)) {
                YoutubeDL.UpdateStatus.DONE -> YtDlpUpdateOutcome.UPDATED
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> YtDlpUpdateOutcome.ALREADY_UP_TO_DATE
                else -> YtDlpUpdateOutcome.FAILED
            }
        }.getOrDefault(YtDlpUpdateOutcome.FAILED)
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
        return "bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]"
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
