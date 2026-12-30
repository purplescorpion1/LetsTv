package com.letstv.app.data.remote

import com.letstv.app.data.model.Channel
import java.io.IOException
import java.io.InputStream
import java.io.Reader
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Tolerant #EXTM3U parser for the formats real IPTV providers emit.
 *
 * The parser is deliberately streaming: a playlist body is consumed line by line instead of being
 * copied into one giant String. That keeps a broken `Content-Length` or a mislabelled HLS media
 * playlist from exhausting the Android heap before the first channel is created.
 *
 * Supported provider quirks:
 *  - quoted, single-quoted and bare EXTINF attributes;
 *  - #KODIPROP blocks before or after #EXTINF;
 *  - #EXTGRP and #EXTVLCOPT before or after #EXTINF;
 *  - URL-only lists without #EXTINF;
 *  - relative stream and logo URLs, resolved against the final URL after redirects;
 *  - `url|Header=Value` request headers;
 *  - UTF-8 BOMs and CRLF line endings.
 */
class M3uParser {

    /** Parse an already-materialized playlist. Prefer the [InputStream] overload for network data. */
    fun parse(
        content: String,
        playlistId: String,
        defaultHeaders: Map<String, String> = emptyMap(),
        baseUrl: String? = null,
    ): List<Channel> = parseLines(
        lines = content.lineSequence(),
        playlistId = playlistId,
        defaultHeaders = defaultHeaders,
        baseUrl = baseUrl,
    )

    /** Parse a playlist without retaining the complete response body in memory. */
    fun parse(
        input: InputStream,
        playlistId: String,
        defaultHeaders: Map<String, String> = emptyMap(),
        baseUrl: String? = null,
    ): List<Channel> = input.reader(Charsets.UTF_8).buffered().use { reader ->
        parseLines(
            lines = reader.readBoundedLines(MAX_LINE_CHARACTERS),
            playlistId = playlistId,
            defaultHeaders = defaultHeaders,
            baseUrl = baseUrl,
        )
    }

    private fun parseLines(
        lines: Sequence<String>,
        playlistId: String,
        defaultHeaders: Map<String, String>,
        baseUrl: String?,
    ): List<Channel> {
        val channels = ArrayList<Channel>(512)
        // A repeated entry (same resolved URL and name) would otherwise reuse the stable channel id
        // and break list keys and favourites, so only the first occurrence is kept.
        val seenIds = HashSet<String>(512)
        var pending: Pending? = null
        val orphanProps = LinkedHashMap<String, String>()
        val orphanVlcOptions = LinkedHashMap<String, String>()
        var orphanGroup: String? = null
        var counter = 0
        var firstContentLine = true

        for (raw in lines) {
            var line = raw.trim()
            if (firstContentLine) {
                line = line.removePrefix("\uFEFF").trim()
            }
            if (line.isEmpty()) continue

            val lower = line.lowercase()
            if (lower.startsWith("<!doctype html") || lower.startsWith("<html") || lower.startsWith("<head")) {
                throw M3uParseException(
                    "The server returned an HTML page instead of an M3U playlist. The playlist may " +
                        "require a login, or the Flask route may be returning its index page.",
                )
            }
            if (line.startsWith("{") || line.startsWith("[")) {
                throw M3uParseException("The server returned JSON instead of an M3U playlist.")
            }
            firstContentLine = false

            hlsKind(line)?.let { kind ->
                throw M3uParseException(
                    when (kind) {
                        HlsKind.MASTER ->
                            "This is an HLS master playlist, not an IPTV channel list. It describes " +
                                "media variants rather than channels. Add the provider's channel-list " +
                                "URL; individual channel stream URLs may still end in .m3u8."
                        HlsKind.MEDIA ->
                            "This is an HLS media playlist, not an IPTV channel list. Its #EXTINF " +
                                "records describe media segments rather than channels. Add the " +
                                "provider's channel-list URL."
                    },
                )
            }

            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> Unit

                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val parsed = parseExtInf(line)
                    if (parsed.durationOnly) {
                        throw M3uParseException(
                            "This is an HLS media playlist, not an IPTV channel list. Its #EXTINF " +
                                "records contain segment durations rather than channel names.",
                        )
                    }
                    pending = parsed.apply {
                        kodiProps.putAll(orphanProps)
                        orphanProps.clear()
                        vlcOptions.putAll(orphanVlcOptions)
                        orphanVlcOptions.clear()
                        group = orphanGroup
                        orphanGroup = null
                    }
                }

                line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val body = line.substringAfter(':').trim()
                    val key = body.substringBefore('=', "").trim()
                    val value = body.substringAfter('=', "").trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        val target = pending
                        if (target != null) target.kodiProps[key] = value else orphanProps[key] = value
                    }
                }

                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    val group = line.substringAfter(':').trim()
                    val target = pending
                    if (target != null) target.group = group else orphanGroup = group
                }

                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val option = line.substringAfter(':').trim()
                    val key = option.substringBefore('=').trim()
                    val value = option.substringAfter('=', "").trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        val target = pending
                        if (target != null) target.vlcOptions[key] = value else orphanVlcOptions[key] = value
                    }
                }

                line.startsWith("#") || line.startsWith(";") -> Unit

                else -> {
                    val (rawUrl, inlineHeaders) = splitInlineHeaders(line)
                    if (rawUrl.isEmpty()) continue
                    val resolvedUrl = resolveUrl(rawUrl, baseUrl)
                    counter++

                    val entry = pending
                    val built = if (entry != null) {
                        pending = null
                        buildChannel(
                            playlistId = playlistId,
                            p = entry,
                            url = resolvedUrl,
                            index = counter,
                            defaultHeaders = defaultHeaders,
                            inlineHeaders = inlineHeaders,
                            baseUrl = baseUrl,
                        )
                    } else {
                        // Some hand-written playlists contain only URLs. Treat those as channels
                        // instead of silently returning an empty playlist.
                        val fallback = Pending(
                            attrs = emptyMap(),
                            name = nameFromUrl(resolvedUrl).orEmpty(),
                            durationOnly = false,
                        )
                        buildChannel(
                            playlistId = playlistId,
                            p = fallback,
                            url = resolvedUrl,
                            index = counter,
                            defaultHeaders = defaultHeaders,
                            inlineHeaders = inlineHeaders,
                            baseUrl = baseUrl,
                        )
                    }
                    if (seenIds.add(built.id)) channels.add(built)
                    if (channels.size > MAX_CHANNELS) {
                        throw M3uParseException(
                            "The playlist contains more than $MAX_CHANNELS channel entries. The " +
                                "server may be returning a segment list instead of a channel list.",
                        )
                    }
                }
            }
        }

        if (channels.isEmpty()) {
            throw M3uParseException("No playable channel entries were found in the playlist.")
        }
        return channels
    }

    private fun parseExtInf(line: String): Pending {
        val body = line.substringAfter(':', "").trim()
        // Attributes live before the first unquoted comma; the display name follows it.
        val split = splitExtInf(body)
        val attrPart = split.first
        val name = split.second

        val attrs = LinkedHashMap<String, String>()
        ATTR_REGEX.findAll(attrPart).forEach { match ->
            val key = (
                match.groups[1]?.value
                    ?: match.groups[3]?.value
                    ?: match.groups[5]?.value
                    ?: return@forEach
                ).lowercase()
            val value = match.groups[2]?.value
                ?: match.groups[4]?.value
                ?: match.groups[6]?.value
                ?: ""
            attrs[key] = value
        }

        // HLS segment records look like `#EXTINF:10.0,`; channel records either carry metadata
        // attributes or a display name after the comma.
        val durationOnly = attrs.isEmpty() &&
            name.isBlank() &&
            attrPart.trim().toDoubleOrNull() != null
        return Pending(attrs = attrs, name = name, durationOnly = durationOnly)
    }

    private fun buildChannel(
        playlistId: String,
        p: Pending,
        url: String,
        index: Int,
        defaultHeaders: Map<String, String>,
        inlineHeaders: Map<String, String> = emptyMap(),
        baseUrl: String? = null,
    ): Channel {
        val headers = LinkedHashMap(defaultHeaders)

        fun header(name: String, value: String?) {
            if (!value.isNullOrBlank()) headers[name] = value
        }

        header("User-Agent", p.attrs["http-user-agent"])
        header("User-Agent", p.vlcOptions.valueFor("http-user-agent"))
        header("Referer", p.attrs["http-referrer"])
        header("Referer", p.vlcOptions.valueFor("http-referrer"))
        header("Origin", p.attrs["http-origin"])

        p.vlcOptions.forEach { (key, value) ->
            val normalized = key.lowercase()
            if (normalized.startsWith("http-") &&
                normalized !in setOf("http-user-agent", "http-referrer")
            ) {
                headers[normalized.removePrefix("http-").replaceFirstChar { it.uppercase() }] = value
            }
        }
        // Kodi-style `stream-url|User-Agent=...&Referer=...` overrides the playlist defaults.
        inlineHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) headers[key] = value
        }

        // KODIPROP wins over the EXTINF mirror of the same key: it is the Kodi-native channel.
        fun prop(name: String): String? =
            p.kodiProps.valueFor(name)
                ?: p.attrs.valueFor(name)
                ?: p.vlcOptions.valueFor(name)

        val manifestType = prop("inputstream.adaptive.manifest_type")
        val licenseType = prop("inputstream.adaptive.license_type")
        val licenseRaw = prop("inputstream.adaptive.license_key")
        val licenseUrl = prop("inputstream.adaptive.license_url")

        // `license_key=value|Header=One&Header2=Two` — the pipe separates the payload from the
        // request properties the licence server demands.
        val licenseKey = licenseRaw?.substringBefore('|')?.trim()?.takeIf { it.isNotEmpty() }
        val licenseHeaders = LinkedHashMap<String, String>()
        licenseRaw?.substringAfter('|', "")?.let { licenseHeaders.putAll(parseHeaderString(it)) }

        val manifestHeaders = parseHeaderString(prop("inputstream.adaptive.manifest_headers"))
        val streamHeaders = parseHeaderString(prop("inputstream.adaptive.stream_headers"))

        val name = p.attrs["tvg-name"].takeUnless { it.isNullOrBlank() }
            ?: p.name.takeUnless { it.isBlank() }
            ?: nameFromUrl(url)
            ?: "Channel $index"

        val number = p.attrs["tvg-chno"]?.toIntOrNull()
            ?: p.attrs["channel-number"]?.toIntOrNull()
            ?: index
        val rawLogo = p.attrs["tvg-logo"] ?: p.attrs["logo"]

        return Channel(
            id = stableId(playlistId, url, name),
            playlistId = playlistId,
            name = name,
            url = url,
            logoUrl = rawLogo?.let { resolveUrl(it, baseUrl) },
            groupTitle = primaryGroup(p.group ?: p.attrs["group-title"]),
            tvgId = p.attrs["tvg-id"],
            tvgName = p.attrs["tvg-name"],
            channelNumber = number,
            headers = headers,
            manifestHeaders = manifestHeaders,
            streamHeaders = streamHeaders,
            licenseHeaders = licenseHeaders,
            manifestType = manifestType,
            licenseType = licenseType,
            licenseKey = licenseKey,
            licenseUrl = licenseUrl?.let { resolveUrl(it, baseUrl) },
        )
    }

    /**
     * Several providers (iptv-org among them) pack multiple categories into one
     * `group-title="Animation;Kids;Music"`. The first token is the real shelf; keeping the whole
     * string turns every filter chip into a unique slab and defeats grouping entirely.
     */
    private fun primaryGroup(raw: String?): String? =
        raw?.split(';', '|', '/')
            ?.asSequence()
            ?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }

    private fun stableId(playlistId: String, url: String, name: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest("$playlistId|$url|$name".toByteArray())
        return bytes.take(12).joinToString("") { "%02x".format(it) }
    }

    private data class Pending(
        val attrs: Map<String, String>,
        val name: String,
        val durationOnly: Boolean,
        var group: String? = null,
        val vlcOptions: MutableMap<String, String> = LinkedHashMap(),
        val kodiProps: MutableMap<String, String> = LinkedHashMap(),
    )

    private enum class HlsKind {
        MASTER,
        MEDIA,
    }

    private companion object {
        const val MAX_CHANNELS = 100_000
        const val MAX_LINE_CHARACTERS = 1_048_576

        val ATTR_REGEX = Regex(
            """([A-Za-z0-9_.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s,]+))""",
        )

        /** Case-insensitive property lookup; providers are inconsistent about key casing. */
        fun Map<String, String>.valueFor(name: String): String? =
            entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        private val HEADER_PAIR_SPLIT = Regex("""[&|](?=[A-Za-z0-9._-]+=)""")

        /**
         * `K=V&K2=V2` (or `K=V|K2=V2`) used by `manifest_headers` / `stream_headers`, the
         * licence-key pipe, and inline URL headers. Values are often percent-encoded; decode only
         * when a percent sign is present so base64 payloads containing `+` survive untouched.
         */
        fun parseHeaderString(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            raw.split(HEADER_PAIR_SPLIT).forEach { token ->
                val key = token.substringBefore('=', "").trim()
                val value = token.substringAfter('=', "").trim()
                if (key.isEmpty() || value.isEmpty()) return@forEach
                out[decodeHeader(key)] = decodeHeader(value)
            }
            return out
        }

        fun decodeHeader(value: String): String =
            if (value.contains('%')) {
                runCatching {
                    URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
                }.getOrDefault(value)
            } else {
                value
            }

        fun splitInlineHeaders(line: String): Pair<String, Map<String, String>> {
            val pipe = line.indexOf('|')
            if (pipe <= 0) return line to emptyMap()
            val url = line.substring(0, pipe).trim()
            val options = line.substring(pipe + 1).trim()
            if (url.isEmpty() || !options.contains('=')) return line to emptyMap()
            return url to parseHeaderString(options)
        }

        fun resolveUrl(raw: String, baseUrl: String?): String {
            val cleaned = raw.trim()
            if (baseUrl.isNullOrBlank()) return cleaned
            return runCatching {
                val target = URI(cleaned)
                if (target.isAbsolute) cleaned else URI(baseUrl).resolve(target).toString()
            }.getOrDefault(cleaned)
        }

        fun nameFromUrl(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull()
            val path = uri?.path?.substringAfterLast('/').orEmpty()
            val candidate = path.substringBefore('?').substringBefore('#').let {
                if (it.endsWith(".m3u8", ignoreCase = true) || it.endsWith(".m3u", ignoreCase = true)) {
                    it.substringBeforeLast('.')
                } else {
                    it
                }
            }
            if (candidate.isNotBlank()) {
                return runCatching { URLDecoder.decode(candidate, "UTF-8") }.getOrDefault(candidate)
            }
            return uri?.host?.takeIf { it.isNotBlank() }
        }

        /**
         * Split an `#EXTINF` body at the first comma outside a quoted attribute value, so
         * `group-title="News, Sport"` does not cut the attribute list in half.
         */
        fun splitExtInf(body: String): Pair<String, String> {
            var doubleQuoted = false
            var singleQuoted = false
            for (i in body.indices) {
                when (body[i]) {
                    '"' -> if (!singleQuoted) doubleQuoted = !doubleQuoted
                    '\'' -> if (!doubleQuoted) singleQuoted = !singleQuoted
                    ',' -> if (!doubleQuoted && !singleQuoted) {
                        return body.substring(0, i) to body.substring(i + 1).trim()
                    }
                }
            }
            return body to ""
        }

        fun hlsKind(line: String): HlsKind? {
            val tag = line.substringBefore(':').uppercase()
            return when (tag) {
                "#EXT-X-STREAM-INF",
                "#EXT-X-I-FRAME-STREAM-INF",
                "#EXT-X-MEDIA",
                "#EXT-X-SESSION-DATA",
                "#EXT-X-SESSION-KEY",
                "#EXT-X-CONTENT-STEERING" -> HlsKind.MASTER
                "#EXT-X-TARGETDURATION",
                "#EXT-X-MEDIA-SEQUENCE",
                "#EXT-X-PLAYLIST-TYPE",
                "#EXT-X-KEY",
                "#EXT-X-MAP",
                "#EXT-X-BYTERANGE",
                "#EXT-X-DISCONTINUITY",
                "#EXT-X-PROGRAM-DATE-TIME",
                "#EXT-X-DATERANGE",
                "#EXT-X-START",
                "#EXT-X-SKIP",
                "#EXT-X-GAP",
                "#EXT-X-PART",
                "#EXT-X-PRELOAD-HINT",
                "#EXT-X-RENDITION-REPORT",
                "#EXT-X-ENDLIST" -> HlsKind.MEDIA
                else -> null
            }
        }
    }
}

/** Reads lines without allowing one malformed response to build an unbounded String. */
private fun Reader.readBoundedLines(maxCharacters: Int): Sequence<String> {
    val source = this
    return sequence {
        val chunk = CharArray(8_192)
        val line = StringBuilder()
        var previousWasCarriageReturn = false

        while (true) {
            val count = source.read(chunk, 0, chunk.size)
            if (count < 0) break
            for (index in 0 until count) {
                val character = chunk[index]
                if (previousWasCarriageReturn) {
                    previousWasCarriageReturn = false
                    if (character == '\n') continue
                }
                when (character) {
                    '\n' -> {
                        yield(line.toString())
                        line.setLength(0)
                    }
                    '\r' -> {
                        yield(line.toString())
                        line.setLength(0)
                        previousWasCarriageReturn = true
                    }
                    else -> {
                        line.append(character)
                        if (line.length > maxCharacters) {
                            throw M3uParseException(
                                "A playlist line exceeded the $maxCharacters-character safety limit. " +
                                    "The response is malformed or is not a channel playlist.",
                            )
                        }
                    }
                }
            }
        }
        if (line.isNotEmpty()) yield(line.toString())
    }
}

/** A playlist response was fetched successfully but is not a usable channel list. */
class M3uParseException(message: String) : IOException(message)
