package dev.panxo.snap.core

/**
 * D04/D05 shared-domain boundary. No UI, network, disk, libtorrent or decoder
 * dependencies are created by these value types. The bridge owns the stream;
 * individual decoder adapters must never own or close the torrent session.
 */
enum class EngineSelection { MEDIA3, LIBVLC }

enum class PlaybackFailureKind {
    DECODER_UNSUPPORTED, DEMUX_UNSUPPORTED, SUBTITLE_RENDERER_UNSUPPORTED,
    NETWORK_STALL, NO_PEERS, BAD_SOURCE, SECURITY, UNKNOWN
}

enum class PlaybackPhase {
    IDLE, RESOLVING_FILE, PREPARING, PLAYING, PAUSED, BUFFERING,
    COMPATIBILITY_FAILURE, SWITCHING_ENGINE, FATAL, CLOSED
}

data class PlaybackFailure(
    val kind: PlaybackFailureKind,
    val recoverable: Boolean,
    val evidenceCode: String? = null,
) {
    /** An uncertain IOException, buffering event or peer loss cannot trigger engine fallback. */
    val isCompatibilityFailure: Boolean
        get() = kind == PlaybackFailureKind.DECODER_UNSUPPORTED ||
            kind == PlaybackFailureKind.DEMUX_UNSUPPORTED ||
            kind == PlaybackFailureKind.SUBTITLE_RENDERER_UNSUPPORTED
}

/** Exact selected metadata file. Never select a first/largest file implicitly. */
data class SelectedStreamFile(
    val sourceKey: String,
    val canonicalInfoHash: String,
    val fileIndex: Int,
    val normalizedSafePath: String,
    val byteLength: Long,
    val selectedByUser: Boolean,
    val episodeKey: String? = null,
) {
    init {
        require(Regex("[a-f0-9]{40}").matches(canonicalInfoHash)) {
            "Observed torrent infohash must be lowercase hex"
        }
        require(fileIndex >= 0)
        require(byteLength > 0)
        require(selectedByUser) { "File requires explicit user confirmation" }
        require(PlaybackPolicy.safePath(normalizedSafePath) && PlaybackPolicy.isVideo(normalizedSafePath)) {
            "Unsafe selected torrent metadata path"
        }
        require(sourceKey == "${canonicalInfoHash}.${fileIndex}") {
            "sourceKey must refer to the exact metadata file, not just the anime"
        }
        require(episodeKey == null || episodeKey.isNotBlank())
    }

    /** No endpoint/capability token may appear in logs or domain snapshots. */
    override fun toString(): String =
        "SelectedStreamFile(fileIndex=$fileIndex, byteLength=$byteLength, episodeVerified=${episodeKey != null})"
}

/** Engine track IDs are ephemeral; a language/label/Off preference is portable. */
data class TrackChoice(
    val language: String? = null,
    val label: String? = null,
    val subtitlesOff: Boolean = false,
) {
    init { require(!subtitlesOff || language == null) }
}

data class PlaybackSnapshot(
    val selected: SelectedStreamFile,
    val positionMs: Long,
    val durationMs: Long?,
    val audio: TrackChoice,
    val subtitle: TrackChoice,
    val activeEngine: EngineSelection,
    val phase: PlaybackPhase,
    val userPaused: Boolean,
    val generation: Long,
    val failure: PlaybackFailure? = null,
) {
    init {
        require(positionMs >= 0)
        require(durationMs == null || durationMs >= 0)
        require(generation >= 0)
    }
}

data class PlayerTrack(
    val runtimeKey: String,
    val kind: Kind,
    val language: String?,
    val label: String,
) { enum class Kind { AUDIO, SUBTITLE } }

data class EngineObservation(
    val positionMs: Long,
    val durationMs: Long?,
    val seekable: Boolean,
    val playing: Boolean,
    val buffering: Boolean,
    val failure: PlaybackFailure? = null,
    val bufferedPositionMs: Long? = null,
)

/**
 * Adapter interface implemented by the Android player module only after the
 * D05 verified shared byte-range bridge has passed actual native tests.
 * Commands are serialized by the D04 coordinator; release() is idempotent.
 */
interface PlayerEngine {
    val kind: EngineSelection
    fun prepare(stream: SharedRangeHandle, startPositionMs: Long)
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun tracks(): List<PlayerTrack>
    fun selectAudio(runtimeKey: String?)
    fun selectSubtitle(runtimeKey: String?) // null means Off
    fun snapshot(): EngineObservation
    fun release()
}

/** D05 owns creation, lease accounting and underlying torrent shutdown. */
interface SharedRangeHandle {
    val selected: SelectedStreamFile
    /** Private capability URI; implementations must never log or serialize it. */
    val endpoint: String
    /** Only a real D05 owner authorizes a decoder handoff. */
    val productionLease: Boolean get() = false
    /** End the native owner only once the last decoder closes. */
    fun endPlayback() {}
    /** Same owner is retained with zero active decoders after Media3 releases. */
    fun replacementLeaseAvailable(): Boolean = false
    fun acquireDecoderLease(): AutoCloseable
}

/**
 * Pure one-way compatibility switch gate; a new source requires a new instance
 * after explicit user selection. Never retries from LibVLC back to Media3.
 */
class OneWayFallbackGate {
    private var consumed = false
    val attempted: Boolean get() = consumed

    fun tryEscalate(
        active: EngineSelection,
        failure: PlaybackFailure,
        selectedBefore: SelectedStreamFile,
        selectedNow: SelectedStreamFile,
    ): Boolean {
        if (consumed || active != EngineSelection.MEDIA3 ||
            !failure.isCompatibilityFailure || selectedBefore != selectedNow) return false
        consumed = true
        return true
    }
}
