package dev.panxo.snap

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.LanguageTrackPolicy
import dev.panxo.snap.core.WatchStatus
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/** User-initiated, bounded, additive recovery of private LOCAL state. No MAL tokens. */
internal data class LocalRecoveryResult(
    val addedRows: Int, val skippedRows: Int, val importedLanguageDefaults: Boolean,
)

internal object LocalLibraryBackup {
    private const val FORMAT = "snap-local-library"
    private const val VERSION = 1
    private const val MAX_BYTES = 5 * 1024 * 1024
    // MAL titles and complete release names can exceed the old 200-character UI limit.
    private const val MAX_TITLE_CHARS = 4096
    private const val MAX_REQUEST_CHARS = 16 * 1024

    private data class Table(val name: String, val columns: List<String>, val maxRows: Int)
    private val tables = listOf(
        Table("saved_anime", listOf("mal_id", "title", "poster", "saved_at", "score",
            "watch_status", "watched_episodes"), 3000),
        Table("recent_anime", listOf("mal_id", "title", "poster", "seen_at"), 200),
        Table("playback", listOf("source_key", "identity_key", "mal_id", "title",
            "request_json", "position_ms", "duration_ms", "completed", "updated_at"), 2000),
        Table("hidden_legacy", listOf("source_key"), 2000),
        Table("saved_removals", listOf("mal_id", "removed_at"), 3000),
        Table("hidden_continue", listOf("source_key"), 2000),
        Table("source_track_choice", listOf("source_key", "audio_track", "subtitle_track",
            "updated_at"), 2000),
        Table("selected_sources", listOf("source_key", "info_hash", "file_index", "safe_path",
            "byte_length", "mal_id", "reviewed_episode_key", "chosen_at"), 2000),
    )

    /** Export only user-controlled library/playback data + language settings. Never credentials. */
    fun export(context: Context): String = synchronized(LocalLibraryStore.DATABASE_GATE) {
        // Backup sees one committed guest-state snapshot across every helper instance.
        LocalLibraryStore(context).use { store ->
            val db = store.readableDatabase
            val root = JSONObject().put("format", FORMAT).put("version", VERSION)
                .put("exported_at_ms", System.currentTimeMillis())
            val payload = JSONObject()
            // One SQLite read snapshot prevents mixed list/tombstone/history versions
            // while metadata, playback callbacks or MAL imports update concurrently.
            db.beginTransaction()
            try {
                tables.forEach { table ->
                    val array = JSONArray()
                    db.query(table.name, table.columns.toTypedArray(), null, null,
                        null, null, null).use { cursor ->
                        while (cursor.moveToNext()) {
                            require(array.length() < table.maxRows) {
                                "Too many local records for one backup; no partial export was written"
                            }
                            val row = toJson(cursor, table.columns)
                            validateRecord(table.name, row, array.length())
                            array.put(row)
                        }
                    }
                    payload.put(table.name, array)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val prefs = PlaybackPreferences(context)
            root.put("language_configured", prefs.configured)
            if (prefs.configured) {
                root.put("audio", prefs.choice().audio)
                root.put("subtitles", prefs.choice().subtitles)
            }
            root.put("data", payload)
            root.toString().also {
                require(it.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) {
                    "Local library exceeds the maximum portable backup size"
                }
            }
        }
    }

    fun writeTo(context: Context, uri: Uri): Int {
        val bytes = export(context).toByteArray(StandardCharsets.UTF_8)
        val stream = context.contentResolver.openOutputStream(uri, "w")
            ?: error("Could not open the chosen backup destination")
        stream.use { it.write(bytes); it.flush() }
        return bytes.size
    }

    fun restoreFrom(context: Context, uri: Uri): LocalRecoveryResult {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Could not read the selected backup")
        val data = input.use { stream ->
            val result = ByteArrayOutputStream()
            val part = ByteArray(8192)
            while (true) {
                val count = stream.read(part)
                if (count < 0) break
                require(result.size() + count <= MAX_BYTES) { "Backup is too large" }
                result.write(part, 0, count)
            }
            result.toByteArray()
        }
        return restore(context, String(data, StandardCharsets.UTF_8))
    }

    /** Validates the entire untrusted file before the first database write. */
    fun restore(context: Context, backup: String): LocalRecoveryResult {
        require(backup.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) {
            "Backup is too large"
        }
        val root = JSONObject(backup)
        require(root.optString("format") == FORMAT && root.optInt("version") == VERSION) {
            "Unsupported or invalid SNAP backup"
        }
        val data = root.getJSONObject("data")
        val rows = tables.associate { table ->
            val array = data.getJSONArray(table.name)
            require(array.length() <= table.maxRows) {
                "Backup table exceeds local safety limit"
            }
            table.name to (0 until array.length()).map { index ->
                array.getJSONObject(index).also { validateRecord(table.name, it, index) }
            }
        }

        val requestedPrefs = if (root.optBoolean("language_configured", false)) {
            val audio = root.getString("audio")
            val subtitles = root.getString("subtitles")
            require(LanguageTrackPolicy.canonical(audio) in LanguageTrackPolicy.supported &&
                LanguageTrackPolicy.canonical(audio) != "none" &&
                LanguageTrackPolicy.canonical(subtitles) in LanguageTrackPolicy.supported) {
                "Unsupported language selection in backup"
            }
            audio to subtitles
        } else null

        var imported = 0
        var skipped = 0
        synchronized(LocalLibraryStore.DATABASE_GATE) {
            LocalLibraryStore(context).use { store ->
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                // Import deletions first: never resurrect a deleted guest entry.
                val order = listOf("hidden_legacy", "saved_removals", "hidden_continue",
                    "saved_anime", "recent_anime", "playback", "selected_sources",
                    "source_track_choice")
                order.forEach { name ->
                    val table = tables.first { it.name == name }
                    rows.getValue(name).forEach { record ->
                        val source = record.optString("source_key")
                        val malId = record.optLong("mal_id")
                        val hidden = name in setOf("playback", "selected_sources",
                            "source_track_choice") &&
                            exists(db, "hidden_legacy", "source_key", source)
                        val removed = name == "saved_anime" &&
                            exists(db, "saved_removals", "mal_id", malId.toString())
                        if (hidden || removed) { skipped++; return@forEach }
                        val values = ContentValues()
                        table.columns.forEach { field ->
                            // Older v1 exports predate local tracking. Never infer a completed episode.
                            if (field == "watch_status" && !record.has(field)) {
                                values.put(field, WatchStatus.PLAN_TO_WATCH.wire)
                            } else if (field == "watched_episodes" && !record.has(field)) values.put(field, 0)
                            else if (field == "score") values.put(field, record.optInt(field))
                            else if (record.isNull(field)) values.putNull(field)
                            else when (record.get(field)) {
                                is Number -> values.put(field, record.getLong(field))
                                is Boolean -> values.put(field, if (record.getBoolean(field)) 1 else 0)
                                else -> values.put(field, record.getString(field))
                            }
                        }
                        // A portable backup cannot prove external community review.
                        // Restore exact source-scoped progress, but require verification again.
                        if (name == "playback") {
                            values.put("identity_key", "source:" + source)
                            val request = values.getAsString("request_json")
                            if (!request.isNullOrBlank()) {
                                values.put("request_json", PlaybackRequest.parse(request).copy(episodeKey = "").json())
                            }
                        }
                        if (name == "selected_sources") values.putNull("reviewed_episode_key")
                        if (db.insertWithOnConflict(name, null, values,
                                SQLiteDatabase.CONFLICT_IGNORE) == -1L) skipped++ else imported++
                    }
                }
                // Bound only public recently viewed metadata, never My List/history.
                db.execSQL("DELETE FROM recent_anime WHERE mal_id NOT IN (" +
                    "SELECT mal_id FROM recent_anime ORDER BY seen_at DESC LIMIT 200)")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            }
        }
        // Existing local choices win. Recovery of a fresh install restores preferences.
        var restoredPrefs = false
        val current = PlaybackPreferences(context)
        if (!current.configured && requestedPrefs != null) {
            current.save(requestedPrefs.first, requestedPrefs.second)
            restoredPrefs = true
        }
        return LocalRecoveryResult(imported, skipped, restoredPrefs)
    }

    private fun toJson(cursor: Cursor, columns: List<String>): JSONObject {
        val result = JSONObject()
        columns.forEachIndexed { index, name ->
            when (cursor.getType(index)) {
                Cursor.FIELD_TYPE_NULL -> result.put(name, JSONObject.NULL)
                Cursor.FIELD_TYPE_INTEGER -> result.put(name, cursor.getLong(index))
                Cursor.FIELD_TYPE_STRING -> result.put(name, cursor.getString(index))
                else -> error("Unexpected local backup field type")
            }
        }
        return result
    }

    private fun exists(db: SQLiteDatabase, table: String, column: String, value: String): Boolean =
        db.query(table, arrayOf(column), "$column=?", arrayOf(value), null, null, null, "1")
            .use { it.moveToFirst() }

    private fun validateRecord(table: String, row: JSONObject, index: Int) {
        try {
            validate(table, row)
        } catch (problem: Exception) {
            // Never display the untrusted row, file path, or a parser's raw input.
            val group = table.replace('_', ' ')
            throw IllegalArgumentException("Invalid $group entry ${index + 1}. No changes were made.", problem)
        }
    }

    private fun validate(table: String, row: JSONObject) {
        val id = row.optLong("mal_id")
        val key = row.optString("source_key")
        fun validKey(k: String): Boolean = k.length in 1..180 &&
            k.all { it.isLetterOrDigit() && it.code < 128 || it in "._:-" }
        fun validTitle(): Boolean = (row.opt("title") as? String)?.let {
            it.isNotBlank() && it.length <= MAX_TITLE_CHARS
        } == true
        fun validPoster(): Boolean {
            val value = if (row.isNull("poster")) "" else row.optString("poster")
            return value.length <= 1024 && (value.isBlank() ||
                (value.startsWith("https://cdn.myanimelist.net/") ||
                    value.startsWith("https://myanimelist.net/")))
        }
        when (table) {
            "saved_anime" -> {
                require(id > 0L && validTitle() && validPoster())
                require(!row.has("score") || row.optInt("score", -1) in 0..10)
                require(!row.has("watch_status") || WatchStatus.fromWire(row.optString("watch_status")) != null)
                if (row.has("watched_episodes")) {
                    val count = row.get("watched_episodes")
                    require((count is Int || count is Long) && row.getLong("watched_episodes") in 0L..9999L)
                }
            }
            "recent_anime" ->
                require(id > 0L && validTitle() && validPoster())
            "saved_removals" -> require(id > 0L && row.optLong("removed_at") >= 0L)
            "hidden_legacy", "hidden_continue" -> require(validKey(key))
            "source_track_choice" -> {
                require(validKey(key))
                require(row.isNull("audio_track") || row.getString("audio_track").length <= 64)
                require(row.isNull("subtitle_track") || row.getString("subtitle_track").length <= 64)
                require(row.optLong("updated_at", -1L) >= 0L)
            }
            "playback" -> {
                require(validKey(key) && validTitle())
                require(row.optString("identity_key").length in 1..256)
                require(row.optLong("position_ms", -1L) >= 0L &&
                    row.optLong("duration_ms", -1L) >= 0L)
                require(row.optInt("completed", -1) in 0..1)
                require(row.isNull("mal_id") || id > 0)
                val request = if (row.isNull("request_json")) "" else row.getString("request_json")
                require(request.length <= MAX_REQUEST_CHARS)
                if (request.isNotBlank()) {
                    val parsed = PlaybackRequest.parse(request)
                    require(parsed.title.isNotBlank() && parsed.title.length <= MAX_TITLE_CHARS && parsed.fileIndex >= -1)
                    val actualSource = LocalLibraryStore.sourceKeyFor(parsed)
                    require(actualSource == null || actualSource == key) {
                        "Backup playback request does not match its source key"
                    }
                    require(parsed.magnet.isBlank() ||
                        Regex("(?i).*btih:[0-9a-f]{40}.*").matches(parsed.magnet))
                    require(parsed.localUri.isBlank() ||
                        parsed.localUri.startsWith("content://") ||
                        parsed.localUri.startsWith("file://"))
                    require(parsed.metadataUrl.isBlank() ||
                        parsed.metadataUrl.startsWith("https://"))
                }
            }
            "selected_sources" -> {
                val hash = row.optString("info_hash")
                val index = row.optInt("file_index", -1)
                val path = row.optString("safe_path")
                require(Regex("[a-f0-9]{40}").matches(hash) && index >= 0 &&
                    row.optLong("byte_length", 0L) > 0)
                require(key == hash + "." + index && path.length in 1..512 &&
                    PlaybackPolicy.safePath(path) && PlaybackPolicy.isVideo(path))
                require(row.isNull("mal_id") || id > 0)
                require(row.isNull("reviewed_episode_key") ||
                    row.optString("reviewed_episode_key").length in 1..256)
            }
        }
    }
}
