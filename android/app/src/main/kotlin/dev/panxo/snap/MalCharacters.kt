package dev.panxo.snap

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.panxo.snap.core.MalPosterPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

internal data class MalCharacter(
    val id: Long,
    val name: String,
    val role: String,
    val picture: String?,
    val alternateName: String = "",
    val biography: String = "",
)

/** Loads public character metadata on demand through the official MAL API. */
internal object MalCharacters {
    private val worker = Executors.newSingleThreadExecutor { work ->
        Thread(work, "snap-mal-characters").apply { isDaemon = true }
    }
    private val handler = Handler(Looper.getMainLooper())
    private const val CACHE_AGE_MS = 24 * 60 * 60 * 1000L
    private const val MAX_CHARACTERS = 12

    fun load(context: Context, malId: Long, callback: (Result<List<MalCharacter>>) -> Unit) {
        require(malId > 0)
        val prefs = context.applicationContext.getSharedPreferences("snap_public_characters_v2", Context.MODE_PRIVATE)
        val key = "anime.$malId"
        worker.execute {
            val cached = prefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            val cachedCast = cached?.optJSONArray("cast")?.let(::readCachedCast)
            val fresh = cached?.optLong("fetchedAt")?.let {
                System.currentTimeMillis() - it in 0..CACHE_AGE_MS
            } == true
            val result = if (cachedCast != null && fresh) Result.success(cachedCast) else runCatching {
                fetch(malId).also { cast ->
                    val previous = prefs.getString("keys", "").orEmpty().split(",")
                        .filter { it.startsWith("anime.") && it != key }
                    val rows = JSONArray(cast.map { character ->
                        JSONObject().put("id", character.id).put("name", character.name)
                            .put("role", character.role).put("picture", character.picture)
                            .put("alternateName", character.alternateName).put("biography", character.biography)
                    })
                    val value = JSONObject().put("fetchedAt", System.currentTimeMillis()).put("cast", rows)
                    prefs.edit().putString(key, value.toString())
                        .putString("keys", (listOf(key) + previous).take(40).joinToString(","))
                        .also { editor -> previous.drop(39).forEach { editor.remove(it) } }.apply()
                }
            }.recoverCatching { error -> cachedCast ?: throw error }
            handler.post { callback(result) }
        }
    }

    private fun fetch(malId: Long): List<MalCharacter> {
        val clientId = BuildConfig.MAL_CLIENT_ID.takeIf(String::isNotBlank)
            ?: throw IOException("MyAnimeList catalog is unavailable")
        val request = URL("https://api.myanimelist.net/v2/anime/$malId/characters" +
            "?limit=36&fields=first_name,last_name,main_picture,alternative_name,biography")
            .openConnection() as HttpURLConnection
        try {
            request.connectTimeout = 6_000
            request.readTimeout = 8_000
            request.instanceFollowRedirects = false
            request.setRequestProperty("X-MAL-CLIENT-ID", clientId)
            if (request.responseCode != 200) throw IOException("Character data is temporarily unavailable")
            val response = request.inputStream.use { readBounded(it, 512_000) }
            return parse(JSONObject(String(response, Charsets.UTF_8)))
        } finally { request.disconnect() }
    }

    internal fun parse(response: JSONObject): List<MalCharacter> {
        val rows = response.getJSONArray("data")
        return (0 until rows.length()).asSequence().mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val character = row.optJSONObject("node") ?: return@mapNotNull null
            val images = character.optJSONObject("main_picture")
            val picture = images?.optString("medium")
                ?.takeIf(MalPosterPolicy::acceptsCharacter)
                ?: images?.optString("large")?.takeIf(MalPosterPolicy::acceptsCharacter)
            val name = listOf(character.optString("first_name"), character.optString("last_name"))
                .filter(String::isNotBlank).joinToString(" ")
            validated(character.optLong("id"), name, row.optString("role"), picture,
                character.optString("alternative_name"), character.optString("biography"))
        }.distinctBy { it.id }.sortedBy { it.role != "Main" }.take(MAX_CHARACTERS).toList()
    }

    private fun readCachedCast(rows: JSONArray): List<MalCharacter> =
        (0 until minOf(rows.length(), MAX_CHARACTERS)).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            validated(row.optLong("id"), row.optString("name"), row.optString("role"), row.optString("picture"),
                row.optString("alternateName"), row.optString("biography"))
        }

    private fun validated(
        id: Long, name: String, role: String, picture: String?, alternateName: String, biography: String,
    ): MalCharacter? {
        val safeName = name.trim().take(100)
        if (id <= 0 || safeName.isEmpty()) return null
        return MalCharacter(id, safeName, if (role == "Main") "Main" else "Supporting",
            picture?.takeIf(MalPosterPolicy::acceptsCharacter),
            alternateName.trim().take(150), biography.trim().take(6_000))
    }
}
