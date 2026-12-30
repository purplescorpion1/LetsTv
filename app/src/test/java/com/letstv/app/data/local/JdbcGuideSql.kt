package com.letstv.app.data.local

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/** Plain-JVM SQLite implementation of [GuideSql] backed by sqlite-jdbc (unit tests only). */
internal class JdbcGuideSql(file: File) : GuideSql {

    private val connection: Connection = run {
        Class.forName("org.sqlite.JDBC")
        file.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
    }

    override fun exec(sql: String, args: List<Any?>) {
        if (args.isEmpty()) {
            connection.createStatement().use { statement -> statement.execute(sql) }
        } else {
            connection.prepareStatement(sql).use { statement ->
                bindArgs(statement, args)
                statement.executeUpdate()
            }
        }
    }

    override fun pragma(sql: String) {
        connection.createStatement().use { statement ->
            if (statement.execute(sql)) {
                // Drain any rows a PRAGMA returns so the statement runs to completion.
                statement.resultSet?.use { result -> while (result.next()) { /* drain */ } }
            }
        }
    }

    override fun query(sql: String, args: List<Any?>, onRow: (GuideSqlRow) -> Unit) {
        connection.prepareStatement(sql).use { statement ->
            bindArgs(statement, args)
            statement.executeQuery().use { result ->
                val row = JdbcRow(result)
                while (result.next()) onRow(row)
            }
        }
    }

    override fun <T> transaction(block: (GuideSql) -> T): T {
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block(this)
            connection.commit()
            return result
        } catch (e: Throwable) {
            try {
                connection.rollback()
            } catch (_: Exception) {
                // Preserve the original transaction failure.
            }
            throw e
        } finally {
            connection.autoCommit = previousAutoCommit
        }
    }

    override fun prepare(sql: String): GuideSqlStatement = JdbcStatement(connection.prepareStatement(sql))

    override fun close() {
        connection.close()
    }

    private fun bindArgs(statement: PreparedStatement, args: List<Any?>) {
        args.forEachIndexed { index, value ->
            when (value) {
                null -> statement.setNull(index + 1, Types.NULL)
                is Long -> statement.setLong(index + 1, value)
                is Int -> statement.setLong(index + 1, value.toLong())
                else -> statement.setString(index + 1, value.toString())
            }
        }
    }

    private class JdbcRow(private val result: ResultSet) : GuideSqlRow {
        // GuideSqlRow uses Android Cursor's 0-based column indexes; JDBC ResultSet is 1-based.
        override fun string(index: Int): String = result.getString(index + 1) ?: ""
        override fun nullableString(index: Int): String? = result.getString(index + 1)
        override fun long(index: Int): Long = result.getLong(index + 1)
    }

    private class JdbcStatement(private val statement: PreparedStatement) : GuideSqlStatement {
        override fun bindLong(index: Int, value: Long) {
            statement.setLong(index, value)
        }

        override fun bindString(index: Int, value: String?) {
            if (value == null) {
                statement.setNull(index, Types.VARCHAR)
            } else {
                statement.setString(index, value)
            }
        }

        override fun execute() {
            statement.executeUpdate()
        }

        override fun close() {
            statement.close()
        }
    }
}
