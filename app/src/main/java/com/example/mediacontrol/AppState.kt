package com.example.mediacontrol

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TrackInfo(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val art: Bitmap? = null
)

object AppState {
    private val _track = MutableStateFlow(TrackInfo())
    val track: StateFlow<TrackInfo> = _track.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _timerEndAt = MutableStateFlow(0L)
    val timerEndAt: StateFlow<Long> = _timerEndAt.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    fun updateTrack(value: TrackInfo) {
        _track.value = value
    }

    fun updatePlaying(value: Boolean) {
        _isPlaying.value = value
    }

    fun updateTimerEndAt(value: Long) {
        _timerEndAt.value = value
    }

    fun updateServiceRunning(value: Boolean) {
        _serviceRunning.value = value
    }
}
