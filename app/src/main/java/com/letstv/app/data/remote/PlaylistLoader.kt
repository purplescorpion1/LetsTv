package com.letstv.app.data.remote

import android.content.Context
import android.net.Uri
import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Transport for playlists and guides.
 *
 * HTTP(S) playlist requests use a redirect-aware client with a hard transfer ceiling. The body is
 * parsed as a stream, never copied into one giant String. Relative channel and logo URLs are
 * resolved against the final URL after every redirect.
 */
class PlaylistLoader(
    private val context: Context,
    private val client: OkHttpClient,
) {

    /**
     * Redirects are followed explicitly for playlist requests so the final URL and every hop are
     * available for diagnostics and relative-URL resolution. The client still shares the parent
     * client's connection pool and cookie jar.
     */
    private val playlistClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(PLAYLIST_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** General-purpose stream for XMLTV and other line-oriented sources. */
    fun openStream(url: String, headers: Map<String, String> = emptyMap()): InputStream {
        if (url.isBlank()) throw IOException("Empty source URL")
        return if (url.startsWith("http://", true) || url.startsWith("https://", true)) {
            openHttp(url, headers)
        } else {
            GzipHelper.wrap(openLocal(url))
        }
    }

    /**
     * Fetches a JSON/API response (Xtream `player_api.php`, Stalker `load.php`) with the same
     * timeout, redirect and gzip handling as other sources, capped before it can exhaust the heap.
     * Portal calls need their MAG identity headers on every request, so [headers] travels with the
     * fetch instead of being applied by the caller after the body is already read.
     */
    suspend fun fetchText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = MAX_API_BYTES,
    ): String = withContext(Dispatchers.IO) {
        openStream(url, headers).use { stream ->
            val limited = SizeLimitedInputStream(stream, maxBytes, "API response")
            limited.readBytes().toString(Charsets.UTF_8)
        }
    }

    /**
     * Opens a response as a bounded stream for callers that parse incrementally instead of
     * materialising the whole body as a String (bulk portal EPG). The stream is capped at
     * [maxBytes] so a hostile or broken endpoint cannot stream forever; callers close it.
     */
    fun openBoundedStream(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = MAX_API_BYTES,
    ): InputStream {
        if (url.isBlank()) throw IOException("Empty source URL")
        return SizeLimitedInputStream(openStream(url, headers), maxBytes, "API response")
    }

    /** Full refresh: stream the playlist body and parse it into channels. */
    suspend fun loadChannels(
        playlist: Playlist,
        parser: M3uParser,
        defaultHeaders: Map<String, String> = emptyMap(),
    ): List<Channel> = withContext(Dispatchers.IO) {
        val source = openPlaylistSource(playlist.url, defaultHeaders)
        source.use {
            parser.parse(
                input = source.input,
                playlistId = playlist.id,
                defaultHeaders = defaultHeaders,
                baseUrl = source.finalUrl,
            )
        }
    }

    /** Full refresh of one EPG source; returns the number of programmes stored. */
    suspend fun loadPrograms(
        source: EpgSource,
        parser: XmltvParser,
        onBatch: (List<com.letstv.app.data.model.Program>) -> Unit,
        onChannelLogo: (channelId: String, logoUrl: String) -> Unit = { _, _ -> },
        minStopMs: Long = Long.MIN_VALUE,
        maxStartMs: Long = Long.MAX_VALUE,
    ): Int = withContext(Dispatchers.IO) {
        var batch = ArrayList<com.letstv.app.data.model.Program>(PROGRAM_BATCH_SIZE)
        var total = 0
        openStream(source.url).use { stream ->
            parser.parse(
                stream = stream,
                epgSourceId = source.id,
                onChannelLogo = onChannelLogo,
                minStopMs = minStopMs,
                maxStartMs = maxStartMs,
            ) { program ->
                batch.add(program)
                if (batch.size >= PROGRAM_BATCH_SIZE) {
                    onBatch(batch)
                    total += batch.size
                    batch = ArrayList(PROGRAM_BATCH_SIZE)
                }
            }
        }
        if (batch.isNotEmpty()) {
            onBatch(batch)
            total += batch.size
        }
        total
    }

    private fun openHttp(url: String, headers: Map<String, String>): InputStream {
        val builder = Request.Builder().url(url)
        headers.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) builder.header(key, value)
        }
        val response = client.newCall(builder.build()).execute()
        if (!response.isSuccessful) {
            val endpoint = displayEndpoint(response.request.url.toString())
            response.close()
            throw IOException("The source server returned HTTP ${response.code} for $endpoint")
        }
        val body = response.body ?: run {
            response.close()
            throw IOException("The playlist server returned an empty body for $url")
        }
        return GzipHelper.wrap(ClosingInputStream(body.byteStream()) { response.close() })
    }

    private fun openPlaylistSource(
        url: String,
        headers: Map<String, String>,
    ): OpenedSource {
        if (url.isBlank()) throw IOException("Empty playlist URL")
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            val raw = SizeLimitedInputStream(
                openLocal(url),
                MAX_PLAYLIST_BYTES,
                "local playlist",
            )
            val decoded = SizeLimitedInputStream(
                GzipHelper.wrap(raw),
                MAX_PLAYLIST_BYTES,
                "decoded playlist",
            )
            return OpenedSource(
                input = decoded,
                finalUrl = url,
                contentType = null,
                contentLength = null,
                redirectChain = emptyList(),
            )
        }

        val result = executeWithRedirects(url, headers)
        val response = result.response
        if (!response.isSuccessful) {
            val endpoint = displayEndpoint(response.request.url.toString())
            response.close()
            throw IOException(
                httpFailureMessage(response.code, endpoint) +
                    redirectSuffix(result.redirectChain),
            )
        }
        val body = response.body ?: run {
            response.close()
            throw IOException("The playlist server returned an empty body for $url")
        }
        val advertisedLength = body.contentLength()
        if (advertisedLength > MAX_PLAYLIST_BYTES) {
            response.close()
            throw PlaylistTooLargeException(
                "playlist response",
                MAX_PLAYLIST_BYTES,
                advertisedLength,
            )
        }

        val transfer = SizeLimitedInputStream(
            body.byteStream(),
            MAX_PLAYLIST_BYTES,
            "playlist response",
        )
        val decoded = SizeLimitedInputStream(
            GzipHelper.wrap(transfer),
            MAX_PLAYLIST_BYTES,
            "decoded playlist",
        )
        return OpenedSource(
            input = ClosingInputStream(decoded) { response.close() },
            finalUrl = response.request.url.toString(),
            contentType = body.contentType()?.toString(),
            contentLength = advertisedLength.takeIf { it >= 0 },
            redirectChain = result.redirectChain,
        )
    }

    /**
     * Follows HTTP redirects one hop at a time. This keeps the final URL for relative entries and
     * lets a failed connection say which redirect target the device could not reach.
     */
    private fun executeWithRedirects(
        initialUrl: String,
        headers: Map<String, String>,
    ): RedirectResult {
        var currentUrl = initialUrl
        var currentHeaders = LinkedHashMap(headers)
        val chain = ArrayList<RedirectHop>()
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(PLAYLIST_CALL_TIMEOUT_SECONDS)

        repeat(MAX_REDIRECTS + 1) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) {
                throw IOException(
                    "The playlist request exceeded the $PLAYLIST_CALL_TIMEOUT_SECONDS-second " +
                        "overall timeout" + redirectSuffix(chain),
                )
            }
            val remainingMillis = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
            val callClient = playlistClient.newBuilder()
                .callTimeout(remainingMillis, TimeUnit.MILLISECONDS)
                .build()
            val request = try {
                Request.Builder()
                    .url(currentUrl)
                    .apply {
                        currentHeaders.forEach { (key, value) ->
                            if (key.isNotBlank() && value.isNotBlank()) header(key, value)
                        }
                    }
                    .get()
                    .build()
            } catch (error: IllegalArgumentException) {
                throw IOException("Invalid playlist URL: ${displayEndpoint(currentUrl)}", error)
            }

            val response = try {
                callClient.newCall(request).execute()
            } catch (error: IOException) {
                throw describeTransportFailure(currentUrl, chain, error)
            }

            if (response.code !in REDIRECT_CODES) {
                return RedirectResult(response, chain)
            }

            val location = response.header("Location")?.trim().orEmpty()
            val status = response.code
            val from = response.request.url
            val target = location.takeIf { it.isNotEmpty() }?.let { from.resolve(it) }
            response.close()
            if (target == null) {
                throw IOException(
                    "The playlist server returned a redirect without a usable Location header" +
                        redirectSuffix(chain),
                )
            }
            if (target.scheme !in setOf("http", "https")) {
                throw IOException(
                    "The playlist redirected to an unsupported URL: ${displayEndpoint(target.toString())}",
                )
            }

            chain += RedirectHop(
                status = status,
                from = from.toString(),
                to = target.toString(),
            )
            if (!sameOrigin(from, target)) {
                currentHeaders.keys
                    .filter { it.equals("Authorization", true) || it.equals("Proxy-Authorization", true) || it.equals("Cookie", true) }
                    .forEach(currentHeaders::remove)
            }
            currentUrl = target.toString()
        }

        throw IOException(
            "The playlist redirected more than $MAX_REDIRECTS times" +
                redirectSuffix(chain),
        )
    }

    private fun describeTransportFailure(
        url: String,
        chain: List<RedirectHop>,
        error: Exception,
    ): IOException {
        if (error is PlaylistTooLargeException) return error
        val endpoint = displayEndpoint(url)
        val redirect = redirectSuffix(chain)
        val causeText = error.message?.take(240)?.takeIf { it.isNotBlank() }
        val connectFailure = error is ConnectException ||
            causeText?.contains("failed to connect", ignoreCase = true) == true ||
            causeText?.contains("network is unreachable", ignoreCase = true) == true
        val detail = when {
            connectFailure ->
                "Could not connect to $endpoint$redirect. The address resolved, but the server " +
                    "did not accept a TCP connection. Check that the service and port are running " +
                    "and reachable from this device."
            error is SocketTimeoutException ->
                "The connection to $endpoint$redirect timed out while transferring data. Check " +
                    "that the server is responsive and not sending the playlist very slowly."
            error is InterruptedIOException ->
                "The request to $endpoint$redirect timed out before the playlist transfer finished."
            error is UnknownHostException ->
                "Could not resolve the host for $endpoint$redirect. Check the playlist hostname " +
                    "and the device's DNS/network connection."
            error is SSLException ->
                "The TLS handshake with $endpoint$redirect failed. Check the server certificate " +
                    "and hostname."
            else ->
                "Could not load the playlist from $endpoint$redirect."
        }
        return IOException(
            if (causeText == null) detail else "$detail Server detail: $causeText",
            error,
        )
    }

    private fun openLocal(url: String): InputStream {
        val uri = Uri.parse(url)
        val stream = when (uri.scheme?.lowercase()) {
            "content" -> context.contentResolver.openInputStream(uri)
            "file" -> uri.path?.let { java.io.File(it).inputStream() }
            null -> java.io.File(url).inputStream()
            else -> context.contentResolver.openInputStream(uri)
        }
        return stream ?: throw IOException("Cannot open $url")
    }

    private fun sameOrigin(left: okhttp3.HttpUrl, right: okhttp3.HttpUrl): Boolean =
        left.scheme.equals(right.scheme, ignoreCase = true) &&
            left.host.equals(right.host, ignoreCase = true) &&
            left.port == right.port

    /** Removes query values and credentials while retaining the useful endpoint for diagnostics. */
    private fun displayEndpoint(rawUrl: String): String {
        val uri = runCatching { URI(rawUrl) }.getOrNull()
        val host = uri?.host?.takeIf { it.isNotBlank() } ?: return rawUrl.substringBefore('?')
        val scheme = uri.scheme ?: "http"
        val defaultPort = if (scheme.equals("https", true)) 443 else 80
        val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
        val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: ""
        return "$scheme://$host$port$path"
    }

    private fun httpFailureMessage(code: Int, endpoint: String): String = when (code) {
        401 -> "The playlist server rejected the request (HTTP 401) for $endpoint. The Flask route " +
            "may require a login, token, or session cookie."
        403 -> "The playlist server denied access (HTTP 403) for $endpoint. Check the route's " +
            "credentials or origin policy."
        404 -> "The playlist route was not found (HTTP 404) for $endpoint. Check whether the Flask " +
            "URL points at the playlist endpoint rather than its web page."
        else -> "The playlist server returned HTTP $code for $endpoint"
    }

    private fun redirectSuffix(chain: List<RedirectHop>): String =
        if (chain.isEmpty()) "" else " after ${chain.size} redirect${if (chain.size == 1) "" else "s"}"

    private data class RedirectHop(
        val status: Int,
        val from: String,
        val to: String,
    )

    private data class RedirectResult(
        val response: Response,
        val redirectChain: List<RedirectHop>,
    )

    private data class OpenedSource(
        val input: InputStream,
        val finalUrl: String,
        val contentType: String?,
        val contentLength: Long?,
        val redirectChain: List<RedirectHop>,
    ) : Closeable {
        override fun close() {
            input.close()
        }
    }

    private class ClosingInputStream(
        delegate: InputStream,
        private val onClose: () -> Unit,
    ) : FilterInputStream(delegate) {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            try {
                super.close()
            } finally {
                onClose()
            }
        }
    }

    private companion object {
        const val MAX_PLAYLIST_BYTES = 64L * 1_048_576L
        const val MAX_API_BYTES = 64L * 1_048_576L
        const val MAX_REDIRECTS = 10
        const val PLAYLIST_CALL_TIMEOUT_SECONDS = 120L
        const val PROGRAM_BATCH_SIZE = 8192
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
