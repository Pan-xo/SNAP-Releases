package dev.panxo.snap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.os.SystemClock
import android.util.Base64
import dev.panxo.snap.core.MalOAuth
import dev.panxo.snap.core.MalRedirectResult
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.time.OffsetDateTime
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import dev.panxo.snap.core.MalListPagePolicy
import dev.panxo.snap.core.MalPosterPolicy
import dev.panxo.snap.core.WatchProgress
import dev.panxo.snap.core.WatchStatus

internal data class WatchlistAccount(val ticket: Long, val scope: String)
internal data class MalProfile(val name: String, val pictureUrl: String?)
internal class MalRequestFailed(val status: Int, val retryAfterMs: Long) : IOException("MyAnimeList request failed (HTTP $status).")

/** Device-only MAL credentials. Network methods must run off the UI thread. */
internal class MalAccount private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("snap_mal_account", Context.MODE_PRIVATE)
    private val lock = Any()
    private val refreshLock = Any()
    private val clientId get() = BuildConfig.MAL_CLIENT_ID.trim()
    private val oauth get() = MalOAuth(clientId, REDIRECT)
    private var epoch = 0L
    private var state = readState()
    private data class ClockSample(val epoch: Long, val serverMs: Long, val sampledAt: Long)
    private var clockSample: ClockSample? = null

    fun version(): Long = synchronized(lock) { epoch }
    fun isCurrent(version: Long): Boolean = synchronized(lock) { epoch == version }
    fun connected(): Boolean = synchronized(lock) { state.optString("refresh_token").isNotBlank() }
    fun cachedProfile(): MalProfile? = synchronized(lock) {
        if (!connected()) return@synchronized null
        val name = state.optString("profile_name").takeIf(::validMalProfileName) ?: return@synchronized null
        val picture = (state.opt("profile_picture") as? String)?.takeIf(MalPosterPolicy::acceptsProfilePicture)
        MalProfile(name, picture)
    }

    fun profileRefreshDue(now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (state.optInt("profile_artwork_version") != PROFILE_ARTWORK_VERSION) return@synchronized true
        val updated = state.optLong("profile_artwork_updated_at")
        val interval = if (state.optBoolean("profile_picture_retry")) PROFILE_RETRY_MS else PROFILE_REFRESH_MS
        updated <= 0L || now - updated !in 0 until interval
    }
    fun watchlistAccount(): WatchlistAccount? = synchronized(lock) {
        state.optString("profile_scope").takeIf { connected() && it.matches(Regex("[a-f0-9]{64}")) }
            ?.let { WatchlistAccount(epoch, it) }
    }

    fun watchlistTime(ticket: Long): Long? = synchronized(lock) {
        clockSample?.takeIf { it.epoch == ticket }
            ?.let { sample ->
                val elapsed = SystemClock.elapsedRealtime() - sample.sampledAt
                (sample.serverMs + elapsed).takeIf { elapsed in 0..86_400_000L }
            }
    }

    fun beginLogin(): URI = synchronized(lock) {
        val request = oauth.begin()
        epoch++
        state.put("client_id", clientId).put("pending_state", request.state).put("pending_verifier", request.codeVerifier)
            .put("pending_at", System.currentTimeMillis())
        persist()
        request.url
    }

    fun logout() = synchronized(lock) {
        epoch++ // Reject late login/refresh/list responses after disconnect.
        state = JSONObject()
        prefs.edit().clear().commit()
        Unit
    }

    fun completeLogin(callback: URI): Long {
        val attempt = synchronized(lock) {
            val at = state.optLong("pending_at")
            if (at <= 0 || System.currentTimeMillis() - at !in 0..600_000L) {
                throw IOException("Sign-in expired. Please try again.")
            }
            val result = oauth.verifyRedirect(state.optString("pending_state"), callback)
            if (result !is MalRedirectResult.Authorized) throw IOException("Authorization was cancelled or invalid.")
            val verifier = state.optString("pending_verifier")
            require(verifier.isNotBlank())
            state.remove("pending_state"); state.remove("pending_verifier"); state.remove("pending_at")
            persist()
            Triple(epoch, result.authorizationCode, verifier)
        }
        val tokens = tokenRequest(listOf("grant_type" to "authorization_code", "client_id" to clientId,
            "redirect_uri" to REDIRECT, "code" to attempt.second, "code_verifier" to attempt.third))
        return synchronized(lock) {
            if (epoch != attempt.first) throw IOException("Sign-in was replaced or cancelled.")
            saveTokens(tokens, "")
            ++epoch
        }
    }

    fun refreshProfile(ticket: Long) {
        val profile = authenticatedJson(PROFILE_URL, ticket, 32_000)
        val name = (profile.opt("name") as? String).orEmpty().trim()
        val accountId = profile.optLong("id")
        if (!validMalProfileName(name) || accountId <= 0) throw IOException("MyAnimeList returned an invalid profile.")
        val supplied = (profile.opt("picture") as? String)?.takeIf(MalPosterPolicy::acceptsProfilePicture)
        val scope = MessageDigest.getInstance("SHA-256").digest("snap-mal:$accountId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val previous = synchronized(lock) {
            if (epoch != ticket) throw IOException("Account disconnected.")
            cachedProfile()?.takeIf { it.name == name && scope == state.optString("profile_scope") }
        }
        val useCached = supplied == null && previous != null && !profileRefreshDue()
        var retry = false
        val picture = when {
            supplied != null -> supplied
            useCached -> previous?.pictureUrl
            else -> runCatching { MalProfileArtwork.publicPicture(name) }.getOrElse {
                retry = true
                previous?.pictureUrl
            }
        }
        synchronized(lock) {
            if (epoch != ticket) throw IOException("Account disconnected.")
            val updated = JSONObject(state.toString())
                .put("profile_name", name).put("profile_scope", scope)
                .put("profile_picture", picture ?: JSONObject.NULL)
            if (!useCached) {
                updated.put("profile_artwork_version", PROFILE_ARTWORK_VERSION)
                    .put("profile_picture_retry", retry)
                    .put("profile_artwork_updated_at", System.currentTimeMillis())
            }
            storeState(updated)
        }
    }

    fun animeStatistics(ticket: Long): JSONObject? =
        authenticatedJson("$API_ORIGIN/v2/users/@me?fields=anime_statistics", ticket, 32_000)
            .optJSONObject("anime_statistics")

    fun animeSuggestions(ticket: Long): List<MalAnime> {
        val page = authenticatedJson(
            "$API_ORIGIN/v2/anime/suggestions?limit=24&fields=media_type,status,num_episodes,mean,start_date",
            ticket, 350_000,
        )
        return MalCatalog.parseAnimePage(page, 0).anime
    }

    fun advancedAnimeEntry(ticket: Long, id: Long): MalAdvancedEntry {
        require(id > 0)
        val data = authenticatedJson(
            "$API_ORIGIN/v2/anime/$id?fields=my_list_status{start_date,finish_date,priority,is_rewatching,num_times_rewatched,rewatch_value,tags,comments}",
            ticket, 64_000,
        ).optJSONObject("my_list_status") ?: throw IOException("Add this anime to your MAL list first.")
        return MalAdvancedEntry.fromJson(data)
    }

    fun saveAdvancedAnimeEntry(ticket: Long, id: Long, original: MalAdvancedEntry, updated: MalAdvancedEntry) {
        val baseFields = original.fields()
        val changes = updated.fields().filter { (key, value) -> baseFields[key] != value }
        if (changes.isEmpty()) return
        val current = advancedAnimeEntry(ticket, id).fields()
        if (changes.any { (key, value) -> current[key] != baseFields[key] && current[key] != value }) {
            throw IOException("This entry changed on MAL. Reopen the editor to review the latest values.")
        }
        val response = authenticatedJson("$API_ORIGIN/v2/anime/$id/my_list_status", ticket, 64_000,
            method = "PATCH", fields = changes)
        val saved = MalAdvancedEntry.fromJson(response).fields()
        if (changes.any { (key, value) -> saved[key] != value }) {
            throw IOException("MAL did not confirm all changes. Reopen the editor to check the saved entry.")
        }
    }

    /** Publish a snapshot only after reaching the end of the current account's list. */
    fun watchlistSnapshot(ticket: Long): List<WatchlistEntry> {
        val rows = linkedMapOf<Long, WatchlistEntry>()
        val visited = HashSet<String>()
        var next: String? = "$FIRST_LIST_PAGE,num_episodes"
        while (next != null) {
            val pageUrl = MalListPagePolicy.safeUrl(next)
                ?: throw IOException("MyAnimeList returned an invalid page link.")
            if (!visited.add(pageUrl) || visited.size > 2_000) throw IOException("MyAnimeList pagination did not finish.")
            val page = animeListPage(pageUrl, ticket)
            val data = page.getJSONArray("data")
            for (index in 0 until data.length()) {
                val entry = data.getJSONObject(index)
                val anime = readWatchlistAnime(entry.getJSONObject("node"))
                rows[anime.id] = readWatchlistEntry(anime, entry.getJSONObject("list_status"))
            }
            next = page.optJSONObject("paging")?.optString("next")?.takeIf { it.isNotBlank() }
        }
        if (!isCurrent(ticket)) throw IOException("Account disconnected.")
        return rows.values.toList()
    }

    fun watchlistTitle(ticket: Long, anime: WatchlistAnime): Pair<WatchlistAnime, WatchlistEntry?> {
        require(anime.id > 0)
        val response = authenticatedJson(
            "$API_ORIGIN/v2/anime/${anime.id}?fields=my_list_status,num_episodes,main_picture", ticket, 100_000,
        )
        val title = readWatchlistAnime(response)
        if (title.id != anime.id) throw IOException("MyAnimeList title identity changed.")
        return title to response.optJSONObject("my_list_status")?.takeIf { it.length() > 0 }
            ?.let { readWatchlistEntry(title, it) }
    }

    fun writeWatchlist(ticket: Long, anime: WatchlistAnime, remote: WatchProgress?, desired: WatchProgress?): WatchlistEntry? {
        require(anime.id > 0)
        val url = "$API_ORIGIN/v2/anime/${anime.id}/my_list_status"
        if (desired == null) {
            authenticatedJson(url, ticket, 8_000, method = "DELETE")
            return null
        }
        val fields = watchlistUpdateFields(remote, desired)
        check(fields.isNotEmpty())
        val saved = readWatchlistEntry(anime, authenticatedJson(url, ticket, 32_000, method = "PATCH", fields = fields))
        if (watchlistUpdateFields(saved.progress, desired).keys.any(fields::containsKey)) {
            throw IOException("MyAnimeList did not confirm the requested list update.")
        }
        return saved
    }

    private fun readWatchlistAnime(json: JSONObject): WatchlistAnime {
        val id = json.optLong("id")
        val title = json.optString("title").trim().take(300)
        if (id <= 0 || title.isBlank()) throw IOException("MyAnimeList returned invalid title metadata.")
        val picture = json.optJSONObject("main_picture")
        val poster = picture?.optString("large")?.takeIf(MalCatalog::validPoster)
            ?: picture?.optString("medium")?.takeIf(MalCatalog::validPoster)
        return WatchlistAnime(id, title, poster, json.optInt("num_episodes").coerceIn(0, 9999))
    }

    private fun readWatchlistEntry(title: WatchlistAnime, json: JSONObject): WatchlistEntry {
        val status = WatchStatus.fromWire(json.optString("status")) ?: throw IOException("Unknown MyAnimeList status.")
        val updatedAt = runCatching { OffsetDateTime.parse(json.getString("updated_at")).toInstant().toEpochMilli() }.getOrNull()
        val score = json.optInt("score").takeIf { it in 1..10 } ?: 0
        return WatchlistEntry(title, WatchProgress(status, json.optInt("num_episodes_watched").coerceIn(0, 9999), score), updatedAt)
    }

    /**
     * Paginate the MAL account list before offering additive import consent.
     * No account token, history or local storage is exported; if a page fails,
     * the caller gets an error and never silently imports a partial snapshot.
     * The 10,000-row/100-page limit is visible as a partial preview, not success.
     */
    fun animeListForImport(ticket: Long = version()): JSONObject {
        val rows = JSONArray()
        val visited = HashSet<String>()
        var next: String? = FIRST_LIST_PAGE
        var count = 0
        var overflow = false
        while (next != null && count < MAX_IMPORT_PAGES && rows.length() < MAX_IMPORT_ITEMS) {
            val pageUrl = MalListPagePolicy.safeUrl(next)
                ?: throw IOException("MAL returned an unsafe list page URL.")
            if (!visited.add(pageUrl)) throw IOException("MAL returned repeated list pages.")
            val page = animeListPage(pageUrl, ticket)
            val pageRows = page.optJSONArray("data")
                ?: throw IOException("MAL list response is missing entries.")
            val remaining = MAX_IMPORT_ITEMS - rows.length()
            if (pageRows.length() > remaining) overflow = true
            for (i in 0 until minOf(pageRows.length(), remaining)) {
                rows.put(pageRows.optJSONObject(i)
                    ?: throw IOException("MAL list entry was malformed."))
            }
            next = page.optJSONObject("paging")?.optString("next")
                ?.takeIf { it.isNotBlank() }
            count++
        }
        if (!isCurrent(ticket)) throw IOException("MAL account changed during import preview.")
        return JSONObject().put("data", rows)
            .put("truncated", overflow || next != null)
            .put("examined_count", rows.length())
    }

    private fun animeListPage(safeUrl: String, ticket: Long): JSONObject {
        require(MalListPagePolicy.safeUrl(safeUrl) == safeUrl)
        return authenticatedJson(safeUrl, ticket, 1_000_000)
    }

    private fun authenticatedJson(
        url: String, ticket: Long, maximumBytes: Int, method: String = "GET", fields: Map<String, String> = emptyMap(),
    ): JSONObject {
        for (attempt in 0..1) {
            if (!isCurrent(ticket)) throw IOException("Account disconnected.")
            val token = accessToken(forceRefresh = attempt == 1)
            if (!isCurrent(ticket)) throw IOException("Account disconnected.")
            val connection = URL(url).openConnection() as HttpURLConnection
            val sentAt = SystemClock.elapsedRealtime()
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.requestMethod = method
                if (fields.isNotEmpty()) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    val payload = fields.entries.joinToString("&") { (key, value) ->
                        "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
                    }
                    if (!isCurrent(ticket)) throw IOException("Account disconnected.")
                    connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val receivedAt = SystemClock.elapsedRealtime()
                val date = connection.getHeaderFieldDate("Date", 0L)
                if (date > 0L && receivedAt - sentAt <= 3_000L) synchronized(lock) {
                    if (ticket == epoch) clockSample = ClockSample(ticket, date, (sentAt + receivedAt) / 2)
                }
                if (status == 401 && attempt == 0) continue
                if (!isCurrent(ticket)) throw IOException("Account disconnected.")
                if (method == "DELETE" && status in setOf(200, 204, 404)) return JSONObject()
                if (status != 200) throw MalRequestFailed(status,
                    (connection.getHeaderField("Retry-After")?.toLongOrNull() ?: 60L).coerceIn(15L, 900L) * 1_000L)
                val result = JSONObject(String(connection.inputStream.use {
                    readBounded(it, maximumBytes)
                }, Charsets.UTF_8))
                if (!isCurrent(ticket)) throw IOException("Account disconnected.")
                return result
            } finally { connection.disconnect() }
        }
        throw IOException("Please sign in to MyAnimeList again.")
    }

    private fun accessToken(forceRefresh: Boolean): String = synchronized(refreshLock) {
        val snapshot = synchronized(lock) {
            if (!forceRefresh && state.optLong("expires_at") > System.currentTimeMillis() + 60_000 &&
                state.optString("access_token").isNotBlank()) return state.getString("access_token")
            val refresh = state.optString("refresh_token")
            if (refresh.isBlank()) throw IOException("Please sign in to MyAnimeList.")
            epoch to refresh
        }
        val tokens = try {
            tokenRequest(listOf("grant_type" to "refresh_token", "client_id" to clientId,
                "refresh_token" to snapshot.second))
        } catch (failure: TokenRejected) {
            synchronized(lock) { if (epoch == snapshot.first) logout() }
            throw IOException("MyAnimeList authorization expired. Please sign in again.")
        }
        synchronized(lock) {
            if (epoch != snapshot.first) throw IOException("Account disconnected.")
            saveTokens(tokens, snapshot.second)
            state.getString("access_token")
        }
    }

    private fun tokenRequest(parameters: List<Pair<String, String>>): JSONObject {
        val connection = URL("https://myanimelist.net/v1/oauth2/token").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.connectTimeout = 10_000; connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val form = parameters.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            connection.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status == 400 || status == 401) throw TokenRejected()
            if (status != 200) throw IOException("MyAnimeList is unavailable. Please retry.")
            return JSONObject(String(connection.inputStream.use { readBounded(it, 128_000) }, Charsets.UTF_8))
        } finally { connection.disconnect() }
    }

    private fun saveTokens(tokens: JSONObject, previousRefresh: String) {
        val access = tokens.getString("access_token")
        val refresh = tokens.optString("refresh_token").ifBlank { previousRefresh }
        val seconds = tokens.getLong("expires_in")
        require(access.isNotBlank() && refresh.isNotBlank() && seconds in 1..31_536_000L)
        require(tokens.optString("token_type").equals("Bearer", ignoreCase = true))
        val next = if (previousRefresh.isNotBlank()) JSONObject(state.toString()) else JSONObject()
        next.put("client_id", clientId).put("access_token", access)
            .put("refresh_token", refresh).put("expires_at", System.currentTimeMillis() + seconds * 1000)
        storeState(next)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun storeState(next: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(next.toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
        state = next
    }

    private fun persist() = storeState(state)

    private fun readState(): JSONObject = try {
        val data = prefs.getString("ciphertext", null)
        if (data == null) JSONObject() else {
            val iv = Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            val obj = JSONObject(String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8))
            if (obj.optString("client_id", clientId) == clientId) obj else {
                prefs.edit().clear().commit(); JSONObject()
            }
        }
    } catch (_: Exception) {
        // Key invalidation/corrupt account state signs out only MAL, never the local library.
        prefs.edit().clear().commit()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS) }
        JSONObject()
    }

    private class TokenRejected : IOException()

    companion object {
        const val REDIRECT = "snap://mal-auth"
        private const val API_ORIGIN = "https://api.myanimelist.net"
        private const val PROFILE_URL = "https://api.myanimelist.net/v2/users/@me?fields=id,name,picture"
        private const val PROFILE_ARTWORK_VERSION = 2
        private const val PROFILE_REFRESH_MS = 86_400_000L
        private const val PROFILE_RETRY_MS = 900_000L
        private const val FIRST_LIST_PAGE =
            "https://api.myanimelist.net/v2/users/@me/animelist?limit=100&fields=list_status"
        private const val MAX_IMPORT_ITEMS = 10_000
        private const val MAX_IMPORT_PAGES = 100
        private const val KEY_ALIAS = "snap.mal.account.v1"
        @Volatile private var instance: MalAccount? = null
        fun get(context: Context): MalAccount = instance ?: synchronized(this) {
            instance ?: MalAccount(context).also { instance = it }
        }
    }
}

internal fun watchlistUpdateFields(remote: WatchProgress?, desired: WatchProgress): Map<String, String> = buildMap {
    if (desired.status != remote?.status) put("status", desired.status.wire)
    if (desired.watched != (remote?.watched ?: 0)) put("num_watched_episodes", desired.watched.toString())
    if (desired.score != (remote?.score ?: 0)) put("score", desired.score.toString())
}

/** Keep the display name and public profile link on the same single, safe path segment. */
internal fun validMalProfileName(name: String): Boolean = name.length in 1..64 &&
    name.any(Char::isLetterOrDigit) && name.all { it.isLetterOrDigit() || it == '-' || it == '_' }
