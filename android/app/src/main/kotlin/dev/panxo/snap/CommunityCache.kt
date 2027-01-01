package dev.panxo.snap

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Public community cache only: no MAL credentials, local playback positions,
 * guest tokens or private identity. A snapshot/delta is always applied in a
 * single transaction, including its high-water mark.
 */
internal class CommunityCache(context: Context) :
    SQLiteOpenHelper(context, "snap_public_community.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE checkpoint (dataset TEXT PRIMARY KEY, seq INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE mapping (
            id TEXT PRIMARY KEY,
            mal_id INTEGER NOT NULL,
            episode INTEGER NOT NULL,
            info_hash TEXT NOT NULL,
            file_index INTEGER NOT NULL,
            file_name TEXT NOT NULL,
            kind TEXT NOT NULL CHECK(kind IN ('verified','provisional')),
            confidence REAL NOT NULL
        )""")
        db.execSQL("CREATE INDEX mapping_lookup ON mapping(mal_id,episode,kind)")
        db.execSQL("""CREATE TABLE revoked (
            id TEXT PRIMARY KEY,
            revoked_at_seq INTEGER NOT NULL
        )""")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Community schema migration required: refusing to destroy cached data")
    }

    fun sequence(): Long =
        readableDatabase.rawQuery(
            "SELECT seq FROM checkpoint WHERE dataset = ?", arrayOf("community"),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    /**
     * The caller must verify compressed blob SHA-256 against the trusted
     * manifest BEFORE parsing and calling apply. A deletion is monotonic
     * across incremental updates; a snapshot may replace the whole dataset.
     */
    @Synchronized
    fun apply(change: JSONObject, from: Long, to: Long, snapshot: Boolean) {
        require(from >= 0L && to > from)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = db.rawQuery(
                "SELECT seq FROM checkpoint WHERE dataset = ?", arrayOf("community"),
            ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            if (!snapshot) require(current == from) { "Non-contiguous delta" }
            if (snapshot) {
                require(from == 0L)
                require(to >= current) { "Refusing snapshot rollback" }
                db.delete("mapping", null, null)
                db.delete("revoked", null, null)
            }
            val upserts = change.optJSONArray("upserts") ?: JSONArray()
            val deletions = change.optJSONArray("deletions") ?: JSONArray()
            require(upserts.length() <= 100_000 && deletions.length() <= 100_000)
            for (i in 0 until deletions.length()) {
                val id = deletions.getString(i)
                require(Regex("[A-Za-z0-9_-]{1,96}").matches(id))
                db.execSQL("DELETE FROM mapping WHERE id = ?", arrayOf(id))
                db.execSQL(
                    "INSERT OR REPLACE INTO revoked(id,revoked_at_seq) VALUES(?,?)",
                    arrayOf(id, to),
                )
            }
            for (i in 0 until upserts.length()) {
                val item = upserts.getJSONObject(i)
                val id = item.getString("id")
                val kind = item.getString("kind")
                val hash = item.getString("infoHash")
                val mal = item.getLong("malId")
                val ep = item.getInt("episode")
                val file = item.getInt("fileIndex")
                val confidence = item.getDouble("confidence")
                val name = item.getString("fileName")
                require(Regex("[A-Za-z0-9_-]{1,96}").matches(id))
                require(kind == "verified" || kind == "provisional")
                require(Regex("[a-fA-F0-9]{40}").matches(hash))
                require(mal > 0 && ep > 0 && file >= 0)
                require(confidence in 0.0..1.0 && name.isNotBlank() && name.length <= 300)
                // Revoked identities cannot reappear accidentally in a later
                // delta; intentional reinstatement requires a new mapping id.
                val revoked = db.rawQuery(
                    "SELECT 1 FROM revoked WHERE id = ?", arrayOf(id),
                ).use { it.moveToFirst() }
                require(!revoked) { "Revoked mapping may not reappear" }
                db.execSQL(
                    """INSERT OR REPLACE INTO mapping
                    (id,mal_id,episode,info_hash,file_index,file_name,kind,confidence)
                    VALUES(?,?,?,?,?,?,?,?)""",
                    arrayOf(id, mal, ep, hash.lowercase(), file, name, kind, confidence),
                )
            }
            db.execSQL(
                "INSERT OR REPLACE INTO checkpoint(dataset,seq) VALUES('community',?)",
                arrayOf(to),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    data class CachedMapping(
        val id: String,
        val title: String,
        val status: String,
        val confidence: Double,
    )

    fun recommendations(malId: Long, episode: Int): List<CachedMapping> {
        if (malId <= 0 || episode <= 0) return emptyList()
        return readableDatabase.rawQuery(
            """SELECT id,file_name,kind,confidence FROM mapping
               WHERE mal_id = ? AND episode = ?
               ORDER BY CASE kind WHEN 'verified' THEN 0 ELSE 1 END,
                        confidence DESC LIMIT 50""",
            arrayOf(malId.toString(), episode.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(CachedMapping(
                        cursor.getString(0), cursor.getString(1),
                        cursor.getString(2), cursor.getDouble(3),
                    ))
                }
            }
        }
    }
}

/** Last successful public lookups. Offline rows have no controls for community writes. */
internal class CommunityLookupCache(
    context: Context,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences("snap_community_lookups", Context.MODE_PRIVATE)

    fun read(malId: Long, episode: Int): List<String>? = synchronized(lock) {
        val entry = entries().optJSONObject(key(malId, episode)) ?: return@synchronized null
        if (!current(entry.optLong("time"), now())) return@synchronized null
        val titles = entry.optJSONArray("titles") ?: return@synchronized null
        (0 until minOf(titles.length(), MAX_TITLES)).mapNotNull {
            titles.optString(it).takeIf(String::isNotBlank)
        }
    }

    fun replace(malId: Long, episode: Int, approved: List<CommunitySuggestion>) = synchronized(lock) {
        val updatedAt = now()
        val scope = key(malId, episode)
        val updated = entries()
        val prior = updated.optJSONObject(scope)?.optLong("time") ?: 0L
        if (prior > updatedAt) return@synchronized
        val titles = approved.take(MAX_TITLES).map { it.title ?: it.fileName }
        // Store an empty successful result too, so older records cannot reappear offline.
        updated.put(scope, JSONObject().put("time", updatedAt).put("titles", JSONArray(titles)))
        val retained = updated.keys().asSequence().mapNotNull { id ->
            updated.optJSONObject(id)?.takeIf { current(it.optLong("time"), updatedAt) }?.let { id to it }
        }.sortedWith(compareByDescending<Pair<String, JSONObject>> { it.second.optLong("time") }
            .thenByDescending { it.first == scope }).take(MAX_LOOKUPS)
        val snapshot = JSONObject()
        retained.forEach { (id, entry) -> snapshot.put(id, entry) }
        prefs.edit().putString("lookups", snapshot.toString()).apply()
    }

    private fun entries() = runCatching {
        JSONObject(prefs.getString("lookups", null) ?: "{}")
    }.getOrElse { JSONObject() }

    private fun key(malId: Long, episode: Int): String {
        require(malId > 0 && episode in 1..9999)
        return "$malId.$episode"
    }

    private fun current(savedAt: Long, currentTime: Long) =
        savedAt > 0 && currentTime - savedAt in 0L..TTL_MS

    private companion object {
        private val lock = Any()
        const val MAX_LOOKUPS = 16
        const val MAX_TITLES = 50
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
