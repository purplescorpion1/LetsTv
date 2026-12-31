package com.letstv.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StalkerPortalTest {

    @Test
    fun normalizePortalStripsTheMagBrowseRootAndApiEndpoints() {
        assertEquals("http://example.com:8080", StalkerPortal.normalizePortal("http://example.com:8080/c/"))
        assertEquals("http://example.com:8080", StalkerPortal.normalizePortal("example.com:8080"))
        assertEquals("https://portal.example.com", StalkerPortal.normalizePortal("https://portal.example.com/portal.php"))
        assertEquals(
            "https://portal.example.com/stalker",
            StalkerPortal.normalizePortal("https://portal.example.com/stalker/server/load.php"),
        )
        assertEquals(
            "http://example.com:8080",
            StalkerPortal.normalizePortal("  http://example.com:8080/c  "),
        )
    }

    @Test
    fun normalizePortalRejectsAnEmptyOrUnusableAddress() {
        assertThrows(StalkerException::class.java) { StalkerPortal.normalizePortal("  ") }
    }

    @Test
    fun normalizeMacAcceptsEverySeparatorAndStoresTheColonForm() {
        assertEquals("00:1A:79:12:34:56", StalkerPortal.normalizeMac("00:1a:79:12:34:56"))
        assertEquals("00:1A:79:12:34:56", StalkerPortal.normalizeMac("00-1A-79-12-34-56"))
        assertEquals("00:1A:79:12:34:56", StalkerPortal.normalizeMac("001A79123456"))
    }

    @Test
    fun normalizeMacRejectsAnythingThatIsNotTwelveHexDigits() {
        assertThrows(StalkerException::class.java) { StalkerPortal.normalizeMac("00:1A:79") }
        assertThrows(StalkerException::class.java) { StalkerPortal.normalizeMac("00:1A:79:12:34:ZZ") }
    }

    @Test
    fun derivedIdentityMatchesTheMagConventions() {
        val mac = "00:1A:79:12:34:56"
        val serial = StalkerPortal.derivedSerial(mac)
        assertEquals(13, serial.length)
        assertEquals(serial.uppercase(), serial)
        assertEquals(32, StalkerPortal.derivedDeviceId(mac).length)
        assertEquals(64, StalkerPortal.derivedDeviceId2(mac).length)
        assertTrue(StalkerPortal.hardwareVersion(mac).startsWith("1.7-BD-"))
    }

    @Test
    fun parseHandshakeReadsTheTokenAndRandom() {
        val handshake = StalkerPortal.parseHandshake(
            """{"js":{"token":"abc123","random":"98765"}}""",
        )
        assertEquals("abc123", handshake.token)
        assertEquals("98765", handshake.random)
    }

    @Test
    fun parseHandshakeSurfacesThePortalMessage() {
        val error = assertThrows(StalkerAuthException::class.java) {
            StalkerPortal.parseHandshake("""{"js":{"msg":"Account is not active"}}""")
        }
        assertTrue(error.message.orEmpty().contains("Account is not active"))
    }

    @Test
    fun parseProfileRejectsABlockedMac() {
        val error = assertThrows(StalkerAuthException::class.java) {
            StalkerPortal.parseProfile("""{"js":{"blocked":"1"}}""")
        }
        assertTrue(error.message.orEmpty().contains("blocked"))
    }

    @Test
    fun parseProfileReadsTheAccountRecord() {
        val profile = StalkerPortal.parseProfile(
            """{"js":{"id":"42","name":"Living Room","status":"Active","expirydate":"2027-01-01"}}""",
        )
        assertEquals("Living Room", profile.name)
        assertEquals("Active", profile.status)
        assertEquals("2027-01-01", profile.expiryDate)
    }

    @Test
    fun profileUrlCarriesTheIdentityThePortalAuthorises() {
        val identity = StalkerIdentity(
            mac = "00:1A:79:12:34:56",
            serial = "ABC1234567890",
            deviceId = "DEADBEEF",
            deviceId2 = "CAFEBABE",
        )
        val url = StalkerPortal.profileUrl("http://example.com/server/load.php", identity, "55")
        assertTrue(url.contains("action=get_profile"))
        assertTrue(url.contains("device_id=DEADBEEF"))
        assertTrue(url.contains("device_id2=CAFEBABE"))
        assertTrue(url.contains("sn=ABC1234567890"))
        assertTrue(url.contains("JsHttpRequest=1-xml"))
    }

    @Test
    fun parseChannelListReadsTheDataArrayShape() {
        val channels = StalkerPortal.parseChannelList(
            """{"js":{"data":[
                {"id":"101","name":"News One","number":"1","cmd":"ffrt http://localhost/ch/101",
                 "logo":"one.png","tv_genre_id":"5","xmltv_id":"one.epg"},
                {"id":"102","name":"News Two","number":"2","cmd":"ffrt http://localhost/ch/102"}
            ]}}""",
        )
        assertEquals(2, channels.size)
        val first = channels.first()
        assertEquals("News One", first.name)
        assertEquals(1, first.number)
        assertEquals("5", first.genreId)
        assertEquals("one.epg", first.guideKey)
        assertEquals("102", channels[1].guideKey)
    }

    @Test
    fun parseOrderedListReadsThePagedShape() {
        val page = StalkerPortal.parseOrderedList(
            """{"js":{"data":[{"id":"7","name":"Seven","cmd":"ffrt http://localhost/ch/7"}],
                "total_items":"1","max_page_items":"14"}}""",
        )
        assertEquals(1, page.items.size)
        assertEquals(1, page.totalItems)
        assertEquals(14, page.maxPageItems)
    }

    @Test
    fun parseCreateLinkStripsThePlayerPrefix() {
        assertEquals(
            "http://cdn.example.com/live/7.m3u8",
            StalkerPortal.parseCreateLink("""{"js":{"cmd":"ffmpeg http://cdn.example.com/live/7.m3u8"}}"""),
        )
        assertEquals(
            "http://cdn.example.com/live/7.m3u8",
            StalkerPortal.parseCreateLink("""{"js":"ffrt http://cdn.example.com/live/7.m3u8"}"""),
        )
        assertNull(StalkerPortal.parseCreateLink("""{"js":{"cmd":"ffmpeg /media/7.ts"}}"""))
    }

    @Test
    fun localhostCommandsBecomePlaceholdersAndRoundTrip() {
        val cmd = "ffrt http://localhost/ch/101"
        val stored = StalkerPortal.channelUrl(cmd)
        assertTrue(StalkerPortal.isPlaceholder(stored))
        assertEquals(cmd, StalkerPortal.cmdFromPlaceholder(stored))
        assertEquals(
            "http://cdn.example.com/live/1.m3u8",
            StalkerPortal.channelUrl("ffmpeg http://cdn.example.com/live/1.m3u8"),
        )
    }

    @Test
    fun logoUrlResolvesRelativeAndBareFilenames() {
        assertEquals(
            "http://example.com/misc/logos/320/one.png",
            StalkerPortal.logoUrl("http://example.com", "one.png"),
        )
        assertEquals(
            "http://example.com/misc/logos/320/one.png",
            StalkerPortal.logoUrl("http://example.com", "/misc/logos/320/one.png"),
        )
        assertEquals(
            "http://img.example.com/one.png",
            StalkerPortal.logoUrl("http://example.com", "http://img.example.com/one.png"),
        )
        assertNull(StalkerPortal.logoUrl("http://example.com", "n/a"))
    }

    @Test
    fun parseEpgMapGroupsProgrammesByPortalChannelId() {
        val guide = StalkerPortal.parseEpgMap(
            """{"js":{"data":{"101":[
                {"name":"Evening News","time":"1730000000","time_to":"1730003600","descr":"Headlines"}
            ]}}}""",
        )
        val programme = guide.getValue("101").single()
        assertEquals("Evening News", programme.title)
        assertEquals("Headlines", programme.description)
        assertEquals(1_730_000_000_000L, programme.start)
        assertEquals(1_730_003_600_000L, programme.stop)
    }

    @Test
    fun epgUrlsCarryTheSevenDayHorizonAndFullShortEpgSlotCount() {
        val endpoint = "http://example.com/server/load.php"
        val info = StalkerPortal.epgInfoUrl(endpoint, StalkerClient.DEFAULT_EPG_HOURS)
        assertEquals(168, StalkerClient.DEFAULT_EPG_HOURS)
        assertTrue(info.contains("action=get_epg_info"))
        assertTrue(info.contains("period=168"))

        val short = StalkerPortal.shortEpgUrl(endpoint, "101", StalkerClient.MAX_SHORT_EPG_SLOTS)
        assertEquals(336, StalkerClient.MAX_SHORT_EPG_SLOTS)
        assertTrue(short.contains("action=get_short_epg"))
        assertTrue(short.contains("size=336"))
    }

    @Test
    fun parseShortEpgReadsTheFlatArray() {
        val programmes = StalkerPortal.parseShortEpg(
            """{"js":{"data":[{"name":"Now","time":"1730000000","time_to":"1730001800"}]}}""",
        )
        assertEquals(1, programmes.size)
        assertEquals("Now", programmes.single().title)
    }

    @Test
    fun parseGenresMapsIdsToTitles() {
        val genres = StalkerPortal.parseGenres(
            """{"js":[{"id":"5","title":"News"},{"id":"9","name":"Sports"}]}""",
        )
        assertEquals("News", genres["5"])
        assertEquals("Sports", genres["9"])
    }

    @Test
    fun nonJsonBodiesAreReportedAsANonPortalServer() {
        val error = assertThrows(StalkerParseException::class.java) {
            StalkerPortal.parseChannelList("<!DOCTYPE html><html><body>Apache2 default page</body></html>")
        }
        assertTrue(error.message.orEmpty().contains("Stalker"))
    }
}
