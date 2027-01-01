package dev.panxo.snap

import org.json.JSONObject

/**
 * Read-only MAL import boundary. Explicit UI consent is required before commit().
 * Never exports SNAP playback positions or writes to the MAL API.
 */
internal data class MalImportItem(val malId: Long, val title: String, val posterUrl: String?)
internal data class MalImportPreview(
    val candidates: List<MalImportItem>, val alreadySaved: Int,
    val truncated: Boolean,
    val examinedCount: Int = 0,
    val removedLocally: Int = 0,
) {
    val missingCount: Int get() = candidates.size
}

internal object MalListImporter {
    /** Generate a deterministic, deduplicated additive import preview. */
    fun preview(data: JSONObject, library: LocalLibraryStore): MalImportPreview {
        val rows = data.getJSONArray("data")
        val candidates = mutableListOf<MalImportItem>()
        val seen = mutableSetOf<Long>()
        var alreadySaved = 0
        var removedLocally = 0
        val examined = minOf(rows.length(), 10_000)
        for (i in 0 until examined) {
            val node = rows.optJSONObject(i)?.optJSONObject("node") ?: continue
            val id = node.optLong("id")
            val title = node.optString("title").trim()
            if (id <= 0 || title.isBlank() || !seen.add(id)) continue
            if (library.isSaved(id)) { alreadySaved++; continue }
            if (library.wasRemovedAnime(id)) { removedLocally++; continue }
            val poster = node.optJSONObject("main_picture")?.optString("medium")
                ?.takeIf { it.startsWith("https://") }
            candidates.add(MalImportItem(id, title.take(200), poster))
        }
        // A MAL list API response can be only its first page (normally limit=100).
        // Never imply all remote entries were examined if an additional page exists.
        val hasNextPage = data.optJSONObject("paging")?.optString("next")?.isNotBlank() == true
        return MalImportPreview(candidates, alreadySaved,
            truncated = rows.length() > examined || hasNextPage || data.optBoolean("truncated"),
            examinedCount = examined, removedLocally = removedLocally)
    }

    /**
     * Caller must have displayed the preview and obtained affirmative consent.
     * Repeated imports are safe and never modify saved rows or local playback.
     */
    fun commit(preview: MalImportPreview, library: LocalLibraryStore): Int {
        var added = 0
        preview.candidates.forEach {
            if (library.importAnimeIfNotRemoved(it.malId, it.title, it.posterUrl))
                added++
        }
        return added
    }
}
