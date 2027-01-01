package dev.panxo.snap.core

import java.text.Normalizer
import java.util.Locale

/** Local discovery is always provisional until independently adjudicated. */
enum class EpisodeKind { REGULAR, SPECIAL, OVA, MOVIE, UNKNOWN }

data class ParsedRelease(
    val filename: String,
    val title: String,
    val group: String?,
    val season: Int?,
    val firstEpisode: Int?,
    val lastEpisode: Int?,
    val episodeKind: EpisodeKind,
    val resolution: Int?,
    val languages: Set<String>,
    val batch: Boolean,
    val format: String?,
)

data class AnimeAliasIndexEntry(
    val malId: Long,
    val names: Set<String>,
    val knownSeason: Int? = null,
)

data class ProvisionalMatch(
    val malId: Long,
    val firstEpisode: Int?,
    val lastEpisode: Int?,
    val season: Int?,
    val kind: EpisodeKind,
    val confidence: Double,
    val reason: String,
)

/**
 * Conservative, dependency-free fallback for immediate local discovery.
 * Uses no external network calls. It deliberately cannot confirm MAL IDs,
 * canonical seasons, runtimes or episode numbering on its own.
 *
 * A future licensed Kotlin Anitomy/Aniparse adapter can implement the same
 * ParsedRelease contract without changing downstream matching/ranking.
 */
object ReleaseFilenameParser {
    private val videoExtension = Regex("""\.(mkv|mp4|webm|avi|m4v)$""", RegexOption.IGNORE_CASE)
    private val leadingGroup = Regex("""^\[([^\[\]]{1,70})\]\s*""")
    private val resolutionPattern = Regex("""(?i)\b(480|576|720|1080|1440|2160)p\b""")
    private val seasonEpisode = Regex("""(?i)\bS(\d{1,2})[\s._-]*E(\d{1,3})(?:\s*[-~]\s*E?(\d{1,3}))?\b""")
    private val seasonLabel = Regex("""(?i)\b(?:season|saison)\s*(\d{1,2})\b""")
    private val episodeLabel = Regex("""(?i)\b(?:ep(?:isode)?[.\s#:_-]*)(\d{1,3})(?:\s*[-~]\s*(\d{1,3}))?\b""")
    private val trailingEpisode = Regex("""(?i)(?:\s[-–]\s|\s+)(\d{1,3})(?:\s*[-~]\s*(\d{1,3}))?(?=\s*(?:\(|\[|$))""")
    private val kindMarker = Regex("""(?i)\b(ova|oad|special|sp|movie)\b""")
    private val batchMarker = Regex("""(?i)\b(batch|complete|season\s+\d+\s+pack)\b""")
    private val metadataTag = Regex("""\[[^\]]{0,100}]|\([^)]{0,100}\)""")
    private val trailingLanguage = Regex(
        """(?i)(?:\s+(?:english|eng|dubbed|japanese|jpn|jap|dual\s+audio|multi\s+audio))+$""",
    )
    private val codecTag = Regex("""(?i)\b(?:x26[45]|h[.]?26[45]|hevc|av1|aac|flac|10bit|8bit|multi.sub)\b""")
    private val whitespace = Regex("""\s+""")

    fun parse(filename: String): ParsedRelease {
        require(filename.isNotBlank() && filename.length <= 320)
        val cleanName = filename.substringAfterLast('/').substringAfterLast('\\')
        val format = videoExtension.find(cleanName)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        var stem = cleanName.replace(videoExtension, "")
        val group = leadingGroup.find(stem)?.groupValues?.get(1)
        if (group != null) stem = stem.substringAfter(leadingGroup.find(stem)!!.value)
        val resolution = resolutionPattern.find(stem)?.groupValues?.get(1)?.toInt()
        val untagged = stem.replace(metadataTag, " ").replace(codecTag, " ")
            .replace(Regex("""[._]"""), " ").replace(whitespace, " ").trim()
        // A language word in the title is part of the title. Treat it as metadata
        // only inside a tag or when it follows an identifiable episode suffix.
        val languageSuffix = trailingLanguage.find(untagged)?.takeIf { suffix ->
            val before = untagged.substring(0, suffix.range.first)
            listOf(seasonEpisode, episodeLabel, trailingEpisode).any { pattern ->
                pattern.findAll(before).any { it.range.last == before.lastIndex }
            }
        }
        val trimmed = languageSuffix?.let { untagged.substring(0, it.range.first) } ?: untagged
        val languageTags = metadataTag.findAll(stem).joinToString(" ") { it.value } +
            " " + languageSuffix?.value.orEmpty()
        val languages = buildSet {
            if (Regex("""(?i)\b(?:english|eng|dubbed)\b""").containsMatchIn(languageTags)) add("eng")
            if (Regex("""(?i)\b(?:japanese|jpn|jap)\b""").containsMatchIn(languageTags)) add("jpn")
            if (Regex("""(?i)\b(?:dual[\s._-]*audio|multi[\s._-]*audio)\b""").containsMatchIn(languageTags)) {
                add("eng"); add("jpn")
            }
        }
        val kind = when (kindMarker.find(stem)?.groupValues?.get(1)?.lowercase(Locale.ROOT)) {
            "ova", "oad" -> EpisodeKind.OVA
            "sp", "special" -> EpisodeKind.SPECIAL
            "movie" -> EpisodeKind.MOVIE
            else -> EpisodeKind.REGULAR
        }
        val explicit = seasonEpisode.find(stem)
        val labelled = if (explicit == null) episodeLabel.find(stem) else null
        val tail = if (explicit == null && labelled == null) trailingEpisode.find(trimmed) else null
        val first = (explicit ?: labelled ?: tail)?.groupValues?.get(if (explicit != null) 2 else 1)?.toIntOrNull()
        val end = (explicit ?: labelled ?: tail)?.let { match ->
            match.groupValues.getOrNull(if (explicit != null) 3 else 2)?.toIntOrNull()
        }
        val season = explicit?.groupValues?.get(1)?.toIntOrNull()
            ?: seasonLabel.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
        val pack = batchMarker.containsMatchIn(stem) || (first != null && end != null && end > first)
        // Remove matched metadata and episode suffix, but avoid removing anime
        // titles that happen to contain numbers mid-title.
        var title = trimmed
        title = title.replace(seasonEpisode, " ")
            .replace(episodeLabel, " ")
            .replace(seasonLabel, " ")
            .replace(kindMarker, " ")
            .replace(batchMarker, " ")
            .replace(resolutionPattern, " ")
        if (tail != null) title = title.replace(trailingEpisode, " ")
        title = title.replace(whitespace, " ").trim(' ', '-', '_')
        return ParsedRelease(
            filename = cleanName, title = title, group = group,
            season = season, firstEpisode = first, lastEpisode = end,
            episodeKind = kind, resolution = resolution,
            languages = languages, batch = pack, format = format,
        )
    }
}

object ProvisionalAnimeMatcher {
    private val punctuation = Regex("""[^\p{L}\p{N}]+""")

    fun normalized(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .replace(punctuation, " ")
            .trim().replace(Regex("""\s+"""), " ")

    private fun titleScore(left: String, right: String): Double {
        val a = normalized(left)
        val b = normalized(right)
        if (a.isBlank() || b.isBlank()) return 0.0
        if (a == b) return 1.0
        if ((a.startsWith("$b ") || b.startsWith("$a ")) && minOf(a.length, b.length) >= 8) return 0.78
        return 0.0 // No fuzzy mismatch that may select the wrong anime.
    }

    /**
     * Reject close title collisions and season mismatches. All returned
     * matches remain provisional regardless of confidence.
     */
    fun match(release: ParsedRelease, entries: List<AnimeAliasIndexEntry>): ProvisionalMatch? {
        if (release.title.isBlank() || release.episodeKind == EpisodeKind.UNKNOWN) return null
        val scored = entries.asSequence().filter { it.malId > 0 && it.names.isNotEmpty() }
            .map { entry -> entry to entry.names.maxOf { titleScore(release.title, it) } }
            .filter { it.second >= 0.78 }
            .sortedWith(compareByDescending<Pair<AnimeAliasIndexEntry, Double>> { it.second }
                .thenBy { it.first.malId })
            .toList()
        val top = scored.firstOrNull() ?: return null
        if (scored.drop(1).any { it.first.malId != top.first.malId && top.second - it.second < 0.20 }) {
            return null
        }
        if (release.season != null && top.first.knownSeason != null &&
            release.season != top.first.knownSeason) return null
        if (release.firstEpisode == null && !release.batch && release.episodeKind == EpisodeKind.REGULAR) return null
        if (release.lastEpisode != null && (release.firstEpisode == null ||
                    release.lastEpisode < release.firstEpisode)) return null

        val uncertain = release.batch || release.firstEpisode == null ||
            release.episodeKind != EpisodeKind.REGULAR ||
            (release.season == null && top.first.knownSeason != null)
        val confidence = (top.second * (if (uncertain) 0.76 else 0.90))
            .coerceIn(0.0, 0.90)
        return ProvisionalMatch(
            malId = top.first.malId,
            firstEpisode = release.firstEpisode,
            lastEpisode = release.lastEpisode,
            season = release.season,
            kind = release.episodeKind,
            confidence = confidence,
            reason = if (uncertain) "provisional: special/batch/numbering review required"
                else "provisional: exact title match; independent verification required",
        )
    }
}
