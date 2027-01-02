package io.grimoire.app.ui.screen.library

import android.content.res.Resources
import android.net.Uri
import io.grimoire.app.R
import io.grimoire.app.data.book.BookImporter
import io.grimoire.app.data.book.StagedBook
import io.grimoire.app.data.library.LibraryAccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal sealed interface BookImportMessage {
    /** [url] is the book's key, to open it with. Without a [title] nothing is told but that the book is here now. */
    data class Imported(val title: String?, val url: String, val alreadyInLibrary: Boolean) : BookImportMessage {
        fun text(resources: Resources): String = when {
            alreadyInLibrary -> resources.getString(R.string.library_import_already_added)
            title == null -> resources.getString(R.string.content_description_in_library)
            else -> resources.getString(R.string.library_import_added, title)
        }
    }

    /**
     * [text] is a localized sentence from [BookImporter]; the raw error only goes to the log. [url] is the key of the
     * book that was not stored, or null when the file could not be read.
     */
    data class Failed(val text: String, val url: String? = null) : BookImportMessage
}

/**
 * A picked file on its way into the library: read, shown for confirmation, stored. On the page of an import whose
 * file is not here, that book is the one [asked] for: its file is stored without a question or a message.
 *
 * The preview names the picked book, which can be one of a hidden category. When those lock, it closes whatever the book
 * is, so that closing tells nothing either. A file picked while they are locked has its preview, also whatever it is.
 */
internal class BookImportFlow(
    private val scope: CoroutineScope,
    private val importer: BookImporter,
    private val access: LibraryAccess,
    private val asked: String? = null,
    private val onStored: (url: String) -> Unit = {},
) {
    // True while the picked file is being read/parsed for the preview.
    private val _staging = MutableStateFlow(false)
    val staging: StateFlow<Boolean> = _staging.asStateFlow()

    // True while a confirmed import is being written to the library.
    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    // True once that import can no longer be left. Before, it may wait for sync.
    private val _writing = MutableStateFlow(false)
    val writing: StateFlow<Boolean> = _writing.asStateFlow()

    // The parsed book awaiting the user's "Add to library" confirmation.
    private val _pending = MutableStateFlow<StagedBook?>(null)
    val pending: StateFlow<StagedBook?> = _pending.asStateFlow()

    private val _message = MutableStateFlow<BookImportMessage?>(null)
    val message: StateFlow<BookImportMessage?> = _message.asStateFlow()

    private var stagingJob: Job? = null
    private var importJob: Job? = null

    init {
        scope.launch {
            access.unlocked.collect { open ->
                val preview = _pending.value
                if (!open && preview != null && preview.url != asked) cancel()
            }
        }
    }

    /** Parse the picked book and surface its metadata for confirmation. */
    fun stage(uri: Uri) {
        if (_staging.value || _pending.value != null) return
        // The page shows why the last file failed until the next one is picked.
        if (asked != null) _message.value = null
        _staging.value = true
        val open = access.unlocked.value
        stagingJob = scope.launch {
            // A lock closes the preview of a book that is still being written. The next file waits for it.
            _importing.first { !it }
            importer.stage(uri).fold(
                onSuccess = {
                    // Locked while it was read.
                    if (it.url != asked && open && !access.unlocked.value) importer.discard(it)
                    else _pending.value = it
                    if (it.url == asked) confirm()
                },
                onFailure = { _message.value = BookImportMessage.Failed(it.message.orEmpty()) },
            )
            _staging.value = false
        }
    }

    /** Stops waiting for the picked book; [BookImporter.stage] lets go of what it has read. */
    fun cancelStaging() {
        stagingJob?.cancel()
        _staging.value = false
    }

    /** Discard the staged book without adding it to the library. */
    fun cancel() {
        // A book being written still needs its file. One that only waits lets go of it when it is cancelled.
        if (!_importing.value) _pending.value?.let(importer::discard)
        else if (!_writing.value) importJob?.cancel()
        _pending.value = null
    }

    /** Persist the staged book as a favorited, just-read local book. */
    fun confirm() {
        val staged = _pending.value ?: return
        if (_importing.value) return
        _importing.value = true
        importJob = scope.launch {
            try {
                _message.value = importer.commit(staged) { _writing.value = true }.fold(
                    onSuccess = { result ->
                        onStored(staged.url)
                        // The message can outlive an unlock. Open goes through the normal PIN prompt.
                        val open = access.isInTheOpen(result.novelId)
                        BookImportMessage.Imported(result.title.takeIf { open }, staged.url, open && result.alreadyInLibrary)
                            .takeIf { staged.url != asked }
                    },
                    onFailure = { BookImportMessage.Failed(it.message.orEmpty(), staged.url) },
                )
                _pending.value = null
            } finally {
                _writing.value = false
                _importing.value = false
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }
}
