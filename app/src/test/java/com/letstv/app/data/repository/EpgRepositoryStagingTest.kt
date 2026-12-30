package com.letstv.app.data.repository

import com.letstv.app.data.local.AppStorage
import com.letstv.app.data.local.JdbcGuideSql
import com.letstv.app.data.model.EpgKind
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.PlaylistKind
import com.letstv.app.data.model.Program
import com.letstv.app.data.remote.StalkerClient
import com.letstv.app.data.remote.XmltvParser
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EpgRepositoryStagingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var root: File
    private val epgEvents = mutableListOf<Collection<String>>()
    private val listener = object : AppStorage.TvCacheListener {
        override fun onPlaylistChanged(playlistId: String) = Unit
        override fun onPlaylistDeleted(playlistId: String) = Unit
        override fun onEpgChanged(playlistIds: Collection<String>) {
            epgEvents += playlistIds
        }

        override fun onLibraryCleared() = Unit
    }

    @Before
    fun setUp() {
        root = tempFolder.newFolder("storage")
        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { 1_730_000_000_000L }
        AppStorage.addTvCacheListener(listener)
        AppStorage.savePlaylists(
            listOf(
                Playlist(
                    id = "p1",
                    name = "Portal",
                    url = "http://portal.example",
                    kind = PlaylistKind.STALKER,
                    stalkerServer = "http://portal.example",
                    stalkerMac = "00:1A:79:12:34:56",
                ),
            ),
        )
        AppStorage.saveEpgSources(
            listOf(
                EpgSource(
                    id = SOURCE_ID,
                    name = "Portal guide",
                    url = "Portal",
                    playlistIds = listOf("p1"),
                    kind = EpgKind.STALKER,
                ),
            ),
        )
    }

    @After
    fun tearDown() {
        AppStorage.removeTvCacheListener(listener)
        AppStorage.closeGuideDatabaseForTests()
    }

    private fun repository(
        fetch: suspend (String, Map<String, String>) -> String,
        clock: () -> Long = { 5_000L },
    ) = EpgRepository(
        loader = null,
        xmltvParser = XmltvParser(),
        stalkerClient = StalkerClient(fetch = fetch),
        clock = clock,
    )

    private fun successFetch(): suspend (String, Map<String, String>) -> String = { url, _ ->
        when {
            url.contains("action=handshake") -> """{"js":{"token":"t","random":"r"}}"""
            url.contains("action=get_profile") -> """{"js":{"id":"42","status":"Active"}}"""
            url.contains("action=get_genres") -> """{"js":[]}"""
            url.contains("action=get_all_channels") ->
                """{"js":{"data":[{"id":"101","name":"News","number":"1","cmd":"ffrt http://localhost/ch/101","xmltv_id":"one.epg"}]}}"""
            url.contains("action=get_epg_info") ->
                """{"js":{"data":{"101":[{"name":"Evening News","time":"1730000000","time_to":"1730003600"}]}}}"""
            else -> throw IOException("unexpected URL $url")
        }
    }

    @Test
    fun successfulRefreshReplacesOldGuideAndBumpsRevisionOnce() {
        val oldStart = 1_700_000_000_000L
        AppStorage.setClockForTests { oldStart }
        AppStorage.savePrograms(SOURCE_ID, listOf(Program("one.epg", SOURCE_ID, "Old Show", start = oldStart, stop = oldStart + 3_600_000L)))
        epgEvents.clear()
        AppStorage.setClockForTests { 1_730_000_000_000L }
        val repo = repository(successFetch())
        val before = repo.guideRevision.value

        val result = runBlocking { repo.refresh(AppStorage.loadEpgSources().single()) }

        assertEquals(1, result.programCount)
        assertEquals(5_000L, result.lastRefresh)
        assertNull(result.lastError)
        val stored = AppStorage.loadPrograms(SOURCE_ID)
        assertEquals(1, stored.size)
        assertEquals("Evening News", stored.single().title)
        assertEquals("one.epg", stored.single().channelId)
        assertEquals(1_730_000_000_000L, stored.single().start)
        assertEquals(1_730_003_600_000L, stored.single().stop)
        assertTrue(AppStorage.loadGuideWindow("p1", oldStart, oldStart + 3_600_000L).isEmpty())
        assertEquals(1, epgEvents.size)
        assertEquals(listOf("p1"), epgEvents.single().toList())
        assertEquals(before + 1, repo.guideRevision.value)
        assertFalse(File(root, "programs/staging/$SOURCE_ID.jsonl").exists())
    }

    @Test
    fun failedRefreshKeepsOldProgramsLogosAndRevisionButRecordsLastError() {
        val oldStart = 1_700_000_000_000L
        AppStorage.setClockForTests { oldStart }
        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(
                Program("one.epg", SOURCE_ID, "Old One", start = oldStart, stop = oldStart + 3_600_000L),
                Program("one.epg", SOURCE_ID, "Old Two", start = oldStart + 3_600_000L, stop = oldStart + 7_200_000L),
            ),
        )
        AppStorage.saveEpgChannelLogos(SOURCE_ID, mapOf("one.epg" to "http://img.example/one.png"))
        AppStorage.updateEpgSourceError(SOURCE_ID, "previous error")
        epgEvents.clear()
        val repo = repository(fetch = { _, _ -> throw IOException("offline") })
        val before = repo.guideRevision.value

        val error = runCatching {
            runBlocking { repo.refresh(AppStorage.loadEpgSources().single()) }
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals("offline", error?.message)
        val stored = AppStorage.loadPrograms(SOURCE_ID)
        assertEquals(listOf("Old One", "Old Two"), stored.map { it.title })
        assertEquals(mapOf("one.epg" to "http://img.example/one.png"), AppStorage.loadEpgChannelLogos(SOURCE_ID))
        assertEquals(
            listOf("Old One", "Old Two"),
            AppStorage.loadGuideWindow("p1", oldStart, oldStart + 7_200_000L)["one.epg"]!!.map { it.title },
        )
        val source = AppStorage.loadEpgSources().single()
        assertEquals("offline", source.lastError)
        assertEquals(0L, source.lastRefresh)
        assertEquals(0, source.programCount)
        assertTrue(epgEvents.isEmpty())
        assertEquals(before, repo.guideRevision.value)
        assertFalse(File(root, "programs/staging/$SOURCE_ID.jsonl").exists())
    }

    @Test
    fun malformedBulkResponseAfterRowsFailsRefreshAndPreservesPreviousGuide() {
        val oldStart = 1_700_000_000_000L
        AppStorage.setClockForTests { oldStart }
        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(Program("one.epg", SOURCE_ID, "Keep Me", start = oldStart, stop = oldStart + 3_600_000L)),
        )
        val truncatedBulk = """{"js":{"data":{"101":[{"name":"First","time":"1730000000","time_to":"1730001800"},{"name":"Cut"""
        val fetch: suspend (String, Map<String, String>) -> String = { url, _ ->
            when {
                url.contains("action=handshake") -> """{"js":{"token":"t","random":"r"}}"""
                url.contains("action=get_profile") -> """{"js":{"id":"42","status":"Active"}}"""
                url.contains("action=get_genres") -> """{"js":[]}"""
                url.contains("action=get_all_channels") ->
                    """{"js":{"data":[{"id":"101","name":"News","number":"1","cmd":"ffrt http://localhost/ch/101","xmltv_id":"one.epg"}]}}"""
                url.contains("action=get_epg_info") -> truncatedBulk
                else -> throw IOException("unexpected URL $url")
            }
        }
        epgEvents.clear()
        val repo = repository(fetch)
        val before = repo.guideRevision.value

        val error = runCatching {
            runBlocking { repo.refresh(AppStorage.loadEpgSources().single()) }
        }.exceptionOrNull()

        assertTrue(error != null)
        assertEquals(listOf("Keep Me"), AppStorage.loadPrograms(SOURCE_ID).map { it.title })
        assertTrue(epgEvents.isEmpty())
        assertEquals(before, repo.guideRevision.value)
        assertFalse(File(root, "programs/staging/$SOURCE_ID.jsonl").exists())
        assertFalse(File(root, "programs/staging/$SOURCE_ID.idx").exists())
    }

    @Test
    fun refreshAllRefreshesEverySourceAndCountsPartialFailures() {
        AppStorage.savePlaylists(
            listOf(
                Playlist(
                    id = "p1",
                    name = "Portal 1",
                    url = "http://portal1.example",
                    kind = PlaylistKind.STALKER,
                    stalkerServer = "http://portal1.example",
                    stalkerMac = "00:1A:79:12:34:56",
                ),
                Playlist(
                    id = "p2",
                    name = "Portal 2",
                    url = "http://portal2.example",
                    kind = PlaylistKind.STALKER,
                    stalkerServer = "http://portal2.example",
                    stalkerMac = "00:1A:79:12:34:57",
                ),
            ),
        )
        AppStorage.saveEpgSources(
            listOf(
                EpgSource(
                    id = SOURCE_ID,
                    name = "Working guide",
                    url = "Portal 1",
                    playlistIds = listOf("p1"),
                    kind = EpgKind.STALKER,
                ),
                EpgSource(
                    id = "src-failing",
                    name = "Failing guide",
                    url = "Portal 2",
                    playlistIds = listOf("p2"),
                    kind = EpgKind.STALKER,
                ),
            ),
        )
        val okFetch = successFetch()
        val repo = repository(
            fetch = { url, headers ->
                if (url.startsWith("http://portal2.example")) throw IOException("portal2 offline")
                okFetch(url, headers)
            },
        )

        val result = runBlocking { repo.refreshAll() }

        assertEquals(1, result.refreshed)
        assertEquals(1, result.failures)
        assertEquals("portal2 offline", result.lastError)
        assertEquals(listOf("Evening News"), AppStorage.loadPrograms(SOURCE_ID).map { it.title })
    }

    private companion object {
        const val SOURCE_ID = "src-stalker"
    }
}
