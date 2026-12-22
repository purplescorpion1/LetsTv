package com.letstv.app.data.player

import androidx.media3.common.MimeTypes
import com.letstv.app.data.cast.detectProgressiveCastContentType
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Identifies adaptive stream types when a channel URL does not carry a useful file extension.
 *
 * Media3 chooses its source from the MediaItem MIME type or the URI suffix. An extensionless HLS
 * endpoint is therefore treated as a progressive container before its body is read, which produces
 * `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED` even though the endpoint returns a valid playlist.
 *
 * This probe asks the endpoint for the same resource the player will request, inspects the response
 * Content-Type, and falls back to the first bytes when the server uses a generic content type. It
 * does not decode, cache, or transform the media.
 */
internal data class DetectedStreamType(
    val media3MimeType: String?,
    val castMimeType: String?,
)

internal object StreamTypeDetector {

    private const val PROBE_TIMEOUT_SECONDS = 12L
    private const val PROBE_BYTES = 1024

    /**
     * Returns Media3's canonical MIME type for an adaptive manifest, or null when the response is
     * not recognisably HLS, DASH, or SmoothStreaming.
     */
    suspend fun detect(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
    ): String? = detectDetailed(client, url, headers).media3MimeType

    /**
     * Single-probe classification returning both Media3's adaptive MIME type and any progressive
     * Cast MIME type (e.g. `video/mp2t`, `video/mp4`) so casting does not open a second request.
     */
    suspend fun detectDetailed(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
    ): DetectedStreamType {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return DetectedStreamType(null, null)
        }

        val request = Request.Builder()
            .url(url)
            .get()
            .apply {
                headers.forEach { (name, value) ->
                    if (name.isNotBlank() && value.isNotBlank()) {
                        runCatching { header(name, value) }
                    }
                }
            }
            .build()
        val probeClient = client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = probeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    if (continuation.isActive) continuation.resume(DetectedStreamType(null, null))
                }

                override fun onResponse(call: Call, response: Response) {
                    val detected = try {
                        response.use { completed ->
                            val contentType = completed.header("Content-Type")
                            val source = completed.body?.source()
                            val prefix = if (source == null) {
                                ByteArray(0)
                            } else {
                                val bytes = ByteArray(PROBE_BYTES)
                                var count = 0
                                while (count < bytes.size) {
                                    val read = source.read(bytes, count, bytes.size - count)
                                    if (read <= 0) break
                                    count += read
                                }
                                bytes.copyOf(count)
                            }
                            val adaptive = classify(contentType, prefix)
                            val cast = adaptive ?: detectProgressiveCastContentType(contentType, prefix)
                            DetectedStreamType(adaptive, cast)
                        }
                    } catch (_: Exception) {
                        DetectedStreamType(null, null)
                    }
                    if (continuation.isActive) continuation.resume(detected)
                }
            })
        }
    }

    /** Pure classification kept separate so every accepted Content-Type is unit-testable. */
    internal fun classify(contentType: String?, prefix: ByteArray): String? {
        val normalizedType = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
        if (normalizedType != null) {
            if (normalizedType.contains("mpegurl")) return MimeTypes.APPLICATION_M3U8
            if (normalizedType.contains("dash+xml")) return MimeTypes.APPLICATION_MPD
            if (normalizedType.contains("ms-sstr+xml")) return MimeTypes.APPLICATION_SS
        }

        val text = prefix.toString(Charsets.UTF_8)
            .trimStart('\uFEFF', '\u0000', ' ', '\t', '\r', '\n')
        if (text.startsWith("#EXTM3U", ignoreCase = true)) return MimeTypes.APPLICATION_M3U8
        if (text.contains("<MPD", ignoreCase = true)) return MimeTypes.APPLICATION_MPD
        if (text.contains("<SmoothStreamingMedia", ignoreCase = true)) return MimeTypes.APPLICATION_SS
        return null
    }
}
