package com.letstv.app.data.player

import com.letstv.app.data.cast.CencDecryptor
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * One HLS presentation whose SAMPLE-AES segments are decrypted on the way to Media3.
 *
 * Media3's HLS parser understands full-segment AES-128 but not Apple SAMPLE-AES: an identity
 * `SAMPLE-AES` key is dropped, and a FairPlay `com.apple.streamingkeydelivery` key becomes a DRM
 * scheme Android has no CDM for. This session republishes the playlist graph through opaque
 * `letstv-sa://resource/<id>` URIs, the same pattern the cast origin already uses for the TV:
 *
 *  - playlists are fetched with the channel's manifest headers, SAMPLE-AES key tags are removed,
 *    and every child URI (variants, audio/subtitle renditions, init maps, segments, keys) is
 *    replaced by a synthetic resource id;
 *  - segments are fetched with the channel's stream headers and decrypted in memory:
 *    MPEG-TS (H.264 NAL units, ADTS audio) by [SampleAesTsDecryptor], packed ADTS audio by
 *    [SampleAesAdtsDecryptor], and fMP4 SAMPLE-AES (cbcs) by the existing [CencDecryptor];
 *  - live media playlists are re-fetched and re-rewritten on every open, so the media sequence
 *    number that derives the IV always matches the segment being requested.
 *
 * Only synthetic ids ever reach Media3, so the broadcaster URLs stay inside this session.
 */
internal class SampleAesSession(
    private val client: OkHttpClient,
    val rootUrl: String,
    private val baseHeaders: Map<String, String>,
    private val extraManifestHeaders: Map<String, String>,
    private val material: SampleAesKeyMaterial,
) {

    private sealed interface Resource

    private class PlaylistResource(val url: String) : Resource

    private class MediaResource(
        val url: String,
        val key: ByteArray?,
        val iv: ByteArray?,
        val protection: CencDecryptor.Protection? = null,
    ) : Resource

    private class InitResource(val url: String, val bytes: ByteArray) : Resource

    private class Loaded(val bytes: ByteArray)

    private class Fetched(val finalUrl: String, val bytes: ByteArray)

    private class ActiveKey(
        val key: ByteArray,
        val kid: ByteArray?,
        val fixedIv: ByteArray?,
    )

    private val lock = Any()
    private val resources = object : LinkedHashMap<String, Resource>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Resource>?): Boolean =
            size > MAX_RESOURCES
    }
    private val dedupe = HashMap<String, String>()

    /** The synthetic master-playlist URI to hand to Media3. */
    fun rootUri(): String = playlistUri(rootUrl)

    /** Decrypts and returns the resource a synthetic URI names. */
    fun loadFromUri(uri: String): ByteArray {
        val id = uri.substringAfterLast('/').substringBefore('?')
        if (id.isBlank()) throw IOException("SAMPLE-AES resource id missing")
        return load(id).bytes
    }

    private fun load(id: String): Loaded {
        val resource = synchronized(lock) { resources[id] }
            ?: throw IOException("SAMPLE-AES resource expired")
        return when (resource) {
            is PlaylistResource -> {
                val fetched = fetchOrThrow(resource.url, headersForManifest(), MAX_MANIFEST_BYTES)
                val text = String(fetched.bytes, Charsets.UTF_8)
                Loaded(rewritePlaylist(text, fetched.finalUrl).toByteArray(Charsets.UTF_8))
            }
            is InitResource -> {
                val clear = CencDecryptor.decryptInit(resource.bytes) ?: resource.bytes
                Loaded(clear)
            }
            is MediaResource -> {
                val fetched = fetchOrThrow(resource.url, segmentHeaders(), MAX_MEDIA_BYTES)
                Loaded(transformMedia(resource, fetched.bytes))
            }
        }
    }

    // ------------------------------------------------------------------ playlist rewriting

    internal fun rewritePlaylist(body: String, baseUrl: String): String {
        val head = body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!head.startsWith("#EXTM3U", ignoreCase = true)) return body
        return if (isMasterPlaylist(body)) rewriteMaster(body, baseUrl) else rewriteMedia(body, baseUrl)
    }

    private fun isMasterPlaylist(body: String): Boolean = body.lineSequence().none { raw ->
        val line = raw.trim()
        line.startsWith("#EXT-X-TARGETDURATION", ignoreCase = true) ||
            line.startsWith("#EXTINF", ignoreCase = true)
    }

    private fun rewriteMaster(body: String, baseUrl: String): String {
        val output = StringBuilder(body.length + 256)
        var expectPlaylistUri = false
        body.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> output.append(line).append('\n')
                trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) -> {
                    expectPlaylistUri = true
                    output.append(line).append('\n')
                }
                trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-MEDIA:", ignoreCase = true) ->
                    output.append(rewriteUriAttribute(line, baseUrl) { playlistUri(it) }).append('\n')
                trimmed.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true) -> {
                    val method = HlsAttributes.of(trimmed)["METHOD"]?.uppercase().orEmpty()
                    if (SampleAesKeys.isSampleAesMethod(method)) {
                        // Handled by a SAMPLE-AES data source, or already unsupported here.
                    } else {
                        output.append(rewriteUriAttribute(line, baseUrl) { passthroughUri(it) }).append('\n')
                    }
                }
                trimmed.startsWith("#") -> output.append(line).append('\n')
                else -> {
                    if (expectPlaylistUri) {
                        val resolved = resolve(baseUrl, trimmed)
                        output.append(if (resolved != null) playlistUri(resolved) else line).append('\n')
                        expectPlaylistUri = false
                    } else {
                        output.append(line).append('\n')
                    }
                }
            }
        }
        return output.toString()
    }

    private fun rewriteMedia(body: String, baseUrl: String): String {
        val lines = body.lineSequence().map { it.trimEnd('\r') }.toList()
        var mediaSequence = 0L
        lines.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true)) {
                trimmed.substringAfter(':').substringBefore(',').trim().toLongOrNull()?.let { mediaSequence = it }
            }
        }
        val output = StringBuilder(body.length + 512)
        var active: ActiveKey? = null
        var fmp4Protection: CencDecryptor.Protection? = null
        var segmentIndex = 0L
        lines.forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> output.append(line).append('\n')
                trimmed.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    val attrs = HlsAttributes.of(trimmed)
                    val method = attrs["METHOD"]?.trim()?.uppercase().orEmpty()
                    when {
                        method == "NONE" -> {
                            active = null
                            output.append(rewriteUriAttribute(line, baseUrl) { passthroughUri(it) }).append('\n')
                        }
                        method == "SAMPLE-AES" -> {
                            active = resolveSampleKey(attrs, baseUrl)
                            fmp4Protection = null
                            // The tag is intentionally dropped: Media3 sees only clear media.
                        }
                        method == "AES-128" -> {
                            active = null
                            output.append(rewriteUriAttribute(line, baseUrl) { passthroughUri(it) }).append('\n')
                        }
                        else -> {
                            active = null
                            output.append(line).append('\n')
                        }
                    }
                }
                trimmed.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val current = active
                    if (current == null) {
                        output.append(
                            rewriteUriAttribute(line, baseUrl) { passthroughUri(it) },
                        ).append('\n')
                    } else {
                        val rawUri = HlsAttributes.of(trimmed)["URI"]?.trim().orEmpty()
                        val mapUrl = resolve(baseUrl, rawUri) ?: rawUri
                        val initBytes = fetchOrThrow(mapUrl, segmentHeaders(), MAX_MEDIA_BYTES).bytes
                        val protection = protectionForInit(initBytes, current)
                            ?: throw IOException("SAMPLE-AES init segment has an unsupported encryption layout")
                        fmp4Protection = protection
                        val synthetic = initUri(mapUrl, initBytes)
                        output.append(rewriteUriAttribute(line, baseUrl) { synthetic }).append('\n')
                    }
                }
                trimmed.startsWith("#") -> output.append(line).append('\n')
                else -> {
                    val resolved = resolve(baseUrl, trimmed)
                    if (resolved == null) {
                        output.append(line).append('\n')
                    } else {
                        val current = active
                        val resource = if (current != null) {
                            val iv = current.fixedIv ?: SampleAesKeys.sequenceIv(mediaSequence + segmentIndex)
                            MediaResource(resolved, current.key, iv, fmp4Protection)
                        } else {
                            MediaResource(resolved, null, null)
                        }
                        output.append(mediaUri(resource)).append('\n')
                        segmentIndex++
                    }
                }
            }
        }
        return output.toString()
    }

    private fun resolveSampleKey(attrs: Map<String, String>, baseUrl: String): ActiveKey {
        val keyFormat = attrs["KEYFORMAT"]
        val uri = attrs["URI"]?.trim().orEmpty()
        val ivText = attrs["IV"]?.trim().takeIf { !it.isNullOrBlank() }
        val explicitIv = if (ivText != null) {
            SampleAesKeys.parseIv(ivText) ?: throw IOException("SAMPLE-AES key has an invalid IV")
        } else {
            null
        }
        val fairPlay = SampleAesKeys.isFairPlayKeyFormat(keyFormat, uri)
        val key: ByteArray
        val kid: ByteArray?
        if (!fairPlay && uri.isNotEmpty() && !uri.startsWith("skd:", ignoreCase = true)) {
            key = fetchIdentityKey(uri, baseUrl)
                ?: throw IOException("SAMPLE-AES identity key could not be loaded")
            kid = null
        } else {
            val resolved = material.resolveKey(uri)
                ?: throw IOException("No SAMPLE-AES key matches the stream's key id")
            key = resolved.key
            kid = resolved.kid
        }
        if (key.size != 16) throw IOException("SAMPLE-AES key is not 16 bytes")
        return ActiveKey(key = key, kid = kid, fixedIv = explicitIv ?: material.kiv)
    }

    private fun fetchIdentityKey(rawUri: String, baseUrl: String): ByteArray? {
        if (rawUri.startsWith("data:", ignoreCase = true)) {
            return SampleAesKeys.decodeDataUri(rawUri)?.let(::normalizeKeyBytes)
        }
        val resolved = resolve(baseUrl, rawUri) ?: return null
        val bytes = fetchOrThrow(resolved, headersForManifest(), MAX_KEY_BYTES).bytes
        return normalizeKeyBytes(bytes)
    }

    private fun protectionForInit(init: ByteArray, active: ActiveKey): CencDecryptor.Protection? {
        val scheme = CencDecryptor.initScheme(init) ?: CencDecryptor.Scheme.CBCS
        val kid = CencDecryptor.defaultKeyId(init) ?: active.kid ?: ByteArray(16)
        return CencDecryptor.protection(init, listOf(ClearKey(kid, active.key)), scheme)
    }

    private fun rewriteUriAttribute(line: String, baseUrl: String, transform: (String) -> String): String =
        uriAttribute.replace(line) { match ->
            val raw = match.groupValues[2]
            if (raw.isBlank() || raw.startsWith("data:", ignoreCase = true)) {
                match.value
            } else {
                val resolved = resolve(baseUrl, raw)
                if (resolved == null) {
                    match.value
                } else {
                    match.groupValues[1] + transform(resolved) + match.groupValues[3]
                }
            }
        }

    private fun resolve(baseUrl: String, raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("data:", ignoreCase = true)) return null
        return baseUrl.toHttpUrlOrNull()?.resolve(value)?.toString()
    }

    // ------------------------------------------------------------------ media transform

    private enum class MediaKind { TS, ADTS }

    private fun transformMedia(resource: MediaResource, raw: ByteArray): ByteArray {
        val protection = resource.protection
        if (protection != null) {
            return CencDecryptor.decryptSegment(raw, protection) ?: raw
        }
        val key = resource.key
        val iv = resource.iv
        if (key == null || iv == null) return raw
        return decryptSegment(raw, key, iv)
    }

    // ------------------------------------------------------------------ resource registry

    private fun playlistUri(url: String): String = register("p|$url") { PlaylistResource(url) }

    private fun passthroughUri(url: String): String =
        mediaUri(MediaResource(url, key = null, iv = null))

    private fun mediaUri(resource: MediaResource): String {
        val fingerprint = buildString {
            append("m|").append(resource.url).append('|')
            append(resource.key?.let(::hex) ?: "-").append('|')
            append(resource.iv?.let(::hex) ?: "-").append('|')
            append(resource.protection?.hashCode() ?: 0)
        }
        return register(fingerprint) { resource }
    }

    private fun initUri(url: String, bytes: ByteArray): String {
        val fingerprint = "i|$url|${bytes.size}|${bytes.contentHashCode()}"
        return register(fingerprint) { InitResource(url, bytes) }
    }

    private fun register(fingerprint: String, create: () -> Resource): String = synchronized(lock) {
        dedupe[fingerprint]?.let { id ->
            if (resources.containsKey(id)) return "letstv-sa://resource/$id"
        }
        if (dedupe.size > MAX_DEDUPE) dedupe.clear()
        val id = UUID.randomUUID().toString().replace("-", "")
        resources[id] = create()
        dedupe[fingerprint] = id
        "letstv-sa://resource/$id"
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ HTTP

    private fun headersForManifest(): Map<String, String> = LinkedHashMap<String, String>().apply {
        baseHeaders.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) put(name, value) }
        extraManifestHeaders.forEach { (name, value) -> if (name.isNotBlank() && value.isNotBlank()) put(name, value) }
    }

    private fun segmentHeaders(): Map<String, String> = baseHeaders.filterValues { it.isNotBlank() }

    private fun fetchOrThrow(url: String, headers: Map<String, String>, maxBytes: Int): Fetched {
        val parsed = url.toHttpUrlOrNull()
            ?: throw IOException("SAMPLE-AES source is not a valid HTTP URL")
        val request = Request.Builder()
            .url(parsed)
            .get()
            .apply {
                headers.forEach { (name, value) ->
                    if (name.isNotBlank() && value.isNotBlank()) {
                        try {
                            header(name, value)
                        } catch (_: IllegalArgumentException) {
                            // Skip header names/values OkHttp rejects; the rest of the bag still applies.
                        }
                    }
                }
            }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("SAMPLE-AES upstream returned HTTP ${response.code}")
                val body = response.body
                val declared = body.contentLength()
                if (declared > maxBytes) throw IOException("SAMPLE-AES upstream resource is too large")
                val bytes = readBounded(body.byteStream(), maxBytes)
                    ?: throw IOException("SAMPLE-AES upstream resource exceeds the size limit")
                return Fetched(response.request.url.toString(), bytes)
            }
        } catch (failure: IOException) {
            throw failure
        } catch (failure: Exception) {
            throw IOException("SAMPLE-AES upstream request failed", failure)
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

    internal companion object {
        const val MAX_RESOURCES = 8192
        const val MAX_DEDUPE = 16_384
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        const val MAX_MEDIA_BYTES = 64 * 1024 * 1024
        const val MAX_KEY_BYTES = 4 * 1024
        val uriAttribute = Regex("""(URI=")([^"]*)(")""", RegexOption.IGNORE_CASE)

        fun normalizeKeyBytes(bytes: ByteArray): ByteArray? {
            if (bytes.size == 16) return bytes
            val text = String(bytes, Charsets.US_ASCII).trim()
            if (text.length == 32 || text.length == 64) {
                ClearKeys.hexToBytes(text)?.let { decoded ->
                    if (decoded.size == 16 || decoded.size == 32) return decoded.copyOfRange(0, 16)
                }
            }
            if (bytes.size > 16) return bytes.copyOfRange(0, 16)
            return null
        }

        fun decryptSegment(raw: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            if (key.size != 16 || iv.size != 16 || raw.isEmpty()) return raw
            return when (sniffMediaKind(raw)) {
                MediaKind.TS -> SampleAesTsDecryptor.decrypt(raw, key, iv)
                MediaKind.ADTS -> SampleAesAdtsDecryptor.decrypt(raw, key, iv)
                null -> raw
            }
        }

        private fun sniffMediaKind(data: ByteArray): MediaKind? {
            if (data.size >= 188 && (data[0].toInt() and 0xFF) == 0x47 && data.size % 188 == 0) {
                if (data.size == 188 || (data[188].toInt() and 0xFF) == 0x47) return MediaKind.TS
            }
            val offset = SampleAesAdtsDecryptor.skipId3(data, 0)
            if (offset + 1 < data.size &&
                (data[offset].toInt() and 0xFF) == 0xFF &&
                (data[offset + 1].toInt() and 0xF6) == 0xF0
            ) {
                return MediaKind.ADTS
            }
            return null
        }
    }
}

/** Attribute parsing for the HLS tags this package rewrites. */
internal object HlsAttributes {
    private val attribute = Regex("""([A-Za-z0-9-]+)=("[^"]*"|[^,]*)""")

    fun of(line: String): Map<String, String> {
        val body = if (line.contains(':')) line.substringAfter(':') else line
        val result = LinkedHashMap<String, String>()
        attribute.findAll(body).forEach { match ->
            val name = match.groupValues[1].uppercase()
            val value = match.groupValues[2].trim().trim('"')
            if (name.isNotEmpty()) result[name] = value
        }
        return result
    }
}
