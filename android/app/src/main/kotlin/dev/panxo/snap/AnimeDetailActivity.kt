package dev.panxo.snap

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import dev.panxo.snap.core.MalCatalogPolicy
import dev.panxo.snap.core.MalSourceInputPolicy
import dev.panxo.snap.core.TitleRelevance
import dev.panxo.snap.core.DirectNyaaSearch
import dev.panxo.snap.core.MalReleaseScope
import dev.panxo.snap.core.DirectNyaaMatch
import dev.panxo.snap.core.NyaaSearchReport
import dev.panxo.snap.core.NyaaSearchState
import dev.panxo.snap.core.NyaaSourceSelection
import dev.panxo.snap.core.userMessage
import java.text.NumberFormat
import java.util.Locale

/** MAL owns details; Nyaa supplies the user-selected, unverified torrent. */
class AnimeDetailActivity : PlaybackBrowseActivity() {
    internal companion object {
        const val EXTRA_UPCOMING = "upcoming"
        const val EXTRA_SOURCE_EPISODE = "source_episode"
        const val EXTRA_POSTER_URL = "poster_url"
        private const val EXTRA_VERIFY_AIRING = "verify_airing"
        private const val EXTRA_BROWSE_FRANCHISE = "browse_franchise"
    }

    private val malId by lazy { intent.getLongExtra("mal_id", -1L) }
    private val title by lazy { intent.getStringExtra("anime_title").orEmpty() }
    private val upcoming: Boolean get() = detail?.status == "not_yet_aired" ||
        (detail?.status.isNullOrBlank() && intent.getBooleanExtra(EXTRA_UPCOMING, false))
    private val waitingForAiringStatus: Boolean get() =
        intent.getBooleanExtra(EXTRA_VERIFY_AIRING, false) &&
            detail?.status !in setOf("currently_airing", "finished_airing", "not_yet_aired")
    private val clientId: String get() = BuildConfig.MAL_CLIENT_ID
    private lateinit var results: LinearLayout
    private lateinit var metadata: TextView
    private lateinit var synopsis: TextView
    private lateinit var catalogFacts: TextView
    private lateinit var info: TextView
    private lateinit var cover: ImageView
    private lateinit var sourceSection: LinearLayout
    private lateinit var sourceAvailability: TextView
    private lateinit var franchise: LinearLayout
    private val timelineWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val franchiseLoader by lazy {
        MalFranchise { id ->
            val cached = MalCatalog.cachedDetails(id)
            if (cached != null && cached.extra.related.none { it.relation.isBlank() }) cached
            else MalCatalog.details(id, clientId, allowCache = false)
        }
    }
    private val timelineRows = mutableSetOf<Long>()
    private lateinit var about: Button
    private lateinit var pictures: Button
    private lateinit var resume: Button
    private var displayedPoster: String? = null
    private lateinit var retryMetadata: Button
    private var requestedEpisode: Int? = null
    private var requestedQuery: String? = null
    private var requestedSeason: Int? = null
    private var requestedCour: Int? = null
    private lateinit var episodeButton: Button
    private lateinit var releaseHeading: TextView
    private var sourceQuery: DirectNyaaSearch? = null
    private var detailGeneration = 0
    private var detail: MalAnimeDetails? = null
    @Volatile private var generation = 0
    private val library by lazy { LocalLibraryStore(this) }
    private val watchlist by lazy { MalWatchlist.get(this) }
    private lateinit var listControls: WatchlistControls
    private var listObserver: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MalCatalog.attachCache(this)
        val initialEpisode = if (savedInstanceState == null) {
            intent.getIntExtra(EXTRA_SOURCE_EPISODE, 0)
        } else {
            savedInstanceState.getInt("selected_episode", 0)
        }
        requestedEpisode = initialEpisode.takeIf { MalSourceInputPolicy.episodeAllowed(it, knownTotal = null) }
        requestedSeason = savedInstanceState?.getInt("selected_season", 0)?.takeIf { it > 0 }
        requestedCour = savedInstanceState?.getInt("selected_cour", 0)?.takeIf { it > 0 }
        requestedQuery = savedInstanceState?.getString("source_title")
        if (malId <= 0 || title.isBlank()) { finish(); return }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(20))
            setBackgroundColor(palette.background)
        }
        val surface = palette.background
        val scroll = ScrollView(this).apply {
            setBackgroundColor(surface)
            isFillViewport = true
            addView(root)
        }
        setBrowseContent(scroll, surfaceColor = surface)
        val back = TextView(this).apply {
            text = "‹"
            textSize = 36f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Back to anime browsing"
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { closeBrowsePage() }
        }
        root.addView(back, LinearLayout.LayoutParams(dp(52), dp(52)))
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val detailsColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(header)
        cover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(surface)
            setImageResource(R.drawable.ic_anime_placeholder)
            contentDescription = "Anime poster"
        }
        header.addView(cover, LinearLayout.LayoutParams(-1, dp(290)))
        header.addView(detailsColumn, LinearLayout.LayoutParams(-1, -2))
        fun fitDetailViewport() {
            val availableWidth = scroll.width - scroll.paddingLeft - scroll.paddingRight
            val availableHeight = browseHeightForArtwork()
            if (availableWidth < 1 || availableHeight < 1) return
            val density = resources.displayMetrics.density
            val gutter = BrowseSizing.centeredGutter(availableWidth, density, maxContentDp = 1080)
            SnapWindow.pad(root, gutter, root.paddingTop, gutter, root.paddingBottom)
            val width = (availableWidth - gutter * 2).coerceAtLeast(1)
            val wide = BrowseSizing.detailUsesColumns(width, density, resources.configuration.fontScale)
            val posterWidth = if (wide) width * 2 / 5 else width
            val height = minOf(posterWidth * 3 / 2, (availableHeight * if (wide) 0.84f else 0.58f).toInt())
                .coerceAtLeast(dp(140))
            val orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            if (header.orientation != orientation) {
                header.orientation = orientation
                detailsColumn.layoutParams = if (wide) LinearLayout.LayoutParams(0, -2, 1f)
                    else LinearLayout.LayoutParams(-1, -2)
            }
            if (cover.layoutParams.width == posterWidth && cover.layoutParams.height == height) return
            cover.layoutParams = LinearLayout.LayoutParams(posterWidth, height).apply {
                if (wide) marginEnd = dp(20) else gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitDetailViewport() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitDetailViewport() }
        onBrowseInsetsChanged = ::fitDetailViewport
        SnapMotion.reveal(root, dp(8))
        showPoster(MalCatalog.cachedDetails(malId)?.posterUrl ?: intent.getStringExtra(EXTRA_POSTER_URL))
        detailsColumn.addView(label(title, 26).apply { setTypeface(null, Typeface.BOLD) })
        library.rememberAnime(malId, title, null)
        resume = Button(this).apply {
            text = "Resume"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener {
                val saved = library.resumeAnime(malId) ?: return@setOnClickListener
                startActivity(Intent(this@AnimeDetailActivity, PlayerActivity::class.java)
                    .putExtra("request", saved.json())
                    .putExtra(PlayerActivity.EXTRA_RESUME_CONFIRMED_FILE, true))
            }
        }
        detailsColumn.addView(resume)
        listControls = WatchlistControls(this, watchlist, ::watchlistAnime, showRating = true)
        detailsColumn.addView(listControls)
        metadata = label("Loading MyAnimeList details…", 13)
        detailsColumn.addView(metadata)
        catalogFacts = label("", 13).apply {
            setTextColor(palette.accent)
            visibility = View.GONE
        }
        detailsColumn.addView(catalogFacts)
        retryMetadata = Button(this).apply {
            text = "Retry MAL details"
            isAllCaps = false
            contentDescription = "Retry MyAnimeList anime details"
            minHeight = dp(48)
            visibility = View.GONE
            setOnClickListener { load() }
        }
        detailsColumn.addView(retryMetadata)
        detailsColumn.addView(sectionTitle("Overview"))
        synopsis = label("", 14).apply { maxLines = 4 }
        detailsColumn.addView(synopsis)
        val synopsisExpand = Button(this).apply {
            text = "Read full synopsis"
            isAllCaps = false
            minHeight = dp(48)
            contentDescription = "Expand or collapse anime synopsis"
            setOnClickListener {
                val expanded = synopsis.maxLines > 4
                synopsis.maxLines = if (expanded) 4 else Int.MAX_VALUE
                text = if (expanded) "Read full synopsis" else "Show less synopsis"
            }
        }
        detailsColumn.addView(synopsisExpand)
        about = Button(this).apply {
            text = "About this anime"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { showAbout() }
        }
        detailsColumn.addView(about)
        pictures = Button(this).apply {
            text = "Artwork gallery"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { showGallery() }
        }
        detailsColumn.addView(pictures)
        if (malId > 0) addTimelineGroup(detailsColumn, "Franchise timeline") {
            listOf(MalAnimeLink(malId, detail?.title ?: title, detail?.posterUrl, ""))
        }
        sourceAvailability = label("", 13)
        root.addView(sourceAvailability)
        sourceSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(sourceSection)
        sourceSection.addView(sectionTitle("Episodes"))
        episodeButton = Button(this).apply {
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { chooseEpisode() }
        }
        sourceSection.addView(episodeButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(56),
        ).apply { bottomMargin = dp(14) })
        releaseHeading = sectionTitle("")
        sourceSection.addView(releaseHeading)
        updateEpisodeLabel()
        info = label("Searching releases…", 13)
        sourceSection.addView(info)
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sourceSection.addView(results)
        fun sourceAction(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { action() }
        }
        sourceSection.addSourceTools(
            sourceAction("Retry source search") { discoverSources() },
            sourceAction("Find Nyaa releases on the web") {
                openNyaaWebSearch(sourceQuery?.title ?: requestedQuery ?: detail?.title ?: title)
            },
            sourceAction("Refine sources", ::showRefine).apply {
                contentDescription = "Refine source search, episode and season"
            },
        )
        if (malId > 0) sourceSection.addView(sourceAction("Community recommendations") {
            startActivity(CommunityActivity.open(this, malId, requestedEpisode))
        })
        franchise = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(franchise)
        root.addView(AnimeCharacterShelf(this, malId))
        root.addView(Button(this).apply {
            text = "Find MAL discussions"
            isAllCaps = false
            setOnClickListener {
                startActivity(Intent(this@AnimeDetailActivity, MalForumActivity::class.java)
                    .putExtra(MalForumActivity.EXTRA_QUERY, detail?.title ?: title)
                    .putExtra(MalForumActivity.EXTRA_EPISODE, requestedEpisode ?: 0))
            }
        })
        MalCatalog.cachedDetails(malId)?.let { renderDetails(it, cached = true) }
        updateSourceVisibility()
        load()
        discoverSources(force = false)
        if (savedInstanceState == null && intent.getBooleanExtra("choose_source", false)) {
            scroll.post { scroll.scrollTo(0, sourceSection.top) }
        }
    }

    override fun onStart() {
        super.onStart()
        updateResumeAction()
        if (!::listControls.isInitialized) return
        listControls.render()
        listObserver = watchlist.observe { if (!isDestroyed) listControls.render() }
        watchlist.refresh()
    }

    private fun updateResumeAction() {
        if (!::resume.isInitialized) return
        resume.visibility = if (!upcoming && library.resumeAnime(malId) != null) View.VISIBLE else View.GONE
    }

    override fun onStop() {
        listObserver?.close()
        listObserver = null
        super.onStop()
    }

    /** User deliberately selects a number; no episode is inferred on detail open. */
    private fun chooseEpisode() {
        val count = MalCatalogPolicy.episodes(detail?.episodes ?: 0) ?: 9999
        val picker = NumberPicker(this).apply {
            minValue = 1
            maxValue = count.coerceIn(1, 9999)
            value = requestedEpisode?.coerceIn(1, maxValue) ?: 1
            wrapSelectorWheel = false
            contentDescription = "Episode number"
        }
        AlertDialog.Builder(this)
            .setTitle("Choose episode")
            .setView(picker)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Any episode") { _, _ ->
                requestedEpisode = null
                updateEpisodeLabel()
                discoverSources()
            }
            .setPositiveButton("Apply filter") { _, _ ->
                picker.clearFocus()
                requestedEpisode = picker.value
                updateEpisodeLabel()
                discoverSources()
            }.show()
    }

    private fun updateEpisodeLabel() {
        if (::episodeButton.isInitialized) {
            episodeButton.text = requestedEpisode?.let { "Episode $it ▾" } ?: "Any episode ▾"
        }
        if (::releaseHeading.isInitialized) {
            releaseHeading.text = requestedEpisode?.let { "Releases for Episode $it" } ?: "Available sources"
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        requestedEpisode?.let { outState.putInt("selected_episode", it) }
        requestedSeason?.let { outState.putInt("selected_season", it) }
        requestedCour?.let { outState.putInt("selected_cour", it) }
        requestedQuery?.let { outState.putString("source_title", it) }
        super.onSaveInstanceState(outState)
    }

    private fun showRefine() {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        fun field(hintText: String, numeric: Boolean, value: String): EditText =
            EditText(this).apply {
                hint = hintText
                contentDescription = hintText
                if (numeric) inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setSingleLine(true)
                setText(value)
                form.addView(this)
            }
        val titleQuery = field("Custom source title (optional)", false, requestedQuery.orEmpty())
        val ep = field("Episode number (optional)", true, requestedEpisode?.toString().orEmpty())
        val season = field("Season (optional)", true, requestedSeason?.toString().orEmpty())
        val cour = field("Cour (optional)", true, requestedCour?.toString().orEmpty())
        form.addView(Button(this).apply {
            text = "Nyaa connection options"
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { showNyaaConnectionOptions { discoverSources() } }
        })
        AlertDialog.Builder(this).setTitle("Refine source search")
            .setView(form)
            .setPositiveButton("Search") { _, _ ->
                val chosenEpisode = ep.text.toString().takeIf { it.isNotBlank() }?.toIntOrNull()
                val chosenSeason = season.text.toString().takeIf { it.isNotBlank() }?.toIntOrNull()
                val chosenCour = cour.text.toString().takeIf { it.isNotBlank() }?.toIntOrNull()
                val override = titleQuery.text.toString().trim().takeIf { it.isNotBlank() }
                val valid = (ep.text.isBlank() || chosenEpisode != null &&
                    MalSourceInputPolicy.episodeAllowed(chosenEpisode, MalCatalogPolicy.episodes(detail?.episodes ?: 0))) &&
                    (season.text.isBlank() || chosenSeason != null && chosenSeason in 1..99) &&
                    (cour.text.isBlank() || chosenCour != null && chosenCour in 1..4) &&
                    (override == null || override.length <= 160)
                if (!valid) {
                    showSourceStatus("Invalid refinement. Episode refinement supports 1–9999, season 1–99, cour 1–4. Longer series can still use title-level Sources and file selection.")
                } else {
                    requestedEpisode = chosenEpisode
                    requestedSeason = chosenSeason
                    requestedCour = chosenCour
                    requestedQuery = override
                    updateEpisodeLabel()
                    discoverSources()
                }
            }.setNeutralButton("Reset") { _, _ ->
                requestedEpisode = null; requestedSeason = null
                requestedCour = null; requestedQuery = null
                updateEpisodeLabel()
                discoverSources()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun load() {
        val ticket = ++detailGeneration
        retryMetadata.visibility = View.GONE
        if (clientId.isBlank()) {
            MalCatalog.cachedDetails(malId)?.let { renderDetails(it, cached = true) }
                ?: run { metadata.text = "MAL catalog unavailable in this build." + sourceAvailabilityNote() }
            return
        }
        if (detail == null) metadata.text = "Loading MyAnimeList details…"
        Thread {
            val snapshot = MalCatalog.resolveMetadata(malId, clientId, forceRefresh = true)
            runOnUiThread {
                if (isFinishing || isDestroyed || ticket != detailGeneration) return@runOnUiThread
                snapshot.details?.let { renderDetails(it, cached = snapshot.staleOrOffline) }
                    ?: run {
                        metadata.text = (snapshot.message ?: "MAL unavailable.") + sourceAvailabilityNote()
                    }
                if (snapshot.staleOrOffline && snapshot.details != null) {
                    snapshot.message?.let { reason ->
                        metadata.text = metadata.text.toString() + "\n" + reason
                    }
                }
                if (snapshot.staleOrOffline) retryMetadata.visibility = View.VISIBLE
            }
        }.start()
    }

    private fun sourceAvailabilityNote() = if (upcoming || waitingForAiringStatus) "" else " Sources remain searchable."

    private fun updateSourceVisibility() {
        val blocked = upcoming || waitingForAiringStatus
        if (blocked && sourceSection.visibility != View.GONE) {
            generation++
            sourceQuery = null
        }
        sourceSection.visibility = if (blocked) View.GONE else View.VISIBLE
        sourceAvailability.visibility = if (blocked) View.VISIBLE else View.GONE
        sourceAvailability.text = if (upcoming) "Source search is unavailable for upcoming anime."
            else "Source search is available once MAL confirms the airing status."
    }

    private fun renderDetails(anime: MalAnimeDetails, cached: Boolean) {
        if (anime.id != malId) return
        detail = anime
        updateResumeAction()
        updateSourceVisibility()
        library.rememberAnime(anime.id, anime.title, anime.posterUrl)
        listControls.render()
        val origin = if (cached) " · Cached; may be stale" else ""
        metadata.text = anime.mediaType.uppercase() + " · " +
            (MalCatalogPolicy.episodes(anime.episodes)?.let { "$it episodes" } ?: "Episodes unknown") +
            " · " + (MalCatalogPolicy.score(anime.score)?.let { "MAL $it" } ?: "Not rated") + origin
        val facts = buildList {
            if (anime.genres.isNotEmpty()) add(anime.genres.take(5).joinToString(" · "))
            if (anime.studios.isNotEmpty()) add(anime.studios.take(3).joinToString(", "))
            if (anime.rank > 0) add("MAL rank #${anime.rank}")
        }
        catalogFacts.text = facts.joinToString("\n")
        catalogFacts.visibility = if (facts.isEmpty()) View.GONE else View.VISIBLE
        synopsis.text = anime.synopsis.take(2000).ifBlank { "No synopsis available." }
        about.visibility = View.VISIBLE
        pictures.visibility = if (anime.extra.pictures.isEmpty()) View.GONE else View.VISIBLE
        val previousLinks = franchise.tag
        val links = anime.extra.related to anime.extra.similar
        if (links != previousLinks) {
            franchise.tag = links
            franchise.removeAllViews()
            addAnimeLinks("Related anime", links.first.distinctBy { it.id }.take(24))
            addAnimeLinks("Similar anime", links.second)
        }
        updateEpisodeLabel()
        showPoster(anime.posterUrl)
        discoverSources(force = false)
    }

    private fun sectionTitle(value: String) = label(value, 21).apply {
        setTypeface(null, Typeface.BOLD)
        isAccessibilityHeading = true
    }

    private fun addTimelineGroup(parent: LinearLayout, heading: String, seeds: () -> List<MalAnimeLink>) {
        val control = Button(this).apply { text = heading; isAllCaps = false }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        parent.addView(control)
        parent.addView(content)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val children = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val status = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(rows)
        content.addView(children)
        content.addView(status)
        var requested = false
        val ownRows = mutableSetOf<Long>()
        val branchSeeds = mutableMapOf<Pair<FranchiseBranch, Long>, MalAnimeLink>()
        fun load() {
            control.isEnabled = false
            val entries = seeds()
            val excluded = timelineRows - ownRows
            status.removeAllViews()
            status.addView(label("Loading franchise…", 13))
            timelineWorker.execute {
                val result = franchiseLoader.load(entries, excluded)
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    control.isEnabled = true
                    timelineRows.removeAll(ownRows)
                    ownRows.clear()
                    rows.removeAllViews()
                    status.removeAllViews()
                    var showedUndated = false
                    for (entry in result.entries) {
                        if (!timelineRows.add(entry.link.id)) continue
                        ownRows.add(entry.link.id)
                        val details = entry.details
                        if (!showedUndated && details?.extra?.startDate.isNullOrBlank()) {
                            rows.addView(sectionTitle("Date unknown"))
                            showedUndated = true
                        }
                        addTimelineEntry(rows, entry)
                    }
                    for ((branch, links) in result.branches.toSortedMap()) {
                        val newLinks = links.filter { !branchSeeds.containsKey(branch to it.id) }
                        if (newLinks.isEmpty()) continue
                        if (branchSeeds.keys.none { it.first == branch }) children.addView(sectionTitle(branch.label))
                        for (link in newLinks) {
                            val key = branch to link.id
                            branchSeeds[key] = link
                            addTimelineGroup(children, link.title) { listOfNotNull(branchSeeds[key]) }
                        }
                    }
                    if (rows.childCount == 0 && children.childCount == 0) {
                        status.addView(label("These titles appear elsewhere in the timeline.", 13))
                    }
                    result.failure?.let { problem ->
                        status.addView(label(MalCatalog.userMessage(problem), 13))
                        status.addView(Button(this).apply {
                            text = "Retry timeline"
                            isAllCaps = false
                            setOnClickListener { isEnabled = false; load() }
                        })
                    }
                }
            }
        }
        control.setOnClickListener {
            val expand = content.visibility != View.VISIBLE
            content.visibility = if (expand) View.VISIBLE else View.GONE
            if (expand && !requested) { requested = true; load() }
        }
    }

    private fun addTimelineEntry(parent: LinearLayout, entry: FranchiseEntry) {
        val link = entry.link
        val anime = entry.details
        val name = anime?.title ?: link.title
        val progress = watchlist.item(WatchlistAnime(link.id, name, anime?.posterUrl ?: link.posterUrl,
            anime?.episodes ?: 0)).progress
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(74)
        }
        val poster = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        row.addView(poster, LinearLayout.LayoutParams(dp(48), dp(69)))
        MalCatalog.poster(anime?.posterUrl ?: link.posterUrl, poster)
        val facts = listOfNotNull(
            "Current anime".takeIf { link.id == malId },
            anime?.extra?.startDate?.takeIf(String::isNotBlank),
            anime?.let { MalAnime(it.id, it.title, it.posterUrl, it.episodes, it.score, mediaType = it.mediaType).formatLabel },
            anime?.episodes?.takeIf { it > 0 }?.let { "$it episodes" },
            progress?.let { "${it.watched} watched" },
            link.caption.takeIf(String::isNotBlank),
        ).joinToString(" · ")
        row.addView(label(listOf(name, facts).filter(String::isNotBlank).joinToString("\n"), 15),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (link.id != malId) {
            row.isFocusable = true
            row.setOnClickListener {
                startActivity(Intent(this, AnimeDetailActivity::class.java)
                    .putExtra("mal_id", link.id)
                    .putExtra("anime_title", name)
                    .putExtra(EXTRA_POSTER_URL, anime?.posterUrl ?: link.posterUrl)
                    .putExtra(EXTRA_VERIFY_AIRING, true)
                    .putExtra(EXTRA_BROWSE_FRANCHISE, true))
            }
        }
        parent.addView(row)
    }

    private fun addAnimeLinks(heading: String, links: List<MalAnimeLink>) {
        if (links.isEmpty()) return
        franchise.addView(sectionTitle(heading))
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        franchise.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        })
        for (link in links) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isFocusable = true
                contentDescription = listOf(link.title, link.caption).filter(String::isNotBlank).joinToString(", ")
                setOnClickListener {
                    startActivity(Intent(this@AnimeDetailActivity, AnimeDetailActivity::class.java)
                        .putExtra("mal_id", link.id)
                        .putExtra("anime_title", link.title)
                        .putExtra(EXTRA_POSTER_URL, link.posterUrl)
                        .putExtra(EXTRA_VERIFY_AIRING, true))
                }
            }
            val artwork = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            card.addView(artwork, LinearLayout.LayoutParams(-1, dp(156)))
            MalCatalog.poster(link.posterUrl, artwork)
            card.addView(label(link.title, 14).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            if (link.caption.isNotBlank()) card.addView(label(link.caption, 12).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            strip.addView(card, LinearLayout.LayoutParams(dp(112), -2).apply { marginEnd = dp(10) })
        }
    }

    private fun showAbout() {
        val anime = detail ?: return
        val extra = anime.extra
        val counts = NumberFormat.getIntegerInstance()
        val lines = buildList {
            val aliases = anime.alternateTitles.filter { it != anime.title }
            if (aliases.isNotEmpty()) add("Alternate titles\n" + aliases.joinToString("\n"))
            if (extra.startDate.isNotBlank()) add("First aired: ${extra.startDate}")
            if (extra.endDate.isNotBlank() && extra.endDate != extra.startDate) add("Last aired: ${extra.endDate}")
            if (extra.broadcastDay.isNotBlank()) {
                val day = extra.broadcastDay.replaceFirstChar { it.titlecase(Locale.ROOT) }
                val time = extra.broadcastTime.takeIf { it.isNotBlank() }?.let { " $it (Japan time)" }.orEmpty()
                add("Scheduled broadcast: $day$time")
            }
            if (extra.source.isNotBlank()) add("Source: " + extra.source.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) })
            if (extra.ageRating.isNotBlank()) add("Age rating: " + extra.ageRating.replace('_', '-').uppercase(Locale.ROOT))
            if (extra.durationSeconds >= 60) add("Episode runtime: ${extra.durationSeconds / 60} min")
            if (extra.popularity > 0) add("MAL popularity rank: #${counts.format(extra.popularity)}")
            if (extra.ratings > 0) add("MAL ratings: ${counts.format(extra.ratings)}")
            if (extra.members > 0) add("On MAL lists: ${counts.format(extra.members)}")
            extra.listTotals.forEach { (key, count) ->
                val status = dev.panxo.snap.core.WatchStatus.fromWire(key) ?: return@forEach
                add("${status.label}: ${counts.format(count)}")
            }
            if (extra.background.isNotBlank()) add(extra.background)
        }
        AlertDialog.Builder(this).setTitle("About this anime")
            .setMessage(lines.joinToString("\n\n").ifBlank { "No additional details available." })
            .setPositiveButton("Close", null).show()
    }

    private fun showGallery() {
        val images = detail?.extra?.pictures.orEmpty()
        if (images.isEmpty()) return
        var index = 0
        val view = ImageView(this).apply {
            minimumHeight = dp(260)
            adjustViewBounds = true
            maxHeight = dp(440)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val dialog = AlertDialog.Builder(this).setView(view).setNegativeButton("Close", null)
            .setNeutralButton("Previous", null).setPositiveButton("Next", null).show()
        fun showCurrent() {
            val title = "Artwork ${index + 1} of ${images.size}"
            dialog.setTitle(title)
            view.contentDescription = title
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = index > 0
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = index + 1 < images.size
            MalCatalog.poster(images[index], view)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { index--; showCurrent() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { index++; showCurrent() }
        showCurrent()
    }

    private fun showPoster(url: String?) {
        val available = url?.takeIf(MalCatalog::validPoster) ?: return
        if (available == displayedPoster) return
        displayedPoster = available
        MalCatalog.poster(available, cover)
    }

    /**
     * D07 typed discovery keeps source lookup available without MAL or authentication.
     * RSS titles are provisional: only D04's metadata picker may confirm a file index.
     */
    private fun discoverSources(force: Boolean = true) {
        if (upcoming || waitingForAiringStatus) return
        if (!force && intent.getBooleanExtra(EXTRA_BROWSE_FRANCHISE, false)) {
            if (sourceQuery == null) info.text = "Search for releases when you’re ready."
            return
        }
        val names = MalSourceInputPolicy.names(
            detail?.title ?: title, detail?.alternateTitles.orEmpty())
        val customQuery = requestedQuery
        val scope = MalReleaseScope.forAnime(malId).takeIf { customQuery == null &&
            (requestedSeason == null || requestedSeason == it?.season) }
        val chosenTitle = (customQuery ?: names?.title ?: title).trim()
        val aliases = if (customQuery == null) names?.aliases.orEmpty() else emptyList()
        val context = runCatching {
            DirectNyaaSearch(
                title = chosenTitle.take(160),
                aliases = aliases,
                episode = requestedEpisode,
                season = requestedSeason,
                cour = requestedCour,
                releaseScope = scope,
                strictSeason = customQuery == null || requestedSeason != null,
                includeAliasResults = customQuery == null && aliases.isNotEmpty(),
            )
        }.getOrElse {
            generation++
            sourceQuery = null
            showSourceStatus("This title cannot be searched automatically. Open Refine sources and enter a shorter title.")
            results.removeAllViews()
            return
        }
        if (!force && sourceQuery == context) return
        sourceQuery = context
        val ticket = ++generation
        showSourceStatus(context.episode?.let { "Searching releases for episode $it…" } ?: "Searching releases…")
        results.removeAllViews()
        Thread {
            val response = runCatching {
                val report = NyaaNetworkSettings(this).search(context, preferShared = customQuery == null) {
                    ticket != generation || isDestroyed
                }
                val episode = context.episode
                if (episode == null || customQuery != null || context.season != null || context.cour != null ||
                    ticket != generation || isDestroyed || report.matches.isEmpty()) {
                    report
                } else {
                    val reviewed = runCatching {
                        CommunityClient(GuestTokenStore(applicationContext)).suggestions(malId, episode, timeoutMs = 1500)
                    }.getOrDefault(emptyList())
                    val hashes = reviewed.filter { it.fileIndex >= 0 }.mapNotNull { it.infoHash }.toSet()
                    report.copy(matches = report.matches.sortedByDescending { it.release.infoHash in hashes })
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || ticket != generation) return@runOnUiThread
                response.onSuccess(::renderSourceReport).onFailure {
                    showSourceStatus("Source search failed. Retry or refine the title.")
                    results.addView(Button(this).apply {
                        text = "Retry sources"
                        setOnClickListener { discoverSources() }
                    })
                }
            }
        }.start()
    }

    private fun showSourceStatus(message: String?) {
        info.text = message
        info.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun renderSourceReport(report: NyaaSearchReport) {
        results.removeAllViews()
        val ticket = generation
        val episode = requestedEpisode
        val relevant = report.matches.filter {
            it.relevance != TitleRelevance.UNRELATED && (episode == null || it.parsed != null)
        }.take(80)
        val noEpisodeRelease = episode?.let { "No releases list episode $it. Choose Any episode to browse all releases." }
        showSourceStatus(when (report.state) {
            NyaaSearchState.MATCHES, NyaaSearchState.RELAY_MATCHES,
            NyaaSearchState.SHARED_RELAY_MATCHES, NyaaSearchState.SNAPSHOT_MATCHES,
            NyaaSearchState.SAVED_FEED -> noEpisodeRelease?.takeIf { relevant.isEmpty() }
            NyaaSearchState.NO_RELEVANT ->
                noEpisodeRelease ?: "No matching source identified. Try a different title or refinement."
            NyaaSearchState.EMPTY -> noEpisodeRelease ?: "No releases returned for this title."
            NyaaSearchState.PARTIAL_FAILURE ->
                "Partial results. " + (report.failure?.userMessage() ?: "Source lookup interrupted.")
            NyaaSearchState.PROVIDER_FAILURE ->
                (report.failure?.userMessage() ?: "Source provider is unavailable.") +
                    " You can open a magnet link or .torrent file from Search."
            NyaaSearchState.CANCELLED -> "Search cancelled."
        })
        results.addNyaaResultList(relevant.size) { index ->
            val match = relevant[index]
            addNyaaResultRow(match.release, match.relevance) { openRelease(match, ticket) }
        }
    }

    private fun openRelease(match: DirectNyaaMatch, ticket: Int) {
        if (isFinishing || isDestroyed || generation != ticket) return
        val handoff = NyaaSourceSelection.prepare(match.release) ?: return
        val request = PlaybackRequest(
            title = (detail?.title ?: title) + " · selected release",
            magnet = handoff.magnet,
            metadataUrl = handoff.metadataUrl.orEmpty(),
            malId = malId,
            episodeKey = "",
            episodeHint = requestedEpisode?.takeIf {
                requestedSeason == null && requestedCour == null && requestedQuery == null
            } ?: 0,
            fileIndex = -1,
        )
        startActivity(Intent(this, PlayerActivity::class.java).putExtra("request", request.json()))
    }

    private fun watchlistAnime() = WatchlistAnime(malId, detail?.title ?: title, displayedPoster, detail?.episodes ?: 0)

    override fun onDestroy() {
        generation++; detailGeneration++
        timelineWorker.shutdownNow()
        super.onDestroy()
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
    private fun label(value: String, size: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(palette.text)
        setPadding(dp(4), dp(9), dp(4), dp(9))
    }
}
