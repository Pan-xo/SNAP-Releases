package dev.panxo.snap.core

import kotlin.math.sqrt

/** Only moderator-approved, episode-specific mappings can be recommended. */
data class CommunityRelease(
    val infoHash: String,
    val fileIndex: Int,
    val malAnimeId: Long,
    val episodeNumber: Int,
    val approved: Boolean,
    val upvotes: Int,
    val downvotes: Int,
    val reportedIssues: Int,
    val availableSeeders: Int,
)

data class RankedRelease(
    val release: CommunityRelease,
    val confidence: Double,
)

/**
 * Source ranking uses a Wilson lower confidence bound to avoid elevating
 * one-vote releases above those supported by many independent votes.
 *
 * Reports are retained as a moderation signal; they do not automatically
 * suppress releases, since otherwise malicious reports could censor them.
 */
object CommunityRanker {
    fun rank(
        malAnimeId: Long,
        episodeNumber: Int,
        candidates: List<CommunityRelease>,
    ): List<RankedRelease> {
        if (malAnimeId <= 0 || episodeNumber <= 0) return emptyList()

        return candidates.asSequence()
            .filter {
                it.approved &&
                    it.malAnimeId == malAnimeId &&
                    it.episodeNumber == episodeNumber &&
                    it.infoHash.matches(Regex("[0-9a-fA-F]{40}")) &&
                    it.fileIndex >= 0 &&
                    it.upvotes >= 0 &&
                    it.downvotes >= 0 &&
                    it.reportedIssues >= 0
            }
            .map {
                RankedRelease(
                    release = it,
                    confidence = wilsonLowerBound(it.upvotes, it.downvotes),
                )
            }
            .sortedWith(
                compareByDescending<RankedRelease> { it.confidence }
                    .thenByDescending { it.release.availableSeeders.coerceAtLeast(0) }
                    .thenBy { it.release.infoHash.lowercase() }
                    .thenBy { it.release.fileIndex },
            )
            .toList()
    }

    /** Score from 0.0 to 1.0; unrated releases receive 0.0. */
    fun wilsonLowerBound(upvotes: Int, downvotes: Int): Double {
        if (upvotes < 0 || downvotes < 0) return 0.0
        val total = upvotes.toLong() + downvotes.toLong()
        if (total == 0L) return 0.0

        val n = total.toDouble()
        val ratio = upvotes / n
        val z = 1.96
        val zSquared = z * z
        val numerator = ratio + zSquared / (2.0 * n) -
            z * sqrt((ratio * (1.0 - ratio) + zSquared / (4.0 * n)) / n)
        return (numerator / (1.0 + zSquared / n)).coerceIn(0.0, 1.0)
    }
}
