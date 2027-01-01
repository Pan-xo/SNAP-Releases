package dev.panxo.snap.core

/** An MKV/MP4 normally multiplexes audio, subtitles, and video in one torrent file.
 * We can prioritize bytes of a selected episode, not fetch an internal language
 * track as a separate BitTorrent file unless the publisher supplies separate files.
 */
data class PlaybackLanguageChoice(val audio: String = "jpn", val subtitles: String = "eng")

object LanguageTrackPolicy {
    val supported = linkedMapOf(
        "jpn" to "Japanese",
        "eng" to "English",
        "hin" to "Hindi",
        "spa" to "Spanish",
        "fra" to "French",
        "deu" to "German",
        "none" to "Off",
    )
    fun canonical(value: String): String = when (value.trim().lowercase()) {
        "ja", "jp", "jpn", "japanese", "日本語" -> "jpn"
        "en", "eng", "english" -> "eng"
        "hi", "hin", "hindi" -> "hin"
        "es", "spa", "spanish" -> "spa"
        "fr", "fra", "fre", "french" -> "fra"
        "de", "deu", "ger", "german" -> "deu"
        "off", "disabled", "none" -> "none"
        else -> value.trim().lowercase().take(12)
    }

    /** VLC track names can include labels like 'Japanese [jpn]'; avoid loose
     * substring matches (e.g. 'en' inside 'French'). */
    fun preferredId(tracks: List<Pair<Int, String>>, language: String): Int? {
        val preferred = canonical(language)
        if (preferred == "none") return tracks.firstOrNull {
            it.first == -1 || it.second.equals("disable", true) || it.second.equals("off", true)
        }?.first ?: -1
        val names = mapOf(
            "jpn" to listOf("japanese", "jpn", " ja "),
            "eng" to listOf("english", "eng", " en "),
            "hin" to listOf("hindi", "hin"),
            "spa" to listOf("spanish", "spa"),
            "fra" to listOf("french", "fra", "fre"),
            "deu" to listOf("german", "deu", "ger"),
        )
        val phrases = names[preferred] ?: listOf(preferred)
        return tracks.firstOrNull { (id, label) ->
            if (id < 0) false else {
                val normalized = " " + label.lowercase()
                    .replace(Regex("[^a-z0-9]+"), " ").trim() + " "
                phrases.any { normalized.contains(" " + it.trim() + " ") }
            }
        }?.first
    }
}
