package io.github.mhammaddawudi.freeport.core.subs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The V2Ray config carrying the session right now, by name, for the V2Ray tab to show; null when none. */
object ActiveConfig {
    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    fun set(name: String?) {
        _name.value = name
    }
}
