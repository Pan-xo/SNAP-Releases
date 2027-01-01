package dev.panxo.snap

import java.io.IOException
import java.util.ArrayDeque

internal enum class FranchiseBranch(val label: String) {
    MAIN("Release timeline"),
    ALTERNATE("Alternate versions and universes"),
    CROSSOVER("Crossovers"),
    OTHER("Other related anime");

    companion object {
        fun of(relation: String) = when (relation) {
            "prequel", "sequel", "side_story", "parent_story", "summary", "full_story", "spin_off" -> MAIN
            "alternative_setting", "alternative_version" -> ALTERNATE
            "crossover", "character" -> CROSSOVER
            else -> OTHER
        }
    }
}

internal data class FranchiseEntry(val link: MalAnimeLink, val details: MalAnimeDetails?)

internal class MalFranchise(private val resolve: (Long) -> MalAnimeDetails) {
    private val resolved = mutableMapOf<Long, MalAnimeDetails>()

    data class Timeline(
        val entries: List<FranchiseEntry>,
        val branches: Map<FranchiseBranch, List<MalAnimeLink>>,
        val failure: Exception?,
    )

    fun load(seeds: List<MalAnimeLink>, excluded: Set<Long> = emptySet()): Timeline {
        val pending = ArrayDeque(seeds)
        val entries = linkedMapOf<Long, FranchiseEntry>()
        val branches = mutableMapOf<FranchiseBranch, MutableList<MalAnimeLink>>()
        var failure: Exception? = null
        var networkUnavailable = false
        while (pending.isNotEmpty() && !Thread.currentThread().isInterrupted) {
            val link = pending.removeFirst()
            if (link.id in excluded || link.id in entries) continue
            val details = resolved[link.id] ?: if (networkUnavailable) {
                MalCatalog.cachedDetails(link.id)
            } else try {
                resolve(link.id).also { resolved[link.id] = it }
            } catch (problem: Exception) {
                failure = failure ?: problem
                networkUnavailable = problem is IOException && (problem !is MalApiException || problem.status != 404)
                MalCatalog.cachedDetails(link.id)
            }
            entries[link.id] = FranchiseEntry(link, details)
            for (related in details?.extra?.related.orEmpty()) {
                val branch = FranchiseBranch.of(related.relation)
                if (branch == FranchiseBranch.MAIN) pending.add(related)
                else branches.getOrPut(branch) { mutableListOf() }.add(related)
            }
        }
        val sorted = entries.values.sortedWith(compareBy<FranchiseEntry> {
            it.details?.extra?.startDate?.takeIf(String::isNotBlank) ?: "9999"
        }.thenBy { it.link.title }.thenBy { it.link.id })
        val remaining = branches.mapValues { (_, links) ->
            links.filter { it.id !in excluded && it.id !in entries }.distinctBy { it.id }
        }.filterValues { it.isNotEmpty() }
        return Timeline(sorted, remaining, failure)
    }
}
