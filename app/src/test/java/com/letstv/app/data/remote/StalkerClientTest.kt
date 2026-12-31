package com.letstv.app.data.remote

import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.Program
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

class StalkerClientTest {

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

    private fun client() = StalkerClient(
        fetch = { url, headers ->
            val builder = Request.Builder().url(url)
            headers.forEach { (key, value) -> builder.header(key, value) }
            http.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) error("HTTP ${response.code}")
                response.body.string()
            }
        },
    )

    private fun playlist() = Playlist(
        id = "s1",
        name = "Portal",
        url = server.url("/").toString().trimEnd('/'),
        kind = PlaylistKind.STALKER,
        stalkerServer = server.url("/").toString().trimEnd('/'),
        stalkerMac = "00:1A:79:12:34:56",
    )

    private fun dispatcher(
        allChannels: String = CHANNELS,
        createLinkAuth: MutableList<String?> = mutableListOf(),
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
            return when (url.queryParameter("action")) {
                "handshake" -> MockResponse().setBody("""{"js":{"token":"tok123","random":"7"}}""")
                "get_profile" -> MockResponse().setBody(
                    """{"js":{"id":"42","name":"Living Room","status":"Active"}}""",
                )
                "get_genres" -> MockResponse().setBody("""{"js":[{"id":"5","title":"News"}]}""")
                "get_all_channels" -> MockResponse().setBody(allChannels)
                "get_ordered_list" -> MockResponse().setBody(
                    """{"js":{"data":[${CHANNEL_OBJECT}],"total_items":"1","max_page_items":"1"}}""",
                )
                "create_link" -> {
                    createLinkAuth += request.getHeader("Authorization")
                    MockResponse().setBody(
                        """{"js":{"cmd":"ffmpeg http://cdn.example.com/live/101.m3u8"}}""",
                    )
                }
                "get_epg_info" -> MockResponse().setBody(EPG)
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test
    fun loadChannelsHandshakesThenBuildsPortalChannels() {
        server.dispatcher = dispatcher()

        val channels = runBlocking { client().loadChannels(playlist()) }

        assertEquals(1, channels.size)
        val channel = channels.single()
        assertEquals("News One", channel.name)
        assertEquals("News", channel.groupTitle)
        assertEquals("one.epg", channel.tvgId)
        assertEquals(1, channel.channelNumber)
        assertEquals(
            server.url("/").toString().trimEnd('/') + "/misc/logos/320/one.png",
            channel.logoUrl,
        )
        assertTrue(StalkerPortal.isPlaceholder(channel.url))
        assertTrue(channel.headers.getValue("Cookie").contains("mac=00:1A:79:12:34:56"))
        assertTrue(channel.headers.getValue("User-Agent").contains("MAG200"))
    }

    @Test
    fun prepareChannelResolvesThePortalCommandAndCarriesTheSessionToken() {
        val seen = mutableListOf<String?>()
        server.dispatcher = dispatcher(createLinkAuth = seen)
        val client = client()
        val playlist = playlist()
        val channel = runBlocking { client.loadChannels(playlist) }.single()

        val playable = runBlocking { client.prepareChannel(playlist, channel) }

        assertEquals("http://cdn.example.com/live/101.m3u8", playable.url)
        assertEquals("Bearer tok123", playable.headers["Authorization"])
        assertEquals(listOf<String?>("Bearer tok123"), seen)
    }

    @Test
    fun aBlockedMacSurfacesThePortalAuthMessage() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    "handshake" -> MockResponse().setBody("""{"js":{"token":"t","random":"r"}}""")
                    "get_profile" -> MockResponse().setBody("""{"js":{"blocked":"1"}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val error = assertThrows(StalkerAuthException::class.java) {
            runBlocking { client().loadChannels(playlist()) }
        }

        assertTrue(error.message.orEmpty().contains("blocked"))
    }

    @Test
    fun anEmptyAllChannelsRouteFallsBackToThePagedList() {
        server.dispatcher = dispatcher(allChannels = """{"js":""}""")

        val channels = runBlocking { client().loadChannels(playlist()) }

        assertEquals(1, channels.size)
        assertEquals("News One", channels.single().name)
    }

    @Test
    fun aFailingGenreRouteKeepsTheChannelList() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val action = request.requestUrl?.queryParameter("action")
                return when (action) {
                    "handshake" -> MockResponse().setBody("""{"js":{"token":"t","random":"r"}}""")
                    "get_profile" -> MockResponse().setBody("""{"js":{"id":"42","status":"Active"}}""")
                    "get_genres" -> MockResponse().setResponseCode(500)
                    "get_all_channels" -> MockResponse().setBody(CHANNELS)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val channels = runBlocking { client().loadChannels(playlist()) }

        assertEquals(1, channels.size)
        assertNull(channels.single().groupTitle)
    }

    @Test
    fun loadProgramsRequestsSevenDayHorizonAndFallsBackToFullShortEpgSlots() {
        val seen = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                return when (url.queryParameter("action")) {
                    "handshake" -> MockResponse().setBody("""{"js":{"token":"tok123","random":"7"}}""")
                    "get_profile" -> MockResponse().setBody("""{"js":{"id":"42","status":"Active"}}""")
                    "get_all_channels" -> MockResponse().setBody(CHANNELS)
                    "get_epg_info" -> {
                        seen += "info period=${url.queryParameter("period")}"
                        MockResponse().setBody("""{"js":{"data":{}}}""")
                    }
                    "get_short_epg" -> {
                        seen += "short size=${url.queryParameter("size")}"
                        MockResponse().setBody(
                            """{"js":{"data":[{"name":"Now","time":"1730000000","time_to":"1730003600"}]}}""",
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val programs = mutableListOf<Program>()

        val count = runBlocking {
            client().loadPrograms(playlist(), "src1") { batch -> programs += batch }
        }

        assertEquals(1, count)
        assertEquals("Now", programs.single().title)
        assertTrue(seen.contains("info period=168"))
        assertTrue(seen.contains("short size=336"))
    }

    @Test
    fun loadProgramsStoresProgrammesUnderTheGuideKey() {
        server.dispatcher = dispatcher()
        val batches = mutableListOf<List<Program>>()

        val count = runBlocking {
            client().loadPrograms(playlist(), "src1") { batch -> batches += batch }
        }

        assertEquals(1, count)
        val program = batches.flatten().single()
        assertEquals("one.epg", program.channelId)
        assertEquals("src1", program.epgSourceId)
        assertEquals("Evening News", program.title)
        assertEquals(1_730_000_000_000L, program.start)
        assertEquals(1_730_003_600_000L, program.stop)
    }

    private companion object {
        const val CHANNEL_OBJECT =
            """{"id":"101","name":"News One","number":"1","cmd":"ffrt http://localhost/ch/101",""" +
                """"logo":"one.png","tv_genre_id":"5","xmltv_id":"one.epg"}"""

        const val CHANNELS = """{"js":{"data":[$CHANNEL_OBJECT]}}"""

        const val EPG = """{"js":{"data":{"101":[
            {"name":"Evening News","time":"1730000000","time_to":"1730003600"}
        ]}}}"""
    }
}
