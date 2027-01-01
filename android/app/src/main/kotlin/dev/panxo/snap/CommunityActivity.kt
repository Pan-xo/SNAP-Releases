package dev.panxo.snap

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class CommunityActivity : PlaybackBrowseActivity() {
    internal companion object {
        private const val MAL_ID = "community_mal_id"
        private const val EPISODE = "community_episode"
        private const val SOURCE = "community_source"
        private const val TITLE = "community_title"
        private const val TOTAL = "community_total"

        fun open(context: Context, malId: Long? = null, episode: Int? = null, sourceKey: String? = null) =
            Intent(context, CommunityActivity::class.java).apply {
                malId?.let { putExtra(MAL_ID, it) }
                episode?.let { putExtra(EPISODE, it) }
                sourceKey?.let { putExtra(SOURCE, it) }
            }
    }

    private data class Selection(val malId: Long, val title: String, val total: Int? = null, val episode: Int? = null)
    private data class Recommendations(
        val live: List<CommunitySuggestion>? = null, val saved: List<String> = emptyList(),
    )

    private val credentials by lazy { GuestTokenStore(applicationContext) }
    private val client by lazy { CommunityClient(credentials) }
    private val episodeSignals by lazy { AnonymousEpisodeSignals(applicationContext) }
    private val lookupCache by lazy { CommunityLookupCache(applicationContext) }
    private val reads = Executors.newSingleThreadExecutor()
    private val writes = Executors.newSingleThreadExecutor()
    private var offlineRefreshAttempted = false
    private var joined = false
    private var writing = false
    private var searching = false
    private var loadGeneration = 0
    private var selection: Selection? = null
    private var source: CommunitySource? = null
    private var sources = emptyList<CommunitySource>()
    private var listed: Recommendations? = null
    private lateinit var status: TextView
    private lateinit var join: Button
    private lateinit var search: Button
    private lateinit var recent: Button
    private lateinit var chosenTitle: TextView
    private lateinit var episodeAction: Button
    private lateinit var contribution: LinearLayout
    private lateinit var results: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MalCatalog.attachCache(this)
        val root = column().apply { setPadding(dp(20), dp(8), dp(20), dp(24)) }
        setBrowseContent(ScrollView(this).apply { addView(root) })
        root.addView(button("‹ Back", ::closeBrowsePage))
        root.addView(heading("Community recommendations", 24))
        root.addView(text(if (BuildConfig.SNAP_PUBLIC_RELEASE) "Find reviewed files for an episode."
            else "Join as a guest to share release mappings and vote. SNAP shares only the mapping and your action.",
            13, palette.muted))
        status = text("", 13, palette.accent).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        root.addView(status)
        join = button("Join community as guest", ::joinGuest).apply {
            isEnabled = false
            visibility = View.GONE
        }
        root.addView(join)
        search = button("Find an anime", ::findAnime)
        root.addView(search)
        recent = button("Choose a recent release", ::chooseSource).apply { visibility = View.GONE }
        root.addView(recent)
        chosenTitle = heading("Choose an anime to see recommendations", 20)
        root.addView(chosenTitle)
        episodeAction = button("Choose episode", ::chooseEpisode).apply { visibility = View.GONE }
        root.addView(episodeAction)
        contribution = column()
        root.addView(contribution)
        results = column()
        root.addView(results)

        val launchId = savedInstanceState?.getLong(MAL_ID)
            ?: intent.getLongExtra(MAL_ID, 0L)
        val launchEpisode = (savedInstanceState?.getInt(EPISODE)
            ?: intent.getIntExtra(EPISODE, 0)).takeIf { it in 1..9999 }
        val launchSource = savedInstanceState?.getString(SOURCE) ?: intent.getStringExtra(SOURCE)
        reads.execute {
            val localSources = runCatching {
                LocalLibraryStore(applicationContext).use { it.communitySources(launchSource) }
            }.getOrDefault(emptyList())
            val selectedSource = localSources.firstOrNull {
                it.file.sourceKey == launchSource && (launchId <= 0 || launchId == it.file.malId)
            }
            val id = launchId.takeIf { it > 0 } ?: selectedSource?.file?.malId
            val cached = id?.let { runCatching { MalCatalog.cachedDetails(it) }.getOrNull() }
            val restored = id?.let {
                val title = cached?.title ?: savedInstanceState?.getString(TITLE)
                    ?: localSources.firstOrNull { row -> row.file.malId == id && row.title.isNotBlank() }?.title
                    ?: "Selected anime"
                Selection(it, title, cached?.episodes?.takeIf { total -> total > 0 }
                    ?: savedInstanceState?.getInt(TOTAL)?.takeIf { total -> total > 0 },
                    launchEpisode ?: selectedSource?.reviewedEpisode)
            }
            val hasGuest = !BuildConfig.SNAP_PUBLIC_RELEASE && runCatching { credentials.read() != null }.getOrDefault(false)
            runWhenActive {
                joined = hasGuest
                sources = localSources
                renderMembership()
                if (selection == null && restored != null) select(restored, selectedSource)
                else renderSelection()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        selection?.let {
            outState.putLong(MAL_ID, it.malId)
            outState.putString(TITLE, it.title)
            outState.putInt(TOTAL, it.total ?: 0)
            outState.putInt(EPISODE, it.episode ?: 0)
        }
        source?.let { outState.putString(SOURCE, it.file.sourceKey) }
        super.onSaveInstanceState(outState)
    }

    private fun select(value: Selection, file: CommunitySource? = null) {
        selection = value
        source = file ?: value.episode?.let { episode ->
            sources.singleOrNull { it.file.malId == value.malId && it.reviewedEpisode == episode }
        }
        renderSelection()
        loadRecommendations()
    }

    private fun renderSelection() {
        val current = selection
        chosenTitle.text = current?.title ?: "Choose an anime to see recommendations"
        recent.visibility = if (sources.isEmpty()) View.GONE else View.VISIBLE
        episodeAction.visibility = if (current == null) View.GONE else View.VISIBLE
        episodeAction.text = current?.episode?.let { "Episode $it ▾" } ?: "Choose episode"
        contribution.removeAllViews()
        if (current == null || BuildConfig.SNAP_PUBLIC_RELEASE) return
        val activeSource = source
        val episode = current.episode
        if (activeSource == null || episode == null) return
        contribution.addView(text("Selected release", 13, palette.muted))
        contribution.addView(text(activeSource.fileName, 16))
        val release = CommunityRelease.from(activeSource, current.malId, episode)
        if (release != null) {
            contribution.addView(button("Recommend this release") {
                confirmSubmission(current.title, release)
            }.apply { isEnabled = joined && !writing && CommunityClient.enabled })
        } else {
            contribution.addView(text("Choose a confirmed file for Episode $episode.", 13, palette.muted))
        }
    }

    private fun chooseSource() {
        val current = selection
        val ordered = sources.sortedByDescending { it.file.malId == current?.malId }
        AlertDialog.Builder(this).setTitle("Choose a recent release")
            .setItems(ordered.map {
                listOfNotNull(
                    it.title.ifBlank { "Selected anime" },
                    it.reviewedEpisode?.let { ep -> "Episode $ep" },
                    it.fileName,
                ).joinToString("\n")
            }.toTypedArray()) { _, index ->
                val chosen = ordered[index]
                val id = chosen.file.malId ?: return@setItems
                val sameAnime = current?.takeIf { it.malId == id }
                val next = (sameAnime ?: Selection(id, chosen.title.ifBlank { "Selected anime" }))
                    .copy(episode = chosen.reviewedEpisode ?: sameAnime?.episode)
                select(next, chosen)
                if (next.episode == null) chooseEpisode()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun chooseEpisode() {
        val current = selection ?: return
        val picker = NumberPicker(this).apply {
            minValue = 1
            maxValue = (current.total ?: 9999).coerceIn(1, 9999)
            value = (current.episode ?: 1).coerceIn(1, maxValue)
            wrapSelectorWheel = false
            contentDescription = "Episode number"
        }
        AlertDialog.Builder(this).setTitle("Choose episode").setView(picker)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Show recommendations") { _, _ ->
                picker.clearFocus()
                val chosen = source?.takeIf { it.file.reviewedEpisodeKey == null || it.reviewedEpisode == picker.value }
                select(current.copy(episode = picker.value), chosen)
            }.show()
    }

    private fun findAnime() {
        val input = EditText(this).apply {
            hint = "Anime title"
            setSingleLine(true)
            setTextColor(palette.text)
            setHintTextColor(palette.muted)
        }
        AlertDialog.Builder(this).setTitle("Find an anime").setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Search") { _, _ ->
                input.text.toString().trim().take(100).takeIf(String::isNotBlank)?.let(::searchAnime)
            }.show()
    }

    private fun searchAnime(term: String) {
        if (searching) return
        searching = true
        search.isEnabled = false
        setStatus("Searching MyAnimeList…")
        reads.execute {
            val live = runCatching { MalCatalog.searchPage(term, BuildConfig.MAL_CLIENT_ID).anime }
            val matches = live.getOrElse {
                runCatching {
                    LocalLibraryStore(applicationContext).use { library ->
                        library.cachedTitles(term).map { cached ->
                            MalAnime(cached.malId, cached.title, cached.posterUrl, 0, 0.0)
                        }
                    }
                }.getOrDefault(emptyList())
            }
            runWhenActive {
                searching = false
                search.isEnabled = true
                setStatus(when {
                    matches.isEmpty() && live.isFailure -> "MyAnimeList unavailable. Try again or choose a recent release."
                    matches.isEmpty() -> "No anime match that search."
                    live.isFailure -> "Showing saved anime."
                    else -> ""
                })
                if (matches.isNotEmpty()) {
                    AlertDialog.Builder(this).setTitle("Select anime")
                        .setItems(matches.map { anime ->
                            listOf(anime.title, anime.searchCaption).filter(String::isNotBlank).joinToString("\n")
                        }.toTypedArray()) { _, index ->
                            val anime = matches[index]
                            select(Selection(anime.id, anime.title, anime.episodes.takeIf { it > 0 }))
                            chooseEpisode()
                        }.setNegativeButton("Cancel", null).show()
                }
            }
        }
    }

    private fun loadRecommendations() {
        val ticket = ++loadGeneration
        val current = selection ?: return
        val episode = current.episode
        listed = null
        renderRecommendations()
        if (episode == null) return
        reads.execute {
            val public = if (CommunityClient.enabled) {
                runCatching { client.suggestions(current.malId, episode) }.getOrNull()
            } else null
            val cached = if (public == null) {
                runCatching { lookupCache.read(current.malId, episode) }.getOrNull()
                    ?: savedRecommendations(current.malId, episode)
            } else {
                runCatching { lookupCache.replace(current.malId, episode, public) }
                emptyList()
            }
            runWhenActive {
                if (ticket == loadGeneration) {
                    listed = Recommendations(public, cached)
                    renderRecommendations()
                }
            }
        }
    }

    private fun savedRecommendations(malId: Long, episode: Int): List<String> = runCatching {
        CommunityCache(applicationContext).use { cache ->
            if (!offlineRefreshAttempted && PublicDatasetOrigins.PRIMARY.isNotBlank()) {
                offlineRefreshAttempted = true
                runCatching { CommunityDatasetSync(applicationContext, cache).sync() }
            }
            if (CommunityDatasetSync.isRecent(applicationContext)) cache.recommendations(malId, episode)
                .filter { it.status == "verified" }.map { it.title }
            else emptyList()
        }
    }.getOrDefault(emptyList())

    private fun renderRecommendations() {
        results.removeAllViews()
        val episode = selection?.episode ?: return
        results.addView(heading("Recommendations for Episode $episode", 19))
        val response = listed
        if (response == null) {
            results.addView(text("Loading recommendations…", 13, palette.muted))
            return
        }
        if (response.live == null) {
            results.addView(text("Community service unavailable.", 13, palette.muted))
            if (response.saved.isNotEmpty()) {
                results.addView(heading("Saved recommendations", 16))
                results.addView(text("Recent corrections may be missing while offline.", 13, palette.muted))
            }
            response.saved.forEach { results.addView(text(it, 15)) }
            results.addView(button("Retry recommendations", ::loadRecommendations))
        } else if (response.live.isEmpty()) {
            results.addView(text("No approved recommendations for this episode yet.", 13, palette.muted))
        } else {
            response.live.forEach { results.addView(suggestionCard(it)) }
        }
    }

    private fun suggestionCard(suggestion: CommunitySuggestion) = column().apply {
        setBackgroundColor(palette.surface)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) }
        addView(heading(suggestion.title ?: suggestion.fileName, 16))
        if (suggestion.title != null && suggestion.title != suggestion.fileName) {
            addView(text(suggestion.fileName, 13, palette.muted))
        }
        if (BuildConfig.SNAP_PUBLIC_RELEASE) {
            val selected = selection ?: return@apply
            val episode = selected.episode ?: return@apply
            val hash = suggestion.infoHash ?: return@apply
            if (BuildConfig.SNAP_COMMUNITY_SIGNALS && suggestion.fileIndex >= 0 &&
                selected.malId in 1..9_007_199_254_740_991L && episode in 1..9999) {
                val report = EpisodeSignal(selected.malId, episode, hash, suggestion.fileIndex, true)
                addView(button("Report wrong episode") {
                    AlertDialog.Builder(this@CommunityActivity).setTitle("Report wrong episode?")
                        .setMessage("SNAP sends the anime ID, episode, public torrent hash and file number for review.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Report") { _, _ ->
                            if (episodeSignals.enqueue(report)) setStatus("Report queued for review.")
                        }.show()
                })
            }
        } else {
            addView(text("${suggestion.upvotes} correct · ${suggestion.downvotes} incorrect · ${suggestion.reports} reports",
                13, palette.muted))
        }
        if (!BuildConfig.SNAP_PUBLIC_RELEASE && joined) {
            val votes = LinearLayout(this@CommunityActivity)
            listOf("Correct" to "up", "Incorrect" to "down").forEach { (name, direction) ->
                votes.addView(button(name) {
                    writeAction("Vote recorded", refresh = true) { client.vote(suggestion.id, direction) }
                }.apply { isEnabled = !writing }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            addView(votes)
            addView(button("Report wrong episode") {
                AlertDialog.Builder(this@CommunityActivity).setTitle("Report wrong episode?")
                    .setMessage(suggestion.fileName).setNegativeButton("Cancel", null)
                    .setPositiveButton("Report") { _, _ ->
                        writeAction("Report submitted", refresh = true) {
                            client.report(suggestion.id, "wrong_anime_or_episode")
                        }
                    }.show()
            }.apply { isEnabled = !writing })
        }
    }

    private fun joinGuest() {
        AlertDialog.Builder(this).setTitle("Join the SNAP community?")
            .setMessage("SNAP will create a pseudonymous guest account for recommendations, votes, and reports.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Join as guest") { _, _ ->
                writeAction("Community guest account ready", refresh = false) { client.joinGuest() }
            }.show()
    }

    private fun confirmSubmission(title: String, release: CommunityRelease) {
        AlertDialog.Builder(this).setTitle("Recommend this release?")
            .setMessage("$title · Episode ${release.episode}\n\n${release.fileName}\n\n" +
                "Confirm that this file contains the selected episode. SNAP shares its torrent hash, file index, " +
                "filename, and anime episode with community moderators.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Submit recommendation") { _, _ ->
                writeAction("Recommendation submitted for review", refresh = false) { client.submit(release) }
            }.show()
    }

    private fun writeAction(message: String, refresh: Boolean, action: () -> Unit) {
        if (writing || !CommunityClient.enabled) return
        writing = true
        setStatus("Contacting SNAP community…")
        renderMembership()
        renderSelection()
        renderRecommendations()
        writes.execute {
            val attempt = runCatching(action)
            val problem = attempt.exceptionOrNull()
            if (problem is CommunityHttpError && problem.status == 401) credentials.clear()
            val hasGuest = runCatching { credentials.read() != null }.getOrDefault(false)
            runWhenActive {
                writing = false
                joined = hasGuest
                renderMembership()
                renderSelection()
                renderRecommendations()
                setStatus(when ((problem as? CommunityHttpError)?.status) {
                    401 -> "Your guest session expired. Join again to contribute."
                    403 -> "This action is unavailable for your guest account."
                    429 -> "Please wait before contributing again."
                    null -> if (problem == null) message else "Community request failed. Try again."
                    else -> "The community could not accept this action."
                })
                if (refresh && problem == null) loadRecommendations()
            }
        }
    }

    private fun renderMembership() {
        join.visibility = if (BuildConfig.SNAP_PUBLIC_RELEASE || joined) View.GONE else View.VISIBLE
        join.isEnabled = !BuildConfig.SNAP_PUBLIC_RELEASE && !writing && CommunityClient.enabled
    }

    private fun setStatus(message: String) {
        status.text = message
        status.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    private fun runWhenActive(action: () -> Unit) = runOnUiThread {
        if (!isDestroyed && !isFinishing) action()
    }

    override fun onDestroy() {
        reads.shutdownNow()
        // Let any expressly confirmed contribution finish even if the screen closes.
        writes.shutdown()
        super.onDestroy()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun heading(value: String, size: Int) = text(value, size).apply {
        setTypeface(null, Typeface.BOLD)
        isAccessibilityHeading = true
    }
    private fun text(value: String, size: Int, color: Int = palette.text) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setPadding(0, dp(8), 0, dp(8))
    }
    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { action() }
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
