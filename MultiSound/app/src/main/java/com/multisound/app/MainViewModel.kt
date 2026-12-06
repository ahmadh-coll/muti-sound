package com.multisound.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Player
import com.multisound.app.bluetooth.BluetoothSpeakerManager
import com.multisound.app.data.PlaybackMode
import com.multisound.app.data.Track
import com.multisound.app.player.LocalPlayer
import com.multisound.app.sync.SyncHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {

    val bt = BluetoothSpeakerManager(app)
    val host = SyncHost(app)
    private val local = LocalPlayer(app)

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()

    private val _index = MutableStateFlow(-1)
    val index: StateFlow<Int> = _index.asStateFlow()

    private val _mode = MutableStateFlow(PlaybackMode.BLUETOOTH)
    val mode: StateFlow<PlaybackMode> = _mode.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _selectedBt = MutableStateFlow<Set<String>>(emptySet())
    val selectedBt: StateFlow<Set<String>> = _selectedBt.asStateFlow()

    private val _volume = MutableStateFlow(bt.masterVolume())
    val volume: StateFlow<Float> = _volume.asStateFlow()

    init {
        bt.register()
        local.onIndexChanged = { _index.value = it }
        host.onTrackEnded = { viewModelScope.launch { advanceAfterEnd() } }
        viewModelScope.launch {
            while (true) {
                tick()
                delay(400)
            }
        }
    }

    private fun tick() {
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> {
                val p = local.player
                _playing.value = p.isPlaying
                _positionMs.value = p.currentPosition.coerceAtLeast(0L)
                _durationMs.value = if (p.duration == C.TIME_UNSET) 0L else p.duration
            }
            PlaybackMode.WIFI -> {
                _playing.value = host.isPlaying
                _positionMs.value = host.currentPositionMs()
                _durationMs.value = host.durationMs
            }
        }
    }

    // ---------------------------------------------------------------- playlist

    fun addTracks(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        val added = uris.map { uri ->
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Track(uri, titleOf(ctx, uri))
        }
        _tracks.value = _tracks.value + added
        local.addTracks(added)
        if (_index.value < 0) _index.value = 0
    }

    private fun titleOf(ctx: Context, uri: Uri): String {
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return name?.substringBeforeLast('.') ?: uri.lastPathSegment ?: "Track"
    }

    // ---------------------------------------------------------------- mode

    fun setMode(mode: PlaybackMode) {
        if (mode == _mode.value) return
        if (mode == PlaybackMode.WIFI) local.player.pause() else host.pause()
        _mode.value = mode
        _message.value = null
        tick()
    }

    // ---------------------------------------------------------------- transport

    fun playIndex(i: Int) {
        val track = _tracks.value.getOrNull(i) ?: return
        _index.value = i
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> local.playIndex(i)
            PlaybackMode.WIFI -> {
                if (host.hasConnectedSpeakers()) {
                    _message.value = null
                    _positionMs.value = 0
                    host.play(track.uri, 0)
                } else {
                    _message.value = "Select and connect at least one Wi-Fi speaker first."
                }
            }
        }
    }

    fun togglePlay() {
        if (_tracks.value.isEmpty()) {
            _message.value = "Add some songs first."
            return
        }
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> {
                val p = local.player
                when {
                    p.isPlaying -> p.pause()
                    p.playbackState == Player.STATE_ENDED -> local.playIndex(0)
                    else -> p.play()
                }
            }
            PlaybackMode.WIFI -> when {
                host.isPlaying -> host.pause()
                host.canResume -> host.resume()
                else -> playIndex(maxOf(_index.value, 0))
            }
        }
        tick()
    }

    fun next() {
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> if (local.player.hasNextMediaItem()) local.player.seekToNextMediaItem()
            PlaybackMode.WIFI -> {
                val i = _index.value + 1
                if (i < _tracks.value.size) playIndex(i)
            }
        }
    }

    fun previous() {
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> {
                if (local.player.currentPosition > 3000 || !local.player.hasPreviousMediaItem()) {
                    local.player.seekTo(0)
                } else {
                    local.player.seekToPreviousMediaItem()
                }
            }
            PlaybackMode.WIFI -> {
                val i = _index.value
                if (host.currentPositionMs() > 3000 || i <= 0) playIndex(maxOf(i, 0)) else playIndex(i - 1)
            }
        }
    }

    fun seekTo(ms: Long) {
        when (_mode.value) {
            PlaybackMode.BLUETOOTH -> local.player.seekTo(ms)
            PlaybackMode.WIFI -> {
                val uri = _tracks.value.getOrNull(_index.value)?.uri ?: return
                if (host.isPlaying) host.play(uri, ms) else host.setPausedPosition(ms)
            }
        }
        _positionMs.value = ms
    }

    private fun advanceAfterEnd() {
        if (_mode.value != PlaybackMode.WIFI) return
        val i = _index.value + 1
        if (i < _tracks.value.size) playIndex(i) else host.stop()
    }

    // ---------------------------------------------------------------- Bluetooth selection / volume

    fun toggleBtSelected(address: String) {
        _selectedBt.value = if (address in _selectedBt.value) _selectedBt.value - address else _selectedBt.value + address
    }

    fun setMasterVolume(fraction: Float) {
        bt.setMasterVolume(fraction)
        _volume.value = fraction
    }

    fun refreshVolume() {
        _volume.value = bt.masterVolume()
    }

    override fun onCleared() {
        bt.release()
        host.release()
        local.release()
        super.onCleared()
    }
}
