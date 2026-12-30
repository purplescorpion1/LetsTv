package com.letstv.app.data.remote

import com.letstv.app.data.model.Channel
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure Xtream Codes protocol helpers: server normalisation, endpoint/stream URL construction and
 * JSON parsing. Kept free of Android APIs so every rule stays testable on the plain JVM.
 *
 * Standard endpoints (Xtream Codes player API v2):
 *  - `GET {server}/player_api.php?username=&password=` — account info (`user_info.auth == 1`)
 *  - `&action=get_live_categories` — `[{category_id, category_name}]`
 *  - `&action=get_live_streams` — `[{num, name, stream_id, stream_icon, epg_channel_id, category_id, stream_type}]`
 *  - `GET {server}/xmltv.php?username=&password=` — XMLTV guide for the account
 *  - live stream `{server}/live/{username}/{password}/{stream_id}.{ts|m3u8}`
 */
object XtreamCodes {

    private const val MAX_CHANNELS = 100_000

    /** Root of the panel, e.g. `http://example.com:8080` or `https://panel.example.com/iptv`. */
    fun normalizeServer(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) throw XtreamCodesException("Enter the Xtream server address")
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            value = "http://$value"
        }
        val parsed = value.toHttpUrlOrNull()
            ?: throw XtreamCodesException(
                "Enter a valid server address, for example http://example.com:8080",
            )
        if (parsed.host.isBlank()) {
            throw XtreamCodesException(
                "Enter a valid server address, for example http://example.com:8080",
            )
        }
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }.toMutableList()
        // Operators often paste the full player_api.php / xmltv.php link (sometimes with the
        // credentials already in the query string). Trim the endpoint, query and fragment off.
        while (segments.isNotEmpty() && segments.last().lowercase() in ENDPOINT_SEGMENTS) {
            segments.removeAt(segments.lastIndex)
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

    /** Host used as the default playlist name when the operator leaves the name field blank. */
    fun derivedName(server: String): String {
        val host = server.toHttpUrlOrNull()?.host?.takeIf { it.isNotBlank() } ?: return "Xtream"
        return host.removePrefix("www.")
    }

    fun apiUrl(
        server: String,
        username: String,
        password: String,
        action: String? = null,
        extra: Map<String, String> = emptyMap(),
    ): String = builderFor("$server/player_api.php")
        .addQueryParameter("username", username)
        .addQueryParameter("password", password)
        .apply {
            if (!action.isNullOrBlank()) addQueryParameter("action", action)
            extra.forEach { (key, value) -> addQueryParameter(key, value) }
        }
        .build()
        .toString()

    fun xmltvUrl(server: String, username: String, password: String): String =
        builderFor("$server/xmltv.php")
            .addQueryParameter("username", username)
            .addQueryParameter("password", password)
            .build()
            .toString()

    fun liveStreamUrl(
        server: String,
        username: String,
        password: String,
        streamId: String,
        container: String = "ts",
    ): String = builderFor("$server/live")
        .addPathSegment(username)
        .addPathSegment(password)
        .addPathSegment("$streamId.$container")
        .build()
        .toString()

    /** Some panels only advertise HLS output; everyone else gets the lighter MPEG-TS stream. */
    fun preferredContainer(allowedOutputFormats: List<String>): String {
        val formats = allowedOutputFormats.map { it.lowercase() }
        return if ("m3u8" in formats && "ts" !in formats) "m3u8" else "ts"
    }

    /**
     * Hides credentials when a URL is shown on screen. Query parameters whose name looks like a
     * password, token, key, secret or auth value are replaced with `***`; the rest of the URL
     * (including `username`) stays readable so the source can still be recognised.
     */
    fun redact(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val names = parsed.queryParameterNames
        if (names.isEmpty()) return url
        val builder = parsed.newBuilder()
        var changed = false
        names.forEach { name ->
            val lower = name.lowercase()
            val sensitive = lower == "password" || lower == "pass" || lower == "pwd" ||
                lower.contains("password") || lower.contains("token") || lower.contains("secret") ||
                lower.contains("key") || lower.contains("auth")
            if (sensitive && parsed.queryParameter(name) != "***") {
                builder.setQueryParameter(name, "***")
                changed = true
            }
        }
        return if (changed) builder.build().toString() else url
    }

    fun parseAccount(responseText: String): XtreamAccount {
        val cleaned = cleanBody(responseText)
        val root = runCatching { JSONObject(cleaned) }.getOrElse {
            throw unexpectedResponse("account")
        }
        val userInfo = root.optJSONObject("user_info")
            ?: throw unexpectedResponse("account")
        val status = userInfo.stringOrNull("status")
        if (!isTruthy(userInfo.opt("auth"))) {
            val message = userInfo.stringOrNull("message")
            throw XtreamAuthException(
                if (!message.isNullOrBlank()) "Xtream login failed: $message"
                else "The Xtream server rejected the username or password.",
            )
        }
        if (status != null && (status.equals("Disabled", true) || status.equals("Banned", true))) {
            throw XtreamAuthException("This Xtream account is $status.")
        }
        val formats = ArrayList<String>()
        userInfo.optJSONArray("allowed_output_formats")?.let { array ->
            for (i in 0 until array.length()) {
                if (array.isNull(i)) continue
                val format = array.opt(i)?.toString()?.trim()?.lowercase().orEmpty()
                if (format.isNotEmpty()) formats.add(format)
            }
        }
        return XtreamAccount(
            username = userInfo.stringOrNull("username").orEmpty(),
            status = status,
            allowedOutputFormats = formats,
        )
    }

    fun parseCategories(responseText: String): Map<String, String> {
        val array = parseArray(responseText, "live categories")
        val out = LinkedHashMap<String, String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.stringOrNull("category_id") ?: continue
            val name = item.stringOrNull("category_name") ?: continue
            out[id] = name
        }
        return out
    }

    fun parseStreams(
        responseText: String,
        playlistId: String,
        server: String,
        username: String,
        password: String,
        container: String = "ts",
        categories: Map<String, String> = emptyMap(),
    ): List<Channel> {
        val array = parseArray(responseText, "live streams")
        val channels = ArrayList<Channel>(array.length())
        var position = 0
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val streamId = item.stringOrNull("stream_id") ?: continue
            val streamType = item.stringOrNull("stream_type")?.lowercase()
            if (streamType != null && streamType in NON_LIVE_TYPES) continue
            position++
            val number = item.intOrNull("num")
            val name = item.stringOrNull("name") ?: "Channel ${number ?: position}"
            val logo = item.stringOrNull("stream_icon")?.takeUnless { it.equals("n/a", true) }
            val epgId = item.stringOrNull("epg_channel_id")
                ?.takeUnless { it.equals("null", true) }
            val categoryId = item.stringOrNull("category_id")
            val group = categoryId?.let { categories[it] }
            channels.add(
                Channel(
                    id = stableId(playlistId, streamId),
                    playlistId = playlistId,
                    name = name,
                    url = liveStreamUrl(server, username, password, streamId, container),
                    logoUrl = logo,
                    groupTitle = group,
                    tvgId = epgId,
                    tvgName = name,
                    channelNumber = number?.takeIf { it > 0 } ?: position,
                ),
            )
            if (channels.size > MAX_CHANNELS) {
                throw XtreamParseException(
                    "The Xtream account returned more than $MAX_CHANNELS live channels.",
                )
            }
        }
        if (channels.isEmpty()) {
            throw XtreamParseException("The Xtream account returned no live channels.")
        }
        return channels
    }

    /** Stable per-playlist id derived from the Xtream stream id, so favourites survive renames. */
    internal fun stableId(playlistId: String, streamId: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val bytes = digest.digest("$playlistId|xtream|$streamId".toByteArray(Charsets.UTF_8))
        return bytes.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun builderFor(url: String): okhttp3.HttpUrl.Builder =
        url.toHttpUrlOrNull()?.newBuilder()
            ?: throw XtreamCodesException(
                "Enter a valid server address, for example http://example.com:8080",
            )

    private fun parseArray(responseText: String, label: String): JSONArray {
        val cleaned = cleanBody(responseText)
        if (!cleaned.startsWith("[")) throw unexpectedResponse(label)
        return runCatching { JSONArray(cleaned) }.getOrElse {
            throw XtreamParseException("The Xtream server returned an unreadable $label response.")
        }
    }

    private fun cleanBody(responseText: String): String =
        responseText.trim().removePrefix("\uFEFF").trim()

    private fun unexpectedResponse(label: String): XtreamParseException {
        val hint = "Check the server address and that the account is active."
        return XtreamParseException("The Xtream server did not return a valid $label response. $hint")
    }

    private fun isTruthy(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.trim().equals("1", true) || value.trim().equals("true", true)
        else -> false
    }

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

    private val ENDPOINT_SEGMENTS = setOf("player_api.php", "xmltv.php", "get.php")
    private val NON_LIVE_TYPES = setOf("movie", "series", "vod")
}

data class XtreamAccount(
    val username: String,
    val status: String?,
    val allowedOutputFormats: List<String>,
)

open class XtreamCodesException(message: String) : IOException(message)

class XtreamAuthException(message: String) : XtreamCodesException(message)

class XtreamParseException(message: String) : XtreamCodesException(message)
