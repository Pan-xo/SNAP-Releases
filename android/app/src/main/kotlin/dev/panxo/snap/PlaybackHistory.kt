package dev.panxo.snap

import android.content.Context
import org.json.JSONObject
import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.SelectedSourceFileResolver
import dev.panxo.snap.core.SourceFileDecision
import dev.panxo.snap.core.TorrentFileCandidate
import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.EpisodeKind
import dev.panxo.snap.core.ReleaseVariantParser
import dev.panxo.snap.core.MalReleaseScope
import dev.panxo.snap.core.TorrentEpisodeOrder
import java.util.concurrent.atomic.AtomicReference

internal fun PlaybackRequest.reviewedEpisodeFor(path: String): Int? {
    if (malId <= 0 || episodeHint !in 1..9999) return null
    MalReleaseScope.forAnime(malId)?.let { scope ->
        return episodeHint.takeIf {
            TorrentEpisodeOrder.suggestedIndex(listOf(TorrentFileCandidate(0, path, 1)), it, scope) == 0
        }
    }
    val variant = runCatching { ReleaseVariantParser.parse(path) }.getOrNull() ?: return null
    val parsed = variant.parsed
    return episodeHint.takeIf { !variant.conflictingEpisodeTokens && parsed.episodeKind == EpisodeKind.REGULAR &&
        parsed.firstEpisode == it && parsed.lastEpisode == null && !parsed.batch }
}

internal data class PlaybackRequest(
    val title: String,
    val magnet: String = "",
    val metadataUrl: String = "",
    val localUri: String = "",
    val torrentUri: String = "",
    val fileIndex: Int = -1,
    val malId: Long = -1L,
    val episodeKey: String = "",
    val episodeHint: Int = 0,
) {
    fun json(): String = JSONObject().put("title", title).put("magnet", magnet)
        .put("metadataUrl", metadataUrl).put("localUri", localUri)
        .put("torrentUri", torrentUri).put("fileIndex", fileIndex)
        .put("malId", malId).put("episodeKey", episodeKey).put("episodeHint", episodeHint).toString()

    companion object {
        fun parse(value: String): PlaybackRequest {
            val json = JSONObject(value)
            return PlaybackRequest(json.optString("title", "Episode"), json.optString("magnet"),
                json.optString("metadataUrl"), json.optString("localUri"),
                json.optString("torrentUri"), json.optInt("fileIndex", -1),
                json.optLong("malId", -1L), json.optString("episodeKey", ""), json.optInt("episodeHint"))
        }
    }
}

/** Private playback state is never passed to CommunityClient. */
internal class PlaybackHistory(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val prefs = context.getSharedPreferences("snap_playback_v1", Context.MODE_PRIVATE)
    // Every access, including first open and close, is under DATABASE_GATE.
    // A synchronized lazy initializer would introduce another lock order.
    private val libraryDelegate = lazy(LazyThreadSafetyMode.NONE) {
        LocalLibraryStore(context.applicationContext)
    }
    private var closed = false // Guarded by DATABASE_GATE.
    private val library: LocalLibraryStore
        get() {
            check(Thread.holdsLock(LocalLibraryStore.DATABASE_GATE))
            check(!closed) { "Playback history is closed" }
            return libraryDelegate.value
        }
    private val owner = Any()

    /** Captured by the decoder callback, never reconstructed from mutable Activity fields. */
    class Session internal constructor(
        val key: String,
        val request: PlaybackRequest,
        internal val owner: Any,
    ) {
        // Read and written only under DATABASE_GATE.
        internal var ended = false
        internal var watchlistGrant: MalWatchlist.PlaybackGrant? = null
    }

    /**
     * Revocable exact-session/generation authorization for explicit user Replay.
     * Revoked when the granting lifecycle stops or is destroyed, or when superseded.
     */
    class ReplayAuthorization internal constructor(
        val session: Session,
        val generation: Int,
    ) {
        internal val isPending: Boolean get() = active.get()?.authorization === this

        fun revoke() { clearPending() }

        // Revocation, supersession and commit claim compete on this exact
        // slot. A winning claim cannot be revoked during SQLite transaction end.
        internal fun claimCommit(): Boolean = clearPending()

        private fun clearPending(): Boolean {
            val current = active.get() ?: return false
            return current.authorization === this &&
                active.compareAndSet(current, current.copy(authorization = null))
        }
    }

    private data class Ownership(
        val owner: Any,
        val session: Session? = null,
        val authorization: ReplayAuthorization? = null,
    )

    // All ownership changes are in-memory and independent of DATABASE_GATE.
    // A SQLite writer can read/claim this slot while the UI invalidates it,
    // but neither a CAS nor anything reachable from it waits for a writer.
    companion object {
        private val active = AtomicReference<Ownership?>()
    }

    fun begin(key: String, request: PlaybackRequest): Session = begin(Session(key, request, owner))

    private fun begin(session: Session): Session {
        check(session.owner === owner)
        active.set(Ownership(owner, session))
        return session
    }

    fun beginSelection() {
        active.set(Ownership(owner))
    }

    fun activateSelection(session: Session): Boolean {
        if (session.owner !== owner) return false
        while (true) {
            val current = active.get() ?: return false
            if (current.owner !== owner || current.session != null) return false
            if (active.compareAndSet(current, current.copy(session = session))) return true
        }
    }

    fun isActive(session: Session): Boolean =
        session.owner === owner && active.get()?.session === session

    fun authorizeReplay(session: Session, generation: Int): ReplayAuthorization? {
        if (session.owner !== owner) return null
        while (true) {
            val current = active.get() ?: return null
            if (current.session !== session) return null
            val next = ReplayAuthorization(session, generation)
            if (active.compareAndSet(current, current.copy(authorization = next))) return next
        }
    }

    /** Retire only this facade. The returned session owns the final queued checkpoint. */
    fun invalidate(): Session? {
        while (true) {
            val current = active.get() ?: return null
            if (current.owner !== owner) return null
            if (active.compareAndSet(current, null)) return current.session
        }
    }
    override fun close() {
        invalidate()
        synchronized(LocalLibraryStore.DATABASE_GATE) {
            if (closed) return
            closed = true
            if (libraryDelegate.isInitialized()) libraryDelegate.value.close()
        }
    }

    /** Runs only after the picker receives an explicit choice from the real metadata table. */
    fun confirmTorrent(
        request: PlaybackRequest, observedHash: String, files: List<TorrentFileCandidate>,
        chosenIndex: Int?, userConfirmed: Boolean,
    ): Session? = prepareTorrent(request, observedHash, files, chosenIndex, userConfirmed)?.let(::begin)

    fun canResumeTorrent(request: PlaybackRequest, observedHash: String, file: TorrentFileCandidate): Boolean =
        synchronized(LocalLibraryStore.DATABASE_GATE) {
            val source = library.confirmedSource(observedHash.lowercase() + "." + file.index)
                ?: return@synchronized false
            source.fileIndex == request.fileIndex && source.safePath == file.path &&
                source.byteLength == file.size &&
                (request.malId <= 0 || source.malId == request.malId)
        }

    fun rememberedTorrentFile(
        request: PlaybackRequest, observedHash: String, files: List<TorrentVideo>,
    ): TorrentVideo? = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val previous = library.lastConfirmedFile(observedHash, request.malId.takeIf { it > 0 })
            ?: return@synchronized null
        files.singleOrNull { it.index == previous.fileIndex && it.path == previous.safePath &&
            it.size == previous.byteLength }
    }

    /** Resolve/persist the confirmed descriptor off UI; only the current Activity activates it. */
    fun prepareTorrent(
        request: PlaybackRequest, observedHash: String, files: List<TorrentFileCandidate>,
        chosenIndex: Int?, userConfirmed: Boolean,
    ): Session? {
        if (!userConfirmed || chosenIndex == null) return null
        val expected = request.magnet.takeIf { it.isNotBlank() }
            ?.let(PlaybackPolicy::magnetHash) ?: observedHash
        val chosen = files.singleOrNull { it.index == chosenIndex }
            ?: error("Selected file is missing from actual metadata")
        if (request.malId > 0L) {
            // Resolve the exact file first. Episode tracking requires the viewer's separate episode choice.
            val decision = SelectedSourceFileResolver.confirm(
                request.malId, expected, observedHash, files, chosenIndex, true,
            )
            require(decision is SourceFileDecision.Confirmed) { "File confirmation rejected" }
        } else {
            // Preserve the existing manual-torrent path without inventing a MAL identity.
            require(Regex("[a-fA-F0-9]{40}").matches(observedHash) &&
                expected.equals(observedHash, ignoreCase = true))
            require(files.map { it.index }.distinct().size == files.size &&
                files.all { it.index >= 0 && it.size >= 0 &&
                    it.path.length in 1..512 && PlaybackPolicy.safePath(it.path) })
            require(chosen.size > 0 && PlaybackPolicy.isVideo(chosen.path))
        }
        val key = observedHash.lowercase() + "." + chosen.index
        val episode = request.reviewedEpisodeFor(chosen.path)
        val source = synchronized(LocalLibraryStore.DATABASE_GATE) {
            val past = library.confirmedSource(key)
            past?.let {
                require(it.safePath == chosen.path && it.byteLength == chosen.size) {
                    "Saved source descriptor differs from actual metadata"
                }
            }
            library.recordConfirmedSource(
                observedHash, chosen.index, chosen.path, chosen.size,
                malId = request.malId.takeIf { it > 0 }, selectedByUser = true,
                reviewedEpisodeKey = episode?.takeIf { past?.reviewedEpisodeKey == null }
                    ?.let { EpisodeIdentity(request.malId, episode = it).canonicalKey() },
                reviewedMapping = episode != null && past?.reviewedEpisodeKey == null,
            )
        }
        // Retain a canonical source even for imported .torrent / metadata-only requests.
        val confirmedRequest = request.copy(
            magnet = request.magnet.ifBlank { "magnet:?xt=urn:btih:${source.infoHash}" },
            fileIndex = chosen.index, episodeKey = source.reviewedEpisodeKey.orEmpty(),
        )
        return Session(source.sourceKey, confirmedRequest, owner)
    }

    fun reviewMalEpisode(session: Session, episode: Int): Boolean = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (!isActive(session) || session.request.malId <= 0 || episode !in 1..9999) return@synchronized false
        val source = library.confirmedSource(session.key) ?: return@synchronized false
        if (source.malId != session.request.malId) return@synchronized false
        val key = EpisodeIdentity(session.request.malId, episode = episode).canonicalKey()
        if (source.reviewedEpisodeKey != null && source.reviewedEpisodeKey != key) return@synchronized false
        library.recordConfirmedSource(source.infoHash, source.fileIndex, source.safePath, source.byteLength,
            source.malId, key, selectedByUser = true, reviewedMapping = true)
        if (library.playback(session.key)?.completed == true) {
            runCatching { MalWatchlist.get(app).finishEpisode(session.watchlistGrant, episode) }
        }
        true
    }

    fun save(session: Session, positionMs: Long, durationMs: Long): Boolean =
        synchronized(LocalLibraryStore.DATABASE_GATE) {
            if (!isActive(session) || session.ended) false
            else save(session.key, session.request, positionMs, durationMs)
        }

    fun completed(session: Session): Boolean = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (!isActive(session) || session.ended) false else complete(session)
    }

    fun noteWatching(session: Session, deliberate: Boolean = true) = synchronized(LocalLibraryStore.DATABASE_GATE) {
        if (!isActive(session) || session.ended || session.request.malId <= 0 || session.watchlistGrant != null)
            return@synchronized
        val id = session.request.malId
        val metadata = MalCatalog.cachedDetails(id)
        val title = metadata?.title ?: session.request.title.removeSuffix(" · selected release")
        session.watchlistGrant = runCatching {
            MalWatchlist.get(app).startWatching(WatchlistAnime(id, title, metadata?.posterUrl, metadata?.episodes ?: 0), deliberate)
        }.getOrNull()
    }

    /**
     * PlayerActivity queues this once, only for the session returned by invalidate().
     * Its process history worker orders it ahead of the next Activity's SQLite reads/writes.
     */
    fun saveStopped(session: Session, positionMs: Long, durationMs: Long, completed: Boolean) {
        synchronized(LocalLibraryStore.DATABASE_GATE) {
            check(session.owner === owner)
            if (session.ended || (library.wasRemoved(session.key) && library.playback(session.key) == null)) return
            if (completed) complete(session)
            else save(session.key, session.request, positionMs, durationMs)
        }
    }

    /**
     * Only a user-confirmed Replay action on the current exact-file session may
     * reset completed SQLite state. A new Activity or onStart alone is not consent.
     */
    fun allowReplay(
        session: Session,
        userConfirmed: Boolean,
        authorization: ReplayAuthorization? = null,
    ): Boolean {
        if (!userConfirmed || session.owner !== owner ||
            LocalLibraryStore.sourceKeyFor(session.request) != session.key) return false
        val permit = authorization ?: authorizeReplay(session, generation = 0) ?: return false
        if (permit.session !== session) return false
        return synchronized(LocalLibraryStore.DATABASE_GATE) {
            try {
                if (!permit.isPending || !exactReplaySource(session)) return@synchronized false
                val committed = library.beginExplicitReplay(
                    key = session.key,
                    stillAuthorized = { permit.isPending },
                    claimCommit = permit::claimCommit,
                )
                if (committed) session.ended = false
                committed
            } finally {
                permit.revoke()
            }
        }
    }

    private fun exactReplaySource(session: Session): Boolean {
        if (session.request.localUri.isNotBlank()) return true
        val selected = library.confirmedSource(session.key) ?: return false
        return selected.sourceKey == session.key &&
            selected.infoHash + "." + selected.fileIndex == session.key &&
            selected.fileIndex == session.request.fileIndex &&
            selected.byteLength > 0L && PlaybackPolicy.safePath(selected.safePath) &&
            PlaybackPolicy.isVideo(selected.safePath) &&
            (session.request.malId <= 0 || selected.malId == session.request.malId)
    }

    data class Resume(val completed: Boolean, val positionMs: Long)

    fun resume(key: String): Resume = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val row = library.playback(key)
        val position = row?.positionMs
            ?: if (library.wasRemoved(key)) 0L else prefs.getLong("position.$key", 0)
        Resume(row?.completed == true, position.coerceAtLeast(0L))
    }

    fun isCompleted(key: String): Boolean = resume(key).completed

    fun position(key: String): Long = resume(key).positionMs
    fun last(): PlaybackRequest? {
        val raw = prefs.getString("last_request", null) ?: return null
        val request = runCatching { PlaybackRequest.parse(raw) }.getOrNull() ?: return null
        val key = LocalLibraryStore.sourceKeyFor(request)
        return synchronized(LocalLibraryStore.DATABASE_GATE) {
            if (closed) null else request.takeUnless { key != null && library.wasRemoved(key) }
        }
    }

    private fun complete(session: Session): Boolean {
        val committed = library.savePlayback(session.key, session.request, 0L, 0L, endedExplicitly = true)
        session.ended = true
        if (committed) prefs.edit().putLong("position.${session.key}", 0L)
            .putString("last_request", session.request.json()).apply()
        if (session.request.malId > 0L && (committed || library.playback(session.key)?.completed == true)) {
            val episode = library.confirmedSource(session.key)?.reviewedEpisodeKey
                ?.let(EpisodeIdentity::parseCanonicalKey)?.takeIf { it.malId == session.request.malId }?.episode
            if (episode != null) runCatching { MalWatchlist.get(app).finishEpisode(session.watchlistGrant, episode) }
        }
        return committed
    }

    private fun save(
        key: String, request: PlaybackRequest, positionMs: Long, durationMs: Long,
    ): Boolean {
        if (key.isBlank() || positionMs < 0) return false
        val persisted = library.savePlayback(key, request, positionMs, durationMs)
        if (!persisted) return false
        // Terminal decoder positions resume from the start; sqlite remains source of truth.
        val position = if (durationMs > 0 && positionMs >= durationMs - 2000) 0L else positionMs
        prefs.edit().putLong("position.$key", position)
            .putString("last_request", request.json()).apply()
        return true
    }
}
