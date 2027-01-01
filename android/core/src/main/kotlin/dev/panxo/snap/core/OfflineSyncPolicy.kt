package dev.panxo.snap.core

/**
 * Provider-independent dataset contract. A manifest comes from the approved
 * primary publisher. A mirror may only serve immutable blobs whose SHA-256
 * already appears in that trusted manifest (or in a previously cached one).
 */
data class DatasetBlob(
    val fromSeq: Long,
    val toSeq: Long,
    val path: String,
    val sha256: String,
)

data class CommunityManifest(
    val schemaVersion: Int,
    val datasetId: String,
    val headSeq: Long,
    val minDeltaSeq: Long,
    val snapshot: DatasetBlob,
    val deltas: List<DatasetBlob>,
    val nextCheckAfterSeconds: Long,
)

sealed class SyncPlan {
    object Current : SyncPlan()
    data class Download(val blobs: List<DatasetBlob>, val replacesSnapshot: Boolean) : SyncPlan()
}

/** Avoids skipping any part of a journal or accepting a provider rollback. */
object OfflineSyncPolicy {
    const val SCHEMA_VERSION = 1
    const val DEFAULT_CHECK_SECONDS = 36L * 60L * 60L
    const val MIN_CHECK_SECONDS = 24L * 60L * 60L
    const val MAX_CHECK_SECONDS = 48L * 60L * 60L
    private const val MAX_DELTAS_PER_CHECK = 64

    fun nextCheckSeconds(serverSuggested: Long): Long =
        serverSuggested.coerceIn(MIN_CHECK_SECONDS, MAX_CHECK_SECONDS)

    fun plan(localSequence: Long, manifest: CommunityManifest): SyncPlan {
        require(localSequence >= 0L)
        require(manifest.schemaVersion == SCHEMA_VERSION) { "Unsupported dataset schema" }
        require(manifest.datasetId == "community") { "Wrong dataset" }
        require(manifest.headSeq >= 0L && manifest.minDeltaSeq >= 0L)
        require(manifest.minDeltaSeq <= manifest.headSeq)
        validate(manifest.snapshot)
        manifest.deltas.forEach(::validate)
        require(manifest.snapshot.fromSeq == 0L)
        require(manifest.snapshot.toSeq <= manifest.headSeq)
        if (manifest.headSeq < localSequence) error("Publisher version is older than local data")
        if (manifest.headSeq == localSequence) return SyncPlan.Current

        fun chain(from: Long): List<DatasetBlob>? {
            var cursor = from
            val chosen = mutableListOf<DatasetBlob>()
            // Enforce exactly one next hop per sequence. Never choose a stale
            // parallel fork or silently skip a missing change.
            while (cursor < manifest.headSeq) {
                val options = manifest.deltas.filter { it.fromSeq == cursor }
                if (options.size != 1) return null
                val next = options.single()
                if (next.toSeq > manifest.headSeq) return null
                chosen += next
                if (chosen.size > MAX_DELTAS_PER_CHECK) return null
                cursor = next.toSeq
            }
            return chosen
        }

        if (localSequence >= manifest.minDeltaSeq) {
            chain(localSequence)?.let { return SyncPlan.Download(it, replacesSnapshot = false) }
        }
        val tail = if (manifest.snapshot.toSeq == manifest.headSeq) emptyList()
            else chain(manifest.snapshot.toSeq)
                ?: error("Snapshot is missing contiguous changes to head")
        return SyncPlan.Download(listOf(manifest.snapshot) + tail, replacesSnapshot = true)
    }

    private fun validate(blob: DatasetBlob) {
        require(blob.fromSeq >= 0L && blob.toSeq > blob.fromSeq)
        require(blob.path.startsWith("/datasets/") &&
            !blob.path.contains("..") && !blob.path.contains("//") &&
            !blob.path.contains("?") && !blob.path.contains("#") &&
            Regex("^/datasets/[a-zA-Z0-9_./-]+\\.json\\.gz$").matches(blob.path))
        require(Regex("^[a-f0-9]{64}$").matches(blob.sha256))
    }
}
