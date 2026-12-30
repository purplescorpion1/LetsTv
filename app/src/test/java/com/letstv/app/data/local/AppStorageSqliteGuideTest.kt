package com.letstv.app.data.local

import com.letstv.app.data.model.Channel
import com.letstv.app.data.model.EpgSource
import com.letstv.app.data.model.Playlist
import com.letstv.app.data.model.Program
import java.io.File
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStorageSqliteGuideTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var root: File
    private var now = NOW

    @Before
    fun setUp() {
        root = tempFolder.newFolder("storage")
        now = NOW
        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { now }
    }

    @After
    fun tearDown() {
        AppStorage.closeGuideDatabaseForTests()
    }

    private fun program(
        channelId: String,
        start: Long,
        title: String,
        durationMs: Long = HOUR,
        sourceId: String = SOURCE_ID,
    ) = Program(
        channelId = channelId,
        epgSourceId = sourceId,
        title = title,
        start = start,
        stop = start + durationMs,
    )

    private fun source(id: String = SOURCE_ID, playlistIds: List<String> = listOf("p1")) = EpgSource(
        id = id,
        name = "Guide",
        url = "http://epg.example/$id.xml",
        playlistIds = playlistIds,
    )

    @Test
    fun retentionKeepsTwoDaysPastAndSevenDaysAhead() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(
                program("c1", now - 2 * DAY - HOUR, "Too Old"),
                program("c1", now - 2 * DAY + HOUR, "Just In Past"),
                program("c1", now - 3 * DAY, "Spans Past Edge", durationMs = 2 * DAY),
                program("c1", now, "Now"),
                program("c1", now + 7 * DAY - HOUR, "Near Future Edge"),
                program("c1", now + 7 * DAY, "Too Far Future"),
            ),
        )

        assertEquals(
            listOf("Spans Past Edge", "Just In Past", "Now", "Near Future Edge"),
            AppStorage.loadPrograms(SOURCE_ID).map { it.title },
        )
        assertEquals(4, AppStorage.storedProgramCount(SOURCE_ID))
        assertFalse(AppStorage.hasPrograms("missing"))
    }

    @Test
    fun restartPrunesRowsThatFellOutOfTheRollingWindow() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(
                program("c1", now - DAY, "Ages Out"),
                program("c1", now + 6 * DAY, "Still Ahead"),
            ),
        )

        now += 3 * DAY
        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { now }

        assertEquals(
            listOf("Still Ahead"),
            AppStorage.loadPrograms(SOURCE_ID).map { it.title },
        )
        assertEquals(1, AppStorage.storedProgramCount(SOURCE_ID))
        assertTrue(File(root, "programs/guide.db").exists())
    }

    @Test
    fun legacyJsonlFilesMigrateIntoDatabaseWithinWindowAndAreRemoved() {
        val programsDir = File(root, "programs")
        programsDir.mkdirs()
        val legacy = File(programsDir, "$SOURCE_ID.jsonl")
        legacy.writeText(
            listOf(
                program("c1", now - 3 * DAY, "Legacy Old"),
                program("c1", now - DAY, "Legacy Keep Past"),
                program("c1", now + DAY, "Legacy Keep Future"),
                program("c1", now + 8 * DAY, "Legacy Too Far"),
            ).joinToString("\n") { JsonCodec.programToJson(it).toString() } + "\n",
        )
        val legacyIndex = File(programsDir, "$SOURCE_ID.idx")
        legacyIndex.writeBytes(byteArrayOf(1, 2, 3))
        val legacyStaging = File(programsDir, "staging/$SOURCE_ID.jsonl")
        legacyStaging.parentFile?.mkdirs()
        legacyStaging.writeText("stale")

        assertEquals(
            listOf("Legacy Keep Past", "Legacy Keep Future"),
            AppStorage.loadPrograms(SOURCE_ID).map { it.title },
        )
        assertTrue(File(root, "programs/guide.db").exists())
        assertFalse(legacy.exists())
        assertFalse(legacyIndex.exists())
        assertFalse(legacyStaging.parentFile!!.exists())
    }

    @Test
    fun windowQueryFiltersChannelsAcrossChunkBoundariesAndSorts() {
        AppStorage.saveEpgSources(listOf(source()))
        val channels = (0 until 450).map { "ch$it" }
        AppStorage.savePrograms(
            SOURCE_ID,
            channels.map { ch ->
                program(ch, now, "On $ch")
            } + listOf(
                program("ch449", now + HOUR, "Later ch449"),
                program("ch0", now - HOUR, "Earlier ch0"),
            ),
        )

        val wanted = setOf("ch0", "ch399", "ch400", "ch449")
        val window = AppStorage.loadGuideWindow("p1", now - 2 * HOUR, now + 2 * HOUR, wanted)

        assertEquals(wanted, window.keys)
        assertEquals(listOf("Earlier ch0", "On ch0"), window.getValue("ch0").map { it.title })
        assertEquals(listOf("On ch399"), window.getValue("ch399").map { it.title })
        assertEquals(listOf("On ch400"), window.getValue("ch400").map { it.title })
        assertEquals(listOf("On ch449", "Later ch449"), window.getValue("ch449").map { it.title })
        assertTrue(AppStorage.loadGuideWindow("p1", now, now + HOUR, emptySet()).isEmpty())
    }

    @Test
    fun deletingSourceRemovesCommittedRowsAndStamp() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(SOURCE_ID, listOf(program("c1", now, "Show")))

        val stampBefore = AppStorage.programsStoreStamp(SOURCE_ID)
        assertTrue(stampBefore.first > 0L)

        AppStorage.deletePrograms(SOURCE_ID)

        assertTrue(AppStorage.loadPrograms(SOURCE_ID).isEmpty())
        assertFalse(AppStorage.hasPrograms(SOURCE_ID))
        assertEquals(0L to 0L, AppStorage.programsStoreStamp(SOURCE_ID))
    }

    @Test
    fun v1DatabaseUpgradesToDedupedSchemaAndCompacts() {
        createV1Database()

        val loaded = AppStorage.loadPrograms(SOURCE_ID)

        assertEquals(listOf("Keep One", "Keep Other", "Keep Two"), loaded.map { it.title })
        assertEquals(setOf("c1", "c2"), loaded.map { it.channelId }.toSet())
        assertEquals(3, AppStorage.storedProgramCount(SOURCE_ID))
        assertEquals(3L, dbLong("SELECT COUNT(*) FROM programs"))
        assertEquals(2L, dbLong("SELECT COUNT(*) FROM guide_channels WHERE source_key = 1"))
        assertEquals(0L, dbLong("SELECT COUNT(*) FROM sqlite_master WHERE name = 'programs_staging'"))
        assertEquals(2L, dbLong("PRAGMA user_version"))
        assertEquals(1L, dbLong("PRAGMA auto_vacuum"))
        assertEquals(0L, dbLong("PRAGMA freelist_count"))
    }

    @Test
    fun repeatedRefreshReclaimsOldGenerationWithoutGrowingTheDatabase() {
        AppStorage.saveEpgSources(listOf(source()))
        fun rows(tag: String) = (0 until 3000).map { i ->
            Program(
                channelId = "ch${i % 30}",
                epgSourceId = SOURCE_ID,
                title = "Show $tag $i",
                description = "Description $tag $i ${"x".repeat(64)}",
                category = "News",
                icon = "http://img.example/$i.png",
                start = now + (i % 60) * 60_000L,
                stop = now + (i % 60) * 60_000L + HOUR,
            )
        }

        AppStorage.savePrograms(SOURCE_ID, rows("A"))
        val firstPages = dbLong("PRAGMA page_count")
        assertEquals(0L, dbLong("PRAGMA freelist_count"))
        assertEquals(1L, dbLong("PRAGMA auto_vacuum"))

        repeat(10) { round ->
            AppStorage.savePrograms(SOURCE_ID, rows("B$round"))
            val pages = dbLong("PRAGMA page_count")
            val freelist = dbLong("PRAGMA freelist_count")
            assertEquals("round $round freelist", 0L, freelist)
            assertTrue(
                "round $round pages=$pages first=$firstPages ratio=${pages.toDouble() / firstPages}",
                pages <= firstPages + 20,
            )
            assertEquals(3000, AppStorage.storedProgramCount(SOURCE_ID))
            assertEquals(3000L, dbLong("SELECT COUNT(*) FROM programs"))
        }
    }

    @Test
    fun abandonedStageGenerationIsRemovedOnRestart() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(SOURCE_ID, listOf(program("c1", now, "Committed")))
        AppStorage.beginProgramRefresh(SOURCE_ID)
        AppStorage.appendProgramsBatch(SOURCE_ID, listOf(program("c1", now + HOUR, "Abandoned")))
        assertEquals(2L, dbLong("SELECT COUNT(*) FROM programs"))

        AppStorage.closeGuideDatabaseForTests()
        AppStorage.initForTests(root, ::JdbcGuideSql)
        AppStorage.setClockForTests { now }

        assertEquals(listOf("Committed"), AppStorage.loadPrograms(SOURCE_ID).map { it.title })
        assertEquals(1, AppStorage.storedProgramCount(SOURCE_ID))
        assertEquals(1L, dbLong("SELECT COUNT(*) FROM programs"))
        assertEquals(0L, dbLong("PRAGMA freelist_count"))
    }

    @Test
    fun abortedStageDropsItsRowsAndReclaimsPages() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(SOURCE_ID, listOf(program("c1", now, "Committed")))
        AppStorage.beginProgramRefresh(SOURCE_ID)
        AppStorage.appendProgramsBatch(SOURCE_ID, listOf(program("c1", now + HOUR, "Staged")))
        assertEquals(2L, dbLong("SELECT COUNT(*) FROM programs"))

        AppStorage.abortProgramRefresh(SOURCE_ID)

        assertEquals(listOf("Committed"), AppStorage.loadPrograms(SOURCE_ID).map { it.title })
        assertEquals(1L, dbLong("SELECT COUNT(*) FROM programs"))
        assertEquals(0L, dbLong("PRAGMA freelist_count"))
    }

    @Test
    fun refreshPrunesOrphanedGuideChannels() {
        AppStorage.saveEpgSources(listOf(source()))
        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(
                program("c1", now, "Show 1"),
                program("c2", now, "Show 2"),
                program("c3", now, "Show 3"),
            ),
        )
        assertEquals(3L, dbLong("SELECT COUNT(*) FROM guide_channels"))
        assertEquals(0L, dbLong("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name='idx_programs_source_gen_start'"))

        AppStorage.savePrograms(
            SOURCE_ID,
            listOf(
                program("c2", now, "Updated 2"),
                program("c4", now, "Added 4"),
            ),
        )
        assertEquals(2L, dbLong("SELECT COUNT(*) FROM guide_channels"))
        assertEquals(0L, dbLong("PRAGMA freelist_count"))
    }

    @Test
    fun channelCacheReflectsSavesFavoritesAndDeletions() {
        val playlist = Playlist(id = "p1", name = "Test", url = "http://example.test/m3u")
        AppStorage.savePlaylists(listOf(playlist))
        val ch1 = Channel(id = "ch1", playlistId = "p1", name = "One", url = "http://example.test/1")
        val ch2 = Channel(id = "ch2", playlistId = "p1", name = "Two", url = "http://example.test/2")

        AppStorage.saveChannels("p1", listOf(ch1, ch2))
        assertEquals(listOf("One", "Two"), AppStorage.loadChannels("p1").map { it.name })
        assertFalse(AppStorage.loadChannels("p1").first().favorite)

        AppStorage.setFavorite("p1", "ch1", true)
        assertTrue(AppStorage.loadChannels("p1").first().favorite)

        AppStorage.deletePlaylist("p1")
        assertTrue(AppStorage.loadChannels("p1").isEmpty())
    }

    private fun createV1Database() {
        val file = guideDbFile()
        file.parentFile?.mkdirs()
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "CREATE TABLE guide_meta (" +
                        "source_id TEXT PRIMARY KEY NOT NULL, revision INTEGER NOT NULL, " +
                        "updated_at INTEGER NOT NULL, program_count INTEGER NOT NULL)",
                )
                val programTable =
                    "CREATE TABLE %s (source_id TEXT NOT NULL, channel_id TEXT NOT NULL, " +
                        "title TEXT NOT NULL, description TEXT, category TEXT, icon TEXT, " +
                        "start_ms INTEGER NOT NULL, stop_ms INTEGER NOT NULL)"
                statement.executeUpdate(programTable.format("programs"))
                statement.executeUpdate(programTable.format("programs_staging"))
                statement.executeUpdate(
                    "CREATE INDEX idx_programs_source_start ON programs(source_id, start_ms, stop_ms)",
                )
                statement.executeUpdate(
                    "INSERT INTO guide_meta (source_id, revision, updated_at, program_count) " +
                        "VALUES ('$SOURCE_ID', 3, 777, 4)",
                )
                statement.executeUpdate("PRAGMA user_version = 1")
                val insert =
                    "INSERT INTO programs (source_id, channel_id, title, description, category, " +
                        "icon, start_ms, stop_ms) VALUES (?, ?, ?, NULL, NULL, NULL, ?, ?)"
                connection.prepareStatement(insert).use { prepared ->
                    fun add(channel: String, title: String, start: Long, stop: Long) {
                        prepared.setString(1, SOURCE_ID)
                        prepared.setString(2, channel)
                        prepared.setString(3, title)
                        prepared.setLong(4, start)
                        prepared.setLong(5, stop)
                        prepared.executeUpdate()
                    }
                    add("c1", "Keep One", now - HOUR, now + HOUR)
                    add("c1", "Keep Two", now + HOUR, now + 2 * HOUR)
                    add("c2", "Keep Other", now, now + HOUR)
                    add("c1", "Old Row", now - 3 * DAY, now - 3 * DAY + HOUR)
                }
            }
        }
    }

    private fun guideDbFile(): File = File(root, "programs/guide.db")

    private fun dbLong(sql: String): Long {
        Class.forName("org.sqlite.JDBC")
        return DriverManager.getConnection("jdbc:sqlite:${guideDbFile().absolutePath}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    if (result.next()) result.getLong(1) else 0L
                }
            }
        }
    }

    private companion object {
        const val SOURCE_ID = "s1"
        const val NOW = 1_800_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
    }
}
