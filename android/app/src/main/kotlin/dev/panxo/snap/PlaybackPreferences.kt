package dev.panxo.snap

import android.content.Context
import dev.panxo.snap.core.LanguageTrackPolicy
import dev.panxo.snap.core.PlaybackLanguageChoice

internal class PlaybackPreferences(context: Context) {
    private val storage = context.getSharedPreferences("snap_first_run_playback", Context.MODE_PRIVATE)
    val configured: Boolean get() = storage.getBoolean("setup_completed", false)
    fun choice(): PlaybackLanguageChoice = PlaybackLanguageChoice(
        audio = storage.getString("audio", "jpn") ?: "jpn",
        subtitles = storage.getString("subtitles", "eng") ?: "eng",
    )
    fun save(audio: String, subtitles: String) {
        val a = LanguageTrackPolicy.canonical(audio)
        val s = LanguageTrackPolicy.canonical(subtitles)
        require(a in LanguageTrackPolicy.supported && a != "none")
        require(s in LanguageTrackPolicy.supported)
        storage.edit().putString("audio", a).putString("subtitles", s)
            .putBoolean("setup_completed", true).apply()
    }
}
