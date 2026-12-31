package io.grimoire.app.data.book

import android.content.Context
import android.util.Base64
import androidx.room.Room
import io.grimoire.app.data.download.ChapterImageStore
import io.grimoire.app.data.epub.EpubParser
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.DOWNLOAD_SCHEMA_CALLBACK
import io.grimoire.app.data.local.entity.ChapterEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.data.local.entity.NovelFileEntity
import io.grimoire.app.data.local.entity.decodeChapterContent
import io.grimoire.app.data.local.entity.encodeChapterContent
import io.grimoire.app.data.sync.SYNC_SCHEMA_CALLBACK
import io.grimoire.app.data.sync.SupportSyncSql
import io.grimoire.reading.epub.NumberedEpubLists
import io.grimoire.reading.epub.NumberingApp
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The app's database and book files, with a source EPUB in them as beta 425 left it. */
internal class SourceShelf(
    private val context: Context,
    val database: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .addCallback(DOWNLOAD_SCHEMA_CALLBACK).addCallback(SYNC_SCHEMA_CALLBACK).allowMainThreadQueries().build(),
    /** Those of the app itself, for a test with the whole app. */
    books: File? = null,
) : AutoCloseable {
    private val root = File(context.cacheDir, "shelf-${UUID.randomUUID()}").apply { mkdirs() }
    val files = BookFileStore(books ?: File(root, "books"))
    val images = ChapterImageStore(context)
    val importer = BookImporter(context, database, images, files)
    val sql = SupportSyncSql(database.openHelper.writableDatabase)
    private val novels get() = database.novelDao()
    private val chapters get() = database.chapterDao()

    /** Whether readers besides the one that asks have the book. */
    var inUse = false

    /** One start of the app. */
    fun mover(move: suspend (Long) -> Boolean = importer::moveSource) = SourceBookMover(
        books = { database.sourceChapterDao().numberedBooks() }, file = { novels.original(it)?.storedAs }, move = move, files = files,
        numbers = { database.sourceChapterDao().numbers(it) }, isInUse = { _, _ -> inUse },
    )

    suspend fun novel(url: String = BOOK, favorite: Boolean = true): NovelEntity {
        novels.upsert(NovelEntity(sourceId = SOURCE, url = url, title = "Persuasion", favorite = favorite))
        return novels.getBySourceUrl(SOURCE, url)!!
    }

    /** The [epub] as beta 425 stored it. Before version 44 nothing was [noted] of the texts. */
    suspend fun numbered(epub: ByteArray, url: String = BOOK, noted: Boolean = true): NovelEntity {
        val novel = novel(url)
        val key = newSourceFile()
        val staged = epub.inputStream().use { files.stage(it) }
        files.keep(staged, key)
        val file = files.original(key)!!
        novels.keepOriginal(NovelFileEntity(novel.id, staged.sha256, file.length(), "epub", "application/epub+zip", "book.epub",
            autoUpload = false, uploadAccount = null, storedAs = key))
        val parsed = EpubParser.parse(file, null)
        NumberedEpubLists.of(file, NumberingApp.PHONE)!!.forEachIndexed { n, old ->
            chapters.upsertAll(listOf(ChapterEntity(novelId = novel.id, url = "$url/$n", name = old.titles.first(), chapterNumber = n + 1f, downloadStatus = 3)))
            val row = chapters.getByUrl(novel.id, "$url/$n")!!
            val chapter = parsed.chapters.firstOrNull { it.file == old.file } ?: return@forEachIndexed
            val content = encodeChapterContent(chapter.novelPages())
            sql.execute("INSERT INTO chapter_content (chapterId, content, contentVersion) VALUES (?, ?, ?)", listOf(row.id, content.content, content.version))
            if (noted) sql.put(sourceChapterIdentity(row.id, chapter, old.titles, ""))
        }
        return novel
    }

    suspend fun fetch(epub: ByteArray, url: String = BOOK) = importer.importEpubBytes(epub, SOURCE, url).getOrThrow()
    suspend fun file(novel: NovelEntity) = files.original(novels.original(novel.id)!!.storedAs)!!
    suspend fun rows(novel: NovelEntity) = chapters.getChaptersOnce(novel.id)
    suspend fun listed(novel: NovelEntity) = chapters.getChapterMetadataOnce(novel.id)
    suspend fun text(row: Long) = chapters.getContent(row)?.let(::decodeChapterContent)
    suspend fun hasMoved(novel: NovelEntity) = database.sourceChapterDao().hasLastingAddresses(novel.id)

    /** Another start of the app: the files of the [shelf] before. */
    fun take(shelf: SourceShelf) {
        File(shelf.root, "books").copyRecursively(File(root, "books"), overwrite = true)
        shelf.root.deleteRecursively()
    }

    /** By name, what is read. */
    suspend fun read(novel: NovelEntity) = rows(novel).filter { it.read }.map { it.name }

    /** All that is in the library's tables. */
    fun dump(): String = sql.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'room_%' AND name != 'android_metadata' ORDER BY name") { it.text(0)!! }
        .joinToString("\n") { table ->
            val columns = sql.query("SELECT name FROM pragma_table_info(?)", listOf(table)) { it.text(0)!! }
            table + sql.query("SELECT ${columns.joinToString { "quote(`$it`)" }} FROM `$table`") { row -> columns.indices.joinToString("|") { row.text(it) ?: "" } }.sorted()
        }

    override fun close() {
        database.close()
        root.deleteRecursively()
    }

    companion object {
        const val SOURCE = 44L
        const val BOOK = "/book"

        /** Title to text. One without text is a page with only its heading, which the computer never listed. */
        val PERSUASION = listOf(
            "Persuasion" to "By Jane Austen.", "Volume the First" to "", "Kellynch" to "Sir Walter Elliot.", "Uppercross" to "The Musgroves.",
            "Volume the Second" to "", "Lyme" to "The Cobb.", "Bath" to "Camden Place.",
        )

        /** [spine] has the places of the documents in their reading order. */
        fun epub(pages: List<Pair<String, String>>, picture: String? = null, spine: List<Int> = pages.indices.toList()): ByteArray = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                fun entry(path: String, content: ByteArray) {
                    zip.putNextEntry(ZipEntry(path).apply { time = 0 })
                    zip.write(content)
                    zip.closeEntry()
                }
                fun entry(path: String, content: String) = entry(path, content.toByteArray())
                entry("META-INF/container.xml", "<container><rootfiles><rootfile full-path=\"content.opf\"/></rootfiles></container>")
                entry("content.opf", "<package><metadata><title>Persuasion</title></metadata><manifest><item id=\"nav\" href=\"nav.xhtml\" properties=\"nav\"/>" +
                    pages.indices.joinToString("") { "<item id=\"c$it\" href=\"c$it.xhtml\"/>" } + "</manifest><spine>" +
                    spine.joinToString("") { "<itemref idref=\"c$it\"/>" } + "</spine></package>")
                entry("nav.xhtml", "<nav epub:type=\"toc\">" + pages.withIndex().joinToString("") { (i, page) -> "<a href=\"c$i.xhtml\">${page.first}</a>" } + "</nav>")
                pages.forEachIndexed { i, (title, text) ->
                    entry("c$i.xhtml", "<html><body><h1>$title</h1>" + (if (text.isEmpty()) "" else "<p>$text</p>") +
                        (if (title == picture) "<img src=\"art.png\"/>" else "") + "</body></html>")
                }
                if (picture != null) entry("art.png", Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=", Base64.DEFAULT))
            }
        }.toByteArray()
    }
}
