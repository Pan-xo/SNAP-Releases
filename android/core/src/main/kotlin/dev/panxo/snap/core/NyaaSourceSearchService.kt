package dev.panxo.snap.core

/** A normal Search tab can consume this without MAL configuration or synthetic IDs. */
enum class NyaaSearchState {
    MATCHES, NO_RELEVANT, EMPTY, PROVIDER_FAILURE, PARTIAL_FAILURE, SNAPSHOT_MATCHES,
    SHARED_RELAY_MATCHES, RELAY_MATCHES, SAVED_FEED, CANCELLED
}
data class NyaaSearchReport(
    val state: NyaaSearchState,
    val matches: List<DirectNyaaMatch>,
    val attemptedQueries: Int,
    val failure: NyaaFetchResult.Failure? = null,
)

/** Run off the Android UI thread. D08 must ignore reports from obsolete search generations. */
class NyaaSourceSearchService(
    private val fetcher: (String, () -> Boolean) -> NyaaFetchResult =
        { term, cancelled -> NyaaSourceClient().fetch(term, cancelled) },
) {
    fun search(context: DirectNyaaSearch, cancelled: () -> Boolean = { false }): NyaaSearchReport =
        search(context, cancelled, snapshot = null)

    fun search(
        context: DirectNyaaSearch,
        cancelled: () -> Boolean,
        snapshot: ((String, () -> Boolean) -> NyaaFetchResult)?,
        relay: ((String, () -> Boolean) -> NyaaFetchResult)? = null,
        sharedRelay: ((String, () -> Boolean) -> NyaaFetchResult)? = null,
        savedFeed: () -> List<NyaaRelease> = { emptyList() },
        preferShared: Boolean = false,
    ): NyaaSearchReport {
        val all = mutableListOf<NyaaRelease>()
        var completed = 0
        var attempts = 0
        var failure: NyaaFetchResult.Failure? = null
        val terms = DirectNyaaDiscovery.plan(context)
        val collectAliases = context.includeAliasResults && terms.size > 1
        val sharedTerm = context.releaseScope?.sharedTerm(context.episode) ?: terms.firstOrNull()
        var initialState: NyaaSearchState? = null
        fun cancelledReport() = NyaaSearchReport(NyaaSearchState.CANCELLED, emptyList(), attempts)
        fun matches(releases: List<NyaaRelease>) = DirectNyaaDiscovery.rank(context, releases)
            .filter { it.parsed != null && it.relevance != TitleRelevance.UNRELATED }
        if (cancelled()) return cancelledReport()
        // Catalog anime pages should agree across networks. Manual searches retain
        // their local/direct order; explicit Jina opt-outs use the read-only index.
        val primary = if (preferShared) sharedRelay ?: snapshot else null
        if (primary != null && sharedTerm != null) {
            attempts++
            val result = primary(sharedTerm, cancelled)
            if (cancelled() || result is NyaaFetchResult.Failure && result.kind == NyaaFailureKind.CANCELLED)
                return cancelledReport()
            if (result is NyaaFetchResult.Success) {
                val hits = matches(result.releases)
                if (hits.isNotEmpty()) {
                    val route = if (sharedRelay != null) NyaaSearchState.SHARED_RELAY_MATCHES
                        else NyaaSearchState.SNAPSHOT_MATCHES
                    if (!collectAliases) return NyaaSearchReport(route, hits, attempts)
                    all.addAll(hits.map { it.release })
                    initialState = route
                }
            }
        }
        val local = matches(savedFeed())
        if (cancelled()) return cancelledReport()
        if (local.isNotEmpty()) {
            if (!collectAliases) return NyaaSearchReport(NyaaSearchState.SAVED_FEED, local, attempts)
            all.addAll(local.map { it.release })
            if (initialState == null) initialState = NyaaSearchState.SAVED_FEED
        }
        val episode = context.episode
        val episodeTerm = if (episode != null) terms.firstOrNull()?.let {
            "$it ${episode.toString().padStart(2, '0')}".takeIf { query -> query.length <= 160 }
        } else null
        // The shared Jina cache and SQLite catalog stay keyed by title.
        val scopedTerm = sharedTerm.takeIf { context.releaseScope != null }
        val scopedTerms = listOfNotNull(scopedTerm, context.releaseScope?.sharedTitle).distinct()
        val directTerms = if (collectAliases)
            (terms.take(2) + listOfNotNull(episodeTerm) + scopedTerms + terms).distinct().take(4)
        else (scopedTerms + listOfNotNull(episodeTerm) + terms).distinct().take(4)
        val missingTitles = terms.toMutableSet()
        for (term in directTerms) {
            if (cancelled()) return NyaaSearchReport(NyaaSearchState.CANCELLED,
                emptyList(), attempts)
            attempts++
            when (val response = fetcher(term, cancelled)) {
                is NyaaFetchResult.Success -> {
                    if (collectAliases) {
                        val hits = matches(response.releases)
                        all.addAll(hits.map { it.release })
                        if (hits.isNotEmpty()) missingTitles.remove(term)
                    } else all.addAll(response.releases)
                    completed++
                }
                is NyaaFetchResult.Empty -> completed++
                is NyaaFetchResult.Failure -> {
                    if (response.kind == NyaaFailureKind.CANCELLED || cancelled())
                        return NyaaSearchReport(NyaaSearchState.CANCELLED,
                            emptyList(), attempts)
                    failure = response
                    // A refused, challenged or offline provider is not an invitation to retry
                    // more titles on the same host. Preserve the successful partial results.
                    break
                }
            }
            val provisional = DirectNyaaDiscovery.rank(context, all)
            if (!collectAliases && provisional.any { it.relevance == TitleRelevance.SUITABLE }) break
            // Even a nonempty but entirely unrelated response must not block better aliases.
        }
        if (cancelled()) return NyaaSearchReport(NyaaSearchState.CANCELLED,
            emptyList(), attempts)
        if (collectAliases && snapshot != null && all.isNotEmpty()) {
            // Fill gaps with read-only SQLite searches, even when another title matched.
            // Shared and phone live relays retain their one-request budgets.
            for (term in missingTitles) {
                if (preferShared && sharedRelay == null && term == sharedTerm) continue
                if (cancelled()) return cancelledReport()
                attempts++
                when (val response = snapshot(term, cancelled)) {
                    is NyaaFetchResult.Success -> all.addAll(matches(response.releases).map { it.release })
                    is NyaaFetchResult.Failure -> {
                        if (response.kind == NyaaFailureKind.CANCELLED || cancelled()) return cancelledReport()
                        break
                    }
                    else -> Unit
                }
            }
        }
        if (cancelled()) return cancelledReport()
        val ranked = DirectNyaaDiscovery.rank(context, all)
        val state = when {
            initialState != null -> initialState
            failure != null && completed == 0 -> NyaaSearchState.PROVIDER_FAILURE
            failure != null -> NyaaSearchState.PARTIAL_FAILURE
            ranked.any { it.relevance != TitleRelevance.UNRELATED } -> NyaaSearchState.MATCHES
            ranked.isNotEmpty() -> NyaaSearchState.NO_RELEVANT
            else -> NyaaSearchState.EMPTY
        }
        if (terms.isNotEmpty() && ranked.none { it.parsed != null && it.relevance != TitleRelevance.UNRELATED }) {
            var relayState: NyaaSearchState? = null
            val fallbacks = listOf(
                NyaaSearchState.SHARED_RELAY_MATCHES to sharedRelay.takeUnless { preferShared },
                NyaaSearchState.RELAY_MATCHES to relay,
                NyaaSearchState.SNAPSHOT_MATCHES to snapshot,
            )
            for ((fallbackState, fetch) in fallbacks) {
                if (fetch == null) continue
                if (relayState != null && fallbackState != NyaaSearchState.SNAPSHOT_MATCHES) continue
                // Both relays make one title request per search. The read-only
                // catalog can cheaply check aliases if the main title misses.
                val fallbackTerms = if (fallbackState == NyaaSearchState.SNAPSHOT_MATCHES) {
                    (scopedTerms + terms).distinct()
                        .filterNot { preferShared && sharedRelay == null && it == sharedTerm }
                } else listOfNotNull(sharedTerm)
                for (term in fallbackTerms) {
                    if (cancelled()) return cancelledReport()
                    attempts++
                    when (val result = fetch(term, cancelled)) {
                        is NyaaFetchResult.Success -> {
                            if (cancelled()) return cancelledReport()
                            val hits = matches(result.releases)
                            if (hits.isNotEmpty()) {
                                if (!collectAliases) return NyaaSearchReport(fallbackState, hits, attempts)
                                all.addAll(hits.map { it.release })
                                if (fallbackState != NyaaSearchState.SNAPSHOT_MATCHES) relayState = fallbackState
                            }
                        }
                        is NyaaFetchResult.Empty -> Unit
                        is NyaaFetchResult.Failure -> {
                            if (result.kind == NyaaFailureKind.CANCELLED || cancelled()) return cancelledReport()
                            break
                        }
                    }
                }
                if (collectAliases && fallbackState == NyaaSearchState.SNAPSHOT_MATCHES) {
                    val hits = matches(all)
                    if (hits.isNotEmpty()) return NyaaSearchReport(relayState ?: fallbackState, hits, attempts)
                }
            }
            relayState?.let { return NyaaSearchReport(it, matches(all), attempts) }
        }
        if (cancelled()) return cancelledReport()
        return NyaaSearchReport(state, ranked, attempts, failure)
    }
}
