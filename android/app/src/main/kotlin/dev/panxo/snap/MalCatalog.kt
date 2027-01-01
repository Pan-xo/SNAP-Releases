package dev.panxo.snap

import android.graphics.BitmapFactory
import android.widget.ImageView
import dev.panxo.snap.core.MalCatalogPolicy
import dev.panxo.snap.core.MalPosterPolicy
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.ConnectException
import java.util.concurrent.Executors
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneId
import java.util.LinkedHashMap
import java.util.Locale
import android.graphics.Bitmap
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject

internal data class MalAnime(
    val id: Long, val title: String, val posterUrl: String?, val episodes: Int, val score: Double,
    val upcoming: Boolean = false,
    val startDate: String = "",
    val mediaType: String = "",
) {
    val formatLabel: String? get() = when (mediaType) {
        "tv" -> "Series"
        "movie" -> "Movie"
        "ona" -> "Web anime"
        "ova" -> "OVA"
        "special", "tv_special" -> "Special"
        else -> null
    }

    val searchCaption: String get() = listOfNotNull(
        formatLabel, startDate.substringBefore('-').toIntOrNull()?.takeIf { it in 1000..9999 },
    ).joinToString(" · ")
}

internal enum class MalSeason(val label: String, val firstMonth: Int) {
    WINTER("Winter", 1), SPRING("Spring", 4), SUMMER("Summer", 7), FALL("Fall", 10);

    companion object {
        fun of(date: LocalDate): MalSeason = values()[(date.monthValue - 1) / 3]
        fun today(): LocalDate = LocalDate.now(ZoneId.of("Asia/Tokyo"))
    }
}

internal enum class MalSeasonFormat(val label: String, private vararg val mediaTypes: String) {
    ALL("All formats"), TV("TV Series", "tv"), MOVIES("Movies", "movie"),
    OVA("OVAs", "ova"), ONA("Web Anime (ONA)", "ona"),
    SPECIALS("Specials", "special", "tv_special"), MUSIC("Music", "music"),
    PROMOS("Promotional Videos", "pv"), COMMERCIALS("Commercials", "cm");

    fun includes(mediaType: String): Boolean = this == ALL || mediaType in mediaTypes
}

internal data class MalSeasonSelection(
    val date: LocalDate = MalSeason.today(),
    val format: MalSeasonFormat = MalSeasonFormat.ALL,
    val sort: MalSeasonSort = MalSeasonSort.SCORE,
)

internal enum class MalSeasonSort(val label: String, val wireName: String) {
    SCORE("Highest rated", "anime_score"),
    MEMBERS("Most tracked", "anime_num_list_users"),
}

internal data class MalAnimeDetails(
    val id: Long,
    val title: String,
    val synopsis: String,
    val posterUrl: String?,
    val episodes: Int,
    val score: Double,
    val alternateTitles: List<String>,
    val mediaType: String,
    val status: String,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val rank: Int = 0,
    val extra: MalAnimeExtra = MalAnimeExtra(),
)

internal data class MalAnimeLink(
    val id: Long, val title: String, val posterUrl: String?, val caption: String,
    val relation: String = "",
)

internal data class MalAnimeExtra(
    val startDate: String = "",
    val endDate: String = "",
    val source: String = "",
    val ageRating: String = "",
    val durationSeconds: Int = 0,
    val popularity: Int = 0,
    val ratings: Int = 0,
    val members: Int = 0,
    val background: String = "",
    val broadcastDay: String = "",
    val broadcastTime: String = "",
    val listTotals: Map<String, Int> = emptyMap(),
    val pictures: List<String> = emptyList(),
    val related: List<MalAnimeLink> = emptyList(),
    val similar: List<MalAnimeLink> = emptyList(),
) {
    fun toJson() = JSONObject().put("start_date", startDate).put("end_date", endDate)
        .put("source", source).put("rating", ageRating).put("average_episode_duration", durationSeconds)
        .put("popularity", popularity).put("num_scoring_users", ratings).put("num_list_users", members)
        .put("background", background)
        .put("broadcast", JSONObject().put("day_of_the_week", broadcastDay).put("start_time", broadcastTime))
        .put("statistics", JSONObject().put("status", JSONObject(listTotals)))
        .put("pictures", JSONArray(pictures.map { JSONObject().put("large", it) }))
        .put("related_anime", linksJson(related)).put("recommendations", linksJson(similar))

    private fun linksJson(links: List<MalAnimeLink>) = JSONArray(links.map { link ->
        JSONObject().put("node", JSONObject().put("id", link.id).put("title", link.title)
            .put("main_picture", JSONObject().put("medium", link.posterUrl)))
            .put("relation_type_formatted", link.caption).put("relation_type", link.relation)
    })

    companion object {
        fun fromJson(json: JSONObject, animeId: Long): MalAnimeExtra {
            fun links(key: String, ranked: Boolean): List<MalAnimeLink> {
                val rows = json.optJSONArray(key) ?: return emptyList()
                val entries = (0 until minOf(rows.length(), 100)).mapNotNull(rows::optJSONObject)
                val ordered = if (ranked) entries.sortedByDescending { it.optInt("num_recommendations") } else entries
                return ordered.mapNotNull { entry ->
                    val node = entry.optJSONObject("node") ?: return@mapNotNull null
                    val id = node.optLong("id")
                    val title = node.optString("title").trim().take(200)
                    if (id <= 0 || id == animeId || title.isBlank()) return@mapNotNull null
                    val picture = node.optJSONObject("main_picture")
                    MalAnimeLink(
                        id, title, picture?.optString("medium")?.takeIf(MalCatalog::validPoster)
                            ?: picture?.optString("large")?.takeIf(MalCatalog::validPoster),
                        entry.optString("relation_type_formatted").trim().take(60),
                        entry.optString("relation_type").trim().take(60),
                    )
                }.distinctBy { if (ranked) it.id to "" else it.id to it.relation }
                    .let { if (ranked) it.take(24) else it }
            }
            val broadcast = json.optJSONObject("broadcast")
            val totals = json.optJSONObject("statistics")?.optJSONObject("status")
            val images = json.optJSONArray("pictures")
            return MalAnimeExtra(
                startDate = json.optString("start_date").take(10),
                endDate = json.optString("end_date").take(10),
                source = json.optString("source").take(48),
                ageRating = json.optString("rating").take(16),
                durationSeconds = json.optInt("average_episode_duration").coerceAtLeast(0),
                popularity = json.optInt("popularity").coerceAtLeast(0),
                ratings = json.optInt("num_scoring_users").coerceAtLeast(0),
                members = json.optInt("num_list_users").coerceAtLeast(0),
                background = json.optString("background").trim().take(2500),
                broadcastDay = broadcast?.optString("day_of_the_week").orEmpty().take(12),
                broadcastTime = broadcast?.optString("start_time").orEmpty().take(8),
                listTotals = listOf("watching", "completed", "on_hold", "dropped", "plan_to_watch")
                    .mapNotNull { key -> totals?.optInt(key, -1)?.takeIf { it >= 0 }?.let { key to it } }.toMap(),
                pictures = if (images == null) emptyList() else (0 until minOf(images.length(), 18))
                    .mapNotNull { index ->
                        val picture = images.optJSONObject(index)
                        picture?.optString("large")?.takeIf(MalCatalog::validPoster)
                            ?: picture?.optString("medium")?.takeIf(MalCatalog::validPoster)
                    }.distinct(),
                related = links("related_anime", ranked = false),
                similar = links("recommendations", ranked = true),
            )
        }
    }
}

/** Only MAL metadata. Never sends local playback records to MAL or SNAP. */
internal class MalApiException(val status: Int) : IOException(MalCatalogPolicy.message(status))

internal enum class MalRail(val title: String, private val rankingType: String? = null) {
    AIRING("Airing Now", "airing"),
    THIS_SEASON("Seasonal Anime"),
    POPULAR("Popular", "bypopularity"),
    TOP_RATED("Top Rated", "all"),
    UPCOMING("Upcoming", "upcoming"),
    TOP_TV("Top TV Series", "tv"),
    TOP_MOVIES("Top Movies", "movie"),
    TOP_OVAS("Top OVAs", "ova"),
    TOP_SPECIALS("Top Specials", "special"),
    MOST_FAVORITED("Most Favorited", "favorite");

    fun path(date: LocalDate = MalSeason.today(), sort: MalSeasonSort = MalSeasonSort.SCORE): String {
        rankingType?.let { return "anime/ranking?ranking_type=$it" }
        val season = MalSeason.of(date).name.lowercase(Locale.ROOT)
        return "anime/season/${date.year}/$season?sort=${sort.wireName}"
    }

    fun cacheKey(selection: MalSeasonSelection): String {
        val path = path(selection.date, selection.sort)
        return if (this == THIS_SEASON && selection.format != MalSeasonFormat.ALL) {
            "$path#${selection.format.name}"
        } else path
    }
}

internal data class MalPage(val anime: List<MalAnime>, val nextOffset: Int?)
internal data class MalPublicListPage(val items: List<MalPublicListItem>, val hasNext: Boolean)
internal data class MalPublicListItem(val anime: MalAnime, val status: String, val score: Int, val watched: Int)

internal data class MalMetadataSnapshot(
    val malId: Long,
    val details: MalAnimeDetails?,
    val staleOrOffline: Boolean,
    val message: String?,
)
internal enum class MalPosterState { MEMORY, DISK, NETWORK, PLACEHOLDER }

internal object MalCatalog {
    @Volatile private var disk: MalCatalogOfflineCache? = null
    @Volatile private var postersOnDisk: MalPosterDiskCache? = null
    private val posterWorkers = Executors.newFixedThreadPool(3) { work ->
        Thread(work, "snap-mal-artwork").apply { isDaemon = true }
    }
    // A newly linked account should not wait behind all the posters on Home.
    private val avatarWorker = Executors.newSingleThreadExecutor { work ->
        Thread(work, "snap-mal-avatar").apply { isDaemon = true }
    }
    private val featuredPosterWorker = Executors.newSingleThreadExecutor { work ->
        Thread(work, "snap-featured-artwork").apply { isDaemon = true }
    }
    private val artworkLock = Any()
    private val pendingArtwork = mutableMapOf<String, MutableList<(Bitmap?, MalPosterState) -> Unit>>()

    fun attachCache(context: android.content.Context) {
        disk = MalCatalogOfflineCache(context)
        postersOnDisk = MalPosterDiskCache.from(context)
    }

    /** Safe UI message, never echo transport URLs or account credentials. */
    fun userMessage(problem: Throwable): String = when (problem) {
        is MalApiException -> problem.message ?: "MAL refused the request. Retry."
        is SocketTimeoutException -> "MyAnimeList timed out. Check connectivity and retry."
        is UnknownHostException, is ConnectException ->
            "You appear offline. Cached anime remain available."
        else -> "Unable to load MyAnimeList. Retry or use cached anime."
    }

    /** Read-only, locally cached metadata for D08 Library and Continue Watching. */
    fun cachedAnime(malId: Long): MalAnime? =
        cachedDetails(malId)?.let {
            MalAnime(it.id, it.title, it.posterUrl, it.episodes, it.score,
                it.status == "not_yet_aired", mediaType = it.mediaType)
        }

    /** Blocking call: D08 must invoke off the main thread. Never changes local history. */
    fun resolveMetadata(
        malId: Long, clientId: String, forceRefresh: Boolean = false,
    ): MalMetadataSnapshot {
        require(malId > 0L)
        if (clientId.isBlank()) return MalMetadataSnapshot(
            malId, cachedDetails(malId), true,
            "SNAP's MAL catalog is unconfigured. Cached metadata may be stale.")
        if (!forceRefresh) cachedDetails(malId)?.let {
            return MalMetadataSnapshot(malId, it, true, "Cached metadata; may be outdated.")
        }
        return runCatching { details(malId, clientId, allowCache = false) }.fold(
            onSuccess = { MalMetadataSnapshot(malId, it, false, null) },
            onFailure = { problem ->
                MalMetadataSnapshot(malId, cachedDetails(malId), true, userMessage(problem))
            },
        )
    }

    /** Bounded metadata backfill. Caller alone decides whether to update displayed titles. */
    fun backfillSavedAnime(
        malIds: Collection<Long>, clientId: String, maxItems: Int = 24,
    ): List<MalMetadataSnapshot> {
        require(maxItems in 1..48)
        return malIds.asSequence().filter { it > 0L }.distinct().take(maxItems)
            .map { resolveMetadata(it, clientId) }.toList()
    }
    private const val CACHE_TTL_MS = 60 * 60 * 1000L
    private val detailsCache = object : LinkedHashMap<Long, Pair<Long, MalAnimeDetails>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<Long, MalAnimeDetails>>?) =
            size > 50
    }
    private data class CachedRail(val fetchedAt: Long, val titles: List<MalAnime>)
    private val railCache = object : LinkedHashMap<String, CachedRail>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRail>?) = size > 24
    }
    private val posterCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    @Synchronized fun cachedDetails(id: Long): MalAnimeDetails? =
        detailsCache[id]?.second ?: disk?.details(id)
    @Synchronized fun cachedRail(rail: MalRail, selection: MalSeasonSelection = MalSeasonSelection()): List<MalAnime>? {
        val key = rail.cacheKey(selection)
        return railCache[key]?.titles ?: disk?.rail(rail, key)
    }
    @Synchronized private fun freshDetails(id: Long): MalAnimeDetails? =
        detailsCache[id]?.takeIf { System.currentTimeMillis() - it.first <= CACHE_TTL_MS }?.second
    @Synchronized private fun saveDetails(value: MalAnimeDetails) {
        detailsCache[value.id] = System.currentTimeMillis() to value
        disk?.saveDetails(value)
    }

    internal fun parseAnimePage(root: JSONObject, offset: Int, format: MalSeasonFormat = MalSeasonFormat.ALL): MalPage {
        val data = root.getJSONArray("data")
        val seen = mutableSetOf<Long>()
        val anime = (0 until data.length()).mapNotNull { i ->
            val node = data.getJSONObject(i).getJSONObject("node")
            val id = node.optLong("id")
            if (id <= 0 || !format.includes(node.optString("media_type")) || !seen.add(id)) null else MalAnime(
                id = id, title = node.optString("title"),
                posterUrl = node.optJSONObject("main_picture")?.optString("large")?.takeIf(::validPoster)
                    ?: node.optJSONObject("main_picture")?.optString("medium")?.takeIf(::validPoster),
                episodes = node.optInt("num_episodes"), score = node.optDouble("mean", 0.0),
                upcoming = node.optString("status") == "not_yet_aired",
                startDate = node.optString("start_date"),
                mediaType = node.optString("media_type"),
            )
        }
        val next = MalCatalogPolicy.nextOffset(offset, data.length(),
            root.optJSONObject("paging")?.optString("next")?.isNotBlank() == true)
        return MalPage(anime, next)
    }

    fun recommendations(animeId: Long, clientId: String): List<MalAnime> {
        require(animeId > 0 && clientId.isNotBlank())
        val connection = URL(
            "https://api.myanimelist.net/v2/anime/$animeId?fields=recommendations",
        ).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 9000
            connection.readTimeout = 9000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (connection.responseCode != 200) throw MalApiException(connection.responseCode)
            val response = JSONObject(String(connection.inputStream.use { readBounded(it, 650_000) }, Charsets.UTF_8))
            val entries = response.optJSONArray("recommendations") ?: return emptyList()
            val ranked = (0 until entries.length()).mapNotNull(entries::optJSONObject)
                .filter { it.optJSONObject("node") != null }
                .sortedByDescending { it.optInt("num_recommendations") }
            parseAnimePage(JSONObject().put("data", org.json.JSONArray(ranked)), 0).anime
        } finally {
            connection.disconnect()
        }
    }

    /** Official MAL ranking and seasonal feeds for guest Home discovery. */
    fun homeFeed(
        rail: MalRail, clientId: String, allowCache: Boolean = true,
        selection: MalSeasonSelection = MalSeasonSelection(),
    ): List<MalAnime> {
        require(clientId.isNotBlank())
        val path = rail.path(selection.date, selection.sort)
        val key = rail.cacheKey(selection)
        val format = if (rail == MalRail.THIS_SEASON) selection.format else MalSeasonFormat.ALL
        val limit = when {
            rail == MalRail.AIRING -> 100
            format != MalSeasonFormat.ALL -> 500
            else -> 24
        }
        val now = System.currentTimeMillis()
        if (allowCache) synchronized(this) {
            railCache[key]?.takeIf { now - it.fetchedAt <= CACHE_TTL_MS }
                ?.let { return it.titles }
        }
        val conn = URL(
            "https://api.myanimelist.net/v2/$path" +
                "&limit=$limit&fields=id,title,main_picture,num_episodes,mean,status,media_type,start_date",
        ).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 9000; conn.readTimeout = 9000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (conn.responseCode != 200) throw MalApiException(conn.responseCode)
            val titles = parseAnimePage(JSONObject(String(
                conn.inputStream.use { readBounded(it, 800_000) }, Charsets.UTF_8)), 0, format).anime
            val result = (if (rail == MalRail.AIRING) titles.sortedByDescending { it.startDate } else titles).take(24)
            synchronized(this) {
                railCache[key] = CachedRail(now, result)
                disk?.saveRail(rail, result, key)
            }
            result
        } finally { conn.disconnect() }
    }

    fun seasonalPage(selection: MalSeasonSelection, clientId: String, offset: Int): MalPage =
        titlePage(MalRail.THIS_SEASON.path(selection.date, selection.sort), clientId, offset, selection.format)

    fun searchPage(query: String, clientId: String, offset: Int = 0): MalPage {
        require(query.isNotBlank() && query.length <= 100 && clientId.isNotBlank())
        return titlePage("anime?q=" + URLEncoder.encode(query, "UTF-8"), clientId, offset)
    }

    private fun titlePage(path: String, clientId: String, offset: Int,
                          format: MalSeasonFormat = MalSeasonFormat.ALL): MalPage {
        require(clientId.isNotBlank())
        require(offset in 0..9999)
        val conn = URL("https://api.myanimelist.net/v2/$path" +
            "&limit=24&offset=$offset&fields=id,title,main_picture,num_episodes,mean,status,media_type,start_date"
        ).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 9000; conn.readTimeout = 9000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (conn.responseCode != 200) throw MalApiException(conn.responseCode)
            parseAnimePage(JSONObject(String(
                conn.inputStream.use { readBounded(it, 800_000) }, Charsets.UTF_8)), offset, format)
        } finally { conn.disconnect() }
    }

    fun search(query: String, clientId: String): List<MalAnime> = searchPage(query, clientId).anime

    fun publicAnimeList(
        name: String, clientId: String, status: dev.panxo.snap.core.WatchStatus?, sort: String, offset: Int,
    ): MalPublicListPage {
        require(validMalProfileName(name) && clientId.isNotBlank() && offset in 0..9980)
        require(sort in setOf("list_score", "list_updated_at", "anime_title", "anime_start_date"))
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val prefix = "https://api.myanimelist.net/v2/users/$encoded/animelist"
        val filter = status?.let { "&status=${it.wire}" }.orEmpty()
        val connection = URL("$prefix?limit=20&offset=$offset&sort=$sort$filter" +
            "&fields=list_status,num_episodes,mean,media_type,status,start_date").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 9000
            connection.readTimeout = 9000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (connection.responseCode != 200) throw MalApiException(connection.responseCode)
            val root = JSONObject(String(connection.inputStream.use { readBounded(it, 300_000) }, Charsets.UTF_8))
            val parsed = parseAnimePage(root, offset)
            val data = root.getJSONArray("data")
            val states = (0 until data.length()).mapNotNull { index ->
                val entry = data.optJSONObject(index) ?: return@mapNotNull null
                val id = entry.optJSONObject("node")?.optLong("id") ?: return@mapNotNull null
                val state = entry.optJSONObject("list_status") ?: return@mapNotNull null
                id to state
            }.toMap()
            MalPublicListPage(parsed.anime.map { anime ->
                val state = states[anime.id]
                MalPublicListItem(anime, state?.optString("status").orEmpty(),
                    (state?.optInt("score") ?: 0).coerceIn(0, 10),
                    (state?.optInt("num_episodes_watched") ?: 0).coerceAtLeast(0))
            }, parsed.nextOffset != null)
        } finally {
            connection.disconnect()
        }
    }

    /** Details are fetched only from MAL API. Torrents do not supply anime metadata. */
    fun details(animeId: Long, clientId: String, allowCache: Boolean = true): MalAnimeDetails {
        require(animeId > 0 && clientId.isNotBlank())
        if (allowCache) freshDetails(animeId)?.let { return it }
        val connection = URL(
            "https://api.myanimelist.net/v2/anime/$animeId" +
                "?fields=id,title,main_picture,alternative_titles,synopsis,num_episodes,mean,media_type,status," +
                "genres,studios,rank,start_date,end_date,source,rating,average_episode_duration,popularity," +
                "num_scoring_users,num_list_users,background,broadcast,statistics,pictures,related_anime,recommendations",
        ).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 9000
            connection.readTimeout = 9000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (connection.responseCode != 200) throw MalApiException(connection.responseCode)
            val obj = JSONObject(String(connection.inputStream.use { readBounded(it, 650_000) }, Charsets.UTF_8))
            val picture = obj.optJSONObject("main_picture")
            val alias = obj.optJSONObject("alternative_titles")
            val synonyms = alias?.optJSONArray("synonyms")
            val names = buildList {
                add(obj.getString("title"))
                alias?.optString("ja")?.takeIf { it.isNotBlank() }?.let { add(it) }
                alias?.optString("en")?.takeIf { it.isNotBlank() }?.let { add(it) }
                if (synonyms != null) for (i in 0 until minOf(synonyms.length(), 20)) {
                    synonyms.optString(i)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }.distinct()
            fun readNames(key: String): List<String> {
                val items = obj.optJSONArray(key) ?: return emptyList()
                return (0 until minOf(items.length(), 12)).mapNotNull { index ->
                    items.optJSONObject(index)?.optString("name")?.trim()?.take(80)?.takeIf(String::isNotEmpty)
                }.distinct()
            }
            val details = MalAnimeDetails(
                id = obj.getLong("id"),
                title = obj.getString("title"),
                synopsis = obj.optString("synopsis"),
                posterUrl = picture?.optString("large")?.takeIf(::validPoster)
                    ?: picture?.optString("medium")?.takeIf(::validPoster),
                episodes = obj.optInt("num_episodes"),
                score = obj.optDouble("mean", 0.0),
                alternateTitles = names,
                mediaType = obj.optString("media_type"),
                status = obj.optString("status"),
                genres = readNames("genres"),
                studios = readNames("studios"),
                rank = obj.optInt("rank").coerceAtLeast(0),
                extra = MalAnimeExtra.fromJson(obj, animeId),
            )
            require(details.id == animeId) { "MAL anime identity mismatch" }
            saveDetails(details)
            details
        } finally { connection.disconnect() }
    }

    internal fun validPoster(value: String): Boolean = MalPosterPolicy.accepts(value)
    /**
     * Always displays a local placeholder first. Restores validated MAL poster bytes
     * from disk on relaunch/offline; never relies on a cached URL being reachable.
     * Callers can reuse this on Home, Library and Continue Watching.
     */
    fun poster(
        url: String?, target: ImageView,
        onResult: ((MalPosterState) -> Unit)? = null,
    ) = showArtwork(url?.takeIf(::validPoster), target, R.drawable.ic_anime_placeholder, ::loadPosterPayload, onResult)

    fun profilePicture(url: String?, target: ImageView, onResult: (MalPosterState) -> Unit) =
        showArtwork(url?.takeIf(MalPosterPolicy::acceptsProfilePicture), target, null, ::loadProfilePicture, onResult, avatarWorker)

    fun featuredPoster(url: String?, target: ImageView) =
        showArtwork(url?.takeIf(::validPoster), target, R.drawable.ic_anime_placeholder,
            ::loadPosterPayload, null, featuredPosterWorker)

    fun preloadPoster(url: String?) {
        val poster = url?.takeIf(::validPoster) ?: return
        queueArtwork(poster, ::loadPosterPayload, posterWorkers)
    }

    fun guestPicture(url: String?, target: ImageView, onResult: (MalPosterState) -> Unit) =
        showArtwork(url?.takeIf(::validPoster), target, null, ::loadPosterPayload, onResult, avatarWorker)

    fun characterPicture(url: String?, target: ImageView, onResult: (MalPosterState) -> Unit) =
        showArtwork(url?.takeIf(MalPosterPolicy::acceptsCharacter), target, null,
            { loadPosterPayload(it, MalPosterPolicy::acceptsCharacter) }, onResult)

    private fun showArtwork(
        url: String?, target: ImageView, placeholder: Int?,
        load: (String) -> PosterPayload?, onResult: ((MalPosterState) -> Unit)?,
        worker: java.util.concurrent.Executor = posterWorkers,
    ) {
        target.tag = url
        if (placeholder == null) target.setImageDrawable(null) else target.setImageResource(placeholder)
        if (url == null) {
            onResult?.invoke(MalPosterState.PLACEHOLDER)
            return
        }
        posterCache.get(url)?.let { target.setImageBitmap(it)
            onResult?.invoke(MalPosterState.MEMORY)
            return
        }
        val weak = WeakReference(target)
        queueArtwork(url, load, worker) { image, state ->
            postPoster(weak, url, image, state, onResult)
        }
    }

    private fun queueArtwork(
        url: String, load: (String) -> PosterPayload?, worker: java.util.concurrent.Executor,
        complete: ((Bitmap?, MalPosterState) -> Unit)? = null,
    ) {
        synchronized(artworkLock) {
            val cached = posterCache.get(url)
            if (cached != null) {
                complete?.invoke(cached, MalPosterState.MEMORY)
                return
            }
            val existing = pendingArtwork[url]
            if (existing != null) {
                complete?.let { existing.add(it) }
                return
            }
            pendingArtwork[url] = listOfNotNull(complete).toMutableList()
        }
        worker.execute {
            val payload = runCatching { load(url) }.getOrNull()
            val callbacks = synchronized(artworkLock) {
                if (payload != null) posterCache.put(url, payload.image)
                pendingArtwork.remove(url).orEmpty()
            }
            val state = when {
                payload == null -> MalPosterState.PLACEHOLDER
                payload.fromDisk -> MalPosterState.DISK
                else -> MalPosterState.NETWORK
            }
            callbacks.forEach { it(payload?.image, state) }
        }
    }

    private data class PosterPayload(
        val bytes: ByteArray, val image: Bitmap, val fromDisk: Boolean,
    )

    /** Blocking, read-only poster bytes API for D08 and authorized API smoke tests. */
    fun posterBytes(url: String): ByteArray? =
        runCatching { loadPosterPayload(url)?.bytes }.getOrNull()

    private fun loadPosterPayload(url: String, accepts: (String) -> Boolean = ::validPoster): PosterPayload? {
        if (!accepts(url)) return null
        val saved = postersOnDisk?.read(url)
        val restored = saved?.let(::decodePoster)
        if (saved != null && restored != null)
            return PosterPayload(saved, restored, true)
        if (saved != null) postersOnDisk?.invalidate(url)
        val bytes = fetchOfficialImage(url, accepts) ?: return null
        val decoded = decodePoster(bytes) ?: return null
        postersOnDisk?.write(url, bytes)
        return PosterPayload(bytes, decoded, false)
    }

    private fun loadProfilePicture(url: String): PosterPayload? {
        val bytes = fetchOfficialImage(url, MalPosterPolicy::acceptsProfilePicture) ?: return null
        val decoded = decodePoster(bytes) ?: return null
        return PosterPayload(bytes, decoded, fromDisk = false)
    }

    /** Recheck the original artwork policy on each redirect. */
    private fun fetchOfficialImage(originalUrl: String, accepts: (String) -> Boolean): ByteArray? {
        var current = originalUrl
        repeat(3) { attempt ->
            if (!accepts(current)) return null
            val connection = try {
                URL(current).openConnection() as HttpURLConnection
            } catch (_: IOException) { return null }
            try {
                connection.connectTimeout = 7000
                connection.readTimeout = 7000
                connection.instanceFollowRedirects = false
                val status = connection.responseCode
                if (status in listOf(301, 302, 307, 308)) {
                    if (attempt >= 2) return null
                    val location = connection.getHeaderField("Location") ?: return null
                    val next = URL(URL(current), location).toString()
                    current = next
                } else {
                    if (status != 200) return null
                    return connection.inputStream.use { readBounded(it, 1_500_000) }
                }
            } catch (_: IOException) {
                return null
            } finally { connection.disconnect() }
        }
        return null
    }

    private fun postPoster(
        weak: WeakReference<ImageView>, url: String, image: Bitmap?,
        status: MalPosterState, callback: ((MalPosterState) -> Unit)?,
    ) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val view = weak.get() ?: return@post
            if (view.tag == url) {
                if (image != null) view.setImageBitmap(image)
                callback?.invoke(status)
            }
        }
    }

    private fun decodePoster(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty() || bytes.size > 1_500_000) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..6000 || bounds.outHeight !in 1..6000) return null
        val size = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = maxOf(1, (size + 1199) / 1200)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
