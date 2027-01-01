package dev.panxo.snap

import android.app.Activity
import android.app.AlertDialog
import android.content.Context

/** Local, first-use acknowledgment before starting any torrent playback work. */
internal class TorrentPeerDisclosure(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    val isAcknowledged: Boolean
        get() = preferences.getBoolean(ACKNOWLEDGED, false)

    fun show(activity: Activity, onContinue: () -> Unit, onCancel: () -> Unit): AlertDialog =
        AlertDialog.Builder(activity)
            .setTitle("Torrent playback")
            .setMessage(
                "Torrent playback connects to peers who can see your IP address. " +
                    "Streaming and downloads may upload downloaded pieces. Availability varies by release. " +
                    "Use content you have permission to access.",
            )
            .setPositiveButton("Continue") { _, _ ->
                preferences.edit().putBoolean(ACKNOWLEDGED, true).apply()
                onContinue()
            }
            .setNegativeButton("Cancel") { _, _ -> onCancel() }
            .setOnCancelListener { onCancel() }
            .show()

    companion object {
        const val PREFERENCES = "snap_torrent_disclosure"
        const val ACKNOWLEDGED = "peer_notice_acknowledged"
    }
}
