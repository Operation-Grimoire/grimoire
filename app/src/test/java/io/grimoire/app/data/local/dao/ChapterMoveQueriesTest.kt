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

    private fun database(check: Connection.() -> Unit) = DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
        db.createStatement().use { sql ->
            sql.execute(
                "CREATE TABLE reading_history (id INTEGER PRIMARY KEY, sourcePackage TEXT, novelId INTEGER, novelUrl TEXT, " +
                    "chapterUrl TEXT, openedAt INTEGER)",
            )
            sql.execute("CREATE UNIQUE INDEX h ON reading_history (sourcePackage, novelUrl, chapterUrl)")
            sql.execute("CREATE TABLE library_updates (id INTEGER PRIMARY KEY, novelId INTEGER, chapterUrl TEXT)")
        }
        db.check()
    }

    /** What `ReadingHistoryDao.moveChapters` runs for novel 1, at "/n" of source "s". */
    private fun Connection.moveHistory(vararg moves: Pair<String, String>) {
        val entries = prepare(HISTORY_ADDRESSES_QUERY, "novelId" to 1L, "source" to "s", "novel" to "/n").use { statement ->
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getLong(1) to rows.getString(2)) } }
        }
        for ((id, from) in entries) {
            val to = moves.toMap()[from] ?: continue
            run(DELETE_OLDER_HISTORY, "id" to id, "than" to to)
            run(MOVE_HISTORY, "id" to id, "to" to to)
        }
    }

    @Test fun `history follows a chapter, and only in its own novel and source`() = database {
        createStatement().use {
            it.execute(
                "INSERT INTO reading_history VALUES (1,'s',1,'/n','/a',10),(2,'s',2,'/other','/a',20),(3,'t',3,'/n','/a',30)," +
                    "(4,'s',1,'/n','/b',40),(5,'s',NULL,'/n','/c',50),(6,'',1,'/n','/a',60)",
            )
        }
        moveHistory("/a" to "/new", "/c" to "/new-c")
        assertEquals(
            listOf("1|/new", "2|/a", "3|/a", "4|/b", "5|/new-c", "6|/new"),
            rows("SELECT id, chapterUrl FROM reading_history ORDER BY id"),
        )
    }

    @Test fun `of two entries for one chapter the later one stays`() = database {
        createStatement().use {
            it.execute(
                "INSERT INTO reading_history VALUES (1,'s',1,'/n','/a',10),(2,'s',1,'/n','/a2',50),(3,'s',1,'/n','/b',60)," +
                    "(4,'s',1,'/n','/b2',20)",
            )
        }
        moveHistory("/a" to "/a2", "/b" to "/b2")
        assertEquals(listOf("2|/a2|50", "3|/b2|60"), rows("SELECT id, chapterUrl, openedAt FROM reading_history ORDER BY id"))
    }

    @Test fun `entries in Updates follow a chapter in their own novel`() = database {
        createStatement().use { it.execute("INSERT INTO library_updates VALUES (1,1,'/a'),(2,1,'/a'),(3,2,'/a'),(4,1,'/b')") }
        run(MOVE_UPDATES, "novelId" to 1L, "from" to "/a", "to" to "/new")
        assertEquals(listOf("1|1|/new", "2|1|/new", "3|2|/a", "4|1|/b"), rows("SELECT * FROM library_updates ORDER BY id"))
    }
}
