package dev.panxo.snap

import java.net.URI
import java.net.URLEncoder

/**
 * SNAP's approved community API origin, confirmed by the deployment owner.
 * This pins the credential destination, not the TLS certificate. Normal Android
 * certificate validation still applies, including after Let's Encrypt renewal.
 *
 * Never replace this with user input, a dataset manifest or a build variable.
 * Static mirrors and MAL authentication are separate from this destination.
 */
internal object ApprovedCommunityOrigin {
    const val VALUE = "https://snap-community-pan.duckdns.org"

    fun endpoint(path: String): URI {
        val origin = URI(VALUE)
        require(
            origin.scheme == "https" && origin.host != null &&
            origin.userInfo == null && origin.rawPath.isNullOrEmpty() &&
            origin.rawQuery == null && origin.rawFragment == null &&
            (origin.port == -1 || origin.port == 443) &&
            VALUE == origin.toString().trimEnd('/') &&
            Regex("/api/snap/v1/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*").matches(path),
        ) { "Community endpoint is not an approved HTTPS destination" }
        return URI(VALUE + path)
    }

    /** Public read. Never use this URL with a contributor Authorization header. */
    fun approvedSuggestions(malId: Long, episode: Int): URI {
        require(malId > 0 && episode in 1..9999)
        val filter = URLEncoder.encode(
            "mal_anime_id=$malId && episode_number=$episode && status='approved'", "UTF-8",
        )
        return URI("$VALUE/api/collections/release_suggestions/records?perPage=50&" +
            "fields=id,mal_anime_id,episode_number,status,release_title,file_name,upvote_count,downvote_count,report_count,torrent_hash,file_index&" +
            "sort=-upvote_count,downvote_count,report_count,id&filter=$filter")
    }
}
