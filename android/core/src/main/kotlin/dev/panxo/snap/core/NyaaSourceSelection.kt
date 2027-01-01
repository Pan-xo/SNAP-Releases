package dev.panxo.snap.core

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** RSS-to-player handoff. Actual metadata file index/path/size are NOT known yet. */
data class NyaaSourceHandoff(
    val infoHash: String,
    val magnet: String,
    val metadataUrl: String?,
    val releaseTitle: String,
) {
    // Neither EpisodeIdentity nor chosenFileIndex belongs to an RSS result.
    val chosenFileIndex: Int get() = -1
}

object NyaaSourceSelection {
    private val v1Hash = Regex("[a-fA-F0-9]{40}")
    private val safeDownloadPath = Regex("/download/[0-9]+\\.torrent")

    fun prepare(release: NyaaRelease): NyaaSourceHandoff? {
        val rawHash = release.infoHash ?: return null
        if (!v1Hash.matches(rawHash) || release.title.isBlank()) return null
        val hash = rawHash.lowercase(Locale.ROOT)
        val url = release.torrentUrl?.takeIf {
            it.scheme == "https" && it.host == "nyaa.si" &&
                it.userInfo == null && it.port == -1 &&
                it.rawQuery == null && it.rawFragment == null &&
                safeDownloadPath.matches(it.path)
        }?.toString()
        return NyaaSourceHandoff(
            infoHash = hash,
            magnet = "magnet:?xt=urn:btih:" + hash +
                "&dn=" + URLEncoder.encode(release.title.take(300), "UTF-8"),
            metadataUrl = url,
            releaseTitle = release.title.take(300),
        )
    }
}
