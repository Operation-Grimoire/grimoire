package io.grimoire.app.data.sync

import android.database.Cursor
import androidx.room.RoomOpenDelegate
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import io.grimoire.app.data.local.DOWNLOAD_SCHEMA_CALLBACK
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.sqlite.Function
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * The app's database on SQLite in memory, without Android. The tables, indexes and
 * triggers are the ones the app makes: Room's generated code creates the tables, and
 * the app's own callbacks and migration run on [support].
 */
internal class LibraryDatabase(
    /** Its tables as this earlier version of the app made them, from the schema Room exported then. */
    version: Int? = null,
    /** The time its triggers write. Null is the machine's. */
    now: (() -> Long)? = null,
) : SyncSqlDatabase {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:").also { connection ->
        if (now != null) Function.create(connection, "julianday", object : Function() {
            override fun xFunc() = result(now() / 86_400_000.0 + 2_440_587.5)
        })
    }
    private val lock = Mutex()

    /** Its memory is outside the heap and stays until then: for a test that makes one after the other. */
    fun close() = connection.close()

    private val room = room()

    /** Of the transaction [support] is in, or null when it is in none. They do not nest here. */
    private var successful: Boolean? = null

    /** As much of Room's database handle as a migration or a callback uses. */
    val support: SupportSQLiteDatabase = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java),
    ) { _, method, args ->
        when {
            method.name == "execSQL" && args.size == 1 -> sql.execute(args[0] as String)
            method.name == "execSQL" && args.size == 2 -> sql.execute(args[0] as String, (args[1] as Array<*>).toList())
            method.name == "inTransaction" -> successful != null
            method.name.startsWith("beginTransaction") -> { connection.autoCommit = false; successful = false }
            method.name == "setTransactionSuccessful" -> successful = true
            method.name == "endTransaction" -> {
                if (successful == true) connection.commit() else connection.rollback()
                connection.autoCommit = true
                successful = null
            }
            method.name == "query" && args.size == 1 && args[0] is SupportSQLiteQuery -> cursor(args[0] as SupportSQLiteQuery)
            method.name == "query" && args.size == 1 -> cursor(SimpleSQLiteQuery(args[0] as String))
            method.name == "query" && args.size == 2 -> cursor(SimpleSQLiteQuery(args[0] as String, args[1] as Array<*>))
            method.name == "isReadOnly" -> false
            else -> error("Not available without Android: ${method.name}")
        }
    } as SupportSQLiteDatabase

    /** Expose all selected columns to the Android SQL adapter. */
    private fun cursor(query: SupportSQLiteQuery): Cursor {
        val values = ArrayList<Any?>()
        query.bindTo(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteProgram::class.java)) { _, method, args ->
                val index = (args[0] as Int) - 1
                while (values.size <= index) values.add(null)
                when (method.name) {
                    "bindNull" -> values[index] = null
                    "bindLong", "bindDouble", "bindString", "bindBlob" -> values[index] = args[1]
                }
            } as SupportSQLiteProgram,
        )
        val rows = prepare(query.sql, values).use { statement ->
            statement.executeQuery().use { result ->
                val columns = result.metaData.columnCount
                buildList { while (result.next()) add(List(columns) { result.getString(it + 1) }) }
            }
        }
        var at = -1
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            when (method.name) {
                "moveToFirst" -> { at = 0; rows.isNotEmpty() }
                "moveToNext" -> ++at < rows.size
                "isNull" -> rows[at][args[0] as Int] == null
                "getString" -> rows[at][args[0] as Int]
                "getLong" -> rows[at][args[0] as Int]!!.toLong()
                "getInt" -> rows[at][args[0] as Int]!!.toInt()
                "getDouble" -> rows[at][args[0] as Int]!!.toDouble()
                "close" -> Unit
                else -> error("Not available without Android: ${method.name}")
            }
        } as Cursor
    }

    val sql = object : SyncSql {
        override fun execute(sql: String, args: List<Any?>) {
            prepare(sql, args).use { it.execute() }
        }

        override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> =
            prepare(sql, args).use { statement ->
                statement.executeQuery().use { rows ->
                    val row = Row(rows)
                    buildList { while (rows.next()) add(read(row)) }
                }
            }
    }

    init {
        // What a new install has before sync: version 36.
        sql.execute("PRAGMA foreign_keys = ON")
        if (version == 34) {
            // Frozen database including its own triggers, from before the Room exports.
            File("src/androidTest/assets/chapter-codec/v34.sql").forEachLine {
                if (it.isNotBlank() && !it.startsWith("--")) sql.execute(it)
            }
        } else {
            if (version == null) room.createAllTables(Driver(connection)) else exported(version).forEach { sql.execute(it) }
            DOWNLOAD_SCHEMA_CALLBACK.onCreate(support)
            if (version != null && version < 46) sql.execute("DROP TRIGGER numbered_mark_answered")
        }
        sql.execute("INSERT INTO categories (name, `order`, isDefault, isHidden) VALUES ('Default', 0, 1, 0)")
    }

    private fun exported(version: Int): List<String> {
        val schema = Json.parseToJsonElement(File("schemas/io.grimoire.app.data.local.AppDatabase/$version.json").readText()).jsonObject.getValue("database").jsonObject
        return schema.getValue("entities").jsonArray.flatMap { entity ->
            val indices = entity.jsonObject["indices"]?.jsonArray.orEmpty()
            (listOf(entity) + indices).map {
                it.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", entity.jsonObject.getValue("tableName").jsonPrimitive.content)
            }
        }
    }

    /** Room's own check that the tables are the ones its entities describe. */
    fun roomAccepts(): String? = room.onValidateSchema(Driver(connection)).let { if (it.isValid) null else it.expectedFoundMsg }

    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = lock.withLock {
        connection.autoCommit = false
        try {
            block(sql).also { connection.commit() }
        } catch (failure: Throwable) {
            connection.rollback()
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    /** Every row of [table], each as text, in the table's own order. */
    fun rows(table: String): List<String> = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT * FROM $table ORDER BY rowid").use { rows ->
            val columns = rows.metaData.columnCount
            buildList { while (rows.next()) add((1..columns).joinToString("|") { "${rows.getObject(it)}" }) }
        }
    }

    /** Everything the schema holds, by name: tables, indexes and triggers. */
    fun schema(): Map<String, String?> =
        sql.query("SELECT type || ' ' || name, sql FROM sqlite_master ORDER BY 1") { it.text(0)!! to it.text(1) }.toMap()

    /** Compare work done by SQLite independently of the test machine's speed. */
    fun instructions(block: () -> Unit): Long {
        var steps = 0L
        org.sqlite.ProgressHandler.setHandler(connection, 100, object : org.sqlite.ProgressHandler() {
            override fun progress(): Int {
                steps += 100
                return 0
            }
        })
        try {
            block()
            return steps
        } finally {
            org.sqlite.ProgressHandler.clearHandler(connection)
        }
    }

    private fun prepare(sql: String, args: List<Any?>): PreparedStatement {
        // This SQLite takes more; the oldest one the app runs on does not.
        require(args.size <= 999) { "More arguments than SQLite 3.18 takes in one statement" }
        return connection.prepareStatement(sql).also { args.forEachIndexed { at, arg -> it.setObject(at + 1, arg) } }
    }

    private class Row(private val rows: ResultSet) : SyncSqlRow {
        override fun text(column: Int): String? = rows.getString(column + 1)
        override fun long(column: Int): Long? = rows.getLong(column + 1).takeUnless { rows.wasNull() }
        override fun double(column: Int): Double? = rows.getDouble(column + 1).takeUnless { rows.wasNull() }
    }

    /** The connection as Room's generated code wants it. */
    private class Driver(private val connection: Connection) : SQLiteConnection {
        override fun prepare(sql: String): SQLiteStatement = Statement(connection.prepareStatement(sql))
        override fun close() = Unit
    }

    private class Statement(private val statement: PreparedStatement) : SQLiteStatement {
        private var rows: ResultSet? = null

        override fun bindBlob(index: Int, value: ByteArray) = statement.setBytes(index, value)
        override fun bindDouble(index: Int, value: Double) = statement.setDouble(index, value)
        override fun bindLong(index: Int, value: Long) = statement.setLong(index, value)
        override fun bindText(index: Int, value: String) = statement.setString(index, value)
        override fun bindNull(index: Int) = statement.setNull(index, Types.NULL)
        override fun getBlob(index: Int): ByteArray = rows!!.getBytes(index + 1)
        override fun getDouble(index: Int): Double = rows!!.getDouble(index + 1)
        override fun getLong(index: Int): Long = rows!!.getLong(index + 1)
        override fun getText(index: Int): String = rows!!.getString(index + 1)
        override fun isNull(index: Int): Boolean = rows!!.getObject(index + 1) == null
        override fun getColumnCount(): Int = statement.metaData?.columnCount ?: 0
        override fun getColumnName(index: Int): String = statement.metaData.getColumnName(index + 1)

        override fun getColumnType(index: Int): Int = when (rows!!.getObject(index + 1)) {
            null -> 5
            is Int, is Long -> 1
            is Float, is Double -> 2
            is String -> 3
            else -> 4
        }

        override fun step(): Boolean {
            val open = rows ?: run {
                if (!statement.execute()) return false
                statement.resultSet.also { rows = it }
            }
            return open.next()
        }

        override fun reset() {
            rows?.close()
            rows = null
        }

        override fun clearBindings() = statement.clearParameters()

        override fun close() {
            reset()
            statement.close()
        }
    }

    private companion object {
        /** `createOpenDelegate` is protected, and the class that has it is final. */
        fun room(): RoomOpenDelegate {
            val database = Class.forName("io.grimoire.app.data.local.AppDatabase_Impl").getDeclaredConstructor().newInstance()
            val delegate = database.javaClass.getDeclaredMethod("createOpenDelegate").apply { isAccessible = true }
            return delegate.invoke(database) as RoomOpenDelegate
        }
    }
}

/** Turns incognito on and off for a database that no app passes the switch to. */
internal class IncognitoSwitch(private val database: SyncSqlDatabase) {
    suspend fun set(on: Boolean) = database.transaction { sql -> SyncIncognito.set(sql, on) }
}
