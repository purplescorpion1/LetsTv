package com.letstv.app.data.remote

import java.io.StringReader
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StalkerEpgStreamParserTest {

    @Test
    fun mapShapeReadsFieldsEscapesAndSkipsUnknownNestedValues() {
        val emitted = mutableListOf<Pair<String, StalkerProgramme>>()
        val count = StalkerPortal.parseEpgStream(
            StringReader(
                """
                {"js":{"data":{"101":[
                  {
                    "name":"Evening \"News\" \u00e9",
                    "time":"1730000000",
                    "time_to":"1730003600",
                    "descr":"Headlines\nline two",
                    "category":"News",
                    "icon":"http://img.example/1.png",
                    "unknown":{"nested":[1,2,3]},
                    "extra":[{"deep":{"x":"y"}}],
                    "active":true,
                    "nullable":null
                  }
                ]}}}
                """.trimIndent(),
            ),
        ) { channelId, programme -> emitted += channelId to programme }

        assertEquals(1, count)
        val (channelId, programme) = emitted.single()
        assertEquals("101", channelId)
        assertEquals("Evening \"News\" \u00e9", programme.title)
        assertEquals("Headlines\nline two", programme.description)
        assertEquals("News", programme.category)
        assertEquals("http://img.example/1.png", programme.icon)
        assertEquals(1_730_000_000_000L, programme.start)
        assertEquals(1_730_003_600_000L, programme.stop)
    }

    @Test
    fun jsDirectChannelMapShapeIsSupported() {
        val guide = StalkerPortal.parseEpgMap(
            """{"js":{"101":[{"name":"One","time":"1730000000","time_to":"1730001800"}],
                     "102":[{"title":"Two","start_timestamp":"1730000000","stop_timestamp":"1730001800"}]}}""",
        )
        assertEquals("One", guide.getValue("101").single().title)
        assertEquals("Two", guide.getValue("102").single().title)
    }

    @Test
    fun flatDataArrayUsesChId() {
        val guide = StalkerPortal.parseEpgMap(
            """{"js":{"data":[
                {"ch_id":"101","name":"Flat","time":"1730000000","time_to":"1730001800"},
                {"ch_id":"102","title":"Second","start":"1730000000","stop":"1730001800"}
            ]}}""",
        )
        assertEquals("Flat", guide.getValue("101").single().title)
        assertEquals("Second", guide.getValue("102").single().title)
    }

    @Test
    fun rootJsArrayUsesChId() {
        val guide = StalkerPortal.parseEpgMap(
            """{"js":[{"ch_id":"7","name":"Root Array","time":"1730000000","time_to":"1730001800"}]}""",
        )
        assertEquals("Root Array", guide.getValue("7").single().title)
    }

    @Test
    fun fieldPrecedenceMatchesThePortalContract() {
        val guide = StalkerPortal.parseEpgMap(
            """{"js":{"data":{"101":[{
                "name":"Name","title":"Title",
                "time":"1730000000","start_timestamp":"1700000000","t_time":"2024-01-01 10:00:00","start":"1600000000",
                "time_to":"1730001800","stop_timestamp":"1700001800",
                "descr":"Descr","description":"Description",
                "icon":"http://icon","pic":"http://pic"
            }]}}}""",
        )
        val p = guide.getValue("101").single()
        assertEquals("Name", p.title)
        assertEquals(1_730_000_000_000L, p.start)
        assertEquals(1_730_001_800_000L, p.stop)
        assertEquals("Descr", p.description)
        assertEquals("http://icon", p.icon)
    }

    @Test
    fun missingTimeToDefaultsToThirtyMinutesAndMissingTitleOrStartIsSkipped() {
        val own = mutableListOf<StalkerProgramme>()
        val count = StalkerPortal.parseEpgStream(
            StringReader(
                """{"js":{"101":[
                    {"name":"No End","time":"1730000000"},
                    {"name":"No Start","time_to":"1730001800"},
                    {"time":"1730000000","time_to":"1730001800"},
                    {"name":"Bad Range","time":"1730003600","time_to":"1730000000"},
                    {"name":"Null Fields","time":"null","time_to":null},
                    {"name":"Decimal","time":1730000000.0,"time_to":"1730001800.9"}
                ]}}""",
            ),
        ) { _, programme -> own += programme }

        assertEquals(2, count)
        assertEquals("No End", own[0].title)
        assertEquals(1_730_000_000_000L, own[0].start)
        assertEquals(1_730_001_800_000L, own[0].stop)
        assertEquals("Decimal", own[1].title)
        assertEquals(1_730_000_000_000L, own[1].start)
        assertEquals(1_730_001_800_000L, own[1].stop)
    }

    @Test
    fun nonJsonHtmlAndEmptyBodiesReturnZeroWithoutThrowing() {
        val html = "<!DOCTYPE html><html><body>Error</body></html>"
        assertEquals(0, StalkerPortal.parseEpgStream(StringReader(html)) { _, _ -> })
        assertEquals(0, StalkerPortal.parseEpgStream(StringReader("")) { _, _ -> })
        assertEquals(0, StalkerPortal.parseEpgStream(StringReader("""{"js":{"data":{"101":[""")) { _, _ -> })
        assertEquals(0, StalkerPortal.parseEpgStream(StringReader("""{"error":"no guide"}""")) { _, _ -> })
        assertEquals(0, StalkerPortal.parseEpgStream(StringReader("""{"js":{"101":[]}}""")) { _, _ -> })
    }

    @Test
    fun truncatedBodyAfterRowsThrowsInsteadOfReturningAPartialGuide() {
        val truncated =
            """{"js":{"data":{"101":[{"name":"First","time":"1730000000","time_to":"1730001800"},{"name":"Half""""
        val error = assertThrows(StalkerParseException::class.java) {
            StalkerPortal.parseEpgStream(StringReader(truncated)) { _, _ -> }
        }
        assertTrue(error.message.orEmpty().contains("unreadable"))
    }

    @Test
    fun cancellationIsPolledWhileStreamingLargeBodies() {
        val row = """{"name":"Show","time":"1730000000","time_to":"1730001800"},"""
        val body = buildString {
            append("""{"js":{"101":[""")
            repeat(600) { append(row) }
            append("""{"name":"Last","time":"1730000000","time_to":"1730001800"}]}}""")
        }
        var checks = 0
        var seen = 0
        assertThrows(CancellationException::class.java) {
            StalkerPortal.parseEpgStream(
                StringReader(body),
                checkCancelled = {
                    checks++
                    if (checks == 1) throw CancellationException("stop")
                },
            ) { _, _ -> seen++ }
        }
        // The first poll happens after the 256th emitted row, before that row's callback.
        assertEquals(255, seen)
        assertEquals(1, checks)
    }

    @Test
    fun streamsThousandsOfRowsWithoutBuildingTheWholeTree() {
        val body = buildString {
            append("""{"js":{"data":{"101":[""")
            repeat(5_000) { index ->
                if (index > 0) append(',')
                append("""{"name":"Show $index","time":"${1_730_000_000 + index * 1800}","time_to":"${1_730_001_800 + index * 1800}","unknown":"${"x".repeat(80)}"}""")
            }
            append("]}}}")
        }
        var seen = 0
        var lastStart = 0L
        val count = StalkerPortal.parseEpgStream(StringReader(body)) { channelId, programme ->
            assertEquals("101", channelId)
            seen++
            lastStart = programme.start
        }
        assertEquals(5_000, count)
        assertEquals(5_000, seen)
        assertEquals((1_730_000_000L + 4_999 * 1800) * 1000L, lastStart)
    }

    @Test
    fun programmeWithoutChannelIdIsSkipped() {
        val count = StalkerPortal.parseEpgStream(
            StringReader("""{"js":{"data":[{"name":"No Channel","time":"1730000000","time_to":"1730001800"}]}}"""),
        ) { _, _ -> error("must not emit") }
        assertEquals(0, count)
    }

    @Test
    fun unknownRootKeysBeforeAndAfterJsAreSkipped() {
        val guide = StalkerPortal.parseEpgMap(
            """{"meta":{"version":2,"tags":["a","b"],"nested":{"k":"v"}},
                "js":{"data":{"101":[{"name":"Ok","time":"1730000000","time_to":"1730001800","x":[1,{"y":null}]}]}},
                "trailing":"ignored"}""",
        )
        assertEquals("Ok", guide.getValue("101").single().title)
    }

    @Test
    fun iconAndDescriptionAreNullWhenAbsent() {
        val programme = StalkerPortal.parseEpgMap(
            """{"js":{"101":[{"name":"Plain","time":"1730000000","time_to":"1730001800"}]}}""",
        ).getValue("101").single()
        assertNull(programme.description)
        assertNull(programme.category)
        assertNull(programme.icon)
    }
}
