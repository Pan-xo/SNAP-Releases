package dev.panxo.snap.core

/** Relative order inside one pack. This does not identify episodes on an external service. */
object TorrentEpisodeOrder {
    private val extras = Regex(
        """(?i)(?:^|[^\p{L}\p{N}])(?:ncop|nced|op|ed|pv|cm|sample|trailer|opening|ending|extras?)\d*(?=$|[^\p{L}\p{N}])""",
    )
    private val bareEpisode = Regex("""(?i)(?<![\p{L}\p{N}])E(\d{1,4})(?![\p{L}\p{N}]|\s*[-~]\s*E?\d)""")
    private val absoluteSuffix = Regex("""(?i)(?:\s[-–]\s|\b(?:ep|episode)\s+)(\d{4})(?=\s*(?:\[|\(|$))""")
    private val numberOnly = Regex("""^\[?(\d{1,4})]?$""")
    private val namedEpisode = Regex(
        """(?i)\s[-–]\s(?:s\d{1,2}[\s-]*e\d{1,4}|\d{1,2}x\d{1,4}|(?:ep(?:isode)?\s*|e)?\d{1,4})(?:v\d+)?\s[-–]\s""",
    )
    private val folderSeason = Regex("""(?i)^(?:season[ ._-]*|s)(\d{1,2})$""")

    data class Episode(val title: String, val season: Int?, val number: Int)

    fun episode(path: String): Episode? {
        val name = path.substringAfterLast('/')
        val folder = path.substringBeforeLast('/', "")
        val stem = name.substringBeforeLast('.').replace('.', ' ').replace('_', ' ').trim()
        val episodePrefix = namedEpisode.find(stem)?.let {
            stem.substring(0, it.range.last + 1).trimEnd(' ', '-', '–')
        } ?: stem
        if (extras.containsMatchIn(episodePrefix) || folder.split('/').any { it.equals("extras", ignoreCase = true) })
            return null
        val variant = runCatching { ReleaseVariantParser.parse(episodePrefix) }.getOrNull() ?: return null
        if (episodePrefix != stem && runCatching { ReleaseVariantParser.parse(stem).conflictingEpisodeTokens }
                .getOrDefault(true)) return null
        val parsed = variant.parsed
        if (variant.conflictingEpisodeTokens || parsed.episodeKind != EpisodeKind.REGULAR ||
            parsed.batch || parsed.lastEpisode != null) return null
        val token = if (parsed.firstEpisode == null) {
            bareEpisode.find(episodePrefix) ?: absoluteSuffix.find(episodePrefix) ?: numberOnly.matchEntire(episodePrefix)
        } else null
        val number = parsed.firstEpisode ?: token?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val normalized = ProvisionalAnimeMatcher.normalized(parsed.title)
        val title = if (token == null) normalized else {
            val marker = ProvisionalAnimeMatcher.normalized(token.value)
            normalized.replace(Regex("""\b${Regex.escape(marker)}\b"""), "").trim()
                .replace(Regex("\\s+"), " ")
        }
        val season = parsed.season ?: folder.split('/').asReversed().firstNotNullOfOrNull {
            folderSeason.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()
        }
        return Episode(title.ifBlank { "/$folder" }, season, number.takeIf { it > 0 } ?: return null)
    }

    fun nextIndex(files: List<TorrentFileCandidate>, currentIndex: Int): Int? {
        val current = files.singleOrNull { it.index == currentIndex }?.let { episode(it.path) } ?: return null
        val candidates = files.mapNotNull { file ->
            episode(file.path)?.takeIf {
                it.title == current.title &&
                    (it.season == null) == (current.season == null)
            }?.let { it to file.index }
        }
        val order = compareBy<Episode> { it.season ?: 0 }.thenBy { it.number }
        val next = candidates.map { it.first }.filter { order.compare(it, current) > 0 }.minWithOrNull(order)
            ?: return null
        return candidates.singleOrNull { it.first == next }?.second
    }

    /** Prefer a single unambiguous metadata filename for the requested episode. */
    fun suggestedIndex(files: List<TorrentFileCandidate>, number: Int, scope: MalReleaseScope?): Int? {
        if (number <= 0) return null
        val numbered = files.mapNotNull { file -> episode(file.path)?.let { file.index to it } }
        val inScope = numbered.filter { (_, name) ->
            if (scope == null) name.number == number else {
                val absolute = scope.absoluteEpisodes.first + number - 1
                when (name.season) {
                    scope.season -> name.number == number || name.number == absolute
                    null -> name.number == absolute && absolute in scope.absoluteEpisodes
                    else -> false
                }
            }
        }
        if (scope == null && numbered.mapNotNull { it.second.season }.distinct().size > 1) return null
        return inScope.singleOrNull()?.first
    }
}
