package com.letstv.app.data.remote

import com.letstv.app.data.model.Program
import java.io.ByteArrayInputStream
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.xmlpull.v1.XmlPullParserFactory

class XmltvParserTest {

    @Test
    fun parseXmltvTimeDecodesCompactTimestampsWithOffsets() {
        assertEquals(utc(2026, 12, 11, 18, 0, 0), XmltvParser.parseXmltvTime("20261211180000 +0000"))
        assertEquals(utc(2026, 12, 11, 16, 0, 0), XmltvParser.parseXmltvTime("20261211180000+0200"))
        assertEquals(utc(2026, 12, 11, 23, 30, 0), XmltvParser.parseXmltvTime("20261211180000 -0530"))
        assertEquals(utc(2026, 12, 11, 18, 0, 0), XmltvParser.parseXmltvTime("202612111800"))
        assertEquals(utc(2026, 12, 11, 17, 0, 0), XmltvParser.parseXmltvTime("202612111800 +0100"))
        assertEquals(utc(2026, 12, 11, 12, 30, 0), XmltvParser.parseXmltvTime("20261211180000+05:30"))
        assertEquals(utc(2026, 12, 11, 16, 0, 0), XmltvParser.parseXmltvTime("20261211180000 0200"))
        assertEquals(utc(2026, 12, 11, 13, 0, 0), XmltvParser.parseXmltvTime("20261211180000 +5"))
        assertEquals(utc(2024, 2, 29, 12, 0, 0), XmltvParser.parseXmltvTime("20240229120000 -000000"))
        assertEquals(utc(2024, 2, 29, 12, 0, 0), XmltvParser.parseXmltvTime("20240229120000"))
    }

    @Test
    fun parseXmltvTimeDecodesIso8601AndFallsBackToUtcForBadOffsets() {
        assertEquals(utc(2026, 12, 11, 18, 0, 0), XmltvParser.parseXmltvTime("2026-12-11T18:00:00Z"))
        assertEquals(utc(2026, 12, 11, 16, 0, 0), XmltvParser.parseXmltvTime("2026-12-11T18:00:00+02:00"))
        assertEquals(utc(2026, 12, 11, 18, 0, 0), XmltvParser.parseXmltvTime("20261211180000 +9900"))
        assertEquals(utc(2026, 12, 11, 18, 0, 0), XmltvParser.parseXmltvTime("20261211180000"))
    }

    @Test
    fun parseXmltvTimeRejectsInvalidTimestamps() {
        assertNull(XmltvParser.parseXmltvTime(null))
        assertNull(XmltvParser.parseXmltvTime(""))
        assertNull(XmltvParser.parseXmltvTime("   "))
        assertNull(XmltvParser.parseXmltvTime("garbage"))
        assertNull(XmltvParser.parseXmltvTime("20261301180000"))
        assertNull(XmltvParser.parseXmltvTime("20260230180000"))
        assertNull(XmltvParser.parseXmltvTime("20230229180000"))
        assertNull(XmltvParser.parseXmltvTime("20261211240000"))
        assertNull(XmltvParser.parseXmltvTime("20261211186000"))
        assertNull(XmltvParser.parseXmltvTime("not-a-dateT18:00:00Z"))
    }

    @Test
    fun parseStreamsChannelsLogosAndProgrammes() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="one.epg">
                <display-name>One</display-name>
                <icon src="http://img.example/one.png"/>
              </channel>
              <programme start="20261211180000 +0000" stop="20261211190000 +0000" channel="one.epg">
                <title lang="en">Evening News</title>
                <desc>  Headlines &amp; weather  </desc>
                <category>News</category>
                <icon src="http://img.example/show.png"/>
              </programme>
              <programme start="202612111900" channel="one.epg">
                <title>Late Show</title>
              </programme>
              <programme start="20261211200000 +0000" stop="20261211210000 +0000" channel="two.epg">
                <title>Second Channel</title>
              </programme>
              <programme start="20261211200000 +0000" stop="20261211210000 +0000" channel="one.epg">
              </programme>
              <programme start="garbage" stop="20261211210000 +0000" channel="one.epg">
                <title>No Start</title>
              </programme>
            </tv>
        """.trimIndent()
        val logos = LinkedHashMap<String, String>()
        val collected = ArrayList<Program>()
        val count = XmltvParser().parseWithParser(
            parser = XmlPullParserFactory.newInstance().newPullParser(),
            stream = ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)),
            epgSourceId = "src",
            onChannelLogo = { channelId, logoUrl -> logos[channelId] = logoUrl },
            onProgram = { collected.add(it) },
        )

        assertEquals(3, count)
        assertEquals(mapOf("one.epg" to "http://img.example/one.png"), logos)

        val news = collected[0]
        assertEquals("one.epg", news.channelId)
        assertEquals("src", news.epgSourceId)
        assertEquals("Evening News", news.title)
        assertEquals("Headlines & weather", news.description)
        assertEquals("News", news.category)
        assertEquals(utc(2026, 12, 11, 18, 0, 0), news.start)
        assertEquals(utc(2026, 12, 11, 19, 0, 0), news.stop)
        assertEquals("http://img.example/show.png", news.icon)

        val late = collected[1]
        assertEquals("Late Show", late.title)
        assertNull(late.description)
        assertNull(late.category)
        assertNull(late.icon)
        assertEquals(utc(2026, 12, 11, 19, 0, 0), late.start)
        assertEquals(utc(2026, 12, 11, 19, 30, 0), late.stop)

        val second = collected[2]
        assertEquals("two.epg", second.channelId)
        assertEquals("Second Channel", second.title)
        assertEquals(utc(2026, 12, 11, 20, 0, 0), second.start)
        assertEquals(utc(2026, 12, 11, 21, 0, 0), second.stop)
    }

    @Test
    fun parseSkipsOutOfWindowProgrammesWhileKeepingLogos() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ch.one">
                <display-name>One</display-name>
                <icon src="http://img.example/ch.png"/>
              </channel>
              <programme start="20261201100000 +0000" stop="20261201110000 +0000" channel="ch.one">
                <title>Too Old</title>
              </programme>
              <programme start="20261211173000 +0000" stop="20261211183000 +0000" channel="ch.one">
                <title>Overlaps Start</title>
              </programme>
              <programme start="20261211190000 +0000" stop="20261211200000 +0000" channel="ch.one">
                <title>Inside Window</title>
              </programme>
              <programme start="20261225100000 +0000" stop="20261225110000 +0000" channel="ch.one">
                <title>Too Far Ahead</title>
              </programme>
            </tv>
        """.trimIndent()
        val logos = LinkedHashMap<String, String>()
        val collected = ArrayList<Program>()
        val minStop = utc(2026, 12, 11, 18, 0, 0)
        val maxStart = utc(2026, 12, 12, 0, 0, 0)
        val count = XmltvParser().parseWithParser(
            parser = XmlPullParserFactory.newInstance().newPullParser(),
            stream = ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)),
            epgSourceId = "src",
            onChannelLogo = { channelId, logoUrl -> logos[channelId] = logoUrl },
            minStopMs = minStop,
            maxStartMs = maxStart,
            onProgram = { collected.add(it) },
        )

        assertEquals(2, count)
        assertEquals(listOf("Overlaps Start", "Inside Window"), collected.map { it.title })
        assertEquals(mapOf("ch.one" to "http://img.example/ch.png"), logos)
    }

    private fun utc(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
}
