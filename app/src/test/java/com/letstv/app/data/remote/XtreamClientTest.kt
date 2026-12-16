package com.letstv.app.data.remote

import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class XtreamClientTest {

    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        http = OkHttpClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
        http.dispatcher.executorService.shutdown()
    }

    private fun client() = XtreamClient { url ->
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            response.body.string()
        }
    }

    private fun xtreamPlaylist(password: String = "s3cret") = Playlist(
        id = "p1",
        name = "Panel",
        url = server.url("/").toString().trimEnd('/'),
        kind = PlaylistKind.XTREAM,
        xtreamServer = server.url("/").toString().trimEnd('/'),
        xtreamUsername = "alice",
        xtreamPassword = password,
    )

    private fun dispatcher(
        categoriesResponse: () -> MockResponse = {
            MockResponse().setBody("""[{"category_id":"5","category_name":"Sports"}]""")
        },
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
            return when (url.queryParameter("action")) {
                "get_live_categories" -> categoriesResponse()
                "get_live_streams" -> MockResponse().setBody(
                    """[{"num":1,"name":"ESPN HD","stream_type":"live","stream_id":1001,""" +
                        """"stream_icon":"http://img.example.com/espn.png",""" +
                        """"epg_channel_id":"espn.us","category_id":"5"}]""",
                )
                null -> {
                    val ok = url.queryParameter("username") == "alice" &&
                        url.queryParameter("password") == "s3cret"
                    if (ok) {
                        MockResponse().setBody(
                            """{"user_info":{"username":"alice","auth":1,"status":"Active",""" +
                                """"allowed_output_formats":["m3u8"]}}""",
                        )
                    } else {
                        MockResponse().setBody(
                            """{"user_info":{"auth":0,"status":"Active","message":"Invalid username or password"}}""",
                        )
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test
    fun loadChannelsAuthenticatesThenFetchesStreamsOnTheAdvertisedContainer() {
        server.dispatcher = dispatcher()
        val root = server.url("/").toString().trimEnd('/')

        val channels = runBlocking { client().loadChannels(xtreamPlaylist()) }

        assertEquals(1, channels.size)
        val channel = channels.single()
        assertEquals("ESPN HD", channel.name)
        assertEquals("$root/live/alice/s3cret/1001.m3u8", channel.url)
        assertEquals("http://img.example.com/espn.png", channel.logoUrl)
        assertEquals("espn.us", channel.tvgId)
        assertEquals("Sports", channel.groupTitle)
        assertEquals("p1", channel.playlistId)
    }

    @Test
    fun wrongPasswordSurfacesTheServerMessageWithoutFetchingStreams() {
        server.dispatcher = dispatcher()

        val error = assertThrows(XtreamAuthException::class.java) {
            runBlocking { client().loadChannels(xtreamPlaylist(password = "wrong")) }
        }

        assertTrue(error.message.orEmpty().contains("Invalid username or password"))
        // Only the account request should have been sent.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun failingCategoryRouteDoesNotDropTheChannelList() {
        server.dispatcher = dispatcher {
            MockResponse().setResponseCode(500)
        }

        val channels = runBlocking { client().loadChannels(xtreamPlaylist()) }

        assertEquals(1, channels.size)
        assertEquals("ESPN HD", channels.single().name)
        assertNull(channels.single().groupTitle)
    }
}
