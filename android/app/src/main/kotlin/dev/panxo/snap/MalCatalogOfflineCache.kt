package dev.panxo.snap

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Guest-safe bounded disk metadata cache. Contains only public MAL metadata:
 * never credentials, personal lists, or viewing history.
 */
internal class MalCatalogOfflineCache(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "snap_mal_public_catalog_v1", Context.MODE_PRIVATE,
    )
    private companion object { val detailWriteLock = Any() }

    fun saveDetails(details: MalAnimeDetails) = synchronized(detailWriteLock) {
        if (details.id <= 0L) return@synchronized
        val keys = prefs.getString("detail.ids", "").orEmpty().split(",")
            .mapNotNull { it.toLongOrNull() }.filter { it != details.id }
        val trimmed = (listOf(details.id) + keys).take(40)
        val values = JSONObject()
            .put("id", details.id).put("title", details.title.take(200))
            .put("synopsis", details.synopsis.take(6000))
            .put("poster", details.posterUrl)
            .put("episodes", details.episodes).put("score", details.score)
            .put("kind", details.mediaType).put("status", details.status)
            .put("aliases", JSONArray(details.alternateTitles.take(20)))
            .put("genres", JSONArray(details.genres.take(12)))
            .put("studios", JSONArray(details.studios.take(12)))
            .put("rank", details.rank)
            .put("extra", details.extra.toJson())
            .put("cached_at", System.currentTimeMillis())
        val edit = prefs.edit().putString("detail.${details.id}", values.toString())
            .putString("detail.ids", trimmed.joinToString(","))
        keys.drop(39).forEach { edit.remove("detail.$it") }
        edit.apply()
    }

    @Synchronized fun details(id: Long): MalAnimeDetails? {
        if (id <= 0L) return null
        val entry = prefs.getString("detail.$id", null) ?: return null
        return runCatching {
            val json = JSONObject(entry)
            if (json.getLong("id") != id) return null
            val aliases = json.optJSONArray("aliases") ?: JSONArray()
            fun names(key: String): List<String> {
                val rows = json.optJSONArray(key) ?: return emptyList()
                return (0 until minOf(rows.length(), 12)).mapNotNull { rows.optString(it).takeIf(String::isNotBlank) }
            }
            MalAnimeDetails(
                id = id, title = json.getString("title"),
                synopsis = json.optString("synopsis"),
                posterUrl = json.optString("poster").takeIf { it.startsWith("https://") },
                episodes = json.optInt("episodes"), score = json.optDouble("score", 0.0),
                alternateTitles = (0 until minOf(aliases.length(), 20))
                    .mapNotNull { aliases.optString(it).takeIf(String::isNotBlank) },
                mediaType = json.optString("kind"), status = json.optString("status"),
                genres = names("genres"), studios = names("studios"),
                rank = json.optInt("rank").coerceAtLeast(0),
                extra = json.optJSONObject("extra")?.let { MalAnimeExtra.fromJson(it, id) } ?: MalAnimeExtra(),
            )
        }.getOrNull()
    }

    @Synchronized fun saveRail(rail: MalRail, anime: List<MalAnime>, path: String = rail.path()) {
        val items = JSONArray()
        anime.distinctBy { it.id }.filter { it.id > 0 }.take(24).forEach { item ->
            items.put(JSONObject().put("id", item.id).put("title", item.title)
                .put("poster", item.posterUrl).put("episodes", item.episodes)
                .put("score", item.score).put("upcoming", item.upcoming).put("start_date", item.startDate)
                .put("media_type", item.mediaType))
        }
        val feed = JSONObject()
            .put("cached_at", System.currentTimeMillis()).put("path", path).put("data", items).toString()
        val edit = prefs.edit()
        if (rail == MalRail.THIS_SEASON) {
            val paths = (listOf(path) + prefs.getString("season.paths", "").orEmpty().lineSequence()
                .filter { it.isNotBlank() && it != path }.toList())
            edit.putString("season.$path", feed).putString("season.paths", paths.take(12).joinToString("\n"))
            paths.drop(12).forEach { edit.remove("season.$it") }
        } else edit.putString("rail.${rail.name}", feed)
        edit.apply()
    }

    @Synchronized fun rail(rail: MalRail, path: String = rail.path()): List<MalAnime>? {
        val seasonal = if (rail == MalRail.THIS_SEASON) prefs.getString("season.$path", null) else null
        val raw = seasonal ?: prefs.getString("rail.${rail.name}", null) ?: return null
        return runCatching {
            val feed = JSONObject(raw)
            val legacyPath = if (rail == MalRail.THIS_SEASON) "" else path
            if (feed.optString("path", legacyPath) != path) return null
            val data = feed.getJSONArray("data")
            (0 until minOf(data.length(), 24)).mapNotNull { i ->
                val j = data.getJSONObject(i)
                val id = j.optLong("id")
                if (id <= 0L) null else MalAnime(id, j.optString("title"),
                    j.optString("poster").takeIf { it.startsWith("https://") },
                    j.optInt("episodes"), j.optDouble("score", 0.0), j.optBoolean("upcoming"),
                    j.optString("start_date"), j.optString("media_type"))
            }
        }.getOrNull()
    }
}
