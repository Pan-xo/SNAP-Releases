package dev.panxo.snap

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import dev.panxo.snap.core.WatchAction
import dev.panxo.snap.core.WatchActionKind
import dev.panxo.snap.core.WatchProgress
import dev.panxo.snap.core.WatchStatus
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal data class WatchlistAnime(val id: Long, val title: String, val poster: String?, val total: Int = 0)
internal data class WatchlistEntry(val anime: WatchlistAnime, val progress: WatchProgress, val updatedAt: Long? = null)
internal data class WatchlistItem(val anime: WatchlistAnime, val progress: WatchProgress?, val pending: Boolean = false,
    val conflict: Boolean = false)

internal data class WatchlistEdit(
    val anime: WatchlistAnime, val revision: String, val baseline: WatchProgress?, val actions: List<WatchAction>,
    val explicitEdits: Int, val editedAt: Long?, val conflict: Boolean = false,
) {
    fun apply(progress: WatchProgress?, total: Int = anime.total): WatchProgress? =
        actions.fold(progress) { state, action -> action.apply(state, total) }
}

/** Account IDs are hashed before entering private storage. This store never sees OAuth credentials. */
internal class WatchlistStore(private val library: LocalLibraryStore) {
    fun lastRefresh(scope: String): Long = library.readableDatabase.rawQuery(
        "SELECT refreshed_at FROM mal_watchlist_sync WHERE account_scope=?", arrayOf(scope),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun item(scope: String, anime: WatchlistAnime): WatchlistItem = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val db = library.readableDatabase
        item(entry(db, scope, anime.id), edit(db, scope, anime.id), anime)
    }

    fun items(scope: String): List<WatchlistItem> = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val db = library.readableDatabase
        val entries = db.rawQuery("SELECT entry FROM mal_watchlist WHERE account_scope=?", arrayOf(scope)).use { rows ->
            buildMap { while (rows.moveToNext()) decodeEntry(JSONObject(rows.getString(0))).let { put(it.anime.id, it) } }
        }
        val edits = edits(db, scope).associateBy { it.anime.id }
        (entries.keys + edits.keys).map { id ->
            val entry = entries[id]
            val edit = edits[id]
            item(entry, edit, requireNotNull(entry?.anime ?: edit?.anime))
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.anime.title })
    }

    private fun item(entry: WatchlistEntry?, edit: WatchlistEdit?, anime: WatchlistAnime): WatchlistItem {
        val title = entry?.anime ?: edit?.anime ?: anime
        val progress = if (edit == null || edit.conflict) entry?.progress
            else edit.apply(entry?.progress, title.total)
        return WatchlistItem(title, progress, edit != null, edit?.conflict == true)
    }

    fun replaceSnapshot(scope: String, entries: List<WatchlistEntry>, now: Long) = transaction { db ->
        val imported = db.rawQuery("SELECT guest_imported FROM mal_watchlist_sync WHERE account_scope=?", arrayOf(scope))
            .use { it.moveToFirst() && it.getInt(0) == 1 }
        db.delete("mal_watchlist", "account_scope=?", arrayOf(scope))
        entries.forEach { putEntry(db, scope, it.anime.id, it) }
        if (!imported) {
            val present = entries.mapTo(HashSet()) { it.anime.id }
            library.saved().filterNot { it.malId in present || edit(db, scope, it.malId) != null }.forEach { saved ->
                val anime = WatchlistAnime(saved.malId, saved.title, saved.posterUrl)
                val actions = buildList {
                    add(WatchAction(WatchActionKind.SAVE))
                    if (saved.score > 0) add(WatchAction(WatchActionKind.SET_SCORE, score = saved.score))
                }
                putEdit(db, scope, WatchlistEdit(anime, revision(), null, actions, 0, null))
            }
        }
        db.insertWithOnConflict("mal_watchlist_sync", null, ContentValues().apply {
            put("account_scope", scope)
            put("refreshed_at", now)
            put("guest_imported", 1)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun enqueue(scope: String, anime: WatchlistAnime, action: WatchAction, editedAt: Long?): Boolean = transaction { db ->
        val source = entry(db, scope, anime.id)
        val stored = edit(db, scope, anime.id)
        if (stored?.conflict == true && !action.explicit) return@transaction false
        val previous = stored?.takeUnless { it.conflict }
        val total = source?.anime?.total?.takeIf { it > 0 } ?: anime.total
        val current = if (previous == null) source?.progress else previous.apply(source?.progress, total)
        if (action.apply(current, total) == current && stored?.conflict != true) return@transaction false
        val actions = append(previous?.actions.orEmpty(), action)
        putEdit(db, scope, WatchlistEdit(
            anime.copy(total = total, poster = anime.poster ?: source?.anime?.poster), revision(),
            if (previous == null) source?.progress else previous.baseline, actions,
            (previous?.explicitEdits ?: 0) + if (action.explicit) 1 else 0,
            if (previous != null && action.kind == WatchActionKind.FINISH) previous.editedAt else editedAt,
        ))
        true
    }

    private fun append(actions: List<WatchAction>, next: WatchAction): List<WatchAction> {
        val last = actions.lastOrNull()
        return when {
            next.kind == WatchActionKind.REMOVE -> listOf(next)
            last?.kind == WatchActionKind.FINISH && next.kind == WatchActionKind.FINISH -> actions.dropLast(1) + next
            last?.kind == WatchActionKind.SET_STATUS && next.kind == WatchActionKind.SET_STATUS &&
                last.status != WatchStatus.COMPLETED -> actions.dropLast(1) + next
            else -> actions + next
        }
    }

    fun pending(scope: String): List<WatchlistEdit> = edits(library.readableDatabase, scope).filterNot { it.conflict }

    fun isCurrent(scope: String, expected: WatchlistEdit): Boolean =
        edit(library.readableDatabase, scope, expected.anime.id)?.revision == expected.revision

    fun acknowledge(scope: String, sent: WatchlistEdit, remote: WatchlistEntry?, review: Boolean, written: Boolean) =
        transaction { db ->
            val current = edit(db, scope, sent.anime.id)
            putEntry(db, scope, sent.anime.id, remote)
            if (current?.revision == sent.revision) {
                if (review) putEdit(db, scope, current.copy(conflict = true))
                else db.delete("mal_watchlist_edits", "account_scope=? AND mal_id=?", key(scope, sent.anime.id))
            } else if (written && current != null && !current.conflict) {
                putEdit(db, scope, current.copy(baseline = remote?.progress))
            }
        }

    fun resolve(scope: String, id: Long, apply: Boolean, editedAt: Long?): Boolean = transaction { db ->
        val current = edit(db, scope, id)?.takeIf { it.conflict } ?: return@transaction false
        if (apply) putEdit(db, scope, current.copy(
            revision = revision(), baseline = entry(db, scope, id)?.progress, explicitEdits = 1,
            editedAt = editedAt, conflict = false,
        )) else db.delete("mal_watchlist_edits", "account_scope=? AND mal_id=?", key(scope, id))
        true
    }

    fun disconnect(scope: String) = transaction { db ->
        val args = arrayOf(scope)
        db.delete("mal_watchlist", "account_scope=?", args)
        db.delete("mal_watchlist_edits", "account_scope=?", args)
        db.update("mal_watchlist_sync", ContentValues().apply { put("refreshed_at", 0L) }, "account_scope=?", args)
    }

    private fun entry(db: SQLiteDatabase, scope: String, id: Long): WatchlistEntry? = db.rawQuery(
        "SELECT entry FROM mal_watchlist WHERE account_scope=? AND mal_id=?", key(scope, id),
    ).use { if (it.moveToFirst()) decodeEntry(JSONObject(it.getString(0))) else null }

    private fun edit(db: SQLiteDatabase, scope: String, id: Long): WatchlistEdit? = db.rawQuery(
        "SELECT edit FROM mal_watchlist_edits WHERE account_scope=? AND mal_id=?", key(scope, id),
    ).use { if (it.moveToFirst()) decodeEdit(JSONObject(it.getString(0))) else null }

    private fun edits(db: SQLiteDatabase, scope: String): List<WatchlistEdit> = db.rawQuery(
        "SELECT edit FROM mal_watchlist_edits WHERE account_scope=? ORDER BY rowid", arrayOf(scope),
    ).use { c -> buildList { while (c.moveToNext()) add(decodeEdit(JSONObject(c.getString(0)))) } }

    private fun putEntry(db: SQLiteDatabase, scope: String, id: Long, entry: WatchlistEntry?) {
        if (entry == null) db.delete("mal_watchlist", "account_scope=? AND mal_id=?", key(scope, id))
        else put(db, "mal_watchlist", "entry", scope, id,
            JSONObject().put("anime", encode(entry.anime)).put("progress", encode(entry.progress)).put("updated", entry.updatedAt))
    }

    private fun putEdit(db: SQLiteDatabase, scope: String, edit: WatchlistEdit) {
        val actions = JSONArray()
        edit.actions.forEach { action -> actions.put(JSONObject().put("kind", action.kind.name)
            .put("status", action.status?.wire).put("episode", action.episode).put("score", action.score)) }
        put(db, "mal_watchlist_edits", "edit", scope, edit.anime.id, JSONObject()
            .put("anime", encode(edit.anime)).put("revision", edit.revision)
            .put("baseline", edit.baseline?.let(::encode)).put("actions", actions)
            .put("explicit", edit.explicitEdits).put("edited", edit.editedAt).put("conflict", edit.conflict))
    }

    private fun put(db: SQLiteDatabase, table: String, column: String, scope: String, id: Long, value: JSONObject) {
        db.insertWithOnConflict(table, null, ContentValues().apply {
            put("account_scope", scope); put("mal_id", id); put(column, value.toString())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun encode(anime: WatchlistAnime) = JSONObject().put("id", anime.id)
        .put("title", anime.title).put("poster", anime.poster).put("total", anime.total)

    private fun encode(progress: WatchProgress) = JSONObject()
        .put("status", progress.status.wire).put("watched", progress.watched).put("score", progress.score)

    private fun decodeAnime(json: JSONObject) = WatchlistAnime(json.getLong("id"), json.getString("title"),
        json.optString("poster").takeIf { it.isNotBlank() }, json.optInt("total"))

    private fun decodeProgress(json: JSONObject) = WatchProgress(requireNotNull(WatchStatus.fromWire(json.getString("status"))),
        json.getInt("watched"), json.optInt("score"))

    private fun decodeEntry(json: JSONObject) = WatchlistEntry(
        decodeAnime(json.getJSONObject("anime")), decodeProgress(json.getJSONObject("progress")),
        json.optLong("updated").takeIf { it > 0L },
    )

    private fun decodeEdit(json: JSONObject): WatchlistEdit {
        val actions = json.getJSONArray("actions")
        return WatchlistEdit(decodeAnime(json.getJSONObject("anime")), json.getString("revision"),
            json.optJSONObject("baseline")?.let(::decodeProgress), (0 until actions.length()).map { index ->
                val action = actions.getJSONObject(index)
                WatchAction(WatchActionKind.valueOf(action.getString("kind")), WatchStatus.fromWire(action.optString("status")),
                    action.optInt("episode").takeIf { it > 0 }, action.optInt("score", -1).takeIf { it in 0..10 })
            }, json.getInt("explicit"), json.optLong("edited").takeIf { it > 0L }, json.optBoolean("conflict"))
    }

    private fun key(scope: String, id: Long) = arrayOf(scope, id.toString())
    private fun revision() = UUID.randomUUID().toString()

    private fun <T> transaction(action: (SQLiteDatabase) -> T): T = synchronized(LocalLibraryStore.DATABASE_GATE) {
        val db = library.writableDatabase
        db.beginTransaction()
        try { action(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }
}
