package com.letstv.app.data.recording

import androidx.media3.common.MimeTypes
import com.letstv.app.data.model.Channel
import com.letstv.app.data.player.DetectedStreamType
import com.letstv.app.data.player.SampleAesKeyMaterial
import com.letstv.app.data.player.SampleAesKeys
import com.letstv.app.data.player.StreamTypeDetector
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Records one channel to a single output file without involving a player or a surface.
 *
 * HLS is captured by [HlsRecorder] (including SAMPLE-AES/AES-128/ClearKey decryption and separate
 * audio rendition muxing), DASH by [DashRecorder] (SegmentTemplate/List/Base, ClearKey) and
 * SmoothStreaming by [SmoothStreamingRecorder] (both remuxed to MPEG-TS), and RTSP by
 * [RtspRecorder]. Continuous MPEG-TS and other progressive HTTP streams are copied byte for byte
 * until the stop time.
 */
internal class ChannelRecorder(
    private val client: OkHttpClient,
    private val channel: Channel,
    private val openOutput: (extension: String) -> RecordingOutput,
    private val initialBytes: Long = 0L,
    defaultUserAgent: String = "LetsTv/1.0 (Android)",
) {

    private val baseHeaders: Map<String, String>
    private val manifestHeaders: Map<String, String>
    private val material: SampleAesKeyMaterial?

    init {
        val combined = LinkedHashMap<String, String>()
        channel.headers.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) combined[name] = value }
        channel.streamHeaders.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) combined[name] = value }
        if (combined.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            combined["User-Agent"] = defaultUserAgent
        }
        baseHeaders = combined
        val manifests = LinkedHashMap<String, String>()
        manifests.putAll(baseHeaders)
        channel.manifestHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) manifests[name] = value
        }
        manifestHeaders = manifests
        material = SampleAesKeys.materialFor(channel.licenseType, channel.licenseKey)
    }

    suspend fun record(shouldStop: () -> Boolean, onProgress: (Long) -> Unit): Long = withContext(Dispatchers.IO) {
        val path = channel.url.substringBefore('?').substringBefore('#').lowercase()
        val declared = declaredMime()
        if (declared == null && (path.endsWith(".ts") || path.endsWith(".m2ts"))) {
            return@withContext recordProgressive("ts", shouldStop, onProgress)
        }
        val probe = if (declared == null) {
            StreamTypeDetector.detectDetailed(client, channel.url, manifestHeaders)
        } else {
            DetectedStreamType(declared, declared)
        }
        val media3Mime = probe.media3MimeType
        when {
            media3Mime == MimeTypes.APPLICATION_M3U8 -> {
                HlsRecorder(
                    client = client,
                    rootUrl = channel.url,
                    manifestHeaders = manifestHeaders,
                    segmentHeaders = baseHeaders,
                    material = material,
                    openOutput = openOutput,
                    initialBytes = initialBytes,
                    licenseUrl = channel.licenseUrl,
                    licenseKey = channel.licenseKey,
                    licenseHeaders = channel.licenseHeaders,
                ).record(shouldStop, onProgress)
            }
            media3Mime == MimeTypes.APPLICATION_MPD -> {
                DashRecorder(
                    client = client,
                    rootUrl = channel.url,
                    manifestHeaders = manifestHeaders,
                    segmentHeaders = baseHeaders,
                    channel = channel,
                    openOutput = openOutput,
                    initialBytes = initialBytes,
                ).record(shouldStop, onProgress)
            }
            media3Mime == MimeTypes.APPLICATION_SS -> {
                SmoothStreamingRecorder(
                    client = client,
                    rootUrl = channel.url,
                    manifestHeaders = manifestHeaders,
                    segmentHeaders = baseHeaders,
                    openOutput = openOutput,
                    initialBytes = initialBytes,
                ).record(shouldStop, onProgress)
            }
            media3Mime == MimeTypes.APPLICATION_RTSP -> {
                RtspRecorder(
                    url = channel.url,
                    headers = baseHeaders,
                    openOutput = openOutput,
                    initialBytes = initialBytes,
                ).record(shouldStop, onProgress)
            }
            else -> {
                val castMime = probe.castMimeType ?: probe.media3MimeType
                val extension = extensionFor(castMime) ?: extensionFromUrl(path)
                    ?: throw IOException("This stream type can't be recorded.")
                recordProgressive(extension, shouldStop, onProgress)
            }
        }
    }

    private fun declaredMime(): String? {
        val lowerUrl = channel.url.trim().lowercase()
        if (lowerUrl.startsWith("rtsp://") || lowerUrl.startsWith("rtsps://")) {
            return MimeTypes.APPLICATION_RTSP
        }
        when (channel.manifestType?.trim()?.lowercase()) {
            "hls", "m3u8" -> return MimeTypes.APPLICATION_M3U8
            "mpd", "dash" -> return MimeTypes.APPLICATION_MPD
            "ism", "isml", "smoothstreaming", "ss" -> return MimeTypes.APPLICATION_SS
            "rtsp" -> return MimeTypes.APPLICATION_RTSP
        }
        val path = channel.url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            path.endsWith(".ism") || path.endsWith(".isml") -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    private fun recordProgressive(
        extension: String,
        shouldStop: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): Long {
        val output = openOutput(extension)
        try {
            val parsed = channel.url.toHttpUrlOrNull() ?: throw IOException("Channel URL is not a valid HTTP URL.")
            val request = Request.Builder()
                .url(parsed)
                .get()
                .apply {
                    baseHeaders.forEach { (name, value) ->
                        if (name.isNotBlank() && value.isNotBlank()) runCatching { header(name, value) }
                    }
                }
                .build()
            val streamClient = client.newBuilder()
                .callTimeout(0L, TimeUnit.SECONDS)
                .readTimeout(60L, TimeUnit.SECONDS)
                .build()
            streamClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Stream returned HTTP ${response.code}.")
                val input = response.body.byteStream()
                val buffer = ByteArray(32 * 1024)
                var sinceReport = 0L
                while (!shouldStop()) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buffer, 0, read)
                    sinceReport += read
                    if (sinceReport >= 256 * 1024) {
                        sinceReport = 0
                        onProgress(initialBytes + output.bytesWritten)
                    }
                }
                output.flush()
                onProgress(initialBytes + output.bytesWritten)
                return initialBytes + output.bytesWritten
            }
        } catch (failure: IOException) {
            throw failure
        } catch (failure: Exception) {
            throw IOException("Recording stream failed: ${failure.message}", failure)
        } finally {
            output.close()
        }
    }

    private fun extensionFor(castMime: String?): String? = when (castMime?.trim()?.lowercase()) {
        "video/mp2t" -> "ts"
        "video/mp4", "video/x-m4v" -> "mp4"
        "audio/mp4" -> "m4a"
        "audio/aac" -> "aac"
        "audio/mpeg" -> "mp3"
        "video/webm", "audio/webm" -> "webm"
        "video/x-matroska" -> "mkv"
        else -> null
    }

    private fun extensionFromUrl(path: String): String? {
        val suffix = path.substringAfterLast('.', "")
        return when (suffix) {
            "ts", "m2ts" -> "ts"
            "mp4", "m4v" -> "mp4"
            "aac" -> "aac"
            "mp3" -> "mp3"
            "webm" -> "webm"
            "mkv" -> "mkv"
            else -> null
        }
    }
}
