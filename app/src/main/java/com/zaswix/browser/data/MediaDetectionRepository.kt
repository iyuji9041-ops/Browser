package com.zaswix.browser.data

import android.content.Context
import com.zaswix.browser.engine.RawDetectedMedia
import com.zaswix.browser.engine.YtDlpMediaEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class DetectedMediaType(val chipLabel: String) {
    MP4("MP4"),
    MP3("MP3"),
    AUDIO("AUDIO"),
    VIDEO("VIDEO"),
    HLS("HLS"),
    DASH("DASH"),
    YTDLP("VIDEO"),
}

data class HlsVariant(
    val url: String,
    val bandwidth: Long = -1L,
    val resolution: String = "",
    val label: String,
    val formatSelector: String = "",
    val audioFormat: String = "",
)

data class DetectedMedia(
    val id: String = UUID.randomUUID().toString(),
    val tabId: String,
    val url: String,
    val kind: String,
    val mediaType: DetectedMediaType,
    val title: String,
    val poster: String = "",
    val pageUrl: String = "",
    val frameUrl: String = "",
    val referer: String = "",
    val userAgent: String = "",
    val contentType: String = "",
    val contentLength: Long = -1L,
    val durationSeconds: Double = -1.0,
    val drm: Boolean = false,
    val isPrivate: Boolean = false,
    val playbackStarted: Boolean = false,
    val hlsVariants: List<HlsVariant> = emptyList(),
    val isHlsMaster: Boolean = false,
    val isExtractorEnriched: Boolean = false,
    val isEnrichingFormats: Boolean = false,
    val enrichmentError: String = "",
) {
    val isDownloadable: Boolean
        get() = !drm
}

sealed interface HlsPlaylistInfo {
    data class Master(
        val variants: List<HlsVariant>,
        val hasUnsupportedDrm: Boolean = false,
    ) : HlsPlaylistInfo

    data class Media(
        val totalDurationSeconds: Double,
        val hasUnsupportedDrm: Boolean = false,
    ) : HlsPlaylistInfo
}

/**
 * In-memory per-tab repository for detected page media.
 * Probes candidates with HEAD (Content-Type & Content-Length >= 150 KB for direct files)
 * and parses HLS master/media playlists. Keeps private-tab detections strictly ephemeral in memory.
 */
class MediaDetectionRepository(
    private val cookieProvider: suspend (url: String, isPrivate: Boolean) -> String? = { _, _ -> null },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val _mediaByTab = MutableStateFlow<Map<String, List<DetectedMedia>>>(emptyMap())
    val mediaByTab: StateFlow<Map<String, List<DetectedMedia>>> = _mediaByTab.asStateFlow()

    private val _playbackStartedTabs = MutableStateFlow<Set<String>>(emptySet())
    val playbackStartedTabs: StateFlow<Set<String>> = _playbackStartedTabs.asStateFlow()

    // Incremented on main-frame navigation / tab close so stale background probes cannot repopulate.
    private val tabEpochs = ConcurrentHashMap<String, Long>()
    private val activeProbes = ConcurrentHashMap<String, Job>()

    fun clearTab(tabId: String) {
        tabEpochs.compute(tabId) { _, prev -> (prev ?: 0L) + 1L }
        val prefix = "$tabId|"
        activeProbes.keys.filter { it.startsWith(prefix) }.forEach { key ->
            activeProbes.remove(key)?.cancel()
        }
        _mediaByTab.update { it - tabId }
        _playbackStartedTabs.update { it - tabId }
    }

    fun trimInactiveTabs(activeTabId: String?) {
        val staleTabs = _mediaByTab.value.keys.filter { it != activeTabId }
        staleTabs.forEach { clearTab(it) }
    }

    fun markPlaybackStarted(tabId: String) {
        _playbackStartedTabs.update { it + tabId }
    }

    fun onCandidateDetected(raw: RawDetectedMedia) {
        val cleanUrl = raw.url.trim()
        if (!isSupportedHttpUrl(cleanUrl)) return
        if (raw.playbackStarted) {
            markPlaybackStarted(raw.tabId)
        }

        val epoch = tabEpochs.getOrPut(raw.tabId) { 0L }
        val existingList = _mediaByTab.value[raw.tabId].orEmpty()
        val existing = existingList.firstOrNull { it.url == cleanUrl }

        if (raw.drm) {
            // Protected EME content is surfaced immediately (never downloadable) and skips probing.
            val protectedItem = (existing ?: createInitialItem(raw)).copy(
                drm = true,
                playbackStarted = raw.playbackStarted || (existing?.playbackStarted == true),
            )
            upsertMediaForTab(raw.tabId, epoch, protectedItem)
            return
        }

        if (existing != null) {
            var updated = existing
            if (raw.playbackStarted && !updated.playbackStarted) {
                updated = updated.copy(playbackStarted = true)
            }
            if (raw.kind == "ytdlp") {
                val incomingTitle = raw.title.trim()
                if (incomingTitle.isNotEmpty() && !updated.isExtractorEnriched) {
                    updated = updated.copy(title = incomingTitle)
                }
                if (raw.poster.isNotBlank() && updated.poster.isBlank()) {
                    updated = updated.copy(poster = raw.poster)
                }
                if (raw.durationSeconds > 0.0 && updated.durationSeconds <= 0.0) {
                    updated = updated.copy(durationSeconds = raw.durationSeconds)
                }
                if (raw.userAgent.isNotBlank() && updated.userAgent.isBlank()) {
                    updated = updated.copy(userAgent = raw.userAgent)
                }
            }
            if (updated != existing) {
                upsertMediaForTab(raw.tabId, epoch, updated)
            }
            return
        }

        if (raw.kind == "ytdlp") {
            // MSE/watch-page candidates resolve via yt-dlp on-demand when the user opens the
            // media sheet rather than running Python extraction on every page navigation.
            val item = createInitialItem(raw).copy(
                mediaType = DetectedMediaType.YTDLP,
                hlsVariants = YtDlpMediaEngine.defaultPresets(cleanUrl),
            )
            upsertMediaForTab(raw.tabId, epoch, item)
            return
        }

        val probeKey = "${raw.tabId}|$cleanUrl"
        if (activeProbes[probeKey]?.isActive == true) return

        val job = scope.launch {
            try {
                val probed = probeCandidate(raw) ?: return@launch
                upsertMediaForTab(raw.tabId, epoch, probed)
            } catch (_: CancellationException) {
                // Tab navigated or closed before probe completed.
            } catch (_: Throwable) {
                // Ignore transient probe failures silently.
            } finally {
                activeProbes.remove(probeKey)
            }
        }
        activeProbes[probeKey] = job
    }

    fun updateTitleForPage(tabId: String, pageUrl: String, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        val epoch = tabEpochs[tabId] ?: 0L
        val current = _mediaByTab.value[tabId].orEmpty()
        current.filter {
            it.mediaType == DetectedMediaType.YTDLP &&
                !it.isExtractorEnriched &&
                (it.url == pageUrl || it.pageUrl == pageUrl)
        }.forEach { item ->
            upsertMediaForTab(tabId, epoch, item.copy(title = clean))
        }
    }

    /**
     * Fetches exact resolutions, file sizes, thumbnail, and duration via yt-dlp when the user
     * opens DetectedMediaSheet on a watch/MSE page. Guarded by tab epoch so navigation discards stale results.
     */
    fun enrichYtDlpForTab(tabId: String, context: Context, forceRetry: Boolean = false) {
        val candidates = _mediaByTab.value[tabId].orEmpty()
            .filter {
                it.mediaType == DetectedMediaType.YTDLP &&
                    !it.drm &&
                    !it.isEnrichingFormats &&
                    (forceRetry || !it.isExtractorEnriched)
            }
        if (candidates.isEmpty()) return

        val epoch = tabEpochs.getOrPut(tabId) { 0L }
        candidates.forEach { item ->
            val probeKey = "$tabId|ytdlp_enrich|${item.url}"
            if (activeProbes[probeKey]?.isActive == true) return@forEach

            upsertMediaForTab(
                tabId,
                epoch,
                item.copy(isEnrichingFormats = true, enrichmentError = ""),
            )
            val job = scope.launch {
                try {
                    val cookie = runCatching { cookieProvider(item.url, item.isPrivate) }.getOrNull()
                    val metaResult = YtDlpMediaEngine.fetchVideoMetadata(
                        context = context,
                        pageUrl = item.url,
                        userAgent = item.userAgent,
                        cookie = cookie,
                        referer = item.referer,
                        isPrivate = item.isPrivate,
                    )
                    val latest = _mediaByTab.value[tabId].orEmpty().firstOrNull { it.url == item.url } ?: item
                    metaResult.fold(
                        onSuccess = { meta ->
                            upsertMediaForTab(
                                tabId,
                                epoch,
                                latest.copy(
                                    title = meta.title.ifBlank { latest.title },
                                    poster = meta.posterUrl.ifBlank { latest.poster },
                                    durationSeconds = if (meta.durationSeconds > 0.0) meta.durationSeconds else latest.durationSeconds,
                                    hlsVariants = if (meta.variants.isNotEmpty()) meta.variants else latest.hlsVariants,
                                    isExtractorEnriched = true,
                                    isEnrichingFormats = false,
                                    enrichmentError = "",
                                ),
                            )
                        },
                        onFailure = { error ->
                            upsertMediaForTab(
                                tabId,
                                epoch,
                                latest.copy(
                                    isEnrichingFormats = false,
                                    enrichmentError = error.localizedMessage.orEmpty().take(140),
                                ),
                            )
                        },
                    )
                } catch (_: CancellationException) {
                    // Tab navigated or closed.
                } finally {
                    activeProbes.remove(probeKey)
                }
            }
            activeProbes[probeKey] = job
        }
    }

    private fun upsertMediaForTab(
        tabId: String,
        expectedEpoch: Long,
        item: DetectedMedia,
    ) {
        if ((tabEpochs[tabId] ?: 0L) != expectedEpoch) return
        _mediaByTab.update { current ->
            if ((tabEpochs[tabId] ?: 0L) != expectedEpoch) return@update current
            val list = current[tabId].orEmpty()
            val idx = list.indexOfFirst { it.url == item.url }
            val updated = if (idx >= 0) {
                list.toMutableList().apply { set(idx, item) }
            } else {
                if (list.size >= MAX_MEDIA_PER_TAB) return@update current
                list + item
            }
            current + (tabId to updated)
        }
    }

    private suspend fun probeCandidate(raw: RawDetectedMedia): DetectedMedia? {
        val referer = raw.frameUrl.ifBlank { raw.pageUrl }
        val cookie = runCatching { cookieProvider(raw.url, raw.isPrivate) }.getOrNull()
        val probe = executeHeadProbe(
            initialUrl = raw.url,
            userAgent = raw.userAgent,
            referer = referer,
            cookie = cookie,
        )

        val resolvedUrl = probe?.finalUrl ?: raw.url
        val contentType = probe?.contentType.orEmpty()
        val contentLength = probe?.contentLength ?: -1L
        val statusCode = probe?.statusCode ?: -1

        if (statusCode in 400..599 && statusCode != 405 && statusCode != 501) {
            return null
        }
        if (!isSupportedMediaContentType(contentType, resolvedUrl)) {
            return null
        }

        val mediaType = resolveMediaType(contentType, resolvedUrl, raw.kind)
        if (mediaType != DetectedMediaType.HLS &&
            mediaType != DetectedMediaType.DASH &&
            !isAcceptableDirectFileSize(contentLength)
        ) {
            return null
        }

        var hlsVariants = emptyList<HlsVariant>()
        var isHlsMaster = false
        var durationSeconds = raw.durationSeconds
        var hasDrm = raw.drm

        if (mediaType == DetectedMediaType.HLS) {
            val playlistText = fetchTextBody(
                initialUrl = resolvedUrl,
                userAgent = raw.userAgent,
                referer = referer,
                cookie = cookie,
            )
            if (playlistText != null) {
                when (val parsed = parseHlsPlaylist(playlistText, resolvedUrl)) {
                    is HlsPlaylistInfo.Master -> {
                        isHlsMaster = true
                        hlsVariants = parsed.variants
                        hasDrm = hasDrm || parsed.hasUnsupportedDrm
                    }

                    is HlsPlaylistInfo.Media -> {
                        if (parsed.totalDurationSeconds > 0.0) {
                            durationSeconds = parsed.totalDurationSeconds
                        }
                        hasDrm = hasDrm || parsed.hasUnsupportedDrm
                    }
                }
            }
        }

        return createInitialItem(raw).copy(
            url = resolvedUrl,
            mediaType = mediaType,
            referer = referer,
            contentType = contentType,
            contentLength = contentLength,
            durationSeconds = durationSeconds,
            drm = hasDrm,
            hlsVariants = hlsVariants,
            isHlsMaster = isHlsMaster,
        )
    }

    private fun createInitialItem(raw: RawDetectedMedia): DetectedMedia {
        val mediaType = resolveMediaType("", raw.url, raw.kind)
        return DetectedMedia(
            tabId = raw.tabId,
            url = raw.url,
            kind = raw.kind,
            mediaType = mediaType,
            title = raw.title.trim().ifBlank { fallbackTitleFromUrl(raw.url) },
            poster = raw.poster,
            pageUrl = raw.pageUrl,
            frameUrl = raw.frameUrl,
            referer = raw.frameUrl.ifBlank { raw.pageUrl },
            userAgent = raw.userAgent,
            durationSeconds = raw.durationSeconds,
            drm = raw.drm,
            isPrivate = raw.isPrivate,
            playbackStarted = raw.playbackStarted,
        )
    }

    private data class HeadProbeResult(
        val finalUrl: String,
        val statusCode: Int,
        val contentType: String,
        val contentLength: Long,
    )

    private fun executeHeadProbe(
        initialUrl: String,
        userAgent: String,
        referer: String,
        cookie: String?,
    ): HeadProbeResult? {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept-Encoding", "identity")
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                    if (loc.isNullOrEmpty()) {
                        return HeadProbeResult(currentUrl, code, "", -1L)
                    }
                    currentUrl = URL(URL(currentUrl), loc).toString()
                } else {
                    val ct = conn.getHeaderField("Content-Type")?.substringBefore(';')?.trim().orEmpty()
                    val len = conn.contentLengthLong
                    return HeadProbeResult(currentUrl, code, ct, len)
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return null
    }

    private fun fetchTextBody(
        initialUrl: String,
        userAgent: String,
        referer: String,
        cookie: String?,
    ): String? {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 10_000
                readTimeout = 12_000
                setRequestProperty("Accept-Encoding", "identity")
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                    if (loc.isNullOrEmpty()) return null
                    currentUrl = URL(URL(currentUrl), loc).toString()
                } else if (code in 200..299) {
                    return conn.inputStream.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8 * 1024)
                        var total = 0L
                        while (true) {
                            val n = stream.read(buf)
                            if (n == -1) break
                            total += n
                            if (total > MAX_PLAYLIST_BYTES) break
                            out.write(buf, 0, n)
                        }
                        String(out.toByteArray(), StandardCharsets.UTF_8)
                    }
                } else {
                    return null
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return null
    }

    companion object {
        const val MAX_MEDIA_PER_TAB = 30
        const val MIN_DIRECT_MEDIA_BYTES = 150L * 1024L
        private const val MAX_REDIRECTS = 5
        private const val MAX_PLAYLIST_BYTES = 2L * 1024L * 1024L

        private val KNOWN_MEDIA_EXT_REGEX =
            Regex(".*\\.(mp4|webm|m4v|mov|mp3|m4a|aac|ogg|opus|flac|wav|m3u8|mpd)(\\?.*|#.*)?$", RegexOption.IGNORE_CASE)

        fun isSupportedHttpUrl(url: String): Boolean {
            val lower = url.trim().lowercase()
            return lower.startsWith("http://") || lower.startsWith("https://")
        }

        fun isAcceptableDirectFileSize(contentLength: Long): Boolean {
            return contentLength < 0L || contentLength >= MIN_DIRECT_MEDIA_BYTES
        }

        fun isSupportedMediaContentType(contentType: String, url: String): Boolean {
            val ct = contentType.substringBefore(';').trim().lowercase()
            if (ct.isEmpty()) return KNOWN_MEDIA_EXT_REGEX.matches(url)
            return when {
                ct.startsWith("video/") -> true
                ct.startsWith("audio/") -> true
                ct == "application/vnd.apple.mpegurl" -> true
                ct == "application/x-mpegurl" -> true
                ct == "application/dash+xml" -> true
                ct == "application/octet-stream" || ct == "binary/octet-stream" ->
                    KNOWN_MEDIA_EXT_REGEX.matches(url)
                ct == "text/plain" ->
                    url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
                else -> false
            }
        }

        fun resolveMediaType(
            contentType: String,
            url: String,
            kind: String,
        ): DetectedMediaType {
            val ct = contentType.substringBefore(';').trim().lowercase()
            val path = runCatching { URL(url).path.lowercase() }.getOrElse { url.lowercase() }
            return when {
                kind == "ytdlp" -> DetectedMediaType.YTDLP
                ct.contains("mpegurl") || path.endsWith(".m3u8") || kind == "hls" -> DetectedMediaType.HLS
                ct.contains("dash+xml") || path.endsWith(".mpd") || kind == "dash" -> DetectedMediaType.DASH
                ct == "audio/mpeg" || path.endsWith(".mp3") -> DetectedMediaType.MP3
                ct.startsWith("audio/") ||
                    path.endsWith(".m4a") ||
                    path.endsWith(".aac") ||
                    path.endsWith(".ogg") ||
                    path.endsWith(".opus") ||
                    path.endsWith(".flac") ||
                    path.endsWith(".wav") ||
                    kind == "audio" -> DetectedMediaType.AUDIO
                ct == "video/mp4" || path.endsWith(".mp4") || path.endsWith(".m4v") -> DetectedMediaType.MP4
                else -> DetectedMediaType.VIDEO
            }
        }

        fun parseHlsPlaylist(
            playlistText: String,
            baseUrl: String,
        ): HlsPlaylistInfo {
            val lines = playlistText.lineSequence().map { it.trim() }.toList()
            val hasUnsupportedDrm = lines.any { line ->
                (line.startsWith("#EXT-X-KEY:", ignoreCase = true) ||
                    line.startsWith("#EXT-X-SESSION-KEY:", ignoreCase = true)) &&
                    line.contains("METHOD=SAMPLE-AES", ignoreCase = true)
            }

            if (lines.any { it.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) }) {
                val variants = mutableListOf<HlsVariant>()
                var pendingInfo: String? = null
                for (line in lines) {
                    if (line.isEmpty()) continue
                    if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                        pendingInfo = line.substringAfter(':', "")
                    } else if (!line.startsWith("#") && pendingInfo != null) {
                        val variantUrl = runCatching { URL(URL(baseUrl), line).toString() }.getOrNull()
                        if (variantUrl != null) {
                            val bandwidth = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
                                .find(pendingInfo)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
                            val resolution = Regex("RESOLUTION=(\\d+x\\d+)", RegexOption.IGNORE_CASE)
                                .find(pendingInfo)?.groupValues?.getOrNull(1).orEmpty()
                            variants.add(
                                HlsVariant(
                                    url = variantUrl,
                                    bandwidth = bandwidth,
                                    resolution = resolution,
                                    label = formatVariantLabel(resolution, bandwidth),
                                ),
                            )
                        }
                        pendingInfo = null
                    }
                }
                val sorted = variants
                    .distinctBy { it.url }
                    .sortedByDescending { it.bandwidth }
                return HlsPlaylistInfo.Master(variants = sorted, hasUnsupportedDrm = hasUnsupportedDrm)
            }

            var totalDuration = 0.0
            for (line in lines) {
                if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    val dur = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                    if (dur != null && dur > 0.0) {
                        totalDuration += dur
                    }
                }
            }
            return HlsPlaylistInfo.Media(
                totalDurationSeconds = totalDuration,
                hasUnsupportedDrm = hasDrmMediaOnly(lines) || hasUnsupportedDrm,
            )
        }

        private fun hasDrmMediaOnly(lines: List<String>): Boolean {
            return lines.any { line ->
                line.startsWith("#EXT-X-KEY:", ignoreCase = true) &&
                    (line.contains("KEYFORMAT=\"com.apple.streamingkeydelivery\"", ignoreCase = true) ||
                        line.contains("KEYFORMAT=\"urn:uuid:", ignoreCase = true)) &&
                    !line.contains("METHOD=AES-128", ignoreCase = true)
            }
        }

        private fun formatVariantLabel(resolution: String, bandwidth: Long): String {
            val resPart = if (resolution.isNotEmpty()) {
                val height = resolution.substringAfter('x', "")
                if (height.isNotEmpty()) "${height}p" else resolution
            } else {
                ""
            }
            val bwPart = if (bandwidth > 0L) {
                val mbps = bandwidth / 1_000_000.0
                if (mbps >= 1.0) {
                    String.format(java.util.Locale.US, "%.1f Mbps", mbps)
                } else {
                    "${bandwidth / 1_000L} kbps"
                }
            } else {
                ""
            }
            return listOf(resPart, bwPart).filter { it.isNotEmpty() }.joinToString(" • ")
                .ifEmpty { "Stream" }
        }

        private fun fallbackTitleFromUrl(url: String): String {
            return runCatching {
                URL(url).path.substringAfterLast('/').takeIf { it.isNotBlank() }
            }.getOrNull() ?: "Media"
        }
    }
}
