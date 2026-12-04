package com.mediadeck.app.util.scan

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

object ScannerStateManager {
    private val _isMediaActive = MutableStateFlow(value = false)
    val isMediaActive: StateFlow<Boolean> = _isMediaActive.asStateFlow()

    private val _stopRequested = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val stopRequested: SharedFlow<Unit> = _stopRequested.asSharedFlow()

    fun setMediaActive(active: Boolean) {
        _isMediaActive.value = active
    }

    fun requestStop() {
        _stopRequested.tryEmit(Unit)
    }
}
