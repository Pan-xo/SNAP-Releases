package dev.panxo.snap

import android.content.Context
import dev.panxo.snap.core.DirectNyaaDiscovery
import dev.panxo.snap.core.DirectNyaaMatch
import dev.panxo.snap.core.DirectNyaaSearch
import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.EpisodeKind
import dev.panxo.snap.core.MalReleaseScope
import dev.panxo.snap.core.MalSourceInputPolicy
import dev.panxo.snap.core.NyaaSourceSelection
import dev.panxo.snap.core.ReleaseVariantParser
import dev.panxo.snap.core.TitleRelevance
import dev.panxo.snap.core.TorrentEpisodeOrder
import java.util.concurrent.ConcurrentHashMap

internal class SeriesEpisodeSources(context: Context) {
    private val app = context.applicationContext
    private val resultsByQuery = ConcurrentHashMap<DirectNyaaSearch, List<DirectNyaaMatch>>()

    fun details(request: PlaybackRequest): MalAnimeDetails? {
        if (request.malId <= 0) return null
        return MalCatalog.cachedDetails(request.malId) ?: BuildConfig.MAL_CLIENT_ID.takeIf(String::isNotBlank)
            ?.let { runCatching { MalCatalog.details(request.malId, it) }.getOrNull() }
    }

    fun search(
        request: PlaybackRequest, episode: Int, detail: MalAnimeDetails?, cancelled: () -> Boolean,
    ): Pair<DirectNyaaSearch, List<DirectNyaaMatch>>? {
        val scope = MalReleaseScope.forAnime(request.malId)
        val requestedTitle = request.title.removeSuffix(" · selected release")
        val title = detail?.title ?: if (request.malId > 0) requestedTitle else runCatching {
            ReleaseVariantParser.parse(requestedTitle).parsed.title
        }.getOrNull()?.takeIf(String::isNotBlank) ?: requestedTitle
        val names = MalSourceInputPolicy.names(title, detail?.alternateTitles.orEmpty()) ?: return null
        val query = DirectNyaaSearch(
            title = names.title,
            aliases = names.aliases,
            episode = episode, releaseScope = scope, strictSeason = true,
            includeAliasResults = names.aliases.isNotEmpty(),
        )
        val matches = resultsByQuery[query] ?: NyaaNetworkSettings(app).search(query, preferShared = true, cancelled)
            .matches.filter { it.relevance != TitleRelevance.UNRELATED && it.parsed != null &&
                NyaaSourceSelection.prepare(it.release) != null }.take(40).also {
                if (!cancelled() && it.isNotEmpty()) {
                    if (resultsByQuery.size >= 16) resultsByQuery.clear()
                    resultsByQuery[query] = it
                }
            }
        return query to matches
    }

    fun requestedRelease(request: PlaybackRequest, episode: Int, match: DirectNyaaMatch): PlaybackRequest? {
        val source = NyaaSourceSelection.prepare(match.release) ?: return null
        return PlaybackRequest(
            title = request.title, magnet = source.magnet, metadataUrl = source.metadataUrl.orEmpty(),
            malId = request.malId, episodeHint = episode,
        )
    }

    fun savedFile(request: PlaybackRequest, number: Int): ConfirmedEpisodeFile? {
        if (request.malId <= 0) return null
        val downloads = OfflineDownloads(app)
        downloads.entries().firstNotNullOfOrNull { row ->
            row.file.takeIf { candidate ->
                request.malId == candidate.request.malId &&
                    episodeNumber(candidate.request, candidate.video) == number &&
                    downloads.ready(candidate.key) != null
            }
        }?.let { return it }
        return LocalLibraryStore(app).use { history ->
            history.recentPlayback(limit = 100).firstNotNullOfOrNull { record ->
                val prior = record.request?.takeIf { it.malId == request.malId && it.magnet.isNotBlank() }
                    ?: return@firstNotNullOfOrNull null
                val source = history.confirmedSource(record.sourceKey) ?: return@firstNotNullOfOrNull null
                val video = TorrentVideo(source.fileIndex, source.safePath, source.byteLength)
                prior.takeIf { episodeNumber(it, video) == number }
                    ?.let { runCatching { ConfirmedEpisodeFile(it.copy(fileIndex = video.index), video) }.getOrNull() }
                    ?.takeIf { it.hash == source.infoHash }
            }
        }
    }

    companion object {
        /** Keep scoped absolute numbering out of the on-screen season index. */
        fun episodeNumber(request: PlaybackRequest, video: TorrentVideo): Int? {
            EpisodeIdentity.parseCanonicalKey(request.episodeKey)?.takeIf { it.malId == request.malId }
                ?.episode?.let { return it }
            request.reviewedEpisodeFor(video.path)?.let { return it }
            val name = TorrentEpisodeOrder.episode(video.path) ?: return null
            val scope = MalReleaseScope.forAnime(request.malId) ?: return name.number
            if (name.season != null && name.season != scope.season) return null
            val localCount = scope.absoluteEpisodes.count()
            return when {
                name.season == scope.season && name.number in 1..localCount -> name.number
                name.number in scope.absoluteEpisodes -> name.number - scope.absoluteEpisodes.first + 1
                else -> null
            }
        }

        fun automaticMatches(matches: List<DirectNyaaMatch>, currentHash: String?): List<DirectNyaaMatch> =
            matches.filter { match ->
                val parsed = match.parsed ?: return@filter false
                match.relevance == TitleRelevance.SUITABLE && parsed.episodeKind == EpisodeKind.REGULAR &&
                    parsed.firstEpisode != null && parsed.lastEpisode == null && !parsed.batch &&
                    match.release.seeders != 0 && !match.release.infoHash.equals(currentHash, ignoreCase = true)
            }.take(3)

        /** An RSS episode number alone can never authorize an automatic file choice. */
        fun automaticFile(
            request: PlaybackRequest, query: DirectNyaaSearch, match: DirectNyaaMatch, files: List<TorrentVideo>,
        ): ConfirmedEpisodeFile? {
            val episode = query.episode ?: return null
            val candidate = files.singleOrNull() ?: return null
            val identified = if (request.malId > 0) request.reviewedEpisodeFor(candidate.path)
                else TorrentEpisodeOrder.episode(candidate.path)?.number
            if (identified != episode) return null
            val actual = match.release.copy(title = candidate.path.substringAfterLast('/').substringBeforeLast('.'))
            if (DirectNyaaDiscovery.rank(query, listOf(actual)).singleOrNull()?.relevance != TitleRelevance.SUITABLE)
                return null
            return ConfirmedEpisodeFile(request.copy(fileIndex = candidate.index), candidate)
        }
    }
}
