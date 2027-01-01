package dev.panxo.snap.core

/** Conservative extra release grammar layered over PR #6's bounded parser. */
data class ReleaseVariant(
    val parsed: ParsedRelease,
    val revision: Int?,
    val cour: Int?,
    val conflictingEpisodeTokens: Boolean,
    val numberingEvidence: String,
)

object ReleaseVariantParser {
    private val seasonEpisode = Regex("""(?i)(?<![\p{L}\p{N}])S(\d{1,2})[\s._-]*E(\d{1,3})(?![\p{L}\p{N}])""")
    private val compactSeasonEpisode = Regex("""(?i)(?<![\p{L}\p{N}])(?<!\d\.)(0?[1-9]|[1-9]\d)x(\d{1,3})(?![\p{L}\p{N}])""")
    private val version = Regex("""(?i)(?<=\d)v([1-9]\d?)\b""")
    private val courMarker = Regex("""(?i)\b(?:cour|part)\s*([1-4])\b""")

    // The foundation parser can misread "Part 2 - 05" as episode range 2–05.
    // Shield series qualifiers while retaining the raw title and known season.
    private val seasonLabel = Regex("""(?i)\b(?:season|saison)\s*(\d{1,2})\b""")
    private val ordinalSeason = Regex("""(?i)\b(\d{1,2})(?:st|nd|rd|th)[\s._-]+season\b""")
    private val japaneseSeason = Regex("""第\s*([0-9０-９]{1,2})\s*期""")
    private val bracketedRange = Regex("""\((\d{1,3})\s*[-~–]\s*(\d{1,3})\)|\[(\d{1,3})\s*[-~–]\s*(\d{1,3})]""")

    internal fun normalizeSeasonLabel(value: String) =
        japaneseSeason.replace(ordinalSeason.replace(value) { "Season " + it.groupValues[1] }) {
            " Season " + it.groupValues[1].map { digit -> digit.digitToInt() }.joinToString("") + " "
        }

    fun parse(filename: String): ReleaseVariant {
        require(filename.isNotBlank() && filename.length <= 320)
        val raw = filename.substringAfterLast('/').substringAfterLast('\\')
        val episodeTokens = buildList {
            seasonEpisode.findAll(raw).forEach {
                add(it.groupValues[1].toInt() to it.groupValues[2].toInt())
            }
            compactSeasonEpisode.findAll(raw).forEach {
                add(it.groupValues[1].toInt() to it.groupValues[2].toInt())
            }
        }
        val revision = version.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val withoutVersionSuffix = version.replace(normalizeSeasonLabel(raw)) { " [revision-" + it.groupValues[1] + "]" }
        val seasonNotation = compactSeasonEpisode.replace(withoutVersionSuffix) { token ->
            "S" + token.groupValues[1] + "E" + token.groupValues[2]
        }
        val cour = courMarker.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        // Keep Cour/Part tokens in the title: official MAL entries may differ only by Part 2.
        // Still surface this as a hint; never infer season-number/episode offsets.
        val seasonFromLabel = seasonLabel.find(seasonNotation)?.groupValues?.get(1)?.toIntOrNull()
        val originalCour = courMarker.find(seasonNotation)?.value
        val seasonPack = Regex("""(?i)\b(?:season|saison)\s*\d{1,2}\s+pack\b""")
            .containsMatchIn(raw)
        val shielded = courMarker.replace(seasonNotation, "snapcourplaceholder")
            .let { seasonLabel.replace(it, "snapseasonplaceholder") }
        val foundation = ReleaseFilenameParser.parse(shielded)
        val withoutGroup = foundation.group?.let { shielded.substringAfter("[$it]") } ?: shielded
        val range = if (foundation.firstEpisode == null) bracketedRange.find(withoutGroup)?.let {
            val start = (it.groups[1] ?: it.groups[3])?.value?.toIntOrNull()
            val end = (it.groups[2] ?: it.groups[4])?.value?.toIntOrNull()
            if (start != null && end != null && start in 1 until end) start..end else null
        } else null
        val maskedTitle = foundation.title
            .replace("snapcourplaceholder", originalCour.orEmpty(), ignoreCase = true)
            .replace("snapseasonplaceholder", "", ignoreCase = true)
        val restoredTitle = (if (seasonPack)
            maskedTitle.replace(Regex("""(?i)\bpack\b"""), " ") else maskedTitle)
            .replace(Regex("\\s+"), " ").trim()
        val parsed = foundation.copy(filename = raw, title = restoredTitle,
            season = foundation.season ?: seasonFromLabel,
            firstEpisode = foundation.firstEpisode ?: range?.first,
            lastEpisode = foundation.lastEpisode ?: range?.last,
            batch = foundation.batch || seasonPack || range != null)
        return ReleaseVariant(
            parsed, revision, cour,
            conflictingEpisodeTokens = episodeTokens.distinct().size > 1 ||
                (foundation.season != null && seasonFromLabel != null && foundation.season != seasonFromLabel),
            numberingEvidence = when {
                seasonEpisode.containsMatchIn(withoutVersionSuffix) -> "season-episode"
                compactSeasonEpisode.containsMatchIn(withoutVersionSuffix) -> "season-episode-2x"
                seasonFromLabel != null && parsed.firstEpisode != null -> "season-label"
                parsed.firstEpisode != null && parsed.season == null -> "episode-only-or-absolute"
                else -> "unknown"
            },
        )
    }
}
