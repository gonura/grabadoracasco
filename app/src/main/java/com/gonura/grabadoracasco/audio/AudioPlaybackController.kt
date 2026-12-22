package com.gonura.grabadoracasco.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import com.gonura.grabadoracasco.data.AudioRecordingItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class PlaybackUiState(
    val activeItem: AudioRecordingItem? = null,
    val isPlaying: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val speed: Float = 1.0f
)

class AudioPlaybackController(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)

    private val pollRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer ?: return
            if (mp.isPlaying) {
                _state.update {
                    it.copy(
                        positionMs = mp.currentPosition,
                        durationMs = mp.duration.coerceAtLeast(1)
                    )
                }
                handler.postDelayed(this, 120L)
            }
        }
    }

    fun playOrToggle(item: AudioRecordingItem) {
        val current = _state.value.activeItem
        if (current != null && current.uri == item.uri && mediaPlayer != null) {
            togglePlayPause()
            return
        }

        stopAndRelease()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(context, item.uri)
                prepare()
                try {
                    playbackParams = playbackParams.setSpeed(_state.value.speed)
                } catch (_: Exception) {
                }
                setOnCompletionListener {
                    handler.removeCallbacks(pollRunnable)
                    _state.update { st -> st.copy(isPlaying = false, positionMs = st.durationMs) }
                }
                start()
            }
            mediaPlayer = mp
            _state.update {
                it.copy(
                    activeItem = item,
                    isPlaying = true,
                    positionMs = 0,
                    durationMs = mp.duration.coerceAtLeast(item.durationMs.toInt().coerceAtLeast(1))
                )
            }
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, 120L)
        } catch (_: Exception) {
            stopAndRelease()
        }
    }

    fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        try {
            if (mp.isPlaying) {
                mp.pause()
                handler.removeCallbacks(pollRunnable)
                _state.update { it.copy(isPlaying = false, positionMs = mp.currentPosition) }
            } else {
                mp.start()
                _state.update { it.copy(isPlaying = true) }
                handler.removeCallbacks(pollRunnable)
                handler.postDelayed(pollRunnable, 120L)
            }
        } catch (_: Exception) {
        }
    }

    fun seekTo(ms: Int) {
        val mp = mediaPlayer ?: return
        val clamped = ms.coerceIn(0, mp.duration.coerceAtLeast(0))
        try {
            mp.seekTo(clamped)
            _state.update { it.copy(positionMs = clamped) }
        } catch (_: Exception) {
        }
    }

    fun seekBy(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        seekTo(mp.currentPosition + deltaMs)
    }

    fun cycleSpeed(): Float {
        val currentIdx = speeds.indexOfFirst { it == _state.value.speed }.coerceAtLeast(0)
        val next = speeds[(currentIdx + 1) % speeds.size]
        _state.update { it.copy(speed = next) }
        mediaPlayer?.let { mp ->
            try {
                val wasPlaying = mp.isPlaying
                mp.playbackParams = mp.playbackParams.setSpeed(next)
                if (!wasPlaying && mp.isPlaying) {
                    mp.pause()
                }
            } catch (_: Exception) {
            }
        }
        return next
    }

    fun stopAndRelease() {
        handler.removeCallbacks(pollRunnable)
        try { mediaPlayer?.stop() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        _state.update {
            PlaybackUiState(speed = it.speed)
        }
    }
}
