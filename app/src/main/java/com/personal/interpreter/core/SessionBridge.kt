package com.personal.interpreter.core

import com.personal.interpreter.data.LiveCaptionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object SessionBridge {
    private val _captionState = MutableStateFlow(LiveCaptionState())
    val captionState: StateFlow<LiveCaptionState> = _captionState.asStateFlow()

    @Volatile
    var onTogglePauseFromOverlay: (() -> Unit)? = null

    @Volatile
    var onStopFromOverlay: (() -> Unit)? = null

    @Volatile
    var onPopupClosed: (() -> Unit)? = null

    fun updateState(transform: (LiveCaptionState) -> LiveCaptionState) {
        _captionState.update(transform)
    }
}

