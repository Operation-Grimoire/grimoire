package io.grimoire.app.extension

import io.grimoire.app.data.local.entity.RepoEntity
import io.grimoire.app.extension.repo.RemoteExtension
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.nio.file.Files
import java.io.File
import java.security.MessageDigest

/** A single signed-in session. Manual installs have no owner. */
class ExtensionInstallSession {
    internal val job = SupervisorJob()
}

fun interface InstallGuard {
    operator fun invoke(): Boolean
    fun updates(): Flow<Unit> = emptyFlow()
}

internal class StaleInstall : Exception()

internal data class InstallSelection(
    val entry: RemoteExtension,
    val repo: RepoEntity,
    val reinstall: Boolean,
    val system: Boolean,
    val guard: InstallGuard = InstallGuard { true },
    val session: ExtensionInstallSession? = null,
    val owner: Any = Any(),
    val mutation: io.grimoire.app.data.sync.ExtensionMutation? = null,
) {
    fun isCurrent() = session?.job?.isActive != false && guard()
    fun requireCurrent() {
        if (!isCurrent()) throw StaleInstall()
    }
}

/** A single in-memory decision. It never authorizes another repository or key. */
internal data class SigningGroup(val url: String, val signer: String)

internal data class StagedExtension(
    val selection: InstallSelection,
    val file: File,
    val digest: String,
    val signer: String,
) {
    val group get() = SigningGroup(repo.indexUrl, signer)
    val entry get() = selection.entry
    val repo get() = selection.repo

    fun checkIdentity(currentSigner: String?) {
        if (Files.isSymbolicLink(file.toPath()) || currentSigner != signer || file.sha256() != digest) {
            throw ExtensionInstallException(ExtensionInstallFailureReason.HASH_MISMATCH, "Staged APK changed")
        }
    }
}

internal fun File.sha256(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}
