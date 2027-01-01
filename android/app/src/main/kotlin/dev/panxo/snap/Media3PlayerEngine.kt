package dev.panxo.snap

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.panxo.snap.core.EngineObservation
import dev.panxo.snap.core.EngineSelection
import dev.panxo.snap.core.PlaybackFailure
import dev.panxo.snap.core.PlaybackFailureKind
import dev.panxo.snap.core.PlaybackPhase
import dev.panxo.snap.core.PlaybackSnapshot
import dev.panxo.snap.core.TrackChoice
import dev.panxo.snap.core.PlayerEngine
import dev.panxo.snap.core.PlayerTrack
import dev.panxo.snap.core.SharedRangeHandle
import dev.panxo.snap.core.SelectedStreamFile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real Media3 progressive decoder. Does not instantiate, seed, pause or close
 * libtorrent. All player/surface methods run on Android's main Looper.
 *
 * Decoder switching is deliberately NOT implemented here. A decoder lease
 * may be released without disposing the D05 playback-owner stream; D01/D05
 * must prove that lifetime on Android before automatic switching is enabled.
 */
@OptIn(UnstableApi::class)
internal class Media3PlayerEngine(
    context: Context,
    private val videoHost: FrameLayout,
    private val observer: Observer,
    preacquiredDecoderLease: AutoCloseable? = null,
) : PlayerEngine {
    interface Observer {
        fun onFirstVideoFrame()
        fun onBuffering(buffering: Boolean)
        fun onPlaying(playing: Boolean)
        fun onTracksChanged()
        fun onCompleted()
        fun onError(failure: PlaybackFailure)
    }

    override val kind: EngineSelection = EngineSelection.MEDIA3
    private val released = AtomicBoolean(false)
    private val releaseGate = DecoderReleaseGate()
    private var decoderLease: AutoCloseable? = preacquiredDecoderLease
    private var selectedFile: SelectedStreamFile? = null
    private var explicitSubtitlesOff = false
    private var lastFailure: PlaybackFailure? = null
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView

    init {
        require(Looper.myLooper() == Looper.getMainLooper()) {
            "Media3 adapter must be created on the UI thread"
        }
        // D04 acquires the D05 decoder lease BEFORE entering this constructor.
        // If building ExoPlayer partially allocates native resources and throws,
        // the pre-acquired lease remains intentionally retained (fail-closed).
        player = ExoPlayer.Builder(context).build()
        try {
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!released.get()) observer.onFirstVideoFrame()
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (released.get()) return
                observer.onBuffering(state == Player.STATE_BUFFERING)
                if (state == Player.STATE_ENDED) observer.onCompleted()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!released.get()) observer.onPlaying(isPlaying)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!released.get()) observer.onTracksChanged()
            }

            override fun onPlayerError(error: PlaybackException) {
                // Media3 1.10.1 reports TIMEOUT_OPERATION_RELEASE synchronously
                // from player.release() but returns normally. Record this even
                // after released=true to prohibit LibVLC fallback/new owner.
                if (error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT)
                    releaseGate.onReleaseTimeout()
                if (released.get()) return
                val failure = Media3FailureClassifier.classify(error.errorCode)
                lastFailure = failure
                observer.onError(failure)
            }
        })
        view = createVideoView().apply { player = this@Media3PlayerEngine.player }
        } catch (failure: Throwable) {
            // Best effort cleanup of the captured player. A failed adapter
            // constructor has no positive close ACK: retain the D05 lease.
            runCatching { player.release() }
            throw failure
        }
    }

    private fun createVideoView(): PlayerView {
        // Samsung's Android 12 compositor can crash in BLASTBufferQueue while a codec
        // queues frames to a SurfaceView. TextureView takes the window's render path.
        val samsungAndroid12 = Build.VERSION.SDK_INT in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2 &&
            Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val playerView = if (samsungAndroid12) {
            LayoutInflater.from(videoHost.context)
                .inflate(R.layout.snap_texture_player, videoHost, false) as PlayerView
        } else {
            PlayerView(videoHost.context)
        }
        return playerView.apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            clipChildren = false
            findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)?.clipChildren = false
            subtitleView?.setBottomPaddingFraction(0.08f)
            videoHost.addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
        }
    }

    /** A SurfaceView can retain its old window's bounds after the host is reparented. */
    fun refreshVideoSurface() {
        checkActive()
        val previous = view
        val replacement = createVideoView()
        view = replacement
        PlayerView.switchTargetView(player, previous, replacement)
        videoHost.removeView(previous)
    }

    override fun prepare(stream: SharedRangeHandle, startPositionMs: Long) {
        checkActive()
        check(decoderLease != null && stream.productionLease) {
            "Torrent decoder requires a pre-acquired D05 production lease"
        }
        check(selectedFile == null) { "A decoder is already prepared" }
        val address = Uri.parse(stream.endpoint)
        require(address.scheme == "http" && address.host == "127.0.0.1" &&
            address.port in 1..65535 && !address.path.isNullOrBlank() &&
            address.userInfo == null && address.query == null && address.fragment == null) {
            "Media3 requires a private local range endpoint"
        }
        // Media3 and LibVLC must consume this SAME already-owned URI.
        // Never construct another TorrentPlaybackSession or HTTP listener.
        // Already owned before ExoPlayer constructor/view creation. A failed
        // prepare is cleaned by Activity; never free this lease on its own.
        require(startPositionMs >= 0)
        lastFailure = null
        val localBridge = DefaultHttpDataSource.Factory()
            .setReadTimeoutMs(TorrentPlaybackSession.BRIDGE_READ_TIMEOUT_MS)
        player.setMediaSource(
            ProgressiveMediaSource.Factory(localBridge).createMediaSource(MediaItem.fromUri(address)),
            startPositionMs,
        )
        player.prepare()
        selectedFile = stream.selected
    }

    /** Local content URI is already user-selected; no torrent identity exists. */
    fun prepareLocal(uri: Uri, startPositionMs: Long) {
        checkActive()
        require(uri.scheme == "content" || uri.scheme == "file") {
            "Only user-selected local media can bypass the selected torrent descriptor"
        }
        selectedFile = null
        open(uri, startPositionMs)
    }

    private fun open(uri: Uri, startPositionMs: Long) {
        require(startPositionMs >= 0)
        lastFailure = null
        player.setMediaItem(MediaItem.fromUri(uri), startPositionMs)
        player.prepare()
    }

    /** State requested by the user; distinct from isPlaying during buffering. */
    fun wantsPlayback(): Boolean { checkActive(); return player.playWhenReady }

    fun setPlaybackSpeed(speed: Float): Boolean {
        checkActive()
        if (!player.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) return false
        player.setPlaybackSpeed(speed)
        return true
    }

    fun setVideoZoom(scale: Float) {
        checkActive()
        view.videoSurfaceView?.let { picture ->
            picture.scaleX = scale
            picture.scaleY = scale
        }
    }

    fun videoAspectRatio(): Float? {
        checkActive()
        val size = player.videoSize
        return if (size.height > 0) size.width * size.pixelWidthHeightRatio / size.height else null
    }

    override fun play() { checkActive(); player.play() }
    override fun pause() { checkActive(); player.pause() }
    override fun seekTo(positionMs: Long) {
        checkActive()
        player.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun matchingTrack(runtimeKey: String, kind: PlayerTrack.Kind): Pair<Tracks.Group, Int>? {
        val parts = runtimeKey.split(':')
        if (parts.size != 2) return null
        val groupIndex = parts[0].toIntOrNull() ?: return null
        val trackIndex = parts[1].toIntOrNull() ?: return null
        val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return null
        val expectedType = if (kind == PlayerTrack.Kind.AUDIO) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        return if (group.type == expectedType && trackIndex in 0 until group.length &&
            group.isTrackSupported(trackIndex)) group to trackIndex else null
    }

    override fun tracks(): List<PlayerTrack> {
        checkActive()
        return player.currentTracks.groups.flatMapIndexed { groupIndex, group ->
            val kind = when (group.type) {
                C.TRACK_TYPE_AUDIO -> PlayerTrack.Kind.AUDIO
                C.TRACK_TYPE_TEXT -> PlayerTrack.Kind.SUBTITLE
                else -> return@flatMapIndexed emptyList()
            }
            (0 until group.length).filter { group.isTrackSupported(it) }.map { i ->
                val fmt = group.getTrackFormat(i)
                PlayerTrack("$groupIndex:$i", kind, fmt.language, fmt.label ?: fmt.language ?: "Track ${i + 1}")
            }
        }
    }

    fun selected(runtimeKey: String): Boolean {
        val parts = runtimeKey.split(':')
        if (parts.size != 2) return false
        val group = player.currentTracks.groups.getOrNull(parts[0].toIntOrNull() ?: return false)
            ?: return false
        val index = parts[1].toIntOrNull() ?: return false
        return index in 0 until group.length && group.isTrackSelected(index)
    }

    private fun setTrack(runtimeKey: String, kind: PlayerTrack.Kind) {
        checkActive()
        val (group, index) = requireNotNull(matchingTrack(runtimeKey, kind)) {
            "Selected runtime track is no longer available"
        }
        val type = if (kind == PlayerTrack.Kind.AUDIO) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
    }

    override fun selectAudio(runtimeKey: String?) {
        if (runtimeKey != null) setTrack(runtimeKey, PlayerTrack.Kind.AUDIO)
    }

    override fun selectSubtitle(runtimeKey: String?) {
        checkActive()
        explicitSubtitlesOff = runtimeKey == null
        if (runtimeKey == null) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        } else setTrack(runtimeKey, PlayerTrack.Kind.SUBTITLE)
    }

    override fun snapshot(): EngineObservation {
        checkActive()
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it >= 0L }
        return EngineObservation(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = duration,
            seekable = player.isCurrentMediaItemSeekable,
            playing = player.isPlaying,
            buffering = player.playbackState == Player.STATE_BUFFERING,
            failure = lastFailure,
            bufferedPositionMs = if (player.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)) {
                player.bufferedPosition.takeIf { it >= 0L }
            } else null,
        )
    }

    /**
     * Actual stream track choice (not a portable Media3 integer track ID).
     * A future same-source fallback can resolve language/label in LibVLC.
     * Null episode identity is retained; snapshots never contain loopback URL.
     */
    fun playbackSnapshot(generation: Long, userPaused: Boolean): PlaybackSnapshot? {
        val sourceFile = selectedFile ?: return null
        val obs = snapshot()
        val currentAudio = tracks().firstOrNull {
            it.kind == PlayerTrack.Kind.AUDIO && selected(it.runtimeKey)
        }
        val currentText = tracks().firstOrNull {
            it.kind == PlayerTrack.Kind.SUBTITLE && selected(it.runtimeKey)
        }
        return PlaybackSnapshot(
            selected = sourceFile,
            positionMs = obs.positionMs,
            durationMs = obs.durationMs,
            audio = TrackChoice(language = currentAudio?.language, label = currentAudio?.label),
            subtitle = if (explicitSubtitlesOff) TrackChoice(subtitlesOff = true)
                else TrackChoice(language = currentText?.language, label = currentText?.label),
            activeEngine = EngineSelection.MEDIA3,
            phase = when {
                obs.failure != null -> PlaybackPhase.FATAL
                obs.buffering -> PlaybackPhase.BUFFERING
                userPaused -> PlaybackPhase.PAUSED
                obs.playing -> PlaybackPhase.PLAYING
                else -> PlaybackPhase.PREPARING
            },
            userPaused = userPaused,
            generation = generation,
            failure = obs.failure,
        )
    }

    private fun checkActive() {
        check(!released.get()) { "Decoder was already released" }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        releaseGate.release(
            nativeRelease = {
                view.player = null
                player.release() // May report callback-only release TIMEOUT.
                (view.parent as? ViewGroup)?.removeView(view)
            },
            leaseRelease = {
                decoderLease?.close()
                decoderLease = null
            },
        )
    }
}

/**
 * Classify explicit Media3 decoder/container codes only; normal network stalls,
 * malformed sources, Android resource reclamation, security/DRM and ambiguous
 * failures never grant automatic engine escalation.
 */
internal object Media3FailureClassifier {
    fun classify(errorCode: Int): PlaybackFailure {
        val kind = when (errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
                PlaybackFailureKind.DECODER_UNSUPPORTED
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                PlaybackFailureKind.DEMUX_UNSUPPORTED
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                PlaybackFailureKind.NETWORK_STALL
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ->
                PlaybackFailureKind.BAD_SOURCE
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ->
                PlaybackFailureKind.SECURITY
            else -> PlaybackFailureKind.UNKNOWN
        }
        return PlaybackFailure(kind, recoverable = kind == PlaybackFailureKind.NETWORK_STALL ||
            kind == PlaybackFailureKind.NO_PEERS, evidenceCode = "media3:$errorCode")
    }
}

/**
 * Transitional D04 endpoint borrow. The surrounding PlayerActivity retains
 * ownership of the one torrent/bridge until onStop. Not a D05 refcount proof:
 * do not reuse this interim lease for automatic decoder switching.
 */
internal class BorrowedSelectedStreamHandle(
    override val selected: SelectedStreamFile,
    override val endpoint: String,
) : SharedRangeHandle {
    override fun acquireDecoderLease(): AutoCloseable = AutoCloseable { }
}
