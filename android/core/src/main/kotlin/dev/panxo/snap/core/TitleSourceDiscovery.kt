package dev.panxo.snap.core

import java.text.Normalizer
import java.util.Locale

/** A selected MAL title is not an episode. All refinements are optional. */
data class TitleSourceContext(
    val requestId: Long,
    val malId: Long,
    val canonicalTitle: String,
    val alternateTitles: List<String> = emptyList(),
    val queryOverride: String? = null,
    val season: Int? = null,
    val cour: Int? = null,
    val episode: Int? = null,
    val mediaKind: EpisodeKind? = null,
    val resolution: Int? = null,
    val language: String? = null,
) {
    init {
        require(requestId >= 0 && malId > 0)
        require(canonicalTitle.isNotBlank() && canonicalTitle.length <= 120)
        require(alternateTitles.size <= 20 && alternateTitles.all { it.isNotBlank() && it.length <= 120 })
        require(queryOverride == null || (queryOverride.isNotBlank() && queryOverride.length <= 160))
        require(season == null || season in 1..99)
        require(cour == null || cour in 1..4)
        // User-entered four-digit episode queries are allowed; parser evidence remains unverified.
        require(episode == null || episode in 1..9999)
        require(mediaKind != EpisodeKind.UNKNOWN)
        require(resolution == null || resolution in setOf(480, 576, 720, 1080, 1440, 2160))
        require(language == null || language in setOf("eng", "jpn"))
    }
}

data class TitleQueryResponse(
    val requestId: Long,
    val query: String,
    val releases: List<NyaaRelease> = emptyList(),
    val failed: Boolean = false,
)
enum class TitleRelevance { SUITABLE, UNCERTAIN, UNRELATED }
enum class TitleDiscoveryState { LOADING, MATCHES, NO_RELEVANT, EMPTY, PARTIAL_FAILURE, ERROR }
data class TitleSourceMatch(
    val release: NyaaRelease,
    val parsed: ParsedRelease?,
    val relevance: TitleRelevance,
    val score: Int,
    val reason: String,
    val matchedAlias: String?,
    val cour: Int?,
    val numberingEvidence: String,
) // No episode key, no REVIEWED status. Metadata/file selection follows.
data class TitleDiscoverySnapshot(
    val requestId: Long,
    val matches: List<TitleSourceMatch>,
    val nextQuery: String?,
    val state: TitleDiscoveryState,
    val attemptedQueries: Int,
)

/** Pure Kotlin. D06 owns HTTP/timeout/cancellation and ignores stale request IDs. */
object TitleSourceDiscovery {
    const val MAX_QUERIES = 4
    private const val MAX_PER_RESPONSE = 120
    private val hash = Regex("[a-fA-F0-9]{40}")
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val seasonWord = Regex("""(?i)\b(?:season\s*(\d{1,2})|(\d{1,2})(?:st|nd|rd|th)\s+season|s(\d{1,2}))\b""")
    private val courWord = Regex("""(?i)\b(?:cour|part)\s*([1-4])\b""")
    private val kindWord = Regex("""(?i)\b(ova|oad|special|movie|film)\b""")
    private val remakeWord = Regex("""(?i)\b(remake|reboot|reimagined)\b""")
    private val yearWord = Regex("""(?<!\d)(?:19\d{2}|20\d{2})(?!\d)""")

    private fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(punctuation, " ").trim().replace(Regex("\\s+"), " ")

    /** Maximum four distinct, bounded queries; never query on each raw keystroke. */
    fun plan(c: TitleSourceContext): List<String> = buildList {
        c.queryOverride?.let(::add)
        if (c.episode != null) add(c.canonicalTitle + " " + c.episode.toString().padStart(2, '0'))
        add(c.canonicalTitle)
        addAll(c.alternateTitles)
    }.asSequence().map { it.trim().replace(Regex("\\s+"), " ") }
        .filter { it.length in 2..160 }.distinctBy(::norm).take(MAX_QUERIES).toList()

    private data class NameInfo(
        val base: String, val season: Int?, val cour: Int?, val kind: EpisodeKind?,
        val remake: Boolean, val years: Set<String>,
    )
    private fun info(title: String): NameInfo {
        val season = seasonWord.find(title)?.groupValues?.drop(1)
            ?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
        val cour = courWord.find(title)?.groupValues?.get(1)?.toIntOrNull()
        val kind = when (kindWord.find(title)?.value?.lowercase(Locale.ROOT)) {
            "ova", "oad" -> EpisodeKind.OVA
            "special" -> EpisodeKind.SPECIAL
            "movie", "film" -> EpisodeKind.MOVIE
            else -> null
        }
        val years = yearWord.findAll(title).map { it.value }.toSet()
        val base = norm(title.replace(seasonWord, " ").replace(courWord, " ")
            .replace(kindWord, " ").replace(yearWord, " "))
        return NameInfo(base, season, cour, kind, remakeWord.containsMatchIn(title), years)
    }
    private fun score(c: TitleSourceContext, release: NyaaRelease): TitleSourceMatch {
        val variant = runCatching { ReleaseVariantParser.parse(release.title) }.getOrNull()
        val p = variant?.parsed
        fun result(rank: TitleRelevance, points: Int, reason: String, alias: String? = null) =
            TitleSourceMatch(release, p, rank, points, reason, alias, variant?.cour,
                variant?.numberingEvidence ?: "unknown")
        if (p == null || p.title.isBlank()) return result(TitleRelevance.UNRELATED, 0, "Unparseable title")
        val canonical = info(c.canonicalTitle)
        val releaseInfo = info(p.title)
        val name = (listOf(c.canonicalTitle) + c.alternateTitles).firstOrNull {
            info(it).base.isNotBlank() && info(it).base == releaseInfo.base
        }
        val manualOverride = name == null && c.queryOverride?.let {
            info(it).base.isNotBlank() && info(it).base == releaseInfo.base
        } == true
        if (name == null && !manualOverride)
            return result(TitleRelevance.UNRELATED, 0, "Different title")
        // A user-entered name can surface a candidate, never verify its MAL identity.
        val knownSeason = c.season ?: if (manualOverride) null else canonical.season
        val knownCour = c.cour ?: if (manualOverride) null else canonical.cour
        val knownKind = c.mediaKind ?: if (manualOverride) null else canonical.kind
        val actualSeason = p.season ?: releaseInfo.season
        val actualCour = variant?.cour ?: releaseInfo.cour
        val actualKind = p.episodeKind.takeUnless { it == EpisodeKind.REGULAR } ?: releaseInfo.kind
        if (variant?.conflictingEpisodeTokens == true ||
            (knownSeason != null && actualSeason != null && knownSeason != actualSeason) ||
            (knownCour != null && actualCour != null && knownCour != actualCour) ||
            (knownKind != null && actualKind != null && knownKind != actualKind) ||
            (!manualOverride && canonical.remake != releaseInfo.remake) ||
            (!manualOverride && canonical.years.isNotEmpty() && releaseInfo.years.isNotEmpty() &&
                canonical.years != releaseInfo.years) ||
            (c.episode != null && p.firstEpisode != null &&
                c.episode !in p.firstEpisode..(p.lastEpisode ?: p.firstEpisode)) ||
            (c.resolution != null && p.resolution != null && c.resolution != p.resolution) ||
            (c.language != null && p.languages.isNotEmpty() && c.language !in p.languages)
        ) return result(TitleRelevance.UNRELATED, 0, "Conflicting edition/season/cour/kind/episode/filter", name)
        val uncertain = manualOverride ||
            (knownSeason == null) != (actualSeason == null) ||
            (knownCour == null) != (actualCour == null) ||
            (knownKind == null) != (actualKind == null) ||
            (!manualOverride && canonical.years != releaseInfo.years) ||
            (c.episode != null && p.firstEpisode == null) ||
            (c.resolution != null && p.resolution == null) ||
            (c.language != null && p.languages.isEmpty()) ||
            p.batch || p.lastEpisode != null
        return if (uncertain) result(TitleRelevance.UNCERTAIN, 55,
            "Provisional match requires manual review of the title, numbering and file", name ?: c.queryOverride)
        else result(TitleRelevance.SUITABLE, if (name == c.canonicalTitle) 100 else 94,
            "Known title/qualifiers agree; torrent file still unverified", name)
    }

    /** Evaluate every completed query; unrelated nonempty responses cannot suppress next alias. */
    fun evaluate(c: TitleSourceContext, responses: List<TitleQueryResponse>): TitleDiscoverySnapshot {
        val queries = plan(c)
        val planned = queries.map(::norm).toSet()
        val accepted = responses.asSequence().filter {
            it.requestId == c.requestId && norm(it.query) in planned
        }.distinctBy { norm(it.query) }.toList()
        val matches = accepted.asSequence().filterNot { it.failed }
            .flatMap { it.releases.asSequence().take(MAX_PER_RESPONSE) }
            .filter { it.infoHash != null && hash.matches(it.infoHash) }
            .map { score(c, it) }
            .groupBy { it.release.infoHash!!.lowercase(Locale.ROOT) }
            .map { (_, options) -> options.maxWithOrNull(compareBy<TitleSourceMatch> { it.score }
                .thenBy { it.release.seeders ?: -1 })!! }
            .sortedWith(compareByDescending<TitleSourceMatch> { it.score }
                .thenByDescending { it.release.seeders ?: -1 }
                .thenBy { it.release.infoHash }).take(80).toList()
        val tried = accepted.map { norm(it.query) }.toSet()
        val next = if (matches.any { it.relevance == TitleRelevance.SUITABLE }) null
            else queries.firstOrNull { norm(it) !in tried }
        val successes = accepted.count { !it.failed }
        val failures = accepted.size - successes
        val state = when {
            matches.any { it.relevance != TitleRelevance.UNRELATED } -> TitleDiscoveryState.MATCHES
            failures > 0 && successes == 0 && next == null -> TitleDiscoveryState.ERROR
            failures > 0 && next == null -> TitleDiscoveryState.PARTIAL_FAILURE
            matches.isNotEmpty() -> TitleDiscoveryState.NO_RELEVANT
            accepted.isEmpty() || next != null -> TitleDiscoveryState.LOADING
            else -> TitleDiscoveryState.EMPTY
        }
        return TitleDiscoverySnapshot(c.requestId, matches, next, state, accepted.size)
    }
}
