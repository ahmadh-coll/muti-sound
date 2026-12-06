package com.multisound.app.player

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.multisound.app.data.Track

/** Plays the playlist through the phone's normal audio route (speaker, headphones or Bluetooth). */
class LocalPlayer(context: Context) {

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    var onIndexChanged: ((Int) -> Unit)? = null

    init {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                onIndexChanged?.invoke(player.currentMediaItemIndex)
            }
        })
    }

    fun addTracks(tracks: List<Track>) {
        player.addMediaItems(tracks.map { MediaItem.fromUri(it.uri) })
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    fun playIndex(index: Int) {
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.seekTo(index, 0)
        player.play()
    }

    fun release() {
        player.release()
    }
}
