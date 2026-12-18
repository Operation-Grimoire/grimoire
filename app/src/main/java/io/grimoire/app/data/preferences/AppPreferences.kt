package io.grimoire.app.data.preferences

import javax.inject.Inject
import javax.inject.Singleton

/** How Grimoire installs and updates extensions from configured repositories. */
enum class ExtensionInstallerMode {
    /** Verify and store read-only `.ext` files inside `filesDir/exts/` with no system prompts. */
    PRIVATE,
    /** Hand downloaded `.apk` files to the Android system package installer. */
    SYSTEM,
}

@Singleton
class AppPreferences @Inject constructor(store: PreferenceStore) {
    // Whether the bundled default extension repo has been seeded. Guards a
    // one-time insert so a user who removes the default repo doesn't get it
    // re-added on the next launch.
    val defaultReposSeeded = store.getBoolean("default_repos_seeded", false)

    // Default PRIVATE: installs and updates extensions inside Grimoire without
    // per-APK system installer prompts. Shared Android APK discovery stays on
    // in both modes.
    val extensionInstaller = store.getEnum(
        key = "extension_installer_mode",
        defaultValue = ExtensionInstallerMode.PRIVATE,
    )
}
