package com.letstv.app.data.remote

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XtreamCodesTest {

    @Test
    fun normalizeServerAddsSchemeTrimsEndpointAndQuery() {
        assertEquals("http://example.com:8080", XtreamCodes.normalizeServer(" example.com:8080 "))
        assertEquals("https://panel.example.com", XtreamCodes.normalizeServer("https://panel.example.com/"))
        assertEquals(
            "http://panel.example.com:8080",
            XtreamCodes.normalizeServer("http://panel.example.com:8080/player_api.php?username=u&password=p"),
        )
        assertEquals(
            "http://panel.example.com/iptv",
            XtreamCodes.normalizeServer("http://panel.example.com/iptv/player_api.php"),
        )
        assertEquals(
            "http://panel.example.com",
            XtreamCodes.normalizeServer("http://panel.example.com/xmltv.php?username=u&password=p"),
        )
    }

    @Test
    fun normalizeServerRejectsBlankAndUnparseableAddresses() {
        assertThrows(XtreamCodesException::class.java) { XtreamCodes.normalizeServer("   ") }
        assertThrows(XtreamCodesException::class.java) { XtreamCodes.normalizeServer("http://") }
    }

    @Test
    fun apiUrlPercentEncodesCredentialsAndCarriesActionAndExtras() {
        val url = XtreamCodes.apiUrl(
            server = "http://example.com:8080",
            username = "user name",
            password = "p&ss=1",
            action = "get_live_streams",
            extra = mapOf("category_id" to "7"),
        )

        assertFalse(url.contains("p&ss=1"))
        val parsed = url.toHttpUrl()
        assertEquals("/player_api.php", parsed.encodedPath)
        assertEquals("user name", parsed.queryParameter("username"))
        assertEquals("p&ss=1", parsed.queryParameter("password"))
        assertEquals("get_live_streams", parsed.queryParameter("action"))
        assertEquals("7", parsed.queryParameter("category_id"))
    }

    @Test
    fun liveStreamUrlKeepsCredentialsInsideEncodedPathSegments() {
        val url = XtreamCodes.liveStreamUrl(
            server = "http://example.com:8080",
            username = "user@x",
            password = "p ss&1",
            streamId = "4242",
            container = "ts",
        )

        val parsed = url.toHttpUrl()
        assertEquals(
            listOf("live", "user@x", "p ss&1", "4242.ts"),
            parsed.pathSegments.filter { it.isNotEmpty() },
        )
        assertEquals("http://example.com:8080", parsed.newBuilder().encodedPath("/").build().toString().trimEnd('/'))
    }

    @Test
    fun xmltvUrlCarriesCredentialsAndRedactsPasswordForDisplay() {
        val url = XtreamCodes.xmltvUrl("https://panel.example.com", "alice", "s3cret")
        val parsed = url.toHttpUrl()
        assertEquals("/xmltv.php", parsed.encodedPath)
        assertEquals("alice", parsed.queryParameter("username"))
        assertEquals("s3cret", parsed.queryParameter("password"))

        val redacted = XtreamCodes.redact(url)
        assertTrue(redacted.contains("password=***"))
        assertFalse(redacted.contains("s3cret"))
        assertTrue(redacted.contains("username=alice"))

        val plain = "https://example.com/guide.xml"
        assertEquals(plain, XtreamCodes.redact(plain))
    }

    @Test
    fun preferredContainerFallsBackToHlsOnlyWhenTsIsNotOffered() {
        assertEquals("ts", XtreamCodes.preferredContainer(emptyList()))
        assertEquals("ts", XtreamCodes.preferredContainer(listOf("m3u8", "ts")))
        assertEquals("m3u8", XtreamCodes.preferredContainer(listOf("m3u8")))
    }

    @Test
    fun parseAccountAcceptsActiveLoginAndReadsOutputFormats() {
        val json = """
            {
              "user_info": {
                "username": "alice",
                "password": "s3cret",
                "auth": 1,
                "status": "Active",
                "message": "Welcome",
                "allowed_output_formats": ["m3u8", "ts"]
              },
              "server_info": {"url": "panel.example.com", "port": "8080"}
            }
        """.trimIndent()

        val account = XtreamCodes.parseAccount(json)

        assertEquals("alice", account.username)
        assertEquals("Active", account.status)
        assertEquals(listOf("m3u8", "ts"), account.allowedOutputFormats)
    }

    @Test
    fun parseAccountAcceptsStringAuthFlag() {
        val account = XtreamCodes.parseAccount(
            """{"user_info":{"username":"bob","auth":"1","status":"Active"}}""",
        )
        assertEquals("bob", account.username)
    }

    @Test
    fun parseAccountRejectsBadCredentialsAndDisabledAccounts() {
        val rejected = assertThrows(XtreamAuthException::class.java) {
            XtreamCodes.parseAccount(
                """{"user_info":{"auth":0,"status":"Active","message":"Invalid username or password"}}""",
            )
        }
        assertTrue(rejected.message.orEmpty().contains("Invalid username or password"))

        assertThrows(XtreamAuthException::class.java) {
            XtreamCodes.parseAccount(
                """{"user_info":{"auth":1,"status":"Disabled"}}""",
            )
        }
    }

    @Test
    fun parseAccountRejectsNonJsonResponses() {
        assertThrows(XtreamParseException::class.java) {
            XtreamCodes.parseAccount("<html><body>Login</body></html>")
        }
    }

    @Test
    fun parseCategoriesMapsNumericAndStringIds() {
        val json = """
            [
              {"category_id": "5", "category_name": "Sports", "parent_id": 0},
              {"category_id": 9, "category_name": "News", "parent_id": 0}
            ]
        """.trimIndent()

        val categories = XtreamCodes.parseCategories(json)

        assertEquals("Sports", categories["5"])
        assertEquals("News", categories["9"])
    }

    @Test
    fun parseStreamsBuildsLiveChannelsAndSkipsNonLiveTypes() {
        val json = """
            [
              {
                "num": 12,
                "name": "ESPN HD",
                "stream_type": "live",
                "stream_id": 1001,
                "stream_icon": "http://img.example.com/espn.png",
                "epg_channel_id": "espn.us",
                "category_id": "5",
                "tv_archive": 0
              },
              {
                "num": 13,
                "name": "Not a channel",
                "stream_type": "movie",
                "stream_id": 2002,
                "category_id": "5"
              },
              {
                "num": 0,
                "name": "Local News",
                "stream_id": 1003,
                "stream_icon": null,
                "epg_channel_id": null,
                "category_id": "9"
              }
            ]
        """.trimIndent()

        val channels = XtreamCodes.parseStreams(
            responseText = json,
            playlistId = "p1",
            server = "http://panel.example.com:8080",
            username = "alice",
            password = "s3cret",
            container = "ts",
            categories = mapOf("5" to "Sports", "9" to "News"),
        )

        assertEquals(2, channels.size)
        val first = channels[0]
        assertEquals("ESPN HD", first.name)
        assertEquals("http://panel.example.com:8080/live/alice/s3cret/1001.ts", first.url)
        assertEquals("http://img.example.com/espn.png", first.logoUrl)
        assertEquals("espn.us", first.tvgId)
        assertEquals("ESPN HD", first.tvgName)
        assertEquals("espn.us", first.guideKey)
        assertEquals("Sports", first.groupTitle)
        assertEquals(12, first.channelNumber)
        assertNull(first.headers["User-Agent"])

        val second = channels[1]
        assertEquals("Local News", second.name)
        assertNull(second.logoUrl)
        assertNull(second.tvgId)
        assertEquals("local news", second.guideKey)
        assertEquals("News", second.groupTitle)
        assertEquals(2, second.channelNumber)
    }

    @Test
    fun streamIdStaysStableAcrossRenamesSoFavouritesSurviveRefresh() {
        val first = XtreamCodes.parseStreams(
            """[{"name":"Old Name","stream_id":"77","category_id":"1"}]""",
            "p1", "http://h", "u", "p",
        ).single()
        val renamed = XtreamCodes.parseStreams(
            """[{"name":"New Name","stream_id":"77","category_id":"1"}]""",
            "p1", "http://h", "u", "p",
        ).single()

        assertEquals(first.id, renamed.id)
        assertFalse(first.id == renamed.url)
    }

    @Test
    fun parseStreamsRejectsEmptyOrNonArrayPayloads() {
        assertThrows(XtreamParseException::class.java) {
            XtreamCodes.parseStreams("[]", "p1", "http://h", "u", "p")
        }
        assertThrows(XtreamParseException::class.java) {
            XtreamCodes.parseStreams(
                """{"user_info":{"auth":1}}""",
                "p1", "http://h", "u", "p",
            )
        }
    }
}
