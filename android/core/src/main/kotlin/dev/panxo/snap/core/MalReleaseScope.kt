package dev.panxo.snap.core

import java.time.Instant

/** Broadcast numbering verified against the show's published episode lists. */
data class MalReleaseScope(
    val season: Int,
    val absoluteEpisodes: IntRange,
    val sharedTitle: String,
    val aliases: List<String>,
    val unmarkedUntil: Instant? = null,
    val episodeQueryTitle: String = sharedTitle,
) {
    fun sharedTerm(episode: Int?): String =
        if (episode != null) {
            "$episodeQueryTitle ${episode.toString().padStart(2, '0')}"
        } else sharedTitle

    companion object {
        private val reZeroNames = listOf(
            "Re Zero kara Hajimeru Isekai Seikatsu", "Re Zero Starting Life in Another World", "Re Zero",
        )

        fun forAnime(malId: Long): MalReleaseScope? = when (malId) {
            31240L -> MalReleaseScope(1, 1..25, "Re Zero S01", reZeroNames,
                Instant.parse("2020-01-01T00:00:00Z"), episodeQueryTitle = "Re Zero")
            // The official series episode numbers for season 3 are #51–66.
            54857L -> MalReleaseScope(3, 51..66, "Re Zero 3rd Season", reZeroNames)
            else -> null
        }
    }
}
