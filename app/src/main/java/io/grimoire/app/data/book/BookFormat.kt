package io.grimoire.app.data.book

import java.util.Locale

enum class BookFormat(val extension: String) {
    EPUB("epub"),
    TXT("txt"),
}

internal val BOOK_MIME_TYPES = arrayOf(
    "application/epub+zip",
    "application/zip",
    "text/plain",
    "application/octet-stream",
)

internal fun detectBookFormat(mimeType: String?, fileName: String?): BookFormat {
    val extension = fileName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
    when (extension) {
        BookFormat.EPUB.extension -> return BookFormat.EPUB
        BookFormat.TXT.extension -> return BookFormat.TXT
    }

    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    return when {
        mime == "application/epub+zip" || mime == "application/zip" -> BookFormat.EPUB
        mime?.startsWith("text/") == true -> BookFormat.TXT
        else -> throw UnreadableBookException(BookImportFailure.UNSUPPORTED_FILE, "Neither an EPUB nor a TXT: $extension, $mime")
    }
}
