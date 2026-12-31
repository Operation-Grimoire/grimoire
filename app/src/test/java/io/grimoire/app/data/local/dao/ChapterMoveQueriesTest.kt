package io.grimoire.app.data.local.dao

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import org.junit.Assert.assertEquals
import org.junit.Test

/** The statements that take a chapter's entries in History and Updates to its new address. */
class ChapterMoveQueriesTest {
    /** Runs [query] with its `:name` arguments, as Room does. */
    private fun Connection.run(query: String, vararg args: Pair<String, Any>) = prepare(query, *args).use { it.execute() }

    private fun Connection.prepare(query: String, vararg args: Pair<String, Any>): PreparedStatement {
        val names = Regex(":(\\w+)").findAll(query).map { it.groupValues[1] }.toList()
        return prepareStatement(query.replace(Regex(":\\w+"), "?")).also { statement ->
            names.forEachIndexed { i, name -> statement.setObject(i + 1, args.toMap().getValue(name)) }
        }
    }

    private fun Connection.rows(query: String): List<String> = createStatement().use { statement ->
        statement.executeQuery(query).use { rows ->
            buildList { while (rows.next()) add((1..rows.metaData.columnCount).joinToString("|") { "${rows.getObject(it)}" }) }
        }
    }

    @Test fun onlyTheBoundRowMovesInBothLogs() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            for ((table, move) in listOf("reading_history" to MOVE_HISTORY, "library_updates" to MOVE_UPDATES)) {
                db.createStatement().use { sql ->
                    sql.execute("CREATE TABLE $table (id INTEGER PRIMARY KEY, novelId INTEGER, chapterId INTEGER, chapterUrl TEXT)")
                    sql.execute("INSERT INTO $table VALUES (1,1,3,'/a'),(2,1,4,'/a'),(3,1,NULL,'/a'),(4,2,3,'/a'),(5,1,3,'/b')")
                }
                db.run(move, "book" to 1L, "row" to 3L, "from" to "/a", "to" to "/new")
                assertEquals(listOf("/new", "/a", "/a", "/a", "/b"), db.rows("SELECT chapterUrl FROM $table ORDER BY id"))
            }
        }
    }
}
