package dev.panxo.snap.core

/** Preflight D07's strict title-first request bounds before Android constructs a query. */
data class MalSourceNames(val title: String, val aliases: List<String>)

object MalSourceInputPolicy {
    const val MAX_EPISODE_REFINEMENT = 9999
    private const val MAX_TITLE_LENGTH = 120

    fun names(title: String, aliases: List<String>): MalSourceNames? {
        val canonical = title.trim()
        if (canonical.length !in 1..MAX_TITLE_LENGTH) return null
        val safe = aliases.asSequence().map(String::trim)
            .filter { it.isNotEmpty() && it.length <= MAX_TITLE_LENGTH && it != canonical }
            .distinct().take(20).toList()
        return MalSourceNames(canonical, safe)
    }

    fun episodeAllowed(value: Int?, knownTotal: Int?): Boolean =
        value == null || (value in 1..MAX_EPISODE_REFINEMENT &&
            MalCatalogPolicy.episodeAllowed(value, knownTotal))
}
