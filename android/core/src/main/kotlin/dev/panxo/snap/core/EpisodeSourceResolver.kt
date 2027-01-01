package dev.panxo.snap.core

/** Durable MAL episode identity, never inferred from torrent hashes or displayed titles. */
data class EpisodeIdentity(
    val malId: Long,
    val kind: EpisodeKind = EpisodeKind.REGULAR,
    val episode: Int? = null,
    val season: Int? = null,
    val absoluteEpisode: Int? = null,
    val specialId: String? = null,
) {
    /** Versioned local identity; unknown season and specials are distinct. */
    fun canonicalKey(): String {
        require(valid())
        require(specialId == null || Regex("[A-Za-z0-9_-]{1,40}").matches(specialId))
        return "mal:v2:" + malId + ":" + kind.name.lowercase() +
            ":s" + (season ?: "?") + ":e" + (episode ?: "?") +
            ":a" + (absoluteEpisode ?: "?") + ":x" + (specialId ?: "?")
    }

    fun valid(): Boolean = malId > 0 && when (kind) {
        EpisodeKind.REGULAR -> episode != null && episode > 0 && specialId == null
        EpisodeKind.SPECIAL, EpisodeKind.OVA -> !specialId.isNullOrBlank()
        EpisodeKind.MOVIE -> episode == null && specialId == null
        EpisodeKind.UNKNOWN -> false
    } && (season == null || season > 0) && (absoluteEpisode == null || absoluteEpisode > 0)

    companion object {
        /** Strict round-trip parser; invalid, legacy, and unknown IDs have no canonical key. */
        fun parseCanonicalKey(value: String): EpisodeIdentity? = runCatching {
            val parts = value.split(':')
            require(parts.size == 8 && parts[0] == "mal" && parts[1] == "v2")
            fun optionalNumber(prefix: String, token: String): Int? {
                require(token.startsWith(prefix))
                val valueText = token.substring(prefix.length)
                if (valueText == "?") return null
                return valueText.toInt().also { require(it > 0) }
            }
            require(parts[7].startsWith("x"))
            val special = parts[7].substring(1).takeUnless { it == "?" }
            val identity = EpisodeIdentity(
                parts[2].toLong(), EpisodeKind.valueOf(parts[3].uppercase()),
                episode = optionalNumber("e", parts[5]),
                season = optionalNumber("s", parts[4]),
                absoluteEpisode = optionalNumber("a", parts[6]),
                specialId = special,
            )
            require(identity.canonicalKey() == value)
            identity
        }.getOrNull()
    }
}

enum class MappingStatus { REVIEWED, PROVISIONAL, REVOKED }

data class CommunityEpisodeMapping(
    val identity: EpisodeIdentity,
    val infoHash: String,
    val fileIndex: Int,
    val fileName: String,
    val status: MappingStatus,
    val revision: Long = 0,
)

data class SourceCandidate(
    val release: NyaaRelease,
    val status: MappingStatus,
    val confidence: Double,
    val mappedFileIndex: Int? = null,
    val explanation: String,
    val parsed: ParsedRelease? = null,
    val revision: Int? = null,
    val cour: Int? = null,
    val numberingEvidence: String = "unknown",
)

/** Sources cannot become reviewed on strength of filenames, resolution or seeders. */
object EpisodeSourceResolver {
    private val infoHash = Regex("[0-9a-fA-F]{40}")
    fun rank(
        selected: EpisodeIdentity,
        aliases: Set<String>,
        discovery: List<NyaaRelease>,
        mappings: List<CommunityEpisodeMapping> = emptyList(),
    ): List<SourceCandidate> {
        require(selected.valid())
        val aliasIndex = listOf(AnimeAliasIndexEntry(selected.malId, aliases))
        val revoked = mappings.filter { it.status == MappingStatus.REVOKED }
            .map { it.infoHash.lowercase() }.toSet()
        val reviewed = mappings.filter { it.status == MappingStatus.REVIEWED &&
            it.identity == selected && infoHash.matches(it.infoHash) &&
            it.fileIndex >= 0 && it.fileName.length in 1..512 &&
                PlaybackPolicy.safePath(it.fileName) }
            .associateBy { it.infoHash.lowercase() }
        val unique = discovery.filter { it.infoHash?.matches(infoHash) == true }
            .groupBy { it.infoHash!!.lowercase() }
            .filterKeys { it !in revoked }
            .mapValues { (_, values) -> values.maxByOrNull { it.seeders ?: -1 }!! }
        return unique.map { (hash, release) ->
            val trusted = reviewed[hash]
            if (trusted != null) {
                SourceCandidate(release, MappingStatus.REVIEWED, 1.0,
                    trusted.fileIndex, "Reviewed community file mapping; confirm metadata before playback")
            } else {
                val variant = runCatching { ReleaseVariantParser.parse(release.title) }.getOrNull()
                val parsed = variant?.parsed
                // Prefix-similar anime titles are not equivalent to exact MAL aliases.
                val exactAlias = parsed != null && aliases.any {
                    ProvisionalAnimeMatcher.normalized(it) ==
                        ProvisionalAnimeMatcher.normalized(parsed.title)
                }
                val match = if (exactAlias) parsed?.let {
                    ProvisionalAnimeMatcher.match(it, aliasIndex)
                } else null
                val seasonConflict = selected.season != null && parsed?.season != null &&
                    selected.season != parsed.season
                val compatible = parsed != null && exactAlias &&
                    variant?.conflictingEpisodeTokens == false &&
                    match?.malId == selected.malId && !seasonConflict &&
                    parsed.episodeKind == selected.kind &&
                    when (selected.kind) {
                        EpisodeKind.REGULAR -> parsed.firstEpisode != null &&
                            parsed.lastEpisode == null && !parsed.batch &&
                            parsed.firstEpisode == selected.episode &&
                            // Never infer an absolute-to-season numbering offset.
                            selected.absoluteEpisode == null
                        EpisodeKind.SPECIAL, EpisodeKind.OVA -> false
                        else -> false
                    }
                val numberingUnscoped = parsed != null &&
                    ((selected.season == null) != (parsed.season == null))
                val confidence = if (!compatible) 0.0 else minOf(
                    if (numberingUnscoped) 0.45 else 0.85, match!!.confidence
                )
                SourceCandidate(release, MappingStatus.PROVISIONAL, confidence,
                    null, if (compatible && numberingUnscoped)
                        "Unverified episode number; season relation unknown, inspect file"
                    else if (compatible) "Unverified matching title/episode; inspect file"
                    else "Unresolved identity, numbering, special, or pack; select manually",
                    parsed = parsed, revision = variant?.revision, cour = variant?.cour,
                    numberingEvidence = variant?.numberingEvidence ?: "unknown")
            }
        }.sortedWith(compareByDescending<SourceCandidate> { it.status == MappingStatus.REVIEWED }
            .thenByDescending { it.confidence }
            .thenByDescending { it.release.seeders ?: -1 })
    }
}

data class TorrentFileCandidate(val index: Int, val path: String, val size: Long)
sealed class FileResolution {
    data class Selected(val fileIndex: Int) : FileResolution()
    data class Manual(val reason: String) : FileResolution()
}

/** Torrent metadata paths and file indices must be checked against the selected episode. */
object TorrentEpisodeFileResolver {
    fun select(
        identity: EpisodeIdentity?,
        files: List<TorrentFileCandidate>,
        reviewed: CommunityEpisodeMapping? = null,
        metadataInfoHash: String? = null,
    ): FileResolution {
        val videos = files.filter { it.index >= 0 && it.size > 0 &&
            it.path.length in 1..512 && PlaybackPolicy.safePath(it.path) && PlaybackPolicy.isVideo(it.path) }
        if (videos.isEmpty()) return FileResolution.Manual("No safe video files")
        if (identity == null || !identity.valid())
            return FileResolution.Manual("Episode identity is missing")
        if (reviewed != null && reviewed.status == MappingStatus.REVIEWED &&
            metadataInfoHash != null && metadataInfoHash.lowercase() == reviewed.infoHash.lowercase() &&
            reviewed.identity == identity &&
            videos.any { it.index == reviewed.fileIndex && it.path == reviewed.fileName }) {
            return FileResolution.Selected(reviewed.fileIndex)
        }
        // Filename assertions alone cannot establish a verified MAL mapping.
        return FileResolution.Manual("Select and verify the episode file")
    }
}

/** Manual choice does not silently move existing watch progress to another episode or cut. */
object EpisodeSwitchGuard {
    fun compatibleIdentity(first: EpisodeIdentity?, second: EpisodeIdentity?): Boolean =
        first != null && first.valid() && first == second

    fun mayResume(
        original: EpisodeIdentity?, replacement: EpisodeIdentity?,
        originalDurationMs: Long?, replacementDurationMs: Long?,
    ): Boolean {
        if (!compatibleIdentity(original, replacement)) return false
        val first = originalDurationMs ?: return false
        val second = replacementDurationMs ?: return false
        if (first <= 0 || second <= 0) return false
        val allowed = minOf(60_000L, first / 100 * 3 + first % 100 * 3 / 100)
        return kotlin.math.abs(first - second) <= allowed
    }
}
