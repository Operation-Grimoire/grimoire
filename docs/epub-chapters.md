# The chapters of an EPUB (Android and Desktop)

**Both apps take the list of chapters of an EPUB, with its titles and addresses, from `EpubBook` in `io.grimoire.reading.epub` of `:reading-core`.** Android's `EpubParser` reads files by it; Desktop's importer follows in its repository. What the text of one document is, and when a document is no chapter, is in [epub-text.md](epub-text.md).

## The list

1. **Finding a file:** by its exact name, else the first name that differs only in case. A directory is no file. An address is read without `?` and `#` and what follows, `%XX` is UTF-8, and `+` stays. A slash at the start means the root of the archive, and the folder of the document when nothing is there.
2. **Package:** the first `rootfile` with a path. Elements count by their name without a namespace prefix. Of two manifest items with one id the last wins. The container, the package and the contents are UTF-8 when their bytes are, else in the encoding they name.
3. **Chapters:** the documents in the order of the spine, also with `linear="no"`. Each file counts once, at its first place, however its name is spelled. A file that is missing, or that shows neither text nor a picture, is no chapter. A page with only a heading or a picture is one.
4. **Contents:** the `nav` of type `toc`, else every `nav`. The NCX only when no entry of these leads to a file in the book. For a `navPoint` only its own `content` and `navLabel` count, not those of a point inside it.
5. **Address:** `epub:sha256:<hash of the file>/<href>` (`EpubChapter.address`). `href` is the target of the first entry of the contents that opens the document, as the link spells it, with its fragment and without a query; without an entry, the document as the package spells it. The form is that of `SyncIds.normalizeEpubChapterHref`.
6. **Title:** `EpubDocument.chapterTitle`. The number of a chapter is its position from 1.

`EpubArchive` reads a file with the limits of both apps: 16 MB for a document, 64 MB for a picture, 1 GB for all.

## The old numbers of source EPUBs

Before this list an EPUB from a source had the addresses `<novel>/0`, `<novel>/1` and so on, and the two apps counted differently. Libraries, accounts and backups hold these numbers.

- `NumberedEpubLists.of(file, app)` gives the list an app made: for each number the file in the archive and every title it had. Null means that the app refused the file, for example for its size. **The two parsers behind it are frozen: they never change, mistakes included.**
- `EpubNumbers.of(file, chapters)` joins both lists to the addresses of the chapters now. An app saves `encode()` with the book when it gives the chapters their lasting addresses, so that the numbers can still be read when the file is gone.
- `chapterAt(number, title, writer)` answers which chapter a record under an old number is about. Null means in doubt, or no chapter now: then nothing may be changed because of it. Give the `writer` when it is known: from `appVersionName` of a backup, the device of the stamp when it is this one, or its platform in the account's list of devices. Without it, chapters with equal titles stay in doubt.
- `isDoubtful(app, number)` tells whether a mark that came from an unknown device may have been meant for another chapter.
- `followedBy` keeps the numbers of both editions when a device takes another one, each only once.

How Android moves its books and reads old numbers is in [sync.md](sync.md), under "Old chapter numbers".

## New pages of a book with reading

A page the old list left out would make a finished book unfinished. `newPagesRead` says which new pages count as read: those whose next old chapter is read, or, when none follows, the last old one before them. An app keeps this on the device and never sends it.

## The test books

`/io/grimoire/reading/epub/epub-chapters.json` in the jar holds 19 small books. **Both apps check their importers against it.** Each has:

| Field | Content |
|---|---|
| `files` | The files by name, in the order of the archive: a string, or `{"base64"}`, or `{"text", "paddedTo"}`, a text with spaces after it up to that many bytes |
| `archive` | Instead of `files`: the whole EPUB as base64, for a file that is damaged |
| `chapters` | `address` (without `epub:sha256:<hash>/`) and `title` of each chapter, or null when the file is refused |
| `oldNumbersPhone`, `oldNumbersComputer` | For each old number the `file`, its `titles` and the `address` of the chapter now, null when it is none. Null for the whole list when that app refused the file |

`EpubTestBook` in the test fixtures reads it for tests in this repository.
