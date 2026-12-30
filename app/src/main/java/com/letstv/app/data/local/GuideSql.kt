package com.letstv.app.data.local

import java.io.Closeable

/**
 * Minimal SQL surface shared by Android's SQLiteDatabase and the plain-JVM JDBC driver used in
 * unit tests. Every call is single-threaded; [GuideStore] is only called while AppStorage's
 * monitor is held.
 */
internal interface GuideSql : Closeable {

    fun exec(sql: String, args: List<Any?> = emptyList())

    /** Runs a PRAGMA that may or may not return a result row (assignments, checkpoints). */
    fun pragma(sql: String)

    fun query(sql: String, args: List<Any?> = emptyList(), onRow: (GuideSqlRow) -> Unit)

    fun <T> transaction(block: (GuideSql) -> T): T

    fun prepare(sql: String): GuideSqlStatement

    override fun close()
}

internal interface GuideSqlStatement : Closeable {

    fun bindLong(index: Int, value: Long)

    /** Binds a nullable TEXT parameter; null becomes SQL NULL. */
    fun bindString(index: Int, value: String?)

    fun execute()

    override fun close()
}

internal interface GuideSqlRow {
    fun string(index: Int): String
    fun nullableString(index: Int): String?
    fun long(index: Int): Long
}
