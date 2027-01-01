package dev.panxo.snap

import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.EpisodeKind
import dev.panxo.snap.core.PlaybackPolicy

internal data class CommunitySource(val file: ConfirmedLocalSource, val title: String) {
    val reviewedEpisode: Int? get() = file.reviewedEpisodeKey?.let(EpisodeIdentity::parseCanonicalKey)
        ?.takeIf { it.malId == file.malId && it.kind == EpisodeKind.REGULAR }?.episode
    val fileName: String get() = file.safePath.substringAfterLast('/')
}

/** Data intentionally limited to the public release mapping selected for submission. */
internal class CommunityRelease private constructor(
    val malId: Long, val episode: Int, val infoHash: String, val fileIndex: Int, val fileName: String,
) {
    companion object {
        fun from(source: CommunitySource, malId: Long, episode: Int): CommunityRelease? {
            val file = source.file
            if (malId <= 0 || file.malId != malId || episode !in 1..9999 ||
                (file.reviewedEpisodeKey != null && source.reviewedEpisode != episode) ||
                !Regex("[a-f0-9]{40}").matches(file.infoHash) || file.fileIndex < 0 || file.byteLength <= 0 ||
                !PlaybackPolicy.safePath(file.safePath) || !PlaybackPolicy.isVideo(source.fileName) ||
                source.fileName.length !in 3..300 || source.fileName != source.fileName.trim() ||
                source.fileName.any(Char::isISOControl)) return null
            return CommunityRelease(malId, episode, file.infoHash, file.fileIndex, source.fileName)
        }
    }
}
