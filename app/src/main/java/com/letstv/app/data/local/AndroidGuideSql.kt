package com.letstv.app.data.local

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import java.io.File

/** Android SQLiteDatabase implementation of [GuideSql]. */
internal class AndroidGuideSql(file: File) : GuideSql {

    private val db: SQLiteDatabase = run {
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null)
    }

    override fun exec(sql: String, args: List<Any?>) {
        if (args.isEmpty()) {
            db.execSQL(sql)
        } else {
            db.execSQL(sql, Array<Any?>(args.size) { args[it] })
        }
    }

    override fun pragma(sql: String) {
        db.rawQuery(sql, null).use { cursor ->
            // Drain the cursor so PRAGMA statements always run to completion.
            while (cursor.moveToNext()) { /* drain */ }
        }
    }

    override fun query(sql: String, args: List<Any?>, onRow: (GuideSqlRow) -> Unit) {
        val selection = if (args.isEmpty()) null else Array(args.size) { args[it].toString() }
        val cursor = db.rawQuery(sql, selection)
        try {
            val row = CursorRow(cursor)
            while (cursor.moveToNext()) onRow(row)
        } finally {
            cursor.close()
        }
    }

    override fun <T> transaction(block: (GuideSql) -> T): T {
        db.beginTransaction()
        try {
            val result = block(this)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun prepare(sql: String): GuideSqlStatement = AndroidGuideStatement(db.compileStatement(sql))

    override fun close() {
        db.close()
    }

    private class CursorRow(private val cursor: Cursor) : GuideSqlRow {
        override fun string(index: Int): String =
            if (cursor.isNull(index)) "" else cursor.getString(index) ?: ""

        override fun nullableString(index: Int): String? =
            if (cursor.isNull(index)) null else cursor.getString(index)

        override fun long(index: Int): Long = cursor.getLong(index)
    }

    private class AndroidGuideStatement(private val statement: SQLiteStatement) : GuideSqlStatement {
        override fun bindLong(index: Int, value: Long) {
            statement.bindLong(index, value)
        }

        override fun bindString(index: Int, value: String?) {
            if (value == null) statement.bindNull(index) else statement.bindString(index, value)
        }

        override fun execute() {
            statement.executeInsert()
        }

        override fun close() {
            statement.close()
        }
    }
}
