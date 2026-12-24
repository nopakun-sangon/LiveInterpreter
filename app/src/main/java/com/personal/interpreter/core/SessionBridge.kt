package com.personal.interpreter.core

import com.personal.interpreter.data.LiveCaptionState
import com.personal.interpreter.data.TranslationItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object SessionBridge {
    private val _captionState = MutableStateFlow(LiveCaptionState())
    val captionState: StateFlow<LiveCaptionState> = _captionState.asStateFlow()

    private val _items = MutableStateFlow<List<TranslationItem>>(emptyList())
    val items: StateFlow<List<TranslationItem>> = _items.asStateFlow()

    @Volatile
    var onTogglePauseFromOverlay: (() -> Unit)? = null

    @Volatile
    var onAdjustPopupFontScale: ((Float) -> Unit)? = null

    fun updateState(transform: (LiveCaptionState) -> LiveCaptionState) {
        _captionState.update(transform)
    }

    fun appendItem(item: TranslationItem) {
        _items.update { it + item }
    }

    fun updateItem(itemId: Long, transform: (TranslationItem) -> TranslationItem) {
        _items.update { list ->
            list.map { if (it.id == itemId) transform(it) else it }
        }
    }

    fun setItems(items: List<TranslationItem>) {
        _items.value = items
    }

    fun clearItems() {
        _items.value = emptyList()
    }
}
