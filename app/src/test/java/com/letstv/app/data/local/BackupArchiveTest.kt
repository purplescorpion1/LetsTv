package com.letstv.app.data.local

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.PlaylistLibraryOrder
import com.letstv.app.data.model.RecordingStatus
import com.letstv.app.data.model.RecordingTask
import com.letstv.app.ui.tv.TvRecentChannel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupArchiveTest {

    @Test
    fun roundTripsSettingsPlaylistsChannelsAndEpgSourcesThroughCompressedZip() {
        val playlist1 = Playlist(
            id = "p1",
            name = "Live TV",
            url = "https://example.com/live.m3u8",
            isLocal = false,
            epgUrl = "https://example.com/guide.xml.gz",
            userAgent = "LetsTv/1.0",
            referrer = "https://example.com/",
            channelCount = 1,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_100_000L,
        )
        val playlist2 = Playlist(
            id = "p2",
            name = "Local File",
            url = "content://com.android.providers.downloads/document/42",
            isLocal = true,
            channelCount = 1,
            createdAt = 1_700_000_200_000L,
        )
        val channel1 = Channel(
            id = "c1",
            playlistId = "p1",
            name = "News HD",
            url = "https://example.com/stream/1.m3u8",
            logoUrl = "https://example.com/logo.png",
            groupTitle = "News",
            tvgId = "news.hd",
            channelNumber = 1,
            favorite = true,
            headers = mapOf("User-Agent" to "CustomUA"),
            manifestType = "hls",
        )
        val channel2 = Channel(
            id = "c2",
            playlistId = "p2",
            name = "Movie One",
            url = "https://example.com/movie.mpd",
            channelNumber = 2,
            licenseType = "clearkey",
            licenseKey = "abc:123",
        )
        val sharedEpg = EpgSource(
            id = "e1",
            name = "Shared Guide",
            url = "https://example.com/epg.xml.gz",
            playlistIds = listOf("p1", "p2"),
            isLocal = false,
            lastRefresh = 1_700_000_300_000L,
            programCount = 250,
        )
        val localEpg = EpgSource(
            id = "e2",
            name = "Local Guide",
            url = "file:///sdcard/Download/guide.xml",
            playlistIds = listOf("p2"),
            isLocal = true,
        )
        val original = BackupPayload(
            createdAt = 1_700_000_500_000L,
            appVersionName = "1.0.1",
            appVersionCode = 2,
            preferences = PlayerSettingsSnapshot(
                subtitlesEnabled = true,
                preferredSubtitleLanguage = "en",
                preferredSubtitleLabel = "English",
            ),
            playlists = listOf(playlist1, playlist2),
            channelsByPlaylist = mapOf(
                "p1" to listOf(channel1),
                "p2" to listOf(channel2),
            ),
            epgSources = listOf(sharedEpg, localEpg),
        )

        val zipped = ByteArrayOutputStream().use { out ->
            BackupArchive.writeZip(original, out)
            out.toByteArray()
        }

        // Verify ZIP header magic bytes ("PK")
        assertTrue(zipped.size > 4)
        assertEquals('P'.code.toByte(), zipped[0])
        assertEquals('K'.code.toByte(), zipped[1])

        val restored = BackupArchive.readZip(ByteArrayInputStream(zipped))

        assertEquals(original.createdAt, restored.createdAt)
        assertEquals(original.appVersionName, restored.appVersionName)
        assertEquals(original.appVersionCode, restored.appVersionCode)
        assertEquals(original.preferences, restored.preferences)
        assertEquals(original.playlists, restored.playlists)
        assertEquals(original.channelsByPlaylist, restored.channelsByPlaylist)
        assertEquals(original.epgSources, restored.epgSources)
    }

    @Test
    fun roundTripsXtreamPlaylistCredentials() {
        val xtream = Playlist(
            id = "x1",
            name = "Panel",
            url = "http://panel.example.com:8080",
            channelCount = 3,
            kind = PlaylistKind.XTREAM,
            xtreamServer = "http://panel.example.com:8080",
            xtreamUsername = "alice",
            xtreamPassword = "s3cret",
        )
        val payload = BackupPayload(
            playlists = listOf(xtream),
            epgSources = listOf(
                EpgSource(
                    id = "e-xtream",
                    name = "Panel EPG",
                    url = "http://panel.example.com:8080/xmltv.php?username=alice&password=s3cret",
                    playlistIds = listOf("x1"),
                ),
            ),
        )

        val zipped = ByteArrayOutputStream().use { out ->
            BackupArchive.writeZip(payload, out)
            out.toByteArray()
        }
        val restored = BackupArchive.readZip(ByteArrayInputStream(zipped))

        assertEquals(listOf(xtream), restored.playlists)
        assertEquals(payload.epgSources, restored.epgSources)
    }

    @Test
    fun rejectsUnrelatedZipArchivesWithoutWipingData() {
        val unrelatedZip = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("notes.txt"))
                zos.write("hello".toByteArray())
                zos.closeEntry()
            }
            out.toByteArray()
        }

        assertThrows(IOException::class.java) {
            BackupArchive.readZip(ByteArrayInputStream(unrelatedZip))
        }
    }

    @Test
    fun rejectsUnsupportedFutureBackupVersion() {
        val futureZip = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("""{"formatVersion": 999}""".toByteArray())
                zos.closeEntry()
            }
            out.toByteArray()
        }

        assertThrows(IOException::class.java) {
            BackupArchive.readZip(ByteArrayInputStream(futureZip))
        }
    }

    @Test
    fun roundTripsLibraryOrderTvStateRecentChannelsAndRecordings() {
        val channel = Channel(
            id = "c1",
            playlistId = "p1",
            name = "News",
            url = "https://example.com/1.m3u8",
        )
        val recording = RecordingTask(
            id = "r1",
            playlistId = "p1",
            channel = channel,
            title = "News at 6",
            programTitle = "News at 6",
            startAt = 1_700_000_000_000L,
            stopAt = 1_700_003_600_000L,
            createdAt = 1_699_999_000_000L,
            status = RecordingStatus.COMPLETED,
            fileName = "News_20261114-221320.ts",
            fileUri = "content://doc/1",
            bytesWritten = 4096L,
            completedAt = 1_700_003_600_000L,
        )
        val payload = BackupPayload(
            playlists = listOf(Playlist(id = "p1", name = "Live", url = "https://example.com/live.m3u")),
            libraryOrder = PlaylistLibraryOrder.MANUAL,
            manualPlaylistOrder = listOf("p1"),
            tvCollapsedPlaylists = listOf("p1"),
            tvLastPlaylistId = "p1",
            tvLastGroupKey = "News",
            recentChannels = listOf(
                TvRecentChannel(
                    playlistId = "p1",
                    channelId = "c1",
                    name = "News",
                    logoUrl = "https://example.com/logo.png",
                    groupTitle = "News",
                    guideKey = "news",
                ),
            ),
            recordings = listOf(recording),
        )

        val zipped = ByteArrayOutputStream().use { out ->
            BackupArchive.writeZip(payload, out)
            out.toByteArray()
        }
        val restored = BackupArchive.readZip(ByteArrayInputStream(zipped))

        assertEquals(PlaylistLibraryOrder.MANUAL, restored.libraryOrder)
        assertEquals(listOf("p1"), restored.manualPlaylistOrder)
        assertEquals(listOf("p1"), restored.tvCollapsedPlaylists)
        assertEquals("p1", restored.tvLastPlaylistId)
        assertEquals("News", restored.tvLastGroupKey)
        assertEquals(payload.recentChannels, restored.recentChannels)
        assertEquals(listOf(recording), restored.recordings)
    }

    @Test
    fun rejectsArchiveWithoutManifestOrPlaylistsSoRestoreCannotWipeLibrary() {
        val prefsOnly = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("preferences.json"))
                zos.write("""{"subtitlesEnabled":true}""".toByteArray())
                zos.closeEntry()
            }
            out.toByteArray()
        }

        assertThrows(IOException::class.java) {
            BackupArchive.readZip(ByteArrayInputStream(prefsOnly))
        }
    }
}
