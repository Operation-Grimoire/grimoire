# The text of an EPUB chapter (Android and Desktop)

**Everything a reader would see in the document is text of the chapter: once, in the order of the file.** Both apps must get the same letters and the same images. They may cut the text into paragraphs differently.

"Letters" are those of a reading place ([reading-anchors.md](reading-anchors.md)): UTF-16 units that are not white space. An image counts 500.

Which documents are chapters, and their addresses, is in [epub-chapters.md](epub-chapters.md).

The rule is code that both apps can use: package `io.grimoire.reading.epub` in `:reading-core` (`EpubDocument`). It reads documents with the HTML parser of jsoup 1.17.2, not with an XML parser, so that broken documents give the same letters everywhere.

## 1. Which text counts

1. Walk every node of `body`. Every text node counts, whatever holds it: `p`, `div`, `section`, `td`, `dt`, `figcaption`, `pre`, text next to a block, an unknown element. Never pick elements by name.
2. Left out, with everything inside:
   - `script`, `style`, `noscript`, `template`, `iframe`, `title`, and in SVG and MathML `desc`, `metadata`, `defs`, `annotation`, `annotation-xml`;
   - an element with the attribute `hidden`, or with `display: none` or `visibility: hidden` in its own `style` attribute. Split the attribute on `;`, and ignore case, white space and `!important`. What is inside such an element stays hidden, also with `visibility: visible`;
   - `nav`, see rule 4.
3. Everything else stays, also footnotes, page numbers, `aria-hidden`, the readings and brackets of `ruby`, and a copyright notice or licence. Stylesheets are not read, so text hidden only by a CSS class stays. What CSS adds (quotes of `q`, list numbers) is not text. An image's `alt` is not text.
4. `nav` is navigation and is left out. Two exceptions, because then it is a page of the book:
   - in the book's own navigation document (manifest property `nav`), when the reading order has it, the table of contents stays: the `nav` with `epub:type` `toc`, or every `nav` when none has it. It stays also when it has `hidden`, because the book hides it from the page only to show it in a menu;
   - in any document, when nothing else is left. Judge this before the heading (part 4): a page with a heading "Contents" and a `nav`, titled "Contents", has the text "Contents".
5. No character is added, dropped or changed. Soft hyphens and zero-width characters stay in the text. Only white space may change.
6. The bytes are UTF-8 when they are valid UTF-8, whatever the document says. Otherwise the encoding the document names is used. A U+FEFF at the start is not text.

## 2. Paragraphs

Paragraphs do not have to match between the apps. These give a readable page:

- A paragraph ends where a block element starts or ends (`p`, `div`, `li`, `h1` to `h6`, `blockquote`, `dt`, `dd`, `figcaption`, ...). So nested blocks (`blockquote` with `p`, a list in a list) give each text once.
- White space reads as in a browser: a run of it, line breaks of the file too, is one space. `&nbsp;` stays. `pre` keeps its white space.
- `<br>` is a line break inside the paragraph, so verse keeps its lines. Two or more in a row end the paragraph.
- A table row is one paragraph. Its cells are separated by white space. A block inside a cell still ends the paragraph.
- An image or `hr` ends the paragraph before it. `hr` is a separator and counts 0.

## 3. Images

- `<img>` and the SVG `<image>` are the same: one image each, at its place in the text.
- An image counts when its file is in the book, whatever its format, also when the app cannot draw it. One whose file is missing, on the web, or in a `data:` address is no image.
- The address is in `src`, for SVG in `xlink:href` or `href`. Drop `?` and `#` and what follows, read `%XX`, and look for the exact path first and then without regard to case. The same goes for the paths of documents.

## 4. The chapter's title and its heading

1. The title is the label of the first table-of-contents entry for the document that has text. Entries are those of the `toc` nav only. The NCX is used only when the nav has no entry at all.
   - **Where an entry's part begins:** at the outermost ancestor of its element strictly below `body` that either has class `pg-boilerplate` (always counts, even when it holds all text of `body`, as in Project Gutenberg's standalone licence files) or is a `<section>` that does not contain all visible text of `body`; without such an ancestor, at the element itself. If an outer `<section>` wraps the whole text of `body`, it is skipped so it cannot hide story text before a mid-file entry, and any inner qualifying `<section>` or `pg-boilerplate` wrapper is used instead.
   - **"Text before the entry"** is measured by part 1: visible letters before that part-start point (`EpubDocument.lettersBefore(fragment)`). No fragment, or an `id` not found in `body`, means the start (0 letters).
   - **Mid-file contents entry:** when the first contents entry for a document has text before it (`lettersBefore(fragment) > 0`) and an earlier chapter in the reading order was named by the contents, the title is the previous chapter's own plain contents name, then `" · "`, then the entry's label (unless the two labels are identical). When an earlier file had several contents entries, its previous name (`EpubDocument.continuationTitle`) is the last contents entry of that file that has visible text outside headings (`h1`–`h6`) between it and the next entry (or the end of the file); if no entry of that file has any, it is the first entry, which is the name shown in the list. Using the previous chapter's own plain name ensures titles do not grow across several files. Otherwise the entry's label stays as it is.
   - **Fallbacks:** without a contents entry it is the document's first `h1`, `h2` or `h3` with text, then the document's `<title>`, then `"Chapter N"`, where N is its position in the reading order from 1. A heading that is hidden does not count, and hidden text in one is not part of the title. When an earlier chapter in the reading order was named by the contents, the heading fallback skips headings whose part has visible text before it.
2. **A heading at the start that only repeats the title is not text of the chapter**, because the app shows the title itself.
   - "At the start": no text comes before it. An image or a separator may, also between headings in a row.
   - "Heading": `h1` to `h6`. Several in a row count together: "Chapter 1" and "The Start" repeat "Chapter 1: The Start". They are left out from the first one up to the one where the title is complete, or not at all.
   - "Repeats": the same letters and digits in the same order (`Char.isLetterOrDigit`, compared in lower case). White space, punctuation and capitals do not matter. When either side has no letter or digit, nothing is left out.
   - An image inside such a heading stays.
3. **When nothing would be left, the heading stays.** A page with only "Part One" is still a chapter, so both apps list the same chapters.
4. A document with neither text nor image is not a chapter.

## 5. Tests both apps can use

Title "Chapter 1: The Start" in all of them. `/` separates paragraphs.

| Body | Text |
|---|---|
| `<div>one<p>two</p>three</div>` | one / two / three |
| `<blockquote>a<p>b</p></blockquote>` | a / b |
| `<ul><li>a<ul><li>b</li></ul>c</li></ul>` | a / b / c |
| `<table><tr><td>a</td><td>b</td></tr></table>` | a b |
| `<dl><dt>a</dt><dd>b</dd></dl>` | a / b |
| `<h2>CHAPTER 1</h2><h3>The start</h3><p>a</p>` | a |
| `<h2>Chapter 1</h2><p>a</p>` | Chapter 1 / a |
| `<p>a</p><h2>Chapter 1: The Start</h2>` | a / Chapter 1: The Start |
| `<h2>Chapter 1: The Start</h2>` | Chapter 1: The Start |
| `<p>a<span hidden="">b</span></p><nav><a>c</a></nav>` | a |
| `<nav><ol><li>c</li></ol></nav>` | c |
| `<p>a<br/>b<br/><br/>c</p>` | a, line break, b / c |

## 6. Books that are in the library already

**Imported files.** Each app reads the kept original once more and replaces the text of the chapters.

- The key of the book is the hash of its file, and the address of a chapter is the path of its document in the file. Neither depends on the text or on the list, so sync, read marks and history stay, also when a page becomes a chapter, stops being one, or gets another title.
- Rows are updated in place. Their ids are used by other tables: the places read in Incognito, which must never be sent, the saved place, the download state, and what sync still adds.
- The place this device saved moves to the same paragraph of the new text.
- **The synced number is not rewritten.** Writing it would look like a newer reading place and could beat a real one. It is right again as soon as the reader moves.
- A chapter whose document shows nothing any more stays as it was.
- All of a book changes in one transaction. When that fails, the old text stays. The app tries again at a later start, three times in all, and a start that was cut off in the middle counts too.
- The app refuses a book when a document unpacks to more than 16 MB, an image in the text to more than 64 MB, or all of it to more than 1 GB. Only a cover of more than 64 MB is left out. Images are read from the file one by one, when their chapter is stored (`EpubParser.kt`).

**Whole books from a source** (Library Genesis, Z-Library). Their chapters are addressed by number, `<novel address>/<number from 0>`, on every device and in the account. Another list would put a read mark on another chapter, here and on every other device.

- Their list stays the one earlier versions made, also when the book is downloaded again: one entry for each document an earlier version read, two when the file lists it twice, and a document that shows nothing now keeps its number.
- A chapter gets the new text only when it is the same chapter: the stored text is exactly what the earlier version made of that document, or its title is the only one of its kind on both sides. Otherwise it keeps its text.
- For this the result of the earlier parser stays available (`EarlierEpubText.kt` on Android). It also recognises books imported before books were keyed by their file, by the titles and word counts of then and the text that is stored. Without any stored text the file becomes a book of its own.

**A safe way to change the lists of such books later** (not built). Give each chapter a second address that does not depend on the list, the path of its document plus the count of earlier entries with the same path. (1) Both apps first learn to read and send it beside the number. (2) When every app in use knows it, a device that has the file sends the pair of number and path for every chapter, and the service keeps it with the record. (3) Only then a new list is made: each record moves to its path, and numbers are only for display. A device without the file keeps the old list until it has the pairs. Until step 2 is done on all devices the list must not change.
