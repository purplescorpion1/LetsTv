package com.letstv.app.data.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsPlaylistParserTest {

    @Test
    fun masterParsesVariantsAndSelectsBestWithItsDefaultAudioRendition() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:4
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="en",NAME="English",DEFAULT=YES,AUTOSELECT=YES,URI="audio-en.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",LANGUAGE="ga",NAME="Irish",DEFAULT=NO,URI="/live/audio-ga.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",URI="subs.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=500000,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="aud"
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"
            /live/high.m3u8
        """.trimIndent()

        val master = HlsPlaylistParser.parseMaster(playlist, "https://cdn.example/show/master.m3u8")
        assertEquals(2, master.variants.size)
        assertEquals(2, master.audioRenditions.size)
        val best = master.bestVariant()!!
        assertEquals("https://cdn.example/live/high.m3u8", best.url)
        assertEquals(2_500_000L, best.bandwidth)
        val audio = master.audioFor(best)!!
        assertEquals("https://cdn.example/show/audio-en.m3u8", audio.url)
        assertTrue(audio.isDefault)
    }

    @Test
    fun bestVariantPicksHighestBandwidth() {
        val master = HlsPlaylistParser.parseMaster(
            """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=120000
                a.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=990000
                b.m3u8
            """.trimIndent(),
            "https://cdn.example/master.m3u8",
        )
        assertEquals("https://cdn.example/b.m3u8", master.bestVariant()?.url)
    }

    @Test
    fun mediaPlaylistCarriesSequenceKeysMapAndByteRanges() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:468268043
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://df163382-1ddd-fdd5-bec9-822c1ec0f052",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:3.840,
            seg-468268043.m4s
            #EXTINF:3.840,
            seg-468268044.m4s
            #EXT-X-KEY:METHOD=AES-128,URI="aes.key",IV=0x000102030405060708090A0B0C0D0E0F
            #EXT-X-BYTERANGE:1000@2000
            #EXTINF:2.000,
            packed.ts
            #EXT-X-BYTERANGE:500
            #EXTINF:2.000,
            packed.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val media = HlsPlaylistParser.parseMedia(playlist, "https://cdn.example/live/stream.m3u8")
        assertEquals(468268043L, media.mediaSequence)
        assertEquals(6.0, media.targetDurationSeconds, 0.001)
        assertTrue(media.endList)
        assertEquals(4, media.segments.size)

        val first = media.segments[0]
        assertEquals("https://cdn.example/live/seg-468268043.m4s", first.url)
        assertEquals(468268043L, first.sequence)
        assertEquals("SAMPLE-AES", first.key?.method)
        assertTrue(first.key?.keyFormat?.contains("streamingkeydelivery") == true)
        assertEquals("skd://df163382-1ddd-fdd5-bec9-822c1ec0f052", first.key?.uri)
        assertEquals("https://cdn.example/live/init.mp4", first.mapUrl)
        assertEquals(468268044L, media.segments[1].sequence)

        val third = media.segments[2]
        assertEquals("AES-128", third.key?.method)
        assertEquals("https://cdn.example/live/aes.key", third.key?.uri)
        assertEquals("0x000102030405060708090A0B0C0D0E0F", third.key?.ivHex)
        // EXT-X-MAP persists for the rest of the playlist until another MAP tag replaces it.
        assertEquals("https://cdn.example/live/init.mp4", third.mapUrl)
        assertEquals(HlsByteRange(1000, 2000), third.byteRange)

        val fourth = media.segments[3]
        // Omitted offset continues after the previous range of the same resource.
        assertEquals(HlsByteRange(500, 3000), fourth.byteRange)
    }

    @Test
    fun fairPlayKeyTagIsKeptWhenAnotherDrmKeyTagFollows() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://abc",KEYFORMAT="com.apple.streamingkeydelivery",KEYFORMATVERSIONS="1"
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="data:text/plain;base64,AAAAOHBzc2g=",KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed",KEYFORMATVERSIONS="1"
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="data:text/plain;base64,AAAAOHBzc2g=",KEYFORMAT="com.microsoft.playready",KEYFORMATVERSIONS="1"
            #EXTINF:6.0,
            seg.ts
        """.trimIndent()

        val media = HlsPlaylistParser.parseMedia(playlist, "https://cdn.example/live.m3u8")
        val key = media.segments.single().key
        assertEquals("com.apple.streamingkeydelivery", key?.keyFormat)
        assertEquals("skd://abc", key?.uri)
    }

    @Test
    fun keyNoneClearsEncryption() {
        val playlist = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://abc",KEYFORMAT="com.apple.streamingkeydelivery"
            #EXTINF:6.0,
            encrypted.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:6.0,
            clear.ts
        """.trimIndent()
        val media = HlsPlaylistParser.parseMedia(playlist, "https://cdn.example/live.m3u8")
        assertNotNull(media.segments[0].key)
        assertNull(media.segments[1].key)
    }

    @Test
    fun masterDetectionDistinguishesMediaPlaylist() {
        assertTrue(HlsPlaylistParser.isMaster("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8"))
        assertFalse(HlsPlaylistParser.isMaster("#EXTM3U\n#EXTINF:4,\nseg.ts"))
    }
}
