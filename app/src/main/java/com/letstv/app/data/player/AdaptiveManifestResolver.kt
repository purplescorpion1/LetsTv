package com.letstv.app.data.player

import androidx.media3.common.MimeTypes
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The manifest that should actually be handed to Media3. */
internal data class ResolvedAdaptiveManifest(
    val url: String,
    val mimeType: String?,
    val fallbackReason: String? = null,
    /**
     * True when the manifest keeps its URL but its SAMPLE-AES segments are decrypted on the way
     * to Media3 by a [SampleAesSession] (the caller needs to build one).
     */
    val sampleAes: Boolean = false,
)

/**
 * Raised when the source manifest uses an HLS protection scheme that Media3 cannot decrypt and no
 * compatible companion manifest could be found.
 */
internal class UnsupportedAdaptiveEncryptionException(
    protection: String,
    attemptedCandidates: Int,
    detail: String? = null,
) : IOException(
    buildString {
        append("This HLS source uses $protection encryption, which Android Media3 cannot decrypt. ")
        if (!detail.isNullOrBlank()) append(detail).append(' ')
        append(
            "LetsTv checked $attemptedCandidates companion manifest locations but found no " +
                "compatible clear DASH/HLS source. Use the broadcaster's clear DASH, Widevine, or " +
                "ClearKey URL instead of this protected HLS URL.",
        )
    },
)

/**
 * Resolves an HLS master before playback so unsupported Apple FairPlay/SAMPLE-AES streams can move
 * to a compatible companion representation.
 *
 * The resolver is deliberately manifest-driven. It first proves that the source declares an
 * unsupported key format, then tries standard manifest links and path-derived companion routes.
 * No channel names, broadcaster URLs, or playlist entries are embedded in the app.
 */
internal object AdaptiveManifestResolver {

    private const val FETCH_TIMEOUT_SECONDS = 10L
    private const val RESOLVE_TIMEOUT_MILLIS = 25_000L
    private const val MAX_MANIFEST_BYTES = 8 * 1_048_576
    private const val MAX_MANIFEST_REQUESTS = 12
    private const val MAX_COMPANION_CANDIDATES = 10

    private val mediaHostPrefixes = setOf("live", "cdn", "media", "stream")
    private val linkEntry = Regex("""<([^>]+)>\s*;\s*([^<]*)""", RegexOption.IGNORE_CASE)
    private val linkRelation = Regex("""(?i)\brel\s*=\s*["']?([^"',;\s]+)""")
    private val linkType = Regex("""(?i)\btype\s*=\s*["']?([^"',;\s]+)""")
    private val absoluteMpdUri = Regex(
        """(?i)(?:https?:)?//[^"'\s<>]+\.mpd(?:\?[^"'\s<>]*)?""",
    )
    private val quotedMpdUri = Regex("""(?i)URI=["']([^"']+\.mpd(?:\?[^"']*)?)["']""")

    suspend fun resolve(
        client: OkHttpClient,
        originalUrl: String,
        headers: Map<String, String>,
        manifestHeaders: Map<String, String>,
        mimeType: String?,
        hasDrmConfiguration: Boolean,
        sampleAesKeys: SampleAesKeyMaterial? = null,
    ): ResolvedAdaptiveManifest {
        if (mimeType != MimeTypes.APPLICATION_M3U8) {
            return ResolvedAdaptiveManifest(originalUrl, mimeType)
        }

        return try {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) {
                resolveWithin(
                    client = client,
                    originalUrl = originalUrl,
                    headers = headers,
                    manifestHeaders = manifestHeaders,
                    hasDrmConfiguration = hasDrmConfiguration,
                    sampleAesKeys = sampleAesKeys,
                )
            } ?: ResolvedAdaptiveManifest(originalUrl, mimeType)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unsupported: UnsupportedAdaptiveEncryptionException) {
            throw unsupported
        } catch (_: Exception) {
            // A diagnostic probe must never make an otherwise playable source fail. The player will
            // still receive the original URL and can report its own error if the source is broken.
            ResolvedAdaptiveManifest(originalUrl, mimeType)
        }
    }

    private suspend fun resolveWithin(
        client: OkHttpClient,
        originalUrl: String,
        headers: Map<String, String>,
        manifestHeaders: Map<String, String>,
        hasDrmConfiguration: Boolean,
        sampleAesKeys: SampleAesKeyMaterial?,
    ): ResolvedAdaptiveManifest = withContext(Dispatchers.IO) {
        val probeClient = client.newBuilder()
            .callTimeout(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val probeHeaders = mergeHeaders(headers, manifestHeaders)
        val initial = fetchManifest(probeClient, originalUrl, probeHeaders)
            ?: return@withContext ResolvedAdaptiveManifest(originalUrl, MimeTypes.APPLICATION_M3U8)
        val kind = classify(initial.contentType, initial.body)
        if (kind != ManifestKind.HLS) {
            return@withContext ResolvedAdaptiveManifest(originalUrl, kind.mimeType)
        }

        val parsed = HlsManifestParser.parse(initial.body, initial.finalUrl)
        val budget = RequestBudget(MAX_MANIFEST_REQUESTS)
        val sourceInspection = inspectHlsCompatibility(
            client = probeClient,
            manifest = parsed,
            headers = probeHeaders,
            depth = 1,
            budget = budget,
        )
        val protection = sourceInspection.unsupportedProtection
            ?: return@withContext ResolvedAdaptiveManifest(originalUrl, MimeTypes.APPLICATION_M3U8)
        val sampleAesTag = sourceInspection.sampleAes
        if (sampleAesTag != null && SampleAesKeys.canDecrypt(sampleAesTag, sampleAesKeys)) {
            // Keep the broadcaster manifest URL; the player decrypts what Media3 cannot.
            return@withContext ResolvedAdaptiveManifest(
                url = originalUrl,
                mimeType = MimeTypes.APPLICATION_M3U8,
                sampleAes = true,
            )
        }

        val candidates = companionCandidates(originalUrl, initial)
        var attempted = 0
        for (candidate in candidates) {
            if (!budget.take()) continue
            attempted++
            val candidateHeaders = headersForHost(originalUrl, candidate, probeHeaders)
            val response = fetchManifest(probeClient, candidate, candidateHeaders) ?: continue
            when (classify(response.contentType, response.body)) {
                ManifestKind.DASH -> {
                    if (isCompatibleDash(response.body, hasDrmConfiguration)) {
                        return@withContext ResolvedAdaptiveManifest(
                            url = candidate,
                            mimeType = MimeTypes.APPLICATION_MPD,
                            fallbackReason = protection,
                        )
                    }
                }

                ManifestKind.HLS -> {
                    val candidateManifest = HlsManifestParser.parse(response.body, response.finalUrl)
                    val candidateInspection = inspectHlsCompatibility(
                        client = probeClient,
                        manifest = candidateManifest,
                        headers = candidateHeaders,
                        depth = 1,
                        budget = budget,
                    )
                    if (candidateInspection.verifiedClear) {
                        return@withContext ResolvedAdaptiveManifest(
                            url = candidate,
                            mimeType = MimeTypes.APPLICATION_M3U8,
                            fallbackReason = protection,
                        )
                    }
                }

                ManifestKind.SMOOTH_STREAMING,
                ManifestKind.UNKNOWN,
                -> Unit
            }
        }

        throw UnsupportedAdaptiveEncryptionException(
            protection = protection,
            attemptedCandidates = attempted,
            detail = sampleAesDetail(sampleAesTag, sampleAesKeys),
        )
    }

    /** Explains why a SAMPLE-AES tag was judged undecryptable, when the reason is key material. */
    private fun sampleAesDetail(
        tag: SampleAesTag?,
        keys: SampleAesKeyMaterial?,
    ): String? {
        if (tag == null) return null
        if (!tag.method.trim().equals("SAMPLE-AES", ignoreCase = true)) return null
        if (!SampleAesKeys.isFairPlayKeyFormat(tag.keyFormat, tag.uri)) return null
        if (keys == null) {
            return "FairPlay key delivery needs Apple's CDM, which Android does not have; supply " +
                "a static SAMPLE-AES key in license_key."
        }
        if (keys.resolveKey(tag.uri) == null) {
            return "No key in license_key matches the stream's FairPlay key id."
        }
        if (!tag.hasMap && keys.kiv == null && SampleAesKeys.parseIv(tag.iv) == null) {
            return "A FairPlay licence response also carries the stream IV (KIV); the playlist " +
                "does not include it. Supply the presentation key (key||iv) or kid:key:iv in " +
                "license_key to decrypt SAMPLE-AES in software."
        }
        return null
    }

    /**
     * Checks both the supplied manifest and one representative child playlist. A missing or failed
     * child request is deliberately *not* treated as proof of clear content: accepting that as a
     * fallback would replace a working diagnostic with a less useful playback failure.
     */
    private suspend fun inspectHlsCompatibility(
        client: OkHttpClient,
        manifest: HlsManifestParser.ParsedManifest,
        headers: Map<String, String>,
        depth: Int,
        budget: RequestBudget,
    ): HlsInspection {
        manifest.unsupportedProtection?.let { protection ->
            return HlsInspection(unsupportedProtection = protection, sampleAes = manifest.sampleAes)
        }
        if (!manifest.hasRenditions) {
            return HlsInspection(verifiedClear = true)
        }
        if (depth <= 0) return HlsInspection()

        for (uri in manifest.representativeUris) {
            if (!budget.take()) return HlsInspection()
            val response = fetchManifest(client, uri, headers) ?: continue
            if (classify(response.contentType, response.body) != ManifestKind.HLS) continue
            val child = HlsManifestParser.parse(response.body, response.finalUrl)
            child.unsupportedProtection?.let { protection ->
                return HlsInspection(unsupportedProtection = protection, sampleAes = child.sampleAes)
            }
            if (!child.hasRenditions) {
                return HlsInspection(verifiedClear = true)
            }
            val nested = inspectHlsCompatibility(
                client = client,
                manifest = child,
                headers = headers,
                depth = depth - 1,
                budget = budget,
            )
            if (nested.unsupportedProtection != null || nested.verifiedClear) return nested
        }
        return HlsInspection()
    }

    private suspend fun fetchManifest(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
    ): FetchedManifest? {
        val parsedUrl = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder()
            .url(parsedUrl)
            .get()
            .apply {
                headers.forEach { (name, value) ->
                    if (name.isNotBlank() && value.isNotBlank()) {
                        runCatching { header(name, value) }
                    }
                }
            }
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val manifest = try {
                        response.use { completed ->
                            if (!completed.isSuccessful) return@use null
                            val body = completed.body ?: return@use null
                            if (body.contentLength() > MAX_MANIFEST_BYTES) return@use null
                            val bytes = readBounded(body.byteStream(), MAX_MANIFEST_BYTES) ?: return@use null
                            FetchedManifest(
                                finalUrl = completed.request.url.toString(),
                                contentType = completed.header("Content-Type"),
                                body = bytes.toString(Charsets.UTF_8),
                                linkHeaders = completed.headers.values("Link"),
                            )
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (continuation.isActive) continuation.resume(manifest)
                }
            })
        }
    }

    private fun readBounded(stream: java.io.InputStream, limit: Int): ByteArray? {
        val output = ByteArrayOutputStream(minOf(limit, 64 * 1_024))
        val buffer = ByteArray(16 * 1_024)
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

    private fun classify(contentType: String?, body: String): ManifestKind {
        val normalizedType = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
        if (normalizedType != null) {
            if (normalizedType.contains("mpegurl")) return ManifestKind.HLS
            if (normalizedType.contains("dash+xml")) return ManifestKind.DASH
            if (normalizedType.contains("ms-sstr+xml")) return ManifestKind.SMOOTH_STREAMING
        }
        val text = body.trimStart('\uFEFF', '\u0000', ' ', '\t', '\r', '\n')
        if (text.startsWith("#EXTM3U", ignoreCase = true)) return ManifestKind.HLS
        if (text.contains("<MPD", ignoreCase = true)) return ManifestKind.DASH
        if (text.contains("<SmoothStreamingMedia", ignoreCase = true)) return ManifestKind.SMOOTH_STREAMING
        return ManifestKind.UNKNOWN
    }

    private fun isCompatibleDash(body: String, hasDrmConfiguration: Boolean): Boolean {
        if (body.contains("com.apple.streamingkeydelivery", ignoreCase = true)) return false
        val hasContentProtection = Regex("<ContentProtection\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(body)
        return !hasContentProtection || hasDrmConfiguration
    }

    private fun companionCandidates(originalUrl: String, initial: FetchedManifest): List<String> {
        val candidates = LinkedHashSet<String>()
        candidates += linkedManifestCandidates(initial)
        candidates += derivedRouteCandidates(originalUrl)
        candidates += derivedRouteCandidates(initial.finalUrl)
        candidates += suffixCompanions(initial.finalUrl)
        return candidates
            .filter {
                it != originalUrl &&
                    it != initial.finalUrl &&
                    it.toHttpUrlOrNull() != null
            }
            .take(MAX_COMPANION_CANDIDATES)
    }

    private fun linkedManifestCandidates(initial: FetchedManifest): List<String> {
        val base = initial.finalUrl.toHttpUrlOrNull() ?: return emptyList()
        val result = LinkedHashSet<String>()

        initial.linkHeaders.forEach { header ->
            linkEntry.findAll(header).forEach { match ->
                val relation = linkRelation.find(match.groupValues.getOrNull(2).orEmpty())
                    ?.groupValues
                    ?.getOrNull(1)
                    .orEmpty()
                val type = linkType.find(match.groupValues.getOrNull(2).orEmpty())
                    ?.groupValues
                    ?.getOrNull(1)
                    .orEmpty()
                if (relation.contains("alternate", ignoreCase = true) ||
                    type.contains("dash", ignoreCase = true) ||
                    type.contains("mpegurl", ignoreCase = true)
                ) {
                    base.resolve(match.groupValues[1])?.let { result += it.toString() }
                }
            }
        }

        absoluteMpdUri.findAll(initial.body).forEach { match ->
            base.resolve(match.groupValues[1])?.let { result += it.toString() }
        }
        quotedMpdUri.findAll(initial.body).forEach { match ->
            base.resolve(match.groupValues[1])?.let { result += it.toString() }
        }
        return result.toList()
    }

    private fun suffixCompanions(finalUrl: String): List<String> {
        val parsed = finalUrl.toHttpUrlOrNull() ?: return emptyList()
        val path = parsed.encodedPath
        val result = LinkedHashSet<String>()
        val lowerPath = path.lowercase()
        if (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u")) {
            result += parsed.newBuilder()
                .encodedPath(path.substring(0, path.lastIndexOf('.')).plus(".mpd"))
                .query(null)
                .fragment(null)
                .build()
                .toString()
            val slash = path.lastIndexOf('/')
            if (slash > 0) {
                result += parsed.newBuilder()
                    .encodedPath(path.substring(0, slash + 1).plus(".mpd"))
                    .query(null)
                    .fragment(null)
                    .build()
                    .toString()
            }
        } else if (!path.contains('.')) {
            result += parsed.newBuilder()
                .encodedPath(path.trimEnd('/').plus("/.mpd"))
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }
        return result.toList()
    }

    /**
     * Derives companion routes from the shape of a live media package. A path such as
     * `/live/a/asset/asset.isml/asset.m3u8` yields `/e-live/asset/stream.isml/.mpd` on common
     * sibling hosts. The asset key comes from the URL itself; no broadcaster or channel mapping is
     * stored in the app.
     */
    internal fun derivedRouteCandidates(rawUrl: String): List<String> {
        val source = rawUrl.toHttpUrlOrNull() ?: return emptyList()
        val segments = source.pathSegments.filter { it.isNotBlank() }
        val packageIndex = segments.indexOfFirst { segment ->
            val extension = segment.substringAfterLast('.', "")
            extension.equals("isml", ignoreCase = true) || extension.equals("ism", ignoreCase = true)
        }
        if (packageIndex <= 0) return emptyList()

        val assetKey = segments[packageIndex].substringBeforeLast('.').trim()
        if (assetKey.isBlank()) return emptyList()
        val packageExtension = segments[packageIndex].substringAfterLast('.', "isml")
        val routePrefix = when (segments.first().lowercase()) {
            "live" -> "e-live"
            "vod" -> "e-vod"
            else -> return emptyList()
        }

        val result = LinkedHashSet<String>()
        companionHosts(source.host).forEach { host ->
            listOf("mpd", "m3u8").forEach { manifestExtension ->
                val builder = source.newBuilder()
                    .host(host)
                    .query(null)
                    .fragment(null)
                    .encodedPath("/")
                builder.addPathSegment(routePrefix)
                builder.addPathSegment(assetKey)
                builder.addPathSegment("stream.$packageExtension")
                builder.addPathSegment(".$manifestExtension")
                result += builder.build().toString()
            }
        }
        return result.toList()
    }

    private fun companionHosts(host: String): List<String> {
        if (!host.contains('.')) return listOf(host)
        val labels = host.split('.')
        val base = if (labels.size >= 3 && labels.first() in mediaHostPrefixes) {
            labels.drop(1).joinToString(".")
        } else {
            host
        }
        return if (base.startsWith("www.")) {
            listOf(base, host)
        } else {
            listOf("www.$base", base, host)
        }
    }

    private fun mergeHeaders(
        requestHeaders: Map<String, String>,
        manifestHeaders: Map<String, String>,
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        requestHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) merged[name] = value
        }
        manifestHeaders.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) merged[name] = value
        }
        return merged
    }

    private fun headersForHost(
        originalUrl: String,
        candidateUrl: String,
        headers: Map<String, String>,
    ): Map<String, String> {
        val original = originalUrl.toHttpUrlOrNull() ?: return headers
        val candidate = candidateUrl.toHttpUrlOrNull() ?: return headers
        if (original.scheme.equals(candidate.scheme, ignoreCase = true) &&
            original.host.equals(candidate.host, ignoreCase = true) &&
            original.port == candidate.port
        ) {
            return headers
        }
        return headers.filterKeys { name ->
            !name.equals("Authorization", ignoreCase = true) &&
                !name.equals("Proxy-Authorization", ignoreCase = true) &&
                !name.equals("Cookie", ignoreCase = true) &&
                !name.equals("Host", ignoreCase = true)
        }
    }

    private data class FetchedManifest(
        val finalUrl: String,
        val contentType: String?,
        val body: String,
        val linkHeaders: List<String>,
    )

    private data class HlsInspection(
        val unsupportedProtection: String? = null,
        val verifiedClear: Boolean = false,
        val sampleAes: SampleAesTag? = null,
    )

    private class RequestBudget(private var remaining: Int) {
        fun take(): Boolean {
            if (remaining <= 0) return false
            remaining--
            return true
        }
    }

    private enum class ManifestKind(val mimeType: String?) {
        HLS(MimeTypes.APPLICATION_M3U8),
        DASH(MimeTypes.APPLICATION_MPD),
        SMOOTH_STREAMING(MimeTypes.APPLICATION_SS),
        UNKNOWN(null),
    }
}

/** The HLS fields needed for protection checks and representative child-playlist inspection. */
internal object HlsManifestParser {

    data class ParsedManifest(
        val variantUris: List<String>,
        val audioUris: List<String>,
        val subtitleUris: List<String>,
        val unsupportedProtection: String?,
        /** The first SAMPLE-AES / FairPlay key tag, with its IV and whether an EXT-X-MAP exists. */
        val sampleAes: SampleAesTag? = null,
    ) {
        val representativeUris: List<String>
            get() = (variantUris.take(1) + audioUris.take(1)).distinct()

        val hasRenditions: Boolean
            get() = variantUris.isNotEmpty() || audioUris.isNotEmpty() || subtitleUris.isNotEmpty()
    }

    fun parse(body: String, baseUrl: String): ParsedManifest {
        val base = baseUrl.toHttpUrlOrNull()
        val variants = LinkedHashSet<String>()
        val audio = LinkedHashSet<String>()
        val subtitles = LinkedHashSet<String>()
        var protection: String? = null
        var sampleAes: SampleAesTag? = null
        var hasMap = false
        var pendingVariant = false

        body.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) -> {
                        pendingVariant = true
                    }

                    line.startsWith("#EXT-X-I-FRAME-STREAM-INF:", ignoreCase = true) -> {
                        quotedAttribute(line, "URI")?.let { resolve(base, it)?.let(variants::add) }
                    }

                    line.startsWith("#EXT-X-MEDIA:", ignoreCase = true) -> {
                        val uri = quotedAttribute(line, "URI")
                        val type = bareAttribute(line, "TYPE")?.uppercase()
                        if (uri != null) {
                            val resolved = resolve(base, uri)
                            when (type) {
                                "AUDIO" -> resolved?.let(audio::add)
                                "SUBTITLES" -> resolved?.let(subtitles::add)
                                else -> Unit
                            }
                        }
                    }

                    line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                        hasMap = true
                    }

                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) ||
                        line.startsWith("#EXT-X-SESSION-KEY:", ignoreCase = true) -> {
                        protection = protection ?: keyProtection(line)
                        if (sampleAes == null) sampleAes = sampleAesTag(line)
                    }
                }
                return@forEach
            }

            if (pendingVariant) {
                resolve(base, line)?.let(variants::add)
                pendingVariant = false
            }
        }

        return ParsedManifest(
            variantUris = variants.toList(),
            audioUris = audio.toList(),
            subtitleUris = subtitles.toList(),
            unsupportedProtection = protection,
            sampleAes = sampleAes?.copy(hasMap = hasMap),
        )
    }

    private fun sampleAesTag(tag: String): SampleAesTag? {
        val method = bareAttribute(tag, "METHOD")?.uppercase().orEmpty()
        val keyFormat = quotedAttribute(tag, "KEYFORMAT")
        val uri = quotedAttribute(tag, "URI")
        val sampleAes = method.startsWith("SAMPLE-AES")
        val fairPlay = SampleAesKeys.isFairPlayKeyFormat(keyFormat, uri)
        if (!sampleAes && !fairPlay) return null
        val iv = quotedAttribute(tag, "IV") ?: bareAttribute(tag, "IV")
        return SampleAesTag(
            method = method,
            keyFormat = keyFormat,
            uri = uri,
            iv = iv,
        )
    }

    private fun keyProtection(tag: String): String? {
        val method = bareAttribute(tag, "METHOD")?.uppercase()
        val keyFormat = quotedAttribute(tag, "KEYFORMAT").orEmpty()
        val uri = quotedAttribute(tag, "URI").orEmpty()
        val sampleAes = method?.startsWith("SAMPLE-AES") == true
        val fairPlay = uri.startsWith("skd:", ignoreCase = true) ||
            keyFormat.contains("apple", ignoreCase = true) ||
            keyFormat.contains("streamingkeydelivery", ignoreCase = true)
        return when {
            sampleAes && fairPlay -> "Apple FairPlay/SAMPLE-AES"
            sampleAes -> "SAMPLE-AES"
            fairPlay -> "Apple FairPlay/SAMPLE-AES"
            else -> null
        }
    }

    private fun quotedAttribute(tag: String, name: String): String? {
        val pattern = Regex(
            """(?i)(?:^|[,:])""" + Regex.escape(name) + """\s*=\s*["']([^"']*)["']""",
        )
        return pattern.find(tag)?.groupValues?.getOrNull(1)
    }

    private fun bareAttribute(tag: String, name: String): String? {
        val pattern = Regex(
            """(?i)(?:^|[,:])""" + Regex.escape(name) + """\s*=\s*([^,"'\s]+)""",
        )
        return pattern.find(tag)?.groupValues?.getOrNull(1)
    }

    private fun resolve(base: HttpUrl?, rawUri: String): String? {
        val value = rawUri.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("data:", ignoreCase = true)) return null
        return base?.resolve(value)?.toString()
    }
}
