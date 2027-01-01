package dev.panxo.snap

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.PopupMenu
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.panxo.snap.core.DirectNyaaDiscovery
import dev.panxo.snap.core.DirectNyaaSearch
import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.MalCatalogPolicy
import dev.panxo.snap.core.NyaaRelease
import dev.panxo.snap.core.NyaaSourceSelection
import dev.panxo.snap.core.NyaaSearchState
import dev.panxo.snap.core.TitleRelevance
import dev.panxo.snap.core.userMessage
import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.WatchAction
import dev.panxo.snap.core.WatchActionKind
import dev.panxo.snap.core.WatchStatus
import java.net.URI
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.Executors

/** Playback-first home. Guest discovery and playback do not require SNAP or MAL. */
class MainActivity : PlaybackBrowseActivity() {
    private companion object {
        const val FIRST_SEASON_YEAR = 1917
        const val FEATURED_INTERVAL_MS = 6_500L
        val homeFeedWorkers = Executors.newFixedThreadPool(4) { work ->
            Thread(work, "snap-mal-home").apply { isDaemon = true }
        }
    }

    private val browseBackground get() = palette.background
    private val browseCard get() = palette.surface
    private val browseAccent get() = palette.accent
    private val browseMuted get() = palette.muted
    private var restoreAppearanceSettings = false
    private val preferences by lazy { getSharedPreferences("snap_local", MODE_PRIVATE) }
    // User-facing builds use only SNAP's registered public MAL application ID.
    // Legacy local overrides are intentionally ignored.
    private val clientId: String get() = BuildConfig.MAL_CLIENT_ID
    private val malAccount by lazy { MalAccount.get(this) }
    private val watchlist by lazy { MalWatchlist.get(this) }
    private var watchlistObserver: AutoCloseable? = null
    private lateinit var homeAvatarInitial: TextView
    private lateinit var homeAvatarArtwork: ImageView
    private var guestAvatarPoster: String? = null
    private var homeAvatarSource: Pair<Boolean, String?>? = null
    private var retryHomeAvatarAt = 0L
    private lateinit var libraryAvatarInitial: TextView
    private lateinit var libraryAvatarPicture: ImageView
    private var retryLibraryPictureAt = 0L
    private lateinit var libraryAccountName: TextView
    private lateinit var libraryAccountStatus: TextView
    private lateinit var libraryAccountButton: Button
    private lateinit var accountPanel: LinearLayout
    private lateinit var sessionLabel: TextView
    private lateinit var malSignIn: Button
    private lateinit var malActions: LinearLayout
    private lateinit var malProfileLink: Button
    private lateinit var releases: LinearLayout
    private lateinit var query: EditText
    private val library by lazy { LocalLibraryStore(this) }
    private val downloads by lazy { OfflineDownloads(this) }
    private lateinit var continueRail: LinearLayout
    private lateinit var featuredFrame: RecommendationBanner
    private var featuredTitles = emptyList<MalAnime>()
    private var featuredIndex = 0
    private var featuredRecommendations = emptyList<MalAnime>()
    private var featuredSeed: Long? = null
    private var featuredListControls: WatchlistControls? = null
    private var homeResumed = false
    private var touchingFeatured = false
    private val advanceFeatured = Runnable {
        val visible = Rect()
        if (hasWindowFocus() && !featuredFrame.hasFocus() && featuredFrame.getGlobalVisibleRect(visible) &&
            visible.height() >= featuredFrame.height * 3 / 4) {
            moveFeatured(1)
        } else scheduleFeatured()
    }
    private var airingLoadAt = 0L
    private lateinit var savedRail: LinearLayout
    private var otherStatusesExpanded = false
    private lateinit var historyRail: LinearLayout
    private lateinit var downloadsRail: LinearLayout
    private lateinit var settingsPanel: LinearLayout
    private val updates by lazy { SnapUpdates(this) }
    private val episodeSignals by lazy { AnonymousEpisodeSignals(applicationContext) }
    private var sharingSwitch: android.widget.Switch? = null
    private enum class LibraryOverlay { NONE, SETTINGS, ACCOUNT }
    private var libraryOverlay = LibraryOverlay.NONE
    private var openSettings: () -> Unit = {}
    private var openMalAccount: () -> Unit = {}
    private lateinit var continueHeading: TextView
    private lateinit var homeSavedHeading: TextView
    private lateinit var homeSavedRail: LinearLayout
    private lateinit var homeCategory: HomeCategory
    private lateinit var homeCategoryStrip: HorizontalScrollView
    private lateinit var homeDiscovery: LinearLayout
    private val categoryButtons = linkedMapOf<HomeCategory, Button>()
    private val railSections = linkedMapOf<MalRail, LinearLayout>()
    private val railViews = linkedMapOf<MalRail, LinearLayout>()
    private val railTickets = mutableMapOf<MalRail, Int>()
    private data class HomeShelf(val titles: List<MalAnime>, val message: String? = null, val canRetry: Boolean = false)
    private val homeShelves = mutableMapOf<MalRail, HomeShelf>()
    private var hiddenRecommendationIds = emptySet<Long>()
    private var recommendationHistoryReady = true
    private val navPrefs by lazy { getSharedPreferences("snap_navigation_v1", MODE_PRIVATE) }
    private lateinit var seasonSelection: MalSeasonSelection
    private lateinit var seasonButton: Button
    private val lowMemoryDevice by lazy {
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
    }
    private var activeTab = 0
    private var savedOffset = IntArray(3)
    private lateinit var mainScroll: ScrollView
    private var viewportWidth = 0
    private lateinit var crashStatus: TextView
    private lateinit var catalogRail: LinearLayout
    private lateinit var catalogStatus: TextView
    private lateinit var setSearchToolsExpanded: (Boolean) -> Unit
    private var currentSearch = ""
    private var nextSearchOffset: Int? = null
    private val shownSearchMalIds = mutableSetOf<Long>()
    private val searchHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private var pendingSearch: Runnable? = null
    private var catalogGeneration = 0
    private lateinit var malSuggestionsSection: LinearLayout
    private lateinit var malSuggestionsRow: LinearLayout
    private var malSuggestionsTicket = -1L
    private var malSuggestionsRefreshAt = 0L
    private var malSuggestions = emptyList<MalAnime>()
    private var renderedMalSuggestions = emptyList<MalAnime>()
    @Volatile private var searchGeneration = 0
    private var navigateToPage: (Int) -> Unit = {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MalCatalog.attachCache(this)
        val today = MalSeason.today()
        val year = navPrefs.getInt("season_year", 0)
        val month = navPrefs.getInt("season_month", 0)
        val storedFormat = navPrefs.getString("season_format", null)
        val format = MalSeasonFormat.values().firstOrNull { it.name == storedFormat }
        val sort = MalSeasonSort.entries.firstOrNull { it.name == navPrefs.getString("season_sort", null) }
            ?: MalSeasonSort.SCORE
        seasonSelection = if (year in FIRST_SEASON_YEAR..(today.year + 1) && month in listOf(1, 4, 7, 10)) {
            MalSeasonSelection(LocalDate.of(year, month, 1), format ?: MalSeasonFormat.ALL, sort)
        } else MalSeasonSelection(today)
        homeCategory = HomeCategory.entries.firstOrNull { it.name == navPrefs.getString("home_category", null) }
            ?: HomeCategory.ALL
        render()
        val offsets = savedInstanceState?.getIntArray("tab_offsets")
        savedOffset = if (offsets?.size == 3) offsets else
            IntArray(3) { navPrefs.getInt("offset." + it, 0).coerceAtLeast(0) }
        savedInstanceState?.getString("search_query")?.let { if (::query.isInitialized) query.setText(it) }
        navigateToPage((savedInstanceState?.getInt("active_tab")
            ?: navPrefs.getInt("active_tab", 0)).coerceIn(0, 2))
        if (savedInstanceState?.getBoolean("restore_appearance_settings") == true) {
            openSettings()
            val offset = savedInstanceState.getInt("appearance_settings_offset")
            mainScroll.post { mainScroll.scrollTo(0, offset) }
        }
        // Settings is a Library-only destination, never a persistent startup overlay.
        navPrefs.edit().remove("settings_open").apply()
        (listOf(MalRail.TOP_RATED) + MalRail.values().filterNot { it == MalRail.TOP_RATED })
            .forEach { loadRail(it) }
        if (clientId.isNotBlank()) backfillLocalArtwork()
        if (!PlaybackPreferences(this).configured) window.decorView.post { showPlaybackSetup(firstLaunch = true) }
        else if (BuildConfig.SNAP_COMMUNITY_SIGNALS && !episodeSignals.explained) {
            window.decorView.post { offerCommunitySharing() }
        }
        // Retire the old unencrypted, session-only OAuth attempt storage.
        preferences.edit().remove("oauth_state").remove("oauth_verifier").apply()
        val callback = intent?.data
        if (callback != null) completeMalLogin(callback)
    }

    override fun onResume() {
        super.onResume()
        homeResumed = true
        if (BuildConfig.SNAP_PUBLIC_RELEASE) updates.refresh()
        if (BuildConfig.SNAP_COMMUNITY_SIGNALS) episodeSignals.schedule()
        CommunityDatasetJob.schedule(applicationContext)
        scheduleFeatured()
        watchlistObserver = watchlist.observe { if (!isDestroyed) refreshLibrary() }
        refreshLibrary()
        watchlist.refresh()
        if (clientId.isNotBlank() && android.os.SystemClock.elapsedRealtime() - airingLoadAt >= 900_000L) {
            loadRail(MalRail.AIRING, refresh = true)
        }
        crashStatus.text = if (CrashRecorder.hasCrashEvidence()) {
            "A previous SNAP crash was detected. Open local diagnostics before retrying playback."
        } else "Player diagnostic events are stored only on this device."
    }

    override fun onPause() {
        watchlistObserver?.close()
        watchlistObserver = null
        homeResumed = false
        touchingFeatured = false
        scheduleFeatured()
        if (::mainScroll.isInitialized) {
            if (libraryOverlay == LibraryOverlay.NONE) savedOffset[activeTab] = mainScroll.scrollY
            val editor = navPrefs.edit()
                .putInt("active_tab", activeTab)
                .remove("settings_open")
                .putString("query", if (::query.isInitialized) query.text.toString().take(100) else "")
            savedOffset.forEachIndexed { index, offset -> editor.putInt("offset." + index, offset) }
            editor.apply()
        }
        super.onPause()
    }

    @Deprecated("Native Activity Back navigation")
    override fun onBackPressed() {
        when {
            libraryOverlay != LibraryOverlay.NONE -> navigateToPage(activeTab)
            activeTab != 0 -> navigateToPage(0)
            else -> super.onBackPressed()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("settings_open", false)
        if (restoreAppearanceSettings) {
            outState.putBoolean("restore_appearance_settings", true)
            outState.putInt("appearance_settings_offset", mainScroll.scrollY)
        }
        if (::query.isInitialized) outState.putString("search_query", query.text.toString().take(100))
        if (libraryOverlay == LibraryOverlay.NONE) savedOffset[activeTab] =
            if (::mainScroll.isInitialized) mainScroll.scrollY else 0
        outState.putInt("active_tab", activeTab)
        outState.putIntArray("tab_offsets", savedOffset)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { uri ->
            setIntent(intent)
            completeMalLogin(uri)
        }
    }

    private fun render() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
        val homeBackground = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(palette.glow, browseBackground, browseBackground))
        val pageBackground = android.graphics.drawable.ColorDrawable(browseBackground)
        val homePage = LinearLayout(this).apply {
            id = R.id.snap_home_page
            orientation = LinearLayout.VERTICAL
        }
        val discoverPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searchPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val libraryPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Content-driven navigation: Home / Search / Library.
        // MAL discovery is nested inside Search, not a fourth empty tab.
        searchPage.addView(discoverPage)
        val pages = listOf(homePage, searchPage, libraryPage)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        mainScroll = scroll
        val homeLead = FrameLayout(this)
        homePage.addView(homeLead, LinearLayout.LayoutParams(-1, -2))
        featuredFrame = RecommendationBanner().apply {
            id = R.id.snap_featured_banner
            visibility = View.GONE
            setBackgroundColor(browseBackground)
        }
        homeLead.addView(featuredFrame, FrameLayout.LayoutParams(-1, -2))
        val homeHeader = LinearLayout(this).apply {
            id = R.id.snap_home_header
            translationZ = dp(1).toFloat()
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(6))
            addView(TextView(this@MainActivity).apply {
                text = "SNAP"
                textSize = 27f
                letterSpacing = 0.07f
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(browseAccent)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(homeHeaderAction(R.drawable.ic_snap_downloads, "Open downloads", ::openDownloads),
                LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
            addView(homeAccountShortcut(), LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        homeLead.addView(homeHeader, 0, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        homeHeader.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            featuredFrame.headerHeight = bottom - top
        }
        val homeShelves = LinearLayout(this).apply {
            id = R.id.snap_home_shelves
            orientation = LinearLayout.VERTICAL
        }
        homePage.addView(homeShelves)
        homeCategoryStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(this@MainActivity).apply {
                HomeCategory.entries.forEach { category ->
                    val filter = button(category.label) { selectHomeCategory(category) }.apply {
                        minWidth = 0
                        minimumWidth = dp(48)
                        setPaddingRelative(dp(10), 0, dp(10), 0)
                        setSingleLine(true)
                        stateListAnimator = null
                        contentDescription = "Filter Home by ${category.label}"
                    }
                    categoryButtons[category] = filter
                    addView(filter, LinearLayout.LayoutParams(-2, -2).apply {
                        if (category != HomeCategory.entries.last()) marginEnd = dp(6)
                    })
                }
            })
        }
        homeShelves.addView(homeCategoryStrip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        paintHomeCategories()
        discoverPage.addView(label("Search", 24).apply { setTypeface(null, Typeface.BOLD) })
        val catalogSearch = input("Search anime")
        lateinit var searchClear: ImageButton
        var horizontalSearchScroll: HorizontalScrollView? = null
        catalogSearch.background = null
        catalogSearch.setPaddingRelative(0, dp(10), 0, dp(10))
        catalogSearch.textSize = 16f
        fun resetSearch() {
            if (catalogSearch.text.isBlank()) clearSearchResults()
            catalogSearch.text.clear()
            savedOffset[1] = 0
            mainScroll.scrollTo(0, 0)
            horizontalSearchScroll?.scrollTo(0, 0)
        }
        fun hideSearchKeyboard() {
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(catalogSearch.windowToken, 0)
        }
        fun focusSearch() {
            savedOffset[1] = 0
            scroll.scrollTo(0, 0)
            catalogSearch.requestFocus()
            catalogSearch.setSelection(catalogSearch.length())
            catalogSearch.post {
                if (activeTab == 1 && catalogSearch.hasFocus()) {
                    val controller = WindowCompat.getInsetsController(window, catalogSearch)
                    if (controller != null) controller.show(WindowInsetsCompat.Type.ime())
                    else getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(catalogSearch, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        fun submitSearch() {
            val title = catalogSearch.text.toString().trim()
            pendingSearch?.let { searchHandler.removeCallbacks(it) }
            pendingSearch = null
            hideSearchKeyboard()
            if (title.length >= 2) loadCatalog(title)
            else {
                catalogStatus.text = "Enter at least two characters to search anime."
                catalogStatus.visibility = View.VISIBLE
            }
        }
        catalogSearch.imeOptions = EditorInfo.IME_ACTION_SEARCH
        catalogSearch.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false
            else {
                submitSearch()
                true
            }
        }
        discoverPage.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = roundedSurface(palette.control, 14)
            addView(surfaceIcon(R.drawable.ic_snap_nav_search, "Search anime", ::submitSearch),
                LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(catalogSearch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val clear = surfaceIcon(R.drawable.ic_snap_close, "Clear search", ::resetSearch).apply {
                visibility = View.INVISIBLE
            }
            searchClear = clear
            addView(clear, LinearLayout.LayoutParams(dp(48), dp(48)))
        })
        catalogStatus = label("", 13).apply { visibility = View.GONE }
        discoverPage.addView(catalogStatus)
        catalogRail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        discoverPage.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(catalogRail)
            horizontalSearchScroll = this
        }, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(10)
            bottomMargin = dp(12)
        })
        releases = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setSearchToolsExpanded = discoverPage.addSourceTools(
            releases,
            button("Find Nyaa releases on the web") { openNyaaWebSearch(catalogSearch.text.toString()) },
            button("Open a source you have") { showSourcePicker() },
        ) {
            hideSearchKeyboard()
            if (releases.childCount == 0) searchNyaa(catalogSearch.text.toString())
        }
        continueHeading = homeShelfHeading("Continue Watching")
        homeShelves.addView(continueHeading)
        continueRail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        homeShelves.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(continueRail)
        })
        homeSavedHeading = homeShelfHeading("My List")
        homeShelves.addView(homeSavedHeading)
        homeSavedRail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        homeShelves.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(homeSavedRail)
        })
        malSuggestionsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        malSuggestionsSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(homeShelfHeading("Suggested by MyAnimeList"))
            addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(malSuggestionsRow)
            })
        }
        homeShelves.addView(malSuggestionsSection)
        homeDiscovery = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        homeShelves.addView(homeDiscovery)
        MalRail.values().forEach { rail ->
            val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            railSections[rail] = section
            section.addView(homeShelfHeading(rail.title))
            if (rail == MalRail.THIS_SEASON) {
                seasonButton = button(seasonLabel()) { showSeasonPicker() }
                section.addView(seasonButton)
                section.addView(button("See all seasonal anime") { showSeasonResults() })
            }
            val contents = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            railViews[rail] = contents
            section.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(contents)
            })
        }
        positionHomeDiscovery()

        val libraryHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        libraryHeader.addView(label("Library", 26).apply {
            setTypeface(null, Typeface.BOLD)
            minHeight = dp(52)
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, -2, 1f))
        libraryHeader.addView(surfaceIcon(R.drawable.ic_snap_settings, "Open Settings") { openSettings() },
            LinearLayout.LayoutParams(dp(48), dp(48)))
        libraryPage.addView(libraryHeader)
        libraryPage.addView(libraryProfileCard())
        historyRail = libraryPage.addLibraryRail("Watch History")
        savedRail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        libraryPage.addView(savedRail)
        downloadsRail = libraryPage.addLibraryRail("Downloads", ::openDownloads)
        libraryPage.addView(button("MAL Community") { startActivity(Intent(this, MalForumActivity::class.java)) })
        libraryPage.addView(button("Browse a MAL anime list", ::browseMalUserList))
        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        root.addView(settingsPanel)
        settingsPanel.addView(button("Back to Library") { navigateToPage(2) })
        settingsPanel.addView(label("Settings", 24).apply { setTypeface(null, Typeface.BOLD) })
        fun settingsSection(title: String) {
            settingsPanel.addView(label(title, 18).apply {
                setTypeface(null, Typeface.BOLD)
                isAccessibilityHeading = true
            })
        }
        settingsSection("Appearance")
        settingsPanel.addView(button("App theme · ${appearance.label}", ::chooseAppearance))
        settingsSection("Account and sync")
        settingsPanel.addView(button("MyAnimeList account") { openMalAccount() })
        settingsSection("Playback")
        settingsPanel.addView(button("Preferred audio and subtitles") { showPlaybackSetup() })
        if (packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            val playback = PlayerPresentation(this)
            settingsPanel.addView(android.widget.Switch(this).apply {
                text = "Picture-in-Picture when leaving SNAP"
                setTextColor(Color.WHITE)
                minimumHeight = dp(48)
                isChecked = playback.automaticMiniPlayer
                setOnCheckedChangeListener { _, enabled -> playback.automaticMiniPlayer = enabled }
            })
        }
        val playerOptions = getSharedPreferences("snap_player_settings", MODE_PRIVATE)
        val decoderMode = button(
            if (playerOptions.getBoolean("hardware_decoder", false))
                "Decoder: Hardware (experimental)"
            else "Decoder: Software (stability mode)",
        ) { /* Listener below updates the button label after switching. */ }
        decoderMode.setOnClickListener {
            val hardware = !playerOptions.getBoolean("hardware_decoder", false)
            playerOptions.edit().putBoolean("hardware_decoder", hardware).apply()
            decoderMode.text = if (hardware)
                "Decoder: Hardware (experimental)"
            else "Decoder: Software (stability mode)"
            showMessage(if (hardware) "Experimental hardware decoding enabled for the next playback."
                else "Software decoding enabled for the next playback.")
        }
        settingsPanel.addView(decoderMode)
        settingsSection("Downloads and storage")
        settingsPanel.addView(button("Manage downloads", ::openDownloads))
        settingsPanel.addView(button("Export local library") {
            AlertDialog.Builder(this).setTitle("Export private local library")
                .setMessage("This file includes saved anime, source descriptors, filenames, " +
                    "watch positions and preferred languages. It is NOT encrypted. " +
                    "Store it privately. MAL account tokens and credentials are never included.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose destination") { _, _ ->
                    val document = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, "SNAP-local-library.json")
                    }
                    startActivityForResult(document, 201)
                }.show()
        })
        settingsPanel.addView(button("Import and merge local library") {
            AlertDialog.Builder(this).setTitle("Import local library")
                .setMessage("Only import a backup you trust. Valid local entries will be " +
                    "merged without replacing current records or restoring deleted entries. " +
                    "Current MAL login and existing preferences remain untouched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose backup") { _, _ ->
                    val document = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivityForResult(document, 202)
                }.show()
        })
        query = catalogSearch
        catalogSearch.setText(navPrefs.getString("query", "").orEmpty())
        searchClear.visibility = if (catalogSearch.text.isEmpty()) View.INVISIBLE else View.VISIBLE
        var typedTitle = catalogSearch.text.toString().trim()
        catalogSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchClear.visibility = if (s.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
                val term = s?.toString().orEmpty().trim()
                if (term == typedTitle) return
                typedTitle = term
                clearSearchResults()
                if (term.length < 2) return
                horizontalSearchScroll?.scrollTo(0, 0)
                pendingSearch = Runnable {
                    pendingSearch = null
                    loadCatalog(term)
                }.also {
                    searchHandler.postDelayed(it, 350)
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        settingsSection("Sources and network")
        settingsPanel.addView(button("Nyaa connection options") { showNyaaConnectionOptions() })
        settingsPanel.addView(button("Open a magnet link") { openMagnet() })
        settingsPanel.addView(button("Open a .torrent file") { pickFile(false) })
        settingsPanel.addView(button("Play a local video") { pickFile(true) })
        settingsPanel.addView(label("Release titles are unverified. Inspect the selected episode file before playing.", 12))
        settingsPanel.addView(button(if (BuildConfig.SNAP_PUBLIC_RELEASE) "Community recommendations" else "Community tools") {
            startActivity(Intent(this, CommunityActivity::class.java))
        })
        if (BuildConfig.SNAP_COMMUNITY_SIGNALS) {
            settingsSection("Privacy and data")
            settingsPanel.addView(android.widget.Switch(this).apply {
                text = "Share episode matches anonymously"
                setTextColor(palette.text)
                minimumHeight = dp(48)
                isChecked = episodeSignals.enabled
                setOnCheckedChangeListener { _, checked ->
                    episodeSignals.explained = true
                    episodeSignals.enabled = checked
                }
            }.also { sharingSwitch = it })
            settingsPanel.addView(label(
                "Shares only the anime ID, episode, public torrent hash and file number after playback.", 12,
            ))
        }
        settingsSection("About and diagnostics")
        if (BuildConfig.SNAP_PUBLIC_RELEASE) {
            settingsPanel.addView(updates.status)
            settingsPanel.addView(button("Check for updates") { updates.refresh(manual = true) })
            listOf("Source and releases" to "releases", "Privacy guide" to "blob/main/PRIVACY.md").forEach { (title, path) ->
                settingsPanel.addView(button(title) {
                    val url = "https://github.com/Pan-xo/SNAP-Releases/$path"
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { showMessage("Unable to open the SNAP website.") }
                })
            }
        }
        crashStatus = label(
            if (CrashRecorder.hasCrashEvidence())
                "A previous SNAP crash was detected. Review its local diagnostics."
            else "Local playback diagnostics available for troubleshooting.",
            13,
        )
        settingsPanel.addView(crashStatus)
        settingsPanel.addView(button("View crash / playback diagnostics") { showCrashDiagnostics() })
        settingsPanel.addView(button("Export native crash trace (if available)") { exportNativeCrash() })
        settingsPanel.addView(button("About this SNAP build") {
            AlertDialog.Builder(this)
                .setTitle(if (BuildConfig.SNAP_PUBLIC_RELEASE) "SNAP" else "SNAP · Integration candidate")
                .setMessage(
                    if (BuildConfig.SNAP_PUBLIC_RELEASE)
                        "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n\n" +
                            "SNAP checks GitHub for updates once a day while you use the app. " +
                            "You choose when to download and install an update."
                    else "Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
                    "Checked-out source SHA: ${BuildConfig.SNAP_BUILD_SHA}\n\n" +
                    "Draft development build. Not a stable release. " +
                    "GitHub PR-head and CI merge commits may differ; match this SHA " +
                    "to the Actions checkout and APK evidence before reporting a bug."
                )
                .setPositiveButton("Close", null).show()
        })
        settingsPanel.addView(button("Open-source licenses") {
            val names = arrayOf("SNAP · GPL 3 or later", "Runtime dependencies", "LibVLC · LGPL 2.1", "libtorrent4j · MIT", "libtorrent · BSD",
                "NanoHTTPD · BSD", "AndroidX Media3 · Apache 2.0")
            val files = arrayOf("GPL-3.0.txt", "runtime.txt", "LGPL-2.1.txt", "libtorrent4j-MIT.txt", "libtorrent-BSD.txt",
                "NanoHTTPD-BSD.txt", "AndroidX-Media3-Apache-2.0.txt")
            AlertDialog.Builder(this).setTitle("Open-source components").setItems(names) { _, index ->
                val notice = assets.open("licenses/${files[index]}").bufferedReader().use { it.readText() }
                AlertDialog.Builder(this).setTitle(names[index]).setMessage(notice).setPositiveButton("Close", null).show()
            }.show()
        })
        accountPanel = createMalAccountPanel()
        root.addView(accountPanel)
        fun showLibraryOverlay(overlay: LibraryOverlay, rememberOffset: Boolean = true) {
            if (rememberOffset && libraryOverlay == LibraryOverlay.NONE) savedOffset[activeTab] = scroll.scrollY
            pages.forEach { it.visibility = View.GONE }
            libraryOverlay = overlay
            settingsPanel.visibility = if (overlay == LibraryOverlay.SETTINGS) View.VISIBLE else View.GONE
            accountPanel.visibility = if (overlay == LibraryOverlay.ACCOUNT) View.VISIBLE else View.GONE
            scroll.post { scroll.scrollTo(0, 0) }
        }
        openSettings = { showLibraryOverlay(LibraryOverlay.SETTINGS) }
        openMalAccount = {
            val fromLibrary = activeTab == 2
            if (!fromLibrary) navigateToPage(2)
            showLibraryOverlay(LibraryOverlay.ACCOUNT, rememberOffset = fromLibrary)
            refreshLibraryIdentity()
            watchlist.refresh()
        }
        // Top-level destinations remain fixed while page content scrolls.
        pages.forEach { root.addView(it) }
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(3), dp(16), dp(8))
            background = LayerDrawable(arrayOf(ColorDrawable(browseBackground), ColorDrawable(browseCard))).apply {
                setLayerHeight(1, dp(1).coerceAtLeast(1))
                setLayerGravity(1, Gravity.TOP or Gravity.FILL_HORIZONTAL)
            }
        }
        val tabNames = listOf("Home", "Search", "Library")
        val tabIcons = listOf(R.drawable.ic_snap_nav_home,
            R.drawable.ic_snap_nav_search, R.drawable.ic_snap_nav_library)
        var lastSearchTap = 0L
        val tabs = tabNames.mapIndexed { index, title ->
            Button(this).apply {
                text = title
                setCompoundDrawablesWithIntrinsicBounds(0, tabIcons[index], 0, 0)
                compoundDrawablePadding = dp(3)
                contentDescription = "$title tab"
                isAllCaps = false
                textSize = 12f
                minHeight = dp(54)
                minWidth = 0
                stateListAnimator = null
                setPadding(dp(2), dp(5), dp(2), dp(1))
                setOnClickListener {
                    val now = SystemClock.uptimeMillis()
                    val reset = index == 1 && activeTab == 1 && lastSearchTap != 0L &&
                        now - lastSearchTap <= ViewConfiguration.getDoubleTapTimeout()
                    lastSearchTap = if (index == 1 && !reset) now else 0L
                    navigateToPage(index)
                    if (reset) resetSearch()
                    if (index == 1) focusSearch()
                    if (index == 2) {
                        refreshLibrary()
                        watchlist.refresh()
                    }
                }
                nav.addView(this, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ))
            }
        }
        navigateToPage = { selected ->
            val changedPage = activeTab != selected && scroll.isLaidOut
            if (scroll.isLaidOut && libraryOverlay == LibraryOverlay.NONE) savedOffset[activeTab] = scroll.scrollY
            if (activeTab == 1 && selected != 1) {
                hideSearchKeyboard()
                catalogSearch.clearFocus()
            }
            settingsPanel.visibility = View.GONE
            accountPanel.visibility = View.GONE
            libraryOverlay = LibraryOverlay.NONE
            scroll.background = if (selected == 0) homeBackground else pageBackground
            pages.forEachIndexed { index, view ->
                if (index != selected) {
                    view.animate().cancel()
                    view.alpha = 1f
                    view.translationY = 0f
                }
                view.visibility = if (index == selected) View.VISIBLE else View.GONE
            }
            if (changedPage) SnapMotion.reveal(pages[selected], dp(6))
            tabs.forEachIndexed { index, tab ->
                val active = index == selected
                tab.setTextColor(if (active) browseAccent else browseMuted)
                tab.compoundDrawableTintList = ColorStateList.valueOf(if (active) browseAccent else browseMuted)
                tab.typeface = Typeface.create("sans-serif", if (active) Typeface.BOLD else Typeface.NORMAL)
                tab.background = navigationTabBackground(active)
                tab.isSelected = active
            }
            activeTab = selected
            if (selected == 1 && currentSearch.isEmpty() && pendingSearch == null && typedTitle.length >= 2) {
                loadCatalog(typedTitle)
            }
            scheduleFeatured()
            scroll.post {
                if (activeTab == selected && libraryOverlay == LibraryOverlay.NONE)
                    scroll.scrollTo(0, savedOffset[selected])
            }
        }
        val gutterTargets = listOf(homeShelves, libraryPage, homeHeader)
        val centeredBrowsePages = listOf(searchPage, settingsPanel, accountPanel)
        fun fitBrowseViewport() {
            val width = scroll.width - scroll.paddingLeft - scroll.paddingRight
            val height = browseHeightForArtwork()
            if (width <= 0 || height <= 0) return
            val density = resources.displayMetrics.density
            val gutter = BrowseSizing.gutter(width, density)
            gutterTargets.forEach { SnapWindow.pad(it, gutter, it.paddingTop, gutter, it.paddingBottom) }
            val centered = BrowseSizing.centeredGutter(width, density, maxContentDp = 840)
            centeredBrowsePages.forEach { SnapWindow.pad(it, centered, it.paddingTop, centered, it.paddingBottom) }
            val stackedBeforeResize = stackFeaturedActions()
            val contentWidth = (width - gutter * 2).coerceAtLeast(1)
            val changedWidth = viewportWidth != contentWidth
            viewportWidth = contentWidth
            featuredFrame.copyInset = gutter
            featuredFrame.artworkHeight = BrowseSizing.bannerArtworkHeight(width, height, density)
            if (changedWidth) resizePosterTiles(root)
            if (stackedBeforeResize != stackFeaturedActions() && featuredTitles.isNotEmpty()) renderFeatured()
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitBrowseViewport() }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitBrowseViewport() }
        onBrowseInsetsChanged = ::fitBrowseViewport
        setBrowseContent(scroll, nav, browseBackground,
            topInsetTargets = listOf(homeHeader, discoverPage, libraryPage, settingsPanel, accountPanel))
        navigateToPage(0)
        refreshLibrary()
    }

    private fun clearSearchResults() {
        pendingSearch?.let(searchHandler::removeCallbacks)
        pendingSearch = null
        catalogGeneration++
        searchGeneration++
        nextSearchOffset = null
        currentSearch = ""
        shownSearchMalIds.clear()
        setSearchToolsExpanded(false)
        releases.removeAllViews()
        catalogStatus.visibility = View.GONE
        catalogRail.removeAllViews()
    }

    private fun libraryProfileCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(14), dp(14), dp(10))
        background = roundedSurface(browseCard, 16)
        libraryAvatarInitial = label("S", 21).apply {
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(browseAccent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        libraryAvatarPicture = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val avatar = FrameLayout(this@MainActivity).apply {
            background = roundedSurface(palette.glow, 26)
            clipToOutline = true
            addView(libraryAvatarInitial, FrameLayout.LayoutParams(-1, -1))
            addView(libraryAvatarPicture, FrameLayout.LayoutParams(-1, -1))
        }
        libraryAccountName = label("Guest", 20).apply {
            setPadding(0, 0, 0, 0)
            setTypeface(null, Typeface.BOLD)
        }
        libraryAccountStatus = label("", 13).apply {
            setPadding(0, dp(2), 0, 0)
            setTextColor(browseMuted)
        }
        addView(LinearLayout(this@MainActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(avatar, LinearLayout.LayoutParams(dp(52), dp(52)).apply { marginEnd = dp(12) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(libraryAccountName)
                addView(libraryAccountStatus)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        })
        libraryAccountButton = button("Connect MyAnimeList") { openMalAccount() }.apply {
            background = roundedSurface(palette.control, 12)
            setTextColor(browseAccent)
            setPadding(dp(14), 0, dp(14), 0)
        }
        addView(libraryAccountButton, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
    }

    private fun createMalAccountPanel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(LinearLayout(this@MainActivity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(surfaceIcon(R.drawable.ic_snap_back, "Return to Library") { navigateToPage(2) },
                LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(label("MyAnimeList", 26).apply {
                isAccessibilityHeading = true
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        })
        sessionLabel = label("", 14).apply { setTextColor(browseMuted) }
        addView(sessionLabel)
        malSignIn = button("Sign in with MyAnimeList", ::beginMalLogin).apply {
            background = roundedSurface(browseAccent, 12)
            setTextColor(browseBackground)
        }
        addView(malSignIn)
        malActions = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        malProfileLink = button("View MAL profile") {
            val name = malAccount.cachedProfile()?.name ?: return@button
            val uri = Uri.parse("https://myanimelist.net/profile/${Uri.encode(name)}")
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                .onFailure { showMessage("Unable to open your MyAnimeList profile.") }
        }
        malActions.addView(malProfileLink)
        malActions.addView(button("My MAL statistics", ::showMalStatistics))
        malActions.addView(button("Preview list import", ::previewMalImport))
        malActions.addView(button("Disconnect MyAnimeList") {
            watchlist.disconnect()
            refreshLibrary()
        })
        malActions.addView(button("Open My List") {
            navigateToPage(2)
            mainScroll.post { mainScroll.smoothScrollTo(0, savedRail.top - dp(48)) }
        })
        malActions.addView(button("Refresh MAL list") { watchlist.refresh(force = true) })
        addView(malActions)
    }

    private fun chooseAppearance() {
        val choices = SnapAppearance.entries
        var selected = appearance.ordinal
        AlertDialog.Builder(this).setTitle("App theme")
            .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), selected) { _, index ->
                selected = index
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                val choice = choices[selected]
                if (choice != appearance) {
                    choice.save(this)
                    restoreAppearanceSettings = true
                    recreate()
                }
            }.show()
    }

    private fun browseMalUserList() {
        val filters = listOf(null) + WatchStatus.entries
        val sorts = listOf("list_updated_at", "list_score", "anime_title", "anime_start_date")
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), 0, dp(22), 0)
        }
        val name = EditText(this).apply { hint = "MyAnimeList username"; setSingleLine() }
        val status = Spinner(this).apply {
            contentDescription = "Watch status"
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                filters.map { it?.label ?: "All statuses" })
        }
        val sort = Spinner(this).apply {
            contentDescription = "List sort order"
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Recently updated", "User score", "Anime title", "Anime start date"))
        }
        form.addView(name)
        form.addView(status)
        form.addView(sort)
        val dialog = AlertDialog.Builder(this).setTitle("Browse a public anime list").setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Open list", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val username = name.text.toString().trim()
            if (!validMalProfileName(username) || username == "@me") {
                name.error = "Enter a MAL username"
                return@setOnClickListener
            }
            dialog.dismiss()
            showMalUserListPage(username, filters[status.selectedItemPosition], sorts[sort.selectedItemPosition], 0)
        }
    }

    private fun showMalUserListPage(username: String, status: WatchStatus?, sort: String, offset: Int) {
        val loading = AlertDialog.Builder(this).setTitle("$username · Anime list")
            .setMessage("Loading list…").setNegativeButton("Close", null).show()
        Thread {
            val result = runCatching { MalCatalog.publicAnimeList(username, clientId, status, sort, offset) }
            runOnUiThread {
                if (isFinishing || isDestroyed || !loading.isShowing) return@runOnUiThread
                result.onFailure {
                    loading.setMessage("This MAL list is unavailable or private.")
                }.onSuccess { page ->
                    if (page.items.isEmpty()) {
                        loading.setMessage("No anime match this list filter.")
                        return@onSuccess
                    }
                    loading.dismiss()
                    val choices = page.items.map { item ->
                        val facts = listOfNotNull(WatchStatus.fromWire(item.status)?.label,
                            "${item.watched} episodes watched".takeIf { item.watched > 0 },
                            "${item.score}/10".takeIf { item.score > 0 })
                        (listOf(item.anime.title) + facts).joinToString(" · ")
                    }
                    AlertDialog.Builder(this).setTitle("$username · Anime list")
                        .setItems(choices.toTypedArray()) { _, index ->
                            val anime = page.items[index].anime
                            openAnime(anime.id, anime.title, anime.upcoming, anime.posterUrl)
                        }
                        .setNegativeButton("Close", null)
                        .apply {
                            if (offset >= 20) setNeutralButton("Previous") { _, _ ->
                                showMalUserListPage(username, status, sort, offset - 20)
                            }
                            if (page.hasNext && offset < 9980) setPositiveButton("Next") { _, _ ->
                                showMalUserListPage(username, status, sort, offset + 20)
                            }
                        }.show()
                }
            }
        }.start()
    }

    private fun showMalStatistics() {
        if (!malAccount.connected()) return
        val ticket = malAccount.version()
        val dialog = AlertDialog.Builder(this).setTitle("MAL anime statistics")
            .setMessage("Loading statistics…").setPositiveButton("Close", null).show()
        Thread {
            val result = runCatching { malAccount.animeStatistics(ticket) }
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                if (!malAccount.isCurrent(ticket)) {
                    dialog.dismiss()
                    return@runOnUiThread
                }
                val formatter = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 2 }
                val fields = listOf(
                    "Watching" to "num_items_watching", "Completed" to "num_items_completed",
                    "On hold" to "num_items_on_hold", "Dropped" to "num_items_dropped",
                    "Plan to watch" to "num_items_plan_to_watch", "Episodes watched" to "num_episodes",
                    "Days watched" to "num_days_watched", "Mean score" to "mean_score",
                    "Times rewatched" to "num_times_rewatched",
                )
                dialog.setMessage(result.fold(
                    onSuccess = { stats ->
                        fields.mapNotNull { (label, key) ->
                            val value = stats?.optDouble(key)?.takeIf { it.isFinite() && it >= 0 }
                            value?.let { "$label · ${formatter.format(it)}" }
                        }.joinToString("\n").ifBlank { "MAL did not return anime statistics for this account." }
                    },
                    onFailure = { "MAL statistics are unavailable. Try again later." },
                ))
            }
        }.start()
    }

    private fun refreshLibraryIdentity() {
        val connected = malAccount.connected()
        val profile = malAccount.cachedProfile().takeIf { connected }
        refreshHomeAvatar(connected, profile)
        val name = profile?.name
        val wasConnected = malActions.visibility == View.VISIBLE
        libraryAvatarInitial.text = name?.firstOrNull()?.uppercaseChar()?.toString() ?: "S"
        val picture = profile?.pictureUrl
        val now = SystemClock.elapsedRealtime()
        val retry = picture != null && libraryAvatarPicture.drawable == null && now >= retryLibraryPictureAt
        if (libraryAvatarPicture.tag != picture || retry) {
            retryLibraryPictureAt = now + 60_000L
            libraryAvatarInitial.visibility = View.VISIBLE
            MalCatalog.profilePicture(picture, libraryAvatarPicture) { result ->
                libraryAvatarInitial.visibility = if (result == MalPosterState.PLACEHOLDER) View.VISIBLE else View.INVISIBLE
            }
        }
        libraryAccountName.text = name ?: if (connected) "MyAnimeList" else "Guest"
        libraryAccountStatus.text = if (connected) "MyAnimeList connected" else "On this device"
        libraryAccountButton.text = if (connected) "MyAnimeList account" else "Connect MyAnimeList"
        malSignIn.visibility = if (connected) View.GONE else View.VISIBLE
        malActions.visibility = if (connected) View.VISIBLE else View.GONE
        malProfileLink.visibility = if (name == null) View.GONE else View.VISIBLE
        if (connected || wasConnected != connected || sessionLabel.text.isEmpty()) {
            sessionLabel.text = if (connected) watchlist.message() ?: "My List, episode progress and ratings sync with MyAnimeList."
                else "On the first sync, missing titles are added to MyAnimeList as Plan to Watch with their saved ratings."
        }
    }

    private fun refreshHomeAvatar(connected: Boolean, profile: MalProfile?) {
        if (!connected && guestAvatarPoster == null) {
            guestAvatarPoster = homeShelves.values.asSequence().flatMap { it.titles.asSequence() }
                .mapNotNull { it.posterUrl?.takeIf(MalCatalog::validPoster) }.distinct().toList().randomOrNull()
        }
        val picture = if (connected) profile?.pictureUrl else guestAvatarPoster
        val source = connected to picture
        homeAvatarInitial.text = profile?.name?.firstOrNull()?.uppercaseChar()?.toString() ?: "S"
        val now = SystemClock.elapsedRealtime()
        val retry = connected && picture != null && homeAvatarArtwork.drawable == null && now >= retryHomeAvatarAt
        if (homeAvatarSource == source && !retry) return
        homeAvatarSource = source
        retryHomeAvatarAt = now + 60_000L
        homeAvatarInitial.visibility = View.VISIBLE
        if (picture != null) SnapMotion.reveal(homeAvatarInitial)
        val applyArtwork: (MalPosterState) -> Unit = { result ->
            if (homeAvatarSource == source) {
                homeAvatarInitial.visibility = if (result == MalPosterState.PLACEHOLDER) View.VISIBLE else View.INVISIBLE
                if (result == MalPosterState.NETWORK || result == MalPosterState.DISK)
                    SnapMotion.reveal(homeAvatarArtwork)
            }
        }
        if (connected) MalCatalog.profilePicture(picture, homeAvatarArtwork, applyArtwork)
        else MalCatalog.guestPicture(picture, homeAvatarArtwork, applyArtwork)
    }

    private fun LinearLayout.addLibraryRail(title: String, openAll: (() -> Unit)? = null): LinearLayout {
        val heading = label(title, 22).apply {
            isAccessibilityHeading = true
            setTypeface(null, Typeface.BOLD)
            minHeight = dp(48)
        }
        val header = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.gravity = Gravity.CENTER_VERTICAL
        header.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        if (openAll != null) header.addView(button("See all", openAll).apply {
            contentDescription = "See all downloads"
        })
        addView(header)
        val rail = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        addView(HorizontalScrollView(this@MainActivity).apply {
            isHorizontalScrollBarEnabled = false
            addView(rail)
        })
        return rail
    }

    private fun openDownloads() {
        startActivity(Intent(this, DownloadsActivity::class.java))
    }

    private fun refreshDownloads(artwork: (Long?) -> String?) {
        if (!::downloadsRail.isInitialized) return
        downloadsRail.removeAllViews()
        val rows = downloads.entries().asReversed()
        if (rows.isEmpty()) downloadsRail.addView(label("Downloaded episodes will appear here.", 14))
        rows.forEach { row ->
            val ready = downloads.ready(row.file.key)
            val state = when {
                ready != null -> "Available offline"
                row.state.pending -> "Downloading"
                row.state == DownloadState.PAUSED -> "Paused"
                else -> "Needs attention"
            }
            downloadsRail.addView(localTile(
                row.episodeLabel, artwork(row.file.request.malId),
                "${row.seriesLabel} · $state",
                {
                    val available = downloads.ready(row.file.key)
                    if (available == null) openDownloads()
                    else startActivity(PlayerActivity.offlineIntent(this, available.file))
                },
                primaryAction = if (ready == null) "Manage" else "Play offline",
            ))
        }
    }

    private fun openAnime(id: Long, title: String, upcoming: Boolean = false, posterUrl: String? = null) {
        startActivity(Intent(this, AnimeDetailActivity::class.java)
            .putExtra("mal_id", id).putExtra("anime_title", title)
            .putExtra(AnimeDetailActivity.EXTRA_POSTER_URL, posterUrl)
            .putExtra(AnimeDetailActivity.EXTRA_UPCOMING, upcoming))
    }

    private fun refreshLibrary() {
        if (!::savedRail.isInitialized) return
        refreshLibraryIdentity()
        val watchlistItems = synchronized(LocalLibraryStore.DATABASE_GATE) {
            recommendationHistoryReady = watchlist.hasRecommendationHistory()
            watchlist.items()
        }
        hiddenRecommendationIds = buildSet {
            addAll(library.watchedAnimeIds())
            for (item in watchlistItems) {
                val progress = item.progress ?: continue
                if (progress.watched > 0 || progress.status in setOf(WatchStatus.WATCHING, WatchStatus.COMPLETED, WatchStatus.DROPPED)) {
                    add(item.anime.id)
                }
            }
        }
        refreshMalSuggestions()
        updateFeatured()
        val saved = watchlistItems.filter { it.progress?.status == WatchStatus.PLAN_TO_WATCH }
        val history = library.recentPlayback()
        val titles = (watchlistItems.map { SavedAnime(it.anime.id, it.anime.title, it.anime.poster) } +
            library.cachedTitles(limit = 200)).groupBy { it.malId }
        val listById = watchlistItems.associateBy { it.anime.id }
        fun artwork(id: Long?): String? = titles[id]?.firstNotNullOfOrNull { entry ->
            entry.posterUrl?.takeIf(MalCatalog::validPoster)
        }
        homeSavedHeading.visibility = if (saved.isEmpty()) View.GONE else View.VISIBLE
        homeSavedRail.removeAllViews()
        saved.take(if (lowMemoryDevice) 8 else 14).forEach { item ->
            val anime = item.anime
            homeSavedRail.addView(localTile(anime.title, artwork(anime.id),
                requireNotNull(item.progress).status.label, { openAnime(anime.id, anime.title, posterUrl = artwork(anime.id)) }))
        }
        renderWatchlist(watchlistItems)

        val active = library.continuePlayback()
        featuredListControls?.render()
        continueHeading.visibility = if (active.isEmpty()) View.GONE else View.VISIBLE
        continueRail.removeAllViews()
        active.forEach { record ->
            val progress = if (record.durationMs > 0)
                (record.positionMs * 100L / record.durationMs).toInt().coerceIn(0, 100)
            else null
            val progressLabel = if (progress != null) "$progress% watched"
            else (record.positionMs / 1000L).toString() + "s saved"
            val episode = EpisodeIdentity.parseCanonicalKey(record.identityKey)
                ?.takeIf { it.malId == record.malId }?.episode
            val subtitle = if (episode == null) progressLabel else "Episode $episode · $progressLabel"
            val anime = record.malId?.let { id -> listById[id]?.anime ?: WatchlistAnime(id,
                titles[id]?.firstOrNull()?.title ?: record.title.removeSuffix(" · selected release"), artwork(id)) }
            val menu = buildList<Pair<String, () -> Unit>> {
                if (anime != null) {
                    val item = listById[anime.id]
                    when {
                        item?.conflict == true -> add("Review My List change" to {
                            reviewWatchlistChange(this@MainActivity, watchlist, item, ::refreshLibrary)
                        })
                        item?.progress != null -> add("Remove from watchlist" to {
                            confirmWatchlistRemoval(this@MainActivity, watchlist, anime, ::refreshLibrary)
                        })
                        else -> add("Add to My List" to {
                            watchlist.change(anime, WatchAction(WatchActionKind.SAVE))
                            refreshLibrary()
                        })
                    }
                }
                add("Hide from Continue Watching" to {
                    dismissContinue(record, anime)
                })
            }
            val title = anime?.title ?: record.title
            continueRail.addView(localTile(title, artwork(record.malId), subtitle,
                { resumeFromHome(record) }, progress = progress, primaryAction = "Resume",
                details = { showContinueDetails(record, title) }, actions = menu))
        }

        historyRail.removeAllViews()
        if (history.isEmpty()) historyRail.addView(label("Watched episodes will appear here.", 14))
        history.forEach { record ->
            val progress = if (!record.completed && record.durationMs > 0)
                (record.positionMs * 100L / record.durationMs).toInt().coerceIn(0, 100)
            else null
            historyRail.addView(localTile(record.title, artwork(record.malId),
                if (record.completed) "Finished · Replay" else "Saved · " +
                    (record.positionMs / 1000L) + "s",
                {
                    val selected = record.request
                    if (selected != null &&
                        (selected.fileIndex >= 0 || selected.localUri.isNotBlank()))
                        play(selected, explicitReplay = record.completed, resumeConfirmedFile = true)
                    else if (record.malId != null) openAnime(record.malId, record.title)
                    else showMessage("History retained. Choose the original source to play.")
                }, progress = progress, primaryAction = if (record.completed) "Replay" else "Resume",
                actions = listOf("Remove from Watch History" to {
                    library.removePlayback(record.sourceKey)
                    refreshLibrary()
                }),
            ))
        }
        refreshDownloads(::artwork)
    }

    private fun renderWatchlist(items: List<WatchlistItem>) {
        savedRail.removeAllViews()
        watchlist.message()?.let { savedRail.addView(label(it, 14)) }
        val groups = items.filter { it.progress != null || it.conflict }.groupBy { it.progress?.status }
        fun heading(parent: LinearLayout, title: String, size: Int = 22) {
            parent.addView(label(title, size).apply {
                isAccessibilityHeading = true
                setTypeface(null, Typeface.BOLD)
            })
        }
        val watching = groups[WatchStatus.WATCHING].orEmpty()
        if (watching.isNotEmpty()) {
            heading(savedRail, "Currently Watching")
            addWatchlistRail(savedRail, watching, "Currently Watching")
        }
        heading(savedRail, "My List")
        val planned = groups[WatchStatus.PLAN_TO_WATCH].orEmpty()
        if (planned.isEmpty()) savedRail.addView(label("Your Plan to Watch titles will appear here.", 14))
        else addWatchlistRail(savedRail, planned, "My List")

        val review = groups[null].orEmpty()
        if (review.isNotEmpty()) {
            heading(savedRail, "Review list changes", 16)
            addWatchlistRail(savedRail, review, "list changes")
        }
        val otherGroups = listOf(WatchStatus.COMPLETED, WatchStatus.ON_HOLD, WatchStatus.DROPPED)
            .filter { !groups[it].isNullOrEmpty() }
        if (otherGroups.isNotEmpty()) {
            val contents = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val toggle = button("Other statuses") { }
            fun updateDisclosure() {
                toggle.text = if (otherStatusesExpanded) "Other statuses ▴" else "Other statuses ▾"
                contents.visibility = if (otherStatusesExpanded) View.VISIBLE else View.GONE
                if (otherStatusesExpanded && contents.childCount == 0) for (status in otherGroups) {
                    heading(contents, status.label, 16)
                    addWatchlistRail(contents, groups.getValue(status), status.label)
                }
            }
            toggle.setOnClickListener {
                otherStatusesExpanded = !otherStatusesExpanded
                updateDisclosure()
                if (otherStatusesExpanded) SnapMotion.reveal(contents, dp(6))
            }
            savedRail.addView(toggle)
            savedRail.addView(contents)
            updateDisclosure()
        }
        if (watchlist.connected()) {
            savedRail.addView(button("Refresh My List") { watchlist.refresh(force = true) })
        }
    }

    private fun addWatchlistRail(parent: LinearLayout, items: List<WatchlistItem>, title: String) {
        val row = LinearLayout(this)
        var next = 0
        fun addMore() {
            val until = (next + if (lowMemoryDevice) 8 else 12).coerceAtMost(items.size)
            items.subList(next, until).forEach { item ->
                val anime = item.anime
                val subtitle = when {
                    item.conflict -> "Sync needs review"
                    item.pending -> "Pending MyAnimeList sync"
                    (item.progress?.watched ?: 0) > 0 -> "${item.progress?.watched} watched"
                    else -> "Open details"
                }
                val action = if (item.conflict) "Review My List change" to {
                    reviewWatchlistChange(this, watchlist, item, ::refreshLibrary)
                } else "Remove from watchlist" to {
                    confirmWatchlistRemoval(this, watchlist, anime, ::refreshLibrary)
                }
                row.addView(localTile(anime.title, anime.poster, subtitle,
                    { openAnime(anime.id, anime.title, posterUrl = anime.poster) }, actions = listOf(action)))
            }
            next = until
            if (next < items.size) row.addView(button("Show more") {
                row.removeViewAt(row.childCount - 1)
                addMore()
            }.apply { contentDescription = "Show more $title" })
        }
        addMore()
        parent.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        })
    }

    private fun dismissContinue(record: LocalPlayback, anime: WatchlistAnime?) {
        fun hide() {
            library.hideContinueCard(record)
            refreshLibrary()
        }
        if (anime == null || watchlist.item(anime).progress?.status != WatchStatus.WATCHING) {
            hide()
            return
        }
        val ticket = watchlist.version()
        AlertDialog.Builder(this).setTitle("Remove ${anime.title} from Continue Watching?")
            .setItems(arrayOf("Completed", "Dropped", "Hide only")) { _, index ->
                if (ticket == watchlist.version()) {
                    if (index < 2) watchlist.change(anime, WatchAction(WatchActionKind.SET_STATUS,
                        if (index == 0) WatchStatus.COMPLETED else WatchStatus.DROPPED))
                    hide()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun resumeFromHome(record: LocalPlayback) {
        val selected = library.confirmedResumeRequest(record)
        when {
            selected != null -> play(selected, resumeConfirmedFile = true)
            record.malId != null -> openAnime(record.malId, record.title)
            else -> showMessage("Choose the original video file to resume this entry.")
        }
    }

    private fun showContinueDetails(record: LocalPlayback, title: String) {
        record.malId?.let { openAnime(it, title); return }
        val seconds = record.positionMs / 1000L
        val position = "${seconds / 60} min ${seconds % 60} sec"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("Resume from $position.")
            .setPositiveButton("Resume") { _, _ -> resumeFromHome(record) }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Artwork-first local tile; no synthetic image or uncertain episode binding. */
    private fun localTile(
        title: String, url: String?, subtitle: String,
        primary: () -> Unit,
        progress: Int? = null, primaryAction: String = "Open details for",
        details: (() -> Unit)? = null, actions: List<Pair<String, () -> Unit>> = emptyList(),
    ): LinearLayout = PosterTile().apply {
        orientation = LinearLayout.VERTICAL
        background = roundedSurface(browseCard, 12)
        clipToOutline = true
        isFocusable = true
        contentDescription = "$primaryAction $title. $subtitle"
        setOnClickListener { primary() }
        scaleOnPress(this)
        val poster = ViewportPoster(this@MainActivity, url).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(palette.control)
            contentDescription = null
        }
        val art = FrameLayout(this@MainActivity)
        art.addView(poster, FrameLayout.LayoutParams(-1, -1))
        if (primaryAction == "Resume" || primaryAction == "Replay" || primaryAction == "Play offline") {
            art.addView(ImageView(this@MainActivity).apply {
                setImageResource(android.R.drawable.ic_media_play)
                setColorFilter(Color.WHITE)
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundedSurface(Color.argb(196, 16, 27, 41), 24)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        }
        addView(art, LinearLayout.LayoutParams(-1, -2))
        progress?.let { percentage ->
            addView(android.widget.ProgressBar(this@MainActivity, null,
                android.R.attr.progressBarStyleHorizontal).apply {
                max = 100; this.progress = percentage
                progressTintList = ColorStateList.valueOf(browseAccent)
                progressBackgroundTintList = ColorStateList.valueOf(palette.control)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(-1, dp(3)))
        }
        addView(label(title, 14).apply {
            maxLines = 2; minHeight = dp(40)
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(8), dp(7), dp(8), 0)
            setTypeface(null, Typeface.BOLD)
        })
        addView(label(subtitle, 12).apply {
            maxLines = 2
            setPadding(dp(8), dp(4), dp(8), dp(6))
            setTextColor(browseMuted)
        })
        if (details != null || actions.isNotEmpty()) addView(LinearLayout(this@MainActivity).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            details?.let { open ->
                addView(surfaceIcon(android.R.drawable.ic_menu_info_details, "Details for $title", open),
                    LinearLayout.LayoutParams(dp(48), dp(48)))
            }
            if (actions.isNotEmpty()) {
                val options = surfaceIcon(R.drawable.ic_snap_more, "Options for $title")
                options.setOnClickListener { anchor ->
                    PopupMenu(this@MainActivity, anchor).apply {
                        actions.forEachIndexed { index, action -> menu.add(0, index, index, action.first) }
                        setOnMenuItemClickListener { action ->
                            actions[action.itemId].second()
                            true
                        }
                        show()
                    }
                }
                addView(options, LinearLayout.LayoutParams(dp(48), dp(48)))
            }
        }, LinearLayout.LayoutParams(-1, -2))
        fitPoster()
    }

    private inner class PosterTile(private val homeShelf: Boolean = false) : LinearLayout(this@MainActivity) {
        fun fitPoster() {
            val gap = dp(8)
            val viewport = availableBrowseWidth()
            val density = resources.displayMetrics.density
            val width = if (homeShelf) BrowseSizing.shelfPosterWidth(viewport, density)
                else BrowseSizing.posterWidth(viewport, density)
            val artwork = getChildAt(0) ?: return
            if (layoutParams?.width == width && artwork.layoutParams.height == width * 3 / 2) return
            artwork.layoutParams = artwork.layoutParams.apply { height = width * 3 / 2 }
            layoutParams = LinearLayout.LayoutParams(width, -2).apply { marginEnd = gap }
        }
    }

    private fun availableBrowseWidth(): Int {
        if (viewportWidth > 0) return viewportWidth
        val width = dp(resources.configuration.screenWidthDp)
        return (width - BrowseSizing.gutter(width, resources.displayMetrics.density) * 2).coerceAtLeast(1)
    }

    private fun resizePosterTiles(view: View) {
        when (view) {
            is PosterTile -> view.fitPoster()
            is ViewGroup -> for (index in 0 until view.childCount) resizePosterTiles(view.getChildAt(index))
        }
    }

    private fun roundedSurface(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
    }

    private fun homeHeaderAction(icon: Int, description: String, action: () -> Unit) =
        surfaceIcon(icon, description, action).apply {
            scaleType = ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(64, 157, 230, 231)), null,
                roundedSurface(Color.WHITE, 24))
            stateListAnimator = null
            elevation = 0f
        }

    private fun homeAccountShortcut() = FrameLayout(this).apply {
        contentDescription = "Open MyAnimeList account"
        isFocusable = true
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(palette.tint, palette.surface)).apply {
            cornerRadius = dp(24).toFloat()
        }
        clipToOutline = true
        foreground = RippleDrawable(ColorStateList.valueOf(Color.argb(56, 255, 255, 255)), null,
            roundedSurface(Color.WHITE, 24))
        homeAvatarInitial = TextView(this@MainActivity).apply {
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(browseAccent)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        homeAvatarArtwork = ImageView(this@MainActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(homeAvatarInitial, FrameLayout.LayoutParams(-1, -1))
        addView(homeAvatarArtwork, FrameLayout.LayoutParams(-1, -1))
        setOnClickListener { openMalAccount() }
    }

    private fun homeShelfHeading(title: String) = label(title, 22).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setPadding(0, dp(22), 0, dp(10))
        isAccessibilityHeading = true
    }

    private fun homeActionSurface(color: Int, radius: Int) = RippleDrawable(
        ColorStateList.valueOf(Color.argb(56, 114, 151, 175)), roundedSurface(color, radius), null,
    )

    private fun navigationTabBackground(active: Boolean): RippleDrawable {
        val indicator = if (active) LayerDrawable(arrayOf(roundedSurface(browseAccent, 2))).apply {
            setLayerSize(0, dp(20), dp(2).coerceAtLeast(1))
            setLayerGravity(0, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        } else null
        return RippleDrawable(ColorStateList.valueOf(Color.argb(36, 157, 230, 231)), indicator,
            roundedSurface(Color.WHITE, 12))
    }

    private fun scaleOnPress(view: View) {
        view.setOnTouchListener { target, event ->
            if (!SnapMotion.enabled(target)) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    target.animate().scaleX(0.97f).scaleY(0.97f).setDuration(110).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
            }
            false // Do not consume click/accessibility events.
        }
    }

    private fun selectHomeCategory(category: HomeCategory) {
        if (homeCategory == category) return
        homeCategory = category
        navPrefs.edit().putString("home_category", category.name).apply()
        paintHomeCategories()
        renderMalSuggestions()
        positionHomeDiscovery()
        homeCategory.shelves.forEach { rail ->
            renderHomeShelf(rail)
            (railViews.getValue(rail).parent as HorizontalScrollView).scrollTo(0, 0)
        }
        updateFeatured(keepCurrent = false)
        scheduleFeatured()
        OneShotPreDrawListener.add(homeCategoryStrip) {
            if (activeTab != 0 || homeCategory != category) return@add
            // Keep the chips and their results in view when the banner's height changes.
            val bounds = Rect(0, 0, homeCategoryStrip.width, homeCategoryStrip.height)
            mainScroll.offsetDescendantRectToMyCoords(homeCategoryStrip, bounds)
            mainScroll.scrollTo(0, bounds.top - mainScroll.paddingTop - dp(8))
        }
    }

    private fun positionHomeDiscovery() {
        val shelves = homeDiscovery.parent as LinearLayout
        shelves.removeView(homeDiscovery)
        // A selected category starts with its results. All starts with the personal shelves.
        val position = if (homeCategory == HomeCategory.ALL) shelves.childCount else 1
        shelves.addView(homeDiscovery, position)
        homeDiscovery.removeAllViews()
        homeCategory.shelves.forEach { homeDiscovery.addView(railSections.getValue(it)) }
    }

    private fun paintHomeCategories() {
        categoryButtons.forEach { (category, filter) ->
            val selected = homeCategory == category
            filter.isSelected = selected
            filter.setTextColor(if (selected) browseBackground else Color.WHITE)
            filter.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            filter.background = homeActionSurface(if (selected) browseAccent else browseCard, 24)
        }
    }

    private fun refreshMalSuggestions() {
        val ticket = malAccount.version()
        if (malSuggestionsTicket != ticket || !malAccount.connected()) {
            malSuggestionsTicket = ticket
            malSuggestionsRefreshAt = 0
            malSuggestions = emptyList()
        }
        renderMalSuggestions()
        val now = android.os.SystemClock.elapsedRealtime()
        if (!malAccount.connected() || !recommendationHistoryReady || now < malSuggestionsRefreshAt) return
        malSuggestionsRefreshAt = now + 5 * 60 * 1000L
        homeFeedWorkers.execute {
            val result = runCatching { malAccount.animeSuggestions(ticket) }
            runOnUiThread {
                if (isDestroyed || !malAccount.isCurrent(ticket) || !malAccount.connected()) return@runOnUiThread
                result.onSuccess {
                    malSuggestions = it
                    malSuggestionsRefreshAt = android.os.SystemClock.elapsedRealtime() + 60 * 60 * 1000L
                    renderMalSuggestions()
                }
            }
        }
    }

    private fun renderMalSuggestions() {
        val shown = if (homeCategory == HomeCategory.ALL && recommendationHistoryReady && malAccount.connected()) {
            malSuggestions.filterNot { it.upcoming || it.id in hiddenRecommendationIds }.take(10)
        } else emptyList()
        malSuggestionsSection.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        if (shown == renderedMalSuggestions) return
        renderedMalSuggestions = shown
        malSuggestionsRow.removeAllViews()
        shown.forEach { addPosterCard(malSuggestionsRow, it, homeShelf = true) }
    }

    private fun showFeatured(rail: MalRail, titles: List<MalAnime>) {
        updateFeatured()
        if (rail != MalRail.TOP_RATED || titles.isEmpty()) return
        // Rotate the public seed weekly. Established titles have community
        // recommendations available without exposing anyone's watch history.
        val seeds = titles.filterNot { it.upcoming }.take(3)
        if (seeds.isEmpty()) return
        val week = LocalDate.now().toEpochDay() / 7
        updateFeaturedRecommendations(seeds[Math.floorMod(week, seeds.size.toLong()).toInt()].id)
    }

    private fun updateFeaturedRecommendations(seed: Long) {
        if (featuredSeed == seed || clientId.isBlank()) return
        featuredSeed = seed
        featuredRecommendations = emptyList()
        updateFeatured()
        homeFeedWorkers.execute {
            val titles = runCatching { MalCatalog.recommendations(seed, clientId) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isDestroyed || featuredSeed != seed) return@runOnUiThread
                featuredRecommendations = titles
                updateFeatured(keepCurrent = titles.isEmpty())
            }
        }
    }

    private fun updateFeatured(keepCurrent: Boolean = true) {
        val currentId = featuredTitles.getOrNull(featuredIndex)?.id.takeIf { keepCurrent }
        val pool = if (homeCategory == HomeCategory.ALL) {
            featuredRecommendations.filterNot { it.id == featuredSeed } + homeShelves[MalRail.TOP_RATED]?.titles.orEmpty()
        } else homeCategory.shelves.flatMap { shelf ->
            homeShelves[shelf]?.titles.orEmpty().filter { homeCategory.matches(shelf, it) }
        }
        val candidates = pool
            .filter { recommendationHistoryReady && it.id !in hiddenRecommendationIds && !it.upcoming && it.title.isNotBlank() &&
                it.posterUrl?.let(MalCatalog::validPoster) == true }
            .distinctBy { it.id }.take(6)
        if (featuredTitles == candidates) return
        featuredTitles = candidates
        featuredIndex = candidates.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        renderFeatured()
    }

    private fun moveFeatured(direction: Int) {
        if (featuredTitles.size < 2) return
        featuredIndex = Math.floorMod(featuredIndex + direction, featuredTitles.size)
        renderFeatured(direction)
    }

    private fun scheduleFeatured() {
        searchHandler.removeCallbacks(advanceFeatured)
        val accessibility = getSystemService(AccessibilityManager::class.java)
        if (homeResumed && activeTab == 0 && !touchingFeatured && featuredTitles.size > 1 &&
            accessibility?.isTouchExplorationEnabled != true && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            searchHandler.postDelayed(advanceFeatured, FEATURED_INTERVAL_MS)
        }
    }

    private inner class RecommendationBanner : FrameLayout(this@MainActivity) {
        var artworkHeight = dp(460)
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }
        var headerHeight = 0
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }
        var copyInset = dp(16)
            set(value) {
                if (field == value) return
                field = value
                requestLayout()
            }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = View.MeasureSpec.getSize(widthMeasureSpec)
            val copyWidth = BrowseSizing.bannerCopyWidth(width, resources.displayMetrics.density)
            val overlay = getChildAt(2)
            overlay?.apply {
                layoutParams.width = copyWidth
                SnapWindow.pad(this, copyInset, paddingTop, copyInset, paddingBottom)
                measure(View.MeasureSpec.makeMeasureSpec(copyWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            }
            val height = maxOf(artworkHeight, headerHeight + (overlay?.measuredHeight ?: 0) + dp(8))
            (getChildAt(0) as? ImageView)?.apply {
                val split = copyWidth < width
                layoutParams.width = if (split) minOf(width / 2, height) else LayoutParams.MATCH_PARENT
                scaleType = if (split) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            }
            super.onMeasure(widthMeasureSpec,
                View.MeasureSpec.makeMeasureSpec(resolveSize(height, heightMeasureSpec), View.MeasureSpec.EXACTLY))
        }

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f

        init { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                downX = event.x
                downY = event.y
                touchingFeatured = true
                scheduleFeatured()
            }
            val handled = super.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchingFeatured = false
                scheduleFeatured()
            }
            return handled
        }

        private fun horizontalDistance(event: MotionEvent): Float {
            val dx = event.x - downX
            return dx.takeIf { kotlin.math.abs(it) > kotlin.math.abs(event.y - downY) } ?: 0f
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (featuredTitles.size < 2 || event.actionMasked != MotionEvent.ACTION_MOVE ||
                kotlin.math.abs(horizontalDistance(event)) <= touchSlop) return false
            parent.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val dx = horizontalDistance(event)
                if (kotlin.math.abs(dx) >= dp(40)) post { moveFeatured(if (dx < 0) 1 else -1) }
            }
            return true
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (featuredTitles.size > 1) {
                info.isScrollable = true
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                val page = "Recommendation ${featuredIndex + 1} of ${featuredTitles.size}"
                if (android.os.Build.VERSION.SDK_INT >= 30) info.stateDescription = page
                else info.contentDescription = page
            }
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (featuredTitles.size > 1) when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { moveFeatured(1); return true }
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { moveFeatured(-1); return true }
            }
            return super.performAccessibilityAction(action, arguments)
        }
    }

    private fun stackFeaturedActions(): Boolean {
        val width = if (viewportWidth > 0) viewportWidth + featuredFrame.copyInset * 2
            else dp(resources.configuration.screenWidthDp)
        val usableCopyWidth = BrowseSizing.bannerCopyWidth(width, resources.displayMetrics.density) -
            featuredFrame.copyInset * 2
        return usableCopyWidth < dp((310 * resources.configuration.fontScale.coerceAtLeast(1f)).toInt())
    }

    private fun renderFeatured(direction: Int = 0) {
        featuredFrame.removeAllViews()
        featuredListControls = null
        scheduleFeatured()
        val item = featuredTitles.getOrNull(featuredIndex)
        if (item == null) {
            featuredFrame.visibility = View.GONE
            return
        }
        val artwork = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        MalCatalog.featuredPoster(item.posterUrl, artwork)
        if (featuredTitles.size > 1) {
            val next = featuredTitles[(featuredIndex + 1) % featuredTitles.size]
            MalCatalog.preloadPoster(next.posterUrl)
        }
        artwork.contentDescription = "View details for ${item.title}"
        artwork.setOnClickListener { openAnime(item.id, item.title, posterUrl = item.posterUrl) }
        featuredFrame.addView(artwork, FrameLayout.LayoutParams(-1, -1, Gravity.END))
        featuredFrame.addView(View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
                Color.argb(202, 11, 16, 25), Color.TRANSPARENT, Color.TRANSPARENT,
                androidx.core.graphics.ColorUtils.setAlphaComponent(browseBackground, 120), browseBackground,
            ))
        }, FrameLayout.LayoutParams(-1, -1))
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(featuredFrame.copyInset, dp(30), featuredFrame.copyInset, dp(12))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, androidx.core.graphics.ColorUtils.setAlphaComponent(browseBackground, 206),
                    androidx.core.graphics.ColorUtils.setAlphaComponent(browseBackground, 242), browseBackground))
        }
        overlay.addView(label("Recommended", 12).apply {
            setTextColor(browseAccent)
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), browseBackground)
        })
        overlay.addView(label(item.title, 35).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(8))
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            isAccessibilityHeading = true
        })
        val attributes = listOfNotNull(
            item.formatLabel,
            MalCatalogPolicy.episodes(item.episodes)?.let { if (it == 1) "1 episode" else "$it episodes" },
            MalCatalogPolicy.score(item.score)?.let { "MAL $it" },
        )
        if (attributes.isNotEmpty()) overlay.addView(label(attributes.joinToString("  ·  "), 13).apply {
            setTextColor(browseMuted)
            setPadding(0, 0, 0, dp(16))
        })
        val listTitle = WatchlistAnime(item.id, item.title, item.posterUrl, item.episodes)
        val stackedActions = stackFeaturedActions()
        val actions = LinearLayout(this).apply { orientation = if (stackedActions) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
        actions.addView(button("View anime") {
            openAnime(item.id, item.title, posterUrl = item.posterUrl)
        }.apply {
            setTextColor(browseBackground)
            background = homeActionSurface(browseAccent, 26)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            setPaddingRelative(dp(10), 0, dp(10), 0)
            contentDescription = "View anime ${item.title}"
        }, if (stackedActions) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1.35f))
        val save = WatchlistControls(this, watchlist, { listTitle }, "My List", cornerRadiusDp = 26)
        featuredListControls = save
        actions.addView(save, if (stackedActions) LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            else LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        overlay.addView(actions)
        if (featuredTitles.size > 1) overlay.addView(featuredPageIndicator())
        featuredFrame.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START))
        featuredFrame.visibility = View.VISIBLE
        if (direction != 0 && SnapMotion.enabled(featuredFrame)) {
            artwork.alpha = 0.72f
            artwork.animate().alpha(1f).setDuration(200).start()
            SnapMotion.reveal(overlay, dp(5))
        }
    }

    private fun featuredPageIndicator() = LinearLayout(this).apply {
        id = R.id.snap_featured_pages
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(16), 0, dp(3))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        featuredTitles.indices.forEach { index ->
            val current = index == featuredIndex
            addView(View(this@MainActivity).apply {
                isSelected = current
                background = roundedSurface(if (current) browseAccent else browseMuted, 2)
            }, LinearLayout.LayoutParams(dp(if (current) 20 else 6), dp(4)).apply { marginEnd = dp(6) })
        }
    }

    /** Fill only public recent-artwork cache, never user-owned saved/history rows. */
    private fun backfillLocalArtwork() {
        if (clientId.isBlank()) return
        val cached = (library.saved() + library.cachedTitles(limit = 200))
            .filter { it.posterUrl?.let(MalCatalog::validPoster) == true }
            .mapTo(mutableSetOf()) { it.malId }
        val now = System.currentTimeMillis()
        val cooldownMs = 24L * 60L * 60L * 1000L
        val ids = (library.saved().map { it.malId } +
            library.recentPlayback().mapNotNull { it.malId })
            .distinct()
            .filter { id -> id > 0L && id !in cached &&
                now - navPrefs.getLong("poster_retry." + id, 0L) >= cooldownMs }
            .take(12)
        if (ids.isEmpty()) return
        val editor = navPrefs.edit()
        ids.forEach { editor.putLong("poster_retry." + it, now) }
        editor.apply() // Bound repeat requests across process death/offline launches.
        Thread {
            var changed = false
            MalCatalog.backfillSavedAnime(ids, clientId, maxItems = 12).forEach { snapshot ->
                val detail = snapshot.details
                if (detail?.posterUrl?.let(MalCatalog::validPoster) == true) {
                    library.rememberAnime(detail.id, detail.title, detail.posterUrl)
                    changed = true
                }
            }
            if (changed) runOnUiThread { if (!isDestroyed) refreshLibrary() }
        }.start()
    }

    private fun showPlaybackSetup(firstLaunch: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val settings = PlaybackPreferences(this)
        val names = dev.panxo.snap.core.LanguageTrackPolicy.supported
        val audioOptions = names.filterKeys { it != "none" }.toList()
        val subtitleOptions = names.toList()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(10))
        }
        val a = android.widget.Spinner(this)
        val sub = android.widget.Spinner(this)
        a.adapter = android.widget.ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, audioOptions.map { it.second })
        sub.adapter = android.widget.ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, subtitleOptions.map { it.second })
        a.setSelection(audioOptions.indexOfFirst { it.first == settings.choice().audio }.coerceAtLeast(0))
        sub.setSelection(subtitleOptions.indexOfFirst { it.first == settings.choice().subtitles }.coerceAtLeast(0))
        layout.addView(TextView(this).apply {
            text = "Preferred audio language"
            textSize = 16f
            setTextColor(Color.DKGRAY)
        })
        a.contentDescription = "Preferred audio language"
        layout.addView(a)
        layout.addView(TextView(this).apply {
            text = "Preferred subtitle language"
            textSize = 16f
            setTextColor(Color.DKGRAY)
        })
        sub.contentDescription = "Preferred subtitle language, including Off"
        layout.addView(sub)
        val sharing = android.widget.CheckBox(this).apply {
            text = "Help match episodes anonymously"
            setTextColor(Color.DKGRAY)
            minimumHeight = dp(48)
            isChecked = episodeSignals.enabled
        }
        if (firstLaunch && BuildConfig.SNAP_COMMUNITY_SIGNALS) {
            layout.addView(sharing)
            layout.addView(TextView(this).apply {
                text = "After playback starts, share the anime ID, episode, public torrent hash and file number for review."
                setTextColor(Color.DKGRAY)
                textSize = 13f
            })
        }
        AlertDialog.Builder(this)
            .setTitle(if (firstLaunch) "Welcome to SNAP" else "Playback preferences")
            .setMessage(if (firstLaunch) "Browse as a guest and set your playback defaults." else
                "SNAP uses these choices when matching tracks are available.")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton(if (firstLaunch) "Continue" else "Save preferences") { _, _ ->
                settings.save(audioOptions[a.selectedItemPosition].first,
                    subtitleOptions[sub.selectedItemPosition].first)
                if (firstLaunch && BuildConfig.SNAP_COMMUNITY_SIGNALS) {
                    episodeSignals.enabled = sharing.isChecked
                    episodeSignals.explained = true
                    sharingSwitch?.isChecked = sharing.isChecked
                }
            }
            .setNegativeButton(if (firstLaunch) "Skip setup" else "Cancel") { _, _ ->
                if (!settings.configured) settings.save("jpn", "eng")
                if (firstLaunch && BuildConfig.SNAP_COMMUNITY_SIGNALS) episodeSignals.explained = true
            }
            .setOnCancelListener {
                // Browsing must never be blocked by a recurring first-run wizard.
                if (!settings.configured) settings.save("jpn", "eng")
                if (firstLaunch && BuildConfig.SNAP_COMMUNITY_SIGNALS) episodeSignals.explained = true
            }
            .setCancelable(true)
            .show()
    }

    private fun offerCommunitySharing() {
        if (isFinishing || isDestroyed || episodeSignals.explained) return
        episodeSignals.explained = true
        AlertDialog.Builder(this).setTitle("Help match episodes?")
            .setMessage("After you watch part of an episode, SNAP can share only the anime ID, episode, public torrent hash " +
                "and file number for staff review. " +
                "You can change this in Settings.")
            .setNegativeButton("No thanks", null)
            .setPositiveButton("Enable sharing") { _, _ ->
                episodeSignals.enabled = true
                sharingSwitch?.isChecked = true
            }.show()
    }

    private fun addPosterCard(rail: LinearLayout, item: MalAnime, upcoming: Boolean = false, homeShelf: Boolean = false) {
        val caption = if (rail === catalogRail) item.searchCaption else ""
        val card = PosterTile(homeShelf).apply {
            orientation = LinearLayout.VERTICAL
            if (!homeShelf) {
                background = roundedSurface(browseCard, 12)
                clipToOutline = true
            }
            contentDescription = if (caption.isEmpty()) "Anime: ${item.title}. Open details"
                else "Anime: ${item.title}. $caption. Open details"
            isFocusable = true
            scaleOnPress(this)
            setOnClickListener { openAnime(item.id, item.title, upcoming || item.upcoming, item.posterUrl) }
        }
        val image = ViewportPoster(this, item.posterUrl).apply {
            background = roundedSurface(palette.control, if (homeShelf) 12 else 0)
            clipToOutline = homeShelf
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        card.addView(image, LinearLayout.LayoutParams(-1, -2))
        card.addView(label(item.title, 13).apply {
            minHeight = dp(if (homeShelf) 42 else 48)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = if (homeShelf) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT_BOLD
            val gutter = dp(if (homeShelf) 1 else 8)
            setPadding(gutter, dp(7), gutter, dp(6))
        })
        if (caption.isNotEmpty()) card.addView(label(caption, 12).apply {
            setTextColor(browseAccent)
            setPadding(dp(8), 0, dp(8), dp(8))
        })
        card.fitPoster()
        rail.addView(card)
    }

    /** Delay full poster decode/render work on constrained devices until the user expands a row. */
    private fun showAdaptivePosters(container: LinearLayout, titles: List<MalAnime>, rail: MalRail) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        container.addView(row)
        val upcoming = rail == MalRail.UPCOMING
        val initial = if (lowMemoryDevice) 8 else 14
        titles.take(initial).forEach { addPosterCard(row, it, upcoming, homeShelf = true) }
        if (titles.size > initial) row.addView(button("Show remaining " +
            (titles.size - initial) + " titles") {
            // Refresh the poster sub-row without removing the outer offline/stale label.
            row.removeAllViews()
            titles.forEach { addPosterCard(row, it, upcoming, homeShelf = true) }
        })
    }

    private fun seasonLabel(): String = buildString {
        append("${MalSeason.of(seasonSelection.date).label} ${seasonSelection.date.year} · ")
        if (seasonSelection.sort != MalSeasonSort.SCORE) append("${seasonSelection.sort.label} · ")
        append("${seasonSelection.format.label} ▾")
    }

    private fun showSeasonPicker(onSelection: () -> Unit = {}) {
        val today = MalSeason.today()
        val seasons = MalSeason.values()
        val formats = MalSeasonFormat.values()
        val sorts = MalSeasonSort.entries
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
        }
        fun selector(title: String, options: List<String>, selected: Int) = Spinner(this).apply {
            contentDescription = title
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, options)
            setSelection(selected)
        }
        val year = NumberPicker(this).apply {
            minValue = FIRST_SEASON_YEAR
            maxValue = today.year + 1
            value = seasonSelection.date.year
            wrapSelectorWheel = false
            contentDescription = "Season year"
        }
        val season = selector("Season", seasons.map { it.label }, MalSeason.of(seasonSelection.date).ordinal)
        val format = selector("Format", formats.map { it.label }, seasonSelection.format.ordinal)
        val sort = selector("Sort seasonal anime", sorts.map { it.label }, seasonSelection.sort.ordinal)
        form.addView(year)
        form.addView(season)
        form.addView(format)
        form.addView(sort)
        AlertDialog.Builder(this).setTitle("Browse seasonal anime")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Show anime") { _, _ ->
                year.clearFocus()
                val date = LocalDate.of(year.value, seasons[season.selectedItemPosition].firstMonth, 1)
                val chosenFormat = formats[format.selectedItemPosition]
                val chosenSort = sorts[sort.selectedItemPosition]
                navPrefs.edit().putInt("season_year", date.year).putInt("season_month", date.monthValue)
                    .putString("season_format", chosenFormat.name).putString("season_sort", chosenSort.name).apply()
                showSeason(MalSeasonSelection(date, chosenFormat, chosenSort))
                onSelection()
            }
            .setNeutralButton("Current season") { _, _ ->
                navPrefs.edit().remove("season_year").remove("season_month").remove("season_format")
                    .remove("season_sort").apply()
                showSeason(MalSeasonSelection(today))
                onSelection()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun showSeasonResults() {
        val selection = seasonSelection
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        val status = TextView(this).apply { setTextColor(palette.text) }
        val more = Button(this).apply { text = "Load more"; isAllCaps = false }
        body.addView(rows)
        body.addView(status)
        body.addView(more)
        val dialog = AlertDialog.Builder(this).setTitle(seasonLabel().removeSuffix(" ▾"))
            .setView(ScrollView(this).apply { addView(body) })
            .setNeutralButton("Filters") { _, _ -> showSeasonPicker { showSeasonResults() } }
            .setNegativeButton("Close", null).create()
        val seen = mutableSetOf<Long>()
        var offset = 0
        fun loadPage() {
            more.isEnabled = false
            status.text = "Loading seasonal anime…"
            homeFeedWorkers.execute {
                val result = runCatching { MalCatalog.seasonalPage(selection, clientId, offset) }
                runOnUiThread {
                    if (!dialog.isShowing || isDestroyed || selection != seasonSelection) return@runOnUiThread
                    result.onSuccess { page ->
                        page.anime.filter { seen.add(it.id) }.forEach { anime ->
                            rows.addView(button(anime.title + anime.searchCaption.takeIf(String::isNotBlank)
                                .orEmpty().let { if (it.isEmpty()) "" else "\n$it" }) {
                                startActivity(Intent(this, AnimeDetailActivity::class.java)
                                    .putExtra("mal_id", anime.id)
                                    .putExtra("anime_title", anime.title)
                                    .putExtra(AnimeDetailActivity.EXTRA_POSTER_URL, anime.posterUrl)
                                    .putExtra(AnimeDetailActivity.EXTRA_UPCOMING, anime.upcoming))
                            })
                        }
                        val next = page.nextOffset
                        status.text = when {
                            seen.isNotEmpty() -> ""
                            next != null -> "No matching titles on this page."
                            else -> "No matching seasonal anime."
                        }
                        more.visibility = if (next == null) View.GONE else View.VISIBLE
                        if (next != null) offset = next
                        more.text = "Load more"
                        more.isEnabled = next != null
                    }.onFailure {
                        status.text = MalCatalog.userMessage(it)
                        more.text = "Retry"
                        more.isEnabled = true
                    }
                }
            }
        }
        more.setOnClickListener { loadPage() }
        dialog.show()
        if (clientId.isBlank()) {
            status.text = "MAL catalog unavailable in this build."
            more.visibility = View.GONE
        } else loadPage()
    }

    private fun showSeason(selection: MalSeasonSelection) {
        seasonSelection = selection
        seasonButton.text = seasonLabel()
        (railViews[MalRail.THIS_SEASON]?.parent as? HorizontalScrollView)?.scrollTo(0, 0)
        loadRail(MalRail.THIS_SEASON)
    }

    private fun loadRail(rail: MalRail, refresh: Boolean = false) {
        if (rail !in railViews) return
        if (rail == MalRail.AIRING) airingLoadAt = android.os.SystemClock.elapsedRealtime()
        val selection = seasonSelection
        val ticket = (railTickets[rail] ?: 0) + 1
        railTickets[rail] = ticket
        val cached = MalCatalog.cachedRail(rail, selection).orEmpty()
        val status = if (cached.isNotEmpty()) null else if (clientId.isBlank()) "No cached anime."
            else "Loading…"
        setHomeShelf(rail, HomeShelf(cached, status))
        // Unconfigured builds may still show their previously cached real MAL titles.
        if (clientId.isBlank()) return
        homeFeedWorkers.execute {
            if (isDestroyed) return@execute
            val result = runCatching { MalCatalog.homeFeed(rail, clientId, allowCache = !refresh, selection = selection) }
            runOnUiThread {
                if (isDestroyed || railTickets[rail] != ticket) return@runOnUiThread
                result.onSuccess { titles ->
                    setHomeShelf(rail, HomeShelf(titles, "No titles available".takeIf { titles.isEmpty() }))
                    Thread { titles.forEach { library.rememberAnime(it.id, it.title, it.posterUrl) } }.start()
                }.onFailure { failure ->
                    val message = if (cached.isEmpty()) MalCatalog.userMessage(failure) else "Showing cached anime"
                    setHomeShelf(rail, HomeShelf(cached, message, canRetry = true))
                }
            }
        }
    }

    private fun setHomeShelf(rail: MalRail, state: HomeShelf) {
        if (homeShelves[rail] == state) return
        homeShelves[rail] = state
        if (guestAvatarPoster == null && !watchlist.connected()) refreshHomeAvatar(false, null)
        renderHomeShelf(rail)
        showFeatured(rail, state.titles)
    }

    private fun renderHomeShelf(rail: MalRail) {
        if (rail !in homeCategory.shelves) return
        val section = railSections.getValue(rail)
        val row = railViews.getValue(rail)
        val state = homeShelves[rail]
        val titles = state?.titles.orEmpty().filter { homeCategory.matches(rail, it) }
        val primary = rail == homeCategory.shelves.first()
        val visible = primary || state == null || state.titles.isEmpty() || titles.isNotEmpty()
        section.visibility = if (visible) View.VISIBLE else View.GONE
        row.removeAllViews()
        if (!visible || state == null) return
        if (titles.isEmpty()) row.addView(label(state.message ?: "No matching anime in this shelf.", 13))
        else showAdaptivePosters(row, titles, rail)
        if (state.canRetry) row.addView(button("Retry ${rail.title}") { loadRail(rail, refresh = true) })
    }

    private fun loadCatalog(term: String, append: Boolean = false) {
        if (term.isBlank()) return
        val requestedOffset = if (append) nextSearchOffset ?: return else 0
        val ticket = ++catalogGeneration
        currentSearch = term
        if (!append) {
            nextSearchOffset = null
            shownSearchMalIds.clear()
            catalogStatus.visibility = View.GONE
            catalogRail.removeAllViews()
            if (clientId.isBlank()) {
                showCachedCatalog(term, "Live MyAnimeList search is unavailable in this build.")
                return
            }
        } else if (catalogRail.childCount > 0) {
            // Replace the previous "Load more" control with a loading state.
            catalogRail.removeViewAt(catalogRail.childCount - 1)
        }
        catalogRail.addView(label("Loading anime…", 13))
        Thread {
            val response = runCatching { MalCatalog.searchPage(term, clientId, requestedOffset) }
            runOnUiThread {
                if (isDestroyed || ticket != catalogGeneration || currentSearch != term) return@runOnUiThread
                if (!append) catalogRail.removeAllViews()
                else if (catalogRail.childCount > 0)
                    catalogRail.removeViewAt(catalogRail.childCount - 1)
                response.onSuccess { page ->
                    nextSearchOffset = page.nextOffset
                    if (requestedOffset == 0 && page.anime.isEmpty())
                        catalogRail.addView(label("No matching anime", 14))
                    // Search pagination must append results without clearing earlier pages.
                    val fresh = page.anime.filter { shownSearchMalIds.add(it.id) }
                    fresh.forEach { addPosterCard(catalogRail, it) }
                    Thread { fresh.forEach { library.rememberAnime(it.id, it.title, it.posterUrl) } }.start()
                    if (page.nextOffset != null) catalogRail.addView(button("Load more") {
                        loadCatalog(term, append = true)
                    })
                }.onFailure { failure ->
                    if (requestedOffset == 0) {
                        showCachedCatalog(term, MalCatalog.userMessage(failure))
                        catalogRail.addView(button("Retry search") { loadCatalog(term) })
                    } else {
                        catalogRail.addView(LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(label(MalCatalog.userMessage(failure), 13))
                            addView(button("Retry next page") { loadCatalog(term, append = true) })
                        })
                    }
                }
            }
        }.start()
    }

    private fun showCachedCatalog(term: String, status: String) {
        val cached = library.cachedTitles(term)
        catalogStatus.visibility = View.VISIBLE
        if (cached.isEmpty()) {
            catalogStatus.text = "$status No cached anime matches this title."
        } else {
            catalogStatus.text = "Previously viewed titles · may be outdated"
            cached.forEach { item ->
                addPosterCard(catalogRail, MalAnime(item.malId, item.title, item.posterUrl, 0, 0.0))
            }
        }
    }

    /** Real source search, completely independent of MAL Client ID and OAuth. */
    private fun searchNyaa(term: String) {
        val title = term.trim().take(160)
        val ticket = ++searchGeneration
        if (title.length < 2) {
            releases.removeAllViews()
            releases.addView(label("Enter at least two characters to search releases.", 14))
            return
        }
        releases.removeAllViews()
        releases.addView(label("Searching Nyaa sources for this title…", 14))
        Thread {
            val result = runCatching {
                NyaaNetworkSettings(this).search(DirectNyaaSearch(title, allowPartialTitle = true)) {
                    ticket != searchGeneration || isDestroyed
                }
            }
            runOnUiThread {
                if (isDestroyed || ticket != searchGeneration) return@runOnUiThread
                releases.removeAllViews()
                result.onSuccess { report ->
                    val candidates = report.matches.filter { it.relevance != TitleRelevance.UNRELATED }.take(40)
                    val message = when (report.state) {
                        NyaaSearchState.MATCHES, NyaaSearchState.RELAY_MATCHES,
                        NyaaSearchState.SHARED_RELAY_MATCHES, NyaaSearchState.SNAPSHOT_MATCHES,
                        NyaaSearchState.SAVED_FEED -> null
                        NyaaSearchState.NO_RELEVANT ->
                            "Releases found, but none clearly match this title. Try another title."
                        NyaaSearchState.EMPTY -> "No releases returned. Try another spelling."
                        NyaaSearchState.PARTIAL_FAILURE ->
                            "Partial results · " + (report.failure?.userMessage() ?: "Source lookup interrupted.")
                        NyaaSearchState.PROVIDER_FAILURE ->
                            report.failure?.userMessage() ?: "Source provider unavailable."
                        NyaaSearchState.CANCELLED -> "Source search cancelled."
                    }
                    message?.let { releases.addView(label(it, 13)) }
                    releases.addNyaaResultList(candidates.size) { index ->
                        val matched = candidates[index]
                        addNyaaRelease(matched.release, matched.relevance, ticket)
                    }
                    if (candidates.isEmpty()) {
                        releases.addView(button("Retry source search") { searchNyaa(title) })
                    }
                }.onFailure {
                    releases.addView(label("Unable to search sources. Check the title and retry.", 14))
                    releases.addView(button("Retry source search") { searchNyaa(title) })
                }
            }
        }.start()
    }

    private fun LinearLayout.addNyaaRelease(release: NyaaRelease, relevance: TitleRelevance?, ticket: Int) {
        val handoff = NyaaSourceSelection.prepare(release) ?: return
        addNyaaResultRow(release, relevance) {
            // No MAL ID, episode identity or file index may be inferred from RSS.
            confirmTorrent(PlaybackRequest(
                title = handoff.releaseTitle,
                magnet = handoff.magnet,
                metadataUrl = handoff.metadataUrl.orEmpty(),
                malId = -1L,
                episodeKey = "",
                fileIndex = -1,
            )) { ticket == searchGeneration }
        }
    }

    private fun showSourcePicker() {
        AlertDialog.Builder(this)
            .setTitle("Open a source you have")
            .setItems(arrayOf("Paste a magnet link", "Choose a .torrent file",
                "Import a saved Nyaa RSS file", "Browse saved Nyaa feed")) { _, index ->
                when (index) {
                    0 -> openMagnet()
                    1 -> pickFile(false)
                    2 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }, 104)
                    3 -> showSavedNyaaFeed(null)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSavedNyaaFeed(uri: Uri?) {
        setSearchToolsExpanded(true)
        val title = if (uri == null) query.text.toString().trim().take(160) else ""
        val ticket = ++searchGeneration
        releases.removeAllViews()
        releases.addView(label("Reading saved Nyaa feed…", 14))
        Thread {
            val store = NyaaSavedFeed(this)
            val result = runCatching {
                val entries = if (uri == null) store.load()
                    else requireNotNull(contentResolver.openInputStream(uri)).use(store::saveFrom)
                val matches = if (title.isBlank()) entries.distinctBy { it.infoHash }.map { it to null }
                    else DirectNyaaDiscovery.rank(DirectNyaaSearch(title, allowPartialTitle = true), entries)
                        .filter { it.relevance != TitleRelevance.UNRELATED }.map { it.release to it.relevance }
                entries.isNotEmpty() to matches
            }
            runOnUiThread {
                if (isDestroyed || ticket != searchGeneration) return@runOnUiThread
                releases.removeAllViews()
                result.onSuccess { (hasSavedFeed, matches) ->
                    if (!hasSavedFeed) {
                        releases.addView(label("Import a saved Nyaa RSS file to browse it here.", 14))
                    } else if (matches.isEmpty()) {
                        releases.addView(label("No saved releases match this title. Clear the title to browse the full feed.", 14))
                    } else {
                        releases.addNyaaResultList(matches.size) { index ->
                            val (release, relevance) = matches[index]
                            addNyaaRelease(release, relevance, ticket)
                        }
                    }
                }.onFailure {
                    releases.addView(label("Unable to import this Nyaa RSS file. Choose a valid XML feed up to 2 MB.", 14))
                }
            }
        }.start()
    }

    private fun openMagnet() {
        val value = input("magnet:?xt=urn:btih:…").apply { setTextColor(Color.BLACK) }
        AlertDialog.Builder(this).setTitle("Open torrent").setView(value)
            .setPositiveButton("Open") { _, _ ->
                val source = value.text.toString().trim()
                if (runCatching { PlaybackPolicy.magnetHash(source) }.isSuccess) {
                    confirmTorrent(PlaybackRequest("Torrent episode", magnet = source))
                } else showMessage("Enter a v1 magnet link with a 40-character info hash.")
            }.setNegativeButton("Cancel", null).show()
    }

    private fun confirmTorrent(request: PlaybackRequest, isCurrent: () -> Boolean = { true }) {
        if (!isCurrent() || isFinishing || isDestroyed) return
        if (preferences.getBoolean("torrent_notice_seen", false)) { play(request); return }
        AlertDialog.Builder(this).setTitle("Peer-to-peer playback")
            .setMessage("Torrent peers can see your network address. SNAP downloads the selected video to this phone and uploads pieces while this player is open. Mobile data and storage may be used. Transfers stop when you leave the player. Use content you may access and share.")
            .setPositiveButton("Continue") { _, _ ->
                if (!isCurrent() || isFinishing || isDestroyed) return@setPositiveButton
                preferences.edit().putBoolean("torrent_notice_seen", true).apply()
                play(request)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun play(
        request: PlaybackRequest, explicitReplay: Boolean = false, resumeConfirmedFile: Boolean = false,
    ) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra("request", request.json())
            .putExtra("explicit_replay", explicitReplay)
            .putExtra(PlayerActivity.EXTRA_RESUME_CONFIRMED_FILE, resumeConfirmedFile || explicitReplay))
    }

    private fun pickFile(video: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (video) "video/*" else "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, if (video) 101 else 102)
    }

    @Deprecated("Framework result API retained for the dependency-light prototype")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == 104) {
            showSavedNyaaFeed(uri)
            return
        }
        if (requestCode == 201 || requestCode == 202) {
            Thread {
                val outcome = runCatching {
                    if (requestCode == 201) {
                        val bytes = LocalLibraryBackup.writeTo(this, uri)
                        "Exported " + bytes + " bytes to your chosen document."
                    } else {
                        val restored = LocalLibraryBackup.restoreFrom(this, uri)
                        "Imported " + restored.addedRows + " new records; retained " +
                            restored.skippedRows + " existing/deleted records."
                    }
                }
                runOnUiThread {
                    if (!isDestroyed) {
                        refreshLibrary()
                        showMessage(outcome.getOrElse { "Recovery failed: " +
                            (it.message ?: "invalid or inaccessible file") })
                    }
                }
            }.start()
            return
        }
        if (requestCode == 103) {
            showMessage(
                if (CrashRecorder.exportNativeTrace(uri))
                    "Native trace exported to the file you selected. Review it before sharing."
                else "Native trace is unavailable or could not be exported.",
            )
            return
        }
        if (requestCode !in setOf(101, 102)) return
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (requestCode == 101) play(PlaybackRequest("Local video", localUri = uri.toString()))
        else confirmTorrent(PlaybackRequest("Imported torrent", torrentUri = uri.toString()))
    }

    private fun beginMalLogin() {
        if (clientId.isBlank()) {
            sessionLabel.text = "MyAnimeList sign-in unavailable until SNAP registers its application."
            showMessage("SNAP's MyAnimeList application registration is pending. " +
                "Guest browsing and torrents remain available; users do not need to enter a developer Client ID.")
            return
        }
        try {
            val url = malAccount.beginLogin()
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toString())))
            sessionLabel.text = "Waiting for MAL authorization…"
        } catch (_: Exception) { sessionLabel.text = "Unable to open MAL sign-in." }
    }

    private fun completeMalLogin(uri: Uri) {
        intent?.data = null // Do not replay the authorization code after Activity recreation.
        openMalAccount()
        val ticket = malAccount.version()
        sessionLabel.text = "Finishing MAL sign-in…"
        Thread {
            val result = runCatching { malAccount.completeLogin(URI(uri.toString())) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { completed ->
                    if (malAccount.isCurrent(completed)) {
                        refreshLibrary()
                        watchlist.refresh(force = true)
                    }
                }.onFailure {
                    if (malAccount.isCurrent(ticket)) sessionLabel.text = "MAL sign-in failed or expired. Please retry."
                }
            }
        }.start()
    }

    private fun previewMalImport() {
        val ticket = malAccount.version()
        if (!malAccount.connected()) return
        Thread {
            val preview = runCatching { MalListImporter.preview(malAccount.animeListForImport(ticket), library) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                refreshLibraryIdentity()
                if (libraryOverlay != LibraryOverlay.ACCOUNT || !malAccount.isCurrent(ticket)) return@runOnUiThread
                preview.onSuccess { items ->
                    AlertDialog.Builder(this)
                        .setTitle("Import into My List?")
                        .setMessage("Found ${items.missingCount} titles to add from ${items.examinedCount} entries. " +
                            "${items.alreadySaved} were already saved and ${items.removedLocally} were previously removed. " +
                            "Import adds titles to this device only." +
                            if (items.truncated) " This preview is limited to the first 10,000 entries." else "")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Import shown entries") { _, _ ->
                            Thread {
                                val added = items.candidates.count {
                                    malAccount.isCurrent(ticket) &&
                                        library.importAnimeIfNotRemoved(it.malId, it.title, it.posterUrl)
                                }
                                runOnUiThread {
                                    if (!isDestroyed && malAccount.isCurrent(ticket)) {
                                        refreshLibrary()
                                        showMessage("Added $added titles to My List.")
                                    }
                                }
                            }.start()
                        }.show()
                }.onFailure { showMessage("Could not read your MyAnimeList entries.") }
            }
        }.start()
    }

    private fun exportNativeCrash() {
        if (!CrashRecorder.nativeTraceAvailable()) {
            showMessage(
                "No native tombstone has been retained. On Android 12+ it may appear after " +
                    "restarting SNAP following a native crash; otherwise adb logcat may be needed.",
            )
            return
        }
        AlertDialog.Builder(this).setTitle("Export private native crash trace")
            .setMessage(
                "A native tombstone is a binary diagnostic file that may include local paths " +
                    "or memory fragments. SNAP will not upload it. Export only if you want " +
                    "to review or manually share it for debugging.",
            )
            .setPositiveButton("Choose destination") { _, _ ->
                val save = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/octet-stream"
                    putExtra(Intent.EXTRA_TITLE, "SNAP-native-crash.pb")
                }
                startActivityForResult(save, 103)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCrashDiagnostics() {
        val evidence = CrashRecorder.report()
        AlertDialog.Builder(this)
            .setTitle("Local crash report")
            .setMessage(evidence)
            .setPositiveButton("Copy report") { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("SNAP crash report", evidence))
                showMessage("Report copied. Review its contents before sharing it.")
            }
            .setNeutralButton("Clear crash flag") { _, _ ->
                CrashRecorder.acknowledge()
                crashStatus.text = "Crash flag cleared; recent local playback events remain available."
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showMessage(message: String) = AlertDialog.Builder(this).setMessage(message)
        .setPositiveButton("OK", null).show()
    private fun label(value: String, size: Int) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(Color.WHITE); setPadding(0, dp(10), 0, dp(8))
    }
    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        minHeight = dp(48)
        setTextColor(Color.WHITE)
        textSize = 14f
        background = roundedSurface(palette.control, 10)
        setOnClickListener { action() }
    }
    private fun input(value: String) = EditText(this).apply {
        hint = value
        setSingleLine(true)
        minHeight = dp(52)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = roundedSurface(palette.control, 10)
        setTextColor(Color.WHITE)
        setHintTextColor(browseMuted)
    }
    private fun surfaceIcon(icon: Int, description: String, action: (() -> Unit)? = null) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = description
        setColorFilter(Color.WHITE)
        val selectable = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, selectable, true)
        setBackgroundResource(selectable.resourceId)
        if (action != null) setOnClickListener { action() }
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}
