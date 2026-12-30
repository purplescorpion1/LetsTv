package com.letstv.app.data.local

import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Program
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStorageStagingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var root: File
    private var testNow = 1_800_000_000_000L
    private val events = mutableListOf<String>()
    private val listener = object : AppStorage.TvCacheListener {
        override fun onPlaylistChanged(playlistId: String) {
            events += "playlist:$playlistId"
        }

        override fun onPlaylistDeleted(playlistId: String) {
            events += "deleted:$playlistId"
        }

        override fun onEpgChanged(playlistIds: Collection<String>) {
            events += "epg:${playlistIds.sorted().joinToString(",")}"
        }

        override fun onLibraryCleared() {
            events += "cleared"
        }
    }

    @Before
    fun setUp() {
        root = tempFolder.newFolder("storage")
        testNow = 1_800_000_000_000L
        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { testNow }
        AppStorage.addTvCacheListener(listener)
    }

    @After
    fun tearDown() {
        AppStorage.removeTvCacheListener(listener)
        AppStorage.closeGuideDatabaseForTests()
    }

    private fun program(channelId: String, start: Long, title: String) = Program(
        channelId = channelId,
        epgSourceId = "s1",
        title = title,
        start = start,
        stop = start + 3_600_000L,
    )

    private fun source(
        id: String = "s1",
        playlistIds: List<String> = listOf("p1"),
        lastRefresh: Long = 0L,
        programCount: Int = 0,
        lastError: String? = null,
    ) = EpgSource(
        id = id,
        name = "Guide",
        url = "http://epg.example/$id.xml",
        playlistIds = playlistIds,
        lastRefresh = lastRefresh,
        programCount = programCount,
        lastError = lastError,
    )

    @Test
    fun abortedRefreshLeavesCommittedProgramsLogosAndIndexUntouched() {
        val oldStart = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source(programCount = 2)))
        AppStorage.savePrograms("s1", listOf(program("c1", oldStart, "Old One"), program("c1", oldStart + 3_600_000L, "Old Two")))
        AppStorage.saveEpgChannelLogos("s1", mapOf("c1" to "http://img.example/old.png"))
        events.clear()

        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", oldStart, "Partial New")))
        AppStorage.abortProgramRefresh("s1")

        assertEquals(listOf("Old One", "Old Two"), AppStorage.loadPrograms("s1").map { it.title })
        assertEquals(mapOf("c1" to "http://img.example/old.png"), AppStorage.loadEpgChannelLogos("s1"))
        assertEquals(listOf("Old One", "Old Two"), AppStorage.loadGuideWindow("p1", oldStart, oldStart + 86_400_000L)["c1"]!!.map { it.title })
        assertTrue(events.isEmpty())
        assertFalse(File(root, "programs/staging/s1.jsonl").exists())
        assertFalse(File(root, "programs/staging/s1.idx").exists())
    }

    @Test
    fun commitPublishesProgramsIndexLogosAndSourceWithOneNotification() {
        val oldStart = 1_800_000_000_000L
        val newStart = 1_820_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", listOf(program("c1", oldStart, "Old")))
        AppStorage.saveEpgChannelLogos("s1", mapOf("c1" to "http://img.example/old.png"))
        events.clear()
        testNow = newStart

        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", newStart, "New One")))
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", newStart + 3_600_000L, "New Two")))
        val updatedSource = source(lastRefresh = 123L, programCount = 2)
        assertTrue(
            AppStorage.commitProgramRefresh(
                "s1",
                mapOf("c1" to "http://img.example/new.png"),
                updatedSource,
            ),
        )

        assertEquals(listOf("New One", "New Two"), AppStorage.loadPrograms("s1").map { it.title })
        assertEquals(mapOf("c1" to "http://img.example/new.png"), AppStorage.loadEpgChannelLogos("s1"))
        val window = AppStorage.loadGuideWindow("p1", newStart, newStart + 7_200_000L)["c1"].orEmpty()
        assertEquals(listOf("New One", "New Two"), window.map { it.title })
        assertTrue(AppStorage.loadGuideWindow("p1", oldStart, oldStart + 3_600_000L).isEmpty())
        val stored = AppStorage.loadEpgSources().single()
        assertEquals(123L, stored.lastRefresh)
        assertEquals(2, stored.programCount)
        assertEquals(null, stored.lastError)
        assertEquals(listOf("epg:p1"), events)
    }

    @Test
    fun commitAgainstDeletedSourcePublishesNothingAndKeepsOldData() {
        val oldStart = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", listOf(program("c1", oldStart, "Old")))
        events.clear()

        AppStorage.saveEpgSources(emptyList())
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", oldStart + 7_200_000L, "Should Not Publish")))
        assertFalse(AppStorage.commitProgramRefresh("s1", null, source(lastRefresh = 5L, programCount = 1)))

        assertEquals(listOf("Old"), AppStorage.loadPrograms("s1").map { it.title })
        assertTrue(AppStorage.loadEpgSources().isEmpty())
        assertTrue(events.isEmpty())
        assertFalse(File(root, "programs/staging/s1.jsonl").exists())
    }

    @Test
    fun beginningANewRefreshReplacesAnAbandonedStageWithoutTouchingCommittedData() {
        val start = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", listOf(program("c1", start, "Old")))
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", start, "Abandoned")))
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", start + 3_600_000L, "Replacement")))
        assertTrue(AppStorage.commitProgramRefresh("s1"))

        assertEquals(listOf("Replacement"), AppStorage.loadPrograms("s1").map { it.title })
        assertEquals(start + 3_600_000L, AppStorage.loadPrograms("s1").single().start)
    }

    @Test
    fun initForTestsRemovesStaleStagingRowsButKeepsCommittedGuide() {
        val start = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", listOf(program("c1", start, "Old")))
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", start, "Stale")))

        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { testNow }

        assertFalse(AppStorage.commitProgramRefresh("s1"))
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", start + 3_600_000L, "Fresh")))
        assertTrue(AppStorage.commitProgramRefresh("s1"))
        assertEquals(listOf("Fresh"), AppStorage.loadPrograms("s1").map { it.title })
    }

    @Test
    fun updateEpgSourceErrorPersistsWithoutNotifyingOrTouchingPrograms() {
        val start = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source(lastRefresh = 10L, programCount = 1)))
        AppStorage.savePrograms("s1", listOf(program("c1", start, "Old")))
        events.clear()

        AppStorage.updateEpgSourceError("s1", "network down")

        val stored = AppStorage.loadEpgSources().single()
        assertEquals("network down", stored.lastError)
        assertEquals(10L, stored.lastRefresh)
        assertEquals(listOf("Old"), AppStorage.loadPrograms("s1").map { it.title })
        assertTrue(events.isEmpty())
    }

    @Test
    fun loadGuideWindowChecksCancellationAndReturnsNothingAfterwards() {
        val start = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", List(20) { i -> program("c1", start + i * 3_600_000L, "Show $i") })

        assertThrows(CancellationException::class.java) {
            AppStorage.loadGuideWindow("p1", start, start + 86_400_000L, null) { false }
        }
        assertEquals(20, AppStorage.loadGuideWindow("p1", start, start + 86_400_000L)["c1"]!!.size)
    }

    @Test
    fun deleteProgramsDropsStageFilesToo() {
        val start = 1_800_000_000_000L
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms("s1", listOf(program("c1", start, "Old")))
        AppStorage.beginProgramRefresh("s1")
        AppStorage.appendProgramsBatch("s1", listOf(program("c1", start, "Staged")))

        AppStorage.deletePrograms("s1")

        assertTrue(AppStorage.loadPrograms("s1").isEmpty())
        assertFalse(File(root, "programs/staging/s1.jsonl").exists())
        assertFalse(File(root, "programs/staging/s1.idx").exists())
    }
}
