package dev.panxo.snap.core

import kotlin.math.abs

/**
 * File-level identity and duration information supplied by a trusted media probe.
 *
 * [durationMs] must be read from the opened media container, not estimated from
 * a torrent title or an uploader's episode description.
 */
data class PlaybackSource(
    val malAnimeId: Long,
    val episodeNumber: Int,
    val durationMs: Long?,
)

enum class SwitchRejection {
    INVALID_IDENTITY,
    DIFFERENT_ANIME,
    DIFFERENT_EPISODE,
    UNKNOWN_DURATION,
    DIFFERENT_CUT,
}

data class SwitchDecision(
    val allowed: Boolean,
    val rejection: SwitchRejection? = null,
    val durationDifferenceMs: Long? = null,
    val toleranceMs: Long? = null,
)

/**
 * Conservative gate for automatic failover between two release files.
 *
 * Equal episode identities and similar file lengths are necessary conditions,
 * not a guarantee that the releases have identical content or timing. Playback
 * position should be confirmed with the viewer after switching sources.
 */
object SourceSwitchPolicy {
    const val MAX_DURATION_DIFFERENCE_MS = 60_000L
    const val MAX_DURATION_DIFFERENCE_PERCENT = 3

    fun evaluate(current: PlaybackSource, candidate: PlaybackSource): SwitchDecision {
        if (current.malAnimeId <= 0 || candidate.malAnimeId <= 0 ||
            current.episodeNumber <= 0 || candidate.episodeNumber <= 0
        ) {
            return SwitchDecision(false, SwitchRejection.INVALID_IDENTITY)
        }

        if (current.malAnimeId != candidate.malAnimeId) {
            return SwitchDecision(false, SwitchRejection.DIFFERENT_ANIME)
        }
        if (current.episodeNumber != candidate.episodeNumber) {
            return SwitchDecision(false, SwitchRejection.DIFFERENT_EPISODE)
        }

        val currentDuration = current.durationMs
        val candidateDuration = candidate.durationMs
        if (currentDuration == null || candidateDuration == null ||
            currentDuration <= 0 || candidateDuration <= 0
        ) {
            return SwitchDecision(false, SwitchRejection.UNKNOWN_DURATION)
        }

        // Percentage is relative to the currently playing file, never an
        // untrusted value supplied solely by the prospective source.
        val percentageTolerance =
            (currentDuration / 100L) * MAX_DURATION_DIFFERENCE_PERCENT +
                (currentDuration % 100L) * MAX_DURATION_DIFFERENCE_PERCENT / 100L
        val tolerance = minOf(MAX_DURATION_DIFFERENCE_MS, percentageTolerance)
        val difference = abs(currentDuration - candidateDuration)
        if (difference > tolerance) {
            return SwitchDecision(
                allowed = false,
                rejection = SwitchRejection.DIFFERENT_CUT,
                durationDifferenceMs = difference,
                toleranceMs = tolerance,
            )
        }
        return SwitchDecision(
            allowed = true,
            durationDifferenceMs = difference,
            toleranceMs = tolerance,
        )
    }
}
