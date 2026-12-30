package com.letstv.app.data.remote

import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure Stalker / Ministra middleware protocol helpers: portal address normalisation, the MAG
 * identity derived from a MAC address, `load.php` URL construction and JSON parsing. Free of
 * Android APIs so every rule stays testable on the plain JVM.
 *
 * Endpoints (all on `{root}/server/load.php`, MAG clients browse from `{root}/c/`):
 *  - `type=stb&action=handshake` — `{js:{token, random}}`
 *  - `type=stb&action=get_profile` — account record; `js.blocked == 1` means refused
 *  - `type=itv&action=get_genres` — `{js:[{id, title}]}`
 *  - `type=itv&action=get_all_channels` — `{js:{data:[{id, name, number, logo, cmd, tv_genre_id, xmltv_id}]}}`
 *  - `type=itv&action=get_ordered_list&genre=*&p=N` — paged form of the same list
 *  - `type=itv&action=create_link&cmd=...` — resolves a `localhost` command into a real stream URL
 *  - `type=itv&action=get_epg_info&period=H` — `{js:{data:{"<chId>":[programme…]}}}`
 *  - `type=itv&action=get_short_epg&ch_id=..&size=N` — `{js:{data:[programme…]}}`
 *
 * A portal that answers `get_all_channels` with an empty body, `false` or an error object is
 * normal; [StalkerClient] falls back to the paged list rather than failing the playlist.
 */
object StalkerPortal {

    /** Model reported to the portal. MAG250 is what the middleware expects for MAC-only auth. */
    const val DEFAULT_MODEL = "MAG250"

    /** Prefix marking a channel whose stream URL has to be bought from `create_link` at play time. */
    const val PLACEHOLDER_SCHEME = "stalker-cmd:"

    const val USER_AGENT =
        "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) " +
            "MAG200 stbapp ver: 2 rev: 250 Safari/533.3"

    private const val IMAGE_VERSION_DESCRIPTION =
        "ImageDescription: 0.2.18-r14-pub-250; ImageDate: Fri Jan 15 15:20:44 EET 2016; " +
            "PORTAL version: 5.1.0; API Version: JS API version: 328; " +
            "STB API version: 134; Player Engine version: 0x566"

    private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]")

    private val STREAM_PREFIXES = listOf("ffrt ", "ffmpeg ", "auto ", "ffrt%20", "ffmpeg%20")

    private val LOGO_FILE = Regex("^[0-9A-Za-z._-]+\\.(png|jpg|jpeg|webp|gif)$", RegexOption.IGNORE_CASE)

    private val DATE_TIME_FORMATS = listOf(
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd HH:mm",
        "yyyy-MM-dd",
    )

    // ------------------------------------------------------------ portal address

    /**
     * Normalises whatever the operator pasted into the portal root — the part `server/load.php`
     * hangs off. `.../c/`, `.../c`, `.../portal.php`, `.../server/load.php` and a trailing slash are
     * all trimmed, so a copied MAG bookmark works as-is.
     */
    fun normalizePortal(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) throw StalkerException("Enter the portal address")
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "http://$value"
        }
        val parsed = value.toHttpUrlOrNull()
            ?: throw StalkerException(
                "Enter a valid portal address, for example http://example.com:8080/c/",
            )
        if (parsed.host.isBlank()) {
            throw StalkerException(
                "Enter a valid portal address, for example http://example.com:8080/c/",
            )
        }
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        // `/c/` is the MAG browse root, `portal.php` / `server/load.php` are API endpoints; none of
        // them belong in the root the API hangs off. `server` is only dropped as part of load.php,
        // so a portal served from `/server/c/` keeps its prefix.
        while (true) {
            val last = segments.lastOrNull()?.lowercase() ?: break
            when (last) {
                "c", "portal.php" -> segments.removeAt(segments.lastIndex)
                "load.php" -> {
                    segments.removeAt(segments.lastIndex)
                    if (segments.lastOrNull()?.equals("server", ignoreCase = true) == true) {
                        segments.removeAt(segments.lastIndex)
                    }
                }

                else -> break
            }
        }
        val builder = parsed.newBuilder()
            .encodedPath("/")
            .query(null)
            .fragment(null)
            .username("")
            .password("")
        segments.forEach { builder.addPathSegment(it) }
        return builder.build().toString().trimEnd('/')
    }

    /** `server/load.php` is the MAG API; older Ministra builds expose `portal.php` at the root. */
    fun endpointCandidates(root: String): List<String> =
        listOf("$root/server/load.php", "$root/portal.php").distinct()

    fun referer(root: String): String = "$root/c/"

    /** Host used as the default playlist name when the operator leaves the name field blank. */
    fun derivedName(root: String): String {
        val host = root.toHttpUrlOrNull()?.host?.takeIf { it.isNotBlank() } ?: return "Stalker"
        return host.removePrefix("www.")
    }

    // ------------------------------------------------------------ MAG identity

    /** Accepts `00:1A:79:AB:CD:EF`, dashes, dots or bare hex; stores the colon form. */
    fun normalizeMac(raw: String): String {
        val hex = raw.filter { it.isLetterOrDigit() }.uppercase()
        if (hex.length != 12 || hex.any { it !in "0123456789ABCDEF" }) {
            throw StalkerException("Enter a MAC address such as 00:1A:79:12:34:56")
        }
        return hex.chunked(2).joinToString(":")
    }

    /** 13-character serial derived from the MAC, the value MAG clients report when none is set. */
    fun derivedSerial(mac: String): String = hexDigest("MD5", mac).take(13)

    fun derivedDeviceId(mac: String): String = hexDigest("MD5", mac)

    fun derivedDeviceId2(mac: String): String = hexDigest("SHA-256", mac)

    fun derivedSignature(mac: String): String = hexDigest("SHA-256", mac)

    fun hardwareVersion(mac: String): String = "1.7-BD-" + hexDigest("MD5", mac).take(2)

    fun hardwareVersion2(serial: String, mac: String): String =
        hexDigest("MD5", serial.lowercase() + mac)

    fun cookieHeader(mac: String, timezone: String = "GMT"): String =
        "mac=$mac; stb_lang=en; timezone=$timezone"

    /**
     * Headers every portal call and every resolved stream carries. The `Bearer` token is only
     * attached after a handshake; playback headers keep it because portal-proxied streams check it.
     */
    fun baseHeaders(root: String, mac: String, token: String? = null): Map<String, String> {
        val headers = linkedMapOf(
            "User-Agent" to USER_AGENT,
            "X-User-Agent" to "Model: $DEFAULT_MODEL; Link: WiFi",
            "Referer" to referer(root),
            "Cookie" to cookieHeader(mac),
            "Accept" to "application/json, text/plain, */*",
        )
        if (!token.isNullOrBlank()) headers["Authorization"] = "Bearer $token"
        return headers
    }

    // ------------------------------------------------------------ endpoint URLs

    private fun apiUrl(endpoint: String, params: List<Pair<String, String>>): String {
        val parsed = endpoint.toHttpUrlOrNull()
            ?: throw StalkerException("Enter a valid portal address, for example http://example.com:8080/c/")
        val builder = parsed.newBuilder()
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        if (!builder.build().queryParameterNames.contains("JsHttpRequest")) {
            builder.addQueryParameter("JsHttpRequest", "1-xml")
        }
        return builder.build().toString()
    }

    private fun credentials(identity: StalkerIdentity): List<Pair<String, String>> =
        buildList {
            if (identity.username.isNotBlank()) add("login" to identity.username)
            if (identity.password.isNotBlank()) add("password" to identity.password)
        }

    fun handshakeUrl(endpoint: String, identity: StalkerIdentity): String = apiUrl(
        endpoint,
        listOf("type" to "stb", "action" to "handshake", "token" to "") + credentials(identity),
    )

    fun profileUrl(endpoint: String, identity: StalkerIdentity, random: String): String {
        val metrics = JSONObject().apply {
            put("mac", identity.mac)
            put("sn", identity.serial)
            put("model", identity.model)
            put("type", "STB")
            put("uid", "")
            put("random", random)
        }
        return apiUrl(
            endpoint,
            listOf(
                "type" to "stb",
                "action" to "get_profile",
                "hd" to "1",
                "ver" to IMAGE_VERSION_DESCRIPTION,
                "num_banks" to "2",
                "sn" to identity.serial,
                "stb_type" to identity.model,
                "image_version" to "218",
                "video_out" to "hdmi",
                "device_id" to identity.deviceId,
                "device_id2" to identity.deviceId2,
                "signature" to derivedSignature(identity.mac),
                "auth_second_step" to "1",
                "hw_version" to hardwareVersion(identity.mac),
                "not_valid_token" to "0",
                "client_type" to "STB",
                "hw_version_2" to hardwareVersion2(identity.serial, identity.mac),
                "timestamp" to (System.currentTimeMillis() / 1000L).toString(),
                "api_signature" to "263",
                "metrics" to metrics.toString(),
            ) + credentials(identity),
        )
    }

    fun genresUrl(endpoint: String): String =
        apiUrl(endpoint, listOf("type" to "itv", "action" to "get_genres"))

    fun allChannelsUrl(endpoint: String): String =
        apiUrl(endpoint, listOf("type" to "itv", "action" to "get_all_channels"))

    fun orderedListUrl(endpoint: String, page: Int, genre: String = "*"): String = apiUrl(
        endpoint,
        listOf(
            "type" to "itv",
            "action" to "get_ordered_list",
            "genre" to genre,
            "p" to page.toString(),
        ),
    )

    fun createLinkUrl(endpoint: String, cmd: String): String =
        apiUrl(endpoint, listOf("type" to "itv", "action" to "create_link", "cmd" to cmd))

    fun epgInfoUrl(endpoint: String, hours: Int): String =
        apiUrl(endpoint, listOf("type" to "itv", "action" to "get_epg_info", "period" to hours.toString()))

    fun shortEpgUrl(endpoint: String, channelId: String, size: Int): String = apiUrl(
        endpoint,
        listOf(
            "type" to "itv",
            "action" to "get_short_epg",
            "ch_id" to channelId,
            "size" to size.toString(),
        ),
    )

    // ------------------------------------------------------------ parsing

    fun parseHandshake(text: String): StalkerHandshake {
        val root = rootObject(text, "handshake")
        val js = root.opt("js") as? JSONObject
            ?: throw StalkerAuthException(authMessage(root, root.opt("js")))
        val token = js.stringOrNull("token")
        if (token.isNullOrBlank()) throw StalkerAuthException(authMessage(root, js))
        return StalkerHandshake(token = token, random = js.stringOrNull("random").orEmpty())
    }

    fun parseProfile(text: String): StalkerProfile {
        val root = rootObject(text, "profile")
        val js = root.opt("js") as? JSONObject
            ?: throw StalkerAuthException(authMessage(root, root.opt("js")))
        if (js.stringOrNull("blocked")?.equals("1", true) == true) {
            throw StalkerAuthException("This MAC address is blocked on the portal.")
        }
        val known = listOf("id", "password", "login", "name", "phone", "mac", "expirydate", "expire_billing_date", "status")
        if (known.none { js.has(it) && !js.isNull(it) }) {
            throw StalkerAuthException(authMessage(root, js))
        }
        val expiry = js.stringOrNull("expirydate") ?: js.stringOrNull("expire_billing_date")
        val status = js.stringOrNull("status")
        if (status != null && status.equals("Disabled", true)) {
            throw StalkerAuthException("This portal account is disabled.")
        }
        return StalkerProfile(
            name = js.stringOrNull("name") ?: js.stringOrNull("fname"),
            expiryDate = expiry,
            status = status,
        )
    }

    fun parseGenres(text: String): Map<String, String> {
        val root = runCatching { rootObject(text, "genres") }.getOrNull() ?: return emptyMap()
        val js = root.opt("js") ?: return emptyMap()
        val array = when (js) {
            is JSONArray -> js
            is JSONObject -> js.optJSONArray("data") ?: return emptyMap()
            else -> return emptyMap()
        }
        val out = LinkedHashMap<String, String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.stringOrNull("id") ?: continue
            val title = item.stringOrNull("title") ?: item.stringOrNull("name") ?: continue
            out[id] = title
        }
        return out
    }

    /** `get_all_channels` in every shape it ships in: `js.data[]`, `js[]`, or an id-keyed map. */
    fun parseChannelList(text: String): List<StalkerChannel> {
        val root = rootObject(text, "channel list")
        return channelObjects(root.opt("js")).mapNotNull { it.toChannel() }
    }

    fun parseOrderedList(text: String): StalkerPage {
        val root = rootObject(text, "channel list")
        val js = root.opt("js") as? JSONObject ?: return StalkerPage(emptyList(), 0, 0)
        val items = channelObjects(js).mapNotNull { it.toChannel() }
        return StalkerPage(
            items = items,
            totalItems = js.intOrNull("total_items") ?: 0,
            maxPageItems = js.intOrNull("max_page_items") ?: 0,
        )
    }

    /** `create_link` answers with `js.cmd` as `"ffmpeg http://…"`, or the bare URL as a string. */
    fun parseCreateLink(text: String): String? {
        val root = runCatching { rootObject(text, "stream link") }.getOrNull() ?: return null
        val cmd = when (val js = root.opt("js")) {
            is JSONObject -> js.stringOrNull("cmd")
            is String -> js
            else -> null
        }
        val url = cmd?.let(::stripStreamPrefix) ?: return null
        return url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /**
     * Streams a bulk `get_epg_info` response from [reader], calling [onProgramme] per programme
     * under its portal channel id. [checkCancelled] is polled while parsing so a superseded
     * refresh can stop between rows. Returns the number of programmes emitted; see
     * [StalkerEpgStreamParser] for the supported response shapes and error rules.
     */
    fun parseEpgStream(
        reader: Reader,
        checkCancelled: () -> Unit = {},
        onProgramme: (channelId: String, programme: StalkerProgramme) -> Unit,
    ): Int = StalkerEpgStreamParser(onProgramme, checkCancelled).parse(reader)

    /**
     * Bulk guide: `get_epg_info` keys its programmes by portal channel id. Convenience wrapper
     * over [parseEpgStream] for small bodies and tests; production code streams the response.
     */
    fun parseEpgMap(text: String): Map<String, List<StalkerProgramme>> {
        val out = LinkedHashMap<String, MutableList<StalkerProgramme>>()
        parseEpgStream(StringReader(text)) { channelId, programme ->
            out.getOrPut(channelId) { ArrayList() }.add(programme)
        }
        return out
    }

    fun parseShortEpg(text: String): List<StalkerProgramme> {
        val root = runCatching { rootObject(text, "guide") }.getOrNull() ?: return emptyList()
        val js = root.opt("js") ?: return emptyList()
        val data = (js as? JSONObject)?.opt("data") ?: js
        return if (data is JSONArray) programmes(data) else emptyList()
    }

    // ------------------------------------------------------------ stream commands

    /** Drops the player prefix (`ffrt`, `ffmpeg`, `auto`) the middleware wraps around a command. */
    fun stripStreamPrefix(cmd: String): String {
        var value = cmd.trim()
        var changed = true
        while (changed) {
            changed = false
            for (prefix in STREAM_PREFIXES) {
                if (value.startsWith(prefix, ignoreCase = true)) {
                    value = value.substring(prefix.length).trim()
                    changed = true
                }
            }
        }
        return value
    }

    /**
     * A command that already names a reachable host is playable as-is. One that points at
     * `localhost` (or has no host at all) only becomes playable through `create_link`, so it is
     * stored as a [PLACEHOLDER_SCHEME] marker carrying the original command verbatim.
     */
    fun channelUrl(cmd: String): String {
        val direct = stripStreamPrefix(cmd)
        if (direct.startsWith("http://", true) || direct.startsWith("https://", true)) {
            val host = direct.toHttpUrlOrNull()?.host?.lowercase()
            if (host != null && host !in LOCAL_HOSTS) return direct
        }
        return placeholder(cmd)
    }

    fun placeholder(cmd: String): String =
        PLACEHOLDER_SCHEME + URLEncoder.encode(cmd.trim(), "UTF-8")

    fun isPlaceholder(url: String): Boolean = url.startsWith(PLACEHOLDER_SCHEME, ignoreCase = true)

    fun cmdFromPlaceholder(url: String): String =
        URLDecoder.decode(url.removePrefix(PLACEHOLDER_SCHEME), "UTF-8")

    /** Portal logos are either absolute, root-relative, or a bare filename under `misc/logos/320`. */
    fun logoUrl(root: String, raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.equals("n/a", true) || value.equals("null", true)) return null
        return when {
            value.startsWith("http://", true) || value.startsWith("https://", true) -> value
            value.startsWith("//") -> "http:$value"
            value.startsWith("/") -> root + value
            LOGO_FILE.matches(value) -> "$root/misc/logos/320/$value"
            else -> null
        }
    }

    /** Stable per-playlist id derived from the portal channel id, so favourites survive renames. */
    internal fun stableId(playlistId: String, channelId: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest("$playlistId|stalker|$channelId".toByteArray(Charsets.UTF_8))
        return bytes.take(12).joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------ internals

    private fun rootObject(text: String, label: String): JSONObject {
        val cleaned = text.trim().removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty() || cleaned.startsWith("<")) {
            throw StalkerParseException(
                "The portal did not return a $label response. Check the portal address — this " +
                    "server does not look like a Stalker/Ministra middleware.",
            )
        }
        return runCatching { JSONObject(cleaned) }.getOrElse {
            throw StalkerParseException("The portal returned an unreadable $label response.")
        }
    }

    private fun authMessage(root: JSONObject, js: Any?): String {
        val objectMessage = (js as? JSONObject)?.let {
            it.stringOrNull("msg") ?: it.stringOrNull("error") ?: it.stringOrNull("message")
        }
        val rawMessage = (js as? String)?.takeIf { it.isNotBlank() }
        val fallback = root.stringOrNull("msg")
        return objectMessage ?: rawMessage ?: fallback
        ?: "The portal rejected the login. Check the MAC address and that the subscription is active."
    }

    private fun channelObjects(js: Any?): List<JSONObject> {
        val data = when (js) {
            is JSONArray -> js
            is JSONObject -> js.opt("data") ?: js
            else -> return emptyList()
        }
        return when (data) {
            is JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }
            is JSONObject -> if (data.has("cmd") || data.has("id")) {
                listOf(data)
            } else {
                data.keys().asSequence().mapNotNull { data.optJSONObject(it) }.toList()
            }

            else -> emptyList()
        }
    }

    private fun programmes(array: JSONArray): List<StalkerProgramme> {
        val out = ArrayList<StalkerProgramme>(array.length())
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.toProgramme()?.let(out::add)
        }
        return out
    }

    private fun JSONObject.toChannel(): StalkerChannel? {
        val id = stringOrNull("id") ?: return null
        val cmd = stringOrNull("cmd").orEmpty()
        return StalkerChannel(
            id = id,
            name = stringOrNull("name").orEmpty(),
            number = intOrNull("number"),
            logo = stringOrNull("logo"),
            cmd = cmd,
            genreId = stringOrNull("tv_genre_id"),
            xmltvId = stringOrNull("xmltv_id"),
        )
    }

    private fun JSONObject.toProgramme(): StalkerProgramme? {
        val title = stringOrNull("name") ?: stringOrNull("title") ?: return null
        val start = timeOf(this, "time", "start_timestamp", "t_time", "start") ?: return null
        val stop = timeOf(this, "time_to", "stop_timestamp", "t_time_to", "stop")
            ?: (start + 30 * 60_000L)
        if (stop <= start) return null
        return StalkerProgramme(
            title = title,
            description = stringOrNull("descr") ?: stringOrNull("description"),
            category = stringOrNull("category"),
            start = start,
            stop = stop,
            icon = stringOrNull("icon") ?: stringOrNull("pic"),
        )
    }

    private fun timeOf(source: JSONObject, vararg keys: String): Long? {
        for (key in keys) {
            when (val raw = source.opt(key)) {
                is Number -> return raw.toLong().asEpochMillis()
                is String -> {
                    val text = raw.trim()
                    if (text.isEmpty()) continue
                    text.toLongOrNull()?.let { return it.asEpochMillis() }
                    parseDateTime(text)?.let { return it }
                }

                else -> continue
            }
        }
        return null
    }

    /** Portal timestamps are seconds; anything already in milliseconds is passed through. */
    private fun Long.asEpochMillis(): Long = epochMillis(this)

    internal fun epochMillis(value: Long): Long =
        if (value < 100_000_000_000L) value * 1000L else value

    /**
     * `t_time` arrives as a zoneless `yyyy-MM-dd HH:mm:ss`. It is read as device-local time, which
     * is what the portal means for the operators these boxes serve; an ISO string with an offset
     * is honoured exactly.
     */
    private fun parseDateTime(text: String): Long? = parsePortalDateTime(text)

    internal fun parsePortalDateTime(text: String): Long? {
        DATE_TIME_FORMATS.forEach { pattern ->
            val parsed = runCatching {
                LocalDateTime.parse(text, DateTimeFormatter.ofPattern(pattern))
            }.getOrNull()
            if (parsed != null) return parsed.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
    }

    private fun hexDigest(algorithm: String, input: String): String =
        MessageDigest.getInstance(algorithm)
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .uppercase()

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key) ?: return null
        if (value == JSONObject.NULL) return null
        return value.toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.intOrNull(key: String): Int? {
        val raw = stringOrNull(key) ?: return null
        return raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt()
    }
}

/** The MAG identity a portal authorises: MAC plus the serial/device ids it was provisioned with. */
data class StalkerIdentity(
    val mac: String,
    val serial: String,
    val deviceId: String,
    val deviceId2: String,
    val model: String = StalkerPortal.DEFAULT_MODEL,
    val username: String = "",
    val password: String = "",
)

data class StalkerHandshake(val token: String, val random: String)

data class StalkerProfile(
    val name: String?,
    val expiryDate: String?,
    val status: String?,
)

data class StalkerChannel(
    val id: String,
    val name: String,
    val number: Int?,
    val logo: String?,
    val cmd: String,
    val genreId: String?,
    val xmltvId: String?,
) {
    /**
     * Key the guide is stored under. The portal's own `xmltv_id` wins so an external XMLTV file
     * also lines up; otherwise the portal channel id is used. [com.letstv.app.data.remote.StalkerClient]
     * stores programmes under this exact key.
     */
    val guideKey: String
        get() = xmltvId?.takeIf { it.isNotBlank() && !it.equals("null", true) } ?: id
}

data class StalkerPage(
    val items: List<StalkerChannel>,
    val totalItems: Int,
    val maxPageItems: Int,
)

data class StalkerProgramme(
    val title: String,
    val description: String?,
    val category: String?,
    val start: Long,
    val stop: Long,
    val icon: String?,
)

open class StalkerException(message: String) : IOException(message)

class StalkerAuthException(message: String) : StalkerException(message)

class StalkerParseException(message: String) : StalkerException(message)
