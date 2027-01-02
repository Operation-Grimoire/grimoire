package io.grimoire.app.data.sync

import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.app.data.book.LOCAL_PKG
import io.grimoire.app.data.book.LOCAL_SOURCE_ID
import io.grimoire.app.data.book.ParsedBook
import io.grimoire.app.data.book.SourceAddresses
import io.grimoire.app.data.book.SourceEdition
import io.grimoire.app.data.book.addressesOf
import io.grimoire.app.data.book.sourceChapterIdentity
import io.grimoire.app.data.book.joinTitles
import io.grimoire.app.data.book.novelPages
import io.grimoire.app.data.book.NumberedChapter
import io.grimoire.app.data.book.put
import io.grimoire.app.data.book.readingOrder
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.SourceChapterEntity
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.anchor.AnchorPosition
import io.grimoire.reading.anchor.AnchorPrecision
import io.grimoire.reading.anchor.CanonicalDocument
import io.grimoire.reading.anchor.ReadingAnchor
import io.grimoire.reading.storage.ChapterContentPresence
import io.grimoire.reading.storage.ChapterStorageObservation
import io.grimoire.reading.storage.ReadingCheckpointState
import io.grimoire.reading.storage.ReadingSessionBinding
import io.grimoire.reading.storage.encodeReadingCheckpoint
import io.grimoire.reading.sync.QueuedEdit
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SourceFileConsent
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncTransaction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import java.util.Random

/** Time that passes only when a test says so, so that no test depends on how fast the machine is. */
internal class TestClock(var now: Long = 1_767_225_600_000L) : SyncClock {
    private val boot = now - 1_000_000
    override fun wallMillis() = now
    override fun monotonicMillis() = now - boot
}

/**
 * One install of the app as sync sees it: the app's database with the sync tables,
 * the mirror, the store and the engine. Rows are written the way Room writes them.
 */
internal open class LibraryInstall(
    remote: SyncRemote,
    mirrorRandom: Random,
    engineRandom: Random,
    sourcePackageFor: (Long) -> String? = { if (it == LOCAL_SOURCE_ID) LOCAL_PKG else "source" },
    sourceNameFor: (Long) -> String? = { null },
    deferIfChapterActive: (Long, Boolean) -> Boolean = { _, _ -> false },
    fallbackChapterName: (Double?) -> String = LibraryMirror::defaultFallbackChapterName,
    isChapterOpen: (Long) -> Boolean = { false },
    /** The app's version of the database it starts with. */
    version: Int? = null,
    sourceFileConsent: suspend (List<SyncEdit.PutNovel>) -> SourceFileConsent = { edits -> SourceFileConsent(edits.mapTo(HashSet()) { it.novelId }) },
    /** One clock for the triggers, the mirror and the engine. Null is the machine's. */
    clock: TestClock? = null,
) {
    val time: SyncClock = clock ?: SyncClock.SYSTEM
    val database = LibraryDatabase(version, clock?.let { it::wallMillis }).also {
        if (version != 34) SYNC_SCHEMA_CALLBACK.onCreate(it.support)
    }
    val mirror = LibraryMirror(
        random = mirrorRandom,
        clock = time,
        sourcePackageFor = sourcePackageFor,
        sourceNameFor = sourceNameFor,
        deferIfChapterActive = deferIfChapterActive,
        isChapterOpen = isChapterOpen,
        fallbackChapterName = fallbackChapterName,
    )
    val store = SqlSyncStore(database, mirror)
    val engine = SyncEngine("owner", SyncDevice(SyncDevice.Platform.ANDROID, "1.0"), store, remote, time, engineRandom, sourceFileConsent = sourceFileConsent)

    fun install() = runBlocking { database.transaction { mirror.install(it) } }
    fun uninstall() = runBlocking { database.transaction { mirror.uninstall(it) } }

    fun exec(sql: String, vararg args: Any?) = database.sql.execute(sql, args.toList())
    fun long(sql: String, vararg args: Any?): Long? = database.sql.query(sql, args.toList()) { it.long(0) }.firstOrNull()
    fun text(sql: String, vararg args: Any?): String? = database.sql.query(sql, args.toList()) { it.text(0) }.firstOrNull()

    /** Room's `@Upsert`: an insert of every column, or an update of every column. */
    private fun save(table: String, id: Long, columns: List<String>, values: List<Any?>): Long {
        if (id != 0L && long("SELECT 1 FROM `$table` WHERE id = ?", id) != null) {
            exec("UPDATE OR ABORT `$table` SET ${columns.joinToString { "`$it` = ?" }} WHERE `id` = ?", *values.toTypedArray(), id)
            return id
        }
        val named = if (id == 0L) columns else listOf("id") + columns
        val given = if (id == 0L) values else listOf<Any?>(id) + values
        exec(
            "INSERT OR ABORT INTO `$table` (${named.joinToString { "`$it`" }}) VALUES (${named.joinToString { "?" }})",
            *given.toTypedArray(),
        )
        return long("SELECT last_insert_rowid()")!!
    }

    fun save(novel: NovelEntity): Long = save(
        "novels", novel.id, NOVEL_COLUMNS,
        listOf(
            novel.sourceId, novel.url, novel.title, novel.thumbnailUrl, novel.author, novel.description, novel.genres,
            novel.status.toLong(), novel.favorite.flag(), novel.lastUpdated, novel.chapterSortOrder.toLong(), novel.categoryId,
            novel.lastReadAt, novel.lastAccessedAt, novel.rating?.toDouble(), novel.ratingCount?.toLong(),
            novel.userRating?.toLong(), novel.language, novel.readerTextAlign.toLong(), novel.notifyOnNewChapters.flag(),
            novel.notifyOnNewLockedChapters.flag(), novel.autoDownloadNewChapters.flag(), novel.customCoverPath,
            novel.customCoverUrl, novel.overrideTitle, novel.overrideAuthor, novel.overrideDescription,
            novel.overrideStatus?.toLong(), novel.overrideGenres,
        ),
    )

    fun save(chapter: ChapterEntity): Long = save(
        "chapters", chapter.id, CHAPTER_COLUMNS,
        listOf(
            chapter.novelId, chapter.url, chapter.name, chapter.uploadDate, chapter.chapterNumber.toDouble(), chapter.translator,
            chapter.read.flag(), chapter.readProgress.toDouble(), chapter.readAnchorItemIndex.toLong(),
            chapter.readAnchorItemOffset.toLong(), chapter.downloadStatus.toLong(), chapter.queueOrder, chapter.firstReadAt,
            chapter.wordCount.toLong(), chapter.locked.flag(),
        ),
    )

    fun save(category: CategoryEntity): Long = save(
        "categories", category.id, listOf("name", "order", "isDefault", "isHidden"),
        listOf(category.name, category.order.toLong(), category.isDefault.flag(), category.isHidden.flag()),
    )

    /** Notes what a chapter of a source EPUB is known by, as storing the file does. */
    fun identify(chapter: Long, vararg titles: String, listed: Boolean = true) = exec(
        "INSERT OR REPLACE INTO source_chapter_identities (chapterId, text, pictures, titles, listed, others) VALUES (?, ?, '', ?, ?, '')",
        chapter, "text of ${titles.first()}", joinTitles(titles.toList()), listed.flag(),
    )

    /**
     * Stores [book] as the file of a source EPUB, the way `BookImporter` does with Room. With [move] it is the file that
     * the chapters here were made of by an earlier version.
     */
    fun download(novel: NovelEntity, book: ParsedBook, file: SourceAddresses = addressesOf(book), move: Boolean = false): SourceEdition = runBlocking {
        database.transaction { sql ->
            val rows = sql.query("SELECT id, url, name, chapterNumber, read, firstReadAt, readProgress FROM chapters WHERE novelId = ?", listOf(novel.id)) {
                ChapterEntity(id = it.long(0)!!, novelId = novel.id, url = it.text(1)!!, name = it.text(2)!!, chapterNumber = it.double(3)!!.toFloat(),
                    read = it.long(4) == 1L, firstReadAt = it.long(5), readProgress = it.double(6)!!.toFloat())
            }
            val known = sql.query(
                "SELECT k.chapterId, k.text, k.pictures, k.titles, k.listed, k.others FROM source_chapter_identities k JOIN chapters c ON c.id = k.chapterId " +
                    "WHERE c.novelId = ?", listOf(novel.id),
            ) { SourceChapterEntity(it.long(0)!!, it.text(1)!!, it.text(2)!!, it.text(3)!!, it.long(4) == 1L, it.text(5)!!) }.associateBy { it.chapterId }
            SourceEdition.take(sql, novel, rows, known, book, file, same = move).also { edition ->
                for (change in edition.changes) {
                    val id = change.row?.id ?: save(ChapterEntity(novelId = novel.id, url = change.url, name = change.chapter.title, chapterNumber = change.number))
                    exec("UPDATE chapters SET url = ?, name = ?, chapterNumber = ? WHERE id = ?", change.url, change.chapter.title, change.number.toDouble(), id)
                    val content = encodeChapterContent(change.chapter.novelPages())
                    exec("INSERT OR REPLACE INTO chapter_content (chapterId, content, contentVersion) VALUES (?, ?, ?)", id, content.content, content.version)
                    exec("UPDATE chapters SET downloadStatus = 3 WHERE id = ?", id)
                }
                edition.note(sql)
            }
        }
    }

    /**
     * Stores [book] as an earlier version did: the chapters of the reading order it had, at their numbers. Such a device
     * has no more to do with the file.
     */
    fun numbered(novel: NovelEntity, book: ParsedBook, list: List<NumberedChapter> = book.readingOrder().map { NumberedChapter(it.title, it.chapter) }) {
        list.forEachIndexed { n, old ->
            val id = save(ChapterEntity(novelId = novel.id, url = "${novel.url}/$n", name = old.title, chapterNumber = n + 1f, downloadStatus = 3))
            val chapter = old.chapter?.let(book.chapters::get) ?: return@forEachIndexed identify(id, old.title)
            val content = encodeChapterContent(chapter.novelPages())
            exec("INSERT INTO chapter_content (chapterId, content, contentVersion) VALUES (?, ?, ?)", id, content.content, content.version)
            database.sql.put(sourceChapterIdentity(id, chapter, listOf(old.title), ""))
        }
    }

    /** State after registering a page, optionally with a previously saved first paragraph. */
    fun checkpoint(id: Long, anchored: Boolean = true, changedText: Boolean = false) {
        val key = database.sql.query(
            "SELECT n.sourceId,n.url,c.url FROM chapters c JOIN novels n ON c.novelId=n.id WHERE c.id=?", listOf(id),
        ) { ChapterKey(NovelKey(it.long(0)!!, it.text(1)!!), it.text(2)!!) }.single()
        fun document(text: String) = CanonicalDocument.fromPages(key, listOf(NovelPage(0, PageContent.Text(text))))
        val original = document("First paragraph")
        val current = if (changedText) document("An edited paragraph") else original
        val observed = ChapterStorageObservation(key, "phone", "one", ChapterContentPresence.SAVED)
        val binding = ReadingSessionBinding("session", observed, current.logicalRevision)
        val anchor = if (!anchored) null else ReadingAnchor(
            key, original.logicalRevision, AnchorPosition.Block(0, original.blockFingerprint(0), 0, AnchorPrecision.BLOCK_START),
        )
        exec("INSERT OR REPLACE INTO reading_checkpoints (chapterId,state) VALUES (?,?)",
            id, encodeReadingCheckpoint(ReadingCheckpointState(binding, anchor = anchor)))
    }

    /** The reader opens a chapter: the app's history takes it. */
    fun open(novel: Long, url: String, at: Long) = exec(
        "INSERT OR REPLACE INTO reading_history (id, sourcePackage, novelId, novelUrl, novelTitle, chapterUrl, chapterName, chapterNumber, " +
            "openedAt) SELECT (SELECT id FROM reading_history WHERE novelId = n.id AND chapterUrl = ?), 'source', n.id, n.url, n.title, " +
            "?, '', -1, ? FROM novels n WHERE n.id = ?",
        url, url, at, novel,
    )

    /** `id|favorite|categoryId|userRating|overrideTitle|overrideAuthor` of each novel. */
    fun novels(): List<String> = database.sql.query(
        "SELECT id, favorite, categoryId, userRating, overrideTitle, overrideAuthor FROM novels ORDER BY id",
    ) { row -> "${row.long(0)}|${row.long(1)}|${row.long(2)}|${row.long(3)}|${row.text(4)}|${row.text(5)}" }

    /** `id|read|firstReadAt` of each chapter. */
    fun chapters(): List<String> =
        database.sql.query("SELECT id, read, firstReadAt FROM chapters ORDER BY id") { "${it.long(0)}|${it.long(1)}|${it.long(2)}" }

    /** `id|name|order|isHidden` of each category but the default one. */
    fun categories(): List<String> = database.sql.query(
        "SELECT id, name, `order`, isHidden FROM categories WHERE isDefault = 0 ORDER BY id",
    ) { "${it.long(0)}|${it.text(1)}|${it.long(2)}|${it.long(3)}" }

    /** The synced part of the library, with nothing in it that differs between devices. */
    fun library(): List<String> = database.sql.query(
        "SELECT n.url, (SELECT c.name FROM categories c WHERE c.id = n.categoryId AND c.isDefault = 0), n.userRating, " +
            "n.overrideTitle, n.overrideAuthor, n.title FROM novels n WHERE n.favorite = 1 ORDER BY n.url",
    ) { "novel ${it.text(0)}|${it.text(1)}|${it.long(2)}|${it.text(3)}|${it.text(4)}|${it.text(5)}" } + database.sql.query(
        "SELECT name, `order`, isHidden FROM categories WHERE isDefault = 0 ORDER BY name",
    ) { "category ${it.text(0)}|${it.long(1)}|${it.long(2)}" } + database.sql.query(
        "SELECT n.url, c.url, c.read, c.firstReadAt FROM chapters c JOIN novels n ON n.id = c.novelId " +
            "WHERE n.favorite = 1 ORDER BY n.url, c.url",
    ) { "chapter ${it.text(0)}${it.text(1)}|${it.long(2)}|${it.long(3)}" }

    fun notes(): List<String> = database.sql.query("SELECT kind, localId, field FROM sync_changes ORDER BY id") {
        "${it.text(0)} ${it.long(1)} ${it.text(2)}"
    }

    fun categoryId(row: Long): String? = text("SELECT id FROM sync_category_rows WHERE localId = ?", row)

    fun <T> sync(block: suspend SyncTransaction.() -> T): T = runBlocking { store.transaction(block) }

    /** The queue, after a transaction has collected what changed. */
    fun queue(): List<QueuedEdit> = sync { queued(0, 10_000) }
    fun edits(): List<SyncEdit> = queue().map { it.edit }

    /** Nothing waits to be collected or sent, and collecting again changes nothing. */
    fun assertQuiet() {
        assertEquals(emptyList<SyncEdit>(), edits())
        assertEquals(emptyList<String>(), notes())
    }

    private fun Boolean.flag(): Long = if (this) 1 else 0

    companion object {
        val NOVEL_COLUMNS = listOf(
            "sourceId", "url", "title", "thumbnailUrl", "author", "description", "genres", "status", "favorite", "lastUpdated",
            "chapterSortOrder", "categoryId", "lastReadAt", "lastAccessedAt", "rating", "ratingCount", "userRating", "language",
            "readerTextAlign", "notifyOnNewChapters", "notifyOnNewLockedChapters", "autoDownloadNewChapters", "customCoverPath",
            "customCoverUrl", "overrideTitle", "overrideAuthor", "overrideDescription", "overrideStatus", "overrideGenres",
        )
        val CHAPTER_COLUMNS = listOf(
            "novelId", "url", "name", "uploadDate", "chapterNumber", "translator", "read", "readProgress", "readAnchorItemIndex",
            "readAnchorItemOffset", "downloadStatus", "queueOrder", "firstReadAt", "wordCount", "locked",
        )
    }
}
