package com.letstv.app.data.remote

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.Playlist
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Network side of Xtream Codes. Takes a suspend fetch function so the HTTP transport stays
 * [PlaylistLoader] (same timeouts, redirects and gzip decoding as the rest of the app) while the
 * orchestration stays testable over MockWebServer. URL building and JSON parsing live in
 * [XtreamCodes].
 */
class XtreamClient(private val fetch: suspend (String) -> String) {

    constructor(loader: PlaylistLoader) : this({ url -> loader.fetchText(url) })

    suspend fun fetchAccount(server: String, username: String, password: String): XtreamAccount {
        val base = XtreamCodes.normalizeServer(server)
        val body = fetch(XtreamCodes.apiUrl(base, username, password))
        return XtreamCodes.parseAccount(body)
    }

    suspend fun loadChannels(playlist: Playlist): List<Channel> {
        val server = XtreamCodes.normalizeServer(playlist.xtreamServer ?: playlist.url)
        val username = playlist.xtreamUsername?.trim().orEmpty()
        val password = playlist.xtreamPassword?.trim().orEmpty()
        if (username.isEmpty() || password.isEmpty()) {
            throw IOException("The Xtream username or password is missing for this playlist.")
        }
        val account = fetchAccount(server, username, password)
        val container = XtreamCodes.preferredContainer(account.allowedOutputFormats)
        return coroutineScope {
            val categories = async { loadCategories(server, username, password) }
            val streams = async {
                fetch(XtreamCodes.apiUrl(server, username, password, "get_live_streams"))
            }
            val categoryNames = categories.await()
            val streamsText = streams.await()
            XtreamCodes.parseStreams(
                responseText = streamsText,
                playlistId = playlist.id,
                server = server,
                username = username,
                password = password,
                container = container,
                categories = categoryNames,
            )
        }
    }

    /**
     * Category labels only decorate the group chips; a panel whose category route misbehaves must
     * not take the channel list down with it.
     */
    private suspend fun loadCategories(
        server: String,
        username: String,
        password: String,
    ): Map<String, String> = try {
        val body = fetch(XtreamCodes.apiUrl(server, username, password, "get_live_categories"))
        XtreamCodes.parseCategories(body)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }
}
