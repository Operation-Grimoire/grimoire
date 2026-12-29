package io.grimoire.app.data.preferences

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grimoire.reading.storage.ReadingPeriod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Automatic reading activity stays out of storage while Incognito is on. It stays on until the reader
 * turns it off, also when the process ends in between, whatever ended it.
 *
 * The switch is known as soon as this object is there, so nothing can be recorded before it is read.
 * That is why it is a file of its own and not a preference, which is read some time after the start. It
 * is in no backup and does not sync.
 *
 * Turning it on takes effect at once and is saved right after. Turning it off is saved first and takes
 * effect then, so nothing is recorded that a restart would call private. The file is only written in the
 * background. The last tap wins, on the screen and in the file.
 *
 * Every period starts anew, even when it goes off and on in the same frame.
 */
@Singleton
class IncognitoManager internal constructor(
    private val saved: IncognitoFile,
    private val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val notSaved: (IOException) -> Unit = {},
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        IncognitoFile(File(context.noBackupFilesDir, "incognito")),
        notSaved = { Log.w("Incognito", "Could not save the switch (${it.javaClass.simpleName})") },
    )

    private val _enabled = MutableStateFlow(saved.isOn())
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _period = MutableStateFlow(ReadingPeriod(_enabled.value))
    val period = _period.asStateFlow()

    /** What the reader last asked for. Differs from [enabled] only while turning it off is being saved. */
    private var wanted = _enabled.value
    /** What the file says. Null after a failure. */
    private var onDisk: Boolean? = _enabled.value
    /** Held for a whole save, and always taken before this object's own lock. */
    private val saving = Any()

    /** The job ends when the file and [enabled] agree with the last switch, or saving failed. */
    fun set(value: Boolean): Job = switch { value }

    fun toggle(): Job = switch { !wanted }

    /** Turning it on may not have been saved. Call it whenever the app is left. */
    fun saveAgain(): Job = background.launch { save() }

    private fun switch(value: () -> Boolean): Job {
        synchronized(this) {
            wanted = value()
            if (wanted) inEffect(true)
        }
        return saveAgain()
    }

    private fun save(): Unit = synchronized(saving) {
        while (true) {
            val value = synchronized(this) {
                if (onDisk == wanted) {
                    inEffect(wanted)
                    return
                }
                wanted
            }
            val failure = try {
                saved.set(value)
                null
            } catch (failure: IOException) {
                notSaved(failure)
                failure
            }
            synchronized(this) {
                onDisk = value.takeIf { failure == null }
                // Ending it unsaved is worse than staying private: a restart would bring it back. So the
                // switch stays on for the reader to see, and the file is made sure of.
                if (failure != null && !value) wanted = true
            }
            // On for this process, until saving works.
            if (failure != null && value) return
        }
    }

    /** Holding this object's lock. */
    private fun inEffect(value: Boolean) {
        if (value == _enabled.value) return
        _period.value = ReadingPeriod(value)
        _enabled.value = value
    }
}

/** Incognito is on as long as this file is there. What is in it does not matter, so it cannot be damaged. */
internal class IncognitoFile(private val file: File) {
    /** Only an answer that there is no such file means off. */
    fun isOn(): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        true
    } catch (_: NoSuchFileException) {
        false
    } catch (_: IOException) {
        true
    }

    /** Returns once the change is on the disk and also survives the device losing power. */
    @Throws(IOException::class)
    fun set(on: Boolean) {
        if (on) {
            FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { it.force(true) }
        } else {
            Files.deleteIfExists(file.toPath())
        }
        // The name is in the directory. Not every file system can sync one, and the change is made by now.
        runCatching { FileChannel.open(file.toPath().parent, StandardOpenOption.READ).use { it.force(true) } }
    }
}
