package dev.panxo.snap.core

import java.util.Locale

/** Provenance and observed peer availability are orthogonal. */
enum class MappingEvidence { REVIEWED, PROVISIONAL, REVOKED, UNKNOWN }
enum class CurrentAvailability { PEERS_OBSERVED, NO_PEERS_OBSERVED, UNKNOWN, OFFLINE }
data class SourceHealth(
    val availability: CurrentAvailability = CurrentAvailability.UNKNOWN,
    val observedAtEpochMs: Long? = null,
) {
    init { require(observedAtEpochMs == null || observedAtEpochMs >= 0L) }
}

/** Immutable, user-confirmed actual metadata file; episodeKey is nullable. */
data class ConfirmedSourceFile(
    val infoHash: String,
    val fileIndex: Int,
    val safeRelativePath: String,
    val byteLength: Long,
    val sourceKey: String,
    val malAnimeId: Long,
    val episodeKey: String?,
    val mappingEvidence: MappingEvidence,
    val sourceHealth: SourceHealth,
    val selectedByUser: Boolean,
)
sealed class SourceFileDecision {
    data class Confirmed(val selected: ConfirmedSourceFile) : SourceFileDecision()
    data class RequiresSelection(val reason: String) : SourceFileDecision()
    data class Rejected(val reason: String) : SourceFileDecision()
}

/**
 * Nyaa titles never establish EpisodeIdentity. D05 must validate torrent metadata bytes/infohash
 * and expose real indexed files before this gate. An independently reviewed, nonrevoked exact
 * mapping may attach typed episode identity only for the chosen actual file.
 */
object SelectedSourceFileResolver {
    private val v1Hash = Regex("[0-9a-fA-F]{40}")
    fun confirm(
        malAnimeId: Long,
        expectedInfoHash: String,
        observedMetadataInfoHash: String,
        metadataFiles: List<TorrentFileCandidate>,
        chosenFileIndex: Int?,
        userConfirmed: Boolean,
        requestedEpisode: EpisodeIdentity? = null,
        reviewedMappings: List<CommunityEpisodeMapping> = emptyList(),
        health: SourceHealth = SourceHealth(),
    ): SourceFileDecision {
        if (malAnimeId <= 0) return SourceFileDecision.Rejected("Invalid MAL identity")
        if (!v1Hash.matches(expectedInfoHash) || !v1Hash.matches(observedMetadataInfoHash) ||
            !expectedInfoHash.equals(observedMetadataInfoHash, ignoreCase = true)) {
            return SourceFileDecision.Rejected("Torrent metadata infohash mismatch or unsupported hash")
        }
        if (requestedEpisode != null && (!requestedEpisode.valid() || requestedEpisode.malId != malAnimeId)) {
            return SourceFileDecision.Rejected("Requested episode identity is invalid for selected MAL anime")
        }
        val hash = observedMetadataInfoHash.lowercase(Locale.ROOT)
        if (metadataFiles.size > 5000) return SourceFileDecision.Rejected("Torrent file table is too large")
        if (metadataFiles.any { it.index < 0 || it.size < 0 || it.path.length !in 1..512 ||
                !PlaybackPolicy.safePath(it.path) } ||
            metadataFiles.map { it.index }.toSet().size != metadataFiles.size ||
            metadataFiles.map { it.path }.toSet().size != metadataFiles.size) {
            return SourceFileDecision.Rejected("Unsafe or ambiguous torrent file table")
        }
        if (reviewedMappings.any { it.status == MappingStatus.REVOKED &&
                it.infoHash.equals(hash, ignoreCase = true) &&
                (it.fileIndex < 0 || it.fileIndex == chosenFileIndex) }) {
            return SourceFileDecision.Rejected("Selected source/file mapping was revoked")
        }
        if (chosenFileIndex == null || !userConfirmed) {
            return SourceFileDecision.RequiresSelection("Choose and confirm an actual torrent video file")
        }
        val target = metadataFiles.singleOrNull { it.index == chosenFileIndex }
            ?: return SourceFileDecision.Rejected("Selected file index missing from torrent metadata")
        if (target.size <= 0 || !PlaybackPolicy.isVideo(target.path)) {
            return SourceFileDecision.Rejected("Selected file is not a playable video")
        }
        val matching = reviewedMappings.filter {
            it.status == MappingStatus.REVIEWED && it.infoHash.equals(hash, ignoreCase = true) &&
                it.fileIndex == target.index && it.fileName == target.path &&
                it.identity.malId == malAnimeId && it.identity.valid()
        }.map { it.identity.canonicalKey() }.distinct()
        if (matching.size > 1) return SourceFileDecision.Rejected("Conflicting reviewed episode identities")
        if (requestedEpisode != null && matching.isNotEmpty() &&
            matching.single() != requestedEpisode.canonicalKey()) {
            return SourceFileDecision.Rejected("Actual reviewed file does not match selected episode")
        }
        val evidence = when {
            matching.size == 1 -> MappingEvidence.REVIEWED
            reviewedMappings.any { it.status == MappingStatus.PROVISIONAL &&
                it.infoHash.equals(hash, ignoreCase = true) && it.fileIndex == target.index &&
                it.fileName == target.path && it.identity.malId == malAnimeId && it.identity.valid() } ->
                MappingEvidence.PROVISIONAL
            else -> MappingEvidence.UNKNOWN
        }
        return SourceFileDecision.Confirmed(
            ConfirmedSourceFile(
                infoHash = hash,
                fileIndex = target.index,
                safeRelativePath = target.path,
                byteLength = target.size,
                sourceKey = hash + "." + target.index,
                malAnimeId = malAnimeId,
                episodeKey = matching.singleOrNull(),
                mappingEvidence = evidence,
                sourceHealth = health,
                selectedByUser = true,
            ),
        )
    }
    /** Player-engine fallback must reuse exactly the same torrent and file metadata. */
    fun sameSelectedFile(
        expected: ConfirmedSourceFile,
        observedInfoHash: String,
        observedFile: TorrentFileCandidate,
    ): Boolean = expected.selectedByUser && expected.malAnimeId > 0 &&
        expected.mappingEvidence != MappingEvidence.REVOKED &&
        v1Hash.matches(expected.infoHash) &&
        expected.infoHash == expected.infoHash.lowercase(Locale.ROOT) &&
        expected.fileIndex >= 0 &&
        expected.sourceKey == expected.infoHash + "." + expected.fileIndex &&
        expected.byteLength > 0 &&
        PlaybackPolicy.safePath(expected.safeRelativePath) &&
        PlaybackPolicy.isVideo(expected.safeRelativePath) &&
        (expected.episodeKey == null || (expected.mappingEvidence == MappingEvidence.REVIEWED &&
            EpisodeIdentity.parseCanonicalKey(expected.episodeKey)?.malId == expected.malAnimeId)) &&
        v1Hash.matches(observedInfoHash) &&
        expected.infoHash.equals(observedInfoHash, ignoreCase = true) &&
        observedFile.index == expected.fileIndex &&
        observedFile.path == expected.safeRelativePath &&
        observedFile.size == expected.byteLength &&
        observedFile.size > 0 && PlaybackPolicy.safePath(observedFile.path) &&
        PlaybackPolicy.isVideo(observedFile.path)
}


/** Only same-file decoder fallback retains position without a new source approval. */
enum class SourceChangeConsent { PENDING, APPROVED, DECLINED }
sealed class SourceChangeDecision {
    object SameFile : SourceChangeDecision()
    object ApprovalRequired : SourceChangeDecision()
    object TransferPermitted : SourceChangeDecision()
    object Cancelled : SourceChangeDecision()
    object RestartOrCancel : SourceChangeDecision()
}

/** C3 cross-source transfer is never automatic even when the episode key and duration match. */
object ConfirmedSourceSwitchPolicy {
    private val v1Hash = Regex("[a-f0-9]{40}")
    private fun validDescriptor(file: ConfirmedSourceFile): Boolean =
        file.selectedByUser && file.malAnimeId > 0 && file.mappingEvidence != MappingEvidence.REVOKED &&
        v1Hash.matches(file.infoHash) && file.fileIndex >= 0 &&
        file.sourceKey == file.infoHash + "." + file.fileIndex &&
        file.byteLength > 0 && PlaybackPolicy.safePath(file.safeRelativePath) &&
        PlaybackPolicy.isVideo(file.safeRelativePath) &&
        (file.episodeKey == null || (file.mappingEvidence == MappingEvidence.REVIEWED &&
            EpisodeIdentity.parseCanonicalKey(file.episodeKey)?.malId == file.malAnimeId))

    fun decide(
        previous: ConfirmedSourceFile,
        next: ConfirmedSourceFile,
        previousDurationMs: Long?,
        nextDurationMs: Long?,
        consent: SourceChangeConsent = SourceChangeConsent.PENDING,
    ): SourceChangeDecision {
        if (consent == SourceChangeConsent.DECLINED) return SourceChangeDecision.Cancelled
        if (!validDescriptor(previous) || !validDescriptor(next))
            return SourceChangeDecision.RestartOrCancel
        if (previous.sourceKey == next.sourceKey) {
            return if (previous.infoHash == next.infoHash && previous.fileIndex == next.fileIndex &&
                previous.safeRelativePath == next.safeRelativePath && previous.byteLength == next.byteLength)
                SourceChangeDecision.SameFile else SourceChangeDecision.RestartOrCancel
        }
        if (previous.mappingEvidence != MappingEvidence.REVIEWED ||
            next.mappingEvidence != MappingEvidence.REVIEWED)
            return SourceChangeDecision.RestartOrCancel
        val previousKey = previous.episodeKey ?: return SourceChangeDecision.RestartOrCancel
        val nextKey = next.episodeKey ?: return SourceChangeDecision.RestartOrCancel
        if (previousKey != nextKey) return SourceChangeDecision.RestartOrCancel
        val identity = EpisodeIdentity.parseCanonicalKey(previousKey)
            ?: return SourceChangeDecision.RestartOrCancel
        if (identity.malId != previous.malAnimeId || identity.malId != next.malAnimeId)
            return SourceChangeDecision.RestartOrCancel
        if (!EpisodeSwitchGuard.mayResume(identity, identity, previousDurationMs, nextDurationMs)) {
            return SourceChangeDecision.RestartOrCancel
        }
        return if (consent == SourceChangeConsent.APPROVED) SourceChangeDecision.TransferPermitted
            else SourceChangeDecision.ApprovalRequired
    }
}
