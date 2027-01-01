package dev.panxo.snap

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.panxo.snap.core.PlaybackPolicy
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal class CommunityUnavailable(message: String) : IllegalStateException(message)
internal class CommunityHttpError(val status: Int) : IllegalStateException("Community HTTP $status")

internal data class CommunitySuggestion(
    val id: String,
    val title: String?,
    val fileName: String,
    val upvotes: Int,
    val downvotes: Int,
    val reports: Int,
    val infoHash: String? = null,
    val fileIndex: Int = -1,
)

/** Keystore-protected SNAP pseudonymous guest token; MAL tokens never go here. */
internal class GuestTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("snap_guest_v1", Context.MODE_PRIVATE)
    private val alias = "snap_community_aes_v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    fun save(value: String) {
        require(value.isNotBlank())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("encrypted", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    fun read(): String? {
        val iv = prefs.getString("iv", null) ?: return null
        val encrypted = prefs.getString("encrypted", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            String(
                cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            // Keystore material can disappear when an app is restored or the OS
            // invalidates the key. In that case create a NEW pseudonymous guest.
            clear()
            null
        }
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}

/**
 * All network requests terminate at a single compile-time-approved origin.
 * Calls must happen off the UI thread. Never passes MAL credentials.
 */
internal class CommunityClient(
    private val credentials: GuestTokenStore,
) {
    companion object {
        val enabled: Boolean
            get() = ApprovedCommunityOrigin.VALUE.isNotBlank()
        private val suggestionId = Regex("[A-Za-z0-9]{15}")
        private val guestJoinLock = Any()

        internal fun parseApproved(response: JSONObject, malId: Long, episode: Int): List<CommunitySuggestion> {
            val items = response.getJSONArray("items")
            require(items.length() <= 50)
            return (0 until items.length()).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                val path = item.optString("file_name")
                if (item.optString("status") != "approved" || item.optLong("mal_anime_id") != malId ||
                    item.optInt("episode_number") != episode || !suggestionId.matches(id) ||
                    path.length !in 3..300 || path.any(Char::isISOControl) ||
                    !PlaybackPolicy.safePath(path) || !PlaybackPolicy.isVideo(path)) {
                    return@mapNotNull null
                }
                CommunitySuggestion(
                    id, item.optString("release_title").filterNot(Char::isISOControl).trim().take(300).ifBlank { null },
                    path.substringAfterLast('/'), item.optInt("upvote_count").coerceAtLeast(0),
                    item.optInt("downvote_count").coerceAtLeast(0), item.optInt("report_count").coerceAtLeast(0),
                    item.optString("torrent_hash").takeIf { Regex("[a-f0-9]{40}").matches(it) },
                    item.optInt("file_index", -1),
                )
            }.distinctBy { it.id }
        }
    }

    fun suggestions(malId: Long, episode: Int, timeoutMs: Int = 10_000): List<CommunitySuggestion> =
        parseApproved(
            request(ApprovedCommunityOrigin.approvedSuggestions(malId, episode), timeoutMs = timeoutMs), malId, episode,
        )

    fun sendAnonymous(signal: EpisodeSignal) {
        val path = if (signal.wrongEpisode) "/api/snap/v1/wrong-episodes" else "/api/snap/v1/episode-matches"
        check(post(path, JSONObject()
            .put("malAnimeId", signal.malId).put("episodeNumber", signal.episode)
            .put("infoHash", signal.infoHash).put("fileIndex", signal.fileIndex),
            authenticated = false).optBoolean("accepted"))
    }

    fun joinGuest() = synchronized(guestJoinLock) {
        if (credentials.read() != null) return@synchronized
        val response = post("/api/snap/v1/guest", JSONObject(), authenticated = false)
        val token = response.getString("token")
        // A real PocketBase auth JWT has exactly three dot-separated parts.
        require(token.split('.').let { parts -> parts.size == 3 && parts.none(String::isBlank) })
        credentials.save(token)
    }

    fun submit(release: CommunityRelease) {
        val payload = JSONObject()
            .put("malAnimeId", release.malId)
            .put("episodeNumber", release.episode)
            .put("infoHash", release.infoHash)
            .put("fileIndex", release.fileIndex)
            .put("fileName", release.fileName)
        val response = post("/api/snap/v1/suggestions", payload)
        check(suggestionId.matches(response.getString("suggestionId")) && response.getString("status") == "pending")
    }

    fun vote(suggestionId: String, direction: String) {
        require(CommunityClient.suggestionId.matches(suggestionId))
        require(direction in setOf("up", "down"))
        check(post("/api/snap/v1/suggestions/$suggestionId/vote",
            JSONObject().put("vote", direction)).optBoolean("accepted"))
    }

    fun report(suggestionId: String, reason: String) {
        require(CommunityClient.suggestionId.matches(suggestionId))
        require(
            reason in setOf(
                "wrong_anime_or_episode", "mismatched_duration",
                "bad_audio_or_subtitles", "unsafe_file", "other",
            ),
        )
        check(post("/api/snap/v1/suggestions/$suggestionId/report",
            JSONObject().put("reason", reason)).optBoolean("accepted"))
    }

    private fun post(path: String, body: JSONObject, authenticated: Boolean = true): JSONObject =
        request(ApprovedCommunityOrigin.endpoint(path), body, authenticated)

    private fun request(
        approvedUri: URI, body: JSONObject? = null, authenticated: Boolean = false, timeoutMs: Int = 10_000,
    ): JSONObject {
        val conn = approvedUri.toURL().openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false // Never forward bearer credentials to another host.
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "SNAP-Android")
            if (authenticated) {
                val token = credentials.read() ?: throw CommunityUnavailable(
                    "Join the SNAP community to contribute",
                )
                conn.setRequestProperty("Authorization", token)
            }
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            if (status !in 200..299) throw CommunityHttpError(status)
            return JSONObject(String(conn.inputStream.use { readBounded(it, 200_000) }, Charsets.UTF_8))
        } finally {
            conn.disconnect()
        }
    }
}
