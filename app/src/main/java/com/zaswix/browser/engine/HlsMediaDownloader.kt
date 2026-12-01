package com.zaswix.browser.engine

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.StatFs
import com.zaswix.browser.data.HlsPlaylistInfo
import com.zaswix.browser.data.MediaDetectionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class LowStorageException(message: String) : IOException(message)
class UnsupportedMediaStreamException(message: String) : IOException(message)

data class HlsKeySpec(
    val uri: String,
    val ivHex: String? = null,
)

data class HlsByteRange(
    val length: Long,
    val offset: Long,
)

data class HlsSegment(
    val index: Int,
    val sequenceNumber: Long,
    val url: String,
    val durationSeconds: Double,
    val key: HlsKeySpec? = null,
    val byteRange: HlsByteRange? = null,
    val initMapUrl: String? = null,
    val initByteRange: HlsByteRange? = null,
)

data class HlsMediaPlaylist(
    val mediaSequence: Long,
    val segments: List<HlsSegment>,
    val isFmp4: Boolean,
)

data class HlsDownloadResult(
    val outputFile: File,
    val mimeType: String,
    val extension: String,
    val totalBytes: Long,
    val remuxedToMp4: Boolean,
)

sealed interface SimpleDashResult {
    data class DirectUrl(val url: String, val mimeType: String) : SimpleDashResult
    data class DrmProtected(val reason: String) : SimpleDashResult
    data class Unsupported(val reason: String) : SimpleDashResult
}

/**
 * Parallel HLS segment downloader with AES-128 decryption, resume support via per-segment
 * completion files in [workDir], .ts concatenation, and MediaExtractor/MediaMuxer remux to .mp4
 * (falling back cleanly to .ts if remux fails).
 */
object HlsMediaDownloader {

    private const val MAX_CONCURRENT_SEGMENTS = 4
    private const val MAX_SEGMENT_ATTEMPTS = 3
    private const val MAX_REDIRECTS = 5
    private const val MAX_PLAYLIST_BYTES = 4L * 1024L * 1024L
    private const val MAX_KEY_BYTES = 1024L
    private const val MIN_FREE_SPACE_BUFFER_BYTES = 16L * 1024L * 1024L

    suspend fun downloadHlsStream(
        playlistUrl: String,
        workDir: File,
        userAgent: String,
        cookie: String?,
        referer: String,
        onProgress: suspend (bytesDownloaded: Long, estimatedTotalBytes: Long) -> Unit,
    ): HlsDownloadResult = withContext(Dispatchers.IO) {
        workDir.mkdirs()

        val resolvedMediaPlaylist = resolveToMediaPlaylist(
            initialUrl = playlistUrl,
            userAgent = userAgent,
            cookie = cookie,
            referer = referer,
        )
        if (resolvedMediaPlaylist.segments.isEmpty()) {
            throw UnsupportedMediaStreamException("No downloadable segments found in playlist")
        }

        // Prefetch any unique AES-128 keys before launching segment workers.
        val keyCache = ConcurrentHashMap<String, ByteArray>()
        resolvedMediaPlaylist.segments
            .mapNotNull { it.key?.uri }
            .distinct()
            .forEach { keyUri ->
                ensureActive()
                val keyBytes = fetchBytesWithRetry(
                    url = keyUri,
                    userAgent = userAgent,
                    cookie = cookie,
                    referer = referer,
                    maxBytes = MAX_KEY_BYTES,
                )
                if (keyBytes.size != 16) {
                    throw UnsupportedMediaStreamException("Invalid AES-128 key size (${keyBytes.size} bytes)")
                }
                keyCache[keyUri] = keyBytes
            }

        // Download any unique fMP4 initialization maps (#EXT-X-MAP).
        val initFiles = ConcurrentHashMap<String, File>()
        val uniqueInitMaps = resolvedMediaPlaylist.segments
            .mapNotNull { seg -> seg.initMapUrl?.let { it to seg.initByteRange } }
            .distinctBy { it.first to it.second }
        uniqueInitMaps.forEachIndexed { idx, (mapUrl, mapRange) ->
            ensureActive()
            val mapFile = File(workDir, "init_$idx.done")
            if (!mapFile.exists() || mapFile.length() == 0L) {
                val tmpMap = File(workDir, "init_$idx.tmp")
                val bytes = fetchBytesWithRetry(
                    url = mapUrl,
                    userAgent = userAgent,
                    cookie = cookie,
                    referer = referer,
                    byteRange = mapRange,
                )
                tmpMap.writeBytes(bytes)
                if (!tmpMap.renameTo(mapFile)) {
                    tmpMap.copyTo(mapFile, overwrite = true)
                    tmpMap.delete()
                }
            }
            initFiles[mapUrl] = mapFile
        }

        val totalSegments = resolvedMediaPlaylist.segments.size
        val completedCount = AtomicInteger(0)
        val totalBytesDownloaded = AtomicLong(0L)

        // Account for segments already completed from a previous paused attempt.
        resolvedMediaPlaylist.segments.forEach { seg ->
            val doneFile = segmentDoneFile(workDir, seg.index)
            if (doneFile.exists() && doneFile.length() > 0L) {
                completedCount.incrementAndGet()
                totalBytesDownloaded.addAndGet(doneFile.length())
            }
        }
        val initialDoneCount = completedCount.get()
        val initialEstimatedTotal = estimateTotalBytes(
            downloadedBytes = totalBytesDownloaded.get(),
            completedSegments = initialDoneCount,
            totalSegments = totalSegments,
        )
        onProgress(totalBytesDownloaded.get(), initialEstimatedTotal)

        val semaphore = Semaphore(MAX_CONCURRENT_SEGMENTS)
        var lastEmitMs = 0L

        coroutineScope {
            val jobs = resolvedMediaPlaylist.segments.map { segment ->
                async(Dispatchers.IO) {
                    val doneFile = segmentDoneFile(workDir, segment.index)
                    if (doneFile.exists() && doneFile.length() > 0L) return@async

                    semaphore.withPermit {
                        ensureActive()
                        checkStorageAvailable(workDir)
                        val rawBytes = fetchBytesWithRetry(
                            url = segment.url,
                            userAgent = userAgent,
                            cookie = cookie,
                            referer = referer,
                            byteRange = segment.byteRange,
                        )
                        val plainBytes = segment.key?.let { keySpec ->
                            val keyBytes = keyCache[keySpec.uri]
                                ?: throw IOException("Missing AES-128 key for segment ${segment.index}")
                            val ivBytes = resolveSegmentIv(keySpec.ivHex, segment.sequenceNumber)
                            decryptAes128Cbc(rawBytes, keyBytes, ivBytes)
                        } ?: rawBytes

                        val tmpFile = File(workDir, "seg_%06d.tmp".format(segment.index))
                        try {
                            tmpFile.writeBytes(plainBytes)
                            if (!tmpFile.renameTo(doneFile)) {
                                tmpFile.copyTo(doneFile, overwrite = true)
                                tmpFile.delete()
                            }
                        } catch (e: Throwable) {
                            runCatching { tmpFile.delete() }
                            throw e
                        }

                        val newBytes = totalBytesDownloaded.addAndGet(doneFile.length())
                        val done = completedCount.incrementAndGet()
                        val now = System.currentTimeMillis()
                        if (done == totalSegments || now - lastEmitMs >= 180L) {
                            lastEmitMs = now
                            onProgress(
                                newBytes,
                                estimateTotalBytes(newBytes, done, totalSegments),
                            )
                        }
                    }
                }
            }
            jobs.awaitAll()
        }

        ensureActive()
        checkStorageAvailable(workDir, extraBytes = totalBytesDownloaded.get())

        val combinedExt = if (resolvedMediaPlaylist.isFmp4) "mp4" else "ts"
        val combinedFile = File(workDir, "combined.$combinedExt")
        combinedFile.outputStream().use { output ->
            var lastInitUrl: String? = null
            resolvedMediaPlaylist.segments.forEach { segment ->
                ensureActive()
                val initUrl = segment.initMapUrl
                if (initUrl != null && initUrl != lastInitUrl) {
                    initFiles[initUrl]?.inputStream()?.use { it.copyTo(output, bufferSize = 32 * 1024) }
                    lastInitUrl = initUrl
                }
                val segFile = segmentDoneFile(workDir, segment.index)
                segFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
                // Remove each segment once concatenated to minimize transient disk footprint.
                runCatching { segFile.delete() }
            }
            output.flush()
        }
        initFiles.values.forEach { runCatching { it.delete() } }

        if (resolvedMediaPlaylist.isFmp4) {
            return@withContext HlsDownloadResult(
                outputFile = combinedFile,
                mimeType = "video/mp4",
                extension = "mp4",
                totalBytes = combinedFile.length(),
                remuxedToMp4 = false,
            )
        }

        val muxedMp4 = File(workDir, "remuxed.mp4")
        val remuxSuccess = runCatching { remuxTsToMp4(combinedFile, muxedMp4) }.getOrDefault(false)
        if (remuxSuccess && muxedMp4.exists() && muxedMp4.length() > 0L) {
            runCatching { combinedFile.delete() }
            HlsDownloadResult(
                outputFile = muxedMp4,
                mimeType = "video/mp4",
                extension = "mp4",
                totalBytes = muxedMp4.length(),
                remuxedToMp4 = true,
            )
        } else {
            // Keep the valid concatenated .ts transport stream if MediaMuxer rejects codecs/timestamps.
            runCatching { muxedMp4.delete() }
            HlsDownloadResult(
                outputFile = combinedFile,
                mimeType = "video/mp2t",
                extension = "ts",
                totalBytes = combinedFile.length(),
                remuxedToMp4 = false,
            )
        }
    }

    private suspend fun resolveToMediaPlaylist(
        initialUrl: String,
        userAgent: String,
        cookie: String?,
        referer: String,
    ): HlsMediaPlaylist {
        val text = String(
            fetchBytesWithRetry(
                url = initialUrl,
                userAgent = userAgent,
                cookie = cookie,
                referer = referer,
                maxBytes = MAX_PLAYLIST_BYTES,
            ),
            StandardCharsets.UTF_8,
        )
        return when (val parsed = MediaDetectionRepository.parseHlsPlaylist(text, initialUrl)) {
            is HlsPlaylistInfo.Master -> {
                if (parsed.hasUnsupportedDrm) {
                    throw UnsupportedMediaStreamException("Protected content (DRM), cannot be downloaded")
                }
                val bestVariant = parsed.variants.firstOrNull()
                    ?: throw UnsupportedMediaStreamException("No playable HLS variant found")
                val variantText = String(
                    fetchBytesWithRetry(
                        url = bestVariant.url,
                        userAgent = userAgent,
                        cookie = cookie,
                        referer = referer,
                        maxBytes = MAX_PLAYLIST_BYTES,
                    ),
                    StandardCharsets.UTF_8,
                )
                parseMediaPlaylist(variantText, bestVariant.url)
            }
            is HlsPlaylistInfo.Media -> {
                if (parsed.hasUnsupportedDrm) {
                    throw UnsupportedMediaStreamException("Protected content (DRM), cannot be downloaded")
                }
                parseMediaPlaylist(text, initialUrl)
            }
        }
    }

    fun parseMediaPlaylist(
        playlistText: String,
        baseUrl: String,
    ): HlsMediaPlaylist {
        val lines = playlistText.lineSequence().map { it.trim() }.toList()
        var mediaSequence = 0L
        var currentKey: HlsKeySpec? = null
        var currentInitMapUrl: String? = null
        var currentInitRange: HlsByteRange? = null
        var pendingDuration = 0.0
        var pendingRange: HlsByteRange? = null
        var nextByteRangeOffset = 0L
        val segments = mutableListOf<HlsSegment>()
        var usesFmp4 = false

        for (line in lines) {
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    mediaSequence = line.substringAfter(':', "0").trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-SESSION-KEY:", ignoreCase = true) ||
                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val attrs = line.substringAfter(':', "")
                    val method = extractAttribute(attrs, "METHOD")?.uppercase().orEmpty()
                    when (method) {
                        "NONE", "" -> currentKey = null
                        "AES-128" -> {
                            val keyUriRaw = extractQuotedOrBareAttribute(attrs, "URI")
                                ?: throw UnsupportedMediaStreamException("HLS AES-128 key missing URI")
                            val resolvedKeyUri = resolveUrl(baseUrl, keyUriRaw)
                                ?: throw UnsupportedMediaStreamException("Invalid HLS AES-128 key URI")
                            val ivHex = extractAttribute(attrs, "IV")
                            currentKey = HlsKeySpec(uri = resolvedKeyUri, ivHex = ivHex)
                        }
                        else -> {
                            // SAMPLE-AES, SAMPLE-AES-CTR, FairPlay/Widevine etc. are DRM-protected.
                            throw UnsupportedMediaStreamException("Protected content (DRM: $method), cannot be downloaded")
                        }
                    }
                }
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val attrs = line.substringAfter(':', "")
                    val mapUriRaw = extractQuotedOrBareAttribute(attrs, "URI")
                    if (!mapUriRaw.isNullOrBlank()) {
                        currentInitMapUrl = resolveUrl(baseUrl, mapUriRaw)
                        val rangeRaw = extractQuotedOrBareAttribute(attrs, "BYTERANGE")
                        currentInitRange = rangeRaw?.let { parseByteRange(it, 0L)?.first }
                        usesFmp4 = true
                    }
                }
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val durStr = line.substringAfter(':', "").substringBefore(',').trim()
                    pendingDuration = durStr.toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    val rawRange = line.substringAfter(':', "").trim()
                    val parsed = parseByteRange(rawRange, nextByteRangeOffset)
                    if (parsed != null) {
                        pendingRange = parsed.first
                        nextByteRangeOffset = parsed.second
                    }
                }
                !line.startsWith("#") -> {
                    val segUrl = resolveUrl(baseUrl, line)
                    if (segUrl != null) {
                        val idx = segments.size
                        segments.add(
                            HlsSegment(
                                index = idx,
                                sequenceNumber = mediaSequence + idx,
                                url = segUrl,
                                durationSeconds = pendingDuration,
                                key = currentKey,
                                byteRange = pendingRange,
                                initMapUrl = currentInitMapUrl,
                                initByteRange = currentInitRange,
                            ),
                        )
                    }
                    pendingDuration = 0.0
                    pendingRange = null
                }
            }
        }

        return HlsMediaPlaylist(
            mediaSequence = mediaSequence,
            segments = segments,
            isFmp4 = usesFmp4,
        )
    }

    /**
     * Checks whether a DASH MPD is a simple single progressive `<BaseURL>` file without DRM or
     * segmented timelines; segmented/multi-adaptation/encrypted MPDs return Unsupported/DRM.
     */
    fun parseSimpleDashMpd(
        mpdText: String,
        baseUrl: String,
    ): SimpleDashResult {
        if (mpdText.contains("<ContentProtection", ignoreCase = true)) {
            return SimpleDashResult.DrmProtected("Protected content (DRM), cannot be downloaded")
        }
        val hasSegmentedTags = mpdText.contains("<SegmentTemplate", ignoreCase = true) ||
            mpdText.contains("<SegmentList", ignoreCase = true) ||
            mpdText.contains("<SegmentTimeline", ignoreCase = true)
        if (hasSegmentedTags) {
            return SimpleDashResult.Unsupported("Not supported yet")
        }
        val matches = Regex("<BaseURL[^>]*>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
            .findAll(mpdText)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (matches.size == 1) {
            val resolved = resolveUrl(baseUrl, matches.first())
            if (resolved != null) {
                val mime = when {
                    resolved.contains(".webm", ignoreCase = true) -> "video/webm"
                    resolved.contains(".m4a", ignoreCase = true) -> "audio/mp4"
                    else -> "video/mp4"
                }
                return SimpleDashResult.DirectUrl(resolved, mime)
            }
        }
        return SimpleDashResult.Unsupported("Not supported yet")
    }

    fun resolveSegmentIv(ivHex: String?, sequenceNumber: Long): ByteArray {
        val iv = ByteArray(16)
        if (!ivHex.isNullOrBlank()) {
            val clean = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0').takeLast(32)
            for (i in 0 until 16) {
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                if (hi >= 0 && lo >= 0) {
                    iv[i] = ((hi shl 4) or lo).toByte()
                }
            }
            return iv
        }
        // RFC 8216 Section 5.2: big-endian 128-bit media sequence number when IV attribute is absent.
        var seq = sequenceNumber
        for (i in 15 downTo 8) {
            iv[i] = (seq and 0xFFL).toByte()
            seq = seq ushr 8
        }
        return iv
    }

    fun decryptAes128Cbc(
        encrypted: ByteArray,
        keyBytes: ByteArray,
        ivBytes: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        return cipher.doFinal(encrypted)
    }

    /**
     * Remuxes a concatenated MPEG-TS transport stream into an MP4 container using Android's
     * MediaExtractor and MediaMuxer. Never re-encodes video/audio frames.
     */
    fun remuxTsToMp4(tsFile: File, mp4File: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(tsFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            muxer = MediaMuxer(mp4File.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = HashMap<Int, Int>()
            val lastPtsUs = HashMap<Int, Long>()
            var maxBufferSize = 256 * 1024

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val dstIndex = muxer.addTrack(format)
                    trackMap[i] = dstIndex
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufferSize) maxBufferSize = size
                    }
                }
            }

            if (trackMap.isEmpty()) return false

            muxer.start()
            val buffer = ByteBuffer.allocate(maxBufferSize)
            val bufferInfo = MediaCodec.BufferInfo()

            while (true) {
                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break
                val dstTrack = trackMap[sampleTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                val prevPts = lastPtsUs[dstTrack] ?: -1L
                val safePts = if (rawPts <= prevPts) prevPts + 1L else rawPts
                lastPtsUs[dstTrack] = safePts

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = safePts
                @Suppress("DEPRECATION")
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                extractor.advance()
            }
            muxer.stop()
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    internal suspend fun fetchBytesWithRetry(
        url: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        byteRange: HlsByteRange? = null,
        maxBytes: Long = Long.MAX_VALUE,
    ): ByteArray {
        var lastError: Throwable? = null
        for (attempt in 1..MAX_SEGMENT_ATTEMPTS) {
            try {
                return fetchBytesOnce(url, userAgent, cookie, referer, byteRange, maxBytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                lastError = e
                if (attempt < MAX_SEGMENT_ATTEMPTS) {
                    delay(350L * attempt)
                }
            }
        }
        throw lastError ?: IOException("Failed to fetch $url")
    }

    private fun fetchBytesOnce(
        initialUrl: String,
        userAgent: String,
        cookie: String?,
        referer: String,
        byteRange: HlsByteRange?,
        maxBytes: Long,
    ): ByteArray {
        var currentUrl = initialUrl
        var conn: HttpURLConnection? = null
        try {
            for (redirect in 0 until MAX_REDIRECTS) {
                val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 25_000
                    setRequestProperty("Accept-Encoding", "identity")
                    if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                    if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                    if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                    if (byteRange != null && byteRange.length > 0L) {
                        val end = byteRange.offset + byteRange.length - 1L
                        setRequestProperty("Range", "bytes=${byteRange.offset}-$end")
                    }
                }
                val code = nextConn.responseCode
                if (code in 300..399) {
                    val location = nextConn.getHeaderField("Location")?.trim()
                    nextConn.disconnect()
                    if (location.isNullOrEmpty()) throw IOException("Empty redirect")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                conn = nextConn
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                nextConn.inputStream.use { input ->
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) throw IOException("Response exceeds limit")
                        out.write(buf, 0, read)
                    }
                }
                return out.toByteArray()
            }
            throw IOException("Too many redirects")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun segmentDoneFile(workDir: File, index: Int): File {
        return File(workDir, "seg_%06d.done".format(index))
    }

    private fun estimateTotalBytes(
        downloadedBytes: Long,
        completedSegments: Int,
        totalSegments: Int,
    ): Long {
        if (completedSegments <= 0 || totalSegments <= 0) return -1L
        val avgPerSeg = downloadedBytes.toDouble() / completedSegments.toDouble()
        return (avgPerSeg * totalSegments).toLong().coerceAtLeast(downloadedBytes)
    }

    private fun checkStorageAvailable(dir: File, extraBytes: Long = 0L) {
        val avail = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (avail < MIN_FREE_SPACE_BUFFER_BYTES + extraBytes) {
            throw LowStorageException("Not enough storage space")
        }
    }

    private fun resolveUrl(baseUrl: String, candidate: String): String? {
        return runCatching { URL(URL(baseUrl), candidate).toString() }.getOrNull()
    }

    private fun parseByteRange(raw: String, fallbackOffset: Long): Pair<HlsByteRange, Long>? {
        val parts = raw.split('@')
        val length = parts.firstOrNull()?.trim()?.toLongOrNull() ?: return null
        if (length <= 0L) return null
        val offset = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: fallbackOffset
        return HlsByteRange(length = length, offset = offset) to (offset + length)
    }

    private fun extractAttribute(attrs: String, key: String): String? {
        val regex = Regex("(?:^|,)\\s*$key=([^,]+)", RegexOption.IGNORE_CASE)
        return regex.find(attrs)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
    }

    private fun extractQuotedOrBareAttribute(attrs: String, key: String): String? {
        val quoted = Regex("(?:^|,)\\s*$key=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
            .find(attrs)?.groupValues?.getOrNull(1)
        if (!quoted.isNullOrBlank()) return quoted.trim()
        return extractAttribute(attrs, key)
    }
}
