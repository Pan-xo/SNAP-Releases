package dev.panxo.snap

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteTransactionListener
import java.security.MessageDigest
import dev.panxo.snap.core.EpisodeIdentity
import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.WatchStatus

/** Guest-owned device data. Never sent to MAL or SNAP community endpoints. */
internal data class SavedAnime(
    val malId: Long, val title: String, val posterUrl: String?,
    val status: WatchStatus = WatchStatus.PLAN_TO_WATCH, val watched: Int = 0, val score: Int = 0,
)
internal data class ConfirmedLocalSource(
    val sourceKey: String, val infoHash: String, val fileIndex: Int, val safePath: String,
    val byteLength: Long, val malId: Long?, val reviewedEpisodeKey: String?,
)

internal data class LocalPlayback(
    val sourceKey: String,
    val identityKey: String,
    val malId: Long?,
    val title: String,
    val request: PlaybackRequest?,
    val positionMs: Long,
    val durationMs: Long,
    val completed: Boolean,
)

/**
 * Additive local SQLite store. Existing snap_playback_v1 and language preferences are NOT
 * discarded or rewritten during migration; source keys retain millisecond precision.
 * D07 will provide a canonical identityKey independent of torrent hash/file index.
 */
internal class LocalLibraryStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext, "snap_local_library.db", null, 4,
), AutoCloseable {
    private val app = context.applicationContext

    init {
        // Multiple helpers target one file. Open/migrate behind the same process gate
        // used for mutations and exports; WAL permits unrelated read connections.
        synchronized(DATABASE_GATE) {
            setWriteAheadLoggingEnabled(true)
            migrateLegacy()
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Secondary protection for external SQLite connections / brief OS contention.
        // Correctness comes from DATABASE_GATE, not from waiting for a timeout.
        // Execute via rawQuery because PRAGMA returns a result in SQLite; execSQL throws
        // "Queries can be performed using SQLiteDatabase query or rawQuery methods only."
        db.rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE saved_anime (mal_id INTEGER PRIMARY KEY, title TEXT NOT NULL, poster TEXT, saved_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE recent_anime (mal_id INTEGER PRIMARY KEY, title TEXT NOT NULL, poster TEXT, seen_at INTEGER NOT NULL)")
        db.execSQL("""
            CREATE TABLE playback (
                source_key TEXT PRIMARY KEY, identity_key TEXT NOT NULL, mal_id INTEGER,
                title TEXT NOT NULL, request_json TEXT, position_ms INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL, completed INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX playback_recent ON playback(updated_at DESC)")
        db.execSQL("CREATE TABLE hidden_legacy (source_key TEXT PRIMARY KEY)")
        createV2(db)
        createV3(db)
        createV4(db)
    }

    private fun createV2(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS saved_removals (mal_id INTEGER PRIMARY KEY, removed_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS hidden_continue (source_key TEXT PRIMARY KEY)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS source_track_choice (
            source_key TEXT PRIMARY KEY, audio_track TEXT, subtitle_track TEXT,
            updated_at INTEGER NOT NULL
        )""".trimIndent())
        // Account-scoped, consented remote list-status intents only. No OAuth tokens,
        // player positions, or automatic network writes in the local repository.
        db.execSQL("""CREATE TABLE IF NOT EXISTS mal_sync_intents (
            intent_key TEXT PRIMARY KEY, account_scope TEXT NOT NULL,
            mal_id INTEGER NOT NULL, desired_status TEXT NOT NULL,
            expected_remote_status TEXT, state TEXT NOT NULL,
            authorized_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
        )""".trimIndent())
        db.execSQL("""CREATE TABLE IF NOT EXISTS selected_sources (
            source_key TEXT PRIMARY KEY, info_hash TEXT NOT NULL, file_index INTEGER NOT NULL,
            safe_path TEXT NOT NULL, byte_length INTEGER NOT NULL, mal_id INTEGER,
            reviewed_episode_key TEXT, chosen_at INTEGER NOT NULL
        )""".trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion in 1 until newVersion) { "Unsupported local database version" }
        if (oldVersion < 2) createV2(db)
        if (oldVersion < 3) createV3(db)
        if (oldVersion < 4) createV4(db)
    }

    private fun createV4(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE saved_anime ADD COLUMN score INTEGER NOT NULL DEFAULT 0")
    }

    private fun createV3(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE saved_anime ADD COLUMN watch_status TEXT NOT NULL DEFAULT 'plan_to_watch'")
        db.execSQL("ALTER TABLE saved_anime ADD COLUMN watched_episodes INTEGER NOT NULL DEFAULT 0")
        db.execSQL("""CREATE TABLE mal_watchlist (
            account_scope TEXT NOT NULL, mal_id INTEGER NOT NULL, entry TEXT NOT NULL,
            PRIMARY KEY (account_scope, mal_id)
        )""".trimIndent())
        db.execSQL("""CREATE TABLE mal_watchlist_edits (
            account_scope TEXT NOT NULL, mal_id INTEGER NOT NULL, edit TEXT NOT NULL,
            PRIMARY KEY (account_scope, mal_id)
        )""".trimIndent())
        db.execSQL("""CREATE TABLE mal_watchlist_sync (
            account_scope TEXT PRIMARY KEY, refreshed_at INTEGER NOT NULL,
            guest_imported INTEGER NOT NULL DEFAULT 0
        )""".trimIndent())
    }

    /** Insertion is retriable after a process kill, and never replaces newer SQLite progress. */
    fun migrateLegacy() {
        synchronized(DATABASE_GATE) {
        val legacy = app.getSharedPreferences("snap_playback_v1", Context.MODE_PRIVATE)
        val all = legacy.all
        val last = legacy.getString("last_request", null)
            ?.let { runCatching { PlaybackRequest.parse(it) }.getOrNull() }
        val lastKey = last?.let(::sourceKeyFor)
        val db = writableDatabase
        db.beginTransaction()
        try {
            all.forEach { (key, value) ->
                if (!key.startsWith("position.") || value !is Long) return@forEach
                val source = key.removePrefix("position.")
                if (source.isBlank() || value < 0L) return@forEach
                val hidden = db.rawQuery("SELECT 1 FROM hidden_legacy WHERE source_key=?", arrayOf(source)).use { it.moveToFirst() }
                if (hidden) return@forEach
                val request = if (source == lastKey) last else null
                val values = ContentValues().apply {
                    put("source_key", source)
                    // Historical episode strings are unverified; never promote to a typed key.
                    put("identity_key", "source:$source")
                    request?.malId?.takeIf { it > 0L }?.let { put("mal_id", it) }
                    put("title", request?.title ?: "Previously watched source")
                    request?.let { put("request_json", it.json()) }
                    put("position_ms", value)
                    put("duration_ms", 0L)
                    put("completed", 0)
                    put("updated_at", 0L)
                }
                db.insertWithOnConflict("playback", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
            }
}

    fun isSaved(id: Long): Boolean {
        if (id <= 0) return false
        readableDatabase.rawQuery("SELECT 1 FROM saved_anime WHERE mal_id=?", arrayOf(id.toString()))
            .use { return it.moveToFirst() }
    }

    /** Read-only tombstone check; only explicit Save reverses removal. */
    fun wasRemovedAnime(id: Long): Boolean =
        id > 0 && readableDatabase.rawQuery(
            "SELECT 1 FROM saved_removals WHERE mal_id=?", arrayOf(id.toString()),
        ).use { it.moveToFirst() }

    fun saveAnime(
        id: Long, title: String, posterUrl: String?, status: WatchStatus? = null, watched: Int? = null, score: Int? = null,
    ) {
        synchronized(DATABASE_GATE) {
        require(id > 0 && title.isNotBlank())
        val current = savedAnime(id)
        val values = ContentValues().apply {
            put("mal_id", id)
            put("title", title)
            put("poster", posterUrl ?: current?.posterUrl)
            put("saved_at", System.currentTimeMillis())
            put("watch_status", (status ?: current?.status ?: WatchStatus.PLAN_TO_WATCH).wire)
            put("watched_episodes", (watched ?: current?.watched ?: 0).coerceIn(0, 9999))
            put("score", (score ?: current?.score ?: 0).coerceIn(0, 10))
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("saved_anime", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("saved_removals", "mal_id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        rememberAnime(id, title, posterUrl)
            }
}

    fun removeAnime(id: Long) {
        synchronized(DATABASE_GATE) {
        if (id <= 0) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("saved_anime", "mal_id=?", arrayOf(id.toString()))
            db.insertWithOnConflict("saved_removals", null, ContentValues().apply {
                put("mal_id", id); put("removed_at", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
            }
}

    /** MAL import is additive and never reverses a local removal without explicit manual Save. */
    fun importAnimeIfNotRemoved(id: Long, title: String, posterUrl: String?): Boolean {
        synchronized(DATABASE_GATE) {
        if (id <= 0 || title.isBlank()) return false
        val db = writableDatabase
        var added = false
        db.beginTransaction()
        try {
            val current = db.rawQuery(
                "SELECT 1 FROM saved_anime WHERE mal_id=?", arrayOf(id.toString()),
            ).use { it.moveToFirst() }
            val removed = db.rawQuery(
                "SELECT 1 FROM saved_removals WHERE mal_id=?", arrayOf(id.toString()),
            ).use { it.moveToFirst() }
            if (!current && !removed) {
                val values = ContentValues().apply {
                    put("mal_id", id); put("title", title.take(200))
                    put("poster", posterUrl)
                    put("saved_at", System.currentTimeMillis())
                }
                added = db.insertWithOnConflict("saved_anime", null, values,
                    SQLiteDatabase.CONFLICT_IGNORE) != -1L
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (added) rememberAnime(id, title.take(200), posterUrl)
        return added
            }
}

    fun saved(): List<SavedAnime> = readableDatabase.rawQuery(
        "SELECT mal_id,title,poster,watch_status,watched_episodes,score FROM saved_anime ORDER BY saved_at DESC", null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(readSavedAnime(c))
        }
    }

    fun savedAnime(id: Long): SavedAnime? = readableDatabase.rawQuery(
        "SELECT mal_id,title,poster,watch_status,watched_episodes,score FROM saved_anime WHERE mal_id=?",
        arrayOf(id.toString()),
    ).use { if (it.moveToFirst()) readSavedAnime(it) else null }

    private fun readSavedAnime(cursor: android.database.Cursor) = SavedAnime(
        cursor.getLong(0), cursor.getString(1), cursor.getString(2),
        WatchStatus.fromWire(cursor.getString(3)) ?: WatchStatus.PLAN_TO_WATCH, cursor.getInt(4), cursor.getInt(5),
    )

    data class AuthorizedMalSyncIntent(
        val intentKey: String, val accountScope: String, val malId: Long,
        val desiredStatus: String, val expectedRemoteStatus: String?,
        val state: String,
    )

    /**
     * D06 owns the actual MAL API, remote revision/conflict review and user consent UI.
     * D08 stores an idempotent *authorized* intent; this method makes no network call.
     * Playback history and local saved records are deliberately never altered.
     */
    fun queueAuthorizedMalStatus(
        accountScope: String, malId: Long, desiredStatus: String,
        expectedRemoteStatus: String?, approvedByUser: Boolean,
    ): String {
        synchronized(DATABASE_GATE) {
        require(approvedByUser) { "Explicit permission is required for any remote MAL write" }
        require(Regex("[a-f0-9]{64}").matches(accountScope)) {
            "Account scope must be a lowercase SHA-256 pseudonymous identifier"
        }
        require(malId > 0L)
        val allowed = setOf("watching", "completed", "on_hold", "dropped", "plan_to_watch")
        require(desiredStatus in allowed)
        require(expectedRemoteStatus == null || expectedRemoteStatus in allowed)
        val canonical = listOf(accountScope, malId.toString(), desiredStatus,
            expectedRemoteStatus ?: "").joinToString(":")
        val intentKey = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        writableDatabase.insertWithOnConflict("mal_sync_intents", null,
            ContentValues().apply {
                put("intent_key", intentKey); put("account_scope", accountScope)
                put("mal_id", malId); put("desired_status", desiredStatus)
                if (expectedRemoteStatus == null) putNull("expected_remote_status")
                else put("expected_remote_status", expectedRemoteStatus)
                put("state", "PENDING_REVIEW")
                put("authorized_at", now); put("updated_at", now)
            }, SQLiteDatabase.CONFLICT_IGNORE)
        return intentKey
            }
}

    /** Only the currently connected matching account may inspect its authorized queue. */
    fun malSyncIntents(accountScope: String): List<AuthorizedMalSyncIntent> {
        require(Regex("[a-f0-9]{64}").matches(accountScope))
        return readableDatabase.rawQuery(
            "SELECT intent_key,account_scope,mal_id,desired_status," +
                "expected_remote_status,state FROM mal_sync_intents " +
                "WHERE account_scope=? ORDER BY authorized_at LIMIT 1000",
            arrayOf(accountScope),
        ).use { c -> buildList {
            while (c.moveToNext()) add(AuthorizedMalSyncIntent(
                c.getString(0), c.getString(1), c.getLong(2), c.getString(3),
                if (c.isNull(4)) null else c.getString(4), c.getString(5)))
        } }
    }

    /** D06 calls after a verified remote success/conflict; no silent conflict resolution. */
    fun markMalSyncResult(accountScope: String, intentKey: String, result: String): Boolean {
        synchronized(DATABASE_GATE) {
        require(result in setOf("CONFIRMED", "CONFLICT", "RETRYABLE_ERROR", "CANCELLED"))
        require(Regex("[a-f0-9]{64}").matches(accountScope))
        require(Regex("[a-f0-9]{64}").matches(intentKey))
        return writableDatabase.update("mal_sync_intents", ContentValues().apply {
            put("state", result)
            put("updated_at", System.currentTimeMillis())
        }, "intent_key=? AND account_scope=? AND state IN ('PENDING_REVIEW','RETRYABLE_ERROR')",
            arrayOf(intentKey, accountScope)) > 0
            }
}

    fun rememberAnime(id: Long, title: String, posterUrl: String?) {
        synchronized(DATABASE_GATE) {
        if (id <= 0 || title.isBlank()) return
        val incomingPoster = posterUrl?.takeIf(String::isNotBlank)
        val values = ContentValues().apply {
            put("mal_id", id)
            put("title", title)
            if (incomingPoster != null) put("poster", incomingPoster)
            put("seen_at", System.currentTimeMillis())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (db.update("recent_anime", values, "mal_id=?", arrayOf(id.toString())) == 0) {
                db.insertOrThrow("recent_anime", null, values)
            }
            // Keep cached metadata bounded without racing concurrent list writes.
            // The cleanup never touches user-owned My List or playback history.
            db.execSQL("DELETE FROM recent_anime WHERE mal_id NOT IN (" +
                "SELECT mal_id FROM recent_anime ORDER BY seen_at DESC LIMIT 200)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
            }
}

    /** Explicitly last-seen metadata: never label it as a live MAL ranking or recommendation. */
    fun cachedTitles(term: String = "", limit: Int = 24): List<SavedAnime> {
        val pattern = "%" + term.lowercase().replace("%", "\\%").replace("_", "\\_") + "%"
        return readableDatabase.rawQuery(
            "SELECT mal_id,title,poster FROM recent_anime WHERE lower(title) LIKE ? ESCAPE '\\' ORDER BY seen_at DESC LIMIT ?",
            arrayOf(pattern, limit.coerceIn(1, 200).toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(SavedAnime(c.getLong(0), c.getString(1), c.getString(2)))
            }
        }
    }

    /**
     * Atomic source-scoped checkpoint. Completion is terminal: no source/decoder callback
     * can silently reopen a completed episode. Only a separately verified explicit
     * user Replay action may clear it via beginExplicitReplay().
     *
     * True means a row was actually committed, not merely that a callback was accepted.
     */
    fun savePlayback(
        key: String, request: PlaybackRequest, positionMs: Long, durationMs: Long,
        endedExplicitly: Boolean = false,
    ): Boolean {
        synchronized(DATABASE_GATE) {
        if (key.isBlank() || positionMs < 0L) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val past = db.rawQuery(
                "SELECT source_key,identity_key,mal_id,title,request_json,position_ms," +
                    "duration_ms,completed FROM playback WHERE source_key=?", arrayOf(key),
            ).use { c -> if (c.moveToFirst()) readPlayback(c) else null }
            // Never reassign exact-file playback to a conflicting MAL identity.
            if (past?.malId != null && request.malId > 0 && past.malId != request.malId) {
                db.setTransactionSuccessful()
                return false
            }
            // In a second PlaybackHistory or a stale decoder callback, completion still wins.
            if (past?.completed == true) {
                db.setTransactionSuccessful()
                return false
            }
            val completed = endedExplicitly || (durationMs > 0 && positionMs > 0L &&
                positionMs >= (durationMs - 2000L).coerceAtLeast(0L))
            val typedEpisodeKey = db.rawQuery(
                "SELECT reviewed_episode_key FROM selected_sources WHERE source_key=?",
                arrayOf(key),
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
            val values = ContentValues().apply {
                put("source_key", key)
                put("identity_key", typedEpisodeKey ?: "source:$key")
                val mal = request.malId.takeIf { it > 0 } ?: past?.malId
                if (mal == null) putNull("mal_id") else put("mal_id", mal)
                put("title", request.title)
                put("request_json", request.json())
                put("position_ms", if (completed) 0L else positionMs)
                put("duration_ms", if (durationMs > 0L) durationMs
                    else past?.durationMs ?: 0L)
                put("completed", if (completed) 1 else 0)
                put("updated_at", System.currentTimeMillis())
            }
            val inserted = db.insertWithOnConflict(
                "playback", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
            if (inserted && positionMs > 0L)
                db.delete("hidden_continue", "source_key=?", arrayOf(key))
            db.setTransactionSuccessful()
            return inserted
        } finally { db.endTransaction() }
            }
}

    /**
     * The caller must first prove active user confirmation for this exact source and file.
     * The update is conditional, transactional and cannot resurrect removed history.
     */
    fun beginExplicitReplay(
        key: String,
        stillAuthorized: () -> Boolean = { true },
        claimCommit: () -> Boolean = { true },
    ): Boolean {
        synchronized(DATABASE_GATE) {
            if (key.isBlank() || !stillAuthorized()) return false
            val db = writableDatabase
            val observeMutation = replayPreMutationHook
            val observeClaim = replayPreCommitHook
            val observeCommit = replayCommitHook
            if (observeCommit == null) db.beginTransaction()
            else db.beginTransactionWithListener(object : SQLiteTransactionListener {
                override fun onBegin() = Unit
                override fun onCommit() = observeCommit()
                override fun onRollback() = Unit
            })
            try {
                observeMutation?.invoke()
                if (!stillAuthorized()) return false
                val updated = db.update("playback", ContentValues().apply {
                    put("completed", 0)
                    put("position_ms", 0L)
                    put("updated_at", System.currentTimeMillis())
                }, "source_key=? AND completed=1", arrayOf(key))
                if (updated != 1) return false
                db.delete("hidden_continue", "source_key=?", arrayOf(key))
                observeClaim?.invoke()
                // A successful claim owns the decision through endTransaction().
                // Revocation can no longer change its outcome, and a mark alone
                // never reports success if ending the transaction throws.
                if (!claimCommit()) return false
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            return true
        }
    }

    fun playback(key: String): LocalPlayback? {
        return readableDatabase.rawQuery(
            "SELECT source_key,identity_key,mal_id,title,request_json,position_ms,duration_ms,completed " +
                "FROM playback WHERE source_key=?", arrayOf(key),
        ).use { c -> if (c.moveToFirst()) readPlayback(c) else null }
    }

    fun recentPlayback(limit: Int = 40): List<LocalPlayback> = readableDatabase.rawQuery(
        "SELECT source_key,identity_key,mal_id,title,request_json,position_ms,duration_ms,completed " +
            "FROM playback ORDER BY updated_at DESC LIMIT " + limit.coerceIn(1, 100), null,
    ).use { c ->
        buildList { while (c.moveToNext()) add(readPlayback(c)) }
    }

    fun watchedAnimeIds(): Set<Long> = readableDatabase.rawQuery(
        "SELECT DISTINCT mal_id FROM playback WHERE mal_id>0 AND (position_ms>0 OR completed=1)", null,
    ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    /** One card per catalog title, backed by the newest eligible exact file. */
    fun continuePlayback(): List<LocalPlayback> = readableDatabase.rawQuery(
        """SELECT source_key,identity_key,mal_id,title,request_json,position_ms,duration_ms,completed
           FROM playback
           WHERE completed=0 AND position_ms>0 AND request_json IS NOT NULL
             AND NOT EXISTS (SELECT 1 FROM hidden_continue WHERE hidden_continue.source_key=playback.source_key)
           ORDER BY updated_at DESC, rowid DESC""",
        null,
    ).use { cursor ->
        val titles = mutableSetOf<Long>()
        buildList {
            while (size < 8 && cursor.moveToNext()) {
                val row = readPlayback(cursor)
                if (row.request != null && (row.malId == null || titles.add(row.malId))) add(row)
            }
        }
    }

    fun confirmedResumeRequest(record: LocalPlayback): PlaybackRequest? {
        val request = record.request ?: return null
        if (request.fileIndex >= 0 || request.localUri.isNotBlank()) return request
        val confirmed = confirmedSource(record.sourceKey) ?: return null
        return request.copy(fileIndex = confirmed.fileIndex,
            magnet = request.magnet.ifBlank { "magnet:?xt=urn:btih:${confirmed.infoHash}" })
    }

    fun resumeAnime(malId: Long): PlaybackRequest? = readableDatabase.rawQuery(
        """SELECT source_key,identity_key,mal_id,title,request_json,position_ms,duration_ms,completed
           FROM playback WHERE mal_id=? AND completed=0 AND position_ms>0 AND request_json IS NOT NULL
           ORDER BY updated_at DESC, rowid DESC LIMIT 12""",
        arrayOf(malId.toString()),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            confirmedResumeRequest(readPlayback(cursor))?.let { return@use it }
        }
        null
    }

    fun hideContinueCard(record: LocalPlayback) {
        val malId = record.malId ?: return hideContinue(record.sourceKey)
        synchronized(DATABASE_GATE) {
            writableDatabase.execSQL(
                "INSERT OR IGNORE INTO hidden_continue(source_key) SELECT source_key FROM playback WHERE mal_id=?",
                arrayOf(malId),
            )
        }
    }

    fun wasRemoved(key: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM hidden_legacy WHERE source_key=?", arrayOf(key),
    ).use { it.moveToFirst() }

    fun hideContinue(key: String) {
        synchronized(DATABASE_GATE) {
        if (key.isBlank()) return
        writableDatabase.insertWithOnConflict("hidden_continue", null, ContentValues().apply {
            put("source_key", key)
        }, SQLiteDatabase.CONFLICT_IGNORE)
            }
}

    fun continueHidden(key: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM hidden_continue WHERE source_key=?", arrayOf(key),
    ).use { it.moveToFirst() }

    fun rememberTrackChoice(key: String, audio: String?, subtitle: String?) {
        synchronized(DATABASE_GATE) {
        require(key.isNotBlank() && key.length <= 180)
        require(audio == null || audio.length <= 64)
        require(subtitle == null || subtitle.length <= 64)
        writableDatabase.insertWithOnConflict("source_track_choice", null,
            ContentValues().apply {
                put("source_key", key)
                if (audio == null) putNull("audio_track") else put("audio_track", audio)
                if (subtitle == null) putNull("subtitle_track") else put("subtitle_track", subtitle)
                put("updated_at", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            }
}

    fun trackChoice(key: String): Pair<String?, String?>? = readableDatabase.rawQuery(
        "SELECT audio_track,subtitle_track FROM source_track_choice WHERE source_key=?",
        arrayOf(key),
    ).use { c ->
        if (!c.moveToFirst()) null else
            (if (c.isNull(0)) null else c.getString(0)) to
                (if (c.isNull(1)) null else c.getString(1))
    }

    fun removePlayback(key: String) {
        synchronized(DATABASE_GATE) {
        if (key.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("playback", "source_key=?", arrayOf(key))
            db.delete("selected_sources", "source_key=?", arrayOf(key))
            db.delete("source_track_choice", "source_key=?", arrayOf(key))
            db.delete("hidden_continue", "source_key=?", arrayOf(key))
            // A tombstone must commit BEFORE removing the older preference;
            // otherwise opening the store again could resurrect the deleted row.
            db.insertWithOnConflict("hidden_legacy", null, ContentValues().apply {
                put("source_key", key)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val legacy = app.getSharedPreferences("snap_playback_v1", Context.MODE_PRIVATE)
        val last = legacy.getString("last_request", null)
            ?.let { runCatching { PlaybackRequest.parse(it) }.getOrNull() }
        val edit = legacy.edit().remove("position.$key")
        if (last != null && sourceKeyFor(last) == key) edit.remove("last_request")
        // Intentional user deletion, unlike automatic migration; commit synchronously
        // so a subsequent replay cannot restore the deleted legacy position.
        check(edit.commit()) { "Could not clear the deleted legacy playback position" }
            }
}

    /**
     * D07/D05 must first validate metadata hash/index/path/size and explicit user consent.
     * Episode association stays NULL unless a reviewed, valid typed mapping is supplied.
     * Never infer an episode from the release title or selected first file.
     */
    fun recordConfirmedSource(
        infoHash: String, fileIndex: Int, safePath: String, byteLength: Long,
        malId: Long? = null, reviewedEpisodeKey: String? = null,
        selectedByUser: Boolean, reviewedMapping: Boolean = false,
    ): ConfirmedLocalSource {
        synchronized(DATABASE_GATE) {
        require(Regex("[a-fA-F0-9]{40}").matches(infoHash))
        require(selectedByUser) { "The exact metadata file must be user-confirmed" }
        require(fileIndex >= 0 && byteLength > 0L)
        require(safePath.length in 1..512 && PlaybackPolicy.safePath(safePath) &&
            PlaybackPolicy.isVideo(safePath))
        require(malId == null || malId > 0L)
        require(reviewedEpisodeKey == null || (reviewedMapping && malId != null &&
            EpisodeIdentity.parseCanonicalKey(reviewedEpisodeKey)?.malId == malId)) {
            "Only D07-reviewed exact-file mappings may bind typed episodes"
        }
        val hash = infoHash.lowercase()
        val sourceKey = hash + "." + fileIndex
        val db = writableDatabase
        db.beginTransaction()
        try {
            val past = db.rawQuery(
                "SELECT info_hash,file_index,safe_path,byte_length,mal_id,reviewed_episode_key " +
                    "FROM selected_sources WHERE source_key=?", arrayOf(sourceKey),
            ).use { c ->
                if (!c.moveToFirst()) null else ConfirmedLocalSource(
                    sourceKey, c.getString(0), c.getInt(1), c.getString(2),
                    c.getLong(3), if (c.isNull(4)) null else c.getLong(4),
                    if (c.isNull(5)) null else c.getString(5))
            }
            require(past == null || (past.infoHash == hash &&
                past.fileIndex == fileIndex && past.safePath == safePath &&
                past.byteLength == byteLength &&
                (past.malId == null || malId == null || past.malId == malId) &&
                (past.reviewedEpisodeKey == null || reviewedEpisodeKey == null ||
                    past.reviewedEpisodeKey == reviewedEpisodeKey))) {
                "Previously confirmed source differs from observed file/identity"
            }
            val boundMal = past?.malId ?: malId
            val boundEpisode = past?.reviewedEpisodeKey ?: reviewedEpisodeKey
            check(db.insertWithOnConflict("selected_sources", null,
                ContentValues().apply {
                    put("source_key", sourceKey); put("info_hash", hash)
                    put("file_index", fileIndex); put("safe_path", safePath)
                    put("byte_length", byteLength)
                    if (boundMal == null) putNull("mal_id") else put("mal_id", boundMal)
                    if (boundEpisode == null) putNull("reviewed_episode_key")
                    else put("reviewed_episode_key", boundEpisode)
                    put("chosen_at", System.currentTimeMillis())
                }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            db.setTransactionSuccessful()
            return ConfirmedLocalSource(sourceKey, hash, fileIndex, safePath,
                byteLength, boundMal, boundEpisode)
        } finally { db.endTransaction() }
            }
}

    fun confirmedSource(key: String): ConfirmedLocalSource? = readableDatabase.rawQuery(
        "SELECT source_key,info_hash,file_index,safe_path,byte_length,mal_id,reviewed_episode_key " +
            "FROM selected_sources WHERE source_key=?", arrayOf(key),
    ).use { c ->
        if (c.moveToFirst()) readConfirmedSource(c) else null
    }

    /** Only confirmed descriptors and local display titles are needed to choose a community release. */
    fun communitySources(preferredKey: String?): List<CommunitySource> = readableDatabase.rawQuery(
        """SELECT s.source_key,s.info_hash,s.file_index,s.safe_path,s.byte_length,s.mal_id,s.reviewed_episode_key,
                  coalesce(r.title,a.title,p.title,'')
           FROM selected_sources s
           LEFT JOIN recent_anime r ON r.mal_id = s.mal_id
           LEFT JOIN saved_anime a ON a.mal_id = s.mal_id
           LEFT JOIN playback p ON p.source_key = s.source_key
           WHERE s.mal_id > 0
           ORDER BY CASE WHEN s.source_key = ? THEN 0 ELSE 1 END, s.chosen_at DESC, s.source_key
           LIMIT 32""",
        arrayOf(preferredKey.orEmpty()),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(CommunitySource(readConfirmedSource(cursor), cursor.getString(7)))
            }
        }
    }

    fun lastConfirmedFile(infoHash: String, malId: Long?): ConfirmedLocalSource? {
        val scope = if (malId == null) "mal_id IS NULL" else "mal_id=?"
        return readableDatabase.rawQuery(
            "SELECT source_key,info_hash,file_index,safe_path,byte_length,mal_id,reviewed_episode_key " +
                "FROM selected_sources WHERE info_hash=? AND $scope ORDER BY chosen_at DESC, file_index DESC LIMIT 1",
            listOfNotNull(infoHash, malId?.toString()).toTypedArray(),
        ).use { c -> if (c.moveToFirst()) readConfirmedSource(c) else null }
    }

    private fun readConfirmedSource(c: android.database.Cursor) = ConfirmedLocalSource(
        c.getString(0), c.getString(1), c.getInt(2), c.getString(3),
        c.getLong(4), if (c.isNull(5)) null else c.getLong(5),
        if (c.isNull(6)) null else c.getString(6),
    )

    private fun readPlayback(c: android.database.Cursor): LocalPlayback = LocalPlayback(
        sourceKey = c.getString(0), identityKey = c.getString(1),
        malId = if (c.isNull(2)) null else c.getLong(2).takeIf { it > 0 },
        title = c.getString(3),
        request = c.getString(4)?.let { runCatching { PlaybackRequest.parse(it) }.getOrNull() },
        positionMs = c.getLong(5), durationMs = c.getLong(6), completed = c.getInt(7) != 0,
    )

    companion object {
        /** Shared across EVERY LocalLibraryStore/helper instance in this process. */
        internal val DATABASE_GATE = Any()

        /** Test seam: pause the worker before SQLite replay mutations begin. */
        @Volatile internal var replayPreMutationHook: (() -> Unit)? = null

        /** Test seam: pause the worker after SQLite replay mutations but before transaction commit. */
        @Volatile internal var replayPreCommitHook: (() -> Unit)? = null
        @Volatile internal var replayCommitHook: (() -> Unit)? = null

        /** Only match a legacy request when the link to its source key is unambiguous. */
        fun sourceKeyFor(request: PlaybackRequest): String? {
            if (request.localUri.isNotBlank()) {
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(request.localUri.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                return "local.$hash"
            }
            if (request.fileIndex < 0) return null
            val hash = Regex("(?i)btih:([0-9a-f]{40})").find(request.magnet)
                ?.groupValues?.get(1)?.lowercase() ?: return null
            return hash + "." + request.fileIndex
        }
    }
}
