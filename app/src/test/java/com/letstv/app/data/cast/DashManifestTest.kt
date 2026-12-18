package com.letstv.app.data.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The manifest reader has to agree with the broadcaster's own arithmetic: the live window it
 * computes is the window the segments actually exist in.
 */
class DashManifestTest {

    @Test
    fun timeNumberedTemplateResolvesTheLiveWindow() {
        // A manifest shaped like the BBC push feed: no segment timeline, a segment number that
        // counts from the availability start time, and relative segment paths.
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="1970-01-01T00:00:12Z" minimumUpdatePeriod="PT8H"
                 publishTime="2026-11-30T13:00:08.129Z">
              <Period id="1" start="PT0S">
                <AdaptationSet id="1" contentType="audio" mimeType="audio/mp4">
                  <Representation id="pa3" bandwidth="96000">
                    <SegmentTemplate initialization="a=pa3/segment.init"
                      media="t=3840/a=pa3/${'$'}Number${'$'}.m4s" timescale="48000" duration="184320"/>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet id="2" contentType="video" mimeType="video/mp4">
                  <Representation id="pv5" bandwidth="437056" width="512" height="288">
                    <SegmentTemplate initialization="v=pv5/segment.init"
                      media="t=3840/v=pv5/${'$'}Number${'$'}.m4s" timescale="25" duration="96"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/live/service/pc.mpd",
        )

        assertNotNull(manifest)
        requireNotNull(manifest)
        assertTrue(manifest.dynamic)
        assertEquals(12_000L, manifest.availabilityStartTimeMs)
        assertEquals(8 * 3600 * 1000L, manifest.minimumUpdatePeriodMs)
        assertEquals(1, manifest.videoRepresentations.size)
        assertEquals(1, manifest.audioRepresentations.size)
        assertFalse(manifest.drm.declared)

        val video = requireNotNull(DashPlanner.selectVideo(manifest))
        assertEquals("pv5", video.id)
        assertEquals(96L, video.template?.duration)
        assertEquals(25L, video.template?.timescale)

        // 3.84 second segments counted from the availability start time.
        val nowMs = 12_000L + 3_840L * 100L
        val edge = DashPlanner.liveEdgeMs(manifest, nowMs)
        assertEquals(384_000L, edge)

        val window = requireNotNull(
            DashPlanner.commonWindow(
                manifest,
                listOf(video, requireNotNull(DashPlanner.selectAudio(manifest))),
                nowMs,
            ),
        )
        assertEquals(372_480L, window.startMs)
        assertEquals(384_000L, window.endMs)

        val published = DashPlanner.covering(manifest, video, window)
        assertEquals(3, published.size)
        assertEquals(
            "https://feed.example/live/service/t=3840/v=pv5/98.m4s",
            published[0].url,
        )
        assertEquals(
            "https://feed.example/live/service/t=3840/v=pv5/100.m4s",
            published.last().url,
        )
        assertEquals(3_840L, published.last().durationMs)
        assertEquals(100L, published.last().sequence)

        // Audio and video sit on the same presentation timeline, so the receiver hears the
        // picture it sees.
        val audio = requireNotNull(DashPlanner.selectAudio(manifest))
        val audioPublished = DashPlanner.covering(manifest, audio, window)
        assertEquals(published.map { it.startTimeMs }, audioPublished.map { it.startTimeMs })
    }

    @Test
    fun fragmentTimelineExpandsRepeatsAndKeepsTheOffset() {
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="2026-11-25T04:40:34.000Z" minimumUpdatePeriod="PT4.0S">
              <BaseURL>https://cdn.example/dash/live/channel/</BaseURL>
              <Period id="3821" start="PT521H53M51.4955576S">
                <AdaptationSet mimeType="video/mp4">
                  <Representation id="rep-01" bandwidth="150000" width="256" height="144"
                                  codecs="avc1.42801e">
                    <SegmentTemplate presentationTimeOffset="18788314955576" timescale="10000000"
                      media="${'$'}RepresentationID${'$'}_Segment-${'$'}Time${'$'}.m4v"
                      initialization="${'$'}RepresentationID${'$'}_init.m4i">
                      <SegmentTimeline>
                        <S r="2" d="40000000" t="18791484955576"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/csm/extlive/channel.mpd",
        )

        assertNotNull(manifest)
        requireNotNull(manifest)
        assertEquals("https://cdn.example/dash/live/channel/", manifest.baseUrl)
        val video = requireNotNull(DashPlanner.selectVideo(manifest))
        assertEquals(1, video.timeline.size)
        assertEquals(2, video.timeline.first().repeat)

        // The live edge sits three segments past the first one the timeline lists.
        val nowMs = requireNotNull(manifest.availabilityStartTimeMs) +
            manifest.periodStartMs + 329_000L
        val window = requireNotNull(
            DashPlanner.commonWindow(manifest, listOf(video), nowMs),
        )
        assertEquals(317_000L, window.startMs)
        assertEquals(329_000L, window.endMs)

        val published = DashPlanner.covering(manifest, video, window)
        assertEquals(3, published.size)
        assertEquals(
            "https://cdn.example/dash/live/channel/rep-01_Segment-18791484955576.m4v",
            published.first().url,
        )
        assertEquals(
            "https://cdn.example/dash/live/channel/rep-01_Segment-18791564955576.m4v",
            published.last().url,
        )
        assertEquals(4_000L, published.last().durationMs)
        // The first segment starts 317 seconds into the period.
        assertEquals(317_000L, published.first().startTimeMs)
    }

    @Test
    fun drmDeclarationsAreRecognised() {
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 xmlns:cenc="urn:mpeg:cenc:2013" xmlns:mspr="urn:microsoft:playready">
              <Period id="1" start="PT0S">
                <AdaptationSet mimeType="video/mp4">
                  <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
                  <ContentProtection schemeIdUri="urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95">
                    <cenc:pssh>AAAA</cenc:pssh>
                  </ContentProtection>
                  <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed">
                    <mspr:pro>AAAA</mspr:pro>
                  </ContentProtection>
                  <Representation id="rep" bandwidth="800000" width="640" height="360">
                    <SegmentTemplate media="${'$'}RepresentationID${'$'}_Segment-${'$'}Time${'$'}.m4v"
                      timescale="10000000" initialization="${'$'}RepresentationID${'$'}_init.m4i"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/live.mpd",
        )

        assertNotNull(manifest)
        requireNotNull(manifest)
        assertTrue(manifest.drm.declared)
        assertTrue(manifest.drm.schemes.any { it.contains("9a04f079") })
        assertTrue(manifest.drm.schemes.any { it.contains("edef8ba9") })
    }

    @Test
    fun durationsAndTimestampsAreParsed() {
        assertEquals(4_000L, DashManifestParser.parseDurationMs("PT4.0S"))
        assertEquals(60_000L, DashManifestParser.parseDurationMs("PT1M"))
        assertEquals(3_600_000L, DashManifestParser.parseDurationMs("PT1H"))
        assertEquals(7_200_000L, DashManifestParser.parseDurationMs("PT2H"))
        assertNull(DashManifestParser.parseDurationMs("nonsense"))
        assertEquals(0L, DashManifestParser.parseIsoMillis("1970-01-01T00:00:00Z"))
        assertEquals(12_000L, DashManifestParser.parseIsoMillis("1970-01-01T00:00:12Z"))
    }

    @Test
    fun relativeUrlsResolveAgainstTheManifestAndTheBaseUrl() {
        assertEquals(
            "https://feed.example/live/segment.init",
            DashPlanner.resolveUrl("https://feed.example/live/service.mpd", "segment.init"),
        )
        assertEquals(
            "https://cdn.example/base/seg.m4s",
            DashPlanner.resolveUrl("https://cdn.example/base/", "seg.m4s"),
        )
        assertEquals(
            "https://other.example/seg.m4s",
            DashPlanner.resolveUrl("https://cdn.example/base/", "https://other.example/seg.m4s"),
        )
    }

    @Test
    fun initializationTemplateExpandsRepresentationIdAndZeroPaddedTokens() {
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                 availabilityStartTime="2026-11-25T04:40:34.123456Z">
              <Period id="1" start="PT0S">
                <BaseURL>https://cdn.example/live/</BaseURL>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v720" bandwidth="2500000" width="1280" height="720">
                    <SegmentTemplate initialization="${'$'}RepresentationID${'$'}_${'$'}Bandwidth${'$'}_init.mp4"
                      media="${'$'}RepresentationID${'$'}_${'$'}Number%05d${'$'}.m4s"
                      timescale="25" duration="100" startNumber="7"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/live.mpd",
        )
        requireNotNull(manifest)
        val video = requireNotNull(DashPlanner.selectVideo(manifest))
        val template = requireNotNull(video.template)
        assertEquals(
            "https://cdn.example/live/v720_2500000_init.mp4",
            DashPlanner.expandInitializationUrl(video.baseUrl, video, template),
        )
        val segs = DashPlanner.segments(manifest, video, 12_000L)
        assertTrue(segs.first().url.endsWith("v720_00007.m4s"))
    }

    @Test
    fun castLadderPrefersBroadH264AndMainAudioOverDescription() {
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <Period id="1" start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate initialization="seg_${'$'}RepresentationID${'$'}_init.mp4"
                    media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.mp4" timescale="25" duration="100"/>
                  <Representation id="1080p6000K" bandwidth="6000000" width="1920" height="1080" codecs="avc1.64002A"/>
                  <Representation id="1080p4000K" bandwidth="4000000" width="1920" height="1080" codecs="avc1.640028"/>
                  <Representation id="720p2000K" bandwidth="2500000" width="1280" height="720" codecs="avc1.64001F"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                  <Role schemeIdUri="urn:mpeg:dash:role:2011" value="description"/>
                  <SegmentTemplate initialization="seg_${'$'}RepresentationID${'$'}_init.mp4"
                    media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.mp4" timescale="48000" duration="184320"/>
                  <Representation id="desc" bandwidth="128000" codecs="mp4a.40.2"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                  <Role schemeIdUri="urn:mpeg:dash:role:2011" value="main"/>
                  <SegmentTemplate initialization="seg_${'$'}RepresentationID${'$'}_init.mp4"
                    media="seg_${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.mp4" timescale="48000" duration="184320"/>
                  <Representation id="main" bandwidth="96000" codecs="mp4a.40.2"/>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/live.mpd",
        )
        requireNotNull(manifest)
        val ladder = DashPlanner.selectCastVideos(manifest)
        assertEquals("1080p4000K", ladder.first().id)
        assertTrue(ladder.any { it.id == "1080p6000K" })
        assertTrue(ladder.any { it.id == "720p2000K" })
        assertEquals("main", DashPlanner.selectAudio(manifest)?.id)
    }

    @Test
    fun periodLevelSegmentTemplateAndAacPreferenceAreSupported() {
        val manifest = DashManifestParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT12S">
              <Period id="1" start="PT0S">
                <SegmentTemplate initialization="${'$'}RepresentationID${'$'}_init.mp4"
                  media="${'$'}RepresentationID${'$'}_${'$'}Number${'$'}.mp4" timescale="25" duration="100"/>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v1" bandwidth="2000000" width="1280" height="720" codecs="avc1.4D401F"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                  <Representation id="ac3" bandwidth="384000" codecs="ac-3"/>
                  <Representation id="aac" bandwidth="128000" codecs="mp4a.40.2"/>
                </AdaptationSet>
              </Period>
            </MPD>
            """.trimIndent(),
            "https://feed.example/live.mpd",
        )
        requireNotNull(manifest)
        assertEquals("v1", DashPlanner.selectVideo(manifest)?.id)
        assertEquals("aac", DashPlanner.selectAudio(manifest)?.id)
    }
}
