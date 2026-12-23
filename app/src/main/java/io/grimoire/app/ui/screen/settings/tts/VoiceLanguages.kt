package io.grimoire.app.ui.screen.settings.tts

import io.grimoire.app.util.ContentLanguages

/**
 * The languages worth choosing a voice for: the ones of the library, the ones that have a
 * voice already and the one of the device. [customized] holds the keys of the voice maps.
 */
internal fun voiceLanguages(library: List<String>, customized: Set<String>, device: String): List<String> {
    val named = (library + customized + device).mapNotNull { token ->
        val name = token.trim()
        val language = ContentLanguages.parse(name)
        when {
            language == null -> name.takeIf { it.isNotEmpty() }
            language in ContentLanguages.SELECTABLE -> language.displayName
            else -> null
        }
    }
    return named.distinctBy(ContentLanguages::voiceKey).sorted()
}

/** Every language there is, for a novel that is not in the library yet. */
internal fun allVoiceLanguages(shown: List<String>): List<String> =
    (ContentLanguages.ALL + shown).distinctBy(ContentLanguages::voiceKey).sorted()
