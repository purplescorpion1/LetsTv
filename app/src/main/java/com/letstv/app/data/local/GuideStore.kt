package com.letstv.app.data.local

import com.letstv.app.data.model.Program
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException

/**
 * SQLite-backed programme store with a rolling retention window: from 2 days in the past through
 * 7 days in the future (relative to the clock at refresh/startup).
 *
 * Refresh rows are written into the same `programs` table under a fresh generation number. Readers
 * only see rows whose generation matches `guide_meta.committed_gen`, so a refresh can stream
 * batches without blocking or touching the published guide. Commit flips `committed_gen` in one
 * small transaction (no row copy) and then drops the previous generation. Abandoned generations
 * are invisible and get removed on the next refresh/startup/prune.
 *
 * Storage layout (schema v2):
 *   guide_meta(source_id, source_key, revision, updated_at, program_count, committed_gen)
 *   guide_channels(channel_key, source_key, channel_id)   — channel ids stored once, not per row
 *   programs(source_key, gen, channel_key, title, description, category, icon, start_ms, stop_ms)
 *
 * All public methods are synchronized because [AppStorage] funnels calls through this one object.
 */
internal class GuideStore(
    private val sql: GuideSql,
    private val legacyProgramsDir: File,
    private val clock: () -> Long,
) : Closeable {

    private data class Meta(
        val sourceId: String,
        val sourceKey: Long,
        val revision: Long,
        val updatedAt: Long,
        val programCount: Int,
        val committedGen: Long,
    )

    internal data class CommitOutcome(
        val programCount: Int,
        val changed: Boolean,
    )

    private class LongArrayList(initialCapacity: Int = 64) {
        var data = LongArray(initialCapacity)
            private set
        var size = 0
            private set

        fun add(value: Long) {
            if (size == data.size) {
                data = data.copyOf((data.size * 2).coerceAtLeast(16))
            }
            data[size++] = value
        }
    }

    private class ActiveStage(
        val stageGen: Long,
        val rowIds: LongArrayList,
        val channelKeys: LongArrayList,
        val startTimes: LongArrayList,
        val contentHashes: LongArrayList,
    ) {
        val matched = BooleanArray(rowIds.size)
        var insertedCount = 0

        fun matchOrConsume(channelKey: Long, startMs: Long, hash: Long): Boolean {
            val n = rowIds.size
            if (n == 0) return false
            var lo = 0
            var hi = n - 1
            var found = -1
            val chData = channelKeys.data
            val stData = startTimes.data
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmpCh = chData[mid].compareTo(channelKey)
                val cmp = if (cmpCh != 0) cmpCh else stData[mid].compareTo(startMs)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> {
                        found = mid
                        break
                    }
                }
            }
            if (found < 0) return false
            var idx = found
            while (idx > 0 && chData[idx - 1] == channelKey && stData[idx - 1] == startMs) idx--
            val hashData = contentHashes.data
            while (idx < n && chData[idx] == channelKey && stData[idx] == startMs) {
                if (!matched[idx] && hashData[idx] == hash) {
                    matched[idx] = true
                    return true
                }
                idx++
            }
            return false
        }

        fun unmatchedRowIds(): LongArrayList {
            val out = LongArrayList(minOf(rowIds.size, 256).coerceAtLeast(16))
            val ids = rowIds.data
            for (i in 0 until rowIds.size) {
                if (!matched[i]) out.add(ids[i])
            }
            return out
        }
    }

    private val activeStages = HashMap<String, ActiveStage>()
    private val channelKeyCache = HashMap<Long, HashMap<String, Long>>()
    private var schemaReady = false
    private var initialized = false

    /**
     * Opens the database and ensures schema/migrations/abandoned-stage cleanup are done.
     * Passing [pruneRetention] = false defers the full-table retention scan to a background pass
     * after UI startup so cold launch never stalls behind SQLite pruning.
     */
    @Synchronized
    fun ensureReady(pruneRetention: Boolean = true) {
        if (pruneRetention) {
            ensureInitialized()
        } else {
            ensureSchemaReady()
        }
    }

    /** Runs retention pruning and WAL reclamation if startup deferred it. */
    @Synchronized
    fun pruneExpiredIfNeeded() {
        if (initialized) return
        ensureInitialized()
    }

    @Synchronized
    private fun ensureSchemaReady() {
        if (schemaReady) return
        configureConnection()
        var changed = upgradeSchemaIfNeeded()
        File(legacyProgramsDir, "staging").deleteRecursively()
        if (migrateLegacyJsonl()) changed = true
        if (ensureContentHashColumn()) changed = true
        if (dropLegacyRedundantIndex()) changed = true
        if (cleanupAbandonedGenerations()) changed = true
        if (changed) reclaimFreePages()
        schemaReady = true
    }

    @Synchronized
    private fun ensureInitialized() {
        if (initialized) return
        ensureSchemaReady()
        if (pruneOutsideRetention()) reclaimFreePages()
        initialized = true
    }

    private fun configureConnection() {
        // WAL lets the UI keep reading the committed generation while a refresh streams into a
        // staging generation. NORMAL avoids an fsync on every parse batch; the staging generation
        // is disposable if the process dies before commit.
        sql.pragma("PRAGMA journal_mode=WAL")
        sql.pragma("PRAGMA synchronous=NORMAL")
        sql.pragma("PRAGMA temp_store=FILE")
        sql.pragma("PRAGMA cache_size=-16384")
        sql.pragma("PRAGMA busy_timeout=5000")
    }

    private fun queryUserVersion(): Int {
        var version = 0
        sql.query("PRAGMA user_version") { row -> version = row.long(0).toInt() }
        return version
    }

    /** Returns true when the database was created, upgraded or compacted. */
    private fun upgradeSchemaIfNeeded(): Boolean {
        val version = queryUserVersion()
        if (version >= SCHEMA_VERSION) {
            // A crash between the schema transaction and VACUUM leaves a valid v2 database with
            // auto-vacuum still disabled; finish that one-time compaction here.
            var mode = -1
            sql.query("PRAGMA auto_vacuum") { row -> mode = row.long(0).toInt() }
            if (mode != AUTO_VACUUM_FULL) {
                ensureFullAutoVacuum()
                return true
            }
            return false
        }
        val hasV1Programs = if (version == 0) tableExists("programs") && !columnExists("programs", "source_key") else false
        if (version == 1 || hasV1Programs) {
            migrateV1ToV2()
            ensureFullAutoVacuum()
            return true
        }
        // Fresh database: enable FULL auto-vacuum before any table exists so deletes truncate
        // the file during commit instead of leaving freed pages behind.
        sql.pragma("PRAGMA auto_vacuum=FULL")
        sql.exec("VACUUM")
        createV2Schema()
        sql.pragma("PRAGMA user_version=$SCHEMA_VERSION")
        return true
    }

    private fun createV2Schema() {
        sql.transaction { tx ->
            tx.exec(
                """
                CREATE TABLE IF NOT EXISTS guide_meta (
                    source_id TEXT PRIMARY KEY NOT NULL,
                    source_key INTEGER UNIQUE NOT NULL,
                    revision INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    program_count INTEGER NOT NULL,
                    committed_gen INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            tx.exec(
                """
                CREATE TABLE IF NOT EXISTS guide_channels (
                    channel_key INTEGER PRIMARY KEY,
                    source_key INTEGER NOT NULL,
                    channel_id TEXT NOT NULL,
                    UNIQUE(source_key, channel_id)
                )
                """.trimIndent(),
            )
            tx.exec(
                """
                CREATE TABLE IF NOT EXISTS programs (
                    source_key INTEGER NOT NULL,
                    gen INTEGER NOT NULL,
                    channel_key INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    description TEXT,
                    category TEXT,
                    icon TEXT,
                    start_ms INTEGER NOT NULL,
                    stop_ms INTEGER NOT NULL,
                    content_hash INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            tx.exec(
                "CREATE INDEX IF NOT EXISTS idx_programs_source_gen_channel_start " +
                    "ON programs(source_key, gen, channel_key, start_ms)",
            )
        }
    }

    /**
     * Upgrades the first SQLite layout (text source/channel ids repeated per row plus a separate
     * staging table that doubled disk usage) without dropping the stored guide.
     */
    private fun migrateV1ToV2() {
        sql.transaction { tx ->
            tx.exec("DROP TABLE IF EXISTS guide_meta_v2")
            tx.exec("DROP TABLE IF EXISTS guide_channels_v2")
            tx.exec("DROP TABLE IF EXISTS programs_v2")
            tx.exec(
                """
                CREATE TABLE guide_meta_v2 (
                    source_id TEXT PRIMARY KEY NOT NULL,
                    source_key INTEGER UNIQUE NOT NULL,
                    revision INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    program_count INTEGER NOT NULL,
                    committed_gen INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            tx.exec(
                """
                INSERT INTO guide_meta_v2
                    (source_id, source_key, revision, updated_at, program_count, committed_gen)
                SELECT source_id, rowid, revision, updated_at, program_count, 1 FROM guide_meta
                """.trimIndent(),
            )
            tx.exec(
                """
                CREATE TABLE guide_channels_v2 (
                    channel_key INTEGER PRIMARY KEY,
                    source_key INTEGER NOT NULL,
                    channel_id TEXT NOT NULL,
                    UNIQUE(source_key, channel_id)
                )
                """.trimIndent(),
            )
            tx.exec(
                """
                INSERT INTO guide_channels_v2 (source_key, channel_id)
                SELECT DISTINCT m.source_key, p.channel_id
                FROM programs p
                JOIN guide_meta_v2 m ON m.source_id = p.source_id
                """.trimIndent(),
            )
            tx.exec(
                """
                CREATE TABLE programs_v2 (
                    source_key INTEGER NOT NULL,
                    gen INTEGER NOT NULL,
                    channel_key INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    description TEXT,
                    category TEXT,
                    icon TEXT,
                    start_ms INTEGER NOT NULL,
                    stop_ms INTEGER NOT NULL,
                    content_hash INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            tx.exec(
                """
                INSERT INTO programs_v2
                    (source_key, gen, channel_key, title, description, category, icon, start_ms, stop_ms, content_hash)
                SELECT m.source_key, 1, c.channel_key, p.title, p.description, p.category, p.icon,
                       p.start_ms, p.stop_ms, 0
                FROM programs p
                JOIN guide_meta_v2 m ON m.source_id = p.source_id
                JOIN guide_channels_v2 c
                  ON c.source_key = m.source_key AND c.channel_id = p.channel_id
                """.trimIndent(),
            )
            tx.exec("DROP TABLE IF EXISTS programs_staging")
            tx.exec("DROP TABLE programs")
            tx.exec("DROP TABLE guide_meta")
            tx.exec("ALTER TABLE guide_meta_v2 RENAME TO guide_meta")
            tx.exec("ALTER TABLE guide_channels_v2 RENAME TO guide_channels")
            tx.exec("ALTER TABLE programs_v2 RENAME TO programs")
            tx.exec(
                "CREATE INDEX IF NOT EXISTS idx_programs_source_gen_channel_start " +
                    "ON programs(source_key, gen, channel_key, start_ms)",
            )
            tx.pragma("PRAGMA user_version=$SCHEMA_VERSION")
        }
    }

    private fun ensureFullAutoVacuum() {
        var mode = -1
        sql.query("PRAGMA auto_vacuum") { row -> mode = row.long(0).toInt() }
        if (mode == AUTO_VACUUM_FULL) return
        // Converts the file to full auto-vacuum and compacts the free pages left behind by the
        // old staging table/copy-on-commit layout. Commit-time truncation then keeps disk usage
        // at one generation without a manual per-page vacuum loop.
        sql.pragma("PRAGMA auto_vacuum=FULL")
        try {
            sql.pragma("PRAGMA wal_checkpoint(TRUNCATE)")
        } catch (_: Exception) {
            // VACUUM below also rebuilds the file; checkpoint retries later.
        }
        sql.exec("VACUUM")
    }

    private fun ensureContentHashColumn(): Boolean {
        if (columnExists("programs", "content_hash")) return false
        sql.exec("ALTER TABLE programs ADD COLUMN content_hash INTEGER NOT NULL DEFAULT 0")
        return true
    }

    private fun dropLegacyRedundantIndex(): Boolean {
        var found = false
        sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = 'idx_programs_source_gen_start' LIMIT 1",
        ) { found = true }
        if (!found) return false
        sql.exec("DROP INDEX IF EXISTS idx_programs_source_gen_start")
        return true
    }

    /**
     * Drops rows whose generation is not the published generation of their source: an abandoned
     * refresh stage left behind by a process kill or an older layout. Readers already ignore them;
     * removing them keeps disk usage at one generation.
     */
    private fun cleanupAbandonedGenerations(): Boolean {
        val metas = ArrayList<LongArray>()
        sql.query("SELECT source_key, committed_gen FROM guide_meta") { row ->
            metas.add(longArrayOf(row.long(0), row.long(1)))
        }
        var hasOrphans = false
        metas.forEach { meta ->
            if (hasOrphans) return@forEach
            // Two indexed range probes: a clean database answers each from the B-tree edge.
            sql.query(
                "SELECT 1 FROM programs WHERE source_key = ? AND gen > ? LIMIT 1",
                listOf(meta[0], meta[1]),
            ) { hasOrphans = true }
            if (!hasOrphans) {
                sql.query(
                    "SELECT 1 FROM programs WHERE source_key = ? AND gen < ? LIMIT 1",
                    listOf(meta[0], meta[1]),
                ) { hasOrphans = true }
            }
        }
        if (!hasOrphans) return false
        sql.transaction { tx ->
            metas.forEach { meta ->
                tx.exec(
                    "DELETE FROM programs WHERE source_key = ? AND gen != ?",
                    listOf(meta[0], meta[1]),
                )
            }
            tx.exec(
                "DELETE FROM programs WHERE source_key NOT IN " +
                    "(SELECT source_key FROM guide_meta)",
            )
        }
        return true
    }

    private fun tableExists(name: String): Boolean {
        var found = false
        sql.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            listOf(name),
        ) { found = true }
        return found
    }

    private fun columnExists(table: String, column: String): Boolean {
        var found = false
        sql.query("PRAGMA table_info($table)") { row ->
            if (row.string(1).equals(column, ignoreCase = true)) found = true
        }
        return found
    }

    /**
     * Old builds wrote one `programs/<sourceId>.jsonl` and `.idx` per source. Import each file
     * within the retention window and delete the legacy pair only after its transaction commits.
     */
    private fun migrateLegacyJsonl(): Boolean {
        val files = legacyProgramsDir.listFiles { file ->
            file.isFile && file.name.endsWith(".jsonl")
        }.orEmpty()
        if (files.isEmpty()) return false
        val now = clock()
        var changed = false
        files.forEach { file ->
            val sourceId = file.name.removeSuffix(".jsonl")
            if (sourceId.isBlank()) return@forEach
            val migrated = runCatching {
                var kept = 0
                sql.transaction { tx ->
                    val meta = ensureMeta(sourceId)
                    val newGen = meta.committedGen + 1
                    tx.exec("DELETE FROM programs WHERE source_key = ?", listOf(meta.sourceKey))
                    tx.prepare(INSERT_PROGRAMS_SQL).use { statement ->
                        file.bufferedReader(Charsets.UTF_8).use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isBlank()) continue
                                // Cheap raw timestamp check skips JSON parsing for lines that
                                // cannot fall inside the 2-day-past / 7-day-ahead window.
                                val bounds = legacyLineBounds(line)
                                if (bounds != null && !overlapsRetention(bounds[0], bounds[1], now)) continue
                                val program = runCatching {
                                    JsonCodec.programFromJson(JSONObject(line))
                                }.getOrNull() ?: continue
                                if (!overlapsRetention(program.start, program.stop, now)) continue
                                val channelKey = channelKey(tx, meta.sourceKey, program.channelId)
                                bindProgram(statement, meta.sourceKey, newGen, channelKey, program)
                                statement.execute()
                                kept++
                            }
                        }
                    }
                    tx.exec(
                        "UPDATE guide_meta SET revision = ?, updated_at = ?, program_count = ?, " +
                            "committed_gen = ? WHERE source_id = ?",
                        listOf(meta.revision + 1, now, kept, newGen, sourceId),
                    )
                }
                kept
            }.isSuccess
            if (migrated) {
                changed = true
                file.delete()
                File(legacyProgramsDir, "$sourceId.idx").delete()
            }
        }
        legacyProgramsDir.listFiles { file ->
            file.isFile && file.name.endsWith(".idx") &&
                !File(legacyProgramsDir, file.name.removeSuffix(".idx") + ".jsonl").exists()
        }?.forEach { it.delete() }
        return changed
    }

    private fun legacyLineBounds(line: String): LongArray? {
        // JsonCodec.programToJson emits `,"start":<ms>,"stop":<ms>,` in fixed order. Escaped text
        // inside a JSON string has a backslash before its quote, so it cannot match these markers.
        val start = jsonLongField(line, ",\"start\":") ?: return null
        val stop = jsonLongField(line, ",\"stop\":") ?: return null
        return longArrayOf(start, stop)
    }

    private fun jsonLongField(line: String, marker: String): Long? {
        var index = line.indexOf(marker)
        if (index < 0) return null
        index += marker.length
        while (index < line.length && line[index] == ' ') index++
        val begin = index
        if (index < line.length && (line[index] == '-' || line[index] == '+')) index++
        val digits = index
        while (index < line.length && line[index] in '0'..'9') index++
        if (index == digits) return null
        return line.substring(begin, index).toLongOrNull()
    }

    private fun pruneOutsideRetention(): Boolean {
        val now = clock()
        val pastStart = now - GUIDE_RETENTION_PAST_MS
        val futureEnd = now + GUIDE_RETENTION_FUTURE_MS
        val affected = ArrayList<String>()
        sql.query(
            "SELECT DISTINCT m.source_id FROM programs p " +
                "JOIN guide_meta m ON m.source_key = p.source_key " +
                "WHERE p.stop_ms <= ? OR p.start_ms >= ?",
            listOf(pastStart, futureEnd),
        ) { row -> affected.add(row.string(0)) }
        if (affected.isEmpty()) return false
        var committedChanged = false
        sql.transaction { tx ->
            tx.exec("DELETE FROM programs WHERE stop_ms <= ? OR start_ms >= ?", listOf(pastStart, futureEnd))
            affected.forEach { sourceId ->
                val meta = queryMeta(tx, sourceId) ?: return@forEach
                tx.exec(
                    "DELETE FROM guide_channels WHERE source_key = ? " +
                        "AND channel_key NOT IN (SELECT DISTINCT channel_key FROM programs WHERE source_key = ? AND gen = ?)",
                    listOf(meta.sourceKey, meta.sourceKey, meta.committedGen),
                )
                channelKeyCache.remove(meta.sourceKey)
                val count = queryLong(
                    tx,
                    "SELECT COUNT(*) FROM programs WHERE source_key = ? AND gen = ?",
                    listOf(meta.sourceKey, meta.committedGen),
                ).toInt()
                if (count != meta.programCount) {
                    committedChanged = true
                    // Trimming expired past rows does not mutate valid upcoming listings, so keep
                    // revision/updated_at steady and let TvGuideCache reuse its warm disk file.
                    tx.exec(
                        "UPDATE guide_meta SET program_count = ? WHERE source_id = ?",
                        listOf(count, sourceId),
                    )
                }
            }
        }
        return committedChanged
    }

    @Synchronized
    fun beginStage(sourceId: String) {
        ensureInitialized()
        val meta = ensureMeta(sourceId)
        val stageGen = meta.committedGen + 1
        // Drop any abandoned stage generation or previous uncleaned rows before indexing live rows.
        sql.transaction { tx ->
            tx.exec(
                "DELETE FROM programs WHERE source_key = ? AND gen != ?",
                listOf(meta.sourceKey, meta.committedGen),
            )
        }
        preloadChannelKeys(meta.sourceKey)
        val rowIds = LongArrayList()
        val channelKeys = LongArrayList()
        val startTimes = LongArrayList()
        val contentHashes = LongArrayList()
        sql.query(
            "SELECT rowid, channel_key, start_ms, content_hash FROM programs " +
                "WHERE source_key = ? AND gen = ? ORDER BY channel_key ASC, start_ms ASC",
            listOf(meta.sourceKey, meta.committedGen),
        ) { row ->
            rowIds.add(row.long(0))
            channelKeys.add(row.long(1))
            startTimes.add(row.long(2))
            contentHashes.add(row.long(3))
        }
        activeStages[sourceId] = ActiveStage(
            stageGen = stageGen,
            rowIds = rowIds,
            channelKeys = channelKeys,
            startTimes = startTimes,
            contentHashes = contentHashes,
        )
    }

    @Synchronized
    fun appendStage(sourceId: String, programs: List<Program>) {
        ensureInitialized()
        val stage = activeStages[sourceId] ?: run {
            beginStage(sourceId)
            activeStages[sourceId] ?: return
        }
        val meta = ensureMeta(sourceId)
        val now = clock()
        sql.transaction { tx ->
            val cache = preloadChannelKeysIfMissing(tx, meta.sourceKey)
            val missing = LinkedHashSet<String>()
            val filtered = ArrayList<Program>(programs.size)
            programs.forEach { program ->
                if (overlapsRetention(program.start, program.stop, now)) {
                    filtered.add(program)
                    if (program.channelId !in cache) missing.add(program.channelId)
                }
            }
            if (filtered.isEmpty()) return@transaction
            val pendingToInsert = ArrayList<Pair<Long, Program>>()
            filtered.forEach { program ->
                val existingKey = cache[program.channelId]
                if (existingKey != null &&
                    stage.matchOrConsume(existingKey, program.start, programContentHash(program))
                ) {
                    return@forEach
                }
                pendingToInsert.add((existingKey ?: -1L) to program)
            }
            if (pendingToInsert.isEmpty()) return@transaction
            if (missing.isNotEmpty()) {
                val neededMissing = LinkedHashSet<String>()
                pendingToInsert.forEach { (key, program) ->
                    if (key < 0L) neededMissing.add(program.channelId)
                }
                if (neededMissing.isNotEmpty()) {
                    resolveMissingChannelKeys(tx, meta.sourceKey, neededMissing, cache)
                }
            }
            tx.prepare(INSERT_PROGRAMS_SQL).use { statement ->
                pendingToInsert.forEach { (resolvedOrNeg, program) ->
                    val channelKey = if (resolvedOrNeg >= 0L) {
                        resolvedOrNeg
                    } else {
                        cache[program.channelId] ?: channelKey(tx, meta.sourceKey, program.channelId)
                    }
                    bindProgram(statement, meta.sourceKey, stage.stageGen, channelKey, program)
                    statement.execute()
                    stage.insertedCount++
                }
            }
        }
    }

    @Synchronized
    fun hasActiveStage(sourceId: String): Boolean = sourceId in activeStages

    @Synchronized
    fun abortStage(sourceId: String) {
        val stage = activeStages.remove(sourceId) ?: return
        if (!initialized) return
        val meta = queryMeta(sql, sourceId) ?: return
        sql.transaction { tx ->
            tx.exec(
                "DELETE FROM programs WHERE source_key = ? AND gen = ?",
                listOf(meta.sourceKey, stage.stageGen),
            )
            tx.exec(
                "DELETE FROM guide_channels WHERE source_key = ? " +
                    "AND channel_key NOT IN (SELECT DISTINCT channel_key FROM programs WHERE source_key = ? AND gen = ?)",
                listOf(meta.sourceKey, meta.sourceKey, meta.committedGen),
            )
        }
        channelKeyCache.remove(meta.sourceKey)
        // A failed/cancelled refresh must not leave its freed pages occupying device storage.
        reclaimFreePages()
    }

    /**
     * Reconciles the staged additions/amendments and deletes only expired/removed/replaced rows
     * atomically inside one transaction, leaving unchanged rows untouched. Returns null when no
     * refresh stage is active.
     */
    @Synchronized
    fun commitStage(sourceId: String): CommitOutcome? {
        ensureInitialized()
        val stage = activeStages.remove(sourceId) ?: return null
        val meta = queryMeta(sql, sourceId) ?: return null
        val now = clock()
        val pastStart = now - GUIDE_RETENTION_PAST_MS
        val futureEnd = now + GUIDE_RETENTION_FUTURE_MS
        val unmatched = stage.unmatchedRowIds()
        if (stage.insertedCount == 0 && unmatched.size == 0) {
            return CommitOutcome(programCount = stage.rowIds.size, changed = false)
        }
        val outcome = sql.transaction { tx ->
            if (stage.insertedCount > 0) {
                tx.exec(
                    "DELETE FROM programs WHERE source_key = ? AND gen = ? " +
                        "AND (stop_ms <= ? OR start_ms >= ?)",
                    listOf(meta.sourceKey, stage.stageGen, pastStart, futureEnd),
                )
            }
            if (unmatched.size > 0) {
                if (unmatched.size == stage.rowIds.size) {
                    tx.exec(
                        "DELETE FROM programs WHERE source_key = ? AND gen = ?",
                        listOf(meta.sourceKey, meta.committedGen),
                    )
                } else {
                    deleteRowIdsInChunks(tx, unmatched)
                }
            }
            if (stage.insertedCount > 0) {
                tx.exec(
                    "UPDATE programs SET gen = ? WHERE source_key = ? AND gen = ?",
                    listOf(meta.committedGen, meta.sourceKey, stage.stageGen),
                )
            }
            val count = queryLong(
                tx,
                "SELECT COUNT(*) FROM programs WHERE source_key = ? AND gen = ?",
                listOf(meta.sourceKey, meta.committedGen),
            ).toInt()
            if (unmatched.size > 0) {
                tx.exec(
                    "DELETE FROM guide_channels WHERE source_key = ? " +
                        "AND channel_key NOT IN (SELECT DISTINCT channel_key FROM programs WHERE source_key = ? AND gen = ?)",
                    listOf(meta.sourceKey, meta.sourceKey, meta.committedGen),
                )
            }
            tx.exec(
                "UPDATE guide_meta SET revision = ?, updated_at = ?, program_count = ? " +
                    "WHERE source_id = ?",
                listOf(meta.revision + 1, now, count, sourceId),
            )
            CommitOutcome(programCount = count, changed = true)
        }
        if (unmatched.size > 0) {
            channelKeyCache.remove(meta.sourceKey)
        }
        reclaimFreePages()
        return outcome
    }

    private fun deleteRowIdsInChunks(tx: GuideSql, rowIds: LongArrayList) {
        val data = rowIds.data
        var start = 0
        while (start < rowIds.size) {
            val end = minOf(start + DELETE_ROWID_CHUNK, rowIds.size)
            val placeholders = (start until end).joinToString(",") { "?" }
            val args = ArrayList<Any?>(end - start)
            for (i in start until end) args.add(data[i])
            tx.exec("DELETE FROM programs WHERE rowid IN ($placeholders)", args)
            start = end
        }
    }

    @Synchronized
    fun loadPrograms(sourceId: String): List<Program> {
        ensureInitialized()
        val meta = queryMeta(sql, sourceId) ?: return emptyList()
        val out = ArrayList<Program>()
        queryPrograms(
            sql,
            "$SELECT_PROGRAM_COLUMNS WHERE p.source_key = ? AND p.gen = ? " +
                "ORDER BY p.start_ms ASC, p.rowid ASC",
            listOf(meta.sourceKey, meta.committedGen),
            sourceId,
            { true },
        ) { program -> out.add(program) }
        return out
    }

    @Synchronized
    fun loadWindow(
        sourceId: String,
        from: Long,
        to: Long,
        channelIds: List<String>?,
        isActive: () -> Boolean,
        onProgram: (Program) -> Unit,
    ) {
        ensureInitialized()
        if (channelIds != null && channelIds.isEmpty()) return
        val meta = queryMeta(sql, sourceId) ?: return
        if (channelIds == null) {
            if (!isActive()) throw CancellationException("Guide load cancelled")
            queryPrograms(
                sql,
                "$SELECT_PROGRAM_COLUMNS WHERE p.source_key = ? AND p.gen = ? " +
                    "AND p.stop_ms > ? AND p.start_ms < ?",
                listOf(meta.sourceKey, meta.committedGen, from, to),
                sourceId,
                isActive,
                onProgram,
            )
            return
        }
        var start = 0
        while (start < channelIds.size) {
            if (!isActive()) throw CancellationException("Guide load cancelled")
            val end = minOf(start + CHANNEL_FILTER_CHUNK, channelIds.size)
            val idPlaceholders = (start until end).joinToString(",") { "?" }
            val keyArgs = ArrayList<Any?>(1 + (end - start))
            keyArgs.add(meta.sourceKey)
            for (i in start until end) keyArgs.add(channelIds[i])
            val keys = ArrayList<Long>()
            sql.query(
                "SELECT channel_key FROM guide_channels WHERE source_key = ? " +
                    "AND channel_id IN ($idPlaceholders)",
                keyArgs,
            ) { row -> keys.add(row.long(0)) }
            if (keys.isNotEmpty()) {
                val keyPlaceholders = keys.joinToString(",") { "?" }
                val args = ArrayList<Any?>(4 + keys.size)
                args.add(meta.sourceKey)
                args.add(meta.committedGen)
                args.add(from)
                args.add(to)
                keys.forEach { args.add(it) }
                queryPrograms(
                    sql,
                    "$SELECT_PROGRAM_COLUMNS WHERE p.source_key = ? AND p.gen = ? " +
                        "AND p.stop_ms > ? AND p.start_ms < ? " +
                        "AND p.channel_key IN ($keyPlaceholders)",
                    args,
                    sourceId,
                    isActive,
                    onProgram,
                )
            }
            start = end
        }
    }

    @Synchronized
    fun loadAll(sourceId: String, onProgram: (Program) -> Unit) {
        ensureInitialized()
        val meta = queryMeta(sql, sourceId) ?: return
        queryPrograms(
            sql,
            "$SELECT_PROGRAM_COLUMNS WHERE p.source_key = ? AND p.gen = ? " +
                "ORDER BY p.start_ms ASC, p.rowid ASC",
            listOf(meta.sourceKey, meta.committedGen),
            sourceId,
            { true },
            onProgram,
        )
    }

    @Synchronized
    fun hasPrograms(sourceId: String): Boolean {
        ensureInitialized()
        val meta = queryMeta(sql, sourceId) ?: return false
        var found = false
        sql.query(
            "SELECT 1 FROM programs WHERE source_key = ? AND gen = ? LIMIT 1",
            listOf(meta.sourceKey, meta.committedGen),
        ) { found = true }
        return found
    }

    @Synchronized
    fun deleteSource(sourceId: String) {
        activeStages.remove(sourceId)
        ensureInitialized()
        val meta = queryMeta(sql, sourceId) ?: return
        sql.transaction { tx ->
            tx.exec("DELETE FROM programs WHERE source_key = ?", listOf(meta.sourceKey))
            tx.exec("DELETE FROM guide_channels WHERE source_key = ?", listOf(meta.sourceKey))
            tx.exec("DELETE FROM guide_meta WHERE source_id = ?", listOf(sourceId))
        }
        channelKeyCache.remove(meta.sourceKey)
        reclaimFreePages()
    }

    /** Stable per-source stamp (revision, updatedAt) used by the TV guide cache signature. */
    @Synchronized
    fun sourceStamp(sourceId: String): Pair<Long, Long> {
        ensureInitialized()
        val meta = queryMeta(sql, sourceId) ?: return 0L to 0L
        return meta.revision to meta.updatedAt
    }

    @Synchronized
    fun storedCount(sourceId: String): Int {
        ensureInitialized()
        return queryMeta(sql, sourceId)?.programCount ?: 0
    }

    @Synchronized
    override fun close() {
        activeStages.clear()
        channelKeyCache.clear()
        sql.close()
    }

    private fun ensureMeta(sourceId: String): Meta {
        queryMeta(sql, sourceId)?.let { return it }
        val nextKey = queryLong(
            sql,
            "SELECT COALESCE(MAX(source_key), 0) + 1 FROM guide_meta",
            emptyList(),
        )
        sql.exec(
            "INSERT INTO guide_meta " +
                "(source_id, source_key, revision, updated_at, program_count, committed_gen) " +
                "VALUES (?, ?, 0, 0, 0, 0)",
            listOf(sourceId, nextKey),
        )
        return Meta(
            sourceId = sourceId,
            sourceKey = nextKey,
            revision = 0L,
            updatedAt = 0L,
            programCount = 0,
            committedGen = 0L,
        )
    }

    private fun queryMeta(sql: GuideSql, sourceId: String): Meta? {
        var meta: Meta? = null
        sql.query(
            "SELECT source_key, revision, updated_at, program_count, committed_gen " +
                "FROM guide_meta WHERE source_id = ?",
            listOf(sourceId),
        ) { row ->
            meta = Meta(
                sourceId = sourceId,
                sourceKey = row.long(0),
                revision = row.long(1),
                updatedAt = row.long(2),
                programCount = row.long(3).toInt(),
                committedGen = row.long(4),
            )
        }
        return meta
    }

    private fun preloadChannelKeys(sourceKey: Long) {
        val cache = HashMap<String, Long>()
        sql.query(
            "SELECT channel_id, channel_key FROM guide_channels WHERE source_key = ?",
            listOf(sourceKey),
        ) { row ->
            cache[row.string(0)] = row.long(1)
        }
        channelKeyCache[sourceKey] = cache
    }

    private fun preloadChannelKeysIfMissing(sql: GuideSql, sourceKey: Long): HashMap<String, Long> {
        channelKeyCache[sourceKey]?.let { return it }
        val cache = HashMap<String, Long>()
        sql.query(
            "SELECT channel_id, channel_key FROM guide_channels WHERE source_key = ?",
            listOf(sourceKey),
        ) { row ->
            cache[row.string(0)] = row.long(1)
        }
        channelKeyCache[sourceKey] = cache
        return cache
    }

    private fun resolveMissingChannelKeys(
        sql: GuideSql,
        sourceKey: Long,
        missing: Collection<String>,
        cache: HashMap<String, Long>,
    ) {
        sql.prepare(
            "INSERT OR IGNORE INTO guide_channels (source_key, channel_id) VALUES (?, ?)",
        ).use { insert ->
            missing.forEach { channelId ->
                insert.bindLong(1, sourceKey)
                insert.bindString(2, channelId)
                insert.execute()
            }
        }
        val list = missing.toList()
        var start = 0
        while (start < list.size) {
            val end = minOf(start + CHANNEL_FILTER_CHUNK, list.size)
            val placeholders = (start until end).joinToString(",") { "?" }
            val args = ArrayList<Any?>(1 + (end - start))
            args.add(sourceKey)
            for (i in start until end) args.add(list[i])
            sql.query(
                "SELECT channel_id, channel_key FROM guide_channels WHERE source_key = ? " +
                    "AND channel_id IN ($placeholders)",
                args,
            ) { row ->
                cache[row.string(0)] = row.long(1)
            }
            start = end
        }
    }

    private fun channelKey(sql: GuideSql, sourceKey: Long, channelId: String): Long {
        val cache = channelKeyCache.getOrPut(sourceKey) { HashMap() }
        cache[channelId]?.let { return it }
        var key: Long? = null
        sql.query(
            "SELECT channel_key FROM guide_channels WHERE source_key = ? AND channel_id = ?",
            listOf(sourceKey, channelId),
        ) { row -> key = row.long(0) }
        if (key == null) {
            sql.exec(
                "INSERT OR IGNORE INTO guide_channels (source_key, channel_id) VALUES (?, ?)",
                listOf(sourceKey, channelId),
            )
            sql.query(
                "SELECT channel_key FROM guide_channels WHERE source_key = ? AND channel_id = ?",
                listOf(sourceKey, channelId),
            ) { row -> key = row.long(0) }
        }
        val resolved = key ?: error("Could not resolve guide channel key")
        cache[channelId] = resolved
        return resolved
    }

    private fun queryPrograms(
        sql: GuideSql,
        sqlText: String,
        args: List<Any?>,
        sourceId: String,
        isActive: () -> Boolean,
        onProgram: (Program) -> Unit,
    ) {
        var scanned = 0
        sql.query(sqlText, args) { row ->
            if ((scanned++ and 0xFF) == 0 && !isActive()) {
                throw CancellationException("Guide load cancelled")
            }
            onProgram(
                Program(
                    channelId = row.string(0),
                    epgSourceId = sourceId,
                    title = row.string(1),
                    description = row.nullableString(2),
                    category = row.nullableString(3),
                    icon = row.nullableString(4),
                    start = row.long(5),
                    stop = row.long(6),
                ),
            )
        }
    }

    private fun bindProgram(
        statement: GuideSqlStatement,
        sourceKey: Long,
        generation: Long,
        channelKey: Long,
        program: Program,
    ) {
        statement.bindLong(1, sourceKey)
        statement.bindLong(2, generation)
        statement.bindLong(3, channelKey)
        statement.bindString(4, program.title)
        statement.bindString(5, program.description)
        statement.bindString(6, program.category)
        statement.bindString(7, program.icon)
        statement.bindLong(8, program.start)
        statement.bindLong(9, program.stop)
        statement.bindLong(10, programContentHash(program))
    }

    private fun programContentHash(program: Program): Long {
        var h = FNV_OFFSET_BASIS
        fun mixLong(v: Long) {
            var x = v
            repeat(8) {
                h = (h xor (x and 0xffL)) * FNV_PRIME
                x = x ushr 8
            }
        }
        fun mixString(s: String?) {
            if (s == null) {
                mixLong(-1L)
                return
            }
            mixLong(s.length.toLong())
            for (i in 0 until s.length) {
                h = (h xor s[i].code.toLong()) * FNV_PRIME
            }
        }
        mixLong(program.stop)
        mixString(program.title)
        mixString(program.description)
        mixString(program.category)
        mixString(program.icon)
        // Reserve 0L for legacy rows created before content_hash was added.
        return if (h == 0L) 1L else h
    }

    private fun overlapsRetention(start: Long, stop: Long, now: Long): Boolean =
        stop > now - GUIDE_RETENTION_PAST_MS && start < now + GUIDE_RETENTION_FUTURE_MS

    private fun queryLong(sql: GuideSql, sqlText: String, args: List<Any?>): Long {
        var value = 0L
        sql.query(sqlText, args) { row -> value = row.long(0) }
        return value
    }

    private fun reclaimFreePages() {
        // FULL auto-vacuum already truncates removed pages during commit; checkpointing moves the
        // committed changes out of the WAL and truncates it back to the current database size.
        try {
            sql.pragma("PRAGMA wal_checkpoint(TRUNCATE)")
        } catch (_: Exception) {
            // WAL checkpoint will run again automatically.
        }
    }

    companion object {
        private const val SCHEMA_VERSION = 2
        private const val AUTO_VACUUM_FULL = 1
        private const val CHANNEL_FILTER_CHUNK = 100
        private const val DELETE_ROWID_CHUNK = 400
        private const val FNV_OFFSET_BASIS = -3750763034362895579L
        private const val FNV_PRIME = 1099511628211L
        private const val INSERT_PROGRAMS_SQL =
            "INSERT INTO programs " +
                "(source_key, gen, channel_key, title, description, category, icon, start_ms, stop_ms, content_hash) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        private const val SELECT_PROGRAM_COLUMNS =
            "SELECT c.channel_id, p.title, p.description, p.category, p.icon, p.start_ms, p.stop_ms " +
                "FROM programs p JOIN guide_channels c ON c.channel_key = p.channel_key"
    }
}

internal const val GUIDE_RETENTION_PAST_MS = 2L * 24L * 60L * 60L * 1000L
internal const val GUIDE_RETENTION_FUTURE_MS = 7L * 24L * 60L * 60L * 1000L
