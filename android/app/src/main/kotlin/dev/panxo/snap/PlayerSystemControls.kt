package dev.panxo.snap

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock

/** The Android controls follow the active decoder and never own playback or its torrent. */
internal class PlayerSystemControls(
    context: Context,
    callback: MediaSession.Callback,
    handler: Handler,
) : AutoCloseable {
    private val session = MediaSession(context, "SNAP").apply { setCallback(callback, handler) }
    private var publishedVideo: Pair<String, Long>? = null

    fun update(
        title: String, duration: Long, position: Long, speed: Float,
        playing: Boolean, buffering: Boolean, seekable: Boolean, finished: Boolean,
    ) {
        val video = title to duration
        if (publishedVideo != video) {
            publishedVideo = video
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
                .build())
        }
        val state = when {
            finished -> PlaybackState.STATE_STOPPED
            buffering -> PlaybackState.STATE_BUFFERING
            playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val transport = if (finished) 0L else
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
        val seek = if (seekable && !finished)
            PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        else 0L
        session.setPlaybackState(PlaybackState.Builder().setActions(transport or seek)
            .setState(state, position, if (state == PlaybackState.STATE_PLAYING) speed else 0f,
                SystemClock.elapsedRealtime()).build())
        if (!session.isActive) session.isActive = true
    }

    override fun close() {
        session.isActive = false
        session.release()
    }
}
