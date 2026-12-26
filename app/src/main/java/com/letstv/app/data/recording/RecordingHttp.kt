package com.letstv.app.data.recording

import com.letstv.app.data.player.ClearKey
import com.letstv.app.data.player.ClearKeys
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Blocking HTTP access for the recorder. Recording runs off the player pipeline entirely: it pulls
 * the manifest and segments itself, so a stream can be recorded without any player or surface.
 */
internal class RecordingHttp(private val client: OkHttpClient) {

    data class Fetched(val finalUrl: String, val bytes: ByteArray)

    fun get(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int,
        byteRange: HlsByteRange? = null,
    ): Fetched? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder()
            .url(parsed)
            .get()
            .apply {
                headers.forEach { (name, value) ->
                    if (name.isNotBlank() && value.isNotBlank()) {
                        try {
                            header(name, value)
                        } catch (_: IllegalArgumentException) {
                        }
                    }
                }
                if (byteRange != null) {
                    header("Range", "bytes=${byteRange.offset}-${byteRange.offset + byteRange.length - 1}")
                }
            }
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body
                val bytes = when {
                    byteRange != null && response.code == 206 -> readBounded(body.byteStream(), maxBytes)
                    byteRange != null -> readRangeFromFull(body.byteStream(), byteRange, maxBytes)
                    else -> readBounded(body.byteStream(), maxBytes)
                } ?: return null
                Fetched(response.request.url.toString(), bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** POSTs a small body (used for ClearKey licence requests) with the same header handling. */
    fun post(
        url: String,
        headers: Map<String, String>,
        contentType: String,
        body: ByteArray,
        maxBytes: Int,
    ): Fetched? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder()
            .url(parsed)
            .post(body.toRequestBody(contentType.toMediaType()))
            .apply {
                headers.forEach { (name, value) ->
                    if (name.isNotBlank() && value.isNotBlank()) {
                        try {
                            header(name, value)
                        } catch (_: IllegalArgumentException) {
                        }
                    }
                }
            }
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val bytes = readBounded(response.body.byteStream(), maxBytes) ?: return null
                Fetched(response.request.url.toString(), bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray? {
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            if (total > limit) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    /** A server that ignored the Range header still yields the requested slice. */
    private fun readRangeFromFull(stream: InputStream, range: HlsByteRange, maxBytes: Int): ByteArray? {
        val limit = range.length.coerceAtMost(maxBytes.toLong())
        if (range.offset > maxBytes.toLong()) return null
        var toSkip = range.offset
        val buffer = ByteArray(16 * 1024)
        while (toSkip > 0L) {
            val skipped = stream.skip(toSkip)
            if (skipped <= 0L) {
                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), toSkip).toInt())
                if (read < 0) return null
                toSkip -= read
            } else {
                toSkip -= skipped
            }
        }
        val output = ByteArrayOutputStream(limit.toInt().coerceAtLeast(64))
        var total = 0L
        while (total < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            total += read
        }
        return output.toByteArray()
    }
}

internal object ClearKeyLicenseClient {
    private const val MAX_LICENSE_BYTES = 256 * 1024

    fun resolveUrl(licenseUrl: String?, licenseKey: String?): String? {
        val explicit = licenseUrl?.trim().orEmpty()
        if (explicit.startsWith("http://", true) || explicit.startsWith("https://", true)) return explicit
        val key = licenseKey?.trim().orEmpty()
        if (key.startsWith("http://", true) || key.startsWith("https://", true)) {
            return key.substringBefore('|').trim()
        }
        return null
    }

    fun fetch(
        http: RecordingHttp,
        licenseUrl: String?,
        licenseKey: String?,
        segmentHeaders: Map<String, String>,
        licenseHeaders: Map<String, String>,
        kid: ByteArray?,
    ): List<ClearKey>? {
        val url = resolveUrl(licenseUrl, licenseKey) ?: return null
        if (kid == null) return null
        val encodedKid = Base64.getUrlEncoder().withoutPadding().encodeToString(kid)
        val body = """{"kids":["$encodedKid"]}""".toByteArray(Charsets.UTF_8)
        val headers = LinkedHashMap<String, String>()
        segmentHeaders.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) headers[name] = value }
        licenseHeaders.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) headers[name] = value }
        val fetched = http.post(url, headers, "application/json", body, MAX_LICENSE_BYTES) ?: return null
        val text = String(fetched.bytes, Charsets.UTF_8)
        return ClearKeys.parseJson(text)?.takeIf { it.isNotEmpty() }
            ?: ClearKeys.parse(text)?.takeIf { it.isNotEmpty() }
    }
}
