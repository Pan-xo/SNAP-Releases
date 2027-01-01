package dev.panxo.snap.core

import java.text.Normalizer
import java.util.Locale

/** Manual title search: no MAL account or synthetic MAL ID is required. */
data class DirectNyaaSearch(
    val title: String,
    val aliases: List<String> = emptyList(),
    val season: Int? = null,
    val cour: Int? = null,
    val episode: Int? = null,
    val kind: EpisodeKind? = null,
    val allowPartialTitle: Boolean = false,
    val releaseScope: MalReleaseScope? = null,
    val strictSeason: Boolean = false,
    val includeAliasResults: Boolean = false,
) {
    init {
        require(title.isNotBlank() && title.length <= 160)
        require(aliases.size <= 20 && aliases.all { it.isNotBlank() && it.length <= 120 })
        require(season == null || season in 1..99)
        require(cour == null || cour in 1..4)
        require(episode == null || episode in 1..9999)
        require(kind != EpisodeKind.UNKNOWN)
    }
}

data class DirectNyaaMatch(
    val release: NyaaRelease,
    val parsed: ParsedRelease?,
    val relevance: TitleRelevance,
    val score: Int,
    val explanation: String,
) // Always provisional: no selected metadata index, verified episode or local playback key.

/** Pure title-first ranking. No MAL ID is guessed from the title or seeder count. */
object DirectNyaaDiscovery {
    private val hash = Regex("[a-fA-F0-9]{40}")
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val japaneseScript = Regex("[ぁ-ゖァ-ヺ一-龯㐀-䶿]")
    private val seasonMarker = Regex("""(?i)\b(?:season\s*(\d{1,2})|s(\d{1,2}))\b""")
    private val courMarker = Regex("""(?i)\b(?:cour|part)\s*([1-4])\b""")
    private val typeMarker = Regex("""(?i)\b(ova|oad|special|movie|film)\b""")
    private val remakeMarker = Regex("""(?i)\b(remake|reboot)\b""")
    private val yearMarker = Regex("""(?<!\d)(?:19\d{2}|20\d{2})(?!\d)""")
    private val reZeroSpinoff = Regex("""(?i)\b(?:director['’]?s[\s._-]+cut|break[\s._-]+time|petit|memory[\s._-]+snow|frozen[\s._-]+bond|collection)\b""")
    private val seasonRange = Regex("""(?i)\b(?:s\d{1,2}(?:[-+~–]\d{1,2}|\s*(?:[-+~–]|to)\s*s\d{1,2})|seasons\s+\d{1,2})\b""")

    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(punctuation, " ").trim().replace(Regex("\\s+"), " ")

    /** At most four distinct same-provider requests, retaining meaningful alias order. */
    fun plan(context: DirectNyaaSearch): List<String> {
        // Keep MAL's main title and its Japanese-script name inside the query budget,
        // including for cached records that listed English first.
        val aliases = if (context.includeAliasResults) {
            context.aliases.sortedBy { !japaneseScript.containsMatchIn(it) }
        } else context.aliases
        return (listOf(context.title) + aliases)
            .asSequence().map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { it.length in 2..160 }.distinctBy(::norm).take(4).toList()
    }

    private data class Name(
        val base: String, val season: Int?, val cour: Int?,
        val kind: EpisodeKind?, val remake: Boolean, val year: String?,
    )

    private fun descriptor(value: String): Name {
        val s = ReleaseVariantParser.normalizeSeasonLabel(value)
        val season = seasonMarker.find(s)?.groupValues?.drop(1)
            ?.firstOrNull { it.isNotBlank() }?.toIntOrNull()
        val cour = courMarker.find(s)?.groupValues?.get(1)?.toIntOrNull()
        val kind = when (typeMarker.find(s)?.value?.lowercase(Locale.ROOT)) {
            "ova", "oad" -> EpisodeKind.OVA
            "special" -> EpisodeKind.SPECIAL
            "movie", "film" -> EpisodeKind.MOVIE
            else -> null
        }
        val year = yearMarker.find(s)?.value
        val base = norm(s.replace(seasonMarker, " ").replace(courMarker, " ")
            .replace(typeMarker, " ").replace(yearMarker, " "))
        return Name(base, season, cour, kind, remakeMarker.containsMatchIn(s), year)
    }

    private fun scopedEpisodes(
        scope: MalReleaseScope, season: Int?, parsed: ParsedRelease, release: NyaaRelease, exactTitle: Boolean,
    ): IntRange? {
        if (season != null && season != scope.season) return null
        val first = parsed.firstEpisode
        if (first == null) return if (season == scope.season) IntRange.EMPTY else null
        val last = parsed.lastEpisode ?: first
        if (last < first) return null
        val absolute = scope.absoluteEpisodes
        val local = 1..(absolute.last - absolute.first + 1)
        if (season == scope.season && first in local && last in local) return first..last
        if (first !in absolute || last !in absolute) return null
        if (season == null && scope.season == 1 && (first..last) != absolute &&
            (!exactTitle || scope.unmarkedUntil == null ||
                release.publishedAt?.isBefore(scope.unmarkedUntil) != true)) return null
        return (first - absolute.first + 1)..(last - absolute.first + 1)
    }

    private fun match(c: DirectNyaaSearch, r: NyaaRelease): DirectNyaaMatch {
        val scope = c.releaseScope
        val filename = if (scope == null) r.title else r.title.substringBefore('|').replace(
            Regex("""(?i)\brezero\b"""), "Re Zero")
        val variant = runCatching { ReleaseVariantParser.parse(filename) }.getOrNull()
        val parsed = variant?.parsed
        fun result(relevance: TitleRelevance, score: Int, explanation: String) =
            DirectNyaaMatch(r, parsed, relevance, score, explanation)
        if (parsed == null || parsed.title.isBlank()) return if (c.episode == null) {
            result(TitleRelevance.UNCERTAIN, 10, "Unparsed release: inspect the torrent metadata")
        } else result(TitleRelevance.UNRELATED, 0, "Release does not identify an episode")
        val actual = descriptor(parsed.title)
        val official = descriptor(c.title)
        val aliases = (listOf(c.title) + c.aliases + scope?.aliases.orEmpty()).map(::descriptor)
        val exact = aliases.any { it.base.isNotBlank() && it.base == actual.base }
        val minPrefixLength = if (scope == null) 8 else 5
        val prefix = aliases.any { it.base.length >= minPrefixLength && actual.base.startsWith(it.base + " ") }
        val partial = !exact && !prefix && c.allowPartialTitle && c.episode == null &&
            official.base.length >= 5 && " ${official.base} " in " ${actual.base} "
        if (!exact && !prefix && !partial)
            return result(TitleRelevance.UNRELATED, 0, "Different title; manual review only")
        // Some MAL main titles omit the season while another official name
        // spells it out. Use the explicit qualifier when the names agree.
        val aliasSeason = aliases.mapNotNull { it.season }.distinct().singleOrNull()
        val season = scope?.season ?: c.season ?: official.season
            ?: aliasSeason.takeIf { c.includeAliasResults }
        val cour = c.cour ?: official.cour
        val kind = c.kind ?: official.kind
        val actualSeason = parsed.season ?: actual.season
        val actualCour = variant?.cour ?: actual.cour
        val actualKind = parsed.episodeKind.takeUnless { it == EpisodeKind.REGULAR } ?: actual.kind
        val episode = c.episode
        val scopedRange = scope?.let { scopedEpisodes(it, actualSeason, parsed, r, exact) }
        if (scope != null && (scopedRange == null || actualKind != null || reZeroSpinoff.containsMatchIn(filename) ||
                seasonRange.containsMatchIn(filename))) {
            return result(TitleRelevance.UNRELATED, 0, "Release does not identify the selected TV season")
        }
        if (scope == null && c.strictSeason && season != null && actualSeason != season)
            return result(TitleRelevance.UNRELATED, 0, "Release does not identify the selected season")
        if (scope == null && c.strictSeason && c.includeAliasResults && season == null &&
            actualSeason != null && actualSeason > 1)
            return result(TitleRelevance.UNRELATED, 0, "Release explicitly identifies a different season")
        if (scope == null && c.strictSeason && c.includeAliasResults && seasonRange.containsMatchIn(filename))
            return result(TitleRelevance.UNRELATED, 0, "Release spans multiple seasons")
        val showsAbsoluteEpisode = episode != null && episode > 999 && parsed.firstEpisode == null &&
            Regex("""(?i)(?:\s-\s*|\b(?:episode|ep)\s+)$episode(?=\s|\[|\.|$)""").containsMatchIn(r.title)
        val conflict = (variant?.conflictingEpisodeTokens == true) ||
            (season != null && actualSeason != null && season != actualSeason) ||
            (cour != null && actualCour != null && cour != actualCour) ||
            (kind != null && actualKind != null && kind != actualKind) ||
            (official.remake != actual.remake) ||
            (official.year != null && actual.year != null && official.year != actual.year) ||
            (episode != null && if (scopedRange != null) {
                !scopedRange.isEmpty() && episode !in scopedRange
            } else (parsed.firstEpisode?.let {
                episode !in it..(parsed.lastEpisode ?: it)
            } ?: !showsAbsoluteEpisode))
        if (conflict) return result(TitleRelevance.UNRELATED, 0,
            "Conflicting title edition, season, cour, kind or episode")
        if (partial) return result(TitleRelevance.UNCERTAIN, 35,
            "The search phrase matches part of the release title")
        val uncertain = !exact || parsed.batch || parsed.lastEpisode != null || scopedRange?.isEmpty() == true ||
            (scope == null && (season == null) != (actualSeason == null)) ||
            (cour == null) != (actualCour == null) ||
            (kind == null) != (actualKind == null) ||
            official.year != actual.year ||
            (c.episode != null && parsed.firstEpisode == null) ||
            c.episode != null && c.episode > 999
        return if (uncertain) result(TitleRelevance.UNCERTAIN, 55,
            "Possible title, pack or numbering match; select the actual file")
        else result(TitleRelevance.SUITABLE, 95,
            "Matching title qualifiers; episode/file identity not verified")
    }

    fun rank(context: DirectNyaaSearch, releases: List<NyaaRelease>): List<DirectNyaaMatch> =
        // Four RSS queries may return 200 items each; never truncate away the last alias.
        releases.asSequence().take(800)
            .filter { it.infoHash != null && hash.matches(it.infoHash) }
            .map { match(context, it) }
            .groupBy { it.release.infoHash!!.lowercase(Locale.ROOT) }
            .values.map { candidates ->
                candidates.maxWithOrNull(compareBy<DirectNyaaMatch> { it.score }
                    .thenBy { it.release.seeders ?: -1 })!!
            }.sortedWith(compareByDescending<DirectNyaaMatch> {
                when {
                    it.relevance == TitleRelevance.UNRELATED -> 0
                    context.releaseScope != null && context.episode != null && it.release.seeders == 0 -> 1
                    else -> 2
                }
            }.thenByDescending { it.score }
                .thenByDescending { it.release.seeders ?: -1 }
                .thenBy { it.release.infoHash })
            .take(80).toList()
}
