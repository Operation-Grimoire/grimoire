package io.grimoire.app.data.preferences

import io.grimoire.reading.storage.ReadingPeriod
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One process only. Automatic reading activity stays out of storage while Incognito is on.
 * Every switch starts a distinct period, even when two switches happen in the same frame.
 */
@Singleton
class IncognitoManager @Inject constructor() {
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _period = MutableStateFlow(ReadingPeriod(false))
    val period = _period.asStateFlow()

    fun set(value: Boolean) {
        if (value == _enabled.value) return
        _period.value = ReadingPeriod(value)
        _enabled.value = value
    }

    fun toggle() {
        set(!_enabled.value)
    }
}
